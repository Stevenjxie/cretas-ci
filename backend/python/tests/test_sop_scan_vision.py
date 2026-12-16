"""Exercise the Python SOP vision gateway with pages from a synthetic image-only PDF."""
import base64
import json
from io import BytesIO

import httpx
import pytest
from fastapi import FastAPI
from PIL import Image
from pypdf import PdfReader

from common import llm_client, llm_router
from common.llm_metrics import _llm_factory
from llm.api import endpoints

VISION_A = ("aliyun_a_vl", "kimi-k3.1-pro")
VISION_C = ("aliyun_c_vl", "kimi-k3.1-pro")
PAID = ("openai", "gpt-4.1-mini")
BANNED = ("aliyun_a_vl", "qwen3.8-flash")


@pytest.fixture
def scan_request():
    pdf = BytesIO()
    pages = [Image.new("RGB", (32, 32), color) for color in ("red", "blue")]
    pages[0].save(pdf, format="PDF", save_all=True, append_images=pages[1:])
    file = PdfReader(pdf)
    assert len(file.pages) == 2
    assert all(not page.extract_text() for page in file.pages)
    images = [
        "data:image/jpeg;base64," + base64.b64encode(page.images[0].data).decode("ascii")
        for page in file.pages
    ]
    return {
        "caller": "sop.vision",
        "slot": "vl",
        "messages": [{"role": "user", "content": [
            {"type": "text", "text": "Read the two scan pages."},
            *({"type": "image_url", "image_url": {"url": url}} for url in images),
        ]}],
    }


@pytest.mark.parametrize(("eligible", "fail_a"), [(True, False), (True, True), (False, False)])
async def test_sop_scan_uses_only_registered_ac_vision(
    eligible, fail_a, scan_request, monkeypatch, egress_as_factory_request,
):
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    candidates = [PAID, ("openai", "gpt-5.4-nano")]
    if eligible:
        # Simulate historical grants to exercise the SOP-specific filter offline.
        for pair in (VISION_A, VISION_C):
            monkeypatch.setitem(llm_router._ALIYUN_FREE_QUOTA, pair, llm_router._FAR_FUTURE)
        candidates.extend([VISION_A, VISION_C])
    monkeypatch.setattr(llm_router, "_VL_CHAIN", [*candidates, BANNED])
    with pytest.raises(ValueError, match="outside the free-quota allowlist"):
        llm_router._vl_pool()
    monkeypatch.setattr(llm_router, "_VL_CHAIN", candidates)
    monkeypatch.setattr(llm_router, "_paid_generative_enabled", lambda _: True)
    pool = llm_router._vl_pool()
    assert pool == ([PAID, VISION_A, VISION_C] if eligible else [PAID])
    monkeypatch.setitem(llm_router.SLOT_MODELS, llm_router.SLOT.VL, pool)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: (f"https://{account}.invalid", "fixture"))
    monkeypatch.setattr(llm_router, "_refuse_reason", lambda *_: None)
    calls = []

    def provider(request):
        payload = json.loads(request.content)
        calls.append((request.url.host.split(".")[0], payload["model"]))
        assert payload["messages"] == scan_request["messages"]
        if fail_a and calls[-1] == VISION_A:
            return httpx.Response(500, json={"error": {"message": "fixture unavailable"}})
        return httpx.Response(200, json={"choices": [{"message": {"content": '{"steps":[{"name":"Clean"}]}'}}]})

    app = FastAPI()
    app.include_router(endpoints.router, prefix="/api/llm")
    async with httpx.AsyncClient(transport=httpx.MockTransport(provider)) as client:
        redacting = llm_client._RedactingLLMClient(client)
        monkeypatch.setattr(llm_router, "_client_for", lambda _: redacting)
        token = _llm_factory.set("F006")
        try:
            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
                result = await api.post("/api/llm/chat", json=scan_request)
        finally:
            _llm_factory.reset(token)
    if eligible:
        assert result.status_code == 200
        assert calls == ([VISION_A, VISION_C] if fail_a else [VISION_A])
    else:
        assert result.status_code == 503
        assert result.json()["data"]["reason"] == "LLM_PROVIDERS_EXHAUSTED"
        assert calls == []
