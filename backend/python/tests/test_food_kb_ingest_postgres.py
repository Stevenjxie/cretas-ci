"""Opt-in isolated PostgreSQL test; never points at a shared database."""
import os
import asyncio
from urllib.parse import urlsplit

import asyncpg
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import JWTAuthMiddleware
from food_kb.api import knowledge
from food_kb.api import manual_chat
from food_kb.api import feedback
from food_kb.services.document_ingester import DocumentIngester
from food_kb.services.knowledge_retriever import KnowledgeRetriever
from tests.test_food_kb_ingest_ownership import SECRET, auth, doc


@pytest.mark.skipif(not os.environ.get('FOOD_KB_ISOLATED_TEST_DSN'), reason='isolated PostgreSQL not configured')
def test_real_postgres_route_ownership_and_atomic_audit(monkeypatch):
    monkeypatch.setenv('INTERNAL_API_SECRET', 'isolated-internal-secret')
    dsn = os.environ['FOOD_KB_ISOLATED_TEST_DSN']
    parsed = urlsplit(dsn)
    assert parsed.scheme == 'postgresql' and parsed.hostname == '127.0.0.1'
    assert parsed.username == 'foodkb_test' and parsed.password is None and parsed.port
    assert parsed.netloc == f'foodkb_test@127.0.0.1:{parsed.port}'
    assert parsed.path == '/foodkb_isolated_test' and not parsed.query and not parsed.fragment
    guard = os.environ['FOOD_KB_ISOLATED_TEST_GUARD']

    async def verify_guard():
        conn = await asyncpg.connect(dsn)
        try:
            assert await conn.fetchval('SELECT marker FROM foodkb_test_guard') == guard
            rows = await conn.fetch('SELECT id FROM food_knowledge_documents ORDER BY id')
            assert [row['id'] for row in rows] == [-2, -1]
            assert await conn.fetchval('SELECT count(*) FROM food_knowledge_audit_log') == 0
        finally:
            await conn.close()

    asyncio.run(verify_guard())
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    app.include_router(knowledge.router, prefix='/api/food-kb')
    app.include_router(manual_chat.router, prefix='/api/food-kb')
    app.include_router(feedback.router, prefix='/api/food-kb')
    ingester = DocumentIngester()
    retriever = KnowledgeRetriever()
    monkeypatch.setattr(knowledge, 'get_document_ingester', lambda: ingester)
    monkeypatch.setattr(knowledge, 'get_knowledge_retriever', lambda: retriever)
    monkeypatch.setattr(manual_chat, 'get_knowledge_retriever', lambda: retriever)

    @app.on_event('startup')
    async def start():
        await ingester.initialize(dsn)
        await retriever.initialize(dsn)
        feedback._pool = await asyncpg.create_pool(dsn)
        assert ingester.is_ready()

    @app.on_event('shutdown')
    async def stop():
        await ingester.close()
        await retriever.close()
        await feedback._pool.close()
        feedback._pool = None

    async def read(query, *args):
        conn = await asyncpg.connect(dsn)
        try:
            return await conn.fetch(query, *args)
        finally:
            await conn.close()

    async def execute(query, *args):
        conn = await asyncpg.connect(dsn)
        try:
            return await conn.execute(query, *args)
        finally:
            await conn.close()

    with TestClient(app) as client:
        for headers in (auth(), auth('F_B')):
            result = client.post('/api/food-kb/query', json={'query': 'migrationneedle'}, headers=headers).json()
            assert result['success'] and {r['id'] for r in result['data']} == {-1}
        rows = asyncio.run(read('SELECT id, public_approved FROM food_knowledge_documents ORDER BY id'))
        assert [(row['id'], row['public_approved']) for row in rows] == [(-2, False), (-1, True)]
        asyncio.run(execute('DELETE FROM food_knowledge_documents WHERE id IN (-1, -2)'))
        monkeypatch.setenv('FOOD_KB_WRITES_ENABLED', 'false')
        assert client.post('/api/food-kb/ingest', json=doc(), headers=auth()).status_code == 503
        assert client.post('/api/food-kb/ingest-batch', json={'documents': [doc()]}, headers=auth()).status_code == 503
        assert client.post('/api/food-kb/deprecate', json={'document_id': 1}, headers=auth()).status_code == 503
        for path, body in (('/feedback', {'query': 'paused', 'rating': 5}), ('/feedback/log-query', {'query': 'paused'})):
            response = client.post('/api/food-kb' + path, json=body, headers=auth())
            assert response.status_code == 503 and response.json()['detail']['reason'] == 'FOOD_KB_WRITES_PAUSED'
        monkeypatch.delenv('FOOD_KB_WRITES_ENABLED')
        for headers, payload in ((auth(), doc(operator='forged')), (auth('F_B'), doc()), (auth('PLATFORM', True), doc(public=True))):
            assert client.post('/api/food-kb/ingest', json=payload, headers=headers).json()['success']
        rows = asyncio.run(read('SELECT id, factory_id, is_active FROM food_knowledge_documents ORDER BY id'))
        assert [row['factory_id'] for row in rows] == ['F_A', 'F_B', None]
        asyncio.run(execute("UPDATE food_knowledge_documents SET category = CASE WHEN factory_id = 'F_A' THEN 'private_a' WHEN factory_id = 'F_B' THEN 'private_b' ELSE 'public' END"))
        for headers, expected in ((auth(), {'private_a': 1, 'public': 1}), (auth('F_B'), {'private_b': 1, 'public': 1}), (auth('PLATFORM', True), {'public': 1})):
            result = client.get('/api/food-kb/stats', headers=headers)
            assert result.status_code == 200 and result.json()['data'] == expected and result.json()['total'] == sum(expected.values())
        for path, body in (('/feedback', {'query': 'platform', 'rating': 5}), ('/feedback/log-query', {'query': 'platform'})):
            response = client.post('/api/food-kb' + path, json=body, headers=auth('PLATFORM', True))
            assert response.status_code == 403 and response.json()['detail']['reason'] == 'FOOD_KB_IDENTITY_DENIED'
        assert client.post('/api/food-kb/feedback', json={'query': 'no user', 'rating': 5, 'user_id': 999}, headers=auth(userId=None)).status_code == 401
        result = client.post('/api/food-kb/feedback', json={'query': 'factory', 'rating': 5}, headers=auth('F_B'))
        assert result.json()['success']
        feedback_rows = asyncio.run(read('SELECT factory_id, query FROM food_kb_feedback'))
        assert [(r['factory_id'], r['query']) for r in feedback_rows] == [('F_B', 'factory')]
        for headers, expected in ((auth(), {1, 3}), (auth('F_B'), {2, 3})):
            result = client.post('/api/food-kb/query', json={'query': 'sufficiently'}, headers=headers).json()
            assert result['success'] and {r['id'] for r in result['data']} == expected
        internal = {'X-Internal-Secret': 'isolated-internal-secret', 'X-Factory-Id': 'F_A'}
        for path, body, reason in (('/feedback', {'query': 'internal', 'rating': 5}, 'internal'),
                                   ('/feedback/log-query', {'query': 'logged'}, 'logged')):
            response = client.post('/api/food-kb' + path, json=body, headers=internal)
            assert response.status_code == 200 and response.json()['success'], (reason, response.json())
        assert [(r['factory_id'], r['query']) for r in asyncio.run(read("SELECT factory_id, query FROM food_kb_feedback WHERE query='internal'"))] == [('F_A', 'internal')]
        assert [(r['factory_id'], r['query']) for r in asyncio.run(read("SELECT factory_id, query FROM food_kb_query_log"))] == [('F_A', 'logged')]
        assert client.post('/api/food-kb/feedback', json={'query': 'unscoped', 'rating': 5}, headers={'X-Internal-Secret': 'isolated-internal-secret'}).status_code == 401
        result = client.post('/api/food-kb/query', json={'query': 'sufficiently'}, headers=internal)
        assert result.status_code == 200 and {r['id'] for r in result.json()['data']} == {1, 3}
        for headers in ({'X-Internal-Secret': 'isolated-internal-secret'}, {'X-Factory-Id': 'F_A'},
                        {'X-Internal-Secret': 'isolated-internal-secret', 'X-Factory-Id': 'F A'}):
            assert client.post('/api/food-kb/query', json={'query': 'sufficiently'}, headers=headers).status_code == 401
        asyncio.run(execute("UPDATE food_knowledge_documents SET embedding = '[1,0,0]', search_tokens = 'sufficiently'"))
        from food_kb.services.knowledge_retriever import _retrieval_factory
        for factory, expected in (('F_A', {1, 3}), ('F_B', {2, 3}), (None, {3})):
            token = _retrieval_factory.set(factory)
            try:
                sql, params = retriever._build_vector_query([1.0, 0.0, 0.0], None, None, 20, 0.5, False)
            finally:
                _retrieval_factory.reset(token)
            assert {r['id'] for r in asyncio.run(read(sql, *params))} == expected
        async def check_bm25():
            local_retriever = KnowledgeRetriever()
            await local_retriever.initialize(dsn)
            try:
                for factory, expected in (('F_A', {1, 3}), ('F_B', {2, 3}), (None, {3})):
                    token = _retrieval_factory.set(factory)
                    try:
                        hits = await local_retriever._bm25_search('sufficiently', None, None, 20)
                    finally:
                        _retrieval_factory.reset(token)
                    assert {hit.id for hit in hits} == expected
            finally:
                await local_retriever.close()
        asyncio.run(check_bm25())
        async def vector(_query):
            return [1.0, 0.0, 0.0]
        retriever._embedding_fn = vector
        for headers, expected in ((auth(), {1, 3}), (auth('F_B'), {2, 3})):
            result = client.post('/api/food-kb/query', json={'query': 'sufficiently'}, headers=headers).json()
            assert result['success'] and {r['id'] for r in result['data']} == expected
        retriever._embedding_fn = None
        forged = client.post('/api/food-kb/ingest', json=doc(public=True), headers=auth())
        assert forged.status_code == 403
        assert {r['id'] for r in client.post('/api/food-kb/query', json={'query': 'sufficiently'}, headers=auth('F_B')).json()['data']} == {2, 3}
        assert client.post('/api/food-kb/ingest-batch', json={'operator': 'forged', 'documents': [doc(operator='forged')]}, headers=auth()).json()['success']
        audit_operator = asyncio.run(read('SELECT operator FROM food_knowledge_audit_log ORDER BY id'))
        assert [r['operator'] for r in audit_operator] == ['jwt:F_A:1', 'jwt:F_B:1', 'jwt:PLATFORM:1', 'jwt:F_A:1']
        asyncio.run(execute("INSERT INTO food_knowledge_documents (title, content, category, parent_doc_id, factory_id) VALUES ('mixed', 'content', 'process', 2, 'F_A')"))
        for doc_id in (2, 3):
            assert client.post('/api/food-kb/deprecate', json={'document_id': doc_id}, headers=auth()).status_code == 403
        assert asyncio.run(read('SELECT is_active FROM food_knowledge_documents WHERE id = 5'))[0]['is_active']
        assert client.post('/api/food-kb/deprecate', json={'document_id': 2}, headers=auth('F_B')).json()['success']
        assert asyncio.run(read('SELECT is_active FROM food_knowledge_documents WHERE id = 5'))[0]['is_active']
        assert client.post('/api/food-kb/deprecate', json={'document_id': 1, 'operator': 'forged'}, headers=auth()).json()['success']
        audit = asyncio.run(read("SELECT action, document_id, operator FROM food_knowledge_audit_log WHERE action = 'DEPRECATE' ORDER BY id"))
        assert [(r['action'], r['document_id']) for r in audit] == [('DEPRECATE', 2), ('DEPRECATE', 1)]
        assert [r['operator'] for r in audit] == ['jwt:F_B:1', 'jwt:F_A:1']
        assert client.post('/api/food-kb/ingest', json=doc(), headers=auth()).json()['success']
        asyncio.run(execute("ALTER TABLE food_knowledge_audit_log ADD CONSTRAINT reject_test_reason CHECK (reason <> 'reject-audit')"))
        denied = client.post('/api/food-kb/deprecate', json={'document_id': 6, 'reason': 'reject-audit'}, headers=auth())
        assert denied.status_code == 403
        assert asyncio.run(read('SELECT is_active FROM food_knowledge_documents WHERE id = 6'))[0]['is_active']
        assert len(asyncio.run(read("SELECT id FROM food_knowledge_audit_log WHERE action = 'DEPRECATE'"))) == 2
        for headers, payload in ((auth(), doc(title='private', category='operation_manual', content='uniquemanualneedle text private document')), (auth('PLATFORM', True), doc(title='public', category='operation_manual', content='uniquemanualneedle text public document', public=True))):
            assert client.post('/api/food-kb/ingest', json=payload, headers=headers).json()['success']
        async def fake_chain(*args, **kwargs):
            return {'choices': [{'message': {'content': 'answer'}}]}
        import common.llm_router
        monkeypatch.setattr(common.llm_router, 'call_chain', fake_chain)
        response = client.post('/api/food-kb/manual-chat', json={'question': 'uniquemanualneedle'})
        assert response.status_code == 200
        assert [s['title'] for s in response.json()['sources']] == ['public']
        async def test_swap():
            from food_kb.services.manual_ingester import _swap_public_source
            local = DocumentIngester()
            await local.initialize(dsn)
            try:
                async with local.pool.acquire() as conn:
                    for source in ('same', 'same.NEW'):
                        for owner in (None, 'F_A', 'F_B'):
                            for chunk in range(2):
                                await conn.execute("INSERT INTO food_knowledge_documents (title, content, category, source, factory_id, public_approved) VALUES ($1, 'content', 'operation_manual', $2, $3, $4)", str(chunk), source, owner, owner is None)
                    await conn.execute("INSERT INTO food_knowledge_documents (title, content, category, source) VALUES ('unknown', 'content', 'operation_manual', 'same')")
                assert await local.delete_by_source('same.NEW') == 2
                async with local.pool.acquire() as conn:
                    await conn.execute("INSERT INTO food_knowledge_documents (title, content, category, source, factory_id, public_approved) VALUES ('replacement', 'content', 'operation_manual', 'same.NEW', NULL, TRUE)")
                assert await _swap_public_source(local, 'same', 'same.NEW') == 'DELETE 2'
                async with local.pool.acquire() as conn:
                    rows = await conn.fetch("SELECT source, factory_id, count(*) AS n FROM food_knowledge_documents WHERE source IN ('same', 'same.NEW') GROUP BY source, factory_id")
                assert {(r['source'], r['factory_id']): r['n'] for r in rows} == {('same', None): 2, ('same', 'F_A'): 2, ('same', 'F_B'): 2, ('same.NEW', 'F_A'): 2, ('same.NEW', 'F_B'): 2}
            finally:
                await local.close()
        asyncio.run(test_swap())
        from pathlib import Path
        rollback = (Path(__file__).resolve().parents[1] / 'food_kb/database/migrations/rollback_V20261130_01_food_kb_document_owner.sql').read_text(encoding='utf-8')
        before = asyncio.run(read('SELECT id, factory_id, public_approved FROM food_knowledge_documents ORDER BY id'))
        asyncio.run(execute(rollback))
        asyncio.run(execute(rollback))
        after = asyncio.run(read('SELECT id, factory_id, public_approved FROM food_knowledge_documents ORDER BY id'))
        assert before == after
        asyncio.run(execute("UPDATE food_knowledge_documents SET source='public-law-source', category='regulation', metadata='{\"law\":\"public law\"}'::jsonb WHERE id=3"))
        forged = doc(title='forged', content='uniqueforgeryneedle sufficiently long',
                     category='regulation', source='public-law-source', factory_id='F_B',
                     metadata={'law': 'public law', 'nested': {'factory_id': 'F_B', 'owner': 'F_B'}})
        uploaded = client.post('/api/food-kb/ingest', json=forged, headers=auth())
        assert uploaded.status_code == 200 and uploaded.json()['success']
        forged_id, = uploaded.json()['doc_ids']
        row, = asyncio.run(read('SELECT factory_id, public_approved, metadata FROM food_knowledge_documents WHERE id=$1', forged_id))
        import json
        metadata = json.loads(row['metadata']) if isinstance(row['metadata'], str) else row['metadata']
        assert row['factory_id'] == 'F_A' and row['public_approved'] is False
        assert metadata['nested'] == {}
        for headers, present in ((auth(), True), (auth('F_B'), False)):
            response = client.post('/api/food-kb/query', json={'query': 'uniqueforgeryneedle'}, headers=headers)
            assert response.status_code == 200
            assert (forged_id in {r['id'] for r in response.json()['data']}) is present
