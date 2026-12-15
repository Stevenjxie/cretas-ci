"""Upload previews through the real public-prefix JWT middleware and Excel router."""
from io import BytesIO
import secrets

import httpx
import jwt
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient
from openpyxl import Workbook

from auth_middleware import JWTAuthMiddleware
from smartbi.api import excel
from smartbi.services import insight_price_visibility

HEADERS = ["日期", "产品名称", "销售数量", "销售收入", "销售成本"]
ROWS = [["2026-12-01", "QA-STAGE-1213-1", 10, 98765, 54321],
        ["2026-12-02", "鸡翅", 20, 87654, 43210]]


def workbook(rows):
    book = Workbook()
    for row in rows:
        book.active.append(row)
    stream = BytesIO()
    book.save(stream)
    return stream.getvalue()


@pytest.fixture
def upload(monkeypatch):
    secret = secrets.token_hex(32)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=secret)
    app.include_router(excel.router, prefix="/api/excel")

    async def post(path, grant, rows=None, **data):
        identities = []
        specs = []

        async def check(request, spec):
            specs.append(spec)
            state = request.state
            identities.append((state.auth_method, state.factory_id, state.role, state.user_id))
            if spec == "SALES_OR_FINANCE":
                return True
            if grant == "timeout":
                raise TimeoutError()
            return grant

        monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices_for_spec", check)
        token = jwt.encode({"factoryId": "PREVIEW", "role": "viewer", "userId": 42}, secret, algorithm="HS256")
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            response = await client.post("/api/excel/" + path, headers={"Authorization": "Bearer " + token},
                                         files={"file": ("orders.xlsx", workbook(rows or [HEADERS, *ROWS]))},
                                         data=data)
        assert response.status_code == 200
        body = response.json()
        assert body["success"], body
        if grant is not True:
            for value in ("98765", "54321", "87654", "43210"):
                assert value not in response.text
        assert specs == ["UPLOAD"]
        assert identities == [("jwt", "PREVIEW", "viewer", 42)]
        return body

    return post


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", [False, True, None, "timeout"])
@pytest.mark.parametrize("path", ["detect-regions", "preview", "detect-header"])
async def test_upload_samples(upload, path, grant):
    result = await upload(path, grant)
    if path == "detect-regions":
        assert result["totalRegions"] == 1
        result = result["regions"][0]
        assert (result["startRow"], result["headerRow"], result["endRow"], result["sampleRows"]) == (0, 0, 2, 2)
        assert result["previewCols"] == HEADERS
        rows = result["previewData"]
    elif path == "preview":
        assert result["headers"] == HEADERS and result["totalRows"] == 2
        rows = result["rows"]
    else:
        assert result["previewRows"][0] == HEADERS
        rows = result["previewRows"][1:]
    assert len(rows) == 2
    for actual, expected in zip(rows, ROWS):
        assert list(map(str, actual[:3])) == list(map(str, expected[:3]))
        if grant is True:
            assert list(map(str, actual[3:])) == list(map(str, expected[3:]))
        else:
            assert actual[3:] == [None, None]
    assert result.get("maskedColumns", []) == ([] if grant is True else HEADERS[3:])


