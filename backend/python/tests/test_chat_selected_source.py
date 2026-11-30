"""Keep selected Ask uploads isolated at the authenticated HTTP entry points."""

import json
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient
import pytest

from auth_middleware import JWTAuthMiddleware
from smartbi.agent import synthesis_engine, synthesis_production
from smartbi.api import chat, synthesis
from smartbi.services import chat_session_service, llm_answer_cache, upload_auto_select
from tests.analysis_cache_fixtures import analysis_cache, configured_price_grant, text_with_stop  # noqa: F401
from tests.test_chart_insight_answer_cache import SECRET, headers
from tests.test_chat_session_service import _IdentityContractPool
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r4 import FakeConn, _Pool, _clean_agg_cache, _parse_sse  # noqa: F401


QUESTION = "结合八款产品的销售收入、销量和毛利，详细分析各产品贡献差异及潜在风险，并说明数据限制"
UPLOAD = 5246
SELECTED = {"sheet_id": str(UPLOAD), "upload_explicitly_selected": True}
ROWS = [
    {"产品": name, "销售收入": 1619 - 79 * index, "销量": 217 - 2 * index, "毛利": 473 - 31 * index}
    for index, name in enumerate(("酱牛肉", "卤鸭脖", "卤鸡爪", "酱鸭翅", "香辣鸭锁骨", "五香豆干", "卤鸭掌", "卤猪蹄"))
]
OLD_ANSWER = "藤椒掌中宝等门店商品。"
UPLOAD_ANSWER = "酱牛肉的销售收入为1619。"
ALTERNATE = {"产品": "其他表的菜品", "销售收入": 79123, "销量": 831, "毛利": 1453}


@pytest.fixture
async def route(monkeypatch, analysis_cache):
    state = SimpleNamespace(rows=ROWS, reads=[], prompts=[], plans=[], insight_rows=[], insight_contexts=[])

    class Connection(FakeConn):
        async def fetchrow(self, sql, *args):
            if "WHERE id = $1 AND factory_id = $2" in sql:
                if args[0] == UPLOAD and args[1] in {"F006", "RESTAURANT-DEFAULT"}:
                    return {"id": UPLOAD}
                if args == (5555, "F006"):
                    return {"id": 5555}
                return None
            if "SELECT id FROM smart_bi_pg_excel_uploads" in sql:
                return {"id": 5555}
            return None

        async def fetch(self, sql, *args):
            if "SELECT d.row_data" in sql:
                state.reads.append(args)
            return await super().fetch(sql, *args)

    async def pool():
        return _Pool(Connection({UPLOAD: (state.rows, fields(state.rows or ROWS)), 5555: ([ALTERNATE], fields([ALTERNATE]))}, []))

    async def stream(_self, prompt, *args, completion, **kwargs):
        state.prompts.append(prompt)
        yield "其他表的菜品销售收入为79123。" if ALTERNATE["产品"] in prompt else UPLOAD_ANSWER
        completion.completed = True

    async def insights(_self, rows, *args, **kwargs):
        state.insight_rows.extend(rows)
        state.insight_contexts.append(kwargs["analysis_context"])
        return {"summary": UPLOAD_ANSWER, "insights": []}

    async def plan(_self, prompt, *_args, **_kwargs):
        state.plans.append(prompt)
        return json.dumps({
            "intent": "compute", "publish": "exact", "columns": list(ROWS[0]), "limit": len(ROWS),
        })

    synthesize = AsyncMock(return_value=SimpleNamespace(
        answer=OLD_ANSWER, charts=[], source="llm", cache_hit=False, cache_token=None, plan={}, fact_check={},
    ))
    monkeypatch.setattr(synthesis_engine.ComprehensiveSynthesisEngine, "synthesize", synthesize)
    monkeypatch.setattr(synthesis, "_resolve_window", AsyncMock(return_value=(None, None)))
    state.factory_source = object()
    state.factory_inputs = AsyncMock(return_value=(state.factory_source, (None, None)))
    monkeypatch.setattr(synthesis, "_factory_inputs", state.factory_inputs)
    monkeypatch.setattr(synthesis_production, "is_factory_synthesis", AsyncMock(side_effect=lambda factory: factory == "F006"))
    monkeypatch.setattr(chat, "can_view_insight_prices", configured_price_grant)
    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", stream)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", plan)
    monkeypatch.setattr(chat, "_select_upload_facts", plan)
    monkeypatch.setattr(chat, "text_with_finish_reason", text_with_stop)
    monkeypatch.setattr(chat.InsightGenerator, "generate_insights", insights)
    monkeypatch.setattr(chat, "_capture_qa_distillation", AsyncMock())
    monkeypatch.setattr("smartbi.services.llm_fallback_logger.log_fallback", AsyncMock())
    auto_pick = AsyncMock(return_value=None)
    monkeypatch.setattr(upload_auto_select, "pick_upload_for_question", auto_pick)
    legacy_cache = AsyncMock(return_value={"answer_text": OLD_ANSWER, "hit_count": 1})
    monkeypatch.setattr(llm_answer_cache.LlmAnswerCache, "get", legacy_cache)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chat.router, prefix="/api/chat")

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, state, synthesize, auto_pick, legacy_cache


