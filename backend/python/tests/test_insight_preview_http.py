"""Exercise the real SSE middleware stack over TCP, without a model or database."""
import asyncio
import json
import socket
import time
from unittest.mock import AsyncMock

import httpx
import pytest
import uvicorn


@pytest.mark.asyncio
@pytest.mark.parametrize("encoding", ["gzip", "identity"])
async def test_preview_precedes_model(monkeypatch, encoding):
    import main
    from services.insights import generator

    first_chunk = []
    delay = 5

    async def slow_model(*args, **kwargs):
        await asyncio.sleep(delay)
        first_chunk.append(time.monotonic())
        yield "sample"

    monkeypatch.setattr(main.JWTAuthMiddleware, "_verify_token", lambda *_: {
        "factoryId": "QA-LOCAL", "userId": 1, "role": "factory_super_admin",
    })
    service = main.insight.insight_generator
    monkeypatch.setattr(main.insight, "can_view_insight_prices", AsyncMock(return_value=True))
    monkeypatch.setattr(service, "_result_key", lambda *args: None)
    monkeypatch.setattr(service.settings, "llm_api_key", "offline")
    monkeypatch.setattr(generator.sc, "get_food_kb_context_with_timeout", AsyncMock(return_value=""))
    monkeypatch.setattr(generator.llm, "call_llm_stream", slow_model)

    server = uvicorn.Server(uvicorn.Config(main.app, lifespan="off", log_config=None))
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        url = f"http://127.0.0.1:{sock.getsockname()[1]}/api/insight/generate-stream"
        task = asyncio.create_task(server.serve(sockets=[sock]))
        try:
            async with asyncio.timeout(10):
                while not server.started:
                    assert not task.done()
                    await asyncio.sleep(0.01)
            async with httpx.AsyncClient(trust_env=False, timeout=delay + 5) as client:
                headers = {"Accept-Encoding": encoding, "Authorization": "Bearer offline"}
                data = [{"日期": f"2026-01-{i:02}", "销售额": i * 100} for i in range(1, 11)]
                start = time.monotonic()
                async with client.stream("POST", url, headers=headers, json={"data": data}) as r:
                    r.raise_for_status()
                    assert r.headers["x-accel-buffering"] == "no"
                    assert r.headers["content-type"].startswith("text/event-stream")
                    # Measure complete decoded events. A gzip header alone isn't a preview.
                    events = []
                    event = []
                    preview = None
                    async for line in r.aiter_lines():
                        if line:
                            event.append(line)
                        elif event:
                            events.append(event[0])
                            if event[0] == "event: preview":
                                preview = time.monotonic()
                                assert json.loads(event[1].removeprefix("data: "))["insights"]
                            event = []
        finally:
            server.should_exit = True
            await task

    assert len(first_chunk) == 1
    assert "event: chunk" in events and events[-1] == "event: done"
    assert preview is not None
    print(encoding, "preview", preview - start, "model", first_chunk[0] - start)
    assert preview - start < 1
    assert preview < first_chunk[0]
    assert r.headers.get("content-encoding", "identity") == "identity"
