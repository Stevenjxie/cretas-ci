"""Round 10 item 1: a caller without price access keeps only whole-cell shapes that are not amounts."""
import re

import pandas as pd
import pytest

from tests.test_upload_r9_overview_permission import _route

# Texts that carry an amount in some form (review p2.py c-section list plus the four review sentences
# and currency-prefixed codes). Every one must be removed from both a dimension and a measure column.
AMOUNT_CELLS = [
    "进价 1,200", "1200/吨", "欠款1200", "12,000.00 (含税)", "RMB1200", "CNY1200", "USD1200", "￥1200", "P1200",
    "P-88", "鸡胸10元装", "特价88", "促销88", "88/kg", "售88", "成本 35", "35成本", "88 CNY", "USD88", "88块",
    "8.8万", "八十八元", "捌拾捌圆", "¥88", "￥ 88", "单价：88", "88/件", "88每公斤", "@88", "价88", "报价88",
    "1.2k", "88円", "€88", "88 euro", "毛利12000", "收入1万2", "38/斤", "1200 per ton", "应收1200", "1200整",
    "人民币1200", "$12", "12刀", "CNY 一百", "实付1200", "折后1200", "1200(不含税)", "促销装88", "一千二",
    "1200-1500", "RMB 1200", "欠款 1,200.50",
]


def _project(rows):
    from smartbi.api.chat import _restricted_upload_frame

    return _restricted_upload_frame(pd.DataFrame(rows))


@pytest.mark.parametrize("cell", AMOUNT_CELLS)
def test_amount_text_is_removed_from_dimension_and_measure_columns(cell):
    projected = _project([{"产品": cell, "产量": 10}, {"产品": "B01", "产量": cell}])
    assert pd.isna(projected.loc[0, "产品"]) and pd.isna(projected.loc[1, "产量"]), cell
    assert projected.attrs["restricted_cells"] == {"产品": 1, "产量": 1}, cell
    assert cell not in projected.to_json(force_ascii=False)


@pytest.mark.parametrize("cell", ["B01", "500g", "2026-08-01", "8月1日", "A-02"])
def test_non_amount_dimension_shapes_stay(cell):
    projected = _project([{"产品": cell, "产量": 10}])
    assert projected.loc[0, "产品"] == cell and projected.attrs["restricted_cells"] == {}


@pytest.mark.parametrize("cell", ["1,200", "88.5", "500g", "3小时", "12 kg"])
def test_measure_column_keeps_whole_number_or_number_with_physical_unit(cell):
    projected = _project([{"产品": "B01", "产量": cell}])
    assert projected.loc[0, "产量"] == cell and projected.attrs["restricted_cells"] == {}


@pytest.mark.parametrize("cell", ["1,200", "88.5", "1200"])
def test_plain_numbers_in_a_dimension_column_are_removed(cell):
    projected = _project([{"产品": cell, "产量": 10}])
    assert pd.isna(projected.loc[0, "产品"]) and projected.attrs["restricted_cells"] == {"产品": 1}


# No currency word or symbol anywhere: the exit check cannot catch these, only the projection can.
ROWS = [
    {"日期": "2026-10-01", "产品": "进价 1,200", "产量": 10},
    {"日期": "2026-10-02", "产品": "欠款1200", "产量": 20},
    {"日期": "2026-10-03", "产品": "1200/吨", "产量": 30},
    {"日期": "2026-10-04", "产品": "12,000.00 (含税)", "产量": 40},
    {"日期": "2026-10-05", "产品": "B01", "产量": 50},
]
LEAKS = ("1,200", "1200", "12,000", "含税", "进价", "欠款")


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("plan", [
    {"intent": "overview"},
    {"intent": "compute", "publish": "exact", "group_by": ["产品"],
     "metrics": [{"func": "count", "col": "产量", "name": "n"}]},
    {"intent": "compute", "publish": "exact", "metrics": [{"func": "sum", "col": "产量", "name": "s"}]},
    {"intent": "compute", "publish": "exact", "filters": [{"col": "日期", "op": ">=", "value": "2026-10-01"}]},
], ids=["overview", "group", "total", "detail"])
async def test_amount_text_reaches_neither_the_answer_nor_the_planner_prompt(monkeypatch, stream, plan):
    answer, seen, raw = await _route(monkeypatch, "介绍一下这些数据", ROWS, plan, granted=False, stream=stream)
    for leak in LEAKS:
        assert leak not in answer, leak
        assert all(leak not in prompt for prompt in seen), leak
        assert leak not in raw, leak
    assert not re.search(r"\b1200\b", raw)


# ---- a measure column that lost a cell to the permission projection gives no total, range or ranking ----
def _lost_cell_rows():
    return [{"产品": "a", "产量": 10}, {"产品": "b", "产量": "1200/吨"}, {"产品": "c", "产量": 30}]


def test_overview_of_the_projection_gives_no_figure_for_a_measure_column_that_lost_a_cell():
    from smartbi.services.upload_overview import overview_upload_text

    projected = _project(_lost_cell_rows())
    assert projected.attrs["restricted_cells"] == {"产量": 1}
    text = overview_upload_text(projected, None, "zh-CN")
    assert "- 产量：1 格因权限未计入，不给合计" in text
    assert "合计 40" not in text and "最小" not in text and "最大" not in text and "1200" not in text


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_restricted_route_gives_no_total_for_a_measure_column_that_lost_a_cell(monkeypatch, stream):
    answer, _, raw = await _route(monkeypatch, "介绍一下这张表", _lost_cell_rows(), {"intent": "overview"},
                                  granted=False, stream=stream)
    assert "产量：1 格因权限未计入，不给合计" in answer
    assert "合计 40" not in answer and "合计 10" not in answer and "1200" not in raw
