"""L4 re-review (独立审查补测): 影子让路的跨进程路径与竞态。

A. 影子在「别的 worker 进程」持有主机租约 (本进程锁空闲): F006 老板问答走租约分支, 必须请影子让路后成功。
B/C 是审查发现的竞态 (N-a/N-b), 已修, 现为普通用例。
D. 孤儿 active 标记 (影子进程崩溃) + 租约被真实请求占: 真实请求最多多等 preempt_shadow 的 wait_s (3s) 再报忙。
"""
import asyncio
import json
import tempfile
import threading
import time

import httpx
import pytest

from llm import f006_mini_provider as mini
from llm.f006_mini_lease import acquire_host_lease
from llm.kb_answer import service, shadow_gate

REPLY = service.LlmReply("答[1]", "mac-mini", "qwen3.8:27b", 1, 1)


@pytest.fixture(autouse=True)
def private_lease_dir(tmp_path, monkeypatch):
    monkeypatch.setattr(tempfile, "gettempdir", lambda: str(tmp_path))
    monkeypatch.setattr(mini, "_inflight", asyncio.Lock())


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


def _foreign_shadow(ready: threading.Event, stats: dict):
    """模拟另一个 worker 进程里的影子: 持租约 + active 标记, 每 0.1s 看 preempt, 看到就先放租约再清标记 (同生产顺序)。"""
    lease = acquire_host_lease()
    since = shadow_gate.mark_active()
    ready.set()
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        if shadow_gate.preempt_requested(since):
            stats["preempted"] = True
            break
        time.sleep(0.1)
    lease.close()
    shadow_gate.clear_active()


def test_A_boss_question_preempts_a_shadow_holding_the_lease_in_another_worker(monkeypatch):
    _mock_ollama(monkeypatch)
    ready, stats = threading.Event(), {}
    t = threading.Thread(target=_foreign_shadow, args=(ready, stats), daemon=True)
    t.start()
    assert ready.wait(2)
    assert not mini._inflight.locked() and shadow_gate.shadow_active()  # 前提: 只有租约被占, 本进程锁空闲

    async def run():
        t0 = time.monotonic()
        events = [e async for e in mini.stream_question("老板问题", False, factory_id="F006")]
        return events, time.monotonic() - t0
    events, waited = asyncio.run(run())
    t.join(3)
    assert stats.get("preempted") is True
    assert [e["type"] for e in events][-1] == "done", events
    assert all(e.get("code") != "MINI_BUSY" for e in events)
    assert waited < 1.0, waited


def test_B_new_shadow_slipping_into_the_gap_must_not_make_the_real_request_busy(monkeypatch):
    _mock_ollama(monkeypatch)
    slow = {"started": None}

    async def post(system, user):
        slow["started"].set()
        await asyncio.sleep(30)
        return REPLY
    monkeypatch.setattr(service, "_post_to_27b", post)
    spawned = []
    original_clear = shadow_gate.clear_active

    def clear_then_new_shadow_arrives(*args):
        original_clear(*args)
        if not spawned:  # 影子1 放锁的同一时刻, 下一条通用问答的影子请求到达
            spawned.append(asyncio.get_running_loop().create_task(
                service.local_27b_chat("s", "slow2", shadow=True)))
    monkeypatch.setattr(shadow_gate, "clear_active", clear_then_new_shadow_arrives)

    async def scenario():
        slow["started"] = asyncio.Event()
        shadow1 = asyncio.create_task(service.local_27b_chat("s", "slow1", shadow=True))
        await asyncio.wait_for(slow["started"].wait(), 2)
        events = [e async for e in mini.stream_question("老板问题", False, factory_id="F006")]
        for task in [shadow1, *spawned]:
            task.cancel()
        await asyncio.gather(shadow1, *spawned, return_exceptions=True)
        return events
    events = asyncio.run(scenario())
    assert spawned, "前提: 新影子确实在缝里到达"
    assert all(e.get("code") != "MINI_BUSY" for e in events), events


def test_C_previous_shadow_must_not_erase_the_marker_of_the_shadow_that_now_holds_the_lease():
    stamp_a = shadow_gate.mark_active()       # 影子 A 在跑
    lease_b = None
    try:
        # A 的 finally: lease.close() 已执行 (此处省略), 进程 B 的影子拿到租约并标记
        lease_b = acquire_host_lease()
        shadow_gate.mark_active()             # 影子 B 标记
        shadow_gate.clear_active(stamp_a)     # A 的 finally 第二步: 只清自己的标记
        assert shadow_gate.shadow_active(), "B 仍持有租约, 标记却被 A 删了"
    finally:
        if lease_b is not None:
            lease_b.close()


def test_D_orphan_marker_from_crashed_shadow_costs_the_real_request_at_most_wait_s(monkeypatch):
    _mock_ollama(monkeypatch)
    shadow_gate.mark_active()                 # 崩溃的影子进程留下的标记 (70s 内有效)
    holder = acquire_host_lease()             # 别的 worker 里一个真实请求占着租约 (真忙)
    try:
        async def run():
            t0 = time.monotonic()
            events = [e async for e in mini.stream_question("老板问题", False, factory_id="F006")]
            return events, time.monotonic() - t0
        events, waited = asyncio.run(run())
    finally:
        holder.close()
        shadow_gate.clear_active()
    assert events[-1].get("code") == "MINI_BUSY"
    assert 2.5 < waited < 4.0, waited          # 真忙时被孤儿标记多拖约 3s


def test_E_local_27b_chat_does_not_erase_a_marker_written_by_another_shadow_in_its_finally_gap(monkeypatch):
    """N-b 接线: 走真实 local_27b_chat; 在 lease.close() 之后、clear_active 之前, 另一个 worker 的影子写下自己的标记。"""
    import llm.f006_mini_lease as lease_module
    real_acquire = lease_module.acquire_host_lease

    class Wrapped:
        def __init__(self, inner):
            self.inner = inner

        def close(self):
            self.inner.close()
            shadow_gate.mark_active()  # 别的进程的影子此刻拿到租约并标记

    monkeypatch.setattr(lease_module, "acquire_host_lease", lambda: Wrapped(real_acquire()))

    async def post(system, user):
        return REPLY
    monkeypatch.setattr(service, "_post_to_27b", post)
    asyncio.run(service.local_27b_chat("s", "x", shadow=True))
    assert shadow_gate.shadow_active(), "前一个影子的 finally 把别人刚写的标记删了"
