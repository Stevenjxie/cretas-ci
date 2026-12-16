"""B531: a Blacklake issue line with a negative unit price makes its work order's cost unreliable.

Shape of the real 六膳门 rows (read-only probe 11-28): semi-finished material BCP2026100002
(叮咚牛肋条（真空包）) issued 100 包 into GD202610290006 with costUnitPrice -70.911485,
signedCostAmount +7091.1485 and moving average 0. The ETL stored the line as ``invalid_valuation``
while Blacklake's work-order material cost still summed it (-7091.1485).
"""
from contextlib import asynccontextmanager
from datetime import date, datetime, timezone
from decimal import Decimal
from unittest.mock import AsyncMock

import pandas as pd
import pytest

from smartbi import config
from smartbi.services import external_production
from smartbi.services.external_production import (
    ExternalCost, cost_entry_alerts, external_cost_payload, mark_unreliable_costs, negative_unit_price,
)
from smartbi.services.factory_charts import blacklake_cost

SNAP = datetime(2026, 11, 28, 0, 1, tzinfo=timezone.utc)
DAY = date(2026, 11, 26)
BAD_MATERIAL = ("BCP2026100002", "叮咚牛肋条（真空包）", "包")


def _order(code, product, material, total, unit_cost="2.5"):
    return {"work_order_code": code, "cost_date": DAY, "product_code": product, "product_name": "半成品",
            "output_unit": "KG", "output_qty": Decimal(40), "material_cost": Decimal(material),
            "labor_cost": Decimal(20), "total_cost": Decimal(total), "unit_cost": Decimal(unit_cost),
            "snapshot_collected_at": SNAP}


def _issue(line, order, qty, *, reported=None, moving=None, signed=None, source="reported", cost=None,
           material=("YL01", "牛腩", "KG")):
    code, name, unit = material
    return {"line_id": line, "issue_date": DAY, "work_order_code": order, "material_code": code,
            "material_name": name, "unit": unit, "quantity": Decimal(qty),
            "effective_unit_price": None if source == "invalid_valuation" else Decimal(reported or moving or 0),
            "issue_cost": cost, "price_source": source,
            "signed_cost_amount": None if signed is None else Decimal(signed),
            "cost_unit_price": None if reported is None else Decimal(reported),
            "moving_average_price": None if moving is None else Decimal(moving), "snapshot_collected_at": SNAP}


def _case():
    """GD-BAD: material BCP2026100002 issued at -70.911485; GD-OK: same product, normal price (negative control);
    GD-RET: a material return (signed stock increase) — also ``invalid_valuation`` but a legitimate credit."""
    orders = [_order("GD-BAD", "BCP2026110005", "-7091.1485", "-7071.1485", "-176.78"),
              _order("GD-OK", "BCP2026110005", "500", "520", "13"),
              _order("GD-RET", "BCP2026100003", "-30", "-10", "-0.25")]
    issues = [
        _issue("L-BAD", "GD-BAD", "100", reported="-70.911485", moving="0", signed="7091.1485",
               source="invalid_valuation", material=BAD_MATERIAL),
        _issue("L-BAD-2", "GD-BAD", "10", reported="10", signed="-100", cost=Decimal(100)),
        _issue("L-OK", "GD-OK", "50", reported="10", signed="-500", cost=Decimal(500)),
        _issue("L-RET", "GD-RET", "3", reported="10", signed="30", source="invalid_valuation"),
    ]
    return orders, issues


def test_negative_price_is_only_the_positive_quantity_negative_price_case():
    _, issues = _case()
    assert [negative_unit_price(row) for row in issues] == [Decimal("-70.911485"), None, None, None]
    # Fallback moving-average price below zero counts too; a zero quantity line does not.
    assert negative_unit_price(_issue("x", "o", "2", moving="-3", source="invalid_valuation")) == Decimal(-3)
    assert negative_unit_price(_issue("x", "o", "0", reported="-3", source="invalid_valuation")) is None


def test_work_order_cost_is_withheld_with_raw_values_kept():
    orders, issues = mark_unreliable_costs(*_case())
    bad, ok, ret = orders
    assert bad["cost_unreliable"] and bad["total_cost"] is None and bad["material_cost"] is None
    assert bad["unit_cost"] is None and bad["labor_cost"] is None
    assert bad["raw_total_cost"] == Decimal("-7071.1485") and bad["raw_material_cost"] == Decimal("-7091.1485")
    assert [line["line_id"] for line in bad["unreliable_lines"]] == ["L-BAD"]
    # Negative controls: a normal order and a material-return order keep their source cost.
    assert not ok["cost_unreliable"] and ok["total_cost"] == Decimal(520)
    assert not ret["cost_unreliable"] and ret["material_cost"] == Decimal(-30)


