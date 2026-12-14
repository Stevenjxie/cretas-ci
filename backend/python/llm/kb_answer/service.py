"""通用问答 = 大模型 + 知识库检索 (AI-LLM-TOOLS-P01-1130 ⑥)。

流程 (不含任何句子规则; 「是不是知识类问题」由 Java 决策层判定后才会到这里):
  1. 用问题原文检索知识库 (复用 food_kb.KnowledgeRetriever, 只读);
  2. 一条都没命中 -> 直接答「知识库里没有依据」, 不调模型、不凭记忆答;
  3. 命中 -> 把条目 (id/标题/原文) 交给模型, 要求只依据条目作答并用 [id] 标注引用;
  4. 校验: 至少一个引用且引用的 id 必须是检索到的; 回答里的每个数字必须能在被引用条目原文里找到,
     否则整条作废, 回「知识库里没有依据」(宁可不答, 不编数字)。

模型: 默认云端路由; 配置可回退本地 27B。云端只允许 `DECISION_ALIYUN_ALLOWLIST`
里的免费型号, ⛔ qwen3.8-flash、⛔ A 账号付费型号、⛔ OpenAI。
"""
from __future__ import annotations

from common.ai_failures import failure_text
import asyncio
import contextvars
import json
import logging
import os
import re
import time
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable, Dict, List, Optional, Sequence

from llm.kb_answer import shadow_gate
from llm.kb_answer.numbers import _BRACKET, first_unsupported

logger = logging.getLogger(__name__)

NO_BASIS_TEXT = "知识库里没有依据，无法回答这个问题。"
NO_BASIS_MARK = "NO_BASIS"
TOP_K = 5
MAX_DOC_CHARS = 1500
TOTAL_TIMEOUT_S = 55
ROUTER_TOTAL_TIMEOUT_S = 45
ROUTER_PROVIDER_TIMEOUT_S = 25
NUMERIC_REVISION_TIMEOUT_S = 5

SYSTEM_PROMPT = (
    "你是食品工厂管理系统里的知识库问答助手。只能依据下面给出的【知识库条目】回答，"
    "不得使用条目以外的记忆或常识。回答要求：\n"
    "1. 每个结论后面用方括号加条目编号标注引用，例如 [3]；编号必须是给出的条目 id；\n"
    "2. 回答里出现的数字、期限、日期必须原样来自被引用的条目原文，不得推算或改写；\n"
    "3. 条目不足以回答问题时，只输出 NO_BASIS 这一个词，不要解释；\n"
    "4. 法规存在不同版本时，严格按问题所指定的版本引用对应条款；不得把一个版本的期限、起算点或其他规定归给另一个版本。所问版本缺少依据时输出 NO_BASIS。\n"
    "5. 所问时限应同时说明原文规定的起算点；原文缺少起算点时不得自行补充。\n"
    "6. 如果所引条目明确纠正了问题的前提，直接给出有依据的正确规定并附引用。"
    "不要复述问题中没有原文依据的数字，也不要仅因前提有误就输出 NO_BASIS。\n"
    "7. 用中文，不超过300字。"
)

NUMERIC_REVISION = (
    "\n上一稿含有引用原文未支持的数字。请重新根据同一批条目作答。"
    "如果原文明确纠正了问题的前提，只陈述原文支持的规定并附引用；"
    "不复述前提中未被原文支持的数字。原文不足时输出 NO_BASIS。"
)

_CITE_VARIANT = re.compile(r"\[(?:条目(?:id\s*[=:]\s*)?|id\s*[=:]\s*)(\d+)\]|【(\d+)】", re.IGNORECASE)
_ARTICLE = re.compile(r"第[零〇一二三四五六七八九十百千万两0-9]+条")
request_route = contextvars.ContextVar("kb_answer_route", default=None)


@dataclass
class KbDoc:
    id: int
    title: str
    content: str
    source: str = ""


@dataclass
class LlmReply:
    text: str
    provider: str
    model: str
    input_tokens: Optional[int] = None
    output_tokens: Optional[int] = None


