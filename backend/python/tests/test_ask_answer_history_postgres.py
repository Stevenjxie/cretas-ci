"""B335: real PostgreSQL write -> read back, cross-identity 0 rows, price re-mask on read.

Runs under scripts/ci/run-with-test-postgres.sh (SMARTBI_PG_DSN). The app connects
as a fresh non-owner role so FORCE ROW LEVEL SECURITY applies to it.
"""
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
from urllib.parse import urlsplit, urlunsplit
from uuid import uuid4

import asyncpg
import jwt
import pytest
import pytest_asyncio
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import ask_answer_history as history_api
from smartbi.services import insight_price_visibility

DSN = os.getenv("SMARTBI_PG_DSN")
SECRET = "ask-history-fixture-signing-secret-longer-than-32"
MIGRATION = (Path(__file__).resolve().parents[1] / "smartbi/database/migrations"
             / "V20261211_41__smart_bi_ask_answer_history.sql")
FACTORY, OTHER = "HIST_TEST_1", "HIST_TEST_2"
SESSION = "5f0c2a8e-1111-4c1d-9a55-0123456789ab"
PREFIX = "/api/smartbi/ask-history"

ANSWER = {
    "role": "assistant",
    "content": "上周销售额 ¥12,345，合计 67890。\n\n| 产品 | 销售额 | 产量 |\n|---|---|---|\n| 鸡排 | 8800 | 120 |",
    "timestamp": "2026-12-11T08:00:00.000Z",
    "charts": [{"type": "bar", "title": "销售额", "option": {"series": [{"data": [8800]}]}}],
    "table": {"columns": ["产品", "销售额", "产量"], "data": [{"产品": "鸡排", "销售额": 8800, "产量": 120}]},
    "cacheToken": "tok-1",
    "feedbackValue": 1,
    "loading": False,
    "analysisRequest": {"secret": "not stored"},
}


def headers(factory=FACTORY, user=19):
    claims = {"factoryId": factory, "role": "factory_super_admin", "userId": user, "sub": f"hist-{user}",
              "exp": datetime.now(timezone.utc) + timedelta(minutes=3)}
    return {"Authorization": f"Bearer {jwt.encode(claims, SECRET, algorithm='HS256')}"}


@pytest_asyncio.fixture
async def env(monkeypatch):
    if not DSN:
        pytest.skip("requires scripts/ci/run-with-test-postgres.sh")
    url = urlsplit(DSN)
    assert url.hostname in {"127.0.0.1", "localhost", "::1"}
    assert url.path.endswith("_test")
    root = await asyncpg.connect(DSN)
    schema, role, password = "hist_" + uuid4().hex, "hist_app_" + uuid4().hex, uuid4().hex
    pool = None
    try:
        await root.execute(f'CREATE ROLE "{role}" LOGIN PASSWORD \'{password}\'')
        await root.execute(f'CREATE SCHEMA "{schema}"; GRANT USAGE ON SCHEMA "{schema}" TO "{role}"')
        await root.execute(f'SET search_path TO "{schema}"')
        sql = MIGRATION.read_text(encoding="utf-8").replace("TO smartbi_user", f'TO "{role}"')
        for _ in range(2):  # forward migration is re-runnable
            async with root.transaction():
                await root.execute(sql)

        async def setup(connection):
            await connection.execute(f'SET search_path TO "{schema}"')

        host = f"[{url.hostname}]" if ":" in url.hostname else url.hostname
        netloc = f"{role}:{password}@{host}" + (f":{url.port}" if url.port else "")
        pool = await asyncpg.create_pool(urlunsplit(url._replace(netloc=netloc)), setup=setup,
                                         min_size=1, max_size=3)

        async def test_pool():
            return pool

        grants = {"SALES_OR_FINANCE": True, "PURCHASE": True}

        async def price_check(_request, spec):
            return grants[spec]

        monkeypatch.setattr(history_api, "get_pg_pool", test_pool)
        monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices_for_spec", price_check)
        app = FastAPI()
        app.include_router(history_api.router)
        app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            yield client, pool, grants, root, schema
    finally:
        if pool is not None:
            await pool.close()
        await root.execute(f'DROP SCHEMA IF EXISTS "{schema}" CASCADE')
        await root.execute(f'DROP ROLE IF EXISTS "{role}"')
        await root.close()


async def save(client, message_id, message, seq, **auth):
    return await client.put(f"{PREFIX}/{SESSION}/messages/{message_id}",
                            json={"seq": seq, "message": message}, headers=headers(**auth))


