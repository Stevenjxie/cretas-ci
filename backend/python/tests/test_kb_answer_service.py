"""⑥ 通用问答 = 大模型 + 知识库检索: 引用、无依据、数字出处。检索用真实条目文本, 模型是桩。"""
import asyncio
import importlib.util
import json
import logging
import sys
from pathlib import Path

import pytest

from llm.kb_answer import service
from llm.kb_answer.service import KbDoc, LlmReply, NO_BASIS_TEXT, answer_question

# 召回条目取自 scripts/food-kb 里 2026-12-01 起施行的新口径文本 (test_food_kb_recall_rules 同一来源)
RECALL_DOC = KbDoc(
    id=101, title="食品召回管理办法 - 三级召回制度", source="总局令122号",
    content="一级召回：食品生产经营者应当在知悉食品安全风险后24小时内启动召回，并在10日内完成召回。"
            "本办法自2026年12月1日起施行。")
OTHER_DOC = KbDoc(id=102, title="冷链运输温度要求", content="冷冻食品运输温度应不高于-18℃。")


def run(coro):
    return asyncio.run(coro)


def retrieve_returning(*docs):
    async def retrieve(question):
        return list(docs)
    return retrieve


def chat_returning(text):
    calls = []

    async def chat(system, user):
        calls.append((system, user))
        return LlmReply(text, "mac-mini", "qwen3.8:27b", 321, 45)
    chat.calls = calls
    return chat


def test_recall_question_cites_the_right_entry_and_numbers_come_from_it():
    chat = chat_returning("一级召回应在知悉风险后24小时内启动、10日内完成[101]。")
    result = run(answer_question("一级召回多久内要启动", retrieve_returning(RECALL_DOC, OTHER_DOC), chat))
    assert result.grounded and result.hit and result.reason == "ok"
    assert [c["id"] for c in result.citations] == [101]
    assert "[1]《食品召回管理办法 - 三级召回制度》" in result.answer
    assert "24小时" in result.answer and "10日" in result.answer
    assert result.model == "qwen3.8:27b" and (result.input_tokens, result.output_tokens) == (321, 45)
    # 条目原文真的送进了模型 (阳性对照: 不是凭记忆答)
    assert "24小时内启动" in chat.calls[0][1]


def test_no_hits_answers_no_basis_and_never_calls_the_model():
    chat = chat_returning("不应被调用[101]")
    result = run(answer_question("今天火星天气怎么样", retrieve_returning(), chat))
    assert result.answer == NO_BASIS_TEXT and not result.hit and not result.grounded
    assert result.reason == "no_hits" and chat.calls == []


def test_model_says_no_basis_is_passed_through_as_no_basis():
    result = run(answer_question("q", retrieve_returning(OTHER_DOC), chat_returning("NO_BASIS")))
    assert result.answer == NO_BASIS_TEXT and result.hit and not result.grounded
    assert result.reason == "model_no_basis"


def test_answer_without_a_valid_citation_is_rejected():
    for text in ("一级召回24小时内启动。", "一级召回24小时内启动[999]。"):
        result = run(answer_question("q", retrieve_returning(RECALL_DOC), chat_returning(text)))
        assert result.answer == NO_BASIS_TEXT and result.reason == "no_valid_citation"


def test_number_not_in_cited_entry_is_rejected_even_if_it_is_in_another_retrieved_entry():
    # 48 小时不在 101 里; -18 在 102 里但 102 没被引用 -> 都不能用
    for text in ("一级召回应在48小时内启动[101]。", "一级召回应在24小时内启动，冷冻-18℃[101]。"):
        result = run(answer_question("q", retrieve_returning(RECALL_DOC, OTHER_DOC), chat_returning(text)))
        assert result.answer == NO_BASIS_TEXT and result.reason == "numbers_not_in_sources", text


def test_revision_timeout_preserves_the_numeric_refusal(monkeypatch):
    monkeypatch.setattr(service, "NUMERIC_REVISION_TIMEOUT_S", 0.01)
    calls = 0

    async def chat(system, user):
        nonlocal calls
        calls += 1
        if calls == 2:
            await asyncio.Event().wait()
        return LlmReply("召回须在48小时内启动[101]。", "mac-mini", "qwen3.8:27b")

    result = run(answer_question("召回什么时候启动？", retrieve_returning(RECALL_DOC), chat))

    assert calls == 2
    assert result.answer == NO_BASIS_TEXT and result.reason == "numbers_not_in_sources"


