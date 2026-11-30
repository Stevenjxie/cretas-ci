"""ASK-PY-N5-TOTALROW-1201: a real 「全部」 total row must not be counted twice.

Review5 N5 / case U2: a table whose last 「全部」 row equals the sum of the other rows was summed with that row
included (44 instead of 22), with no warning. 「全部」 stays out of the shared label list (review4: it is a real
category in 发货情况 部分/全部); the total row is found by the table's structure in upload_summary_rows.
"""
import json

import pandas as pd
import pytest

from smartbi.services.row_level_qa import answer_row_level
from smartbi.services.upload_summary_rows import summary_rows

SUM_QTY = {"intent": "compute", "metrics": [{"name": "数量合计", "func": "sum", "col": "数量"}]}
SUM_OUT = {"intent": "compute", "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}


def _meta(frame, time=("日期",)):
    return [{"original_name": c, "is_time": True} if c in time
            else {"original_name": c, "is_measure": True} if pd.api.types.is_numeric_dtype(frame[c])
            else {"original_name": c, "is_dimension": True} for c in frame.columns]


async def _ask(question, plan, frame):
    calls = []

    async def planner(prompt, system):
        calls.append(prompt)
        return json.dumps(plan, ensure_ascii=False)

    outcome = await answer_row_level(question, frame, list(frame.columns), planner, _meta(frame), bind_answer=True)
    assert len(calls) == 1, "no second planner call"
    return outcome


def _numbers(outcome):
    """The computed cells and totals only (the repr also carries hashes, which may contain any digits)."""
    res = outcome.result
    return json.dumps([res.rows, res.totals], ensure_ascii=False, default=str)


def _shipping(rows):
    return pd.DataFrame([{"订单": o, "发货情况": s, "数量": q} for o, s, q in rows])


U2 = _shipping([("D1", "部分", 10.0), ("D2", "部分", 5.0), ("D3", "部分", 7.0), ("D4", "全部", 22.0)])


def _warned(outcome):
    return "合计行" in (outcome.text or "") + str(outcome.answer or "")


async def test_trailing_all_total_row_is_not_counted_twice():
    # U2: 44 counted the 全部 row on top of the rows it totals
    assert summary_rows(U2, _meta(U2)).positions == (3,)
    outcome = await _ask("数量合计是多少", SUM_QTY, U2)
    assert outcome.kind == "computed" and outcome.result is not None, outcome.text
    assert _numbers(outcome) == "[[[22.0]], {}]" and outcome.result.matched_rows == 3
    assert not _warned(outcome)


async def test_leading_all_total_row_is_not_counted_twice():
    frame = _shipping([("", "全部", 22.0), ("D1", "部分", 10.0), ("D2", "部分", 5.0), ("D3", "部分", 7.0)])
    assert summary_rows(frame, _meta(frame)).positions == (0,)
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[22.0]], {}]", outcome.text


async def test_all_total_row_with_a_labelled_grand_total_counts_the_details_once():
    # a leading 全部 total and a trailing 合计 row, both equal to the details: neither may be added in
    frame = _shipping([("", "全部", 22.0), ("D1", "部分", 10.0), ("D2", "部分", 5.0), ("D3", "部分", 7.0),
                       ("", "合计", 22.0)])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == (0, 4) and not found.uncertain
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[22.0]], {}]", outcome.text
    assert outcome.result.matched_rows == 3


async def test_all_row_filled_like_a_detail_row_is_flagged_never_silently_counted():
    # 全部 equals the sum, but its 车间 repeats a detail row's: it cannot be told from a detail row
    frame = pd.DataFrame([{"车间": w, "发货情况": s, "数量": q} for w, s, q in
                          [("一车间", "部分", 10.0), ("二车间", "部分", 5.0), ("一车间", "部分", 7.0),
                           ("一车间", "全部", 22.0)]])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and found.uncertain
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    # the shared uncertain path: the number stays in, and the answer says a total row may be in it
    assert outcome.kind == "computed" and _warned(outcome), outcome.text


