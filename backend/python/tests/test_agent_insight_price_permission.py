"""Price tiers on the authenticated Agent JSON and SSE routes with the shared Redis fixture."""

import json
from contextlib import asynccontextmanager
from types import SimpleNamespace

import jwt
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.agent import api, orchestrator
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401


BASE = "/api/smartbi/insights/custom"
JWT_SECRET = "synthetic-insight-signing-secret"
INTERNAL_SECRET = "synthetic-insight-internal-secret"
HEADERS = {
    "X-Internal-Secret": INTERNAL_SECRET,
    "X-Factory-Id": "PRICE-TEST",
    "X-User-Role": "viewer",
    "X-User-Id": "42",
}
PARAMS = {"start_date": "2026-11-01", "end_date": "2026-11-03", "question": "请分析订单表现"}
REVENUE = 98765.43
PRICE_REPLY = "本期营业额为人民币 98,765.43 元。"
SAFE_REPLY = "建议核对营业高峰的订单变化。"


@pytest.fixture
async def dashboard(monkeypatch, analysis_cache):
    monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL_SECRET)
    monkeypatch.setattr(api, "get_settings", lambda: SimpleNamespace(
        llm_base_url="http://fixture.invalid", llm_api_key="fixture", llm_insight_model="fixture",
    ))
    state = SimpleNamespace(prompts=[], captures=[], results=[], unranked=False, finance={
        "total_revenue": REVENUE, "bill_count": 37, "store_count": 2, "day_count": 3,
        "avg_bill_value": 2669.34, "avg_per_capita": 123.45, "total_cost": 75001.86,
        "top_stores": [{"store_name": "示例门店", "bill_count": 24, "revenue": 78765.43}],
    })

    async def pool():
        return object()

    async def tenant_row(sql, factory_id):
        assert sql == "SELECT type FROM factories WHERE id = $1"
        return {"type": "FACTORY" if factory_id in {"F006", "LIUSHANMEN"} else "RESTAURANT"}

    @asynccontextmanager
    async def acquire_metadata():
        yield SimpleNamespace(fetchrow=tenant_row)

    async def cretas_pool():
        return SimpleNamespace(acquire=acquire_metadata)

    async def finance_summary(*_args, **_kwargs):
        return state.finance

    async def top_products(*_args, **_kwargs):
        return {"items": [] if state.unranked else [
            {"product_name": "示例商品", "revenue": 66823.79, "quantity": 19},
        ]}

    async def discount_breakdown(*_args, **_kwargs):
        return {"items": [] if state.unranked else [{"discount_name": "示例优惠", "total_amount": 2291.55}]}

    def reply(payload):
        state.prompts.append(payload["messages"])
        return state.results.pop(0)

    async def llm(_slot, payload, **_kwargs):
        answer = reply(payload)
        return {"choices": [{"message": {"content": answer}, "finish_reason": "stop"}],
                "usage": {"total_tokens": 12}}

    async def llm_stream(_slot, payload, **_kwargs):
        answer = reply(payload)
        # Split even the amount itself across provider deltas.
        for char in answer:
            yield {"type": "delta", "text": char}
        yield {"type": "usage", "tokens": 12}
        yield {"type": "complete"}

    async def budget(*_args):
        return SimpleNamespace(tokens_used=12, tokens_cap=1000, blocked=False)

    async def capture(*args, **_kwargs):
        state.captures.append(args)

    monkeypatch.setattr(api, "get_pg_pool", pool)
    monkeypatch.setattr(api, "get_cretas_pool", cretas_pool)
    monkeypatch.setattr(orchestrator, "finance_summary", finance_summary)
    monkeypatch.setattr(orchestrator, "top_products", top_products)
    monkeypatch.setattr(orchestrator, "discount_breakdown", discount_breakdown)
    monkeypatch.setattr(orchestrator, "call_chain", llm)
    monkeypatch.setattr(orchestrator, "call_chain_stream", llm_stream)
    monkeypatch.setattr(orchestrator.AgentBudgetTracker, "check_budget", budget)
    monkeypatch.setattr(orchestrator.AgentBudgetTracker, "consume", budget)
    monkeypatch.setattr(orchestrator, "_capture_insight_distillation", capture)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=JWT_SECRET)
    app.include_router(api.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://fixture") as client:
        yield client, state


async def ask(client, stream, visible=None, *, headers=HEADERS, question=PARAMS["question"], dates=PARAMS):
    forwarded = dict(headers)
    if visible is not None:
        forwarded[api.PRICE_VIEW_HEADER] = str(visible).lower()
    params = {key: dates[key] for key in ("start_date", "end_date")}
    if question is not None:
        params["question"] = question
    response = await client.get(BASE + ("/stream" if stream else ""), headers=forwarded, params=params)
    assert response.status_code == 200, response.text
    if not stream:
        body = response.json()
        return response, body["answer"], body["data_summary"]["finance"], body
    events = [json.loads(line[6:]) for line in response.text.splitlines() if line.startswith("data: ")]
    meta = next(event for event in events if event["type"] == "meta")
    done = next(event for event in events if event["type"] == "done")
    assert [event for event in events if event["type"] == "error"] == []
    answer = "".join(event["text"] for event in events if event["type"] == "delta")
    return response, answer, meta["data_summary_compact"]["finance"], done


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_custom_insight_coverage_qualifies_or_drops_unverified_days(dashboard, stream):
    client, state = dashboard
    state.finance.update(total_revenue=4503.34, bill_count=27)
    state.results.append(
        "这 3 天总共做了 4,503.34 元销售额。所选区间共 25 天，仅 3 天有销售数据。"
        "这 25 天应按覆盖情况解读。这 8 天订单持续增长。建议核对订单。"
    )
    headers = {**HEADERS, "X-Factory-Id": "F006"}
    dates = {"start_date": "2026-11-03", "end_date": "2026-11-27"}
    _, answer, _, result = await ask(client, stream, True, headers=headers, dates=dates)
    assert "有销售数据的 3 天总共做了 4,503.34 元" in answer
    assert "所选区间的 25 天应按覆盖情况解读" in answer
    assert "仅 3 天有销售数据" in answer and "建议核对订单" in answer
    assert all(wrong not in answer for wrong in ("这 3 天", "这 8 天", "订单持续增长"))
    user_prompt = state.prompts[0][1]["content"]
    assert "区间天数 25 天" in user_prompt and "有销售数据天数 3 天" in user_prompt
    assert "明确写是区间天数还是有销售数据的天数" in user_prompt
    _, cached, _, warm = await ask(client, not stream, True, headers=headers, dates=dates)
    assert cached == answer and warm["cacheHit"] and warm["cacheToken"] == result["cacheToken"]


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("model_markdown", [False, True], ids=["plain", "markdown"])
async def test_custom_insight_plain_text_outlet(dashboard, stream, model_markdown):
    client, state = dashboard
    plain = "核心结论：销售额为 4,503.34 元。\n请复核订单。\n确认后更新。"
    state.results.append(
        "## **核心结论：**销售额为 4,503.34 元。\n- **请复核订单。**\n1. 确认后更新。"
        if model_markdown else plain
    )
    _, answer, _, _ = await ask(client, stream, True)
    assert answer == plain


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_custom_insight_no_sales_for_food_factory(dashboard, stream):
    client, state = dashboard
    state.finance.update(day_count=0, store_count=0, bill_count=0, total_revenue=0, top_stores=[])
    state.unranked = True
    _, answer, finance, _ = await ask(client, stream, True, question=None,
                                      headers={**HEADERS, "X-Factory-Id": "LIUSHANMEN"})
    assert answer == "所选区间共 3 天，该区间无销售数据。"
    assert "store_count" not in finance and "stores" not in finance
    assert not state.prompts and not state.captures


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("restaurant", [False, True], ids=["factory", "restaurant"])
async def test_custom_insight_uses_persisted_tenant_profile(dashboard, stream, restaurant):
    client, state = dashboard
    state.results.append("共有 2 家门店和 3 个营业日。建议核对有记录的订单。")
    factory_id = "MOCK_REST" if restaurant else "LIUSHANMEN"
    _, answer, _, _ = await ask(client, stream, True, question=None,
                                headers={**HEADERS, "X-Factory-Id": factory_id})
    prompt = "\n".join(message["content"] for message in state.prompts[0])
    assert "建议核对有记录的订单" in answer
    if restaurant:
        assert "2 家门店" in answer and "3 个营业日" in answer
        assert "门店表现" in prompt and "营业日" in prompt
    else:
        assert all(term not in answer + prompt for term in ("门店", "营业日"))
        assert "食品加工厂" in prompt


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_executive_price_visible_retains_sales_amounts(dashboard, stream):
    client, state = dashboard
    state.results.append(PRICE_REPLY)
    response, answer, finance, result = await ask(client, stream, True)
    assert response.headers[api.PRICE_VIEW_HEADER] == "true"
    assert answer == PRICE_REPLY and finance["revenue" if stream else "total_revenue"] == REVENUE
    assert result["cacheHit"] is False and result["cacheToken"]
    user_prompt = state.prompts[0][1]["content"]
    for amount in ("98,765.43", "2,669.34", "78,765.43", "66,823.79", "2,291.55"):
        assert amount in user_prompt
    assert "75001.86" not in response.text


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_executive_price_hidden_omits_amounts_from_prompt_meta_and_body(dashboard, stream):
    client, state = dashboard
    state.results.append(SAFE_REPLY)
    response, answer, finance, result = await ask(client, stream, False, question="营业额是否有 888888 元？")
    assert response.headers[api.PRICE_VIEW_HEADER] == "false"
    assert answer == SAFE_REPLY and result["cacheToken"]
    assert finance == ({"bills": 37, "stores": 2} if stream else {
        "bill_count": 37, "store_count": 2, "day_count": 3,
    })
    assert len(state.prompts) == 1
    prompt = "\n".join(message["content"] for message in state.prompts[0])
    assert "订单数：37" in prompt
    for forbidden in ("¥", "98,765.43", "2,669.34", "78,765.43", "66,823.79", "2,291.55", "888888", "示例门店"):
        assert forbidden not in prompt
    assert "888888" not in response.text
    assert state.finance["total_revenue"] == REVENUE and state.captures == []


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("unsafe", [PRICE_REPLY, "总额为九万八千元。", "结果是９８７６５。"])
async def test_executive_price_hidden_rejects_unverified_amounts_before_streaming_or_caching(dashboard, stream, unsafe):
    client, state = dashboard
    state.results[:] = [unsafe, unsafe, SAFE_REPLY]
    for _ in range(2):
        response, answer, _, result = await ask(client, stream, False)
        assert unsafe not in response.text
        assert "本期订单37单" in answer
        assert result["cacheHit"] is False and not result.get("cacheToken")
        assert (result.get("degraded") is True if stream else result["source"] == "degraded")
    _, answer, _, cold = await ask(client, stream, False)
    _, hit_answer, _, warm = await ask(client, not stream, False)
    assert answer == hit_answer == SAFE_REPLY and len(state.prompts) == 3
    assert cold["cacheToken"] == warm["cacheToken"] and warm["cacheHit"] is True
    assert state.captures == []


async def test_executive_price_cache_tracks_grant_and_revocation_for_the_same_role(dashboard):
    client, state = dashboard
    state.results[:] = [SAFE_REPLY, PRICE_REPLY]
    _, hidden_answer, _, hidden = await ask(client, False, False)
    _, visible_answer, _, granted = await ask(client, True, True)
    _, warm_visible, _, visible_hit = await ask(client, False, True)
    _, warm_hidden, _, hidden_hit = await ask(client, True, False)

    assert hidden_answer == warm_hidden == SAFE_REPLY
    assert visible_answer == warm_visible == PRICE_REPLY
    assert not hidden["cacheHit"] and not granted["cacheHit"]
    assert visible_hit["cacheHit"] and hidden_hit["cacheHit"]
    assert hidden["cacheToken"] == hidden_hit["cacheToken"]
    assert granted["cacheToken"] == visible_hit["cacheToken"]
    assert hidden["cacheToken"] != granted["cacheToken"] and len(state.prompts) == 2


@pytest.mark.parametrize("visible_first", [True, False], ids=["priced-first", "restricted-first"])
@pytest.mark.parametrize("locale,priced,safe,notice", [
    ("zh-CN", PRICE_REPLY, SAFE_REPLY, "当前权限下不显示金额"),
    ("en-US", "Revenue was CNY 98,765.43.", "Check the order records.",
     "Amounts are not shown with your current permissions"),
    ("it-IT", "Il fatturato è di 98.765,43 euro.", "Verifica gli ordini del periodo.",
     "Gli importi non sono visibili con le autorizzazioni attuali"),
])
async def test_custom_sse_checks_cached_body_and_separates_price_tiers(
    dashboard, monkeypatch, visible_first, locale, priced, safe, notice,
):
    from common import smartbi_analysis_cache as storage

    client, state = dashboard
    headers = {**HEADERS, "X-Factory-Id": "F006", "Accept-Language": locale}
    original_key = api._cache_key
    keys = {}

    def capture_key(scope, price_visible, *args):
        key = original_key(scope, price_visible, *args)
        keys[price_visible] = key
        return key

    monkeypatch.setattr(api, "_cache_key", capture_key)
    state.results[:] = [priced, safe] if visible_first else [safe, priced]
    tokens = {}
    for hit in (False, True):
        for visible in (visible_first, not visible_first):
            response, answer, finance, done = await ask(client, True, visible, headers=headers)
            assert response.headers[api.PRICE_VIEW_HEADER] == str(visible).lower()
            assert answer == (priced if visible else safe) and done["cacheHit"] is hit
            assert finance == ({"bills": 37, "revenue": REVENUE} if visible else {"bills": 37})
            if hit:
                assert done["cacheToken"] == tokens[visible]
            else:
                tokens[visible] = done["cacheToken"]
    assert tokens[True] != tokens[False] and len(state.prompts) == 2

    # Replay a legacy/corrupted restricted cache entry at the real endpoint.
    key = keys[False]
    assert await storage.invalidate(key.scope, tokens[False])
    async with storage.analysis_result(key) as cached:
        await cached.store({"answer": priced, "chart": {"amount": REVENUE},
                            "detail": {"cost": 75001.86, "margin": 23.16}})
    response, answer, finance, done = await ask(client, True, False, headers=headers)
    assert priced not in answer and notice in answer
    assert finance == {"bills": 37} and done["degraded"]
    assert not done["cacheHit"] and "cacheToken" not in done
    assert all(value not in response.text for value in ("98765.43", "75001.86", "23.16", '"chart"', '"detail"'))

    _, answer, _, hit = await ask(client, True, True, headers=headers)
    assert answer == priced and hit["cacheToken"] == tokens[True]
    state.results.append(safe)
    _, answer, _, refreshed = await ask(client, True, False, headers=headers)
    assert answer == safe and not refreshed["cacheHit"] and len(state.prompts) == 3


@pytest.mark.parametrize("locale,first,changed", [
    ("zh-CN", "建议按商品复核订单。", "建议按日期复核订单。"),
    ("en-US", "Check order activity by product.", "Check order activity by date."),
    ("it-IT", "Controlla gli ordini per prodotto.", "Controlla gli ordini per data."),
])
async def test_f006_custom_cache_reuses_the_same_data_and_refreshes_on_change(
    dashboard, analysis_cache, locale, first, changed,
):
    from common import smartbi_analysis_cache as storage
    from tests.analysis_cache_fixtures import MemoryCache

    client, state = dashboard
    headers = {**HEADERS, "X-Factory-Id": "F006", "Accept-Language": locale}
    state.results[:] = [first, changed]
    _, answer, _, cold = await ask(client, False, False, headers=headers)
    _, warm_answer, _, warm = await ask(client, True, False, headers=headers)
    assert answer == warm_answer == first
    assert not cold["cacheHit"] and warm["cacheHit"]
    assert cold["cacheToken"] == warm["cacheToken"] and len(state.prompts) == 1
    if not isinstance(analysis_cache, MemoryCache):
        assert await analysis_cache.ttl(storage._VALUES) == -1
    state.finance["bill_count"] += 1
    _, updated, _, fresh = await ask(client, False, False, headers=headers)
    assert updated == changed and not fresh["cacheHit"]
    assert fresh["cacheToken"] != warm["cacheToken"] and len(state.prompts) == 2


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize(("locale", "amount", "rule", "safe"), [
    ("en-US", "Revenue rose to 12,345", "Orders: 37", "Check the order activity at each store."),
    ("en-US", "The revenue reached CNY 12,345.67.", "Orders: 37", "Check the order activity at each store."),
    ("en-US", "The revenue reached 12,345.67 yuan.", "Orders: 37", "Check the order activity at each store."),
    ("en-US", "The revenue reached twelve thousand yuan.", "Orders: 37", "Check the order activity at each store."),
    ("it-IT", "I ricavi sono saliti a € 12.345,67.", "Ordini: 37", "Controlla gli ordini nei negozi."),
    ("it-IT", "Il fatturato è di 12.345,67 EUR.", "Ordini: 37", "Controlla gli ordini nei negozi."),
    ("it-IT", "Il fatturato è di 12.345,67 euro.", "Ordini: 37", "Controlla gli ordini nei negozi."),
    ("it-IT", "Il fatturato è di dodicimila euro.", "Ordini: 37", "Controlla gli ordini nei negozi."),
    ("it-IT", "Il saldo è di un euro.", "Ordini: 37", "Controlla gli ordini nei negozi."),
    ("it-IT", "Il saldo è di duecento euro.", "Ordini: 37", "Controlla gli ordini nei negozi."),
])
async def test_foreign_agent_amount_is_rejected_and_retried(dashboard, stream, locale, amount, rule, safe):
    client, state = dashboard
    headers = {**HEADERS, "Accept-Language": locale}
    state.results[:] = [amount, amount, safe]
    for _ in range(2):
        response, answer, finance, result = await ask(client, stream, False, headers=headers)
        assert amount not in response.text and rule in answer
        assert not result["cacheHit"] and not result.get("cacheToken")
        assert "revenue" not in str(finance)
    _, answer, _, cold = await ask(client, stream, False, headers=headers)
    _, warm_answer, _, warm = await ask(client, not stream, False, headers=headers)
    assert answer == warm_answer == safe and warm["cacheHit"] and not cold["cacheHit"]
    assert len(state.prompts) == 3
    for system, user in state.prompts:
        assert f"({locale})" in system["content"] and "98,765.43" not in user["content"]


async def test_agent_cache_separates_locale_and_price_with_identical_projected_data(dashboard):
    client, state = dashboard
    state.finance = {"bill_count": 37, "store_count": 2, "day_count": 3}
    # Keep both projections identical so only the explicit price tier can split the keys.
    state.unranked = True
    cases = [
        ("en-US", False, "Check the order activity at each store."),
        ("it-IT", False, "Controlla gli ordini nei negozi."),
        ("en-US", True, "Review the staffing at each store."),
        ("it-IT", True, "Controlla la copertura dei turni nei negozi."),
    ]
    state.results[:] = [answer for _, _, answer in cases]
    tokens = {}
    for stream in (False, True):
        for locale, visible, expected in cases:
            _, answer, _, result = await ask(client, stream, visible,
                                             headers={**HEADERS, "Accept-Language": locale})
            assert answer == expected and result["cacheHit"] is stream
            if stream:
                assert result["cacheToken"] == tokens[locale, visible]
            else:
                tokens[locale, visible] = result["cacheToken"]
    assert len(state.prompts) == len(cases)


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_executive_jwt_and_unattributed_internal_requests_cannot_self_grant(dashboard, stream):
    client, state = dashboard
    token = jwt.encode({"factoryId": "PRICE-TEST", "role": "finance_manager", "userId": 42},
                       JWT_SECRET, algorithm="HS256")
    forged = {"Authorization": f"Bearer {token}", "X-User-Role": "factory_super_admin",
              "X-User-Id": "42", "X-Internal-Secret": "incorrect-secret"}
    missing_user = {key: value for key, value in HEADERS.items() if key != "X-User-Id"}
    for headers in (forged, missing_user):
        state.results.append(SAFE_REPLY)
        response, answer, finance, _ = await ask(client, stream, True, headers=headers)
        assert response.headers[api.PRICE_VIEW_HEADER] == "false"
        assert answer == SAFE_REPLY and "revenue" not in str(finance)
    assert len(state.prompts) == 2


async def test_sse_capture_records_the_account_and_model_that_streamed(dashboard, monkeypatch):
    """2026-11-29: the streamed answer's corpus row names the account/model the router
    accepted (not "router:INSIGHTS"), so the training export can keep Claude rows out."""
    from common import llm_router

    client, state = dashboard
    kwargs_seen = []

    async def capture(*args, **kwargs):
        kwargs_seen.append(kwargs)
    monkeypatch.setattr(orchestrator, "_capture_insight_distillation", capture)

    async def claude_stream(_slot, payload, **_kwargs):
        state.prompts.append(payload["messages"])
        llm_router._note_served("anthropic", "claude-haiku-5-5")   # what the router does on first delta
        yield {"type": "delta", "text": SAFE_REPLY}
        yield {"type": "usage", "tokens": 12}
        yield {"type": "complete"}
    monkeypatch.setattr(orchestrator, "call_chain_stream", claude_stream)

    _response, answer, _finance, _done = await ask(client, True, True)
    assert answer == SAFE_REPLY
    assert [k.get("teacher_model") for k in kwargs_seen] == ["anthropic/claude-haiku-5-5"]
