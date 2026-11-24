"""A token without a factory is not "any factory" (SEC-C-1, B243).

Drives the real JWTAuthMiddleware and the real routers: tenant checks used to read
``if jwt_factory and wanted != jwt_factory`` (or ``factory = own or body.factory``),
so a token whose factoryId claim was missing skipped them or picked the factory itself;
a 7-day refresh token also passed as an access token.
"""
from __future__ import annotations

import ast
import time
from pathlib import Path
from unittest.mock import AsyncMock

import jwt as pyjwt
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import (
    data_quality_queue_admin,
    factory_etl_admin,
    factory_provenance_config,
    financial_dashboard,
    price_anomaly,
    provenance_audit,
)

SECRET = "test-secret-only-for-factoryless-tokens"
INTERNAL = "test-internal-secret"
OWN, OTHER = "F_OWN", "F_OTHER"
QUEUE = "/api/smartbi/admin/data-quality-queue"
CONFIG = "/api/smartbi/factory-config/provenance"
AUDIT = "/api/smartbi/provenance/audit"
ETL = "/api/smartbi/factory/etl"
ACK = "/api/smartbi/gold/price-anomaly/ack"
CHARTS = "/api/smartbi/financial-dashboard"


def _bearer(**claims):
    claims.setdefault("userId", 7)
    claims.setdefault("role", "factory_super_admin")
    claims.setdefault("exp", int(time.time()) + 3600)
    return {"Authorization": "Bearer " + pyjwt.encode(claims, SECRET, algorithm="HS256")}


ADMIN_OWN = _bearer(factoryId=OWN)
PLATFORM = _bearer(factoryId="PLATFORM", role="platform_admin")
NO_FACTORY = [
    pytest.param(_bearer(), id="claim-missing"),
    pytest.param(_bearer(factoryId=None), id="claim-null"),
    pytest.param(_bearer(factoryId="  "), id="claim-blank"),
    pytest.param(_bearer(role="permission_admin"), id="permission-admin"),
    pytest.param(_bearer(role="platform_admin"), id="platform-role-without-platform-factory"),
]


class _Ctx:
    def __init__(self, value):
        self.value = value

    async def __aenter__(self):
        return self.value

    async def __aexit__(self, *_a):
        return False


class _Conn:
    """Answers the history endpoint's two reads."""

    def transaction(self):
        return _Ctx(self)

    async def execute(self, *_a):
        return None

    async def fetchrow(self, *_a):
        return {"entity_type": "store", "raw_name": "x"}

    async def fetch(self, *_a):
        return []


class _Pool:
    def acquire(self):
        return _Ctx(_Conn())


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL)
    monkeypatch.setattr(factory_etl_admin, "_running_jobs", {})
    monkeypatch.setattr(factory_etl_admin, "_enqueue_job", AsyncMock())

    item = {"id": 1, "factoryId": OWN, "status": "PENDING", "entityType": "store", "submitter": None}
    monkeypatch.setattr(data_quality_queue_admin, "get_pg_pool", AsyncMock(return_value=_Pool()))
    monkeypatch.setattr(data_quality_queue_admin, "_get_queue_item", AsyncMock(return_value=item))
    monkeypatch.setattr(data_quality_queue_admin, "_fetch_queue_items", AsyncMock(return_value=([{"id": 1}], 1)))
    writes = AsyncMock(return_value={"id": 1, "raw_name": "x", "entity_type": "sheet_merge"})
    monkeypatch.setattr(data_quality_queue_admin, "_update_queue_resolved", writes)
    # A None pool answers 503: past the tenant check, before any SQL.
    monkeypatch.setattr(factory_provenance_config, "get_pg_pool", AsyncMock(return_value=None))
    audit_pool = AsyncMock(return_value=_Pool())
    monkeypatch.setattr(provenance_audit, "get_pg_pool", audit_pool)

    import smartbi.config as smartbi_config
    import smartbi.gold.price_anomaly as price_anomaly_gold
    monkeypatch.setattr(smartbi_config, "get_pg_pool", AsyncMock(return_value=_Pool()))
    acks = AsyncMock(return_value=5)
    monkeypatch.setattr(price_anomaly_gold, "record_anomaly_ack", acks)
    # 503: past the tenant check, before any SQL; the second argument is the resolved factory.
    loads = AsyncMock(side_effect=financial_dashboard.DataSourceError(503, "no database here"))
    monkeypatch.setattr(financial_dashboard, "_load_data", loads)

    app = FastAPI()
    app.include_router(data_quality_queue_admin.router, prefix=QUEUE)
    app.include_router(factory_provenance_config.router, prefix="/api/smartbi/factory-config")
    app.include_router(provenance_audit.router, prefix="/api/smartbi/provenance")
    app.include_router(factory_etl_admin.router, prefix=ETL)
    app.include_router(price_anomaly.router, prefix="/api/smartbi")
    app.include_router(financial_dashboard.router, prefix=CHARTS)
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    with TestClient(app, raise_server_exceptions=False) as c:
        c.writes = writes
        c.audit_pool = audit_pool
        c.acks = acks
        c.loads = loads
        yield c


