"""Keep selected Ask uploads isolated at the authenticated HTTP entry points."""

import json
from pathlib import Path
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
    state = SimpleNamespace(upload_id=UPLOAD, rows=ROWS, reads=[], prompts=[], plans=[], insight_rows=[], insight_contexts=[])

    class Connection(FakeConn):
        async def fetchrow(self, sql, *args):
            if "WHERE id = $1 AND factory_id = $2" in sql:
                if args[0] == state.upload_id and args[1] in {"F006", "RESTAURANT-DEFAULT"}:
                    return {"id": state.upload_id}
                if args == (5555, "F006"):
                    return {"id": 5555}
                return None
            if "SELECT id FROM smart_bi_pg_excel_uploads" in sql:
                return {"id": 5555}
            return None

        async def fetch(self, sql, *args):
            if "array_agg(fd.original_name" in sql and hasattr(state, "catalog"):
                assert args == ("F006",)
                return state.catalog
            if "SELECT d.row_data" in sql:
                state.reads.append(args)
            return await super().fetch(sql, *args)

    async def pool():
        field_meta = getattr(state, "field_meta", fields(state.rows or ROWS))
        return _Pool(Connection({state.upload_id: (state.rows, field_meta), 5555: ([ALTERNATE], fields([ALTERNATE]))}, []))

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
        if getattr(state, "plan", None):
            return json.dumps(state.plan, ensure_ascii=False)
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
        expected = {"unavailable": "provider_incomplete", "tie": "choose_upload"}.get(decision, "no_matching_upload")
        assert events["done"]["success"] is False and events["done"]["incompleteReason"] == expected
        if decision == "tie":   # 拿不准: 把两张候选表列给用户选, 不是只说「无法确定」
            assert "产品经营" in events["done"]["answer"] and "工时" in events["done"]["answer"]
            assert events["done"]["uploadChoices"] == [UPLOAD, 5555]
        else:
            assert "uploadChoices" not in events["done"]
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


@pytest.mark.parametrize("locale,question,value", [
    ("zh-CN", "酱牛肉的销售收入占全部产品销售收入的比例是多少？", "17.24%"),
    ("en-US", "How much of overall revenue, as a percentage, was attributable to the product 酱牛肉?", "17.24%"),
    ("it-IT", "Quanto incide sulle vendite totali, in percentuale, il prodotto 酱牛肉?", "17,24%"),
])
@pytest.mark.parametrize("sales_tables", [1, 2])
async def test_auto_upload_large_catalog_revenue(route, monkeypatch, locale, question, value, sales_tables):
    from common import llm_router

    client, state, *_ = route
    product, amount, target = "产品", "销售收入(万元)", "酱牛肉"
    state.rows = [{product: target, amount: 161.9}, {product: "其他产品", amount: 777.1}]
    state.catalog = [
        {"id": uid, "sheet_name": "销售汇总", "file_name": "销售.xlsx", "row_count": 2,
         "field_names": [product, amount], "measure_names": ["revenue", amount]}
        for uid in (UPLOAD, 5555)[:sales_tables]
    ] + [
        {"id": uid, "sheet_name": "工时记录", "file_name": "工时.xlsx", "row_count": 100,
         "field_names": ["日期", "工作分钟"], "measure_names": ["工作分钟"]}
        for uid in range(6000, 6190 - sales_tables)
    ]

    async def choose(messages, choices, *, name):
        context = json.loads(messages[-1]["content"])
        assert context["question"] == question
        if name == "upload_measure_requirement":
            return {"revenue": 0.99, "other": 0.01}
        assert name == "upload_table"
        assert len(context["tables"]) == sales_tables
        assert all(table["columns"] == [product, amount] for table in context["tables"].values())
        if sales_tables == 2:
            return {"table_1": 0.48, "table_2": 0.47, "none": 0.05}
        return {"table_1": 0.99, "none": 0.01}

    async def plan(*args, **kwargs):
        return json.dumps({"intent": "compute", "publish": "exact", "operation": {
            "kind": "share", "numerator": {"col": amount, "filters": [{"col": product, "op": "==", "value": target}]},
            "denominator": {"col": amount},
        }})

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", plan)
    result = await client.post("/api/chat/general-analysis-stream", json={"query": question, "auto_select_upload": True},
                               headers={**headers("F006", stream=True), "Accept-Language": locale})
    assert result.status_code == 200
    events = dict(_parse_sse(result.text))
    if sales_tables == 1:
        assert events.get("data_source", {}).get("uploadId") == UPLOAD, events["done"]
        assert events["done"]["success"] and value in events["done"]["answer"]
        assert state.reads and {(uid, owner) for uid, owner, *_ in state.reads} == {(UPLOAD, "F006")}
    else:
        assert events["done"]["incompleteReason"] == "ambiguous_upload", events["done"]
        expected = {"zh-CN": "2 张表含销售收入字段", "en-US": "2 tables contain sales revenue fields",
                    "it-IT": "2 tabelle contengono campi di ricavi"}
        assert expected[locale] in events["done"]["answer"]
        assert not events["done"]["success"] and "data_source" not in events and not state.reads


