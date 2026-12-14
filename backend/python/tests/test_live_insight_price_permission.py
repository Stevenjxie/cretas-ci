"""Price projection through signed chart and general-analysis routes with Redis."""
import json
from contextlib import asynccontextmanager
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from common import llm_router
from smartbi.api import chart_insight, chat
from smartbi.services import insight_price_visibility
from smartbi.services.insights import chart_insight_service
from smartbi.services.insights.chart_source import ChartMeasure
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_chart_insight_answer_cache import FACTORY, PATH, SECRET, headers, payload


@pytest.fixture
async def entry(monkeypatch, analysis_cache):
    policy = SimpleNamespace(allowed=False, available=True, calls=[], specs=[], sales_allowed=None)
    monkeypatch.setenv("JAVA_API_BASE_URL", "http://127.0.0.1:10010")
    monkeypatch.setenv("INTERNAL_API_SECRET", "synthetic-insight-test-internal-key")

    def check(request):
        assert request.url.path == "/api/internal/permissions/insight-price-view"
        assert request.headers["X-Internal-Key"] == "synthetic-insight-test-internal-key"
        params = dict(request.url.params)
        spec = params.pop("spec", "SALES_OR_FINANCE")
        assert spec in {"UPLOAD", "SALES_OR_FINANCE"}
        assert params == {"factoryId": FACTORY, "userId": "42", "role": "viewer"}
        policy.calls.append(params)
        policy.specs.append(spec)
        if getattr(policy, "expect_upload", False):
            assert spec == "UPLOAD"
        allowed = policy.allowed if spec == "UPLOAD" or policy.sales_allowed is None else policy.sales_allowed
        return httpx.Response(200 if policy.available else 503, headers={"X-Insight-Price-Spec": spec},
                              json={"success": True, "data": {"allowed": allowed}})

    transport = httpx.MockTransport(check)
    monkeypatch.setattr(insight_price_visibility.httpx, "AsyncClient",
                        lambda **kwargs: AsyncClient(transport=transport, **kwargs))
    monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)
    budget = SimpleNamespace(check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)),
                             consume=AsyncMock())
    from smartbi.services.insights.chart_source import ChartMeasure
    async def registered(upload, *_):
        return {
            73: ChartMeasure("revenue", "元", "monetary", "sum", True),
            74: ChartMeasure("quantity", "kg", "operating", "sum", True),
        }.get(upload)
    monkeypatch.setattr(chart_insight, "resolve_upload_chart", registered)
    monkeypatch.setattr(chart_insight, "_service",
                        chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget))
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    app.include_router(chat.router, prefix="/api/chat")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, policy


def _events(response):
    assert response.status_code == 200
    return [(lines[0].removeprefix("event: "), json.loads(lines[1].removeprefix("data: ")))
            for frame in response.text.strip().split("\n\n") if (lines := frame.splitlines())]


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_live_chart_grant_and_revoke_split_cached_prompt_and_output(entry, monkeypatch, stream):
    client, policy = entry
    policy.sales_allowed = True
    body = payload(chart_type="LINE", x_dim="time", y_metric="revenue", series_values=[10000, 78123],
                   series_labels=["2026-01", "2026-02"], series_unit="元", permission_tier="finance_visible", dataset_id=73)
    request_headers = {**headers(role="viewer", stream=stream), "X-User-Role": "finance_manager",
                       "X-User-Id": "8675309", "X-SmartBI-Price-View": "true"}
    prompts = []

    async def model(_slot, request):
        prompt = request["messages"][1]["content"]
        prompts.append(prompt)
        return {"choices": [{"message": {"content": json.dumps({"selections": [{"id": "F1"}]})},
                             "finish_reason": "stop"}]}

    monkeypatch.setattr(llm_router, "call_chain", model)

    async def analyse():
        response = await client.post(PATH, json=body, headers=request_headers)
        final = dict(_events(response))["final"] if stream else response.json()
        assert final["success"]
        return final

    hidden = await analyse()
    assert hidden["data"] is None and hidden["code"] == "PERMISSION_DENIED"
    assert not prompts and "78123" not in str(hidden)
    policy.allowed = True
    visible = (await analyse())["data"]
    assert "78,123.00 元" in visible["finding"] and not visible["cacheHit"]
    assert "68123.0" in prompts[0]
    assert (await analyse())["data"]["cacheHit"]
    policy.allowed = False
    assert await analyse() == hidden
    policy.available = False
    assert await analyse() == hidden
    assert set(policy.specs) == {"UPLOAD"}
    assert len(prompts) == 1 and len(policy.calls) == (12 if stream else 10)


