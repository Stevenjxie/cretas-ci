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
from food_kb.services.document_ingester import DocumentIngester
from tests.test_food_kb_ingest_ownership import SECRET, auth, doc


@pytest.mark.skipif(not os.environ.get('FOOD_KB_ISOLATED_TEST_DSN'), reason='isolated PostgreSQL not configured')
def test_real_postgres_route_ownership_and_atomic_audit(monkeypatch):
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
            assert await conn.fetchval('SELECT count(*) FROM food_knowledge_documents') == 0
            assert await conn.fetchval('SELECT count(*) FROM food_knowledge_audit_log') == 0
        finally:
            await conn.close()

    asyncio.run(verify_guard())
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    app.include_router(knowledge.router, prefix='/api/food-kb')
    ingester = DocumentIngester()
    monkeypatch.setattr(knowledge, 'get_document_ingester', lambda: ingester)

    @app.on_event('startup')
    async def start():
        await ingester.initialize(dsn)
        assert ingester.is_ready()

    @app.on_event('shutdown')
    async def stop():
        await ingester.close()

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
        for headers, payload in ((auth(), doc()), (auth('F_B'), doc()), (auth('PLATFORM', True), doc(public=True))):
            assert client.post('/api/food-kb/ingest', json=payload, headers=headers).json()['success']
        rows = asyncio.run(read('SELECT id, factory_id, is_active FROM food_knowledge_documents ORDER BY id'))
        assert [row['factory_id'] for row in rows] == ['F_A', 'F_B', None]
        asyncio.run(execute("INSERT INTO food_knowledge_documents (title, content, category, parent_doc_id, factory_id) VALUES ('mixed', 'content', 'process', 2, 'F_A')"))
        for doc_id in (2, 3):
            assert client.post('/api/food-kb/deprecate', json={'document_id': doc_id}, headers=auth()).status_code == 403
        assert asyncio.run(read('SELECT is_active FROM food_knowledge_documents WHERE id = 4'))[0]['is_active']
        assert client.post('/api/food-kb/deprecate', json={'document_id': 2}, headers=auth('F_B')).json()['success']
        assert asyncio.run(read('SELECT is_active FROM food_knowledge_documents WHERE id = 4'))[0]['is_active']
        assert client.post('/api/food-kb/deprecate', json={'document_id': 1}, headers=auth()).json()['success']
        audit = asyncio.run(read("SELECT action, document_id FROM food_knowledge_audit_log WHERE action = 'DEPRECATE' ORDER BY id"))
        assert [(r['action'], r['document_id']) for r in audit] == [('DEPRECATE', 2), ('DEPRECATE', 1)]
        assert client.post('/api/food-kb/ingest', json=doc(), headers=auth()).json()['success']
        asyncio.run(execute("ALTER TABLE food_knowledge_audit_log ADD CONSTRAINT reject_test_reason CHECK (reason <> 'reject-audit')"))
        denied = client.post('/api/food-kb/deprecate', json={'document_id': 5, 'reason': 'reject-audit'}, headers=auth())
        assert denied.status_code == 403
        assert asyncio.run(read('SELECT is_active FROM food_knowledge_documents WHERE id = 5'))[0]['is_active']
        assert len(asyncio.run(read("SELECT id FROM food_knowledge_audit_log WHERE action = 'DEPRECATE'"))) == 2
