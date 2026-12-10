"""Offline POST/SSE regression for repeated dates in a selected upload."""
import json
from datetime import date, timedelta
from decimal import Decimal
from pathlib import Path
from unittest.mock import AsyncMock

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401


FIXTURE = json.loads((Path(__file__).parent / "fixtures" / "upload_daily_ask.json").read_text(encoding="utf-8"))
UPLOAD = 5301


@pytest.fixture
def source_rows():
    # The readback artifact retains margins, not individual rows. Reconstruct
    # three rows per day with both exact margins and no implied row-level truth.
    day_totals = {day: Decimal(value) for day, value in FIXTURE["byDay"].items()}
    code_totals = {code: Decimal(value) for code, value in FIXTURE["byCode"].items()}
    total = sum(day_totals.values())
    remaining = dict(code_totals)
    rows = []
    for index, (day, quantity) in enumerate(day_totals.items()):
        a, b = [(quantity * code_totals[code] / total).quantize(Decimal("0.01"))
                if index < len(day_totals) - 1 else remaining[code] for code in ("A01", "B01")]
        for code, value in zip(code_totals, (a, b, quantity - a - b)):
            remaining[code] -= value
            rows.append({"日期": day, "产品ID": code, "产品名称": f"Product {code}", "单位": "kg",
                         "产量": float(value), "良品数": 1, "来源主键": f"{day}-{code}"})
    assert len(rows) == FIXTURE["rows"] and all(value == 0 for value in remaining.values())
    return rows


async def post(monkeypatch, question, rows, *, cache=None, field_overrides=None, **options):
    cache = cache if cache is not None else MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    monkeypatch.setattr("tests.test_weimei_retest_r4.FACTORY", "F006")
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    metadata = [(field_overrides or {}).get(field[0], field) for field in fields(rows)]
    return await ask(monkeypatch, question, {UPLOAD: (rows, metadata)}, sheet_id=str(UPLOAD), post=True, **options)


def assert_complete(events, done):
    assert done["success"] and not done.get("incomplete")
    assert [kind for kind, _ in events].count("done") == 1
    assert not any(kind == "error" for kind, _ in events)
    assert "".join(value for kind, value in events if kind == "chunk") == done["answer"]
    assert [value for kind, value in events if kind == "charts"] == ([done["charts"]] if done["charts"] else [])
    if done["charts"]:
        kinds = [kind for kind, _ in events]
        assert max(index for index, kind in enumerate(kinds) if kind == "chunk") < kinds.index("charts") < kinds.index("done")


def number(value, locale):
    text = f"{Decimal(value):,.2f}"
    return text.translate(str.maketrans(",.", ".,")) if locale == "it-IT" else text


@pytest.mark.parametrize("locale,mean,extremes", [
    ("zh-CN", "把整个期间的产量摊到每个有记录的日子，每天典型是多少？",
     "把同一天的产量加在一起后，表现最好和最差的是哪两个日子？"),
    ("en-US", "Spread the full period's production over the days with records. How much per day?",
     "After adding the production records within each date, which dates sit at the two ends?"),
    ("it-IT", "Distribuisci la produzione totale sui giorni registrati. Quanto spetta a ciascun giorno?",
     "Sommando la produzione nella stessa data, quali date occupano i due estremi?"),
])
@pytest.mark.parametrize("operation,expected", [
    ("mean_day_total", ("396.00",)),
    ("extremes_day_total", ("416.10", "376.32")),
])
async def test_planned_statistics_of_daily_totals(monkeypatch, source_rows, locale, mean, extremes,
                                                   operation, expected):
    rows = [{"Date": r["日期"], "Product": r["产品ID"], "Production (kg)": r["产量"]}
            for r in source_rows]
    plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "calendar", "aggregate": operation, "col": "Production (kg)", "window": {"col": "Date"},
    }}
    events, done, narrative, planner = await post(
        monkeypatch, mean if operation == "mean_day_total" else extremes, rows, locale=locale,
        plans=[plan], answer="999999", field_overrides={"Date": ("Date", False, True, True)},
    )
    assert_complete(events, done)
    assert len(planner) == 1 and not narrative
    assert operation in planner[0]
    assert all(f"{number(value, locale)} kg" in done["answer"] for value in expected)
    assert "999999" not in done["answer"]
    if locale != "zh-CN":
        assert not any("\u4e00" <= char <= "\u9fff" for char in done["answer"])


async def test_october_average_replans_a_verified_month_scope(monkeypatch, source_rows):
    question = "只看2026年10月，产量平均到每天是多少？"
    plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "calendar", "aggregate": "mean_day_total", "col": "产量",
        "window": {"col": "日期", "start": "2026-10-01", "end": "2026-10-31"},
    }}
    events, done, narrative, planner = await post(monkeypatch, question, source_rows, plans=[plan, {"decision": "match", "selections": []}])
    assert_complete(events, done)
    assert len(planner) == 2 and not narrative
    assert "395.20 kg" in done["answer"] and "2026-10" in done["answer"], done


