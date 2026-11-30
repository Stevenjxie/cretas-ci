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


# ---- review round 1 (B1, F-a, F-b, F-c) ----

TOTAL_FRAME = pd.concat([FRAME, pd.DataFrame([
    {"日期": "2026-10-02", "班次": "合计", "产品": "合计", "订单号": "", "产量": 100.0, "夜班产量": 10.0},
])], ignore_index=True)
SUM_PRODUCTION = {"intent": "compute", "metrics": [{"name": "总产量", "func": "sum", "col": "产量"}]}


@pytest.mark.parametrize("question", ["10月产量合计是多少", "所有产品的产量合计"])
async def test_total_row_label_is_not_a_named_value_zh(question):
    assert "合计" in set(TOTAL_FRAME["产品"])
    outcome, _ = await _ask(question, SUM_PRODUCTION, TOTAL_FRAME, META)
    assert outcome.kind == "computed" and outcome.result is not None


async def test_total_row_label_is_not_a_named_value_en():
    frame = pd.DataFrame([
        {"Date": "2026-10-01", "Product": "Pasta", "Production": 10.0},
        {"Date": "2026-10-02", "Product": "Pizza", "Production": 20.0},
        {"Date": "2026-10-02", "Product": "Total", "Production": 30.0},
    ])
    meta = [{"original_name": "Date", "is_time": True}, {"original_name": "Product", "is_dimension": True},
            {"original_name": "Production", "is_measure": True}]
    plan = {"intent": "compute", "metrics": [{"name": "Total", "func": "sum", "col": "Production"}]}
    outcome, _ = await _ask("What is the total production?", plan, frame, meta)
    assert outcome.kind == "computed" and outcome.result is not None
    # the same table still refuses a real dropped value
    outcome, _ = await _ask("What is the production of Pasta?", plan, frame, meta)
    assert outcome.kind == "refuse" and "Pasta" in outcome.text


async def test_invented_metric_name_does_not_count_as_using_the_shift():
    # F-a: the model copied the word into a metric name but never filtered on it.
    plan = {"intent": "compute", "group_by": ["产品"],
            "metrics": [{"name": "夜班产量合计", "func": "sum", "col": "产量"}], "sort_by": "夜班产量合计"}
    outcome, _ = await _ask("各产品的产量合计，只看夜班", plan)
    assert outcome.kind == "refuse" and "夜班" in outcome.text and outcome.result is None


WORKSHOP = pd.DataFrame([
    {"日期": "2026-10-01", "车间": "一车间", "产品": "A产品", "产量": 10.0},
    {"日期": "2026-10-01", "车间": "二车间", "产品": "B产品", "产量": 20.0},
    {"日期": "2026-10-02", "车间": "二车间", "产品": "A产品", "产量": 30.0},
])
WORKSHOP_META = [{"original_name": "日期", "is_time": True}, {"original_name": "车间", "is_dimension": True},
                 {"original_name": "产品", "is_dimension": True}, {"original_name": "产量", "is_measure": True}]
