"""ASK-PY-N5-TOTALROW-1201: a first / last row equal to the sum of the other rows (降本40, 12-01).

Review5 N5 / case U2: a trailing 「全部」 row equal to the other rows' sum was summed in (44), with no warning.
Round 2 (coordinator ruling after the N5 review): three categories, decided by the row's own label.
1. a total label on base (_TOTALS: 合计 / 小计 / Total ...): excluded silently, as on base;
2. a total-like label that is not on that list (全部 / 汇总 / all ...), whole label only: when that first or last
   row equals the sum of the others, it cannot be told from a detail row, so an answer that adds it to other rows
   refuses by row and reason, with no number, result or chart. Filtering on its own value still answers;
3. any other label (白 / 夜 / 张三 / 乙, Totale complessivo): a detail row, computed as on base even when it
   equals the sum and whichever of its cells are blank (round 3, review2 B1: no structural removal).
The refusal names the filter on the row's own value that still answers (「发货情况=全部」).
「全部」 stays out of the shared _TOTALS (review4: 发货情况 部分/全部 is a real category).
"""
import json

import pandas as pd
import pytest

from smartbi.services.row_level_qa import answer_row_level
from smartbi.services.upload_answer_binding import bind_upload_product_share
from smartbi.services.upload_overview import overview_upload_text
from smartbi.services.upload_summary_rows import summary_rows

SUM_QTY = {"intent": "compute", "metrics": [{"name": "数量合计", "func": "sum", "col": "数量"}]}
SUM_OUT = {"intent": "compute", "metrics": [{"name": "产量合计", "func": "sum", "col": "产量"}]}
AMBIGUOUS = "恰好等于其余各行之和，无法判断它是合计行还是明细"


def _meta(frame, time=("日期", "Data")):
    return [{"original_name": c, "is_time": True} if c in time
            else {"original_name": c, "is_measure": True} if pd.api.types.is_numeric_dtype(frame[c])
            else {"original_name": c, "is_dimension": True} for c in frame.columns]


async def _ask(question, plan, frame, **kwargs):
    calls = []

    async def planner(prompt, system):
        calls.append(prompt)
        return json.dumps(plan, ensure_ascii=False)

    outcome = await answer_row_level(question, frame, list(frame.columns), planner, _meta(frame),
                                     bind_answer=True, **kwargs)
    assert len(calls) == 1, "no second planner call"
    return outcome


def _numbers(outcome):
    """The computed cells and totals only (the repr also carries hashes, which may contain any digits)."""
    res = outcome.result
    return json.dumps([res.rows, res.totals], ensure_ascii=False, default=str)


def _warned(outcome):
    return "合计行" in (outcome.text or "") + str(outcome.answer or "")


def _refused_by_row(outcome, row, label, column=None):
    assert outcome.kind == "refuse", (outcome.kind, outcome.text)
    assert f"第{row}行「{label}」" in outcome.text and AMBIGUOUS in outcome.text
    if column:
        assert f"如果想看这一行本身，可以按「{column}={label}」筛选后再问" in outcome.text, outcome.text
    assert outcome.result is None and not outcome.facts and not outcome.answer and not outcome.charts


def _shipping(rows):
    return pd.DataFrame([{"订单": o, "发货情况": s, "数量": q} for o, s, q in rows])


DETAILS = [("D1", "部分", 10.0), ("D2", "部分", 5.0), ("D3", "部分", 7.0)]
U2 = _shipping(DETAILS + [("D4", "全部", 22.0)])


# ---- category 1: a total label on base is excluded silently ----

async def test_total_label_row_equal_to_the_sum_is_excluded():
    frame = _shipping(DETAILS + [("", "合计", 22.0)])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == (3,) and not found.ambiguous
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[22.0]], {}]" and outcome.result.matched_rows == 3


async def test_total_label_row_that_does_not_match_stays_in_with_the_base_warning():
    frame = _shipping(DETAILS + [("", "合计", 99.0)])
    found = summary_rows(frame, _meta(frame))
    assert found.positions == () and found.uncertain and not found.ambiguous
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[121.0]], {}]" and _warned(outcome)


# ---- category 2: a total-like label not on the list, equal to the sum: refuse by row ----

async def test_trailing_all_row_equal_to_the_sum_is_refused_by_row():
    # U2: base answered 44 (counted twice) with no warning
    found = summary_rows(U2, _meta(U2))
    assert found.positions == () and found.ambiguous == ((3, "全部", "发货情况"),)
    _refused_by_row(await _ask("数量合计是多少", SUM_QTY, U2), 4, "全部", "发货情况")