@pytest.mark.asyncio
async def test_blank_and_duplicate_headers_keep_physical_positions(upload):
    result = await upload("detect-regions", False, [
        ["产品名称", None, "销售数量", "销售收入", "销售收入"],
        ["鸡翅", 98765, 10, 54321, 43210],
        ["鸡腿", 87654, 20, 98765, 54321],
    ])
    region = result["regions"][0]
    assert region["previewData"] == [["鸡翅", None, "10", None, None], ["鸡腿", None, "20", None, None]]
    assert "销售收入" in region["maskedColumns"]


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", [False, True, "timeout"])
async def test_selected_region_to_sync_preview(upload, grant, monkeypatch):
    from services.semantic_mapper import FieldMapping, SemanticMappingResult

    async def map_fields(**kwargs):
        return SemanticMappingResult(field_mappings=[
            FieldMapping(name, name, 1.0, "rule") for name in kwargs["columns"]
        ])

    monkeypatch.setattr(excel.SemanticMapper, "map_fields", staticmethod(map_fields))
    rows = [HEADERS, *ROWS, [], [], HEADERS, *ROWS]
    detected = await upload("detect-regions", grant, rows)
    assert detected["totalRegions"] == 2
    region = detected["regions"][1]
    parsed = await upload("auto-parse", grant, rows, selectedRegionStart=region["startRow"],
                          selectedRegionEnd=region["endRow"], use_cache="false")
    assert parsed["headers"] == HEADERS
    assert parsed["rowCount"] == 2 and parsed["columnCount"] == 5
    assert [item["originalColumn"] for item in parsed["fieldMappings"]] == HEADERS
    assert len(parsed["previewData"]) == 2
    for row, expected in zip(parsed["previewData"], ROWS):
        # The selected-region parser declares every ColumnInfo as text.
        assert [row[key] for key in HEADERS[:3]] == list(map(str, expected[:3]))
        assert [row[key] for key in HEADERS[3:]] == (list(map(str, expected[3:])) if grant is True else [None, None])
    if grant is not True:
        assert parsed["maskedColumns"] == HEADERS[3:]
        assert parsed["statistics"] is None


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["smart-parse", "export/validate", "export/validate-fix"])
@pytest.mark.parametrize("grant", [False, True])
async def test_export_preview_and_inferred_metadata(upload, path, grant, monkeypatch):
    from services import export_validator

    monkeypatch.setattr(export_validator, "SimpleLLMClient", lambda **kwargs: None)
    result = await upload(path, grant, [HEADERS, *ROWS, *ROWS], use_llm="false", auto_fix="false")
    assert result["row_count"] == 4 and result["column_count"] == 5
    assert result["metadata"]["header_rows"] == 1
    assert len(result["preview_rows"]) == 4
    assert result["maskedColumns"] == ([] if grant else HEADERS[3:])
    for row, expected in zip(result["preview_rows"], ROWS * 2):
        assert [row[key] for key in HEADERS[:3]] == expected[:3]
        assert [row[key] for key in HEADERS[3:]] == (expected[3:] if grant else [None, None])
    if not grant:
        assert "period" not in result["metadata"]


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["detect-regions", "preview", "export/json"])
@pytest.mark.parametrize("allowed", [False, True])
async def test_upload_spec_on_java_request(monkeypatch, path, allowed):
    secret = secrets.token_hex(32)
    monkeypatch.setenv("INTERNAL_API_SECRET", secret)
    monkeypatch.setenv("JAVA_API_BASE_URL", "http://127.0.0.1:10010")
    specs = []

    def check(request):
        assert request.url.path == "/api/internal/permissions/insight-price-view"
        spec = request.url.params.get("spec", "SALES_OR_FINANCE")
        specs.append(spec)
        return httpx.Response(200, headers={"X-Insight-Price-Spec": spec},
                              json={"success": True, "data": {"allowed": allowed if spec == "UPLOAD" else True}})

    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: AsyncClient(transport=httpx.MockTransport(check), **kw))
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=secret)
    app.include_router(excel.router, prefix="/api/excel")
    token = jwt.encode({"factoryId": "PREVIEW", "role": "viewer", "userId": 42}, secret, algorithm="HS256")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/api/excel/" + path, headers={"Authorization": "Bearer " + token},
                                     files={"file": ("orders.xlsx", workbook([HEADERS, *ROWS, *ROWS]))},
                                     data={"use_llm": "false", "return_content": "true", "data_end_row": "4"})
    assert response.status_code == 200 and response.json()["success"]
    assert specs == ["UPLOAD"]
    for amount in ("98765", "54321"):
        assert (amount in response.text) is allowed


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["detect-regions", "preview"])
async def test_viewer_preserves_operating_cells_by_position(upload, path):
    labels = ["单号", "ID", "output_quantity", "规格", "spec", None, None, "金额ID", "cost_code", "销售收入"]
    row = ["QA-D01", 123, 12, "500g", "10kg", "华东", 98765, 54321, 43210, 87654]
    result = await upload(path, False, [labels, row, row])
    rows = result["regions"][0]["previewData"] if path == "detect-regions" else result["rows"]
    assert [list(map(str, r[:6])) for r in rows] == [list(map(str, row[:6]))] * 2
    assert [r[6:] for r in rows] == [[None] * 4] * 2


