import pandas as pd
import pytest

from smartbi.services.general_analysis_grounding import reconcile_free_answer
from smartbi.services.row_level_qa import ExecResult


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
