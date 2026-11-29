"""Ask chart regressions using the F006 source shape and recorded margins."""

from decimal import Decimal

import pandas as pd
import pytest

from smartbi.api.chat import _build_charts_for_query
from smartbi.services.question_chart import normalize_grouped_total_question
from tests.test_upload_daily_ask import assert_complete, post, source_rows  # noqa: F401


QUESTION = "按产品ID分组，各产品产量合计是多少？"


@pytest.mark.parametrize(("question", "kind", "expected"), [
    ("按月展示产量的时间序列折线图。", "line",
     {"2026-08": 9474.48, "2026-09": 11909.52, "2026-10": 12251.28, "2026-11": 2004.72}),
    ("用饼图显示各产品产量占比。", "pie", {"A01": 11880, "B01": 10216.8, "C01": 13543.2}),
])
async def test_exact_f006_chart_questions_use_grouped_full_source(monkeypatch, source_rows, question, kind, expected):
    events, done, prompts, planner = await post(monkeypatch, question, source_rows)
    assert_complete(events, done)
    assert not prompts and not planner
    [chart] = done["charts"]
    assert chart["type"] == kind
    option = chart["option"]
    [series] = option["series"]
    if kind == "line":
        assert len(option["xAxis"]["data"]) == len(expected)
        actual = dict(zip(option["xAxis"]["data"], series["data"]))
    else:
        assert len(series["data"]) == len(expected)
        actual = {point["name"]: point["value"] for point in series["data"]}
    assert actual == pytest.approx(expected)


@pytest.mark.parametrize("query,group,metric", [
    (QUESTION, "产品ID", "产量"),
    ("按班组分组，各班组的产量总计分别是多少？", "班组", "产量"),
    ("按「产线2」分组，各组的「产量」总和是多少？", "产线2", "产量"),
    ("按区域统计销售额合计", "区域", "销售额"),
    ("按「客户名称」统计「销售额」总计是多少？", "客户名称", "销售额"),
    ("按客户名称分组，各「客户」的销售额合计是多少？", "客户名称", "销售额"),
])
def test_grouped_total_paraphrases_follow_the_source_columns(query, group, metric):
    columns = ["产品ID", "产量", "班组", "产线2", "区域", "销售额", "客户名称"]
    assert normalize_grouped_total_question(query, columns) == f"按「{group}」汇总「{metric}」"


@pytest.mark.parametrize("query", [
    "按门店分组，各门店的产量合计是多少？",
    "按班组分组，各客户的产量总计是多少？",
    "按班组统计去年产量合计",
    "按班组统计产量和良品数合计",
    "按班组逐行查看产量明细",
    "按产量统计良品数合计",
])
def test_unrecognized_or_noncategory_grouping_keeps_the_original_question(query):
    assert normalize_grouped_total_question(query, ["班组", "产量", "良品数"],
                                            [{"original_name": "产量", "is_measure": True}]) == query


async def test_nonproduct_grouped_total_uses_the_full_source(monkeypatch, source_rows):
    for row in source_rows:
        row["班组"] = "夜班" if row["产品ID"] == "C01" else "日班"
    events, done, prompts, planner = await post(monkeypatch, "按班组统计产量合计", source_rows)
    assert_complete(events, done)
    assert not prompts and not planner
    [chart] = done["charts"]
    option = chart["option"]
    assert dict(zip(option["xAxis"]["data"], option["series"][0]["data"])) == {
        "夜班": 13543.2, "日班": 22096.8,
    }


