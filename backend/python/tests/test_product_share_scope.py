"""Product-share calculations, source binding, and cache compatibility."""
import hashlib
import json
from pathlib import Path
from types import SimpleNamespace

import pandas as pd
import pytest

from common import smartbi_analysis_cache as storage
from common.smartbi_analysis_cache import AnalysisScope
from smartbi.api import chat
from smartbi.services import question_chart
from smartbi.services.insights import chart_insight_service as insight
from smartbi.services.llm_answer_cache import ANSWER_CACHE_VERSION, compute_cache_key
from smartbi.services.query_normalizer import normalize_for_match
from tests import test_weimei_retest_r4 as fixture
from tests.analysis_cache_fixtures import MemoryCache, analysis_cache
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask_facts  # noqa: F401
from tests.test_weimei_upload_r3 import assert_reason, term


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
def local_services(monkeypatch, analysis_cache):
    async def no_vector_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_vector_matches)


REVENUE, MARGIN, PRODUCT, DAY = "销售收入(万元)", "毛利(万元)", "产品名称", "日期"


def amount(number, locale):
    text = f"{number:,.2f}"
    return text.translate(str.maketrans(",.", ".,")) if locale == "it-IT" else text


def group_plan(*metrics):
    return {"intent": "compute", "group_by": [PRODUCT], "include_total": True, "include_group_share": True,
            "metrics": [{"func": "sum", "col": col} for col in metrics]}


def share_plan(filters):
    return {"intent": "compute", "operation": {"kind": "share", "numerator": {"col": REVENUE, "filters": filters},
                                              "denominator": {"col": REVENUE}}}


@pytest.mark.parametrize("case, locale, query", [
    (name, locale, query) for name, *queries in CASES for locale, query in zip(LOCALES, queries)
])
async def test_compound_share_publishes_only_matching_facts(monkeypatch, case, locale, query):
    # Human-authored structured plans for the same scopes. The test derives
    # each denominator and cell value directly from the frozen fixture.
    grand_total = sum(row[REVENUE] for row in ROWS)
    metrics = (REVENUE, MARGIN) if case == "margin" else (REVENUE,)
    options = {"sheet_id": "71", "locale": locale, "post": True}
    alternate = [{**ROWS[0], PRODUCT: "OTHER_SOURCE", REVENUE: 987654}]
    table = {71: (ROWS, FIELDS), 72: (alternate, FIELDS)}
    plans = {
        "one-product": share_plan([term(PRODUCT, "==", "酱牛肉")]),
        "selected-products": share_plan([term(PRODUCT, "!=", "酱牛肉")]),
        "explain-decline": group_plan(*metrics),
        "margin": group_plan(*metrics),
        "trend": {"intent": "compute", "columns": [DAY, PRODUCT, REVENUE], "sort_by": DAY, "descending": False},
        "compare-months": group_plan(*metrics),
    }
    assert not question_chart.is_product_revenue_share(query)
    if case == "compare-months":
        selected = []

        async def reject_cross_month_total(_engine, prompt, _system):
            [candidate] = json.loads(prompt)["candidates"]
            assert candidate["group_by"] == [PRODUCT]
            assert all(scope["window"] is None and not scope["filters"] for scope in candidate["numerator"])
            selected.append(True)
            return '{"decision":"unavailable"}'

        monkeypatch.setattr(chat, "_select_upload_facts", reject_cross_month_total)
        events, done, narrative, _ = await fixture.ask(monkeypatch, query, table, plans=[plans[case]], **options)
        assert not narrative and selected == [True]
        assert_reason(events, done)
        return
    events, done, _, _ = await ask_facts(monkeypatch, query, table, plans=[plans[case]], **options)
    body = done["answer"]
    assert done["source"] == "upload_bound_facts" and not done.get("incompleteReason")
    assert ANSWERS[locale] not in body and all(ANSWERS[locale] not in str(event) for event in events)
    assert all("OTHER_SOURCE" not in str(event) and "987654" not in str(event) for event in events)
    assert [data for kind, data in events if kind == "charts"] == ([done["charts"]] if done["charts"] else [])
    normalized = normalize_for_match(query)
    old = MAIN_KEYS[f"{case}-{locale}"]
    assert all(compute_cache_key("TEST", normalized, 71, upload_grounding=grounded) != stale
               for grounded, stale in zip((True, False), old["legacy"]))
    if case in ("one-product", "selected-products"):
        is_beef = case == "one-product"
        numerator = sum(row[REVENUE] for row in ROWS if (row[PRODUCT] == "酱牛肉") is is_beef)
        assert f"{PRODUCT} {'==' if is_beef else '!='} 酱牛肉" in body
        assert body.count(REVENUE) == 2 and f"= {amount(numerator * 100 / grand_total, locale)}%" in body
        assert "毛利" not in body and done["charts"] == []
    elif case == "trend":
        [chart] = done["charts"]
        [series] = chart["option"]["series"]
        assert chart["option"]["xAxis"]["data"] == [row[DAY] for row in ROWS]
        assert series["name"] == REVENUE and len(series["data"]) == len(ROWS)
        assert all(row[DAY] in body and row[PRODUCT] in body and f"{REVENUE}: {row[REVENUE]}" in body for row in ROWS)
    else:
        assert len(done["charts"]) == len(metrics)
        by_metric = {chart["option"]["series"][0]["name"]: chart["option"] for chart in done["charts"]}
        for metric in metrics:
            total = sum(row[metric] for row in ROWS)
            assert f"{metric} · " in body and f"= {amount(total, locale)} 万元" in body
            for row in ROWS:
                assert f"{PRODUCT}={row[PRODUCT]} = {amount(row[metric], locale)} 万元" in body
                assert f"{PRODUCT}={row[PRODUCT]} = {amount(row[metric] * 100 / total, locale)}%" in body
            axes = by_metric[metric]
            assert axes["yAxis"]["name"] == "万元"
            assert dict(zip(axes["xAxis"]["data"], axes["series"][0]["data"])) == {row[PRODUCT]: row[metric] for row in ROWS}