async def test_live_chart_hidden_cost_never_calls_model_or_creates_cache(entry, monkeypatch):
    client, _ = entry
    body = payload(y_metric="cost")
    reply = {"choices": [{"message": {"content": '{"finding":"甲占60.0%，总成本为九万八千元。"}'},
                          "finish_reason": "stop"}]}
    model = AsyncMock(return_value=reply)
    monkeypatch.setattr(llm_router, "call_chain", model)
    for _ in range(2):
        response = await client.post(PATH, json=body, headers=headers(role="viewer", stream=True))
        assert "九万八千" not in response.text
        final = dict(_events(response))["final"]
        assert final["data"] is None and final["code"] == "PERMISSION_DENIED"
    model.assert_not_awaited()


@pytest.mark.parametrize("label", ["成本", "成本 78123 元"])
async def test_hidden_price_category_cannot_enter_preview_final_or_model(entry, monkeypatch, label):
    client, _ = entry
    model = AsyncMock()
    monkeypatch.setattr(llm_router, "call_chain", model)
    monkeypatch.setattr(chart_insight, "resolve_upload_chart", AsyncMock(
        return_value=ChartMeasure("quantity", "kg", "operating", "sum", False, category_verified=False),
    ))
    response = await client.post(PATH, json=payload(series_labels=[label, "订单"],
                                 series_values=[78123, 19]), headers=headers(role="viewer", stream=True))
    [(event, body)] = _events(response)
    assert event == "final" and body["code"] == "PERMISSION_DENIED"
    assert "78,123" not in response.text
    model.assert_not_awaited()


@pytest.mark.parametrize(("locale", "unsafe", "amount", "chart_rule", "chat_rule"), [
    ("en-US", "Revenue rose to 12,345", "12,345", "Only chart insights", "Only non-monetary"),
    ("en-US", "The revenue was CNY 12,345.67.", "12,345.67", "Only chart insights", "Only non-monetary"),
    ("en-US", "The revenue was 12,345.67 yuan.", "12,345.67", "Only chart insights", "Only non-monetary"),
    ("it-IT", "Il fatturato è di € 12.345,67.", "12.345,67", "Con queste autorizzazioni", "Sono stati"),
    ("it-IT", "Il fatturato è di 12.345,67 EUR.", "12.345,67", "Con queste autorizzazioni", "Sono stati"),
    ("it-IT", "I ricavi sono saliti a 12.345,67 euro.", "12.345,67", "Con queste autorizzazioni", "Sono stati"),
    ("it-IT", "I ricavi sono saliti a 12 345,67.", "12 345,67", "Con queste autorizzazioni", "Sono stati"),
    ("it-IT", "Il fatturato è di dodicimila euro.", "dodicimila", "Con queste autorizzazioni", "Sono stati"),
    ("it-IT", "Il saldo è di un euro.", "un euro", "Con queste autorizzazioni", "Sono stati"),
    ("it-IT", "Il saldo è di duecento euro.", "duecento", "Con queste autorizzazioni", "Sono stati"),
])
async def test_foreign_live_amount_is_rejected_without_caching(entry, monkeypatch, locale, unsafe, amount,
                                                               chart_rule, chat_rule):
    client, _ = entry
    model = AsyncMock(return_value={"choices": [{
        "finish_reason": "stop", "message": {"content": json.dumps({"finding": unsafe})},
    }]})
    monkeypatch.setattr(llm_router, "call_chain", model)
    chat_calls = []

    async def chat_stream(self, prompt, system, *, completion, **kwargs):
        chat_calls.append(prompt)
        assert f"({locale})" in system and "78123" not in prompt
        for part in unsafe.split(" "):
            yield part + " "
        completion.completed = True

    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", chat_stream)
    chart_body = payload(y_metric="cost", series_values=[78123, 54321])
    chat_body = {"query": "Analyze performance", "data": [{"产量": 73, "sales": 78123}]}
    for stream in (False, True):
        auth = {**headers(role="viewer", stream=stream), "Accept-Language": locale}
        chart_reply = await client.post(PATH, headers=auth, json=chart_body)
        chart_result = dict(_events(chart_reply))["final"] if stream else chart_reply.json()
        assert chart_result["code"] == "PERMISSION_DENIED" and chart_result["data"] is None
        assert amount not in chart_reply.text

        path = "/api/chat/general-analysis" + ("-stream" if stream else "")
        chat_reply = await client.post(path, headers=auth, json=chat_body)
        chat_result = dict(_events(chat_reply))["done"] if stream else chat_reply.json()
        assert chat_rule in chat_result["answer"]
        assert not chat_result["cacheHit"] and not chat_result.get("cacheToken") and amount not in chat_reply.text
    model.assert_not_awaited()
    assert len(chat_calls) == 2