@dataclass
class KbAnswer:
    answer: str
    hit: bool                      # 检索是否命中条目
    grounded: bool                 # 回答是否有依据 (False = 答的是「没有依据」)
    citations: List[Dict[str, Any]] = field(default_factory=list)
    cited_articles: List[str] = field(default_factory=list)
    reason: str = ""               # no_hits / model_no_basis / no_valid_citation / numbers_not_in_sources / ok
    provider: Optional[str] = None
    model: Optional[str] = None
    input_tokens: Optional[int] = None
    output_tokens: Optional[int] = None
    retrieved_ids: List[int] = field(default_factory=list)
    retrieval_ms: int = 0
    llm_ms: int = 0
    total_ms: int = 0

    def to_dict(self) -> Dict[str, Any]:
        return {
            "answer": self.answer, "hit": self.hit, "grounded": self.grounded, "citations": self.citations,
            "reason": self.reason, "provider": self.provider, "model": self.model,
            "inputTokens": self.input_tokens, "outputTokens": self.output_tokens,
            "retrievedIds": self.retrieved_ids, "retrievalMs": self.retrieval_ms,
            "llmMs": self.llm_ms, "totalMs": self.total_ms,
        }


Retrieve = Callable[[str], Awaitable[Sequence[KbDoc]]]
Chat = Callable[[str, str], Awaitable[LlmReply]]


def assert_model_allowed(provider: str, model: str) -> None:
    """Only accept the registered local ladder or allowlisted cloud chat models."""
    from common.llm_router import (
        ALIYUN_DECISION_PAIRS, DECISION_ALIYUN_ALLOWLIST, _Q1_LOCAL_LADDER_PAIRS, _aurora_pair, is_paid_denied,
    )
    if is_paid_denied(model):  # 与路由计费闸同一份禁用名单(含 qwen3.8-flash 及其后缀)
        raise ValueError(f"model not allowed: {model}")
    if provider == "mac-mini" or (provider, model) in _Q1_LOCAL_LADDER_PAIRS or (provider, model) == _aurora_pair():
        return
    if (provider, model) in ALIYUN_DECISION_PAIRS:  # 工作空间决策模型只走原生决策接口, 不能当聊天型号
        raise ValueError(f"workspace-only decision model, not a chat model: {provider}/{model}")
    if model not in DECISION_ALIYUN_ALLOWLIST.get(provider, frozenset()):
        raise ValueError(f"model not in allowlist: {provider}/{model}")


def _build_user_prompt(question: str, docs: Sequence[KbDoc]) -> str:
    blocks = [f"【知识库条目 id={d.id} 标题={d.title} 来源={d.source}】\n{d.content[:MAX_DOC_CHARS]}" for d in docs]
    return "\n\n".join(blocks) + f"\n\n【问题】{question}"


def _no_basis(reason: str, *, hit: bool, docs: Sequence[KbDoc], reply: Optional[LlmReply],
              retrieval_ms: int, llm_ms: int, started: float) -> KbAnswer:
    return KbAnswer(
        answer=NO_BASIS_TEXT, hit=hit, grounded=False, reason=reason,
        provider=reply.provider if reply else None, model=reply.model if reply else None,
        input_tokens=reply.input_tokens if reply else None,
        output_tokens=reply.output_tokens if reply else None,
        retrieved_ids=[d.id for d in docs], retrieval_ms=retrieval_ms, llm_ms=llm_ms,
        total_ms=int((time.monotonic() - started) * 1000))