MAIN_KEYS = json.loads((Path(__file__).with_name("fixtures") / "product_share_scope_main.json").read_text(encoding="utf-8"))


@pytest.mark.parametrize("locale, query", list(zip(LOCALES, CASES[-1][1:])))
async def test_old_product_share_cache_is_cold_and_bound_payload_replays_identically(monkeypatch, locale, query):
    reads = []

    class ObservedCache(MemoryCache):
        async def acquire(self, key):
            reads.append(key.field)
            return await super().acquire(key)

    cache = ObservedCache()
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

    old_fields = MAIN_KEYS[f"selected-products-{locale}"]["sse"]
    assert len(old_fields) == 1
    for key in old_fields:
        cache.values[key] = ("from-main", payload)
    new_fields = []

    def record_bound_key(scope, surface, data, **kwargs):
        key = original_key(scope, surface, data, **kwargs)
        if surface == "chat-upload-bound-result":
            new_fields.append(key.field)
        return key

    monkeypatch.setattr(chat, "result_key", record_bound_key)
    selected = [row for row in ROWS if row[PRODUCT] in {"A", "C"}]
    # The fixture's requested names are the first two sorted products.
    # Keeping the aggregation scope open preserves the whole-table denominator.
    selected_plan = {**group_plan(REVENUE), "publish": "exact", "sort_by": PRODUCT,
                     "descending": False, "limit": 2}
    args = {"sheet_id": "71", "locale": locale, "post": True, "plans": [selected_plan]}
    _, cold, prompts, _ = await fixture.ask(monkeypatch, query, {71: (ROWS, FIELDS)}, **args)
    assert not cold["cacheHit"] and not prompts and not cold.get("incompleteReason")
    assert all(old_key not in reads for old_key in old_fields)
    [new_key] = new_fields
    assert new_key in cache.values and new_key not in old_fields
    total = sum(row[REVENUE] for row in ROWS)
    assert f"= {amount(total, locale)} 万元" in cold["answer"]
    assert all(f"{PRODUCT}={row[PRODUCT]} = {amount(row[REVENUE] * 100 / total, locale)}%" in cold["answer"]
               for row in selected)
    assert payload["answer"] not in cold["answer"] and cold.get("blocks") != payload["blocks"]
    assert cold["charts"] and cold["charts"] != payload["charts"]
    assert cold["charts"][0]["option"]["xAxis"]["data"] == [row[PRODUCT] for row in selected]
    _, hot, prompts, planner = await fixture.ask(monkeypatch, query, {71: (ROWS, FIELDS)}, **args)
    assert hot["cacheHit"] and not prompts and not planner
    assert new_fields == [new_key, new_key]
    assert all(hot.get(field) == cold.get(field) for field in ("answer", "charts", "blocks"))
    cache.values[new_key][1]["chart_source_id"] = 72
    events, stale, _, _ = await fixture.ask(monkeypatch, query, {71: (ROWS, FIELDS)}, **args)
    assert stale["cacheHit"] and stale["answer"] == hot["answer"]
    assert stale["charts"] == [] and all(kind != "charts" for kind, _ in events)