@pytest.mark.parametrize("preaggregated", [True, False])
async def test_upload_missing_count_distinguishes_event_totals_from_rows(route, preaggregated):
    client, state, *_ = route
    col = "未写面粉批号趟次" if preaggregated else "面粉批号"
    cells = ["0", "2", "5"] if preaggregated else [None, "TEST-A", " "]
    state.rows = [{"日期": f"2025-02-{i:02}", "和面趟次": 8, col: cell} for i, cell in enumerate(cells, 1)]
    state.field_meta = [("日期", False, False, True), ("和面趟次", True, False, False), (col, False, True, False)]
    state.plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "missing_count", "col": col, "predicate": "present" if preaggregated else "is_null",
    }}
    result = await post(client, {**SELECTED, "query": "有多少面粉没写批号？"})
    assert result["source"] == "upload_bound_facts"
    if preaggregated:
        assert sum(map(int, cells)) == 7
        assert result.get("incompleteReason") == "no_usable_plan", result
        assert "汇总" in result["answer"] and "= 3 行" not in result["answer"] and not result["charts"]
    else:
        assert "= 2 行" in result["answer"] and not result.get("incompleteReason"), result


async def test_upload_cache_recomputes_count_when_calculation_source_changes(route, monkeypatch):
    from common import smartbi_analysis_cache
    from smartbi.services import row_level_qa

    client, state, *_ = route
    col = "面粉批号"
    state.rows = [{col: value} for value in (None, "TEST-A", "-")]
    state.plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "missing_count", "col": col, "predicate": "is_null",
    }}
    body = {**SELECTED, "query": "有多少面粉没写批号？"}

    first = await post(client, body)
    warm = await post(client, body)
    assert first["source"] == "upload_bound_facts" and first["uploadId"] == UPLOAD
    assert first["cacheHit"] is False and "= 1 行" in first["answer"]
    assert warm["cacheHit"] is True and warm["answer"] == first["answer"]
    assert warm["cacheToken"] == first["cacheToken"] and len(state.plans) == 1

    # Simulate a new deployment that also treats the placeholder as a missing lot.
    apply_filter = row_level_qa._apply_filter

    def count_placeholder_as_missing(frame, condition, **kwargs):
        selected = apply_filter(frame, condition, **kwargs)
        if condition["col"] == col and condition["op"] == "is_null":
            selected |= frame[col].eq("-")
        return selected

    monkeypatch.setattr(row_level_qa, "_apply_filter", count_placeholder_as_missing)
    monkeypatch.setattr(smartbi_analysis_cache, "UPLOAD_CALCULATION_SCHEMA_VERSION", "new-calculation-source")
    fresh = await post(client, body)
    assert fresh["cacheHit"] is False, fresh
    assert fresh["source"] == "upload_bound_facts" and fresh["uploadId"] == UPLOAD
    assert "= 2 行" in fresh["answer"] and len(state.plans) == 2
    assert fresh["cacheToken"] != first["cacheToken"]

    warm_new = await post(client, body)
    assert warm_new["cacheHit"] is True and warm_new["answer"] == fresh["answer"]
    assert warm_new["cacheToken"] == fresh["cacheToken"] and len(state.plans) == 2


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
async def test_bound_default_does_not_substitute_system_or_inline_preview(route, stream):
    client, state, synthesize, *_ = route
    result = await post(client, {"sheet_id": str(UPLOAD), "source_scope": "default_upload",
                                 "data": [ALTERNATE]}, factory="RESTAURANT-DEFAULT", stream=stream)
    print(f"default source: {result.get('source')}, reads={state.reads}, answer={result.get('answer')}")
    assert result["uploadId"] == UPLOAD
    assert "1,619" in result["answer"] and "79,123" not in result["answer"]
    assert state.reads and set(state.reads) == {(UPLOAD, "RESTAURANT-DEFAULT")}
    synthesize.assert_not_awaited()


