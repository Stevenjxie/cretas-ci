"""Offline switch contract. No provider credentials or outbound sockets required."""
import json
from pathlib import Path

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import llm_router as router
from common.llm_router import SLOT


@pytest.fixture(autouse=True)
def off(monkeypatch):
    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")


@pytest.mark.parametrize("slot", list(SLOT))
def test_disabled_chain(slot, monkeypatch):
    for value in (None, "0", "true", " 1"):
        if value is not None:
            monkeypatch.setenv("LLM_ALIYUN_ENABLED", value)
        expected = [] if slot in (SLOT.VL, SLOT.WAREHOUSE_VL) else [router._LOCAL_PAIR]
        if slot in (SLOT.CHAT, SLOT.INSIGHTS):
            expected = router._Q1_LOCAL_27B
        elif slot is SLOT.REVIEW:  # EXTRACTION is 8B only since B803
            expected = router._Q1_LOCAL_27B + expected
        assert router._build_chain(slot) == expected
        assert router.SLOT_MODELS[slot] == expected
    assert not router.aliyun_decision_enabled()
    assert all(not a.startswith("aliyun") for a, _ in router.stage_allowed_pairs())


def test_reenable_matches_main(monkeypatch):
    monkeypatch.delenv("LLM_ALIYUN_DECISION_ENABLED")
    golden = Path(__file__).parent / "golden/llm_router_chains.txt"
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    lines = []
    for slot in SLOT:
        pairs = router.SLOT_MODELS[slot]
        lines.append(f"== {slot.value} (len={len(pairs)})")
        lines.extend(f"   {router._expiry_of(a, m)}  {a}/{m}" for a, m in pairs)
    assert "\n".join(lines) + "\n" == golden.read_text(encoding="utf-8")
    monkeypatch.delenv("LLM_ALIYUN_ENABLED")
    assert router.SLOT_MODELS[SLOT.VL] == []


@pytest.fixture
def transport(monkeypatch, egress_as_factory_request):
    hits = []
    monkeypatch.setenv("LLM_LOCAL_CANADA_BASE_URL", "http://local.invalid/v1")
    monkeypatch.setattr(router, "_provider_config", lambda a: (
        "http://local.invalid/v1" if a == "local_canada" else "https://dashscope.aliyuncs.com", "offline"))
    def send(req):
        payload = json.loads(req.content)
        hits.append((req.url.host, payload))
        fmt = payload.get("response_format", {})
        content = "local answer"
        if "json_schema" in fmt:
            keys = fmt["json_schema"]["schema"]["properties"]["probabilities"]["properties"]
            content = json.dumps({"probabilities": {key: int(i == 0) for i, key in enumerate(keys)}})
        elif payload.get("max_tokens") == 32:
            content = '{"purpose":"CURRENT"}'
        elif payload.get("max_tokens") in (160, 600):
            content = json.dumps(dict(purpose="CURRENT", dialogue_act="NEW_TASK", candidates=["A"],
                                      confidence=0.8, clarify_probability=0.2))
        return httpx.Response(200, json={"choices": [{"message": {"content": content}, "finish_reason": "stop"}]})
    client = httpx.AsyncClient(transport=httpx.MockTransport(send))
    monkeypatch.setattr(router, "get_llm_http_client", lambda: client)
    return hits


@pytest.mark.asyncio
async def test_explicit_refused(transport):
    for account in ("aliyun_a_vl", "aliyun_b_vl", "aliyun_c_vl", "aliyun_future"):
        assert router._refuse_reason(account, "unlisted") == "provider_disabled"
        with pytest.raises(router.LLMChainExhausted, match="provider_disabled"):
            await router.call_chain(SLOT.CHAT, {"messages": []}, chain=[account])
        with pytest.raises(RuntimeError, match="provider_disabled"):
            async for _ in router.call_chain_stream(SLOT.CHAT, {"messages": []}, chain=[account]):
                pytest.fail("unexpected event")
    with pytest.raises(router.LLMChainExhausted, match="provider_disabled"):
        await router._call_aliyun_decision_pair(router.ALIYUN_B_DECISION_PAIR, "", [], name="intent")
    for slot in (SLOT.VL, SLOT.WAREHOUSE_VL):
        with pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
            await router.call_chain(slot, {"messages": []})
    assert transport == []


def test_product_chat(transport, canada_27b):
    from llm.api.endpoints import router as api
    app = FastAPI()
    app.include_router(api, prefix="/api/llm")
    with TestClient(app) as client:
        for slot in ("chat", "decision"):
            response = client.post("/api/llm/chat", json={
                "slot": slot, "messages": [{"role": "user", "content": "hello"}]})
            assert response.status_code == 200
            assert response.json()["choices"][0]["message"]["content"] == "local answer"
    assert [host for host, _ in transport] == ["local.invalid", "local.invalid"]


@pytest.mark.asyncio
async def test_local_decisions(transport):
    from ai.matcher.decision import DecisionMatcher, RequestPurpose
    from ai.matcher.fallback_combo import ACTS, aliyun_intent, qwen_act
    matcher = DecisionMatcher()
    rows = [{"intent_code": code, "intent_name": code, "description": code} for code in ("A", "B")]
    assert set(await qwen_act(matcher, "test", None, [])) == set(ACTS)
    assert (await aliyun_intent(matcher, "test", None, rows, [])).account == "local"
    assert await matcher.read_set("test", None, rows)
    assert await matcher.choose_qwen("test", None, rows)
    assert len(transport) == 4
    for host, payload in transport:
        assert host == "local.invalid"
        assert "logprobs" not in payload
        assert payload["response_format"]["type"] == "json_schema"
    assert await matcher.request_purpose("test", None) == RequestPurpose.CURRENT
    assert await matcher.shortlist("test", None, rows) == ["A"]
    assert (await matcher.understand("test", None, rows)).candidates == ["A"]
    assert [host for host, _ in transport] == ["local.invalid"] * 7


@pytest.mark.asyncio
@pytest.mark.parametrize("name", ["intent", "act"])
async def test_invalid_distribution_never_becomes_a_decision(monkeypatch, name):
    async def invalid(slot, payload, **kwargs):
        for content in ('{}', '{"probabilities":{"A":1,"B":1}}', '{"probabilities":{"A":true,"B":0}}',
                        '{"probabilities":{"1":true}}', '{"probabilities":{"1":1,"2":1}}',
                        '{"probabilities":{"1":0.8}}', '{"probabilities":{"1":1,"3":0}}'):
            assert kwargs["content_validator"](content) == "bad_distribution"
        return {"choices": [{"message": {"content": content}}]}

    monkeypatch.setattr(router, "call_chain", invalid)
    with pytest.raises(router.LLMChainExhausted, match="bad_distribution"):
        await router.local_choice("test", [("A", "A"), ("B", "B")], name=name, timeout=1)
