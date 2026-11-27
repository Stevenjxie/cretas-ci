"""Actual PostgreSQL migrations, API writes, tenant RLS and meter idempotency."""
import asyncio
import os
from pathlib import Path
from unittest.mock import AsyncMock
from urllib.parse import urlsplit, urlunsplit
from uuid import uuid4

import asyncpg
from fastapi.responses import StreamingResponse
from httpx import ASGITransport, AsyncClient
import pytest
import pytest_asyncio

from common import factory_secrecy, llm_metrics
from common.ai_level_context import LevelTurn, level_evidence, note_cache_hit
from smartbi.api import ai_levels as settings_api
from smartbi.services import ai_levels
from smartbi.tenant_ctx import set_pg_connection_tenant
from tests.test_ai_level_contract import FACTORY, OTHER, app_with_auth, auth_headers, catalog

DSN = os.getenv("SMARTBI_PG_DSN")
PYTHON = Path(__file__).resolve().parents[1]
JAVA_USAGE = (PYTHON.parent / "java/cretas-api/src/main/resources/db/flyway/"
              "V20260418_02__smart_bi_llm_usage.sql")
MIGRATIONS = PYTHON / "smartbi/database/migrations"
LEVELS = MIGRATIONS / "V20261125_02__ai_capability_levels.sql"
PER_TURN = MIGRATIONS / "V20261126_01__ai_usage_per_turn.sql"
PREFIX = "/api/smartbi/ai-levels"


def rendered_migration(role, schema):
    return (LEVELS.read_text(encoding="utf-8").replace("TO smartbi_user", f'TO "{role}"')
            .replace("public.smart_bi_ai_level_factory", f'"{schema}".smart_bi_ai_level_factory'))


@pytest_asyncio.fixture
async def postgres(monkeypatch):
    if not DSN:
        pytest.skip("requires scripts/ci/run-with-test-postgres.sh")
    url = urlsplit(DSN)
    assert url.hostname in {"127.0.0.1", "localhost", "::1"}
    assert url.path.endswith("_test")
    root = await asyncpg.connect(DSN)
    schema = "level_" + uuid4().hex
    role = "level_app_" + uuid4().hex
    password = uuid4().hex
    pool = None
    try:
        server_version = await root.fetchval("SHOW server_version_num")
        assert int(server_version) >= 130000
        await root.execute(f'CREATE ROLE "{role}" LOGIN PASSWORD \'{password}\'')
        await root.execute(f'CREATE SCHEMA "{schema}"; GRANT USAGE ON SCHEMA "{schema}" TO "{role}"')
        await root.execute(f'SET search_path TO "{schema}", public')
        await root.execute(JAVA_USAGE.read_text(encoding="utf-8"))
        await root.execute("CREATE TABLE factories (id VARCHAR(50) PRIMARY KEY)")
        await root.execute("INSERT INTO factories VALUES ($1), ($2)", FACTORY, OTHER)
        await root.execute("INSERT INTO smart_bi_llm_usage (provider, model) VALUES ('existing', 'old')")
        rls = (MIGRATIONS / "V20260502_04__rls_sister_sweep_20_tables.sql").read_text("utf-8")
        usage_rls = rls.split("-- smart_bi_llm_usage (LLM call history)\n", 1)[1].split("\n-- =====", 1)[0]
        await root.execute(usage_rls)
        await root.execute((MIGRATIONS / "V20260515_01__llm_usage_allow_internal_sentinel.sql").read_text("utf-8"))
        await root.execute(f'GRANT SELECT, INSERT ON smart_bi_llm_usage TO "{role}"; '
                           f'GRANT USAGE ON smart_bi_llm_usage_id_seq TO "{role}"; '
                           f'GRANT SELECT ON factories TO "{role}"')
        sql = rendered_migration(role, schema)
        # Reapplying is harmless and historical usage is still readable.
        for _ in range(2):
            async with root.transaction():
                await root.execute(sql)
        for _ in range(2):
            async with root.transaction():
                await root.execute(PER_TURN.read_text(encoding="utf-8").replace("TO smartbi_user", f'TO "{role}"'))
        row = await root.fetchrow("SELECT turn_id, attempt_id FROM smart_bi_llm_usage WHERE provider='existing'")
        assert tuple(row) == (None, None)
        assert await root.fetchval("SELECT count(*) FROM smart_bi_ai_level_factory") == 0
        assert await root.fetchval("SELECT jsonb_array_length(config->'levels') FROM smart_bi_ai_level_catalog") == 3

        async def setup(connection):
            await connection.execute(f'SET search_path TO "{schema}", public')
            await set_pg_connection_tenant(connection)

        host = f"[{url.hostname}]" if ":" in url.hostname else url.hostname
        netloc = f"{role}:{password}@{host}" + (f":{url.port}" if url.port else "")
        pool = await asyncpg.create_pool(urlunsplit(url._replace(netloc=netloc)), setup=setup, min_size=1, max_size=4)

        async def test_pool():
            return pool

        monkeypatch.setattr(settings_api, "get_pg_pool", test_pool)
        monkeypatch.setattr(settings_api, "get_cretas_pool", test_pool)
        monkeypatch.setattr(ai_levels, "get_pg_pool", test_pool)
        yield root, pool
    finally:
        if pool is not None:
            await pool.close()
        await root.execute(f'DROP SCHEMA IF EXISTS "{schema}" CASCADE')
        await root.execute(f'DROP ROLE IF EXISTS "{role}"')
        await root.close()