@pytest.mark.parametrize("rows, row, label", [
    ([("", "全部", 22.0)] + DETAILS, 1, "全部"),                              # leading
    ([("", "全部", 22.0)] + DETAILS + [("", "合计", 22.0)], 1, "全部"),        # with a 合计 row as well
    (DETAILS + [("", "汇总", 22.0)], 4, "汇总"),
    (DETAILS + [("", "All", 22.0)], 4, "All"),
], ids=["leading", "with-heji", "huizong", "All"])
async def test_total_like_rows_equal_to_the_sum_are_refused_by_row(rows, row, label):
    frame = _shipping(rows)
    _refused_by_row(await _ask("数量合计是多少", SUM_QTY, frame), row, label, "发货情况")


async def test_daily_and_grouped_answers_also_refuse():
    frame = pd.DataFrame([{"日期": f"2026-10-0{i + 1}" if s != "全部" else "", "车间": s, "产量": q}
                          for i, (s, q) in enumerate([("一车间", 10.0), ("二车间", 20.0), ("一车间", 30.0),
                                                      ("全部", 60.0)])])
    grouped = {"intent": "compute", "group_by": ["车间"], "metrics": [{"name": "x", "func": "sum", "col": "产量"}],
               "include_total": True}
    _refused_by_row(await _ask("各车间产量和合计", grouped, frame), 4, "全部")
    daily = {"intent": "compute", "daily": {"metric": "产量", "stat": ["mean"], "bucket": "none", "filters": []}}
    outcome = await _ask("日均产量", daily, frame, daily_locale="zh-CN")
    _refused_by_row(outcome, 4, "全部")


async def test_filtering_on_the_ambiguous_row_itself_still_answers():
    # blocker 3: 22 is right whether 全部 is the total or a category; the row is never pre-removed
    plan = {**SUM_QTY, "filters": [{"col": "发货情况", "op": "==", "value": "全部"}]}
    outcome = await _ask("全部的数量是多少", plan, U2)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[22.0]], {}]" and outcome.result.matched_rows == 1


def test_overview_and_pie_give_no_number_that_holds_the_ambiguous_row():
    text = overview_upload_text(U2.copy(), _meta(U2), "zh-CN")
    assert "第4行「全部」" in text and AMBIGUOUS in text and "「发货情况=全部」" in text and "44" not in text
    shares = pd.DataFrame({"产品": ["甲", "甲", "甲", "全部"], "销售额": [10.0, 20.0, 30.0, 60.0]})
    assert bind_upload_product_share("各产品销售额占比", shares, "zh-CN", "s1", _meta(shares)) is None


async def test_total_like_row_that_is_not_the_sum_is_a_detail_row():
    # SN13 shape: 全部 = 99 is not the sum, so it is a real row; naming it without filtering still refuses by name
    frame = _shipping(DETAILS + [("D4", "全部", 99.0)])
    found = summary_rows(frame, _meta(frame))
    assert found == type(found)()
    outcome = await _ask("全部发货的数量合计", SUM_QTY, frame)
    assert outcome.kind == "refuse" and "全部" in outcome.text and AMBIGUOUS not in outcome.text
    outcome = await _ask("数量合计是多少", SUM_QTY, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[121.0]], {}]" and not _warned(outcome)


async def test_total_like_word_inside_a_longer_label_does_not_count():
    # whole label only: 全部发货 / 总装车间 are ordinary values (category 3)
    for label in ("全部发货", "总装车间"):
        frame = _shipping(DETAILS + [("D4", label, 22.0)])
        assert not summary_rows(frame, _meta(frame)).ambiguous
        outcome = await _ask("数量合计是多少", SUM_QTY, frame)
        assert outcome.kind == "computed" and _numbers(outcome) == "[[[44.0]], {}]", label


async def test_real_all_category_keeps_every_row():
    # review4 U1 (no date column): 全部 is a real category on middle rows; 37, never 22
    frame = _shipping([("D1", "部分", 10.0), ("D2", "全部", 10.0), ("D3", "部分", 5.0), ("D4", "全部", 5.0),
                       ("D5", "部分", 7.0)])
    assert summary_rows(frame, _meta(frame)) == type(summary_rows(frame, _meta(frame)))()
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
async def test_clean_tables_with_a_real_all_category_carry_no_warning(question, plan, frame, expected):
    found = summary_rows(frame, _meta(frame))
    assert found == type(found)()
    outcome = await _ask(question, plan, frame)
    assert outcome.kind == "computed" and expected in _numbers(outcome), outcome.text
    assert not _warned(outcome)


async def test_dropped_all_category_condition_is_still_refused():
    # review4 T3
    outcome = await _ask("适用范围为全部的产量合计", SUM_OUT, SCOPE)
    assert outcome.kind == "refuse" and "全部" in outcome.text and outcome.result is None


# ---- category 3: an ordinary label is a detail row, even when it equals the sum ----

