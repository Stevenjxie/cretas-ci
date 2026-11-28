"""Blacklake per-process labor: cent rounding, remainder placement and missing hours (no database)."""
from decimal import Decimal

from smartbi.gold.external_cost_etl import (
    allocate_process_labor, labor_target, process_duration, process_labor_rows,
)

D = Decimal


def _row(detail, order, process, amount, duration=None):
    return {"detailId": detail, "costDate": "2026-11-18", "workOrderCode": order, "processName": process,
            "laborAmount": amount, "durationSeconds": duration}


def test_three_processes_not_divisible_sum_exactly_to_work_order_labor():
    # 10.00 split three ways: each rounds to 3.33 (9.99); the 0.01 goes to the last process.
    amounts = [D("10") / 3, D("10") / 3, D("10") / 3]
    allocated = allocate_process_labor(amounts, D("10.00"))
    assert allocated == [D("3.33"), D("3.33"), D("3.34")]
    assert sum(allocated) == D("10.00")


def test_half_cent_details_round_up_and_last_process_absorbs_the_overshoot():
    allocated = allocate_process_labor([D("3.335"), D("3.335"), D("3.33")], D("10.00"))
    assert allocated == [D("3.34"), D("3.34"), D("3.32")]
    assert sum(allocated) == D("10.00")


def test_target_is_work_order_labor_only_when_details_reconcile():
    assert labor_target(D("10.004"), D("10.00")) == D("10.00")
    assert labor_target(D("10.006"), D("10.00")) == D("10.00")
    # Off by more than the tolerance: processes keep their own total; the page reports the mismatch.
    assert labor_target(D("10.50"), D("10.00")) == D("10.50")
    assert labor_target(D("7.125"), None) == D("7.13")


def test_zero_or_missing_duration_is_unknown_not_zero():
    assert process_duration([D("0")]) is None
    assert process_duration([None]) is None
    assert process_duration([D("3600"), D("0")]) is None
    assert process_duration([D("3600"), None]) is None
    assert process_duration([D("3600"), D("1800")]) == D("5400")


def test_rows_group_by_work_order_and_process_in_snapshot_order():
    payload = [
        _row("9", "WO1", "烟熏", D("10") / 3, "5400"),
        _row("12", "WO1", "腌制", D("10") / 3, "0"),
        _row("13", "WO1", "包装", D("10") / 6, None),
        _row("14", "WO1", "包装", D("10") / 6, "60"),
        _row("20", "WO2", "腌制", "5.555", "120"),
    ]
    rows = process_labor_rows(payload, {"WO1": D("10.00"), "WO2": D("5.56")})
    by_key = {(code, name): (seq, labor, duration, count)
              for code, name, seq, labor, _source, duration, count in rows}
    assert by_key == {
        ("WO1", "烟熏"): (1, D("3.33"), D("5400"), 1),
        ("WO1", "腌制"): (2, D("3.33"), None, 1),
        ("WO1", "包装"): (3, D("3.34"), None, 2),
        ("WO2", "腌制"): (1, D("5.56"), D("120"), 1),
    }
    for order, labor in (("WO1", D("10.00")), ("WO2", D("5.56"))):
        assert sum(row[3] for row in rows if row[0] == order) == labor
