"""拍照核验(/api/llm/vision)的延迟预算必须真的传进 call_chain。

2026-09-15 真机彩排: 关思考后 DashScope 仍有随机长尾(23.5s/28.2s), 而 Java 侧
readTimeout=30s —— 单次 30s 的默认预算等于「撞一次长尾就 502」。这里守的是
「vision 端点把 12s/27s 传给了 call_chain」这条接线, ⛔ 不是常量的字面值。
"""
from __future__ import annotations

import io
from unittest import mock

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import ALL_FACTORIES_EGRESS_PREFIXES, JWTAuthMiddleware
from common.llm_client import EgressRedactionError, _egress_factory
from common.llm_redactor import _egress_detect_names
import llm.api.endpoints as endpoints

INTERNAL_HEADERS = {"X-Internal-Secret": "vision-test-only", "X-Factory-Id": "F006"}


@pytest.fixture(autouse=True)
def internal_auth(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL_HEADERS["X-Internal-Secret"])


def _client(headers=None) -> TestClient:
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret="", enabled=True)
    app.include_router(endpoints.router, prefix="/api/llm")
    return TestClient(app, headers=headers, raise_server_exceptions=False)


def test_llm_visual_routes_are_outside_public_all_factories_mode() -> None:
    for path in ("/api/llm/vision", "/api/llm/chat"):
        assert not path.startswith(ALL_FACTORIES_EGRESS_PREFIXES)


def test_vision_rejects_missing_factory_even_for_internal_calls() -> None:
    for headers in (
        {},
        {"X-Factory-Id": "F006"},
        {"X-Internal-Secret": "vision-test-only"},
        {"X-Internal-Secret": "vision-test-only", "X-Factory-Id": "PLATFORM"},
    ):
        with mock.patch.object(endpoints, "call_chain", return_value={}) as call:
            with _client(headers) as client:
                response = client.post(
                    "/api/llm/vision",
                    files={"image": ("tag.jpg", b"test", "image/jpeg")},
                    data={"prompt": "read label"},
                )
            assert response.status_code == 503, response.text
            assert response.json()["data"]["reason"] == "EGRESS_REDACTION_FAILED"
            call.assert_not_awaited()


@pytest.mark.parametrize("route", ["chat", "chat-stream", "tool-call", "intent-classify"])
@pytest.mark.parametrize("media_type", ["image_url", "input_image", "input_file"])
@pytest.mark.parametrize("headers", [{}, {"X-Internal-Secret": INTERNAL_HEADERS["X-Internal-Secret"]}])
def test_json_media_requires_a_verified_factory(route, media_type, headers) -> None:
    stream_calls = []

    async def stream(*_args, **_kwargs):
        stream_calls.append(1)
        yield {"type": "delta", "text": "stub"}

    with mock.patch.object(endpoints, "call_chain", return_value={}) as call, \
            mock.patch.object(endpoints, "call_chain_stream", stream):
        with _client(headers) as client:
            response = client.post("/api/llm/" + route, json={
                "messages": [{"role": "user", "content": [
                    {"type": media_type, "image_url": {"url": "data:image/png;base64,AA=="}},
                ]}],
            })
    assert response.status_code == 503, response.text
    assert response.json()["data"]["reason"] == "EGRESS_REDACTION_FAILED"
    call.assert_not_awaited()
    assert stream_calls == []


def test_json_vision_and_text_keep_separate_egress_modes() -> None:
    seen = []

    async def fake_call_chain(slot, payload):
        seen.append((slot, _egress_factory(), _egress_detect_names.get()))
        return {}

    with mock.patch.object(endpoints, "call_chain", fake_call_chain):
        with _client(INTERNAL_HEADERS) as client:
            for message in (
                "read label",
                [{"type": "image_url", "image_url": {"url": "data:image/png;base64,AA=="}}],
            ):
                response = client.post("/api/llm/chat", json={
                    "messages": [{"role": "user", "content": message}],
                })
                assert response.status_code == 200, response.text

    assert seen == [(endpoints.SLOT.CHAT, "F006", False), (endpoints.SLOT.CHAT, "F006", True)]


def test_vision_reports_redaction_failure_instead_of_unhandled_500() -> None:
    with mock.patch.object(endpoints, "call_chain", side_effect=EgressRedactionError("lookup failed")):
        with _client(INTERNAL_HEADERS) as client:
            response = client.post(
                "/api/llm/vision",
                files={"image": ("tag.jpg", b"test", "image/jpeg")},
                data={"prompt": "read label"},
            )
    assert response.status_code == 503, response.text
    assert response.json()["data"]["reason"] == "EGRESS_REDACTION_FAILED"


def test_vision_endpoint_passes_attempt_and_total_budget_to_call_chain() -> None:
    seen: dict = {}

    async def fake_call_chain(slot, payload, **kw):
        seen["slot"] = slot
        seen["kw"] = kw
        return {"choices": [{"message": {"content": "{}"}}]}

    with mock.patch.object(endpoints, "call_chain", fake_call_chain):
        resp = _client(INTERNAL_HEADERS).post(
            "/api/llm/vision",
            files={"image": ("tag.jpg", io.BytesIO(bytes([0xFF, 0xD8, 0xFF, 0xD9])), "image/jpeg")},
            data={"prompt": "读出编号, 返回 JSON"},
        )
    assert resp.status_code == 200, resp.text
    assert seen["kw"].get("timeout") == endpoints.VL_ATTEMPT_TIMEOUT_S, (
        f"单次预算没传进 call_chain: {seen['kw']!r}")
    assert seen["kw"].get("total_timeout") == endpoints.VL_TOTAL_TIMEOUT_S, (
        f"级联总预算没传进 call_chain: {seen['kw']!r}")
    # Java aiServiceHttpClient readTimeout=30s: 级联必须在它之前结束, 单次必须能重试一次。
    assert endpoints.VL_TOTAL_TIMEOUT_S < 30.0
    assert endpoints.VL_ATTEMPT_TIMEOUT_S * 2 <= endpoints.VL_TOTAL_TIMEOUT_S


def test_warehouse_vision_slot_reaches_router_with_image() -> None:
    seen: dict = {}

    async def fake_call_chain(slot, payload, **kw):
        seen["slot"] = slot
        seen["content"] = payload["messages"][0]["content"]
        seen["max_tokens"] = payload.get("max_tokens")
        return {"choices": [{"message": {"content": "{}"}}]}

    with mock.patch.object(endpoints, "call_chain", fake_call_chain):
        resp = _client(INTERNAL_HEADERS).post(
            "/api/llm/vision",
            files={"image": ("map.png", io.BytesIO(b"\x89PNG\r\n"), "image/png")},
            data={"prompt": "仓库平面图 JSON", "slot": "warehouse_vl"},
        )
    assert resp.status_code == 200, resp.text
    assert seen["slot"] == endpoints.SLOT.WAREHOUSE_VL
    assert seen["content"][0]["image_url"]["url"].startswith("data:image/png;base64,")
    assert seen["max_tokens"] == 2048