@pytest.mark.asyncio
async def test_policy_http_roles_and_real_pg_tenant_boundary(postgres):
    root, pool = postgres
    app = app_with_auth()
    app.include_router(settings_api.router)
    platform = auth_headers("PLATFORM", "super_admin")
    super_admin = auth_headers(FACTORY, "factory_super_admin")
    operator = auth_headers()
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://policy") as client:
        assert (await client.put(f"{PREFIX}/catalog", headers=operator, json=catalog().model_dump())).status_code == 403
        assert (await client.put(f"{PREFIX}/catalog", headers=platform, json=catalog().model_dump())).status_code == 200
        removal = catalog().model_copy(update={"levels": catalog().levels[:2]})
        assert (await client.put(f"{PREFIX}/catalog", headers=platform, json=removal.model_dump())).status_code == 409
        assert (await client.put(f"{PREFIX}/factories/{FACTORY}", headers=platform,
                                 json={"default_level": "basic", "max_level": "standard"})).status_code == 200
        default = {"default_level": "standard"}
        assert (await client.put(f"{PREFIX}/factories/{OTHER}/default", headers=super_admin, json=default)).status_code == 403
        assert (await client.put(f"{PREFIX}/factories/{FACTORY}/default", headers=operator, json=default)).status_code == 403
        assert (await client.put(f"{PREFIX}/factories/{FACTORY}/default", headers=super_admin,
                                 json={"default_level": "advanced"})).status_code == 422
        assert await root.fetchval("SELECT default_level FROM smart_bi_ai_level_factory WHERE factory_id = $1", FACTORY) == "basic"
        assert (await client.put(f"{PREFIX}/factories/{FACTORY}/default", headers=super_admin, json=default)).status_code == 200
        assert await root.fetchval("SELECT default_level FROM smart_bi_ai_level_factory WHERE factory_id = $1", FACTORY) == "standard"

        async with pool.acquire() as connection, connection.transaction():
            await connection.execute("SELECT set_config('app.factory_id', $1, true)", OTHER)
            assert await connection.fetchval("SELECT COUNT(*) FROM smart_bi_ai_level_factory") == 0
            assert [row["factory_id"] for row in await connection.fetch(
                "SELECT factory_id FROM smartbi_ai_level_enrollments()")] == [FACTORY]
            with pytest.raises(asyncpg.InsufficientPrivilegeError):
                await connection.execute("INSERT INTO smart_bi_ai_level_factory VALUES ($1, 'advanced','advanced')", FACTORY)
        assert (await client.delete(f"{PREFIX}/factories/{FACTORY}", headers=platform)).status_code == 200
        assert await root.fetchval("SELECT COUNT(*) FROM smart_bi_ai_level_factory") == 0


@pytest.mark.asyncio
async def test_duplicate_turn_and_attempt_writes_are_idempotent_in_real_pg(postgres, monkeypatch):
    root, pool = postgres
    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    turn = LevelTurn(uuid4(), FACTORY, "upload", "advanced", "basic", "legacy", "invalid_level",
                     cache_hit=True, failed=True)
    llm_metrics.record_level_turn(turn, 200)
    summary = queue.get_nowait()
    attempt = {**summary, "provider": "fixture", "model": "fixture", "total_tokens": 17,
               "attempt_id": uuid4(), "cache_hit": False}
    legacy = {"provider": "legacy", "model": "fixture", "input_tokens": 0, "output_tokens": 0, "total_tokens": 0}

    async def retry():
        async with pool.acquire() as connection:
            await llm_metrics.write_usage_batch(connection, [summary, attempt])

    async with pool.acquire() as connection:
        await llm_metrics.write_usage_batch(connection, [legacy, summary, attempt])
    await asyncio.gather(retry(), retry(), retry())
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute("SELECT set_config('app.factory_id', $1, true)", FACTORY)
        with pytest.raises(asyncpg.InsufficientPrivilegeError):
            await connection.execute(
                "UPDATE smart_bi_llm_usage SET status_code=201 WHERE attempt_id=$1", attempt["attempt_id"],
            )
    rows = await root.fetch("SELECT attempt_id, usage_failed, cache_hit, total_tokens FROM smart_bi_llm_usage "
                            "WHERE turn_id=$1 ORDER BY cache_hit DESC", turn.id)
    assert [tuple(row) for row in rows] == [(summary["attempt_id"], True, True, 0),
                                          (attempt["attempt_id"], True, False, 17)]
    assert await root.fetchval("SELECT count(*) FROM smart_bi_llm_usage WHERE provider='legacy' AND factory_id IS NULL") == 1