async def test_live_chart_cache_separates_language_and_configured_price_tier(entry, monkeypatch):
    client, policy = entry
    body = payload(chart_type="LINE", x_dim="time", y_metric="quantity", series_unit="kg",
                   series_values=[10000, 78123], series_labels=["January", "February"], dataset_id=74)
    cases = [
        ("en-US", "Quantity total · February was highest at 78,123.00 kg."),
        ("it-IT", "Quantità totale · February ha il valore più alto, 78.123,00 kg."),
    ]
    model = AsyncMock(return_value={"choices": [{
        "finish_reason": "stop", "message": {"content": '{"selections":[{"id":"F1"}]}'},
    }]})
    monkeypatch.setattr(llm_router, "call_chain", model)
    tokens = {}
    for warm in (False, True):
        for allowed in (False, True):
            for locale, expected in cases:
                policy.allowed = allowed
                auth = {**headers(role="viewer", stream=warm), "Accept-Language": locale}
                response = await client.post(PATH, json=body, headers=auth)
                final = dict(_events(response))["final"] if warm else response.json()
                answer = final["data"]
                assert answer["finding"] == expected and answer["cacheHit"] is warm
                if warm:
                    assert answer["cacheToken"] == tokens[locale, allowed]
                else:
                    tokens[locale, allowed] = answer["cacheToken"]
    assert len(set(tokens.values())) == model.await_count == 4


async def test_live_chart_deterministic_mode_never_persists_or_serves_absolute_amount(entry, monkeypatch):
    client, _ = entry
    monkeypatch.setenv("CHART_INSIGHT_DETERMINISTIC_FIRST", "1")
    capture = AsyncMock()
    monkeypatch.setattr(chart_insight_service, "persist_distillation_sample", capture)
    model = AsyncMock(return_value={"choices": [{"message": {"content": '{"finding":"甲占79.1%。"}'},
                                                "finish_reason": "stop"}]})
    monkeypatch.setattr(llm_router, "call_chain", model)
    body = payload(chart_type="RADAR", x_dim="other", y_metric="revenue", series_values=[78123, 20650])
    for warm in (False, True):
        response = await client.post(PATH, json=body, headers=headers(role="viewer"))
        assert "78123" not in response.text and "20650" not in response.text
        assert response.json()["code"] == "PERMISSION_DENIED"
    model.assert_not_awaited()
    capture.assert_not_awaited()


