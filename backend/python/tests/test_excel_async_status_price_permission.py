"""B150 选 A (BI-EXCEL-PARSE-1210, 三审 N2): GET /api/smartbi/excel/auto-parse-status/{id} preview rows.

Real FastAPI route; only the price lookup and the database session are replaced.
Without price permission (or when the check fails, or for a platform account) every amount column of
previewData comes back null and is listed in maskedColumns (never 0); quantity / product columns stay.
An upload of another factory is 404 and returns no row at all.
"""
from datetime import datetime
from types import SimpleNamespace

import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
from starlette.middleware.base import BaseHTTPMiddleware

from smartbi.api import excel_async
from smartbi.database.models import SmartBiPgExcelUpload

FACTORY = "F-PARSE-N2"
ROWS = [
    {"产品名称": "鸡腿", "数量": 120, "销售额": 98765.43, "成本": 51234.57},
    {"产品名称": "鸡翅", "数量": 80, "销售额": 87654.32, "成本": 41234.56},
]
MONEY = ("98765", "87654", "51234", "41234")


class _Identity(BaseHTTPMiddleware):
    identity: dict = {}

    async def dispatch(self, request: Request, call_next):
        for key, value in self.identity.items():
            setattr(request.state, key, value)
        return await call_next(request)


class _Query:
    def __init__(self, db, model):
        self.db, self.model, self.filters = db, model, {}

    def filter_by(self, **filters):
        self.filters = filters
        return self

    def order_by(self, *_a):
        return self

    def limit(self, _n):
        return self

    def first(self):
        upload = self.db.upload
        # Behaves like the real filter: only what the route asks for is checked.
        if all(getattr(upload, key) == value for key, value in self.filters.items()):
            return upload
        return None

    def all(self):
        self.db.row_reads += 1
        return [(dict(row),) for row in ROWS] if self.filters == {"upload_id": self.db.upload.id} else []


class _Db:
    def __init__(self):
        self.upload = SimpleNamespace(
            id=91, factory_id=FACTORY, upload_status="COMPLETED", file_name="orders.xlsx",
            row_count=2, column_count=4, created_at=datetime(2026, 12, 10), updated_at=None,
            detected_table_type="sales", field_mappings={}, context_info={"headers": list(ROWS[0])},
        )
        self.row_reads = 0

    def query(self, model):
        return _Query(self, model)

    def close(self):
        return None


JWT_USER = {"auth_method": "jwt", "factory_id": FACTORY, "role": "viewer", "user_id": "42"}


@pytest.fixture
async def entry(monkeypatch):
    policy = SimpleNamespace(allowed=False, error=None, calls=0)
    db = _Db()

    async def price_check(_request):
        policy.calls += 1
        if policy.error:
            raise policy.error
        return policy.allowed

    from smartbi.services import insight_price_visibility

    monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices", price_check)
    monkeypatch.setattr(excel_async, "SessionLocal", lambda: db)
    _Identity.identity = dict(JWT_USER)
    app = FastAPI()
    app.add_middleware(_Identity)
    app.include_router(excel_async.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield SimpleNamespace(client=client, policy=policy, db=db)


async def _status(entry, upload_id=91):
    return await entry.client.get(f"/api/smartbi/excel/auto-parse-status/{upload_id}")


def _assert_masked(body, text):
    assert body["priceRestricted"] is True
    assert set(body["maskedColumns"]) == {"销售额", "成本"}
    for row in body["previewData"]:
        assert row["销售额"] is None and row["成本"] is None
    assert [row["数量"] for row in body["previewData"]] == [120, 80]
    assert [row["产品名称"] for row in body["previewData"]] == ["鸡腿", "鸡翅"]
    assert not any(money in text for money in MONEY)


async def test_price_visible_user_sees_amounts(entry):
    entry.policy.allowed = True
    response = await _status(entry)
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["previewData"][0]["销售额"] == 98765.43
    assert body["previewData"][1]["成本"] == 41234.56
    assert "maskedColumns" not in body and "priceRestricted" not in body
    assert entry.policy.calls == 1


async def test_user_without_price_permission_gets_amounts_masked(entry):
    entry.policy.allowed = False
    response = await _status(entry)
    assert response.status_code == 200, response.text
    _assert_masked(response.json(), response.text)
    assert entry.policy.calls == 1


async def test_failing_price_check_masks(entry):
    entry.policy.error = RuntimeError("java down")
    response = await _status(entry)
    assert response.status_code == 200, response.text
    _assert_masked(response.json(), response.text)
    assert entry.policy.calls == 1


async def test_platform_account_is_masked_even_if_check_allows(entry):
    entry.policy.allowed = True
    _Identity.identity = {**JWT_USER, "verified_platform_actor": True}
    response = await _status(entry)
    assert response.status_code == 200, response.text
    _assert_masked(response.json(), response.text)


async def test_other_factory_upload_returns_no_data(entry):
    entry.policy.allowed = True
    _Identity.identity = {**JWT_USER, "factory_id": "F-OTHER"}
    response = await _status(entry)
    assert response.status_code == 404
    assert not any(money in response.text for money in MONEY)
    assert "鸡腿" not in response.text
    assert entry.db.row_reads == 0


@pytest.mark.parametrize("user_id, headers", [
    ("42", {}),
    (None, {"X-User-Id": "42"}),
    (None, {"Authorization": "Bearer user-token"}),
])
async def test_internal_call_carrying_a_user_is_judged_and_masked(entry, user_id, headers):
    """Review F3: an internal call made on behalf of a user is not the Java persistence poller."""
    entry.policy.allowed = False
    _Identity.identity = {"auth_method": "internal", "factory_id": FACTORY, "user_id": user_id, "role": "viewer"}
    response = await entry.client.get("/api/smartbi/excel/auto-parse-status/91", headers=headers)
    assert response.status_code == 200, response.text
    _assert_masked(response.json(), response.text)
    assert entry.policy.calls == 1


async def test_java_service_principal_keeps_full_rows_for_persistence(entry):
    """Java PythonSmartBIClient.parseExcelViaAsync polls with the internal secret and no user, then persists rows."""
    entry.policy.allowed = False
    _Identity.identity = {"auth_method": "internal", "factory_id": FACTORY, "user_id": None}
    response = await _status(entry)
    assert response.status_code == 200, response.text
    assert response.json()["previewData"][0]["销售额"] == 98765.43
    assert entry.policy.calls == 0
