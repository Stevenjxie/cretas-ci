"""Verify the upload publication contract at the real ASGI send boundary."""
import asyncio
import json
import re
from decimal import Decimal
from pathlib import Path
from time import perf_counter

import httpx
import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_general_analysis_answer_grounding import assert_chart_stream, fields
from tests.test_upload_daily_ask import assert_complete, post as post_f006, source_rows  # noqa: F401
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401
from tests.test_weimei_upload_r3 import assert_reason


ROWS = [
    {"日期": "2026-08-08", "产品ID": "A01", "产量kg": 120.0},
    {"日期": "2026-08-08", "产品ID": "C01", "产量kg": 164.16},
]

# Human-authored plans that exercise the same full ASGI path as the older
# narrative tests. Keep the row fixture independent of the plan and renderer.
TOTAL = {"intent": "compute", "metrics": [{"func": "sum", "col": "产量kg"}]}
DETAIL = {"intent": "compute", "columns": ["日期", "产品ID", "产量kg"]}
BODY_EVENTS = {"chunk", "charts", "done"}


async def post(monkeypatch, question, answer, locale, *, rows=ROWS, **kwargs):
    async def no_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_matches)
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    return await ask(monkeypatch, question, {71: (rows, fields(rows))}, sheet_id="71", post=True,
                     answer=answer, locale=locale, **kwargs)


def match(candidates, extra=()):
    return json.dumps({"decision": "match", "selections": [
        *({"id": candidate["id"]} for candidate in candidates), *extra,
    ]}, ensure_ascii=False)


def amount(value, locale):
    text = f"{value:,.2f}"
    return text.translate(str.maketrans(".,", ",.")) if locale == "it-IT" else text


def assert_transport(events, done):
    assert done["success"] and not any(kind == "error" for kind, _ in events)
    assert [kind for kind, _ in events].count("done") == 1 and events[-1][0] == "done"
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]
    assert_chart_stream(events, done["charts"])


@pytest.mark.parametrize("disconnect_at", ["awaiting_compute", "sending_progress", None])
async def test_upload_response_joins_computation_before_releasing_stream_resources(disconnect_at):
    from smartbi.api import chat

    started = asyncio.Event()
    disconnected = asyncio.Event()
    release_compute = asyncio.Event()
    trace = []
    sent = []

    async def compute():
        started.set()
        try:
            await release_compute.wait()
            trace.append("compute result")
        finally:
            await asyncio.sleep(0)
            trace.append("compute released")

    async def release_lease():
        # Repeated cancellation from Starlette must not interrupt teardown.
        await asyncio.sleep(0)
        trace.append("lease released")

    async def source(leases):
        leases.push_async_callback(release_lease)
        async with chat._stream_compute_task(compute()) as task:
            await started.wait()
            if disconnect_at == "awaiting_compute":
                disconnected.set()
            else:
                yield chat._sse_event("status", "正在汇总")
            await asyncio.shield(task)
        yield chat._sse_event("done", {"success": True})

    async def send(message):
        body = message.get("body", b"")
        if b"event: status" in body:
            assert "compute released" not in trace
            if disconnect_at == "sending_progress":
                disconnected.set()
                await asyncio.Event().wait()
            release_compute.set()
        sent.append(body)

    async def receive():
        await disconnected.wait()
        return {"type": "http.disconnect"}

    response = chat._ClosingAnalysisStream(chat._analysis_events_with_cleanup(source), media_type="text/event-stream")
    try:
        await asyncio.wait_for(response({"type": "http"}, receive, send), timeout=2)
        expected = ["compute released", "lease released"]
        if disconnect_at is None:
            expected.insert(0, "compute result")
        assert trace == expected
        assert any(b"event: done" in frame for frame in sent) is (disconnect_at is None)
    finally:
        release_compute.set()


