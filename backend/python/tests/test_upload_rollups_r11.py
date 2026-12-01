"""Whole-upload answer, blocks and ECharts agreement through the public SSE route."""
from decimal import Decimal
import json
import re

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_upload_daily_ask import FIXTURE, assert_complete, number, post, source_rows  # noqa: F401
from tests.test_weimei_retest_r4 import _clean_agg_cache  # noqa: F401


QUESTIONS = {
    "zh-CN": {
        "share": (
            "请按产品ID分组，列出各产品的产量合计及其占总产量的百分比。",
            "按产品ID汇总产量，并给出占比。",
            "列出各产品的产量份额。",
            "产量在各产品的占比。",
            "请计算每个产品产量的占比。",
        ),
        "pie": (
            "用饼图显示各产品产量占比。",
            "请用饼图展示各产品的产量占比。",
            "以饼图呈现每个产品的产量份额。",
            "用饼图绘制各产品ID产量占比。",
            "用饼图展示每个产品编码的产量份额。",
        ),
        "ties": (
            "哪一天的总产量最高，哪一天最低？请列出所有并列日期。",
            "哪天的产量合计最高，哪天最低？给出全部并列的日期。",
            "每日总产量最高和最低分别是哪一天？显示所有并列日期。",
            "哪几天的总产量最大和最小？请把所有并列的日期都列出来。",
            "日总产量的最高与最低出在哪几天？请注明并列日。",
        ),
        "group": (
            "按产品ID分组，各产品产量合计是多少？",
            "按产品ID汇总产量。",
            "请计算各产品编码的产量合计。",
            "请按产品ID分组，列出各产品的产量总计。",
            "按「产品ID」汇总全部明细的「产量」。",
        ),
        "line": (
            "按月展示产量的时间序列折线图。",
            "绘制折线图展示按月汇总的产量合计。",
            "请画每月的产量折线图。",
            "按日显示产量的时间序列折线图。",
            "画折线图显示逐天的产量总量。",
        ),
    },
    "en-US": {
        "share": (
            "Show total production and the percentage share of total production by product ID.",
            "Give the share of production by product ID.",
            "Calculate percentage of total production for each product ID.",
            "Sum production by SKU and report the share.",
            "List each product ID’s share of production.",
        ),
        "pie": (
            "Show each product’s share of production in a pie chart.",
            "Display the share of production by product ID as a pie chart.",
            "Show a pie chart of the percentage of production by product ID.",
            "Draw a pie chart of the share of output for each SKU.",
            "Show each SKU's production share as a pie chart.",
        ),
        "ties": (
            "What were the maximum and minimum daily total production volumes? List all tied dates.",
            "Which days recorded the highest and lowest daily production? Include every tied day.",
            "Which date had the highest total production, and which date had the lowest? Report all ties.",
            "Which dates had the maximum and minimum production totals? Please show the tied dates.",
            "Highest and lowest daily production totals. Give all days with ties.",
        ),
        "group": (
            "What are the production totals by product ID?",
            "Sum production by SKU.",
            "Aggregate production by «产品ID».",
            "List totals of production for each product ID.",
            "Show total output by product ID.",
        ),
        "line": (
            "Show a line chart of monthly production.",
            "Plot monthly production totals as a line graph.",
            "Display total production by month in a line chart.",
            "Show a line plot of daily total production.",
            "Plot production by day on a line graph.",
        ),
    },
    "it-IT": {
        "share": (
            "Mostra la produzione totale per codice prodotto e la quota percentuale del totale.",
            "Calcola la quota della produzione per codice prodotto.",
            "Indica la percentuale sul totale di produzione per ciascun codice prodotto.",
            "Somma produzione per ID prodotto e indica la percentuale.",
            "Qual è la quota di produzione per ogni codice prodotto?",
        ),
        "pie": (
            "Mostra la quota della produzione per prodotto in un grafico a torta.",
            "Mostra un grafico a torta della quota di produzione per codice prodotto.",
            "Calcola la percentuale di produzione per ogni prodotto con un grafico a torta.",
            "Indica la quota della produzione per ID prodotto in un grafico a torta.",
            "Mostra un grafico a torta delle quote di produzione per ogni codice prodotto.",
        ),
        "ties": (
            "Quali sono la produzione giornaliera totale massima e minima? Elenca tutte le date a pari merito.",
            "Quali sono il massimo e il minimo giornalieri di produzione? Indica tutti i giorni a pari merito.",
            "In quali giorni si sono registrati il massimo e il minimo di produzione? Mostra tutte le date in parità.",
            "Indica il massimo e il minimo della produzione giornaliera. Includi ogni data a pari merito.",
            "Quali giorni hanno registrato il massimo e il minimo di produzione giornaliera? Riporta tutte le date a pari merito.",
        ),
        "group": (
            "Qual è la produzione totale per codice prodotto?",
            "Somma produzione per ogni codice prodotto.",
            "Elenca i totali di produzione per ID prodotto.",
            "Calcola il totale della produzione per ciascun codice prodotto.",
            "Mostra produzione totale per codice prodotto.",
        ),
        "line": (
            "Mostra un grafico a linee della produzione mensile.",
            "Traccia la produzione totale per mese in un grafico a linee.",
            "Indica un grafico lineare della produzione per mese.",
            "Mostra un grafico a linee della produzione giornaliera.",
            "Disegna la produzione per giorno con un grafico a linee.",
        ),
    },
}
BAD_ANSWERS = {
    "zh-CN": "各产品占比都是 100.00%。产量共50条，最高164.16kg。",
    "en-US": "Each product accounts for 100.00%. There are 50 rows and the maximum is 164.16 kg.",
    "it-IT": "Ogni prodotto rappresenta il 100,00%. Ci sono 50 righe e il massimo è 164,16 kg.",
}