def _calls(client, headers, factory=OWN):
    """Every tenant-scoped call, asking for ``factory``."""
    resolve = {"action": "confirm", "resolvedToEntityId": 9}
    config = {"factoryId": factory, "diffThreshold": 0.3, "sourcePriorities": {}, "industryDefaults": {}}
    audit = {"factory_id": factory, "entity_type": "product", "entity_id": "1", "field": "price"}
    return {
        "list": client.get(f"{QUEUE}/list", params={"factoryId": factory}, headers=headers),
        "resolve": client.post(f"{QUEUE}/1/resolve", json=resolve, headers=headers),
        "reject": client.post(f"{QUEUE}/1/reject", json={"reason": "不对"}, headers=headers),
        "history": client.get(f"{QUEUE}/1/history", headers=headers),
        "config-get": client.get(CONFIG, params={"factory_id": factory}, headers=headers),
        "config-put": client.put(CONFIG, json=config, headers=headers),
        "audit": client.get(AUDIT, params=audit, headers=headers),
        "etl-trigger": client.post(f"{ETL}/trigger", json={"factoryId": factory}, headers=headers),
        "etl-status": client.get(f"{ETL}/status", params={"factoryId": factory}, headers=headers),
    }


def _named(client, headers, factory=OWN):
    """The calls whose body may name a factory."""
    chart = {"chart_type": "all", "factory_id": factory, "upload_id": 1}
    return {
        "ack": client.post(ACK, json={"factoryId": factory, "reasonCode": "OTHER"}, headers=headers),
        "generate": client.post(f"{CHARTS}/generate", json=chart, headers=headers),
        "batch": client.post(f"{CHARTS}/batch", json=chart, headers=headers),
    }


def _batch(client, headers):
    return client.post(f"{QUEUE}/batch-resolve", headers=headers,
                       json={"ids": [1], "action": "confirm", "resolvedToEntityId": 9})


@pytest.mark.parametrize("headers", NO_FACTORY)
def test_token_without_a_factory_reaches_no_factory(client, headers):
    for name, response in _calls(client, headers).items():
        assert response.status_code == 403, (name, response.status_code, response.text)
        # refused by the tenant check, not by the role check
        assert "管理员权限" not in response.text, (name, response.text)
    assert client.writes.await_count == 0
    assert client.audit_pool.await_count == 0
    batch = _batch(client, headers)
    assert batch.status_code == 200 and batch.json()["successCount"] == 0
    assert "自己工厂" in batch.json()["failedItems"][0]["reason"]
    assert client.writes.await_count == 0