SALES_ROWS = [
    dict(zip(("月份", "产品", "渠道", "销售额(元)", "成本(元)", "销量(件)"), values))
    for values in (
        ("2026-09", "松子脆", "门店", 1200, 720, 24),
        ("2026-09", "柚香片", "网店", 600, 360, 12),
        ("2026-09", "紫米丸", "门店", 200, 140, 5),
        ("2026-10", "松子脆", "网店", 800, 440, 16),
        ("2026-10", "柚香片", "门店", 1000, 580, 20),
        ("2026-10", "紫米丸", "网店", 200, 120, 4),
    )
]


def where(col, value):
    return {"col": col, "op": "==", "value": value}


def amount(func, col):
    return {"func": func, "name": col, "col": col}


DIFFERENCE = {"func": "difference", "name": "毛利额", "left": "销售额(元)", "right": "成本(元)"}
OCTOBER, SEPTEMBER = (where("月份", f"2026-{month}") for month in ("10", "09"))


@pytest.mark.parametrize("question,week", [
    ("W41 计划完成了多少品项", "2026-W41"),
    ("W50 计划达成率多少", "2026-W50"),
])
async def test_automatic_weekly_plan_entry(route, monkeypatch, question, week):
    from common import llm_router
    from smartbi.services.row_level_qa import _PLAN_CACHE

    _PLAN_CACHE.clear()
    client, state, synthesize, *_ = route
    state.upload_id = 5335
    planned, done = "原表计划品项数", "已产出计划品项数"
    state.rows = [
        {"周": f"2026-W{idx}", planned: p, done: d, "计划外生产品项数": extra,
         "计划品项达成率": rate, "实产良品kg": kg}
        for idx, p, d, extra, rate, kg in [
            (40, 12, 9, 0, .75, 36126.8), (41, 32, 22, 3, .6875, 77893.6),
            (42, 0, 0, 0, None, 75153.5), (43, 16, 13, 2, .8125, 68870.6),
            (44, 15, 11, 4, .7333, 59228.8),
        ]
    ]
    state.plan = {"intent": "compute", "publish": "exact",
                  "filters": [{"col": "周", "op": "==", "value": week}],
                  "metrics": [{"name": col, "func": "sum", "col": col} for col in (done, planned)]}
    monkeypatch.setattr(upload_auto_select, "load_candidates", AsyncMock(return_value=[
        upload_auto_select.UploadCandidate(5335, "计划品项达成率_按周", field_names=list(state.rows[0])),
        upload_auto_select.UploadCandidate(5555, "销售", field_names=list(ALTERNATE)),
    ]))

    async def choose(messages, choices, *, name):
        assert name == "upload_table"
        assert json.loads(messages[-1]["content"])["question"] == question
        return {"table_1": .98, "table_2": .01, "none": .01}

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    response = await client.post("/api/chat/general-analysis-stream",
                                 json={"query": question, "auto_select_upload": True},
                                 headers=headers("F006", stream=True))
    assert response.status_code == 200
    events = dict(_parse_sse(response.text))
    assert events["data_source"]["uploadId"] == 5335
    assert set(state.reads) == {(5335, "F006")}
    synthesize.assert_not_awaited()
    answer = events["done"]["answer"]
    print(question, answer)
    if week == "2026-W41":
        assert f"{done} (周 == 2026-W41) = 22.00" in answer
        assert f"{planned} (周 == 2026-W41) = 32.00" in answer
        assert "77,893" not in answer and "77893" not in answer
    else:
        assert "没有 2026-W50 的数据" in answer and "2026-W40–W44" in answer
        assert "22" not in answer and "68.75" not in answer


