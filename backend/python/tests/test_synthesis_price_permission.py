"""Price permission and cache isolation through the authenticated synthesis routes."""
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.agent import synthesis_engine as engine
from smartbi.agent.factbook import FactBook
from smartbi.api import synthesis
from smartbi.services import insight_price_visibility
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_chart_insight_answer_cache import FACTORY, SECRET, headers
from tests.synthesis_tenant_fixtures import restaurant_metadata_pool


PATH = "/api/smartbi/synthesis/comprehensive"
BODY = {"question": "查看本期营收", "start_date": "2026-06-01", "end_date": "2026-06-30"}
REVENUE = 7812300
OTHER_AMOUNTS = ("48731", "62389", "71591", "81727")
POLICY_KEY = "synthetic-synthesis-policy-key"


@pytest.fixture
async def route(monkeypatch, analysis_cache):
    state = SimpleNamespace(allowed=True, available=True, policy_calls=0, blocked=False,
                            prompts=[], reply="本期总营业额为7812300元。")
    monkeypatch.setenv("JAVA_API_BASE_URL", "https://permission-fixture.invalid")
    monkeypatch.setenv("INTERNAL_API_SECRET", POLICY_KEY)

    def price_policy(request):
        assert request.url.path == "/api/internal/permissions/insight-price-view"
        assert request.headers["X-Internal-Key"] == POLICY_KEY
        assert dict(request.url.params) == {"factoryId": FACTORY, "userId": "42", "role": "finance_manager"}
        state.policy_calls += 1
        return httpx.Response(200 if state.available else 503,
                              json={"success": True, "data": {"allowed": state.allowed}})

    transport = httpx.MockTransport(price_policy)
    monkeypatch.setattr(insight_price_visibility.httpx, "AsyncClient",
                        lambda **kwargs: AsyncClient(transport=transport, **kwargs))

    async def finance_summary(pool, factory, window, **kwargs):
        assert factory == FACTORY
        return {"total_revenue": REVENUE, "bill_count": 73, "customer_count": 82,
                "avg_bill_value": int(OTHER_AMOUNTS[0]), "day_count": 30, "store_count": 1,
                "start_date": window[0].isoformat(), "end_date": window[1].isoformat(),
                "top_stores": [{"store_name": "门店甲", "revenue": REVENUE, "bill_count": 73}]}

    async def budget(*args):
        return SimpleNamespace(blocked=state.blocked, tokens_used=0, tokens_cap=1000)

    async def model(_slot, payload, **kwargs):
        state.prompts.append(payload["messages"][1]["content"])
        return {"choices": [{"message": {"content": state.reply}, "finish_reason": "stop"}],
                "usage": {"total_tokens": 5}}

    monkeypatch.setattr(synthesis, "get_pg_pool", AsyncMock(return_value=object()))
    monkeypatch.setattr("smartbi.config.get_cretas_pool", restaurant_metadata_pool)
    monkeypatch.setattr(synthesis, "_lookup_conversation_history", AsyncMock(return_value=None))
    monkeypatch.setattr(synthesis, "_write_conversation_turn", AsyncMock())
    monkeypatch.setattr(engine, "finance_summary", finance_summary)
    monkeypatch.setattr(engine, "period_comparison", AsyncMock(return_value={
        "revenue": {"available": True, "current": int(OTHER_AMOUNTS[1])},
    }))
    monkeypatch.setattr(engine.AgentBudgetTracker, "check_budget", budget)
    monkeypatch.setattr(engine.AgentBudgetTracker, "consume", budget)
    monkeypatch.setattr(engine.ComprehensiveSynthesisEngine, "_capture_distillation", AsyncMock())
    monkeypatch.setattr(engine, "call_chain", model)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(synthesis.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, state


async def analyse(client, stream, *, body=BODY, locale="zh-CN", auth=None):
    response = await client.post(
        PATH + ("-stream" if stream else ""), json=body,
        headers={**(auth if auth is not None else headers()), "Accept-Language": locale,
                 "X-SmartBI-Price-View": "true"},
    )
    assert response.status_code == 200
    if not stream:
        return response.json(), response.text
    frames = [(lines[0][7:], json.loads(lines[1][6:]))
              for frame in response.text.strip().split("\n\n") if (lines := frame.splitlines())]
    assert all(event != "error" for event, _ in frames), frames
    result = dict(frames)["done"]
    assert result["answer"] == "".join(data for event, data in frames if event == "chunk")
    assert result["charts"] == dict(frames).get("charts", [])
    return result, response.text


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_synthesis_price_grant_changes_prompt_body_charts_and_cache(route, stream):
    client, state = route
    body = {**BODY, "question": f"查看营收，金额是{OTHER_AMOUNTS[2]}元吗？",
            "page_context": f"之前的图表金额为{OTHER_AMOUNTS[3]}元。", "session_id": "fixture"}
    synthesis._lookup_conversation_history.return_value = [
        {"q": "上轮标记", "a_summary": "此前缓存的答案为71683元"},
    ]
    visible, raw = await analyse(client, stream, body=body)
    assert visible["source"] == "llm" and not visible["cacheHit"], visible
    assert str(REVENUE) in visible["answer"] and "781.2" in raw
    if not stream:
        assert "7,812,300" in visible["factbook_text"]
    assert "7,812,300" in state.prompts[0] and OTHER_AMOUNTS[3] in state.prompts[0]
    assert "上轮标记" in state.prompts[0]

    state.allowed = False
    state.reply = "请核对本期订单记录。"
    hidden, raw = await analyse(client, stream, body=body)
    assert hidden["source"] == "llm" and not hidden["cacheHit"], hidden
    for secret in (str(REVENUE), "7,812,300", "781.2", *OTHER_AMOUNTS, "71683", "上轮标记"):
        assert secret not in state.prompts[1] and secret not in raw
    assert hidden["answer"] == state.reply and hidden["charts"] == []
    assert "订单数 73 单" in state.prompts[1]
    if not stream:
        assert "订单数 73 单" in hidden["factbook_text"]
    assert hidden["cacheToken"] != visible["cacheToken"]

    for allowed, available, first in ((False, False, hidden), (True, True, visible), (False, True, hidden)):
        state.allowed, state.available = allowed, available
        cached, _ = await analyse(client, stream, body=body)
        assert cached["source"] == "cache" and cached["cacheHit"]
        for key in ("answer", "charts", "cacheToken"):
            assert cached[key] == first[key]
    assert len(state.prompts) == 2 and state.policy_calls == 5


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_synthesis_identical_facts_still_use_distinct_price_cache_entries(route, monkeypatch, stream):
    client, state = route

    async def same_factbook(self, factory_id, window, plan, *, period, store_names):
        return FactBook(finance={"bill_count": 73}, period=period)

    # The underlying non-monetary facts and the request are identical after projection.
    monkeypatch.setattr(engine.ComprehensiveSynthesisEngine, "_build_factbook", same_factbook)
    state.reply = "请检查订单记录。"
    allowed, _ = await analyse(client, stream)
    state.allowed = False
    state.reply = "请核对订单统计。"
    denied, _ = await analyse(client, stream)
    assert allowed["source"] == denied["source"] == "llm"
    assert allowed["cacheToken"] != denied["cacheToken"]
    assert (await analyse(client, stream))[0]["cacheToken"] == denied["cacheToken"]
    state.allowed = True
    assert (await analyse(client, stream))[0]["cacheToken"] == allowed["cacheToken"]
    assert len(state.prompts) == 2 and state.policy_calls == 4


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize(("locale", "unsafe", "amount", "safe_count"), [
    ("zh-CN", "总营业额达到九万八千元。", "九万八千", "订单数 73"),
    ("en-US", "Revenue was nine hundred dollars.", "nine hundred", "Orders 73"),
    ("it-IT", "Il fatturato era di novemila euro.", "novemila", "Ordini 73"),
    ("it-IT", "Il totale indicato è €due.", "€due", "Ordini 73"),
    ("it-IT", "Il totale indicato è €sei al kg.", "€sei al kg", "Ordini 73"),
    ("it-IT", "Il totale indicato è $twenty.", "$twenty", "Ordini 73"),
    ("it-IT", "Il totale indicato è £tre.", "£tre", "Ordini 73"),
    ("it-IT", "Il totale indicato è ¥cinquecento.", "¥cinquecento", "Ordini 73"),
    ("it-IT", "Il totale indicato è due€.", "due€", "Ordini 73"),
    ("it-IT", "Il totale indicato è venti €.", "venti €", "Ordini 73"),
    ("it-IT", "Il totale indicato è € due.", "€ due", "Ordini 73"),
    ("it-IT", "Il totale indicato è EUR€due.", "EUR€due", "Ordini 73"),
    ("it-IT", "Il totale indicato è ₹tre.", "₹tre", "Ordini 73"),
    ("it-IT", "Il totale indicato è sei₩.", "sei₩", "Ordini 73"),
    ("it-IT", "Il totale indicato è ₿cinquecento.", "₿cinquecento", "Ordini 73"),
])
async def test_synthesis_price_narrative_cannot_stream_or_cache(route, stream, locale, unsafe, amount, safe_count):
    client, state = route
    state.available = False
    state.reply = unsafe
    for _ in range(2):
        result, raw = await analyse(client, stream, locale=locale)
        assert result["source"] == "deterministic_fallback"
        assert safe_count in result["answer"] and result["charts"] == []
        assert amount not in raw and str(REVENUE) not in raw and "7,812,300" not in raw
        assert not result["cacheHit"] and not result.get("cacheToken")
        if not stream:
            assert "订单数 73 单" in result["factbook_text"]
    assert len(state.prompts) == 2 and state.policy_calls == 2


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_synthesis_missing_actor_cannot_receive_prices_from_budget_fallback(route, stream):
    client, state = route
    state.blocked = True
    result, raw = await analyse(client, stream, auth={
        "X-Internal-Secret": POLICY_KEY, "X-Factory-Id": FACTORY, "X-User-Role": "finance_manager",
    })
    assert result["source"] == "deterministic_fallback" and "订单数 73" in result["answer"]
    assert "7,812,300" not in raw and result["charts"] == []
    assert not state.prompts and state.policy_calls == 0
