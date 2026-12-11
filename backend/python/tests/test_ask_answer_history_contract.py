"""B335: identity gate and read-time price masking of stored ask-data answers (no DB)."""
import ast
import json
from itertools import chain, combinations
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import ask_answer_history as history_api
from smartbi.services import insight_price_visibility
from smartbi.services.ask_answer_history import (
    FACTORY_ANSWER_KEYS,
    HIDDEN_CELL,
    MAX_FACTORY_ANSWER_BYTES,
    PRICE_SPECS,
    STORED_KEYS,
    feedback_patch,
    mask_message,
    mask_table,
    mask_text,
    read_mask_mode,
    sanitize_message,
)
from tests.test_ask_answer_history_postgres import ANSWER, FA_ANSWER, SECRET, SESSION, headers

AMOUNTS = ("12,345", "67890", "8800")


def _subsets(items):
    return [set(c) for c in chain.from_iterable(combinations(items, n) for n in range(len(items) + 1))]


def test_read_mask_mode_is_none_only_when_every_stored_policy_is_still_held():
    for stored in _subsets(PRICE_SPECS):
        for current in _subsets(PRICE_SPECS):
            mode = read_mask_mode(sorted(stored), sorted(current))
            if not stored <= current:
                assert mode == "strong", (stored, current)
            elif not current:
                assert mode == "light", (stored, current)
            else:
                assert mode == "none", (stored, current)
        # Current policies unknown: never anything weaker than the strong mask.
        assert read_mask_mode(sorted(stored), None) == "strong"


def test_strong_mask_drops_charts_and_hides_amounts_but_keeps_quantities():
    masked = mask_message(sanitize_message(ANSWER), strong=True)
    assert "charts" not in masked and masked["priceMasked"] is True
    for amount in AMOUNTS:
        assert amount not in str(masked)
    assert "| 鸡排 | （已隐藏） | 120 |" in masked["content"]
    assert masked["table"]["data"][0]["产量"] == 120


def test_light_mask_hides_every_labelled_amount_and_leaves_unpriced_content_alone():
    """Property, not a snapshot: under the light mask no currency- or price-labelled
    number survives in prose, Markdown table or structured table, while content with
    no price label (quantities, a quantity chart) is returned unchanged."""
    quantity_chart = [{"type": "bar", "title": "产量", "option": {"series": [{"data": [120]}]}}]
    message = sanitize_message({
        "role": "assistant",
        "content": "销售额 ¥12,345，成本 67890 元，产量 120 KG。\n\n"
                   "| 产品 | 销售额 | 单价（元） | 产量 |\n|---|---|---|---|\n| 鸡排 | 8800 | 73.3 | 120 |",
        "charts": quantity_chart,
        "table": {"columns": ["产品", "销售额", "产量"],
                  "data": [{"产品": "鸡排", "销售额": 8800, "毛利": 4321, "产量": 120}]},
    })
    masked = mask_message(message, strong=False)
    assert masked["priceMasked"] is True
    for amount in ("12,345", "67890", "8800", "73.3", "4321"):
        assert amount not in str(masked), amount
    assert "产量 120 KG" in masked["content"]
    assert "| 鸡排 | （已隐藏） | （已隐藏） | 120 |" in masked["content"]
    assert masked["table"]["data"] == [{"产品": "鸡排", "销售额": HIDDEN_CELL, "毛利": HIDDEN_CELL, "产量": 120}]
    assert masked["charts"] == quantity_chart
    assert mask_text("产量 120 KG", strong=False) == "产量 120 KG"


def test_strong_mask_covers_row_keys_outside_columns_and_cells_past_the_header():
    table = {"columns": ["产品", "产量"], "data": [{"产品": "鸡排", "产量": 120, "销售额": 8800, "备注": "含税 99"}]}
    assert mask_table(table, strong=True)["data"] == [
        {"产品": "鸡排", "产量": 120, "销售额": HIDDEN_CELL, "备注": HIDDEN_CELL}]
    text = "| 产品 | 产量 |\n|---|---|\n| 鸡排 | 120 | 8800 | 备注 |"
    assert mask_text(text, strong=True).split("\n")[2] == "| 鸡排 | 120 | （已隐藏） | 备注 |"


