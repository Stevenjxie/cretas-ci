"""Product-share scope and cache parity with origin/main 253b32390d.

B392 bumped the prompt version, so the SSE keys differ from that commit. Payload and legacy keys stay identical.
"""
import hashlib
import json
import os
from pathlib import Path
from types import SimpleNamespace

import pandas as pd
import pytest

from common import smartbi_analysis_cache as storage
from common.smartbi_analysis_cache import AnalysisScope
from smartbi.api import chat
from smartbi.services import question_chart
from smartbi.services.insights import chart_insight_service as insight
from smartbi.services.llm_answer_cache import compute_cache_key
from smartbi.services.query_normalizer import normalize_for_match
from tests import test_weimei_retest_r4 as fixture
from tests.analysis_cache_fixtures import MemoryCache
from tests.test_weimei_retest_r4 import _clean_agg_cache  # noqa: F401


CASES = [
    ("one-product", "酱牛肉产品的销售额占比是多少？",
     "What share of sales does the Braised Beef product account for?",
     "Qual è la quota delle vendite del prodotto Manzo brasato?"),
    ("explain-decline", "各产品销售额占比，并说明为什么下降",
     "What is the sales share of each product? Explain why it declined.",
     "Qual è la quota delle vendite di ogni prodotto? Spiega perché è diminuita."),
    ("trend", "各产品销售额趋势和结构", "Sales trend and revenue breakdown by product",
     "Andamento delle vendite e ripartizione del fatturato per prodotto"),
    ("margin", "各产品销售额占比与毛利占比", "Sales share and gross margin share of each product",
     "Quota delle vendite e quota del margine lordo di ogni prodotto"),
    ("compare-months", "本月和上月各产品销售额占比对比",
     "Compare the sales share of each product this month and last month",
     "Confronta la quota delle vendite di ogni prodotto per questo mese e il mese scorso"),
    ("selected-products", "A 和 C 产品的占比", "What is the sales share for products A and C?",
     "Qual è la quota delle vendite dei prodotti A e C?"),
]
LOCALES = ("zh-CN", "en-US", "it-IT")
QUERIES = [
    ("zh-CN", "各产品的销售额占比是多少？用图表展示"),
    ("en-US", "What share of sales does each product account for? Show a chart."),
    ("it-IT", "Qual è la quota delle vendite di ogni prodotto? Mostra un grafico."),
]
ROWS = [
    {"日期": "2026-10-01", "产品名称": "酱牛肉", "销售收入(万元)": 120, "毛利(万元)": 15},
    {"日期": "2026-11-01", "产品名称": "A", "销售收入(万元)": 55, "毛利(万元)": 11},
    {"日期": "2026-11-02", "产品名称": "C", "销售收入(万元)": 25, "毛利(万元)": 5},
]
FIELDS = [("日期", False, True, True), ("产品名称", False, True, False),
          ("销售收入(万元)", True, False, False), ("毛利(万元)", True, False, False)]
ANSWERS = {
    "zh-CN": "已查看销售记录。下降原因需要进一步核对。",
    "en-US": "I checked the sales records. The cause of the decline needs further review.",
    "it-IT": "Ho verificato i dati delle vendite. La causa del calo richiede un controllo.",
}


@pytest.fixture(autouse=True)
def local_services(monkeypatch):
    async def no_vector_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_vector_matches)


async def _ask_with_sse_key(monkeypatch, locale, query):
    original_key = chat.result_key
    observed = []

    def capture(scope, surface, data, **kwargs):
        key = original_key(scope, surface, data, **kwargs)
        if surface == "chat-general-sse":
            assert key is not None
            observed.append((key.field, scope, data, kwargs))
        return key

    monkeypatch.setattr(chat, "result_key", capture)
    events, done, _, _ = await fixture.ask(
        monkeypatch, query, {71: (ROWS, FIELDS)}, sheet_id="71", answer=ANSWERS[locale], locale=locale, post=True,
    )
    assert done["success"]
    return events, done, observed


