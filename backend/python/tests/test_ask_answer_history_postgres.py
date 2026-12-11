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
from smartbi.services import ask_answer_history as history_service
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

# B335-FA: a factory-analysis answer as the writer saw it (FactoryAnalysisChat).
FA_ANSWER = {
    "role": "assistant",
    "source": "factory-analysis",
    "content": "本月销售额 ¥12,345，鸡排贡献 8800。",
    "timestamp": "2026-12-12T08:00:00.000Z",
    "cacheToken": "fa-tok-1",
    "factoryAnswer": {
        "status": "answered",
        "recommendations": [{
            "id": "sales.product", "title": "产品销售额", "unit": "元",
            "chart": {"chartType": "bar", "echartsOption": {"series": [{"type": "bar", "data": [8800, 3545]}]}},
            "kpis": [{"label": "销售额", "value": 12345}],
            "findings": ["鸡排销售额 8800 元"],
            "tableData": [{"产品": "鸡排", "销售额": 8800}],
        }],
        "facts": [{"id": "f1", "label": "销售额", "value": 12345, "unit": "元", "source": "业务数据"}],
        "metadata": {"source": "business", "sourceLabel": "业务数据", "periodLabel": "2026年12月",
                     "period": {"label": "2026年12月", "year": 2026, "periodType": "month_range",
                                "startMonth": 12, "endMonth": 12},
                     "selectedIds": ["sales.product"]},
        "scopeKey": "[\"scope\"]",
        "limitations": [], "sourceErrors": [], "followUps": ["按周看"], "clarification": False,
    },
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

        # True = allowed, False = denied, None = lookup failed (timeout / 5xx / unknown).
        grants = {"SALES_OR_FINANCE": True, "PURCHASE": True}

        async def price_grant(_request, spec):
            return grants[spec]

        monkeypatch.setattr(history_api, "get_pg_pool", test_pool)
        monkeypatch.setattr(insight_price_visibility, "insight_price_grant_for_spec", price_grant)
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


async def count(root, schema, where="true"):
    return await root.fetchval(f'SELECT count(*) FROM "{schema}".smart_bi_ask_answer_history WHERE {where}')


@pytest.mark.asyncio
async def test_unknown_price_permission_returns_503_and_stores_nothing(env):
    client, _pool, grants, root, schema = env
    table = f'"{schema}".smart_bi_ask_answer_history'
    for unknown in ("SALES_OR_FINANCE", "PURCHASE"):
        grants.update({"SALES_OR_FINANCE": True, "PURCHASE": True, unknown: None})
        assert (await save(client, "a-1", ANSWER, 2)).status_code == 503
        assert await count(root, schema) == 0
        assert (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).status_code == 404
    # Positive control: the same request is stored once the lookup answers.
    grants.update({"SALES_OR_FINANCE": True, "PURCHASE": True})
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    assert await count(root, schema) == 1
    # An unknown lookup on a later re-save does not touch the stored row either.
    grants["PURCHASE"] = None
    assert (await save(client, "a-1", {**ANSWER, "content": "replaced"}, 2)).status_code == 503
    row = await root.fetchrow(f"SELECT payload->>'content' AS content, price_specs FROM {table}")
    assert row["content"] == ANSWER["content"]
    assert sorted(row["price_specs"]) == ["PURCHASE", "SALES_OR_FINANCE"]


@pytest.mark.asyncio
async def test_denied_price_permission_is_stored_with_empty_specs(env):
    client, _pool, grants, root, schema = env
    grants.update({"SALES_OR_FINANCE": False, "PURCHASE": False})
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    assert await count(root, schema) == 1
    assert await root.fetchval(f'SELECT price_specs FROM "{schema}".smart_bi_ask_answer_history') == []


@pytest.mark.asyncio
async def test_unknown_price_permission_on_read_masks_strongly(env):
    client, _pool, grants, _root, _schema = env
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    grants["SALES_OR_FINANCE"] = None
    data = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]
    answer = data["messages"][0]
    assert data["priceMasked"] is True and "charts" not in answer
    for leaked in ("12,345", "67890", "8800"):
        assert leaked not in str(answer)