async def test_cold_upload_compute_timeout_ends_heartbeat_loop(monkeypatch):
    from smartbi.services import upload_aggregate_cache

    calls = []
    heartbeats = []

    async def no_cached_bundle(*args):
        return None

    async def timed_out(*args):
        calls.append("compute")
        raise TimeoutError("test aggregate timeout")

    def observe(event):
        if event[0] == "status" and "首次查询较慢" in event[1]:
            heartbeats.append(event)
            assert len(heartbeats) <= 1, "Completed aggregate task keeps emitting heartbeat"

    monkeypatch.setattr(upload_aggregate_cache, "load_bundle_from_db", no_cached_bundle)
    monkeypatch.setattr(upload_aggregate_cache, "compute_upload_aggregates", timed_out)
    events, done, _, _ = await asyncio.wait_for(
        post(monkeypatch, "请统计物料表产量", "", "zh-CN", plans=[{**TOTAL, "publish": "exact"}],
             request_options={"upload_explicitly_selected": True}, observe_event=observe),
        timeout=4,
    )
    assert calls == ["compute"]
    assert not heartbeats
    assert_transport(events, done)


async def select_and_publish(monkeypatch, question, locale, *, plans=(TOTAL,), rows=ROWS, response=None, **options):
    from smartbi.api import chat

    trace, sent = [], []

    async def verify(_generator, prompt, _system):
        candidates = json.loads(prompt)["candidates"]
        assert candidates and all(candidate["id"].startswith("upload-") for candidate in candidates)
        assert not any(kind in BODY_EVENTS for _, kind, _ in sent)
        trace.append(("enter", perf_counter()))
        result = match(candidates) if response is None else await response(candidates)
        assert not any(kind in BODY_EVENTS for _, kind, _ in sent)
        trace.append(("return", perf_counter()))
        return result

    monkeypatch.setattr(chat, "_select_upload_facts", verify)
    events, done, narrative, calls = await post(
        monkeypatch, question, "未经绑定 999999 kg", locale, rows=rows, plans=plans,
        observe_event=lambda event: sent.append((perf_counter(), *event)), **options,
    )
    assert not narrative
    assert_transport(events, done)
    assert all("999999" not in str(event) for event in events)
    return events, done, trace, sent, calls


def assert_total(done, locale):
    total = sum(Decimal(str(row["产量kg"])) for row in ROWS)
    assert total == Decimal("284.16")
    assert f"产量kg = {amount(total, locale)} kg" in done["answer"]
    assert not done.get("incompleteReason") and done["source"] == "upload_bound_facts"


@pytest.mark.parametrize("case,reason", [
    ("deadline", "deadline_exceeded"),
    ("provider", "provider_incomplete"),
    ("upstream_timeout", "provider_incomplete"),
    ("empty", "provider_incomplete"),
    ("language", "language_mismatch"),
    ("verification", "verification_failed"),
    ("final_guard", "verification_failed"),
    ("plan", "no_usable_plan"),
    ("complete", None),
])
async def test_fallback_reason_reaches_real_sse_done(monkeypatch, caplog, case, reason):
    from smartbi.api import chat

    locale = "it-IT" if case in ("language", "final_guard") else "zh-CN"
    captures = []
    sensitive = "敏感核对原文 987654"
    options = {"request_id": "ask-fallback-test-01", "observe_feedback_capture": captures.append}
    if case == "deadline":
        monkeypatch.setattr(chat, "_UPLOAD_LLM_SOFT_TIMEOUT_S", 0.04)

    async def provider(candidates):
        if case == "deadline":
            await asyncio.sleep(1)
        if case == "upstream_timeout":
            raise httpx.ReadTimeout("upstream transport read timeout")
        if case == "empty":
            return ""
        if case == "language":
            return sensitive
        if case == "provider":
            return '{"decision":"match","selections":['
        if case in ("verification", "final_guard"):
            return match([], [{"id": candidates[0]["id"] + "-different-scope", "text": sensitive}])
        return match(candidates)

    # Only the active failure boundary chooses the reason code. The language
    # and prose guards used to run after a narrative call that no longer exists.
    expected = {"language_mismatch": "provider_incomplete", "verification_failed": "no_usable_plan"}.get(reason, reason)
    plans = [{"intent": "none"}] if case == "plan" else [TOTAL]
    with caplog.at_level("INFO", logger=chat.__name__):
        events, done, trace, _, calls = await select_and_publish(
            monkeypatch, "请合计源表产量。", locale, plans=plans, response=provider, **options,
        )
    assert len(calls) == 1 and not captures
    assert bool(trace) is (case != "plan")
    assert any(kind == "status" for kind, _ in events)
    assert not done.get("cacheHit")
    assert all(sensitive not in str(event) and "987654" not in str(event) for event in events)
    records = [entry.getMessage() for entry in caplog.records if entry.getMessage().startswith("[ask] request_id=")]
    if expected is None:
        assert_complete(events, done)
        assert_total(done, locale)
        assert trace[0][0] == "enter" and trace[1][0] == "return"
        assert done["charts"] == [] and not done.get("blocks")
        assert records == []
        return
    assert_reason(events, done, expected)
    assert not done.get("blocks")
    [record] = records
    timing = re.fullmatch(
        rf"\[ask\] request_id=ask-fallback-test-01 reason={expected}"
        r" select_ms=(\d+\.\d+) plan_ms=(\d+\.\d+) execute_ms=(\d+\.\d+)"
        r" write_answer_ms=(\d+\.\d+) verify_ms=(\d+\.\d+)",
        record,
    )
    assert timing and float(timing[1]) > 0 and float(timing[4]) == 0
    if case == "deadline":
        assert float(timing[5]) >= 35 and [stage for stage, _ in trace] == ["enter"]
    assert sensitive not in record