def test_model_gate_refuses_qwen38_flash_and_unlisted_aliyun_models():
    for provider, model in (("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max"),
                            ("aliyun_c_vl", "qwen3.7-flash"), ("openai", "gpt-5")):
        with pytest.raises(ValueError):
            service.assert_model_allowed(provider, model)
    service.assert_model_allowed("mac-mini", "qwen3.8:27b")
    service.assert_model_allowed("aliyun_b_vl", "qwen4-max")


@pytest.mark.parametrize("provider", ["mac-mini", "aliyun_a_vl", "aliyun_b_vl", "aliyun_c_vl"])
@pytest.mark.parametrize("model", ["qwen3.8-flash", "qwen3.8-flash-2026-10-01", "Qwen3.8-Flash-latest"])
def test_qwen38_flash_and_suffixed_variants_are_refused_by_the_shared_denylist(provider, model):
    """qwen3.8-flash 任何账号任何写法都禁(Steve 11-25/11-30); 判定必须来自路由同一份禁用名单, 不是本地精确名单。
    match 钉住拒绝理由: 阿里云账号上就算白名单也会拒, 但理由不同, 本地名单退化时这里会红。"""
    with pytest.raises(ValueError, match="model not allowed"):
        service.assert_model_allowed(provider, model)


def test_workspace_decision_model_is_not_a_chat_model():
    """decision-model 在 B/C 白名单里, 但只走工作空间原生决策接口, 知识库问答的聊天调用不得选它。"""
    from common.llm_router import ALIYUN_DECISION_PAIRS
    assert ALIYUN_DECISION_PAIRS
    for provider, model in ALIYUN_DECISION_PAIRS:
        with pytest.raises(ValueError, match="workspace-only"):
            service.assert_model_allowed(provider, model)
    # 阳性对照: 同账号的聊天型号照常放行
    service.assert_model_allowed("aliyun_b_vl", "kimi-k3.1-pro")
    for account in ("aliyun_a_vl", "aliyun_c_vl"):
        with pytest.raises(ValueError, match="not in allowlist"):
            service.assert_model_allowed(account, "kimi-k3.1-pro")


def test_route_is_internal_only_and_registered():
    from fastapi.testclient import TestClient
    from fastapi import FastAPI
    from llm.api.kb_answer import router
    import auth_middleware
    assert "/api/llm/kb-answer" in auth_middleware.INTERNAL_ONLY_PATHS
    app = FastAPI()
    app.include_router(router, prefix="/api/llm")
    assert TestClient(app).post("/api/llm/kb-answer", json={"question": "x"}).status_code == 401


def test_endpoint_uses_public_regulation_threshold_and_reports_no_hit(monkeypatch):
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from food_kb.services import knowledge_retriever
    from llm.api.kb_answer import router

    calls = []

    class Retriever:
        def is_ready(self):
            return True

        async def retrieve(self, **kwargs):
            calls.append(kwargs)
            return []

    monkeypatch.setattr(knowledge_retriever, "get_knowledge_retriever", lambda: Retriever())
    app = FastAPI()

    @app.middleware("http")
    async def internal(request: Request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)

    app.include_router(router, prefix="/api/llm")
    response = TestClient(app).post("/api/llm/kb-answer", json={"question": "普通问题"})
    assert response.status_code == 200
    assert response.json()["reason"] == "no_hits"
    assert calls == [{"query": "普通问题", "top_k": 5, "similarity_threshold": 0.55,
                      "public_regulations_only": True, "include_expired": True}]


