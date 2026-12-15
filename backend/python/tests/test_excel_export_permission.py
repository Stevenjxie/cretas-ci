"""HTTP regression for the Excel response boundary. Only remote/model results are deterministic."""
import errno
import json
import re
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

    async def send(path, grant, rows=None, *, failure=False, merged=False, payload=None, raw=False, **data):
        book = Workbook()
        for row in rows or [HEAD, *ROWS, *ROWS]:
            book.active.append(row)
        if merged:
            book.active.merge_cells("D2:E2")
        stream = BytesIO()
        book.save(stream)
        headers = {}
        if grant in ("internal", "delegated"):
            if grant == "delegated":
                headers.update({"X-Factory-Id": "EXPORT", "X-User-Id": "42"})
            headers["X-Internal-Secret"] = internal
        elif grant != "anonymous":
            factory = "PLATFORM" if grant == "platform" else "EXPORT"
            token = jwt.encode({"factoryId": factory, "role": "viewer", "userId": 42}, secret, algorithm="HS256")
            headers["Authorization"] = "Bearer " + token

        specs = []
        if grant not in ("anonymous", "platform", "internal"):
            async def check(request, spec):
                specs.append(spec)
                if spec == "SALES_OR_FINANCE":
                    return True
                state = request.state
                if (getattr(state, "factory_id", None), getattr(state, "auth_method", None),
                        getattr(state, "user_id", None)) != ("EXPORT", "jwt", 42):
                    return False
                if grant == "timeout":
                    raise TimeoutError
                return grant

            monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices_for_spec", check)

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            if path == "uploads":
                return await client.get("/api/excel/uploads", headers=headers, params=data)
            res = await client.post("/api/excel/" + path, headers=headers,
                                    files={"file": ("test.xlsx", payload or stream.getvalue())}, data=data)
        if specs or (path == "analyze-workbook-stream" and grant is False):
            assert specs == ["UPLOAD"]
        if raw:
            return res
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


IDENTITIES = ["anonymous", "platform", False, True, "internal", "timeout"]


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", IDENTITIES)
async def test_workbook_events(post, monkeypatch, grant):
    from services.unified_analyzer import UnifiedAnalyzer

    async def events(self, **kwargs):
        yield {"event": "start", "data": {"total_sheets": 1, "sheet_names": ["金额 98765"]}}
        yield {"event": "sheet", "data": {"sheet_index": 0, "sheet_name": "98765", "progress": "1/1",
               "result": {"success": True, "metrics": [{"value": 98765}], "charts": [{"data": [98765]}],
                          "insights": [{"text": "金额 98765"}, {"text": "格式正确"}], "context": "98765"}}}
        yield {"event": "sheet_error", "data": {"error": "98765"}}
        yield {"event": "done", "data": {"total_sheets": 1, "success_count": 1}}

    monkeypatch.setattr(UnifiedAnalyzer, "analyze_all_sheets_stream", events)
    res = await post("analyze-workbook-stream", grant, raw=True)
    if grant in ("anonymous", "platform"):
        assert res.status_code == 401
        return
    assert res.status_code == 200
    assert ("98765" in res.text) == (grant in (True, "internal"))
    assert "格式正确" in res.text and "1/1" in res.text and "event: done" in res.text


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", IDENTITIES)
async def test_structure_projection(post, monkeypatch, analysis_cache, grant):
    async def analyze(*args):
        return excel.LLMAnalysisResponse(
            success=True, insights=["格式正确", "98765"], warnings=["金额 98765"],
            structure=dict(success=True, sheet_name="Sheet", total_rows=3, total_cols=1,
                           title_rows=[98765], header_rows=[1], data_start_row=2, columns=[],
                           table_type="sales", table_type_confidence=1, notes=["98765"]))

    monkeypatch.setattr(excel, "_analyze_excel_structure", analyze)
    body = await post("analyze-structure", grant)
    assert "格式正确" in body["insights"]
    assert body["structure"]["title_rows"] == ([98765] if grant in (True, "internal") else [])


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", IDENTITIES)
async def test_validation_outcome(post, monkeypatch, grant):
    from services import export_validator as validation

    async def validate(*args, **kwargs):
        return validation.ValidationResult(False, "Sheet", [
            validation.ValidationIssue("error", "data", "金额 98765")])

    monkeypatch.setattr(validation.ExportValidator, "validate_export", validate)
    body = await post("export/batch/validate", grant, failure=True, use_llm="false")
    assert body["sheets_with_errors"] == 1
    assert body["validation_results"][0]["issue_count"] == 1
    assert body["validation_results"][0]["has_errors"]
    assert bool(body["validation_results"][0]["issues"]) == (grant in (True, "internal"))


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", IDENTITIES + ["delegated"])
async def test_upload_scope(post, monkeypatch, grant):
    from contextlib import asynccontextmanager
    from smartbi import config

    calls = []

    async def fetch(query, *args):
        calls.append((" ".join(query.split()), args))
        return [{"id": 1}]

    @asynccontextmanager
    async def acquire():
        yield NS(fetch=fetch)

    async def pool():
        return NS(acquire=acquire)

    monkeypatch.setattr(config, "get_pg_pool", pool)
    res = await post("uploads", grant, status="ok")
    if grant in ("anonymous", "platform", "internal"):
        assert res.status_code == 401 and not calls
    else:
        assert res.json()["data"][0]["id"] == 1
        assert "WHERE factory_id = $1 AND upload_status = $2" in calls[0][0]
        assert calls[0][1] == ("EXPORT", "ok")


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", IDENTITIES + ["delegated"])
async def test_save_projection(post, tmp_path, monkeypatch, grant):
    monkeypatch.chdir(tmp_path)
    monkeypatch.setenv("SMARTBI_EXCEL_EXPORT_ROOT", str(tmp_path / "root"))
    res = await post("export/batch/save", grant, raw=True, output_dir="reports")
    if grant not in ("internal", "delegated"):
        assert res.status_code == 401 and not list(tmp_path.iterdir())
        return
    assert res.json()["success"]
    files = [p for p in (tmp_path / "root" / "reports").rglob("*") if p.is_file()]
    assert {p.suffix for p in files} == {".csv", ".md", ".json"}
    for path in files:
        data = path.read_text(encoding="utf-8-sig")
        assert ("98765" in data) == (grant == "internal")
        assert "鸡翅" in data


