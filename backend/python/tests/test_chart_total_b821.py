from pathlib import Path

import pytest

from smartbi.api.insight import compute_quick_summary
from smartbi.services.charts.base import ChartBuilder
from smartbi.services.excel.parser import ExcelParser


@pytest.mark.parametrize("case", ["CONFLICT", "EQUAL"])
@pytest.mark.parametrize("locale,note", [
    ("zh-CN", "表里可能有合计行，未剔除，合计数可能偏大。"),
    ("en-US", "A possible total row was kept. Totals may be overstated."),
    ("it-IT", "Una possibile riga di totale è stata mantenuta. I totali potrebbero essere sovrastimati."),
])
async def test_insight_keeps_model_and_excludes_total(monkeypatch, case, locale, note):
    from dataclasses import replace
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from smartbi.services.insights.chart_insight_service import (
        ChartInsightContext, ChartInsightService, build_rule_preview, _corpus_input_text, _chart_data,
    )

    monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)
    rows = upload(case)
    config = ChartBuilder().build("bar", rows, "项目", ["量"])["config"]
    ctx = ChartInsightContext("BAR", "category", "quantity", "sum", "factory", "source-verified",
                              "finance_visible", "TEST", config["series"][0]["data"], config["xAxis"]["data"],
                              possible_total_row=config.get("possibleTotalRow", False), locale=locale)
    budget = SimpleNamespace(check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)), consume=AsyncMock())
    service = ChartInsightService(None, budget)
    model = AsyncMock(return_value={"selections": [{"id": "F1"}]})
    monkeypatch.setattr(service, "_call_llm", model)
    result = await service.get_insight(ctx, jwt_factory_id="TEST")
    model.assert_awaited_once()
    assert result.source == "llm"
    assert "总计" not in model.await_args.args[0].series_labels
    for finding in (result.finding, build_rule_preview(ctx).finding):
        assert finding.startswith(note) is (case == "CONFLICT")
        assert "乙" in finding and "14" in finding and "31" not in finding
    if case == "EQUAL":
        assert result.finding == build_rule_preview(ctx).finding
    other = replace(ctx, possible_total_row=not ctx.possible_total_row)
    assert _chart_data(ctx) != _chart_data(other)
    assert _corpus_input_text(ctx) != _corpus_input_text(other)


def upload(case):
    path = Path(__file__).parent / "fixtures" / f"QA-ACC-C1211-B474-{case}.csv"
    parsed = ExcelParser().parse_csv(path.read_bytes())
    return [dict(zip(["日期", "项目", "量"], row)) for row in parsed["rows"]]


@pytest.mark.parametrize("case,total,flag", [("CONFLICT", 61, True), ("EQUAL", 24, False)])
def test_chart(case, total, flag):
    chart = ChartBuilder().build("bar", upload(case), "项目", ["量"])
    assert chart["success"], chart
    config = chart["config"]
    assert sum(config["series"][0]["data"]) == total
    assert config.get("possibleTotalRow", False) is flag


@pytest.mark.parametrize("case,total,flag", [("CONFLICT", 61, True), ("EQUAL", 24, False)])
def test_kpi(case, total, flag):
    col = compute_quick_summary(upload(case))["columns"][-1]
    assert col["sum"] == total
    assert col.get("possibleTotalRow", False) is flag


@pytest.mark.parametrize("filtered", [True, False])
async def test_grouped_chart_after_projection(monkeypatch, filtered):
    import json
    from tests.test_upload_r9_overview_permission import _route

    rows = [{"产品": "A", "车间": "东", "重量": 10}, {"产品": "B", "车间": "西", "重量": 14},
            {"产品": "总计", "车间": "东", "重量": 31}]
    plan = {"intent": "compute", "metrics": [{"func": "sum", "col": "重量"}],
            "group_by": ["车间"], "publish": "exact"}
    if filtered:
        plan["filters"] = [{"col": "产品", "op": "==", "value": "A"}]
    _, _, raw = await _route(monkeypatch, "重量按车间列出", rows, plan, granted=True, stream=False)
    chart, = json.loads(raw)["charts"]
    assert sum(chart["option"]["series"][0]["data"]) == (10 if filtered else 55)
    assert chart["option"].get("possibleTotalRow", False) is not filtered
    if not filtered:
        assert chart["option"]["possibleTotalLabels"] == ["东"]


@pytest.mark.parametrize("day", ["2026-11-03", "2026-12-01"])
async def test_daily_chart_uses_only_included_footer(monkeypatch, day):
    from tests.test_upload_daily_ask import post

    rows = [{"日期": date, "箱号": code, "出货数量": amount} for date, code, amount in [
        ("2026-11-03", "A", 7), ("2026-11-03", "B", 3), ("2026-11-09", "B", 5), (day, "小计", 31),
    ]]
    _, done, _, _ = await post(monkeypatch, "2026年11月的「出货数量」日均和日最高是多少？", rows, locale="zh-CN")
    chart, = done["charts"]
    included = day == "2026-11-03"
    assert chart["option"]["series"][0]["data"] == ([41, 5] if included else [10, 5])
    assert chart["option"].get("possibleTotalRow", False) is included
    if included:
        assert chart["option"]["possibleTotalLabels"] == [day]