@pytest.mark.parametrize("frame, plan, question, expected", [
    (pd.DataFrame({"班次": ["白班", "白班", "白班", "夜班"], "产量": [10.0, 20.0, 30.0, 60.0]}),
     SUM_OUT, "产量合计是多少", "[[[120.0]], {}]"),
    (pd.DataFrame({"班次": ["夜班", "白班", "白班", "白班"], "产量": [60.0, 10.0, 20.0, 30.0]}),
     SUM_OUT, "产量合计是多少", "[[[120.0]], {}]"),
    (pd.DataFrame({"订单": ["D1", "D2", "D3", "D4"], "客户": ["张三", "张三", "张三", "李四"],
                   "金额": [100.0, 200.0, 300.0, 600.0]}),
     {"intent": "compute", "metrics": [{"name": "金额合计", "func": "sum", "col": "金额"}]}, "金额合计是多少",
     "[[[1200.0]], {}]"),
    (pd.DataFrame({"订单": ["D1", "D2", "D3", "D4"], "客户": ["张三", "张三", "张三", "李四"],
                   "金额": [100.0, 200.0, 300.0, 600.0]}),
     {"intent": "compute", "metrics": [{"name": "金额合计", "func": "sum", "col": "金额"}],
      "filters": [{"col": "客户", "op": "==", "value": "李四"}]}, "李四的金额是多少", "[[[600.0]], {}]"),
], ids=["white-night", "night-first", "zhangsan-lisi", "lisi-alone"])
async def test_ordinary_row_equal_to_the_sum_is_computed_as_a_detail_row(frame, plan, question, expected):
    found = summary_rows(frame, _meta(frame))
    assert found == type(found)()
    outcome = await _ask(question, plan, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == expected and not _warned(outcome), outcome.text
    assert AMBIGUOUS not in (outcome.text or "") and "筛选后再问" not in (outcome.text or "")


def test_pie_keeps_an_ordinary_slice_equal_to_the_others():
    shares = pd.DataFrame({"产品": ["甲", "甲", "甲", "乙"], "销售额": [10.0, 20.0, 30.0, 60.0]})
    bound = bind_upload_product_share("各产品销售额占比", shares, "zh-CN", "s1", _meta(shares))
    assert bound is not None and "乙占 50.0%" in bound.text and "甲占 50.0%" in bound.text


GAP = pd.DataFrame({"产品": ["甲", "甲", "甲", "乙"], "车间": ["一车间", "二车间", "一车间", ""],
                    "产量": [10.0, 20.0, 30.0, 60.0]})


async def test_ordinary_row_with_blank_cells_equal_to_the_sum_stays_a_detail_row():
    # review2 B1: 乙 has no 车间 and 60 = 10+20+30; round 2 removed it by structure (60). Base and now: 120
    found = summary_rows(GAP, _meta(GAP))
    assert found == type(found)()
    outcome = await _ask("产量合计是多少", SUM_OUT, GAP)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[120.0]], {}]" and not _warned(outcome)
    assert AMBIGUOUS not in outcome.text and "筛选后再问" not in outcome.text
    plan = {**SUM_OUT, "filters": [{"col": "产品", "op": "==", "value": "乙"}]}
    outcome = await _ask("乙的产量", plan, GAP)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[60.0]], {}]" and outcome.result.matched_rows == 1


def test_ordinary_row_with_blank_cells_stays_in_overview_and_pie():
    text = overview_upload_text(GAP.copy(), _meta(GAP), "zh-CN")
    assert "合计 120" in text and "合计 60" not in text and AMBIGUOUS not in text, text
    sales = GAP.rename(columns={"产量": "销售额"})
    bound = bind_upload_product_share("各产品销售额占比", sales, "zh-CN", "s1", _meta(sales))
    assert bound is not None and "乙占 50.0%" in bound.text and "甲占 50.0%" in bound.text, bound


async def test_unlisted_grand_total_label_is_computed_as_on_base():
    # rv3 SN6: 「Totale complessivo」 is in neither _TOTALS nor the total-like list, so it is a detail row as on
    # base (200, counted twice): a known next-period gap, not caught by widening to substring / prefix matching
    rows = [{"Data": f"2026-10-0{1 + i // 2}", "Reparto": r, "Turno": t, "Prodotto": p, "Quantita": q}
            for i, (r, t, p, q) in enumerate([("Linea 1", "Giorno", "Pasta", 10.0), ("Linea 2", "Notte", "Pizza", 20.0),
                                              ("Linea 2", "Notte", "Pasta", 30.0), ("Linea 1", "Giorno", "Pizza", 40.0)])]
    frame = pd.DataFrame(rows + [{"Data": None, "Reparto": "", "Turno": "", "Prodotto": "Totale complessivo",
                                  "Quantita": 100.0}])
    found = summary_rows(frame, _meta(frame))
    assert found == type(found)()
    plan = {"intent": "compute", "metrics": [{"name": "Somma", "func": "sum", "col": "Quantita"}]}
    outcome = await _ask("Totale complessivo della quantita", plan, frame)
    assert outcome.kind == "computed" and _numbers(outcome) == "[[[200.0]], {}]"
