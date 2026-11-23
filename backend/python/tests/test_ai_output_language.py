"""Replay the bilingual gateway contract through JWT-authenticated SmartBI routes."""
import json
import os
import re
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from common.ai_output_language import valid_output
from smartbi.api import chart_insight, chat
from smartbi.services.insights import chart_insight_service
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_chart_insight_answer_cache import PATH, SECRET, headers, payload


LOCALES = ("zh-CN", "en-US", "it-IT")
FACTORY = "FOOD_0000_001"
ANSWERS = {
    "zh-CN": (
        "这批投入了6300 kg。", "这批产出了3087 kg。", "第一张表的成品出成率是49.0%。",
        "从2026-11-16到2026-11-17，产量减少51.0%。",
        "产品 · BCP2026100003占总量的73.0%。",
    ),
    "en-US": (
        "The input for this batch was 6300 kg.", "The output for this batch was 3087 kg.",
        "The production yield was 49.0%.",
        "From 2026-11-16 to 2026-11-17, the quantity decreased by 51.0%.",
        "Product · BCP2026100003 accounted for 73.0% of the total quantity.",
    ),
    "it-IT": (
        "Il peso in ingresso per il lotto è di 6300 kg.", "Il peso in uscita per il lotto è di 3087 kg.",
        "La resa di produzione è del 49,0%.",
        "Dal 2026-11-16 al 2026-11-17, la quantità è diminuita del 51,0%.",
        "Il prodotto · BCP2026100003 rappresenta il 73,0% della quantità totale.",
    ),
}


def _events(response):
    assert response.status_code == 200, response.text
    return {event.removeprefix("event: "): json.loads(data.removeprefix("data: "))
            for frame in response.text.strip().split("\n\n")
            for event, data in [frame.splitlines()]}


@pytest.fixture
async def entry(monkeypatch, analysis_cache):
    from common import llm_router

    async def configured_price_grant(request):
        return request.state.role == "finance_manager"

    monkeypatch.setattr(chart_insight, "can_view_insight_prices", configured_price_grant)
    monkeypatch.setattr(chat, "can_view_insight_prices", configured_price_grant)
    monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)
    budget = SimpleNamespace(check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)), consume=AsyncMock())
    captured = AsyncMock()
    monkeypatch.setattr(chart_insight_service, "persist_distillation_sample", captured)
    monkeypatch.setattr(chat, "_capture_qa_distillation", AsyncMock())
    monkeypatch.setattr(chat, "_v2_writeback_bg", lambda *args, **kwargs: None)
    calls = []

    async def chart_model(_slot, request):
        prompt, data = (message["content"] for message in request["messages"])
        locale = next(locale for locale in LOCALES if f"({locale})" in prompt)
        assert "工序 =" in prompt
        chart_num = 3 if "X轴维度: time" in data else 4
        calls.append((locale, chart_num))
        finding = ANSWERS[locale][chart_num]
        return {"choices": [{"finish_reason": "stop", "message": {"content": json.dumps({"finding": finding, "claims": []})}}]}

    async def chat_stream(self, user, system, *, completion, **kwargs):
        locale = next((locale for locale in LOCALES if f"({locale})" in (system or "")), "zh-CN")
        assert locale == "zh-CN" or "出成率 =" in system
        if locale == "it-IT":
            assert "投入 = quantità in ingresso" in system
            assert "产出 = quantità prodotta" in system
        question_num = ("投入", "产出", "出成率").index(user.split("？", 1)[0])
        calls.append((locale, question_num))
        yield ANSWERS[locale][question_num]
        completion.completed = True

    monkeypatch.setattr(llm_router, "call_chain", chart_model)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", chat_stream)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    app.include_router(chat.router, prefix="/api/chat")
    monkeypatch.setattr(chart_insight, "_service",
                        chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget))
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, calls, captured, budget


