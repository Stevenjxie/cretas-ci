"""The Food KB policy rejection must keep ``detail.reason`` on the production app.

Java (PythonSmartBIClient.foodKBPolicyReason) keeps a response out of the shared
Python circuit breaker only when it carries exactly this shape. The router's own
tests mount it in a bare FastAPI app, where FastAPI's default handler already
emits ``{"detail": {...}}``; main.py installs a generic HTTPException handler
that flattens ``detail`` into ``message``, so only a request through ``main.app``
shows what Java really receives.
"""

import json

import pytest
from fastapi import HTTPException
from httpx import ASGITransport, AsyncClient

import main
from food_kb.api.feedback import FoodKBPolicyRejection

SECRET = "food-kb-policy-contract-secret"
HEADERS = {"X-Internal-Secret": SECRET, "X-Factory-Id": "F006"}
ENVELOPE_KEYS = {"success", "data", "message", "code", "detail"}


def _assert_policy_body(body: dict, reason: str) -> None:
    # Exactly the keys the Java classifier allows, with the types it requires.
    assert set(body) == ENVELOPE_KEYS
    assert body["success"] is False and body["data"] is None
    assert body["detail"] == {"reason": reason}
    assert body["code"] == reason
    assert isinstance(body["message"], str) and body["message"] and "{" not in body["message"]


@pytest.mark.asyncio
@pytest.mark.parametrize("path,payload", [
    ("/api/food-kb/feedback", {"query": "paused", "rating": 5}),
    ("/api/food-kb/feedback/log-query", {"query": "paused"}),
])
async def test_paused_feedback_write_keeps_reason_through_the_production_app(monkeypatch, path, payload):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.setenv("FOOD_KB_WRITES_ENABLED", "false")
    async with AsyncClient(transport=ASGITransport(app=main.app), base_url="http://test") as client:
        response = await client.post(path, json=payload, headers=HEADERS)
    assert response.status_code == 503
    assert response.headers["content-type"].split(";")[0] == "application/json"
    _assert_policy_body(response.json(), "FOOD_KB_WRITES_PAUSED")


@pytest.mark.asyncio
async def test_identity_denial_uses_the_same_registered_handler():
    handler = main.app.exception_handlers[FoodKBPolicyRejection]
    response = await handler(None, FoodKBPolicyRejection(403, "FOOD_KB_IDENTITY_DENIED"))
    assert response.status_code == 403 and response.media_type == "application/json"
    _assert_policy_body(json.loads(response.body), "FOOD_KB_IDENTITY_DENIED")


@pytest.mark.asyncio
async def test_plain_http_exception_with_the_same_detail_is_not_promoted():
    # Negative control: only the dedicated class is a policy rejection. A generic
    # HTTPException that happens to carry a reason dict stays in the flat envelope.
    response = await main.app.exception_handlers[HTTPException](
        None, HTTPException(status_code=503, detail={"reason": "FOOD_KB_WRITES_PAUSED"}))
    assert "detail" not in json.loads(response.body)


def test_only_the_two_contract_pairs_can_be_raised():
    for status, reason in ((503, "FOOD_KB_IDENTITY_DENIED"), (403, "FOOD_KB_WRITES_PAUSED"),
                           (500, "FOOD_KB_WRITES_PAUSED"), (503, "SOMETHING_ELSE")):
        with pytest.raises(ValueError):
            FoodKBPolicyRejection(status, reason)
