import pandas as pd
import pytest

from smartbi.services.general_analysis_grounding import reconcile_free_answer
from smartbi.services.row_level_qa import (
    ExecResult, execute_plan, reconcile_answer_with_totals, strip_code_separators, validate_plan,
)


@pytest.mark.parametrize("locale,statement,unit", [
    ("zh-CN", "共有 **5 趟** 未登记。", "趟"),
    ("en-US", "Total: 5 records.", "records"),
    ("it-IT", "In tutto 5 registrazioni.", "registrazioni"),
])
def test_verified_total_is_the_only_version(locale, statement, unit):
    frame = pd.DataFrame({"状态": ["缺失", "缺失", "齐全"]})
    result = ExecResult([unit], [[2]], 3, 2, mode="aggregate",
                        filters_desc=["状态 == 缺失"], metric_functions={unit: "count"})
    answer = "## A\n" + statement + "\n## B\nOK"
    expected = answer.replace("5", "2")
    assert reconcile_free_answer(answer, frame, locale, result=result) == (expected, True)
    assert reconcile_free_answer(expected, frame, locale, result=result) == (expected, False)
    assert reconcile_free_answer(answer, frame, locale) == (answer, False)


def test_verified_group_keeps_chart_warning_without_second_answer():
    frame = pd.DataFrame({"车间": ["甲", "甲", "乙"]})
    answer, changed = reconcile_free_answer(
        "甲车间有5条记录。", frame, "zh-CN", query="各车间有多少条记录？",
        full_source=True, missing_chart=True,
    )
    assert changed
    assert answer == "甲车间有2条记录。\n\n源表缺少可绘制所问指标的数据，本次未出图。"


@pytest.mark.parametrize("locale,unit,statement", [
    ("zh-CN", "趟", "共有 **5 趟**。"),
    ("zh-CN", "趟", "总计：5趟。"),
    ("zh-CN", "趟", "总计: **5 趟**。"),
    ("en-US", "records", "Total: 5 records."),
    ("it-IT", "registrazioni", "In tutto 5 registrazioni."),
])
def test_grouped_total_through_chat_verification(locale, unit, statement):
    frame = pd.DataFrame({"车间": ["甲", "甲", "乙"]})
    plan = validate_plan({"group_by": ["车间"], "metrics": [{"name": unit, "func": "count"}]}, frame)
    result = execute_plan(frame, plan, question="按车间统计，一共多少趟？")
    assert result.asks_total and result.totals == {unit: 3}
    expected = "## A\n" + statement.replace("5", "3") + "\n## B\nOK"
    missing = "## B\nOK"
    for body in ("## A\n" + statement + "\n## B\nOK", expected, missing):
        checked, appended = reconcile_answer_with_totals(body, result, locale=locale)
        assert appended and checked.startswith(body + "\n\n")
        checked, _ = strip_code_separators(checked, result)
        actual = reconcile_free_answer(checked, frame, locale, result=result)
        if body == missing:
            assert actual == (checked, False)
        else:
            assert actual == (expected, True)


@pytest.mark.parametrize("separator", ["；", ";"])
def test_grouped_total_before_semicolon_keeps_following_detail(separator):
    frame = pd.DataFrame({"城市": ["上海", "上海", "北京"]})
    plan = validate_plan({"group_by": ["城市"], "metrics": [{"name": "趟", "func": "count"}]}, frame)
    result = execute_plan(frame, plan, question="按城市统计，一共多少趟？")
    checked, appended = reconcile_answer_with_totals(f"共有5趟{separator}其中上海2趟。", result)
    assert appended and "全表 趟 = 3。" in checked
    checked, _ = strip_code_separators(checked, result)
    assert reconcile_free_answer(checked, frame, "zh-CN", result=result) == (
        f"共有3趟{separator}其中上海2趟。", True,
    )


@pytest.mark.parametrize("separator", ["，", ","])
@pytest.mark.parametrize("detail", ["其中上海2趟", "上海2趟、北京6趟", "北京6趟，上海2趟"])
def test_grouped_total_before_comma_keeps_breakdown(separator, detail):
    frame = pd.DataFrame({"城市": ["上海"] * 2 + ["北京"] * 6})
    plan = validate_plan({"group_by": ["城市"], "metrics": [{"name": "趟", "func": "count"}]}, frame)
    result = execute_plan(frame, plan, question="按城市统计，一共多少趟？")
    checked, appended = reconcile_answer_with_totals(f"共有5趟{separator}{detail}。", result)
    assert appended and "全表 趟 = 8。" in checked
    checked, _ = strip_code_separators(checked, result)
    assert reconcile_free_answer(checked, frame, "zh-CN", result=result) == (
        f"共有8趟{separator}{detail}。", True,
    )


@pytest.mark.parametrize("body", [
    "共有2趟，未登记2趟。",
    "共有2趟，未登记1趟、已登记2趟。",
    "共有2趟，未登记2趟、未登记2趟。",
    "共有2趟，未登记2趟、已登记1件。",
    "共有2趟，未登记2趟、已登记1趟未审核。",
    "共有2趟未登记，其中上海1趟。",
    "共有未登记的2趟,其中上海1趟。",
    "共有2趟未登记；其余已登记。",
    "共有 2 趟未登记。",
    "共有未登记的 **2 趟**。",
    "总计：未登记的2趟。",
    "总计: 2趟未登记。",
    "共有 3 趟未登记。",
])
def test_subset_count_cannot_replace_grouped_source_total(body):
    frame = pd.DataFrame({"状态": ["未登记", "未登记", "已登记"]})
    plan = validate_plan({"group_by": ["状态"], "metrics": [{"name": "趟", "func": "count"}]}, frame)
    result = execute_plan(frame, plan, question="按状态统计，一共多少趟？")
    checked, appended = reconcile_answer_with_totals(body, result)
    assert appended and checked.startswith(body) and "全表 趟 = 3。" in checked
    checked, _ = strip_code_separators(checked, result)
    assert reconcile_free_answer(checked, frame, "zh-CN", result=result) == (checked, False)


def test_grouped_count_keeps_other_requested_total_and_chart_note():
    frame = pd.DataFrame({"车间": ["甲", "甲", "乙"], "重量": [1, 2, 3]})
    plan = validate_plan({"group_by": ["车间"], "metrics": [
        {"name": "趟", "func": "count"}, {"name": "重量", "func": "sum", "col": "重量"},
    ]}, frame)
    result = execute_plan(frame, plan, question="各车间一共多少趟，重量合计多少？")
    checked, appended = reconcile_answer_with_totals("共有5趟。", result)
    assert appended and "全表 趟 = 3。" in checked and "全表 重量 = 6。" in checked
    assert reconcile_free_answer(checked, frame, "zh-CN", result=result, missing_chart=True) == (
        "共有3趟。\n\n**更正（程序核对）**\n全表 重量 = 6。\n\n源表缺少可绘制所问指标的数据，本次未出图。", True,
    )