@pytest.mark.parametrize("headers", NO_FACTORY + [pytest.param(_bearer(role="viewer"), id="viewer")])
def test_token_without_a_factory_cannot_name_one_in_the_body(client, headers):
    got = _named(client, headers)
    assert client.acks.await_count == 0, got["ack"].text
    assert client.loads.await_count == 0, got["generate"].text
    assert got["ack"].status_code == 403 or got["ack"].json()["success"] is False
    for name in ("generate", "batch"):
        assert got[name].status_code in (400, 403), (name, got[name].status_code, got[name].text)


def test_a_body_factory_is_only_honoured_for_internal_calls(client):
    # own factory: accepted, and the token's factory is the one used
    own = _named(client, ADMIN_OWN)
    assert own["ack"].json()["success"] is True
    assert client.acks.await_args.args[1] == OWN
    assert own["generate"].status_code == own["batch"].status_code == 503
    assert [call.args[1] for call in client.loads.await_args_list] == [OWN, OWN]

    client.acks.reset_mock()
    client.loads.reset_mock()
    foreign = _named(client, _bearer(factoryId=OTHER))
    assert foreign["ack"].json()["success"] is False
    assert foreign["generate"].status_code == foreign["batch"].status_code == 403
    assert client.acks.await_count == client.loads.await_count == 0

    # Java without X-Factory-Id still names the factory explicitly
    internal = _named(client, {"X-Internal-Secret": INTERNAL, "X-User-Role": "factory_super_admin"})
    assert internal["ack"].json()["success"] is True and client.acks.await_args.args[1] == OWN
    assert internal["generate"].status_code == internal["batch"].status_code == 503
    assert [call.args[1] for call in client.loads.await_args_list] == [OWN, OWN]


@pytest.mark.parametrize("target, accepted", [(OWN, True), (OTHER, False)])
def test_internal_factory_header_must_agree_with_body(client, target, accepted):
    headers = {
        "X-Internal-Secret": INTERNAL,
        "X-Factory-Id": OWN,
        "X-User-Role": "factory_super_admin",
    }
    responses = _named(client, headers, factory=target)
    assert responses["ack"].json()["success"] is accepted
    if accepted:
        assert client.acks.await_args.args[1] == OWN
        assert responses["generate"].status_code == responses["batch"].status_code == 503
        assert [call.args[1] for call in client.loads.await_args_list] == [OWN, OWN]
    else:
        assert responses["ack"].json()["message"] == "factory mismatch"
        assert responses["generate"].status_code == responses["batch"].status_code == 403
        assert all(OTHER not in response.text for response in responses.values())
        client.acks.assert_not_awaited()
        client.loads.assert_not_awaited()


def test_platform_factory_without_the_platform_role_is_not_platform(client):
    headers = _bearer(factoryId="PLATFORM", role="factory_super_admin")
    for name, response in _calls(client, headers).items():
        assert response.status_code == 403, (name, response.status_code)
        assert "管理员权限" not in response.text, (name, response.text)
    assert _batch(client, headers).json()["successCount"] == 0
    assert client.writes.await_count == 0


def test_other_factorys_admin_is_still_refused(client):
    for name, response in _calls(client, _bearer(factoryId=OTHER)).items():
        assert response.status_code == 403, (name, response.status_code)
        if name == "history":
            assert OWN not in response.text, response.text


def test_own_factory_admin_still_passes_every_check(client):
    got = _calls(client, ADMIN_OWN)
    assert got["list"].status_code == 200 and got["list"].json()["total"] == 1
    assert got["resolve"].status_code == 200
    assert got["history"].status_code == 200
    assert got["etl-trigger"].status_code == 200
    # past the tenant check: the database is what is missing here
    assert got["config-get"].status_code == got["config-put"].status_code == 503
    assert got["audit"].status_code != 403 and client.audit_pool.await_count == 1
    assert got["reject"].status_code != 403 and got["etl-status"].status_code != 403
    assert _batch(client, ADMIN_OWN).json()["successCount"] == 1