async def test_five_questions_and_charts_share_data_but_never_share_a_language_entry(entry, monkeypatch):
    client, calls, _, budget = entry
    artifact = {}
    fixtures = [
        payload(factory_id=FACTORY, chart_type="LINE", x_dim="time",
                series_values=[6300, 3087], series_labels=["2026-11-16", "2026-11-17"]),
        payload(factory_id=FACTORY, series_values=[730, 270],
                series_labels=["BCP2026100003", "BCP2026100004"]),
    ]
    for locale in LOCALES:
        auth = {**headers(FACTORY), "Accept-Language": locale}
        artifact[locale] = []
        for index in (3, 4, 0, 1, 2):
            before = len(calls)
            for refresh in range(4):
                if index < 3:
                    message = ("投入", "产出", "出成率")[index] + "？原表：投入 6300 kg，产出 3087 kg，出成率 49.0%。"
                    response = await client.post("/api/chat/general-analysis-stream", headers=auth, json={
                        "message": message, "allow_tenant_data_fallback": False,
                    })
                    events = _events(response)
                    assert "done" in events, events
                    result = events["done"]
                    assert events["chunk"] == result["answer"]
                    text = result["answer"]
                else:
                    response = await client.post(PATH, headers=auth, json=fixtures[index - 3])
                    assert response.status_code == 200
                    result = response.json()["data"]
                    assert result is not None and result["source"] == "llm", response.text
                    text = result["finding"]
                assert text == ANSWERS[locale][index]
                assert result["cacheHit"] is bool(refresh)
                assert len(calls) - before == 1
            artifact[locale].append({"case": index, "text": text, "first_model_calls": 1, "three_refresh_model_calls": 0})

    # Rebuild the service instance and use a fresh Redis client through the route.
    monkeypatch.setattr(chart_insight, "_service",
                        chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget))
    for locale in LOCALES:
        response = await client.post(PATH, json=fixtures[0], headers={**headers(FACTORY), "Accept-Language": locale})
        assert response.json()["data"]["cacheHit"]
        assert response.json()["data"]["finding"] == ANSWERS[locale][3]
    denied = await client.post(PATH, json=fixtures[0], headers={**headers("LIUSHANMEN"), "Accept-Language": "it-IT"})
    assert denied.status_code == 403 and denied.json()["code"] == "FACTORY_MISMATCH"
    assert len(calls) == 15
    print(json.dumps({"samples": artifact, "provider_calls": len(calls), "cross_factory_status": denied.status_code},
                     ensure_ascii=False))
    output = os.getenv("SMARTBI_I18N_SAMPLE_JSON")
    if output:
        Path(output).write_text(json.dumps(artifact, ensure_ascii=False, indent=2), encoding="utf-8")


async def test_chart_feedback_cannot_invalidate_a_different_language(entry):
    client, calls, _, _ = entry
    fixture = payload(factory_id=FACTORY, series_values=[730, 270], series_labels=["BCP2026100003", "BCP2026100004"])
    auth = {locale: {**headers(FACTORY), "Accept-Language": locale} for locale in LOCALES}
    answers = {locale: (await client.post(PATH, json=fixture, headers=auth[locale])).json()["data"] for locale in LOCALES}
    english = answers["en-US"]
    vote = {"input_hash": english["input_hash"], "cache_token": english["cacheToken"],
            "vote": "down", "factory_id": FACTORY}
    feedback = "/api/smartbi/insight/feedback"
    wrong = await client.post(feedback, headers=auth["it-IT"], json=vote)
    assert wrong.json()["code"] == "ROW_NOT_FOUND"
    right = await client.post(feedback, headers=auth["en-US"], json=vote)
    assert right.json()["data"]["invalidated"]
    for locale in LOCALES:
        answer = (await client.post(PATH, json=fixture, headers=auth[locale])).json()["data"]
        assert answer["finding"] == answers[locale]["finding"]
        assert answer["cacheHit"] is (locale != "en-US")
    assert len(calls) == 4


@pytest.mark.parametrize(("locale", "text"), [
    ("en-US", "P1 makes up 73.0% of the total. P1 is valued at 730 pounds."),
    ("it-IT", "La quota di P1 è del 73,0%. P1 vale 730 dollari."),
])
async def test_foreign_currency_does_not_bypass_price_visibility(entry, monkeypatch, locale, text):
    from common import llm_router

    client, _, _, _ = entry
    monkeypatch.setattr(llm_router, "call_chain", AsyncMock(return_value={
        "choices": [{"finish_reason": "stop", "message": {"content": json.dumps({"finding": text})}}]
    }))
    fixture = payload(factory_id=FACTORY, series_values=[730, 270], series_labels=["P1", "P2"])
    visible = await client.post(PATH, json=fixture, headers={**headers(FACTORY), "Accept-Language": locale})
    assert visible.json()["data"]["source"] == "llm"
    hidden = await client.post(PATH, json=fixture,
                               headers={**headers(FACTORY, role="warehouse_worker"), "Accept-Language": locale})
    restricted = hidden.json()["data"]
    assert restricted["source"] == "rules" and not restricted.get("cacheToken")
    assert text not in restricted["finding"] and "730" not in restricted["finding"]
    assert valid_output(restricted["finding"], locale)