@pytest.mark.asyncio
@pytest.mark.parametrize("case", ["absolute", "parent", "link"])
async def test_export_directory(post, tmp_path, monkeypatch, case):
    root = tmp_path / "root"
    root.mkdir()
    monkeypatch.chdir(root)
    monkeypatch.setenv("SMARTBI_EXCEL_EXPORT_ROOT", str(root))
    other = tmp_path / "other"
    other.mkdir()
    if case == "link":
        try:
            (root / "link").symlink_to(other, target_is_directory=True)
        except NotImplementedError:
            pytest.skip("Directory symlinks are unavailable")
        except OSError as exc:
            if getattr(exc, "winerror", None) == 1314 or exc.errno in (errno.ENOSYS, errno.ENOTSUP):
                pytest.skip(f"Directory symlink unavailable: {exc}")
            raise
    name = {"absolute": str(other), "parent": "../other", "link": "link"}[case]
    res = await post("export/batch/save", "internal", raw=True, output_dir=name)
    assert res.status_code == 400 and not list(other.iterdir())


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", [False, True])
async def test_export_sheet_identity(post, grant):
    book = Workbook()
    book.active.title = "汇总"
    sheet = book.create_sheet("收入98765")
    for page in book:
        for row in [HEAD, *ROWS, *ROWS]:
            page.append(row)
    buf = BytesIO()
    book.save(buf)
    expected = sheet.title if grant else "Sheet2"
    body = await post("export/batch", grant, payload=buf.getvalue(), return_content="true")
    files = body["files"]
    sheets = json.loads(files["all_sheets.json"])["sheets"]
    assert sheets[0]["metadata"]["sheet"] == "汇总"
    assert sheets[1]["name"] == sheets[1]["metadata"]["sheet"] == body["sheets"][1]["name"] == expected
    assert any(f"# sheet: {expected}" in value.splitlines() for k, value in files.items() if k.endswith(".csv"))
    single = await post("export/csv", grant, payload=buf.getvalue(), sheet_index="1")
    assert single["metadata"]["sheet"] == expected
    assert f"# sheet: {expected}" in single["content"].splitlines()
    raw = await post("raw-export", grant, payload=buf.getvalue(), sheet_index="1")
    assert raw["sheet_name"] == expected


@pytest.mark.asyncio
@pytest.mark.parametrize("suffix", ["", "/"])
async def test_anonymous_stream_before_body(suffix):
    from unittest.mock import AsyncMock

    app = FastAPI()
    app.include_router(excel.router, prefix="/api/excel")
    middleware = JWTAuthMiddleware(app, jwt_secret=secrets.token_hex(32))
    receive = AsyncMock(return_value={"type": "http.request", "body": b"", "more_body": False})
    send = AsyncMock()
    await middleware({"type": "http", "method": "POST", "path": "/api/excel/analyze-workbook-stream" + suffix,
                      "headers": [], "query_string": b""}, receive, send)
    assert send.await_args_list[0].args[0]["status"] == 401
    receive.assert_not_awaited()


