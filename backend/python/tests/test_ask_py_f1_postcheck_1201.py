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


@pytest.mark.parametrize("role", ["measure", "dimension"])
async def test_text_column_declared_a_measure_is_still_a_category(role):
    # Round 4 (review3 B2) replaces round 3's exemption: field_meta calling the text column 结论 a measure does not
    # make 计划外生产 stop being a value of this table. The plan swapped it for Outside: refuse by name either way.
    plan = {"intent": "compute", "filters": [{"col": "结论", "op": "==", "value": "Outside"}]}
    question = "10月计划vs实产里哪些是计划外生产？"
    outcome, calls = await _ask(question, plan, PLAN_STATUS, _status_meta(role))
    assert len(calls) == 1
    assert outcome.kind == "refuse" and "计划外生产" in outcome.text
    assert outcome.result is None and not outcome.facts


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


# ============ Round 4 (review3): B1 listing exemption, B2 measure exemption, p1_5 swap shape, S1 subtotals ============

NIGHT_TABLE = pd.DataFrame(
    [{"日期": f"2026-10-{i + 1:02d}", "班次": "白班", "产品": "A产品" if i % 2 else "B产品", "产量": 100.0 + i}
     for i in range(10)]
    + [{"日期": "2026-10-11", "班次": "夜班", "产品": "A产品", "产量": 5.0},
       {"日期": "2026-10-12", "班次": "夜班", "产品": "B产品", "产量": 7.0}])
NIGHT_META = [{"original_name": "日期", "is_time": True}, {"original_name": "班次", "is_dimension": True},
              {"original_name": "产品", "is_dimension": True}, {"original_name": "产量", "is_measure": True}]


@pytest.mark.parametrize("question, plan", [
    # L1: the default listing cuts at 10 rows, so the 夜班 rows are not even shown
    ("夜班有几条记录？列出来", {"intent": "compute", "columns": ["日期", "班次", "产品", "产量"]}),
    # L2: ranked over every row, the top row is a 白班 row
    ("夜班产量最高的是哪一条", {"intent": "compute", "columns": ["日期", "班次", "产量"], "sort_by": "产量", "limit": 1}),
    # L3: sorted listing + 总共 totals every row (1057)
    ("列出夜班的产量，总共多少", {"intent": "compute", "columns": ["班次", "产量"], "sort_by": "产量"}),
    # L4: lowest 3 over every row mixes in a 白班 row
    ("夜班产量最低的3条", {"intent": "compute", "columns": ["日期", "班次", "产量"], "sort_by": "产量",
                         "descending": False, "limit": 3}),
], ids=["L1", "L2", "L3", "L4"])
async def test_listing_that_ranks_cuts_or_totals_does_not_use_the_shown_value(question, plan):
    outcome, calls = await _ask(question, plan, NIGHT_TABLE, NIGHT_META)
    assert len(calls) == 1
    assert outcome.kind == "refuse" and "夜班" in outcome.text, outcome.text
    assert outcome.result is None and not outcome.facts


async def test_listing_filtered_by_the_value_still_computes():
    plan = {"intent": "compute", "columns": ["日期", "班次", "产量"],
            "filters": [{"col": "班次", "op": "==", "value": "夜班"}]}
    outcome, _ = await _ask("夜班有几条记录？列出来", plan, NIGHT_TABLE, NIGHT_META)
    assert outcome.kind == "computed" and outcome.result.matched_rows == 2


def test_listing_exemption_needs_the_executed_result():
    # without the executed result (daily path) a listing never counts as using the value
    assert dropped_named_value("是否有『正常』状态？", STATUS_ROWS, STATUS_META, {"columns": ["状态"]}) == "正常"


def _classifier_meta(frame):
    from smartbi.services.field_classifier import classify_column

    out = []
    for col in frame.columns:
        dtype = "NUMERIC" if pd.api.types.is_numeric_dtype(frame[col]) else ("DATE" if col == "日期" else "TEXT")
        r = classify_column(col, dtype, None)
        out.append({"original_name": col, "is_measure": r["is_measure"], "is_dimension": r["is_dimension"],
                    "is_time": r["is_time"]})
    return out


STATE_TABLE = pd.DataFrame([
    {"日期": "2026-10-01", "产量状态": "达标", "成本中心": "冷加工", "产量": 10.0},
    {"日期": "2026-10-02", "产量状态": "未达标", "成本中心": "热加工", "产量": 20.0},
    {"日期": "2026-10-03", "产量状态": "达标", "成本中心": "热加工", "产量": 30.0},
    {"日期": "2026-10-04", "产量状态": "未达标", "成本中心": "冷加工", "产量": 40.0},
])