def test_platform_admin_still_works_across_factories(client):
    got = _calls(client, PLATFORM)
    assert got["list"].status_code == got["resolve"].status_code == got["history"].status_code == 200
    assert got["etl-trigger"].status_code == 200
    # provenance config / audit never allowed a platform token (factoryId != PLATFORM): unchanged
    assert got["config-get"].status_code == got["audit"].status_code == 403


@pytest.mark.parametrize("extra, status", [({}, 200), ({"X-Factory-Id": OWN}, 200), ({"X-Factory-Id": OTHER}, 403)])
def test_internal_java_calls_are_unchanged(client, extra, status):
    got = _calls(client, {"X-Internal-Secret": INTERNAL, **extra})
    assert got["list"].status_code == got["resolve"].status_code == got["history"].status_code == status
    assert got["config-get"].status_code == (503 if status == 200 else 403)
    assert got["etl-trigger"].status_code == 200  # ETL scope check exempts internal calls


def test_refresh_token_is_not_an_access_token(client):
    refresh = client.get(f"{QUEUE}/list", params={"factoryId": OWN}, headers=_bearer(factoryId=OWN, type="refresh"))
    assert refresh.status_code == 401 and refresh.json()["code"] == "TOKEN_INVALID"
    # identical claims without the marker are accepted: the marker is what was refused
    assert client.get(f"{QUEUE}/list", params={"factoryId": OWN}, headers=ADMIN_OWN).status_code == 200


# ---------------------------------------------------------------- source gate

# helpers whose return value is the caller's own factory
_CALLER_HELPERS = {"_get_factory_id", "get_factory_id_from_request", "require_admin"}
_CLAIMS = {"claims", "payload"}

# (file, function) still written that way, each because an ordinary token cannot reach it.
_ALLOWED = {
    ("ai/api.py", "match_intent"): "401 unless the internal secret was verified",
    ("ai/api.py", "record_selection"): "401 unless the internal secret was verified",
    ("smartbi/api/supplier_price.py", "batch_upsert"): "_require_internal_write runs first",
    ("smartbi/canonical/provenance/_admin_auth.py", "is_foreign_factory"): "inside the internal-call branch",
}


def _is_source(node: ast.AST) -> bool:
    """Reads the authenticated factory off the request, or off a token's claims."""
    if isinstance(node, ast.Attribute):
        return node.attr == "factory_id" and isinstance(node.value, ast.Attribute) and node.value.attr == "state"
    if not isinstance(node, ast.Call):
        return False
    func = node.func
    if isinstance(func, ast.Name) and func.id == "getattr" and len(node.args) >= 2:
        owner = node.args[0]
        return (isinstance(owner, ast.Attribute) and owner.attr == "state"
                and isinstance(node.args[1], ast.Constant) and node.args[1].value == "factory_id")
    if isinstance(func, ast.Name):
        return func.id in _CALLER_HELPERS
    return (isinstance(func, ast.Attribute) and func.attr == "get" and isinstance(func.value, ast.Name)
            and func.value.id in _CLAIMS and bool(node.args)
            and isinstance(node.args[0], ast.Constant) and node.args[0].value == "factoryId")


def _holds_caller(node: ast.AST, names: set) -> bool:
    """The caller's factory itself, or wrapped in str() / bool() / strip() / ``or ""``."""
    if isinstance(node, ast.Name):
        return node.id in names
    if _is_source(node):
        return True
    if isinstance(node, ast.BoolOp) and isinstance(node.op, ast.Or):
        return (_holds_caller(node.values[0], names)
                and all(isinstance(v, ast.Constant) for v in node.values[1:]))
    if isinstance(node, ast.IfExp):
        return _holds_caller(node.body, names) and isinstance(node.orelse, ast.Constant)
    if isinstance(node, ast.Call):
        if isinstance(node.func, ast.Name) and node.func.id in {"str", "bool"} and node.args:
            return _holds_caller(node.args[0], names)
        if isinstance(node.func, ast.Attribute) and node.func.attr in {"strip", "upper", "lower"}:
            return _holds_caller(node.func.value, names)
    return False