async def post(client, body, *, factory="F006", stream=True, status=200):
    path = "/api/chat/general-analysis" + ("-stream" if stream else "")
    response = await client.post(path, json={"query": QUESTION, **body}, headers=headers(factory, stream=stream))
    assert response.status_code == status, response.text
    if not stream or status != 200:
        return response.json()
    return dict(_parse_sse(response.text))["done"]


@pytest.mark.parametrize("decision", ["table_1", "none", "tie", "unavailable"])
async def test_auto_upload_sse_obeys_source_decision(route, monkeypatch, decision):
    from common import llm_router
    from common.process_secret_harness import PROCESS_SECRET_HARNESS

    client, state, synthesize, legacy_pick, legacy_cache = route
    catalogs = AsyncMock(return_value=[
        upload_auto_select.UploadCandidate(UPLOAD, "产品经营", field_names=list(ROWS[0])),
        upload_auto_select.UploadCandidate(5555, "工时", row_count=10_000, field_names=["日期", "工作分钟"]),
    ])
    monkeypatch.setattr(upload_auto_select, "load_candidates", catalogs)

    async def choose(messages, choices, *, name):
        assert name == "upload_table"
        assert messages[0]["content"].startswith(PROCESS_SECRET_HARNESS)
        context = json.loads(messages[-1]["content"])
        assert context["question"] == QUESTION and set(context["tables"]) == {"table_1", "table_2"}
        assert "工时" in messages[-1]["content"] and "系统当前" in messages[0]["content"]
        assert "酱牛肉" not in messages[-1]["content"]
        assert [key for key, _ in choices] == ["table_1", "table_2", "none"]
        if decision == "unavailable":
            raise llm_router.LLMChainExhausted("upload_table", ["fixture unavailable"])
        if decision == "tie":
            return {"table_1": 0.48, "table_2": 0.47, "none": 0.05}
        return {key: 0.98 if key == decision else 0.01 for key, _ in choices}

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    fallback_choice = AsyncMock(
        side_effect=llm_router.LLMChainExhausted("upload_table", ["fixture unavailable"]),
    )
    monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", fallback_choice)
    response = await client.post("/api/chat/general-analysis-stream", json={"query": QUESTION, "auto_select_upload": True},
                                 headers=headers("F006", stream=True))
    assert response.status_code == 200
    events = dict(_parse_sse(response.text))
    catalogs.assert_awaited_once()
    assert catalogs.await_args.args[1] == "F006"
    synthesize.assert_not_awaited()
    legacy_pick.assert_not_awaited()
    legacy_cache.assert_not_awaited()
    if decision == "unavailable":
        fallback_choice.assert_awaited_once()
        prompt, choices = fallback_choice.await_args.args
        assert fallback_choice.await_args.kwargs == {"name": "upload_table"}
        assert prompt.startswith(PROCESS_SECRET_HARNESS)
        context = json.loads(prompt.rsplit("\n", 1)[1])
        assert context["question"] == QUESTION and set(context["tables"]) == {"table_1", "table_2"}
        assert [key for key, _ in choices] == ["table_1", "table_2", "none"]
    else:
        fallback_choice.assert_not_awaited()
    if decision == "table_1":
        assert events["data_source"] == {"uploadId": UPLOAD, "label": "产品经营", "autoSelected": True}
        assert events["done"]["success"] and "酱牛肉" in events["done"]["answer"]
        assert state.reads and {(uid, owner) for uid, owner, *_ in state.reads} == {(UPLOAD, "F006")}
    else:
        expected = "provider_incomplete" if decision == "unavailable" else "no_source"
        assert events["done"]["success"] is False and events["done"]["incompleteReason"] == expected
        assert "data_source" not in events and not state.reads


