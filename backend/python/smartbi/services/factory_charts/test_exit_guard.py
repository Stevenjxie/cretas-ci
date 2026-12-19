"""HTTP regressions for the factory question's selected sources and periods."""
import json
import os
from pathlib import Path

import pandas as pd
import pytest

from common.smartbi_analysis_cache import AnalysisScope
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

from . import conversation, native_period, sources
from .engine import Dataset
from .test_native_relative_period import ROWS, ask, clean_details, harness  # noqa: F401


PERIOD_CASES = [
    ("zh-CN", word) for word in (
        "10月上旬", "10月前半月", "8月以来", "过去三个月", "前三个月", "过去一年",
        "10-01到10-15", "10.1-10.15", "1号到15号", "上半月", "月初", "Q3",
    )
] + [
    ("en-US", "the season before the last holiday"),
    ("en-US", "last two weeks"),
    ("en-US", "year to date"),
    ("it-IT", "settimana passata"),
    ("it-IT", "quest’anno"),
]


@pytest.fixture
def choose(harness, monkeypatch):
    original_load = sources.load
    state = {"source": "production", "selections": [], "finished_inbound_day": None}
    harness["rows"].extend([("2026-10-15", 40), ("2026-09-15", 20)])

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        for dataset in datasets:
            if dataset.source.startswith("production ·"):
                dataset.frame["良品数"] = dataset.frame["产量"]
                dataset.frame["材料成本"] = 2
                dataset.frame["人工成本"] = 3
                dataset.frame["设备成本"] = 0
                dataset.frame["其他成本"] = 0
                dataset.frame["总成本"] = 5
                dataset.frame["币种"] = "CNY"
        rows = ROWS + [("2026-10-15", 40), ("2026-10-16", 20)]
        receipts = pd.DataFrame([{"日期": day, "原料": "盐", "入库数量": 7, "采购金额": 20, "单位": "kg"}
                                 for day, _ in rows])
        datasets.append(Dataset(receipts, "purchase · fixture"))
        if state["finished_inbound_day"]:
            datasets.append(Dataset(pd.DataFrame([{
                "日期": state["finished_inbound_day"], "产品": "演示产品A", "入库数量": 99, "单位": "kg",
            }]), "finished-goods-inbound · fixture"))
        shipments = pd.DataFrame([
            {"日期": day, "发货行ID": f"item-{i}", "发货单ID": f"order-{i}", "成品批次ID": f"batch-{i}",
             "产品ID": product, "发货数量": amount, "发货单位": "袋", "发货状态": "SHIPPED",
             "批次工厂ID": "F006", "批次产品ID": product, "批次单位": "袋", "数量": amount, "数量单位": "袋",
             "产品（单位）": f"演示产品{product}（袋）", "关系来源": "DIRECT", "事实限定": "已发货"}
            for i, (day, amount) in enumerate(rows) for product in "AB"
        ])
        datasets.append(Dataset(shipments, "finished-goods-shipment · fixture"))
        margins = pd.DataFrame([{"日期": day, "收入": 100, "成本": 90, "品类": cat}
                                for day, _ in rows for cat in ("甲", "乙")])
        datasets.append(Dataset(margins, "finance · fixture", sheet_name="利润现金表（万元）"))
        return datasets, errors, gaps

    async def plan(_question, catalog, *_args, **_kwargs):
        source, _, family = state["source"].partition(":")
        if source == "production" and not family:
            family = "production.products"
        candidate = next((item for item in catalog if item["sourceKey"] == source
                          and (not family or family in item["familyId"])), None)
        if not candidate:
            return [], {"mode": "unavailable", "reason": "fixture has no selected source"}
        state["selections"].append(candidate["id"])
        return [candidate["id"]], {"mode": "rule"}

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr(conversation, "plan", plan)
    return state


@pytest.mark.parametrize(("locale", "period"), PERIOD_CASES)
async def test_unconsumed_period_is_quoted(choose, locale, period):
    question = {"zh-CN": f"综合分析{period}产量", "en-US": f"Show production in {period}.",
                "it-IT": f"Mostra la produzione {period}."}[locale]
    result = await ask(question, locale=locale)
    assert result["status"] == "clarification", result
    assert period in result["answer"] or period in {"10月上旬", "10月前半月", "8月以来"} and (
        period.removeprefix("10月").removeprefix("8月") in result["answer"]
    )
    assert result["selectedIds"] == [] and result["facts"] == []


