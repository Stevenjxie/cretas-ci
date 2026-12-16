"""Scheduled operating reports use non-stream INSIGHTS on local 27B."""
import asyncio
import datetime
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import ai_level_context, llm_router as r
from llm.api.endpoints import router
from tests.java_price_policy_stub import install_price_policy

CANADA = ("local_canada", "qwen3.8:27b-cretas16k")
AURORA = ("local_aurora_27b", "qwen3.8:27b")
BUSY = "AI 正忙，请稍后再试"


@pytest.fixture
def nodes(monkeypatch, canada_27b, egress_as_factory_request):
    monkeypatch.delenv("LLM_LOCAL_27B_INSIGHTS_TIMEOUT_S", raising=False)
    monkeypatch.delenv("LLM_LOCAL_27B_INSIGHTS_MAX_HOP_S", raising=False)
    monkeypatch.delenv("LLM_LOCAL_27B_INSIGHTS_CHAIN_TIMEOUT_S", raising=False)
    monkeypatch.delenv("LLM_LOCAL_27B_INSIGHTS_STREAM_TOTAL_S", raising=False)
    monkeypatch.delenv("LLM_LOCAL_27B_INSIGHTS_STREAM_TIMEOUT_S", raising=False)
    monkeypatch.delenv("LLM_LOCAL_27B_INSIGHTS_STREAM_CHAIN_TIMEOUT_S", raising=False)
    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    monkeypatch.setenv("NO_PROXY", "127.0.0.1")
    monkeypatch.setenv("LLM_LOCAL_CANADA_BASE_URL", "http://127.0.0.1:11437/v1")
    monkeypatch.setenv("LLM_LOCAL_CANADA_API_KEY", "offline")
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_BASE_URL", "http://127.0.0.1:11441/v1")
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_MODEL", AURORA[1])
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_API_KEY", "offline")
    monkeypatch.setattr(r, "_aurora_quiet_hours", lambda: False)
    monkeypatch.setattr(r, "_f006_lease_is_idle", lambda: True)
    for name in ("_local_inflight", "_aurora_first", "_CB_FAILURES", "_CB_LAST_FAIL"):
        monkeypatch.setattr(r, name, {})
    monkeypatch.setattr(ai_level_context, "configured_chain", lambda slot: [r._LOCAL_PAIR])
    hits = []

    def send(req):
        outcomes.setdefault("bodies", []).append(json.loads(req.content))
        hits.append((req.url.port, json.loads(req.content)["model"]))
        outcomes.setdefault("timeouts", []).append(req.extensions["timeout"]["read"])
        if outcomes.get(len(hits)) == "empty":
            return httpx.Response(200, content=b"")
        if outcomes.get(len(hits)) == "timeout":
            raise httpx.ReadTimeout("test")
        if outcomes.get(len(hits)) == "ok":
            return httpx.Response(200, json={"choices": [{"message": {"content": "local answer"},
                                                          "finish_reason": "stop"}]})
        return httpx.Response(503)

    outcomes = {}
    client = httpx.AsyncClient(transport=httpx.MockTransport(send))
    monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
    app = FastAPI()
    app.include_router(router, prefix="/api/llm")
    with TestClient(app) as api:
        yield api, hits, outcomes


@pytest.mark.parametrize("slot", [r.SLOT.CHAT, r.SLOT.INSIGHTS])
def test_snapshot(nodes, slot, monkeypatch):
    assert r.SLOT_MODELS[slot] == [CANADA, AURORA]
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_MODEL", "qwen3:8b")
    assert r._build_chain(slot) == [CANADA]
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_BASE_URL")
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_MODEL", AURORA[1])
    assert r._build_chain(slot) == [CANADA]


def ask(api, slot="chat", path="chat"):
    return api.post("/api/llm/" + path, json={"slot": slot, "messages": [{"role": "user", "content": "hi"}]})


