"""B655 step 1: the smartbi SQLAlchemy engine sets app.factory_id on every checkout.

Two layers:

* Always-on contracts (run in CI): tenant resolution rules, AST wiring of
  smartbi/database/connection.py, and the JWT middleware's platform scope.
* Real-PostgreSQL contracts (marker ``integration``; opt-in with
  ``SMARTBI_RLS_PG_TEST=1`` plus POSTGRES_HOST/PORT/DB/USER/PASSWORD pointing
  at a LOCAL disposable cluster). POSTGRES_ADMIN_USER/PASSWORD run the full
  SmartBI migration chain in a new database, while POSTGRES_USER exercises
  RLS as a non-superuser, non-BYPASSRLS application role.
"""
from __future__ import annotations

import ast
import hmac
import logging
import os
import time
from unittest.mock import Mock
import uuid
from contextlib import closing, contextmanager
from pathlib import Path

import jwt
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from smartbi import tenant_ctx
from smartbi.tenant_ctx import (
    TenantContextMissingError,
    cross_tenant_scope,
    get_cross_tenant_reason,
    resolve_sqlalchemy_tenant,
)

CONNECTION_PY = Path(__file__).resolve().parents[1] / "smartbi" / "database" / "connection.py"
NON_FACTORY_CONTEXTS = [None, "", "   ", "__internal__", "PLATFORM", "platform"]
FA, FB = "F_RLS_HOOK_A", "F_RLS_HOOK_B"


@contextmanager
def request_tenant(factory_id):
    """Simulate the middleware: set the raw ContextVar for one 'request'."""
    token = tenant_ctx.current_factory_id.set(factory_id)
    try:
        yield
    finally:
        tenant_ctx.current_factory_id.reset(token)


# --------------------------------------------------------------------------
# Always-on contracts
# --------------------------------------------------------------------------

def test_real_factory_resolves_to_itself():
    with request_tenant(FA):
        assert resolve_sqlalchemy_tenant() == FA


@pytest.mark.parametrize("ctx", NON_FACTORY_CONTEXTS)
def test_non_factory_context_without_scope_raises(ctx):
    with request_tenant(ctx):
        with pytest.raises(TenantContextMissingError):
            resolve_sqlalchemy_tenant()


@pytest.mark.parametrize("ctx", NON_FACTORY_CONTEXTS)
def test_non_factory_context_inside_scope_resolves_to_platform_and_logs(ctx, caplog):
    caplog.set_level(logging.INFO, logger="smartbi.tenant_ctx")
    with request_tenant(ctx), cross_tenant_scope("unit-test reason 42"):
        assert resolve_sqlalchemy_tenant() == "__platform__"
    assert any("unit-test reason 42" in r.getMessage() for r in caplog.records)
    assert get_cross_tenant_reason() is None  # scope unwound


def test_real_factory_wins_over_scope():
    with request_tenant(FA), cross_tenant_scope("route-wide wrap"):
        assert resolve_sqlalchemy_tenant() == FA


def test_scope_requires_reason():
    with pytest.raises(ValueError):
        with cross_tenant_scope("  "):
            pass


def _module_assign_call(tree, target_name):
    """Return the Call assigned to ``target_name`` anywhere in the module."""
    found = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Assign) and isinstance(node.value, ast.Call):
            if any(isinstance(t, ast.Name) and t.id == target_name for t in node.targets):
                found.append(node.value)
    return found


def _call_name(call):
    f = call.func
    return f.id if isinstance(f, ast.Name) else getattr(f, "attr", None)


def test_connection_py_wires_hook_into_main_engine_only():
    tree = ast.parse(CONNECTION_PY.read_text(encoding="utf-8"))
    engine_calls = _module_assign_call(tree, "engine")
    assert engine_calls and all(_call_name(c) == "_create_smartbi_engine" for c in engine_calls)
    factory = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == "_create_smartbi_engine")
    assert any(isinstance(n, ast.Call) and _call_name(n) == "install_tenant_guc_hook" for n in ast.walk(factory))
    installer = next(n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == "install_tenant_guc_hook")
    listen = [n for n in ast.walk(installer) if isinstance(n, ast.Call) and _call_name(n) == "listen"]
    assert listen and isinstance(listen[0].args[1], ast.Constant) and listen[0].args[1].value == "checkout"
    # cretas_engine intentionally unhooked (no cretas_db policy reads app.factory_id).
    assert all(_call_name(c) == "create_engine" for c in _module_assign_call(tree, "cretas_engine"))