@pytest.mark.parametrize(("question", "locale"), [
    ("Mostra le entrate in magazzino questo mese", "it-IT"),
    ("Show outbound shipments", "en-US"),
    ("采购情况如何", "zh-CN"),
    ("产量和入库情况", "zh-CN"),
])
async def test_wrong_source_requests_rephrase_after_selection(choose, question, locale):
    result = await ask(question, locale=locale)
    assert choose["selections"], "the original planner must have selected a chart"
    assert result["status"] == "clarification", result
    assert result["selectedIds"] == [] and result["facts"] == []
    assert {"it-IT": "riformul", "en-US": "rephrase", "zh-CN": "换一种说法"}[locale] in result["answer"].lower()
    assert result["followUpQuestions"]


@pytest.mark.parametrize(("question", "locale"), [
    ("本月发货量", "zh-CN"),
    ("Shipments this month", "en-US"),
    ("Spedizioni di questo mese", "it-IT"),
    ("Entrate in magazzino questo mese", "it-IT"),
])
async def test_missing_object_evidence_does_not_suggest_the_same_question(choose, question, locale):
    result = await ask(question, locale=locale)

    assert choose["selections"], "the planner selected an unrelated production chart"
    assert result["status"] == "clarification"
    assert not result["facts"] and not result["selectedIds"]
    assert question not in result["answer"]
    assert result["followUpQuestions"] == []


async def test_monthly_shipment_question_still_answers_with_matching_evidence(choose):
    choose["source"] = "finished-goods-shipment"
    result = await ask("本月发货量")

    assert result["status"] == "answered"
    assert result["facts"]
    assert result["recommendations"][0]["source"] == "finished-goods-shipment · fixture"
    assert result["period"]["startDate"] == "2026-11-01"


async def test_matching_receipt_chart_is_selected_before_guard(choose):
    choose["source"] = "purchase"
    result = await ask("Entrate in magazzino questo mese", locale="it-IT")
    assert result["status"] == "answered"
    assert result["selectedIds"] == choose["selections"]
    assert result["recommendations"][0]["source"] == "purchase · fixture"
    assert result["period"]["startDate"] == "2026-11-01"
    assert result["period"]["endDate"] == "2026-11-23"


async def test_followup_all_default_does_not_override_foreign_period(choose):
    choose["source"] = "purchase"
    first = await ask("Entrate in magazzino", locale="it-IT")
    result = await ask("Entrate in magazzino oggi", locale="it-IT",
                       contextId=first["contextId"], periodType="all")
    assert result["status"] == "answered"
    assert result["period"]["startDate"] == result["period"]["endDate"] == "2026-11-23"
    assert len(result["facts"]) == 1
    assert result["facts"][0]["source"] == "purchase · fixture"
    assert result["facts"][0]["value"] == "7"


async def test_partial_period_correction_reaches_same_month(choose):
    first = await ask("10月上旬产量")
    assert first["status"] == "clarification"
    bare = await ask("产量多少", contextId=first["contextId"])
    assert bare["status"] == "clarification"
    corrected = await ask("10月产量", contextId=first["contextId"])
    assert corrected["status"] == "answered"
    assert corrected["period"]["startMonth"] == corrected["period"]["endMonth"] == 10


@pytest.mark.parametrize("question", [
    "目前月产量多少", "当前月产量", "目前周转天数", "最近周转天数", "当前周期产量", "目前年产量",
    "以前月产量怎么查", "之前周转天数", "前月产量", "前周产量",
])
async def test_r2_calendar_words_do_not_consume_part_of_a_word(choose, question):
    assert native_period.unconsumed_period(question, (), bounded=False) is None
    result = await ask(question)
    assert result["status"] == "answered", result
    assert result["selectedIds"] == choose["selections"]


@pytest.mark.parametrize("question", [
    "规格1.5-2.5kg的产品产量", "1.5-2.5公斤装产量", "5-10袋装产量", "12/24盒装产量",
])
async def test_r2_package_specification_is_not_a_period(choose, question):
    assert native_period.unconsumed_period(question, (), bounded=False) is None
    result = await ask(question)
    assert result["status"] == "answered", result
    assert result["selectedIds"] == choose["selections"]


