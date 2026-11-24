"""R9 regression through the upload POST/SSE entry and strict planner."""
import json
from unittest.mock import AsyncMock

import pandas as pd
import pytest

from smartbi.services import row_level_qa
from smartbi.services.chat_session_service import ChatSessionService
from smartbi.services.upload_daily_ask import daily_refusal
from tests.test_upload_daily_ask import assert_complete, number, post, source_rows  # noqa: F401


def daily_plan(metric="产量", stats=("mean",), bucket="none", group=None, filters=()):
    return {"intent": "compute", "daily": {
        "metric": metric, "stat": list(stats), "bucket": bucket,
        **({"group_col": group} if group is not None else {}), "filters": list(filters),
    }}


F006_CASES = [
    ("zh-CN", "每个产品的日均产量是多少？", ("mean",), (132, 113.52, 150.48)),
    ("en-US", "What is the average daily production for each product?", ("mean",), (132, 113.52, 150.48)),
    ("it-IT", "Qual è la produzione media giornaliera per ogni prodotto?", ("mean",), (132, 113.52, 150.48)),
    ("zh-CN", "整体日均产量是多少？", ("mean",), (396,)),
    ("en-US", "What is the overall average daily production?", ("mean",), (396,)),
    ("it-IT", "Qual è la produzione media giornaliera complessiva?", ("mean",), (396,)),
    ("zh-CN", "每日产量最高和最低是多少？", ("max", "min"), (416.10, 376.32)),
    ("en-US", "What are the highest and lowest daily production totals?", ("max", "min"), (416.10, 376.32)),
    ("it-IT", "Quali sono i valori massimi e minimi della produzione giornaliera?", ("max", "min"), (416.10, 376.32)),
]


@pytest.mark.parametrize("locale,question,stats,values", F006_CASES)
async def test_f006_production_daily_replay(monkeypatch, source_rows, locale, question, stats, values):
    grouped = len(values) == 3
    plan = daily_plan(stats=stats, bucket="field", group="产品名称") if grouped else daily_plan(stats=stats)
    events, done, prompts, planner = await post(
        monkeypatch, question, source_rows, locale=locale, plans=[plan], answer="Unverified prose",
    )
    assert_complete(events, done)
    assert done["source"] == "upload_daily_rollup" and not prompts
    assert all(number(str(value), locale) in done["answer"] for value in values)
    assert done["charts"] and done["blocks"]
    if grouped:
        assert not planner
    else:
        assert planner and "先对同日明细" in planner[0]
    if not grouped and stats == ("max", "min"):
        observed = done["charts"][0]["option"]["series"][0]["data"]
        assert (len(observed), max(observed), min(observed)) == (90, 416.10, 376.32)
        assert done["blocks"]["conclusion"]["emphasis"] == [f"{number(str(v), locale)} kg" for v in values]


MEAN_PARAPHRASES = {
    "zh-CN": (
        "全表的日均产量是多少？", "请问日均产量的值是多少？", "帮我算一下每日平均产量。",
        "总体产量每日平均是多少？", "每天平均产量，给我报一下。", "查看所选表里的平均日产量。",
        "这张表中产量日平均是多少？", "有记录的天，产量的日均值是多少？", "计算当前表中的日均产量。",
        "每天的产量，平均为多少？", "麻烦告诉我整体产量的日均。", "给出产量的每日平均值。",
    ),
    "en-US": (
        "Give me the overall daily average production.", "Across all recorded days, what was the average daily production?",
        "Show me production per day on average.", "How much production did we get each day, on average?",
        "Report the combined average production per day.", "What was the mean of the daily production values?",
        "Please calculate the average production on a day.", "What do we get on average for daily production?",
        "I want to see the overall average daily production.", "Find the mean production for each day across the table.",
        "Could you tell me the average production per day?", "How much was produced per day on average in the selected table?",
    ),
    "it-IT": (
        "Dammi la media giornaliera complessiva della produzione.", "Quanto vale, in media, la produzione al giorno?",
        "Mostra la produzione media per ogni giorno.", "Vorrei sapere la media della produzione quotidiana.",
        "Calcola la produzione media giornaliera nella tabella.", "Qual è la media dei totali giornalieri di produzione?",
        "Dimmi quanta produzione abbiamo avuto in media al giorno.", "Indica la media complessiva giornaliera della produzione.",
        "Quanta produzione è stata registrata, in media, ogni giorno?", "Quale risulta la produzione giornaliera media?",
        "Mostra il valore medio della produzione giornaliera.", "Nella tabella selezionata, qual è la produzione media al giorno?",
    ),
}
ROWS = [
    {"日期": "2026-08-01", "产品名称": "A", "单位": "公斤", "产量": 7, "良品数": 4},
    {"日期": "2026-08-01", "产品名称": "B", "单位": "公斤", "产量": 12, "良品数": 5},
    {"日期": "2026-08-03", "产品名称": "A", "单位": "公斤", "产量": 15, "良品数": 8},
    {"日期": "2026-08-04", "产品名称": "A", "单位": "公斤", "产量": 4, "良品数": 1},
    {"日期": "2026-08-04", "产品名称": "B", "单位": "公斤", "产量": 3, "良品数": 2},
    {"日期": "2026-09-01", "产品名称": "A", "单位": "公斤", "产量": 3, "良品数": 1},
    {"日期": "2026-09-01", "产品名称": "B", "单位": "公斤", "产量": 12, "良品数": 6},
]


