"""B335: identity gate and read-time price masking of stored ask-data answers (no DB)."""
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import ask_answer_history as history_api
from smartbi.services.ask_answer_history import mask_message, mask_text, read_mask_mode, sanitize_message
from tests.test_ask_answer_history_postgres import ANSWER, SECRET, SESSION, headers


def test_read_mask_mode_requires_every_stored_policy():
    assert read_mask_mode(["SALES_OR_FINANCE"], ["SALES_OR_FINANCE", "PURCHASE"]) == "none"
    assert read_mask_mode(["SALES_OR_FINANCE", "PURCHASE"], ["PURCHASE"]) == "strong"
    assert read_mask_mode(["PURCHASE"], []) == "strong"
    assert read_mask_mode([], []) == "light"


def test_strong_mask_drops_charts_and_hides_amounts_but_keeps_quantities():
    masked = mask_message(sanitize_message(ANSWER), strong=True)
    assert "charts" not in masked and masked["priceMasked"] is True
    assert "12,345" not in masked["content"] and "67890" not in masked["content"]
    assert "| 鸡排 | （已隐藏） | 120 |" in masked["content"]
    assert masked["table"]["data"][0]["产量"] == 120


def test_light_mask_hides_labelled_amounts_and_keeps_charts():
    masked = mask_message(sanitize_message(ANSWER), strong=False)
    assert "12,345" not in masked["content"]
    assert "| 鸡排 | （已隐藏） | 120 |" in masked["content"]
    assert masked["charts"] == ANSWER["charts"]
    assert mask_text("产量 120 KG", strong=False) == "产量 120 KG"


def test_user_questions_are_not_masked_and_unknown_keys_dropped():
    question = sanitize_message({"role": "user", "content": "销售额 100", "loading": True})
    assert mask_message(question, strong=True) == {"role": "user", "content": "销售额 100"}
    with pytest.raises(ValueError):
        sanitize_message({"role": "system", "content": "x"})


@pytest.mark.asyncio
async def test_identity_gate_rejects_anonymous_platform_and_bad_session(monkeypatch):
    async def no_pool():
        raise AssertionError("must reject before touching the database")

    monkeypatch.setattr(history_api, "get_pg_pool", no_pool)
    app = FastAPI()
    app.include_router(history_api.router)
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        anonymous = await client.get(f"/api/smartbi/ask-history/{SESSION}")
        assert anonymous.status_code in {401, 403}
        platform = await client.get(f"/api/smartbi/ask-history/{SESSION}", headers=headers(factory="PLATFORM"))
        assert platform.status_code == 403
        bad = await client.get("/api/smartbi/ask-history/x", headers=headers())
        assert bad.status_code == 400