@pytest.mark.asyncio
async def test_viewer_vetoes_suspicious_dimensions(upload):
    result = await upload("detect-regions", False, [
        ["日期", "客户", "区域", "规格", "批次号", "币种", "订单号"],
        ["2026/12/14", "甲", "华北", "500g", "B-01", "XCG", "QA-D01"],
        ["1200/30", "三万", "一千二百", "￥123", "DEM-01", "人民币", "QA-D02"],
    ])
    assert result["regions"][0]["previewData"] == [
        ["2026/12/14", "甲", "华北", "500g", "B-01", "XCG", "QA-D01"], [None] * 5 + ["人民币", "QA-D02"]]


@pytest.mark.asyncio
@pytest.mark.parametrize("grant", [False, True])
async def test_export_json_declares_masked_columns(upload, grant, monkeypatch):
    import json
    from unittest.mock import AsyncMock
    from services.structure_detector import StructureDetector

    monkeypatch.setattr(StructureDetector, "_call_llm", AsyncMock(return_value=None))
    monkeypatch.setattr(StructureDetector, "_call_llm_vl", AsyncMock(return_value=None))
    result = await upload("export/json", grant, [["单号", *HEADERS], *[["QA-D01", *r] for r in ROWS]])
    assert result["maskedColumns"] == ([] if grant else HEADERS[3:])
    row = json.loads(result["content"])["rows"][0]
    assert row["单号"] == "QA-D01"
    assert row["销售收入"] == (98765 if grant else None)


@pytest.mark.asyncio
async def test_amount_hint_vetoes_even_a_registered_code(upload, monkeypatch):
    from smartbi.api import chat

    # Exercise the override independently of today's exact whitelist.
    aliases = {"费用编号", "收入编号", "revenue_id", "cost_code", "利润号"}
    monkeypatch.setattr(chat, "_OPERATING_DIMENSIONS", chat._OPERATING_DIMENSIONS | aliases)
    row = [123, *([98765] * len(aliases))]
    result = await upload("preview", False, [["ID", *sorted(aliases)], row, row])
    assert result["rows"] == [[123, *([None] * len(aliases))]] * 2
    assert result["maskedColumns"] == sorted(aliases)


_DIMENSION_CASES = [
    ("1200/12", "2025-12"),
    ("8000-5", "2026年"),
    ("3000年", "2025/12/31"),
    ("2025/02/29", "2024/02/29"),
    ("2026年4月31日", "2026年4月30日"),
    ("2025-02-29 12:30", "2024-02-29 12:30"),
    ("三万块", "一号店"),
    ("约三万", "三楼"),
    ("三万元整", "一号店"),
    ("共一千二百", "三楼"),
    ("成本三万", "一号店"),
    ("单价五十", "三楼"),
    ("利润两万", "二期"),
    ("成本五", "十号店"),
    ("单价三", "十一楼"),
    ("利润二", "第十二层"),
    ("三万多", "十区"),
    ("三万余", "十号线"),
    ("三点五万", "十一路"),
    ("五十块", "十栋"),
    ("九十九块", "十室"),
    ("三万块钱", "十班"),
    ("大约三万", "十组"),
    ("五块", "十车间"),
    ("伍拾余", "十线"),
    ("三点五", "十二店"),
    ("十字路口", "十二期"),
    ("2月30日", "12月3日"),
    ("13月", "2月29日"),
    ("4月31日", "12月"),
    ("合计三万左右", "三楼"),
    ("廿五", "廿五号"),
    ("卅八", "卅八楼"),
    ("卌", "卌期"),
    ("廿一世纪", "一号店"),
    ("三万号", "五十期"),
    ("一千二百组", "十三楼"),
    ("二亿区", "二期"),
    ("五千店", "一百店"),
    ("壹仟线", "十线"),
    ("一百二十层", "三成"),
    ("三万号", "二十三楼"),
    ("一千二百组", "二十一号"),
    ("预算三万", "一百店"),
    ("一百二层", "二百号"),
    ("九百九号", "二十一号"),
    ("四百二楼", "二十三楼"),
    ("五佰一店", "五佰店"),
    ("发票五", "发票组"),
    ("应收八", "应收部门"),
    ("工资五", "工资组"),
    ("销售额三", "销售部"),
    ("总额六", "合计"),
    ("实付七", "已支付"),
    ("应付九", "财务组"),
    ("费用二", "费用组"),
    ("成本三成", "三成"),
 ]


