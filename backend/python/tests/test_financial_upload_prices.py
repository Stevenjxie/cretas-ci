"""Real dashboard routes and financial builders. Replace only storage, Java and file rendering."""
import json
from contextlib import asynccontextmanager

import httpx
import pytest
from fastapi import FastAPI

from smartbi.api import financial_dashboard as dashboard
from smartbi.services import insight_price_visibility as visibility
from smartbi.tests.test_financial_data import SAMPLE_FINANCIAL_DATA


class Upload:
    @asynccontextmanager
    async def acquire(self):
        yield self

    async def fetchval(self, sql, upload, factory):
        assert (upload, factory) == (5306, "F006")
        return True

    async def fetch(self, sql, upload, factory):
        assert (upload, factory) == (5306, "F006")
        if "smart_bi_pg_field_definitions" in sql:
            return [("重量", "销售金额", None, None, None)]
        rows = [dict(row, 产品=name, 数量=count, 重量=71234, 单价="98765.43")
                for row, name, count in zip(SAMPLE_FINANCIAL_DATA, ["甲", "乙", "丙"], [127, 128, 129])]
        if "key_name" in sql:
            return [{"key_name": key} for key in rows[0]]
        return [{"row_data": row, "sheet_name": "收入"} for row in rows]


@pytest.mark.parametrize("path", ["generate", "batch", "export-ppt", "export-pdf"])
@pytest.mark.parametrize("case", ["viewer", "admin", "department", "personal", "revoked", "error", "old"])
async def test_dashboard_upload(monkeypatch, path, case):
    role = {"admin": "factory_super_admin", "department": "department_admin",
            "revoked": "department_admin"}.get(case, "viewer")
    visible = case in ("admin", "department", "personal")
    checks = []

    async def java(self, url, *, params, headers):
        checks.append(params)
        spec = params.get("spec", "SALES_OR_FINANCE")
        allowed = (visible or case == "old") if spec == "UPLOAD" else not visible
        return httpx.Response(503 if case == "error" else 200, request=httpx.Request("GET", url),
                              headers={} if case == "old" else {"X-Insight-Price-Spec": spec},
                              json={"success": True, "data": {"allowed": allowed}})

    async def pool():
        return Upload()

    def render(self, **kwargs):
        return json.dumps(kwargs, ensure_ascii=False).encode()

    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr(visibility, "java_base_url", lambda: "http://test-java")
    monkeypatch.setenv("INTERNAL_API_SECRET", "test-only")
    monkeypatch.setattr(httpx.AsyncClient, "get", java)
    monkeypatch.setattr("smartbi.services.ppt_generator.FinancialPPTGenerator.generate", render)
    monkeypatch.setattr("smartbi.services.pdf_generator.FinancialPDFGenerator.generate", render)
    app = FastAPI()

    @app.middleware("http")
    async def identity(request, call_next):
        request.state.auth_method = "jwt"
        request.state.factory_id = "F006"
        request.state.user_id = "1551" if case == "admin" else "1561"
        request.state.role = role
        return await call_next(request)

    app.include_router(dashboard.router)
    body = {"upload_id": 5306, "chart_type": "budget_achievement", "period_type": "all"}
    export = path.startswith("export")
    if export:
        body.update(chart_images={"revenue": ""}, analysis_results={"revenue": "98765.43 元"},
                    headline={"text": "98765.43 元"}, findings={"good": ["98765.43 元"]},
                    chart_titles={"revenue": "98765.43 元"}, report_title="98765.43 元",
                    kpi_summary={"items": [{"label": "金额", "value": 98765.43, "unit": "元"},
                                           {"label": "数量", "value": 127, "unit": "件"}]})
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/" + path, json=body)
    assert response.status_code == 200
    result = response.json()
    assert result.get("success", True), result
    if export:
        assert "127" in response.text
        assert ("98765.43" in response.text) == visible
        assert bool(result["chart_images"]) == visible
        assert (response.headers.get("X-Amounts-Hidden") == "true") == (not visible)
    else:
        assert ("2650" in response.text or "2,650" in response.text) == visible
        assert bool(result.get("amountsHidden")) == (not visible)
        if not visible:
            assert all(value not in response.text for value in ("98765", "71234", "2800", "5470"))
            chart = result["charts"][0] if path == "batch" else result
            assert chart["echartsOption"]["series"][0]["data"] == [127, 128, 129]
            assert "甲" in response.text and "乙" in response.text
    assert [check.get("spec") for check in checks] == ["UPLOAD"]
    assert checks[0]["role"] == role and checks[0]["factoryId"] == "F006"