SECRET = "test-only-b655-tenant-guc-signing-key"


def _bearer(factory, *, key=SECRET, **overrides):
    claims = {"userId": 7, "role": "factory_super_admin", "exp": int(time.time()) + 3600, "factoryId": factory}
    claims.update(overrides)
    return {"Authorization": "Bearer " + jwt.encode(claims, key, algorithm="HS256")}


def _platform_bearer(**overrides):
    claims = {"actorType": "PLATFORM_ADMIN", "role": "super_admin"}
    claims.update(overrides)
    return _bearer("PLATFORM", **claims)


def _view_bearer(target, *, omit_iat=False, **overrides):
    now = int(time.time())
    claims = {"platformFactoryView": True, "viewReadOnly": True, "viewFactoryId": target, "iat": now, "exp": now + 600}
    claims.update(overrides)
    if omit_iat:
        del claims["iat"]
    key = hmac.digest(SECRET.encode("utf-8").ljust(32, b"\x00"),
                      b"cretas-platform-factory-view-v1", "sha256")
    return _platform_bearer(key=key, **claims)


def _probe_client(probe):
    from auth_middleware import JWTAuthMiddleware

    app = FastAPI()
    from client_requirement import wizard_api

    app.add_api_route("/api/smartbi/b655-probe", probe, methods=["GET", "POST"])
    for route in ("gap-analysis", "guide-config"):
        app.add_api_route(f"/api/client-requirement/{route}/{{factory_id}}", probe, methods=["GET", "POST"],
                          dependencies=wizard_api.router.dependencies)
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    return TestClient(app)


@pytest.fixture
def probe_client():
    def probe():  # sync on purpose: runs in the threadpool like the DB routes
        return {"reason": get_cross_tenant_reason(), "factory": tenant_ctx.get_factory_id()}

    return _probe_client(probe)


def test_platform_jwt_runs_inside_logged_cross_tenant_scope(probe_client):
    body = probe_client.get("/api/smartbi/b655-probe", headers=_platform_bearer()).json()
    assert body["factory"] == "PLATFORM"
    assert body["reason"] and "verified platform JWT request /api/smartbi/b655-probe" in body["reason"]


def test_factory_jwt_never_gets_cross_tenant_scope(probe_client):
    body = probe_client.get("/api/smartbi/b655-probe", headers=_bearer(FA)).json()
    assert body == {"reason": None, "factory": FA}


@pytest.mark.parametrize("claims", [{"role": "platform_admin"}, {"actorType": "FACTORY_USER"}, {"actorType": "PLATFORM_ADMIN", "userId": 0}])
def test_platform_claim_without_verified_actor_does_not_enter_scope(probe_client, claims):
    body = probe_client.get("/api/smartbi/b655-probe", headers=_bearer("PLATFORM", **claims)).json()
    assert body == {"reason": None, "factory": "PLATFORM"}


def test_signed_factory_view_requires_an_authorized_named_route(probe_client):
    path = "/api/smartbi/b655-probe"
    assert probe_client.get(path, headers=_view_bearer(FB)).status_code == 403
    for route in ("gap-analysis", "guide-config"):
        response = probe_client.get(f"/api/client-requirement/{route}/{FB}", headers=_view_bearer(FB))
        assert response.json() == {"reason": None, "factory": FB}


@pytest.mark.parametrize(
    ("method", "target", "claims"),
    [("POST", FB, {}), ("GET", FB, {"viewReadOnly": False}), ("GET", FA, {}), ("GET", "PLATFORM", {})],
)
def test_invalid_or_write_factory_view_cannot_use_named_route(probe_client, method, target, claims):
    response = probe_client.request(method, f"/api/client-requirement/gap-analysis/{FB}",
                                    headers=_view_bearer(target, **claims))
    assert response.status_code == 403


@pytest.mark.parametrize("case", ["window", "missing-iat", "role", "length"])
def test_view_claim_validation(probe_client, case):
    target = FB if case != "length" else "F" * 65
    overrides = {
        "window": {"iat": int(time.time()) - 901},
        "missing-iat": {"omit_iat": True},
        "role": {"role": "factory_super_admin"},
        "length": {},
    }[case]
    assert probe_client.get(f"/api/client-requirement/guide-config/{target}",
                            headers=_view_bearer(target, **overrides)).status_code == 403


