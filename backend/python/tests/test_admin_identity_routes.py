"""Authorization contracts for the Python admin routes."""
from __future__ import annotations

import os
import re
import secrets
import sqlite3
import time
from contextlib import asynccontextmanager, closing
from pathlib import Path
from unittest.mock import AsyncMock, Mock
from urllib.parse import urlparse

import asyncpg
import httpx
import jwt
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import _platform_telemetry, llm_egress_audit_admin, llm_fallback_admin, llm_usage_admin, rfm
from smartbi_compat.api import config_thresholds

SECRET = "test-only-admin-identity-route-signing-key"
INTERNAL = "test-only-route-service-identity"
THRESHOLDS = "/api/mobile/smartbi-config/thresholds"
USAGE = "/api/smartbi/admin/llm-usage"
EGRESS = "/api/smartbi/admin/llm-egress"
FALLBACK = "/api/smartbi/admin/fallback-log"
OWN, OTHER = "FACTORY_A", "FACTORY_B"
BODY = {"thresholdType": "SALES", "metricCode": "EDITED"}


def bearer(role, factory, **extra):
    claims = {"userId": 7, "role": role, "exp": int(time.time()) + 3600, **extra}
    if factory is not None:
        claims["factoryId"] = factory
    return {"Authorization": "Bearer " + jwt.encode(claims, SECRET, algorithm="HS256")}


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL)
    app = FastAPI()
    app.include_router(config_thresholds.router)
    app.include_router(llm_usage_admin.router, prefix=USAGE)
    app.include_router(llm_egress_audit_admin.router, prefix=EGRESS)
    app.include_router(llm_fallback_admin.router, prefix=FALLBACK)
    app.include_router(rfm.router, prefix="/api/smartbi")
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    return TestClient(app)


class ThresholdStore:
    """Run threshold SQL on a local in-memory store with portable casts."""

    def __init__(self, conn):
        self.conn = conn
        conn.row_factory = sqlite3.Row
        conn.create_function("NOW", 0, lambda: "2026-01-01 00:00:00")
        conn.execute(
            """CREATE TABLE smart_bi_alert_thresholds (
                   id TEXT PRIMARY KEY, threshold_type TEXT, metric_code TEXT,
                   warning_value NUMERIC, critical_value NUMERIC, comparison_operator TEXT,
                   unit TEXT, description TEXT, factory_id TEXT, is_active BOOLEAN,
                   created_at TIMESTAMP, updated_at TIMESTAMP, deleted_at TIMESTAMP
               )"""
        )
        conn.executemany(
            "INSERT INTO smart_bi_alert_thresholds (id, threshold_type, factory_id, is_active) "
            "VALUES (?, ?, ?, true)",
            [("own", "SALES", OWN), ("other", "SALES", OTHER), ("system", "FINANCE", None)],
        )

    @asynccontextmanager
    async def acquire(self):
        yield self

    def _query(self, sql, args):
        portable = re.sub(r"(\$\d+)::text", r"CAST(\1 AS TEXT)", sql)
        return self.conn.execute(portable, {str(i): arg for i, arg in enumerate(args, 1)})

    async def fetch(self, sql, *args):
        return self._query(sql, args).fetchall()

    async def fetchrow(self, sql, *args):
        return self._query(sql, args).fetchone()

    def snapshot(self):
        return [tuple(row) for row in self.conn.execute("SELECT * FROM smart_bi_alert_thresholds ORDER BY id")]


@pytest.fixture
def thresholds(monkeypatch):
    with closing(sqlite3.connect(":memory:", check_same_thread=False, detect_types=sqlite3.PARSE_DECLTYPES)) as conn:
        store = ThresholdStore(conn)
        pool = AsyncMock(return_value=store)
        monkeypatch.setattr(config_thresholds, "_get_pool", pool)
        yield store, pool