@pytest.mark.parametrize("locale,question,value", [
    ("zh-CN", "酱牛肉贡献总销售额百分之几？", "17.22%"),
    ("en-US", "What percentage of total sales revenue came from item A?", "17.22%"),
    ("it-IT", "Quale percentuale del fatturato totale proviene dal prodotto A?", "17,22%"),
])
async def test_auto_upload_revenue_share_requires_revenue_column(route, monkeypatch, locale, question, value):
    from common import llm_router

    client, state, *_ = route
    product, amount, target = ("产品", "销售收入", "酱牛肉") if locale == "zh-CN" else ("Product", "Revenue", "A")
    state.rows = [{product: target, amount: 1722}, {product: "B", amount: 8278}]
    monkeypatch.setattr(upload_auto_select, "load_candidates", AsyncMock(return_value=[
        SimpleNamespace(upload_id=5555, label="Product sales", row_count=10_000,
                        field_names=[product, "Sales quantity"], measure_names=("Sales quantity",)),
        SimpleNamespace(upload_id=UPLOAD, label="Product summary", row_count=2,
                        field_names=[product, amount], measure_names=(amount,)),
    ]))

    async def choose(messages, choices, *, name):
        context = json.loads(messages[-1]["content"])
        assert context["question"] == question
        keys = [key for key, _ in choices]
        selected = "revenue" if name == "upload_measure_requirement" else "table_1"
        if name == "upload_table" and len(context["tables"]) == 1:
            assert next(iter(context["tables"].values()))["columns"] == [product, amount]
        return {key: 0.98 if key == selected else 0.01 for key in keys}

    async def plan(*args, **kwargs):
        return json.dumps({"intent": "compute", "publish": "exact", "operation": {
            "kind": "share", "numerator": {"col": amount, "filters": [{"col": product, "op": "==", "value": target}]},
            "denominator": {"col": amount},
        }})

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", plan)
    response = await client.post("/api/chat/general-analysis-stream", json={"query": question, "auto_select_upload": True},
                                 headers={**headers("F006", stream=True), "Accept-Language": locale})
    assert response.status_code == 200
    events = dict(_parse_sse(response.text))
    assert events["data_source"]["uploadId"] == UPLOAD
    assert events["done"]["success"] and value in events["done"]["answer"]
    assert state.reads and {(uid, owner) for uid, owner, *_ in state.reads} == {(UPLOAD, "F006")}
    if locale != "zh-CN":
        assert not any("\u4e00" <= char <= "\u9fff" for char in events["done"]["answer"])