@pytest.mark.parametrize("slot", ["chat", "insights"])
@pytest.mark.parametrize("path", ["chat", "chat-stream", "tool-call", "intent-classify"])
@pytest.mark.parametrize("failure", ["503", "empty"])
def test_both_fail(nodes, slot, path, failure, monkeypatch):
    monkeypatch.delenv(f"LLM_LOCAL_27B_{slot.upper()}_TIMEOUT_S", raising=False)
    api, hits, outcomes = nodes
    outcomes.update({1: failure, 2: failure})
    clock = Mock(wraps=r.time)
    clock.monotonic.return_value = 0
    monkeypatch.setattr(r, "time", clock)
    response = ask(api, slot, path)
    assert hits == [(11437, CANADA[1]), (11441, AURORA[1])]
    expected = 15.0 if slot == "chat" else (90.0 if path == "chat-stream" else 40.0)
    assert outcomes["timeouts"] == [expected] * 2
    if path != "chat-stream":
        assert response.status_code == 503
        assert response.json()["success"] is False
        assert response.json()["message"] == BUSY
    else:
        events = [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith("data: {")]
        assert events == [{"type": "error", "message": BUSY, "reason": "local_busy"}]


@pytest.mark.parametrize("path", ["chat", "chat-stream"])
def test_empty_chain(nodes, monkeypatch, path):
    api, hits, _ = nodes
    monkeypatch.setattr(r, "_Q1_LOCAL_27B", [])
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    response = ask(api, path=path)
    assert not hits
    assert "AI 服务暂时不可用，请联系管理员。" in response.text
    assert "local_unavailable" in response.text and "local_busy" not in response.text


@pytest.mark.parametrize("caller,automatic,expected", [
    ("llm.report", True, 40),
    ("llm.report", False, 15),
    ("llm.chat", True, 15),
    ("llm.chat", False, 15),
])
def test_operating_report_budget(nodes, monkeypatch, caller, automatic, expected):
    api, hits, outcomes = nodes
    monkeypatch.delenv("LLM_LOCAL_27B_CHAT_TIMEOUT_S", raising=False)
    outcomes[1] = "ok"
    payload = {"slot": "chat", "caller": caller, "messages": [{"role": "user", "content": "report"}]}
    if automatic:
        payload["automatic_report"] = True
    assert api.post("/api/llm/chat", json=payload).status_code == 200
    assert len(hits) == 1
    assert outcomes["timeouts"][0] == pytest.approx(expected, abs=0.1)
    assert "automatic_report" not in outcomes["bodies"][0]


@pytest.mark.asyncio
async def test_scheduled_report_yields_between_factories(nodes, monkeypatch):
    api, hits, outcomes = nodes
    waiters = {}
    monkeypatch.setattr(r, "_LOCAL_WAITERS", waiters)
    outcomes.update({1: "ok", 2: "ok", 3: "ok"})

    def report(factory):
        return api.post("/api/llm/chat", json={
            "slot": "chat", "caller": "llm.report", "automatic_report": True,
            "messages": [{"role": "user", "content": factory}],
        })

    assert report("first").status_code == 200
    # A queued chat must keep its place even if the alternate node is free.
    assert r._local_try_acquire(CANADA)
    chat = asyncio.create_task(r.call_chain(r.SLOT.CHAT, {"messages": [{"role": "user", "content": "hi"}]}))
    try:
        for _ in range(10):
            if waiters.get(CANADA):
                break
            await asyncio.sleep(0)
        assert waiters.get(CANADA)
        response = report("second")
        assert response.status_code == 503
        assert response.json()["data"]["reason"] == "local_busy"
        assert len(hits) == 1
    finally:
        r._local_release(CANADA)
        await chat
    assert not waiters
    assert len(hits) == 2
    assert report("second").status_code == 200
    assert len(hits) == 3


def test_legacy_report_reasoning_only(nodes, monkeypatch):
    from llm.api.endpoints import LLMRequest, _request_slot

    api, hits, _ = nodes
    payload = {"slot": "reasoning", "caller": "llm.report", "messages": [{"role": "user", "content": "report"}]}
    assert api.post("/api/llm/chat", json=payload).json()["message"] == BUSY
    assert hits == [(11437, CANADA[1]), (11441, AURORA[1])]
    assert _request_slot(LLMRequest(**dict(payload, caller=None))) == r.SLOT.REASONING
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    assert _request_slot(LLMRequest(**payload)) == r.SLOT.REASONING