@pytest.mark.parametrize("revision,grounded", [
    ("食品召回实行三级召回制度[101]。", True),
    ("食品召回实行五级召回制度[101]。", False),
    ("食品召回实行三级召回制度[999]。", False),
])
def test_regulatory_endpoint_rechecks_revision_of_unsupported_premise(monkeypatch, revision, grounded):
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from llm.api.kb_answer import router

    calls = []
    replies = iter(["食品召回实行三级召回制度，不存在四级召回[101]。", revision])

    async def chat(system, user, shadow):
        assert not shadow
        calls.append((system, user))
        return LlmReply(next(replies), "mac-mini", "qwen3.8:27b")

    document = KbDoc(101, "食品召回管理办法", "食品召回实行三级召回制度。")
    monkeypatch.setattr(service, "food_kb_retrieve", retrieve_returning(document))
    monkeypatch.setattr(service, "configured_chat", chat)
    app = FastAPI()

    @app.middleware("http")
    async def local_internal_auth(request: Request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)

    app.include_router(router, prefix="/api/llm")
    response = TestClient(app).post("/api/llm/kb-answer", json={"question": "四级召回有什么要求？"})

    assert response.status_code == 200
    data = response.json()
    assert data["grounded"] is grounded
    assert len(calls) == 2
    assert calls[0][1] == calls[1][1]
    assert "上一稿含有引用原文未支持的数字" in calls[1][0]
    if grounded:
        assert data["answer"].startswith("食品召回实行三级召回制度[1]。")
        assert [citation["id"] for citation in data["citations"]] == [101]
    else:
        assert data["answer"] == NO_BASIS_TEXT
        assert data["citations"] == []


def _post_with_failing_revision(monkeypatch, failure, shadow=False):
    """HTTP 入口: 第一稿含无据数字 (48 小时), 第二次 (修订) 调用抛 failure。"""
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from llm.api.kb_answer import router

    calls = []

    async def chat(system, user, shadow):
        calls.append(system)
        if len(calls) == 2:
            raise failure
        return LlmReply("召回须在48小时内启动[101]。", "mac-mini", "qwen3.8:27b")

    monkeypatch.setattr(service, "food_kb_retrieve", retrieve_returning(RECALL_DOC))
    monkeypatch.setattr(service, "configured_chat", chat)
    app = FastAPI()

    @app.middleware("http")
    async def local_internal_auth(request: Request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)

    app.include_router(router, prefix="/api/llm")
    body = {"question": "召回什么时候启动？", "shadow": shadow}
    return TestClient(app).post("/api/llm/kb-answer", json=body), calls


def _provider_5xx():
    import httpx
    request = httpx.Request("POST", "https://provider.invalid/v1/chat/completions")
    return httpx.HTTPStatusError("503 Service Unavailable", request=request,
                                 response=httpx.Response(503, request=request))


def _chain_exhausted():
    from common.llm_router import LLMChainExhausted
    return LLMChainExhausted("kb_answer", ["aliyun_b_vl: HTTP 500"])


@pytest.mark.parametrize("make_failure", [
    lambda: ConnectionError("connection reset by peer"),
    _provider_5xx,
    _chain_exhausted,
    lambda: RuntimeError("incomplete answer"),
], ids=["connection_error", "provider_http_503", "chain_exhausted", "incomplete_answer"])
def test_regulatory_endpoint_keeps_the_refusal_when_the_revision_call_fails(monkeypatch, caplog, make_failure):
    failure = make_failure()
    with caplog.at_level(logging.WARNING, logger="llm.kb_answer.service"):
        response, calls = _post_with_failing_revision(monkeypatch, failure)

    assert len(calls) == 2 and "上一稿含有引用原文未支持的数字" in calls[1]  # 阳性对照: 修订真的被调用并失败
    assert response.status_code == 200, response.text
    data = response.json()
    assert data["answer"] == NO_BASIS_TEXT and data["reason"] == "numbers_not_in_sources"
    assert data["grounded"] is False and data["citations"] == []
    assert "48" not in data["answer"]
    warnings = [r.getMessage() for r in caplog.records if r.getMessage().startswith("kb_answer_revision_failed ")]
    assert len(warnings) == 1 and f"error_type={type(failure).__name__} " in warnings[0]


@pytest.mark.parametrize("failure,outcome", [
    (service.shadow_gate.ShadowSkipped(), "skipped_busy"),
    (service.shadow_gate.ShadowPreempted(), "preempted"),
])
def test_shadow_control_signals_from_the_revision_call_still_answer_409(monkeypatch, failure, outcome):
    response, calls = _post_with_failing_revision(monkeypatch, failure, shadow=True)

    assert len(calls) == 2
    assert response.status_code == 409 and response.headers["X-Kb-Outcome"] == outcome