async def answer_question(question: str, retrieve: Retrieve, chat: Chat) -> KbAnswer:
    started = time.monotonic()
    t0 = time.monotonic()
    docs = list(await retrieve(question))[:TOP_K]
    retrieval_ms = int((time.monotonic() - t0) * 1000)
    if not docs:
        return _no_basis("no_hits", hit=False, docs=[], reply=None,
                         retrieval_ms=retrieval_ms, llm_ms=0, started=started)

    t1 = time.monotonic()
    user_prompt = _build_user_prompt(question, docs)
    reply = await chat(SYSTEM_PROMPT, user_prompt)
    answer = _validate_reply(reply, docs, retrieval_ms, t1, started)
    if answer.reason != "numbers_not_in_sources":
        return answer

    remaining = TOTAL_TIMEOUT_S - (time.monotonic() - started) - 0.25
    if remaining <= 0:
        return answer
    try:
        async with asyncio.timeout(min(NUMERIC_REVISION_TIMEOUT_S, remaining)):
            revision = await chat(SYSTEM_PROMPT + NUMERIC_REVISION, user_prompt)
    except (shadow_gate.ShadowSkipped, shadow_gate.ShadowPreempted):
        raise  # 影子流量的调度信号 (409), 不是模型失败; 照旧上抛
    except Exception as exc:  # 修订是加分项: 超时/断连/供应商报错都保留第一稿的拒答, 不变成 502
        logger.warning(
            "kb_answer_revision_failed error_type=%s error=%s kept_reason=%s retrieved_ids=%s provider=%s model=%s",
            type(exc).__name__, str(exc)[:200], answer.reason, answer.retrieved_ids,
            answer.provider, answer.model)
        answer.llm_ms = int((time.monotonic() - t1) * 1000)
        answer.total_ms = int((time.monotonic() - started) * 1000)
        return answer
    revised = _validate_reply(revision, docs, retrieval_ms, t1, started)
    if revised.grounded:
        return revised
    answer.llm_ms = revised.llm_ms
    answer.total_ms = revised.total_ms
    return answer


def _validate_reply(reply: LlmReply, docs: Sequence[KbDoc], retrieval_ms: int,
                    chat_started: float, started: float) -> KbAnswer:
    llm_ms = int((time.monotonic() - chat_started) * 1000)
    text = (reply.text or "").strip()
    common = dict(hit=True, docs=docs, reply=reply, retrieval_ms=retrieval_ms, llm_ms=llm_ms, started=started)
    if not text or NO_BASIS_MARK in text:
        return _no_basis("model_no_basis", **common)

    text = _CITE_VARIANT.sub(lambda m: f"[{m.group(1) or m.group(2)}]", text)
    by_id = {d.id: d for d in docs}
    cited_ids: List[int] = []
    for match in _BRACKET.finditer(text):
        cid = int(match.group(1))
        if not match.group("tail") and cid in by_id and cid not in cited_ids:
            cited_ids.append(cid)
    if not cited_ids:
        return _no_basis("no_valid_citation", **common)

    # Unknown citation markers are not facts; bracketed quantities retain their units.
    text = _BRACKET.sub(lambda m: m.group(0) if m.group("tail") or int(m.group(1)) in by_id else "", text)
    source_text = "\n".join(by_id[c].title + "\n" + by_id[c].content for c in cited_ids)
    if first_unsupported(text, source_text, set(by_id)) is not None:
        return _no_basis("numbers_not_in_sources", **common)

    articles_by_id = {c: list(dict.fromkeys(_ARTICLE.findall(by_id[c].content[:MAX_DOC_CHARS])))
                      for c in cited_ids}
    citations = [
        {"id": c, "title": by_id[c].title, "source": by_id[c].source, "n": n,
         "articles": (articles_by_id[c] if len(articles_by_id[c]) == 1
                      else [a for a in articles_by_id[c] if a in text])}
        for n, c in enumerate(cited_ids, 1)
    ]
    articles = list(dict.fromkeys(a for c in cited_ids for a in articles_by_id[c]))
    numbers = {c["id"]: c["n"] for c in citations}
    text = _BRACKET.sub(lambda m: m.group(0) if m.group("tail") else f"[{numbers[int(m.group(1))]}]", text)
    footer = "\n依据：" + "；".join(
        f"[{c['n']}]《{c['title']}》" + "、".join(c["articles"]) for c in citations)
    return KbAnswer(
        answer=text + footer, hit=True, grounded=True, citations=citations, cited_articles=articles, reason="ok",
        provider=reply.provider, model=reply.model, input_tokens=reply.input_tokens,
        output_tokens=reply.output_tokens, retrieved_ids=[d.id for d in docs],
        retrieval_ms=retrieval_ms, llm_ms=llm_ms, total_ms=int((time.monotonic() - started) * 1000))