@pytest.mark.asyncio
async def test_feedback_on_masked_read_back_keeps_the_original_answer(env):
    client, _pool, grants, root, schema = env
    table = f'"{schema}".smart_bi_ask_answer_history'
    assert (await save(client, "a-1", ANSWER, 2)).status_code == 200
    grants["SALES_OR_FINANCE"] = False
    masked = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"][0]
    assert masked["priceMasked"] is True and "8800" not in masked["content"]
    # The page records "not helpful" on the masked message and writes back what it holds.
    response = await save(client, "a-1", {**masked, "feedbackValue": -1}, 2)
    assert response.status_code == 200 and response.json()["feedbackOnly"] is True
    stored = await root.fetchrow(
        f"SELECT payload->>'content' AS content, payload->>'feedbackValue' AS feedback,"
        f" payload ? 'charts' AS charts, price_specs FROM {table}")
    assert stored["content"] == ANSWER["content"] and stored["charts"] is True
    assert stored["feedback"] == "-1"
    assert sorted(stored["price_specs"]) == ["PURCHASE", "SALES_OR_FINANCE"]
    # Clearing the feedback removes the field and still leaves the answer alone.
    cleared = {key: value for key, value in masked.items() if key != "feedbackValue"}
    assert (await save(client, "a-1", cleared, 2)).status_code == 200
    assert await root.fetchval(f"SELECT payload ? 'feedbackValue' FROM {table}") is False
    assert await root.fetchval(f"SELECT payload->>'content' FROM {table}") == ANSWER["content"]
    # A masked write for a message that was never stored creates nothing.
    assert (await save(client, "a-9", masked, 3)).status_code == 404
    assert await count(root, schema) == 1

    grants["SALES_OR_FINANCE"] = True
    restored = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"][0]
    assert restored["content"] == ANSWER["content"] and restored["charts"] == ANSWER["charts"]


@pytest.mark.asyncio
async def test_expired_rows_are_not_read_and_session_keeps_newest_60(env):
    client, _pool, _grants, root, schema = env
    table = f'"{schema}".smart_bi_ask_answer_history'
    for seq in range(62):
        assert (await save(client, f"m-{seq}", {"role": "user", "content": f"q{seq}"}, seq)).status_code == 200
    assert await count(root, schema) == 60
    assert await root.fetchval(f"SELECT min(seq) FROM {table}") == 2

    await root.execute(f"UPDATE {table} SET expires_at = now() - INTERVAL '1 minute' WHERE seq < 60")
    messages = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"]
    assert [m["id"] for m in messages] == ["m-60", "m-61"]
    await root.execute(f"UPDATE {table} SET expires_at = now() - INTERVAL '1 minute'")
    assert (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).status_code == 404


class _Rollback(Exception):
    pass