@pytest.mark.parametrize("question,doc,answer,source", [
    ("现行令一级召回时限",KbDoc(42108, "新令", "发现风险起24小时内启动。", "总局令第122号"), "发现风险起24小时内启动[42108]。", "总局令第122号"),
    ("旧令一级召回时限", KbDoc(900000001, "旧令", "知悉风险后24小时内启动。", "2015年第12号令"), "知悉风险后24小时内启动[900000001]。", "2015年第12号令"),
])
def test_version_citation_source_and_prompt(question, doc, answer, source):
    chat = chat_returning(answer)
    result = run(answer_question(question, retrieve_returning(doc), chat))
    assert result.grounded and result.citations == [{"id": doc.id, "title": doc.title, "source": source, "n": 1, "articles": []}]
    assert f"来源={source}" in chat.calls[0][1]
    assert "起算点" in chat.calls[0][0]


# ── N1 / N2: 数字校验 (中文数字、负号、数字+单位、方括号) ──

COLD_DOC = KbDoc(id=103, title="冷链运输温度要求", content="冷冻食品运输温度应不高于-18℃，冷藏食品为0-4℃；保质期三十天。")


def grounded(text, *docs):
    return run(answer_question("q", retrieve_returning(*docs), chat_returning(text)))


def test_n1_chinese_numerals_are_accepted_when_the_source_has_the_same_number_and_unit():
    ok = grounded("应在二十四小时内启动、十日内完成[101]。", RECALL_DOC)
    assert ok.grounded and ok.reason == "ok"
    assert grounded("保质期三十天[103]。", COLD_DOC).grounded            # 源里是中文数字, 答里是阿拉伯数字也行
    assert grounded("保质期30天[103]。", COLD_DOC).grounded


def test_n1_chinese_numerals_are_rejected_when_not_in_the_source():
    for text in ("应在四十八小时内启动[101]。", "应在二十四小时内启动，三十日内完成[101]。"):
        result = grounded(text, RECALL_DOC)
        assert result.reason == "numbers_not_in_sources", text


def test_n1_minus_sign_is_kept_and_a_range_dash_is_not_a_minus():
    assert grounded("冷冻运输温度应不高于-18℃[103]。", COLD_DOC).grounded
    assert grounded("冷藏为0-4℃[103]。", COLD_DOC).grounded            # 0-4 里的横线是范围, 4 不是 -4
    assert grounded("冷冻运输温度应不高于18℃[103]。", COLD_DOC).reason == "numbers_not_in_sources"  # 丢了负号
    assert grounded("冷藏为-4℃[103]。", COLD_DOC).reason == "numbers_not_in_sources"                 # 凭空多负号


def test_n1_number_and_unit_are_compared_together():
    assert grounded("应在24小时内启动[101]。", RECALL_DOC).grounded
    result = grounded("应在24日内启动[101]。", RECALL_DOC)             # 出处里 24 是小时, 不是日
    assert result.reason == "numbers_not_in_sources"
    assert grounded("应在10小时内完成[101]。", RECALL_DOC).reason == "numbers_not_in_sources"  # 10 是日


def test_n1_chinese_numeral_without_unit_is_not_a_number():
    assert grounded("一般应在24小时内启动[101]。", RECALL_DOC).grounded


def test_n2_bracket_number_is_a_citation_only_if_it_is_a_retrieved_entry_id():
    assert grounded("24小时内启动[101]，另见[102]。", RECALL_DOC, OTHER_DOC).grounded is True
    result = grounded("24小时内启动[101]，另见[7]。", RECALL_DOC, OTHER_DOC)   # 未知引用标记被删除
    assert result.grounded and "[7]" not in result.answer
    assert grounded("启动[101]，见[24]。", RECALL_DOC).grounded


# ── race-fix: 数字校验补全 (大写/千/个/英文单位/万/半/成/[id]+单位/单位归并) ──
from llm.kb_answer.numbers import first_unsupported  # noqa: E402

