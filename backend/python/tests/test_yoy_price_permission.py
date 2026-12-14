"""B150 选 A (BI-PRICE-R3-1209 二审 R3): /api/smartbi/yoy-comparison follows the configured price check.

Real FastAPI route; only the price lookup and the database pool are replaced.
Without price permission every amount row comes back with null values and masked=True,
the revenue / net-profit summary is null (never 0), and quantity rows keep their numbers.
"""
import json
from contextlib import asynccontextmanager
from types import SimpleNamespace

import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
from starlette.middleware.base import BaseHTTPMiddleware

from smartbi.api import yoy

FACTORY = "F-YOY-R3"
CURRENT = [{"销售额": "93210", "项目": "营业收入", "本期": 98765.43}, {"项目": "净利润", "本期": 51234.57},
           {"销售额": "93210", "项目": "销量 (KG)", "本期": 120}]
PREVIOUS = [{"销售额": "91234", "项目": "营业收入", "本期": 87654.32}, {"项目": "净利润", "本期": 41234.56},
            {"销售额": "91234", "项目": "销量 (KG)", "本期": 100}]
MONEY = ("98765", "87654", "51234", "41234", "93210", "91234")


class _Identity(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        request.state.auth_method = "jwt"
        request.state.factory_id = FACTORY
        request.state.role = "viewer"
        request.state.user_id = "42"
        return await call_next(request)


class _Conn:
    async def execute(self, *_a):
        return None

    async def fetchrow(self, _sql, upload_id):
        return {"id": upload_id, "file_name": "a.xlsx", "sheet_name": "利润表", "created_at": None}

    async def fetch(self, _sql, upload_id):
        rows = CURRENT if upload_id == 1 else PREVIOUS
        return [{"row_data": json.dumps(row, ensure_ascii=False)} for row in rows]


class _Pool:
    @asynccontextmanager
    async def acquire(self):
        yield _Conn()


@pytest.fixture
async def entry(monkeypatch):
    import smartbi.config as config

    policy = SimpleNamespace(allowed=False, error=None, calls=0)

    async def price_check(_request, spec):
        policy.spec = spec
        policy.calls += 1
        if policy.error:
            raise policy.error
        return policy.allowed if spec == "UPLOAD" else True

    async def pool():
        return _Pool()

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", price_check)
    monkeypatch.setattr(config, "get_settings", lambda: SimpleNamespace(postgres_enabled=True))
    monkeypatch.setattr(config, "get_pg_pool", pool)
    app = FastAPI()
    app.add_middleware(_Identity)
    app.include_router(yoy.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield SimpleNamespace(client=client, policy=policy)


async def _compare(entry):
    response = await entry.client.post("/api/smartbi/yoy-comparison", json={"upload_id": 1, "compare_upload_id": 2})
    assert response.status_code == 200, response.text
    assert entry.policy.spec == "UPLOAD"
    return response.json(), response.text


def _row(body, label):
    return next(item for item in body["comparison"] if item["label"] == label)


async def test_yoy_without_price_permission_masks_amount_rows_and_summary(entry):
    body, text = await _compare(entry)
    assert entry.policy.calls == 1 and body["success"] is True, body
    for needle in MONEY:
        assert needle not in text, f"{needle} leaked: {text}"
    assert body["priceRestricted"] is True
    for label in ("营业收入", "净利润"):
        item = _row(body, label)
        assert item["masked"] is True
        assert item["current_value"] is None and item["previous_value"] is None and item["yoy_growth"] is None
    assert body["summary"] and all(value is None for value in body["summary"].values())
    qty = _row(body, "销量 (KG)")
    assert qty["masked"] is False and qty["current_value"] == 120 and qty["yoy_growth"] == 20.0
    assert qty["measure_kind"] == "quantity" and qty["unit"] == "KG"


async def test_yoy_with_price_permission_keeps_amounts(entry):
    entry.policy.allowed = True
    body, _ = await _compare(entry)
    assert body.get("priceRestricted") is None
    assert _row(body, "营业收入")["current_value"] == 98765.43 and _row(body, "营业收入")["masked"] is False
    assert body["summary"]["net_profit_current"] == 51234.57


async def test_yoy_price_check_failure_fails_closed(entry):
    entry.policy.error = RuntimeError("java unreachable")
    body, text = await _compare(entry)
    assert body["priceRestricted"] is True
    for needle in MONEY:
        assert needle not in text
