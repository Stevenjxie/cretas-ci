"""Round 9 (M6): blank markers are missing values; refusals name the column and the reason."""
from unittest.mock import AsyncMock

import pytest

from tests import test_weimei_retest_r4 as wire
from tests.analysis_cache_fixtures import MemoryCache


def _fields(rows):
    return [(n, isinstance(rows[0][n], (int, float)), False, n == "日期") for n in rows[0]]


async def ask(monkeypatch, question, rows, plan, locale="zh-CN"):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    monkeypatch.setattr("tests.test_weimei_retest_r4.FACTORY", "F006")
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    plan = {"intent": "compute", "publish": "exact", **plan}
    events, done, prompts, _ = await wire.ask(monkeypatch, question, {71: (rows, _fields(rows))}, sheet_id="71",
                                              post=True, plans=[plan], answer="MODEL-PROSE", locale=locale)
    assert "MODEL-PROSE" not in done["answer"] and not prompts
    return done


def by_group(col, func="sum", **extra):
    return {"group_by": ["产品"], "metrics": [{"name": "合计", "func": func, "col": col}],
            "sort_by": "合计", "descending": True, **extra}


ROWS = [
    {"产品": "甲", "班组": "A", "产量kg": 10},
    {"产品": "甲", "班组": "B", "产量kg": "无"},
    {"产品": "乙", "班组": "A", "产量kg": 7},
    {"产品": "丙", "班组": "B", "产量kg": 3},
]


@pytest.mark.parametrize("mark", ["无", "-", "—", "/", "空"])
async def test_blank_mark_is_missing_grouped_total_answers_and_says_how_many(monkeypatch, mark):
    rows = [{**row, "产量kg": mark if row["产量kg"] == "无" else row["产量kg"]} for row in ROWS]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"))
    assert not done.get("incompleteReason") and done.get("computed", True)
    answer = done["answer"]
    assert "= 10.00 kg" in answer and "= 7.00 kg" in answer and "= 3.00 kg" in answer
    assert "1 格不可读未计入" in answer


async def test_average_and_top_n_with_a_blank_cell_are_answered(monkeypatch):
    mean = await ask(monkeypatch, "平均每条记录产量多少", ROWS,
                     {"metrics": [{"name": "平均", "func": "mean", "col": "产量kg"}]})
    assert "= 6.67 kg" in mean["answer"] and "1 格不可读未计入" in mean["answer"]
    top = await ask(monkeypatch, "产量最高的前2个产品", ROWS, by_group("产量kg", limit=2))
    assert "= 10.00 kg" in top["answer"] and "= 7.00 kg" in top["answer"] and "= 3.00 kg" not in top["answer"]


async def test_group_with_only_blank_cells_is_listed_as_no_data_not_refused(monkeypatch):
    rows = [{"产品": "甲", "产量kg": 10}, {"产品": "乙", "产量kg": "-"}, {"产品": "乙", "产量kg": "无"},
            {"产品": "丙", "产量kg": 4}]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"))
    answer = done["answer"]
    assert "= 10.00 kg" in answer and "= 4.00 kg" in answer
    assert "产品=乙 = 无数据" in answer and "2 格不可读未计入" in answer
    assert done.get("incompleteReason") is None


@pytest.mark.parametrize("locale,no_data,skipped", [
    ("en-US", "no data", "1 cells unreadable"), ("it-IT", "nessun dato", "1 celle illeggibili"),
])
async def test_missing_marks_wording_in_every_language(monkeypatch, locale, no_data, skipped):
    rows = [{"产品": "甲", "产量kg": 10}, {"产品": "乙", "产量kg": "-"}, {"产品": "丙", "产量kg": 4}]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"), locale=locale)
    assert no_data in done["answer"] and skipped in done["answer"]


async def test_unreadable_text_is_refused_with_the_column_the_cells_and_a_code(monkeypatch):
    rows = [{"产品": "甲", "产量kg": 10}, {"产品": "乙", "产量kg": "约五十"}, {"产品": "丙", "产量kg": "待定"}]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"))
    answer = done["answer"]
    assert done.get("incompleteReason") or "没有" in answer or "未能" in answer
    assert "「产量kg」" in answer and "2 格" in answer and "invalid_reading" in answer
    assert "= 10.00 kg" not in answer


