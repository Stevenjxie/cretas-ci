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


@pytest.mark.parametrize("case,args,expected", [
    ({"kind": "customer", "text": "查找[客户A]客户", "expected": "name", "form": "redacted"}, {"keyword": "客户A"}, True),
    ({"kind": "customer", "text": "列出所有客户", "expected": "all", "form": "redacted"}, {"listAll": True}, True),
    ({"kind": "customer", "text": "客户里有[客户A]吗", "expected": "name", "form": "redacted"}, {"listAll": True, "keyword": "客户A"}, False),
    ({"kind": "material", "text": "查小麦粉批次", "expected": "name", "form": "plain"}, {"materialName": "小麦粉", "page": 1, "size": 10}, True),
    ({"kind": "material", "text": "冻鸡腿还有多少", "expected": "name", "form": "plain"}, {}, None),
    ({"kind": "material", "text": "冻鸡腿还有多少", "expected": "name", "form": "plain"}, {"status": "FROZEN"}, None),
    ({"kind": "material", "text": "冻鸡腿还有多少", "expected": "name", "form": "plain"}, {"queryScope": "FILTERED"}, False),
])
def test_java_scoring(case, args, expected):
    message = {"tool_calls": [{"function": {"name": "extract_parameters", "arguments": json.dumps(args)}}]}
    assert p.score(case, message)[2] is expected


def test_rescore_preserves_failure_and_strict_scoring():
    case = {"kind": "material", "text": "查小麦粉批次", "expected": "name", "form": "plain"}
    rows = [{"status": 200, "tool_call": True, "arguments": {"materialName": "小麦粉"}, "case": case, "correct": False, "error": "incorrect"},
            {"status": 403, "tool_call": False, "arguments": None, "case": case, "correct": False, "error": "quota_403"}]
    assert p.rescore(rows)[0]["correct"] is True
    assert p.rescore(rows, strict=True)[0]["correct"] is False
    assert p.rescore(rows)[1] == rows[1]