@pytest.mark.parametrize("source", ["selected", "selected-with-inline-rows", "system", "page-default", "missing-marker"])
async def test_original_question_preserves_system_and_default_routes(route, source):
    client, state, synthesize, auto_pick, legacy_cache = route
    selected = source.startswith("selected")
    body = SELECTED.copy() if selected else {}
    if source == "selected-with-inline-rows":
        body["data"] = [ALTERNATE]
    factory = "F006"
    if source in {"page-default", "missing-marker"}:
        factory = "RESTAURANT-DEFAULT"
        body = {"sheet_id": str(UPLOAD)}
        if source == "page-default":
            body["upload_explicitly_selected"] = False

    result = await post(client, body, factory=factory)
    assert result["success"]
    if selected:
        assert result.get("source") != "comprehensive_synthesis"
        assert "产品: 酱牛肉 · 销售收入: 1,619" in result["answer"]
        assert state.reads and {(uid, owner) for uid, owner, *_ in state.reads} == {(UPLOAD, factory)}
        assert "酱牛肉" in state.plans[0] and ALTERNATE["产品"] not in state.plans[0]
        assert not state.prompts
        synthesize.assert_not_awaited()
    else:
        assert result["source"] == "comprehensive_synthesis" and result["answer"] == OLD_ANSWER
        assert synthesize.await_args.args[:2] == (factory, QUESTION)
        assert not state.reads and not state.prompts
    if source == "system":
        state.factory_inputs.assert_awaited_once_with("F006", QUESTION, "zh-CN")
        assert synthesize.await_args.kwargs["factory_production"] is state.factory_source
    else:
        state.factory_inputs.assert_not_awaited()
    auto_pick.assert_not_awaited()
    legacy_cache.assert_not_awaited()


async def test_answer_cache_isolated_between_owned_uploads(route):
    client, state, *_ = route
    other = await post(client, {**SELECTED, "sheet_id": "5555"})
    chosen = await post(client, SELECTED)
    reused = await post(client, SELECTED)
    assert "产品: 其他表的菜品 · 销售收入: 79,123" in other["answer"] and not other["cacheHit"]
    assert chosen["answer"] == reused["answer"] and "酱牛肉 · 销售收入: 1,619" in chosen["answer"]
    assert "其他表的菜品" not in chosen["answer"] and "79,123" not in chosen["answer"]
    assert not chosen["cacheHit"] and reused["cacheHit"]
    assert reused["cacheToken"] == chosen["cacheToken"] != other["cacheToken"]
    assert len(state.plans) == 2 and not state.prompts


@pytest.mark.parametrize("interruption", ["none", "other-upload", "system"])
async def test_selected_session_keeps_first_turn_excluding_interleaved_sources(route, monkeypatch, interruption):
    client, state, synthesize, *_ = route
    synthesize.return_value.answer = "系统口径金额为980001。"
    db = _IdentityContractPool()
    fetchval = db.conn.fetchval

    async def find_previous(sql, *args):
        if "FOR UPDATE" in sql:
            return None  # Each POST below has a new turn ID.
        return await fetchval(sql, *args)

    monkeypatch.setattr(db.conn, "fetchval", find_previous)
    init = chat_session_service.ChatSessionService.__init__
    monkeypatch.setattr(chat_session_service.ChatSessionService, "__init__", lambda self, _: init(self, db))
    row_key = ("F006", 42, "selected-source")
    db.conn.rows[row_key] = {
        "parent_upload_id": UPLOAD, "parent_query": "旧问题", "parent_answer_summary": "旧数字702389。",
        "turns_history": json.dumps([{"q": "旧问题", "a_summary": "旧数字702389。"}]), "turn_count": 1,
    }

    async def ask(question, source):
        result = await post(client, {**source, "query": question, "session_id": row_key[-1], "turn_id": str(uuid4())})
        assert result["success"] and not result.get("incompleteReason"), result
        return result

    await ask("概述首轮产品记录", SELECTED)
    await ask("看看第二轮产品记录", SELECTED)
    if interruption == "other-upload":
        await ask("概述其他表记录", {**SELECTED, "sheet_id": "5555"})
    elif interruption == "system":
        await ask("综合分析生产", {})
    final = await ask("回到第一轮那个产品", SELECTED)

    latest = state.plans[-1]
    assert "概述首轮产品记录" in latest and "看看第二轮产品记录" in latest
    assert "酱牛肉 · 销售收入: 1,619" in final["answer"]
    assert all(marker not in latest + final["answer"] for marker in ("79,123", "79123", "980001", "702389"))
    turns = json.loads(db.conn.rows[row_key]["turns_history"])
    assert "upload_id" not in turns[0]  # Legacy row is retained but excluded from the prompt.
    assert [turn["upload_id"] for turn in turns[1:]] == {
        "none": [UPLOAD, UPLOAD, UPLOAD],
        "other-upload": [UPLOAD, UPLOAD, 5555, UPLOAD],
        "system": [UPLOAD, UPLOAD, None, UPLOAD],
    }[interruption]