async def test_october_average_rejects_a_plan_that_drops_the_month(monkeypatch, source_rows):
    question = "只看2026年10月，产量平均到每天是多少？"
    plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "calendar", "aggregate": "mean_day_total", "col": "产量",
        "window": {"col": "日期"},
    }}
    events, done, narrative, planner = await post(monkeypatch, question, source_rows, plans=[plan, plan])
    assert_complete(events, done)
    assert len(planner) >= 1 and not narrative
    assert "395.20" not in done["answer"] and "396.00" not in done["answer"] and not done["charts"]


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "哪一天的良品数最高？"),
    ("en-US", "Which day had the highest daily total of Good units?"),
    ("it-IT", "Qual è il massimo giornaliero di Good units?"),
])
async def test_highest_day_uses_good_count_day_total_not_largest_row(monkeypatch, locale, question):
    rows = [
        {"Date": "2026-09-01", "Good units": 12, "Production (kg)": 1000},
        {"Date": "2026-09-01", "Good units": 18, "Production (kg)": 1000},
        {"Date": "2026-09-02", "Good units": 22, "Production (kg)": 10000},
    ]
    if locale == "zh-CN":
        for row in rows:
            row["良品数"] = row.pop("Good units")
    plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "calendar", "aggregate": "max_day_total", "col": "良品数" if locale == "zh-CN" else "Good units",
        "window": {"col": "Date"},
    }}
    events, done, narrative, _ = await post(monkeypatch, question, rows, locale=locale, plans=[plan],
                                            field_overrides={"Date": ("Date", False, True, True)})
    assert_complete(events, done)
    assert not narrative
    assert number("30", locale) in done["answer"] and "2026-09-01" in done["answer"], done
    assert number("22", locale) not in done["answer"] and "2026-09-02" not in done["answer"]


@pytest.mark.parametrize("case", FIXTURE["questions"], ids=lambda case: f"{case['locale']}-{case['id']}")
async def test_f006_upload_post_sse(monkeypatch, source_rows, case):
    locale, qid = case["locale"], case["id"]
    events, done, prompts, planner = await post(
        monkeypatch, case["question"], source_rows, locale=locale, answer=case["recordedBody"],
        complete=case["complete"], plans=[{"intent": "no_metric", "missing": "蒸汽压力"}] if qid == "Q5" else None,
    )
    assert_complete(events, done)
    answer = done["answer"]
    assert "key findings" not in answer.lower() and "关键发现" not in answer

    if qid == "Q5":
        assert {"zh-CN": "没有", "en-US": "does not", "it-IT": "non contiene"}[locale] in answer
        assert any(name in answer for name in ("蒸汽压力", "steam pressure", "pressione del vapore"))
        assert not done["charts"]
        return

    assert not prompts and not planner and done["source"] == "upload_daily_rollup"
    assert {"zh-CN": "产量", "en-US": "Production", "it-IT": "Produzione"}[locale] in answer
    if qid == "Q1":
        assert f"{number('35640', locale)} kg" in answer
        [chart] = done["charts"]
        assert sum(chart["option"]["series"][0]["data"]) == pytest.approx(35640)
    elif qid == "Q2":
        for code, value in FIXTURE["byCode"].items():
            assert f"{code}: {number(value, locale)} kg" in answer
        assert "%" not in answer and "良品" not in answer
        [chart] = done["charts"]
        assert chart["option"]["xAxis"]["data"] == list(FIXTURE["byCode"])
        assert chart["option"]["series"][0]["data"] == [float(value) for value in FIXTURE["byCode"].values()]
    elif qid == "Q3":
        assert f"{number('416.10', locale)} kg" in answer
        assert f"{number('376.32', locale)} kg" in answer
        for word in {"zh-CN": ("最高", "最低", "10 天并列"), "en-US": ("Highest", "Lowest", "10 days tied"),
                     "it-IT": ("Massimo", "Minimo", "10 giorni a pari merito")}[locale]:
            assert word in answer
        assert answer.count({"zh-CN": "10 天并列", "en-US": "10 days tied", "it-IT": "10 giorni a pari merito"}[locale]) == 2
        for date in ("2026-08-08", "2026-08-15", "2026-11-05"):
            assert date in answer
        [chart] = done["charts"]
        assert chart["option"]["xAxis"]["data"] == list(FIXTURE["byDay"])
        assert chart["option"]["series"][0]["data"] == [float(value) for value in FIXTURE["byDay"].values()]
    else:
        observed, caveat = answer.split("\n", 1)
        assert "2026-08-08" in observed and f"{number('376.32', locale)} kg" in observed
        threshold, cause = {"zh-CN": ("阈值", "原因"), "en-US": ("threshold", "cause"),
                            "it-IT": ("soglia", "causa")}[locale]
        assert threshold in caveat and cause in caveat
        assert not any(word in answer for word in ("未发现异常", "no anomalies", "nessuna anomalia"))