@pytest.mark.parametrize("slot", ["chat", "insights"])
@pytest.mark.parametrize("path", ["chat", "chat-stream"])
def test_27b_hop_override(nodes, slot, path, monkeypatch):
    api, hits, outcomes = nodes
    key = "INSIGHTS_STREAM" if (slot, path) == ("insights", "chat-stream") else slot.upper()
    monkeypatch.setenv(f"LLM_LOCAL_27B_{key}_TIMEOUT_S", "10.5")
    assert BUSY in ask(api, slot, path).text
    assert outcomes["timeouts"] == [10.5, 10.5]
    assert len(hits) == 2
    selected = r.SLOT(slot)
    deadline = 40 if key == "INSIGHTS_STREAM" else 26
    assert r._local_27b_attempt_budget(selected, deadline - 2) == 2
    assert r._local_27b_attempt_budget(selected, deadline) == 0
    monkeypatch.setenv(f"LLM_LOCAL_27B_{slot.upper()}_TIMEOUT_S", "nan")
    assert r._local_27b_attempt_budget(selected, 0) == (15 if slot == "chat" else 40)
    assert r._local_27b_attempt_budget(selected, 15) == (11 if slot == "chat" else 25)


@pytest.mark.asyncio
@pytest.mark.parametrize("timeout,expected", [
    pytest.param(None, 40, id="no-timeout"),
    (30, 30), (60, 60), (150, 110),
])
async def test_insights_nonstream_timeout(nodes, timeout, expected, monkeypatch):
    clock = Mock(wraps=r.time)
    clock.monotonic.return_value = 0
    monkeypatch.setattr(r, "time", clock)
    _, _, outcomes = nodes
    outcomes[1] = "ok"
    kwargs = {} if timeout is None else {"timeout": timeout}
    await r.call_chain(r.SLOT.INSIGHTS, {"messages": [{"role": "user", "content": "hi"}]}, **kwargs)
    assert outcomes["timeouts"] == [expected]


def test_insights_nonstream_limits(nodes, monkeypatch):
    slot = r.SLOT.INSIGHTS
    assert r._local_27b_attempt_budget(slot, 110, explicit_timeout=True) == 5
    assert r._local_27b_attempt_budget(slot, 115, explicit_timeout=True) == 0
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_MAX_HOP_S", "40")
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_CHAIN_TIMEOUT_S", "45")
    assert r._local_27b_attempt_budget(slot, 0, explicit_timeout=True) == 40
    assert r._local_27b_attempt_budget(slot, 40, explicit_timeout=True) == 5
    assert r._local_27b_attempt_budget(slot, 0) == 40
    assert r._local_27b_attempt_budget(slot, 40) == 0


@pytest.mark.asyncio
@pytest.mark.parametrize("prices", [True, False])
async def test_cross_sheet_insights_budget(nodes, monkeypatch, prices):
    from smartbi.api import cross_sheet
    from services import cross_sheet_aggregator as sheets

    api, hits, outcomes = nodes
    policy = install_price_policy(monkeypatch, {"UPLOAD": prices})  # 路由问错 spec 当场红 (B715)
    monkeypatch.setattr(cross_sheet, "insight_tier_scope", lambda *args: None)
    monkeypatch.setattr(sheets, "get_settings", lambda: SimpleNamespace(llm_api_key="offline"))
    monkeypatch.setattr(sheets.CrossSheetAggregator, "_fetch_sheet_data",
                        AsyncMock(return_value=[{"销量": 12}, {"销量": 18}]))
    http = SimpleNamespace(state=SimpleNamespace(
        factory_id="F006", role="factory_super_admin", user_id=9, auth_method="internal"))
    request = cross_sheet.CrossSheetRequest(upload_ids=[1, 2], sheet_names=["甲", "乙"])

    # Advance only the router clock on the first HTTP failure. The second
    # provider must get the five seconds remaining in the 115s chain.
    clock = Mock(wraps=r.time)
    clock.monotonic.side_effect = lambda: 110.0 if hits else 0.0
    monkeypatch.setattr(r, "time", clock)
    outcomes.update({1: "timeout", 2: "ok", 3: "ok"})
    response = await cross_sheet.cross_sheet_analysis(request, http)
    assert outcomes["timeouts"] == [110, 5]
    assert response.success and response.aiSummary == "local answer"
    assert policy.asked == ["UPLOAD"]
    assert "local answer" in ask(api, "insights").text
    assert outcomes["timeouts"] == [110, 5, 40]
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 39) == 1
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 40) == 0


