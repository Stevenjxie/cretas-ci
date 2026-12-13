import json
import time
import asyncio

import jwt
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import JWTAuthMiddleware
from food_kb.api import knowledge
from food_kb.services.document_ingester import DocumentIngester

SECRET = 'test-secret-for-food-knowledge-base-ownership'


class Connection:
    def __init__(self):
        self.rows = {}
        self.audit = []

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        pass

    def transaction(self):
        return self

    async def fetchval(self, sql, *args):
        if 'INSERT INTO food_knowledge_documents' in sql:
            columns = sql.split('(', 1)[1].split(')', 1)[0]
            row = dict(zip([c.strip() for c in columns.split(',')], args))
            row['metadata'] = json.loads(row['metadata'])
            row['id'] = len(self.rows) + 1
            row['is_active'] = True
            self.rows[row['id']] = row
            return row['id']
        raise AssertionError(sql)

    async def execute(self, sql, *args):
        if 'UPDATE food_knowledge_documents' in sql:
            doc_id = args[0]
            owner = args[1] if len(args) > 1 else None
            row_guard = 'AND factory_id IS NOT DISTINCT FROM $2' in sql
            target_guard = 'target.factory_id IS NOT DISTINCT FROM $2' in sql
            target = self.rows.get(doc_id)
            count = 0
            for row in self.rows.values():
                allowed = (not row_guard or row.get('factory_id') == owner) and (not target_guard or (target is not None and target.get('factory_id') == owner))
                if (row['id'] == doc_id or row['parent_doc_id'] == doc_id) and allowed:
                    row['is_active'] = False
                    count += 1
            return f'UPDATE {count}'
        self.audit.append(args)
        return 'INSERT 0 1'

    def acquire(self):
        return self


@pytest.fixture
def context(monkeypatch):
    conn = Connection()
    ingester = DocumentIngester()
    ingester._pool = conn
    ingester._ready = True
    monkeypatch.setattr(knowledge, 'get_document_ingester', lambda: ingester)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    app.include_router(knowledge.router, prefix='/api/food-kb')
    return TestClient(app), conn


def auth(factory='F_A', platform=False, **extra):
    claims = {'factoryId': factory, 'userId': 1, 'exp': int(time.time()) + 600}
    if platform:
        claims['actorType'] = 'PLATFORM_ADMIN'
        claims['role'] = 'platform_admin'
    claims.update(extra)
    return {'Authorization': 'Bearer ' + jwt.encode(claims, SECRET, algorithm='HS256')}


def doc(**kwargs):
    return {'title': 'test', 'content': 'a sufficiently long document', 'category': 'process', **kwargs}


def test_pause_also_blocks_manual_rebuild(monkeypatch):
    from food_kb.services.manual_ingester import ingest_all
    monkeypatch.setenv('FOOD_KB_WRITES_ENABLED', 'false')
    with pytest.raises(RuntimeError, match='disabled'):
        asyncio.run(ingest_all())


def test_factory_ownership_and_forgery(context):
    client, conn = context
    for payload in (doc(), doc(factory_id='F_B', metadata={'factory_id': 'F_B'})):
        response = client.post('/api/food-kb/ingest', json=payload, headers=auth())
        assert response.status_code == 200 and response.json()['success']
    assert [r['factory_id'] for r in conn.rows.values()] == ['F_A', 'F_A']
    assert all(r['metadata'].get('factory_id') != 'F_B' for r in conn.rows.values())


def test_public_requires_platform(context):
    client, conn = context
    response = client.post('/api/food-kb/ingest', json=doc(public=True), headers=auth())
    assert response.status_code == 403
    response = client.post('/api/food-kb/ingest', json=doc(public=True), headers=auth('PLATFORM', True))
    assert response.status_code == 200 and response.json()['success']
    assert next(iter(conn.rows.values()))['factory_id'] is None