@pytest.mark.asyncio
@pytest.mark.parametrize("amount,visible", _DIMENSION_CASES)
async def test_r2_upload_dimensions(upload, amount, visible):
    row = [amount, visible, "QA-D01", 98765]
    result = await upload("preview", False, [["客户", "区域", "单号", "金额"], row, row])
    assert result["rows"] == [[None, visible, "QA-D01", None]] * 2


@pytest.mark.asyncio
async def test_r2_upload_mixed_blank_header(upload):
    result = await upload("preview", False, [
        ["单号", None, None, "金额"], ["QA-D01", "甲", "华东", 98765], ["QA-D02", 12345, "华南", 54321],
    ])
    assert result["rows"] == [["QA-D01", None, "华东", None], ["QA-D02", None, "华南", None]]


@pytest.mark.asyncio
async def test_r2_upload_weight_units(upload):
    specs = ["2斤", "2两", "2市斤", "2公斤", "2千克", "2克", "1,000g"]
    result = await upload("preview", False, [["规格", "单号"], *[[s, "QA-A"] for s in specs], ["2元", "QA-B"]])
    assert result["rows"] == [[s, "QA-A"] for s in specs] + [[None, "QA-B"]]


def test_r2_upload_java_samples_and_units():
    from pathlib import Path
    import re
    from smartbi.api.chat import _PHYSICAL_UNITS

    src = Path(__file__).resolve().parents[2] / "java/cretas-api/src"
    controller = "java/com/cretas/aims/controller"
    tests = (src / "test" / controller / "SmartBIUploadDataPriceMaskContractTest.java").read_text(encoding="utf8")
    cases = tests.split("void viewerChecksDimensionCells")[0].rsplit("@org.junit.jupiter.params.provider.CsvSource({", 1)[1]
    assert re.findall(r'"([^",]+),([^",]+)"', cases) == _DIMENSION_CASES
    java = (src / "main" / controller / "SmartBIUploadController.java").read_text(encoding="utf8")
    units = java.split("SPEC_UNIT = ", 1)[1].split(";", 1)[0].rsplit("(?:", 1)[1].split(")", 1)[0]
    assert set(units.split("|")) == _PHYSICAL_UNITS


@pytest.mark.parametrize("text", ["发票2张", "营业中的门店12家", "预算3个项目"])
def test_prose_counts_survive_upload_vocabulary(text):
    from smartbi.api.chat import _restricted_operating_rows

    assert _restricted_operating_rows([{"产品": text, "门店": "成本八元"}]) == [{"产品": text}]


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["preview", "detect-regions"])
async def test_partial_dimensions(upload, path):
    rows = [["单号", "客户", "规格", "备注", "金额"],
            ["QA-A", "一号店", "1,000g", "2025-12", 98765],
            ["QA-B", "成本三万", "2斤", "三点五万", 54321],
            ["QA-C", "华东", "1,000元", "成本三万", 87654]]
    result = await upload(path, False, rows)
    if path == "detect-regions":
        result = result["regions"][0]
    assert set(result["maskedColumns"]) == {"客户", "规格", "备注", "金额"}
    assert result.get("rows", result.get("previewData")) == [
        ["QA-A", "一号店", "1,000g", "2025-12", None],
        ["QA-B", None, "2斤", None, None], ["QA-C", "华东", None, None, None]]