def test_user_question_keeps_its_text_but_never_carries_charts_or_tables():
    raw = {"role": "user", "content": "销售额 100", "loading": True, "charts": ANSWER["charts"],
           "table": ANSWER["table"], "chartConfig": {"series": [{"data": [8800]}]}, "blocks": [{"v": 8800}]}
    question = sanitize_message(raw)
    assert question == {"role": "user", "content": "销售额 100"}
    # A row stored before this rule (or by another writer) is stripped again on read, in both modes.
    legacy = {"role": "user", "content": "销售额 100", "charts": ANSWER["charts"], "table": ANSWER["table"]}
    for strong in (True, False):
        assert mask_message(legacy, strong=strong) == {"role": "user", "content": "销售额 100"}
    with pytest.raises(ValueError):
        sanitize_message({"role": "system", "content": "x"})


def test_feedback_patch_takes_feedback_fields_only():
    masked = {**mask_message(sanitize_message(ANSWER), strong=True), "feedbackValue": -1, "feedbackTarget": "cache"}
    assert feedback_patch(masked) == {"feedbackValue": -1, "feedbackTarget": "cache"}
    assert feedback_patch({"content": "（已隐藏）", "feedbackValue": None}) == {}


def test_stored_keys_add_only_factory_answer():
    """B335-FA: the allow-list grew by exactly one structured field, nothing else."""
    before = {
        "id", "role", "content", "timestamp", "query", "origQuery", "source", "templateCode",
        "logId", "cacheToken", "feedbackTarget", "feedbackValue", "incompleteAnswer",
        "incompleteReason", "warning", "autoSourceLabel", "autoSourceUploadId", "sourceUploadId",
        "chartConfig", "charts", "blockCharts", "blocks", "table", "insights",
    }
    assert set(STORED_KEYS) - before == {"factoryAnswer"}
    assert before <= set(STORED_KEYS) and len(STORED_KEYS) == len(set(STORED_KEYS))
    assert set(FACTORY_ANSWER_KEYS) == {
        "recommendations", "facts", "metadata", "scopeKey", "status", "limitations",
        "sourceErrors", "followUps", "clarification", "clarificationHasSubjects"}


def test_factory_answer_is_kept_only_for_factory_analysis_assistant_messages():
    stored = sanitize_message({**FA_ANSWER, "factoryAnswer": {**FA_ANSWER["factoryAnswer"], "contextId": "ctx", "x": 1}})
    assert stored["factoryAnswer"] == FA_ANSWER["factoryAnswer"]  # unknown inner keys dropped
    # Any other entry (AIQuery, a forged source) cannot store it.
    for source in (None, "ai-query", "FACTORY-ANALYSIS"):
        raw = {**FA_ANSWER, "source": source} if source else {k: v for k, v in FA_ANSWER.items() if k != "source"}
        assert "factoryAnswer" not in sanitize_message(raw)
    # A question never carries one.
    assert "factoryAnswer" not in sanitize_message({**FA_ANSWER, "role": "user"})
    # Malformed / empty values are not stored.
    for value in ("text", [1], {}, {"contextId": "only-unknown"}):
        assert "factoryAnswer" not in sanitize_message({**FA_ANSWER, "factoryAnswer": value})