@pytest.mark.parametrize("question,automatic,plan,expected", [
    pytest.param("九月按商品汇总销量，第一名是谁、几件？", False,
                 {"filters": [SEPTEMBER], "group_by": ["产品"], "metrics": [amount("sum", "销量(件)")],
                  "sort_by": "销量(件)", "limit": 1}, ("松子脆", "24"), id="Q09"),
    pytest.param("柚香片两个月合计花了多少元成本？", False,
                 {"filters": [where("产品", "柚香片")], "metrics": [amount("sum", "成本(元)")]},
                 ("940",), id="Q10"),
    pytest.param("十月门店销售额扣除成本剩多少？", False,
                 {"filters": [OCTOBER, where("渠道", "门店")], "metrics": [DIFFERENCE]}, ("420",), id="Q12"),
    pytest.param("按商品列出销售额减成本的毛利额。", False,
                 {"group_by": ["产品"], "metrics": [DIFFERENCE]},
                 ("产品=松子脆 = 840.00 元", "产品=柚香片 = 660.00 元", "产品=紫米丸 = 140.00 元"), id="Q16"),
    pytest.param("十月份成本合计多少元？", False,
                 {"filters": [OCTOBER], "metrics": [amount("sum", "成本(元)")]}, ("1,140",), id="Q19-selected"),
    pytest.param("十月有几条销售明细？", False,
                 {"filters": [OCTOBER], "metrics": [{"func": "count_rows", "name": "销售明细"}]},
                 ("= 3 行",), id="Q24-selected"),
    pytest.param("按当前来源看，十月份合计成本是多少元？", True,
                 {"filters": [OCTOBER], "metrics": [amount("sum", "成本(元)")]}, ("1,140",), id="Q19"),
    pytest.param("以默认来源为准，哪种商品两个月的销售额最低，合计多少元？", True,
                 {"group_by": ["产品"], "metrics": [amount("sum", "销售额(元)")],
                  "sort_by": "销售额(元)", "descending": False, "limit": 1}, ("产品=紫米丸 = 400.00 元",), id="Q20"),
    pytest.param("默认来源中九月的全部成本合计多少元？", True,
                 {"filters": [SEPTEMBER], "metrics": [amount("sum", "成本(元)")]}, ("1,220",), id="Q22"),
    pytest.param("用默认数据，数一下十月有几条销售明细。", True,
                 {"filters": [OCTOBER], "metrics": [{"func": "count", "name": "销售明细"}]}, ("= 3 行",), id="Q24"),
])
async def test_common9_upload_sales_entry(route, monkeypatch, question, automatic, plan, expected):
    from common import llm_router
    from smartbi.services.row_level_qa import _PLAN_CACHE

    _PLAN_CACHE.clear()
    client, state, synthesize, *_ = route
    state.rows = SALES_ROWS
    state.plan = {"intent": "compute", "publish": "exact", **plan}
    synthesize.return_value.answer = "系统哨兵品，十月共有 73 个订单，生产成本 79123 元。"
    catalog = AsyncMock(return_value=[
        upload_auto_select.UploadCandidate(UPLOAD, "销售明细A", field_names=list(SALES_ROWS[0])),
        upload_auto_select.UploadCandidate(5555, "其他表", field_names=list(ALTERNATE)),
    ])
    monkeypatch.setattr(upload_auto_select, "load_candidates", catalog)

    async def choose(messages, choices, *, name):
        assert name == "upload_table"
        assert json.loads(messages[-1]["content"])["question"] == question
        return {"table_1": 0.98, "table_2": 0.01, "none": 0.01}

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    body = {"auto_select_upload": True} if automatic else SELECTED
    response = await client.post("/api/chat/general-analysis-stream", json={"query": question, **body},
                                 headers=headers("F006", stream=True))
    assert response.status_code == 200, response.text
    events = dict(_parse_sse(response.text))
    result = events["done"]
    print(f"{question}: {result['answer']} (upload={result.get('uploadId')}, reads={state.reads})")
    assert result["uploadId"] == UPLOAD
    assert result["sourceScope"] == ("automatic_upload" if automatic else "current_upload")
    assert all(value in result["answer"] for value in expected)
    assert all(value not in result["answer"] for value in ("系统哨兵品", "79,123", "73 个订单"))
    if plan["metrics"][0]["func"] == "difference":
        assert "差额" in result["answer"] and "−" in result["answer"] and "%" not in result["answer"]
    if automatic:
        assert events["data_source"]["uploadId"] == UPLOAD
        catalog.assert_awaited_once()
    assert state.reads and set(state.reads) == {(UPLOAD, "F006")}
    synthesize.assert_not_awaited()


