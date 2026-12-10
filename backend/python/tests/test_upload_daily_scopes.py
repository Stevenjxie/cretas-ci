"""Filtered day averages through the upload POST/SSE entry."""
import json
from unittest.mock import AsyncMock

import pandas as pd
import pytest

from smartbi.services.row_level_qa import answer_row_level
from tests.analysis_cache_fixtures import MemoryCache
from tests.test_upload_daily_ask import assert_complete, number, post, source_rows  # noqa: F401
from tests.test_upload_daily_planner import daily_plan


F006 = [
    ("zh-CN", "每个产品的日均产量是多少？", (132, 113.52, 150.48), "产品", 90),
    ("zh-CN", "只看 2026 年 9 月，有生产记录的日子里，平均每天产出多少？", (396.984,), "9 月", 30),
    ("en-US", "For October 2026, how much production did we record on the average day?", (395.2025806451613,), "October 2026", 31),
    ("it-IT", "Limitando il calcolo a settembre 2026, quanto si produceva in media al giorno?", (396.984,), "settembre 2026", 30),
    ("zh-CN", "只把 B01 的记录算进去，按天合计后的平均产量是多少？", (113.52,), "B01", 90),
    ("en-US", "Taking only A01, what production quantity did we average per day?", (132,), "A01", 90),
    ("it-IT", "Solo per il codice C01, qual era la quantità prodotta media al giorno?", (150.48,), "C01", 90),
]


def assert_scope(done, locale, values, scope, days, unit="kg"):
    blocks = json.dumps(done["blocks"], ensure_ascii=False)
    label = f"{days} " + {"zh-CN": "天", "en-US": "days", "it-IT": "giorni"}[locale]
    assert label in done["answer"] and label in blocks
    assert scope in done["answer"] and scope in blocks
    if len(values) > 1:
        table = next(item for item in done["blocks"]["items"] if item["type"] == "table")
        assert table["columns"][1]["unit"] == unit
        assert {row[1]["value"] for row in table["rows"]} == set(values)
        assert all(row[2]["value"] == days for row in table["rows"])
    for value in values:
        display = number(str(value), locale)
        assert display + (f" {unit}" if unit else "") in done["answer"]
        assert display in blocks
    assert done["charts"] and done["source"] == "upload_daily_rollup"


@pytest.mark.parametrize("locale,question,values,scope,days", F006)
async def test_f006_receipt_replay(monkeypatch, source_rows, locale, question, values, scope, days):
    events, done, prose, planner = await post(monkeypatch, question, source_rows, locale=locale)
    assert_complete(events, done)
    assert not prose and not planner
    assert_scope(done, locale, values, scope, days)


ROWS = [
    {"日期": "2026-01-28", "产品ID": "#A010", "产品名称": "Green Tea Lemon", "产量": 100, "良品数": 90},
    {"日期": "2026-01-29", "产品ID": "#A01", "产品名称": "Green Tea", "产量": 10, "良品数": 9},
    {"日期": "2026-01-29", "产品ID": "#a01", "产品名称": "Green Tea", "产量": 14, "良品数": 12},
    {"日期": "2026-01-30", "产品ID": "#ZA01", "产品名称": "Iced Green Tea", "产量": 40, "良品数": 38},
    {"日期": "2026-02-01", "产品ID": "#Ａ０１", "产品名称": "Ｇｒｅｅｎ Tea", "产量": 20, "良品数": 19},
    {"日期": "2026-02-01", "产品ID": "#B01", "产品名称": "Black Tea", "产量": 8, "良品数": 7},
    {"日期": "2026-02-03", "产品ID": "#B01", "产品名称": "Black Tea", "产量": 16, "良品数": 14},
    {"日期": "2026-02-05", "产品ID": "#C01", "产品名称": "White Tea", "产量": 45, "良品数": 42},
    {"日期": "2026-03-01", "产品ID": "#C01", "产品名称": "White Tea", "产量": 55, "良品数": 52},
]
ROWS = [{**row, "销售额": row["产量"] * 10, "单位": "公斤"} for row in ROWS]

