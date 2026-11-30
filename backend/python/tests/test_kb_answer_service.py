"""⑥ 通用问答 = 大模型 + 知识库检索: 引用、无依据、数字出处。检索用真实条目文本, 模型是桩。"""
import asyncio
import importlib.util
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
    assert "[101]《食品召回管理办法 - 三级召回制度》" in result.answer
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


def test_model_gate_refuses_qwen38_flash_and_unlisted_aliyun_models():
    for provider, model in (("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max"),
                            ("aliyun_c_vl", "qwen3.7-flash"), ("openai", "gpt-5")):
        with pytest.raises(ValueError):
            service.assert_model_allowed(provider, model)
    service.assert_model_allowed("mac-mini", "qwen3.8:27b")
    service.assert_model_allowed("aliyun_b_vl", "qwen4-max")


def test_route_is_internal_only_and_registered():
    from fastapi.testclient import TestClient
    from fastapi import FastAPI
    from llm.api.kb_answer import router
    import auth_middleware
    assert "/api/llm/kb-answer" in auth_middleware.INTERNAL_ONLY_PATHS
    app = FastAPI()
    app.include_router(router, prefix="/api/llm")
    assert TestClient(app).post("/api/llm/kb-answer", json={"question": "x"}).status_code == 401
