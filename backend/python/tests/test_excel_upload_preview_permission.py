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