PARAPHRASES = [
    ("zh-CN", "2026年2月的日均产量是多少？", 89 / 3, "2026年2月", 3),
    ("zh-CN", "二月日均产量是多少？", 89 / 3, "2月", 3),
    ("zh-CN", "从2026-01-29到2026-02-03的日均产量是多少？", 27, "2026-01-29 – 2026-02-03", 4),
    ("zh-CN", "只算产品编码为ａ０１，日均产量是多少？", 22, "a01", 2),
    ("zh-CN", "产品名称为「Black Tea」的日均产量是多少？", 12, "Black Tea", 2),
    ("zh-CN", "限定在 2026-03，平均每天产量是多少？", 55, "2026-03", 1),
    ("en-US", "In February 2026, what was the daily average production?", 89 / 3, "February 2026", 3),
    ("en-US", "What was the average daily production during February?", 89 / 3, "February", 3),
    ("en-US", "How much production per day on average from 2026-01-29 to 2026-02-03?", 27, "2026-01-29 – 2026-02-03", 4),
    ("en-US", "Considering only a01, what is the average daily production?", 22, "a01", 2),
    ("en-US", "What is the average daily production for product name “Black Tea”?", 12, "Black Tea", 2),
    ("en-US", "What is the daily average production for SKU C01?", 50, "C01", 2),
    ("it-IT", "Nel febbraio 2026, qual è la produzione media giornaliera?", 89 / 3, "febbraio 2026", 3),
    ("it-IT", "Qual è la produzione media giornaliera di febbraio?", 89 / 3, "febbraio", 3),
    ("it-IT", "Dal 1 al 3 febbraio 2026, qual è la produzione media giornaliera?", 22, "2026-02-01 – 2026-02-03", 2),
    ("it-IT", "Solo A01, quanta produzione in media al giorno?", 22, "A01", 2),
    ("it-IT", "Qual è la produzione media giornaliera per il prodotto con nome «Black Tea»?", 12, "Black Tea", 2),
    ("it-IT", "Solo per il codice c01, qual è la media giornaliera della produzione?", 50, "c01", 2),
]

# Independently authored by the reviewer before viewing implementation.
BLIND_PASS = [
    ("zh-CN", "根据上传表，2026 年 2 月的日均销售额是多少？", 890 / 3, "2026 年 2 月", 3),
    ("zh-CN", "产品编码恰好是 A01 的商品，在整张上传表里的日均销售额是多少？", 220, "A01", 2),
    ("en-US", "What was the average daily sales amount from January 29 through February 3, 2026, inclusive?",
     270, "2026-01-29 – 2026-02-03", 4),
    ("it-IT", "Qual è l’importo medio giornaliero delle vendite del prodotto con nome esatto “Green Tea” nell’intero file caricato?",
     220, "Green Tea", 2),
]
BLIND_REFUSE = [
    ("en-US", "What was the average daily sales amount for product code B01 in April 2026?", ("B01", "April 2026")),
    ("it-IT", "Qual è l’importo medio giornaliero delle vendite del prodotto con codice esatto C01 dal 10 al 12 maggio 2026 inclusi?",
     ("C01", "2026-05-10 – 2026-05-12")),
]


@pytest.mark.parametrize("locale,question,value,scope,days", PARAPHRASES + BLIND_PASS + [
    ("en-US", "What is the average daily production between February 1 and February 3?", 22,
     "2026-02-01 – 2026-02-03", 2),
])
async def test_natural_scopes(monkeypatch, locale, question, value, scope, days):
    events, done, prose, planner = await post(monkeypatch, question, ROWS, locale=locale)
    assert_complete(events, done)
    assert not prose and not planner
    unit = "" if (locale, question, value, scope, days) in BLIND_PASS else "公斤" if locale == "zh-CN" else "kg"
    assert_scope(done, locale, (value,), scope, days, unit=unit)


@pytest.mark.parametrize("locale,question,evidence", BLIND_REFUSE + [
    ("zh-CN", "除了 B01，日均产量是多少？", ("除了 B01",)),
    ("en-US", "Taking only B01, what is average daily production for shift B?", ("shift B",)),
    ("en-US", "What is the average daily production and sales amount for SKU B01?", ("SKU B01",)),
    ("it-IT", "Solo per il codice Z99, qual è la produzione media giornaliera?", ("Z99", "non è presente nella fonte")),
    ("en-US", "What is the average daily production from December 29, 2025 to February 1, 2026?", ("December", "February")),
    ("zh-CN", "2026年4月的日均产量是多少？", ("2026年4月", "没有有效记录")),
    ("zh-CN", "2026年6月到2026年5月的日均产量是多少？", ("2026年6月", "2026年5月")),
    ("zh-CN", "8 月到 9 月的日均产量", ("8 月", "9 月")),
    ("en-US", "What is the average daily production in February?", ("February",)),
    ("zh-CN", "每日日均蒸汽压力是多少？", ("蒸汽压力",)),
    ("en-US", "What was the daily average steam pressure?", ("steam pressure",)),
    ("it-IT", "Qual è la pressione del vapore media giornaliera?", ("pressione del vapore",)),
])
async def test_scope_refuses_without_partial_answer(monkeypatch, locale, question, evidence):
    rows = [*ROWS, {**ROWS[0], "日期": "2025-02-02"}] if question.endswith("in February?") else ROWS
    events, done, prose, _ = await post(monkeypatch, question, rows, locale=locale, answer="999.00 kg")
    assert_complete(events, done)
    assert not prose and not done["charts"] and "999.00" not in done["answer"]
    assert not done.get("blocks") or done["blocks"]["items"][0]["kind"] == "fields"
    for literal in evidence:
        assert literal.casefold() in done["answer"].casefold()