def _caller_names(function: ast.AST) -> set:
    names: set = set()
    while True:
        before = len(names)
        for node in ast.walk(function):
            if isinstance(node, ast.Assign) and len(node.targets) == 1:
                target, value = node.targets[0], node.value
            elif isinstance(node, (ast.AnnAssign, ast.NamedExpr)) and node.value is not None:
                target, value = node.target, node.value
            else:
                continue
            if isinstance(target, ast.Name) and _holds_caller(value, names):
                names.add(target.id)
        if len(names) == before:
            return names


def _requires_caller_present(test: ast.AST, names: set) -> bool:
    """``own`` / ``own is not None`` / ``own != ""`` as a condition, alone or a conjunct."""
    if isinstance(test, ast.BoolOp) and isinstance(test.op, ast.And):
        return any(_requires_caller_present(v, names) for v in test.values)
    if isinstance(test, ast.Compare) and len(test.ops) == 1 and _holds_caller(test.left, names):
        return isinstance(test.ops[0], (ast.IsNot, ast.NotEq)) and isinstance(test.comparators[0], ast.Constant)
    return _holds_caller(test, names)


def _refuses_mismatch(node: ast.AST, names: set) -> bool:
    """``own != x`` / ``not (own == x)`` / ``own not in xs`` inside ``node``, x not a constant."""
    for inner in ast.walk(node):
        negated = isinstance(inner, ast.UnaryOp) and isinstance(inner.op, ast.Not)
        compare = inner.operand if negated else inner
        if not isinstance(compare, ast.Compare):
            continue
        sides = [compare.left, *compare.comparators]
        if not any(_holds_caller(side, names) for side in sides):
            continue
        if any(isinstance(side, ast.Constant) for side in sides):
            continue
        wanted = (ast.Eq, ast.In) if negated else (ast.NotEq, ast.NotIn)
        if any(isinstance(op, wanted) for op in compare.ops):
            return True
    return False


def _findings(tree: ast.AST):
    """(function, line) where a missing caller factory skips the check or lets the client pick one."""
    for function in ast.walk(tree):
        if not isinstance(function, (ast.FunctionDef, ast.AsyncFunctionDef)):
            continue
        names = _caller_names(function)
        for node in ast.walk(function):
            hit = False
            if isinstance(node, ast.BoolOp) and isinstance(node.op, ast.And):
                hit = (any(_requires_caller_present(v, names) for v in node.values)
                       and any(_refuses_mismatch(v, names) for v in node.values))
            elif isinstance(node, ast.BoolOp) and isinstance(node.op, ast.Or):
                caller_values = [_holds_caller(value, names) for value in node.values]
                hit = any(caller_values) and any(
                    not is_caller and not isinstance(value, ast.Constant)
                    for value, is_caller in zip(node.values, caller_values)
                )
            elif isinstance(node, ast.IfExp):  # own if own else <something else>
                hit = (_requires_caller_present(node.test, names) and _holds_caller(node.body, names)
                       and not isinstance(node.orelse, ast.Constant))
            elif isinstance(node, ast.If) and _requires_caller_present(node.test, names):
                hit = any(_refuses_mismatch(n.test, names)
                          for body in node.body for n in ast.walk(body) if isinstance(n, ast.If))
            if hit:
                yield function.name, node.lineno


