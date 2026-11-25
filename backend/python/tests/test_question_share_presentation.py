from decimal import Decimal

import pandas as pd
import pytest

from smartbi.services.insights.chart_insight_service import ChartInsightContext, _validate_claims
from smartbi.services.question_chart import build_question_chart, chart_conclusion
from tests import test_weimei_retest_r4 as fixture
from tests.test_weimei_retest_r4 import _clean_agg_cache  # noqa: F401
from tests.upload_plan_fixtures import OVERVIEW, ask_planned, sum_by, top_row, total_of, true_sum_by


QUERIES = {
    "zh-CN": "各产品的销售额占比是多少？用图表展示",
    "en-US": "What share of sales does each product account for? Show a chart.",
    "it-IT": "Qual è la quota delle vendite di ogni prodotto? Mostra un grafico.",
}
MODEL = {
    "zh-CN": "酱牛肉占了 17.24%，排名第一。",
    "en-US": "The leading product accounts for 17.24% of total sales.",
    "it-IT": "Il primo prodotto rappresenta il 17,24% delle vendite totali.",
}
MEASURE = "销售收入(万元)"
BP_GROUPS = [("酱牛肉", 161.90), ("卤鸭脖", 152), ("产品三", 134), ("产品四", 116),
             ("产品五", 107), ("产品六", 103), ("产品七", 92), ("卤鸭掌", 73.22)]


@pytest.fixture(autouse=True)
def local_dependencies(monkeypatch):
    async def no_vector_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_vector_matches)


SHARE_TEXT = {
    "zh-CN": "按销售收入(万元)看，酱牛肉占 17.2%（161.90 万元）；卤鸭脖占 16.2%（152.00 万元）；其余 6 项合计占 66.6%。"
             "\n\n各项占比四舍五入后，合计可能偏离 100.0%。",
    "en-US": "Sales share by product · 酱牛肉 · 17.2% (1,619,000 CNY); 卤鸭脖 · 16.2% (1,520,000 CNY); "
             "The remaining 6 products account for 66.6%.\n\nRounding can make the shares add up to a value other than 100.0%.",
    "it-IT": "Quota delle vendite per prodotto · 酱牛肉 · 17,2% (1.619.000 CNY); 卤鸭脖 · 16,2% (1.520.000 CNY); "
             "Gli altri 6 prodotti rappresentano il 66,6%.\n\nPer effetto dell’arrotondamento, la somma delle quote può "
             "differire dal 100,0%.",
}


@pytest.mark.parametrize("locale, first, second, first_share, second_share", [
    ("zh-CN", "161.90 万元", "152.00 万元", "17.2%", "16.2%"),
    ("en-US", "1,619,000 CNY", "1,520,000 CNY", "17.2%", "16.2%"),
    ("it-IT", "1.619.000 CNY", "1.520.000 CNY", "17,2%", "16,2%"),
])
async def test_bp_07a2_sse_uses_one_presentation(monkeypatch, locale, first, second, first_share, second_share):
    original_fetch = fixture.FakeConn.fetch

    async def fetch(conn, sql, *args):
        if "GROUP BY 1" in sql and "AS label" in sql and args[-2:] == ("产品名称", MEASURE):
            assert args[:2] == (71, fixture.FACTORY)
            return [{"label": name, "total": Decimal(str(value)), "n": 1} for name, value in BP_GROUPS]
        return await original_fetch(conn, sql, *args)

    monkeypatch.setattr(fixture.FakeConn, "fetch", fetch)
    rows = [{"产品名称": name, MEASURE: value} for name, value in BP_GROUPS]
    fields = [("产品名称", False, True, False), (MEASURE, True, False, False)]
    # The model no longer writes the visible text: the planner picks the grouped share
    # and the server renders it, so there is no "corrected prose" flag any more.
    events, done = await ask_planned(
        monkeypatch, QUERIES[locale], rows, sum_by("产品名称", MEASURE, include_group_share=True),
        fields=fields, locale=locale,
    )
    assert done["success"] and not done.get("warning") and not done.get("incompleteReason")
    assert not any(event == "error" for event, _ in events)
    assert [payload for event, payload in events if event == "charts"] == [done["charts"]]
    assert "".join(payload for event, payload in events if event == "chunk") == done["answer"]
    chart, = done["charts"]
    option = chart["option"]
    series, = option["series"]
    assert series["label"]["formatter"] == "__FMT__question_share_label"
    assert option["tooltip"]["formatter"] == "__FMT__question_share_tooltip"
    a, b, *_ = series["data"]
    assert (a["name"], a["value"], a["shareText"], a["amountText"]) == ("酱牛肉", 161.90, first_share, first)
    assert (b["name"], b["value"], b["shareText"], b["amountText"]) == ("卤鸭脖", 152, second_share, second)
    assert all(token in done["answer"] for token in (first, second, first_share, second_share))
    assert all(token in a["questionShareFinding"] for token in (first, first_share))
    # The whole visible text is the server rendering: nothing may be appended to or mixed into it.
    assert done["answer"] == SHARE_TEXT[locale]
    assert "17.24%" not in done["answer"] and "×" not in done["answer"]


@pytest.mark.parametrize("locale", QUERIES)
def test_bp_07a2_chart_and_copy_share_the_same_rounded_values(locale):
    df = pd.DataFrame(BP_GROUPS, columns=["产品名称", MEASURE])
    chart = build_question_chart(QUERIES[locale], df, locale=locale)
    series = chart["option"]["series"][0]
    assert series["label"]["formatter"] == "__FMT__question_share_label"
    points = series["data"]
    top = points[0]
    expect = {"zh-CN": ("17.2%", "161.90 万元"), "en-US": ("17.2%", "1,619,000 CNY"),
              "it-IT": ("17,2%", "1.619.000 CNY")}[locale]
    assert (top["shareText"], top["amountText"]) == expect
    for value in expect:
        assert value in top["questionShareFinding"] and value in chart_conclusion(chart["question_chart"])