@pytest.mark.parametrize("source", ["body", "upload"])
async def test_live_general_chat_grant_revoke_and_project_input(entry, monkeypatch, source):
    client, policy = entry
    policy.sales_allowed = True
    rows = [{"产品": "甲", "产品名称": "售价会员专享限时优惠活动特选高蛋白新品双人套餐99.9",
             "渠道": "98.8 special campaign member price", "产量": 73,
             "销售额": 78123, "材料成本": 54321, "未识别数值": 72489}]
    seen = []

    async def restricted_model(_self, prompt):
        seen.append(prompt)
        return "甲的产量为73件，可核对记录。"

    async def completed(coro):
        return await coro, "stop"

    async def permitted_model(_self, data, **_kwargs):
        seen.append(data)
        return {"summary": "本期销售额 78123 元。", "method": "rules", "insights": []}

    planner_prompts, decisions, plan = [], [], {}

    async def planner(_self, prompt, *_args, **_kwargs):
        if '"candidates"' in prompt:
            # Restricted callers never publish a plan directly: the decision model confirms
            # the single server-computed candidate.
            decisions.append(prompt)
            return json.dumps({"decision": "match", "selections": []})
        planner_prompts.append(prompt)
        return json.dumps({**plan["now"], "publish": "exact"})

    plan["now"] = {"intent": "compute", "metrics": [{"name": "产量", "func": "sum", "col": "产量"}]}
    amount_plan = {"intent": "compute", "metrics": [{"name": "销售额", "func": "sum", "col": "销售额"}]}
    if source == "upload":
        # An upload answer is rendered by the server from a plan; only the planner is a model call.
        monkeypatch.setattr(chat.InsightGenerator, "_call_llm", planner)
    monkeypatch.setattr(chat.InsightGenerator, "generate_text_analysis", restricted_model)
    monkeypatch.setattr(chat.InsightGenerator, "generate_insights", permitted_model)
    monkeypatch.setattr(chat, "text_with_finish_reason", completed)
    body = {"query": "分析经营情况", "context": {"store_name": "已报金额 71234 元"}}
    if source == "body":
        body["data"] = rows
    else:
        body["sheet_id"] = "77"

        @asynccontextmanager
        async def acquire():
            async def fetchrow(sql, upload, factory):
                assert "id = $1 AND factory_id = $2" in sql and (upload, factory) == (77, FACTORY)
                return {"id": 77}

            async def fetch(sql, upload, factory):
                assert "u.factory_id = $2" in sql and (upload, factory) == (77, FACTORY)
                return [{"row_data": json.dumps(row, ensure_ascii=False)} for row in rows]

            async def fetchval(sql, upload, *_args):
                assert "COUNT(*)" in sql and upload == 77
                return len(rows)

            yield SimpleNamespace(fetchrow=fetchrow, fetch=fetch, fetchval=fetchval)

        monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=SimpleNamespace(acquire=acquire)))
    path = "/api/chat/general-analysis"
    auth = headers(role="viewer")
    hidden = (await client.post(path, json=body, headers=auth)).json()
    leaked = (78123, 54321, 72489, 71234, "99.9", "98.8")
    if source == "body":
        assert hidden["answer"].startswith("甲的产量为73件") and not hidden["cacheHit"]
        assert "73" in seen[0] and all(str(value) not in seen[0] for value in leaked)
    else:
        assert "73" in hidden["answer"] and not hidden["cacheHit"]
        assert all(str(value) not in hidden["answer"] for value in leaked)
        assert all(str(value) not in prompt for value in leaked for prompt in (*planner_prompts, *decisions))

    if source == "upload":
        # New contract (round 9): a restricted caller's upload answer is rebuilt from the projected rows on
        # every request and is never written to or read from the cache (no hot entry exists to replay after a
        # grant change). The old assertion (second restricted call is a cache hit) is replaced by its
        # stronger opposite, checked on both routes and with a token-less response.
        for route in (path, path + "-stream"):
            for _ in range(2):
                response = await client.post(route, json=body, headers=auth)
                reply = response.json() if route == path else dict(_events(response))["done"]
                assert reply["answer"] == hidden["answer"] and not reply["cacheHit"] and not reply.get("cacheToken")
    if source == "upload":
        # The overview of a restricted caller is built from the projected rows only: its
        # totals/ranges cover the output column and none of the amount columns.
        plan["now"] = {"intent": "overview"}
        overview = (await client.post(path, json=body, headers=auth)).json()
        assert "产量：合计 73" in overview["answer"] and "共 1 行" in overview["answer"]
        assert all(str(value) not in json.dumps(overview, ensure_ascii=False) for value in leaked)
        assert not any(name in overview["answer"] for name in ("销售额", "材料成本", "未识别数值"))
        # Negative control: while the grant is absent an amount question is refused and shows no amount.
        plan["now"] = amount_plan
        refused = (await client.post(path, json=body, headers=auth)).json()
        assert all(str(value) not in json.dumps(refused, ensure_ascii=False) for value in leaked)
        assert "78" not in refused["answer"] and "73" not in refused["answer"]
        plan["now"] = {"intent": "compute", "metrics": [{"name": "产量", "func": "sum", "col": "产量"}]}

    policy.allowed = True
    if source == "upload":
        plan["now"] = amount_plan
    visible = (await client.post(path, json=body, headers=auth)).json()
    if source == "body":
        assert "78123 元" in visible["answer"]
        assert seen[1][0]["销售额"] == 78123
    else:
        assert "78,123.00" in visible["answer"] or "78123" in visible["answer"]
        assert all(str(value) not in visible["answer"] for value in (54321, 72489, 71234))
        # Permitted caller: the bound answer is cached (hot), the vote invalidates it, the next ask recomputes.
        cold = dict(_events(await client.post(path + "-stream", json=body, headers=auth)))["done"]
        warm = dict(_events(await client.post(path + "-stream", json=body, headers=auth)))["done"]
        assert cold["answer"] == warm["answer"] and warm["cacheHit"] and warm.get("cacheToken")
        vote = await client.post("/api/smartbi/analysis-feedback", headers=auth, json={"cache_token": warm["cacheToken"]})
        assert vote.json() == {"success": True, "data": {"invalidated": True}}
        after = dict(_events(await client.post(path + "-stream", json=body, headers=auth)))["done"]
        assert not after["cacheHit"] and after["answer"] == warm["answer"]
    policy.allowed = False
    if source == "upload":
        plan["now"] = {"intent": "compute", "metrics": [{"name": "产量", "func": "sum", "col": "产量"}]}
    response = await client.post(path + "-stream", json=body, headers=auth)
    done = dict(_events(response))["done"]
    assert done["answer"] == hidden["answer"]
    assert all(str(value) not in response.text for value in (78123, 54321, 72489, 71234))
    assert rows[0]["销售额"] == 78123
    if source == "body":
        assert done["cacheHit"] and len(seen) == 2
        vote = await client.post("/api/smartbi/analysis-feedback", headers=auth,
                                 json={"cache_token": done["cacheToken"]})
        assert vote.json() == {"success": True, "data": {"invalidated": True}}
    else:
        # A restricted upload answer is recomputed from the projected rows on every request
        # (nothing cached, so nothing financial can be replayed after revocation); the cache
        # replay variant is test_upload_answer_blocks_cannot_replay_financial_results_after_revocation.
        assert not done["cacheHit"] and not done.get("cacheToken")
        # Negative control after revocation: asking for the amount again is still refused.
        plan["now"] = amount_plan
        again = await client.post(path + "-stream", json=body, headers=auth)
        assert all(str(value) not in again.text for value in (78123, 54321, 72489, 71234))