@pytest.mark.parametrize("question, value, column, expected", [
    ("未达标的产量合计是多少", "未达标", "产量状态", 60.0), ("冷加工的产量合计是多少", "冷加工", "成本中心", 50.0),
])
async def test_text_column_the_classifier_calls_a_measure_is_still_checked(question, value, column, expected):
    meta = _classifier_meta(STATE_TABLE)
    role = next(f for f in meta if f["original_name"] == column)
    assert role["is_measure"] and not role["is_dimension"], "precondition: the header classifier says measure"
    outcome, calls = await _ask(question, TOTAL_PRODUCTION, STATE_TABLE, meta)
    assert len(calls) == 1
    assert outcome.kind == "refuse" and value in outcome.text and outcome.result is None
    plan = {**TOTAL_PRODUCTION, "filters": [{"col": column, "op": "==", "value": value}]}
    outcome, _ = await _ask(question, plan, STATE_TABLE, meta)
    assert outcome.kind == "computed" and outcome.result.rows == [[expected]]


def test_numeric_measure_column_is_never_a_category():
    frame = pd.DataFrame([{"班次": "白班", "产量": 1.0}, {"班次": "夜班", "产量": 2.0}])
    meta = [{"original_name": "班次", "is_dimension": True}, {"original_name": "产量", "is_measure": True}]
    assert _named_categorical_values("产量 2.0 是多少", frame, meta) == {}


@pytest.mark.parametrize("category", ["Media", "平均"])
async def test_repeated_dated_average_label_is_a_real_category(category):
    frame = pd.DataFrame([
        {"日期": "2026-10-01", "渠道": "门店", "产量": 10.0},
        {"日期": "2026-10-02", "渠道": category, "产量": 20.0},
        {"日期": "2026-10-03", "渠道": category, "产量": 30.0},
        {"日期": "2026-10-04", "渠道": "门店", "产量": 40.0},
    ])
    meta = _dim_meta(frame)
    question = f"渠道为 {category} 的产量是多少"
    refused, _ = await _ask(question, TOTAL_PRODUCTION, frame, meta)
    assert refused.kind == "refuse" and category in refused.text and refused.result is None

    plan = {**TOTAL_PRODUCTION, "filters": [{"col": "渠道", "op": "==", "value": category}]}
    matched, _ = await _ask(question, plan, frame, meta)
    assert matched.kind == "computed" and matched.result.rows == [[50.0]]

    footer = frame.iloc[[0, 1, 3]].copy()
    footer.loc[1, "日期"] = None
    assert _named_categorical_values(question, footer, meta) == {}


async def test_p1_5_swap_shape_refuses_by_name():
    # test_weimei_retest_r4b p1_5, third call as originally written: the question names 计划外生产, row 0 of the new
    # upload holds it, and the plan filters Outside. That is a silent value swap, so it is refused by name.
    from tests.test_weimei_retest_r3b import PLAN_FIELDS, plan_rows

    rows = [dict(r, 结论="计划外生产" if i == 0 else "Outside") for i, r in enumerate(plan_rows())]
    frame = pd.DataFrame(rows)
    meta = [{"original_name": n, "is_measure": m, "is_dimension": d, "is_time": t} for n, m, d, t in PLAN_FIELDS]
    plan = {"intent": "compute", "filters": [{"col": "结论", "op": "==", "value": "Outside"}]}
    outcome, calls = await _ask("10月计划vs实产里哪些是计划外生产？", plan, frame, meta)
    assert len(calls) == 1
    assert outcome.kind == "refuse" and "计划外生产" in outcome.text
    assert outcome.result is None and not outcome.facts


def _zh_workshops(extra):
    return pd.DataFrame([
        {"日期": "2026-10-01", "车间": "一车间", "班次": "白班", "产品": "A产品", "产量": 10.0},
        {"日期": "2026-10-01", "车间": "二车间", "班次": "夜班", "产品": "B产品", "产量": 20.0},
        {"日期": "2026-10-02", "车间": "二车间", "班次": "夜班", "产品": "A产品", "产量": 30.0},
        {"日期": "2026-10-02", "车间": "一车间", "班次": "白班", "产品": "B产品", "产量": 40.0},
    ] + extra)


def _it_lines(extra):
    return pd.DataFrame([
        {"Data": "2026-10-01", "Reparto": "Linea 1", "Turno": "Giorno", "Prodotto": "Pasta", "Quantita": 10.0},
        {"Data": "2026-10-01", "Reparto": "Linea 2", "Turno": "Notte", "Prodotto": "Pizza", "Quantita": 20.0},
        {"Data": "2026-10-02", "Reparto": "Linea 2", "Turno": "Notte", "Prodotto": "Pasta", "Quantita": 30.0},
        {"Data": "2026-10-02", "Reparto": "Linea 1", "Turno": "Giorno", "Prodotto": "Pizza", "Quantita": 40.0},
    ] + extra)


def _dim_meta(frame, time=("日期", "Data")):
    return [{"original_name": c, "is_time": True} if c in time
            else {"original_name": c, "is_measure": True} if pd.api.types.is_numeric_dtype(frame[c])
            else {"original_name": c, "is_dimension": True} for c in frame.columns]


SUM_IT = {"intent": "compute", "metrics": [{"name": "Somma", "func": "sum", "col": "Quantita"}]}


