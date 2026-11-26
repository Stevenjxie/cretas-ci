"""Whole-upload totals through the public ask routes and the compute entry point."""

from time import perf_counter

import numpy as np
import pandas as pd
import pytest

from smartbi.services.row_level_qa import execute_plan, validate_plan
from smartbi.services.upload_summary_rows import summary_rows
from tests.test_upload_r9_overview_permission import _route


PLAN = {"intent": "compute", "metrics": [{"func": "sum", "col": "产量", "name": "产量"}], "publish": "exact"}
ROWS = [{"产品": label, "产量": qty} for label, qty in [("甲", 5), ("乙", 7), (" Ｔｏ ｔａｌ　", 12)]]
WARNING = "表里可能有合计行，未剔除"


def test_compute_uses_detail_rows():
    frame = pd.DataFrame(ROWS, index=[1, 1, 4])
    result = execute_plan(frame, validate_plan(PLAN, frame))
    assert result.rows == [[12]]


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_legacy_row_planner_uses_detail_rows(monkeypatch, stream):
    answer, prompts, _ = await _route(
        monkeypatch, "这张表的产量数值是多少？", ROWS, PLAN, granted=True, stream=stream,
    )
    assert prompts, "the row planner must run"
    assert "12.00" in answer and "24.00" not in answer


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_daily_planner_excludes_the_closed_day_subtotal(monkeypatch, stream):
    rows = [{"日期": f"2026-10-0{day}", "产品": product, "产量kg": value}
            for day, product, value in [(1, "甲", 10), (1, "乙", 20), (1, "合 计", 30), (2, "甲", 40)]]
    plan = {"intent": "compute", "daily": {"metric": "产量kg", "stat": ["max"], "bucket": "none", "filters": []}}
    answer, prompts, _ = await _route(monkeypatch, "哪天产量kg最高", rows, plan, granted=True, stream=stream)
    assert prompts, "the daily planner must run"
    assert "40.00 kg（2026-10-02）" in answer and "60.00" not in answer


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_rollup_excludes_the_reported_total_without_planning(monkeypatch, stream):
    rows = [{"产品ID": label, "产量": qty} for label, qty in [("A01", 5), ("B01", 7), ("Ｔｏｔａｌ", 12)]]
    answer, prompts, raw = await _route(
        monkeypatch, "请按产品ID分组，列出各产品的产量合计及其占总产量的百分比。",
        rows, {"intent": "none"}, granted=True, stream=stream,
    )
    assert not prompts
    assert "41.67%" in answer and "58.33%" in answer
    assert "Ｔｏｔａｌ" not in raw


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_fast_aggregate_keeps_a_total_that_fails_the_second_column(monkeypatch, stream):
    rows = [{"产品": label, "产量": qty, "件数": pieces}
            for label, qty, pieces in [("甲", 5, 2), ("乙", 7, 3), ("合计", 12, 6)]]
    answer, prompts, raw = await _route(monkeypatch, "产量合计多少？", rows, PLAN, granted=True, stream=stream)
    assert not prompts
    assert "24.00" in answer and WARNING in answer and WARNING in raw


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_product_sales_share_uses_the_verified_detail_total(monkeypatch, stream):
    rows = [{"产品": label, "销售额": amount} for label, amount in [("甲", 100), ("乙", 300), ("合计", 400)]]
    answer, prompts, raw = await _route(monkeypatch, "各产品销售额占比", rows, {"intent": "none"},
                                        granted=True, stream=stream)
    assert not prompts
    assert "乙占 75.0%" in answer and "甲占 25.0%" in answer
    assert "series" in raw


@pytest.mark.parametrize("rows,expected", [
    ([{"产品": "甲", "备注": "正常", "产量": 5}, {"产品": "乙", "备注": "与上月合计", "产量": 5}], 10),
    ([{"客户": "A店", "产量": 5}, {"客户": "Super Total", "产量": 5}], 10),
    ([{"产品": "甲", "产量": 5}, {"产品": None, "产量": 5}], 10),
    ([{"产品": "甲", "计量方式": "实测", "产量": 5}, {"产品": "乙", "计量方式": "平均", "产量": 5}], 10),
    ([{"产品": "合计", "产量": 9}], 9),
], ids=["remark-suffix", "customer-suffix", "blank-label", "average-mode", "summary-only"])
async def test_legacy_row_planner_preserves_main_results(monkeypatch, rows, expected):
    answer, prompts, _ = await _route(
        monkeypatch, "这张表的产量数值是多少？", rows, PLAN, granted=True, stream=False,
    )
    assert prompts
    assert f"{expected:.2f}" in answer


@pytest.mark.parametrize("marker", ["平均", "均值", "小结"])
def test_average_or_section_note_vetoes_even_an_arithmetic_match(marker):
    frame = pd.DataFrame({"产品": ["甲", "合计"], "计量方式": ["实测", marker], "产量": [5, 5]})
    assert not summary_rows(frame).positions


def test_subtotals_and_grand_total_use_their_own_coverage_and_tolerance():
    frame = pd.DataFrame({
        "产品": ["总计", "甲", "乙", "小计", "丙", "丁", "小计"],
        "产量": [19.008, 5, 7, 12.009, 3, 4, 7],
        "件数": [19_000_010, 5_000_000, 7_000_000, 12_000_010, 3_000_000, 4_000_000, 7_000_000],
    })
    result = summary_rows(frame)
    assert result.positions == (0, 3, 6)
    assert not result.uncertain


def test_interleaved_subtotal_only_reconciles_against_its_date():
    frame = pd.DataFrame({
        "日期": ["2026/11/03", "2026-11-09", "2026-11-03T08:15:03Z", "2026-11-03", "2026-11-09"],
        "产品": ["甲", "乙", "丙", "Subtotal", "Subtotal"],
        "产量": [2, 3, 5, 7, 10],
    })
    result = summary_rows(frame)
    assert result.positions == (3,)
    assert result.uncertain


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_overview_does_not_publish_phone_extrema(monkeypatch, stream):
    rows = [dict(row, 手机号=phone) for row, phone in zip(ROWS, [13812345678, 13912345678, None])]
    answer, _, _ = await _route(monkeypatch, "介绍一下这张表", rows, {"intent": "overview"},
                                granted=True, stream=stream)
    assert "产量：合计 12" in answer and "产量：合计 24" not in answer
    assert "13812345678" not in answer.replace(",", "") and "13912345678" not in answer.replace(",", "")


def test_100k_rows_with_many_subtotals_in_under_one_second():
    n = 100_000
    labels = np.tile(["客户 Total", "甲", "乙", "小计"], n // 4)
    frame = pd.DataFrame({"产品": labels, "备注": [None] * n,
                          "产量": np.tile([5, 2, 3, 10], n // 4), "件数": np.tile([2, 4, 6, 12], n // 4)})
    started = perf_counter()
    result = summary_rows(frame)
    elapsed = perf_counter() - started
    print(f"total-row detection: {n:,} rows, {elapsed:.4f}s")
    assert len(result.positions) == n // 4 and not result.uncertain
    assert elapsed < 1.0
