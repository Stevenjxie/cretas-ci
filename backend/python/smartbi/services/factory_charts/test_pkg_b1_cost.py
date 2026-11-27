from decimal import Decimal as D

from .configured_blacklake_ask import _cost_answer


def test_november_snapshot_cost_includes_reversal():
    # Aggregates read from LIUSHANMEN's November snapshot; split to exercise a reversal.
    rows = [
        dict(output_unit="KG", output_qty=D("94779.957"), total_cost=D("2308227.105820"), material_cost=D("1")),
        dict(output_unit="包", output_qty=D("38173"), total_cost=D("2192983.530086"), material_cost=D("1")),
        dict(output_unit="包", output_qty=D("0"), total_cost=D("-1000"), material_cost=D("-1000")),
        dict(output_unit="盒", output_qty=D("175138"), total_cost=D("1675848.734335"), material_cost=D("1")),
    ]
    answer = _cost_answer(rows, "11 月出品单位成本", lambda zh, en, it: zh)
    assert "24.3535 元/KG" in answer
    assert "57.4224 元/包" in answer
    assert "9.5687 元/盒" in answer
    assert "含 1 张黑湖冲销工单" in answer


def test_missing_cost_is_not_reported_as_complete():
    rows = [dict(output_unit="KG", output_qty=D("1"), total_cost=None, material_cost=None)]
    assert "无法完整计算" in _cost_answer(rows, "单位成本", lambda zh, en, it: zh)