@pytest.mark.asyncio
async def test_cost_nonstream_budget_and_breaker(nodes, monkeypatch):
    from smartbi.api import chat

    api, hits, outcomes = nodes
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    monkeypatch.setattr(chat, "request_scope", lambda *args, **kwargs: None)
    policy = install_price_policy(monkeypatch, {"SALES_OR_FINANCE": True})
    http = SimpleNamespace(state=SimpleNamespace(
        factory_id="F006", role="factory_super_admin", user_id=9, auth_method="internal",
    ), headers={})
    request = chat.GeneralAnalysisRequest(message="分析批次成本", allow_tenant_data_fallback=False)
    clock = Mock(wraps=r.time)
    clock.monotonic.return_value = 0
    monkeypatch.setattr(r, "time", clock)
    outcomes.update({1: "timeout", 2: "timeout", 3: "timeout", 4: "ok"})
    for _ in range(4):
        with pytest.raises(r.LocalModelBusy):
            await chat.general_analysis(request, http)
    assert outcomes["timeouts"] == [110, 110, 110]
    assert policy.asked and set(policy.asked) == {"SALES_OR_FINANCE"}
    assert r._CB_FAILURES == {"/".join(CANADA) + "/insights-nonstream": 3}
    assert "local answer" in ask(api).text
    assert BUSY in ask(api, "insights", "chat-stream").text
    assert outcomes["timeouts"] == [110, 110, 110, 15, 90]
    assert hits == [(11437, CANADA[1])] * 5
    assert not r._local_inflight


@pytest.mark.parametrize("path", ["chat", "chat-stream"])
def test_local_thinking(nodes, monkeypatch, path):
    api, hits, outcomes = nodes
    assert BUSY in ask(api, "insights", path).text
    assert hits == [(11437, CANADA[1]), (11441, AURORA[1])]
    canada, aurora = outcomes["bodies"]
    assert canada["reasoning_effort"] == "none"
    assert "reasoning_effort" not in aurora
    payload = {"enable_thinking": False, "enable_search": False, "thinking_budget": 10}
    assert r._apply_slot_params(r.SLOT.INSIGHTS, *CANADA, payload) == {"reasoning_effort": "none"}
    assert r._apply_slot_params(r.SLOT.INSIGHTS, *AURORA, payload) == {}
    assert r._apply_slot_params(r.SLOT.INSIGHTS, "openai", "gpt-4o", payload) == {}
    assert "reasoning_effort" not in r._apply_slot_params(r.SLOT.INSIGHTS, *r._LOCAL_PAIR, {})
    monkeypatch.setitem(r._SLOT_PARAMS, r.SLOT.INSIGHTS, {})
    assert r._apply_slot_params(r.SLOT.INSIGHTS, *CANADA, payload) == {}


def test_stream_budget(nodes, monkeypatch):
    api, hits, outcomes = nodes
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_STREAM_TIMEOUT_S", "21")
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_TIMEOUT_S", "11")
    monkeypatch.delenv("LLM_LOCAL_27B_CHAT_TIMEOUT_S", raising=False)
    outcomes.update({2: "ok", 3: "ok"})
    assert BUSY in ask(api, "insights", "chat-stream").text
    assert "local answer" in ask(api, "insights").text
    assert "local answer" in ask(api).text
    assert BUSY in ask(api, "chat", "chat-stream").text
    assert outcomes["timeouts"] == [21, 11, 15, 15]
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_STREAM_CHAIN_TIMEOUT_S", "42")
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 40, stream=True) == 2
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 42, stream=True) == 0
    assert r._local_27b_attempt_budget(r.SLOT.CHAT, 26, stream=True) == 0
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_CHAIN_TIMEOUT_S", "26")
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 26, explicit_timeout=True) == 0
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_STREAM_TIMEOUT_S", "nan")
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_STREAM_CHAIN_TIMEOUT_S", "inf")
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 0, stream=True) == 90
    assert r._local_27b_attempt_budget(r.SLOT.INSIGHTS, 60, stream=True) == 30
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    assert r.insights_stream_timeout(30) == 30


@pytest.mark.asyncio
@pytest.mark.parametrize("slot,delay", [(r.SLOT.INSIGHTS, 40), (r.SLOT.CHAT, 20)])
async def test_stream_first_content_deadline(nodes, monkeypatch, slot, delay):
    from services.insights import llm_client

    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    monkeypatch.delenv("LLM_LOCAL_27B_CHAT_TIMEOUT_S", raising=False)
    loop = asyncio.get_running_loop()
    now = loop.time()
    monkeypatch.setattr(loop, "time", lambda: now)
    reads = []

    class DelayedContent(httpx.AsyncByteStream):
        async def __aiter__(self):
            nonlocal now
            reads.append(delay)
            now += delay
            # Allow the real asyncio.timeout_at timer and cancellation to run.
            await asyncio.sleep(0)
            await asyncio.sleep(0)
            yield b'data: {"choices":[{"delta":{"content":"answer"}}]}\n\n'
            yield b'data: [DONE]\n\n'

    def send(req):
        return httpx.Response(200, stream=DelayedContent())

    async with httpx.AsyncClient(transport=httpx.MockTransport(send)) as client:
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        if slot is r.SLOT.INSIGHTS:
            assert [s async for s in llm_client.call_llm_stream("report")] == ["answer"]
        else:
            with pytest.raises(r.LocalModelBusy):
                _ = [e async for e in r.call_chain_stream(slot, {"messages": []})]
    assert reads == [delay]
    assert not r._local_inflight


