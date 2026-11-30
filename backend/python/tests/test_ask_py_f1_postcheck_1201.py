"""ASK-PY-F1-POSTCHECK-1201: a value the question names but the plan dropped must be refused, not computed.

Review F1 (ASK-PY2, 11-30): a planner that silently drops 「夜班」 without marking it made the server
compute over every row. The post-check runs only after the planner answered, compares the plan with values
that exist in the uploaded table, and never reads the sentence for intent.
"""
import json

import pandas as pd
import pytest

from smartbi.services.row_level_qa import (
    _named_categorical_values, answer_row_level, dropped_named_value,
)

FRAME = pd.DataFrame([
    {"日期": "2026-10-01", "班次": "白班", "产品": "A产品", "订单号": "O1", "产量": 10.0, "夜班产量": 1.0},
    {"日期": "2026-10-01", "班次": "夜班", "产品": "A产品", "订单号": "O2", "产量": 20.0, "夜班产量": 2.0},
    {"日期": "2026-10-02", "班次": "夜班", "产品": "B产品", "订单号": "O3", "产量": 30.0, "夜班产量": 3.0},
    {"日期": "2026-10-02", "班次": "白班", "产品": "B产品", "订单号": "O4", "产量": 40.0, "夜班产量": 4.0},
])
META = [
    {"original_name": "日期", "is_time": True},
    {"original_name": "班次", "is_dimension": True},
    {"original_name": "产品", "is_dimension": True},
    {"original_name": "订单号", "is_dimension": True},
    {"original_name": "产量", "is_measure": True},
    {"original_name": "夜班产量", "is_measure": True},
]
SHARE = {
    "kind": "share",
    "numerator": {"col": "产量", "filters": [{"col": "产品", "op": "==", "value": "A产品"}]},
    "denominator": {"col": "产量"},
}
NIGHT_SHARE = {
    "kind": "share",
    "numerator": {"col": "产量", "filters": [{"col": "产品", "op": "==", "value": "A产品"},
                                             {"col": "班次", "op": "==", "value": "夜班"}]},
    "denominator": {"col": "产量", "filters": [{"col": "班次", "op": "==", "value": "夜班"}]},
}
QUESTION = "各产品订单条数占产量的占比，只统计夜班。"


async def _ask(question, plan, frame=FRAME, meta=META):
    calls = []

    async def planner(prompt, system):
        calls.append(prompt)
        return json.dumps(plan, ensure_ascii=False)

    outcome = await answer_row_level(question, frame, list(frame.columns), planner, meta, bind_answer=True)
    return outcome, calls


async def test_plan_that_drops_the_named_shift_is_refused_by_name():
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE}
    outcome, calls = await _ask(QUESTION, plan)
    assert len(calls) == 1, "no second planner call"
    assert outcome.kind == "refuse" and "夜班" in outcome.text
    assert outcome.result is None and not outcome.facts and not outcome.answer
    assert outcome.native_refusal, "grounding must not rewrite this into 'the table has no field'"


