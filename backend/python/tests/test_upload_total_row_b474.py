"""B474: a total row that also carries a rate, a unit price or a blank cell must not be summed twice.

The row is recognised by arithmetic, column by column (upload_summary_rows._reading_kind), never by how its
label looks. Every compute entry is asserted through the public ask routes against values worked out by hand.
"""

from time import perf_counter

import numpy as np
import pandas as pd
import pytest

from smartbi.services.row_level_qa import execute_plan, validate_plan
from smartbi.services.upload_summary_rows import summary_rows
from tests.test_upload_r9_overview_permission import _route


# 产量 100 + 300 = 400, 良品数 90 + 285 = 375, total pass rate 375 / 400 = 0.9375 (not 0.90 + 0.95).
REPORT = [
    {"产品": "甲", "产量": 100, "良品数": 90, "合格率": 0.90},
    {"产品": "乙", "产量": 300, "良品数": 285, "合格率": 0.95},
    {"产品": "合计", "产量": 400, "良品数": 375, "合格率": 0.9375},
]
PLAN = {"intent": "compute", "metrics": [{"func": "sum", "col": "产量", "name": "产量"}], "publish": "exact"}
WARNING = "表里可能有合计行，未剔除"


def _frame(columns):
    return pd.DataFrame(columns)


# ---- the detector: what a total row may carry next to its sums ----
@pytest.mark.parametrize("columns,removed", [
    ({"产品": ["甲", "乙", "合计"], "产量": [100, 300, 400], "良品数": [90, 285, 375],
      "合格率": [0.90, 0.95, 0.9375]}, (2,)),
    ({"产品": ["甲", "乙", "合计"], "产量": [100, 300, 400], "合格率": ["90%", "95%", "93.75%"]}, (2,)),
    ({"产品": ["甲", "乙", "合计"], "数量": [10, 30, 40], "单价": [2.0, 3.0, 2.75], "金额": [20, 90, 110]}, (2,)),
    ({"产品": ["甲", "乙", "合计"], "数量": [10, 30, 40], "单价": [2.0, 3.0, None], "金额": [20, 90, 110]}, (2,)),
    ({"产品": ["甲", "乙", "合计"], "产量": [5, 7, 12], "累计产量": [5, 12, 12]}, (2,)),
    ({"产品": ["甲", "乙", "合计"], "产量": [5, 7, 12], "件数": [2, 3, None]}, (2,)),
    ({"班组": [1, 2, None], "产品": ["甲", "乙", "合计"], "产量": [5, 7, 12]}, (2,)),
    ({"产品": ["甲", "乙", "小计", "丙", "丁", "小计", "合计", "制表人：张三"],
      "产量": [5, 7, 12, 3, 4, 7, 19, None]}, (2, 5, 6)),
    ({"日期": ["2026-10-01"] * 3 + ["2026-10-02"] * 3, "产品": ["甲", "乙", "小计"] * 2,
      "产量": [100, 300, 400, 50, 150, 200], "合格率": [0.90, 0.95, 0.9375, 0.80, 0.90, 0.875]}, (2, 5)),
], ids=["pass-rate", "percent-text-rate", "average-price", "blank-price", "running-total", "blank-additive",
        "numeric-team-number", "grand-total-before-a-footer-row", "dated-subtotals-with-rate"])
def test_total_row_with_non_additive_readings_is_removed(columns, removed):
    result = summary_rows(_frame(columns))
    assert result.positions == removed
    assert not result.uncertain


@pytest.mark.parametrize("columns", [
    # an additive header must be the sum: 件数 3 lies between 2 and 3 but is not 5
    {"产品": ["甲", "乙", "合计"], "产量": [5, 7, 12], "件数": [2, 3, 3]},
    # a rate above every covered rate is no weighted mean of them
    {"产品": ["甲", "乙", "合计"], "产量": [100, 300, 400], "合格率": [0.90, 0.95, 0.99]},
    # a rate below every covered rate
    {"产品": ["甲", "乙", "合计"], "产量": [100, 300, 400], "合格率": [0.90, 0.95, 0.50]},
    # no column is the sum: a rate inside the range proves nothing on its own
    {"产品": ["甲", "乙", "合计"], "产量": [100, 300, 350], "合格率": [0.90, 0.95, 0.93]},
    # every cell of the row is blank
    {"产品": ["甲", "乙", "合计"], "产量": [100, 300, None], "合格率": [0.90, 0.95, None]},
    # 小计 closes its own block only: equal to the rest of the table, not to the rows above it
    {"产品": ["甲", "小计", "乙", "丙"], "产量": [3, 12, 4, 5]},
    # 合计 as a real category in the middle that reconciles with nothing
    {"口径": ["明细", "合计", "明细"], "产量": [5, 9, 7]},
    # a row marked as an average is never removed, even when it adds up
    {"产品": ["甲", "合计"], "计量方式": ["实测", "平均"], "产量": [5, 5], "合格率": [0.9, 0.9]},
], ids=["additive-in-range", "rate-above", "rate-below", "no-sum-column", "all-blank", "subtotal-not-grand",
        "category-in-the-middle", "average-marker"])