# ── 生产接线 ──

def _all_quota_failures(errors: list[str]) -> bool:
    from common.llm_router import quota_marked_for_model

    neutral = {"expired", "not_allowlisted", "paid_denylist", "provider_disabled",
               "registry_stale", "native_only", "not_workspace"}
    found_quota = False
    for error in errors:
        candidate, _, reason = error.partition(": ")
        account, separator, model = candidate.partition("/")
        quota = bool(re.fullmatch(r"quota_skip|quota [0-9]+|quota_error_body(_[A-Za-z0-9_.]+)?", reason))
        quota = quota or (reason == "cb_open" and bool(separator) and quota_marked_for_model(account, model))
        if quota:
            found_quota = True
        elif reason not in neutral:
            return False
    return found_quota


async def cloud_chat(system: str, user: str) -> LlmReply:
    from common.llm_router import SLOT, LLMChainExhausted, aliyun_enabled, begin_served_capture, call_chain
    from common.llm_metrics import llm_caller_context
    from common.llm_redactor import utterance_egress

    served = begin_served_capture()
    route = request_route.get()
    if route is not None:
        route["slot"] = "CHAT"
    payload = {"messages": [{"role": "system", "content": system},
                            {"role": "user", "content": user}],
               "temperature": 0.1, "max_tokens": 512}
    with llm_caller_context("kb_answer"), utterance_egress():
        try:
            accounts = ["aliyun_a_vl", "aliyun_c_vl", "aliyun_b_vl"] if aliyun_enabled() else None
            body = await call_chain(SLOT.CHAT, payload, chain=accounts, ordered_accounts=True,
                                    timeout=ROUTER_PROVIDER_TIMEOUT_S, total_timeout=ROUTER_TOTAL_TIMEOUT_S)
        except LLMChainExhausted as exc:
            if (not aliyun_enabled() or not _all_quota_failures(exc.errors)
                    or os.getenv("KB_ANSWER_QUOTA_LOCAL_FALLBACK", "1").strip().lower() in {"0", "false", "off"}):
                raise
            if route is not None:
                route["fallback_reason"] = "quota_exhausted"
            logger.warning("kb_answer chat fallback provider=mac-mini model=qwen3:8b fallback_reason=quota_exhausted")
            served = begin_served_capture()
            try:
                body = await call_chain(SLOT.CHAT, payload, chain=["local_canada"],
                                        ordered_accounts=True,
                                        timeout=ROUTER_PROVIDER_TIMEOUT_S, total_timeout=ROUTER_TOTAL_TIMEOUT_S)
            except Exception as local_exc:
                if route is not None:
                    route["local_fallback"] = "failed"
                raise RuntimeError(failure_text("quota")) from local_exc
            if served.get("served_by") == "local_canada/qwen3:8b":
                served["served_by"] = "mac-mini/qwen3:8b"
    provider, separator, model = served.get("served_by", "").partition("/")
    if route is not None and re.fullmatch(r"[A-Za-z0-9_.:-]{1,100}", provider) and re.fullmatch(r"[A-Za-z0-9_.:-]{1,100}", model):
        route.update(provider=provider, model=model)
    if not separator or not provider or not model:
        raise RuntimeError("router did not report the served model")
    assert_model_allowed(provider, model)
    choice = body["choices"][0]
    if choice.get("finish_reason") != "stop":
        raise RuntimeError("incomplete answer")
    usage = body.get("usage") or {}
    return LlmReply(choice["message"]["content"], provider, model,
                    usage.get("prompt_tokens"), usage.get("completion_tokens"))


async def configured_chat(system: str, user: str, shadow: bool = False) -> LlmReply:
    backend = os.getenv("KB_ANSWER_MODEL_BACKEND", "cloud").strip().lower()
    if backend == "local_27b":
        reply = await local_27b_chat(system, user, shadow=shadow)
        route = request_route.get()
        if route is not None:
            route.update(provider=reply.provider, model=reply.model)
        return reply
    if backend != "cloud":
        raise ValueError("invalid KB_ANSWER_MODEL_BACKEND")
    if shadow:
        raise shadow_gate.ShadowSkipped()
    return await cloud_chat(system, user)


