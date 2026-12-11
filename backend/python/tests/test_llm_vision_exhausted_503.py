"""B398: /api/llm/vision must answer an explicit 503 when every vision candidate is unavailable.

Production 2026-12-11: slot=vl had only kimi-k3.1-pro on accounts A and C, both quota-exhausted,
call_chain raised LLMChainExhausted and /vision turned it into a bare 500 INTERNAL_ERROR.
"""
import httpx
from fastapi import FastAPI

from common import llm_router
from common.llm_metrics import _llm_factory
from llm.api import endpoints


async def test_vision_exhausted_chain_is_503_with_reason(monkeypatch):
    async def exhausted(slot, payload, **kwargs):
        raise llm_router.LLMChainExhausted(
            "vl", ["aliyun_a_vl/kimi-k3.1-pro: quota_skip", "aliyun_c_vl/kimi-k3.1-pro: quota_skip"])

    monkeypatch.setattr(endpoints, "call_chain", exhausted)
    app = FastAPI()
    app.include_router(endpoints.router, prefix="/api/llm")
    token = _llm_factory.set("F006")
    try:
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
            result = await api.post(
                "/api/llm/vision",
                files={"image": ("note.jpg", b"\xff\xd8fixture", "image/jpeg")},
                data={"prompt": "read the delivery note number", "slot": "vl"},
            )
    finally:
        _llm_factory.reset(token)
    assert result.status_code == 503
    body = result.json()
    assert body["success"] is False
    assert body["data"] == {"reason": "LLM_PROVIDERS_EXHAUSTED", "slot": "vl"}