@pytest.mark.parametrize("frame, question, plan, real_value", [
    # SN8: Subtotale per Reparto (Reparto filled) + Totale
    (_it_lines([{"Data": "2026-10-02", "Reparto": "Linea 1", "Turno": "Subtotale", "Prodotto": "", "Quantita": 50.0},
                {"Data": "2026-10-02", "Reparto": "Linea 2", "Turno": "Subtotale", "Prodotto": "", "Quantita": 50.0},
                {"Data": "2026-10-02", "Reparto": "", "Turno": "", "Prodotto": "Totale", "Quantita": 100.0}]),
     "Subtotale e totale per reparto",
     {"intent": "compute", "group_by": ["Reparto"], "metrics": [{"name": "q", "func": "sum", "col": "Quantita"}]},
     "Pizza"),
    # SN9: 一车间小计 with 车间 filled, found by its sums
    (_zh_workshops([{"日期": "2026-10-02", "车间": "一车间", "班次": "一车间小计", "产品": "", "产量": 50.0}]),
     "一车间小计产量是多少", TOTAL_PRODUCTION, "B产品"),
    # SN10: Totale Linea 1 with Reparto filled, no grand total
    (_it_lines([{"Data": "2026-10-02", "Reparto": "Linea 1", "Turno": "Totale Linea 1", "Prodotto": "",
                 "Quantita": 50.0}]),
     "Quanto vale Totale Linea 1?", SUM_IT, "Pizza"),
    # SN12: single category column, only 3 rows, trailing Totale
    (pd.DataFrame([{"Prodotto": "Pasta", "Quantita": 10.0}, {"Prodotto": "Pizza", "Quantita": 20.0},
                   {"Prodotto": "Totale", "Quantita": 30.0}]),
     "Totale quantita", SUM_IT, "Pizza"),
], ids=["SN8-Subtotale", "SN9-group-subtotal-zh", "SN10-Totale-Linea-1", "SN12-3-row-Totale"])
async def test_subtotal_rows_are_not_named_values(frame, question, plan, real_value):
    meta = _dim_meta(frame)
    outcome, _ = await _ask(question, plan, frame, meta)
    assert outcome.kind == "computed" and outcome.result is not None, outcome.text
    # the same table still refuses a real value the plan drops
    outcome, _ = await _ask(f"{question} {real_value}", plan, frame, meta)
    assert outcome.kind == "refuse" and real_value in outcome.text


def test_a_detail_row_whose_sum_matches_only_one_other_row_is_not_a_subtotal():
    # the group-subtotal rule needs at least two detail rows: one matching row is a coincidence, not a subtotal
    frame = pd.DataFrame([
        {"车间": "一车间", "班次": "白班", "产品": "A产品", "产量": 10.0},
        {"车间": "二车间", "班次": "夜班", "产品": "B产品", "产量": 20.0},
        {"车间": "二车间", "班次": "中班", "产品": "", "产量": 20.0},
        {"车间": "一车间", "班次": "夜班", "产品": "C产品", "产量": 5.0},
    ])
    assert "中班" in _named_categorical_values("中班的产量", frame, _dim_meta(frame))


# ---- review4 blocker: 「全部」 is not a shared summary label (it is a real category in many tables) ----

async def test_ambiguous_all_row_refuses_by_name_instead_of_computing():
    # SN13: a trailing 「全部」 that does not equal the sum is ambiguous; refusing gives no wrong number
    frame = pd.DataFrame([{"产品": "A产品", "产量": 10.0}, {"产品": "B产品", "产量": 20.0}, {"产品": "C产品", "产量": 30.0},
                          {"产品": "D产品", "产量": 40.0}, {"产品": "全部", "产量": 99.0}])
    outcome, _ = await _ask("全部产品产量", TOTAL_PRODUCTION, frame, _dim_meta(frame))
    assert outcome.kind == "refuse" and "全部" in outcome.text and outcome.result is None


async def test_real_all_category_rows_are_kept_in_the_sum():
    # review4 U1: 发货情况 部分/全部 is a real category; dropping 全部 rows as totals answered 22 instead of 37
    frame = pd.DataFrame([{"发货情况": v, "数量": q} for v, q in
                          [("部分", 10.0), ("全部", 10.0), ("部分", 5.0), ("全部", 5.0), ("部分", 7.0)]])
    plan = {"intent": "compute", "metrics": [{"name": "数量合计", "func": "sum", "col": "数量"}]}
    outcome, _ = await _ask("数量合计", plan, frame, _dim_meta(frame))
    assert outcome.kind == "computed" and outcome.result is not None, outcome.text
    assert "37" in json.dumps(outcome.result, ensure_ascii=False, default=str)
    assert "22" not in json.dumps(outcome.result, ensure_ascii=False, default=str)


async def test_dropped_all_category_condition_is_refused():
    # review4 T3: 「适用范围为全部」 with no 全部 filter must refuse by name, not compute over all rows
    frame = pd.DataFrame([{"日期": "2026-10-0%d" % (i + 1), "适用范围": s, "产量": q} for i, (s, q) in
                          enumerate([("全部", 40.0), ("部分", 25.0), ("全部", 20.0), ("部分", 15.0)])])
    outcome, _ = await _ask("适用范围为全部的产量合计", TOTAL_PRODUCTION, frame, _dim_meta(frame))
    assert outcome.kind == "refuse" and "全部" in outcome.text and outcome.result is None