@pytest.mark.parametrize("locale,question,average,maximum", [
    ("zh-CN", "2026年11月的「出货数量」日均和日最高是多少？", "日均出货数量：7.50", "日最高出货数量：10.00"),
    ("en-US", "What were the daily average and maximum for «出货数量» in November 2026?", "7.50", "10.00"),
    ("it-IT", "Quali sono la media e il massimo giornalieri di «出货数量» a novembre 2026?", "7,50", "10,00"),
])
async def test_daily_mean_max_and_incomplete_month_use_detail_rows(monkeypatch, locale, question, average, maximum):
    rows = [{"日期": day, "箱号": code, "出货数量": amount} for day, code, amount in [
        ("2026-10-31", "A", 100), ("2026-11-03T08:15:03Z", "A", 7), ("2026/11/3", "B", 3),
        ("2026-11-09", "A", 3), ("2026-11-09", "B", 2), ("2026-11-03", "Subtotal", 10),
        (None, "A", 999), ("2026-12-01", "A", 100), ("合计", "Total", 1214),
    ]]
    events, done, prompts, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert not prompts and not planner
    assert average in done["answer"] and maximum in done["answer"]
    assert all(day in done["answer"] for day in ("2026-11-03", "2026-11-09"))
    assert all(day not in done["answer"] for day in ("2026-11-01", "2026-11-30", "2026-12-01"))
    [chart] = done["charts"]
    assert chart["option"]["xAxis"]["data"] == ["2026-11-03", "2026-11-09"]
    assert chart["option"]["series"][0]["data"] == [10.0, 5.0]


@pytest.mark.parametrize("with_formula", [True, False])
async def test_rates_recompute_from_paired_components_or_do_not_report(monkeypatch, with_formula):
    metric = "合格率(合格件数/抽检件数)" if with_formula else "合格率"
    rows = [{"日期": day, metric: recorded_rate, "合格件数": good, "抽检件数": inspected}
            for day, recorded_rate, good, inspected in [
                ("2026-11-03", 1.0, 1, 1), ("2026-11-03", 0.1, 10, 100),
                ("2026-11-09", 0.4, 12, 30), ("2026-11-09", 0.4, 8, 20), ("2026-11-12", 0.0, 0, 0),
            ]]
    events, done, prompts, planner = await post(monkeypatch, f"「{metric}」日均、日最高和日最低是多少？", rows)
    assert_complete(events, done)
    assert not prompts and not planner
    answer = done["answer"]
    if not with_formula:
        assert "分子和分母" in answer and "%" not in answer and not done["charts"]
        return
    assert "20.53%" in answer and "40.00%（2026-11-09）" in answer and "10.89%（2026-11-03）" in answer
    assert "2026-11-12" not in answer
    [chart] = done["charts"]
    assert chart["option"]["yAxis"]["name"] == "%"
    assert chart["option"]["series"][0]["data"] == pytest.approx([100 * 11 / 101, 40])


async def test_large_ties_count_all_days_even_when_dates_are_not_listed(monkeypatch):
    rows = [{"日期": (date(2026, 11, 1) + timedelta(days=day)).isoformat(), "重量kg": value}
            for day in range(21) for value in (0.1, 0.2)]
    events, done, prompts, planner = await post(monkeypatch, "哪天的「重量kg」最高？", rows)
    assert_complete(events, done)
    assert not prompts and not planner
    assert "0.30 kg（共 21 天并列）" in done["answer"]
    assert len(done["charts"][0]["option"]["series"][0]["data"]) == 21


async def test_group_share_uses_exact_total_and_preserves_identifiers(monkeypatch):
    rows = [{"Part ID": code, "Shipment Quantity": value} for code, value in [("0042", 6), ("0042", 3), ("5100", 6), ("Total", 15)]]
    events, done, prompts, planner = await post(
        monkeypatch, "Sum «Shipment Quantity» by «Part ID» and report the share.", rows, locale="en-US",
    )
    assert_complete(events, done)
    assert not prompts and not planner
    assert "0042: 9.00 (60.00%)" in done["answer"] and "5100: 6.00 (40.00%)" in done["answer"]
    assert "Total: 15" not in done["answer"]