def test_deprecate_only_owned(context):
    client, conn = context
    for headers, payload in ((auth(), doc()), (auth('F_B'), doc()), (auth('PLATFORM', True), doc(public=True))):
        assert client.post('/api/food-kb/ingest', json=payload, headers=headers).json()['success']
    for doc_id in (2, 3):
        response = client.post('/api/food-kb/deprecate', json={'document_id': doc_id}, headers=auth())
        assert response.status_code == 403
        assert conn.rows[doc_id]['is_active']
    response = client.post('/api/food-kb/deprecate', json={'document_id': 1}, headers=auth())
    assert response.status_code == 200 and response.json()['success']
    assert not conn.rows[1]['is_active']


def test_batch_and_auth_fail_closed(context):
    client, conn = context
    batch = {'documents': [doc(factory_id='F_B', metadata={'nested': {'factoryId': 'F_B'}}), doc()]}
    assert client.post('/api/food-kb/ingest-batch', json=batch).status_code == 401
    response = client.post('/api/food-kb/ingest-batch', json=batch, headers=auth())
    assert response.status_code == 200 and response.json()['success']
    assert all(row['factory_id'] == 'F_A' for row in conn.rows.values())
    assert conn.rows[1]['metadata']['nested'] == {}
    bad_batch = {'documents': [doc(), doc(public=True)]}
    assert client.post('/api/food-kb/ingest-batch', json=bad_batch, headers=auth()).status_code == 403
    assert len(conn.rows) == 2


def test_invalid_platform_actor_and_public_null(context):
    client, conn = context
    assert client.post('/api/food-kb/ingest', json=doc(factory_id=None), headers=auth()).status_code == 403
    assert client.post('/api/food-kb/ingest', json=doc(public=True), headers=auth('PLATFORM')).status_code == 401
    assert not conn.rows


def test_internal_secret_identity_and_spoofed_headers(context, monkeypatch):
    client, conn = context
    monkeypatch.setenv('INTERNAL_API_SECRET', 'local-internal-test-secret')
    headers = {'X-Factory-Id': 'F_B'}
    assert client.post('/api/food-kb/ingest', json=doc(), headers=headers).status_code == 401
    assert client.post('/api/food-kb/ingest', json=doc(), headers={**headers, 'X-Internal-Secret': 'incorrect'}).status_code == 401
    response = client.post('/api/food-kb/ingest', json=doc(factory_id='F_A'), headers={**headers, 'X-Internal-Secret': 'local-internal-test-secret'})
    assert response.json()['success'] and conn.rows[1]['factory_id'] == 'F_B'
    assert client.post('/api/food-kb/ingest', json=doc(public=True), headers={**headers, 'X-Internal-Secret': 'local-internal-test-secret'}).status_code == 403


def test_invalid_view_credentials_still_require_authentication(context):
    client, conn = context
    for headers in (
        auth('PLATFORM', True, viewReadOnly=True, exp=int(time.time()) - 60),
        auth('PLATFORM', True, viewReadOnly=True, type='refresh'),
        {'Authorization': 'Bearer ' + jwt.encode(
            {'viewReadOnly': True}, 'wrong-key-for-food-knowledge-base-ownership', algorithm='HS256')},
    ):
        assert client.post('/api/food-kb/ingest', json=doc(public=True), headers=headers).status_code == 401
    assert not conn.rows and not conn.audit


@pytest.mark.parametrize('extra', [
    {'platformFactoryView': True, 'viewFactoryId': 'F_A', 'viewReadOnly': True},
    {'viewReadOnly': False},
    {'role': 'auditor'},
])
def test_platform_view_and_auditor_cannot_write(context, extra):
    client, conn = context
    admin = auth('PLATFORM', True)
    assert client.post('/api/food-kb/ingest', json=doc(public=True), headers=admin).json()['success']
    audit_before = list(conn.audit)
    headers = auth('PLATFORM', True, **extra)
    for path, payload in (('ingest', doc(public=True)), ('ingest-batch', {'documents': [doc(public=True)]}), ('deprecate', {'document_id': 1})):
        assert client.post('/api/food-kb/' + path, json=payload, headers=headers).status_code == 403
    assert conn.rows[1]['is_active'] and conn.audit == audit_before
    assert client.post('/api/food-kb/deprecate', json={'document_id': 1}, headers=admin).json()['success']
    assert not conn.rows[1]['is_active']
