"""Exercise production HTTP middleware, JSON and SSE with offline failures."""
import asyncio
import json
from unittest.mock import AsyncMock

import httpx
import pytest

from common.llm_router import LocalModelBusy


@pytest.mark.asyncio
@pytest.mark.parametrize("header,busy,mini,admin", [
    ("en-US", "AI is busy", "Local AI is busy", "contact your administrator"),
    ("en-US;q=0.2, it-IT", "L’AI è occupata", "L’AI locale è occupata", "Contatta l’amministratore"),
    ("fr-FR", "AI 正忙", "本地 AI 正忙", "请联系管理员"),
    ("", "AI 正忙", "本地 AI 正忙", "请联系管理员"),
])
async def test_failure_language(monkeypatch, header, busy, mini, admin):
    import main
    from llm.api import endpoints
    from llm import f006_mini_provider

    monkeypatch.setenv("INTERNAL_API_SECRET", "offline-test")
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    lock = asyncio.Lock()
    monkeypatch.setattr(f006_mini_provider, "_inflight", lock)
    # A busy request must not inspect or preempt a real background lease.
    monkeypatch.setattr(f006_mini_provider.shadow_gate, "preempt_shadow", AsyncMock())

    async def fail(slot, *args, **kwargs):
        raise LocalModelBusy(slot.value, ["private"], reason=reason)

    async def stream(*args, **kwargs):
        await fail(*args, **kwargs)
        yield

    monkeypatch.setattr(endpoints, "call_chain", fail)
    monkeypatch.setattr(endpoints, "call_chain_stream", stream)
    headers = {"X-Internal-Secret": "offline-test", "X-Factory-Id": "F006",
               "X-User-Id": "7", "X-User-Role": "factory_super_admin"}
    if header:
        headers["Accept-Language"] = header
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=main.app), base_url="http://test",
                                 headers=headers) as api:
        body = {"slot": "chat", "messages": [{"role": "user", "content": "test"}]}
        for reason, expected in (("local_busy", busy), ("local_unavailable", admin)):
            response = await api.post("/api/llm/chat", json=body)
            assert response.status_code == 503, response.text
            data = response.json()
            assert data["success"] is False and data["data"]["reason"] == reason
            assert expected in data["message"]
            response = await api.post("/api/llm/chat-stream", json=body)
            event = json.loads(response.text.splitlines()[0].removeprefix("data: "))
            assert event["type"] == "error" and event["reason"] == reason
            assert expected in event["message"]
        async with lock:
            response = await api.post("/api/llm/f006-boss-question-stream", json={"question": "test"})
        event = json.loads(response.text.splitlines()[0].removeprefix("data: "))
        assert event["type"] == "error" and event["code"] == "MINI_BUSY"
        assert mini in event["message"]
    assert str(LocalModelBusy("chat", [])) == "AI 正忙，请稍后再试"