@pytest.mark.parametrize("note", [
    "单价 1200/30 件", "成本 3500-12", "2025年13月", "1200/30", "2025-12-32",
    "收入 2025年12月", "价 2025/12", "金额：2025-12", "单价 2025/12 件",
    "2025年2月29日", "2025-00", "成本（含税） 2025-12", "2025-12 单价",
    "1899年12月", "2100/12", "2025年12月32日",
    "运费 2025-12", "合计 2025/12", "货款 2025-12", "2025-12，单价",
    "余额 2025/12", "尾款，2025-12", "2025-12，2026-01，运费",
    "杂费 2025-12", "包装费 2025-12", "快递费 2025-12", "保险费 2025-12",
    "差旅费 2025-12", "维修费 2025-12", "罚款 2025-12", "返利 2025-12",
    "款项 2025-12", "佣金 2025-12", "押金 2025-12", "经费 2025-12",
    "免费样品，包装费 2025-12", "新款，罚款 2025-12",
])
def test_structure_sensitive_period(note):
    view = excel._structure_text(note)
    assert "隐藏" in view and not any(c.isdecimal() for c in view), view


@pytest.mark.parametrize("note", ["2025-12 销售汇总", "2025年12月", "2024/02/29", "2024年2月29日"])
def test_structure_reporting_period(note):
    assert excel._structure_text(note) == note


@pytest.mark.parametrize("text", [
    "毛利率 35%", "成本占比 40%", "毛利率35%", "毛利率三成五", "成本占一半",
    "利润率百分之三十", "毛利两成", "本期毛利率 叁成伍", "工资表共3人，毛利两成",
    "工资占比百分之三十", "预算占一半",
    "成本过半", "运费占三成", "尾款占一半", "佣金占百分之五", "包装费 35%",
])
def test_structure_financial_ratio(text):
    assert excel._structure_text(text) == "（金额已隐藏）"


@pytest.mark.parametrize("text", [
    "合格率 98%", "利润为负", "合格率九成", "出勤率百分之九十", "工资表共3人",
    "工资表共 12 人", "税号 2025-12", "款式 2025-12", "款号 2025-12",
    "免费 2025-12", "综合计划 2025-12",
    "款式A3", "款式A3 共20件", "款号B12", "新款 2025-12", "免费样品 20 件",
    "消费者 2025-12", "出勤率过半", "一季度成本", "第一车间运费",
    "款号AB12 共3件", "原料切成五块", "一块地", "一块板", "对折后分八折", "半价",
])
def test_structure_non_amount(text):
    assert excel._structure_text(text) == text


@pytest.mark.parametrize("text", [
    "运费五块", "货款八块钱", "押金三圆", "运费 十二块", "运费伍 块", "押金叁 圆",
    "货款打八折", "运费八五折", "单价七折", "单价柒 折",
    "款号AB12 共3件 单价三十", "款号12 货款五万",
])
def test_structure_currency_and_discount(text):
    assert excel._structure_text(text) == "（金额已隐藏）"


def test_structure_fee_payment_labels():
    from smartbi.services.dashboard_price_projection import _MONEY_NAME, names_money
    from smartbi_compat._rbac_strip import _MONEY_PATTERN

    # Check both vocabularies used by names_money, independent of its fallback in Excel.
    words = {word for pattern in (_MONEY_NAME, _MONEY_PATTERN)
             for word in re.findall(r"[㐀-鿿]+", pattern.pattern)
             if word.endswith(("费", "款")) and names_money(word)}
    assert {"账款", "欠款", "回款", "货款"} <= words
    for word in words | {"运费", "包装费", "尾款"}:
        assert excel._STRUCTURE_FEE_PAYMENT.search(word), word
    for word in ("免费", "消费者", "新款", "款式", "款号", "商品款式", "商品款号"):
        assert not excel._STRUCTURE_FEE_PAYMENT.search(word), word


@pytest.mark.parametrize("text", [
    "尾款 两万", "货款 三千五", "押金 十二万", "运费 一千二", "佣金伍佰",
    "成本：三", "尾款 三", "返利为两千", "款式A3 尾款 两万", "合计两万", "尾款两万待收",
])
def test_structure_unqualified_money(text):
    assert excel._structure_text(text) == "（金额已隐藏）"


@pytest.mark.parametrize("label", [
    "杂费", "包装费", "快递费", "保险费", "差旅费", "维修费", "罚款", "返利",
    "款项", "佣金", "押金", "工资表共12人 合计", "款式A3 共20件 货款",
])
def test_structure_numeric_money(label):
    view = excel._structure_text(label + "36000")
    assert "隐藏" in view and "36000" not in view


