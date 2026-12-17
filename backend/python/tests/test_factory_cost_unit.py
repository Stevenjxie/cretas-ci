"""Unit contract for factory cost quantities: source units are not guessed."""
from datetime import date
from types import SimpleNamespace

import pytest


@pytest.mark.parametrize(("endpoint", "data"), [
    ("yield-trend", {"trend": []}),
    ("cost-structure", {"rows": [], "summary": {}}),
    ("product-cost-compare", {"products": []}),
])
def test_empty_production_endpoint_localizes_message(monkeypatch, endpoint, data):
    from unittest.mock import AsyncMock

    from fastapi import FastAPI
    from fastapi.testclient import TestClient

    from smartbi.api import factory_production_gold as gold

    monkeypatch.setattr(gold, "_get_factory_id", lambda _: "SYNTH-FACTORY")
    monkeypatch.setattr(gold, "_query_gold", AsyncMock(return_value=([], None)))
    monkeypatch.setattr(gold, "_query_fact_product_rows", AsyncMock(return_value=([], None)))
    app = FastAPI()
    app.include_router(gold.router, prefix="/api/smartbi")

    with TestClient(app) as client:
        for language, message in (
            ("it-IT", "Nessun dato di produzione disponibile"),
            ("zh-CN", "暂无生产数据"),
        ):
            response = client.get(f"/api/smartbi/factory/{endpoint}", headers={"Accept-Language": language})
            assert response.status_code == 200
            assert response.json() == {"success": True, "data": data, "message": message}


@pytest.mark.asyncio
@pytest.mark.parametrize("role", ["production_manager", "finance_manager", "viewer"])
async def test_batch_amounts_require_java_finance_grant(monkeypatch, role):
    import httpx
    from smartbi.api import factory_production_gold as gold
    from smartbi.services.factory_charts import cost_authorization as auth

    calls = []

    async def decision(self, url, *, json, headers):
        assert url.endswith("/F006/smart-bi/cost-product-access")
        assert headers["Authorization"] == "Bearer synthetic"
        calls.append(json["productIds"])
        if role != "finance_manager":
            return httpx.Response(403)
        return httpx.Response(200, json={"success": True, "data": {
            "factoryId": "F006", "userId": 7, "allowedProductIds": json["productIds"],
            "unscopedCostAllowed": True}})

    monkeypatch.setattr(auth, "java_base_url", lambda: "http://test.invalid")
    monkeypatch.setattr(httpx.AsyncClient, "post", decision)
    rows = [_fact("Z", "kg", 10, 1622), _fact("A", "kg", 20, 400)]
    rows[0].update(labor_cost=322, material_cost=1300)
    monkeypatch.setattr(gold, "_query_fact_product_rows", lambda *args: _rows(rows))
    request = SimpleNamespace(state=SimpleNamespace(factory_id="F006", user_id=7, role=role),
                              headers={"authorization": "Bearer synthetic"})
    products = (await gold.product_cost_compare(request, None, None))["data"]["products"]
    z = next(p for p in products if p["productTypeId"] == "Z")
    assert z["totalActualQty"] == 10
    if role == "finance_manager":
        assert (z["totalCost"], z["totalLaborCost"], z["costPerUnit"]) == (1622, 322, 162.2)
        assert products[0] == z
    else:
        assert all(p[key] is None for p in products for key in gold._PRODUCT_COST_FIELDS)
        assert products[0]["productTypeId"] == "A"
        if role == "production_manager":
            assert calls == [["A", "Z"]]
            assert "无权查看成本" in z["processSecret"]["message"]


def _request():
    return SimpleNamespace(state=SimpleNamespace(factory_id="F006", role="factory_super_admin"))


def _fact(pid, unit, qty, cost):
    return {
        "product_type_id": pid,
        "unit": unit,
        "planned_qty": qty,
        "actual_qty": qty,
        "good_qty": qty,
        "yield_rate": 100,
        "material_cost": cost,
        "labor_cost": None,
        "equipment_cost": None,
        "other_cost": None,
        "total_cost": cost,
        "stat_date": date(2026, 11, 5),
        "batch_count": 1,
    }


@pytest.mark.asyncio
async def test_product_compare_keeps_mixed_units_and_cost_per_source_unit(monkeypatch):
    from smartbi.api import factory_production_gold as gold

    rows = [_fact("BEEF", "盒", 100, 1622), _fact("BEEF", "kg", 20, 400)]
    monkeypatch.setattr(gold, "_query_fact_product_rows", lambda *args: _rows(rows))
    monkeypatch.setattr(gold.process_secret, "resolve_cost_scope", _full_scope)

    products = (await gold.product_cost_compare(_request(), None, None))["data"]["products"]

    by_unit = {item["unit"]: item for item in products}
    assert by_unit["盒"]["totalActualQty"] == pytest.approx(100)
    assert by_unit["盒"]["costPerUnit"] == pytest.approx(16.22)
    assert by_unit["kg"]["totalActualQty"] == pytest.approx(20)
    assert by_unit["kg"]["costPerUnit"] == pytest.approx(20)


