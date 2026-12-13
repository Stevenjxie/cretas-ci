"""HTTP regression for the Excel response boundary. Only remote/model results are deterministic."""
import json
import secrets
from io import BytesIO
from types import SimpleNamespace as NS

import jwt
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient
from openpyxl import Workbook, load_workbook

from auth_middleware import JWTAuthMiddleware
from smartbi.api import excel
from smartbi.services import insight_price_visibility
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

HEAD = ["日期", "产品名称", "销售数量", "销售收入", "销售成本"]
ROWS = [["2026-12-01", "鸡翅", 13, 98765, 54321], ["2026-12-02", "鸡腿", 23, 87654, 43210]]
PATHS = ["export", "export/json", "export/markdown", "export/csv", "raw-export",
         "raw-export/all-sheets", "export/metadata", "export/batch", "export/batch/validate",
         "extract-context", "smart-analyze", "analyze-workbook"]


@pytest.fixture
def post(monkeypatch):
    from services.structure_detector import StructureDetector

    async def offline(*args, **kwargs):
        return None

    monkeypatch.setattr(StructureDetector, "_call_llm", offline)
    monkeypatch.setattr(StructureDetector, "_call_llm_vl", offline)
    secret = secrets.token_hex(32)
    internal = secrets.token_hex(32)
    monkeypatch.setenv("INTERNAL_API_SECRET", internal)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=secret)
    app.include_router(excel.router, prefix="/api/excel")

    async def send(path, grant, rows=None, *, failure=False, merged=False, payload=None, **data):
        book = Workbook()
        for row in rows or [HEAD, *ROWS, *ROWS]:
            book.active.append(row)
        if merged:
            book.active.merge_cells("D2:E2")
        stream = BytesIO()
        book.save(stream)
        headers = {}
        if grant == "internal":
            headers["X-Internal-Secret"] = internal
        elif grant != "anonymous":
            factory = "PLATFORM" if grant == "platform" else "EXPORT"
            token = jwt.encode({"factoryId": factory, "role": "viewer", "userId": 42}, secret, algorithm="HS256")
            headers["Authorization"] = "Bearer " + token

        if grant not in ("anonymous", "platform", "internal"):
            async def check(request):
                state = request.state
                if (getattr(state, "factory_id", None), getattr(state, "auth_method", None),
                        getattr(state, "user_id", None)) != ("EXPORT", "jwt", 42):
                    return False
                if grant == "timeout":
                    raise TimeoutError
                return grant

            monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices", check)

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            res = await client.post("/api/excel/" + path, headers=headers,
                                    files={"file": ("test.xlsx", payload or stream.getvalue())}, data=data)
        assert res.status_code == 200, res.text
        body = res.json()
        assert body["success"] == (not failure), body
        if grant not in (True, "internal"):
            for number in (98765, 54321, 87654, 43210, 186419, 97531, 123456):
                assert str(number) not in res.text, res.text
                assert f"{number:,}" not in res.text
        return body

    return send


@pytest.fixture
def analysis(monkeypatch):
    from services import export_validator as validation
    from services.llm_structure_analyzer import LLMStructureAnalyzer
    from services.parallel_processor import ParallelProcessor, SheetResult, WorkbookResult
    from services.smart_analyzer import SmartAnalyzer

    async def validate(self, content, data, **kwargs):
        row = data["rows"][0]
        return validation.ValidationResult(True, "Sheet", [
            validation.ValidationIssue("warning", "data", f"金额 {row['销售收入']}"),
            validation.ValidationIssue("info", "data", "格式正确"),
        ], llm_review=f"成本 {row['销售成本']}")

    async def structure(self, raw, **kwargs):
        cols = [NS(name=c.value, col_letter=c.col_letter, data_type="number", role="measure")
                for c in raw.rows[0].cells]
        return NS(structure=NS(data_start_row=1, columns=cols, table_type="sales", method="llm",
                               table_type_confidence=1, header_rows=[0]), insights=["收入 98765"], warnings=[])

    async def process(self, file_bytes, **kwargs):
        headers, *values = load_workbook(BytesIO(file_bytes)).active.values
        stats = {name: {"sum": sum(row[i] for row in values)} for i, name in enumerate(headers) if i >= 2}
        sheet = SheetResult(0, "Sheet", True, headers=list(headers), statistics=stats,
                            preview_data=[dict(zip(headers, row)) for row in values], detection_method="rule")
        return WorkbookResult(True, total_sheets=1, processed_sheets=1, sheets=[sheet])

    async def analyze(self, data, **kwargs):
        rows = data["rows"]
        kpis = self._analyze_sales_kpis([{"amount": r["销售收入"], "qty": r["销售数量"]} for r in rows])
        item = NS(analysis_type="sales_kpis", title="销售", data=kpis, chart_config=None,
                  insights=["收入 98765"], warnings=["成本 54321"])
        return NS(analyses=[item], recommendations=[], summary="收入 98765", processing_notes=[],
                  scenario=NS(scenario=NS(value="sales"), confidence=1, evidence=["成本 54321"]))

    monkeypatch.setattr(validation.ExportValidator, "validate_export", validate)
    monkeypatch.setattr(LLMStructureAnalyzer, "analyze", structure)
    monkeypatch.setattr(ParallelProcessor, "process_workbook", process)
    monkeypatch.setattr(SmartAnalyzer, "analyze", analyze)