@pytest.mark.asyncio
@pytest.mark.parametrize("name", ["备注", "Note", "Notes", "Remark", "Remarks", "Nota"])
async def test_notes_follow_dimension_rules(upload, name):
    result = await upload("preview", False, [
        ["单号", name, "其他列"], ["QA-A", "2025-12", "2025-12"],
        ["QA-B", "正常", "正常"], ["QA-C", "三点五万", "三点五万"],
    ])
    assert set(result["maskedColumns"]) == {name, "其他列"}
    assert result["rows"] == [["QA-A", "2025-12", None], ["QA-B", "正常", None], ["QA-C", None, None]]


@pytest.mark.asyncio
@pytest.mark.parametrize("amount,visible", [
    ("pagato cinquecento euro", "consegna lunedì"),
    ("dieci euro", "note for driver"),
    ("five hundred dollars", "nota: urgente"),
    ("mille euro", "one-way street"),
    ("twenty USD", "twenty boxes"),
    ("prezzo duemila", "duemila pezzi"),
    ("COST ONE MILLION", "one million units"),
    ("VENTI EUR", "venti ordini"),
    ("twelve pounds", "one eurozone office"),
    ("ventidue euro", "venti ordini"),
    ("trentacinque euro", "trentacinque pezzi"),
    ("quarantotto EUR", "euro area"),
    ("novantanove dollari", "USD account"),
    ("ventuno euro", "the euro zone"),
    ("trentotto euro", "twenty-two boxes"),
    ("cinquantatré euro", "cinquantatré ordini"),
    ("sessantasei EUR", "euro ventilato"),
    ("settantuno EUR", "settantuno pezzi"),
    ("ottantotto euro", "ottantotto scatole"),
    ("twenty-two dollars", "twenty-two boxes"),
    ("forty five euros", "forty five boxes"),
    ("euro venti", "euro area"),
    ("USD twenty", "USD account"),
    ("EUR cinquecento", "the euro zone"),
    ("€ venti", "venti ordini"),
    ("euro 20", "trentacinque pezzi"),
    ("EUR ventotto", "EUR ventilazione"),
    ("USD twenty-two", "USD toolbox"),
    ("euro novantatré", "euro ventina"),
])
async def test_spelled_amounts_in_notes(upload, amount, visible):
    from smartbi.api import chat

    assert insight_price_visibility.contains_amount_label(amount)
    assert not insight_price_visibility.contains_amount_label(visible)
    assert chat._restricted_operating_rows([{"product": amount, "region": visible}]) == [{"region": visible}]

    result = await upload("preview", False, [
        ["单号", "nota"], ["QA-A", amount], ["QA-B", visible],
    ])
    assert result["maskedColumns"] == ["nota"]
    assert result["rows"] == [["QA-A", None], ["QA-B", visible]]


def test_symbol_requires_a_complete_number_word():
    assert not insight_price_visibility.contains_amount_label("€duetto overdue€")


SYMBOL_NUMBER_WORDS = [
    "€due", "€sei al kg", "$twenty", "£tre", "¥cinquecento",
    "due€", "venti €", "€ due", "EUR€due", "₹tre", "sei₩", "₿cinquecento"
]


@pytest.mark.asyncio
@pytest.mark.parametrize("note", SYMBOL_NUMBER_WORDS)
async def test_symbol_number_words(upload, note):
    from smartbi.api import chat

    assert insight_price_visibility.contains_amount_label(note)
    assert chat._restricted_operating_rows([{"product": note, "region": "Roma"}]) == [{"region": "Roma"}]
    rows = [["单号", "nota"], ["QA-A", note]]
    assert (await upload("preview", False, rows))["rows"] == [["QA-A", None]]
    assert (await upload("preview", True, rows))["rows"] == [["QA-A", note]]