@pytest.mark.asyncio
async def test_cost_structure_marks_mixed_units_instead_of_calling_them_kg(monkeypatch):
    from smartbi.api import factory_production_gold as gold

    day = date(2026, 11, 5)
    rollup = {"stat_date": day, "factory_id": "F006", "product_type_id": None,
              "batch_count": 2, "total_planned_qty": 120, "total_actual_qty": 120,
              "total_good_qty": 120, "avg_yield_rate": 100,
              "total_material_cost": 2022, "total_labor_cost": None,
              "total_equipment_cost": None, "total_other_cost": None,
              "total_cost": 2022, "version": 1, "updated_at": None}
    facts = [_fact("BEEF", "盒", 100, 1622), _fact("BEEF", "kg", 20, 400)]
    monkeypatch.setattr(gold, "_query_gold", lambda *args, **kwargs: _rows([rollup]))
    monkeypatch.setattr(gold, "_query_fact_product_rows", lambda *args: _rows(facts))
    monkeypatch.setattr(gold, "_scope_rollup_costs", _no_scope_rollup)

    data = (await gold.cost_structure(_request(), None, None))["data"]
    assert data["summary"]["totalActualQty"] is None
    assert data["summary"]["quantityByUnit"] == {"盒": 100, "kg": 20}
    assert data["rows"][0]["actualQtyByUnit"] == {"盒": 100, "kg": 20}


async def _rows(rows):
    return rows, None


async def _full_scope(*args, **kwargs):
    return SimpleNamespace(is_full=True, is_unavailable=False, allows=lambda _pid: True)


async def _no_scope_rollup(*args, **kwargs):
    return None


@pytest.mark.asyncio
async def test_fact_query_executes_against_row_grain_schema_without_aggregate_columns(monkeypatch):
    """Exercise the SQL: Silver has one row per batch, no batch_count column."""
    import sqlite3
    from contextlib import asynccontextmanager
    from smartbi import config
    from smartbi.api import factory_production_gold as gold

    db = sqlite3.connect(":memory:")
    db.row_factory = sqlite3.Row
    db.execute("""CREATE TABLE fact_production_batch (
        factory_id TEXT, product_type_id TEXT, unit TEXT, planned_qty REAL,
        actual_qty REAL, good_qty REAL, yield_rate REAL, material_cost REAL,
        labor_cost REAL, equipment_cost REAL, other_cost REAL, total_cost REAL,
        stat_date TEXT)""")
    db.execute("INSERT INTO fact_production_batch VALUES ('F006','BEEF','盒',4,4,4,100,60,5,0,0,65,'2026-11-05')")
    db.execute("INSERT INTO fact_production_batch VALUES ('F005','PRIVATE','kg',9,9,9,100,900,0,0,0,900,'2026-11-05')")

    @asynccontextmanager
    async def context(value=None):
        yield value

    class Connection:
        transaction = lambda self: context()

        async def execute(self, sql, factory_id):
            assert "set_config('app.factory_id'" in sql
            assert factory_id == 'F006'

        async def fetch(self, sql, *params):
            return [dict(row) for row in db.execute(sql, params)]

    connection = Connection()
    pool = SimpleNamespace(acquire=lambda: context(connection))

    async def get_pool():
        return pool

    monkeypatch.setattr(config, 'get_pg_pool', get_pool)
    rows, error = await gold._query_fact_product_rows('F006', None, None)
    db.close()
    assert error is None
    assert len(rows) == 1
    assert rows[0]['product_type_id'] == 'BEEF'
    assert rows[0]['unit'] == '盒'
    assert rows[0]['batch_count'] == 1


@pytest.mark.asyncio
async def test_unit_source_query_failure_is_an_error_not_a_mixed_quantity_fallback(monkeypatch):
    from smartbi.api import factory_production_gold as gold
    monkeypatch.setattr(gold, '_query_gold', lambda *args, **kwargs: _rows([{}]))

    async def unavailable(*args):
        return None, 'source quantity unavailable'

    monkeypatch.setattr(gold, '_query_fact_product_rows', unavailable)
    # Use a valid Gold row so the source-unit failure, not row conversion, is tested.
    monkeypatch.setattr(gold, '_row_to_dict', lambda _row: {})
    response = await gold.cost_structure(_request(), None, None)
    assert response['success'] is False
    assert response['data'] is None
    assert 'source quantity unavailable' in response['message']
