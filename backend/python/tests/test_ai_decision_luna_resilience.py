"""Real intent HTTP route and HTTPX pools with a loopback-only Decisions supplier."""
import asyncio
import json
import os
import subprocess
import sys
import time
from collections import Counter
from contextlib import asynccontextmanager
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")
from fastapi import FastAPI, Request
from prometheus_client import REGISTRY
from prometheus_client.parser import text_string_to_metric_families
from prometheus_fastapi_instrumentator import Instrumentator

from ai import api, legacy_exit_metrics, registry
from ai.config import AIConfig
from ai.db import IntentSnapshot
from ai.matcher.decision import LETTERS, DecisionMatcher, RequestPurpose
from ai.matcher.fallback_combo import ACTS
from ai.orchestrator import Orchestrator
from common import llm_client, llm_decision_guard, llm_router

FACTORY = "F_LUNA_LOCAL"
ROWS = [
    {"id": "1", "intent_code": "ORDER_LIST", "intent_name": "订单列表", "description": "查订单",
     "intent_category": "SALES", "business_type": "FACTORY", "is_active": True, "sensitivity_level": "LOW"},
    {"id": "2", "intent_code": "ORDER_STATUS", "intent_name": "订单状态", "description": "查订单状态",
     "intent_category": "SALES", "business_type": "FACTORY", "is_active": True, "sensitivity_level": "LOW"},
]
BODY = {"query": "查订单列表", "factoryId": FACTORY, "businessType": "FACTORY",
        "role": "operator", "userId": "1", "askPolicy": "AGGRESSIVE"}
OLD_BUDGET_SECONDS = 0.6


class Matcher(DecisionMatcher):
    async def shortlist(self, query, role, visible, history=None):
        return [row["intent_code"] for row in ROWS]

    async def request_purpose(self, query, role, history=None):
        return RequestPurpose.CURRENT

    async def choose_qwen(self, query, role, options, history=None, special_options=False, *,
                          free_logprobs_only=False):
        return {"ORDER_STATUS": 0.98, "ORDER_LIST": 0.02}

    async def _call(self, payload, body_validator=None, content_validator=None, *, free_logprobs_only=False):
        assert "这句话在对话中是什么动作" in payload["messages"][1]["content"]
        top = [{"token": LETTERS[ACTS.index("NEW_TASK")], "logprob": 0.0}]
        return {"choices": [{"logprobs": {"content": [{"top_logprobs": top}]}}]}


class Empty:
    async def match(self, *args, **kwargs):
        return []


class FakeSupplier:
    def __init__(self):
        self.mode = {"choice": "ok", "predicate": "ok"}
        self.calls = Counter()
        self.connections = {"choice": set(), "predicate": set()}
        self.handlers = set()
        self.sequence = 0
        self.arrived = asyncio.Event()
        self.release = asyncio.Event()
        self.predicate_probability = 0.05
        self.choice_probabilities = {"ORDER_LIST": 0.95}  # 意图码 -> 概率, 没列的是 0

    async def serve(self, reader, writer):
        self.sequence += 1
        connection = self.sequence
        task = asyncio.current_task()
        self.handlers.add(task)
        try:
            while wire := await reader.readline():
                method, target, _ = wire.decode("ascii").split()
                assert method == "POST" and target.startswith("http://127.0.0.1:") and target.endswith("/decisions")
                headers = {}
                while (line := await reader.readline()) != b"\r\n":
                    name, value = line.decode("ascii").split(":", 1)
                    headers[name.lower()] = value.strip()
                assert headers["authorization"] == "Bearer loopback-test"
                body = json.loads(await reader.readexactly(int(headers["content-length"])))
                question = body["questions"][0]
                lane = question["type"]
                self.calls[lane] += 1
                self.connections[lane].add(connection)
                self.arrived.set()
                mode = self.mode[lane]
                if mode == "drop":
                    return
                if mode == "slow":
                    await asyncio.sleep(OLD_BUDGET_SECONDS * 3)
                elif mode == "hold":
                    await self.release.wait()
                if mode == "429":
                    raw, status = b'{"error":{"code":"rate_limit_exceeded"}}', "429 Too Many Requests"
                else:
                    answer = {"type": "refusal" if mode == "refusal" else lane, "name": question["name"]}
                    if mode == "refusal":
                        answer["refusal"] = "cannot answer"
                    elif mode == "wrong_name":
                        answer.update(type="refusal", name="someone_else")
                    elif lane == "choice":
                        answer["probabilities"] = [
                            {"value": row["value"], "probability": self.choice_probabilities.get(
                                row["description"].split("：", 1)[0], 0.0)} for row in question["choices"]
                        ]
                    else:
                        answer["probability"] = self.predicate_probability
                    raw, status = json.dumps({"answers": [answer]}).encode(), "200 OK"
                writer.write(f"HTTP/1.1 {status}\r\nContent-Length: {len(raw)}\r\n\r\n".encode() + raw)
                await writer.drain()
        except (ConnectionError, asyncio.IncompleteReadError, asyncio.CancelledError):
            pass
        finally:
            self.handlers.discard(task)
            writer.close()
            try:
                await writer.wait_closed()
            except ConnectionError:
                pass


