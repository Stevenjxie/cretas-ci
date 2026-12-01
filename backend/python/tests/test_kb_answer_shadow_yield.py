"""B1: 影子任务必须给真实请求让路。锁 (f006_mini_provider._inflight) 和租约 (f006_mini_lease) 用真代码,
只把最后那一下网络请求换成桩 (慢/快)。"""
import asyncio
import json
import tempfile
import time

import httpx
import pytest

from llm import f006_mini_provider as mini
from llm.f006_mini_lease import MiniBusy, acquire_host_lease
from llm.kb_answer import service, shadow_gate

REPLY = service.LlmReply("答[1]", "mac-mini", "qwen3.8:27b", 1, 1)


@pytest.fixture(autouse=True)
def private_lease_dir(tmp_path, monkeypatch):
    monkeypatch.setattr(tempfile, "gettempdir", lambda: str(tmp_path))
    monkeypatch.setattr(mini, "_inflight", asyncio.Lock())  # 每个测试一把新锁 (真实 asyncio.Lock)


@pytest.fixture
def post_stub(monkeypatch):
    """user == 'slow' 的请求挂着不返回 (模拟 27B 在生成); 其它立刻返回。"""
    state = {"started": None}

    async def post(system, user):
        if user == "slow":
            state["started"].set()
            await asyncio.sleep(30)
        return REPLY
    monkeypatch.setattr(service, "_post_to_27b", post)
    return state


def test_real_request_preempts_a_running_shadow_and_succeeds(post_stub):
    async def scenario():
        post_stub["started"] = asyncio.Event()
        shadow = asyncio.create_task(service.local_27b_chat("s", "slow", shadow=True))
        await asyncio.wait_for(post_stub["started"].wait(), 2)
        assert mini._inflight.locked() and shadow_gate.shadow_active()  # 前提: 影子真的占着锁
        t0 = time.monotonic()
        real = await service.local_27b_chat("s", "real")                  # 真实请求 (on 模式主路径)
        waited = time.monotonic() - t0
        with pytest.raises(shadow_gate.ShadowPreempted):
            await asyncio.wait_for(shadow, 2)
        return real, waited
    real, waited = asyncio.run(scenario())
    assert real.text == "答[1]"
    assert waited < 2, "真实请求只多等一个很短的取消时间"
    assert not mini._inflight.locked() and not shadow_gate.shadow_active()


def _mock_ollama(monkeypatch):
    # The owner-question path looks up the food KB before calling the model (integ 1130-2300);
    # these tests are about shadow give-way, so the KB lookup returns nothing here.
    async def _no_knowledge(question):
        return []
    monkeypatch.setattr(mini, "_knowledge_for_question", _no_knowledge)
    frame = {"model": mini.MODEL, "message": {"content": "好"}, "done": True, "done_reason": "stop",
             "prompt_eval_count": 3, "eval_count": 2}
    handler = lambda request: httpx.Response(200, content=(json.dumps(frame) + "\n").encode())
    real_client = httpx.AsyncClient
    monkeypatch.setattr(mini.httpx, "AsyncClient",
                        lambda **kw: real_client(transport=httpx.MockTransport(handler), **kw))


def test_f006_boss_question_is_not_busy_while_a_shadow_holds_the_lock(post_stub, monkeypatch):
    _mock_ollama(monkeypatch)

    async def scenario():
        post_stub["started"] = asyncio.Event()
        shadow = asyncio.create_task(service.local_27b_chat("s", "slow", shadow=True))
        await asyncio.wait_for(post_stub["started"].wait(), 2)
        events = [e async for e in mini.stream_question("老板问题", False, factory_id="F006")]
        with pytest.raises(shadow_gate.ShadowPreempted):
            await asyncio.wait_for(shadow, 2)
        return events
    events = asyncio.run(scenario())
    assert [e["type"] for e in events][-1] == "done", events
    assert all(e.get("code") != "MINI_BUSY" for e in events)


def test_shadow_skips_when_a_real_request_holds_the_lock_and_does_not_queue(post_stub):
    async def scenario():
        post_stub["started"] = asyncio.Event()
        real = asyncio.create_task(service.local_27b_chat("s", "slow"))  # 真实请求占着
        await asyncio.wait_for(post_stub["started"].wait(), 2)
        t0 = time.monotonic()
        with pytest.raises(shadow_gate.ShadowSkipped):
            await service.local_27b_chat("s", "x", shadow=True)
        elapsed = time.monotonic() - t0
        assert not real.done(), "真实请求没被影响"
        real.cancel()
        await asyncio.gather(real, return_exceptions=True)
        return elapsed
    assert asyncio.run(scenario()) < 0.5


def test_shadow_skips_when_the_host_lease_is_held_elsewhere(post_stub):
    lease = acquire_host_lease()  # 别的 worker 进程里的真实请求持有租约
    try:
        with pytest.raises(MiniBusy):
            acquire_host_lease()  # 前提: 租约确实互斥
        with pytest.raises(shadow_gate.ShadowSkipped):
            asyncio.run(service.local_27b_chat("s", "x", shadow=True))
        assert not shadow_gate.shadow_active() and not mini._inflight.locked()
    finally:
        lease.close()


def test_endpoint_reports_skipped_busy_and_preempted_outcomes(monkeypatch):
    from fastapi import FastAPI
    from fastapi.testclient import TestClient
    from llm.api.kb_answer import router

    class Auth:
        pass
    app = FastAPI()

    @app.middleware("http")
    async def internal(request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)
    app.include_router(router, prefix="/api/llm")
    for exc, outcome in ((shadow_gate.ShadowSkipped(), "skipped_busy"), (shadow_gate.ShadowPreempted(), "preempted")):
        async def boom(question, retrieve, chat, _e=exc):
            raise _e
        monkeypatch.setattr(service, "answer_question", boom)
        response = TestClient(app).post("/api/llm/kb-answer", json={"question": "x", "shadow": True})
        assert response.status_code == 409 and response.headers["X-Kb-Outcome"] == outcome