def table_of(done):
    return next(block for block in done["blocks"]["items"] if block["type"] == "table")


def series_of(done):
    [chart] = done["charts"]
    [series] = chart["option"]["series"]
    return chart, series


async def query(monkeypatch, question, rows, locale, **kwargs):
    events, done, prose, planner = await post(
        monkeypatch, question, rows, locale=locale, answer=BAD_ANSWERS[locale], **kwargs,
    )
    assert_complete(events, done)
    assert done.get("source") == "upload_daily_rollup" and not prose and not planner, (question, done)
    assert "164.16" not in done["answer"] and "164,16" not in done["answer"]
    return done


@pytest.mark.parametrize("locale,kind,question", [
    pytest.param(locale, kind, question, id=f"{locale}-{kind}-{index}")
    for locale, forms in QUESTIONS.items()
    for kind, questions in forms.items()
    for index, question in enumerate(questions)
])
async def test_f006_rollups(monkeypatch, source_rows, locale, kind, question):
    done = await query(monkeypatch, question, source_rows, locale)
    chart, series = series_of(done)
    if kind in {"share", "pie", "group"}:
        expected = {key: float(value) for key, value in FIXTURE["byCode"].items()}
        table = table_of(done)
        assert {row[0]: row[1]["value"] for row in table["rows"]} == expected
        assert len(table["columns"]) == (2 if kind == "group" else 3)
        if kind in {"share", "pie"}:
            expected_shares = {"A01": "33.33", "B01": "28.67", "C01": "38.00"}
            assert table["columns"][2]["kind"] == "percent"
            for key, value, percent in table["rows"]:
                assert percent["value"] == pytest.approx(value["value"] / 35640 * 100)
                assert percent["display"] == number(expected_shares[key], locale)
                assert percent["display"] + "%" in done["answer"]
        if kind == "pie":
            assert series["type"] == "pie" and len(series["data"]) == len(expected)
            assert {item["name"]: item["value"] for item in series["data"]} == expected
        else:
            assert series["type"] == "bar" and dict(zip(chart["option"]["xAxis"]["data"], series["data"])) == expected
    elif kind == "ties":
        expected = {day: Decimal(total) for day, total in FIXTURE["byDay"].items()}
        details = next(block for block in done["blocks"]["items"] if block.get("kind") == "dates")
        assert [item["values"] for item in details["items"]] == [
            [day for day, total in expected.items() if total == target]
            for target in (max(expected.values()), min(expected.values()))
        ]
        assert number("416.10", locale) in done["answer"] and number("376.32", locale) in done["answer"]
    else:
        daily = bool(re.search(r"按日|逐天|\bdaily\b|\bby day\b|giornaliera|per giorno", question, re.I))
        expected = {}
        for day, value in FIXTURE["byDay"].items():
            key = day if daily else day[:7]
            expected[key] = expected.get(key, Decimal(0)) + Decimal(value)
        assert series["type"] == "line"
        assert chart["option"]["xAxis"]["data"] == list(expected)
        assert series["data"] == [float(value) for value in expected.values()]
        assert {row[0]: row[1]["value"] for row in table_of(done)["rows"]} == {
            key: float(value) for key, value in expected.items()
        }