def test_payload_excludes_unreliable_order_from_every_sum_and_marks_it():
    payload = external_cost_payload(ExternalCost({"project_cost": SNAP, "production_issue": SNAP},
                                                 *mark_unreliable_costs(*_case())))
    summary = payload["summary"]
    assert summary["totalCost"] == Decimal(510)  # 520 + (-10); not 520 - 7071.1485 - 10
    assert summary["materialCost"] == Decimal(470)
    assert summary["costUnreliableOrders"] == 1 and summary["costMissingOrders"] == 0
    assert summary["unitCostMissingOrders"] == 0
    product = next(row for row in payload["products"] if row["productCode"] == "BCP2026110005")
    assert product["totalCost"] == Decimal(520) and product["costUnreliableOrders"] == 1
    day = payload["daily"][0]
    assert day["totalCost"] == Decimal(510) and day["costUnreliableOrders"] == 1
    row = next(item for item in payload["workOrders"] if item["workOrderCode"] == "GD-BAD")
    assert row["costUnreliable"] and row["totalCost"] is None and row["rawTotalCost"] == Decimal("-7071.1485")
    assert row["unreliableLines"] == [{"lineId": "L-BAD", "materialCode": "BCP2026100002", "materialName": "叮咚牛肋条（真空包）",
                                       "unit": "包", "quantity": Decimal(100), "unitPrice": Decimal("-70.911485")}]
    ok = next(item for item in payload["workOrders"] if item["workOrderCode"] == "GD-OK")
    assert not ok["costUnreliable"] and ok["unreliableLines"] == []
    issue = next(item for item in payload["materialIssues"] if item["lineId"] == "L-BAD")
    assert issue["negativeUnitPrice"] == Decimal("-70.911485")


def test_alert_names_work_order_line_and_value_only_for_the_entry_error():
    payload = external_cost_payload(ExternalCost({"project_cost": SNAP, "production_issue": SNAP},
                                                 *mark_unreliable_costs(*_case())))
    assert payload["alerts"] == [{
        "type": "negative_unit_price", "severity": "high", "lineId": "L-BAD", "issueDate": DAY,
        "workOrderCode": "GD-BAD", "materialCode": "BCP2026100002", "materialName": "叮咚牛肋条（真空包）", "unit": "包",
        "quantity": Decimal(100), "unitPrice": Decimal("-70.911485"),
    }]
    _, issues = _case()
    healthy = [row for row in issues if row["line_id"] != "L-BAD"]
    assert cost_entry_alerts(healthy) == []


def test_permission_denied_payload_carries_no_alert():
    data = ExternalCost({"project_cost": SNAP}, *mark_unreliable_costs(*_case()))
    assert external_cost_payload(data, permission_message="无权")["alerts"] == []
    assert "excludedTotalCost" not in str(external_cost_payload(data, permission_message="denied"))


def test_excluded_amount_and_chart_disclosure():
    orders, issues = mark_unreliable_costs(*_case())
    payload = external_cost_payload(ExternalCost({"project_cost": SNAP}, orders, issues))
    assert payload["summary"]["excludedTotalCost"] == Decimal("-7071.1485")
    charts, _ = blacklake_cost.build(blacklake_cost.dataset_for(orders, SNAP))
    for chart, amount in zip(charts[:3], ("-7,071.15", "-7,091.15", "20.00"), strict=True):
        note = chart["findings"]["limitations"][-1]
        assert "剔除 1 张工单" in note and "数量为正" in note and "单价为负" in note and amount in note


@pytest.mark.parametrize("other,expected", [("1", True), ("1.99", False), ("2.02", True), (None, None)])
def test_component_mismatch_preserves_source(other, expected):
    row = _order("OK", "P", "500", "522")
    row["other_cost"] = Decimal(other) if other else None
    orders, issues = mark_unreliable_costs([row], [])
    payload = external_cost_payload(ExternalCost({"project_cost": SNAP}, orders, issues))
    assert payload["workOrders"][0]["componentMismatch"] is expected
    assert payload["summary"]["totalCost"] == 522
    assert orders[0]["other_cost"] == row["other_cost"]


def test_chart_planner_reads_the_withheld_cost():
    """The AI chart planner (blacklake_cost) sees the same None cost: no -7071.1485 in its trend."""
    orders, _ = mark_unreliable_costs(*_case())
    candidates, _ = blacklake_cost.build(blacklake_cost.dataset_for(orders, SNAP))
    frame = blacklake_cost.dataset_for(orders, SNAP).frame
    assert pd.isna(frame.loc[frame["产品编码"] == "BCP2026110005", "总成本"]).any()
    values = [point for candidate in candidates for point in str(candidate)]
    assert "-7071.1485" not in "".join(values)


@pytest.mark.asyncio
async def test_load_external_cost_applies_the_marking(monkeypatch):
    """Wiring: the one loader every exit uses returns withheld cost, not Blacklake's raw sum."""
    orders, issues = _case()

    class Conn:
        async def execute(self, *_):
            return None

        async def fetchval(self, *_):
            return None

        async def fetch(self, sql, *_):
            if "external_cost_snapshot_state" in sql:
                return [{"dataset": "project_cost", "snapshot_collected_at": SNAP},
                        {"dataset": "production_issue", "snapshot_collected_at": SNAP}]
            if "fact_external_work_order_cost" in sql:
                return orders
            if "fact_external_work_order_process_cost" in sql:
                return []
            assert "cost_unit_price" in sql and "moving_average_price" in sql
            return issues

        def transaction(self, **_):
            @asynccontextmanager
            async def tx():
                yield
            return tx()

    class Pool:
        @asynccontextmanager
        async def acquire(self):
            yield Conn()

    monkeypatch.setattr(external_production, "has_configured_blacklake", AsyncMock(return_value=True))
    monkeypatch.setattr(config, "get_pg_pool", AsyncMock(return_value=Pool()))
    data = await external_production.load_external_cost("F-LSM", DAY, DAY, configured_source=True)
    bad = next(row for row in data.work_orders if row["work_order_code"] == "GD-BAD")
    assert bad["cost_unreliable"] and bad["total_cost"] is None
    assert external_cost_payload(data)["summary"]["totalCost"] == Decimal(510)