@pytest.mark.parametrize("marker", [{"platformFactoryView": False}, {"viewReadOnly": True}, {"viewFactoryId": FB}])
def test_plain_key_rejects_every_view_marker(probe_client, marker):
    assert probe_client.get("/api/smartbi/b655-probe", headers=_platform_bearer(**marker)).status_code == 401


def test_view_key_requires_factory_view_marker(probe_client):
    assert probe_client.get("/api/smartbi/b655-probe",
                            headers=_view_bearer(FB, platformFactoryView=False)).status_code == 401


# --------------------------------------------------------------------------
# Always-on: drive the REAL checkout listener through a real SQLAlchemy pool
# with a fake DBAPI connection (B655 review F2/F3). The expected statement is a
# literal here on purpose: reading connection._SET_TENANT_SQL would let a
# misspelt GUC name or is_local=true pass unnoticed.
# --------------------------------------------------------------------------
EXPECTED_SET_SQL = "SELECT set_config('app.factory_id', %s, false), set_config('app.smartbi_platform_scope', %s, false)"


class _FakeCursor:
    def __init__(self, conn):
        self.conn = conn

    def execute(self, sql, params=None):
        self.conn.calls.append(("execute", sql, tuple(params) if params is not None else None))
        # Model PostgreSQL: a session-level set_config inside an open
        # transaction is only kept if that transaction commits.
        if sql == EXPECTED_SET_SQL:
            self.conn.pending_guc = params[0]

    def close(self):
        self.conn.calls.append(("cursor_close",))


class _FakeDbapiConnection:
    def __init__(self):
        self.calls = []
        self.committed_guc = None
        self.pending_guc = None

    def cursor(self):
        return _FakeCursor(self)

    def commit(self):
        self.calls.append(("commit",))
        if self.pending_guc is not None:
            self.committed_guc, self.pending_guc = self.pending_guc, None

    def rollback(self):
        self.calls.append(("rollback",))
        self.pending_guc = None

    def close(self):
        self.calls.append(("close",))

    @property
    def visible_guc(self):
        return self.pending_guc if self.pending_guc is not None else self.committed_guc


@pytest.fixture
def fake_pool():
    """A real QueuePool (size 1) whose checkout listener is installed by the production installer."""
    from sqlalchemy.pool import QueuePool

    from smartbi.database import connection

    raw = _FakeDbapiConnection()
    pool = QueuePool(lambda: raw, pool_size=1, max_overflow=0)
    connection.install_tenant_guc_hook(pool)
    yield pool, raw
    pool.dispose()


def _set_calls(raw):
    return [c for c in raw.calls if c[0] in ("execute", "commit")]


def test_fake_checkout_sets_exact_guc_statement_and_commits(fake_pool):
    pool, raw = fake_pool
    with request_tenant(FA):
        proxied = pool.connect()
    try:
        assert _set_calls(raw) == [("execute", EXPECTED_SET_SQL, (FA, "off")), ("commit",)]
        assert raw.committed_guc == FA
    finally:
        proxied.close()


def test_fake_scope_sets_platform_scope_and_commits(fake_pool):
    pool, raw = fake_pool
    with request_tenant("PLATFORM"), cross_tenant_scope("fake pool scope"):
        proxied = pool.connect()
    try:
        assert _set_calls(raw) == [("execute", EXPECTED_SET_SQL, ("__platform__", "on")), ("commit",)]
        assert raw.committed_guc == "__platform__"
    finally:
        proxied.close()


@pytest.mark.parametrize("ctx", NON_FACTORY_CONTEXTS)
def test_fake_no_context_raises_before_any_statement(fake_pool, ctx):
    pool, raw = fake_pool
    with request_tenant(ctx):
        with pytest.raises(TenantContextMissingError):
            pool.connect()
    assert not [c for c in raw.calls if c[0] == "execute"]


def test_fake_rollback_on_same_connection_keeps_current_tenant(fake_pool):
    """F3: two checkouts of one physical connection; a ROLLBACK during the second must not revert to the first."""
    pool, raw = fake_pool
    with request_tenant(FA):
        pool.connect().close()
    with request_tenant(FB):
        proxied = pool.connect()
    try:
        raw.rollback()  # the very DBAPI connection the proxy wraps
        assert raw.visible_guc == FB
        assert _set_calls(raw)[-2:] == [("execute", EXPECTED_SET_SQL, (FB, "off")), ("commit",)]
    finally:
        proxied.close()