@pytest.mark.asyncio
async def test_decision_upload_and_stream_retry_meter_one_real_turn(postgres, monkeypatch):
    root, pool = postgres
    await root.execute("UPDATE smart_bi_ai_level_catalog SET config=$1", catalog().model_dump_json())
    await root.execute("INSERT INTO smart_bi_ai_level_factory VALUES ($1, 'standard', 'basic')", FACTORY)
    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    monkeypatch.setenv("INTERNAL_API_SECRET", "fixture-matcher-secret")

    async def public_policy(_):
        return {}

    monkeypatch.setattr(factory_secrecy, "_read", public_policy)
    snapshot = ai_levels.EnrollmentSnapshot()
    await snapshot.refresh()
    assert snapshot.factories == {FACTORY}
    app = app_with_auth(snapshot)

    @app.post("/api/ai/intent/match")
    async def decision():
        assert level_evidence()["scene"] == "decision"
        return {"success": True, "data": {"bestMatch": {"intentCode": "UPLOAD_ANALYSIS"}}}

    @app.post("/api/chat/general-analysis")
    async def post():
        assert level_evidence()["scene"] == "upload"
        return {"success": False, "data": level_evidence()}

    @app.post("/api/chat/general-analysis-stream")
    async def stream():
        async def events():
            assert level_evidence()["actualLevel"] in {"basic", "standard"}
            note_cache_hit()
            yield 'event: done\ndata: {"success":true}\n\n'
        return StreamingResponse(events(), media_type="text/event-stream")

    async def meter(factory):
        async with pool.acquire() as connection, connection.transaction():
            await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory)
            return {row["turn_id"]: (row["request_attempts"], row["failed"]) for row in await connection.fetch(
                "SELECT turn_id, request_attempts, failed FROM smart_bi_ai_level_turns",
            )}

    headers = auth_headers(**{"X-AI-Level": "advanced", "X-AI-Client-Turn-Id": str(uuid4())})
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://policy") as client:
        response = await client.post("/api/ai/intent/match", headers={
            "X-Internal-Secret": "fixture-matcher-secret", "X-Factory-Id": FACTORY, "X-User-Id": "19",
            "X-AI-Level": headers["X-AI-Level"], "X-AI-Client-Turn-Id": headers["X-AI-Client-Turn-Id"],
        })
        assert response.status_code == 200
        headers["X-AI-Turn-Id"] = response.headers["X-AI-Turn-Id"]
        response = await client.post("/api/chat/general-analysis", headers=headers)
        assert response.status_code == 200
        decided, first = queue.get_nowait(), queue.get_nowait()
        async with pool.acquire() as connection:
            await llm_metrics.write_usage_batch(connection, [decided, first])
        first_round = await meter(FACTORY)
        assert len(first_round) == 1
        assert first_round == {decided["turn_id"]: (2, True)}
        # A stream interrupted before the response ticket was delivered can still retry.
        first_ticket = headers.pop("X-AI-Turn-Id")
        resumed = await client.post("/api/chat/general-analysis-stream", headers=headers)
        assert resumed.status_code == 200 and first_ticket in resumed.text
        headers["X-AI-Level"] = "standard"
        assert (await client.post("/api/chat/general-analysis-stream", headers=headers)).status_code == 200
        headers["X-AI-Client-Turn-Id"] = str(uuid4())
        headers["X-AI-Turn-Id"] = first_ticket
        assert (await client.post("/api/chat/general-analysis-stream", headers=headers)).status_code == 200
    retry, switched, new = queue.get_nowait(), queue.get_nowait(), queue.get_nowait()
    assert first["turn_id"] == retry["turn_id"]
    assert switched["turn_id"] == first["turn_id"] != new["turn_id"]
    assert first["usage_failed"] is True and retry["usage_failed"] is False
    async with pool.acquire() as connection:
        await llm_metrics.write_usage_batch(connection, [retry, first, retry, switched, new])

    assert await meter(FACTORY) == {decided["turn_id"]: (4, False), new["turn_id"]: (1, False)}
    assert await meter(OTHER) == {}
    assert await meter("__internal__") == {}

    async def turns(factory):
        async with pool.acquire() as connection, connection.transaction():
            await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory)
            return [tuple(row) for row in await connection.fetch(
                """SELECT actual_level, failed, cache_hit, request_attempts
                   FROM smart_bi_ai_level_turn_breakdown
                   WHERE turn_id=$1 AND ai_scene='upload' ORDER BY actual_level""", first["turn_id"],
            )]

    assert await turns(FACTORY) == [("basic", False, True, 2), ("standard", False, True, 1)]
    # The view must stay behind the usage table's RLS without PG15 security_invoker.
    assert await turns(OTHER) == []
    assert "security_invoker" not in LEVELS.read_text(encoding="utf-8").split("CREATE OR REPLACE VIEW", 1)[1]