@pytest.mark.asyncio
@pytest.mark.parametrize("path", PATHS)
@pytest.mark.parametrize("grant", [False, True])
async def test_response(post, analysis, path, grant):
    rows = [HEAD, *ROWS]
    if path in ("extract-context", "export/metadata"):
        rows += [*ROWS, ["说明：收入 98765"]]
    elif path.startswith("export"):
        rows += ROWS
    body = await post(path, grant, rows, use_llm="false", return_content="true", data_end_row=4)
    text = json.dumps(body, ensure_ascii=False)
    if grant:
        assert ("186419" if path in ("smart-analyze", "analyze-workbook") else "98765") in text
    if path == "smart-analyze":
        data = body["analyses"][0]["data"]
        assert data["totalQuantity"] == 36 and data["orderCount"] == 2
        assert data["totalSales"] == (186419 if grant else None)
    elif path == "analyze-workbook":
        sheet = body["sheetResults"][0]
        metrics = {m["label"]: m["value"] for m in sheet["metrics"]}
        assert metrics["销售数量"] == 36 and metrics["销售收入"] == (186419 if grant else None)
        series = sheet["charts"][0]["config"]["series"][0]["data"]
        # The existing chart builder scales the unrestricted series to 万.
        if grant:
            assert sheet["charts"][0]["config"]["yAxis"]["name"] == "(万)"
            assert series == [0.0, 18.64, 9.75]
        else:
            assert series == [36, None, None]
            assert "18.64" not in text and "9.75" not in text
    elif path == "export/batch/validate":
        result = body["validation_results"][0]
        assert result["issues"][-1]["message"] == "格式正确"
        assert bool(result["llm_review"]) is grant
    elif path in ("export/metadata", "export/batch", "extract-context"):
        if path == "export/batch":
            assert body["files"] and "鸡翅" in text
        elif not grant:
            assert body.get("context") is None
    else:
        assert "鸡翅" in text and "销售数量" in text
        if path in ("export", "export/json"):
            row = json.loads(body["content"])["rows"][0]
            assert row["销售数量"] == 13 and row["销售收入"] == (98765 if grant else None)


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["detect-header", "detect-regions", "preview", "list-sheets", "analyze-sheets"])
@pytest.mark.parametrize("grant", [False, True])
async def test_numeric_header(post, path, grant, monkeypatch):
    if path == "analyze-sheets":
        from services.llm_mapper import LLMMapper

        async def echo(self, sheets):
            return {"success": True, "sheets": sheets}

        monkeypatch.setattr(LLMMapper, "analyze_sheets", echo)
    value = "123456" if path.endswith("sheets") else 123456
    body = await post(path, grant, [["合计", value], ["明细", 98765], ["明细", 54321]])
    if grant:
        assert "123456" in str(body)


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", [False, True, "internal"])
async def test_crop_failure(post, monkeypatch, grant):
    import pandas as pd

    def fail(*args, **kwargs):
        raise ValueError("金额 98765")

    monkeypatch.setattr(pd, "read_excel", fail)
    body = await post("auto-parse", grant, failure=True, selectedRegionStart=0, selectedRegionEnd=2, use_cache="false")
    assert ("98765" in body["errorMessage"]) is bool(grant)


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", ["anonymous", "platform", "internal", None, "timeout"])
@pytest.mark.parametrize("path", ["detect-regions", "export/json"])
async def test_identity(post, path, grant):
    body = await post(path, grant)
    assert ("98765" in str(body)) == (grant == "internal")


@pytest.mark.asyncio
@pytest.mark.parametrize("fmt", ["json_simple", "markdown", "csv"])
@pytest.mark.parametrize("grant", [False, True])
async def test_raw_formats(post, fmt, grant):
    body = await post("raw-export", grant, format=fmt)
    assert ("98765" in body["content"]) == grant
    assert "鸡翅" in body["content"]


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["raw-export", "raw-export/all-sheets"])
@pytest.mark.parametrize("grant", [False, True])
async def test_merged_copy(post, path, grant):
    body = await post(path, grant, merged=True)
    raw = body["sheets"][0] if "sheets" in body else json.loads(body["content"])
    assert raw["merged_cells"][0]["value"] == (98765 if grant else None)


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["smart-analyze", "analyze-workbook"])
async def test_grant_change(post, analysis, analysis_cache, path):
    book = Workbook()
    for row in [HEAD, *ROWS]:
        book.active.append(row)
    stream = BytesIO()
    book.save(stream)
    for grant in (True, False, False, True):
        result = await post(path, grant, payload=stream.getvalue())
        assert ("186419" in str(result)) == grant
    assert result["cacheHit"]


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", ["internal", "platform", "anonymous"])
async def test_import(post, monkeypatch, grant):
    from services.semantic_mapper import FieldMapping, SemanticMappingResult

    async def map_fields(**kwargs):
        return SemanticMappingResult(field_mappings=[
            FieldMapping(name, name, 1.0, "rule") for name in kwargs["columns"]
        ])

    monkeypatch.setattr(excel.SemanticMapper, "map_fields", staticmethod(map_fields))
    body = await post("auto-parse", grant, selectedRegionStart=0, selectedRegionEnd=2, use_cache="false")
    row = body["previewData"][0]
    assert row["销售数量"] == "13"
    assert row["销售收入"] == ("98765" if grant == "internal" else None)
