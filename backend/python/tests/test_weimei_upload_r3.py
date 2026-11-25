"""Regression checks for R3 through the authenticated upload POST and ASGI SSE."""

import asyncio
import json
from unittest.mock import AsyncMock

import pytest

from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r3b import FILM_FIELDS, FILM_PLAN, FILM_Q, film_rows
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask, ask_facts  # noqa: F401


@pytest.fixture(autouse=True)
def no_remote_templates(monkeypatch, analysis_cache):
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))


def assert_stream_body(events, done):
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]
    assert sum(kind == "done" for kind, _ in events) == 1
    assert all(kind != "error" for kind, _ in events)


def term(col, op, value):
    return {"col": col, "op": op, "value": value}


def plain_body(done):
    return done["answer"].translate({92: None})


def assert_reason(events, done, reason="no_usable_plan"):
    assert done["success"] and done["incompleteReason"] == reason
    assert done["charts"] == [] and all(kind != "charts" for kind, _ in events)
    assert not any(ch.isdecimal() for ch in done["answer"])
    assert_stream_body(events, done)


def assert_rows(events, done, col, rows, matches, scope, forbidden):
    body = plain_body(done)
    assert done["source"] == "upload_bound_facts" and not done.get("incompleteReason")
    assert f"命中 {len(matches)} / {len(rows)} 行" in body and scope in body
    assert all(f"{col}: {row[col]}" in body and row["日期"] in body for row in matches)
    assert all(row["日期"] not in body for row in rows if row not in matches and row["日期"] not in scope)
    assert all(forbidden not in text for text in [body, *(chunk for kind, chunk in events if kind == "chunk")])
    assert_stream_body(events, done)


@pytest.mark.parametrize("filters,expected", [
    ([], None),
    ([{"col": "日期", "op": "==", "value": "2026-10"}], "39.1%"),
    ([{"col": "日期", "op": "==", "value": "2026-11"}], None),
], ids=["unfiltered", "october-filter", "wrong-month-filter"])
async def test_r3_share_only_uses_the_requested_month(monkeypatch, filters, expected):
    from smartbi.api import chat

    rows = film_rows() + [{"日期": "2026-11-01T00:00:00", "周": "2026-W44", "卷膜编码": "FIL20-C", "用量(卷)": 40}]
    selected = []

    async def check_scope(_engine, prompt, _system):
        [candidate] = json.loads(prompt)["candidates"]
        uses_october = all(side[0]["window"] == {"col": "日期", "start": "2026-10-01",
                                                 "end": "2026-10-31", "weekdays": []}
                           for side in (candidate["numerator"], candidate["denominator"]))
        selected.append(uses_october)
        return json.dumps({"decision": "match", "selections": [{"id": candidate["id"]}]} if uses_october
                          else {"decision": "unavailable"})

    monkeypatch.setattr(chat, "_select_upload_facts", check_scope)
    # Human-authored share plan. Deliberately vary the denominator window.
    month = filters[0]["value"] if filters else None
    plan = {"intent": "compute", "operation": {"kind": "share",
            "numerator": {"col": "用量(卷)", "filters": [term("卷膜编码", "==", "FIL20-C")]},
            "denominator": {"col": "用量(卷)"}}}
    if month:
        plan["operation"]["window"] = {
            "col": "日期", "start": f"{month}-01", "end": f"{month}-{'31' if expected else '30'}"}
    events, done, prompts, _ = await ask(
        monkeypatch, "10月 FIL20-C 占全月用量多少？", {5321: (rows, FILM_FIELDS)}, sheet_id="5321",
        plans=[plan], post=True,
    )
    assert not prompts and selected == [bool(expected)]
    assert all("53.2%" not in str(event) for event in events)
    if expected:
        october = [row for row in rows if row["日期"].startswith("2026-10")]
        total = sum(row["用量(卷)"] for row in october)
        quantity = sum(row["用量(卷)"] for row in october if row["卷膜编码"] == "FIL20-C")
        assert (total, quantity, f"{quantity / total:.1%}") == (133, 52, expected)
        assert f"= {quantity / total:.2%}" in done["answer"] and not done.get("incompleteReason")
        assert done["answer"].count("2026-10-01") == done["answer"].count("2026-10-31") == 2
        assert "卷膜编码 == FIL20-C" in done["answer"] and "用量(卷)" in done["answer"]
    else:
        assert_reason(events, done)
    assert_stream_body(events, done)