@pytest.mark.parametrize("locale, query", QUERIES)
async def test_exact_share_adds_only_the_sse_key_suffix(monkeypatch, locale, query):
    memory = MemoryCache()
    monkeypatch.setattr(storage, "get_cache", lambda: memory)
    original_key = chat.result_key
    seen = []

    def capture(scope, surface, data, **kwargs):
        key = original_key(scope, surface, data, **kwargs)
        if surface in ("chat-general-sse", "chat-upload-bound-result"):
            seen.append((surface, key.field, kwargs))
        return key

    class AggregatedUpload(fixture.FakeConn):
        async def fetch(self, sql, *args):
            if "AS label" in sql and "AS total" in sql:
                assert args[:4] == (71, fixture.FACTORY, "产品名称", "销售收入(万元)")
                return [{"label": row["产品名称"], "total": row["销售收入(万元)"], "n": 1} for row in ROWS]
            return await super().fetch(sql, *args)

    monkeypatch.setattr(fixture, "FakeConn", AggregatedUpload)
    monkeypatch.setattr(chat, "result_key", capture)
    events, done, prompts, _ = await fixture.ask(
        monkeypatch, query, {71: (ROWS, FIELDS)}, sheet_id="71", post=True, locale=locale, answer=ANSWERS[locale],
    )
    assert not prompts and not done.get("incompleteReason")
    [(surface, key, kwargs)] = seen
    assert surface == "chat-upload-bound-result" and kwargs["question"] == query
    assert kwargs["prompt_version"] != "chat-general-sse-v4" and key in memory.values
    [chart] = done["charts"]
    result = chart["question_chart"]
    assert result["measure"] == "销售收入(万元)" and result["total"] == 200 and result["month"] is None
    assert [value["pct"] for value in result["shares"]] == [60, 27.5, 12.5]
    assert [value["label"] for value in result["shares"]] == ["酱牛肉", "A", "C"]
    found_percent = ("60,0%", "27,5%", "12,5%") if locale == "it-IT" else ("60.0%", "27.5%", "12.5%")
    assert all(value in done["answer"] for value in found_percent)
    assert ("万元" if locale == "zh-CN" else "CNY") in done["answer"]
    assert result["display_answer"] == done["answer"] == "".join(text for kind, text in events if kind == "chunk")
    assert [payload for event, payload in events if event == "charts"] == [[chart]]
    assert all(ANSWERS[locale] not in text for text in [done["answer"], *(chunk for kind, chunk in events if kind == "chunk")])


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
def test_legacy_pg_key_separates_schema_scope_and_exact_share(upload_grounding):
    raw_query = QUERIES[0][1]
    normalized = normalize_for_match(raw_query)
    parts = ["TEST", normalized.lower(), "71"]
    main_parts = (["chat-general-answer-v7"] if upload_grounding else []) + parts
    version = ANSWER_CACHE_VERSION if upload_grounding else f"{ANSWER_CACHE_VERSION}-legacy"
    key = compute_cache_key("TEST", normalized, 71, upload_grounding=upload_grounding)
    assert key != hashlib.sha256("|".join(main_parts).encode()).hexdigest()
    assert key == hashlib.sha256("|".join([version, *parts]).encode()).hexdigest()
    assert compute_cache_key("TEST", normalized, 71, upload_grounding=upload_grounding,
                             product_share=question_chart.is_product_revenue_share(raw_query)) == hashlib.sha256(
        "|".join([version, *parts, "share-v3"]).encode()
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
    assert parts.pop("share_version", None) == ("share-v3" if exact else None)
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