@pytest.mark.parametrize("locale", ["en-US", "it-IT"])
@pytest.mark.parametrize("filtered", [False, True])
async def test_structured_selector_never_publishes_offscope_or_foreign_text(monkeypatch, locale, filtered):
    rows = [
        {"日期": "2026-09-15", "产品ID": "SEP-SENTINEL", "产量kg": 9000.99, "投入kg": 10000.0},
        {"日期": "2026-10-04", "产品ID": "A01", "产量kg": 120.50, "投入kg": 150.0},
        {"日期": "2026-10-22", "产品ID": "C01", "产量kg": 164.16, "投入kg": 205.20},
    ]
    scope = [{"col": "日期", "op": "==", "value": "2026-10"}] if filtered else []
    plan = {"intent": "compute", "filters": scope, "group_by": ["产品ID"], "metrics": [
        {"func": "sum", "col": "产量kg"}, {"func": "ratio", "num": ["产量kg"], "den": ["投入kg"]},
    ]}
    markers = ("SEP-SENTINEL", "9000", "999999", "123456", "未经核对")

    async def provider(candidates):
        assert len(candidates) == 2
        assert all(item["numerator"][0]["filters"] == ([["日期", "==", "2026-10"]] if filtered else [])
                   for item in candidates)
        if not filtered:
            return '{"decision":"unavailable"}'
        return match(candidates, [{"id": "unknown", "text": "未经核对的中文 123456"}])

    events, done, trace, _, calls = await select_and_publish(
        monkeypatch, "2026年10月各产品的产量和产出比是什么？", locale, rows=rows, plans=[plan], response=provider,
    )
    assert len(calls) == 1 and len(trace) == 2
    assert all(marker not in str(event) for event in events if event[0] in BODY_EVENTS for marker in markers)
    if not filtered:
        assert_reason(events, done)
        return
    october = [row for row in rows if row["日期"].startswith("2026-10")]
    assert len(october) == 2 and not done.get("incompleteReason")
    assert done["source"] == "upload_bound_facts"
    for row in october:
        assert f"产品ID={row['产品ID']} = {amount(row['产量kg'], locale)} kg" in done["answer"]
        assert amount(row["产量kg"] * 100 / row["投入kg"], locale) + "%" in done["answer"]
    assert all("日期 == 2026-10" in line for line in done["answer"].splitlines())
    charts = {chart["option"]["yAxis"]["name"]: chart["option"] for chart in done["charts"]}
    assert charts.keys() == {"kg", "%"}
    for unit, option in charts.items():
        categories = option["xAxis"]["data"]
        [measure] = option["series"]
        assert set(categories) == {row["产品ID"] for row in october}
        assert measure["name"] == "产量kg" and len(measure["data"]) == len(october)
        actual = dict(zip(categories, measure["data"]))
        expected = {row["产品ID"]: row["产量kg"] if unit == "kg" else row["产量kg"] * 100 / row["投入kg"]
                    for row in october}
        assert actual == pytest.approx(expected)