@pytest.mark.asyncio
async def test_materialized_reports_share_nonempty_facts_across_levels(postgres, monkeypatch):
    from smartbi.api import gold_reads, materialized_analytics
    from smartbi.services.materialized_analytics import persistence
    from smartbi.services.materialized_analytics.templates.base import TemplateResult
    from smartbi.tenant_ctx import reset_factory_id, set_factory_id
    from smartbi_compat.tenant import TenantType

    root, pool = postgres
    await root.execute(
        """CREATE TABLE smart_bi_pg_excel_uploads (
               id bigint PRIMARY KEY, factory_id text, file_name text, created_at timestamp DEFAULT now());
           CREATE TABLE smart_bi_pg_analysis_results (
               upload_id bigint REFERENCES smart_bi_pg_excel_uploads(id),
               factory_id text, analysis_type text, analysis_result jsonb,
               chart_configs jsonb, kpi_values jsonb, insights jsonb, domain text,
               template_code text, schema_version integer, created_at timestamp);
           CREATE UNIQUE INDEX ON smart_bi_pg_analysis_results (upload_id, template_code)
               WHERE template_code IS NOT NULL;"""
    )
    role = await pool.fetchval("SELECT current_user")
    await root.execute(f'GRANT SELECT, INSERT, UPDATE, DELETE ON smart_bi_pg_analysis_results TO "{role}"; '
                       f'GRANT SELECT ON smart_bi_pg_excel_uploads TO "{role}"')
    await root.execute("INSERT INTO smart_bi_pg_excel_uploads (id, factory_id, file_name) "
                       "VALUES (73, $1, 'fixture.xlsx'), (74, $1, 'historical.xlsx'), (75, $1, 'new.xlsx')", FACTORY)
    report = TemplateResult("top_n_by_dim", "产量排名", {"rows": [{"units": 42}]},
                            chart_config={"series": [{"data": [42]}]}, kpis={"total_units": 42},
                            insight_text="规则说明", llm_insight="旧模型说明")
    snapshot = ai_levels.EnrollmentSnapshot()
    monkeypatch.setattr(ai_levels, "enrollments", snapshot)
    for module in (gold_reads, materialized_analytics):
        monkeypatch.setattr(module, "get_pg_pool", AsyncMock(return_value=pool))
        monkeypatch.setattr(module, "can_view_insight_prices", AsyncMock(return_value=True))
    monkeypatch.setattr(persistence, "materialization_tenant_type", AsyncMock(return_value=TenantType.FACTORY))
    monkeypatch.setattr(factory_secrecy, "_read", AsyncMock(return_value={}))

    await root.execute("UPDATE smart_bi_ai_level_catalog SET config=$1", catalog().model_dump_json())
    app = app_with_auth(snapshot)
    app.include_router(gold_reads.router, prefix="/api/smartbi")
    app.include_router(materialized_analytics.router, prefix="/api/smartbi")

    @app.post("/api/ai/intent/match")
    async def decision_level():
        return level_evidence()

    token = set_factory_id(FACTORY)
    try:
        for upload in (73, 74):
            assert await persistence.save_materialization_results(pool, upload, FACTORY, "unknown", [report], 2) == 1
        await root.execute("UPDATE smart_bi_pg_analysis_results SET analysis_result = analysis_result - 'rule_insight' "
                           "WHERE upload_id = 74")
        before = {}
        gold = "/api/smartbi/gold/analysis-results"
        cached = "/api/smartbi/analytics/cached"
        headers = auth_headers(role="factory_super_admin")
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://reports") as client:
            for level in (None, "basic", "standard"):
                if level:
                    await root.execute("INSERT INTO smart_bi_ai_level_factory VALUES ($1, 'standard', $2) "
                                       "ON CONFLICT (factory_id) DO UPDATE SET default_level=EXCLUDED.default_level",
                                       FACTORY, level)
                await snapshot.refresh()
                assert snapshot.factories == ({FACTORY} if level else set())
                resolved = await client.post("/api/ai/intent/match", headers=headers)
                assert resolved.status_code == 200
                assert (resolved.json() or {}).get("actualLevel") == level
                for upload in (73, 74):
                    expected_text = report.llm_insight if level is None else report.insight_text if upload == 73 else None
                    for url in (f"{gold}?upload_id={upload}", f"{gold}?upload_id={upload}&template_code={report.code}",
                                f"{cached}/{upload}"):
                        response = await client.get(url, headers=headers)
                        assert response.status_code == 200 and "x-ai-turn-id" not in response.headers
                        body = response.json()
                        if url.startswith(cached):
                            assert body["cached"] and body["count"] == 1
                            item, = body["results"]
                            assert item.pop("insight_text") == expected_text
                            assert item["data"] == report.data and item["kpis"] == report.kpis
                        else:
                            assert len(body["items"]) == 1, (level, url, body)
                            item, = body["items"]
                            assert item.pop("insights") == ([expected_text] if expected_text else [])
                            assert item["analysis_result"] == {"title": report.title, "data": report.data}
                            assert item["chart_configs"] == [report.chart_config] and item["kpi_values"] == report.kpis
                        assert item == before.setdefault(url, item)
            assert (await client.get(f"{cached}/73", headers=auth_headers(OTHER))).status_code == 403
            denied = await client.get(f"{gold}?upload_id=73", headers=auth_headers(OTHER))
            assert denied.status_code == 200 and denied.json()["items"] == []
        assert await persistence.save_materialization_results(pool, 75, FACTORY, "unknown", [report], 2) == 1
        assert await root.fetchval("SELECT insights->>0 FROM smart_bi_pg_analysis_results WHERE upload_id=75") == report.insight_text
    finally:
        reset_factory_id(token)