@pytest.mark.parametrize("question,expected", [
    ("Totale di Shipment Quantity", ("25,00",)),
    ("Somma «Shipment Quantity» per «日期»", ("2026-11-03: 15,00", "2026-11-08: 10,00")),
])
async def test_simple_unquoted_total_or_grouping_by_date(monkeypatch, question, expected):
    rows = [{"日期": day, "Shipment Quantity": amount}
            for day, amount in [("2026-11-03", 8), ("2026-11-03", 7), ("2026-11-08", 10)]]
    events, done, prompts, planner = await post(monkeypatch, question, rows, locale="it-IT")
    assert_complete(events, done)
    assert not prompts and not planner
    assert all(value in done["answer"] for value in expected)


async def test_mixed_units_do_not_produce_totals_or_charts(monkeypatch):
    rows = [{"日期": "2026-11-03", "产量": 10, "单位": unit} for unit in ("kg", "box")]
    events, done, prompts, planner = await post(monkeypatch, "「产量」日最大是多少？", rows)
    assert_complete(events, done)
    assert not prompts and not planner
    assert "单位不一致" in done["answer"] and "20" not in done["answer"] and not done["charts"]


@pytest.mark.parametrize("question,metric,extra", [
    ("Was total production on 2026-11-03 anomalous?", "产量", {"异常阈值": 150}),
])
async def test_outside_rollup_scope_preserves_existing_path(monkeypatch, question, metric, extra):
    rows = [{"日期": "2026-11-03", metric: n, **extra} for n in (80, 120)]
    plan = {"intent": "compute", "publish": "exact", "metrics": [{"func": "sum", "col": metric}],
            "filters": [{"col": "日期", "op": "==", "value": "2026-11-03"}]}
    executed = []
    events, done, prompts, planner = await post(
        monkeypatch, question, rows, locale="en-US", answer="The total is anomalous.", plans=[plan],
        executed_outcomes=executed,
    )
    assert_complete(events, done)
    assert done.get("source") != "upload_daily_rollup" and not prompts and planner
    [fact] = executed[0].facts
    assert fact.value == 200 and fact.numerator.scope.filters == (("日期", "==", "2026-11-03"),)
    assert f"{metric} (日期 == 2026-11-03) = 200.00" in done["answer"]
    assert "anomalous" not in done["answer"]
    assert all("anomalous" not in text for kind, text in events if kind == "chunk")


SHIPMENT_ROWS = [
    {"日期": day, "Part ID": part, "Shipment Quantity": amount}
    for day, part, amount in [
        ("2026-11-03", "A", 7), ("2026-11-03", "B", 5),
        ("2026-11-06", "A", 8), ("2026-11-06", "B", 4),
        ("2026-11-09", "A", 6), ("2026-11-09", "B", 0),
        ("2026-11-06", "Subtotal", 12), ("", "B", 10), (None, "Total", 40),
    ]
]


@pytest.mark.parametrize("locale,question", [
    ("en-US", "What is the total «Shipment Quantity» for product B?"),
    ("it-IT", "Qual è il totale di «Shipment Quantity» per il prodotto B?"),
    ("en-US", "Sum Shipment Quantity for B."),
    ("zh-CN", "B 的「Shipment Quantity」合计是多少？"),
    ("en-US", "Sum «Shipment Quantity» for November 2026."),
])
async def test_scoped_questions_use_the_existing_plan(monkeypatch, locale, question):
    rows = SHIPMENT_ROWS[:6]
    monthly = "November" in question
    scope = ("日期", "2026-11") if monthly else ("Part ID", "B")
    value, excluded = (30, 9) if monthly else (9, 30)
    plan = {"intent": "compute", "publish": "exact",
            "filters": [{"col": scope[0], "op": "==", "value": scope[1]}],
            "metrics": [{"name": "Shipment Quantity", "func": "sum", "col": "Shipment Quantity"}]}
    answer = {"zh-CN": "筛选计划已计算对应记录。", "en-US": "The calculation uses the selected records.",
              "it-IT": "Il calcolo usa le righe selezionate."}[locale]
    executed = []
    events, done, prompts, planner = await post(
        monkeypatch, question, rows, locale=locale, answer=answer, plans=[plan], executed_outcomes=executed,
    )
    assert done["success"] and not done.get("incomplete")
    assert [kind for kind, _ in events].count("done") == 1 and not any(kind == "error" for kind, _ in events)
    assert "".join(text for event, text in events if event == "chunk") == done["answer"]
    assert done.get("source") != "upload_daily_rollup" and planner and not prompts
    [fact] = executed[0].facts
    assert fact.value == value and fact.numerator.scope.filters == ((scope[0], "==", scope[1]),)
    assert "Shipment Quantity" in done["answer"] and f"{scope[0]} == {scope[1]}" in done["answer"]
    assert number(value, locale) in done["answer"] and number(excluded, locale) not in done["answer"]
    assert all(number(excluded, locale) not in chunk for kind, chunk in events if kind == "chunk")


