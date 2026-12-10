"""Numeric oracles for blank and zero cells in uploaded analysis records."""

from smartbi.services.analysis.department_analysis import DepartmentAnalysisService
from smartbi.services.analysis.region_analysis import RegionAnalysisService
from smartbi.services.analysis.sales_analysis import SalesAnalysisService


def test_sales_kpis_preserve_real_zero_and_do_not_count_missing_amounts():
    rows = [
        {"amount": 120, "date": "2026-01-01"},
        {"amount": 0, "date": "2026-02-01"},
        {"amount": None, "date": "2026-03-01"},
    ]
    service = SalesAnalysisService()
    result = service.get_sales_kpis(rows)["data"]
    assert result["total_sales"] == 120
    assert result["order_count"] == 2
    assert result["avg_order_value"] == 60
    assert result["daily_avg_sales"] == 60
    assert result["growth_rate"] is None
    assert service.get_sales_kpis(rows[:2])["data"]["growth_rate"] == -100


def test_sales_kpis_distinguish_order_count_from_orders_with_amounts():
    rows = [
        {"amount": 100, "order_id": "A"},
        {"amount": 20, "order_id": "A"},
        {"amount": 0, "order_id": "B"},
        {"amount": None, "order_id": "C"},
    ]
    result = SalesAnalysisService().get_sales_kpis(rows)["data"]
    assert result["order_count"] == 3
    assert result["avg_order_value"] == 60


def test_sales_distribution_uses_observed_amounts_for_average_and_share():
    rows = [
        {"region": "North", "amount": 150},
        {"region": "North", "amount": 0},
        {"region": "North", "amount": None},
        {"region": "South", "amount": None},
    ]
    result = SalesAnalysisService().get_region_distribution(rows)["data"]
    north, south = result["distribution"]
    assert (north["order_count"], north["avg_order_value"], north["percentage"]) == (2, 75, 100)
    assert (south["sales_amount"], south["avg_order_value"], south["percentage"]) == (None, None, None)


def test_region_growth_requires_observations_in_both_months():
    rows = [
        {"region": "North", "amount": 80, "date": "2026-02-01"},
        {"region": "North", "amount": None, "date": "2026-03-01"},
        {"region": "South", "amount": 25, "date": "2026-02-01"},
        {"region": "South", "amount": 0, "date": "2026-03-01"},
    ]
    result = RegionAnalysisService().get_region_ranking(rows, rank_by="growth")["data"]
    assert [(row["region"], row["growth_rate"]) for row in result["ranking"]] == [("South", -100)]


def test_department_efficiency_averages_only_recorded_headcounts():
    rows = [
        {"department": "A", "sales": 90, "headcount": 6},
        {"department": "A", "sales": 30, "headcount": None},
        {"department": "B", "sales": 0, "headcount": None},
    ]
    result = DepartmentAnalysisService().get_department_efficiency_matrix(rows)["data"]
    by_department = {row["department"]: row for row in result["matrix"]}
    assert by_department["A"]["headcount"] == 6
    assert by_department["A"]["sales"] == 120
    assert by_department["A"]["per_capita_sales"] == 20
    assert by_department["B"]["headcount"] is None
    assert by_department["B"]["sales"] == 0
    assert by_department["B"]["per_capita_sales"] is None


def test_department_completion_uses_only_paired_actual_and_target_values():
    rows = [
        {"department": "A", "target": 100, "actual": 80},
        {"department": "A", "target": 100, "actual": None},
        {"department": "A", "target": 100, "actual": 0},
        {"department": "B", "target": 100, "actual": None},
    ]
    result = DepartmentAnalysisService().get_department_completion_rates(rows)["data"]
    first, second = result["completion_rates"]
    assert (first["actual"], first["target"], first["completion_rate"], first["variance"]) == (80, 200, 40, -120)
    assert second["completion_rate"] is None and second["variance"] is None
    assert result["summary"]["overall_completion_rate"] == 40
