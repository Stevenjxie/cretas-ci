"""B485: exercise both sales SQL paths over already imported upload batches."""

from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi import FastAPI, Request
from httpx import AsyncClient
from sqlalchemy import create_engine

from smartbi import config
from smartbi.database import connection
from smartbi_compat.api import analysis_sales as sales
from smartbi_compat.auth import AuthContext
from smartbi_compat.tenant import TenantType
from tests.java_price_policy_stub import install_price_policy

pytestmark = pytest.mark.api_endpoint("analysis_sales")


@pytest.fixture
def app(monkeypatch, tmp_path):
    # Separate connections in worker threads must see the same committed rows.
    engine = create_engine("sqlite:///" + (tmp_path / "sales.db").as_posix())
    with engine.begin() as db:
        db.exec_driver_sql("""
            CREATE TABLE smart_bi_sales_data (
                factory_id TEXT, upload_id INTEGER, order_date DATE,
                product_id TEXT, product_category TEXT, amount INTEGER,
                quantity INTEGER DEFAULT 1, profit INTEGER, cost INTEGER,
                monthly_target INTEGER, salesperson_name TEXT, customer_name TEXT
            )
        """)
        db.exec_driver_sql("""
            INSERT INTO smart_bi_sales_data
                (factory_id, upload_id, order_date, product_id, product_category, amount)
            VALUES
                ('F001', 101, '2026-10-31', 'a1', 'A', 11),
                ('F001', 202, '2026-10-31', 'b1', 'B', 23),
                ('F001', 101, '2026-11-01', 'a2', 'A', 37),
                ('F001', 202, '2026-11-01', 'b2', 'B', 53),
                ('F001', 202, '2026-11-02', 'b3', 'B', 97),
                ('F002', 303, '2026-10-31', 'x', 'X', 999)
        """)

    @asynccontextmanager
    async def acquire():
        yield object()

    monkeypatch.setattr(config, "get_cretas_pool", AsyncMock(
        return_value=SimpleNamespace(acquire=acquire)))
    monkeypatch.setattr(sales, "get_tenant_type", AsyncMock(return_value=TenantType.FACTORY))
    monkeypatch.setenv("SMARTBI_GOLD_READ_PRIMARY_ENABLED", "false")
    monkeypatch.setattr(sales, "_get_sync_engine", lambda: engine)
    monkeypatch.setattr(connection, "is_postgres_enabled", lambda: True)
    monkeypatch.setattr(connection, "get_cretas_db_context", engine.connect)

    async def analytics_reader(request: Request):
        auth = AuthContext(1, "tester", "F001", "factory_super_admin")
        request.state.auth_method = "jwt"
        request.state.user_id = auth.user_id
        request.state.factory_id = auth.factory_id
        request.state.role = auth.role
        return auth

    api = FastAPI()
    api.include_router(sales.router)
    api.dependency_overrides[sales.require_analytics_read] = analytics_reader
    try:
        yield api
    finally:
        engine.dispose()


def sales_policy(monkeypatch, allowed):
    return install_price_policy(
        monkeypatch, {"SALES_OR_FINANCE": allowed},
        identity={"factoryId": "F001", "userId": "1", "role": "factory_super_admin"},
    )


@pytest.mark.asyncio
async def test_sales_filters_both_uploads_in_summary_products_and_trend(app, monkeypatch):
    policy = sales_policy(monkeypatch, True)
    oct31, nov1 = "2026-10-31", "2026-11-01"
    # Categories identify contributions independently of the total.
    async with AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        for start, end, total, products, daily in [
            (oct31, oct31, 34, [("B", 23), ("A", 11)], [(oct31, 34)]),
            (nov1, nov1, 90, [("B", 53), ("A", 37)], [(nov1, 90)]),
            (oct31, nov1, 124, [("B", 76), ("A", 48)], [(oct31, 34), (nov1, 90)]),
        ]:
            response = await client.get(
                "/api/mobile/F001/smart-bi/analysis/sales",
                params={"startDate": start, "endDate": end},
            )
            assert response.status_code == 200
            data = response.json()["data"]
            cards = data["overview"]["kpiCards"]
            assert [c["rawValue"] for c in cards if c["key"] == "SALES_AMOUNT"] == [total]
            assert [(p["name"], p["value"]) for p in data["productRanking"]] == products
            assert [(p["date"], p["amount"]) for p in data["trendChart"]["data"]] == daily
    assert policy.asked == ["SALES_OR_FINANCE"] * 3


@pytest.mark.asyncio
async def test_sales_hides_both_uploads_amounts_when_denied(app, monkeypatch):
    policy = sales_policy(monkeypatch, False)
    async with AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        response = await client.get(
            "/api/mobile/F001/smart-bi/analysis/sales",
            params={"startDate": "2026-10-31", "endDate": "2026-11-01"},
        )
    assert policy.asked == ["SALES_OR_FINANCE"]
    assert response.status_code == 200
    data = response.json()["data"]
    assert data["amountsHidden"] is True
    assert all(card["key"] != "SALES_AMOUNT" for card in data["overview"]["kpiCards"])
    assert data["productRanking"] == []
    assert data["trendChart"] == {}
