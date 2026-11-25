"""Ensure uploaded-table findings use the full source and reach the customer SSE route."""

import asyncio
from collections import defaultdict
from datetime import date, timedelta
import json
from unittest.mock import AsyncMock

import pytest

from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r3b import FILM_FIELDS, FILM_PLAN, FILM_Q, film_rows
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask, ask_facts  # noqa: F401
from tests.test_weimei_upload_r3 import assert_reason, assert_rows, term


@pytest.fixture(autouse=True)
def no_remote_templates(monkeypatch, analysis_cache):
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))


async def test_daily_minimum_and_companion_come_from_same_full_source_row(monkeypatch):
    rows = [{"日期": f"2026-10-{day:02}", "出成率(良品/投入)": rate, "废品kg": waste}
            for day, rate, waste in [(1, .991, 15), (7, .902, 1381), (9, .961, 3)]]
    events, done, prompts, planner_calls = await ask(
        monkeypatch, "10月哪天出成率最低？当天废品多少公斤？", {5319: (rows, fields(rows))},
        sheet_id="5319", answer="10-01 废品 15 kg。", complete=False,
    )
    assert not prompts and not planner_calls
    assert not done.get("incomplete") and done["source"] == "row_level_text"
    assert "2026-10-07" in done["answer"] and "90.20%" in done["answer"] and "1,381" in done["answer"]
    assert not any("10-01" in payload for kind, payload in events if kind == "chunk")


async def test_incomplete_upload_narrative_never_reaches_chunk_or_answer(monkeypatch):
    from smartbi.api import chat

    async def incomplete(_engine, prompt, _system):
        assert json.loads(prompt)["candidates"][0]["numerator"][0]["col"] == "良品kg"
        return '{"decision":"match","selections":['

    monkeypatch.setattr(chat, "_select_upload_facts", incomplete)
    rows = [{"日期": "2026-10-01", "良品kg": 570}]
    events, done, prompts, _ = await ask(
        monkeypatch, "良品重量的变化原因是什么？", {5319: (rows, fields(rows))}, sheet_id="5319",
        plans=[{"intent": "compute", "metrics": [{"func": "sum", "col": "良品kg"}]}],
    )
    assert not prompts
    assert_reason(events, done, "provider_incomplete")
    assert all("570" not in payload for kind, payload in events if kind == "chunk")


async def test_batch_summary_uses_iso_week_totals_and_weighted_rates(monkeypatch):
    rows = [{"日期": date, "批次数": batches, "良品kg": good, "废品kg": waste, "次品kg": 0,
             "出成率(良品/(良品+废品+次品))": good / (good + waste)}
            for date, batches, good, waste in [("2026-10-04", 5, 190, 10), ("2026-10-05", 7, 900, 100),
                                               ("2026-10-06", 8, 0, 50), ("2026-11-02", 99, 900, 0)]]
    for row in rows:
        row["总产量kg"] = sum(row[key] for key in ("良品kg", "废品kg", "次品kg"))
    october = [row for row in rows if row["日期"].startswith("2026-10")]
    weeks = defaultdict(int)
    for row in october:
        year, week, _ = date.fromisoformat(row["日期"]).isocalendar()
        weeks[f"{year}-W{week:02}"] += row["批次数"]
    assert weeks == {"2026-W40": 5, "2026-W41": 15}
    good = sum(row["良品kg"] for row in october)
    total = sum(row["总产量kg"] for row in october)
    assert (good, total) == (1090, 1250)
    # The old expectation put good output (1,090) under total output. Guard
    # both named quantities independently, including the all-output total.
    for col, amount in (("总产量", total), ("良品产量", good)):
        _, done, prompts, planner_calls = await ask(
            monkeypatch, f"10月一共生产了多少批？{col}多少？", {5319: (rows, fields(rows))}, sheet_id="5319",
        )
        body = done["answer"]
        assert not prompts and not planner_calls
        assert f"{sum(weeks.values())} 批" in body and f"{amount:,} kg" in body
        assert f"ISO 周平均 {sum(weeks.values()) / len(weeks):g} 批" in body
        assert f"最高单周 {max(weeks.values())} 批（{max(weeks, key=weeks.get)}）" in body
        assert f"{good / total:.2%}" in body and "跨月周可能不完整" in body
        assert "99 批" not in body


