import asyncio
import logging
import time
from contextlib import contextmanager

import pytest

from common import llm_metrics, llm_redactor, llm_router
from llm.kb_answer import service


QUOTA = ["a: quota_skip", "b: quota 403", "c: quota_error_body"]
BODY = {"choices": [{"message": {"content": "answer"}, "finish_reason": "stop"}],
        "usage": {"prompt_tokens": 3, "completion_tokens": 4}}


@pytest.fixture
def harness(monkeypatch):
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    monkeypatch.delenv("KB_ANSWER_QUOTA_LOCAL_FALLBACK", raising=False)
    state = {"calls": [], "capture": None, "cloud_error": None, "local_error": None,
             "caller": False, "egress": False}

    def capture():
        state["capture"] = {}
        return state["capture"]

    @contextmanager
    def caller(name):
        assert name == "kb_answer"
        state["caller"] = True
        try:
            yield
        finally:
            state["caller"] = False

    @contextmanager
    def egress():
        state["egress"] = True
        try:
            yield
        finally:
            state["egress"] = False

    async def call(slot, payload, **kwargs):
        state["calls"].append((slot, payload, kwargs, state["caller"], state["egress"]))
        local = len(state["calls"]) == 2
        error = state["local_error"] if local else state["cloud_error"]
        if error:
            raise error
        state["capture"]["served_by"] = ("local_canada/qwen3:8b" if local
                                          else "aliyun_c_vl/kimi-k3.1-pro")
        return BODY

    monkeypatch.setattr(llm_router, "begin_served_capture", capture)
    monkeypatch.setattr(llm_router, "call_chain", call)
    monkeypatch.setattr(llm_metrics, "llm_caller_context", caller)
    monkeypatch.setattr(llm_redactor, "utterance_egress", egress)
    return state


def exhausted(errors):
    return llm_router.LLMChainExhausted("CHAT", errors)


def test_quota_fallback(harness, caplog):
    harness["cloud_error"] = exhausted(QUOTA)
    route = {}
    token = service.request_route.set(route)
    try:
        with caplog.at_level(logging.WARNING):
            reply = asyncio.run(service.cloud_chat("system", "private question"))
    finally:
        service.request_route.reset(token)
    assert len(harness["calls"]) == 2
    first, second = harness["calls"]
    assert first[2]["chain"] == ["aliyun_a_vl", "aliyun_c_vl", "aliyun_b_vl"]
    assert second[2]["chain"] == ["local_canada"]
    assert first[0:2] == second[0:2]
    assert {k: v for k, v in first[2].items() if k != "chain"} == {k: v for k, v in second[2].items() if k != "chain"}
    assert second[3:] == (True, True)
    assert (reply.provider, reply.model, reply.input_tokens, reply.output_tokens) == ("mac-mini", "qwen3:8b", 3, 4)
    assert route == {"slot": "CHAT", "provider": "mac-mini", "model": "qwen3:8b", "fallback_reason": "quota_exhausted"}
    assert "kb_answer chat fallback provider=mac-mini model=qwen3:8b fallback_reason=quota_exhausted" in caplog.text
    assert "private question" not in caplog.text


@pytest.mark.parametrize("errors", [QUOTA + ["d: timeout"], ["a: cb_open"], ["a: http 500"], [], ["chain: total_timeout"], ["a: empty_api_key"]])
def test_non_quota_raises(harness, errors):
    error = exhausted(errors)
    harness["cloud_error"] = error
    with pytest.raises(llm_router.LLMChainExhausted) as caught:
        asyncio.run(service.cloud_chat("s", "u"))
    assert caught.value is error
    assert len(harness["calls"]) == 1


@pytest.mark.parametrize("value", ["0", "false", "off"])
def test_flag_off(harness, monkeypatch, value):
    monkeypatch.setenv("KB_ANSWER_QUOTA_LOCAL_FALLBACK", value)
    error = exhausted(QUOTA)
    harness["cloud_error"] = error
    with pytest.raises(llm_router.LLMChainExhausted) as caught:
        asyncio.run(service.cloud_chat("s", "u"))
    assert caught.value is error
    assert len(harness["calls"]) == 1


def test_local_failure_is_chained(harness):
    harness["cloud_error"] = exhausted(QUOTA)
    local_error = ValueError("local failed")
    harness["local_error"] = local_error
    route = {}
    token = service.request_route.set(route)
    try:
        with pytest.raises(RuntimeError, match="知识库问答暂不可用：云端聊天模型额度已用完，本地模型也未能回答，请稍后再试。") as caught:
            asyncio.run(service.cloud_chat("s", "u"))
    finally:
        service.request_route.reset(token)
    assert caught.value.__cause__ is local_error
    assert route == {"slot": "CHAT", "fallback_reason": "quota_exhausted", "local_fallback": "failed"}


def test_cloud_success(harness):
    reply = asyncio.run(service.cloud_chat("s", "u"))
    assert len(harness["calls"]) == 1
    assert (reply.provider, reply.model) == ("aliyun_c_vl", "kimi-k3.1-pro")


def test_cb_open_with_quota_marks_falls_back(harness, monkeypatch, tmp_path):
    monkeypatch.setattr(llm_router, "_QUOTA_EXHAUSTED_UNTIL", {})
    monkeypatch.setattr(llm_router, "_QUOTA_STRIKES", {})
    monkeypatch.setattr(llm_router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    for account in ("fake_a", "fake_b"):
        llm_router._quota_record_exhausted(f"{account}/fake_model")
    harness["cloud_error"] = exhausted(["fake_a/fake_model: cb_open", "fake_b/fake_model: cb_open"])
    reply = asyncio.run(service.cloud_chat("s", "u"))
    assert len(harness["calls"]) == 2
    assert harness["calls"][1][2]["chain"] == ["local_canada"]
    assert reply.provider == "mac-mini"


def test_cb_open_without_quota_mark_reraises(harness, monkeypatch):
    monkeypatch.setattr(llm_router, "_QUOTA_EXHAUSTED_UNTIL", {})
    error = exhausted(["fake_a: cb_open"])
    harness["cloud_error"] = error
    with pytest.raises(llm_router.LLMChainExhausted) as caught:
        asyncio.run(service.cloud_chat("s", "u"))
    assert caught.value is error
    assert len(harness["calls"]) == 1


def test_quota_mark_helper_read_only_and_expiry(monkeypatch):
    now = time.time()
    marks = {"fake_a/expired": now - 10, "fake_ab/live": now + 100,
             "fake_b/live": now + 100}
    monkeypatch.setattr(llm_router, "_QUOTA_EXHAUSTED_UNTIL", marks)
    before = marks.copy()
    assert not llm_router.quota_marked_for_account("fake_a")
    assert llm_router.quota_marked_for_account("fake_b")
    assert marks == before