@pytest.mark.parametrize("case, locale, query", [
    (name, locale, query) for name, *queries in CASES for locale, query in zip(LOCALES, queries)
])
async def test_compound_share_preserves_main_bytes(monkeypatch, case, locale, query):
    capture_dir = os.environ.get("FIX_ASK_PRECISION_CAPTURE_MAIN")
    events, done, sse = await _ask_with_sse_key(monkeypatch, locale, query)
    payload = {
        **{key: done[key] for key in ("answer", "charts", "blocks") if key in done},
        "chart_frames": [data for kind, data in events if kind == "charts"],
    }
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
    normalized = normalize_for_match(query)
    evidence = {
        "payload_sha256": hashlib.sha256(encoded).hexdigest(),
        "sse": [key for key, *_ in sse],
        "legacy": [compute_cache_key("TEST", normalized, 71, upload_grounding=g) for g in (True, False)],
    }
    identity = f"{case}-{locale}"
    if capture_dir:
        artifact = Path(capture_dir) / f"{identity}.json"
        artifact.write_text(json.dumps({"expected": evidence, "payload": payload}, ensure_ascii=False), encoding="utf-8")
    else:
        snapshot = Path(__file__).with_name("fixtures") / "product_share_scope_main.json"
        expected = json.loads(snapshot.read_text(encoding="utf-8"))
        assert evidence == expected[identity]
        assert not question_chart.is_product_revenue_share(query)


@pytest.mark.parametrize("locale, query", list(zip(LOCALES, CASES[-1][1:])))
async def test_existing_nonempty_blocks_and_chart_are_replayed_from_the_main_key(monkeypatch, locale, query):
    cache = MemoryCache()
    monkeypatch.setattr(storage, "get_cache", lambda: cache)
    original_key = chat.result_key
    payload = {
        "success": True,
        "answer": ANSWERS[locale],
        "charts": [{"type": "pie", "option": {"series": [{"type": "pie", "data": [
            {"name": "A", "value": 55}, {"name": "C", "value": 25},
        ]}]}}],
        "blocks": {"version": 1, "items": [{"type": "table", "columns": ["Product"], "rows": [["A"], ["C"]]}]},
    }

    def seed_main(scope, surface, data, **kwargs):
        if surface == "chat-general-sse":
            main_data = data[:-1] if data[-1] == "share-v2" else data
            key = original_key(scope, surface, main_data, **{**kwargs, "prompt_version": "chat-general-sse-v4"})
            cache.values[key.field] = ("from-main", payload)
        return original_key(scope, surface, data, **kwargs)

    monkeypatch.setattr(chat, "result_key", seed_main)
    _, done, prompts, _ = await fixture.ask(
        monkeypatch, query, {71: (ROWS, FIELDS)}, sheet_id="71", locale=locale, post=True, answer=ANSWERS[locale],
    )
    assert done["cacheHit"] and not prompts
    assert {key: done[key] for key in payload} == payload


@pytest.mark.parametrize("locale, query", QUERIES)
async def test_exact_share_adds_only_the_sse_key_suffix(monkeypatch, locale, query):
    _, _, sse = await _ask_with_sse_key(monkeypatch, locale, query)
    (actual, scope, data, kwargs), = sse
    assert data[-1] == "share-v2"
    assert kwargs["prompt_version"] == "chat-general-sse-v4"
    assert actual != chat.result_key(scope, "chat-general-sse", data[:-1], **kwargs).field


@pytest.mark.parametrize("locale, query", [
    ("zh-CN", "11月份，每个产品的营收构成？画饼图"),
    ("zh-CN", "所有产品的销售收入占比是多少（11月）？"),
    ("en-US", "What is the revenue breakdown by product in November? Draw a pie chart."),
    ("it-IT", "A novembre, qual è la quota del fatturato di ciascun prodotto? Disegna un grafico a torta."),
])
def test_standalone_month_share_uses_only_that_month(locale, query):
    chart = question_chart.build_question_chart(query, pd.DataFrame(ROWS), locale=locale)
    assert chart["question_chart"]["month"] == 11
    assert chart["question_chart"]["total"] == 80
    assert [point["name"] for point in chart["option"]["series"][0]["data"]] == ["A", "C"]