async def test_grouped_total_uses_full_upload_in_the_post_sse_chart(monkeypatch, source_rows):
    events, done, prompts, planner = await post(monkeypatch, QUESTION, source_rows)
    assert_complete(events, done)
    assert not prompts and not planner
    assert done["source"] == "upload_daily_rollup"

    expected = {}
    for row in source_rows:
        code = row["产品ID"]
        expected[code] = expected.get(code, Decimal(0)) + Decimal(str(row["产量"]))
    assert expected == {"A01": Decimal("11880"), "B01": Decimal("10216.8"), "C01": Decimal("13543.2")}
    [chart] = done["charts"]
    assert chart["type"] == "bar"
    option = chart["option"]
    [production] = option["series"]
    assert production["name"] == "产量"
    assert option["yAxis"]["name"] == "kg"
    assert option["xAxis"]["data"] == list(expected)
    assert production["data"] == [float(value) for value in expected.values()]
    for code, value in expected.items():
        assert f"{code}: {value:,.2f} kg" in done["answer"]


@pytest.mark.parametrize("locale,question,label", [
    ("zh-CN", "把相同产品的产量加到一起，画出结果。", "合计"),
    ("en-US", "Combine quantities for matching products and plot the totals.", "Total"),
    ("it-IT", "Somma le quantità dello stesso prodotto e mostra i totali in un grafico.", "Totale"),
])
async def test_bound_group_chart_keeps_one_production_series(monkeypatch, source_rows, locale, question, label):
    rows = [{"Product": row["产品ID"], "Production (kg)": row["产量"], "Good units": 1} for row in source_rows]
    plan = {"intent": "compute", "publish": "exact", "group_by": ["Product"],
            "metrics": [{"name": "quantity", "func": "sum", "col": "Production (kg)"}]}
    events, done, narrative, planner = await post(monkeypatch, question, rows, locale=locale, plans=[plan])
    assert_complete(events, done)
    assert not narrative and planner and label in done["answer"]
    [chart] = done["charts"]
    [production] = chart["option"]["series"]
    assert dict(zip(chart["option"]["xAxis"]["data"], production["data"])) == pytest.approx({
        "A01": 11880, "B01": 10216.8, "C01": 13543.2,
    })
    if locale != "zh-CN":
        assert not any("\u4e00" <= char <= "\u9fff" for char in done["answer"])


@pytest.mark.parametrize("metric", ["良品率", "平均单价"])
async def test_grouped_total_for_a_nonadditive_metric_has_no_sample_chart(monkeypatch, source_rows, metric):
    for index, row in enumerate(source_rows):
        row[metric] = 50 + (index * 7) % 37
    query = f"按产品ID分组，各产品{metric}合计是多少？"
    events, done, _, _ = await post(monkeypatch, query, source_rows, answer="这一指标不能直接合计。")
    assert_complete(events, done)
    assert done["charts"] == []


@pytest.mark.parametrize("locale,caption", [("zh-CN", "均值"), ("en-US", "Average"), ("it-IT", "Media")])
def test_detail_chart_retains_row_values_and_only_primary_average(source_rows, locale, caption):
    rows = [{"产品ID": row["产品ID"], "产量(kg)": row["产量"], "良品数": 60 + (i * 7) % 37}
            for i, row in enumerate(source_rows)]
    [chart] = _build_charts_for_query("逐行查看明细", pd.DataFrame(rows), rows, locale=locale)
    option = chart["option"]
    [primary, secondary] = option["series"]
    assert option["xAxis"]["data"] == [row["产品ID"] for row in rows[:50]]
    assert primary["data"] == [row["产量(kg)"] for row in rows[:50]]
    assert secondary["data"] == [row["良品数"] for row in rows[:50]]
    [mean] = primary["markLine"]["data"]
    assert mean == {"yAxis": pytest.approx(sum(primary["data"]) / len(primary["data"])),
                    "name": caption, "label": {"show": False}}
    assert "markLine" not in secondary
    average = f"{sum(primary['data']) / len(primary['data']):.2f}".rstrip("0").rstrip(".")
    assert option["title"]["subtext"] == f"产量(kg) · {caption} {average.replace('.', ',') if locale == 'it-IT' else average}"
    assert all("markPoint" not in item for item in option["series"])
    assert not any(item["label"]["show"] for item in option["series"])
