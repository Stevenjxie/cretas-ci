"""Round 10 items 5 and 6: total rows are verified on the original table;
the overview counts every kind of missing mark."""
import pandas as pd
import pytest

from smartbi.services.insights.chart_facts import is_summary_label
from smartbi.services.upload_overview import overview_upload_text
from tests.test_upload_r9_overview_permission import _route


@pytest.mark.parametrize("label", ["合计", "合计：", "合计:", "总 计", "本页小计", "本月合计", "小计", "总合计", "Total",
                                   "Grand Total", "grand total:", "Subtotale", "　合计　"])
def test_summary_labels_are_recognised_in_the_forms_people_write(label):
    assert is_summary_label(label)


@pytest.mark.parametrize("label", ["合计产品", "产品合计A", "totalizer", "", None, 12, "本页", "A01"])
def test_ordinary_labels_are_not_summary_labels(label):
    assert not is_summary_label(label)


def _table(label):
    return [{"序号": "1", "产品": "a", "产量": 5}, {"序号": "2", "产品": "b", "产量": 7},
            {"序号": label, "产品": None, "产量": 12}]


@pytest.mark.parametrize("label,expected", [("合计", 12), ("合计：", 24), ("总 计", 12), ("本页小计", 24)])
def test_overview_only_leaves_out_whole_cell_total_labels(label, expected):
    text = overview_upload_text(pd.DataFrame(_table(label)), None, "zh-CN")
    assert f"产量：合计 {expected}" in text
    assert ("1 行是合计/小计行" in text) == (expected == 12)


@pytest.mark.parametrize("granted", [True, False], ids=["granted", "restricted"])
@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("label,expected,maximum", [("合计", 12, 7), ("合计：", 24, 12),
                                                    ("总 计", 12, 7), ("本页小计", 24, 12)])
async def test_total_row_uses_the_same_rule_for_granted_and_restricted_callers(monkeypatch, label, expected, maximum,
                                                                            stream, granted):
    answer, _, _ = await _route(monkeypatch, "介绍一下这张表", _table(label), {"intent": "overview"},
                                granted=granted, stream=stream)
    assert f"产量：合计 {expected}" in answer and f"最大 {maximum}" in answer


async def test_restricted_total_row_in_a_column_that_the_projection_removes(monkeypatch):
    rows = [{"客户": "甲", "产品": "a", "产量": 5}, {"客户": "乙", "产品": "b", "产量": 7},
            {"客户": "合计", "产品": None, "产量": 12}]
    answer, _, _ = await _route(monkeypatch, "介绍一下这张表", rows, {"intent": "overview"}, granted=False, stream=False)
    assert "产量：合计 12" in answer and "合计 24" not in answer


# ---- item 6: blank marks are missing rows, and the overview says so ----
DASH = [{"产品": "a", "产量kg": 5}, {"产品": "b", "产量kg": "-"}, {"产品": "c", "产量kg": 0}]
MEASURE = [{"original_name": "产量kg", "is_measure": True}]


@pytest.mark.parametrize("mark", ["无", "-", "—", "/", "空"])
def test_blank_mark_in_a_registered_measure_is_counted_and_never_reported_as_no_missing(mark):
    rows = [{**row, "产量kg": mark if row["产量kg"] == "-" else row["产量kg"]} for row in DASH]
    text = overview_upload_text(pd.DataFrame(rows), MEASURE, "zh-CN")
    assert "合计 5 kg，最小 0 kg，最大 5 kg，1 格不可读未计入" in text
    assert "缺失行数：产量kg 1" in text and "各列均无缺失值" not in text


def test_blank_mark_in_an_unregistered_object_column_is_still_a_missing_row():
    text = overview_upload_text(pd.DataFrame(DASH), None, "zh-CN")
    assert "缺失行数：产量kg 1" in text and "各列均无缺失值" not in text


def test_blank_mark_in_a_text_column_is_counted():
    text = overview_upload_text(pd.DataFrame([{"班组": "A", "产量": 5}, {"班组": "无", "产量": 7}, {"班组": "-", "产量": 9}]),
                                None, "zh-CN")
    assert "缺失行数：班组 2" in text and "各列均无缺失值" not in text


@pytest.mark.parametrize("locale,expected", [
    ("en-US", ("1 cells unreadable, not counted", "Rows with missing values: 产量kg 1")),
    ("it-IT", ("1 celle illeggibili, non conteggiate", "Righe con valori mancanti: 产量kg 1")),
])
def test_blank_marks_are_reported_in_every_language(locale, expected):
    text = overview_upload_text(pd.DataFrame(DASH), MEASURE, locale)
    for part in expected:
        assert part in text, part
    assert "No column has missing values" not in text and "Nessuna colonna ha valori mancanti" not in text


def test_a_table_without_blank_marks_still_says_no_missing_values():
    rows = [{"产品": "a", "产量kg": 5}, {"产品": "b", "产量kg": 0}]
    text = overview_upload_text(pd.DataFrame(rows), MEASURE, "zh-CN")
    assert "各列均无缺失值" in text and "不可读" not in text


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_restricted_overview_counts_blank_marks_too(monkeypatch, stream):
    rows = [{"产品": "a", "产量": 5}, {"产品": "b", "产量": "-"}, {"产品": "无", "产量": 7}]
    answer, _, _ = await _route(monkeypatch, "介绍一下这张表", rows, {"intent": "overview"}, granted=False, stream=stream)
    assert "产量 1" in answer and "产品 1" in answer and "各列均无缺失值" not in answer
    assert "1 格不可读未计入" in answer