def test_dated_all_row_equal_to_the_sum_is_flagged_not_dropped():
    # a filled date is what detail rows carry: the row stays, the answer says a total row may be in it
    frame = pd.DataFrame([{"日期": f"2026-10-0{i + 1}", "发货情况": s, "数量": q} for i, (s, q) in
                          enumerate([("部分", 10.0), ("部分", 5.0), ("部分", 7.0), ("全部", 22.0)])])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and found.uncertain


def test_odd_value_in_a_column_of_unique_values_is_flagged_not_dropped():
    # 产品 A..D then 全部 = sum: every 产品 value is unique, so the row looks like any detail row
    frame = pd.DataFrame([{"产品": p, "产量": q} for p, q in
                          [("A产品", 10.0), ("B产品", 20.0), ("C产品", 30.0), ("D产品", 40.0), ("全部", 100.0)]])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and found.uncertain


async def test_all_row_that_is_not_the_total_is_refused_by_name():
    # SN13 shape with a repeating category column: the trailing 全部 does not equal the sum, so it is a real row;
    # a question naming 全部 that the plan ignores gives no number
    frame = _shipping([("D1", "部分", 10.0), ("D2", "部分", 5.0), ("D3", "部分", 7.0), ("D4", "全部", 99.0)])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and not found.uncertain
    outcome = await _ask("全部发货的数量合计", SUM_QTY, frame)
    assert outcome.kind == "refuse" and "全部" in outcome.text and outcome.result is None


async def test_real_all_category_keeps_every_row():
    # review4 U1 (no date column): 全部 is a real category; 37, never 22
    frame = _shipping([("D1", "部分", 10.0), ("D2", "全部", 10.0), ("D3", "部分", 5.0), ("D4", "全部", 5.0),
                       ("D5", "部分", 7.0)])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and not found.uncertain
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[37.0]], {}]" and not _warned(outcome)


def _dated(column, rows):
    return pd.DataFrame([{"日期": f"2026-10-0{i + 1}", "订单" if column == "发货情况" else "产品": k, column: s,
                          "数量" if column == "发货情况" else "产量": q} for i, (k, s, q) in enumerate(rows)])


SHIP = _dated("发货情况", [("D1", "部分", 10.0), ("D2", "全部", 10.0), ("D3", "部分", 5.0), ("D4", "全部", 5.0),
                         ("D5", "部分", 7.0)])
SHIP2 = SHIP.assign(数量=[10.0, 12.0, 5.0, 6.0, 7.0])
SCOPE = _dated("适用范围", [("A产品", "全部", 10.0), ("B产品", "部分", 20.0), ("C产品", "全部", 30.0),
                         ("D产品", "部分", 40.0)])


@pytest.mark.parametrize("question, plan, frame, expected", [
    ("数量合计是多少", SUM_QTY, SHIP, "37"),
    ("数量合计是多少", SUM_QTY, SHIP2, "40"),
    ("适用范围为全部的产量合计", {**SUM_OUT, "filters": [{"col": "适用范围", "op": "==", "value": "全部"}]}, SCOPE, "40"),
    ("适用范围为全部的有哪些产品",
     {"intent": "compute", "columns": ["产品"], "filters": [{"col": "适用范围", "op": "==", "value": "全部"}]},
     SCOPE, "C产品"),
], ids=["T1", "T2", "T4", "T5"])
async def test_clean_tables_with_a_real_all_category_carry_no_total_row_warning(question, plan, frame, expected):
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and not found.uncertain
    outcome = await _ask(question, plan, frame)
    assert outcome.kind == "computed" and expected in _numbers(outcome), outcome.text
    assert not _warned(outcome)


async def test_dropped_all_category_condition_is_still_refused():
    # review4 T3
    outcome = await _ask("适用范围为全部的产量合计", SUM_OUT, SCOPE)
    assert outcome.kind == "refuse" and "全部" in outcome.text and outcome.result is None