@pytest.mark.parametrize("apostrophe", ["'", "’"])
@pytest.mark.parametrize("expression", ["quest{a}anno", "quell{a}anno", "l{a}anno scorso", "dell{a}anno scorso"])
async def test_r2_italian_year_keeps_original_apostrophe(choose, apostrophe, expression):
    period = expression.format(a=apostrophe)
    result = await ask(f"Vendite {period}", locale="it-IT")
    assert result["status"] == "clarification"
    assert f"«{period}»" in result["answer"]
    assert not result["selectedIds"] and not result["facts"]


@pytest.mark.parametrize(("question", "locale", "label"), [
    ("今天采购入库量", "zh-CN", "采购入库数量"),
    ("Supplier inbound today", "en-US", "Purchase receipt quantity"),
    ("Entrate in magazzino oggi", "it-IT", "Quantità ricevuta da acquisti"),
])
async def test_r2_single_day_fact_names_purchase_receipts(choose, question, locale, label):
    result = await ask(question, locale=locale)
    assert result["status"] == "answered"
    assert [(fact["label"], fact["value"], fact["source"]) for fact in result["facts"]] == [
        (label, "7", "purchase · fixture"),
    ]


async def test_r2_unqualified_inbound_with_finished_goods_uses_planner(choose):
    choose["finished_inbound_day"] = "2026-11-23"
    result = await ask("Entrate in magazzino oggi", locale="it-IT")
    assert choose["selections"], "the same-day finished-goods receipt must leave the turn on the normal planner path"
    assert result["status"] == "clarification"
    assert not result["facts"]


async def test_r2_qualified_purchase_with_finished_goods_keeps_purchase_fact(choose):
    choose["finished_inbound_day"] = "2026-11-23"
    result = await ask("今天采购入库量")
    assert result["status"] == "answered"
    assert [fact["value"] for fact in result["facts"]] == ["7"]


R2_JOINT_CONTROLS = (
    ("zh-CN", "综合看成本和毛利", "production:cost.unit"),
    ("zh-CN", "同时看销售和毛利", "finance:finance.margin.amount"),
    ("it-IT", "confronta costi e vendite", "production:cost.unit"),
)


async def test_r2_joint_wording_matches_main(choose):
    result = {}
    for locale, question, source in R2_JOINT_CONTROLS:
        choose["source"] = source
        data = await ask(question, locale=locale)
        result[question] = {
            "status": data["status"], "sources": [item["source"] for item in data["recommendations"]],
            "answer": data["answer"],
        }
    if path := os.getenv("EXIT_GUARD_R2_RECORD_MAIN"):
        Path(path).write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n",
                              encoding="utf-8", newline="\n")
        return
    fixture = Path(__file__).with_name("fixtures") / "exit_guard_r2_joint_main.json"
    # The recorded sources and status still apply with the current aggregate labels.
    expected_controls = json.loads(fixture.read_text(encoding="utf-8"))
    # B293 removes only the repeated single-chart heading. Compare the
    # entire response against the recorded main data, including every value.
    for control in expected_controls.values():
        answer = control["answer"]
        if answer.count("需关注：") == 2 and "分析：需关注：" in answer:
            assert answer.count("；需关注：") == 1
            control["answer"] = answer.replace("；需关注：", "；", 1)
    assert result == expected_controls


@pytest.mark.parametrize(("question", "locale", "start"), [
    ("当月产量", "zh-CN", "2026-11-01"),
    ("Show output in the current month", "en-US", "2026-11-01"),
    ("这个月产量", "zh-CN", "2026-11-01"),
    ("最近两个星期产量", "zh-CN", "2026-11-10"),
])
async def test_supported_period_is_used(choose, question, locale, start):
    result = await ask(question, locale=locale)
    assert result["status"] == "answered", result
    assert result["period"]["startDate"] == start and result["period"]["endDate"] == "2026-11-23"