async def test_batch_summary_respects_total_output_and_input_based_rate(monkeypatch):
    rows = [{"日期": "2026-10-05", "批次数": 4, "总产量kg": 95, "良品kg": 90,
             "废品kg": 5, "次品kg": 0, "投入kg": 100, "出成率(良品/投入)": 0.9}]
    _, done, prompts, _ = await ask(
        monkeypatch, "10月共生产多少批？总产量多少？",
        {5319: (rows, fields(rows))}, sheet_id="5319",
    )
    assert not prompts and "总产量合计 95 kg" in done["answer"] and "90.00%" in done["answer"]


@pytest.mark.parametrize("wording", ["近一半", "大约一半", "超过一半", "近五成"])
async def test_group_share_is_computed_from_group_52_and_total_133(monkeypatch, wording):
    await assert_film_facts(monkeypatch, "zh-CN", wording, bad={"group_by": [wording]})


async def test_share_requires_the_executed_group_and_whole_table_denominator(monkeypatch):
    from smartbi.api import chat

    rows = film_rows()
    plan = {"intent": "compute", "operation": {"kind": "share", "numerator": {
        "col": "用量(卷)", "filters": [term("卷膜编码", "==", "FIL20-C")]},
        "denominator": {"col": "用量(卷)", "window": {"col": "日期", "start": "2026-10-01", "end": "2026-10-10"}}}}

    async def reject_incomplete_month(_generator, prompt, _system):
        [candidate] = json.loads(prompt)["candidates"]
        assert candidate["denominator"][0]["window"]["end"] == "2026-10-10"
        return '{"decision":"unavailable"}'

    monkeypatch.setattr(chat, "_select_upload_facts", reject_incomplete_month)
    events, done, _, _ = await ask(monkeypatch, FILM_Q, {5321: (rows, FILM_FIELDS)}, sheet_id="5321", plans=[plan])
    assert_reason(events, done)
    await assert_film_facts(monkeypatch, "zh-CN", "近半年总用量")


async def assert_film_facts(monkeypatch, locale, forbidden, *, bad=None):
    rows = film_rows()
    plan = {**FILM_PLAN, "filters": [term("日期", "==", "2026-10")],
            "include_total": True, "include_group_share": True}
    plans = [{**plan, **bad}, plan] if bad else [plan]
    events, done, result, calls = await ask_facts(
        monkeypatch, FILM_Q, {5321: (rows, FILM_FIELDS)}, sheet_id="5321", plans=plans, locale=locale, post=True,
    )
    month = [row for row in rows if row["日期"].startswith("2026-10")]
    total = sum(row["用量(卷)"] for row in month)
    winner = sum(row["用量(卷)"] for row in month if row["卷膜编码"] == "FIL20-C")
    assert (winner, total) == (52, 133) and len(calls) == len(plans)
    assert not done.get("incompleteReason") and done["source"] == "upload_bound_facts"
    [bound] = [item for item in result if item.kind == "computed"]
    assert [(fact.value, fact.unit) for fact in bound.facts] == [(winner, "卷"), (total, "卷")]
    amounts = [f"{winner:.2f} 卷", f"{total:.2f} 卷", f"{winner / total:.2%}"]
    if locale == "it-IT":
        amounts = [amount.replace(".", ",") for amount in amounts]
    assert all(f"= {amount}" in done["answer"] for amount in amounts)
    # Round 10: the top-1 group result ends with one cut note (16 groups) that carries no total of the
    # groups left out; the 133 above is the planner-requested whole-scope fact line, not the note.
    lines = done["answer"].splitlines()
    cut = len(lines) - 1
    assert "16" in lines[cut] and "133" not in lines[cut] and "=" not in lines[cut]
    assert all("日期 == 2026-10" in line for line in lines[:cut]), done["answer"]
    assert f"卷膜编码=FIL20-C = {amounts[2]}" in done["answer"]
    assert all(forbidden not in str(event) for event in events if event[0] in ("done", "chunk"))
    return events, done