async def test_restricted_filters_preserve_dates_and_nulls(monkeypatch):
    import pandas as pd

    async def pool():
        return Upload()

    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    request = dashboard.FinancialDashboardRequest(
        upload_id=5306, year=2026, period_type="month", start_month=2, filters={"产品": ["甲"]},
    )
    frame = pd.DataFrame({"日期": ["2026-02-01", "2026-02-02", "2026-01-01", "2026-02-03"],
                          "产品": ["甲", "甲", "甲", "乙"], "数量": [73, None, 98, 11], "金额": [98765] * 4})
    result = await dashboard._quantity_dashboard(request, "F006", frame, batch=True)
    chart = result["charts"][0]
    assert chart["echartsOption"]["series"][0]["data"] == [73, None]
    assert chart["tableData"]["rows"] == [["2026-02-01", "甲", 73], ["2026-02-02", "甲", None]]
    assert {"name": "产品", "values": ["乙", "甲"]} in result["availableDimensions"]


@pytest.mark.parametrize("path", ["export-ppt", "export-pdf"])
def test_restricted_document_readback(path):
    from io import BytesIO
    from pptx import Presentation
    from pypdf import PdfReader
    from smartbi.services.factory_charts.test_factory_exports import client, payload

    # An analytics reader without a trusted user ID still must not export amounts.
    body = payload()
    body.update(upload_id=5306, kpi_summary={"items": [
        {"label": "数量", "value": 127, "unit": "件"},
        {"label": "单价", "value": 98765.43, "unit": "元"},
    ]})
    response = client().post("/" + path, json=body)
    assert response.headers["X-Amounts-Hidden"] == "true"
    if path == "export-ppt":
        slides = Presentation(BytesIO(response.content)).slides
        text = "".join(s.text for slide in slides for s in slide.shapes if s.has_text_frame)
        assert not any(s.shape_type == 13 for slide in slides for s in slide.shapes)
    else:
        pages = PdfReader(BytesIO(response.content)).pages
        text = "".join(page.extract_text() for page in pages)
        assert not any(len(page.images) for page in pages)
    assert "127" in text and "按权限不显示" in text
    assert "98765" not in text and "2.64" not in text and "末尾事实校验" not in text


async def test_inline_upload_insight_uses_upload_spec(monkeypatch):
    from fastapi import Request
    from smartbi.api import chart_insight

    seen = []

    async def deny(request, spec):
        seen.append(spec)
        return False

    async def resolve(upload, factory, *_):
        seen.append((upload, factory))

    monkeypatch.setattr(visibility, "can_view_insight_prices_for_spec", deny)
    monkeypatch.setattr(chart_insight, "resolve_upload_chart", resolve)
    request = Request({"type": "http", "headers": []})
    request.state.factory_id = "F006"
    request.state.role = "viewer"
    body = chart_insight.ChartInsightRequest(
        factory_id="F006", upload_id=5306, dataset_id=None, chart_type="BAR", data_pattern="rank",
        x_dim="product", y_metric="revenue", series_values=[98765], series_labels=["甲"],
    )
    result = await chart_insight.chart_insight(request, body)
    assert seen == ["UPLOAD", (5306, "F006")]
    assert result["data"] is None