async def test_live_general_chat_rejects_generated_number_in_all_sse_frames(entry, monkeypatch):
    client, _ = entry
    async def dangerous_answer(coro):
        await coro
        return "该业务总计 98765.", "stop"

    dangerous = AsyncMock(side_effect=dangerous_answer)
    monkeypatch.setattr(chat, "text_with_finish_reason", dangerous)
    from services.insight_generator import InsightGenerator
    monkeypatch.setattr(InsightGenerator, "generate_text_analysis", AsyncMock(return_value="unused"))
    for _ in range(2):
        response = await client.post("/api/chat/general-analysis-stream", headers=headers(role="viewer"),
                                     json={"query": "分析经营情况", "data": [{"产量": 73, "总额": 98765}]})
        events = dict(_events(response))
        assert "98765" not in response.text
        assert "仅分析非金额经营数据" in events["chunk"]
        assert not events["done"]["cacheHit"] and not events["done"]["cacheToken"]
    assert dangerous.await_count == 2


async def test_upload_answer_blocks_cannot_replay_financial_results_after_revocation(entry, monkeypatch):
    from tests.test_chart_insight_answer_cache import OTHER_FACTORY
    from tests.test_general_analysis_answer_grounding import fields
    from tests.test_weimei_retest_r4 import FakeConn, _Pool

    client, policy = entry
    rows = [
        {"产品ID": "A01", "毛利金额元": 96170, "产量": 21},
        {"产品ID": "B01", "毛利金额元": 70185, "产量": 32},
    ] + [
        {"产品ID": f"P{i:02}", "毛利金额元": 75200 + i, "产量": 40 + i}
        for i in range(22)
    ]
    class OwnedUpload(FakeConn):
        async def fetchrow(self, sql, upload, factory):
            assert "factory_id = $2" in sql
            return {"id": upload} if (upload, factory) == (77, FACTORY) else None

    pool = _Pool(OwnedUpload({77: (rows, fields(rows))}, []))
    monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=pool))
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    monkeypatch.setattr(chat, "_v2_writeback_bg", lambda *args, **kwargs: None)
    auth = headers(role="viewer", stream=True)
    path = "/api/chat/general-analysis-stream"
    args = {"json": {"query": "按「产品ID」汇总「毛利金额元」", "sheet_id": "77"}, "headers": auth}
    policy.allowed = True
    permitted = dict(_events(await client.post(path, **args)))["done"]
    table = permitted["blocks"]["items"][0]
    assert table["previewRows"] == 10 and table["rowCount"] == len(table["rows"]) == 24
    values = [row[1]["value"] for row in table["rows"]]
    assert values == [96170, *range(75221, 75199, -1), 70185]
    assert dict(_events(await client.post(path, **args)))["done"]["cacheHit"]
    denied = await client.post(path, json=args["json"], headers=headers(OTHER_FACTORY, role="viewer", stream=True))
    assert denied.status_code == 404 and "blocks" not in denied.text
    policy.allowed = False
    response = await client.post(path, **args)
    restricted = dict(_events(response))["done"]
    assert restricted["success"] and "仅分析非金额经营数据" in restricted["answer"]
    assert "blocks" not in restricted and not restricted["charts"]
    assert all(value not in response.text for value in ("96170", "96,170", "70185", "70,185", "75200", "75,200", "毛利"))