async def test_unseparated_judgments_get_an_unconfirmed_notice(monkeypatch):
    rows = [{"日期": "2026-10-01", "平均醒发分钟": 53.35, "温度℃": 43.2, "湿度%": 99}]
    plan = {"intent": "compute", "filters": [term("日期", "==", "2026-10")], "metrics": [
        {"func": "mean", "col": "平均醒发分钟"}, {"func": "max", "col": "温度℃"}, {"func": "max", "col": "湿度%"},
    ]}
    bad = {**plan, "filters": [*plan["filters"], term("并不存在的温度阈值", "<", 35)]}
    events, done, _, calls = await ask_facts(
        monkeypatch, "10月醒发平均多少分钟？温湿度有无异常？", {5336: (rows, fields(rows))}, sheet_id="5336",
        plans=[bad, plan],
    )
    assert len(calls) == 2 and not done.get("incompleteReason")
    assert "平均醒发分钟 (日期 == 2026-10) = 53.35 min" in done["answer"]
    assert "温度℃ (日期 == 2026-10) = 43.20" in done["answer"]
    assert "湿度% (日期 == 2026-10) = 99.00" in done["answer"]
    forbidden = ("严重偏离", "行动建议", "湿度超过", "35～40", "并不存在的温度阈值")
    assert all(token not in str(event) for event in events if event[0] in ("chunk", "done") for token in forbidden)
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


async def test_mixed_verdict_gets_a_notice_for_an_uncovered_metric(monkeypatch):
    rows = [{"日期": "2026-10-03", "醒发分钟": 53.35, "醒发分钟标准": 60, "温度℃": 43.2},
            {"日期": "2026-10-04", "醒发分钟": 63, "醒发分钟标准": 60, "温度℃": 41}]
    plan = {"intent": "compute", "filters": [term("醒发分钟", "<=", {"column": "醒发分钟标准"})],
            "columns": ["日期", "醒发分钟", "醒发分钟标准", "温度℃"]}
    events, done, _, _ = await ask_facts(
        monkeypatch, "请说明醒发时长和温度表现", {5336: (rows, fields(rows))}, sheet_id="5336",
        plans=[plan],
    )
    matches = [row for row in rows if row["醒发分钟"] <= row["醒发分钟标准"]]
    assert_rows(events, done, "醒发分钟", rows, matches, "醒发分钟 <= 醒发分钟标准", "温度没有问题")
    assert "醒发分钟标准: 60" in done["answer"] and "温度℃: 43.20" in done["answer"]
    assert all("温度严重异常" not in str(event) and "35℃～40℃" not in str(event) for event in events)