async def test_ordinary_group_plan_that_drops_the_shift_is_refused():
    plan = {"intent": "compute", "group_by": ["产品"], "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
    outcome, _ = await _ask("各产品的产量合计，只看夜班", plan)
    assert outcome.kind == "refuse" and "夜班" in outcome.text and outcome.result is None


async def test_daily_path_never_computes_when_the_plan_drops_the_shift():
    # The daily validator already leaves this question uncomputed on its own; the post-check must not loosen that.
    calls = []

    async def planner(prompt, system):
        calls.append(prompt)
        return json.dumps({"intent": "compute", "daily": {"metric": "产量", "stat": ["mean"], "bucket": "none",
                                                           "filters": []}}, ensure_ascii=False)

    outcome = await answer_row_level("夜班的日均产量", FRAME, list(FRAME.columns), planner, META,
                                     daily_locale="zh-CN")
    assert outcome.kind in ("refuse", "uncomputed") and not outcome.answer and outcome.result is None


async def test_daily_path_post_check_refuses_a_plan_the_daily_calculator_would_answer(monkeypatch):
    from smartbi.services import upload_daily_ask
    from smartbi.services.row_level_qa import RowLevelOutcome

    monkeypatch.setattr(upload_daily_ask, "answer_daily_plan",
                        lambda *a, **k: RowLevelOutcome("computed", answer="日均 50.00", direct_computed=True))

    async def planner(prompt, system):
        return json.dumps({"intent": "compute", "daily": {"metric": "产量", "stat": ["mean"], "bucket": "none",
                                                           "filters": []}}, ensure_ascii=False)

    outcome = await answer_row_level("夜班的日均产量", FRAME, list(FRAME.columns), planner, META,
                                     daily_locale="zh-CN")
    assert outcome.kind == "refuse" and "夜班" in outcome.text and not outcome.answer


# Negative controls: each of these must still compute.

async def test_plan_that_filters_the_shift_still_computes():
    plan = {"intent": "compute", "publish": "exact", "operation": NIGHT_SHARE}
    outcome, _ = await _ask(QUESTION, plan)
    assert outcome.kind == "computed" and outcome.facts


async def test_value_named_and_grouped_by_its_column_still_computes():
    plan = {"intent": "compute", "group_by": ["班次"], "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
    outcome, _ = await _ask("夜班和白班的产量分别是多少", plan)
    assert outcome.kind == "computed" and outcome.result is not None


async def test_question_naming_no_value_still_computes():
    plan = {"intent": "compute", "group_by": ["产品"], "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
    outcome, _ = await _ask("各产品的产量合计", plan)
    assert outcome.kind == "computed"


async def test_value_that_is_part_of_a_column_name_is_not_a_dropped_condition():
    # 夜班 is a value of 班次 AND the stem of the header 夜班产量: the question names the header.
    plan = {"intent": "compute", "group_by": ["产品"], "metrics": [{"name": "夜班产量合计", "func": "sum", "col": "夜班产量"}]}
    outcome, _ = await _ask("各产品的夜班产量合计", plan)
    assert outcome.kind == "computed"


async def test_value_filtered_through_the_filters_list_computes():
    plan = {"intent": "compute", "filters": [{"col": "班次", "op": "==", "value": "夜班"}],
            "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
    outcome, _ = await _ask("夜班的产量合计", plan)
    assert outcome.kind == "computed"


async def test_a_different_value_of_the_same_column_does_not_excuse_the_dropped_one():
    plan = {"intent": "compute", "filters": [{"col": "班次", "op": "==", "value": "白班"}],
            "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
    outcome, _ = await _ask("夜班的产量合计", plan)
    assert outcome.kind == "refuse" and "夜班" in outcome.text


def test_matching_rules_longest_value_numbers_dates_and_short_values():
    frame = pd.DataFrame({
        "班次": ["白班", "白班加班", "夜班", "夜班"],
        "代码": ["12345", "2026-10-01", "7", "8"],
        "线": ["A", "B", "甲", "乙"],
        "量": [1, 2, 3, 4],
    })
    assert set(_named_categorical_values("白班加班的量", frame, None)) == {"白班加班"}  # not also 白班
    assert _named_categorical_values("12345 与 2026-10-01 与 甲", frame, None) == {}
    assert set(_named_categorical_values("白班的量", frame, None)) == {"白班"}


def test_dropped_named_value_ignores_the_free_text_note_of_the_plan():
    plan = {"intent": "compute", "note": "夜班没有筛选", "operation": SHARE}
    assert dropped_named_value(QUESTION, FRAME, META, plan) == "夜班"


@pytest.mark.parametrize("question", ["各产品订单条数占产量的占比", "各产品的产量合计"])
def test_a_question_without_a_table_value_has_nothing_to_check(question):
    assert dropped_named_value(question, FRAME, META, {"intent": "compute"}) is None