@pytest.mark.asyncio
@pytest.mark.parametrize("mode", ["sheet", "ordinary", "override", "chain", "total", "late"])
async def test_sheet_first_content(nodes, monkeypatch, caplog, mode):
    from services.insights import llm_client

    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    limits = {"override": "TIMEOUT", "chain": "CHAIN_TIMEOUT", "total": "TOTAL"}
    if mode in limits:
        monkeypatch.setenv(f"LLM_LOCAL_27B_INSIGHTS_STREAM_{limits[mode]}_S", "65")
    loop = asyncio.get_running_loop()
    now = loop.time()
    monkeypatch.setattr(loop, "time", lambda: now)
    caplog.set_level("INFO", logger=r.__name__)

    class Frames(httpx.AsyncByteStream):
        async def __aiter__(self):
            nonlocal now
            now += 30
            yield b'data: {"choices":[{"delta":{"role":"assistant"}}]}\n\n'
            now += 1
            for field in ("reasoning", "thinking", "reasoning_content"):
                delta = {field: "private_trace"}
                yield ("data: " + json.dumps({"choices": [{"delta": delta}]}) + "\n\n").encode()
            now += 60 if mode == "late" else 39
            yield b'data: {"choices":[{"delta":{"content":"answer"}}]}\n\n'
            yield b'data: {"choices":[{"delta":{"content":"!"}}]}\n\ndata: [DONE]\n\n'

    def send(req):
        assert json.loads(req.content)["reasoning_effort"] == "none"
        return httpx.Response(200, stream=Frames())

    async with httpx.AsyncClient(transport=httpx.MockTransport(send)) as client:
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        stream = llm_client.call_llm_stream("private_prompt")
        if mode == "ordinary":
            stream = r.call_chain_stream(r.SLOT.INSIGHTS, {"messages": []})
        if mode in ("ordinary", "sheet"):
            if mode == "ordinary":
                assert [e["text"] async for e in stream if e["type"] == "delta"] == ["answer", "!"]
            else:
                assert "".join([s async for s in stream]) == "answer!"
        else:
            with pytest.raises(r.LocalModelBusy):
                _ = [s async for s in stream]
    timing = [m for m in caplog.messages if m.startswith("[llm_router_stream] first_")]
    assert timing == [
        "[llm_router_stream] first_frame slot=insights elapsed_ms=30000",
        "[llm_router_stream] first_reasoning slot=insights elapsed_ms=31000",
    ] + (["[llm_router_stream] first_content slot=insights elapsed_ms=70000"] if mode in ("ordinary", "sheet") else [])
    assert "private_trace" not in caplog.text and "private_prompt" not in caplog.text
    assert not r._local_inflight


def test_aliyun_on_stream_plain_key(nodes, monkeypatch):
    api, hits, _ = nodes
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    ask(api, "insights", "chat-stream")
    assert hits == [(11437, "qwen3:8b")]
    assert r._CB_FAILURES == {"local_canada/qwen3:8b": 1}