@pytest.mark.parametrize("stream, allowed", [(False, False), (False, True), (True, False)])
async def test_implicit_upload_uses_upload_policy(entry, monkeypatch, stream, allowed):
    client, policy = entry
    policy.sales_allowed = True
    policy.allowed = allowed
    policy.expect_upload = True
    body = {"query": "分析经营情况", "allow_tenant_data_fallback": True}
    path = "/api/chat/general-analysis" + ("-stream" if stream else "")

    async def source(*args):
        return [{"销售额": 98765, "数量": 7}], 77

    async def bound(*args, restricted=False, **kwargs):
        return chat.GeneralAnalysisResponse(success=True, answer="7" if restricted else "98765")

    monkeypatch.setattr(chat, "_general_analysis_source", source)
    monkeypatch.setattr(chat, "_bound_upload_json", bound)
    monkeypatch.setattr("smartbi.agent.synthesis_router.match_factory_synthesis", lambda _: False)
    response = await client.post(path, json=body, headers=headers(role="viewer", stream=stream))
    assert policy.specs == ["UPLOAD"]
    reply = dict(_events(response))["done"] if stream else response.json()
    assert reply["success"] and reply["answer"] == ("98765" if allowed else "7")


@pytest.mark.parametrize("stream", [False, True])
async def test_business_fallback_uses_regular_policy(entry, monkeypatch, stream):
    client, policy = entry
    policy.sales_allowed = False
    policy.allowed = True
    source = AsyncMock(return_value=(None, None))
    monkeypatch.setattr(chat, "_general_analysis_source", source)
    monkeypatch.setattr("smartbi.agent.synthesis_router.match_factory_synthesis", lambda _: False)
    monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=None))
    path = "/api/chat/general-analysis" + ("-stream" if stream else "")
    response = await client.post(path, json={"query": "分析经营情况", "allow_tenant_data_fallback": True},
                                 headers=headers(role="viewer", stream=stream))
    assert response.status_code == 200
    assert policy.specs == ["SALES_OR_FINANCE"]
    source.assert_awaited_once()