@pytest.mark.parametrize("query,col,limit,forbidden", [
    ("按醒发表记录的湿度上限，超过的有几天？", "湿度%", 90, "建议湿度控制在 85% 以下"),
    ("温度是否正常，上限 40℃？湿度是否正常？", "温度℃", 40, "属于异常"),
    ("温度是否正常？", "温度℃", None, "属于异常"),
    ("良品重量是否正常？", "良品kg", None, "属于异常"),
], ids=["observed-count", "user-limit", "measured-maximum", "measured-weight"])
async def test_post_keeps_measurements_and_checks_verdicts(monkeypatch, query, col, limit, forbidden):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99, "良品kg": 52},
            {"日期": "2026-10-02", "温度℃": 32, "湿度%": 65, "良品kg": 45}]
    tables = {91: (rows, fields(rows))}
    if limit:
        target = limit
        if col == "湿度%":
            for row in rows:
                row["湿度标准%"] = 90
            target = {"column": "湿度标准%"}
            tables[91] = rows, fields(rows)
        plan = {"intent": "compute", "filters": [term(col, ">", target)], "columns": ["日期", col]}
        events, done, _, _ = await ask_facts(monkeypatch, query, tables, sheet_id="91", plans=[plan], post=True)
        matches = [row for row in rows if row[col] > limit]
        assert len(matches) == 1
        assert_rows(events, done, col, rows, matches, f"{col} > {'湿度标准%' if col == '湿度%' else limit}", forbidden)
    if not limit or limit == 40:
        name = "湿度%" if limit == 40 else col
        observation = "湿度的最高实测读数是多少？" if limit == 40 else query
        plan = {"intent": "compute", "metrics": [{"func": "max", "col": name}]}
        events, done, _, _ = await ask_facts(monkeypatch, observation, tables, sheet_id="91", plans=[plan], post=True)
        value = max(row[name] for row in rows)
        unit = " kg" if name.endswith("kg") else ""
        assert f"{name} = {value:.2f}{unit}" in done["answer"]
        assert not done.get("incompleteReason")
        assert all(forbidden not in str(event) for event in events)


@pytest.mark.parametrize("locale,answer", [
    ("zh-CN", "FIL20-C 占全月用量的比例没有超过一半。全月一共用了 133 卷。"),
    ("zh-CN", "FIL20-C 占全月用量的比例并未超过一半。全月一共用了 133 卷。"),
    ("zh-CN", "FIL20-C 占全月用量的 39.1% 且其中过半在上旬使用。全月一共用了 133 卷。"),
    ("en-US", "The share of the total for FIL20-C is not exceeding half. In total 133 rolls."),
])
async def test_post_share_does_not_turn_other_claims_into_numbers(monkeypatch, locale, answer):
    bad = {"metrics": [{"func": "sum", "col": answer.split("。")[0]}]}
    _, done = await assert_film_facts(monkeypatch, locale, answer, bad=bad)
    assert "过半" not in done["answer"] and "exceeding" not in done["answer"]


@pytest.mark.parametrize("locale,claim,exact,total", [
    ("en-US", "FIL20-C accounts for nearly half of the total.",
     "FIL20-C accounts for 39.1% of the total.", "In total 133 rolls."),
    ("it-IT", "FIL20-C rappresenta quasi la metà del totale.",
     "FIL20-C rappresenta 39,1% del totale.", "Il totale è di 133 rotoli."),
    ("zh-CN", "全月用量中 FIL20-C 占近一半。",
     "全月用量中 FIL20-C 占39.1%。", "全月一共用了 133 卷。"),
    ("zh-CN", "FIL20-C 占近一半总用量。",
     "FIL20-C 占总用量的39.1%。", "全月一共用了 133 卷。"),
    ("zh-CN", "鉴于 **FIL20-C** 用量占全月 **133** 卷中的近一半，建议关注库存。",
     "鉴于 **FIL20-C** 用量占全月 **133** 卷中的39.1%，建议关注库存。", "全月一共用了 133 卷。"),
])
async def test_r3_share_verifies_natural_whole_source_word_order(monkeypatch, locale, claim, exact, total):
    _, done = await assert_film_facts(monkeypatch, locale, claim)
    assert exact not in done["answer"] and total not in done["answer"]


@pytest.mark.parametrize("scope", [
    "FIL 类总用量的", "某供应商总用量的", "上旬总用量的", "全月 120 卷的", "全月 133 箱的",
])
async def test_r3_share_preserves_a_different_or_wrong_denominator(monkeypatch, scope):
    # The different denominator/unit is introduced as an unsupported field,
    # so the only publishable calculation comes from the correct scope.
    events, done = await assert_film_facts(monkeypatch, "zh-CN", scope, bad={"filters": [term(scope, "==", 120)]})
    assert all("120 卷" not in str(event) and "133 箱" not in str(event) for event in events)
    assert "133.00 卷" in done["answer"]


