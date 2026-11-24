import pandas as pd
import pytest

from smartbi.api.chat import _build_charts_for_query
from smartbi.services.question_chart import build_question_chart, meaningful_chart_category


def test_auto_chart_uses_the_next_meaningful_column_and_preserves_values():
    rows = [
        {"单位": "kg", "地区": "园区", "产品": "A01", "产量": 10},
        {"单位": "g", "地区": "园区", "产品": "B01", "产量": 20},
        {"单位": "t", "地区": "园区", "产品": "C01", "产量": 30},
    ]
    chart = _build_charts_for_query("产量对比", pd.DataFrame(rows), rows)[0]["option"]
    assert chart["xAxis"]["data"] == ["A01", "B01", "C01"]
    assert chart["series"][0]["data"] == [10, 20, 30]


@pytest.mark.parametrize("dimension", [
    "往来单位", "供货单位", "客户单位", "收货单位", "Business Unit", "unità produttiva",
])
def test_auto_chart_keeps_organizational_dimensions(dimension):
    rows = [
        {"计量单位": "kg", dimension: "甲公司", "产量": 10},
        {"计量单位": "g", dimension: "乙公司", "产量": 20},
    ]
    charts = _build_charts_for_query("产量对比", pd.DataFrame(rows), rows)
    assert len(charts) == 1
    option = charts[0]["option"]
    assert option["xAxis"]["data"] == ["甲公司", "乙公司"]
    assert option["series"][0]["data"] == [10, 20]


def test_named_customer_chart_keeps_customer_unit_as_dimension():
    frame = pd.DataFrame({"客户单位": ["甲公司", "乙公司"], "销售金额": [10, 20]})
    chart = build_question_chart("哪个客户销售金额最高", frame)
    assert chart is not None
    assert chart["question_chart"]["dimension"] == "客户单位"
    assert chart["option"]["xAxis"]["data"] == ["乙公司", "甲公司"]
    assert chart["option"]["series"][0]["data"] == [20, 10]


@pytest.mark.parametrize("query", ["产量趋势", "产量对比", "产量占比", "看看产量"])
def test_auto_chart_has_no_dimension_when_columns_are_units_or_constant(query):
    rows = [
        {"计量单位": "kg", "地区": "园区", "产量": 10},
        {"计量单位": "g", "地区": " 园区 ", "产量": 20},
        {"计量单位": "t", "地区": None, "产量": 30},
    ]
    assert _build_charts_for_query(query, pd.DataFrame(rows), rows) == []


def test_eligible_date_is_checked_again_after_daily_override():
    rows = [
        {"产品": "A01", "日期": "2026-10-01", "产量": 10},
        {"产品": "B01", "日期": "2026-10-01", "产量": 20},
    ]
    chart = _build_charts_for_query("每日产量", pd.DataFrame(rows), rows)[0]["option"]
    assert chart["xAxis"]["data"] == ["A01", "B01"]


def test_top_n_picker_rejects_units_despite_distinct_labels():
    assert not meaningful_chart_category("Unit of measure", ["kg", "g", "t"])
    assert not meaningful_chart_category("产品", ["", None, "A01", " A01 ", float("nan")])
    assert meaningful_chart_category("单位名称", ["甲公司", "乙公司"])
    assert meaningful_chart_category("产品", ["A01", "B01"])


@pytest.mark.parametrize(("column", "labels"), [
    ("单位", ("kg", "g")),
    ("数量单位（kg）", ("kg", "g")),
    ("库存单位", ("kg", "g")),
    ("产量单位 (kg)", ("kg", "g")),
    ("UOM", ("kg", "g")),
    ("UDM", ("kg", "g")),
    ("Units", ("kg", "g")),
    ("Unit of measure (metric)", ("kg", "g")),
    ("Unità di misura", ("kg", "g")),
    ("币种", ("CNY", "EUR")),
    ("Currency (ISO)", ("CNY", "EUR")),
    ("Valuta", ("CNY", "EUR")),
])
def test_auto_chart_rejects_exact_unit_and_currency_columns(column, labels):
    rows = [{column: label, "产量": i} for i, label in enumerate(labels, start=10)]
    assert _build_charts_for_query("产量对比", pd.DataFrame(rows), rows) == []


def test_varying_rows_outside_rendered_sample_do_not_make_a_chart_meaningful():
    rows = [{"地区": "园区", "产量": i} for i in range(50)] + [{"地区": "仓库", "产量": 50}]
    assert _build_charts_for_query("产量对比", pd.DataFrame(rows), rows) == []


def test_grouped_chart_does_not_choose_a_product_unit_as_product_dimension():
    frame = pd.DataFrame({"产品单位": ["kg", "g"], "产品": ["A01", "B01"], "销售金额": [10, 20]})
    chart = build_question_chart("哪个产品销售金额最高", frame)
    assert chart["question_chart"]["dimension"] == "产品"
    assert chart["option"]["xAxis"]["data"] == ["B01", "A01"]
