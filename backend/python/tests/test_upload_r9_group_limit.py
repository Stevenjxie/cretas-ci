"""Round 9 (M2): a result cut for display says so, gives the total of every group, and chart = text."""
import re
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
    _, done, prompts, _ = await wire.ask(monkeypatch, question, {71: (rows, _fields(rows))}, sheet_id="71",
                                         post=True, plans=[plan], answer="MODEL-PROSE", locale=locale)
    assert not prompts and "MODEL-PROSE" not in done["answer"]
    return done


def grouped(group, **extra):
    return {"group_by": [group], "metrics": [{"name": "合计", "func": "sum", "col": "产量"}],
            "sort_by": "合计", "descending": True, **extra}


PRODUCTS = [{"产品": f"产品{i:02}", "产量": 10 * i + 1} for i in range(1, 16)]   # 15 groups, 1 row each
PRODUCTS_TOTAL = sum(row["产量"] for row in PRODUCTS)                              # 1215


def chart_labels(done):
    option = done["charts"][0]["option"]
    axis = option.get("xAxis") or option.get("yAxis")
    axis = axis[0] if isinstance(axis, list) else axis
    return list(axis["data"])


def body_labels(done):
    return re.findall(r"产品=(\S+) =", done["answer"])


async def test_fifteen_groups_says_fifteen_shows_ten_and_totals_all(monkeypatch):
    done = await ask(monkeypatch, "各产品产量分别是多少", PRODUCTS, grouped("产品"))
    answer = done["answer"]
    assert "共 15 组，按合计「产量」降序展示前 10 组。" in answer
    # Round 10: no total of the groups that were left out, and no number in the note at all.
    assert "组合计" not in answer and f"{PRODUCTS_TOTAL:,.2f}" not in answer and "1,215" not in answer
    assert answer.splitlines()[-1].count("=") == 0 and not re.search(r"\d\.\d\d", answer.splitlines()[-1])
    assert len(body_labels(done)) == 10
    assert sorted(chart_labels(done)) == sorted(body_labels(done)), "chart and text must show the same groups"


async def test_explicit_top_n_says_how_it_was_cut(monkeypatch):
    done = await ask(monkeypatch, "产量最高的前3个产品", PRODUCTS, grouped("产品", limit=3))
    assert "共 15 组" in done["answer"] and "展示前 3 组" in done["answer"] and "降序" in done["answer"]
    assert len(body_labels(done)) == 3 and body_labels(done)[0] == "产品15"


async def test_complete_ranking_names_its_group_count_and_order(monkeypatch):
    rows = [
        {"产品": "A", "产量": 5},
        {"产品": "A", "产量": 9},
        {"产品": "B", "产量": 10},
        {"产品": "C", "产量": 20},
    ]
    done = await ask(monkeypatch, "各产品按产量从高到低排列", rows, grouped("产品"))

    assert "排序范围共 3 组，按合计「产量」降序。" in done["answer"]
    assert body_labels(done) == ["C", "A", "B"]
    assert chart_labels(done) == ["C", "A", "B"]


DAYS = [{"日期": f"2026-{10 + (i // 31):02}-{i % 31 + 1:02}", "产量": 100 - i} for i in range(40)]   # 40 days, falling


def unsorted_plan(group):
    return {"group_by": [group], "metrics": [{"name": "合计", "func": "sum", "col": "产量"}]}


async def test_trend_without_a_requested_order_shows_the_latest_31_points_oldest_first(monkeypatch):
    done = await ask(monkeypatch, "最近产量趋势如何", DAYS, unsorted_plan("日期"))
    answer = done["answer"]
    labels = re.findall(r"日期=(\S+) =", answer)
    assert len(labels) == 31 and labels == sorted(labels), "time order, not value order"
    assert labels[0] == "2026-10-10" and labels[-1] == "2026-11-09", "the latest 31, not the earliest 31"
    assert "共 40 组，按时间顺序展示最近 31 组。" in answer
    assert chart_labels(done) == labels


async def test_planner_date_sort_descending_is_followed_and_the_direction_is_written(monkeypatch):
    done = await ask(monkeypatch, "最近的产量按天看", DAYS, grouped("日期", sort_by="日期", descending=True))
    answer = done["answer"]
    labels = re.findall(r"日期=(\S+) =", answer)
    assert len(labels) == 31 and labels == sorted(labels, reverse=True)
    assert labels[0] == "2026-11-09" and "共 40 组，按「日期」降序展示前 31 组。" in answer


