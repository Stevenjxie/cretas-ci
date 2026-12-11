"""Independent checks for the chart facts used by JSON and SSE responses."""
from decimal import Decimal, ROUND_HALF_UP
from dataclasses import replace

import pytest

from smartbi.services.insights.chart_facts import build_facts, render_fact, render_selection, select_facts
from smartbi.services.insights.chart_insight_service import (
    CHART_PROMPT_VERSION, ChartInsightContext, _build_insight_prompt, _corpus_input_text,
)


def context(values, dimension="category", aggregation="sum", unit="kg", locale="zh-CN"):
    return ChartInsightContext(
        "BAR", dimension, "quantity", aggregation, "factory", "", "finance_visible", "F006",
        values, [f"2026-01-{i+1:02}" if dimension == "time" else f"样本{i}" for i in range(len(values))],
        locale=locale, series_unit=unit,
    )


# Values and selected independent expectations transcribed from the synthetic DIAG Flash chart inputs.
DIAG = [
    ([71, 29, 63, 37], "category", "sum", "zh-CN", {"is_multiple": "2.4", "more_multiple": "1.4", "share": "35.5"}),
    ([104, 17, 89, 11], "category", "sum", "en-US", {"is_multiple": "9.5", "share": "47.1"}),
    ([37, 6, 33, 4], "category", "sum", "it-IT", {"is_multiple": "9.3", "share": "46.3"}),
    ([7, 11, 19], "category", "sum", "zh-CN", {"is_multiple": "2.7", "more_multiple": "1.7", "share": "51.4"}),
    ([61, 21, 18], "category", "sum", "it-IT", {"is_multiple": "3.4", "share": "61.0"}),
    ([82, 36, 12], "category", "sum", "en-US", {"is_multiple": "6.8", "share": "63.1"}),
    ([22.1, 19.8, 31.2, 20.4], "time", "avg", "zh-CN", {"first_last_percent": "-7.7", "adjacent_percent": "-34.6", "average_point_share": "33.4"}),
    ([6, 8.5, 12.5, 15], "time", "avg", "en-US", {"first_last_percent": "150.0", "average_point_share": "35.7"}),
    ([15.1, 12.2, 14.8, 9.7], "time", "avg", "it-IT", {"first_last_percent": "-35.8", "first_last_difference": "-5.40"}),
    ([0, 12, 9, 19], "time", "sum", "en-US", {"highest": "19.00", "share": "47.5"}),
    ([118, 105, 122, 91], "time", "sum", "zh-CN", {"adjacent_difference": "-31.00", "adjacent_percent": "-25.4", "first_last_difference": "-27.00", "first_last_percent": "-22.9"}),
    ([23, 23, 23], "product", "sum", "zh-CN", {"tie": "23.00", "share": "33.3"}),
    ([8, 13, 27], "product", "sum", "it-IT", {"is_multiple": "3.4", "share": "56.3"}),
    ([], "category", "sum", "zh-CN", {}),
    ([], "product", "avg", "en-US", {}),
    ([], "time", "avg", "it-IT", {}),
    ([223, 120, 47], "category", "sum", "zh-CN", {"is_multiple": "4.7", "share": "57.2"}),
    ([215, 340, 316, 105], "time", "sum", "en-US", {"first_last_difference": "-110.00", "first_last_percent": "-51.2", "share": "34.8"}),
    ([11.1, 8.8, 7.9, 7.3, 6.6, 5.2, 7.4], "category", "avg", "it-IT", {"average_point_share": "20.4", "is_multiple": "2.1"}),
    ([81, 52, 37, 28, 24, 18, 15, 8], "product", "sum", "zh-CN", {"is_multiple": "10.1", "more_multiple": "9.1", "share": "30.8"}),
]


def verify(facts, expected):
    by_relation = {fact.relation: fact for fact in facts}
    if not expected:
        assert not facts
    for relation, value in expected.items():
        fact = by_relation[relation]
        assert fact.value.quantize(Decimal(value), rounding=ROUND_HALF_UP) == Decimal(value)
    return by_relation


@pytest.mark.parametrize("values,dimension,aggregation,locale,expected", DIAG,
                         ids=[f"FS-{i:02}" for i in range(1, 21)])
def test_diag_flash_charts(values, dimension, aggregation, locale, expected):
    ctx = context(values, dimension, aggregation, locale=locale)
    facts = verify(build_facts(ctx), expected)
    for relation, fact in facts.items():
        if relation.endswith("_difference"):
            assert fact.unit == "kg" and " kg" in render_fact(fact, locale)
    if aggregation == "avg":
        assert "share" not in facts
    if values and values[0] == 0:
        assert "first_last_percent" not in facts