@pytest.fixture
def blind_rows():
    return [{"Date": day, "Line": line, "Region": region, "Output": qty} for day, line, region, qty in (
        [("2025-01-01", "A", "North", 1)] * 48 + [
            ("2025-01-02", "B", "North", 6), ("2025-02-01", "A", "North", 3),
            ("2025-01-02", "B", "North", 42), ("2025-02-02", "C", "North", 3),
            ("2025-03-01", "B", "North", 17), ("2025-03-01", "C", "South", 31),
        ]
    )]


@pytest.mark.parametrize("locale,question,kind", [
    ("it-IT", "Per la Region North, qual è la quota percentuale sul totale di Output per ciascuna Line?", "share"),
    ("en-US", "Draw a pie chart of the share of Output contributed by each Line.", "pie"),
    ("zh-CN", "按 Date 汇总 Output 后，哪几天的总量最高、哪几天最低？请把所有并列的日期都列出来。", "ties"),
    ("it-IT", "Quanto fa in totale Output per ogni Line?", "group"),
    ("en-US", "Plot the total Output month by month as a line chart.", "line"),
], ids=["share", "pie", "ties", "group", "line"])
async def test_reviewer_blind_questions(monkeypatch, blind_rows, locale, question, kind):
    done = await query(monkeypatch, question, blind_rows, locale,
                       field_overrides={"Date": ("Date", False, True, True)})
    chart, series = series_of(done)
    if kind == "ties":
        details = next(block for block in done["blocks"]["items"] if block.get("kind") == "dates")
        assert [item["values"] for item in details["items"]] == [
            ["2025-01-01", "2025-01-02", "2025-03-01"], ["2025-02-01", "2025-02-02"],
        ]
        assert "48.00" in done["answer"] and "3.00" in done["answer"]
    elif kind == "line":
        assert series["type"] == "line"
        assert dict(zip(chart["option"]["xAxis"]["data"], series["data"])) == {
            "2025-01": 96, "2025-02": 6, "2025-03": 48,
        }
    else:
        expected = {"A": 51, "B": 65, "C": 3 if kind == "share" else 34}
        rows = table_of(done)["rows"]
        assert {row[0]: row[1]["value"] for row in rows} == expected
        if kind in {"share", "pie"}:
            for key, _, cell in rows:
                assert cell["value"] == pytest.approx(expected[key] / sum(expected.values()) * 100)
                assert cell["display"] + "%" in done["answer"]
        if kind == "pie":
            assert series["type"] == "pie" and len(series["data"]) == 3
            assert {point["name"]: point["value"] for point in series["data"]} == expected


@pytest.mark.parametrize("values", [[0, 0, 0], [5, -1, 6]])
@pytest.mark.parametrize("locale,question,notice", [
    ("zh-CN", "用饼图显示各「车间」的「消耗」占比。", "负值或合计为零"),
    ("en-US", "Show the share of «消耗» by «车间» in a pie chart.", "negative values or the total is zero"),
    ("it-IT", "Mostra la quota di «消耗» per «车间» in un grafico a torta.", "valori negativi o il totale è zero"),
])
async def test_invalid_pie_has_totals_and_a_reason(monkeypatch, values, locale, question, notice):
    rows = [{"车间": room, "消耗": value} for room, value in zip("AAB", values)]
    done = await query(monkeypatch, question, rows, locale)
    assert "%" not in done["answer"] and notice in done["answer"]
    assert len(table_of(done)["columns"]) == 2 and all(chart["type"] != "pie" for chart in done["charts"])