@pytest.mark.asyncio
@pytest.mark.parametrize("second", [r.SLOT.INSIGHTS, r.SLOT.CHAT], ids=["stream", "chat"])
async def test_stream_gate_and_cancellation(nodes, monkeypatch, second):
    monkeypatch.setattr(r, "_LOCAL_MAX_INFLIGHT", 1)
    monkeypatch.setattr(r, "_AURORA_MAX_INFLIGHT", 1)
    reading = {port: asyncio.Event() for port in (11437, 11441)}
    closed = set()
    hits = []

    class Waiting(httpx.AsyncByteStream):
        def __init__(self, port):
            self.port = port

        async def __aiter__(self):
            reading[self.port].set()
            await asyncio.Event().wait()
            yield b""

        async def aclose(self):
            closed.add(self.port)

    def send(req):
        hits.append(req.url.port)
        if len(hits) in (1, 3):
            return httpx.Response(200, stream=Waiting(req.url.port))
        return httpx.Response(200, content=b'data: {"choices":[{"delta":{"content":"chat"}}]}\n\ndata: [DONE]\n\n')

    async def consume(slot):
        return [e async for e in r.call_chain_stream(slot, {"messages": []})]

    async with httpx.AsyncClient(transport=httpx.MockTransport(send)) as client:
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        monkeypatch.setattr(r, "_LOCAL_QUEUE_SECONDS", 0.01, raising=False)
        canada = asyncio.create_task(consume(r.SLOT.INSIGHTS))
        try:
            await asyncio.wait_for(reading[11437].wait(), 2)
            assert r._local_inflight and not closed
            assert await consume(r.SLOT.CHAT) == [{"type": "delta", "text": "chat"}]
            assert hits == [11437, 11437]
            # Force Canada first so Aurora is reached by failover, not rotation.
            r._aurora_first.clear()
            assert r._local_try_acquire(CANADA)
            aurora = asyncio.create_task(consume(second))
            try:
                await asyncio.wait_for(reading[11441].wait(), 2)
                assert hits == [11437, 11437, 11441]
                assert not closed
                for slot in (r.SLOT.CHAT, r.SLOT.INSIGHTS):
                    r._aurora_first[slot] = False
                    with pytest.raises(r.LocalModelBusy) as busy:
                        await consume(slot)
                    assert busy.value.errors == [
                        f"{account}/{model}: local_busy" for account, model in (CANADA, AURORA)
                    ]
                assert hits == [11437, 11437, 11441]
            finally:
                r._local_release(CANADA)
                aurora.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await aurora
            assert closed == {11441}
        finally:
            canada.cancel()
            with pytest.raises(asyncio.CancelledError):
                await canada
        assert closed == {11437, 11441} and not r._local_inflight


@pytest.mark.asyncio
async def test_stream_semaphore_timeout(nodes, monkeypatch):
    from services.insights import llm_client

    sem = asyncio.BoundedSemaphore(0)
    monkeypatch.setattr(llm_client, "get_semaphore", lambda: sem)
    monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_STREAM_TIMEOUT_S", "0.02")
    async with asyncio.timeout(1):
        with pytest.raises(r.LocalModelBusy) as busy:
            await anext(llm_client.call_llm_stream("report"))
    assert busy.value.errors == ["insights: semaphore_timeout"]
    assert sem.locked() and not nodes[1]