def test_fake_checkin_clears_previous_tenant(fake_pool):
    pool, raw = fake_pool
    with request_tenant(FA):
        pool.connect().close()
    assert raw.committed_guc == "__internal__"
    assert _set_calls(raw)[-2:] == [("execute", EXPECTED_SET_SQL, ("__internal__", "off")), ("commit",)]


def test_checkin_invalidates_physical_connection_when_cleanup_fails():
    from smartbi.database.connection import _clear_tenant_on_checkin

    connection, record = Mock(), Mock()
    error = RuntimeError("tenant cleanup failed")
    cursor = connection.cursor.return_value
    cursor.execute.side_effect = error
    _clear_tenant_on_checkin(connection, record)

    cursor.close.assert_called_once()
    connection.commit.assert_not_called()
    record.invalidate.assert_called_once_with(error)


# --------------------------------------------------------------------------
# Real PostgreSQL contracts
# --------------------------------------------------------------------------

def _pg_url():
    from sqlalchemy.engine import URL

    return URL.create(
        "postgresql+psycopg2",
        username=os.environ["POSTGRES_USER"],
        password=os.environ.get("POSTGRES_PASSWORD", ""),
        host=os.environ.get("POSTGRES_HOST", "localhost"),
        port=int(os.environ.get("POSTGRES_PORT", "5432")),
        database=os.environ["POSTGRES_DB"],
    )


MIGRATIONS = CONNECTION_PY.parent / "migrations"
REPO_ROOT = CONNECTION_PY.parents[4]
LEGACY_DDL = (
    REPO_ROOT / "database/postgres_smartbi_ddl.sql",
    REPO_ROOT / "database/create_smart_bi_finance_data_pg.sql",
    REPO_ROOT / "database/create_smart_bi_query_templates_pg.sql",
    REPO_ROOT / "backend/java/cretas-api/src/main/resources/db/flyway/V20260418_02__smart_bi_llm_usage.sql",
    *(MIGRATIONS / name for name in (
        "20260408_restaurant_reviews.sql",
        "20260408_smartbi_restaurant_dynamic.sql",
        "20260408_smartbi_restaurant_bom_layer23.sql",
        "create_dashboard_layouts.sql",
        "2026_04_28_silver_dimensions.sql",
        "2026_04_24_silver_restaurant_ops.sql",
        "2026_04_24_gold_restaurant_ops.sql",
        "2026_04_24_recipe_product_source_pk.sql",
        "2026_04_29_silver_facts.sql",
        "2026_05_05_gold_aggregations.sql",
        "2026_05_20_silver_cost.sql",
        "2026_05_25_agg_discount.sql",
        "2026_05_27_agent_layer.sql",
        # July's weather seed predates the versioned import of the benchmark
        # schema it used. Bootstrap that historical prerequisite as well.
        "V20261004_05__external_benchmarks.sql",
    )),
    Path(__file__).parent / "fixtures/smartbi_rls_legacy_bootstrap.sql",
)
AFFECTED_TABLES = (
    "smart_bi_pg_excel_uploads",
    "smart_bi_pg_analysis_results",
    "smart_bi_llm_fallback_log",
    "restaurant_reviews",
    "restaurant_review_sources",
    "worker_trajectory",
    "worker_daily_efficiency",
    "worker_tracking_features",
    "smart_bi_finance_data",
    "client_requirement_companies",
    "efficiency_cost_records",
    "restaurant_monthly_purchases",
    "restaurant_sku_forms",
    "smart_bi_dashboard_layouts",
    "smart_bi_dynamic_data",
    "smart_bi_pg_upload_aggregate_cache",
    "smart_bi_query_templates",
    "smart_bi_shared_links",
    "smart_bi_llm_usage",
    "camera_scene_understanding",
    "camera_topology",
    "scene_change_history",
    "recording_analysis_tasks",
    "smart_bi_llm_egress_audit",
    "smart_bi_learning_candidates",
    "dim_store_review_alias",
    "dim_canonical_dish",
    "gold_read_cache",
    "restaurant_value_snapshots",
    "restaurant_value_notifications_log",
    "ai_promoted_routes",
    "restaurant_plan_alert_rules",
    "external_benchmark_observation",
    "platform_sync_cursor",
    "platform_store_map",
    "platform_ingest_dead_letter",
    "smart_bi_chat_session",
    "smart_bi_llm_answer_cache",
)

