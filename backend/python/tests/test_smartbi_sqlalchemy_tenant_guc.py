"""B655 step 1: the smartbi SQLAlchemy engine sets app.factory_id on every checkout.

Two layers:

* Always-on contracts (run in CI): tenant resolution rules, AST wiring of
  smartbi/database/connection.py, and the JWT middleware's platform scope.
* Real-PostgreSQL contracts (marker ``integration``; opt-in with
  ``SMARTBI_RLS_PG_TEST=1`` plus POSTGRES_HOST/PORT/DB/USER/PASSWORD pointing
  at a LOCAL throwaway-safe database). They create a private schema with one
  FORCE-RLS table using the same ``= GUC OR = '' OR IS NULL`` SELECT policy as
  the 30 smartbi tenant tables, connect as a non-superuser / non-BYPASSRLS role,
  and drop the schema afterwards. CI deselects ``integration``; there they are
  not executed (not "passed").
"""
from __future__ import annotations

import ast
import logging
import os
import time
import uuid
from contextlib import contextmanager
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
def test_non_factory_context_inside_scope_resolves_to_empty_and_logs(ctx, caplog):
    caplog.set_level(logging.INFO, logger="smartbi.tenant_ctx")
    with request_tenant(ctx), cross_tenant_scope("unit-test reason 42"):
        assert resolve_sqlalchemy_tenant() == ""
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


def _bearer(factory, **overrides):
    claims = {"userId": 7, "role": "factory_super_admin", "exp": int(time.time()) + 3600, "factoryId": factory}
    claims.update(overrides)
    return {"Authorization": "Bearer " + jwt.encode(claims, SECRET, algorithm="HS256")}


def _platform_bearer(**overrides):
    claims = {"actorType": "PLATFORM_ADMIN", "role": "super_admin"}
    claims.update(overrides)
    return _bearer("PLATFORM", **claims)


def _view_bearer(target, **overrides):
    now = int(time.time())
    claims = {"platformFactoryView": True, "viewReadOnly": True, "viewFactoryId": target, "iat": now, "exp": now + 600}
    claims.update(overrides)
    return _platform_bearer(**claims)