async def test_header_unit_is_not_overridden_by_an_unrelated_unit_column(monkeypatch):
    rows = [{"产品": "甲", "单位": "kg", "产量kg": 5, "数量": 2},
            {"产品": "甲", "单位": "箱", "产量kg": 7, "数量": 3},
            {"产品": "乙", "单位": "kg", "产量kg": 4, "数量": 1}]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"))
    assert "= 12.00 kg" in done["answer"] and "= 4.00 kg" in done["answer"]
    assert not done.get("incompleteReason")


async def test_small_decimals_are_shown_with_the_places_the_data_carries(monkeypatch):
    rows = [{"产品": "甲", "合格率": 0.0032}, {"产品": "乙", "合格率": 0.0041}, {"产品": "丙", "合格率": 0.951}]
    mean = await ask(monkeypatch, "平均合格率", rows[:2], {"metrics": [{"name": "平均", "func": "mean", "col": "合格率"}]})
    assert "= 0.0037" in mean["answer"] and "= 0.00 " not in mean["answer"]
    low = await ask(monkeypatch, "合格率最低", rows[2:], {"metrics": [{"name": "最低", "func": "min", "col": "合格率"}]})
    assert "= 0.951" in low["answer"]


async def test_consistent_thousands_commas_are_read_as_before(monkeypatch):
    rows = [{"产品": "甲", "产量kg": "1,200"}, {"产品": "甲", "产量kg": "2,350"}, {"产品": "乙", "产量kg": "40"}]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"))
    assert "= 3,550.00 kg" in done["answer"] and "= 40.00 kg" in done["answer"]


async def test_mixed_notation_column_shows_no_figure_and_names_the_cells(monkeypatch):
    rows = [{"产品": "甲", "产量kg": 31}, {"产品": "乙", "产量kg": 43.2}, {"产品": "丙", "产量kg": "1,200"}]
    done = await ask(monkeypatch, "各产品产量分别是多少", rows, by_group("产量kg"))
    answer = done["answer"]
    assert "「产量kg」" in answer and "1 格表示不一致" in answer and "mixed_notation" in answer
    assert "1,200" not in answer and "43.20" not in answer


def test_overview_withholds_a_mixed_notation_column():
    import pandas as pd

    from smartbi.services.upload_overview import overview_upload_text

    text = overview_upload_text(pd.DataFrame([{"产量kg": 31}, {"产量kg": 43.2}, {"产量kg": "1,200"}]),
                                [{"original_name": "产量kg", "is_measure": True}], "zh-CN")
    assert "1 格表示不一致，不显示最大值和合计" in text and "合计 1" not in text


async def test_grouped_decimals_prove_the_comma_is_a_thousands_separator(monkeypatch):
    """Round 10: "1,234.50" / "56.80" / "2,000.00" is one consistent notation, not a conflict."""
    rows = [{"产品": "甲", "产量kg": "1,234.50"}, {"产品": "乙", "产量kg": "56.80"}, {"产品": "丙", "产量kg": "2,000.00"}]
    done = await ask(monkeypatch, "产量一共多少", rows,
                     {"metrics": [{"name": "合计", "func": "sum", "col": "产量kg"}]})
    assert "3,291.30" in done["answer"] and "表示不一致" not in done["answer"]
    # the same column with a bare "2,000" next to the decimals is still proven by "1,234.50"
    rows[2] = {"产品": "丙", "产量kg": "2,000"}
    done = await ask(monkeypatch, "产量一共多少", rows,
                     {"metrics": [{"name": "合计", "func": "sum", "col": "产量kg"}]})
    assert "3,291.30" in done["answer"]


def test_notation_conflict_counts_only_the_ambiguous_cells():
    import pandas as pd

    from smartbi.services.row_level_qa import _notation_conflicts

    def conflicts(values):
        series = pd.Series(values, dtype=object)
        return _notation_conflicts(series, pd.Series(True, index=series.index))

    assert conflicts(["1,234.50", "56.80", "2,000.00"]) == 0
    assert conflicts(["1,234.50", "56.80", "2,000"]) == 0
    assert conflicts(["1,200", "43.2"]) == 1
    assert conflicts(["1,200", "2,350", "40"]) == 0
    assert conflicts([31, 43.2, "1,200", "2,350"]) == 2


def test_overview_reads_a_consistent_grouped_decimal_column_as_before():
    import pandas as pd

    from smartbi.services.upload_overview import overview_upload_text

    text = overview_upload_text(pd.DataFrame([{"产量kg": "1,234.50"}, {"产量kg": "56.80"}, {"产量kg": "2,000.00"}]),
                                [{"original_name": "产量kg", "is_measure": True}], "zh-CN")
    assert "合计 3,291.3" in text and "表示不一致" not in text