@pytest.mark.parametrize("locale,question", [(locale, q) for locale, qs in MEAN_PARAPHRASES.items() for q in qs])
async def test_same_daily_mean_across_paraphrases(monkeypatch, locale, question):
    events, done, freeform, _ = await post(monkeypatch, question, ROWS, locale=locale, plans=[daily_plan()])
    assert_complete(events, done)
    assert not freeform and number("14", locale) in done["answer"]
    assert done["charts"][0]["option"]["series"][0]["data"] == [19, 15, 7, 15]
    assert done["blocks"]["items"][0]["type"] == "metrics"


@pytest.mark.parametrize("question,plan,expected,scope", [
    ("产品A 的日均产量", daily_plan(filters=[{"col": "产品名称", "op": "==", "value": "A"}]), "7.25", "A"),
    ("8 月每天最高产量", daily_plan(stats=("max",)), "19.00", "8 月"),
    ("分别看看八月和九月，这两个月平均一天各生产了多少？",
     daily_plan(bucket="month"), "15.00", "2026-09"),
    ("整体良品数日均是多少？", daily_plan("良品数"), "6.75", ""),
    ("按月查看产量的单日最高值", daily_plan(stats=("max",), bucket="month"), "19.00", "2026-08"),
    ("请计算每周的日均产量。", daily_plan(bucket="week"), "19.00", "2026-07-27"),
    ("按「产品名称」的单日最低产量是多少？",
     daily_plan(stats=("min",), bucket="field", group="产品名称"), "3.00", "A"),
    ("给出每天产量合计。", daily_plan(stats=("total",)), "19.00", "2026-08-01"),
])
async def test_daily_plan_supported_scopes(monkeypatch, question, plan, expected, scope):
    events, done, freeform, _ = await post(monkeypatch, question, ROWS, plans=[plan])
    assert_complete(events, done)
    assert not freeform and expected in done["answer"] and scope in done["answer"]
    assert done["blocks"] and done["charts"]


@pytest.mark.parametrize("question,plan", [
    ("周末的日均产量", daily_plan()),
    ("产品A 的日均产量", daily_plan()),
    ("What is the average daily production for A?", daily_plan()),
    ("What is the average daily production for 'A'?", daily_plan()),
    ("What is the average daily production for a?", daily_plan()),
    ("整体日均产量是多少？", daily_plan(bucket="month")),
    ("整体日均产量是多少？", daily_plan(stats=("max",))),
    ("整体日均产量是多少？", daily_plan("良品数")),
    ("整体日均产量是多少？", daily_plan("不存在的产量")),
    ("整体日均产量是多少？", daily_plan(filters=[{"col": "产品名称", "op": "==", "value": "A"}])),
    ("计算产品A的日均产量", daily_plan(filters=[{"col": "产品名称", "op": "==", "value": "B"}])),
    ("计算产品Z的日均产量", daily_plan(filters=[{"col": "产品名称", "op": "==", "value": "Z"}])),
    ("计算产品A的日均产量", daily_plan(filters=[{"col": "产品名称", "op": "!=", "value": "A"}])),
    ("每日最高产量和最高良品数", daily_plan(stats=("max",))),
    ("按良品数的日均产量", daily_plan(bucket="field", group="良品数")),
    ("整体不良率日均是多少？", daily_plan("不良率")),
    ("整体日均产量是多少？", {"intent": "compute", "sort_by": "产量", "limit": 1}),
    ("整体日均产量是多少？", {"intent": "none"}),
])
async def test_bad_or_contradictory_plan_refuses_entire_answer(monkeypatch, question, plan):
    rows = [{**row, "不良率": .2} for row in ROWS]
    events, done, freeform, planner = await post(monkeypatch, question, rows, plans=[plan], answer="999.00")
    assert_complete(events, done)
    assert planner and not freeform
    assert done["answer"] == daily_refusal(question, "zh-CN").text
    assert not done["charts"] and not done.get("blocks")


