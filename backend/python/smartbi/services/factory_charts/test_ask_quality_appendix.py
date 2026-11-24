"""Real-route coverage for the B310 period and purchase receipt follow-up."""
from dataclasses import replace
from datetime import date

import pandas as pd
import pytest

from . import conversation, sources
from .test_exit_guard import choose  # noqa: F401
from .test_native_relative_period import TODAY, ask, clean_details, harness  # noqa: F401


class FrozenDate(date):
    @classmethod
    def today(cls):
        return TODAY


@pytest.mark.parametrize(("question", "locale", "month_start"), [
    ("当前月产量", "zh-CN", "2026-11-01"),
    ("目前月产量多少", "zh-CN", "2026-11-01"),
    ("当前年产量", "zh-CN", None),
    ("本年度产量", "zh-CN", None),
    ("Show output in the current month", "en-US", "2026-11-01"),
    ("Produzione del mese corrente", "it-IT", "2026-11-01"),
])
async def test_current_calendar_period_reaches_the_source(choose, monkeypatch, question, locale, month_start):
    monkeypatch.setattr(conversation, "date", FrozenDate)
    result = await ask(question, locale=locale)
    assert result["status"] == "answered", result["answer"]
    if month_start:
        assert result["period"]["startDate"] == month_start and result["period"]["endDate"] == "2026-11-23"
        assert result["facts"][0]["value"] == "1,160"
    else:
        assert result["period"]["periodType"] == "year" and result["period"]["year"] == 2026


@pytest.mark.parametrize(("question", "locale"), [
    ("当前月上旬产量", "zh-CN"),
    ("Show output for the current year", "en-US"),
    ("Produzione dell’anno corrente", "it-IT"),
])
async def test_unhandled_calendar_modifiers_cannot_widen_to_history(choose, question, locale):
    result = await ask(question, locale=locale)
    assert result["status"] == "clarification"
    assert not result["facts"] and not result["selectedIds"]


@pytest.fixture
def receipt_rows(choose, monkeypatch):
    original = sources.load
    state = {"rows": [], "failed": False}

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        receipts = pd.DataFrame(state["rows"], columns=["日期", "原料", "入库数量", "单位"])
        return ([replace(item, frame=receipts) if item.source.startswith("purchase ·") else item
                 for item in datasets if not (state["failed"] and item.source.startswith("purchase ·"))],
                [*errors, {"source": "purchase", "message": "读取失败"}] if state["failed"] else errors, gaps)

    monkeypatch.setattr(sources, "load", load)
    return state


@pytest.mark.parametrize(("question", "locale", "message"), [
    ("今天采购入库量", "zh-CN", "该期间没有采购入库记录"),
    ("Supplier inbound today", "en-US", "No purchase receipts were recorded for this period"),
    ("Ricezioni da acquisti oggi", "it-IT", "Nessuna registrazione per questo periodo"),
])
async def test_confirmed_empty_purchase_window_is_source_specific(receipt_rows, question, locale, message):
    receipt_rows["rows"] = [("2026-11-22", "物料", 999, "kg")]
    result = await ask(question, locale=locale)
    assert result["status"] == "unavailable" and message in result["answer"]
    assert not result["facts"] and not result["selectedIds"]
    assert "999" not in result["answer"]


async def test_failed_purchase_source_is_not_reported_empty(receipt_rows):
    receipt_rows["failed"] = True
    result = await ask("今天采购入库量")
    assert "没有采购入库记录" not in result["answer"]
    assert result["sourceErrors"] == [{"source": "purchase", "message": "读取失败"}]


async def test_all_purchase_units_are_read_from_the_month_rows(choose, receipt_rows):
    choose["source"] = "purchase"
    receipt_rows["rows"] = [
        ("2026-11-03", "包装", 1032, "个"), ("2026-11-05", "包装", 680, "个"),
        ("2026-11-05", "调味料", 3.5, "kg"), ("2026-11-04", "膜", 8, "卷"),
        ("2026-10-31", "调味料", 999, "kg"),
    ]
    result = await ask("本月采购入库量")
    assert result["status"] == "answered"
    assert {fact["unit"]: fact["value"] for fact in result["facts"]} == {"个": "1,712", "kg": "3.5", "卷": "8"}
    lines = result["answer"].splitlines()
    assert all(any(reading in line for line in lines[1:]) for reading in ("1,712个", "3.5kg", "8卷"))
    assert len(lines) == 4 and "999" not in result["answer"]