_PASS = [  # (回答, 出处, 说明): 同值同单位, 必须放行
    ("贰拾肆小时内", "24小时", "大写数字"),
    ("三千元", "3000元", "千"),
    ("三千元", "3千元", "千(源也是千)"),
    ("二十四个小时", "24小时", "个隔开数字和单位"),
    ("24h", "24小时", "h"), ("24H", "24小时", "H"), ("30min", "30分钟", "min"), ("30分", "30分钟", "分"),
    ("一万二千元", "12000元", "一万二千"), ("2百万元", "2000000元", "2百万"), ("3万元", "30000元", "万"),
    ("半小时", "0.5小时", "半"), ("一个半月", "1.5个月", "一个半月"), ("九成", "90%", "成"),
    ("[24]个月", "保质期24个月", "引用id恰好等于数字且后跟单位"),
    ("30日", "30天", "日=天"), ("-18度", "-18℃", "度=℃"), ("零下18度", "-18℃", "零下"), ("6个月", "6月", "月=个月"),
    ("3千克", "3公斤", "千克不是千倍数"),
]
_BLOCK = [  # 出处撑不住, 必须拦下
    ("贰拾伍小时内", "24小时", "大写数字错值"),
    ("三千元", "300元", "千错值"),
    ("二十四个月", "24小时", "个隔开, 单位不同"),
    ("24h", "24天", "h 单位不同"), ("25min", "30分钟", "min 错值"), ("30分", "30小时", "分 单位不同"),
    ("一万二千元", "1200元", "一万二千 错值"), ("2百万元", "200000元", "2百万 错值"),
    ("半小时", "1小时", "半 错值"), ("一个半月", "1个月", "一个半月 错值"), ("九成", "80%", "成 错值"),
    ("[24]个月", "保质期12个月", "[24]个月 按数字校验"),
    ("30日", "30小时", "日=天 但单位不同"), ("18度", "-18℃", "丢了负号"), ("6个月", "6年", "月≠年"),
]


@pytest.mark.parametrize("answer,source,why", _PASS)
def test_race_fix_number_forms_that_are_supported_pass(answer, source, why):
    assert first_unsupported(answer, source, {24}) is None, why


@pytest.mark.parametrize("answer,source,why", _BLOCK)
def test_race_fix_number_forms_that_are_unsupported_are_blocked(answer, source, why):
    assert first_unsupported(answer, source, {24}) is not None, why


def test_race_fix_citation_bracket_before_punctuation_is_still_a_citation():
    assert first_unsupported("见条目[24]。", "保质期12个月", {24}) is None
    assert first_unsupported("见条目[24]，", "保质期12个月", {24}) is None


def test_default_cloud_routes_and_checks_actual_model(monkeypatch):
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    from common import llm_router
    monkeypatch.delenv('KB_ANSWER_MODEL_BACKEND', raising=False)
    seen, holder, checked = {}, {}, []
    async def unexpected_local(*args, **kwargs):
        raise AssertionError('default must use cloud')
    monkeypatch.setattr(service, 'local_27b_chat', unexpected_local)
    monkeypatch.setattr(llm_router, 'begin_served_capture', lambda: holder)
    async def call(slot, payload, **kwargs):
        seen.update(slot=slot, **kwargs)
        holder['served_by'] = 'aliyun_b_vl/kimi-k3.1-pro'
        return {'choices': [{'message': {'content': '依据[101]'}, 'finish_reason': 'stop'}], 'usage': {'prompt_tokens': 3, 'completion_tokens': 4}}
    monkeypatch.setattr(llm_router, 'call_chain', call)
    monkeypatch.setattr(service, 'assert_model_allowed', lambda p, m: checked.append((p, m)))
    reply = run(service.configured_chat('system', 'user'))
    assert seen == {'slot': llm_router.SLOT.CHAT, 'chain': ['aliyun_a_vl', 'aliyun_c_vl', 'aliyun_b_vl'], 'ordered_accounts': True, 'timeout': 25, 'total_timeout': 45}
    assert checked == [('aliyun_b_vl', 'kimi-k3.1-pro')]
    assert (reply.provider, reply.model, reply.input_tokens, reply.output_tokens) == ('aliyun_b_vl', 'kimi-k3.1-pro', 3, 4)


def test_explicit_local_rollback_and_cloud_shadow_skip(monkeypatch):
    async def local(system, user, shadow=False):
        return LlmReply('local', 'mac-mini', 'qwen3.8:27b')
    monkeypatch.setattr(service, 'local_27b_chat', local)
    monkeypatch.setenv('KB_ANSWER_MODEL_BACKEND', 'local_27b')
    assert run(service.configured_chat('s', 'u')).text == 'local'
    monkeypatch.setenv('KB_ANSWER_MODEL_BACKEND', 'cloud')
    with pytest.raises(service.shadow_gate.ShadowSkipped):
        run(service.configured_chat('s', 'u', shadow=True))