@pytest.mark.asyncio
@pytest.mark.parametrize("total", [240, 15])
async def test_stream_total_partial(nodes, monkeypatch, total):
    if total != 240:
        monkeypatch.setenv("LLM_LOCAL_27B_INSIGHTS_STREAM_TOTAL_S", str(total))
    loop = asyncio.get_running_loop()
    now = loop.time()
    monkeypatch.setattr(loop, "time", lambda: now)
    hits = []

    class Trickle(httpx.AsyncByteStream):
        async def __aiter__(self):
            nonlocal now
            for _ in range(total // 10 + 2):
                now += 10
                await asyncio.sleep(0)
                await asyncio.sleep(0)
                yield b'data: {"choices":[{"delta":{"content":"x"}}]}\n\n'
            yield b'data: [DONE]\n\n'

    def send(req):
        hits.append(req.url.port)
        return httpx.Response(200, stream=Trickle())

    async with httpx.AsyncClient(transport=httpx.MockTransport(send)) as client:
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        events = [e async for e in r.call_chain_stream(
            r.SLOT.INSIGHTS, {"messages": []}, include_completion=True)]
    assert events == [{"type": "delta", "text": "x"}] * ((total - 1) // 10)
    assert hits == [11437] and not r._local_inflight and not r._CB_FAILURES


def test_stream_breaker(nodes, monkeypatch):
    api, hits, outcomes = nodes
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    outcomes.update({1: "timeout", 2: "timeout", 3: "timeout", 4: "ok", 5: "ok"})
    for _ in range(4):
        assert BUSY in ask(api, "insights", "chat-stream").text
    assert len(hits) == 3
    assert "local answer" in ask(api).text
    assert "local answer" in ask(api, "insights").text
    assert BUSY in ask(api, "insights", "chat-stream").text
    assert hits == [(11437, CANADA[1])] * 5
    assert not r._local_inflight


def test_timeouts(nodes):
    api, hits, outcomes = nodes
    outcomes.update({1: "timeout", 2: "timeout"})
    assert ask(api).json()["message"] == BUSY
    assert hits == [(11437, CANADA[1]), (11441, AURORA[1])]
    assert not r._local_inflight


@pytest.mark.asyncio
async def test_related_respects_shorter_web_deadline(nodes, monkeypatch):
    from food_kb.api.manual_chat import _generate_related_questions
    from unittest.mock import AsyncMock
    call = AsyncMock(wraps=r.call_chain)
    monkeypatch.setattr(r, "call_chain", call)
    _, hits, outcomes = nodes
    with pytest.raises(r.LocalModelBusy):
        await _generate_related_questions("question", "answer")
    assert len(hits) == 2
    assert all(0 < value <= 13 for value in outcomes["timeouts"])
    assert call.await_args.kwargs["total_timeout"] == 13


def test_rotation_and_failover(nodes):
    api, hits, outcomes = nodes
    outcomes.update({2: "ok", 4: "ok"})
    for _ in range(2):
        assert ask(api).json()["choices"][0]["message"]["content"] == "local answer"
    assert [port for port, _ in hits] == [11437, 11441, 11441, 11437]
    assert not r._local_inflight


def test_cap_across_slots_and_stream(nodes, monkeypatch):
    monkeypatch.setattr(r, "_LOCAL_QUEUE_SECONDS", 0.01, raising=False)
    api, hits, _ = nodes
    assert r._local_try_acquire(AURORA)
    try:
        assert not r._local_try_acquire(AURORA)
        assert ask(api).json()["message"] == BUSY
        assert BUSY in ask(api, "insights", "chat-stream").text
        assert hits == [(11437, CANADA[1])] * 2
    finally:
        r._local_release(AURORA)
    monkeypatch.setattr(r, "_AURORA_MAX_INFLIGHT", 2)
    assert [r._local_try_acquire(AURORA) for _ in range(3)] == [True, True, False]


@pytest.mark.parametrize("hour,minute,skip", [(15, 29, False), (15, 30, True), (16, 29, True), (16, 30, False)])
def test_window(hour, minute, skip):
    assert r._aurora_quiet_hours(datetime.datetime(2026, 12, 12, hour, minute, tzinfo=datetime.timezone.utc)) is skip


@pytest.mark.parametrize("reason", ["window", "unconfigured", "f006"])
def test_canada_only(nodes, monkeypatch, reason):
    api, hits, _ = nodes
    if reason == "window":
        monkeypatch.setattr(r, "_aurora_quiet_hours", lambda: True)
    elif reason == "f006":
        monkeypatch.setattr(r, "_f006_lease_is_idle", lambda: False)
    else:
        monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    assert ask(api).json()["message"] == BUSY
    assert hits == [(11437, CANADA[1])]


def test_circuits_open(nodes, monkeypatch):
    api, hits, _ = nodes
    monkeypatch.setattr(r, "_cb_should_skip", lambda key: True)
    assert ask(api).json()["message"] == BUSY
    assert not hits


@pytest.mark.asyncio
async def test_sheet_metrics_hook_delivers_before_eof(nodes, monkeypatch, caplog):
    from common import llm_client, llm_egress_audit, llm_metrics
    from services.insights import llm_client as sheet

    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    assert ai_level_context.current_level_turn.get() is None
    records, audits = [], []
    monkeypatch.setattr(llm_metrics, "_enqueue", records.append)
    monkeypatch.setattr(llm_egress_audit, "record_egress", audits.append)
    caplog.set_level("INFO", logger=r.__name__)
    tail_requested = False

    class Frames(httpx.AsyncByteStream):
        async def __aiter__(self):
            nonlocal tail_requested
            yield b'data: {"choices":[{"delta":{"reasoning":"private_trace"}}]}\n\n'
            yield b'data: {"choices":[{"delta":{"content":"answer"}}]}\n\n'
            tail_requested = True
            yield b'data: {"choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}\n\n'
            yield b'data: [DONE]\n\n'

    async def send(self, request):
        assert request.url.port == 11437 and json.loads(request.content)["stream"]
        return httpx.Response(200, stream=Frames())

    monkeypatch.setattr(httpx.AsyncHTTPTransport, "handle_async_request", send)
    monkeypatch.setattr(llm_client, "_client", None)
    monkeypatch.setattr(llm_client, "_wrapper", None)
    monkeypatch.setattr(r, "get_llm_http_client", llm_client.get_llm_http_client)
    await llm_client.init_llm_client("http://127.0.0.1:11437/v1", "offline")
    try:
        stream = sheet.call_llm_stream("private_prompt")
        assert await anext(stream) == "answer"
        before_tail = not tail_requested
        assert not records and len(audits) == 1
        assert [chunk async for chunk in stream] == []
        assert before_tail, "metrics hook drained SSE before dispatching first content"
        assert [record["total_tokens"] for record in records] == [5]
        for kind in ("frame", "reasoning", "content"):
            assert caplog.text.count(f"first_{kind} slot=insights elapsed_ms=") == 1
        assert "private_trace" not in caplog.text
    finally:
        await llm_client.close_llm_client()


@pytest.mark.asyncio
@pytest.mark.parametrize("stream", [False, True])
@pytest.mark.parametrize("case", ["fifo", "full", "expiry", "cancel"])
async def test_local_queue(nodes, monkeypatch, caplog, stream, case):
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    caplog.set_level("INFO", logger=r.__name__)
    entered, release = asyncio.Event(), asyncio.Event()
    order = []
    reads = []
    clock = Mock(wraps=r.time)
    clock.monotonic.side_effect = lambda: now
    monkeypatch.setattr(r, "time", clock)
    loop = asyncio.get_running_loop()
    now = loop.time()
    monkeypatch.setattr(loop, "time", lambda: now)

    async def send(req):
        reads.append(req.extensions["timeout"]["read"])
        order.append(json.loads(req.content)["messages"][-1]["content"])
        if len(order) == 1:
            entered.set()
            await release.wait()
        if stream:
            return httpx.Response(200, content=b'data: {"choices":[{"delta":{"content":"ok"}}]}\n\ndata: [DONE]\n\n')
        return httpx.Response(200, json={"choices": [{"message": {"content": "local answer"}, "finish_reason": "stop"}]})

    async def ask_local(i):
        payload = {"messages": [{"role": "user", "content": str(i)}]}
        if stream:
            return [e async for e in r.call_chain_stream(r.SLOT.INSIGHTS, payload)]
        return await r.call_chain(r.SLOT.INSIGHTS, payload)

    async with httpx.AsyncClient(transport=httpx.MockTransport(send)) as client:
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        tasks = [asyncio.create_task(ask_local(0))]
        try:
            await entered.wait()
            for i in range(1, 4):
                tasks.append(asyncio.create_task(ask_local(i)))
                for _ in range(4):
                    await asyncio.sleep(0)
            if case == "full":
                with pytest.raises(r.LocalModelBusy):
                    await ask_local(4)
                assert "queue-full" in caplog.text
            if case == "cancel":
                tasks[1].cancel()
                with pytest.raises(asyncio.CancelledError):
                    await tasks[1]
                tasks.pop(1)
            now += 19.9
            await asyncio.sleep(0)
            assert all(not task.done() for task in tasks)
            if case == "expiry":
                now += 0.2
                for task in tasks[1:]:
                    with pytest.raises(r.LocalModelBusy):
                        await task
                assert "queue-timeout" in caplog.text
                tasks = tasks[:1]
            release.set()
            await asyncio.gather(*tasks)
            assert order == {"expiry": ["0"], "cancel": ["0", "2", "3"]}.get(case, ["0", "1", "2", "3"])
            limit = 90 if stream else 40
            assert reads == pytest.approx([limit] + [limit - 19.9] * (len(order) - 1))
            assert "enqueue" in caplog.text and "wait_ms=" in caplog.text
            if case != "expiry":
                assert "dequeue" in caplog.text
            assert not r._CB_FAILURES and not r._local_inflight
        finally:
            release.set()
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)


@pytest.mark.asyncio
async def test_local_breaker_clock(nodes, monkeypatch):
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL")
    _, hits, outcomes = nodes
    now = r.time.time()
    monkeypatch.setattr(r.time, "time", lambda: now)
    outcomes.update({1: "timeout", 2: "timeout", 3: "timeout", 4: "ok"})
    for i in range(3):
        with pytest.raises(r.LocalModelBusy):
            await r.call_chain(r.SLOT.CHAT, {"messages": []})
        assert len(hits) == i + 1
    now += 29.99
    with pytest.raises(r.LocalModelBusy):
        await r.call_chain(r.SLOT.CHAT, {"messages": []})
    assert len(hits) == 3
    now += 0.02
    await r.call_chain(r.SLOT.CHAT, {"messages": []})
    assert len(hits) == 4 and not any(r._CB_FAILURES.values())