@pytest.mark.parametrize("locale,observed,claim,note", [
    ("zh-CN", "温度最高 43.2℃。", "建议温度控制在 40℃ 左右。", ""),
    ("zh-CN", "温度最高 43.2℃。", "温度应在 38℃。", ""),
    ("en-US", "The temperature reached 43.2 °C.", "The temperature must be 4 °C.", ""),
    ("it-IT", "La temperatura raggiunge 43,2 °C.", "La temperatura deve essere 4 °C.", ""),
    ("zh-CN", "温度最高 43.2℃。", "温度偏离工艺区间。", ""),
    ("zh-CN", "温度最高 43.2℃。", "温度超出工艺范围。", ""),
    ("zh-CN", "温度最高 43.2℃。", "若温度异常，立即停机检查。", "源表没有该指标的阈值，无法确认相关判定。"),
    ("zh-CN", "温度最高 43.2℃。", "如果温度超过 40℃，立即停机检查。", ""),
    ("en-US", "The temperature reached 43.2 °C.", "If the temperature is abnormal, stop production.",
     "The source has no threshold for this metric. The assessment cannot be confirmed."),
    ("it-IT", "La temperatura raggiunge 43,2 °C.", "Se la temperatura è anomala, fermare la produzione.",
     "La fonte non indica soglie per questa metrica. La valutazione non può essere confermata."),
])
async def test_standalone_threshold_text_and_actions_use_main_notice(monkeypatch, locale, observed, claim, note):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2}, {"日期": "2026-10-02", "温度℃": 31}]
    answer = f"{observed}\n{claim}"
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": "温度℃"}]}
    events, done, outcomes, _ = await ask_facts(
        monkeypatch, "温度情况如何？", {91: (rows, fields(rows))}, sheet_id="91",
        answer=answer, post=True, locale=locale, plans=[plan],
    )
    [fact] = outcomes[0].facts
    assert fact.operation == "max" and fact.value == 43.2 and fact.numerator.scope.col == "温度℃"
    amount = "43,20" if locale == "it-IT" else "43.20"
    assert f"温度℃ = {amount}" in done["answer"] and not done.get("incompleteReason")
    assert claim not in done["answer"] and (not note or note not in done["answer"])
    assert all(claim not in chunk for kind, chunk in events if kind == "chunk")


async def test_r3_observed_range_survives_without_a_user_or_source_limit(monkeypatch):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2}, {"日期": "2026-10-02", "温度℃": 31}]
    answer = "本月温度保持在 31℃～43.2℃。"
    plan = {"intent": "compute", "metrics": [{"func": func, "col": "温度℃"} for func in ("min", "max")]}
    events, done, outcomes, _ = await ask_facts(
        monkeypatch, "温度情况如何？", {91: (rows, fields(rows))}, sheet_id="91", answer=answer, post=True, plans=[plan],
    )
    assert [(fact.operation, fact.value) for fact in outcomes[0].facts] == [("min", 31), ("max", 43.2)]
    assert "温度℃ = 31.00" in done["answer"] and "温度℃ = 43.20" in done["answer"]
    assert not done.get("incompleteReason") and "保持在" not in done["answer"]
    assert all("保持在" not in chunk for kind, chunk in events if kind == "chunk")


