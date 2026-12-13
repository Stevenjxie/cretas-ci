"""No-provider responses from the production routes, without startup or network I/O."""
import json
import socket
from types import SimpleNamespace

import httpx
import pytest

from common import llm_router


VISION = "图片识别暂不可用：已停用云端模型，本地没有可用的视觉模型"
RERANK = "文档重排暂不可用：已停用云端模型，本地没有可用的重排模型"


@pytest.fixture
def client(monkeypatch):
    import main
    from llm.api import endpoints

    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    monkeypatch.setenv("INTERNAL_API_SECRET", "offline-vision-contract")
    monkeypatch.setattr(endpoints, "_egress_factory", lambda: "F006")
    calls = []

    def blocked(*args, **kwargs):
        calls.append(True)
        pytest.fail("unexpected outbound call")

    monkeypatch.setattr(socket.socket, "connect", blocked)
    monkeypatch.setattr(socket, "getaddrinfo", blocked)
    monkeypatch.setattr(llm_router, "get_llm_http_client", blocked)
    yield httpx.AsyncClient(
        transport=httpx.ASGITransport(app=main.app), base_url="http://test",
        headers={"X-Internal-Secret": "offline-vision-contract", "X-Factory-Id": "F006"},
    )
    assert calls == []


def assert_disabled(response, message=VISION):
    assert response.status_code == 503, response.text
    body = response.json()
    assert body["success"] is False
    assert body["message"] == message
    assert body["data"]["reason"] == "provider_disabled"


@pytest.mark.asyncio
@pytest.mark.parametrize("slot", ["vl", "warehouse_vl", "chat"])
async def test_vision_upload(client, slot):
    async with client:
        response = await client.post("/api/llm/vision", data={"prompt": "读图", "slot": slot},
                                     files={"image": ("x.jpg", b"test", "image/jpeg")})
    assert_disabled(response)


@pytest.mark.asyncio
@pytest.mark.parametrize("path,body", [
    ("/api/food-kb/manual-chat", {"question": "查看", "image_base64": "aW1n"}),
    ("/api/scene/understand", {"camera_id": "test", "image_base64": "aW1n"}),
])
async def test_main_disabled_handler(client, path, body):
    async with client:
        assert_disabled(await client.post(path, json=body))


@pytest.mark.asyncio
async def test_sse_errors(client):
    async with client:
        chat = await client.post("/api/llm/chat-stream", json={"slot": "vl", "messages": []})
        manual = await client.post("/api/food-kb/manual-chat/stream",
                                   json={"question": "查看", "image_base64": "aW1n"})
    assert chat.status_code == manual.status_code == 200
    assert json.loads(chat.text.splitlines()[0].removeprefix("data: ")) == {"type": "error", "message": VISION}
    assert f'event: error\ndata: "{VISION}"' in manual.text
    assert "event: done" not in manual.text


@pytest.mark.asyncio
async def test_rerank_message(client, monkeypatch):
    from food_kb.api import knowledge
    from food_kb.services.reranker import DashScopeReranker

    class Retriever:
        def is_ready(self):
            return True

        async def retrieve(self, **kwargs):
            return await DashScopeReranker().rerank(kwargs["query"], [{"content": "文档"}])

    monkeypatch.setattr(knowledge, "get_knowledge_retriever", Retriever)
    async with client:
        assert_disabled(await client.post("/api/food-kb/query", json={"query": "检索"}), RERANK)


@pytest.mark.asyncio
@pytest.mark.parametrize("path,payload", [
    ("analyze-frame", {"image_base64": "aW1n"}),
    ("photo/counting-base64", {"image_base64": "aW1n"}),
    ("streams/add", {"stream_id": "camera", "rtsp_url": "rtsp://offline.invalid"}),
    ("recording/analyze", {"playback_url": "rtsp://offline.invalid"}),
])
async def test_camera_disabled_after_consent(client, monkeypatch, path, payload):
    from efficiency_recognition.api import camera_consent

    async def consent(factory_id):
        assert factory_id == "F006"
        return True

    monkeypatch.setattr(camera_consent, "camera_snapshot_ai_enabled", consent)
    async with client:
        assert_disabled(await client.post("/api/efficiency/" + path, json=payload))


@pytest.mark.asyncio
async def test_optional_industry_context_uses_hybrid_search_without_reranking(monkeypatch):
    import pandas as pd
    from food_kb.services import knowledge_retriever
    from smartbi.services.insights.scenario_context import _get_industry_report_context

    calls = []

    class Retriever:
        def is_ready(self):
            return True

        async def retrieve(self, **kwargs):
            calls.append(kwargs["use_reranker"])
            return [SimpleNamespace(source="样本", content="报告内容")]

    monkeypatch.setattr(knowledge_retriever, "get_knowledge_retriever", Retriever)
    for value in ("0", "1"):
        monkeypatch.setenv("LLM_ALIYUN_ENABLED", value)
        assert "报告内容" in await _get_industry_report_context(pd.DataFrame(), {})
    assert calls == [False, True]


@pytest.mark.asyncio
async def test_workbook_does_not_report_partial_success(monkeypatch):
    from smartbi.services.parallel_processor import ParallelProcessor, SheetPreview

    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    processor = ParallelProcessor()
    scanned = []

    async def scan(data):
        return [SheetPreview(i, f"sales{i}", 4, 3, False, True) for i in range(2)]

    async def process(data, preview, **kwargs):
        scanned.append(preview.index)
        llm_router.require_aliyun()

    monkeypatch.setattr(processor, "_scan_sheets", scan)
    monkeypatch.setattr(processor, "_process_single_sheet", process)
    try:
        with pytest.raises(llm_router.AliyunDisabledError, match=VISION):
            await processor.process_workbook(b"test", extract_index_metadata=False)
        assert sorted(scanned) == [0, 1]
    finally:
        processor.close()