@pytest.mark.parametrize("locale,question,condition", [
    ("en-US", "Sum «Shipment Quantity» by «Part ID», shipped to Rome.", "shipped to Rome"),
    ("zh-CN", "按「Part ID」汇总「Shipment Quantity」，限冷链订单。", "限冷链订单"),
    ("it-IT", "Somma «Shipment Quantity» per «Part ID» con consegna a Roma.", "con consegna a Roma"),
])
async def test_grouped_totals_refuse_unresolved_scope(monkeypatch, locale, question, condition):
    unrelated_plan = {
        "intent": "compute", "filters": [{"col": "Part ID", "op": "==", "value": "B"}],
        "metrics": [{"name": "Shipment Quantity", "func": "sum", "col": "Shipment Quantity"}],
    }
    events, done, prompts, planner = await post(
        monkeypatch, question, SHIPMENT_ROWS[:6], locale=locale, plans=[unrelated_plan],
    )
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert condition in done["answer"] and not done["charts"] and not done.get("blocks")
    assert not any(value in done["answer"] for value in ("30.00", "30,00", "9.00", "9,00"))


@pytest.mark.parametrize("locale,total_question,group_question", [
    ("zh-CN", "「Shipment Quantity」所有明细行合计是多少？", "按「Part ID」汇总全部明细的「Shipment Quantity」，并给出占比。"),
    ("en-US", "What is the total for «Shipment Quantity» across all detail rows?", "Sum «Shipment Quantity» by «Part ID» and report each share."),
    ("it-IT", "Qual è il totale di «Shipment Quantity» per tutte le righe di dettaglio?", "Somma «Shipment Quantity» per «Part ID» e indica la percentuale."),
])
async def test_undated_detail_counts_in_total_and_product_share(monkeypatch, locale, total_question, group_question):
    for question in (total_question, group_question):
        events, done, prompts, planner = await post(monkeypatch, question, SHIPMENT_ROWS, locale=locale)
        assert_complete(events, done)
        assert done["source"] == "upload_daily_rollup" and not prompts and not planner
        if question == total_question:
            assert number(40, locale) in done["answer"] and not done["charts"]
        else:
            assert f"A: {number(21, locale)} ({number('52.50', locale)}%)" in done["answer"]
            assert f"B: {number(19, locale)} ({number('47.50', locale)}%)" in done["answer"]
            assert done["charts"][0]["option"]["series"][0]["data"] == [21, 19]


@pytest.mark.parametrize("num,den", [
    ("Passed Quantity", "Inspected Quantity"),
    ("Passed Quantity (kg/hour)", "Inspected Quantity (kg/hour)"),
])
async def test_daily_ratio_resolves_whole_column_names(monkeypatch, num, den):
    metric = f"Pass Rate({num}/{den})"
    rows = [{"日期": day, num: n, den: d, metric: n / d} for day, n, d in [
        ("2026-11-03", 1, 1), ("2026-11-03", 10, 100),
        ("2026-11-06", 4, 10), ("2026-11-06", 16, 40),
        ("2026-11-09", 5, 5), ("2026-11-09", 15, 45),
    ]]
    question = f"What is the average daily «{metric}»?"
    events, done, prompts, planner = await post(monkeypatch, question, rows, locale="en-US")
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert "25.37%" in done["answer"]
    assert done["charts"][0]["option"]["series"][0]["data"] == pytest.approx([100 * 11 / 101, 40, 40])


async def test_unresolved_formula_rejects_unsupported_replacement(monkeypatch):
    metric = "Pass Rate(Passed Quantity/Inspector Count)"
    rows = [{"日期": "2026-11-03", "Passed Quantity": n, "Inspected Quantity": d, metric: n / d}
            for n, d in [(1, 1), (10, 100)]]
    plan = {"intent": "compute", "metrics": [
        {"name": "Pass rate", "func": "ratio", "num": ["Passed Quantity"], "den": ["Inspected Quantity"]},
    ]}
    events, done, prompts, planner = await post(
        monkeypatch, f"What is the average daily «{metric}»?", rows, locale="en-US", plans=[plan],
        answer="The weighted pass rate is 10.89% from the summed numerator and denominator.",
    )
    assert_complete(events, done)
    assert planner and not prompts and done["source"] == "upload_daily_rollup"
    assert "cannot be calculated" in done["answer"] and "10.89%" not in done["answer"] and not done["charts"]