TOTAL_PRODUCTION = {"intent": "compute", "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}


@pytest.mark.parametrize("question, value", [("二车间的产量合计", "二车间"), ("只看A产品的产量合计", "A产品")])
async def test_value_that_contains_a_header_still_counts_as_named(question, value):
    # F-b: 二车间 contains the header 车间, A产品 contains the header 产品.
    outcome, _ = await _ask(question, TOTAL_PRODUCTION, WORKSHOP, WORKSHOP_META)
    assert outcome.kind == "refuse" and value in outcome.text, outcome.text


async def test_value_that_contains_a_header_computes_when_filtered():
    plan = {**TOTAL_PRODUCTION, "filters": [{"col": "车间", "op": "==", "value": "二车间"}]}
    outcome, _ = await _ask("二车间的产量合计", plan, WORKSHOP, WORKSHOP_META)
    assert outcome.kind == "computed"


async def test_a_header_typed_in_the_question_is_still_not_a_value():
    plan = {"intent": "compute", "group_by": ["车间"], "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
    outcome, _ = await _ask("各车间的产量合计", plan, WORKSHOP, WORKSHOP_META)
    assert outcome.kind == "computed"


LINES = pd.DataFrame([
    {"Date": "2026-10-01", "Line": "Linea Summer", "Production": 10.0},
    {"Date": "2026-10-02", "Line": "Linea Winter", "Production": 20.0},
])
LINES_META = [{"original_name": "Date", "is_time": True}, {"original_name": "Line", "is_dimension": True},
              {"original_name": "Production", "is_measure": True}]


async def test_operator_strings_do_not_excuse_an_english_value():
    # F-c: "sum" is a substring of "Linea Summer"; it is an operator, not a filter value.
    plan = {"intent": "compute", "metrics": [{"name": "Production", "func": "sum", "col": "Production"}]}
    outcome, _ = await _ask("Production of Linea Summer only", plan, LINES, LINES_META)
    assert outcome.kind == "refuse" and "Linea Summer" in outcome.text
    plan["filters"] = [{"col": "Line", "op": "==", "value": "Linea Summer"}]
    outcome, _ = await _ask("Production of Linea Summer only", plan, LINES, LINES_META)
    assert outcome.kind == "computed"


# ---- review round 2 (R1 existing tests, R2 summary rows, R3 resolved columns, F1 broader contains) ----

PLAN_STATUS = pd.DataFrame([
    {"日期": "2026-10-01", "结论": "计划外生产", "产线": "A线", "产量": 10.0},
    {"日期": "2026-10-02", "结论": "Outside", "产线": "B线", "产量": 20.0},
    {"日期": "2026-10-03", "结论": "Outside", "产线": "A线", "产量": 30.0},
])


def _status_meta(role):
    return [{"original_name": "日期", "is_time": True},
            {"original_name": "结论", "is_measure": role == "measure", "is_dimension": role == "dimension"},
            {"original_name": "产线", "is_dimension": True}, {"original_name": "产量", "is_measure": True}]


async def test_text_column_declared_a_measure_is_not_a_category():
    # R1 (test_weimei_retest_r4b p1_5): the upload's field_meta declares 结论 a measure, so its text is not a
    # category value the post-check holds the plan to; the same column declared a dimension is held to it.
    plan = {"intent": "compute", "filters": [{"col": "结论", "op": "==", "value": "Outside"}]}
    question = "10月计划vs实产里哪些是计划外生产？"
    outcome, _ = await _ask(question, plan, PLAN_STATUS, _status_meta("measure"))
    assert outcome.kind == "computed" and outcome.result is not None
    outcome, _ = await _ask(question, plan, PLAN_STATUS, _status_meta("dimension"))
    assert outcome.kind == "refuse" and "计划外生产" in outcome.text


STATUS_ROWS = pd.DataFrame([
    {"产品": "A产品", "异常原因": "故障", "状态": "正常", "产量": 1.0},
    {"产品": "B产品", "异常原因": "复核", "状态": "达标", "产量": 2.0},
])
STATUS_META = [{"original_name": "产品", "is_dimension": True}, {"original_name": "异常原因", "is_dimension": True},
               {"original_name": "状态", "is_dimension": True}, {"original_name": "产量", "is_measure": True}]


async def test_row_listing_that_shows_the_value_column_uses_its_values():
    # R1 (test_general_analysis_answer_grounding:621): listing every row with 状态 shown answers 「是否有『正常』」.
    question = "是否有『正常』状态？请列出『异常』原因。"
    outcome, _ = await _ask(question, {"columns": ["异常原因", "状态"]}, STATUS_ROWS, STATUS_META)
    assert outcome.kind == "computed" and outcome.result is not None
    # listing other columns only does not show 正常; an aggregate over all rows does not either
    outcome, _ = await _ask(question, {"columns": ["异常原因"]}, STATUS_ROWS, STATUS_META)
    assert outcome.kind == "refuse" and "正常" in outcome.text
    plan = {"intent": "compute", "columns": ["状态"], "metrics": [{"name": "产量", "func": "sum", "col": "产量"}]}
    assert dropped_named_value(question, STATUS_ROWS, STATUS_META, plan) == "正常"


def _summary_table(label):
    return pd.DataFrame([
        {"Date": "2026-10-01", "Line": "Linea 1", "Product": "Pasta", "Production": 10.0},
        {"Date": "2026-10-02", "Line": "Linea 2", "Product": "Pizza", "Production": 20.0},
        {"Date": "2026-10-02", "Line": "", "Product": label, "Production": 30.0},
    ])


SUMMARY_META = [{"original_name": "Date", "is_time": True}, {"original_name": "Line", "is_dimension": True},
                {"original_name": "Product", "is_dimension": True}, {"original_name": "Production", "is_measure": True}]
SUM_EN = {"intent": "compute", "metrics": [{"name": "Production", "func": "sum", "col": "Production"}]}


@pytest.mark.parametrize("label, question", [
    ("Totale", "Qual è la produzione totale?"), ("TOTALE", "Mostra il totale della produzione"),
    ("Grand Total", "What is the grand total of production?"), ("Totals", "Show production totals"),
    ("Sum", "What is the sum of production?"), ("总合计", "产量总合计是多少"), ("累计", "累计产量是多少"),
    ("汇总", "汇总一下产量"), ("共计", "产量共计多少"),
])
async def test_summary_row_found_by_structure_is_not_a_named_value(label, question):
    # R2: the label row leaves the other category column blank; no word list decides it.
    frame = _summary_table(label)
    outcome, _ = await _ask(question, SUM_EN, frame, SUMMARY_META)
    assert outcome.kind == "computed" and outcome.result is not None, outcome.text
    # the same table still refuses a real value the plan drops
    outcome, _ = await _ask(f"{question} Pasta", SUM_EN, frame, SUMMARY_META)
    assert outcome.kind == "refuse" and "Pasta" in outcome.text


async def test_grand_total_row_in_a_single_category_table_is_found_by_its_sums():
    frame = pd.DataFrame([
        {"Prodotto": "Pasta", "Quantità": 10.0, "Peso": 1.0},
        {"Prodotto": "Pizza", "Quantità": 20.0, "Peso": 2.0},
        {"Prodotto": "Pane", "Quantità": 5.0, "Peso": 4.0},
        {"Prodotto": "Totale", "Quantità": 35.0, "Peso": 7.0},
    ])
    meta = [{"original_name": "Prodotto", "is_dimension": True}, {"original_name": "Quantità", "is_measure": True},
            {"original_name": "Peso", "is_measure": True}]
    plan = {"intent": "compute", "metrics": [{"name": "q", "func": "sum", "col": "Quantità"}]}
    outcome, _ = await _ask("Qual è la quantità totale?", plan, frame, meta)
    assert outcome.kind == "computed", outcome.text
    outcome, _ = await _ask("Quantità di Pizza", plan, frame, meta)
    assert outcome.kind == "refuse" and "Pizza" in outcome.text


def test_a_detail_value_with_its_category_cells_filled_is_still_a_candidate():
    # a row is a summary row only when the other category columns are blank there and filled elsewhere
    frame = _summary_table("Totale")
    assert "Pizza" in _named_categorical_values("Pizza", frame, SUMMARY_META)
    assert _named_categorical_values("Totale", frame, SUMMARY_META) == {}


@pytest.mark.parametrize("group_col, frame, meta, question", [
    ("产品名称", WORKSHOP, WORKSHOP_META, "A产品和B产品的产量"),
    ("product", pd.DataFrame([{"Product": "Pasta", "Production": 1.0}, {"Product": "Pizza", "Production": 2.0}]),
     [{"original_name": "Product", "is_dimension": True}, {"original_name": "Production", "is_measure": True}],
     "Pasta vs Pizza production"),
])
async def test_group_by_counts_by_the_resolved_column(group_col, frame, meta, question):
    # R3: execution resolves 产品名称 -> 产品 and product -> Product; the post-check compares the same column.
    metric = [c for c in frame.columns if c in ("产量", "Production")][0]
    plan = {"intent": "compute", "group_by": [group_col], "metrics": [{"name": "x", "func": "sum", "col": metric}]}
    outcome, _ = await _ask(question, plan, frame, meta)
    assert outcome.kind == "computed" and outcome.result is not None, outcome.text


async def test_broader_contains_filter_does_not_cover_the_named_value():
    # F1: contains 车间 keeps 一车间 too, so it is not a filter on 二车间.
    plan = {**TOTAL_PRODUCTION, "filters": [{"col": "车间", "op": "contains", "value": "车间"}]}
    outcome, _ = await _ask("二车间的产量合计", plan, WORKSHOP, WORKSHOP_META)
    assert outcome.kind == "refuse" and "二车间" in outcome.text
    plan = {**TOTAL_PRODUCTION, "filters": [{"col": "车间", "op": "contains", "value": "二车"}]}
    outcome, _ = await _ask("二车间的产量合计", plan, WORKSHOP, WORKSHOP_META)
    assert outcome.kind == "computed"


async def test_total_label_alone_marks_a_summary_row_the_sums_cannot_verify():
    # B1 by label only: the 合计 row fills every category cell and its sum does not match (rounded / partial),
    # so neither the structure nor the arithmetic finds it; total_label() still does.
    frame = pd.concat([FRAME, pd.DataFrame([
        {"日期": "2026-10-02", "班次": "合计", "产品": "合计", "订单号": "合计", "产量": 99.0, "夜班产量": 9.0},
    ])], ignore_index=True)
    outcome, _ = await _ask("产量合计是多少", SUM_PRODUCTION, frame, META)
    assert outcome.kind == "computed" and outcome.result is not None, outcome.text