def test_unreconciled_row_stays_in_the_arithmetic_and_is_reported(columns):
    frame = _frame(columns)
    result = summary_rows(frame)
    assert not result.positions
    assert result.uncertain or frame.iloc[:, 1].eq("平均").any()


def test_detail_rows_whose_names_only_end_like_a_total_are_untouched():
    frame = _frame({"客户": ["A店", "Super Total", "C店"], "备注": ["正常", "与上月合计", None],
                    "产量": [10, 10, 3], "合格率": [0.9, 0.9, 0.9]})
    result = summary_rows(frame)
    assert not result.positions and not result.uncertain


def test_compute_entry_sums_and_averages_the_detail_rows_only():
    frame = pd.DataFrame(REPORT)
    assert execute_plan(frame, validate_plan(PLAN, frame)).rows == [[400]]
    mean = {"intent": "compute", "metrics": [{"func": "mean", "col": "合格率", "name": "合格率"}], "publish": "exact"}
    assert execute_plan(frame, validate_plan(mean, frame)).rows[0][0] == pytest.approx(0.925)


# ---- every compute entry, through the real JSON and SSE routes ----
@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_row_planner_route_does_not_double_the_total(monkeypatch, stream):
    answer, prompts, _ = await _route(monkeypatch, "这张表的产量数值是多少？", REPORT, PLAN,
                                      granted=True, stream=stream)
    assert prompts, "the row planner must run"
    assert "400.00" in answer and "800.00" not in answer and WARNING not in answer


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_fast_aggregate_route_does_not_double_the_total(monkeypatch, stream):
    answer, prompts, raw = await _route(monkeypatch, "产量合计多少？", REPORT, PLAN, granted=True, stream=stream)
    assert not prompts
    assert "400.00" in answer and "800.00" not in answer and WARNING not in raw


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_daily_planner_route_uses_the_detail_rows_of_each_day(monkeypatch, stream):
    rows = [{"日期": f"2026-10-0{day}", "产品": product, "产量kg": qty, "合格率": rate}
            for day, product, qty, rate in [(1, "甲", 100, 0.90), (1, "乙", 300, 0.95), (1, "小计", 400, 0.9375),
                                            (2, "甲", 250, 0.80), (2, "乙", 250, 0.90), (2, "小计", 500, 0.85)]]
    plan = {"intent": "compute", "daily": {"metric": "产量kg", "stat": ["max"], "bucket": "none", "filters": []}}
    answer, prompts, _ = await _route(monkeypatch, "哪天产量kg最高", rows, plan, granted=True, stream=stream)
    assert prompts, "the daily planner must run"
    assert "500.00 kg（2026-10-02）" in answer and "1,000.00" not in answer


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_rollup_route_shares_are_of_the_detail_total(monkeypatch, stream):
    rows = [{"产品ID": label, "产量": qty, "合格率": rate}
            for label, qty, rate in [("A01", 100, 0.90), ("B01", 300, 0.95), ("合计", 400, 0.9375)]]
    answer, prompts, raw = await _route(
        monkeypatch, "请按产品ID分组，列出各产品的产量合计及其占总产量的百分比。",
        rows, {"intent": "none"}, granted=True, stream=stream,
    )
    assert not prompts
    assert "25.00%" in answer and "75.00%" in answer and "50.00%" not in answer
    assert "37.50%" not in raw and "12.50%" not in raw  # 300 / 800 and 100 / 800: shares of a doubled total


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_overview_route_reports_the_detail_total(monkeypatch, stream):
    answer, _, _ = await _route(monkeypatch, "介绍一下这张表", REPORT, {"intent": "overview"},
                                granted=True, stream=stream)
    assert "产量：合计 400" in answer and "产量：合计 800" not in answer


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_route_keeps_and_reports_a_total_whose_rate_contradicts(monkeypatch, stream):
    rows = [dict(row) for row in REPORT]
    rows[2]["合格率"] = 0.99
    answer, _, raw = await _route(monkeypatch, "产量合计多少？", rows, PLAN, granted=True, stream=stream)
    assert "800.00" in answer and WARNING in raw


def test_100k_rows_with_rates_stay_linear():
    n = 100_000
    frame = pd.DataFrame({"产品": np.tile(["甲", "乙", "丙", "小计"], n // 4),
                          "产量": np.tile([100, 300, 600, 1000], n // 4),
                          "合格率": np.tile([0.90, 0.95, 0.80, 0.855], n // 4)})
    started = perf_counter()
    result = summary_rows(frame)
    elapsed = perf_counter() - started
    print(f"total-row detection with rates: {n:,} rows, {elapsed:.4f}s")
    assert len(result.positions) == n // 4 and not result.uncertain
    assert elapsed < 1.0