@pytest.mark.parametrize("locale,parts", [
    ("zh-CN", ("2026-08-08 有生产记录。", "产品产量可以在源表核对。", "记录可用于后续复核。")),
    ("en-US", ("The table contains production records for 2026-08-08.",
               "The quantities are listed in the records.", "The source is available for review.")),
    ("it-IT", ("La tabella contiene dati di produzione del 2026-08-08.",
               "Le quantità sono riportate nella tabella.", "I dati sono disponibili per il controllo.")),
])
async def test_bound_rows_reach_asgi_after_verifier_finishes(monkeypatch, locale, parts):
    async def paused(candidates):
        [candidate] = candidates
        assert candidate["operation"] == "rows" and candidate["columns"] == ["日期", "产品ID", "产量kg"]
        assert candidate["matched_count"] == len(ROWS) and candidate["returned_count"] == len(ROWS)
        await asyncio.sleep(0.03)
        return match(candidates, [{"id": f"unapproved-{n}", "text": part} for n, part in enumerate(parts)])

    events, done, trace, sent, _ = await select_and_publish(
        monkeypatch, "请列出源表中日期、产品和产量。", locale, plans=[DETAIL], response=paused,
    )
    assert [stage for stage, _ in trace] == ["enter", "return"]
    [first] = [(at, text) for at, kind, text in sent if kind == "chunk"]
    assert trace[0][1] < trace[1][1] <= first[0]
    assert first[1] == done["answer"] and not done.get("incompleteReason")
    assert "2026-08-08" in done["answer"] and all(row["产品ID"] in done["answer"] for row in ROWS)
    assert f"产量kg: {amount(ROWS[-1]['产量kg'], locale)}" in done["answer"] and "产量kg: 120" in done["answer"]
    assert done["charts"] == []  # Duplicate source dates are preserved as separate text rows.
    assert all(part not in str(event) for event in events if event[0] in BODY_EVENTS for part in parts)


@pytest.mark.parametrize("locale,question,expected", [
    ("zh-CN", "「产量kg」合计多少？", "284.16 kg"),
    ("en-US", "What is the total for «产量kg»?", "284.16 kg"),
    ("it-IT", "Qual è il totale di «产量kg»?", "284,16 kg"),
])
async def test_direct_answer_sends_before_charts_without_calling_model(monkeypatch, locale, question, expected):
    from smartbi.services import upload_daily_ask

    computed, sends = [], []
    aggregate = upload_daily_ask.answer_upload_aggregate

    def observe_computation(*args, **kwargs):
        answer = aggregate(*args, **kwargs)
        computed.append(perf_counter())
        return answer

    monkeypatch.setattr(upload_daily_ask, "answer_upload_aggregate", observe_computation)
    _, done, prompts, plans = await post(monkeypatch, question, "", locale,
                                        observe_event=lambda event: sends.append((perf_counter(), *event)))
    first, _, text = next(item for item in sends if item[1] == "chunk")
    assert done["source"] == "upload_daily_rollup" and not prompts and not plans
    assert expected in text and done["answer"].startswith(text)
    assert 0 <= first - computed[0] < 0.1
    assert first <= next(at for at, event, _ in sends if event == "charts")


@pytest.mark.parametrize("body,keep", [
    ("产品 A01 的数据可按源表复核。\n\n- - **实施期限**：需在 2026-08-08 前完成数据校验。", "完成数据校验"),
    ("2026-08-08 是源表中的生产日期。", "2026-08-08"),
])
async def test_observation_date_is_not_a_verification_deadline(monkeypatch, body, keep):
    observed_date = keep == "2026-08-08"

    async def provider(candidates):
        return match(candidates, [{"id": "unsupported-deadline", "text": body}])

    events, done, trace, _, _ = await select_and_publish(
        monkeypatch, "请列出源表生产日期。" if observed_date else "请合计产量。", "zh-CN",
        plans=[DETAIL if observed_date else TOTAL], response=provider,
    )
    assert len(trace) == 2 and not done.get("incompleteReason")
    assert ("2026-08-08" in done["answer"]) is observed_date
    assert all("完成数据校验" not in str(event) and body not in str(event) for event in events)
    if observed_date:
        assert done["answer"].count("日期: 2026-08-08") == len(ROWS)
        assert all(row["产品ID"] in done["answer"] for row in ROWS)
    else:
        assert_total(done, "zh-CN")
        assert all(row["产品ID"] not in done["answer"] for row in ROWS)
    assert all("实施期限" not in str(event) for event in events if event[0] in BODY_EVENTS)