# Valid INSERTs against the real table shapes, so a rejected write has to be
# rejected by RLS rather than by a missing column, unique key or NOT NULL.
FACTORY_INSERTS = {
    "smart_bi_pg_excel_uploads": "INSERT INTO smart_bi_pg_excel_uploads (factory_id) VALUES (:target)",
    "smart_bi_learning_candidates": """
        INSERT INTO smart_bi_learning_candidates (factory_id, source_key, target_value, method, confidence)
        VALUES (:target, :key, 'sku', 'test', 0.8)
    """,
    "dim_canonical_dish": """
        INSERT INTO dim_canonical_dish (factory_id, canonical_name, normalized_key)
        VALUES (:target, :key, :key)
    """,
    "smart_bi_llm_egress_audit": """
        INSERT INTO smart_bi_llm_egress_audit (factory_id, call_site, provider, model)
        VALUES (:target, :key, 'test', 'test')
    """,
}



@pytest.fixture(scope="module")
def migrated_rls():
    if os.environ.get("SMARTBI_RLS_PG_TEST") != "1":
        pytest.skip("real-PG RLS contract: set SMARTBI_RLS_PG_TEST=1 and POSTGRES_* for a local database")
    url = _pg_url()
    if url.host not in ("localhost", "127.0.0.1", "::1"):
        pytest.fail("refusing to run the RLS contract against a non-local PostgreSQL host")
    if not url.database.endswith(("_test", "_verify")):
        pytest.fail("the bootstrap database name must end in _test or _verify")
    import psycopg2
    from psycopg2 import sql
    from sqlalchemy import create_engine, text

    database = f"b655_rls_{uuid.uuid4().hex[:12]}"
    settings = dict(host=url.host, port=url.port, user=os.environ["POSTGRES_ADMIN_USER"],
                    password=os.environ.get("POSTGRES_ADMIN_PASSWORD", ""))
    with closing(psycopg2.connect(dbname=url.database, **settings)) as cluster:
        cluster.autocommit = True
        with cluster.cursor() as bootstrap:
            bootstrap.execute("SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname = %s", (url.username,))
            assert bootstrap.fetchone() == (False, False), "RLS contract requires an unprivileged login"
            bootstrap.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(database)))
            try:
                with closing(psycopg2.connect(dbname=database, **settings)) as admin:
                    admin.autocommit = True
                    with admin.cursor() as cur:
                        cur.execute("CREATE EXTENSION vector; CREATE EXTENSION pg_trgm; CREATE EXTENSION pgcrypto")
                        for migration in (*LEGACY_DDL, *sorted(MIGRATIONS.glob("V*.sql"))):
                            try:
                                cur.execute(migration.read_text(encoding="utf-8"))
                                cur.execute("DISCARD ALL")
                            except psycopg2.Error as err:
                                raise AssertionError(f"SmartBI migration failed: {migration.name}") from err
                            if migration.name.startswith("V20260601_03__"):
                                cur.execute("SELECT to_regclass('smart_bi_field_mapping_candidates') IS NULL,"
                                            " to_regclass('smart_bi_learning_candidates') IS NOT NULL")
                                assert cur.fetchone() == (True, True)
                        # Verify the guards and idempotency using a missing optional table
                        # inside a transaction, then restore the full schema for runtime checks.
                        cur.execute("BEGIN; DROP TABLE gold_read_cache")
                        cur.execute(next(MIGRATIONS.glob("V20261213_03__*.sql")).read_text(encoding="utf-8"))
                        cur.execute("ROLLBACK")
                        # Historical migrations include data seeds. Use controlled
                        # rows for the visibility assertions in this scratch DB.
                        cur.execute(sql.SQL("TRUNCATE {} CASCADE").format(
                            sql.SQL(", ").join(map(sql.Identifier, FACTORY_INSERTS))))
                        cur.execute(sql.SQL("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO {}")
                                    .format(sql.Identifier(url.username)))
                        cur.execute(sql.SQL("GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO {}")
                                    .format(sql.Identifier(url.username)))
                test_url = url.set(database=database)
                engine = create_engine(test_url)
                try:
                    with engine.begin() as conn:
                        for factory, key in ((FA, "a-1"), (FA, "a-2"), (FB, "b-1")):
                            conn.execute(text("SELECT set_config('app.factory_id', :fid, true)"), {"fid": factory})
                            for statement in FACTORY_INSERTS.values():
                                conn.execute(text(statement), {"target": factory, "key": key})
                finally:
                    engine.dispose()
                yield test_url, "public"
            finally:
                bootstrap.execute(sql.SQL("DROP DATABASE {} WITH (FORCE)").format(sql.Identifier(database)))