_OWN = "def f(request, x, body, claims):\n    own = request.state.factory_id\n"
_SKIPPING = {
    "admin check": "def f(request, wanted):\n"
                   "    own = getattr(request.state, 'factory_id', None)\n"
                   "    if role != 'platform_admin' and own and wanted != own:\n        raise E\n",
    "require_admin": "def f(request, wanted):\n"
                     "    mine = require_admin(request, action_name='x')\n"
                     "    if mine and wanted != mine:\n        raise E\n",
    "F1 check": "def f(request, body):\n"
                "    ctx_factory = _get_factory_id(request)\n"
                "    sent = body.get('factoryId')\n"
                "    if ctx_factory and sent and ctx_factory != sent:\n        return 1\n",
    "F1 fallback": "def f(request, body):\n"
                   "    ctx = _get_factory_id(request)\n    chosen = ctx or body.get('factoryId')\n",
    "body first": _OWN + "    chosen = body.get('factoryId') or own\n",
    "body alias first": _OWN + "    claimed = body.get('factoryId')\n    chosen = claimed or own\n",
    "body first with inline caller": "def f(request, body):\n"
                                     "    return body.get('factoryId') or request.state.factory_id\n",
    "body first with caller helper": "def f(request, body):\n"
                                     "    return body.get('factoryId') or _get_factory_id(request)\n",
    "body first with constant fallback": _OWN + "    return body.get('factoryId') or own or ''\n",
    "F2 nested": "def f(request, requested):\n"
                 "    token = getattr(request.state, 'factory_id', None)\n"
                 "    if token:\n        if requested and requested != token:\n            raise E\n"
                 "        return token\n    return requested\n",
    "inline source": "def f(request, x):\n"
                     "    if request.state.factory_id and x != request.state.factory_id:\n        raise E\n",
    "is not None": _OWN + "    if own is not None and x != own:\n        raise E\n",
    "negated equality": _OWN + "    if own and not (x == own):\n        raise E\n",
    "stripped": "def f(request, x):\n"
                "    own = str(request.state.factory_id or '').strip()\n    if own and x != own:\n        raise E\n",
    "claims": "def f(claims, x):\n    own = claims.get('factoryId')\n    if own and x != own:\n        raise E\n",
    "ternary": _OWN + "    chosen = own if own else x\n",
}
_REFUSING = {
    "missing is refused": _OWN + "    if not own or x != own:\n        raise E\n",
    "missing raises first": _OWN + "    if not own:\n        raise E\n    if x != own:\n        raise E\n",
    "client value may be absent": _OWN + "    if not own:\n        raise E\n    if x and x != own:\n        raise E\n",
    "empty default": "def f(request):\n    own = request.state.factory_id or ''\n    return own\n",
    "empty literal first": _OWN + "    return '' or own\n",
    "caller aliases only": _OWN + "    return own or request.state.factory_id or ''\n",
    "other factory variable": "def f(row, x):\n    if row.factory_id and x != row.factory_id:\n        raise E\n",
}


@pytest.mark.parametrize("name", _SKIPPING)
def test_gate_catches(name):
    assert list(_findings(ast.parse(_SKIPPING[name])))


@pytest.mark.parametrize("name", _REFUSING)
def test_gate_lets_through(name):
    assert list(_findings(ast.parse(_REFUSING[name]))) == []


def test_no_check_is_skipped_by_a_missing_caller_factory():
    root = Path(__file__).resolve().parents[1]
    scanned, found = 0, {}
    for path in sorted(root.rglob("*.py")):
        relative = path.relative_to(root)
        if ("tests" in relative.parts or path.name.startswith("test_")
                or any(p.startswith((".", "venv")) for p in relative.parts)):
            continue
        scanned += 1
        for function, line in _findings(ast.parse(path.read_text(encoding="utf-8-sig"))):
            found.setdefault((relative.as_posix(), function), set()).add(line)
    assert scanned > 200
    unexpected = {f"{path}:{sorted(lines)} {function}" for (path, function), lines in found.items()
                  if (path, function) not in _ALLOWED}
    assert unexpected == set()
    assert set(_ALLOWED) <= set(found), "stale allow-list entry"