@pytest.mark.parametrize("stream", [False, True])
async def test_r2_upload_fallback_restricts_sales_viewer(entry, monkeypatch, stream):
    client, policy = entry
    policy.sales_allowed = True
    policy.allowed = False
    policy.expect_upload = True
    lookup = AsyncMock(return_value={"id": 77})
    rows = AsyncMock(return_value=[{"row_data": {"产品": "甲", "产量": 73, "销售额": 98765}}])

    @asynccontextmanager
    async def acquire():
        yield SimpleNamespace(fetchrow=lookup, fetch=rows, fetchval=AsyncMock(return_value=1))

    async def planner(_self, prompt, *_args, **_kwargs):
        assert "98765" not in prompt
        if '"candidates"' in prompt:
            return json.dumps({"decision": "match", "selections": []})
        return json.dumps({"intent": "compute", "publish": "exact",
                           "metrics": [{"name": "产量", "func": "sum", "col": "产量"}]})

    monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=SimpleNamespace(acquire=acquire)))
    async def completed(coro):
        return await coro, "stop"

    monkeypatch.setattr(chat, "text_with_finish_reason", completed)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", planner)
    monkeypatch.setattr("smartbi.agent.synthesis_router.match_factory_synthesis", lambda _: False)
    path = "/api/chat/general-analysis" + ("-stream" if stream else "")
    response = await client.post(path, json={"query": "分析经营情况", "allow_tenant_data_fallback": True},
                                 headers=headers(role="viewer", stream=stream))
    assert response.status_code == 200
    assert lookup.await_args_list[0].args[1:] == (FACTORY,)
    assert rows.await_args_list[0].args[1:] == (77, FACTORY)
    assert policy.specs == ["UPLOAD"]
    reply = dict(_events(response))["done"] if stream else response.json()
    assert reply["success"] and "73" in reply["answer"] and "98765" not in response.text


@pytest.mark.parametrize("stream", [False, True])
async def test_db_only_never_reselects_upload(entry, monkeypatch, stream):
    client, policy = entry
    policy.sales_allowed = True
    policy.allowed = False
    source = AsyncMock(return_value=(None, None))
    lookup = AsyncMock(return_value={"id": 77})
    rows = AsyncMock(return_value=[{"row_data": {"销售额": 98765}}])
    cached = AsyncMock(return_value={"answer_text": "上传销售额98765", "charts": [], "warning": None})

    @asynccontextmanager
    async def acquire():
        yield SimpleNamespace(fetchrow=lookup, fetch=rows, fetchval=AsyncMock(return_value=1))

    async def model(self, prompt, *args, completion, **kwargs):
        yield "经营数据不足，请补充统计范围。"
        completion.completed = True

    monkeypatch.setattr(chat, "_general_analysis_source", source)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", model)
    monkeypatch.setattr(chat.InsightGenerator, "generate_text_analysis", AsyncMock(return_value="经营数据不足，请补充统计范围。"))
    monkeypatch.setattr(chat, "_capture_qa_distillation", AsyncMock())
    monkeypatch.setattr("smartbi.services.llm_answer_cache.LlmAnswerCache.get", cached)
    monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=SimpleNamespace(acquire=acquire)))
    monkeypatch.setattr("smartbi.agent.synthesis_router.match_factory_synthesis", lambda _: False)
    path = "/api/chat/general-analysis" + ("-stream" if stream else "")
    response = await client.post(path, json={"query": "分析经营情况", "allow_tenant_data_fallback": True},
                                 headers=headers(role="viewer", stream=stream))
    assert response.status_code == 200
    reply = dict(_events(response))["done"] if stream else response.json()
    assert reply["success"] and "经营数据不足" in reply["answer"]
    assert policy.specs == ["SALES_OR_FINANCE"]
    source.assert_awaited_once()
    assert "98765" not in response.text
    cached.assert_not_awaited()
    for spy in (lookup, rows):
        assert not [call for call in spy.await_args_list if "smart_bi_pg_excel_uploads" in call.args[0]
                    or "smart_bi_dynamic_data" in call.args[0]]


async def test_db_only_skips_upload_answer_with_null_id():
    # Signed routes already skip the legacy cache. Exercise its shared read
    # boundary independently so that earlier exits cannot hide a missing guard.
    query = "分析经营情况"
    stored = {(FACTORY, query, None): {"answer_text": "上传销售额98765"}}
    cache = SimpleNamespace(get=AsyncMock(side_effect=lambda *key: stored.get(key)))
    assert await chat._cached_upload_answer(cache, FACTORY, query, None, allow_upload_read=False) is None
    cache.get.assert_not_awaited()
    hit = await chat._cached_upload_answer(cache, FACTORY, query, None, allow_upload_read=True)
    assert hit == stored[FACTORY, query, None]
    cache.get.assert_awaited_once_with(FACTORY, query, None)