CURRENCY_NUMBER_WORD_NOTES = [
    "EUR sei cadauno",
    "euro due l'uno",
    "EUR tre IVA inclusa",
    "euro sei più IVA",
    "euro tre circa",
    "EUR due kg",
    "euro uno e cinquanta",
    "EUR due per pezzo",
    "euro sei al kg",
    "€ tre/kg",
    "USD two each",
    "EUR sei a pezzo",
    "USD due next week",
    "EUR una tantum",
    "quanti euro sei disposto",
    "l'euro un tempo",
    "EUR uno dei",
    "euro due",
    "EUR sei",
]


@pytest.mark.parametrize("note", CURRENCY_NUMBER_WORD_NOTES)
def test_restricted_chat_masks_currency_number_words(note):
    from smartbi.api import chat

    assert chat._restricted_operating_rows([{"product": note, "region": "Roma"}]) == [{"region": "Roma"}]


@pytest.mark.asyncio
@pytest.mark.parametrize("note", CURRENCY_NUMBER_WORD_NOTES)
async def test_restricted_preview_masks_currency_number_words(upload, note):
    result = await upload("preview", False, [["单号", "nota"], ["QA-A", note]])
    assert result["maskedColumns"] == ["nota"]
    assert result["rows"] == [["QA-A", None]]


@pytest.mark.asyncio
async def test_authorized_preview_keeps_currency_number_words(upload):
    note = "USD due next week"
    result = await upload("preview", True, [["单号", "nota"], ["QA-A", note]])
    assert result.get("maskedColumns", []) == []
    assert result["rows"] == [["QA-A", note]]


def test_finance_vocabulary_matches_java():
    import json
    import re
    from pathlib import Path
    from smartbi.api import chat

    src = Path(__file__).resolve().parents[2] / "java/cretas-api/src/main/java/com/cretas/aims/controller"
    controller = (src / "SmartBIUploadController.java").read_text(encoding="utf8")

    def java_pattern(name):
        expr = re.search(rf'String SPELLED_{name} = ([^;]+);', controller)[1]
        return "".join(json.loads(part) for part in re.findall(r'"[^"]+"', expr))

    currency = java_pattern("CURRENCY")
    assert currency == insight_price_visibility._CURRENCY
    assert java_pattern("SCALE") == insight_price_visibility._SPELLED_SCALE.pattern
    assert java_pattern("PRICE_LABEL") == insight_price_visibility._PRICE_LABEL_RE.pattern
    number = java_pattern("NUMBER")
    assert number == insight_price_visibility._SPELLED_NUMBER
    expr = controller.split("Pattern SPELLED_CURRENCY_AMOUNT = java.util.regex.Pattern.compile(", 1)[1].split(", WORD_FLAGS)", 1)[0]
    parts = {"SPELLED_NUMBER": number, "SPELLED_CURRENCY": currency}
    # Expand Java's Unicode property with its independently checked Python equivalent.
    assert java_pattern("SYMBOL") == r"\p{Sc}"
    parts["SPELLED_SYMBOL"] = insight_price_visibility._SPELLED_SYMBOL
    pattern = "".join(parts[token] if token in parts else json.loads(token)
                      for token in re.split(r"\s+\+\s+", expr.strip()))
    assert pattern == insight_price_visibility._SPELLED_CURRENCY_AMOUNT.pattern
    import unicodedata
    symbol = re.compile(insight_price_visibility._SPELLED_SYMBOL)
    for codepoint in range(0x110000):
        char = chr(codepoint)
        if unicodedata.category(char) != "Cn":
            assert bool(symbol.fullmatch(char)) == (unicodedata.category(char) == "Sc"), hex(codepoint)
    for name in ("UPLOAD_CN", "UPLOAD_KEYS", "UPLOAD_WORDS"):
        java = re.search(rf'{name} = "([^"]+)";', controller)[1]
        assert set(java.split("|")) == set(getattr(chat, "_" + name).split("|"))
    for word in chat._UPLOAD_CN.split("|"):
        assert not chat._safe_upload_dimension("客户", word + "八"), word
    assert chat._safe_upload_dimension("客户", "三成")
