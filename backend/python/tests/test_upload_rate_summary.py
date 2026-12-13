import pytest

from smartbi.api.insight import compute_quick_summary


def rate_summary(pairs, stem="计划品项"):
    rows = [{"原表" + stem + "数": plan, "已产出" + stem + "数": made,
             "计划外生产品项数": 3, stem + "达成率": round(made / plan, 4) if plan else None}
            for plan, made in pairs]
    return compute_quick_summary(rows)["columns"][-1]


@pytest.mark.parametrize("pairs", [
    [(12, 9), (32, 22), (0, 0), (16, 13), (15, 11)],
    [(12, 9), (6, 4), (6, 5), (6, 4), (6, 4), (7, 4), (1, 1), (0, 9), (None, 7), (16, 13), (15, 11)],
])
def test_weight_counts(pairs):
    col = rate_summary(pairs)
    assert col["sum"] is None
    assert col["aggStrategy"] == "ratio"
    assert col["ratio"] == pytest.approx(55 / 75)


def test_other_count_headers():
    assert rate_summary([(9, 6), (1, 1)], "计划批次")["ratio"] == pytest.approx(.7)


def test_no_valid_denominator():
    col = rate_summary([(0, 5), (None, 1)])
    assert col["ratio"] is None and "分母" in col["ratioReason"]


def test_formula_and_unrelated_rate():
    rows = [{"合格数": 3, "总数": 4, "合格率(合格数/总数)": .75, "增长率": .3}]
    formula, unrelated = compute_quick_summary(rows)["columns"][-2:]
    assert formula["ratio"] == .75
    assert unrelated["sum"] is None and unrelated["ratio"] is None


def test_restricted_cache_masks_the_new_statistic():
    from smartbi.services.dashboard_price_projection import restrict_summary

    summary = {"columns": [rate_summary([(1, 1)])]}
    projected = restrict_summary(summary)["columns"][0]
    assert projected["masked"] and projected.get("ratio") is None