@pytest.fixture(scope="module")
def rls_table(migrated_rls):
    url, schema = migrated_rls
    return url, f"{schema}.smart_bi_pg_excel_uploads"


def _hooked_engine(url):
    from sqlalchemy.pool import QueuePool

    from smartbi.database import connection

    # One physical connection so every checkout reuses it (leak test).
    return connection._create_smartbi_engine(url, poolclass=QueuePool, pool_size=1, max_overflow=0,
                                             pool_pre_ping=True)


def _read(engine, table):
    from sqlalchemy import text
    from sqlalchemy.orm import sessionmaker

    with sessionmaker(bind=engine)() as s:
        guc = s.execute(text("SELECT current_setting('app.factory_id', true)")).scalar()
        pid = s.execute(text("SELECT pg_backend_pid()")).scalar()
        rows = sorted(r[0] for r in s.execute(text(f"SELECT factory_id FROM {table}")))
    return guc, pid, rows


@pytest.mark.integration
def test_pg_unhooked_engine_with_unset_scope_sees_no_rows(rls_table):
    """The migrated policy independently denies reads when the GUC is absent."""
    from sqlalchemy import create_engine

    url, table = rls_table
    plain = create_engine(url, pool_size=1, max_overflow=0)
    try:
        with request_tenant(FA):
            guc, _, rows = _read(plain, table)
        assert guc is None
        assert rows == []
    finally:
        plain.dispose()


@pytest.mark.integration
def test_pg_factory_request_sees_only_own_rows(rls_table):
    url, table = rls_table
    engine = _hooked_engine(url)
    try:
        with request_tenant(FA):
            guc, _, rows = _read(engine, table)
        assert guc == FA
        assert rows == [FA, FA]
    finally:
        engine.dispose()


@pytest.mark.integration
@pytest.mark.parametrize("ctx", NON_FACTORY_CONTEXTS)
def test_pg_no_factory_and_no_scope_raises_on_checkout(rls_table, ctx):
    url, table = rls_table
    engine = _hooked_engine(url)
    try:
        with request_tenant(ctx):
            with pytest.raises(TenantContextMissingError):
                _read(engine, table)
    finally:
        engine.dispose()


@pytest.mark.integration
def test_pg_cross_tenant_scope_sees_all_rows_and_logs_reason(rls_table, caplog):
    caplog.set_level(logging.INFO, logger="smartbi.tenant_ctx")
    url, table = rls_table
    engine = _hooked_engine(url)
    try:
        with request_tenant("PLATFORM"), cross_tenant_scope("b655 pg contract: platform list"):
            guc, _, rows = _read(engine, table)
        assert guc == "__platform__"
        assert rows == [FA, FA, FB]
        assert any("b655 pg contract: platform list" in r.getMessage() for r in caplog.records)
    finally:
        engine.dispose()


@pytest.mark.integration
def test_pg_jwt_entry_point_controls_tenant_checkout(rls_table, monkeypatch):
    from fastapi import HTTPException

    url, table = rls_table
    engine = _hooked_engine(url)
    monkeypatch.setenv("INTERNAL_API_SECRET", "local-test-internal")

    def probe():
        try:
            guc, _, rows = _read(engine, table)
        except TenantContextMissingError as exc:
            raise HTTPException(status_code=403, detail="tenant context required") from exc
        return {"guc": guc, "rows": rows}

    path = "/api/smartbi/b655-probe"
    try:
        with _probe_client(probe) as client:
            assert client.get(path, headers=_bearer(FA)).json() == {"guc": FA, "rows": [FA, FA]}
            assert client.get(path, headers=_platform_bearer()).json() == {"guc": "__platform__", "rows": [FA, FA, FB]}
            assert client.get(f"/api/client-requirement/gap-analysis/{FB}", headers=_platform_bearer()).json() == {"guc": FB, "rows": [FB]}
            assert client.get(f"/api/client-requirement/gap-analysis/{FB}", headers=_view_bearer(FB)).json() == {"guc": FB, "rows": [FB]}
            assert client.get(path, headers=_view_bearer(FB)).status_code == 403
            assert client.get(path, headers=_bearer("PLATFORM", role="platform_admin")).status_code == 403
            assert client.post(path, headers=_view_bearer(FB)).status_code == 403
            internal = {"X-Internal-Secret": "local-test-internal"}
            assert client.get(path, headers=internal).status_code == 403
            internal["X-Factory-Id"] = FB
            assert client.get(path, headers=internal).json() == {"guc": FB, "rows": [FB]}
    finally:
        engine.dispose()