@pytest.mark.parametrize("locale", QUERIES)
@pytest.mark.parametrize("values, shares, kind", [
    ([Decimal("99.95504"), Decimal("0.04496"), 0], ["100.0%", "0.0%", "0.0%"], "pie"),
    ([Decimal("99.95"), Decimal("0.05")], ["100.0%", "0.1%"], "pie"),
    ([42], ["100.0%"], "pie"),
    ([1, 1, 1], ["33.3%", "33.3%", "33.3%"], "pie"),
    ([123.45, -4.1, 0], ["", "", ""], "bar"),
    ([0, 0], ["", ""], "bar"),
])
def test_share_edges(locale, values, shares, kind):
    frame = pd.DataFrame({"产品名称": [f"产品{i}" for i in range(len(values))], "销售收入": [float(v) for v in values]})
    chart = build_question_chart(QUERIES[locale], frame, locale=locale)
    assert chart["type"] == kind
    points = chart["option"]["series"][0]["data"]
    assert [point["value"] for point in points] == sorted(map(float, values), reverse=True)
    shown_shares = [share.replace(".", ",") if locale == "it-IT" else share for share in shares]
    assert [point["shareText"] for point in points] == shown_shares
    text = chart_conclusion(chart["question_chart"])
    assert ("100.0%" in text or "100,0%" in text) == ("100.0%" in shares or values == [1, 1, 1])
    assert ("四舍五入" in text or "Rounding" in text or "arrotondamento" in text) == (
        sum(Decimal(share.removesuffix("%")) for share in shares if share) not in (0, 100)
    )
    assert not any("CNY" in p["amountText"] or "元" in p["amountText"] for p in points)


@pytest.mark.parametrize("locale, correct, wrong", [
    ("en-US", "1,234,500 CNY", "12,345,000 CNY"),
    ("it-IT", "1.234.500 CNY", "12.345.000 CNY"),
])
def test_scaled_chart_insight_amount_stays_grounded(locale, correct, wrong):
    ctx = ChartInsightContext("PIE", "product", "revenue", "sum", "factory", "share",
                              "finance_visible", "TEST", [123.45, 76.55], ["Alpha", "Beta"],
                              locale=locale, series_unit="万元")
    finding = "Alpha had sales of " if locale == "en-US" else "Alpha ha registrato ricavi di "
    verified = _validate_claims({"finding": finding + correct}, ctx)
    assert verified and verified["finding"] == finding + correct
    assert _validate_claims({"finding": finding + wrong}, ctx) is None
    assert _validate_claims({"finding": finding + "123 × 10,000 CNY"}, ctx) is None


NONSHARE_ROWS = [{"产品名称": "甲", MEASURE: 123.45}, {"产品名称": "乙", MEASURE: 50}]
NONSHARE_FIELDS = [("产品名称", False, True, False), (MEASURE, True, False, False)]
DETAIL = ["产品名称", MEASURE]
NONSHARE_CASES = [
    # (question, the plan a decision model would emit, values the answer must state, products that must appear in order)
    ("哪个产品销售额最高？", top_row(MEASURE, DETAIL), ["123.45"], ["甲"]),
    ("各产品销售额排名", sum_by("产品名称", MEASURE), ["123.45", "50"], ["甲", "乙"]),
    ("产品销售额对比", sum_by("产品名称", MEASURE), ["123.45", "50"], ["甲", "乙"]),
    ("销售额最低的产品", top_row(MEASURE, DETAIL, descending=False), ["50"], ["乙"]),
    ("列出产品销售记录", {"intent": "compute", "columns": DETAIL}, ["123.45", "50"], ["甲", "乙"]),
    ("按产品展示销售额", sum_by("产品名称", MEASURE), ["123.45", "50"], ["甲", "乙"]),
    ("销售总额是多少？", total_of(MEASURE), ["173.45"], []),
    ("这份表有什么数据？", OVERVIEW, ["173.45", "2"], []),
    ("Which product sold the most?", top_row(MEASURE, DETAIL), ["123.45"], ["甲"]),
    ("Quale prodotto ha venduto di più?", top_row(MEASURE, DETAIL), ["123.45"], ["甲"]),
]


@pytest.mark.parametrize("locale", QUERIES)
@pytest.mark.parametrize("query,plan,values,products", NONSHARE_CASES, ids=[case[0] for case in NONSHARE_CASES])
async def test_nonshare_answer_states_the_recomputed_facts(monkeypatch, locale, query, plan, values, products):
    """Non-share questions get the server-rendered facts, not model prose.

    Truth is recomputed from the rows here; the product output is only compared to it.
    """
    truth = true_sum_by(NONSHARE_ROWS, "产品名称", MEASURE)
    assert truth == {"甲": Decimal("123.45"), "乙": Decimal("50")}
    events, done = await ask_planned(monkeypatch, query, NONSHARE_ROWS, plan, fields=NONSHARE_FIELDS, locale=locale)
    assert done["success"] and not done.get("incompleteReason")
    answer = done["answer"]
    localized = lambda text: text.replace(".", ",") if locale == "it-IT" else text  # noqa: E731
    for value in values:
        assert localized(value) in answer, (value, answer)
    positions = [answer.index(name) for name in products]
    assert positions == sorted(positions)
    if locale == "it-IT":
        assert "123.45" not in answer  # decimal comma, never the point form
    assert "".join(payload for event, payload in events if event == "chunk") == answer