async def test_r3_share_preserves_an_unverified_part_of_a_month(monkeypatch):
    from smartbi.api import chat

    async def reject_month_for_a_slice(_engine, prompt, _system):
        [candidate] = json.loads(prompt)["candidates"]
        assert candidate["numerator"][0]["filters"] == [["日期", "==", "2026-10"]]
        return '{"decision":"unavailable"}'

    monkeypatch.setattr(chat, "_select_upload_facts", reject_month_for_a_slice)
    events, done, narrative, calls = await ask(
        monkeypatch, "10月的前两周卷膜用量最大的是哪种？这段时间一共多少卷？",
        {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321",
        plans=[{**FILM_PLAN, "filters": [term("日期", "==", "2026-10")]}], post=True,
    )
    assert not narrative and calls
    assert_reason(events, done)
    assert all("39.1%" not in str(event) and "133 卷" not in str(event) for event in events)


@pytest.mark.parametrize("query,claim,op,value", [
    ("温度按 35～40℃核对是否正常？", "建议控制在 35℃～40℃。", "outside", {"lower": 35, "upper": 40}),
    ("温度上限 40℃，是否达标？", "建议温度保持在 40℃ 以上。", ">", 40),
    ("温度低于 40℃ 才达标吗？", "建议温度不超过 40℃。", ">=", 40),
    ("温度上限 40℃，湿度上限 90%，是否达标？",
     "建议温度不超过 40℃，湿度超过 90% 也可以。", ">", 40),
], ids=["shared-unit", "reversed-limit", "strict-limit", "multiple-metrics"])
async def test_user_limits_leave_advice_intact(monkeypatch, query, claim, op, value):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99},
            {"日期": "2026-10-02", "温度℃": 32, "湿度%": 65}]
    filters = [term("温度℃", op, value)]
    columns = ["日期", "温度℃"]
    if "湿度" in query:
        filters.append(term("湿度%", ">", 90))
        columns.append("湿度%")
    # Human-authored threshold plan, using the exact comparison in the question.
    events, done, _, _ = await ask_facts(
        monkeypatch, query, {91: (rows, fields(rows))}, sheet_id="91",
        plans=[{"intent": "compute", "columns": columns, "filters": filters}], post=True,
    )
    matches = [row for row in rows if (not 35 <= row["温度℃"] <= 40 if op == "outside"
                                     else row["温度℃"] >= 40 if op == ">=" else row["温度℃"] > 40)]
    if "湿度" in query:
        matches = [row for row in matches if row["湿度%"] > 90]
        assert "湿度% > 90" in plain_body(done) and "湿度%: 99" in done["answer"]
    label = "[35, 40]" if op == "outside" else "40"
    assert max(row["温度℃"] for row in matches) == 43.2
    assert_rows(events, done, "温度℃", rows, matches, f"温度℃ {op} {label}", claim)