@pytest.mark.parametrize("upload_grounding", [False, True])
def test_legacy_pg_key_changes_only_for_exact_share(upload_grounding):
    raw_query = QUERIES[0][1]
    normalized = normalize_for_match(raw_query)
    parts = (["chat-general-answer-v7"] if upload_grounding else []) + ["TEST", normalized.lower(), "71"]
    main_key = hashlib.sha256("|".join(parts).encode()).hexdigest()
    assert compute_cache_key("TEST", normalized, 71, upload_grounding=upload_grounding) == main_key
    assert compute_cache_key("TEST", normalized, 71, upload_grounding=upload_grounding,
                             product_share=question_chart.is_product_revenue_share(raw_query)) == hashlib.sha256(
        "|".join([*parts, "share-v2"]).encode()
    ).hexdigest()


@pytest.mark.parametrize("query, exact", [(QUERIES[0][1], True), (CASES[1][1], False)])
@pytest.mark.parametrize("fallback", [False, True])
async def test_nonstream_legacy_adds_marker_only_for_exact_share(monkeypatch, query, exact, fallback):
    request = chat.GeneralAnalysisRequest(query=query, allow_tenant_data_fallback=fallback)
    web_request = SimpleNamespace(headers={}, state=SimpleNamespace(factory_id="TEST", user_id=42, role="factory_super_admin"))
    calls = []
    make_key = chat._make_chat_cache_key

    def observed(name, **parts):
        result = make_key(name, **parts)
        calls.append((name, parts, result))
        return result

    monkeypatch.setattr(chat, "_make_chat_cache_key", observed)
    monkeypatch.setattr(chat, "_chat_cache_get", lambda key: {"success": True, "answer": "cached"})
    result = await chat._general_analysis(request, web_request, "zh-CN", "TEST", None, {})
    assert result.answer == "cached"
    (name, parts, actual), = calls
    assert name == "general_analysis_v4"
    assert parts.pop("share_version", None) == ("share-v2" if exact else None)
    assert (actual != make_key(name, **parts)) is exact


@pytest.mark.parametrize("locale, unit", [
    ("zh-CN", "万元"), ("en-US", ""), ("it-IT", "元"),
    ("en-US", "万元"), ("it-IT", "万元"),
])
def test_chart_insight_key_isolates_legacy_entries_and_preserves_currency_units(locale, unit):
    from dataclasses import replace

    ctx = insight.ChartInsightContext("PIE", "product", "revenue", "sum", "factory", "share",
                                     "finance_visible", "TEST", [123.45, 76.55], ["A", "C"],
                                     series_unit=unit, locale=locale)
    main_data = {key: getattr(ctx, key) for key in (
        "chart_type", "x_dim", "y_metric", "aggregation", "domain", "data_pattern", "series_values",
        "series_labels", "data_version",
    )}
    scope = AnalysisScope("TEST", "chart:finance_visible", locale)
    main_key = chat.result_key(scope, "chart-insight", main_data, prompt_version="chart-insight-v4",
                               model_version=insight.CHART_MODEL_VERSION)
    actual = chat.result_key(scope, "chart-insight", insight._chart_data(ctx),
                             prompt_version=insight.CHART_PROMPT_VERSION, model_version=insight.CHART_MODEL_VERSION)
    assert actual != main_key
    different = replace(ctx, series_unit="USD")
    assert actual != chat.result_key(scope, "chart-insight", insight._chart_data(different),
                                     prompt_version=insight.CHART_PROMPT_VERSION, model_version=insight.CHART_MODEL_VERSION)