CONTROLS = {
    "zh-CN": (
        ("产量多少", "production"), ("看良品率", "production:production.quality"), ("入库多少", "purchase"),
        ("出库多少", "finished-goods-shipment"), ("当前库存多少", "inventory"),
        ("库存排行", "inventory"), ("库存最多的原料", "inventory"), ("哪些物料库存不足", "inventory"),
        ("采购情况", "purchase"), ("发货情况", "finished-goods-shipment"),
        ("成本多少", "production:cost.unit"), ("毛利如何", "finance:finance.margin.amount"), ("本月产量", "production"),
        ("上月产量", "production"), ("昨天产量", "production"), ("最近7天产量", "production"),
        ("10月采购", "purchase"), ("2026年产量", "production"), ("产量和库存", "inventory"),
        ("Q3产量", "production"), ("Q3产品的产量", "production"), ("2026 新品产量", "production"),
        ("2026-13-45 的产量", "production"), ("3月31日60件新品产量", "production"),
    ),
    "en-US": (
        ("Show output", "production"), ("Show good yield", "production:production.quality"),
        ("Inbound receipts", "purchase"), ("Outbound shipments", "finished-goods-shipment"),
        ("How much stock is available now?", "inventory"), ("Inventory ranking", "inventory"),
        ("Which materials have the most stock?", "inventory"), ("Which materials are low on stock?", "inventory"),
        ("Purchase overview", "purchase"), ("Shipments overview", "finished-goods-shipment"),
        ("Unit cost", "production:cost.unit"), ("Gross margin", "finance:finance.margin.amount"), ("Output in 2026年", "production"),
        ("Stock this month", "inventory"), ("Output last month", "production"), ("Output current month", "production"),
        ("Output yesterday", "production"), ("Output last 7 days", "production"),
        ("May I see output for the mar dec set?", "production"), ("Production and inventory", "inventory"),
    ),
    "it-IT": (
        ("Mostra la produzione", "production"), ("Qual è la resa?", "production:production.quality"),
        ("Entrate in magazzino", "purchase"), ("Uscite dal magazzino", "finished-goods-shipment"),
        ("Quanto c'è in magazzino?", "inventory"), ("Classifica delle giacenze", "inventory"),
        ("Quali materiali hanno più giacenza?", "inventory"), ("Quali materiali hanno scorte insufficienti?", "inventory"),
        ("Riepilogo acquisti", "purchase"), ("Riepilogo spedizioni", "finished-goods-shipment"),
        ("Costo unitario", "production:cost.unit"), ("Margine lordo", "finance:finance.margin.amount"),
        ("Produzione ieri", "production"), ("Mostra produzione ultimi 7 giorni", "production"),
        ("Produzione questo mese", "production"), ("Produzione e inventario", "inventory"),
    ),
}
EXPECTED_WINDOW = {
    "Output last month": ("2026-10-01", "2026-10-31"),
    "Output current month": ("2026-11-01", "2026-11-23"),
    "Output yesterday": ("2026-11-22", "2026-11-22"),
    "Output last 7 days": ("2026-11-17", "2026-11-23"),
    "Produzione ieri": ("2026-11-22", "2026-11-22"),
    "Mostra produzione ultimi 7 giorni": ("2026-11-17", "2026-11-23"),
    "Produzione questo mese": ("2026-11-01", "2026-11-23"),
}