async def test_planner_date_sort_ascending_is_followed_and_the_direction_is_written(monkeypatch):
    done = await ask(monkeypatch, "按日期列出产量", DAYS, grouped("日期", sort_by="日期", descending=False))
    labels = re.findall(r"日期=(\S+) =", done["answer"])
    assert len(labels) == 31 and labels[0] == "2026-10-01" and labels == sorted(labels)
    assert "按「日期」升序展示前 31 组。" in done["answer"] and "时间顺序" not in done["answer"]


async def test_dates_are_compared_as_dates_not_as_text(monkeypatch):
    rows = [{"日期": f"2026-{m}-1", "产量": 10 + m} for m in range(1, 10)] + [{"日期": "2026-10-1", "产量": 1}]
    rows += [{"日期": f"2027-1-{d}", "产量": 50 + d} for d in range(1, 31)]
    done = await ask(monkeypatch, "最近的产量按天看", rows, grouped("日期", sort_by="日期", descending=True, limit=3))
    labels = re.findall(r"日期=(\S+) =", done["answer"])
    assert labels == ["2027-1-30", "2027-1-29", "2027-1-28"]


async def test_an_unreadable_date_means_no_time_order_and_no_claim_of_one(monkeypatch):
    rows = [{"日期": f"{m}月{d}日", "产量": 100 + m * 30 + d} for m in (9, 8) for d in range(1, 21)]
    done = await ask(monkeypatch, "按日产量", rows, unsorted_plan("日期"))
    assert "时间顺序" not in done["answer"] and "共 40 组，按合计「产量」降序展示前 10 组。" in done["answer"]
    rows = [{"日期": f"2026-10-{d:02}", "产量": d} for d in range(1, 40) if d < 32] + [{"日期": "待定", "产量": 999}]
    done = await ask(monkeypatch, "按日产量", rows, grouped("日期", sort_by="日期", descending=True))
    assert "时间顺序" not in done["answer"]


async def test_short_trend_is_complete_and_has_no_cut_note(monkeypatch):
    done = await ask(monkeypatch, "最近产量趋势如何", DAYS[:12], grouped("日期", sort_by="日期", descending=False))
    labels = re.findall(r"日期=(\S+) =", done["answer"])
    assert len(labels) == 12 and labels == sorted(labels) and "展示前" not in done["answer"]


async def test_dates_ranked_by_value_stay_in_value_order_not_time_order(monkeypatch):
    days = [{"日期": f"2026-10-{i + 1:02}" if i < 31 else f"2026-11-{i - 30:02}", "产量": 10 + i} for i in range(40)]
    done = await ask(monkeypatch, "产量最高的日期排名", days, grouped("日期"))   # sort_by the metric, descending
    labels = re.findall(r"日期=(\S+) =", done["answer"])
    assert labels[0] == "2026-11-09" and labels == sorted(labels, reverse=True)[:len(labels)]


async def test_ranked_dates_with_ties_show_the_extreme_days_not_the_first_31(monkeypatch):
    # "which day was the peak, list all ties": 40 days, the peak (500) is reached on days 35 and 38.
    days = [{"日期": f"2026-10-{i + 1:02}" if i < 31 else f"2026-11-{i - 30:02}", "产量": 500 if i in (34, 37) else 10 + i}
            for i in range(40)]
    done = await ask(monkeypatch, "哪天产量最高，并列都列", days, grouped("日期", include_ties=True))
    labels = re.findall(r"日期=(\S+) =", done["answer"])
    assert sorted(labels[:2]) == ["2026-11-04", "2026-11-07"] and "500.00" in done["answer"]


async def test_detail_rows_say_how_many_matched_and_how_many_are_shown(monkeypatch):
    rows = [{"编号": f"R{i:03}", "产量": i} for i in range(120)]
    done = await ask(monkeypatch, "列出产量记录", rows, {"sort_by": "产量", "descending": True, "limit": 5})
    assert "命中 120 行，展示前 5 行" in done["answer"]


@pytest.mark.parametrize("locale,expected", [
    ("en-US", ("15 groups in total; showing the first 10 by Total “产量” descending.",)),
    ("it-IT", ("15 gruppi in totale; mostrati i primi 10 per Totale «产量» decrescente.",)),
])
async def test_cut_note_in_every_language(monkeypatch, locale, expected):
    done = await ask(monkeypatch, "per prodotto", PRODUCTS, grouped("产品"), locale=locale)
    for part in expected:
        assert part in done["answer"], part
    assert "total of all" not in done["answer"] and "totale di tutti" not in done["answer"]