@pytest.mark.parametrize("silent_timeout", [False, True])
@pytest.mark.parametrize("upload_allowed", [False, True])
async def test_legacy_stream_answer_cache_follows_source(monkeypatch, upload_allowed, silent_timeout):
    import asyncio
    from smartbi.services.llm_answer_cache import LlmAnswerCache
    from smartbi.services.query_normalizer import normalize_for_match

    # Direct unsigned entry keeps the legacy cache enabled for both decisions.
    http = SimpleNamespace(state=SimpleNamespace(factory_id=FACTORY, role="viewer", user_id=42),
                           headers={}, is_disconnected=AsyncMock(return_value=False))
    query = "分析经营情况"

    async def bind_rows(request, factory_id, upload_id):
        # Inject identical rows after source selection. Otherwise the DB-only
        # no-data branch returns before either legacy cache call site.
        request.data = [{"产品": "甲", "数量": 73}]
        return None, 77 if upload_allowed else None

    source = AsyncMock(side_effect=bind_rows)
    specs = []

    async def grant(request, spec):
        specs.append(spec)
        return request.state.factory_id == FACTORY and spec == ("UPLOAD" if upload_allowed else "SALES_OR_FINANCE")

    read = AsyncMock(return_value=None)
    write = AsyncMock()
    pending = []

    def spawn(coro):
        task = asyncio.create_task(coro)
        pending.append(task)
        return task

    @asynccontextmanager
    async def acquire():
        yield SimpleNamespace(fetchrow=AsyncMock(return_value=None), fetch=AsyncMock(return_value=[]),
                              fetchval=AsyncMock(return_value=None))

    async def model(self, prompt, *args, completion, **kwargs):
        if silent_timeout:
            return
        yield "经营数据不足，请补充统计范围。"
        completion.completed = True

    monkeypatch.setattr(chat, "_general_analysis_source", source)
    monkeypatch.setattr(insight_price_visibility, "insight_price_grant_for_spec", grant)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", model)
    monkeypatch.setattr(chat, "_capture_qa_distillation", AsyncMock())
    monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=SimpleNamespace(acquire=acquire)))
    monkeypatch.setattr("smartbi.agent.synthesis_router.match_factory_synthesis", lambda _: False)
    monkeypatch.setattr("smartbi.api.materialized_analytics._spawn_bg", spawn)
    monkeypatch.setattr("smartbi.services.llm_fallback_logger.log_fallback", AsyncMock(return_value=None))
    monkeypatch.setattr("smartbi.services.row_level_qa.answer_row_level", AsyncMock(return_value=None))
    monkeypatch.setattr(LlmAnswerCache, "get", read)
    monkeypatch.setattr(LlmAnswerCache, "set", write)
    response = await chat.general_analysis_stream(
        chat.GeneralAnalysisRequest(query=query, allow_tenant_data_fallback=True), http)
    body = "".join([chunk.decode() if isinstance(chunk, bytes) else chunk async for chunk in response.body_iterator])
    for task in pending:
        await task
    source.assert_awaited_once()
    assert specs == ["UPLOAD" if upload_allowed else "SALES_OR_FINANCE"]
    done = dict(_events(httpx.Response(200, text=body)))["done"]
    if silent_timeout:
        assert chat._INCOMPLETE_ANALYSIS_NOTICE in body
        assert read.await_count == (2 if upload_allowed else 0)
        for call in read.await_args_list:
            assert call.args == (FACTORY, normalize_for_match(query), None)
        write.assert_not_awaited()
        return
    assert done["success"] and "经营数据不足" in done["answer"]
    if upload_allowed:
        read.assert_awaited_once()
        assert read.await_args.args == (FACTORY, normalize_for_match(query), None)
        write.assert_awaited_once()
        assert write.await_args.kwargs["upload_id"] is None
        assert write.await_args.kwargs["answer_text"] == done["answer"]
    else:
        read.assert_not_awaited()
        write.assert_not_awaited()