@pytest.mark.parametrize("locale,observation,advice", [
    ("zh-CN", "2026-08-08 是源表中的生产日期。", "建议核对产品编码。"),
    ("en-US", "The table has production records for 2026-08-08.", "We recommend checking the product codes."),
    ("it-IT", "La tabella riporta le date di produzione del 2026-08-08.", "Si raccomanda di controllare i codici."),
])
async def test_source_date_waits_for_verification_and_excludes_advice(monkeypatch, locale, observation, advice):
    async def provider(candidates):
        await asyncio.sleep(0)
        return match(candidates, [{"id": "not-an-observation", "text": f"{observation} {advice}"}])

    events, done, trace, sent, _ = await select_and_publish(
        monkeypatch, "列出日期和产品产量。", locale, plans=[DETAIL], response=provider,
    )
    assert len(trace) == 2 and not done.get("incompleteReason")
    assert trace[-1][1] <= next(at for at, kind, _ in sent if kind == "chunk")
    assert done["answer"].count("2026-08-08") == len(ROWS)
    assert all(row["产品ID"] in done["answer"] for row in ROWS)
    assert f"产量kg: {amount(ROWS[-1]['产量kg'], locale)}" in done["answer"]
    assert all(advice not in str(event) and observation not in str(event) for event in events if event[0] in BODY_EVENTS)


async def test_late_advice_does_not_replace_bound_observation(monkeypatch):
    advice = "We recommend checking those codes by 2026-08-08."

    async def provider(candidates):
        await asyncio.sleep(0.02)
        return match(candidates, [{"id": "not-a-bound-fact", "text": advice}])

    events, done, trace, sent, _ = await select_and_publish(
        monkeypatch, "List production dates and quantities.", "en-US", plans=[DETAIL], response=provider,
    )
    assert trace[-1][1] <= next(at for at, kind, _ in sent if kind == "chunk")
    assert not done.get("incompleteReason") and done["answer"].count("2026-08-08") == len(ROWS)
    assert f"Matched {len(ROWS)} / {len(ROWS)} rows" in done["answer"]
    assert f"产量kg: {amount(ROWS[-1]['产量kg'], 'en-US')}" in done["answer"]
    assert all(advice not in str(event) and "as scheduled by the factory" not in str(event) for event in events)


@pytest.mark.parametrize("complete", [False, True], ids=["provider-truncated", "wrong-language-tail"])
async def test_unverified_tail_cannot_publish_unbound_data(monkeypatch, complete):
    async def provider(candidates):
        raw = match(candidates, [{"id": "foreign-tail", "text": "这段混入另一种语言 999999"}])
        return raw if complete else raw[:-2]

    events, done, trace, _, _ = await select_and_publish(
        monkeypatch, "What is the source total?", "en-US", response=provider,
    )
    assert len(trace) == 2
    if complete:
        assert_total(done, "en-US")
        assert "2026-08-08" not in done["answer"] and "A01" not in done["answer"]
    else:
        assert_reason(events, done, "provider_incomplete")
        assert "284.16" not in done["answer"]
        assert not done.get("blocks")
    assert all("另一种语言" not in str(event) for event in events)