@pytest.mark.asyncio
async def test_pruner_deletes_expired_rows_only_and_platform_scope_cannot_reach_live_rows(env):
    client, pool, _grants, root, schema = env
    table = f'"{schema}".smart_bi_ask_answer_history'
    for factory in (FACTORY, OTHER):
        for message_id in ("old", "live"):
            assert (await save(client, message_id, ANSWER, 1, factory=factory)).status_code == 200
    await root.execute(f"UPDATE {table} SET expires_at = now() - INTERVAL '1 minute' WHERE message_id = 'old'")
    assert await count(root, schema) == 4

    scope = ("SELECT set_config('app.factory_id', $1, true),"
             " set_config('app.smartbi_platform_scope', $2, true)")
    all_rows = "SELECT factory_id, message_id FROM smart_bi_ask_answer_history ORDER BY 1, 2"
    async with pool.acquire() as connection:
        # Platform scope: expired rows only, for reading, deleting and updating alike.
        with pytest.raises(_Rollback):
            async with connection.transaction():
                await connection.execute(scope, "__platform__", "on")
                seen = [(r["factory_id"], r["message_id"]) for r in await connection.fetch(all_rows)]
                assert seen == [(FACTORY, "old"), (OTHER, "old")]
                assert await connection.execute("DELETE FROM smart_bi_ask_answer_history") == "DELETE 2"
                raise _Rollback()
        with pytest.raises(asyncpg.InsufficientPrivilegeError):
            async with connection.transaction():
                await connection.execute(scope, "__platform__", "on")
                await connection.execute(
                    "UPDATE smart_bi_ask_answer_history SET expires_at = now() + INTERVAL '1 day'")
        with pytest.raises(asyncpg.InsufficientPrivilegeError):
            async with connection.transaction():
                await connection.execute(scope, "__platform__", "on")
                await connection.execute(
                    "INSERT INTO smart_bi_ask_answer_history (factory_id, user_id, session_id, message_id, seq, payload)"
                    " VALUES ($1, 19, $2, 'x', 0, '{}'::jsonb)", FACTORY, SESSION)
        # The platform id without the scope flag, and the other sentinels, see nothing at all.
        for factory_guc, flag in (("__platform__", "off"), ("__platform__", ""), ("PLATFORM", "on"),
                                  ("__internal__", "on"), ("", "on")):
            async with connection.transaction():
                await connection.execute(scope, factory_guc, flag)
                assert await connection.fetch(all_rows) == []
        # A factory never sees or deletes another factory's rows, expired or not.
        with pytest.raises(_Rollback):
            async with connection.transaction():
                await connection.execute(scope, OTHER, "on")
                seen = [(r["factory_id"], r["message_id"]) for r in await connection.fetch(all_rows)]
                assert seen == [(OTHER, "live"), (OTHER, "old")]
                assert await connection.execute("DELETE FROM smart_bi_ask_answer_history") == "DELETE 2"
                raise _Rollback()
    assert await count(root, schema) == 4  # nothing above was committed

    assert await history_service.prune_expired(pool) == 2
    left = await root.fetch(f"SELECT factory_id, message_id FROM {table} ORDER BY 1, 2")
    assert [(r["factory_id"], r["message_id"]) for r in left] == [(FACTORY, "live"), (OTHER, "live")]
    assert await history_service.prune_expired(pool) == 0
    # The owner still reads the live answer.
    owner = (await client.get(f"{PREFIX}/{SESSION}", headers=headers())).json()["data"]["messages"]
    assert [m["id"] for m in owner] == ["live"]


# ---- B335-FA: factory-analysis answers (factoryAnswer) ----

async def read_one(client, **auth):
    data = (await client.get(f"{PREFIX}/{SESSION}", headers=headers(**auth))).json()["data"]
    return data, data["messages"][-1]


@pytest.mark.asyncio
async def test_factory_answer_reads_back_as_written_under_same_permission(env):
    client, _pool, grants, root, schema = env
    question = {"role": "user", "content": "本月销售额", "source": "factory-analysis",
                "factoryAnswer": FA_ANSWER["factoryAnswer"]}
    assert (await save(client, "u-1", question, 1)).status_code == 200
    assert (await save(client, "a-1", FA_ANSWER, 2)).status_code == 200
    assert await root.fetchval(
        f"""SELECT count(*) FROM "{schema}".smart_bi_ask_answer_history WHERE payload ? 'factoryAnswer'""") == 1
    data, answer = await read_one(client)
    assert data["priceMasked"] is False and "priceMasked" not in answer
    assert answer["factoryAnswer"] == FA_ANSWER["factoryAnswer"] and answer["content"] == FA_ANSWER["content"]
    assert "factoryAnswer" not in data["messages"][0]  # the question never carries it
    # More permission than at write time (written with none, read with both): still as is.
    grants.update({"SALES_OR_FINANCE": False, "PURCHASE": False})
    assert (await save(client, "a-2", FA_ANSWER, 3)).status_code == 200
    grants.update({"SALES_OR_FINANCE": True, "PURCHASE": True})
    _data, answer = await read_one(client)
    assert answer["id"] == "a-2" and answer["factoryAnswer"] == FA_ANSWER["factoryAnswer"]
    # Written with none, read with none: light mode keeps the (already masked) structure.
    grants.update({"SALES_OR_FINANCE": False, "PURCHASE": False})
    _data, answer = await read_one(client)
    assert answer["factoryAnswer"] == FA_ANSWER["factoryAnswer"] and "factoryAnswerRemoved" not in answer


