"""B150 选 A (BI-EXCEL-PARSE-1210, 三审 N2): GET /api/smartbi/excel/auto-parse-status/{id} preview rows.

Real FastAPI route; only the price lookup and the database session are replaced.
Without price permission (or when the check fails, or for a platform account) every amount column of
previewData comes back null and is listed in maskedColumns (never 0); quantity / product columns stay.
An upload of another factory is 404 and returns no row at all.
"""
import json
from datetime import datetime
from pathlib import Path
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
        return [(dict(row),) for row in self.db.rows] if self.filters == {"upload_id": self.db.upload.id} else []


class _Db:
    def __init__(self):
        self.rows = ROWS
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
    policy = SimpleNamespace(allowed=False, error=None, calls=0, specs=[])
    db = _Db()

    async def price_check(_request, spec):
        policy.specs.append(spec)
        policy.calls += 1
        if spec == "SALES_OR_FINANCE":
            return True
        if policy.error:
            raise policy.error
        return policy.allowed

    from smartbi.services import insight_price_visibility

    monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices_for_spec", price_check)
    monkeypatch.setattr(excel_async, "SessionLocal", lambda: db)
    _Identity.identity = dict(JWT_USER)
    app = FastAPI()
    app.add_middleware(_Identity)
    app.include_router(excel_async.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield SimpleNamespace(client=client, policy=policy, db=db)
    assert policy.specs == ["UPLOAD"] * policy.calls


async def _status(entry, upload_id=91):
    return await entry.client.get(f"/api/smartbi/excel/auto-parse-status/{upload_id}")


@pytest.mark.parametrize("allowed", [False, True])
async def test_streamed_sales_preview(entry, allowed):
    # B654 stage workbook and stream-worker JSONB, including digit-bearing product names.
    rows = [{"日期": f"2026-12-0{i}", "产品名称": f"QA-STAGE-1213-{i}", "销售数量": 10 * i,
             "销售收入": 120 * i, "销售成本": 60 * i} for i in range(1, 4)]
    upload = entry.db.upload
    entry.db.rows = rows
    upload.row_count, upload.column_count = len(rows), len(rows[0])
    upload.context_info = {"headers": list(rows[0]), "streamPersist": True}
    upload.field_mappings = {"日期": "time_period", "产品名称": "产品名称", "销售成本": "cost",
                             "销售收入": "revenue", "销售数量": "sales_quantity"}
    entry.policy.allowed = allowed
    response = await _status(entry)
    assert response.status_code == 200
    body = response.json()
    # The mounted Web regression consumes this same route response.
    assert body["previewData"] == (rows if allowed else [dict(row, 销售收入=None, 销售成本=None) for row in rows])
    assert [(m["originalColumn"], m["standardField"]) for m in body["fieldMappings"]] == [
        (key, upload.field_mappings[key]) for key in rows[0]
    ]
    if allowed:
        assert "maskedColumns" not in body and "priceRestricted" not in body
    else:
        assert set(body["maskedColumns"]) == {"销售收入", "销售成本"}
        assert body == json.loads((Path(__file__).parent / "fixtures/excel_async_viewer.json").read_text("utf-8"))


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


@pytest.mark.parametrize("unsafe", [
    "USD-120", "PRICE-120", "QA-USD-120", "QA_COST_120", "成本120", "120.50", "120",
])
async def test_one_unsafe_product_masks_only_that_cell(entry, unsafe):
    entry.db.rows = [{"产品名称": "QA-STAGE-1213-1"}, {"产品名称": unsafe}]
    body = (await _status(entry)).json()
    assert body["maskedColumns"] == ["产品名称"]
    assert body["previewData"] == [{"产品名称": "QA-STAGE-1213-1"}, {"产品名称": None}]


@pytest.mark.parametrize("mixed", [None, "¥1,234", "1,234", "USD-120", "QA_COST_120"])
async def test_upload_5306_cell_preview_keeps_whole_column_summary_veto(entry, mixed):
    from smartbi.api.insight import _restricted_summary_rows

    safe = {"订单日期": "2026-12-14", "产品名称": "鸡腿", "产品编码": "P00123",
            "客户名称": "华东食品", "省份": "浙江", "区域": "华东", "销售数量": 3, "币种": "CNY"}
    hidden = {"销售单价": 10, "销售金额": 30, "销售成本": 18, "销售毛利": 12, "金额单位": "万元"}
    rows = [dict(safe, **hidden), dict(safe, **hidden, 币种="人民币")]
    if mixed:
        rows[1]["产品编码"] = mixed
        hidden["产品编码"] = None
    entry.db.rows = rows
    body = (await _status(entry)).json()
    assert set(body["maskedColumns"]) == set(hidden)
    preview = [dict(row, **dict.fromkeys(hidden)) for row in rows]
    preview[0]["产品编码"] = "P00123"
    assert body["previewData"] == preview
    projected, _ = _restricted_summary_rows(rows)
    assert projected == [{k: v for k, v in row.items() if k not in hidden} for row in rows]


async def test_currency_requires_only_currency_text_and_metadata_cannot_override_money(entry):
    from smartbi.api.insight import _restricted_summary_rows
    from smartbi.services.dashboard_price_projection import monetary_fields

    rows = [{"币种": "USD", "客户名称": "华东", "状态": "完成", "产品编码": 123},
            {"币种": "说明", "客户名称": "华南", "状态": "处理中", "产品编码": 456}]
    entry.db.rows = rows
    assert (await _status(entry)).json()["maskedColumns"] == ["币种"]
    veto = monetary_fields([("币种", "currency_code", "STRING", "dimension", None),
                            ("客户名称", "cost", "STRING", "dimension", None)])
    assert veto == {"客户名称"}
    projected, masked = _restricted_summary_rows(rows, veto)
    assert set(masked) == {"币种", "客户名称"}
    assert projected == [{"状态": "完成", "产品编码": 123}, {"状态": "处理中", "产品编码": 456}]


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