@pytest.mark.parametrize('error', [RuntimeError('router failed'), TimeoutError()])
def test_router_failure_returns_http_error_for_strict_java_path(monkeypatch, error):
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from common import llm_router
    from llm.api.kb_answer import router
    monkeypatch.delenv('KB_ANSWER_MODEL_BACKEND', raising=False)
    monkeypatch.setattr(service, 'food_kb_retrieve', retrieve_returning(RECALL_DOC))
    async def fail(*args, **kwargs):
        raise error
    monkeypatch.setattr(llm_router, 'call_chain', fail)
    app = FastAPI()
    @app.middleware('http')
    async def internal(request: Request, call_next):
        request.state.auth_method = 'internal'
        return await call_next(request)
    app.include_router(router, prefix='/api/llm')
    response = TestClient(app).post('/api/llm/kb-answer', json={'question': 'q'})
    assert response.status_code == 502
    assert response.json() == {'detail': 'kb answer unavailable'}


def test_cloud_rejects_router_reported_forbidden_model(monkeypatch):
    from common import llm_router
    holder = {}
    monkeypatch.setattr(llm_router, "begin_served_capture", lambda: holder)
    async def call(*args, **kwargs):
        holder["served_by"] = "aliyun_a_vl/qwen3.8-flash"
        return {"choices": [{"message": {"content": "x"}, "finish_reason": "stop"}]}
    monkeypatch.setattr(llm_router, "call_chain", call)
    with pytest.raises(ValueError, match="model not allowed"):
        run(service.cloud_chat("s", "u"))


@pytest.mark.parametrize("model,expected_status,outcome,reason,ids,articles", [
    ("kimi-k3.1-pro", 200, "grounded", "ok", [101], ["第十一条", "第十五条"]),
    ("qwen3.8-flash", 502, "cannot_confirm", "ValueError", [], []),
])
def test_endpoint_logs_one_safe_result_with_actual_route_and_cited_articles(
        monkeypatch, caplog, model, expected_status, outcome, reason, ids, articles):
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from common import llm_router
    from llm.api.kb_answer import router

    doc = KbDoc(101, "法规", "第十一条 应当执行。第十五条 应当记录。")
    uncited = KbDoc(102, "其他", "第十二条 不应出现在日志。")
    monkeypatch.setattr(service, "food_kb_retrieve", retrieve_returning(doc, uncited))
    monkeypatch.delenv("KB_ANSWER_MODEL_BACKEND", raising=False)
    holder = {}
    monkeypatch.setattr(llm_router, "begin_served_capture", lambda: holder)
    async def call(*args, **kwargs):
        holder["served_by"] = "aliyun_b_vl/" + model
        return {"choices": [{"message": {"content": "应当执行[101]。"}, "finish_reason": "stop"}]}
    monkeypatch.setattr(llm_router, "call_chain", call)
    app = FastAPI()
    @app.middleware("http")
    async def internal(request: Request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)
    app.include_router(router, prefix="/api/llm")
    with caplog.at_level(logging.INFO, logger="llm.api.kb_answer"):
        response = TestClient(app).post("/api/llm/kb-answer", json={"question": "私密问题第九十九条"})
    assert response.status_code == expected_status
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("kb_answer_result ")]
    assert len(lines) == 1
    assert "私密问题" not in lines[0] and "第九十九条" not in lines[0]
    assert json.loads(lines[0].removeprefix("kb_answer_result ")) == {
        "outcome": outcome, "reason": reason, "slot": "CHAT", "provider": "aliyun_b_vl",
        "model": model, "cited_document_ids": ids, "cited_article_numbers": articles,
        "citations": 1 if ids else 0,
    }


def test_total_deadline_returns_http_error(monkeypatch):
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from llm.api.kb_answer import router
    monkeypatch.setattr(service, "TOTAL_TIMEOUT_S", 0.01)
    async def slow_retrieve(question):
        await asyncio.sleep(1)
        return []
    monkeypatch.setattr(service, "food_kb_retrieve", slow_retrieve)
    app = FastAPI()
    @app.middleware("http")
    async def internal(request: Request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)
    app.include_router(router, prefix="/api/llm")
    response = TestClient(app).post("/api/llm/kb-answer", json={"question": "q"})
    assert response.status_code == 502
    assert response.json() == {"detail": "kb answer unavailable"}


