"""Regression checks for R3 through the authenticated upload POST and ASGI SSE."""

import asyncio
from contextvars import ContextVar
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r3b import FILM_FIELDS, FILM_PLAN, FILM_Q, film_rows
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401


@pytest.fixture(autouse=True)
def no_remote_templates(monkeypatch, analysis_cache):
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))


def assert_stream_body(events, done):
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


@pytest.mark.parametrize("filters,expected", [
    ([], "近一半"),
    ([{"col": "日期", "op": "==", "value": "2026-10"}], "39.1%"),
    ([{"col": "日期", "op": "==", "value": "2026-11"}], "近一半"),
], ids=["unfiltered", "october-filter", "wrong-month-filter"])
async def test_r3_share_only_uses_the_requested_month(monkeypatch, filters, expected):
    rows = film_rows() + [{"日期": "2026-11-01T00:00:00", "周": "2026-W44", "卷膜编码": "FIL20-C", "用量(卷)": 40}]
    claim = "10月 FIL20-C 占全月用量近一半。"
    events, done, prompts, _ = await ask(
        monkeypatch, FILM_Q, {5321: (rows, FILM_FIELDS)}, sheet_id="5321",
        plans=[{**FILM_PLAN, "filters": filters}], answer=claim, post=True,
    )
    assert prompts and not done.get("incomplete")
    assert claim.replace("近一半", expected) in done["answer"]
    assert "53.2%" not in done["answer"]
    assert_stream_body(events, done)


async def test_r3_share_preserves_an_unverified_part_of_a_month(monkeypatch):
    claim = "FIL20-C 占总用量近一半。"
    events, done, prompts, _ = await ask(
        monkeypatch, "10月的前两周卷膜用量最大的是哪种？这段时间一共多少卷？",
        {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321", plans=[FILM_PLAN], answer=claim, post=True,
    )
    assert prompts and not done.get("incomplete")
    assert claim in done["answer"] and "39.1%" not in done["answer"]
    assert_stream_body(events, done)


@pytest.mark.parametrize("query,claim", [
    ("温度按 35～40℃核对是否正常？", "建议控制在 35℃～40℃。"),
    ("温度上限 40℃，是否达标？", "建议温度保持在 40℃ 以上。"),
    ("温度低于 40℃ 才达标吗？", "建议温度不超过 40℃。"),
    ("温度上限 40℃，湿度上限 90%，是否达标？",
     "建议温度不超过 40℃，湿度超过 90% 也可以。"),
], ids=["shared-unit", "reversed-limit", "strict-limit", "multiple-metrics"])
async def test_user_limits_leave_advice_intact(monkeypatch, query, claim):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99},
            {"日期": "2026-10-02", "温度℃": 32, "湿度%": 65}]
    observation = "温度最高 43.2℃。"
    events, done, prompts, _ = await ask(
        monkeypatch, query, {91: (rows, fields(rows))}, sheet_id="91",
        answer=observation + claim, post=True,
    )
    assert prompts and not done.get("incomplete")
    assert done["answer"] == observation + claim
    assert_stream_body(events, done)


@pytest.mark.parametrize("reported,complete_dates,expected", [
    (1, True, 1), (2, True, 1), (2, False, 2),
], ids=["accurate", "wrong", "unverifiable"])
async def test_r3_screening_day_count_uses_dated_measurements(monkeypatch, reported, complete_dates, expected):
    rows = [{"日期": f"2026-10-0{day}", "湿度%": value}
            for day, value in [(1, 99), (1, 98), (2, 85), (3, 65)]]
    if not complete_dates:
        rows[1]["日期"] = None
    observed = "实测湿度最高 99%。"
    claim = f"筛查发现湿度超过 90% 的有 {reported} 天。"
    events, done, prompts, _ = await ask(
        monkeypatch, "请说明湿度观测情况。", {91: (rows, fields(rows))}, sheet_id="91",
        answer=observed + claim, post=True,
    )
    assert prompts and not done.get("incomplete") and observed in done["answer"]
    assert f"筛查发现湿度超过 90% 的有 {expected} 天。" in done["answer"]
    if expected != reported:
        assert claim not in done["answer"]
    assert_stream_body(events, done)


