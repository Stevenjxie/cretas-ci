"""chat 槽过 c4 额度闸核实(2026-12-01): 生产上 chat 槽曾在 12-01 06:00 向 A 账号发 qwen4-max(9 次 403)。

入口: POST /api/llm/chat (llm/api/endpoints.py:chat) → call_chain(SLOT.CHAT) → 每一跳先 `_refuse_reason`
(llm_router.py call_chain 内)。AI 等级路由(`configured_chain`)可以把别的链塞给 chat 槽, 所以这里用「等级路由里
带 A 的 qwen4-max」作最坏输入, 走真实 HTTP 入口, 假 HTTP 客户端不联网:
  · A 的 qwen4-max 不在 A 的白名单(A 只有 Choice 专用 GLM) ⇒ not_allowlisted / chat_unverified, 一个请求也不发
  · 同一条链里白名单内的 B kimi 仍然能发(阳性对照, 证明链真的在跑)
流式入口 call_chain_stream 同一个闸, 一并断言。
"""
import asyncio
from unittest import mock

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import llm_router
from common.llm_router import SLOT
from llm.api import endpoints

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", "egress_as_factory_request")

A = "aliyun_a_vl"
A_QWEN4 = (A, "qwen4-max")
B_KIMI = ("aliyun_b_vl", "kimi-k3.1-pro")


class _Resp:
    status_code = 200
    text = "{}"

    def json(self):
        return {"choices": [{"message": {"content": "hello hello hello"}, "finish_reason": "stop"}]}


@pytest.fixture
def wire(monkeypatch):
    state = {"sent": [], "gate": []}

    async def fake_post(url, headers=None, json=None, timeout=None):
        state["sent"].append((url.split("//", 1)[1].split("/", 1)[0], json["model"]))
        return _Resp()

    client = mock.Mock()
    client.post = fake_post
    real_gate = llm_router._refuse_reason

    def spy_gate(account, model, *a, **k):
        reason = real_gate(account, model, *a, **k)
        state["gate"].append(((account, model), reason))
        return reason

    monkeypatch.setattr(llm_router, "_client_for", lambda account: client)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: (f"http://{account}", "k"))
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *a, **k: None)
    monkeypatch.setattr(llm_router, "_refuse_reason", spy_gate)
    monkeypatch.setattr(llm_router, "_today", lambda: llm_router._REGISTRY_AUDIT_DATE)
    for table in (llm_router._CB_FAILURES, llm_router._CB_LAST_FAIL, llm_router._QUOTA_EXHAUSTED_UNTIL):
        table.clear()
    return state


def _http():
    app = FastAPI()
    app.include_router(endpoints.router, prefix="/api/llm")
    return TestClient(app, raise_server_exceptions=False)


def test_default_chat_chain_has_no_a_qwen4_max():
    assert A_QWEN4 not in llm_router.SLOT_MODELS[SLOT.CHAT]


def test_real_chat_endpoint_never_sends_a_qwen4_max_even_if_the_level_route_supplies_it(wire, monkeypatch):
    import common.ai_level_context as levels
    monkeypatch.setattr(levels, "configured_chain", lambda slot: (A_QWEN4, B_KIMI))
    resp = _http().post("/api/llm/chat", json={"slot": "chat", "messages": [{"role": "user", "content": "hi"}]})
    assert resp.status_code == 200, resp.text
    assert A_QWEN4 not in [pair for pair in wire["sent"]], wire["sent"]
    assert wire["sent"] == [B_KIMI], f"阳性对照: 白名单内的 B kimi 应该发出: {wire['sent']}"


def test_streaming_entry_uses_the_same_gate(wire, monkeypatch):
    import common.ai_level_context as levels
    monkeypatch.setattr(levels, "configured_chain", lambda slot: (A_QWEN4,))

    async def drain():
        async for _ in llm_router.call_chain_stream(SLOT.CHAT, {"messages": [{"role": "user", "content": "hi"}]}):
            pass

    with pytest.raises(RuntimeError, match="chat_unverified"):
        asyncio.run(drain())
    assert wire["sent"] == []


def test_both_layers_refuse_a_qwen4_max_for_chat():
    """拦截有两层, 各自独立成立: 等级路由层 chat_unverified(不在 chat 池) ∧ 计费闸 not_allowlisted(不在 A 白名单)。"""
    assert llm_router._configured_candidate_refusal(SLOT.CHAT, *A_QWEN4) == "chat_unverified"
    assert llm_router._refuse_reason(*A_QWEN4) == "not_allowlisted"
    assert llm_router._refuse_reason(*B_KIMI) is None