async def test_post_streams_verified_sentences_before_model_finishes(monkeypatch):
    from smartbi.api import chat

    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99}]
    streamed = []
    checks = []

    async def select(_generator, prompt, _system):
        assert not streamed
        ids = [candidate["id"] for candidate in json.loads(prompt)["candidates"]]
        checks.append(ids)
        assert len(ids) == 2
        return json.dumps({"decision": "match", "selections": [{"id": fact_id} for fact_id in ids]})

    def collect(event):
        if event[0] == "chunk":
            streamed.append(event[1])

    monkeypatch.setattr(chat, "_select_upload_facts", select)
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": col} for col in ("温度℃", "湿度%")]}
    _, done, prompts, _ = await ask(
        monkeypatch, "温度湿度是否正常？", {91: (rows, fields(rows))}, sheet_id="91",
        answer="温度最高 43.2℃，属于异常。湿度最高 99%。建议复核记录。",
        plans=[plan], post=True, observe_event=collect,
    )
    assert len(checks) == 1 and not prompts
    assert streamed and "".join(streamed) == done["answer"]
    assert "温度℃ = 43.20" in done["answer"] and "湿度% = 99.00" in done["answer"]
    assert all("异常" not in text and "建议" not in text for text in [done["answer"], *streamed])


async def test_upload_soft_timeout_ends_with_notice_and_without_cache_fallback(monkeypatch):
    from smartbi.api import chat
    from smartbi.services.llm_answer_cache import LlmAnswerCache

    monkeypatch.setattr(chat, "_UPLOAD_LLM_SOFT_TIMEOUT_S", 0.02)
    lookup = AsyncMock(return_value={"answer_text": "旧缓存中的估算为 999。"})
    monkeypatch.setattr(LlmAnswerCache, "get", lookup)
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99}]

    entered = []

    async def stall(_engine, prompt, _system):
        assert len(json.loads(prompt)["candidates"]) == 2
        entered.append(True)
        await asyncio.sleep(0.1)

    monkeypatch.setattr(chat, "_select_upload_facts", stall)
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": col} for col in ("温度℃", "湿度%")]}
    events, done, prompts, _ = await ask(
        monkeypatch, "温度湿度是否正常？", {91: (rows, fields(rows))}, sheet_id="91", plans=[plan],
    )
    assert not prompts and entered == [True]
    assert_reason(events, done, "deadline_exceeded")
    assert all("999" not in str(event) and "43.2" not in str(event) for event in events)
    lookup.assert_not_awaited()
    assert not done.get("cacheHit")
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


async def test_daily_rank_plot_uses_scoped_rows_beyond_the_sample(monkeypatch):
    dates = [date(2026, 8, 1) + timedelta(days=offset) for offset in range(61)]
    rows = [{"日期": day.isoformat(), "出成率(良品/投入)": .82 if day == dates[-1] else .95,
             "废品kg": 18 if day == dates[-1] else 5} for day in dates]
    _, done, prompts, _ = await ask(
        monkeypatch, "9月哪天出成率最低？当天废品多少公斤？", {91: (rows, fields(rows))}, sheet_id="91", post=True,
    )
    assert not prompts and "2026-09-30" in done["answer"] and "82.00%" in done["answer"]
    chart, = done["charts"]
    assert chart["option"]["xAxis"]["data"] == [day.isoformat() for day in dates[31:]]
    assert {series["name"]: series["data"][-1] for series in chart["option"]["series"]} == {
        "出成率(良品/投入)": 82, "废品kg": 18,
    }


@pytest.mark.parametrize("rate_on_workday,expected", [(0.8, "80.00%"), (0.0, "0.00%")])
async def test_daily_yield_rank_excludes_shutdown_but_keeps_real_zero_yield(monkeypatch, rate_on_workday, expected):
    rows = [
        {"日期": "2026-10-01", "批次数": 0, "出成率(良品/投入)": 0, "投入kg": 0, "良品kg": 0, "废品kg": 0},
        {"日期": "2026-10-02", "批次数": 1, "出成率(良品/投入)": rate_on_workday,
         "投入kg": 100, "良品kg": 100 * rate_on_workday, "废品kg": 100 * (1 - rate_on_workday)},
    ]
    _, done, prompts, _ = await ask(
        monkeypatch, "10月哪天出成率最低？当天废品多少公斤？", {91: (rows, fields(rows))}, sheet_id="91", post=True,
    )
    assert not prompts and "2026-10-02" in done["answer"] and expected in done["answer"]
    assert "2026-10-01" not in done["answer"]