SYNTHETIC = [
    ([75, 25], "category", "sum", "箱", {"is_multiple": "3.0", "more_multiple": "2.0", "share": "75.0"}),
    ([1, 11], "category", "sum", "件", {"is_multiple": "11.0", "more_multiple": "10.0", "share": "91.7"}),
    ([12, 8, 4], "category", "avg", "kg", {"average_point_share": "50.0", "more_multiple": "2.0"}),
    ([24, 16], "category", "max", "kg", {"highest": "24.00", "is_multiple": "1.5"}),
    ([85, 79, 83], "time", "avg", "%", {"first_last_difference": "-2.00", "adjacent_difference": "4.00"}),
    ([12, 98], "category", "avg", "%", {"percentage_points": "86.00"}),
    ([2, 8, 16], "time", "sum", "件", {"first_last_percent": "700.0", "adjacent_percent": "100.0"}),
    ([0, 2, 5], "time", "sum", "件", {"first_last_difference": "5.00", "adjacent_percent": "150.0"}),
    ([6, None, 3], "time", "sum", "kg", {"point": "6.00", "first_last_percent": "-50.0"}),
    ([10, 10, 3], "category", "sum", "件", {"tie": "10.00", "share": "43.5"}),
    ([-1, 12], "category", "sum", "kg", {"highest": "12.00"}),
    ([0, 0], "category", "sum", "kg", {"tie": "0.00"}),
    ([42], "category", "sum", "个", {"point": "42.00"}),
    ([1, 2, 1], "time", "sum", "袋", {"first_last_difference": "0.00", "adjacent_percent": "-50.0"}),
    ([800, 50, 150], "category", "sum", "g", {"more_multiple": "15.0", "share": "80.0"}),
    ([0.0125, 0.02], "category", "sum", "kg", {"is_multiple": "1.6", "share": "61.5"}),
    ([18, 0, 9], "category", "sum", "件", {"share": "66.7", "highest": "18.00"}),
    ([106, 109, 100], "time", "daily_avg", "kg", {"adjacent_difference": "-9.00", "first_last_difference": "-6.00"}),
    ([6, 12, 18], "category", "count", "次", {"share": "50.0", "more_multiple": "2.0"}),
    ([66, 49, 55], "time", "sum", "箱", {"first_last_difference": "-11.00", "adjacent_difference": "6.00"}),
]


@pytest.mark.parametrize("values,dimension,aggregation,unit,expected", SYNTHETIC,
                         ids=[f"ZH-{i:02}" for i in range(1, 21)])
def test_new_synthetic_chart_truth(values, dimension, aggregation, unit, expected):
    facts = verify(build_facts(context(values, dimension, aggregation, unit)), expected)
    for fact in facts.values():
        if fact.relation in {"point", "highest", "tie"}:
            assert fact.unit == unit and unit in render_fact(fact, "zh-CN")
    if None in values:
        assert "share" not in facts and "adjacent_difference" not in facts
    if unit == "%":
        assert all(fact.unit == "pp" for name, fact in facts.items() if "difference" in name or name == "percentage_points")


def test_direction_and_numeric_text_are_dropped_per_sentence():
    facts = build_facts(context([71, 29, 63, 37]))
    selected = select_facts(facts, {"selections": [
        {"id": "F2", "direction": "down"}, {"id": "F999"},
        {"id": "F2", "connector": "下降"}, {"id": "F2", "connector": "九成"},
        {"id": "F2", "connector": "314 倍"}, {"id": "F3", "finding": "两倍"},
        {"id": "F3", "direction": "up"}, {"id": "F4", "connector": "also"},
    ]})
    assert [fact.id for fact, _ in selected] == ["F3", "F4"]
    result = render_selection(selected, "zh-CN")
    assert "多 1.4 倍" in result and "35.5%" in result and "另外" in result and "314" not in result


def test_finance_permission_projection_and_versioned_minimal_capture():
    cost = replace(context([78123, 10000]), y_metric="cost", series_unit="元")
    hidden = replace(cost, permission_tier="finance_hidden")
    assert "78123" in _build_insight_prompt(cost, cost.permission_tier)
    assert not build_facts(hidden)
    assert _build_insight_prompt(hidden, hidden.permission_tier) == '{"facts":[]}'
    assert "78123" not in _corpus_input_text(hidden)
    assert "78123" not in _build_insight_prompt(replace(hidden, y_metric="quantity"), hidden.permission_tier)
    assert "78123" not in _build_insight_prompt(replace(hidden, y_metric="quantity", series_unit="kg", series_metric="生产成本"), hidden.permission_tier)
    operating = replace(context([72, 12]), permission_tier="finance_hidden", source_class="operating")
    assert "72" in _build_insight_prompt(operating, operating.permission_tier)
    assert CHART_PROMPT_VERSION == "chart-insight-v7-dimension"
    assert _corpus_input_text(operating).startswith(f"chart_insight:{CHART_PROMPT_VERSION}:")