@pytest.mark.parametrize("stream", [True, False], ids=["sse", "json"])
async def test_selected_browser_history_is_checked_per_message(route, stream):
    client, state, *_ = route
    history = [
        {"role": "user", "content": "同表上一轮问了销量", "upload_id": UPLOAD},
        {"role": "assistant", "content": "同表上一轮销量217。", "upload_id": UPLOAD},
        {"role": "assistant", "content": "另一张表的数字702985。", "upload_id": 5555},
        {"role": "assistant", "content": "未标注的旧数字702389。"},
        {"role": "assistant", "content": "系统数据790015。", "upload_id": None},
    ]
    result = await post(client, {**SELECTED, "context": {"history": history}}, stream=stream)
    assert result["success"]
    [prompt] = state.plans
    assert "790015" not in prompt and "702389" not in prompt and "702985" not in prompt
    assert "同表上一轮问了销量" in prompt
    assert "同表上一轮销量217。" not in prompt
    assert all(marker not in result["answer"] for marker in ("790015", "702389", "702985"))


@pytest.mark.parametrize("stream", [True, False], ids=["sse", "json"])
async def test_empty_selected_table_cannot_use_other_rows_or_query_only_model(route, stream):
    client, state, synthesize, auto_pick, legacy_cache = route
    state.rows = []
    result = await post(client, {**SELECTED, "data": [ALTERNATE]}, stream=stream)
    assert "暂无可分析的数据" in result["answer"]
    assert not state.prompts and not state.insight_rows
    assert state.reads and set(state.reads) == {(UPLOAD, "F006")}
    synthesize.assert_not_awaited()
    auto_pick.assert_not_awaited()
    legacy_cache.assert_not_awaited()


async def test_non_stream_fallback_reads_selected_upload_even_if_inline_rows_are_present(route):
    client, state, *_ = route
    result = await post(client, {**SELECTED, "data": [ALTERNATE]}, stream=False)
    assert result["success"] and "产品: 酱牛肉 · 销售收入: 1,619" in result["answer"]
    assert all(f"产品: {row['产品']}" in result["answer"] for row in ROWS)
    assert "其他表的菜品" not in result["answer"] and "79,123" not in result["answer"]
    assert not state.insight_rows and set(state.reads) == {(UPLOAD, "F006")}


@pytest.mark.parametrize("stream", [True, False], ids=["sse", "json"])
async def test_cross_tenant_sheet_is_rejected_before_routing(route, stream):
    client, state, synthesize, auto_pick, *_ = route
    response = await post(client, {"sheet_id": str(UPLOAD)}, factory="ANOTHER-TENANT", stream=stream, status=404)
    assert response.get("detail", response.get("message")) == "UPLOAD_NOT_FOUND"
    assert not state.reads
    synthesize.assert_not_awaited()
    auto_pick.assert_not_awaited()