@pytest.mark.parametrize("reported,complete_dates,expected", [
    (1, True, 1), (2, True, 1), (2, False, 2),
], ids=["accurate", "wrong", "unverifiable"])
async def test_r3_screening_day_count_uses_dated_measurements(monkeypatch, reported, complete_dates, expected):
    rows = [{"日期": f"2026-10-0{day}", "湿度%": value, "湿度上限%": 90}
            for day, value in [(1, 99), (1, 98), (2, 85), (3, 65)]]
    if not complete_dates:
        rows[1]["日期"] = None
    plan = {"intent": "compute", "filters": [term("湿度%", ">", {"column": "湿度上限%"})],
            "metrics": [{"func": "max", "col": "湿度%"}, {"func": "nunique", "col": "日期"}]}
    # The incorrect count variants first ask the executor to use a nonexistent
    # date field. Retry keeps the actual date-column distinct count.
    wrong = {**plan, "metrics": [plan["metrics"][0], {"func": "nunique", "col": f"伪造天数{reported}"}]}
    events, done, _, calls = await ask_facts(
        monkeypatch, "按表中记录的湿度上限筛查，最高湿度和有记录的超限日期数是多少？",
        {91: (rows, fields(rows))}, sheet_id="91", plans=[wrong, plan] if reported == 2 else [plan], post=True,
    )
    over = [row for row in rows if row["湿度%"] > row["湿度上限%"]]
    days = {row["日期"] for row in over if row["日期"]}
    assert len(days) == 1 and len(over) == 2 and max(row["湿度%"] for row in over) == 99
    assert not done.get("incompleteReason") and len(calls) == (2 if reported == 2 else 1)
    assert "湿度% (湿度% > 湿度上限%) = 99.00" in plain_body(done)
    assert f"日期 (湿度% > 湿度上限%) = {len(days)} 项" in plain_body(done)
    if expected != len(days):
        assert rows[1]["日期"] is None and all(f"= {expected} 项" not in str(event) for event in events)
    assert all("伪造天数" not in str(event) for event in events)
    assert_stream_body(events, done)


async def test_r3_screening_count_respects_the_requested_day(monkeypatch):
    rows = [{"日期": "2026-10-01", "湿度%": 90}, {"日期": "2026-10-02", "湿度%": 99}]
    day = "2026-10-01"
    plan = {"intent": "compute", "filters": [term("湿度%", ">", 90), term("日期", "==", day)],
            "metrics": [{"func": "nunique", "col": "日期"}]}
    events, done, _, _ = await ask_facts(
        monkeypatch, f"请说明 {day} 的湿度超过 90% 的日期数。", {91: (rows, fields(rows))},
        sheet_id="91", plans=[plan], post=True,
    )
    expected = len({row["日期"] for row in rows if row["日期"] == day and row["湿度%"] > 90})
    assert expected == 0 and not done.get("incompleteReason")
    assert f"日期 (湿度% > 90, 日期 == {day}) = {expected} 项" in plain_body(done)
    assert all("2026-10-02" not in str(event) and "99%" not in str(event) for event in events if event[0] != "data_source")
    assert_stream_body(events, done)


async def test_r3_later_advice_cannot_change_text_already_sent(monkeypatch):
    from smartbi.api import chat

    rows = [{"日期": "2026-10-01", "温度℃": 43.2}]
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": "温度℃"}]}
    chunks = []
    decisions = []

    async def select(_engine, prompt, _system):
        [candidate] = json.loads(prompt)["candidates"]
        assert candidate["operation"] == "max"
        assert chunks == []
        await asyncio.sleep(0)
        assert chunks == []
        decisions.append(True)
        return json.dumps({"decision": "match", "selections": [
            {"id": candidate["id"]}, {"id": "unsupported", "text": "排查须在 14 天内。"},
        ]})

    def observe(event):
        if event[0] == "chunk":
            assert decisions == [True]
            chunks.append(event[1])

    monkeypatch.setattr(chat, "_select_upload_facts", select)
    events, done, prompts, _ = await ask(
        monkeypatch, "温度情况如何？", {91: (rows, fields(rows))}, sheet_id="91",
        plans=[plan], post=True, observe_event=observe,
    )
    assert not prompts and not done.get("incompleteReason")
    assert f"最高" not in done["answer"] and f"最大值 · 温度℃ = {max(row['温度℃'] for row in rows):.2f}" in done["answer"]
    assert "14 天" not in "".join(chunks)
    assert chunks == [done["answer"]]
    assert_stream_body(events, done)


