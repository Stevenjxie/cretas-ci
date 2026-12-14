"""BI-PRICE-R2 (B648 + review L1-L3 of BI-PRICE-1209).

All calls go through the real FastAPI routes. Only the Java price lookup, the model
call and the upload read are replaced; the analysis cache is the real cache client
(in-memory backend, or production Redis Lua when SMARTBI_TEST_ANALYSIS_REDIS_URL is set).

B648  /api/insight/quick-summary: without price permission only quantity-type columns
      are summarised, amounts are left out (not zeroed) and the reply says so.
L1    the price-hidden scope never stores an unfiltered model output.
L2    both tiers in turn on one cache; the cross-sheet quantity-only KPI filter is guarded.
L3    without price permission the cross-sheet model prompt asks for quantities only.
"""
import json
from types import SimpleNamespace

import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
from starlette.middleware.base import BaseHTTPMiddleware

from common import smartbi_analysis_cache as storage
from smartbi.api import chart_insight, cross_sheet, insight
from services import cross_sheet_aggregator as cross_sheet_alias
from smartbi.services import cross_sheet_aggregator
from smartbi.services.insight_price_visibility import OPERATING_MEASURE
from smartbi.services.insights.generator import InsightGenerator
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

# Taken at import, before any fixture replaces it.
_REAL_SUMMARY = cross_sheet_aggregator.CrossSheetAggregator._generate_ai_summary

FACTORY = "F-PRICE-R2"


@pytest.mark.parametrize("spec", ["SALES_OR_FINANCE", "PURCHASE", "AR_AP", "UPLOAD", "UNKNOWN"])
async def test_combined_java_price_specs_require_matching_confirmation(monkeypatch, spec):
    import httpx
    from smartbi.services import insight_price_visibility as visibility

    state = SimpleNamespace(auth_method="jwt", factory_id=FACTORY, user_id=42, role="viewer")
    request = SimpleNamespace(state=state)
    monkeypatch.setenv("INTERNAL_API_SECRET", "test-only")
    monkeypatch.setattr(visibility, "java_base_url", lambda: "http://java.test")
    calls = []
    headers = {}

    async def get(self, url, **kwargs):
        calls.append(kwargs["params"].get("spec"))
        return httpx.Response(200, request=httpx.Request("GET", url), headers=headers,
                              json={"success": True, "data": {"allowed": True}})

    monkeypatch.setattr(httpx.AsyncClient, "get", get)
    check = visibility.can_view_insight_prices_for_spec
    if spec == "UNKNOWN":
        assert await check(request, spec) is False
        assert calls == []
    elif spec == "SALES_OR_FINANCE":
        assert await check(request, spec) is True
        assert calls == [None]
    else:
        assert await check(request, spec) is False
        headers["X-Insight-Price-Spec"] = "UPLOAD" if spec == "AR_AP" else "AR_AP"
        assert await check(request, spec) is False
        headers["X-Insight-Price-Spec"] = spec
        assert await check(request, spec) is True
        assert calls == [spec] * 3


@pytest.mark.parametrize("allowed", [True, False])
async def test_selected_upload_ask_uses_upload_grant(monkeypatch, allowed):
    import pandas as pd
    from smartbi.api import chat, financial_dashboard

    checked = []
    restricted = []

    async def grant(request, spec):
        checked.append(spec)
        return allowed if spec == "UPLOAD" else True

    async def calculate(*args, **kwargs):
        restricted.append(kwargs["restricted"])
        return SimpleNamespace(upload_computed=False)

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", grant)
    monkeypatch.setattr(chat, "_bound_upload_json", calculate)
    http = Request({"type": "http", "headers": []})
    http.state.factory_upload_frame = (FACTORY, 11, pd.DataFrame(ROWS))
    request = SimpleNamespace(question="销售额合计", inspection_upload_id=None, analysis_subject=None)
    await financial_dashboard._selected_upload_analysis(request, http, FACTORY, None, {"period_type": "all"}, 11)
    assert checked == ["UPLOAD"]
    assert restricted == [not allowed]