@pytest.mark.parametrize("locale,question,unsupported", [
    ("zh-CN", "解释醒发表里的最高实测温度。", "以38℃为上限；不能高于37℃；应维持在36℃；43.2℃峰值偏高。"),
    ("en-US", "Explain the highest recorded proofing temperature.", "Keep it below 38°C."),
    ("it-IT", "Spiega la temperatura massima registrata durante la lievitazione.", "Non deve superare 38 °C."),
])
async def test_upload_verification_fails_closed_in_each_language(monkeypatch, locale, question, unsupported):
    from smartbi.services import upload_answer_binding

    def unavailable(_outcome):
        raise RuntimeError("synthetic verifier failure")

    original = upload_answer_binding._executed_selections
    monkeypatch.setattr(upload_answer_binding, "_executed_selections", unavailable)
    events, done, narrative, planner = await post(
        monkeypatch, question, unsupported, locale,
        rows=[{"Date": "2026-11-01", "Temperature (°C)": 33}, {"Date": "2026-11-02", "Temperature (°C)": 43.2}],
        plans=[{"intent": "compute", "metrics": [{"func": "max", "col": "Temperature (°C)"}]}],
    )
    assert_reason(events, done, "verification_failed")
    assert done["incomplete"] is True
    assert planner and not narrative
    assert unsupported not in done["answer"]
    if locale != "zh-CN":
        assert not re.search(r"[\u4e00-\u9fff]", done["answer"])

    monkeypatch.setattr(upload_answer_binding, "_executed_selections", original)
    events, done, narrative, planner = await post(
        monkeypatch, question, unsupported, locale,
        rows=[{"Date": "2026-11-01", "Temperature (°C)": 33}, {"Date": "2026-11-02", "Temperature (°C)": 43.2}],
        plans=[{"intent": "compute", "publish": "exact", "metrics": [{"func": "max", "col": "Temperature (°C)"}]}],
    )
    assert_transport(events, done)
    assert planner and not narrative and not done.get("incompleteReason")
    assert ("43,20" if locale == "it-IT" else "43.20") in done["answer"]
    assert all(value not in done["answer"] for value in ("38", "维持", "偏高", "superare", "below"))


@pytest.mark.parametrize("phrase", [
    "建议温度控制在 40℃ 左右。", "温度应在 38℃。", "温度偏离工艺区间。", "温度超出工艺范围。",
    "若温度异常，立即停机检查。", "如果温度超过 40℃，立即停机检查。",
    "温度控制标准为 35℃ 至 40℃。", "温度不符合标准。", "建议以 38℃ 为上限。", "工艺上限是 37℃。",
    "温度不能高于 38℃。", "温度应维持在 36℃。", "43.2℃ 的峰值偏高。",
])
async def test_upload_selector_prose_cannot_add_a_threshold(monkeypatch, phrase):
    rows = [{"Temperature (°C)": 33}, {"Temperature (°C)": 43.2}]
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": "Temperature (°C)"}]}

    async def select(candidates):
        decision = json.loads(match(candidates, [{"id": candidates[0]["id"], "text": phrase}]))
        decision["answer"] = phrase
        return json.dumps(decision, ensure_ascii=False)

    events, done, trace, _, _ = await select_and_publish(
        monkeypatch, "请解释最高实测温度。", "zh-CN", rows=rows, plans=[plan], response=select,
    )
    assert [stage for stage, _ in trace] == ["enter", "return"]
    assert "43.20" in done["answer"] and not done.get("incompleteReason")
    assert all(phrase not in str(event) for event in events)


@pytest.mark.parametrize("locale,question,with_limit", [
    ("zh-CN", "醒发表里有多少读数？", "醒发表里高于 38℃ 的读数有多少？"),
    ("en-US", "How many proofing readings are in the upload?", "How many proofing readings exceed 38 °C?"),
    ("it-IT", "Quante misurazioni di lievitazione ci sono?", "Quante misurazioni superano 38 °C?"),
])
async def test_upload_comparison_cannot_supply_its_own_limit(monkeypatch, locale, question, with_limit):
    rows = [{"Temperature (°C)": 33}, {"Temperature (°C)": 43.2}]
    plan = {"intent": "compute", "publish": "exact",
            "filters": [{"col": "Temperature (°C)", "op": ">", "value": 38}],
            "metrics": [{"name": "readings", "func": "count"}]}
    events, done, _, _ = await post(monkeypatch, question, "", locale, rows=rows, plans=[plan])
    assert_reason(events, done, "no_usable_plan")
    events, done, narrative, _ = await post(monkeypatch, with_limit, "", locale, rows=rows, plans=[plan])
    assert_transport(events, done)
    assert not narrative and not done.get("incompleteReason")
    assert "38" in done["answer"] and re.search(r"= 1(?:\s|$)", done["answer"]), done
    if locale != "zh-CN":
        assert not re.search(r"[\u4e00-\u9fff]", done["answer"])