@pytest.mark.parametrize("name", ["A+", "A的", "A→1"])
async def test_filter_cannot_use_prefix_of_product_value(monkeypatch, name):
    rows = [*ROWS, {**ROWS[0], "产品名称": name, "产量": 600}]
    question = f"What is the avg daily production for product {name}?"
    plan = daily_plan(filters=[{"col": "产品名称", "op": "==", "value": "A"}])
    events, done, freeform, planner = await post(monkeypatch, question, rows, locale="en-US", plans=[plan])
    assert_complete(events, done)
    assert planner and not freeform and not done["charts"] and not done.get("blocks")
    assert done["answer"] == daily_refusal(question, "en-US").text


async def test_daily_total_uses_each_day_in_every_output(monkeypatch):
    events, done, freeform, planner = await post(
        monkeypatch, "Give the daily production totals.", ROWS, locale="en-US", plans=[daily_plan(stats=("total",))],
    )
    assert_complete(events, done)
    assert planner and not freeform
    dates = done["charts"][0]["option"]["xAxis"]["data"]
    expected = [19, 15, 7, 15]
    assert done["charts"][0]["option"]["series"][0]["data"] == expected
    table = done["blocks"]["items"][0]
    assert [(row[0], row[1]["value"]) for row in table["rows"]] == list(zip(dates, expected, strict=True))
    assert all(f"{day}: {number(str(value), 'en-US')} kg" in done["answer"] for day, value in zip(dates, expected))


async def test_empty_optional_group_from_planner_keeps_ungrouped_query(monkeypatch):
    plan = daily_plan()
    plan["daily"]["group_col"] = ""
    _, done, freeform, planner = await post(
        monkeypatch, "What is the overall average daily production?", ROWS, locale="en-US", plans=[plan],
    )
    assert planner and not freeform
    assert "14.00 kg" in done["answer"] and done["blocks"] and done["charts"]


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "最高的日均产量是多少？"),
    ("en-US", "What was the maximum daily average production?"),
    ("it-IT", "Qual è il massimo della media giornaliera della produzione?"),
])
async def test_nested_statistics_do_not_claim_two_independent_answers(monkeypatch, locale, question):
    events, done, freeform, planner = await post(
        monkeypatch, question, ROWS, locale=locale, plans=[daily_plan(stats=("mean", "max"))],
    )
    assert_complete(events, done)
    assert planner and not freeform and not done["charts"] and not done.get("blocks")
    assert done["answer"] == daily_refusal(question, locale).text


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "平均下来一天能生产多少公斤？"),
    ("en-US", "How much do we produce on the average day?"),
    ("it-IT", "Quanto produciamo in media in una giornata?"),
    ("en-US", "How much output did we average on Saturdays and Sundays only?"),
    ("en-US", "On what calendar date did production peak?"),
    ("en-US", "Give me the peak-day production."),
    ("zh-CN", "产量达峰的具体日期是什么？"),
    ("it-IT", "In che data la produzione ha raggiunto il picco?"),
    ("en-US", "For each day, give production."),
])
async def test_detected_daily_requests_never_reach_prose(monkeypatch, locale, question):
    events, done, freeform, planner = await post(monkeypatch, question, ROWS, locale=locale, answer="999.00")
    assert_complete(events, done)
    assert planner and not freeform and not done["charts"] and not done.get("blocks")
    assert done["answer"] == daily_refusal(question, locale).text


@pytest.mark.parametrize("question,metric,plan", [
    ("Which day had the highest «Temperature»?", "Temperature", daily_plan("Temperature", ("max",))),
    ("Which day had the highest «Cumulative Production»?", "Cumulative Production",
     daily_plan("Cumulative Production", ("max",))),
    ("What was the highest daily «Shipment Quantity» for the last week?", "Shipment Quantity",
     daily_plan("Shipment Quantity", ("max",))),
    ("What was the highest daily «Shipment Quantity» for B?", "Shipment Quantity",
     daily_plan("Shipment Quantity", ("max",))),
])
async def test_unprovable_daily_scope_or_nonadditive_metric(monkeypatch, question, metric, plan):
    rows = [{"日期": "2026-08-03", metric: value} for value in (12, 15)]
    events, done, freeform, planner = await post(monkeypatch, question, rows, locale="en-US", plans=[plan])
    assert_complete(events, done)
    assert planner and not freeform and not done["charts"]
    assert done["answer"] == daily_refusal(question, "en-US").text