async def test_r3_screening_count_respects_the_requested_day(monkeypatch):
    rows = [{"日期": "2026-10-01", "湿度%": 90}, {"日期": "2026-10-02", "湿度%": 99}]
    claim = "筛查发现湿度超过 90% 的有 1 天。"
    events, done, prompts, _ = await ask(
        monkeypatch, "请说明 2026-10-01 的湿度观测情况。", {91: (rows, fields(rows))}, sheet_id="91",
        answer=claim, post=True,
    )
    assert prompts and not done.get("incomplete")
    assert done["answer"] == "筛查发现湿度超过 90% 的有 0 天。"
    assert_stream_body(events, done)


async def test_r3_later_advice_cannot_change_text_already_sent(monkeypatch):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2}]
    chunks = []
    during_model = []
    provider_context = ContextVar("provider_context")

    async def fragments():
        token = provider_context.set("stream")
        try:
            yield "温度最高 43.2℃。排查须在 14 天内。"
            yield "建"
            during_model.extend(chunks)
            assert provider_context.get() == "stream"
            yield "议复核温度记录。"
        finally:
            provider_context.reset(token)

    def observe(event):
        if event[0] == "chunk":
            chunks.append(event[1])

    events, done, prompts, _ = await ask(
        monkeypatch, "温度情况如何？", {91: (rows, fields(rows))}, sheet_id="91",
        answer=fragments(), post=True, observe_event=observe,
    )
    assert prompts and not done.get("incomplete")
    assert during_model == ["温度最高 43.2℃。"]
    assert done["answer"] == "温度最高 43.2℃。排查须按实际安排。建议复核温度记录。"
    assert "14 天" not in "".join(chunks)
    assert_stream_body(events, done)


@pytest.mark.parametrize("stall", [False, True], ids=["late-chunk", "no-chunk"])
async def test_r3_soft_timeout_applies_before_the_first_chunk(monkeypatch, stall):
    from smartbi.api import chat

    now = 1000
    monkeypatch.setattr(chat, "time", SimpleNamespace(time=lambda: now, perf_counter=lambda: now))
    if stall:
        monkeypatch.setattr(chat, "_UPLOAD_LLM_SOFT_TIMEOUT_S", 0.02, raising=False)
    rows = [{"日期": "2026-10-01", "湿度%": 99}]
    entered = []

    async def fragments():
        nonlocal now
        entered.append(True)
        if stall:
            await asyncio.sleep(0.12)
        else:
            now += 26
        yield "实测湿度最高 99%。"

    for _ in range(2):
        events, done, prompts, _ = await ask(
            monkeypatch, "请说明湿度观测情况。", {91: (rows, fields(rows))}, sheet_id="91",
            answer=fragments(), post=True,
        )
        assert prompts and done.get("incomplete") and not done.get("cacheHit")
        assert "未能生成完整答复" in done["answer"] and "99%" not in done["answer"]
        assert_stream_body(events, done)
    assert entered == [True, True]


@pytest.mark.parametrize("locale,answer,total,correction", [
    ("en-US", "The total was 119 rolls. 133 rolls in total.", 133, "Source total (总用量) = 133."),
    ("en-US", "There were 8 film codes in total, and 133 rolls altogether.", 133, None),
    ("it-IT", "In totale sono stati registrati 8 codici e sono stati usati 133 rotoli.", 133, None),
    ("it-IT", "Il totale è di 1 234,25 rotoli.", 1234.25, None),
], ids=["conflicting-totals", "english-conjunction", "italian-conjunction", "space-grouping"])
async def test_r3_foreign_total_claims_in_post(monkeypatch, locale, answer, total, correction):
    rows = film_rows()
    rows[0]["用量(卷)"] += total - 133
    events, done, prompts, _ = await ask(
        monkeypatch, FILM_Q, {5321: (rows, FILM_FIELDS)}, sheet_id="5321",
        plans=[FILM_PLAN], answer=answer, locale=locale, post=True,
    )
    assert prompts and not done.get("incomplete")
    if correction:
        assert "133 rolls in total." in done["answer"] and correction in done["answer"]
    else:
        assert done["answer"] == answer
    assert_stream_body(events, done)


