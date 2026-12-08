import json

import httpx
import pytest

from scripts import probe_extraction_pairs as p


@pytest.mark.asyncio
@pytest.mark.parametrize("message,valid,correct", [
    ({"tool_calls": [{"function": {"name": "extract_parameters", "arguments": '{"keyword":"星岚"}'}}]}, True, True),
    ({"tool_calls": [{"function": {"name": "extract_parameters", "arguments": '{"keyword":"虚构名称"}'}}]}, True, False),
    ({"content": "没有调用"}, False, False),
])
async def test_http_scoring(monkeypatch, message, valid, correct):
    monkeypatch.setattr(p, "skip_reason", lambda *_: None)
    monkeypatch.setattr(p.r, "_provider_config", lambda *_: ("https://example.test", "test"))
    monkeypatch.setattr(p.r, "_auth_headers", lambda *_: {})
    async def handle(request):
        body = json.loads(request.content)
        assert body["tool_choice"]["function"]["name"] == "extract_parameters"
        assert body["tools"][0]["function"]["parameters"] == p.CUSTOMER
        return httpx.Response(200, json={"choices": [{"message": message}]})
    async with httpx.AsyncClient(transport=httpx.MockTransport(handle)) as client:
        row = await p.probe(client, "aliyun_a_vl", "kimi-k3.1-pro", p.CASES[0], 1)
    assert row["tool_call"] is valid
    assert row["correct"] is correct


def test_exit_codes():
    assert p.exit_code([{"status": 200, "error": None}]) == 0
    assert p.exit_code([{"status": 200, "error": "incorrect"}]) == 1
    assert p.exit_code([{"status": None, "error": "timeout"}]) == 2
