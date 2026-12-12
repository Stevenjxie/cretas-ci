"""AI-LLM-TOOLS-P01-1130 L2 (4): /general-analysis hands provider/model/usage back to Java.

Runs the real endpoint wrapper and the real httpx metrics hook (the one every shared LLM client
installs); only the analysis body is replaced by a stub that makes "model calls".
"""
import asyncio

import httpx

from common import llm_metrics, llm_turn_usage
from smartbi.api import chat

URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"


def _model_response(model, usage):
    request = httpx.Request("POST", URL, json={"model": model, "messages": []})
    body = {"choices": [{"message": {"content": "ok"}}]}
    if usage is not None:
        body["usage"] = usage
    return httpx.Response(200, json=body, request=request)


def _run(monkeypatch, responses):
    async def fake_impl(request, http_request):
        for r in responses:
            await llm_metrics.metrics_response_hook(r)
        return chat.GeneralAnalysisResponse(success=True, answer="a")

    monkeypatch.setattr(chat, "_general_analysis_impl", fake_impl)
    return asyncio.run(chat.general_analysis(None, None))


def test_usage_of_every_model_call_is_returned(monkeypatch):
    resp = _run(monkeypatch, [
        _model_response("qwen-plus", {"prompt_tokens": 120, "completion_tokens": 30, "total_tokens": 150}),
        _model_response("qwen-plus", {"prompt_tokens": 80, "completion_tokens": 20, "total_tokens": 100}),
    ])
    assert resp.llmMeta["model"] == "qwen-plus"
    assert resp.llmMeta["inputTokens"] == 200
    assert resp.llmMeta["outputTokens"] == 50
    assert resp.llmMeta["calls"] == 2
    assert resp.llmMeta["provider"]


def test_missing_usage_stays_none_not_zero(monkeypatch):
    resp = _run(monkeypatch, [
        _model_response("qwen-plus", {"prompt_tokens": 120, "completion_tokens": 30, "total_tokens": 150}),
        _model_response("qwen-plus", None),
    ])
    assert resp.llmMeta["calls"] == 2
    assert resp.llmMeta["inputTokens"] is None
    assert resp.llmMeta["outputTokens"] is None


def test_no_model_call_means_no_meta(monkeypatch):
    resp = _run(monkeypatch, [])
    assert resp.llmMeta is None


def test_collector_closed_after_request(monkeypatch):
    _run(monkeypatch, [_model_response("qwen-plus", {"prompt_tokens": 1, "completion_tokens": 1})])
    assert not llm_turn_usage.active()


def test_stream_usage_is_collected_inside_a_turn():
    token = llm_turn_usage.begin_turn()
    try:
        llm_metrics.record_stream_usage("dashscope", "qwen-max", 10, 5, 15)
        meta = llm_turn_usage.summary()
    finally:
        llm_turn_usage.end_turn(token)
    assert meta["model"] == "qwen-max" and meta["inputTokens"] == 10 and meta["outputTokens"] == 5


# ---- review-fix: a usage object that lacks the token field is "unknown", not 0 ----

def test_hook_usage_without_prompt_field_is_none_not_zero(monkeypatch):
    resp = _run(monkeypatch, [
        _model_response("qwen-plus", {"completion_tokens": 30, "total_tokens": 30}),
    ])
    assert resp.llmMeta["calls"] == 1
    assert resp.llmMeta["inputTokens"] is None
    assert resp.llmMeta["outputTokens"] == 30


def test_router_stream_usage_without_prompt_field_is_none_not_zero(monkeypatch, aliyun_enabled_offline):
    import json as _json
    from common import llm_router as router
    import common.ai_level_context as level_ctx

    sse = "\n".join([
        "data: " + _json.dumps({"choices": [{"delta": {"content": "hi"}, "finish_reason": None}]}),
        "data: " + _json.dumps({"choices": [{"delta": {}, "finish_reason": "stop"}],
                                "usage": {"completion_tokens": 7, "total_tokens": 7}}),
        "data: [DONE]",
        "",
    ])

    def handler(request):
        return httpx.Response(200, text=sse, headers={"content-type": "text/event-stream"})

    slot = next(iter(router.SLOT_MODELS))
    monkeypatch.setattr(level_ctx, "configured_chain", lambda _slot: None)
    monkeypatch.setitem(router.SLOT_MODELS, slot, [("aliyun_b", "qwen-plus")])
    monkeypatch.setattr(router, "_refuse_reason", lambda *a, **k: None)
    monkeypatch.setattr(router, "_cb_should_skip", lambda *_: False)
    monkeypatch.setattr(router, "_quota_should_skip", lambda *_: False)
    monkeypatch.setattr(router, "_provider_config", lambda _a: ("https://llm.test/v1", "k"))
    monkeypatch.setattr(router, "_client_for", lambda _a: httpx.AsyncClient(transport=httpx.MockTransport(handler)))

    async def run():
        token = llm_turn_usage.begin_turn()
        try:
            events = [e async for e in router._call_chain_stream_attempts(
                slot, {"messages": [{"role": "user", "content": "x"}]})]
            return events, llm_turn_usage.summary()
        finally:
            llm_turn_usage.end_turn(token)

    events, meta = asyncio.run(run())
    assert any(e.get("type") == "delta" for e in events)
    assert meta is not None and meta["calls"] == 1
    assert meta["inputTokens"] is None
    assert meta["outputTokens"] == 7