@pytest.mark.parametrize("query,temperatures,reading,verdict,keep", [
    ("温度下限为 35℃，是否达标？", [43.2, 39.2], "温度最低 39.2℃", "均未达标", False),
    ("温度下限为 35℃，是否达标？", [43.2, 39.2], "温度最低 39.2℃", "均不达标", False),
    ("温度下限为 35℃，是否达标？", [43.2, 39.2], "温度最低 39.2℃", "均达标", False),
    ("温度上限为 40℃，是否达标？", [40, 39.2], "温度最高 40℃", "均达标", False),
    ("温度低于 40℃ 才达标吗？", [40, 39.2], "温度最高 40℃", "均达标", False),
    ("温度上限为 40℃，是否达标？", [43.2, 39.2], "温度最高 43.2℃", "属于异常", False),
    ("温度按 35～40℃ 核对是否正常？", [43.2, 39.2], "温度最高 43.2℃", "判为正常", True),
    ("2026-10-01 温度下限为 35℃，是否达标？", [43.2, 32], "当日温度 43.2℃", "未达标", False),
    ("本周温度下限为 35℃，是否达标？", [43.2, 39.2], "温度最低 39.2℃", "均达标", False),
], ids=["r3-finding", "negative-wording", "lower-valid", "upper-inclusive", "upper-strict", "maximum-valid",
        "range", "date", "unknown-scope"])
async def test_supplied_range_controls_verdict_retention(monkeypatch, query, temperatures, reading, verdict, keep):
    rows = [{"日期": f"2026-10-0{i}", "温度℃": value} for i, value in enumerate(temperatures, 1)]
    events, done, prompts, _ = await ask(
        monkeypatch, query, {91: (rows, fields(rows))}, sheet_id="91",
        answer=f"{reading}，{verdict}。共有 2 条温度记录。", post=True,
    )
    assert len(prompts) == 1 and not done.get("incomplete")
    assert_stream_body(events, done)
    if keep:
        assert done["answer"] == f"{reading}，{verdict}。共有 2 条温度记录。"
    else:
        assert done["answer"] == f"{reading}。共有 2 条温度记录。\n\n源表没有该指标的阈值，以上只描述范围与极值。"


@pytest.mark.parametrize("scope,verdict", [
    ("2026-10-01", "属于正常"),
    ("2026-10-01", "未达标"),
    ("本周", "属于正常"),
], ids=["matching", "contradictory", "main-range-fallback"])
async def test_user_supplied_range_keeps_verdict_with_date_filter(monkeypatch, scope, verdict):
    rows = [{"日期": "2026-10-01", "温度℃": 36}, {"日期": "2026-10-02", "温度℃": 43.2}]
    plan = {"intent": "compute", "filters": [{"col": "日期", "op": "==", "value": "2026-10-01"}],
            "metrics": [{"col": "温度℃", "func": "max", "name": "最高温度"}]}
    events, done, prompts, plans = await ask(
        monkeypatch, f"{scope} 温度按 35～40℃ 核对是否正常？", {91: (rows, fields(rows))},
        sheet_id="91", answer=f"当日温度 36℃，{verdict}。", plans=[plan], post=True,
    )
    assert prompts and plans and not done.get("incomplete")
    assert_stream_body(events, done)
    assert done["answer"] == f"当日温度 36℃，{verdict}。"


@pytest.mark.parametrize("claim,retained", [
    ("温度传感器无异常代码且最高读数 43.2℃。", True),
    ("常规运行中，温度监测无异常代码且最高读数 43.2℃。", True),
    ("温度最高 43.2℃，需先确认该日无异常加班或临时借调情况。", True),
    ("温度最高 43.2℃，需先确认温度是否异常。", False),
    ("温度最高 43.2℃，异常波动已登记并等待复核。", True),
], ids=["r3-finding", "leading-context", "action-prerequisite", "unconfirmed-question", "record"])
async def test_context_with_verdict_wording_uses_main_threshold_notice(monkeypatch, claim, retained):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "异常代码数": 0},
            {"日期": "2026-10-02", "温度℃": 32, "异常代码数": 0}]
    events, done, prompts, _ = await ask(
        monkeypatch, "请说明温度传感器记录。", {91: (rows, fields(rows))}, sheet_id="91", answer=claim, post=True,
    )
    assert len(prompts) == 1 and not done.get("incomplete")
    assert_stream_body(events, done)
    if retained:
        assert done["answer"] == claim + "\n\n源表没有该指标的阈值，无法确认相关判定。"
    else:
        assert done["answer"] == "温度最高 43.2℃。\n\n源表没有该指标的阈值，以上只描述范围与极值。"