@pytest.mark.parametrize("stall", [False, True], ids=["late-chunk", "no-chunk"])
async def test_r3_soft_timeout_applies_before_the_first_chunk(monkeypatch, stall):
    from smartbi.api import chat

    monkeypatch.setattr(chat, "_UPLOAD_LLM_SOFT_TIMEOUT_S", 0.02)
    rows = [{"日期": "2026-10-01", "湿度%": 99}]
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": "湿度%"}]}
    entered = []
    observed = []

    async def incomplete(_engine, prompt, _system):
        assert json.loads(prompt)["candidates"][0]["operation"] == "max"
        assert not any(kind in ("chunk", "charts", "done") for kind, _ in observed)
        entered.append(True)
        if stall:
            await asyncio.sleep(0.12)
        return '{"decision":"match","selections":['

    monkeypatch.setattr(chat, "_select_upload_facts", incomplete)
    for _ in range(2):
        observed.clear()
        events, done, prompts, _ = await ask(
            monkeypatch, "请说明湿度观测情况。", {91: (rows, fields(rows))}, sheet_id="91",
            plans=[plan], post=True, observe_event=observed.append,
        )
        assert not prompts and all("99%" not in str(event) for event in events)
        assert_reason(events, done, "deadline_exceeded" if stall else "provider_incomplete")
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
    plan = dict(FILM_PLAN, include_total=True,
                filters=[{"col": "日期", "op": "==", "value": "2026-10"}])
    events, done, executed, _ = await ask_facts(
        monkeypatch, FILM_Q, {5321: (rows, FILM_FIELDS)}, sheet_id="5321",
        plans=[plan], answer=answer, locale=locale, post=True,
    )
    assert not done.get("incomplete")
    winner, overall = executed[0].facts
    assert winner.group == (("卷膜编码", "FIL20-C"),) and winner.value == total - 81 and winner.unit == "卷"
    assert not overall.group and overall.value == total and overall.unit == "卷"
    formatted = f"{total:,.2f}"
    if locale == "it-IT":
        formatted = formatted.translate(str.maketrans(",.", ".,"))
    assert f"= {formatted} 卷" in done["answer"] and "日期 == 2026-10" in done["answer"]
    forbidden = ("119 rolls", "8 film codes", "8 codici", "1 234,25", correction)
    assert all(claim not in text for text in [done["answer"], *(chunk for kind, chunk in events if kind == "chunk")]
               for claim in forbidden if claim)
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
    from smartbi.api import chat

    rows = [{"日期": f"2026-10-0{i}", "温度℃": value} for i, value in enumerate(temperatures, 1)]
    # Each human-authored plan applies the supplied boundary, including strict
    # versus inclusive equality. No threshold is carried in free-form text.
    if keep:
        op, threshold, label = "outside", {"lower": 35, "upper": 40}, "[35, 40]"
        predicate = lambda value: not 35 <= value <= 40
    elif "低于" in query:
        op, threshold, label = ">=", 40, "40"
        predicate = lambda value: value >= 40
    elif "上限" in query:
        op, threshold, label = ("<=", 40, "40") if temperatures[0] == 40 else (">", 40, "40")
        predicate = lambda value: value <= 40 if op == "<=" else value > 40
    else:
        op, threshold, label = ">=", 35, "35"
        predicate = lambda value: value >= 35
    filters = [term("温度℃", op, threshold)]
    day = "2026-10-01" if "2026-10-01" in query else None
    if day:
        filters.insert(0, term("日期", "==", day))
    plan = {"intent": "compute", "filters": filters, "columns": ["日期", "温度℃"]}
    tables = {91: (rows, fields(rows))}
    if "本周" in query:
        async def unavailable(_engine, prompt, _system):
            [candidate] = json.loads(prompt)["candidates"]
            assert all(item["col"] != "日期" for item in candidate["filters"])
            return '{"decision":"unavailable"}'

        monkeypatch.setattr(chat, "_select_upload_facts", unavailable)
        events, done, prompts, _ = await ask(monkeypatch, query, tables, sheet_id="91", plans=[plan], post=True)
        assert not prompts and all(reading not in str(event) and verdict not in str(event) for event in events)
        assert_reason(events, done)
        return
    events, done, _, _ = await ask_facts(monkeypatch, query, tables, sheet_id="91", plans=[plan], post=True)
    matches = [row for row in rows if predicate(row["温度℃"]) and (not day or row["日期"] == day)]
    expected_extreme = min(temperatures) if "最低" in reading else max(temperatures)
    assert any(row["温度℃"] == expected_extreme for row in matches)
    assert_rows(events, done, "温度℃", rows, matches, f"温度℃ {op} {label}", verdict)
    if day:
        assert f"日期 == {day}" in done["answer"]