@pytest.mark.parametrize("text", [
    "单价 1200/30", "欠款 2025-12", "款式，尾款 2025-12", "税号，税额 2025-12",
    "服务费 2025-12", "预付款 2025-12", "合计 2025-12",
    "工资表共3人，工资8000元", "工资表共3人，工资35%", "工资3000人民币",
])
def test_structure_mixed_sensitive_values(text):
    assert "隐藏" in excel._structure_text(text)


@pytest.mark.asyncio
@pytest.mark.parametrize("enrolled", [True, False])
async def test_bearer_workbook_stream(post, monkeypatch, enrolled):
    from common.llm_client import _egress_factory
    from services.unified_analyzer import UnifiedAnalyzer
    from smartbi.services.ai_levels import enrollments
    from smartbi.tenant_ctx import get_factory_id

    monkeypatch.setattr(enrollments, "factories", frozenset({"EXPORT"} if enrolled else ()))
    seen = []
    original = excel._preview_amounts_visible

    async def observe(request):
        assert "x-internal-secret" not in request.headers
        assert request.headers["authorization"].startswith("Bearer ")
        assert request.headers["content-type"].startswith("multipart/form-data")
        state = request.state
        assert (state.auth_method, state.factory_id, state.role, state.user_id) == ("jwt", "EXPORT", "viewer", 42)
        assert getattr(state, "ai_verified_factory", None) == ("EXPORT" if enrolled else None)
        assert not getattr(state, "upload_price_scope", False)
        seen.append(await original(request))
        return seen[-1]

    async def events(self, file_bytes, cache_scope, **kwargs):
        assert get_factory_id() == _egress_factory() == cache_scope.factory == "EXPORT"
        assert cache_scope.permission == "viewer"
        assert load_workbook(BytesIO(file_bytes)).active["D2"].value == 98765
        yield {"event": "start", "data": {"total_sheets": 1, "sheet_names": ["金额 98765"]}}

    monkeypatch.setattr(excel, "_preview_amounts_visible", observe)
    monkeypatch.setattr(UnifiedAnalyzer, "analyze_all_sheets_stream", events)
    before = get_factory_id(), _egress_factory()
    res = await post("analyze-workbook-stream", False, raw=True)
    assert res.status_code == 200 and seen == [False]
    assert res.headers["content-type"].startswith("text/event-stream")
    assert res.text.startswith("event: start\ndata: ") and "98765" not in res.text
    assert json.loads(res.text.splitlines()[1][6:]) == {"total_sheets": 1, "sheet_names": [""]}
    assert (get_factory_id(), _egress_factory()) == before


@pytest.mark.asyncio
async def test_structure_titles_and_notes(post, monkeypatch, analysis_cache):
    async def analyze(*args):
        return excel.LLMAnalysisResponse(
            success=True, structure=dict(
                success=True, sheet_name="汇总", total_rows=5, total_cols=2,
                title_rows=[0, 1, -1, 5, 98765], header_rows=[2], data_start_row=3,
                columns=[dict(col_letter="A", col_index=0, name="销售金额（元）",
                              data_type="number", meaning="金额 54321 元", role="measure"),
                         dict(col_letter="B", col_index=1, name="毛利率35%",
                              data_type="number", meaning="成本占比 40%", role="measure")],
                table_type="sales", table_type_confidence=1,
                notes=["2026年销售金额（元）", "共3件", "核对：98765元，已入账", "87654",
                       "尾款 两万", "运费占三成", "款式A3 共20件", "毛利率 35%"]))

    monkeypatch.setattr(excel, "_analyze_excel_structure", analyze)
    view = (await post("analyze-structure", False))["structure"]
    assert view["title_rows"] == [0, 1]
    assert view["columns"][0]["name"] == "销售金额（元）"
    assert view["columns"][1]["name"] == view["columns"][1]["meaning"] == "（金额已隐藏）"
    assert view["notes"][-1] == "（金额已隐藏）"
    assert view["notes"][4:7] == ["（金额已隐藏）", "（金额已隐藏）", "款式A3 共20件"]
    assert view["notes"][:2] == ["2026年销售金额（元）", "共3件"]
    assert "核对" in view["notes"][2] and "已入账" in view["notes"][2]
    full = (await post("analyze-structure", True))["structure"]
    assert full["notes"][2] == "核对：98765元，已入账"
    assert full["columns"][1]["name"] == "毛利率35%"
    assert full["columns"][1]["meaning"] == "成本占比 40%"
    assert full["notes"][-1] == "毛利率 35%"
    assert full["notes"][4:7] == ["尾款 两万", "运费占三成", "款式A3 共20件"]