def test_duplicate_labels_have_no_unverified_aggregation():
    ctx = replace(context([72, 12]), series_labels=["C01", " C01 "])
    assert not build_facts(ctx)


def test_negative_point_keeps_its_sign():
    fact = build_facts(context([-200, -100]))[0]
    assert "-100.00 kg" in render_fact(fact, "zh-CN")


def _tie_fact(count, dimension="time", locale="zh-CN"):
    ctx = replace(context([1702.6] * count + [1422.46], dimension=dimension, aggregation="sum", unit="元", locale=locale),
                  source_class="unknown", series_unit="", series_metric="销售额（元）")
    return next(f for f in build_facts(ctx) if f.relation == "tie")


def test_b289_many_ties_list_first_three_and_total():
    """B289: 并列最高 18 天原来整串列出; 只点前 3 个, 其余给总数。"""
    fact = _tie_fact(18)
    assert len(fact.entities or fact.periods) == 18
    line = render_fact(fact, "zh-CN")
    assert line.startswith("销售额（元） · 2026-01-01、2026-01-02、2026-01-03等 18 天并列最高，均为 1,702.60"), line
    assert "2026-01-04" not in line and "指标" not in line
    assert "and others (18 days in total)" in render_fact(fact, "en-US")
    assert "e altri (18 giorni in totale)" in render_fact(fact, "it-IT")


def test_b289_three_or_fewer_ties_are_still_listed_in_full():
    line = render_fact(_tie_fact(3), "zh-CN")
    assert "2026-01-01、2026-01-02、2026-01-03并列最高" in line and "等" not in line


def test_b289_non_date_ties_say_items_not_days():
    assert "等 5 个并列最高" in render_fact(_tie_fact(5, dimension="category"), "zh-CN")


def test_b484_unverified_chart_names_the_metric_and_unit_not_generic_placeholder():
    """B484: 来源未核实的图 (趋势页) 原来写「指标 · 2026-10-28最高，为 13,906.24」, 占位词「指标」且无单位。"""
    base = replace(context([100, 13906.24, 90], dimension="time", aggregation="sum"), source_class="unknown",
                   series_unit="", series_metric="")
    plain = [render_fact(f, "zh-CN") for f in build_facts(base)]
    assert plain and all(line.startswith("指标") for line in plain)

    named = replace(base, series_metric="日产量（kg）")
    lines = [render_fact(f, "zh-CN") for f in build_facts(named)]
    assert lines and all(line.startswith("日产量（kg）") for line in lines), lines
    assert not any(line.startswith("指标") for line in lines)


def _yield_chart(**options):
    """良品率日度曲线: 中间有「当天无报工」的空点, 10-07 约 86%、10-30 约 90% 明显偏低。"""
    labels = ["10-01", "10-02", "10-03", "10-07", "10-08", "10-09", "10-30", "10-31"]
    values = [99.0, 99.5, None, 86.0, 99.2, 99.4, 90.0, 99.5]
    return replace(
        ChartInsightContext("LINE", "time", "pct", "avg", "factory", "", "finance_visible", "F006",
                            values, labels, series_unit="", series_metric="良品率（%）", source_class="unknown"),
        **options,
    )


def test_b484_unverified_gappy_series_names_lowest_day_and_below_average_days():
    """B484 回归: 有空点时原来只剩「10-31为 99.50」, 低点 10-07/10-30 一个都没点出。"""
    facts = {fact.relation: fact for fact in build_facts(_yield_chart())}
    assert facts["lowest"].entities == ("10-07",) and facts["lowest"].value == Decimal("86.0")
    assert facts["below_average"].entities == ("10-30",)
    assert "point" not in facts
    lines = [render_fact(f, "zh-CN") for f in (facts["lowest"], facts["below_average"])]
    assert lines[0].startswith("良品率（%） · 10-07最低") and "10-30明显低于平均值" in lines[1]


def test_b484_flat_gappy_series_has_no_false_below_average_alarm():
    flat = _yield_chart(series_values=[99.0, 99.5, None, 99.2, 99.3, 99.4, 99.1, 99.5])
    relations = {fact.relation for fact in build_facts(flat)}
    assert "lowest" in relations and "below_average" not in relations


def test_b484_below_average_renders_in_all_locales():
    fact = next(f for f in build_facts(_yield_chart()) if f.relation == "below_average")
    assert "clearly below" in render_fact(fact, "en-US") and "sotto la media" in render_fact(fact, "it-IT")
