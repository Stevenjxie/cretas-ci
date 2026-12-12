"""B694 R2: /api/smartbi/factory/cost-structure through the real app (real JWTAuthMiddleware + real route).

The Java customer dashboard reads the factory production-cost rollup as a verified service principal
(X-Internal-Secret + X-Factory-Id, no user identity) and decides process secret / display itself.
Asserted here, on the real ASGI stack, with only the Gold pool faked:

* no / wrong / blank-configured secret: the internal branch is never taken -> 401 (no JWT either);
* valid secret + X-Factory-Id, no user identity: unstripped rollup of THAT factory only (RLS GUC = that factory,
  another factory's rows never appear);
* valid secret + X-User-Id or Authorization: judged as that user (non-price role -> stripped; price role ->
  process-secret authority without a usable identity -> fails closed), never the service read.
"""
from __future__ import annotations

from datetime import date
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient

SECRET = "b694-r2-internal-secret"
URL = "/api/smartbi/factory/cost-structure"
F_A, F_B = "F006", "F999"


def _row(factory, day, mat, lab, eq, oth):
    total = Decimal(mat) + Decimal(lab) + Decimal(eq) + Decimal(oth)
    return {
        "factory_id": factory, "stat_date": day, "product_type_id": None, "batch_count": 1,
        "total_planned_qty": Decimal("10"), "total_actual_qty": Decimal("10"), "total_good_qty": Decimal("9"),
        "avg_yield_rate": Decimal("90"),
        "total_material_cost": Decimal(mat), "total_labor_cost": Decimal(lab),
        "total_equipment_cost": Decimal(eq), "total_other_cost": Decimal(oth), "total_cost": total,
        "version": 1, "updated_at": None,
    }


GOLD = [
    _row(F_A, date(2026, 9, 20), "3100.13", "1200.20", "300.10", "200.20"),
    _row(F_A, date(2026, 10, 8), "2200.37", "800.50", "200.30", "100.30"),
    _row(F_B, date(2026, 9, 21), "777777.77", "1.00", "1.00", "1.00"),
]


class _Conn:
    def __init__(self, log):
        self.log = log

    def transaction(self):
        class _Tx:
            async def __aenter__(self_inner):
                return self_inner

            async def __aexit__(self_inner, *exc):
                return False
        return _Tx()

    async def execute(self, sql, *args):
        if "set_config" in sql:
            self.log["guc"].append(args[0])

    async def fetch(self, sql, *args):
        factory = args[0]
        self.log["fetch_factories"].append(factory)
        if "agg_factory_batch_daily" not in sql:
            return []  # Silver quantity reconciliation: not under test here
        if "product_type_id IS NULL" in sql:
            return [r for r in GOLD if r["factory_id"] == factory]
        return []  # per-product rows (process-secret scope): none


@pytest.fixture
def app_client(monkeypatch):
    log = {"guc": [], "fetch_factories": []}

    class _Pool:
        def acquire(self):
            class _Ctx:
                async def __aenter__(self_inner):
                    return _Conn(log)

                async def __aexit__(self_inner, *exc):
                    return False
            return _Ctx()

    async def get_pg_pool():
        return _Pool()

    import smartbi.config
    monkeypatch.setattr(smartbi.config, "get_pg_pool", get_pg_pool)
    from main import app
    from auth_middleware import JWTAuthMiddleware
    assert any(m.cls is JWTAuthMiddleware for m in app.user_middleware), "real auth middleware is installed"
    return TestClient(app, raise_server_exceptions=True), log


def _get(client, headers):
    return client.get(URL, params={"startDate": "2026-01-01", "endDate": "2026-12-31"}, headers=headers)


@pytest.mark.parametrize("configured, sent", [
    (SECRET, None),                 # no X-Internal-Secret
    (SECRET, "wrong-secret"),       # wrong secret
    (None, SECRET),                 # INTERNAL_API_SECRET unset
    ("", SECRET),                   # INTERNAL_API_SECRET blank
    ("   ", "x"),                   # configured but a different value
])
def test_without_a_matching_internal_secret_the_route_is_401(app_client, monkeypatch, configured, sent):
    client, log = app_client
    if configured is None:
        monkeypatch.delenv("INTERNAL_API_SECRET", raising=False)
    else:
        monkeypatch.setenv("INTERNAL_API_SECRET", configured)
    headers = {"X-Factory-Id": F_A}
    if sent is not None:
        headers["X-Internal-Secret"] = sent
    response = _get(client, headers)
    assert response.status_code == 401, response.text
    assert "3100.13" not in response.text and "5300.5" not in response.text
    assert log["fetch_factories"] == []  # the route never ran


def test_service_read_gets_the_unstripped_rollup_of_its_factory_only(app_client, monkeypatch):
    client, log = app_client
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    response = _get(client, {"X-Internal-Secret": SECRET, "X-Factory-Id": F_A})
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is True
    summary = body["data"]["summary"]
    assert summary["totalMaterialCost"] == pytest.approx(5300.50)
    assert summary["totalLaborCost"] == pytest.approx(2000.70)
    assert summary["totalEquipmentCost"] == pytest.approx(500.40)
    assert summary["totalOtherCost"] == pytest.approx(300.50)
    assert summary["totalCost"] == pytest.approx(8102.10)
    assert "costScope" not in body["data"]
    assert [r["factoryId"] for r in body["data"]["rows"]] == [F_A, F_A]
    assert "777777.77" not in response.text  # the other factory's rows never appear
    assert set(log["guc"]) == {F_A} and set(log["fetch_factories"]) == {F_A}


def test_service_read_for_the_other_factory_sees_only_that_factory(app_client, monkeypatch):
    client, log = app_client
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    body = _get(client, {"X-Internal-Secret": SECRET, "X-Factory-Id": F_B}).json()
    assert body["data"]["summary"]["totalMaterialCost"] == pytest.approx(777777.77)
    assert [r["factoryId"] for r in body["data"]["rows"]] == [F_B]
    assert set(log["guc"]) == {F_B}


@pytest.mark.parametrize("identity", [
    {"X-User-Id": "42", "X-User-Role": "operator"},             # internal call for a non-price user
    {"Authorization": "Bearer caller-token", "X-User-Role": "operator"},
    {"X-User-Id": "42", "X-User-Role": "factory_super_admin"},  # price role, but the authority needs a bearer
    {"Authorization": "Bearer caller-token", "X-User-Role": "factory_super_admin"},
])
def test_a_call_carrying_a_user_identity_is_judged_as_that_user(app_client, monkeypatch, identity):
    client, _ = app_client
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    from smartbi.services.factory_charts import cost_authorization

    async def deny(*_args, **_kwargs):
        raise cost_authorization.CostAuthorizationError("java authority unavailable")
    monkeypatch.setattr(cost_authorization, "authorize_batches", deny)
    response = _get(client, {"X-Internal-Secret": SECRET, "X-Factory-Id": F_A, **identity})
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    assert data["summary"]["totalCost"] is None
    assert all(r["totalCost"] is None and r["totalMaterialCost"] is None for r in data["rows"])
    assert "5300.5" not in response.text and "3100.13" not in response.text