@pytest.mark.parametrize("visible", [True, False], ids=["Q38-visible", "Q38-missing"])
async def test_common9_chart_context_entry(route, monkeypatch, visible):
    from common import llm_router

    client, _, synthesize, *_ = route
    session = str(uuid4())
    question = "上张图里渠道指的是什么？"
    received = []

    async def choose(messages, choices, *, name):
        assert name == "ask_chart_context"
        assert [key for key, _ in choices] == ["chart_categories", "other"]
        payload = json.loads(messages[-1]["content"])
        assert payload["question"] == question
        received.append(payload["displayed_chart"])
        return {"chart_categories": 0.97, "other": 0.03}

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    context = {"session_id": session, "upload_id": None}
    if visible:
        context["chart"] = {"dimension": "渠道", "categories": ["门店", "网店"],
                            "series": [{"name": "销售额", "values": [1200, 1200]}]}
    result = await post(client, {"query": question, "session_id": session, "chart_context": context}, stream=False)
    print(f"chart visible={visible}, handled={result.get('chartContextHandled')}: {result['answer']}")
    assert result["chartContextHandled"] is True
    assert result["success"] is visible
    if visible:
        assert "渠道" in result["answer"] and "门店、网店" in result["answer"]
    else:
        assert "没有生成可见图表" in result["answer"] and "门店" not in result["answer"]
    assert (received[0] is not None) == visible
    synthesize.assert_not_awaited()


JAVA_ASK_CHART_PROBE = Path(__file__).parent / "fixtures" / "java_ask_chart_probe_request.json"


@pytest.mark.parametrize("prices", [True, False], ids=["price-visible", "price-hidden"])
async def test_java_sse_ask_chart_probe_body_is_handled(route, monkeypatch, prices):
    """The exact body Java's SseStreamingService.resolveAskChart serializes (pinned by the Java test)."""
    from common import llm_router

    client, _, synthesize, *_ = route
    body = json.loads(JAVA_ASK_CHART_PROBE.read_text(encoding="utf-8"))
    assert "sheet_id" not in body and set(body["context"]) == {"ask_chart_probe"}
    decisions = []

    async def choose(messages, choices, *, name):
        decisions.append(name)
        return {"chart_categories": 0.97, "other": 0.03}

    async def grant(_request):
        return prices

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    monkeypatch.setattr(chat, "can_view_insight_prices", grant)
    response = await client.post("/api/chat/general-analysis", json=body, headers=headers("F006", stream=False))
    print(f"java probe prices={prices}: {response.status_code} {response.text}")
    assert response.status_code == 200, response.text
    result = response.json()
    if prices:
        assert result["success"] is True and result["chartContextHandled"] is True
        assert "渠道" in result["answer"] and "门店、网店" in result["answer"]
        assert decisions == ["ask_chart_context"]
    else:
        assert result["success"] is False and result["chartContextHandled"] is False
        assert "门店" not in json.dumps(result, ensure_ascii=False) and "1234" not in result["answer"]
        assert "权限" in result["answer"]
        assert decisions == []
    synthesize.assert_not_awaited()


async def test_q12_rejects_a_planner_quotient_even_when_claimed_exact(route, monkeypatch):
    client, state, *_ = route
    state.rows = SALES_ROWS
    question = "十月门店销售额扣除成本剩多少？"
    plan = {"intent": "compute", "publish": "exact", "filters": [OCTOBER, where("渠道", "门店")],
            "metrics": [{"func": "ratio", "name": "销售额与成本比", "num": ["销售额(元)"], "den": ["成本(元)"]}]}
    verified = []

    async def decide(_self, prompt, _system, **_kwargs):
        if prompt.startswith("{"):
            candidate = json.loads(prompt)["candidates"][0]
            verified.append(candidate["operation"])
            return '{"decision":"no_match","selections":[]}'
        return json.dumps(plan, ensure_ascii=False)

    monkeypatch.setattr(chat, "_select_upload_facts", decide)
    result = await post(client, {**SELECTED, "query": question}, stream=False)
    print(f"Q12 invalid quotient: verification={verified}, answer={result['answer']}")
    assert verified == ["ratio"]
    assert "未能计算所问指标" in result["answer"]
    assert "172" not in result["answer"] and "%" not in result["answer"]


@pytest.mark.parametrize("stream", [True, False], ids=["sse", "json"])
async def test_cross_tenant_sheet_is_rejected_before_routing(route, stream):
    client, state, synthesize, auto_pick, *_ = route
    response = await post(client, {"sheet_id": str(UPLOAD)}, factory="ANOTHER-TENANT", stream=stream, status=404)
    assert response.get("detail", response.get("message")) == "UPLOAD_NOT_FOUND"
    assert not state.reads
    synthesize.assert_not_awaited()
    auto_pick.assert_not_awaited()