@pytest.mark.parametrize("date_mode", ["missing", "invalid", "single", "missing-row", "duplicate-metric"])
async def test_daily_source_shape(monkeypatch, date_mode):
    source = [dict(row) for row in ROWS]
    question = "整体日均产量是多少？"
    if date_mode == "missing":
        for row in source:
            del row["日期"]
    elif date_mode == "invalid":
        for row in source:
            row["日期"] = "not a date"
    elif date_mode == "single":
        source = source[2::2]
    elif date_mode == "missing-row":
        source.append({**source[0], "日期": None, "产量": 100})
    else:
        for row in source:
            row["产量(千克)"] = row["产量"]
    events, done, freeform, _ = await post(monkeypatch, question, source, plans=[daily_plan()])
    assert_complete(events, done)
    assert not freeform
    if date_mode in {"single", "missing-row"}:
        assert done["charts"]
        points = done["charts"][0]["option"]["series"][0]["data"]
        assert points == ([15, 3, 12] if date_mode == "single" else [19, 15, 7, 15])
    else:
        assert not done["charts"] and done["answer"] == daily_refusal(question, "zh-CN").text


async def test_identical_column_names_refuse():
    frame = pd.DataFrame([["2026-08-01", 10, 20]], columns=["日期", "产量", "产量"])
    request = "整体日均产量是多少？"
    planner = AsyncMock(return_value=json.dumps(daily_plan(), ensure_ascii=False))
    result = await row_level_qa.answer_row_level(request, frame, list(frame.columns), planner, daily_locale="zh-CN")
    assert not result.answer and not result.charts


@pytest.mark.parametrize("parent,plan,wanted", [
    ("整体日均产量是多少？", daily_plan(stats=("min",)), "7.00"),
    ("8 月每天最高产量？", daily_plan(stats=("min",)), "7.00"),
    ("整体日均产量是多少？", daily_plan(stats=("max",)), None),
    ("周末日均产量是多少？", daily_plan(stats=("min",)), None),
])
async def test_daily_followup_respects_parent_scope(monkeypatch, parent, plan, wanted):
    lookup = AsyncMock(return_value={"parent_query": parent, "parent_upload_id": 5301})
    monkeypatch.setattr(ChatSessionService, "lookup", lookup)
    monkeypatch.setattr(ChatSessionService, "upsert", AsyncMock())
    events, done, freeform, planner = await post(
        monkeypatch, "那最低呢", ROWS, request_options={"session_id": "r9-daily-followup"},
        plans=[plan], answer="999.00",
    )
    assert_complete(events, done)
    assert lookup.await_count == 1 and planner and not freeform
    if wanted is None:
        assert not done["charts"] and not done.get("blocks")
        if "周末" in parent:
            assert "无法" in done["answer"] and "周末" in done["answer"] and "999.00" not in done["answer"]
        else:
            assert done["answer"] == daily_refusal("那最低呢", "zh-CN").text
    else:
        assert wanted in done["answer"] and "19.00" not in done["answer"] and done["charts"]


@pytest.mark.parametrize("unit,en,it", [
    ("公斤", "kg", "kg"), ("千克", "kg", "kg"), ("吨", "t", "t"), ("元", "CNY", "CNY"),
    ("件", "pcs", "pz"), ("箱", "boxes", "scatole"), ("袋", "袋", "袋"),
])
@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "每个产品的日均产量是多少？"),
    ("en-US", "What is the average daily production for each product?"),
    ("it-IT", "Qual è la produzione media giornaliera per ogni prodotto?"),
])
async def test_b294_units_match_body_chart_and_blocks(monkeypatch, unit, en, it, locale, question):
    rows = [{**row, "单位": unit} for row in ROWS]
    plan = daily_plan(bucket="field", group="产品名称")
    events, done, freeform, _ = await post(monkeypatch, question, rows, locale=locale, plans=[plan])
    assert_complete(events, done)
    wanted = {"zh-CN": unit, "en-US": en, "it-IT": it}[locale]
    assert not freeform
    assert any(f" {wanted} " in line for line in done["answer"].splitlines())
    assert done["charts"][0]["option"]["yAxis"]["name"] == wanted
    assert done["blocks"]["items"][0]["columns"][1]["unit"] == wanted
    assert f" {wanted}" in done["blocks"]["conclusion"]["emphasis"][0]