async def test_italian_chart_retries_incomplete_provider_output_before_caching(entry, monkeypatch):
    from common import llm_router

    client, _, _, _ = entry
    model = AsyncMock(side_effect=[
        {"choices": [{"finish_reason": reason, "message": {"content": json.dumps({"finding": ANSWERS["it-IT"][4]})}}]}
        for reason in ("length", "stop")
    ])
    monkeypatch.setattr(llm_router, "call_chain", model)
    fixture = payload(factory_id=FACTORY, series_values=[730, 270], series_labels=["BCP2026100003", "BCP2026100004"])
    auth = {**headers(FACTORY), "Accept-Language": "it-IT"}
    partial = (await client.post(PATH, json=fixture, headers=auth)).json()["data"]
    assert partial["source"] == "rules" and not partial.get("cacheToken")
    complete = (await client.post(PATH, json=fixture, headers=auth)).json()["data"]
    assert complete["source"] == "llm" and not complete["cacheHit"] and complete["cacheToken"]
    cached = (await client.post(PATH, json=fixture, headers=auth)).json()["data"]
    assert cached["cacheHit"] and cached["finding"] == complete["finding"]
    assert model.await_count == 2


async def test_wrong_language_chat_is_neither_emitted_nor_cached(entry, monkeypatch):
    client, calls, _, _ = entry

    async def wrong_stream(self, *args, completion, **kwargs):
        calls.append("invalid")
        yield "这批投入了6300公斤。"
        completion.completed = True

    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", wrong_stream)
    auth = {**headers(FACTORY), "Accept-Language": "it-IT"}
    for _ in range(2):
        result = await client.post("/api/chat/general-analysis-stream", headers=auth, json={
            "message": "这批投入多少？已知投入6300公斤。", "allow_tenant_data_fallback": False,
        })
        events = _events(result)
        assert "error" in events and "chunk" not in events and "done" not in events
        assert "6300" not in result.text
    assert calls == ["invalid", "invalid"]
    chat._capture_qa_distillation.assert_not_awaited()


@pytest.mark.parametrize(("locale", "valid", "invented", "wrong_terminology"), [
    ("en-US", "On 2026-11-17 the share of BCP2026100003 was 73.0%.", "The total was 991,234 kg.",
     "The share was 73.0%. Check the ordine di lavoro."),
    ("it-IT", "Il 2026-11-17 la quota di BCP2026100003 è del 73,0%.", "Il totale è di 991.234 kg.",
     "Il totale è del 73,0%. Verifica l'ordine di lavoro."),
])
def test_foreign_numbers_still_require_evidence(locale, valid, invented, wrong_terminology):
    context = chart_insight_service.ChartInsightContext(
        "BAR", "product", "quantity", "sum", "factory", "rank", "finance_visible", FACTORY,
        [730, 270], ["BCP2026100003", "BCP2026100004"], locale=locale,
    )
    assert chart_insight_service._validate_claims({"finding": valid}, context)
    assert not chart_insight_service._validate_claims({"finding": valid + " " + invented}, context)
    assert not valid_output(wrong_terminology, locale)
    assert not valid_output("Il totale è del 73,0%。请检查实际产量与工序记录。", locale)
def test_java_disallowed_aliases_match_python_glossary():
    backend = Path(__file__).resolve().parents[2]
    java = (backend / "java/cretas-api/src/main/java/com/cretas/aims/i18n/AiOutputLanguage.java").read_text(encoding="utf-8")
    glossary = json.loads((backend / "python/common/ai_output_glossary.json").read_text(encoding="utf-8"))
    expected = {}
    for term in glossary.values():
        for locale, aliases in term.get("disallowed", {}).items():
            expected.setdefault(locale, set()).update(aliases)
    declaration = java.split("DISALLOWED_TERMS = Map.of(", 1)[1].split(");", 1)[0]
    actual = {
        locale: set(re.findall(r'"([^"]+)"', aliases))
        for locale, aliases in re.findall(r'"([^"]+)",\s*Set\.of\(([^)]+)\)', declaration)
    }
    assert actual == expected
