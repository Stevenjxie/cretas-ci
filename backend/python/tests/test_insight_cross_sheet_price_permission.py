"""B149/B150: single-sheet AI insight and cross-sheet synthesis follow the configured price check.

Both tiers go through the real routes; only the Java price lookup, the model and the
upload read are replaced. Hidden tier: no money column reaches the model or the
response. Visible tier: money columns still reach the model and the response.
"""
import json
from types import SimpleNamespace

import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
from starlette.middleware.base import BaseHTTPMiddleware

from smartbi.api import cross_sheet, insight
from services import cross_sheet_aggregator as cross_sheet_alias
from smartbi.services import cross_sheet_aggregator
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

FACTORY = "F-PRICE-TEST"
ROWS = [
    {"产品": "鸡排", "数量": 120, "销售额": 98765.43, "成本": 51234.5},
    {"产品": "鸡柳", "数量": 80, "销售额": 45678.9, "成本": 21000.0},
]
MONEY_TEXTS = ("98765", "45678", "51234", "销售额", "成本")


class _Identity(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        request.state.auth_method = "jwt"
        request.state.factory_id = FACTORY
        request.state.role = "viewer"
        request.state.user_id = "42"
        return await call_next(request)


class _Model:
    """Records what reached the model and echoes it back, as a leaking model would."""

    def __init__(self):
        self.seen = []

    def _result(self, data, analysis_context):
        self.seen.append({"data": data, "context": analysis_context})
        echoed = json.dumps(data, ensure_ascii=False)
        return {
            "success": True,
            "insights": [
                {"type": "summary", "text": f"数据：{echoed}"},
                {"type": "trend", "text": "鸡排销售额 98,765.43 元，高于鸡柳"},
                {"type": "comparison", "text": "鸡排数量 120 件，多于鸡柳 80 件"},
            ],
            "totalGenerated": 3,
            "method": "llm",
        }

    async def generate_insights(self, *, data, metrics=None, analysis_context=None, **_):
        return self._result(data, analysis_context)

    async def generate_insights_stream(self, *, data, metrics=None, analysis_context=None, **_):
        result = self._result(data, analysis_context)
        yield {"event": "chunk", "data": result["insights"][1]["text"]}
        yield {"event": "done", "data": json.dumps(result, ensure_ascii=False)}


@pytest.fixture
async def entry(monkeypatch, analysis_cache):
    policy = SimpleNamespace(allowed=False, calls=0)

    async def price_check(_request, spec):
        if spec == "SALES_OR_FINANCE":
            return True
        assert spec == "UPLOAD"
        policy.calls += 1
        return policy.allowed

    model = _Model()
    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", price_check)

    monkeypatch.setattr(insight, "insight_generator", model)

    summaries = []

    async def fetch(_self, upload_id, factory_id):
        assert factory_id == FACTORY
        return [dict(row) for row in ROWS]

    async def summarize(_self, kpi_comparison, all_sheet_data, **_):
        summaries.append({"kpis": kpi_comparison, "data": all_sheet_data})
        return "鸡排表销售额合计 144,444.33 元，" + json.dumps(kpi_comparison, ensure_ascii=False)

    # The route imports the aggregator through the historical `services` alias.
    for module in {cross_sheet_aggregator, cross_sheet_alias}:
        monkeypatch.setattr(module.CrossSheetAggregator, "_fetch_sheet_data", fetch)
        monkeypatch.setattr(module.CrossSheetAggregator, "_generate_ai_summary", summarize)
        monkeypatch.setattr(module, "get_settings", lambda: SimpleNamespace(llm_api_key="synthetic"))

    app = FastAPI()
    app.add_middleware(_Identity)
    app.include_router(insight.router, prefix="/api/insight")
    app.include_router(cross_sheet.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, policy, model, summaries


def _no_money(payload) -> None:
    text = json.dumps(payload, ensure_ascii=False)
    for needle in MONEY_TEXTS:
        assert needle not in text, f"{needle!r} leaked: {text}"


def _done(response):
    assert response.status_code == 200
    frames = [frame.splitlines() for frame in response.text.strip().split("\n\n") if frame.strip()]
    events = [(lines[0].removeprefix("event: "), lines[1].removeprefix("data: ")) for lines in frames]
    return events, json.loads([data for name, data in events if name == "done"][-1])


async def _call(client, path):
    body = {"data": ROWS, "analysisContext": "本月销售额 98765.43 元，成本 51234.5 元"}
    if path == "/api/insight/analyze-metrics":
        return await client.post(path, json=ROWS)
    return await client.post(path, json=body)


@pytest.mark.parametrize("path", ["/api/insight/generate", "/api/insight/analyze-metrics"])
async def test_hidden_tier_insight_sends_and_returns_no_money(entry, path):
    client, policy, model, _ = entry
    response = await _call(client, path)
    assert response.status_code == 200
    body = response.json()
    assert policy.calls == 1
    assert model.seen, "model was not called with the permitted operating data"
    _no_money(model.seen)
    assert model.seen[-1]["data"] == [{"产品": "鸡排", "数量": 120}, {"产品": "鸡柳", "数量": 80}]
    _no_money(body)
    assert body["success"] is True
    assert any("120" in item["text"] for item in body["insights"]), body


@pytest.mark.parametrize("path", ["/api/insight/generate", "/api/insight/analyze-metrics"])
async def test_visible_tier_insight_keeps_money(entry, path):
    client, policy, model, _ = entry
    policy.allowed = True
    response = await _call(client, path)
    body = response.json()
    assert "98765.43" in json.dumps(model.seen[-1]["data"], ensure_ascii=False)
    assert any("98,765.43" in item["text"] for item in body["insights"]), body


async def test_hidden_tier_stream_has_no_money_in_any_frame(entry):
    client, policy, model, _ = entry
    response = await _call(client, "/api/insight/generate-stream")
    events, done = _done(response)
    assert policy.calls == 1
    assert [name for name, _ in events] == ["done"]
    _no_money(events)
    _no_money(model.seen)
    assert done["success"] is True and done["insights"]


async def test_visible_tier_stream_still_streams_money(entry):
    client, policy, _, _ = entry
    policy.allowed = True
    events, done = _done(await _call(client, "/api/insight/generate-stream"))
    assert "chunk" in [name for name, _ in events]
    assert any("98,765.43" in item["text"] for item in done["insights"])


async def test_hidden_tier_without_operating_columns_does_not_call_model(entry):
    client, _, model, _ = entry
    response = await client.post("/api/insight/generate", json={"data": [{"销售额": 1.5, "成本": 2.5}]})
    body = response.json()
    assert model.seen == []
    assert body["success"] is True and body["insights"] == []
    assert "价格权限" in body["message"]


async def test_hidden_tier_cross_sheet_has_no_money(entry):
    client, policy, _, summaries = entry
    response = await client.post("/api/smartbi/cross-sheet-analysis",
                                 json={"upload_ids": [11, 12], "sheet_names": ["一月", "二月"]})
    body = response.json()
    assert response.status_code == 200 and body["success"] is True, body
    assert policy.calls == 1
    assert summaries, "summary was not generated from the permitted data"
    _no_money(summaries)
    _no_money(body)
    assert [item["kpis"] for item in body["kpiComparison"]] == [{"数量": 200.0}, {"数量": 200.0}]


async def test_visible_tier_cross_sheet_keeps_money(entry):
    client, policy, _, summaries = entry
    policy.allowed = True
    response = await client.post("/api/smartbi/cross-sheet-analysis",
                                 json={"upload_ids": [11, 12], "sheet_names": ["一月", "二月"]})
    body = response.json()
    assert body["success"] is True, body
    assert "销售额" in body["kpiComparison"][0]["kpis"]
    assert "144,444.33" in body["aiSummary"]