async def food_kb_retrieve(question: str) -> List[KbDoc]:
    from food_kb.services.knowledge_retriever import get_knowledge_retriever
    retriever = get_knowledge_retriever()
    if not retriever.is_ready():
        raise RuntimeError("knowledge retriever not ready")
    rows = await retriever.retrieve(query=question, top_k=TOP_K, similarity_threshold=0.55,
                                    public_regulations_only=True, include_expired=True)
    return [KbDoc(id=int(r.id), title=r.title or "", content=r.content or "", source=r.source or "")
            for r in rows if r.id is not None]



async def _post_to_27b(system: str, user: str) -> LlmReply:
    """只管网络: 一次非流式请求。锁和租约在调用方。"""
    import httpx
    from llm import f006_mini_provider as mini
    payload = {"model": mini.MODEL, "stream": False, "think": False,
               "messages": [{"role": "system", "content": system}, {"role": "user", "content": user}],
               "options": {"temperature": 0.1, "num_predict": 512}}
    async with asyncio.timeout(mini.TOTAL_TIMEOUT_S):
        async with httpx.AsyncClient(trust_env=False, follow_redirects=False,
                                     timeout=httpx.Timeout(mini.READ_TIMEOUT_S, connect=3)) as client:
            response = await client.post(mini.OLLAMA_URL, json=payload)
            response.raise_for_status()
            frame = json.loads(response.text)
    if frame.get("done_reason") != "stop":
        raise RuntimeError("incomplete answer")
    content = (frame.get("message") or {}).get("content", "")
    pin, pout = frame.get("prompt_eval_count"), frame.get("eval_count")
    return LlmReply(content, mini.PROVIDER, mini.MODEL,
                    pin if type(pin) is int else None, pout if type(pout) is int else None)


async def _post_unless_preempted(system: str, user: str, since_ns: int) -> LlmReply:
    task = asyncio.ensure_future(_post_to_27b(system, user))
    try:
        while True:
            done, _ = await asyncio.wait({task}, timeout=0.1)
            if done:
                return task.result()
            if shadow_gate.preempt_requested(since_ns):
                raise shadow_gate.ShadowPreempted()
    finally:
        if not task.done():
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)


async def local_27b_chat(system: str, user: str, shadow: bool = False) -> LlmReply:
    """本地 27B 一次调用 (与 F006 老板问答同一把锁、同一个主机租约)。

    shadow=True: 抢不到锁/租约就跳过 (ShadowSkipped), 不排队; 持有期间被真实请求要求让路 (ShadowPreempted)。
    shadow=False (on 模式主路径): 遇忙先请影子让路; 仍忙则报忙，Java 返回无法确认。
    """
    from llm import f006_mini_provider as mini
    from llm.f006_mini_lease import MiniBusy, acquire_host_lease
    assert_model_allowed(mini.PROVIDER, mini.MODEL)
    if mini._inflight.locked():
        if shadow:
            raise shadow_gate.ShadowSkipped()
        await shadow_gate.preempt_shadow()
        if mini._inflight.locked():
            raise RuntimeError("local model busy")
    async with mini._inflight:
        try:
            lease = acquire_host_lease()
        except MiniBusy as exc:
            if shadow:
                raise shadow_gate.ShadowSkipped() from exc
            if not await shadow_gate.preempt_shadow():
                raise RuntimeError("local model busy") from exc
            try:
                lease = acquire_host_lease()
            except MiniBusy as exc2:
                raise RuntimeError("local model busy") from exc2
        since_ns = shadow_gate.mark_active() if shadow else 0  # 也是 clear_active 的所有权凭据
        try:
            if shadow:
                return await _post_unless_preempted(system, user, since_ns)
            return await _post_to_27b(system, user)
        finally:
            lease.close()
            if shadow:
                shadow_gate.clear_active(since_ns)