@pytest.fixture
def local_only(monkeypatch, egress_as_factory_request):
    # The process-wide guard can retain an open circuit if the OS reuses a loopback port.
    monkeypatch.setattr(llm_router, "_decisions_guard", llm_decision_guard.DecisionsGuard())
    registry.set_registry(registry.RegistrySnapshot())
    monkeypatch.setattr(api, "get_current_snapshot", lambda: IntentSnapshot(rows=ROWS))
    monkeypatch.setenv("LLM_OPENAI_API_KEY", "loopback-test")
    monkeypatch.setenv("LLM_EGRESS_FORCE", "primary")
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *args, **kwargs: None)
    monkeypatch.setattr(llm_router, "aliyun_decision_enabled", lambda: False)
    for state in (llm_router._CB_FAILURES, llm_router._CB_LAST_FAIL, llm_router._QUOTA_EXHAUSTED_UNTIL):
        monkeypatch.delitem(state, "openai/gpt-6-luna", raising=False)
    yield
    registry.set_registry(registry.RegistrySnapshot())


@asynccontextmanager
async def routes(monkeypatch, luna_policy="factory", matcher_timeout=OLD_BUDGET_SECONDS * 2):
    supplier = FakeSupplier()
    server = await asyncio.start_server(supplier.serve, "127.0.0.1", 0)
    port = server.sockets[0].getsockname()[1]
    monkeypatch.setenv("LLM_EGRESS_PROXY", f"http://127.0.0.1:{port}")
    monkeypatch.setenv("LLM_OPENAI_BASE_URL", f"http://127.0.0.1:{port}/v1")
    app = FastAPI()
    app.include_router(api.router)
    Instrumentator().expose(app, endpoint="/metrics")
    app.state.ai_orchestrator = Orchestrator(
        semantic_matcher=Empty(), classifier_matcher=Empty(), llm_matcher=Empty(),
        candidate_retriever=Empty(), decision_matcher=Matcher(timeout_s=matcher_timeout),
        config=AIConfig(decision_business_types="FACTORY", decision_special_options=True,
                        decision_fallback="combo", decision_luna_policy=luna_policy))

    @app.middleware("http")
    async def local_auth(request: Request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = FACTORY
        return await call_next(request)

    try:
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://local") as client:
            yield supplier, client
    finally:
        await llm_client.close_llm_client()
        server.close()
        await server.wait_closed()
        tasks = tuple(supplier.handlers)
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def match(client):
    start = time.perf_counter()
    data = await match_data(client)
    return data["bestMatch"]["intentCode"], time.perf_counter() - start


async def match_data(client, **body):
    response = await client.post("/api/ai/intent/match", json={**BODY, **body})
    result = response.json()
    assert response.status_code == 200 and result["success"], result
    return result["data"]


async def wait_for_calls(supplier, lane, count):
    async def wait():
        while supplier.calls[lane] < count:
            supplier.arrived.clear()
            await supplier.arrived.wait()

    # Only guard against a missing signal. Each arrival wakes the counter check.
    await asyncio.wait_for(wait(), 10)


def outcome(lane, reason):
    labels = {"slot": f"decision_{lane}", "outcome": reason}
    return REGISTRY.get_sample_value("llm_decision_requests_total", labels) or 0


def p95(samples):
    return sorted(samples)[(95 * len(samples) + 99) // 100 - 1]


@pytest.mark.usefixtures("local_only")
def test_choices_have_their_own_pool_and_predicate_saturation_does_not_block_them(monkeypatch):
    async def run():
        # Keep holders alive during setup even on slow runners.
        async with routes(monkeypatch, matcher_timeout=60) as (supplier, client):
            supplier.mode["predicate"] = "hold"
            first = [asyncio.create_task(match(client)) for _ in range(8)]
            try:
                pool_size = llm_decision_guard.DECISIONS_MAX_INFLIGHT["decision_predicate"]
                await wait_for_calls(supplier, "predicate", pool_size)
                results = await asyncio.gather(*(match(client) for _ in range(5)))
                assert all(code == "ORDER_LIST" for code, _ in results)
                assert supplier.calls["predicate"] == 4
            finally:
                supplier.release.set()
                await asyncio.gather(*first)
            assert (await match(client))[0] == "ORDER_LIST"
            assert supplier.connections["choice"].isdisjoint(supplier.connections["predicate"])

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_fifty_slow_requests_fall_back_with_capped_admission_and_no_retry(monkeypatch):
    # The slow path must be abandoned within the old budget, then fall back.
    # Observe the actual outer cancellation deadline instead of scheduler latency.
    deadlines = []
    admitted_peak = Counter()
    original_wait_for = asyncio.wait_for
    original_admit = llm_router._decisions_guard.admit

    def observe_admit(endpoint, slot):
        admission, reason = original_admit(endpoint, slot)
        if admission is not None:
            lanes = llm_router._decisions_guard._inflight[admission.egress]
            admitted_peak[slot] = max(admitted_peak[slot], lanes[slot])
        return admission, reason

    async def observe_deadline(awaitable, timeout):
        if getattr(awaitable, "__qualname__", "").endswith("_post_decisions.<locals>.send"):
            deadlines.append((awaitable.cr_frame.f_locals["slot_label"], timeout))
        return await original_wait_for(awaitable, timeout)

    monkeypatch.setattr(asyncio, "wait_for", observe_deadline)
    monkeypatch.setattr(llm_router._decisions_guard, "admit", observe_admit)

    async def run():
        async with routes(monkeypatch, matcher_timeout=60) as (supplier, client):
            # Warm the route before exercising the burst.
            assert (await match(client))[0] == "ORDER_LIST"
            client._transport.app.state.ai_orchestrator.decision_matcher.timeout_s = OLD_BUDGET_SECONDS * 2
            deadlines.clear()
            admitted_peak.clear()
            supplier.calls.clear()
            supplier.mode = dict.fromkeys(supplier.mode, "slow")
            baseline = {(lane, reason): outcome(lane, reason)
                        for lane in ("choice", "predicate") for reason in ("timeout", "busy", "cancelled")}
            results = await asyncio.gather(*(match(client) for _ in range(50)))
            assert all(code == "ORDER_STATUS" for code, _ in results)
            choice_timeouts = outcome("choice", "timeout") - baseline["choice", "timeout"]
            choice_busy = outcome("choice", "busy") - baseline["choice", "busy"]
            predicate_timeouts = outcome("predicate", "timeout") - baseline["predicate", "timeout"]
            predicate_cancelled = outcome("predicate", "cancelled") - baseline["predicate", "cancelled"]
            assert choice_timeouts + choice_busy == 50
            assert sum(slot == "decision_choice" for slot, _ in deadlines) == choice_timeouts
            assert sum(slot == "decision_predicate" for slot, _ in deadlines) == predicate_timeouts + predicate_cancelled
            assert deadlines and all(0 < deadline <= OLD_BUDGET_SECONDS for _, deadline in deadlines)
            assert choice_timeouts >= 1
            assert 1 <= admitted_peak["decision_choice"] <= 16
            assert admitted_peak["decision_predicate"] <= 4
            assert supplier.calls["choice"] <= choice_timeouts
            assert supplier.calls["predicate"] <= predicate_timeouts + predicate_cancelled

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_disconnect_and_429_open_then_only_one_probe_restores_primary(monkeypatch):
    async def run():
        async with routes(monkeypatch, luna_policy="v1", matcher_timeout=60) as (supplier, client):
            clock = SimpleNamespace(monotonic=lambda: 100.0)
            monkeypatch.setattr(llm_decision_guard, "time", clock)
            assert (await match(client))[0] == "ORDER_LIST"
            supplier.calls.clear()
            for mode in ("drop", "429"):
                supplier.mode["choice"] = mode
                assert (await match(client))[0] == "ORDER_STATUS"
            assert supplier.calls["choice"] == 2
            supplier.mode["choice"] = "hold"
            supplier.arrived.clear()
            clock.monotonic = lambda: 104.999
            assert (await match(client))[0] == "ORDER_STATUS"
            assert supplier.calls["choice"] == 2
            clock.monotonic = lambda: 105.0
            cancelled_probe = asyncio.create_task(match(client))
            try:
                arrived = asyncio.create_task(supplier.arrived.wait())
                try:
                    done, _ = await asyncio.wait({arrived, cancelled_probe}, timeout=3,
                                                 return_when=asyncio.FIRST_COMPLETED)
                    assert arrived in done and supplier.calls["choice"] == 3, "probe must enter at cooldown boundary"
                    endpoint = (os.environ["LLM_OPENAI_BASE_URL"] + "/decisions", os.environ["LLM_EGRESS_PROXY"])
                    admission, reason = llm_router._decisions_guard.admit(endpoint, "decision_choice")
                    if admission is not None:
                        llm_router._decisions_guard.finish(admission, healthy=None)
                    assert admission is None and reason == "cb_open", "only one half-open probe may enter"
                finally:
                    arrived.cancel()
                    await asyncio.gather(arrived, return_exceptions=True)
            finally:
                cancelled_probe.cancel()
                await asyncio.gather(cancelled_probe, return_exceptions=True)
            supplier.arrived.clear()
            wave = [asyncio.create_task(match(client)) for _ in range(15)]
            try:
                await wait_for_calls(supplier, "choice", 4)
                async def wait_for_blocked_requests():
                    while sum(task.done() for task in wave) < 14:
                        await asyncio.sleep(0)
                await asyncio.wait_for(wait_for_blocked_requests(), 3)
                assert supplier.calls["choice"] == 4
            finally:
                supplier.release.set()
                results = await asyncio.gather(*wave)
            assert sum(code == "ORDER_LIST" for code, _ in results) == 1
            assert (await match(client))[0] == "ORDER_LIST"

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
@pytest.mark.parametrize("ask_p, final, why", [(0.05, "EXECUTE", "lunaReadWithDefaults"),
                                               (0.95, "CLARIFY_CANDIDATES", "lunaAsk")])
def test_decision_log_says_what_luna_answered_and_why_it_asked(monkeypatch, caplog, ask_p, final, why):
    """LUNA-DECISION-LOG-1214: Luna 作决定时 intent_decision_result 原来只有 top=[] none=- clarify_b=-,
    线上查不出它为什么先问 (12-14「继续报工」有时恢复、有时出三个选项)。行尾补主路的概率和压成先问的那条规则。"""
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.predicate_probability = ask_p
            with caplog.at_level("INFO", logger="ai.api"):
                return await match_data(client)
    data = asyncio.run(run())
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("intent_decision_result ")]
    assert len(lines) == 1
    line = lines[0]
    assert f"final={final}" in line and bool(data["requiresConfirmation"]) == (final != "EXECUTE")
    assert "top=[] none=- clarify_b=-" in line                       # B 的字段照旧: 这一轮不是 B 答的
    assert "main_top=[ORDER_LIST:0.9500,ORDER_STATUS:0.0000]" in line
    assert f"main_ask={ask_p:.4f}" in line
    marks = line.rsplit(" why=", 1)[1].split(" shortlist=", 1)[0].split(",")
    assert line.endswith(" shortlist=ok")                             # SHORTLIST-LUNA-1215: 粗选结果也进行尾
    assert why in marks and ("decisionClarify" in marks) == (final != "EXECUTE")
    assert line.index(" task_state_fp=") < line.index(" main_top=")   # 新字段只加在行尾
    assert BODY["query"] not in line


@pytest.mark.usefixtures("local_only")
@pytest.mark.parametrize("raw, answered_by_luna", [(None, False), ("abc", False), ("3", True)])
def test_a_larger_luna_cap_lets_a_slow_luna_answer(monkeypatch, raw, answered_by_luna):
    """LUNA-TIMEOUT-ENV-1214: 真入口 /api/ai/intent/match + 真 llm_router; 假供应商 1.8 秒才回。
    matcher 预算 1.2 秒 ⇒ 默认上限 0.6 秒: Luna 超时, 退路答 ORDER_STATUS。
    AI_DECISION_LUNA_TIMEOUT_S=3: 等到了, Luna 答 ORDER_LIST。坏值等于没配。"""
    if raw is None:
        monkeypatch.delenv("AI_DECISION_LUNA_TIMEOUT_S", raising=False)
    else:
        monkeypatch.setenv("AI_DECISION_LUNA_TIMEOUT_S", raw)

    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.mode.update(choice="slow", predicate="slow")
            code = (await match(client))[0]
            assert supplier.calls["choice"] == 1
            return code
    assert asyncio.run(run()) == ("ORDER_LIST" if answered_by_luna else "ORDER_STATUS")


@pytest.mark.usefixtures("local_only")
def test_one_slow_turn_does_not_take_luna_away_from_the_next_question(monkeypatch):
    """LUNA-TIMEOUTS-1214: 一轮里「选意图」「判先问」同时超时 (Luna 慢了一下) 只算一次慢。
    生产 12-14 这样的一轮自己就把熔断打开, 紧跟着的问题全部跳过 Luna 走退路 (3 次超时带出 8 次 cb_open)。
    真的 llm_router + 真的 guard + 真的 HTTP 连接, 只有供应商是本机假的; 两个请求像一轮对话那样同时发。"""
    choices = [("A", "ORDER_LIST：订单列表"), ("B", "ORDER_STATUS：订单状态")]
    messages = [{"role": "user", "content": "查订单列表"}]

    async def turn(timeout):
        return await asyncio.gather(
            llm_router.call_decision_choice(messages, choices, name="intent", timeout=timeout),
            llm_router.call_decision_predicate(messages, "需要先问清楚", name="ask", timeout=timeout),
            return_exceptions=True)

    def reasons(results):
        return [str(r).rsplit(": ", 1)[-1] if isinstance(r, Exception) else "ok" for r in results]

    async def run():
        async with routes(monkeypatch) as (supplier, _client):
            assert reasons(await turn(2.0)) == ["ok", "ok"]
            supplier.mode.update(choice="slow", predicate="slow")
            assert reasons(await turn(0.3)) == ["timeout", "timeout"]      # 一轮慢: 两个一起超时
            supplier.mode.update(choice="ok", predicate="ok")
            assert reasons(await turn(2.0)) == ["ok", "ok"]                # 下一轮 Luna 照常答, 没有 cb_open
            supplier.mode.update(choice="slow", predicate="slow")
            assert reasons(await turn(0.3)) == ["timeout", "timeout"]
            assert reasons(await turn(0.3)) == ["timeout", "timeout"]      # 连着第二轮慢: 这才打开
            supplier.mode.update(choice="ok", predicate="ok")
            assert reasons(await turn(2.0)) == ["cb_open", "cb_open"]

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_circuit_is_scoped_to_endpoint_and_missing_configuration_is_counted(monkeypatch, caplog):
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.mode = dict.fromkeys(supplier.mode, "429")
            alarm = legacy_exit_metrics.LUNA_ALARM
            monkeypatch.setattr(alarm, "min_samples", 2)
            alarm._reset(time.time())
            for _ in range(2):
                assert (await match(client))[0] == "ORDER_STATUS"
            assert "INTENT_LEGACY_EXIT_ALERT" in caplog.text and "luna_to_qwen_fallback" in caplog.text
            before_open = outcome("choice", "cb_open")
            assert (await match(client))[0] == "ORDER_STATUS"
            assert outcome("choice", "cb_open") == before_open + 1
            for mode in supplier.mode:
                supplier.mode[mode] = "ok"
            monkeypatch.setenv("LLM_OPENAI_BASE_URL", os.environ["LLM_OPENAI_BASE_URL"] + "/other")
            before_success = outcome("choice", "success")
            assert (await match(client))[0] == "ORDER_LIST"
            assert outcome("choice", "success") == before_success + 1
            before_unset = outcome("choice", "not_configured")
            calls = supplier.calls.copy()
            monkeypatch.delenv("LLM_OPENAI_API_KEY")
            assert (await match(client))[0] == "ORDER_STATUS"
            assert outcome("choice", "not_configured") == before_unset + 1
            assert supplier.calls == calls
            metrics = await client.get("/metrics")
            assert metrics.status_code == 200
            for result in ("success", "not_configured", "cb_open"):
                labels = f'outcome="{result}",slot="decision_choice"'
                assert f"llm_decision_requests_total{{{labels}}}" in metrics.text

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_success_from_before_open_does_not_close_circuit(monkeypatch):
    async def run():
        async with routes(monkeypatch, luna_policy="v1") as (supplier, client):
            supplier.mode["choice"] = "hold"
            late = asyncio.create_task(match(client))
            try:
                await wait_for_calls(supplier, "choice", 1)
                supplier.mode["choice"] = "429"
                for _ in range(2):
                    assert (await match(client))[0] == "ORDER_STATUS"
            finally:
                supplier.release.set()
                assert (await late)[0] == "ORDER_LIST"
            supplier.mode["choice"] = "ok"
            assert (await match(client))[0] == "ORDER_STATUS"
            assert supplier.calls["choice"] == 3

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_httpx_pool_timeout_has_short_wait_and_does_not_trip_circuit(monkeypatch):
    from common.llm_decision_guard import DECISIONS_MAX_INFLIGHT

    pool_timeouts = []
    original_post = llm_client._RedactingLLMClient.post

    async def observe_post(self, url, **kwargs):
        pool_timeouts.append(kwargs["timeout"].pool)
        return await original_post(self, url, **kwargs)

    monkeypatch.setattr(llm_client._RedactingLLMClient, "post", observe_post)

    async def run():
        async with routes(monkeypatch, luna_policy="v1", matcher_timeout=60) as (supplier, client):
            # Shrink just the actual HTTPX pool to exercise backpressure independently of admission.
            with monkeypatch.context() as pool_limit:
                pool_limit.setitem(DECISIONS_MAX_INFLIGHT, "decision_choice", 1)
                llm_client.get_decision_http_client("decision_choice", os.environ["LLM_EGRESS_PROXY"])
            supplier.mode["choice"] = "hold"
            first = asyncio.create_task(match(client))
            try:
                await wait_for_calls(supplier, "choice", 1)
                baseline = outcome("choice", "pool_timeout")
                results = await asyncio.gather(match(client), match(client))
                assert all(code == "ORDER_STATUS" for code, _ in results)
                assert len(pool_timeouts) == 3
                assert all(0 < timeout <= 0.05 for timeout in pool_timeouts)
                assert outcome("choice", "pool_timeout") == baseline + 2
                assert supplier.calls["choice"] == 1
            finally:
                supplier.release.set()
                await first
            assert (await match(client))[0] == "ORDER_LIST"
            assert supplier.calls["choice"] == 2

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_warm_primary_reuses_the_decision_connections(monkeypatch):
    async def run():
        async with routes(monkeypatch, matcher_timeout=60) as (supplier, client):
            assert (await match(client))[0] == "ORDER_LIST"
            warm_connections = set(supplier.connections["choice"])
            assert len(warm_connections) == 1
            initial_calls = supplier.calls["choice"]
            initial_successes = outcome("choice", "success")
            results = [await match(client) for _ in range(30)]
            latency = p95([elapsed for _, elapsed in results])
            print(f"warm loopback p95={latency:.4f}s n={len(results)}")
            assert all(code == "ORDER_LIST" for code, _ in results)
            assert supplier.calls["choice"] == initial_calls + len(results)
            assert outcome("choice", "success") == initial_successes + len(results)
            assert supplier.connections["choice"] == warm_connections

    asyncio.run(run())


#: 判断题被挡在门外 (并发上限 / 连接池等不到) 时, 选择题长什么样决定这句话的去向 (12-15 起, 原先一律先问):
#: 只读、领先第二名 >= 0.3、选择题自己的「先问」和「以上都不是」都不高 ⇒ 按默认值办, 并让 Java 再核一次只读;
#: 差任何一条 (领先不够 / 首选是写目标) ⇒ 照旧先问。判断题能答时 (baseline) 永远听判断题的。
UNAVAILABLE_PREDICATE_SHAPES = {
    "clear_read_runs": ({"ORDER_LIST": 0.95}, False),
    "narrow_lead_still_asks": ({"ORDER_LIST": 0.55, "ORDER_STATUS": 0.40}, True),
    "write_top_still_asks": ({"ORDER_LIST": 0.95}, True),  # 同一组数字, 首选在本用例里标成写目标 (敏感级别 HIGH)
}


@pytest.mark.usefixtures("local_only")
@pytest.mark.parametrize("shape", list(UNAVAILABLE_PREDICATE_SHAPES))
@pytest.mark.parametrize("policy", ["AGGRESSIVE", "CONSERVATIVE"])
@pytest.mark.parametrize("blocked_by", ["busy", "pool_timeout"])
def test_unavailable_predicate_still_asks(monkeypatch, policy, blocked_by, shape):
    choice_probabilities, still_asks = UNAVAILABLE_PREDICATE_SHAPES[shape]
    if shape == "write_top_still_asks":
        monkeypatch.setitem(ROWS[0], "sensitivity_level", "HIGH")

    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.predicate_probability = 0.95
            supplier.choice_probabilities = choice_probabilities
            if blocked_by == "pool_timeout":
                with monkeypatch.context() as pool_limit:
                    pool_limit.setitem(llm_decision_guard.DECISIONS_MAX_INFLIGHT, "decision_predicate", 1)
                    llm_client.get_decision_http_client("decision_predicate", os.environ["LLM_EGRESS_PROXY"])

            baseline = await match_data(client, askPolicy=policy)
            assert baseline["requiresConfirmation"] is True
            assert baseline["timingMs"]["lunaAskP"] == 950
            holder_count = 4 if blocked_by == "busy" else 1
            supplier.mode["predicate"] = "hold"
            pending = [asyncio.create_task(match_data(client, askPolicy=policy)) for _ in range(holder_count)]
            try:
                await wait_for_calls(supplier, "predicate", 1 + holder_count)
                seen = supplier.calls.copy()
                blocked_before = outcome("predicate", blocked_by)
                during = await match_data(client, askPolicy=policy)
                assert supplier.calls["predicate"] == seen["predicate"]
                assert outcome("predicate", blocked_by) == blocked_before + 1
                assert supplier.calls["choice"] == seen["choice"] + 1
                assert during["bestMatch"]["intentCode"] == baseline["bestMatch"]["intentCode"]
                assert "lunaAskP" not in during["timingMs"]
                assert during["timingMs"]["lunaPredicateUnavailable"] == 1
                assert during["requiresConfirmation"] is still_asks
                if still_asks:
                    assert during["timingMs"]["decisionClarify"] == 1
                    assert "lunaAskMissingRead" not in during["timingMs"]
                    assert "purposeReadOnly" not in during["timingMs"]
                else:
                    assert during["timingMs"]["lunaAskMissingRead"] == 1
                    assert during["timingMs"]["purposeReadOnly"] == 1  # Java 按工具声明再核一次只读
                    assert "decisionClarify" not in during["timingMs"]
            finally:
                supplier.release.set()
                await asyncio.gather(*pending)

            supplier.mode = dict.fromkeys(supplier.mode, "ok")
            recovered = await match_data(client, askPolicy=policy)
            assert recovered["requiresConfirmation"] is True
            assert recovered["timingMs"]["lunaAskP"] == 950
            supplier.predicate_probability = 0.05
            healthy = await match_data(client, askPolicy=policy)
            assert healthy["requiresConfirmation"] is False
            # 判断题恢复且说不用问: 读按默认值办; 写目标只是交给 Java 的写确认卡
            assert healthy["timingMs"]["lunaWriteToConfirm" if shape == "write_top_still_asks" else "lunaReadWithDefaults"] == 1

    asyncio.run(run())


def assert_read_fallback(data):
    assert data["bestMatch"]["intentCode"] == "ORDER_STATUS"
    assert data["requiresConfirmation"] is False
    assert [row["intentCode"] for row in data["topCandidates"]] == ["ORDER_STATUS"]
    assert data["timingMs"]["fallbackHop"] == 2
    assert "lunaPredicateUnavailable" not in data["timingMs"]
    assert "lunaAskP" not in data["timingMs"]
    assert "decisionClarify" not in data["timingMs"]


@pytest.mark.usefixtures("local_only")
@pytest.mark.parametrize("policy", ["AGGRESSIVE", "CONSERVATIVE"])
def test_open_circuit_preserves_read_only_fallback(monkeypatch, policy):
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.predicate_probability = 0.95
            clock = SimpleNamespace(monotonic=time.monotonic)
            monkeypatch.setattr(llm_decision_guard, "time", clock)
            baseline = await match_data(client, askPolicy=policy)
            assert baseline["requiresConfirmation"] is True
            assert baseline["timingMs"]["lunaAskP"] == 950

            supplier.mode = dict.fromkeys(supplier.mode, "429")
            await match_data(client, askPolicy=policy)
            assert supplier.calls["choice"] == supplier.calls["predicate"] == 2
            seen = supplier.calls.copy()
            blocked_before = outcome("choice", "cb_open")
            assert_read_fallback(await match_data(client, askPolicy=policy))
            assert outcome("choice", "cb_open") == blocked_before + 1
            assert supplier.calls == seen

            supplier.mode = dict.fromkeys(supplier.mode, "ok")
            after_cooldown = time.monotonic() + llm_decision_guard.DECISIONS_COOLDOWN_SECONDS
            clock.monotonic = lambda: after_cooldown
            predicate_blocked_before = outcome("predicate", "cb_open")
            probe = await match_data(client, askPolicy=policy)
            assert supplier.calls["choice"] == seen["choice"] + 1
            assert supplier.calls["predicate"] == seen["predicate"]
            assert outcome("predicate", "cb_open") == predicate_blocked_before + 1
            assert probe["bestMatch"]["intentCode"] == "ORDER_LIST"
            assert probe["requiresConfirmation"] is False
            assert "lunaPredicateUnavailable" not in probe["timingMs"]
            assert "lunaAskP" not in probe["timingMs"]

            recovered = await match_data(client, askPolicy=policy)
            assert recovered["requiresConfirmation"] is True
            assert recovered["timingMs"]["lunaAskP"] == 950
            supplier.predicate_probability = 0.05
            healthy = await match_data(client, askPolicy=policy)
            assert healthy["requiresConfirmation"] is False
            assert healthy["timingMs"]["lunaReadWithDefaults"] == 1

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_model_refusal_falls_back_without_opening_the_circuit(monkeypatch):
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            refused_before = outcome("choice", "model_refusal")
            blocked_before = outcome("choice", "cb_open"), outcome("predicate", "cb_open")
            for attempt in range(4):
                supplier.mode = {"choice": "refusal", "predicate": "ok"}
                assert_read_fallback(await match_data(client))
                assert supplier.calls["choice"] == attempt * 2 + 1
                # 紧跟着的下一句必须仍然问到决策模型 (不是备用路)
                supplier.mode = {"choice": "ok", "predicate": "ok"}
                assert (await match_data(client))["bestMatch"]["intentCode"] == "ORDER_LIST"
                assert supplier.calls["choice"] == attempt * 2 + 2

            supplier.mode = {"choice": "refusal", "predicate": "ok"}
            for _ in range(3):
                await match_data(client)
            assert supplier.calls["choice"] == 11, "consecutive refusals must still reach the supplier"
            assert outcome("choice", "model_refusal") == refused_before + 7
            assert (outcome("choice", "cb_open"), outcome("predicate", "cb_open")) == blocked_before

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_refusal_does_not_reset_or_close_real_failures(monkeypatch):
    """拒答是中性: 真故障-拒答-真故障仍要开熔断; 名字对不上的「拒答」是坏响应, 照样计故障。"""
    async def run():
        for first, last in (("429", "429"), ("wrong_name", "wrong_name")):
            async with routes(monkeypatch) as (supplier, client):
                modes = (first, "refusal", last)
                for mode in modes:
                    # 判断题一直挂起直到被取消 (中性), 只让 Choice 的结果驱动熔断状态
                    supplier.mode = {"choice": mode, "predicate": "hold"}
                    await match_data(client)
                assert supplier.calls["choice"] == 3
                blocked = outcome("choice", "cb_open")
                assert_read_fallback(await match_data(client))
                assert supplier.calls["choice"] == 3, f"{first}: circuit must be open"
                assert outcome("choice", "cb_open") == blocked + 1

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
@pytest.mark.parametrize("mode, reason", [("drop", "network_error"), ("slow", "timeout")])
def test_provider_failure_preserves_read_only_fallback(monkeypatch, mode, reason):
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.mode = dict.fromkeys(supplier.mode, mode)
            before = outcome("choice", reason)
            assert_read_fallback(await match_data(client))
            assert supplier.calls["choice"] == 1
            assert outcome("choice", reason) == before + 1

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_choice_failure_with_busy_predicate_preserves_read_only_fallback(monkeypatch):
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            # Use one live holder to saturate the Predicate lane without delaying Choice.
            supplier.mode["predicate"] = "hold"
            monkeypatch.setitem(llm_decision_guard.DECISIONS_MAX_INFLIGHT, "decision_predicate", 1)
            holder = asyncio.create_task(match_data(client))
            try:
                await wait_for_calls(supplier, "predicate", 1)
                await wait_for_calls(supplier, "choice", 1)
                supplier.mode["choice"] = "429"
                busy_before = outcome("predicate", "busy")
                failed_before = outcome("choice", "rate_limited")
                assert_read_fallback(await match_data(client))
                assert supplier.calls["predicate"] == 1
                assert outcome("predicate", "busy") == busy_before + 1
                assert outcome("choice", "rate_limited") == failed_before + 1
            finally:
                supplier.release.set()
                await holder

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_predicate_supplier_timeout_keeps_choice_on_v1(monkeypatch):
    async def run():
        async with routes(monkeypatch) as (supplier, client):
            supplier.mode["predicate"] = "slow"
            before = outcome("predicate", "timeout")
            resolved = await match_data(client)
            assert supplier.calls == {"choice": 1, "predicate": 1}
            assert outcome("predicate", "timeout") == before + 1
            assert resolved["bestMatch"]["intentCode"] == "ORDER_LIST"
            assert resolved["requiresConfirmation"] is False
            for key in ("lunaAskP", "lunaPredicateUnavailable", "lunaPolicyV3"):
                assert key not in resolved["timingMs"]

    asyncio.run(run())


@pytest.mark.usefixtures("local_only")
def test_saturated_egress_leaves_room_for_backup_under_worker_cap(monkeypatch):
    async def choose():
        return await llm_router.call_decision_choice(
            [{"role": "user", "content": "查订单列表"}], [("A", "ORDER_LIST")], timeout=5,
        )

    async def predicate():
        return await llm_router.call_decision_predicate("先问", "查订单列表", timeout=5)

    async def run():
        async with routes(monkeypatch) as (primary, _):
            backup = FakeSupplier()
            backup.mode = dict.fromkeys(backup.mode, "hold")
            server = await asyncio.start_server(backup.serve, "127.0.0.1", 0)
            port = server.sockets[0].getsockname()[1]
            monkeypatch.setenv("LLM_EGRESS_PROXY_FALLBACK", f"http://127.0.0.1:{port}")
            primary.mode = dict.fromkeys(primary.mode, "hold")
            tasks = [asyncio.create_task(choose()) for _ in range(16)]
            try:
                await wait_for_calls(primary, "choice", 16)
                tasks.extend(asyncio.create_task(predicate()) for _ in range(2))
                await wait_for_calls(primary, "predicate", 2)
                with pytest.raises(llm_router.LLMChainExhausted, match=": busy"):
                    await choose()
                monkeypatch.setenv("LLM_EGRESS_FORCE", "fallback1")
                # The backup receives both lanes before anything on the primary is released.
                for call, lane in ((choose, "choice"), (predicate, "predicate")):
                    task = asyncio.create_task(call())
                    tasks.append(task)
                    done, _ = await asyncio.wait({task}, timeout=0.10)
                    if done:
                        task.result()
                    await wait_for_calls(backup, lane, 1)
                with pytest.raises(llm_router.LLMChainExhausted, match=": busy"):
                    await choose()
                assert sum(primary.calls.values()) + sum(backup.calls.values()) == 20
                primary.release.set()
                backup.release.set()
                results = await asyncio.gather(*tasks)
                assert results[18:] == [{"A": 0.95}, 0.05]
                assert await choose() == {"A": 0.95}
            finally:
                primary.release.set()
                backup.release.set()
                await asyncio.gather(*tasks, return_exceptions=True)
                server.close()
                await server.wait_closed()
                handlers = tuple(backup.handlers)
                for task in handlers:
                    task.cancel()
                await asyncio.gather(*handlers, return_exceptions=True)

    asyncio.run(run())


def test_decision_counters_keep_the_same_labels_across_workers_and_restarts(tmp_path):
    worker = """
import asyncio
import sys

import httpx
from fastapi import FastAPI
from prometheus_fastapi_instrumentator import Instrumentator
from common.llm_decision_guard import record_decision_outcome

async def run():
    for _ in range(int(sys.argv[1])):
        record_decision_outcome("decision_choice", "success")
    record_decision_outcome("decision_predicate", "busy")
    app = FastAPI()
    Instrumentator().expose(app, endpoint="/metrics")
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://local") as client:
        response = await client.get("/metrics")
        response.raise_for_status()
        print(response.text)

asyncio.run(run())
"""

    def read_worker(successes, multiproc_dir=None):
        env = os.environ.copy()
        for name in ("PROMETHEUS_MULTIPROC_DIR", "prometheus_multiproc_dir"):
            env.pop(name, None)
        if multiproc_dir is not None:
            env["PROMETHEUS_MULTIPROC_DIR"] = str(multiproc_dir)
        text = subprocess.check_output(
            [sys.executable, "-B", "-c", worker, str(successes)],
            cwd=Path(llm_decision_guard.__file__).resolve().parents[1],
            env=env, text=True, timeout=20,
        )
        return {
            tuple(sorted(sample.labels.items())): sample.value
            for family in text_string_to_metric_families(text)
            for sample in family.samples if sample.name == "llm_decision_requests_total"
        }

    choice = (("outcome", "success"), ("slot", "decision_choice"))
    predicate = (("outcome", "busy"), ("slot", "decision_predicate"))
    first, second = read_worker(2), read_worker(3)
    assert first == {choice: 2, predicate: 1}
    assert second == {choice: 3, predicate: 1}
    assert Counter(first) + Counter(second) == {choice: 5, predicate: 2}
    # The same metric can use the instrumentator's standard multiprocess mode when enabled.
    assert read_worker(2, tmp_path) == {choice: 2, predicate: 1}
    assert read_worker(3, tmp_path) == {choice: 5, predicate: 2}
    assert read_worker(1, tmp_path) == {choice: 6, predicate: 3}
