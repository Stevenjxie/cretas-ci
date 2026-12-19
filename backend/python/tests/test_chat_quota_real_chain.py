"""B618: exercise the ordinary Java-facing chat APIs with offline provider HTTP."""
import asyncio
import datetime
import json

import httpx
import pytest
from fastapi import FastAPI

from common import llm_router as router
from llm.api import endpoints


LOCAL = ("local_canada", "qwen3:8b")
# Eligible free chat candidates after the older DeepSeek grant expired.
CLOUD = [
    ("aliyun_b_vl", "qwen4-max"),
    ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
    ("aliyun_b_vl", "kimi-k3.1-pro"),
    ("aliyun_c_vl", "qwen4-35b-a3b"),
    ("aliyun_b_vl", "qwen4-35b-a3b"),
]
QUESTION = "怎样提高生产线的良品率？"
CLOUD_REPLY = "建议先统计各工序的不良率。"
LOCAL_REPLY = "建议先复核原料与工艺参数。"


@pytest.fixture(params=["chat", "chat-stream"])
def chat(request, monkeypatch, tmp_path, aliyun_enabled_offline, egress_as_factory_request):
    monkeypatch.setattr(router, "_today", lambda: datetime.date(2026, 12, 17))
    monkeypatch.setattr(router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    for name in ("_QUOTA_EXHAUSTED_UNTIL", "_QUOTA_STRIKES", "_CB_FAILURES", "_CB_LAST_FAIL"):
        monkeypatch.setattr(router, name, {})
    monkeypatch.setattr(router, "_log_cache_and_record_budget", lambda *a, **kw: None)
    monkeypatch.setattr(router, "_provider_config", lambda account: (f"https://{account}.invalid", "test"))

    app = FastAPI()
    app.include_router(endpoints.router, prefix="/api/llm")
    stream = request.param == "chat-stream"
    calls = []

    def ask(failure=None, *, first_only=False, local_down=False):
        calls.clear()

        def respond(req):
            payload = json.loads(req.content)
            pair = (req.url.host.split(".")[0], payload["model"])
            calls.append(pair)
            assert QUESTION in payload["messages"][-1]["content"]
            if pair == LOCAL and local_down:
                return httpx.Response(503, json={"error": {"code": "unavailable"}})
            if pair != LOCAL and failure and (not first_only or len(calls) == 1):
                if failure == "timeout":
                    raise httpx.ReadTimeout("offline", request=req)
                if failure == "429":
                    return httpx.Response(429, json={"error": {"code": "rate_limit"}})
                if failure == "500":
                    return httpx.Response(500, json={"error": {"code": "server_error"}})
                error = {"code": "AllocationQuota.FreeTierOnly", "message": "free tier exhausted"}
                if failure == "403":
                    return httpx.Response(403, json=error)
                body = {"error": error}
            else:
                reply = LOCAL_REPLY if pair == LOCAL else CLOUD_REPLY
                body = {"choices": [{"delta" if stream else "message": {"content": reply},
                                     "finish_reason": "stop"}]}
            if stream:
                return httpx.Response(200, text=f"data: {json.dumps(body)}\n\ndata: [DONE]\n\n",
                                      headers={"content-type": "text/event-stream"})
            return httpx.Response(200, json=body)

        async def post():
            async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as client:
                monkeypatch.setattr(router, "_client_for", lambda account: client)
                async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app)) as api:
                    return await api.post(f"http://test/api/llm/{request.param}", json={
                        "slot": "chat", "messages": [{"role": "user", "content": QUESTION}],
                    })

        if local_down and not stream:
            with pytest.raises(router.LLMChainExhausted) as exc:
                asyncio.run(post())
            assert any("local_canada/qwen3:8b: http 503" in error for error in exc.value.errors)
            return
        response = asyncio.run(post())
        assert response.status_code == 200, response.text
        if not stream:
            return response.json()["choices"][0]["message"]["content"]
        frames = [line.removeprefix("data: ") for line in response.text.splitlines() if line]
        assert frames.pop() == "[DONE]"
        events = [json.loads(frame) for frame in frames]
        if local_down:
            assert [event["type"] for event in events] == ["error"]
            # The ordinary stream reports chain exhaustion as a RuntimeError message.
            assert "All providers exhausted for chat:" in events[0]["message"]
            assert "local_canada/qwen3:8b: http 503" in events[0]["message"]
            return
        assert not any(event["type"] == "error" for event in events)
        return "".join(event["text"] for event in events if event["type"] == "delta")

    return ask, calls


@pytest.mark.parametrize("failure", ["403", "body"])
def test_exhausted_cloud_returns_local_answer_then_skips_marked_models(chat, failure):
    ask, calls = chat
    assert ask(failure) == LOCAL_REPLY
    assert calls == [*CLOUD, LOCAL]
    assert set(router._QUOTA_EXHAUSTED_UNTIL) == {"/".join(pair) for pair in CLOUD}
    assert ask() == LOCAL_REPLY
    assert calls == [LOCAL]


def test_exhausted_cloud_and_unavailable_local_do_not_fake_an_answer(chat):
    ask, calls = chat
    ask("403", local_down=True)
    assert calls == [*CLOUD, LOCAL]
    assert set(router._QUOTA_EXHAUSTED_UNTIL) == {"/".join(pair) for pair in CLOUD}


def test_healthy_cloud_answers_once(chat):
    ask, calls = chat
    assert ask() == CLOUD_REPLY
    assert calls == CLOUD[:1]
    assert not router._QUOTA_EXHAUSTED_UNTIL


@pytest.mark.parametrize("failure", ["500", "timeout", "429", "403"])
def test_next_cloud_answers_and_only_quota_skips_retry(chat, failure):
    ask, calls = chat
    assert ask(failure, first_only=True) == CLOUD_REPLY
    assert calls == CLOUD[:2]
    first, second = calls
    assert set(router._QUOTA_EXHAUSTED_UNTIL) == ({"/".join(first)} if failure == "403" else set())
    assert ask() == CLOUD_REPLY
    assert calls == [second if failure == "403" else first]
