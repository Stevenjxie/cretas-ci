"""Decision contracts frozen against bfb777588c. No real HTTP or credentials."""
import importlib.util
import json
from pathlib import Path

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import llm_router as r
from common.llm_client import _RedactingLLMClient
from common.llm_router import SLOT


@pytest.fixture(autouse=True)
def defaults(monkeypatch):
    for key in ("LLM_ALIYUN_ENABLED", "LLM_ALIYUN_DECISION_ENABLED", "LLM_PAID_GENERATIVE",
                "LLM_ACTION_POOL_B_QWEN4", "LLM_EGRESS_PROXY", "LLM_OPENAI_API_KEY"):
        monkeypatch.delenv(key, raising=False)


def test_decision_main_golden(monkeypatch):
    from ai.matcher.fallback_combo import FallbackThresholds

    snapshot = (Path(__file__).parent / "golden/llm_router_chains.txt").read_text(encoding="utf8")
    expected = [tuple(line.split()[-1].split("/")) for line in
                snapshot.split("== decision (len=8)\n")[1].splitlines()]
    assert r.ALIYUN_DECISION_PAIRS == (("aliyun_b_vl", "decision-model-preview"),
                                      ("aliyun_c_vl", "decision-model-preview"))
    assert r._build_chain(SLOT.DECISION) == expected
    assert r._action_logprob_chain() == [(a, "qwen4-35b-a3b") for a in ("aliyun_a_vl", "aliyun_c_vl")]
    monkeypatch.setenv("LLM_ACTION_POOL_B_QWEN4", "1")
    assert r._action_logprob_chain() == [(a, "qwen4-35b-a3b") for a in
                                         ("aliyun_a_vl", "aliyun_c_vl", "aliyun_b_vl")]
    t = FallbackThresholds()
    assert (t.clarify, t.read, t.margin, t.f2p_min_lead, t.write, t.decisive_write,
            t.decisive_write_margin, t.unavailable_action_read) == (.2, .05, .3, .25, .4, .9, .3, .5)
    for value in ("false", " 0", "1", ""):
        monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", value)
        assert r.SLOT_MODELS[SLOT.DECISION] == expected
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    assert r.SLOT_MODELS[SLOT.DECISION] == [r._LOCAL_PAIR]
    assert not r._action_logprob_chain()
    assert r._refuse_reason(*r.ALIYUN_B_DECISION_PAIR, workspace=True) == "provider_disabled"
    assert r.SLOT_MODELS[SLOT.CHAT][0][0].startswith("aliyun")


@pytest.mark.parametrize("model", ["", "configured-27b"])
def test_base_slots(model, monkeypatch):
    monkeypatch.setenv("LLM_LOCAL_27B_MODEL", model)
    spec = importlib.util.spec_from_file_location("switch_test_router", r.__file__)
    router = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(router)
    for slot in router.SLOT:
        if slot.value == "decision":
            assert all(a.startswith("aliyun") for a, _ in router._build_chain(slot))
            continue
        expected = [] if slot.value in ("vl", "warehouse_vl") else [("local_canada", "qwen3:8b")]
        if model and slot.value in ("chat", "extraction", "insights", "review"):
            expected.insert(0, ("local_canada", model))
        assert router._build_chain(slot) == expected, slot


@pytest.mark.asyncio
async def test_no_generation_exemption(monkeypatch, egress_as_factory_request):
    from common import llm_egress_audit, llm_metrics

    hits = []
    audit = []
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_enqueue", lambda _: None)
    monkeypatch.setattr(llm_egress_audit, "record_egress", audit.append)

    def respond(req):
        body = json.loads(req.content)
        hits.append((req.url.host, body["model"]))
        if "questions" in body:
            return httpx.Response(200, json={"answers": {"intent": {"probabilities": {"A": 1, "B": 0}}}})
        return httpx.Response(200, json={"choices": [{"message": {"content": "ok"}}]})

    monkeypatch.setenv("LLM_ALIYUN_DECISION_URL", "https://ws-b.maas.aliyuncs.com/v1/systemone")
    monkeypatch.setattr(r, "_provider_config", lambda a: ("https://dashscope.aliyuncs.com/v1", "offline"))
    monkeypatch.setattr(r, "_quota_should_skip", lambda _: False)
    payload = {"messages": [{"role": "user", "content": "test"}]}
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 event_hooks={"response": [llm_metrics.metrics_response_hook]}) as raw:
        client = _RedactingLLMClient(raw)
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        for pair in (*r.ALIYUN_DECISION_PAIRS, *r._build_chain(SLOT.DECISION)):
            assert r._slot_refuse_reason(SLOT.CHAT, *pair) == "provider_disabled"
            with pytest.raises(r.LLMChainExhausted, match="provider_disabled"):
                await r.call_chain(SLOT.CHAT, payload, chain=[pair[0]])
        assert hits == []
        await r.call_chain(SLOT.DECISION, payload)
        await r.call_aliyun_decision_choice("test", [("A", "A"), ("B", "B")], name="intent", timeout=2)
        with pytest.raises(r.AliyunDisabledError):
            await client.post("https://ws-b.maas.aliyuncs.com/v1/systemone", json={})
        assert hits == [("dashscope.aliyuncs.com", "qwen4-max"),
                        ("ws-b.maas.aliyuncs.com", "decision-model-preview")]
        monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
        await client.post("https://dashscope.aliyuncs.com/v1/chat/completions",
                          json={**payload, "model": "qwen4-max"})
        assert [(record.model, record.slot) for record in audit] == [
            ("qwen4-max", "decision"), ("decision-model-preview", "decision"), ("qwen4-max", None)]


def test_generic_clients_cannot_claim_decision():
    from llm.api.endpoints import router

    app = FastAPI()
    app.include_router(router, prefix="/api/llm")
    with TestClient(app) as client:
        for path in ("chat", "chat-stream", "tool-call"):
            response = client.post("/api/llm/" + path, json={
                "slot": "decision", "messages": [{"role": "user", "content": "test"}]})
            assert response.status_code == 400, response.text