@pytest.mark.integration
def test_pg_checkin_clears_previous_tenant_before_next_checkout(rls_table):
    from sqlalchemy import event

    url, table = rls_table
    engine = _hooked_engine(url)
    before_checkout = []

    @event.listens_for(engine.pool, "checkout", insert=True)
    def capture_previous_value(dbapi_connection, connection_record, connection_proxy):
        with dbapi_connection.cursor() as cursor:
            cursor.execute("SELECT pg_backend_pid(), current_setting('app.factory_id', true)")
            before_checkout.append(cursor.fetchone())
        dbapi_connection.rollback()

    try:
        with request_tenant(FA):
            _, pid_a, rows_a = _read(engine, table)
        with request_tenant("PLATFORM"), cross_tenant_scope("test platform list"):
            _, pid_platform, rows_platform = _read(engine, table)
        with request_tenant(FB):
            _, pid_b, rows_b = _read(engine, table)
        assert pid_a == pid_platform == pid_b
        assert (rows_a, rows_platform, rows_b) == ([FA, FA], [FA, FA, FB], [FB])
        assert before_checkout[1:] == [(pid_a, "__internal__"), (pid_a, "__internal__")]
    finally:
        engine.dispose()


@pytest.mark.integration
def test_pg_no_leak_between_checkouts_on_same_pooled_connection(rls_table):
    from sqlalchemy import text
    from sqlalchemy.orm import sessionmaker

    url, table = rls_table
    engine = _hooked_engine(url)
    try:
        with request_tenant(FA):
            guc_a, pid_a, rows_a = _read(engine, table)
        with request_tenant(FB):
            guc_b, pid_b, rows_b = _read(engine, table)
        assert pid_a == pid_b, "pool_size=1 must reuse the same physical connection"
        assert (guc_a, rows_a) == (FA, [FA, FA])
        assert (guc_b, rows_b) == (FB, [FB])

        # A ROLLBACK inside request B must not revert to request A's value.
        with request_tenant(FA):
            _read(engine, table)
        with request_tenant(FB), sessionmaker(bind=engine)() as s:
            s.execute(text("SELECT 1"))
            s.rollback()
            guc = s.execute(text("SELECT current_setting('app.factory_id', true)")).scalar()
            rows = sorted(r[0] for r in s.execute(text(f"SELECT factory_id FROM {table}")))
        assert (guc, rows) == (FB, [FB])

        # F3: ROLLBACK on the SAME checked-out connection (engine.connect keeps
        # the DBAPI connection across the rollback, unlike a Session).
        with request_tenant(FA):
            _read(engine, table)
        with request_tenant(FB), engine.connect() as conn:
            pid_before = conn.execute(text("SELECT pg_backend_pid()")).scalar()
            trans = conn.begin() if not conn.in_transaction() else conn.get_transaction()
            conn.execute(text("SELECT 1"))
            trans.rollback()
            guc = conn.execute(text("SELECT current_setting('app.factory_id', true)")).scalar()
            pid_after = conn.execute(text("SELECT pg_backend_pid()")).scalar()
            rows = sorted(r[0] for r in conn.execute(text(f"SELECT factory_id FROM {table}")))
        assert pid_before == pid_after == pid_a
        assert (guc, rows) == (FB, [FB])

        # A following request with no factory must fail, not inherit B.
        with request_tenant(None):
            with pytest.raises(TenantContextMissingError):
                _read(engine, table)
        with request_tenant(FA):
            assert _read(engine, table)[2] == [FA, FA]
    finally:
        engine.dispose()