@pytest.mark.asyncio
async def test_write_then_read_back_same_owner(env):
    client, _pool, _grants, root, schema = env
    question = {"role": "user", "content": "上周销售额多少", "timestamp": "2026-12-11T07:59:59.000Z"}
    assert (await save(client, "u-1", question, 1)).status_code == 200
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    # Feedback change re-saves the same message id: one row, latest state.
    assert (await save(client, "a-1", {**ANSWER, "feedbackValue": -1}, 2)).status_code == 200
    assert await root.fetchval(f'SELECT count(*) FROM "{schema}".smart_bi_ask_answer_history') == 2

    response = await client.get(f"{PREFIX}/{SESSION}", headers=headers())
    assert response.status_code == 200
    data = response.json()["data"]
    assert data["priceMasked"] is False
    assert [m["id"] for m in data["messages"]] == ["u-1", "a-1"]
    answer = data["messages"][1]
    assert answer["content"] == ANSWER["content"]
    assert answer["charts"] == ANSWER["charts"]
    assert answer["table"] == ANSWER["table"]
    assert answer["cacheToken"] == "tok-1" and answer["feedbackValue"] == -1
    assert "analysisRequest" not in answer and "loading" not in answer


@pytest.mark.asyncio
async def test_other_user_or_factory_reads_nothing(env):
    client, pool, _grants, _root, _schema = env
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    assert (await client.get(f"{PREFIX}/{SESSION}", headers=headers(user=20))).status_code == 404
    assert (await client.get(f"{PREFIX}/{SESSION}", headers=headers(factory=OTHER))).status_code == 404
    # Another user writing the same session/message id must not overwrite the owner's row.
    assert (await save(client, "a-1", {**ANSWER, "content": "intruder"}, 2, user=20)).status_code == 200
    owner = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"]
    assert [m["content"] for m in owner] == [ANSWER["content"]]
    intruder = (await client.get(f"{PREFIX}/{SESSION}", headers=headers(user=20))).json()["data"]["messages"]
    assert [m["content"] for m in intruder] == ["intruder"]

    async with pool.acquire() as connection:
        for guc in (OTHER, "", None):
            async with connection.transaction():
                if guc is not None:
                    await connection.execute("SELECT set_config('app.factory_id', $1, true)", guc)
                assert await connection.fetchval("SELECT count(*) FROM smart_bi_ask_answer_history") == 0
        async with connection.transaction():
            await connection.execute("SELECT set_config('app.factory_id', $1, true)", FACTORY)
            assert await connection.fetchval("SELECT count(*) FROM smart_bi_ask_answer_history") == 2
        with pytest.raises(asyncpg.InsufficientPrivilegeError):
            async with connection.transaction():
                await connection.execute("SELECT set_config('app.factory_id', $1, true)", FACTORY)
                await connection.execute(
                    "INSERT INTO smart_bi_ask_answer_history (factory_id, user_id, session_id, message_id, seq, payload)"
                    " VALUES ($1, 19, $2, 'x', 0, '{}'::jsonb)", OTHER, SESSION)


@pytest.mark.asyncio
async def test_revoked_price_permission_masks_stored_amounts_on_read(env):
    client, _pool, grants, root, schema = env
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    stored = await root.fetchval(f'SELECT price_specs FROM "{schema}".smart_bi_ask_answer_history')
    assert sorted(stored) == ["PURCHASE", "SALES_OR_FINANCE"]
    grants["SALES_OR_FINANCE"] = False  # permission revoked after the answer was stored

    data = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]
    answer = data["messages"][0]
    assert data["priceMasked"] is True and answer["priceMasked"] is True
    for leaked in ("12,345", "67890", "8800"):
        assert leaked not in answer["content"]
    assert "| 鸡排 | （已隐藏） | 120 |" in answer["content"]
    assert "charts" not in answer
    assert answer["table"]["data"] == [{"产品": "鸡排", "销售额": "（已隐藏）", "产量": 120}]
    # Re-saving (e.g. a feedback click) cannot launder the stored tier away.
    assert (await save(client, "a-1", {**ANSWER, "feedbackValue": 1}, 2)).status_code == 200
    again = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"][0]
    assert "8800" not in again["content"] and "charts" not in again

    grants["SALES_OR_FINANCE"] = True
    restored = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"][0]
    assert restored["charts"] == ANSWER["charts"] and "8800" in restored["content"]
