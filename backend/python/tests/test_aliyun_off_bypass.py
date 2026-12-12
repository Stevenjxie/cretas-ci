"""Off-by-default guard coverage. No real provider or database connections."""
import socket
from types import SimpleNamespace

import httpx
import pytest

from common import llm_router as router
from common.llm_client import _RedactingLLMClient


@pytest.fixture(autouse=True)
def no_sockets(monkeypatch):
    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    calls = []

    def blocked(*args, **kwargs):
        calls.append("socket")
        pytest.fail("unexpected network access")

    monkeypatch.setattr(socket.socket, "connect", blocked)
    monkeypatch.setattr(socket, "getaddrinfo", blocked)
    yield
    assert calls == []


@pytest.mark.asyncio
async def test_shared_http_guard(monkeypatch):
    hits = []

    def transport(request):
        hits.append(request.url.host)
        if request.url.path == "/redirect":
            return httpx.Response(302, headers={"Location": "https://dashscope.aliyuncs.com/v1"})
        return httpx.Response(200, json={})

    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as raw:
        client = _RedactingLLMClient(raw)
        with pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
            await client.post("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions", json={})
        with pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
            async with client.stream("POST", "https://dashscope-intl.aliyuncs.com/v1"):
                pytest.fail("stream opened")
        with pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
            await client.request("POST", "https://ws-test.bailian.aliyun.com/v1")
        assert hits == []
        with pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
            await client.get("http://127.0.0.1/redirect", follow_redirects=True)
        assert hits == ["127.0.0.1"]
        monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
        await client.post("https://dashscope.aliyuncs.com/v1")
        assert hits == ["127.0.0.1", "dashscope.aliyuncs.com"]


@pytest.mark.parametrize("method,args", [
    ("analyze", ("img", "prompt")),
    ("analyze_with_context", ("img", "ref", "prompt")),
    ("analyze_frame", ("img", 0)),
    ("analyze_ocr", ("img",)),
    ("analyze_counting", ("img",)),
])
def test_sync_vision_refuses(method, args):
    from common.vl_client import QwenVLClient
    from efficiency_recognition.services.video_analyzer import VideoEfficiencyAnalyzer

    cls = QwenVLClient if method in ("analyze", "analyze_with_context") else VideoEfficiencyAnalyzer
    client = cls(api_key="offline")
    with client.client, pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
        getattr(client, method)(*args)


@pytest.mark.asyncio
async def test_rerank_refuses(monkeypatch):
    from food_kb.services.reranker import DashScopeReranker
    from common import llm_client

    async def no_secrets():
        return []

    monkeypatch.setattr(llm_client, "_protected_names_for_egress", no_secrets)
    reranker = DashScopeReranker()
    reranker.configure("offline")
    hits = []
    async with httpx.AsyncClient(transport=httpx.MockTransport(lambda req: hits.append(req.url.host))) as raw:
        await reranker.close()
        reranker._client = raw
        with pytest.raises(router.AliyunDisabledError, match="provider_disabled"):
            await reranker.rerank("query", [{"content": "sample"}])
    assert hits == []


@pytest.mark.asyncio
async def test_scene_vision_refuses(monkeypatch):
    from efficiency_recognition.services import scene_understanding_service as efficiency, tracking_service
    from scene_intelligence.services.scene_understanding_service import SceneUnderstandingService

    monkeypatch.setattr(efficiency, "DATABASE_AVAILABLE", False)
    monkeypatch.setattr(tracking_service, "DATABASE_AVAILABLE", False)
    with pytest.raises(router.AliyunDisabledError):
        await SceneUnderstandingService()._call_vl_model([{"base64": "img"}], "prompt")
    service = efficiency.SceneUnderstandingService()
    with pytest.raises(router.AliyunDisabledError):
        await service.understand_scene("img", "camera")
    service.scene_understandings["camera"] = service._create_empty_understanding("camera")
    with pytest.raises(router.AliyunDisabledError):
        await service.detect_changes("camera", "img")
    with pytest.raises(router.AliyunDisabledError):
        await tracking_service.WorkerTrackingService().extract_worker_features("img")