IDENTITIES = [
    pytest.param(bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN"), "platform", id="web-platform"),
    pytest.param(bearer("platform_admin", "PLATFORM"), "platform", id="legacy-platform"),
    pytest.param(bearer("factory_super_admin", OWN), "own", id="own-admin"),
    pytest.param(bearer("viewer", OWN), "viewer", id="own-viewer"),
    pytest.param(bearer("factory_super_admin", OTHER), "other", id="other-admin"),
    pytest.param(bearer("platform_admin", None), "no-factory", id="no-factory"),
    pytest.param({}, "anonymous", id="anonymous"),
]


@pytest.mark.parametrize("headers, identity", IDENTITIES)
@pytest.mark.parametrize("method, suffix", [
    ("GET", ""), ("POST", ""), ("PUT", "/own"), ("DELETE", "/own"), ("POST", "/reload"),
])
def test_threshold_authorization_matrix(client, thresholds, headers, identity, method, suffix):
    store, pool = thresholds
    before = store.snapshot()
    options = {"json": BODY} if method in ("POST", "PUT") and suffix != "/reload" else {}
    response = client.request(method, THRESHOLDS + suffix, headers=headers, **options)
    if identity in {"no-factory", "anonymous"} or (identity == "viewer" and method != "GET"):
        assert response.status_code == (401 if identity == "anonymous" else 403)
        pool.assert_not_awaited()
    elif identity == "other" and method in {"PUT", "DELETE"}:
        assert response.status_code == 404
    else:
        assert response.status_code == 200, response.text
        data = response.json()["data"]
        if method == "GET":
            ids = {
                "platform": {"own", "other", "system"},
                "own": {"own", "system"},
                "viewer": {"own", "system"},
                "other": {"other", "system"},
            }
            assert {row["id"] for row in data} == ids[identity]
        elif suffix == "/reload":
            assert data["operationType"] == "RELOAD"
        elif method == "DELETE":
            assert data["affectedCount"] == 1
            assert store.snapshot() != before
            return
        else:
            assert data["data"]["factoryId"] == {"platform": None, "own": OWN, "other": OTHER}[identity]
            assert store.snapshot() != before
            return
    assert store.snapshot() == before


@pytest.mark.parametrize("row_id", ["other", "system", "absent"])
@pytest.mark.parametrize("method", ["PUT", "DELETE"])
def test_threshold_edits_require_row_ownership(client, thresholds, row_id, method):
    store, _ = thresholds
    before = store.snapshot()
    options = {"json": BODY} if method == "PUT" else {}
    response = client.request(method, f"{THRESHOLDS}/{row_id}", headers=bearer("permission_admin", OWN), **options)
    assert response.status_code == 404
    assert response.json()["detail"] == "Threshold not found"
    assert store.snapshot() == before


def test_filtered_thresholds_include_only_visible_rows(client, thresholds):
    response = client.get(THRESHOLDS, headers=bearer("viewer", OWN), params={"type": "SALES"})
    assert response.status_code == 200
    assert [row["id"] for row in response.json()["data"]] == ["own"]


@pytest.mark.parametrize("method, suffix", [("POST", ""), ("PUT", "/own")])
def test_threshold_writes_reject_a_mismatched_factory(client, thresholds, method, suffix):
    store, pool = thresholds
    before = store.snapshot()
    response = client.request(
        method, THRESHOLDS + suffix, headers=bearer("permission_admin", OWN), json={**BODY, "factoryId": OTHER},
    )
    assert response.status_code == 403 and OTHER not in response.text
    pool.assert_not_awaited()
    assert store.snapshot() == before


def test_platform_can_manage_system_thresholds(client, thresholds):
    headers = bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN")
    path = f"{THRESHOLDS}/system"
    updated = client.put(path, headers=headers, json=BODY)
    assert updated.status_code == 200 and updated.json()["data"]["data"]["factoryId"] is None
    assert client.delete(path, headers=headers).status_code == 200
    response = client.get(THRESHOLDS, headers=headers)
    assert {row["id"] for row in response.json()["data"]} == {"own", "other"}


@pytest.mark.parametrize("headers, identity", [
    *(item for item in IDENTITIES if item.id != "legacy-platform"),
    pytest.param(bearer("platform_admin", "PLATFORM"), "own", id="legacy-platform-denied"),
    pytest.param(bearer("platform_admin", OWN), "own", id="factory-role-alias"),
    pytest.param(bearer("factory_super_admin", "PLATFORM"), "own", id="platform-tenant-without-role"),
    pytest.param(bearer("auditor", "PLATFORM", actorType="PLATFORM_ADMIN"), "own", id="platform-auditor"),
    pytest.param({"X-Internal-Secret": INTERNAL}, "internal", id="service"),
])
@pytest.mark.parametrize("suffix", [
    "/summary", "/by-model", "/by-caller", "/recent", "/hourly",
    "/by-factory", "/by-factory-model", "/by-provider-account",
])
def test_usage_authorization_matrix(client, monkeypatch, headers, identity, suffix):
    fetch = AsyncMock(return_value=[])
    monkeypatch.setattr(llm_usage_admin, "_fetch", fetch)
    response = client.get(USAGE + suffix, headers=headers)
    if identity == "platform":
        assert response.status_code == 200
        assert fetch.await_count == (2 if suffix == "/summary" else 1)
    else:
        assert response.status_code == (401 if identity == "anonymous" else 403)
        fetch.assert_not_awaited()


@pytest.fixture
def telemetry_store(monkeypatch):
    conn = Mock(
        fetch=AsyncMock(return_value=[]),
        fetchrow=AsyncMock(return_value={"total": 3}),
        execute=AsyncMock(return_value="UPDATE 1"),
    )

    @asynccontextmanager
    async def acquire():
        yield conn

    @asynccontextmanager
    async def transaction(*, readonly):
        assert readonly is True
        yield

    conn.transaction = Mock(side_effect=transaction)
    pool = AsyncMock(return_value=Mock(acquire=acquire))
    monkeypatch.setattr(_platform_telemetry, "get_pg_pool", pool)
    monkeypatch.setattr(llm_fallback_admin, "get_pg_pool", pool)
    return pool, conn


@pytest.mark.parametrize("headers, identity", [
    *(item for item in IDENTITIES if item.id != "legacy-platform"),
    pytest.param(bearer("platform_admin", "PLATFORM"), "own", id="legacy-platform-denied"),
    pytest.param({"X-Internal-Secret": INTERNAL, "X-Factory-Id": OWN}, "internal", id="service"),
])
@pytest.mark.parametrize("path, expected_reads", [
    (EGRESS + "/summary", 1),
    (EGRESS + "/recent", 1),
    (EGRESS + "/by-factory", 1),
    (EGRESS + "/export.csv", 1),
    (FALLBACK + "/stats", 2),
    (FALLBACK + "/recent", 1),
    (FALLBACK + "/by-similarity?query=example", 1),
])
def test_platform_telemetry_reads(client, monkeypatch, telemetry_store, headers, identity, path, expected_reads):
    pool, conn = telemetry_store
    embed = AsyncMock(return_value=[0.5])
    monkeypatch.setattr(llm_fallback_admin, "get_embedding", embed)
    response = client.get(path, headers=headers)
    if identity == "platform":
        assert response.status_code == 200
        pool.assert_awaited_once()
        conn.transaction.assert_called_once_with(readonly=True)
        conn.execute.assert_awaited_once_with(
            "SELECT set_config('app.factory_id', $1, true), set_config('app.smartbi_platform_scope', 'on', true)",
            "__platform__",
        )
        assert conn.fetch.await_count + conn.fetchrow.await_count == expected_reads
        assert embed.await_count == int("by-similarity" in path)
        if path.endswith("export.csv"):
            assert response.headers["content-type"].startswith("text/csv")
    else:
        assert response.status_code == (401 if identity == "anonymous" else 403)
        assert OTHER not in response.text
        pool.assert_not_awaited()
        embed.assert_not_awaited()


@pytest.mark.parametrize("headers, status", [
    pytest.param(bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN"), 403, id="platform"),
    pytest.param(bearer("factory_super_admin", OWN), 200, id="factory-admin"),
    pytest.param(bearer("viewer", OWN), 200, id="viewer"),
    pytest.param(bearer("viewer", None), 401, id="factory-required"),
    pytest.param(bearer("viewer", " "), 403, id="blank-factory"),
    pytest.param({}, 401, id="anonymous"),
    pytest.param({"X-Internal-Secret": INTERNAL}, 401, id="unscoped-service"),
    pytest.param({"X-Internal-Secret": INTERNAL, "X-Factory-Id": OWN}, 200, id="scoped-service"),
])
def test_feedback_requires_a_factory(client, telemetry_store, headers, status):
    pool, conn = telemetry_store
    response = client.post(FALLBACK + "/42/feedback", headers=headers, json={"value": 1, "comment": "helpful"})
    assert response.status_code == status
    if status == 200:
        assert response.json() == {"ok": True, "log_id": 42, "value": 1}
        conn.execute.assert_awaited_once()
        sql, *params = conn.execute.await_args.args
        assert "WHERE id = $3 AND factory_id = $4" in sql
        assert params == [1, "helpful", 42, OWN]
    else:
        pool.assert_not_awaited()
        conn.execute.assert_not_awaited()


@pytest.mark.parametrize("factory", [[], {"name": OWN}, 0, False])
def test_invalid_factory_claim_returns_bad_request(client, monkeypatch, factory):
    fetch = AsyncMock(return_value=[])
    monkeypatch.setattr(llm_usage_admin, "_fetch", fetch)
    response = client.get(USAGE + "/summary", headers=bearer("platform_admin", factory))
    assert response.status_code == 400
    assert response.json()["code"] == "INVALID_FACTORY_ID"
    fetch.assert_not_awaited()


def _telemetry_policy(migration: str, table: str, policy: str) -> str:
    migrations = Path(__file__).resolve().parents[1] / "smartbi" / "database" / "migrations"
    source = (migrations / migration).read_text(encoding="utf-8")
    match = re.search(rf"CREATE POLICY {policy} ON {table} FOR .+?;", source, re.S)
    assert match, (migration, table, policy)
    return match[0]


@pytest.mark.asyncio
async def test_telemetry_read_scope_and_feedback_under_postgres_rls(client, monkeypatch):
    dsn = os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        pytest.skip("requires the disposable PostgreSQL from run-with-test-postgres.sh")
    target = urlparse(dsn)
    assert target.hostname == "127.0.0.1" and target.path == "/cretas_workflow_verify_test"
    schema = f"telemetry_{secrets.token_hex(5)}"
    role = f"{schema}_app"
    fallback = "smart_bi_llm_fallback_log"
    usage = "smart_bi_llm_usage"
    egress = "smart_bi_llm_egress_audit"

    admin = await asyncpg.connect(dsn)
    try:
        await admin.execute(f"CREATE SCHEMA {schema}; SET search_path TO {schema}")
        await admin.execute(f"CREATE ROLE {role} LOGIN NOSUPERUSER NOBYPASSRLS")
        await admin.execute(f"""
            CREATE TABLE {fallback} (
                id integer PRIMARY KEY, query text, factory_id text, upload_id integer,
                answer text, user_feedback integer, feedback_comment text,
                total_wall_ms integer, created_at timestamptz DEFAULT now()
            );
            CREATE TABLE {usage} (
                ts timestamptz DEFAULT now(), provider text NOT NULL, model text, caller text,
                input_tokens integer, output_tokens integer, total_tokens integer,
                latency_ms integer, status_code integer, factory_id text, error_snippet text
            );
            CREATE TABLE {egress} (
                created_at timestamptz DEFAULT now(), call_site text, slot text,
                provider text, model text, factory_id text, sanitized boolean,
                redacted_count integer, redacted_fields text[], data_window text,
                prompt_chars integer, prompt_sha256 text, status_code integer
            );
            GRANT USAGE ON SCHEMA {schema} TO {role};
            GRANT SELECT ON {fallback}, {usage}, {egress} TO {role};
            GRANT UPDATE ON {fallback} TO {role};
            ALTER TABLE {fallback} ENABLE ROW LEVEL SECURITY;
            ALTER TABLE {fallback} FORCE ROW LEVEL SECURITY;
            ALTER TABLE {usage} ENABLE ROW LEVEL SECURITY;
            ALTER TABLE {usage} FORCE ROW LEVEL SECURITY;
            ALTER TABLE {egress} ENABLE ROW LEVEL SECURITY;
        """)
        migrations = Path(__file__).resolve().parents[1] / "smartbi" / "database" / "migrations"
        revised = next(migrations.glob("V20261211_01__*.sql")).read_text(encoding="utf-8")
        scoped = revised.split("$$")[1]
        for migration, table, policy in [
            ("V20260502_03__rls_uploads_analyses_fallback.sql", fallback, "tenant_select"),
            ("V20260502_03__rls_uploads_analyses_fallback.sql", fallback, "tenant_update"),
            ("V20260502_04__rls_sister_sweep_20_tables.sql", usage, "tenant_select"),
            ("V20260531_01__create_llm_egress_audit.sql", egress, "tenant_select_egress"),
        ]:
            await admin.execute(_telemetry_policy(migration, table, policy))
            new_check = f" WITH CHECK ({scoped})" if policy == "tenant_update" else ""
            await admin.execute(f"ALTER POLICY {policy} ON {table} USING ({scoped}){new_check}")
        await admin.executemany(f"INSERT INTO {fallback} (id, factory_id) VALUES ($1, $2)", [
            (1, OWN), (2, OTHER), (3, None),
        ])
        await admin.execute(f"""
            INSERT INTO {usage} (factory_id, provider)
            VALUES ($1, 'fixture-provider'), ($2, 'fixture-provider'),
                   ($1, '__turn__'), ($2, '__request__')
        """, OWN, OTHER)
        with pytest.raises(asyncpg.NotNullViolationError):
            await admin.execute(f"INSERT INTO {usage} (factory_id, provider) VALUES ($1, NULL)", OWN)
        await admin.execute(f"INSERT INTO {egress} (factory_id) VALUES ($1), ($2)", OWN, OTHER)

        from smartbi.tenant_ctx import set_pg_connection_tenant

        async def setup(conn):
            await conn.execute(f"SET search_path TO {schema}")
            await set_pg_connection_tenant(conn)

        observed_scopes = []
        async with asyncpg.create_pool(dsn, user=role, setup=setup, min_size=1, max_size=1) as pool:
            @asynccontextmanager
            async def acquire():
                async with pool.acquire() as conn:
                    previous_scope = await conn.fetchval("SHOW app.factory_id")
                    assert await conn.fetchval("SELECT current_user") == role
                    yield conn
                    assert await conn.fetchval("SHOW app.factory_id") == previous_scope
                    observed_scopes.append(previous_scope)

            get_pool = AsyncMock(return_value=Mock(acquire=acquire))
            monkeypatch.setattr(_platform_telemetry, "get_pg_pool", get_pool)
            monkeypatch.setattr(llm_fallback_admin, "get_pg_pool", get_pool)
            transport = httpx.ASGITransport(app=client.app)
            async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
                platform = bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN")
                viewer = bearer("viewer", OWN)
                for prefix in (USAGE, EGRESS, FALLBACK):
                    response = await api.get(prefix + "/recent", headers=platform)
                    assert response.status_code == 200
                    rows = response.json()
                    if prefix == FALLBACK:
                        rows = rows["rows"]
                    assert {row["factory_id"] for row in rows if row["factory_id"]} == {OWN, OTHER}
                    if prefix == USAGE:
                        assert len(rows) == 2 and {row["provider"] for row in rows} == {"fixture-provider"}

                    pools_before = get_pool.await_count
                    denied = await api.get(prefix + "/recent", headers=viewer)
                    assert denied.status_code == 403 and OTHER not in denied.text
                    assert get_pool.await_count == pools_before

                feedback = {"value": -1, "comment": "needs more detail"}
                accepted = await api.post(FALLBACK + "/1/feedback", headers=viewer, json=feedback)
                assert accepted.status_code == 200
                for log_id in (2, 3, 4):
                    refused = await api.post(f"{FALLBACK}/{log_id}/feedback", headers=viewer, json=feedback)
                    assert refused.status_code == 404 and OTHER not in refused.text

        assert observed_scopes == ["__platform__"] * 3 + [OWN] * 4
        stored = await admin.fetch(f"SELECT user_feedback, feedback_comment FROM {fallback} ORDER BY id")
        assert [tuple(row) for row in stored] == [(-1, "needs more detail"), (None, None), (None, None)]
    finally:
        await admin.execute(f"DROP SCHEMA IF EXISTS {schema} CASCADE; DROP ROLE IF EXISTS {role}")
        await admin.close()


def test_rfm_keeps_factory_bound_roles_local(client, monkeypatch):
    monkeypatch.setattr(
        "smartbi.services.insight_price_visibility.can_view_insight_prices", AsyncMock(return_value=False),
    )
    monkeypatch.setattr(rfm, "_get_db_connection", object)
    compute = Mock(side_effect=lambda conn, factory: {"factory": factory})
    monkeypatch.setattr(rfm, "_compute_rfm_from_db", compute)
    path = "/api/smartbi/rfm-analysis"

    factory_headers = bearer("platform_admin", OWN)
    own = client.get(path, headers=factory_headers)
    assert own.status_code == 200 and own.json()["factory"] == OWN
    denied = client.get(path, headers=factory_headers, params={"factoryId": OTHER})
    assert denied.status_code == 403 and OTHER not in denied.text
    assert compute.call_count == 1

    platform_headers = bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN")
    result = client.get(path, headers=platform_headers, params={"factoryId": OTHER})
    assert result.status_code == 200 and result.json() == {"factory": OTHER}