@pytest.mark.asyncio
async def test_factory_answer_removed_whole_after_any_price_permission_is_revoked(env):
    client, _pool, grants, _root, _schema = env
    assert (await save(client, "a-1", FA_ANSWER, 2)).status_code == 200
    for revoked in ({"SALES_OR_FINANCE": False}, {"PURCHASE": False}, {"SALES_OR_FINANCE": None}):
        grants.update({"SALES_OR_FINANCE": True, "PURCHASE": True, **revoked})
        data, answer = await read_one(client)
        assert data["priceMasked"] is True and answer["priceMasked"] is True, revoked
        assert "factoryAnswer" not in answer and answer["factoryAnswerRemoved"] is True, revoked
        for leaked in ("12,345", "12345", "8800", "3545"):
            assert leaked not in str(answer), (revoked, leaked)
    # Permission restored: the original structure is back (nothing was overwritten).
    grants.update({"SALES_OR_FINANCE": True, "PURCHASE": True})
    _data, answer = await read_one(client)
    assert answer["factoryAnswer"] == FA_ANSWER["factoryAnswer"] and "factoryAnswerRemoved" not in answer


@pytest.mark.asyncio
async def test_factory_answer_other_user_or_factory_reads_nothing(env):
    client, pool, _grants, _root, _schema = env
    assert (await save(client, "a-1", FA_ANSWER, 2)).status_code == 200
    assert (await client.get(f"{PREFIX}/{SESSION}", headers=headers(user=20))).status_code == 404
    assert (await client.get(f"{PREFIX}/{SESSION}", headers=headers(factory=OTHER))).status_code == 404
    async with pool.acquire() as connection:
        for guc in (OTHER, "", None):
            async with connection.transaction():
                if guc is not None:
                    await connection.execute("SELECT set_config('app.factory_id', $1, true)", guc)
                assert await connection.fetchval(
                    "SELECT count(*) FROM smart_bi_ask_answer_history WHERE payload ? 'factoryAnswer'") == 0
        async with connection.transaction():
            await connection.execute("SELECT set_config('app.factory_id', $1, true)", FACTORY)
            assert await connection.fetchval(
                "SELECT count(*) FROM smart_bi_ask_answer_history WHERE payload ? 'factoryAnswer'") == 1


@pytest.mark.asyncio
async def test_factory_answer_resave_under_lower_permission_cannot_launder_the_tier(env):
    client, _pool, grants, root, schema = env
    assert (await save(client, "a-1", FA_ANSWER, 2)).status_code == 200
    grants["PURCHASE"] = False
    # A full (non-masked) re-save of the same message id while the permission is lower.
    assert (await save(client, "a-1", {**FA_ANSWER, "feedbackValue": -1}, 2)).status_code == 200
    stored = await root.fetchval(f'SELECT price_specs FROM "{schema}".smart_bi_ask_answer_history')
    assert sorted(stored) == ["PURCHASE", "SALES_OR_FINANCE"]
    _data, answer = await read_one(client)
    assert "factoryAnswer" not in answer and answer["factoryAnswerRemoved"] is True
    assert "8800" not in str(answer)
    # Writing back the masked read-back only updates feedback; the stored structure survives.
    response = await save(client, "a-1", {**answer, "feedbackValue": 1}, 2)
    assert response.status_code == 200 and response.json()["feedbackOnly"] is True
    assert await root.fetchval(
        f"""SELECT payload ? 'factoryAnswer' FROM "{schema}".smart_bi_ask_answer_history""") is True


@pytest.mark.asyncio
async def test_factory_answer_over_size_cap_stores_text_only(env):
    client, _pool, _grants, root, schema = env
    big = {**FA_ANSWER["factoryAnswer"],
           "limitations": ["汇" * (history_service.MAX_FACTORY_ANSWER_BYTES // 3 + 10)]}
    assert (await save(client, "a-1", {**FA_ANSWER, "factoryAnswer": big}, 2)).status_code == 200
    row = await root.fetchrow(
        f"""SELECT payload ? 'factoryAnswer' AS has_fa, payload->>'content' AS content
            FROM "{schema}".smart_bi_ask_answer_history""")
    assert row["has_fa"] is False and row["content"] == FA_ANSWER["content"]
    _data, answer = await read_one(client)
    assert "factoryAnswer" not in answer and answer["content"] == FA_ANSWER["content"]