@pytest.mark.parametrize("scope,verdict", [
    ("2026-10-01", "属于正常"),
    ("2026-10-01", "未达标"),
    ("本周", "属于正常"),
], ids=["matching", "contradictory", "main-range-fallback"])
async def test_user_supplied_range_keeps_verdict_with_date_filter(monkeypatch, scope, verdict):
    from smartbi.api import chat

    rows = [{"日期": "2026-10-01", "温度℃": 36}, {"日期": "2026-10-02", "温度℃": 43.2}]
    day = "2026-10-01"
    plan = {"intent": "compute", "filters": [term("日期", "==", day), term("温度℃", ">=", 35), term("温度℃", "<=", 40)],
            "columns": ["日期", "温度℃"]}
    query = f"{scope} 温度按 35～40℃ 核对范围内的记录。"
    tables = {91: (rows, fields(rows))}
    if scope == day:
        events, done, _, calls = await ask_facts(monkeypatch, query, tables, sheet_id="91", plans=[plan], post=True)
        matches = [row for row in rows if row["日期"] == day and 35 <= row["温度℃"] <= 40]
        assert len(matches) == 1 and matches[0]["温度℃"] == 36
        assert_rows(events, done, "温度℃", rows, matches, f"日期 == {day}", verdict)
        assert "温度℃ >= 35" in plain_body(done) and "温度℃ <= 40" in plain_body(done)
    else:
        async def reject_day(_engine, prompt, _system):
            assert json.loads(prompt)["candidates"][0]["filters"][0]["value"] == day
            return '{"decision":"unavailable"}'

        monkeypatch.setattr(chat, "_select_upload_facts", reject_day)
        events, done, prompts, calls = await ask(monkeypatch, query, tables, sheet_id="91", plans=[plan], post=True)
        assert not prompts and all("36" not in str(event) for event in events if event[0] == "chunk")
        assert_reason(events, done)
    assert len(calls) == 1
    assert_stream_body(events, done)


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
    metrics = [{"func": "max", "col": "温度℃"}]
    explicitly_logged = "异常代码" in claim
    if explicitly_logged:
        metrics.append({"func": "sum", "col": "异常代码数"})
    plan = {"intent": "compute", "metrics": metrics}
    events, done, _, calls = await ask_facts(
        monkeypatch, "请说明温度传感器记录。", {91: (rows, fields(rows))}, sheet_id="91", plans=[plan], post=True,
    )
    assert len(calls) == 1 and not done.get("incompleteReason")
    assert f"温度℃ = {max(row['温度℃'] for row in rows):.2f}" in done["answer"]
    if explicitly_logged:
        assert f"异常代码数 = {sum(row['异常代码数'] for row in rows):.2f}" in done["answer"]
    else:
        assert "异常代码数" not in done["answer"]
    assert all(claim not in str(event) and "阈值" not in str(event) for event in events if event[0] in ("done", "chunk"))
    if retained:
        assert done["answer"].count("\n") == int(explicitly_logged)
    else:
        assert "是否异常" not in done["answer"]
    assert_stream_body(events, done)