@pytest.mark.asyncio
async def test_migration_lock_timeout_and_owner_restore_after_rollback(postgres):
    root, pool = postgres
    schema = await root.fetchval("SELECT current_schema()")
    role = await pool.fetchval("SELECT current_user")
    reader = await asyncpg.connect(DSN)
    try:
        async with reader.transaction():
            await reader.execute(f'LOCK TABLE "{schema}".smart_bi_llm_usage IN ACCESS SHARE MODE')
            with pytest.raises(asyncpg.LockNotAvailableError):
                async with root.transaction():
                    await asyncio.wait_for(root.execute(rendered_migration(role, schema)), timeout=5)
    finally:
        await reader.close()

    rollback = (MIGRATIONS.parent / "rollback/AI-LEVELS-S1.sql").read_text(encoding="utf-8")
    tier_rollback = (MIGRATIONS.parent / "rollback/AI-TIER-PREREQ-1126.sql").read_text(encoding="utf-8")
    reader = await asyncpg.connect(DSN)
    try:
        async with reader.transaction():
            await reader.fetchval(f'SELECT count(*) FROM "{schema}".smart_bi_ai_level_turn_breakdown')
            with pytest.raises(asyncpg.LockNotAvailableError):
                await root.execute(tier_rollback)
            await root.execute("ROLLBACK")
            assert await root.fetchval("SELECT count(*) FROM smart_bi_ai_level_turns") == 0
    finally:
        await reader.close()
    await root.execute(tier_rollback)
    assert await root.fetchval("SELECT to_regclass('smart_bi_ai_level_turn_breakdown')") is None
    assert await root.fetchval("SELECT count(*) FROM smart_bi_ai_level_turns WHERE ai_scene='upload'") == 0
    await root.execute(rollback.replace("FROM smartbi_user", f'FROM "{role}"'))
    assert await root.fetchval("SELECT to_regprocedure('smartbi_ai_level_enrollments()')") is None
    async with pool.acquire() as conn:
        await llm_metrics.write_usage_batch(conn, [{
            "provider": "old-worker", "model": "fixture", "input_tokens": 0, "output_tokens": 0, "total_tokens": 0,
        }])
    assert await root.fetchval("SELECT count(*) FROM smart_bi_llm_usage") == 2
    async with root.transaction():
        await root.execute(rendered_migration(role, schema))
    assert await pool.fetch("SELECT factory_id FROM smartbi_ai_level_enrollments()") == []