@pytest.mark.parametrize("locale,question,month", [
    ("zh-CN", "2026年2月，产品B01的日均产量是多少？", "2026年2月"),
    ("en-US", "What is the average daily production for product code B01 in February 2026?", "February 2026"),
    ("it-IT", "Qual è la produzione media giornaliera del prodotto con codice B01 nel febbraio 2026?", "febbraio 2026"),
])
async def test_product_and_month_intersection_uses_only_its_recorded_days(monkeypatch, locale, question, month):
    rows = [*ROWS, {**ROWS[5], "日期": "2026-03-02", "产量": 999},
            {**ROWS[5], "产量": 4}, {**ROWS[5], "日期": "2026-02-04", "产量": None}]
    events, done, prose, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert not prose and not planner
    assert_scope(done, locale, (14,), month, 2, unit="公斤" if locale == "zh-CN" else "kg")
    assert "B01" in done["answer"]
    [chart] = done["charts"]
    assert chart["option"]["xAxis"]["data"] == ["2026-02-01", "2026-02-03"]
    assert chart["option"]["series"][0]["data"] == [12, 16]


async def test_daily_mean_with_bare_product_code_and_month(monkeypatch):
    question = "B01 在 2026 年 2 月的日均产量是多少？"
    rows = [*ROWS, {**ROWS[5], "日期": "2026-03-02", "产量": 999}]
    events, done, prose, planner = await post(monkeypatch, question, rows)
    assert_complete(events, done)
    assert not prose and not planner
    assert_scope(done, "zh-CN", (12,), "2026 年 2 月", 2, unit="公斤")
    assert "B01" in done["answer"]


async def test_bare_product_with_unresolved_extra_condition_refuses(monkeypatch):
    question = "B01 在 2026 年 2 月夜班的日均产量是多少？"
    events, done, prose, planner = await post(monkeypatch, question, ROWS)
    assert_complete(events, done)
    assert not prose and not planner
    assert "夜班" in done["answer"] and not done["charts"]


@pytest.mark.parametrize("operation,plan,expect_answer", [
    ("legal", daily_plan(filters=[{"col": "产品ID", "op": "==", "value": "A01"}]), True),
    ("legal-stored-code", daily_plan(filters=[{"col": "产品ID", "op": "==", "value": "#ａ０１"}]), True),
    ("illegal", daily_plan(filters=[{"col": "产品ID", "op": "!=", "value": "A01"}]), False),
    ("contradiction", daily_plan(filters=[{"col": "产品ID", "op": "==", "value": "B01"}]), False),
    ("omitted", daily_plan(), False),
])
async def test_scoped_planner_stub(operation, plan, expect_answer):
    call = AsyncMock(return_value=json.dumps(plan))
    frame = pd.DataFrame(ROWS)
    result = await answer_row_level(
        "Taking only A01, what production quantity did we average per day?",
        frame, list(frame), call, daily_locale="en-US",
    )
    assert ("22.00 kg" in (result.answer or "")) == expect_answer
    assert call.await_count == (1 if expect_answer else 2)
    if not expect_answer:
        assert result.kind == "uncomputed" and not result.answer and not result.charts


@pytest.mark.parametrize("locale,question,unit", [
    ("zh-CN", "良品数合计是多少？", "公斤"),
    ("en-US", "What is the total «良品数»?", "kg"),
    ("it-IT", "Qual è il totale di «良品数»?", "kg"),
])
async def test_good_count_total_uses_unique_row_unit(monkeypatch, locale, question, unit):
    events, done, prose, planner = await post(monkeypatch, question, ROWS, locale=locale)
    assert_complete(events, done)
    assert not prose and not planner
    expected = f"{number(str(sum(row['良品数'] for row in ROWS)), locale)} {unit}"
    assert expected in done["answer"] and expected in json.dumps(done["blocks"], ensure_ascii=False)
    assert "良品数" in done["answer"]


async def test_old_deterministic_cache_key_does_not_supply_new_answer(monkeypatch):
    from smartbi.services.answer_blocks import result_key

    cache = MemoryCache()
    question = "What is the average daily production for SKU A01?"

    def old_key(*args, **kwargs):
        return result_key(*args, **{**kwargs, "model_version": "deterministic-v4"})

    with monkeypatch.context() as old:
        old.setattr("smartbi.services.answer_blocks.result_key", old_key)
        _, prior, _, _ = await post(old, question, ROWS, locale="en-US", cache=cache)
    _, current, _, _ = await post(monkeypatch, question, ROWS, locale="en-US", cache=cache)
    _, repeated, _, _ = await post(monkeypatch, question, ROWS, locale="en-US", cache=cache)
    assert not prior["cacheHit"] and not current["cacheHit"] and repeated["cacheHit"]
    assert prior["cacheToken"] != current["cacheToken"] == repeated["cacheToken"]
    assert repeated["blocks"] == current["blocks"]
