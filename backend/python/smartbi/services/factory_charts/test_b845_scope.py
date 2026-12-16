"""Business planner wire contract and replay regressions."""
import json
import logging
from datetime import date

import pytest

from common import llm_router
from smartbi.api import financial_dashboard as api
from . import conversation
from .test_intent2_scope import decision  # noqa: F401
from .test_native_relative_period import ask, clean_details, harness, pin_today  # noqa: F401


@pytest.mark.parametrize("kind", ["none", "group", "named", "unknown", "abc_1-大X\n" + "z" * 40, None])
def test_subject_token(kind, caplog):
    with caplog.at_level(logging.INFO):
        api._log_business_scope("F006", dict(subjectKind=kind, subjectText="secret question"), None, None)
    line, = [msg for msg in caplog.messages if msg.startswith("factory_scope ")]
    assert "secret question" not in line
    event = json.loads(line.split(" ", 1)[1])
    if kind is None:
        assert event["subjectKindRaw"] == "null"
    elif len(kind) > 24:
        assert event["subjectKind"] == "invalid"
        assert event["subjectKindRaw"] == "abc_?-???" + "z" * 15
    else:
        assert event["subjectKind"] == kind and "subjectKindRaw" not in event


async def test_local_scope_format(decision, monkeypatch):
    seen = []

    async def capture(slot, payload, **kwargs):
        seen.append(llm_router._apply_slot_params(slot, "local_canada", "qwen3:8b", payload))
        raise RuntimeError("offline")

    monkeypatch.setattr(llm_router, "call_chain", capture)
    await conversation.business_scope("Quanti prodotti in ottobre?", "F006",
                                      dict(year=2026, period_type="all", start_month=1, end_month=12), [], [])
    wire, = seen
    assert wire["response_format"]["type"] == "json_schema"
    props = wire["response_format"]["json_schema"]["schema"]["properties"]
    assert set(props["subjectKind"]["enum"]) == {"none", "named", "group", "unknown"}
    assert "end" in props["periods"]["items"]["required"]
    for slot, account in [(llm_router.SLOT.MAPPER, "local_canada"), (llm_router.SLOT.CHART, "other")]:
        assert llm_router._apply_slot_params(slot, account, "qwen3:8b", wire)["response_format"] == {"type": "json_object"}
    assert conversation.planned_subject(dict(subjectKind="other", subjectText=""), "", [], None)[1] == "FA_SUBJECT_KIND"


@pytest.mark.parametrize("month,end", [("2026-10", "31"), ("2024-02", "29"), ("2026-02", "28")])
async def test_single_month_without_end(decision, harness, month, end):
    question = "Quanti prodotti in ottobre?" if month.endswith("10") else "Quanti prodotti in febbraio?"
    label = question.split()[-1][:-1]
    decision[0].update(periodText=label, periods=[dict(start=month, label=label)],
                       metrics=[dict(text=question, unit="", familyId="production.products")])
    harness["rows"] = [(month + "-01", 20), (month + "-" + end, 30)]
    if month.endswith("10"):
        harness["rows"].extend([("2026-09-30", 400), ("2026-11-01", 800)])
    result = await ask(question, year=int(month[:4]), periodType="all")
    assert result["status"] == "answered"
    assert result["period"]["startDate"] == month + "-01"
    assert result["period"]["endDate"] == month + "-" + end
    assert "50" in result["answer"] and "1250" not in result["answer"]


async def test_missing_day_end_does_not_widen(decision):
    decision[0]["periods"] = [dict(start="2026-10-01", label="ottobre")]
    result = await ask("Quanti prodotti in ottobre?", year=2026, periodType="all")
    assert result["reasonCode"] == "FA_PERIOD_INVALID"


@pytest.mark.parametrize("question,quote,month,end", [
    ("Quante vendite abbiamo avuto a ottobre 2026?", "ottobre 2026", "2026-10", "31"),
    ("10月一共生产了多少批，总产量多少公斤", "10月", "2026-10", "31"),
    ("本月采购入库了多少次", "本月", "2026-12", "16"),
    ("现在库存总量是多少？", "", "", ""),
])
async def test_total_without_metric_returns_specific_notice(decision, monkeypatch, question, quote, month, end):
    pin_today(monkeypatch, date(2026, 12, 16))
    decision[0].update(subjectKind="none", subjectText="", periodKind="range" if month else "inherit",
                       periodText=quote, periods=[dict(start=month, end="", label=quote)] if month else [],
                       requiredFilter="", metrics=[dict(text=question, unit="", familyId=None)])
    result = await ask(question, year=2026, periodType="all")
    assert result["status"] == "unavailable" and not result["facts"]
    assert question in result["answer"] and "当前无法提供该指标" in result["answer"]
    if month:
        assert result["period"]["startDate"] == month + "-01"
        assert result["period"]["endDate"] == month + "-" + end


@pytest.mark.parametrize("month", ["2026-10", "2026-09"])
async def test_iso_quote_needs_independent_month_match(decision, month):
    question = "2026年10月产品「演示·酱卤牛肉250g」的销量是多少？"
    decision[0].update(subjectKind="named", subjectText="演示·酱卤牛肉250g", periodText=month,
                       periods=[dict(start=month, end="", label=month)],
                       metrics=[dict(text=question, unit="", familyId="sales.product-quantity-trend")])
    result = await ask(question, year=2026, periodType="all")
    assert result["reasonCode"] == "FA_CATALOG_MISS"
    if month == "2026-10":
        assert result["period"]["endDate"] == "2026-10-31"
    else:
        assert not result["period"].get("endDate")


@pytest.mark.parametrize("complete", [True, False])
async def test_monthly_series_requires_whole_calendar_year(decision, complete):
    question = "2026年每月销售额是多少？"
    months = [dict(start=f"2026-{i:02}", end="", label=str(i)) for i in range(1, 13)]
    if not complete:
        months[1] = months[0]
    decision[0].update(periodText="2026年", periods=months, metrics=[dict(text=question, unit="", familyId=None)])
    result = await ask(question, year=2026, periodType="all")
    if complete:
        assert result["period"]["startDate"] == "2026-01-01"
        assert result["period"]["endDate"] == "2026-12-31"
    else:
        assert result["status"] == "clarification" and not result["facts"]