async def test_chinese_facts_stay_buffered_during_provider_pause(monkeypatch):
    async def provider(candidates):
        await asyncio.sleep(0.04)
        return match(candidates)

    events, done, trace, sent, _ = await select_and_publish(monkeypatch, "请合计产量。", "zh-CN", response=provider)
    assert_total(done, "zh-CN")
    started, completed = [at for _, at in trace]
    [chunk] = [at for at, kind, _ in sent if kind == "chunk"]
    assert any(at <= started for at, kind, _ in sent if kind == "status")
    assert 0.03 <= completed - started and completed <= chunk <= sent[-1][0]
    assert [kind for kind, _ in events if kind in BODY_EVENTS] == ["chunk", "done"]


@pytest.mark.parametrize("locale,progress,prose", [
    ("en-US", "Verifying the answer…", "The source table lists the production records."),
    ("it-IT", "Verifica della risposta in corso…", "La tabella contiene i dati della produzione."),
])
async def test_foreign_verification_progress_does_not_publish_mixed_sentence(monkeypatch, locale, progress, prose):
    mixed = "源表记录包含未经核对的数据。 " + prose

    async def provider(_candidates):
        await asyncio.sleep(0)
        return mixed

    events, done, trace, sent, _ = await select_and_publish(
        monkeypatch, "请概述源表记录。", locale, response=provider,
    )
    assert any(at < trace[0][1] for at, kind, _ in sent if kind == "status")
    assert trace[-1][1] <= next(at for at, kind, _ in sent if kind == "chunk")
    assert_reason(events, done, "provider_incomplete")
    assert all(fragment not in done["answer"] for fragment in (progress, prose, "未经核对的数据"))
    assert ("verification" if locale == "en-US" else "verifica") in done["answer"]


async def test_chinese_incomplete_numeric_sentence_stays_buffered_during_provider_pause(monkeypatch):
    async def provider(_candidates):
        await asyncio.sleep(0.02)
        return '{"decision":"match","unsupported":999999'

    events, done, trace, sent, _ = await select_and_publish(
        monkeypatch, "请合计产量。", "zh-CN", response=provider,
    )
    assert_reason(events, done, "provider_incomplete")
    assert len(trace) == 2 and trace[-1][1] <= next(at for at, kind, _ in sent if kind == "chunk")
    assert "284.16" not in done["answer"]
    assert not done.get("blocks") and all(row["产品ID"] not in done["answer"] for row in ROWS)


async def test_chinese_provider_interruption_never_sends_english_sentence(monkeypatch):
    english = "The table lists shipment records."

    async def provider(_candidates):
        return english

    events, done, trace, _, _ = await select_and_publish(monkeypatch, "请合计产量。", "zh-CN", response=provider)
    assert len(trace) == 2 and "核验" in done["answer"]
    assert_reason(events, done, "provider_incomplete")
    assert all(english not in str(event) for event in events)


Q1_RECORDINGS = json.loads((Path(__file__).parent / "fixtures" / "upload_ask_2101_q1.json").read_text(encoding="utf-8"))


@pytest.mark.parametrize("case", Q1_RECORDINGS, ids=lambda case: f"{case['locale']}-Q1-run{case['run']}")
async def test_f006_q1_recorded_regressions(monkeypatch, source_rows, case):
    events, done, prompts, plans = await post_f006(
        monkeypatch, case["question"], source_rows, locale=case["locale"], answer=case["body"],
        complete=case["complete"],
    )
    answer = done["answer"]
    if case["locale"] == "en-US" and case["run"] == 1:
        assert not done.get("incomplete") and "35,640.00 kg" in answer
    elif case["locale"] == "en-US":
        assert "164.16" not in answer and "A01" not in answer
    else:
        assert "实施期限" not in answer and "完成数据校验" not in answer
    assert_complete(events, done)
    assert not prompts and not plans and done["source"] == "upload_daily_rollup"
    assert "35,640.00 kg" in answer and "2026-08-08" in answer  # source range remains visible