async def _sql_chart(rows, reads):
    from unittest.mock import patch

    import pandas as pd
    from smartbi.services import row_level_qa
    from smartbi.services.question_chart import build_question_chart_for_upload

    events = []

    class Connection:
        async def fetchval(self, sql, *params):
            assert params == (42, "TEST")
            events.append("count")
            return len(rows)

        async def fetch(self, sql, *params):
            assert params[:2] == (42, "TEST")
            if "GROUP BY" in sql:
                events.append("groups")
                grouped = pd.DataFrame(rows).groupby("客户名称")["销售金额"]
                return [{"label": k, "total": v.sum(), "n": len(v)} for k, v in grouped]
            events.append("source")
            return [{"row_data": r} for r in rows]

    with patch.object(row_level_qa, "load_upload_frame", wraps=row_level_qa.load_upload_frame) as load:
        chart = await build_question_chart_for_upload(
            Connection(), 42, "TEST", "哪个客户销售额最高", pd.DataFrame(rows[:1]))
    assert load.await_count == reads
    assert events == ["groups"] + ["count", "source"] * reads
    assert chart["question_chart"]["total"] == sum(row["销售金额"] for row in rows)
    return chart["option"]


@pytest.mark.parametrize("label,value,reads,flag", [
    ("王五", 24, 0, False),
    ("合计", 31, 1, True),
    ("总计", 31, 1, True),
    ("", 24, 1, True),
    ("总装车间", 24, 0, False),
    ("", 31, 0, False),
    ("合计", 24, 1, False),  # source verification still applies
])
async def test_sql_chart_checks_beyond_sample(label, value, reads, flag):
    rows = [{"客户名称": "张三", "销售金额": 10}, {"客户名称": "李四", "销售金额": 14},
            {"客户名称": label, "销售金额": value}]
    option = await _sql_chart(rows, reads)
    assert option.get("possibleTotalRow", False) is flag


async def test_sql_chart_rechecks_blank_group_against_individual_source_rows():
    rows = [{"客户名称": "张三", "销售金额": 10}, {"客户名称": "李四", "销售金额": 14},
            {"客户名称": "", "销售金额": 11}, {"客户名称": "", "销售金额": 13}]
    option = await _sql_chart(rows, 1)
    assert "possibleTotalRow" not in option


async def test_sql_chart_known_limitation_total_outside_group_dimension_keeps_values_without_note():
    rows = [{"客户名称": "张三", "销售金额": 10}, {"客户名称": "李四", "销售金额": 14},
            {"客户名称": "王五", "销售金额": 31, "部门": "总计"}]
    option = await _sql_chart(rows, 0)
    assert "possibleTotalRow" not in option
    assert option["series"][0]["data"] == [31, 14, 10]


def test_ambiguous():
    from smartbi.services.insights.chart_insight_service import ChartInsightContext, build_rule_preview

    ctx = ChartInsightContext("BAR", "category", "quantity", "sum", "factory", "source-verified",
                              "finance_visible", "TEST", [5, 9, 10, 24], ["A", "B", "C", "全部"],
                              possible_total_row=True)
    assert "C" in build_rule_preview(ctx).finding
    rows = [{"项目": key, "量": n} for key, n in zip("ABC", (5, 9, 10))]
    rows.append({"项目": "全部", "量": 24})
    assert compute_quick_summary(rows)["columns"][1]["possibleTotalRow"]
    assert ChartBuilder().build("bar", rows, "项目", ["量"])["config"]["possibleTotalRow"]


def test_rate_warns_only_for_rows_contributing_to_the_ratio():
    rows = [{"项目": "A", "完成": 3, "计划": 4, "完成率(完成/计划)": 0.75},
            {"项目": "B", "完成": 5, "计划": 6, "完成率(完成/计划)": 0.83},
            {"项目": "合计", "完成": 9, "计划": 10, "完成率(完成/计划)": None}]
    rate = compute_quick_summary(rows)["columns"][-1]
    assert rate["ratio"] == 17 / 20
    assert rate["possibleTotalRow"]
    rows[-1]["计划"] = 0
    assert "possibleTotalRow" not in compute_quick_summary(rows)["columns"][-1]


def test_only_affected_column():
    rows = [{"项目": "A", "量": 10, "重量": 1}, {"项目": "B", "量": 14, "重量": 2},
            {"项目": "合计", "量": 31, "重量": None}]
    columns = compute_quick_summary(rows)["columns"]
    assert columns[1]["possibleTotalRow"]
    assert "possibleTotalRow" not in columns[2]
    assert "possibleTotalRow" not in ChartBuilder().build("bar", rows, "项目", ["重量"])["config"]