async def test_named_numeric_measure_is_not_confused_with_row_counts(monkeypatch):
    rows = [{"车间": "甲", "良品件数": 300}, {"车间": "乙", "良品件数": 200}]
    done = await query(monkeypatch, "每个车间的良品件数和占比是多少？", rows, "zh-CN")
    assert [(row[0], row[1]["value"], row[2]["value"]) for row in table_of(done)["rows"]] == [
        ("甲", 300, 60), ("乙", 200, 40),
    ]


@pytest.mark.parametrize("locale,question,condition", [
    ("en-US", "Show monthly production as a line chart, only where approved.", "approved"),
    ("it-IT", "Somma produzione per codice prodotto solo per ordini approvati.", "ordini approvati"),
])
async def test_unresolved_conditions_do_not_leak_whole_table(monkeypatch, source_rows, locale, question, condition):
    done = await query(monkeypatch, question, source_rows, locale)
    assert condition in done["answer"]
    assert not done["charts"] and not done.get("blocks")
    assert "13,543" not in done["answer"] and "13.543" not in done["answer"]


async def test_unresolved_share_condition_is_refused_by_the_planner_without_leaking_whole_table(
        monkeypatch, source_rows):
    # Converted from the zh-CN case above (ASK-PY-INTEG-1300-FIX-1201): the share grammar no longer refuses
    # by sentence shape; the planner names the condition it cannot bind and the server refuses by that name.
    question = "用饼图显示各产品产量占比，只统计夜班。"
    plan = {"intent": "compute", "publish": "exact", "group_by": ["产品ID"],
            "metrics": [{"func": "sum", "col": "产量"}], "include_group_share": True, "chart": "pie",
            "unresolved_condition": "夜班"}
    events, done, prose, planner = await post(monkeypatch, question, source_rows, locale="zh-CN",
                                              answer=BAD_ANSWERS["zh-CN"], plans=[plan])
    assert_complete(events, done)
    assert len(planner) == 1 and not prose
    assert "夜班" in done["answer"]
    assert not done["charts"]
    # The planner refusal carries only the available-field suggestions (no computed table, no number).
    blocks = done.get("blocks") or {}
    assert all(item.get("type") != "table" for item in blocks.get("items", ()))
    shown = done["answer"] + json.dumps(blocks, ensure_ascii=False)
    for leak in ("13,543", "13.543", "35,640", "33.33", "38.00", "28.67"):
        assert leak not in shown, leak


async def test_direct_cache_hit_reuses_verified_blocks(monkeypatch, source_rows):
    cache = MemoryCache()
    question = QUESTIONS["en-US"]["pie"][0]
    first = await query(monkeypatch, question, source_rows, "en-US", cache=cache)
    second = await query(monkeypatch, question, source_rows, "en-US", cache=cache)
    assert not first["cacheHit"] and second["cacheHit"]
    assert all(first[key] == second[key] for key in ("answer", "charts", "blocks"))


@pytest.mark.parametrize("locale,summary", [
    ("zh-CN", "产量共50条，最高164.16kg。"),
    ("en-US", "Production: 50 records, highest 164.16 kg."),
    ("it-IT", "Produzione: 50 rilevazioni, massimo 164,16 kg."),
])
async def test_truncated_detail_chart_and_its_summary_are_not_served(monkeypatch, source_rows, locale, summary):
    # A summary of the first 50 rows (50 records, highest 164.16) is never shown: the
    # server-rendered overview covers every source row and draws no detail chart.
    question = {"zh-CN": "请概述源表记录。", "en-US": "Describe the source records.",
                "it-IT": "Descrivi i dati della fonte."}[locale]
    full_max = max(Decimal(str(row["产量"])) for row in source_rows)
    assert len(source_rows) > 50 and full_max != Decimal("164.16")
    cache = MemoryCache()
    for expected_hit in (False, True):
        events, done, prompts, _ = await post(
            monkeypatch, question, source_rows, locale=locale, cache=cache, answer="MODEL " + summary,
            plans=[{"intent": "overview"}],
        )
        assert_complete(events, done)
        assert bool(done.get("cacheHit")) is expected_hit and done.get("operation") == "overview"
        assert not prompts and "MODEL" not in done["answer"] and summary not in done["answer"]
        assert str(len(source_rows)) in done["answer"] and number(full_max, locale) in done["answer"]
        assert "164" not in done["answer"] and not done["charts"]