def test_endpoint_logs_no_hits_distinctly(monkeypatch, caplog):
    from fastapi import FastAPI, Request
    from fastapi.testclient import TestClient
    from llm.api.kb_answer import router
    monkeypatch.setattr(service, "food_kb_retrieve", retrieve_returning())
    app = FastAPI()
    @app.middleware("http")
    async def internal(request: Request, call_next):
        request.state.auth_method = "internal"
        return await call_next(request)
    app.include_router(router, prefix="/api/llm")
    with caplog.at_level(logging.INFO, logger="llm.api.kb_answer"):
        response = TestClient(app).post("/api/llm/kb-answer", json={"question": "私密问题"})
    assert response.status_code == 200
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("kb_answer_result ")]
    assert len(lines) == 1 and "私密问题" not in lines[0]
    record = json.loads(lines[0].removeprefix("kb_answer_result "))
    assert record["outcome"] == "no_hits" and record["reason"] == "no_hits"


def test_cloud_falls_back_to_allowed_b_after_a_and_c(monkeypatch, egress_as_factory_request):
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    from datetime import date

    import httpx
    from common import llm_router, ai_level_context

    monkeypatch.setattr(llm_router, "_today", lambda: date(2026, 12, 7))
    # Recreate the grants in effect on 12-07 for this account-order test.
    for account in ("aliyun_a_vl", "aliyun_c_vl"):
        pair = (account, "kimi-k3.1-pro")
        monkeypatch.setitem(llm_router.DECISION_ALIYUN_ALLOWLIST[account], pair[1], ("compatible", date(2027, 2, 2)))
        monkeypatch.setitem(llm_router._SAFE_MODELS, pair, date(2027, 2, 2))
    # Deliberately reverse the router pool: the KB account order must still win.
    monkeypatch.setattr(llm_router, "SLOT_MODELS", {llm_router.SLOT.CHAT: [
        ("aliyun_b_vl", "deepseek-v4.1-flash"),
        ("aliyun_c_vl", "kimi-k3.1-pro"),
        ("aliyun_a_vl", "kimi-k3.1-pro"),
    ]})
    monkeypatch.setattr(ai_level_context, "configured_chain", lambda slot: None)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: ("https://example.invalid/" + account, "stub"))
    monkeypatch.setattr(llm_router, "_cb_should_skip", lambda key: False)
    monkeypatch.setattr(llm_router, "_quota_should_skip", lambda key: False)
    monkeypatch.setattr(llm_router, "_quota_record_exhausted", lambda key: None)
    monkeypatch.setattr(llm_router, "_cb_record_failure", lambda key: None)
    monkeypatch.setattr(llm_router, "_cb_record_success", lambda key: None)
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *args: None)
    attempted = []

    class StubClient:
        async def post(self, url, **kwargs):
            account = url.split("/")[-3]
            attempted.append(account)
            if account != "aliyun_b_vl":
                return httpx.Response(403, json={"error": {"code": "insufficient_quota"}})
            return httpx.Response(200, json={"choices": [{"message": {"content": "依据知识库条目回答[101]。"}, "finish_reason": "stop"}]})

    monkeypatch.setattr(llm_router, "_client_for", lambda account: StubClient())
    reply = run(service.cloud_chat("system", "user"))
    assert attempted == ["aliyun_a_vl", "aliyun_c_vl", "aliyun_b_vl"]
    assert (reply.provider, reply.model) == ("aliyun_b_vl", "deepseek-v4.1-flash")


@pytest.mark.parametrize("model", ["qwen3.8-flash", "decision-model"])
def test_cloud_rejects_forbidden_model_even_if_b_reports_it(monkeypatch, model):
    from common import llm_router
    holder = {}
    monkeypatch.setattr(llm_router, "begin_served_capture", lambda: holder)
    async def call(*args, **kwargs):
        holder["served_by"] = "aliyun_b_vl/" + model
        return {"choices": [{"message": {"content": "x"}, "finish_reason": "stop"}]}
    monkeypatch.setattr(llm_router, "call_chain", call)
    with pytest.raises(ValueError):
        run(service.cloud_chat("system", "user"))