def test_factory_answer_over_the_size_cap_keeps_only_the_text():
    big = {**FA_ANSWER["factoryAnswer"], "limitations": ["汇" * (MAX_FACTORY_ANSWER_BYTES // 3 + 10)]}
    stored = sanitize_message({**FA_ANSWER, "factoryAnswer": big})
    assert "factoryAnswer" not in stored and stored["content"] == FA_ANSWER["content"]
    # Just under the cap (measured in UTF-8 bytes) is kept.
    base = len(json.dumps({**FA_ANSWER["factoryAnswer"], "limitations": [""]}, ensure_ascii=False).encode("utf-8"))
    fits = {**FA_ANSWER["factoryAnswer"], "limitations": ["汇" * ((MAX_FACTORY_ANSWER_BYTES - base) // 3)]}
    assert sanitize_message({**FA_ANSWER, "factoryAnswer": fits})["factoryAnswer"] == fits


def test_strong_mask_removes_the_whole_factory_answer_light_keeps_it():
    stored = sanitize_message(FA_ANSWER)
    strong = mask_message(stored, strong=True)
    assert "factoryAnswer" not in strong
    assert strong["factoryAnswerRemoved"] is True and strong["priceMasked"] is True
    for amount in ("12,345", "8800"):
        assert amount not in str(strong), amount
    # Writer held nothing and reader holds nothing: generated under no price permission, kept as is.
    light = mask_message(stored, strong=False)
    assert light["factoryAnswer"] == FA_ANSWER["factoryAnswer"] and "factoryAnswerRemoved" not in light
    # A message without one is not flagged.
    assert "factoryAnswerRemoved" not in mask_message(sanitize_message(ANSWER), strong=True)


class _Java:
    """Stand-in for httpx.AsyncClient that answers the Java permission lookup."""

    def __init__(self, outcome):
        self.outcome = outcome

    def __call__(self, *args, **kwargs):
        return self

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc):
        return False

    async def get(self, url, **kwargs):
        if isinstance(self.outcome, Exception):
            raise self.outcome
        return self.outcome


def _response(status, body, spec_header="PURCHASE"):
    return httpx.Response(status, json=body, headers={"X-Insight-Price-Spec": spec_header},
                          request=httpx.Request("GET", "http://java"))


@pytest.mark.asyncio
async def test_price_grant_separates_denied_from_unknown(monkeypatch):
    """The real lookup function, with only the HTTP client replaced."""
    monkeypatch.setenv("INTERNAL_API_SECRET", "x" * 40)
    monkeypatch.setenv("JAVA_API_BASE_URL", "http://127.0.0.1:1")
    request = SimpleNamespace(state=SimpleNamespace(
        auth_method="jwt", factory_id="HIST_TEST_1", role="factory_super_admin", user_id=19))
    ok = lambda allowed: {"success": True, "data": {"allowed": allowed}}
    cases = [
        (_response(200, ok(True)), True),
        (_response(200, ok(False)), False),
        (_response(503, {}), None),
        (_response(500, ok(True)), None),
        (httpx.ReadTimeout("slow"), None),
        (httpx.ConnectError("down"), None),
        (_response(200, {"success": True}), None),
        (_response(200, {"success": False, "data": {"allowed": False}}), None),
        (_response(200, ok("yes")), None),
        (_response(200, ok(True), spec_header="SALES_OR_FINANCE"), None),
    ]
    for outcome, expected in cases:
        monkeypatch.setattr(insight_price_visibility.httpx, "AsyncClient", _Java(outcome))
        grant = await insight_price_visibility.insight_price_grant_for_spec(request, "PURCHASE")
        assert grant is expected, (outcome, grant)
        # The boolean view other routes use still fails closed.
        allowed = await insight_price_visibility.can_view_insight_prices_for_spec(request, "PURCHASE")
        assert allowed is (expected is True)
    monkeypatch.delenv("INTERNAL_API_SECRET")
    assert await insight_price_visibility.insight_price_grant_for_spec(request, "PURCHASE") is None


def test_expired_history_pruner_is_called_from_the_startup_prune_loop():
    """Wiring: the half-hourly loop in main.py is the only caller that deletes expired rows."""
    tree = ast.parse((Path(__file__).resolve().parents[1] / "main.py").read_text(encoding="utf-8"))
    loop = next(node for node in ast.walk(tree)
                if isinstance(node, ast.AsyncFunctionDef) and node.name == "_prune_chat_sessions_forever")
    imported = {alias.asname or alias.name for node in ast.walk(loop) if isinstance(node, ast.ImportFrom)
                and node.module == "smartbi.services.ask_answer_history"
                for alias in node.names if alias.name == "prune_expired"}
    awaited = {node.value.func.id for node in ast.walk(loop)
               if isinstance(node, ast.Await) and isinstance(node.value, ast.Call)
               and isinstance(node.value.func, ast.Name)}
    assert imported and imported <= awaited


@pytest.mark.asyncio
async def test_identity_gate_rejects_anonymous_platform_and_bad_session(monkeypatch):
    async def no_pool():
        raise AssertionError("must reject before touching the database")

    async def no_lookup(_request, _spec):
        raise AssertionError("must reject before asking for price permission")

    monkeypatch.setattr(history_api, "get_pg_pool", no_pool)
    monkeypatch.setattr(insight_price_visibility, "insight_price_grant_for_spec", no_lookup)
    app = FastAPI()
    app.include_router(history_api.router)
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    put = {"seq": 1, "message": {"role": "assistant", "content": "x"}}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        anonymous = await client.get(f"/api/smartbi/ask-history/{SESSION}")
        assert anonymous.status_code in {401, 403}
        for factory in ("PLATFORM", "__platform__", "__internal__"):
            read = await client.get(f"/api/smartbi/ask-history/{SESSION}", headers=headers(factory=factory))
            assert read.status_code == 403, factory
            for message in (put["message"], {**put["message"], "priceMasked": True}):
                write = await client.put(f"/api/smartbi/ask-history/{SESSION}/messages/a-1",
                                         json={"seq": 1, "message": message}, headers=headers(factory=factory))
                assert write.status_code == 403, factory
        bad = await client.get("/api/smartbi/ask-history/x", headers=headers())
        assert bad.status_code == 400