ROWS = [
    {"产品": "鸡排", "数量": 120, "销售额": 98765.43, "成本": 51234.5},
    {"产品": "鸡柳", "数量": 80, "销售额": 45678.9, "成本": 21000.0},
]
MONEY_TEXTS = ("98765", "98,765", "45678", "51234", "144444", "销售额", "成本")
CROSS_BODY = {"upload_ids": [11, 12], "sheet_names": ["一月", "二月"]}


class _Identity(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        request.state.auth_method = "jwt"
        request.state.factory_id = FACTORY
        request.state.role = "viewer"
        request.state.user_id = "42"
        return await call_next(request)


def _no_money(payload) -> None:
    text = json.dumps(payload, ensure_ascii=False)
    for needle in MONEY_TEXTS:
        assert needle not in text, f"{needle!r} leaked: {text}"


def _model_result(data):
    """What a leaking model would answer: it echoes the data and quotes an amount."""
    return {
        "success": True,
        "insights": [
            {"type": "trend", "text": "鸡排销售额 98,765.43 元，高于鸡柳", "source": "llm"},
            {"type": "comparison", "text": "鸡排数量 120 件，多于鸡柳 80 件", "source": "llm"},
            {"type": "summary", "text": "数据：" + json.dumps(data, ensure_ascii=False), "source": "llm"},
        ],
        "totalGenerated": 3,
        "method": "llm",
    }


@pytest.fixture
async def entry(monkeypatch, analysis_cache):
    policy = SimpleNamespace(allowed=False, calls=0, error=None)

    async def price_check(_request, spec):
        if spec == "SALES_OR_FINANCE":
            return True
        assert spec == "UPLOAD"
        policy.calls += 1
        if policy.error:
            raise policy.error
        return policy.allowed

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", price_check)

    # Real generator (real cache path); only the model call is replaced.
    model_calls = []
    generator = InsightGenerator()

    async def fake_generate(data, metrics, analysis_context, insight_types, max_insights,
                            context_info, *, locale=None):
        model_calls.append(data)
        return _model_result(data)

    monkeypatch.setattr(generator, "_generate_insights", fake_generate)
    monkeypatch.setattr(insight, "insight_generator", generator)

    # Record everything written to the analysis cache, whatever the backend.
    stored = []
    original_store = storage.analysis_result.store

    async def spy_store(self, value):
        if self.key is not None:
            stored.append({"permission": self.key.scope.permission, "value": value})
        return await original_store(self, value)

    monkeypatch.setattr(storage.analysis_result, "store", spy_store)

    sheets = {"rows": ROWS}

    async def fetch(_self, upload_id, factory_id):
        assert factory_id == FACTORY
        return [dict(row) for row in sheets["rows"]]

    summaries = []

    async def summarize(_self, kpi_comparison, all_sheet_data, **_):
        summaries.append({"kpis": kpi_comparison, "data": all_sheet_data})
        return "各表合计 " + json.dumps(kpi_comparison, ensure_ascii=False)

    for module in {cross_sheet_aggregator, cross_sheet_alias}:
        monkeypatch.setattr(module.CrossSheetAggregator, "_fetch_sheet_data", fetch)
        monkeypatch.setattr(module.CrossSheetAggregator, "_generate_ai_summary", summarize)
        monkeypatch.setattr(module, "get_settings", lambda: SimpleNamespace(llm_api_key="synthetic"))

    app = FastAPI()
    app.add_middleware(_Identity)
    app.include_router(insight.router, prefix="/api/insight")
    app.include_router(cross_sheet.router, prefix="/api/smartbi")
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield SimpleNamespace(client=client, policy=policy, model_calls=model_calls, stored=stored,
                              sheets=sheets, summaries=summaries)


# ---------------------------------------------------------------- B648 quick-summary

def _column(body, name):
    return next((col for col in body["columns"] if col["name"] == name), None)


MONEY_NUMBERS = ("98765", "98,765", "45678", "51234", "144444", "21000", "1.5", "2.5")
MASKED_STATS = ("min", "max", "mean", "sum", "nullCount", "uniqueCount", "trendPercent")


def _no_money_numbers(payload) -> None:
    """Amount column *names* may be listed (masked); amount *values* and their statistics never."""
    text = json.dumps(payload, ensure_ascii=False)
    for needle in MONEY_NUMBERS:
        assert needle not in text, f"{needle!r} leaked: {text}"


def _assert_masked(col) -> None:
    assert col is not None and col["masked"] is True
    assert "sparkline" not in col
    for stat in MASKED_STATS:
        assert col[stat] is None, f"{col['name']}.{stat} must be null (按权限不显示), got {col[stat]!r}"


@pytest.mark.parametrize("shape", ["object", "array", "upload_id"])
async def test_quick_summary_hidden_tier_keeps_amount_columns_masked_with_null_stats(entry, monkeypatch, shape):
    async def owns(upload_id, factory_id):
        assert upload_id == 77 and factory_id == FACTORY
        return set()

    async def load(upload_id, limit=50000, *, factory_id=None):
        assert upload_id == 77
        assert factory_id == FACTORY
        return [dict(row) for row in ROWS]

    async def agg_map(_upload_id, *, factory_id=None):
        assert factory_id == FACTORY
        return {"数量": "sum", "销售额": "sum", "成本": "sum"}

    monkeypatch.setattr(insight, "_require_quick_summary_upload", owns)
    monkeypatch.setattr(insight, "_load_upload_data", load)
    monkeypatch.setattr(insight, "_load_agg_strategy_map", agg_map)
    payload = {"object": {"data": ROWS}, "array": ROWS, "upload_id": {"upload_id": 77}}[shape]

    response = await entry.client.post("/api/insight/quick-summary", json=payload)

    assert response.status_code == 200
    body = response.json()
    assert entry.policy.calls == 1
    _no_money_numbers(body)
    assert body["success"] is True and body["priceRestricted"] is True
    assert "金额" in body["message"] and "隐藏" in body["message"]
    assert [col["name"] for col in body["columns"]] == ["产品", "数量", "销售额", "成本"]
    assert body["maskedColumns"] == ["销售额", "成本"] and body["columnCount"] == 4
    _assert_masked(_column(body, "销售额"))
    _assert_masked(_column(body, "成本"))
    assert _column(body, "数量")["sum"] == 200.0  # real quantity, not a placeholder
    assert "masked" not in _column(body, "数量")
    assert body["rowCount"] == 2


async def test_quick_summary_visible_tier_keeps_amount_columns(entry):
    entry.policy.allowed = True
    body = (await entry.client.post("/api/insight/quick-summary", json={"data": ROWS})).json()
    assert entry.policy.calls == 1
    assert body["success"] is True and "priceRestricted" not in body and "maskedColumns" not in body
    assert _column(body, "销售额")["sum"] == pytest.approx(144444.33)
    assert _column(body, "成本")["max"] == 51234.5
    assert all("masked" not in col for col in body["columns"])


async def test_quick_summary_hidden_tier_amount_only_data_lists_masked_columns_without_zeros(entry):
    body = (await entry.client.post("/api/insight/quick-summary",
                                    json={"data": [{"销售额": 1.5, "成本": 2.5}]})).json()
    _no_money_numbers(body)
    assert body["success"] is True and body["priceRestricted"] is True
    assert body["rowCount"] == 1 and body["maskedColumns"] == ["销售额", "成本"]
    for col in body["columns"]:
        _assert_masked(col)


async def test_quick_summary_hidden_tier_row_count_is_the_real_row_count(entry):
    """Review F1: a row whose only values are amounts still counts as a row; nullCount follows."""
    rows = [dict(ROWS[0]), {"销售额": 777.0}, dict(ROWS[1])]
    body = (await entry.client.post("/api/insight/quick-summary", json={"data": rows})).json()
    assert body["success"] is True and body["priceRestricted"] is True
    assert body["rowCount"] == 3
    assert _column(body, "数量")["nullCount"] == 1 and _column(body, "数量")["sum"] == 200.0
    assert "777" not in json.dumps(body, ensure_ascii=False)


async def test_live_and_cached_quantity_summary_handle_grouped_numbers_and_nulls(entry):
    from smartbi.services.dashboard_price_projection import restrict_summary

    rows = [{"数量": 1200, "销售额": 98765}, {"数量": "1,200", "销售额": 45678},
            {"数量": None, "销售额": 51234}]
    response = await entry.client.post("/api/insight/quick-summary", json={"data": rows})
    assert response.status_code == 200
    live = response.json()
    cached = restrict_summary(insight.compute_quick_summary(rows))

    for body in (live, cached):
        assert body["rowCount"] == 3
        _assert_masked(_column(body, "销售额"))
        quantity = _column(body, "数量")
        assert quantity["sum"] == 2400
        assert quantity["nullCount"] == 1
        assert quantity["uniqueCount"] == 1
    assert _column(live, "数量") == _column(cached, "数量")


async def test_quick_summary_checks_upload_owner_in_postgres(entry, monkeypatch):
    import os
    from contextlib import asynccontextmanager
    from urllib.parse import urlsplit

    import asyncpg
    from smartbi import config
    from smartbi.api.insight import _load_agg_strategy_map, _load_upload_data

    dsn = os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        pytest.skip("requires the disposable SmartBI PostgreSQL fixture")
    parsed = urlsplit(dsn)
    assert parsed.hostname in {"127.0.0.1", "localhost"}
    assert parsed.path == "/cretas_workflow_verify_test"
    conn = await asyncpg.connect(dsn)
    transaction = conn.transaction()
    await transaction.start()
    try:
        await conn.execute("CREATE ROLE b649_summary_contract NOSUPERUSER NOBYPASSRLS")
        await conn.execute("SET LOCAL ROLE b649_summary_contract")
        assert await conn.fetchval(
            "SELECT NOT rolsuper AND NOT rolbypassrls FROM pg_roles WHERE rolname = current_user"
        ) is True
        await conn.execute("""
            CREATE TEMP TABLE smart_bi_pg_excel_uploads (id bigint PRIMARY KEY, factory_id text);
            CREATE TEMP TABLE smart_bi_dynamic_data (id bigint PRIMARY KEY, upload_id bigint, row_data jsonb);
            CREATE TEMP TABLE smart_bi_pg_field_definitions (upload_id bigint, original_name text, agg_strategy text,
                standard_name text, field_type text, semantic_type text, format_pattern text);
        """)
        await conn.executemany("INSERT INTO smart_bi_pg_excel_uploads VALUES ($1, $2)",
                               [(77, FACTORY), (78, "F_FOREIGN_CONTRACT")])
        await conn.executemany("INSERT INTO smart_bi_dynamic_data VALUES ($1, $2, $3)", [
            (1, 77, json.dumps({"数量": 1200, "销售额": 98765})),
            (2, 78, json.dumps({"数量": 45178, "销售额": 99999})),
        ])

        await conn.executemany("INSERT INTO smart_bi_pg_field_definitions VALUES ($1, $2, $3)", [
            (77, "数量", "sum"),
            (78, "数量", "avg"),
        ])

        class Pool:
            @asynccontextmanager
            async def acquire(self):
                yield conn

        async def get_pool():
            return Pool()

        monkeypatch.setattr(config, "get_pg_pool", get_pool)
        foreign_factory = "F_FOREIGN_CONTRACT"
        assert await _load_upload_data(78, factory_id=foreign_factory) == [{"数量": 45178, "销售额": 99999}]
        assert await _load_upload_data(78, factory_id=FACTORY) == []
        assert await _load_agg_strategy_map(78, factory_id=foreign_factory) == {"数量": "avg"}
        assert await _load_agg_strategy_map(78, factory_id=FACTORY) == {}

        valid = await entry.client.post("/api/insight/quick-summary", json={"upload_id": 77})
        assert valid.status_code == 200
        assert _column(valid.json(), "数量")["sum"] == 1200
        _assert_masked(_column(valid.json(), "销售额"))
        await conn.execute("UPDATE smart_bi_pg_field_definitions SET semantic_type='currency' WHERE upload_id=77")
        conflict = await entry.client.post("/api/insight/quick-summary", json={"upload_id": 77})
        assert conflict.json()["amountsHidden"] is True
        _assert_masked(_column(conflict.json(), "数量"))
        invalid = await entry.client.post("/api/insight/quick-summary", json={"upload_id": 78})
        assert invalid.status_code == 404
        assert invalid.json() == {"detail": "Upload not found"}
    finally:
        await transaction.rollback()
        await conn.close()


async def test_quick_summary_hidden_tier_without_any_amount_or_operating_column_is_empty(entry):
    body = (await entry.client.post("/api/insight/quick-summary", json={"data": [{"备注": "x"}]})).json()
    assert body["success"] is False and body["columns"] == [] and body["priceRestricted"] is True


async def test_quick_summary_price_check_failure_fails_closed(entry):
    entry.policy.error = RuntimeError("java unreachable 98765.43")
    response = await entry.client.post("/api/insight/quick-summary", json={"data": ROWS})
    body = response.json()
    assert entry.policy.calls == 1
    assert body["success"] is False and not body.get("columns")
    _no_money(body)


# ---------------------------------------------------------------- L1 filter before caching

async def test_hidden_tier_stores_only_the_filtered_result(entry):
    response = await entry.client.post("/api/insight/generate", json={"data": ROWS})
    body = response.json()
    assert response.status_code == 200 and body["success"] is True, body
    assert len(entry.model_calls) == 1
    hidden = [item for item in entry.stored if "price-hidden" in item["permission"]]
    # Y must happen: the hidden-tier result was actually written to the cache.
    assert hidden, f"nothing stored under the price-hidden scope: {entry.stored}"
    _no_money(hidden)
    assert any("120" in item["text"] for item in hidden[0]["value"]["insights"])
    _no_money(body)


# ---------------------------------------------------------------- L2 tiers on one cache

async def _generate(entry, allowed):
    entry.policy.allowed = allowed
    response = await entry.client.post("/api/insight/generate", json={"data": ROWS})
    assert response.status_code == 200
    return response.json()


async def test_insight_tiers_in_turn_on_one_cache_never_cross(entry):
    hidden_1 = await _generate(entry, False)
    visible_1 = await _generate(entry, True)
    hidden_2 = await _generate(entry, False)
    visible_2 = await _generate(entry, True)

    for body in (hidden_1, hidden_2):
        _no_money(body)
        assert any("120" in item["text"] for item in body["insights"]), body
    for body in (visible_1, visible_2):
        assert any("98,765.43" in item["text"] for item in body["insights"]), body
    # Each tier misses once and then hits its own entry; neither hits the other's.
    assert len(entry.model_calls) == 2, entry.model_calls
    assert [hidden_1["cacheHit"], visible_1["cacheHit"], hidden_2["cacheHit"], visible_2["cacheHit"]] \
        == [False, False, True, True]
    assert {item["permission"] for item in entry.stored} == {
        "insight:price-hidden:viewer", "insight:price-visible:viewer"}


async def test_cross_sheet_tiers_in_turn_on_one_cache_never_cross(entry):
    bodies = []
    for allowed in (True, False, True, False):
        entry.policy.allowed = allowed
        response = await entry.client.post("/api/smartbi/cross-sheet-analysis", json=CROSS_BODY)
        assert response.status_code == 200
        bodies.append(response.json())
    visible_1, hidden_1, visible_2, hidden_2 = bodies
    for body in (hidden_1, hidden_2):
        _no_money(body)
        assert [item["kpis"] for item in body["kpiComparison"]] == [{"数量": 200.0}, {"数量": 200.0}]
    for body in (visible_1, visible_2):
        assert "销售额" in body["kpiComparison"][0]["kpis"] and "144444.33" in body["aiSummary"]
    assert len(entry.summaries) == 2  # one model call per tier, second round served from cache
    _no_money(entry.summaries[1])


async def test_cross_sheet_hidden_tier_drops_amount_kpi_rows(entry):
    # A financial-report style sheet: the dimension cell names an amount line, the value
    # sits in a quantity column. Only the KPI-key filter can keep "营业收入" out.
    entry.sheets["rows"] = [
        {"产品": "营业收入", "数量": 300},
        {"产品": "鸡排", "数量": 120},
    ]
    response = await entry.client.post("/api/smartbi/cross-sheet-analysis", json=CROSS_BODY)
    body = response.json()
    assert response.status_code == 200 and body["success"] is True, body
    assert entry.summaries, "the projected sheets reached KPI extraction"
    keys = [key for item in body["kpiComparison"] for key in item["kpis"]]
    assert all(OPERATING_MEASURE.fullmatch(key) for key in keys), keys
    text = json.dumps({"kpis": body["kpiComparison"], "charts": body["charts"],
                       "summaryInput": entry.summaries[-1]["kpis"]}, ensure_ascii=False)
    assert "营业收入" not in text, text


# ---------------------------------------------------------------- L3 quantity-only prompt

@pytest.fixture
def real_summary(monkeypatch, entry):
    """Use the real summary builder; capture the payload sent to the model."""
    payloads = []

    async def call_chain(_slot, payload, timeout=None, **_):
        payloads.append(payload)
        return {"choices": [{"message": {"content": "一月与二月数量均为 200 件，持平。"}}]}

    from common import llm_router

    monkeypatch.setattr(llm_router, "call_chain", call_chain)
    for module in {cross_sheet_aggregator, cross_sheet_alias}:
        monkeypatch.setattr(module.CrossSheetAggregator, "_generate_ai_summary", _REAL_SUMMARY)
    return payloads


def _prompt(payload) -> str:
    return "\n".join(message["content"] for message in payload["messages"])


AMOUNT_ASKS = ("亏损金额", "影响金额", "CFO", "利润率排序", "按收入")


async def test_hidden_tier_cross_sheet_prompt_asks_for_quantities_only(entry, real_summary):
    response = await entry.client.post("/api/smartbi/cross-sheet-analysis", json=CROSS_BODY)
    body = response.json()
    assert response.status_code == 200 and body["success"] is True, body
    assert len(real_summary) == 1, "the model was not called"
    prompt = _prompt(real_summary[0])
    for ask in AMOUNT_ASKS:
        assert ask not in prompt, f"{ask!r} asked of the hidden tier: {prompt}"
    assert "数量" in prompt and "200.00" in prompt
    # The instructions may name words like 成本 in a prohibition; no amount value or
    # amount column may be in the data handed to the model.
    for needle in ("98765", "98,765", "45678", "51234", "144,444", "销售额"):
        assert needle not in prompt, f"{needle!r} reached the model: {prompt}"
    # The quantity answer is shown, not replaced by the fixed withheld sentence.
    assert body["aiSummary"] == "一月与二月数量均为 200 件，持平。"


async def test_visible_tier_cross_sheet_prompt_keeps_finance_analysis(entry, real_summary):
    entry.policy.allowed = True
    response = await entry.client.post("/api/smartbi/cross-sheet-analysis", json=CROSS_BODY)
    assert response.json()["success"] is True
    prompt = _prompt(real_summary[0])
    assert "亏损金额" in prompt and "影响金额" in prompt
    assert "销售额" in prompt


# ---------------------------------------------------------------- r122: feedback finds tiered entries

@pytest.mark.parametrize("surface", ["insight", "cross-sheet"])
async def test_feedback_invalidates_own_tier_entry_only(entry, surface):
    async def produce(allowed):
        entry.policy.allowed = allowed
        if surface == "insight":
            response = await entry.client.post("/api/insight/generate", json={"data": ROWS})
        else:
            response = await entry.client.post("/api/smartbi/cross-sheet-analysis", json=CROSS_BODY)
        assert response.status_code == 200
        return response.json()["cacheToken"]

    visible_token = await produce(True)
    hidden_token = await produce(False)
    assert visible_token and hidden_token and visible_token != hidden_token

    async def downvote(allowed, token):
        entry.policy.allowed = allowed
        return await entry.client.post("/api/smartbi/analysis-feedback", json={"cache_token": token})

    # A caller without price permission cannot reach the price-visible entry.
    crossed = await downvote(False, visible_token)
    assert crossed.status_code == 404, crossed.text
    for allowed, token in ((False, hidden_token), (True, visible_token)):
        response = await downvote(allowed, token)
        assert response.status_code == 200 and response.json()["success"] is True, response.text


# ---------------------------------------------------------------- B150 选 A: unpriced db-analysis routes removed

def test_db_analysis_amount_routes_without_price_check_are_gone():
    """/overview, /aggregate, /distinct returned raw amounts with no price check; nobody called them."""
    from smartbi.api import db_analysis

    paths = {route.path for route in db_analysis.router.routes}
    prefix = "/api/smartbi/analysis/db"
    assert f"{prefix}/health" in paths  # positive control: the router itself is read correctly
    # R2: /fields returned raw sampleValues (amounts included) with no price check and had no callers.
    for gone in ("/overview", "/aggregate", "/distinct/{upload_id}", "/fields/{upload_id}"):
        assert prefix + gone not in paths, f"{gone} is back without a price check"


async def test_quick_summary_hidden_tier_lists_unlabelled_numeric_columns_as_masked(entry):
    """Review F7: 总价 / GMV / 均价 are not price labels everywhere, but are dropped numbers → masked, not vanished."""
    rows = [{"产品": "鸡排", "数量": 1, "总价": 98765.43, "GMV": 45678.9, "均价": "51,234.5", "备注": "x"}]
    body = (await entry.client.post("/api/insight/quick-summary", json={"data": rows})).json()
    _no_money_numbers(body)
    assert body["priceRestricted"] is True
    assert set(body["maskedColumns"]) == {"总价", "GMV", "均价"}
    for name in ("总价", "GMV", "均价"):
        _assert_masked(_column(body, name))
    assert _column(body, "备注") is None  # non-numeric, non-price text column: dropped as before


# ---------------------------------------------------------------- B150 选 A / review F1: one keep-list, two copies pinned

def test_java_upload_keep_list_matches_python():
    """Java uploads/{id}/data and Python quick-summary must keep exactly the same columns for price-hidden callers."""
    import pathlib
    import re as _re

    from smartbi.api.chat import _OPERATING_DIMENSIONS

    java = (pathlib.Path(__file__).resolve().parents[2] / "java/cretas-api/src/main/java/com/cretas/aims/controller"
            / "SmartBIUploadController.java").read_text(encoding="utf-8")
    measure = _re.search(r'OPERATING_MEASURE_ALTERNATIVES =\s*((?:"[^"]*"\s*\+?\s*)+);', java)
    dims = _re.search(r"OPERATING_DIMENSIONS = java\.util\.Set\.of\(([^)]*)\);", java)
    assert measure and dims, "Java keep-list constants not found (renamed?)"
    java_measure = "".join(_re.findall(r'"([^"]*)"', measure.group(1)))
    assert OPERATING_MEASURE.pattern == "^(?:" + java_measure + ")$"
    assert set(_re.findall(r'"([^"]*)"', dims.group(1))) == set(_OPERATING_DIMENSIONS)
    assert "数量" in java_measure and "产品" in _OPERATING_DIMENSIONS  # positive control: parsed real content


def test_java_upload_currencies_match_python():
    from pathlib import Path
    import re

    from smartbi.api.chat import _CURRENCY_CODES, _CURRENCY_NAMES

    java = (Path(__file__).resolve().parents[2] / "java/cretas-api/src/main/java/com/cretas/aims/controller"
            / "SmartBIUploadController.java").read_text(encoding="utf-8")
    for key, expected in (("CURRENCIES", _CURRENCY_CODES), ("CURRENCY_NAMES", _CURRENCY_NAMES)):
        declaration = re.search(key + r" = java\.util\.Set\.of\(([^)]*)\);", java)
        assert declaration, key
        assert set(re.findall(r'"([^"]+)"', declaration[1])) == expected
    assert "USD" in _CURRENCY_CODES and "人民币" in _CURRENCY_NAMES