async def test_same_fixture_as_main(choose, monkeypatch):
    path = Path(__file__).with_name("fixtures") / "exit_guard_main_512d61c854.json"
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23T09:00:00+08:00")
    observed = {}
    readings = {}
    for locale, examples in CONTROLS.items():
        for question, source in examples:
            choose["source"] = source
            scope = {"periodType": "month_range", "startMonth": 7, "endMonth": 9} if question == "Q3产量" else {}
            result = await ask(question, locale=locale, **scope)
            readings[question] = (locale, [(fact["value"], fact["unit"]) for fact in result["facts"]])
            observed[question] = {
                "status": result["status"], "answer": result["answer"],
                "sources": [item["source"] for item in result["recommendations"]],
                "period": result["period"],
            }
    if os.getenv("EXIT_GUARD_RECORD_MAIN") == "1":
        Path(os.environ["EXIT_GUARD_BASELINE"]).write_text(
            json.dumps(observed, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="\n")
        return
    if observed_path := os.getenv("EXIT_GUARD_OBSERVED"):
        Path(observed_path).write_text(json.dumps(observed, ensure_ascii=False, indent=2) + "\n",
                                      encoding="utf-8")
    main = json.loads(path.read_text(encoding="utf-8"))
    # The single-month label is deliberately shortened; preserve every other
    # field in the recorded main-branch comparison.
    for question, label in {"10月采购": "2026年10月", "3月31日60件新品产量": "2026年3月"}.items():
        main[question]["period"]["label"] = label
    # B293 removes only the repeated single-chart heading. Compare the
    # entire response against the recorded main data, including every value.
    for control in main.values():
        answer = control["answer"]
        if answer.count("需关注：") == 2 and "分析：需关注：" in answer:
            assert answer.count("；需关注：") == 1
            control["answer"] = answer.replace("；需关注：", "；", 1)
    assert main.keys() == observed.keys()
    for question, result in observed.items():
        if question in EXPECTED_WINDOW:
            assert main[question]["period"]["periodType"] == "all", question
            assert (result["period"]["startDate"], result["period"]["endDate"]) == EXPECTED_WINDOW[question], question
        elif stock_listing_snapshot(question):
            expected = main[question]
            assert {key: value for key, value in result.items() if key != "answer"} == {
                key: value for key, value in expected.items() if key != "answer"
            }, question
            locale, facts = readings[question]
            assert facts == [("17,000", "kg")]
            assert conversation.render_quantity("17,000", "kg", locale) in expected["answer"]
            lead = result["answer"].splitlines()[0]
            if native_period.stock_listing_mode(question) == "low":
                assert any(message in lead for message in (
                    "没有设置最低库存", "No minimum stock levels", "Non sono impostate soglie minime",
                )), question
            else:
                assert "盐" in lead and conversation.render_quantity("9,000", "kg", locale) in lead, question
            assert all(line.count("需关注：") <= 1 for line in result["answer"].splitlines())
        else:
            assert result == main[question], question


def stock_listing_snapshot(question):
    return question in {
        "库存排行", "库存最多的原料", "哪些物料库存不足",
        "Inventory ranking", "Which materials have the most stock?", "Which materials are low on stock?",
        "Classifica delle giacenze", "Quali materiali hanno più giacenza?",
        "Quali materiali hanno scorte insufficienti?",
    }


def test_restaurant_upload_branch_matches_main_word_for_word():
    from smartbi.services.materialized_analytics.tests.test_factory_wording_and_monthly_regroup import (
        Domain, MonthlyTrend, PolarsBackend, _rows, _schema,
    )

    path = Path(__file__).with_name("fixtures") / "ask_quality_main_restaurant.json"
    baseline = json.loads(path.read_text(encoding="utf-8"))
    result = MonthlyTrend().run(PolarsBackend.from_rows(_rows([100, 1000, 900, 950])), _schema(Domain.RESTAURANT))
    assert result.applies and result.insight_text == baseline["insight_text"]


async def test_stale_wrong_object_and_all_history_plans_are_bypassed(harness, monkeypatch, analysis_cache):
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "admin"))
    object_question = "Entrate in magazzino questo mese"
    period_question = "Show production in the season before the last holiday."
    locale = {object_question: "it-IT", period_question: "en-US"}

    with monkeypatch.context() as original:
        original.setattr(native_period, "business_objects", lambda _: set())
        original.setattr(native_period, "unconsumed_period", lambda *args, **kwargs: None)
        for question in (object_question, period_question):
            first = await ask(question, locale=locale[question])
            assert first["status"] == "answered" and first["cacheToken"]
            assert (await ask(question, locale=locale[question]))["cacheHit"]

    for question in (object_question, period_question):
        before = harness["model_calls"]
        for _ in range(2):
            guarded = await ask(question, locale=locale[question])
            assert guarded["status"] == "clarification"
            assert not guarded["cacheHit"] and "cacheToken" not in guarded
        assert harness["model_calls"] == before + 2  # Both refusals bypassed the old plan.

    normal = "Show total production"
    assert not (await ask(normal, locale="en-US"))["cacheHit"]
    assert (await ask(normal, locale="en-US"))["cacheHit"]