@pytest.mark.integration
@pytest.mark.parametrize(("setting", "expected"), [
    (None, []), ("", []), ("__internal__", []), ("PLATFORM", []),
    ("F_RLS_HOOK_UNRELATED", []), (FA, [FA, FA]), ("__platform__", []), ("__platform__", [FA, FA, FB]),
])
def test_pg_migrated_table_visibility(migrated_rls, setting, expected):
    from sqlalchemy import create_engine, text

    url, schema = migrated_rls
    engine = create_engine(url)
    try:
        with engine.connect() as conn:
            if setting is not None:
                conn.execute(text("SELECT set_config('app.factory_id', :scope, false)"), {"scope": setting})
            if expected and setting == "__platform__":
                conn.execute(text("SELECT set_config('app.smartbi_platform_scope', 'on', false)"))
            for table in FACTORY_INSERTS:
                rows = conn.execute(text(f"SELECT factory_id FROM {schema}.{table} ORDER BY factory_id"))
                assert rows.scalars().all() == expected, table
            for table in AFFECTED_TABLES:
                # Evaluate the actual migrated SELECT/ALL predicates for
                # representative rows, including expired cache entries.
                predicates = conn.execute(text("""
                    SELECT qual FROM pg_policies WHERE schemaname = :schema
                      AND tablename = :table AND cmd IN ('SELECT', 'ALL')
                """), {"schema": schema, "table": table}).scalars().all()
                assert predicates, table
                visible = " OR ".join(f"({predicate})" for predicate in predicates)
                rows = conn.execute(text(f"""
                    SELECT factory_id FROM (
                        SELECT factory_id, factory_id AS scope, now() - interval '1 day' AS expires_at
                        FROM (VALUES (:fa), (:fa), (:fb)) AS tenants(factory_id)
                    ) AS sample WHERE {visible} ORDER BY factory_id
                """), {"fa": FA, "fb": FB})
                assert rows.scalars().all() == expected, table
    finally:
        engine.dispose()


@pytest.mark.integration
@pytest.mark.parametrize("setting", [None, "", "__internal__", "PLATFORM", FA])
def test_pg_migrated_policies_reject_foreign_writes(migrated_rls, setting):
    from sqlalchemy import create_engine, text
    from sqlalchemy.exc import DBAPIError

    url, schema = migrated_rls
    engine = create_engine(url)
    try:
        for table, insert in FACTORY_INSERTS.items():
            qualified = f"{schema}.{table}"
            with engine.begin() as conn:
                if setting is not None:
                    conn.execute(text("SELECT set_config('app.factory_id', :scope, true)"), {"scope": setting})
                assert conn.execute(text(f"UPDATE {qualified} SET factory_id = :target WHERE factory_id = :target"),
                                    {"target": FB}).rowcount == 0
                with conn.begin_nested() as savepoint:
                    with pytest.raises(DBAPIError) as rejected:
                        conn.execute(text(insert), {"target": FB, "key": "foreign-write"})
                    assert rejected.value.orig.pgcode == "42501"
                    savepoint.rollback()
    finally:
        engine.dispose()


@pytest.mark.integration
@pytest.mark.parametrize(("table", "insert"), [
    ("smart_bi_chat_session", """
        INSERT INTO smart_bi_chat_session (session_id, factory_id, user_id, expires_at)
        VALUES (:key, :fid, 100, now() + :age * interval '1 day')
    """),
    ("smart_bi_llm_answer_cache", """
        INSERT INTO smart_bi_llm_answer_cache (cache_key, factory_id, normalized_q, answer_text, expires_at)
        VALUES (:key, :fid, 'question', 'answer', now() + :age * interval '1 day')
    """),
])
def test_pg_expiry_cleanup_requires_explicit_platform_scope(migrated_rls, table, insert):
    from sqlalchemy import create_engine, text

    url, schema = migrated_rls
    qualified = f"{schema}.{table}"
    # Keep SET LOCAL and both inserts in one transaction on SQLAlchemy 1.4 too.
    engine = create_engine(url, future=True)
    try:
        with engine.connect() as conn:
            conn.execute(text("SELECT set_config('app.factory_id', :fid, true)"), {"fid": FA})
            conn.execute(text(insert), {"key": "b655-expired", "fid": FA, "age": -1})
            conn.execute(text(insert), {"key": "b655-live", "fid": FA, "age": 1})
            conn.execute(text("SELECT set_config('app.factory_id', '__internal__', true)"))
            assert conn.execute(text(f"DELETE FROM {qualified} WHERE expires_at < now()")).rowcount == 0
            conn.execute(text("SELECT set_config('app.factory_id', '__platform__', true),"
                              " set_config('app.smartbi_platform_scope', 'on', true)"))
            assert conn.execute(text(f"DELETE FROM {qualified}")).rowcount == 1
            conn.execute(text("SELECT set_config('app.factory_id', :fid, true)"), {"fid": FA})
            assert conn.execute(text(f"SELECT expires_at > now() FROM {qualified}")).scalars().all() == [True]
            conn.rollback()
    finally:
        engine.dispose()