@pytest.mark.parametrize("locale,question,header", [
    ("en-US", "Sum «产量» by date.", "Totals for Production by date:"),
    ("it-IT", "Somma «产量» per ogni giorno.", "Totali per Produzione raggruppati per data:"),
    ("en-US", "Sum «产量» by «日期».", "Totals for Production by 日期:"),
    ("en-US", "Sum «出货数量» by date.", "Totals for Shipment quantity by date:"),
    ("it-IT", "Somma «出货数量» per ogni giorno.", "Totali per Quantità spedita raggruppati per data:"),
])
async def test_daily_group_label_uses_requested_language(monkeypatch, locale, question, header):
    rows = [{"日期": item["日期"], "产量": item["Shipment Quantity"], "出货数量": item["Shipment Quantity"]}
            for item in SHIPMENT_ROWS[:6]]
    events, done, prompts, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert done["answer"].splitlines()[0] == header
    assert done["charts"][0]["title"] == header.rstrip(":")
    assert done["charts"][0]["option"]["series"][0]["data"] == [12, 12, 6]


@pytest.mark.parametrize("locale,question,value,basis", [
    ("zh-CN", "当前选中表先按「日期」求每天的「产量」合计，再对有记录的日期求平均，日均产量是多少 kg？",
     "396.00 kg", "共 90 天"),
    ("en-US", "What is the daily average production in kg? Sum «产量» for each «日期» first, "
     "then average the daily totals across the selected table.", "396.00 kg", "(90 days)"),
    ("it-IT", "Qual è la produzione media giornaliera in kg? Somma prima la colonna «产量» per ciascuna «日期» "
     "e calcola la media dei totali giornalieri della tabella selezionata.", "396,00 kg", "(90 giorni)"),
])
async def test_recorded_daily_average_uses_day_totals_without_model(monkeypatch, source_rows, locale, question, value, basis):
    events, done, prompts, planner = await post(monkeypatch, question, source_rows, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert value in done["answer"] and basis in done["answer"]
    if locale != "zh-CN":
        assert not any("\u3400" <= char <= "\u9fff" for char in done["answer"])
    [chart] = done["charts"]
    assert chart["option"]["xAxis"]["data"] == list(FIXTURE["byDay"])
    assert chart["option"]["series"][0]["data"] == [float(day) for day in FIXTURE["byDay"].values()]


@pytest.mark.parametrize("locale,question,value,basis", [
    ("zh-CN", "产量每天平均是多少？", "4.00 kg", "共 2 天"),
    ("en-US", "Daily average production in kg?", "4.00 kg", "(2 days)"),
    ("it-IT", "Media giornaliera di «产量» in kg?", "4,00 kg", "(2 giorni)"),
])
async def test_daily_mean_counts_only_dated_measurements_including_zero(monkeypatch, locale, question, value, basis):
    rows = [{"日期": day, "产量": amount, "单位": unit} for day, amount, unit in [
        ("2026-11-03", 8, "公斤"), ("2026-11-10", 0, "kg"),
        ("2026-11-11", "", None), (None, 900, "kg"),
    ]]
    events, done, prompts, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    expected = value.replace("kg", "公斤") if locale == "zh-CN" else value
    assert expected in done["answer"] and basis in done["answer"]
    assert "2026-11-11" not in done["answer"]
    [chart] = done["charts"]
    assert chart["option"]["xAxis"]["data"] == ["2026-11-03", "2026-11-10"]
    assert chart["option"]["series"][0]["data"] == [8.0, 0.0]


@pytest.mark.parametrize("question,extra", [
    ("What is the daily average production in kg for product A?", {}),
    ("Qual è la produzione media giornaliera in kg prima di lunedì?", {}),
    ("日均产量是多少 kg，只算产品 A？", {}),
    ("What is the daily average «产量» in November 2026 only for product A?", {}),
    ("What is the daily average production in kg?", {"生产量": 80}),
    ("What is the daily average production in kg?", {"入库日期": "2026-11-09"}),
])
def test_daily_mean_abstains_on_filters_and_ambiguity(question, extra):
    import pandas as pd
    from smartbi.services.upload_daily_ask import answer_upload_aggregate

    rows = [{"日期": "2026-11-03", "产量": n, "单位": "kg", "产品ID": code, **extra}
            for n, code in ((8, "A"), (80, "B"))]
    metadata = [{"original_name": name, "is_time": name in {"日期", "入库日期"}} for name in rows[0]]
    outcome = answer_upload_aggregate(question, pd.DataFrame(rows), metadata, "en-US")
    if "November" in question:
        assert outcome.kind == "text_listing" and "product A" in outcome.text
        assert not outcome.answer and not outcome.charts
    else:
        assert outcome is None


@pytest.mark.parametrize("month,english,italian,mean,start,end,days", [
    ("08", "August", "agosto", "394.77", "08", "31", 24),
    ("09", "September", "settembre", "396.98", "01", "30", 30),
    ("10", "October", "ottobre", "395.20", "01", "31", 31),
    ("11", "November", "novembre", "400.94", "01", "05", 5),
])
@pytest.mark.parametrize("locale", ["en-US", "it-IT"])
async def test_monthly_daily_average_uses_only_recorded_days(
    monkeypatch, source_rows, locale, month, english, italian, mean, start, end, days,
):
    first, last = f"2026-{month}-{start}", f"2026-{month}-{end}"
    if locale == "en-US":
        question = f"What is the daily average for «产量» in {english} 2026?"
        date_range = f"Recorded dates: {first} to {last} ({days} days)."
    else:
        question = f"Qual è la media giornaliera di «产量» a {italian} 2026?"
        date_range = f"Date registrate: dal {first} al {last} ({days} giorni)."
    events, done, prompts, planner = await post(monkeypatch, question, source_rows, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert f"{number(mean, locale)} kg" in done["answer"] and date_range in done["answer"]
    expected_dates = [(date.fromisoformat(first) + timedelta(days=offset)).isoformat() for offset in range(days)]
    [chart] = done["charts"]
    assert chart["type"] == "line"
    assert chart["option"]["xAxis"]["data"] == expected_dates
    assert chart["option"]["series"][0]["data"] == [float(FIXTURE["byDay"][day]) for day in expected_dates]


async def test_monthly_daily_average_without_for_answers_directly(monkeypatch, source_rows):
    events, done, prompts, planner = await post(
        monkeypatch, "What is the daily average «产量» in November 2026?", source_rows, locale="en-US",
    )
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert "400.94 kg" in done["answer"] and "Recorded dates: 2026-11-01 to 2026-11-05 (5 days)." in done["answer"]


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "按月分别计算日均产量：先按「日期」汇总「产量」，再分别计算每个月有记录日期的日均 kg。"),
    ("en-US", "For each month, what is the average daily production in kg? Sum «产量» by «日期», "
     "then average recorded days separately within each month."),
    ("it-IT", "Per ogni mese, qual è la produzione media giornaliera in kg? Somma «产量» per «日期» "
     "e calcola la media dei giorni registrati separatamente per ciascun mese."),
])
async def test_grouped_monthly_daily_averages_match_f006(monkeypatch, source_rows, locale, question):
    events, done, prompts, planner = await post(monkeypatch, question, source_rows, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    expected = [
        ("2026-08", Decimal("9474.48") / 24, 24),
        ("2026-09", Decimal("11909.52") / 30, 30),
        ("2026-10", Decimal("12251.28") / 31, 31),
        ("2026-11", Decimal("2004.72") / 5, 5),
    ]
    day_word = {"zh-CN": "天", "en-US": "days", "it-IT": "giorni"}[locale]
    assert done["answer"].splitlines()[1:] == [
        f"{key}: {number(value, locale)} kg ({count} {day_word})" for key, value, count in expected
    ]
    [chart] = done["charts"]
    assert chart["option"]["xAxis"]["data"] == [key for key, _, _ in expected]
    assert chart["option"]["series"][0]["data"] == pytest.approx([float(value) for _, value, _ in expected])


@pytest.fixture
def uneven_groups():
    return [{"日期": day, "产品名称": product, "产量": amount, "单位": "kg"} for day, product, amount in [
        ("2026-12-31", "A", 8), ("2026-12-31", "A", 4), ("2027-01-03", "A", 0),
        ("2027-01-03", "B", 60), ("2027-01-04", "B", 8), ("2027-01-06", "B", 0),
        ("2027-01-06", "B", 4), ("2027-01-10", "B", ""), (None, "A", 900),
        ("2027-01-06", "Subtotal", 4),
    ]]


@pytest.mark.parametrize("locale,question,expected", [
    ("zh-CN", "按周的日均产量是多少？", {"2026-12-28": 36, "2027-01-04": 6}),
    ("en-US", "What is the average daily production by week?", {"2026-12-28": 36, "2027-01-04": 6}),
    ("it-IT", "Qual è la produzione media giornaliera per settimana?", {"2026-12-28": 36, "2027-01-04": 6}),
    ("zh-CN", "按产品的日均产量是多少？", {"A": 6, "B": 24}),
    ("en-US", "What is the daily average production by product?", {"A": 6, "B": 24}),
    ("it-IT", "Qual è la produzione media giornaliera per prodotto?", {"A": 6, "B": 24}),
    ("en-US", "Daily average production by «产品名称»?", {"A": 6, "B": 24}),
])
async def test_grouped_daily_averages_use_each_groups_recorded_days(monkeypatch, uneven_groups, locale, question, expected):
    events, done, prompts, planner = await post(monkeypatch, question, uneven_groups, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert all(f"{key}: {number(value, locale)} kg" in done["answer"] for key, value in expected.items())
    [chart] = done["charts"]
    assert chart["option"]["xAxis"]["data"] == list(expected)
    assert chart["option"]["series"][0]["data"] == list(expected.values())


@pytest.mark.parametrize("locale,question,refusal", [
    ("zh-CN", "按班组的日均产量是多少？", "无法按所问分组计算日均"),
    ("en-US", "What is the average daily production by shift?", "cannot be calculated for the requested groups"),
    ("it-IT", "Qual è la produzione media giornaliera per reparto?", "Non è possibile calcolare"),
    ("en-US", "What is the average daily production by month, only for A01?", "cannot be calculated for the requested groups"),
    ("en-US", "What is the average daily production by month and product?", "cannot be calculated for the requested groups"),
])
async def test_grouped_daily_average_refuses_unknown_or_ambiguous_scope(monkeypatch, source_rows, locale, question, refusal):
    events, done, prompts, planner = await post(monkeypatch, question, source_rows, locale=locale)
    assert_complete(events, done)
    assert refusal in done["answer"] and not done["charts"] and not prompts and planner
    assert "396" not in done["answer"] and "132" not in done["answer"]


async def test_filtered_daily_average_does_not_return_overall_average(monkeypatch, source_rows):
    question = "What is the average daily production only for product A01?"
    plan = {"intent": "compute", "daily": {"metric": "产量", "stat": ["mean"],
            "filters": [{"col": "产品ID", "op": "==", "value": "A01"}]}}
    expected = number(Decimal(FIXTURE["byCode"]["A01"]) / 90, "en-US")
    answer = f"The daily average production for product A01 is {expected} kg."
    events, done, prompts, planner = await post(
        monkeypatch, question, source_rows, locale="en-US", plans=[plan], answer=answer,
    )
    assert_complete(events, done)
    assert not prompts and not planner and done["source"] == "upload_daily_rollup"
    assert "A01" in done["answer"] and expected in done["answer"] and "396.00" not in done["answer"]


@pytest.mark.parametrize("locale,question,wrong,correct,notice", [
    ("zh-CN", "解释一下产量数据。", "日均产量为 132.00 kg。", "日均产量为 396.00 kg。", "无法核实该日均值"),
    ("en-US", "Explain the production data.", "The average daily production is 132.00 kg.",
     "The daily average production is 396.00 kg.", "That daily average could not be verified"),
    ("it-IT", "Spiega i dati di produzione.", "La produzione media giornaliera è pari a 132,00 kg.",
     "La produzione media giornaliera è pari a 396,00 kg.", "Non è stato possibile verificare"),
])
@pytest.mark.parametrize("bad_claim", [True, False], ids=["row-mean", "day-mean"])
async def test_model_daily_average_guard_on_post_sse(monkeypatch, source_rows, locale, question, wrong, correct, notice, bad_claim):
    async def body():
        yield wrong if bad_claim else correct
        yield "\n"

    executed = []
    plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "calendar", "col": "产量", "window": {"col": "日期"}, "aggregate": "mean_day_total",
    }}
    events, done, prompts, planner = await post(
        monkeypatch, question, source_rows, locale=locale, answer=body(), plans=[plan], executed_outcomes=executed,
    )
    assert_complete(events, done)
    assert not prompts and planner and done.get("source") != "upload_daily_rollup"
    [fact] = executed[0].facts
    assert fact.operation == "mean_day_total" and fact.value == 396 and fact.unit == "kg"
    assert f"{number(396, locale)} kg" in done["answer"] and "日期" in done["answer"]
    assert notice not in done["answer"] and "132" not in done["answer"]
    assert all("132" not in chunk for event, chunk in events if event == "chunk")


@pytest.mark.parametrize("locale,question,expected", [
    ("zh-CN", "「良品率(良品数/抽检件数)」每天平均是多少？", "25.37%"),
    ("en-US", "Daily average for «良品率(良品数/抽检件数)»?", "25.37%"),
    ("it-IT", "Media giornaliera di «良品率(良品数/抽检件数)»?", "25,37%"),
])
async def test_daily_mean_rates_keep_denominator_weights(monkeypatch, locale, question, expected):
    metric = "良品率(良品数/抽检件数)"
    rows = [{"日期": day, metric: good / inspected, "良品数": good, "抽检件数": inspected}
            for day, good, inspected in [
                ("2026-11-03", 1, 1), ("2026-11-03", 10, 100),
                ("2026-11-07", 20, 50), ("2026-11-09", 20, 50),
            ]]
    events, done, prompts, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts and not planner
    assert expected in done["answer"]
    if locale != "zh-CN":
        assert not any("\u3400" <= char <= "\u9fff" for char in done["answer"])
    assert done["charts"][0]["option"]["series"][0]["data"] == pytest.approx([100 * 11 / 101, 40, 40])
