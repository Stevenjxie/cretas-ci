"""B653: POST /api/smartbi/whatif/simulate tenant + price gate, through the real route.

Before 2026-12-10 the route read ``smart_bi_dynamic_data`` by upload id on a fresh
SQLAlchemy engine without the tenant GUC (the table's SELECT policy lets a NULL
``app.factory_id`` through), never checked who owns the upload, and returned the
baseline revenue / cost / gross profit with no price check.

The database here is one SQLite file holding both tables. It is reachable through
the shared pool (``smartbi.config.get_pg_pool``) *and* through
``sqlalchemy.create_engine`` so a regression back to a raw engine still reads real
rows and the cross-factory assertion still sees the leak; the SQL the route sends is
executed as written (only ``$n`` placeholders become ``?n``).
"""
from __future__ import annotations

import json
import re
import sqlite3
import time
from contextlib import asynccontextmanager

import jwt
import pytest
import sqlalchemy
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

import smartbi.config as smartbi_config
from auth_middleware import JWTAuthMiddleware
from smartbi.api import whatif

PATH = "/api/smartbi/whatif/simulate"
SECRET = "local-whatif-tenant-gate-signing-secret"
OWN, OTHER = "WHATIF-OWN", "WHATIF-OTHER"
OWN_UPLOAD, OTHER_UPLOAD = 11, 22
# Amounts chosen so they cannot collide with anything else in a response.
OWN_REVENUE, OWN_COST = 3200.57, 1234.51
OTHER_REVENUE, OTHER_COST = 8123.45, 6543.21
# ACC-C-1211-r2 B653: the production acceptance upload (three whole-number rows).
# Whole numbers are the shape that broke: pandas sums them to numpy.int64.
INT_UPLOAD = 33
INT_ROWS = (
    {"product": "QA-A", "quantity": 2, "revenue": 100, "cost": 60},
    {"product": "QA-B", "quantity": 3, "revenue": 200, "cost": 90},
    {"product": "QA-C", "quantity": 4, "revenue": 300, "cost": 150},
)
INT_REVENUE, INT_COST = 600, 300


def _headers(factory=OWN, role="finance_manager"):
    claims = {"role": role, "userId": 42, "exp": int(time.time()) + 120}
    if factory is not None:
        claims["factoryId"] = factory
    return {"Authorization": f"Bearer {jwt.encode(claims, SECRET, algorithm='HS256')}"}


class _Conn:
    def __init__(self, db):
        self._db = db

    async def fetch(self, sql, *args):
        cur = self._db.execute(re.sub(r"\$(\d+)", r"?\1", sql), args)
        names = [c[0] for c in cur.description]
        return [dict(zip(names, row)) for row in cur.fetchall()]


class _Pool:
    def __init__(self, db):
        self._db = db

    @asynccontextmanager
    async def acquire(self):
        yield _Conn(self._db)


@pytest.fixture
def db_file(tmp_path):
    path = tmp_path / "whatif.sqlite"
    db = sqlite3.connect(path)
    db.execute("CREATE TABLE smart_bi_pg_excel_uploads (id INTEGER PRIMARY KEY, factory_id TEXT NOT NULL)")
    db.execute("CREATE TABLE smart_bi_dynamic_data (id INTEGER PRIMARY KEY, factory_id TEXT NOT NULL,"
               " upload_id INTEGER NOT NULL, row_data TEXT NOT NULL)")
    for upload, factory, revenue, cost in ((OWN_UPLOAD, OWN, OWN_REVENUE, OWN_COST),
                                            (OTHER_UPLOAD, OTHER, OTHER_REVENUE, OTHER_COST)):
        db.execute("INSERT INTO smart_bi_pg_excel_uploads VALUES (?, ?)", (upload, factory))
        db.execute("INSERT INTO smart_bi_dynamic_data (factory_id, upload_id, row_data) VALUES (?, ?, ?)",
                   (factory, upload, json.dumps({"产品": "甲", "销售额": revenue, "成本": cost})))
    db.execute("INSERT INTO smart_bi_pg_excel_uploads VALUES (?, ?)", (INT_UPLOAD, OWN))
    for row in INT_ROWS:
        db.execute("INSERT INTO smart_bi_dynamic_data (factory_id, upload_id, row_data) VALUES (?, ?, ?)",
                   (OWN, INT_UPLOAD, json.dumps(row)))
    db.commit()
    db.close()
    return path


@pytest.fixture
async def client(monkeypatch, db_file):
    db = sqlite3.connect(db_file, check_same_thread=False)
    pool_calls = []

    async def pool():
        pool_calls.append(1)
        return _Pool(db)

    monkeypatch.setattr(smartbi_config, "get_pg_pool", pool)
    real_create_engine = sqlalchemy.create_engine
    monkeypatch.setattr(sqlalchemy, "create_engine", lambda *_a, **_k: real_create_engine(f"sqlite:///{db_file}"))

    price_calls = []

    async def prices(request, spec):
        price_calls.append((request.state.factory_id, spec))
        return spec == "SALES_OR_FINANCE" or request.state.role == "finance_manager"

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", prices)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(whatif.router, prefix="/api/smartbi/whatif")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as c:
        c.pool_calls, c.price_calls = pool_calls, price_calls
        yield c
    db.close()


def _body(upload_id, **extra):
    return {"uploadId": upload_id, "scenarios": [{"name": "s1", "priceChangePct": 10}], **extra}