@pytest.mark.asyncio
async def test_smartbi_vision_refuses():
    from pathlib import Path
    from runpy import run_path
    from smartbi.services import structure_detector

    # The parallel legacy package imports an unrelated retired data module
    # in __init__. Exercise that detector's method in isolation.
    legacy = Path(structure_detector.__file__).parent / "structure" / "detector.py"
    for detector in (structure_detector.StructureDetector, run_path(str(legacy))["StructureDetector"]):
        with pytest.raises(router.AliyunDisabledError):
            await detector()._call_llm_vl("prompt", "img")


@pytest.mark.asyncio
async def test_ocr_and_label_qc_refuse():
    import asyncio
    import io
    import numpy as np
    from PIL import Image
    from food_kb.api.manual_chat import _ocr_extract_text
    from label_qc.services.analyzer import LabelQcAnalyzer
    from label_qc.services.hybrid_analyzer import HybridLabelQcAnalyzer

    with pytest.raises(router.AliyunDisabledError):
        await _ocr_extract_text("aW1n")
    image = Image.new("RGB", (128, 128))
    stream = io.BytesIO()
    image.save(stream, format="PNG")
    with pytest.raises(router.AliyunDisabledError):
        await LabelQcAnalyzer().analyze(stream.getvalue())
    tray = SimpleNamespace(index=1, box=(0, 0, 64, 64), verdict="unknown")
    with pytest.raises(router.AliyunDisabledError):
        await HybridLabelQcAnalyzer(models=object())._review_tray(np.asarray(image), tray, asyncio.Semaphore(1))


@pytest.mark.asyncio
async def test_smartbi_upload_local(monkeypatch):
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")
    from smartbi.services.upload_auto_select import UploadCandidate, decide_upload

    calls = []

    async def unavailable(*args, **kwargs):
        raise router.LLMChainExhausted("decision", ["offline"])

    async def local(slot, *args, **kwargs):
        calls.append(slot)
        return {"choices": [{"message": {"content": '{"probabilities":{"table_1":0.99,"none":0.01}}'}}]}

    monkeypatch.setattr(router, "call_decision_choice", unavailable)
    monkeypatch.setattr(router, "call_chain", local)
    candidate = UploadCandidate(1, field_names=["count"])
    result = await decide_upload("count", [candidate])
    assert result.candidate == candidate
    assert calls == [router.SLOT.DECISION]


@pytest.mark.asyncio
async def test_vision_api_unavailable(monkeypatch):
    import io
    from fastapi import UploadFile
    from llm.api import endpoints

    monkeypatch.setattr(endpoints, "_egress_factory", lambda: "F006")
    request = endpoints.LLMRequest(slot="vl", caller="sop.vision", messages=[])
    for handle in (endpoints.chat, endpoints.tool_call, endpoints.intent_classify):
        result = await handle(request)
        assert result.status_code == 503
        assert router.ALIYUN_DISABLED_MESSAGE in result.body.decode()
    result = await endpoints.vision(UploadFile(io.BytesIO(b"test")), "prompt", "warehouse_vl")
    assert result.status_code == 503
    assert router.ALIYUN_DISABLED_MESSAGE in result.body.decode()


@pytest.mark.asyncio
async def test_kb_chat_local(monkeypatch, canada_27b):
    from llm.kb_answer import service

    monkeypatch.setattr(router, "_Q1_LOCAL_LADDER_PAIRS", [canada_27b])
    served = {}
    monkeypatch.setattr(router, "begin_served_capture", lambda: served)

    async def local(slot, payload, **kwargs):
        assert slot == router.SLOT.CHAT
        assert kwargs["chain"] is None
        served["served_by"] = "/".join(canada_27b)
        return {"choices": [{"finish_reason": "stop", "message": {"content": "answer"}}]}

    monkeypatch.setattr(router, "call_chain", local)
    reply = await service.cloud_chat("system", "question")
    assert (reply.provider, reply.model) == canada_27b


@pytest.mark.asyncio
async def test_embedding_grpc(monkeypatch):
    from food_kb.services import embedding

    class Stub:
        async def Encode(self, request):
            assert request.text == "sample"
            return SimpleNamespace(success=True, embedding=[1.0])

        async def EncodeBatch(self, request):
            assert list(request.texts) == ["sample"]
            return SimpleNamespace(success=True, embeddings=[SimpleNamespace(values=[1.0])])

    monkeypatch.setattr(embedding, "_stub", Stub())
    assert await embedding.get_embedding("sample") == [1.0]
    assert await embedding.get_embeddings_batch(["sample"]) == [[1.0]]