def _probe_client(probe):
    from auth_middleware import JWTAuthMiddleware

    app = FastAPI()
    from client_requirement import wizard_api

    app.add_api_route("/api/smartbi/b655-probe", probe, methods=["GET", "POST"])
    app.add_api_route("/api/smartbi/b655-probe/{factory_id}", probe, methods=["GET", "POST"],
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
    assert probe_client.get(path, headers=_view_bearer(FB)).json() == {"reason": None, "factory": "PLATFORM"}
    assert probe_client.get(f"{path}/{FB}", headers=_view_bearer(FB)).json() == {"reason": None, "factory": FB}


@pytest.mark.parametrize(
    ("method", "target", "claims"),
    [("POST", FB, {}), ("GET", FB, {"viewReadOnly": False}), ("GET", FA, {}), ("GET", "PLATFORM", {})],
)
def test_invalid_or_write_factory_view_cannot_use_named_route(probe_client, method, target, claims):
    response = probe_client.request(method, f"/api/smartbi/b655-probe/{FB}", headers=_view_bearer(target, **claims))
    assert response.status_code == 403


# --------------------------------------------------------------------------
# Always-on: drive the REAL checkout listener through a real SQLAlchemy pool
# with a fake DBAPI connection (B655 review F2/F3). The expected statement is a
# literal here on purpose: reading connection._SET_TENANT_SQL would let a
# misspelt GUC name or is_local=true pass unnoticed.
# --------------------------------------------------------------------------
EXPECTED_SET_SQL = "SELECT set_config('app.factory_id', %s, false)"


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
        assert _set_calls(raw) == [("execute", EXPECTED_SET_SQL, (FA,)), ("commit",)]
        assert raw.committed_guc == FA
    finally:
        proxied.close()


def test_fake_scope_sets_empty_string_and_commits(fake_pool):
    pool, raw = fake_pool
    with request_tenant("PLATFORM"), cross_tenant_scope("fake pool scope"):
        proxied = pool.connect()
    try:
        assert _set_calls(raw) == [("execute", EXPECTED_SET_SQL, ("",)), ("commit",)]
        assert raw.committed_guc == ""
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
        assert _set_calls(raw)[-2:] == [("execute", EXPECTED_SET_SQL, (FB,)), ("commit",)]
    finally:
        proxied.close()


def test_fake_checkin_clears_previous_tenant(fake_pool):
    pool, raw = fake_pool
    with request_tenant(FA):
        pool.connect().close()
    assert raw.committed_guc == "__internal__"
    assert _set_calls(raw)[-2:] == [("execute", EXPECTED_SET_SQL, ("__internal__",)), ("commit",)]


# --------------------------------------------------------------------------
# Real PostgreSQL contracts
# --------------------------------------------------------------------------

def _pg_url():
    from sqlalchemy.engine import URL

    return URL.create(
        "postgresql+psycopg2",
        username=os.environ["POSTGRES_USER"],
        password=os.environ["POSTGRES_PASSWORD"],
        host=os.environ.get("POSTGRES_HOST", "localhost"),
        port=int(os.environ.get("POSTGRES_PORT", "5432")),
        database=os.environ["POSTGRES_DB"],
    )


@pytest.fixture(scope="module")
def rls_table():
    if os.environ.get("SMARTBI_RLS_PG_TEST") != "1":
        pytest.skip("real-PG RLS contract: set SMARTBI_RLS_PG_TEST=1 and POSTGRES_* for a local database")
    if os.environ.get("POSTGRES_HOST", "localhost") not in ("localhost", "127.0.0.1", "::1"):
        pytest.fail("refusing to run the RLS contract against a non-local PostgreSQL host")
    import psycopg2

    url = _pg_url()
    schema = "b655_rls_hook_" + uuid.uuid4().hex[:8]
    admin = psycopg2.connect(host=url.host, port=url.port, dbname=url.database,
                             user=url.username, password=url.password)
    admin.autocommit = True
    cur = admin.cursor()
    cur.execute("SELECT rolsuper, rolbypassrls FROM pg_roles WHERE rolname = current_user")
    rolsuper, bypass = cur.fetchone()
    if rolsuper or bypass:
        admin.close()
        pytest.fail("RLS contract needs a non-superuser, non-BYPASSRLS role (FORCE RLS is ignored otherwise)")
    table = f"{schema}.tenant_rows"
    cur.execute(f"CREATE SCHEMA {schema}")
    try:
        cur.execute(f"CREATE TABLE {table} (factory_id text NOT NULL, v int NOT NULL)")
        cur.execute(f"INSERT INTO {table} VALUES (%s, 1), (%s, 2), (%s, 3)", (FA, FA, FB))
        cur.execute(f"ALTER TABLE {table} ENABLE ROW LEVEL SECURITY")
        cur.execute(f"ALTER TABLE {table} FORCE ROW LEVEL SECURITY")
        # Same SELECT policy shape as V20260502_03/_04 (NULL / '' let-through).
        cur.execute(
            f"CREATE POLICY tenant_select ON {table} FOR SELECT USING ("
            "factory_id = current_setting('app.factory_id', true) "
            "OR current_setting('app.factory_id', true) = '' "
            "OR current_setting('app.factory_id', true) IS NULL)"
        )
        yield url, table
    finally:
        cur.execute(f"DROP SCHEMA {schema} CASCADE")
        admin.close()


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
def test_pg_control_unhooked_engine_leaks_other_factory(rls_table):
    """Control: without the hook a factory-A request sees B's rows (proves the policy is the leaky one)."""
    from sqlalchemy import create_engine

    url, table = rls_table
    plain = create_engine(url, pool_size=1, max_overflow=0)
    try:
        with request_tenant(FA):
            guc, _, rows = _read(plain, table)
        assert guc is None
        assert rows == [FA, FA, FB]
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
        assert guc == ""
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
            assert client.get(path, headers=_platform_bearer()).json() == {"guc": "", "rows": [FA, FA, FB]}
            assert client.get(f"{path}/{FB}", headers=_platform_bearer()).json() == {"guc": FB, "rows": [FB]}
            assert client.get(f"{path}/{FB}", headers=_view_bearer(FB)).json() == {"guc": FB, "rows": [FB]}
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