async def test_other_factorys_upload_id_returns_no_data(client):
    response = await client.post(PATH, json=_body(OTHER_UPLOAD), headers=_headers(OWN))
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is False and body["costStructure"] is None and body["scenarios"] is None
    assert str(OTHER_REVENUE) not in response.text and str(OTHER_COST) not in response.text
    # Y must happen: the upload was actually looked up through the tenant pool.
    assert client.pool_calls


async def test_same_factory_with_price_permission_sees_amounts(client):
    response = await client.post(PATH, json=_body(OWN_UPLOAD, factoryId=OWN), headers=_headers(OWN))
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is True and body["amountsHidden"] is False
    assert body["costStructure"]["totalRevenue"] == OWN_REVENUE
    assert body["costStructure"]["totalCost"] == OWN_COST
    assert body["scenarios"][0]["currentRevenue"] == OWN_REVENUE
    assert body["scenarios"][0]["currentGrossProfit"] == round(OWN_REVENUE - OWN_COST, 2)
    assert client.price_calls == [(OWN, "UPLOAD")]


def _assert_masked(body):
    assert body["success"] is True and body["amountsHidden"] is True
    assert body["costStructure"] and all(v is None for v in body["costStructure"].values())
    scenario = body["scenarios"][0]
    assert (scenario["name"], scenario["priceChangePct"]) == ("s1", 10)
    # Inputs = what the caller sent (name, the scenario knobs); everything else in the
    # response is derived from the upload's money columns and must be null. The key set
    # comes from the response, so a newly added figure is covered without editing this list.
    inputs = {"name", "priceChangePct", "costChangePct", "trafficChangePct"}
    derived = set(scenario) - inputs
    # Guard against a vacuous loop: the four figures once missed here must be present.
    assert {"grossProfitImpact", "projectedGrossMargin", "revenueImpactPct",
            "grossProfitImpactPct"} <= derived
    for key in sorted(derived):
        assert scenario[key] is None, f"scenario[{key!r}] not masked: {scenario[key]!r}"
    assert body["sensitivityMatrix"] and all(
        c["grossProfit"] is None and c["grossMargin"] is None for c in body["sensitivityMatrix"])
    chart = body["comparisonChart"]
    assert chart["labels"] and all(v is None for k in ("revenues", "costs", "profits") for v in chart[k])


async def test_same_factory_without_price_permission_gets_null_amounts(client):
    response = await client.post(PATH, json=_body(OWN_UPLOAD), headers=_headers(OWN, role="warehouse_worker"))
    assert response.status_code == 200, response.text
    _assert_masked(response.json())
    assert str(OWN_REVENUE) not in response.text and str(OWN_COST) not in response.text
    assert client.price_calls == [(OWN, "UPLOAD")]


async def test_price_check_failure_masks_amounts(client, monkeypatch):
    async def broken(_request, spec):
        raise RuntimeError("java permission endpoint down")

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", broken)
    response = await client.post(PATH, json=_body(OWN_UPLOAD), headers=_headers(OWN))
    assert response.status_code == 200, response.text
    _assert_masked(response.json())
    assert str(OWN_REVENUE) not in response.text


async def test_caller_without_factory_is_rejected_before_any_read(client):
    response = await client.post(PATH, json=_body(OWN_UPLOAD, factoryId=OWN), headers=_headers(None))
    assert response.status_code == 401, response.text
    assert str(OWN_REVENUE) not in response.text
    assert client.pool_calls == []


async def test_body_factory_cannot_switch_tenant(client):
    response = await client.post(PATH, json=_body(OTHER_UPLOAD, factoryId=OTHER), headers=_headers(OWN))
    assert response.status_code == 403, response.text
    assert str(OTHER_REVENUE) not in response.text


async def test_whole_number_upload_returns_baseline_600_300_to_price_viewer(client):
    """ACC-C-1211-r2: this request answered HTTP 500 in production (upload 5364)."""
    response = await client.post(PATH, json=_body(INT_UPLOAD), headers=_headers(OWN))
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is True and body["amountsHidden"] is False
    assert body["costStructure"]["totalRevenue"] == INT_REVENUE
    assert body["costStructure"]["totalCost"] == INT_COST
    scenario = body["scenarios"][0]
    assert (scenario["currentRevenue"], scenario["currentCost"]) == (INT_REVENUE, INT_COST)
    assert scenario["currentGrossProfit"] == INT_REVENUE - INT_COST
    assert scenario["currentGrossMargin"] == 0.5
    baseline = body["comparisonChart"]["labels"].index("基准")
    assert body["comparisonChart"]["revenues"][baseline] == INT_REVENUE
    assert body["comparisonChart"]["costs"][baseline] == INT_COST
    assert client.price_calls == [(OWN, "UPLOAD")]


async def test_whole_number_upload_stays_masked_without_price_permission(client):
    response = await client.post(PATH, json=_body(INT_UPLOAD), headers=_headers(OWN, role="warehouse_worker"))
    assert response.status_code == 200, response.text
    _assert_masked(response.json())
    scenario = response.json()["scenarios"][0]
    assert scenario["currentCost"] is None and scenario["projectedCost"] is None
    # 600 / 300 must not appear anywhere, in any key, for a caller without price permission.
    assert not re.search(r"(?<![\d.])(600|300)(\.0+)?(?![\d.])", response.text), response.text
    assert client.price_calls == [(OWN, "UPLOAD")]
