"""Bounded text-only F006 boss pilot. No cloud fallback or configurable egress URL."""
from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import time
import uuid
from typing import AsyncIterator
import sqlite3

import httpx

from common.ai_failures import failure_text
from common.llm_client import _protected_names_for_egress
from common.llm_egress_audit import EgressAuditRecord, record_egress
from common.llm_egress_text import redact_texts
from common.llm_metrics import llm_caller_context, record_stream_usage
from food_kb.services.knowledge_retriever import (
    TOOL_SIMILARITY_THRESHOLD,
    FoodKnowledgeUnavailable,
    get_knowledge_retriever,
)
from llm.f006_mini_lease import MiniBusy, acquire_host_lease
from llm.kb_answer import shadow_gate

logger = logging.getLogger(__name__)
MODEL = "qwen3.8:27b"
PROVIDER = "mac-mini"
OLLAMA_URL = "http://127.0.0.1:11435/api/chat"
TOTAL_TIMEOUT_S = 55
# Aurora 网关 (scripts/ops/f006_aurora_runtime.py REQUEST_SECONDS) 的整次请求墙钟上限。
GATEWAY_WALL_S = 50
# 网关先回 200 头, 之后要等模型处理完提问才出第一行 (Aurora 实测 285 token 约 18s、388 token 约 24s,
# 按次冷启动)。读超时须长于网关墙钟, 让网关自己的超时错误帧先到; 又须短于总期限 55s。原 28s 会在
# 网关仍在期限内时先把连接掐断 (2026-11-19)。
READ_TIMEOUT_S = 52
KB_TIMEOUT_S = 4  # Before the 55s model budget; Java's idle read limit is 60s.
MAX_KB_CONTENT_CHARS = 600
_inflight = asyncio.Lock()
# 与 Java ChatBusinessFactGuard.PERSONA / NO_DATA_RULES 同一口径 (Java 侧另有输出闸兜底):
# 「白垩纪」是公司名不是古生物; 这条通道没有任何工厂数据, 不得给业务数字或业务事实。
_SYSTEM = (
    "你是「白垩纪」食品工厂管理系统里的工厂助手。「白垩纪」只是本系统的品牌名，"
    "与古生物学、恐龙、地质年代没有任何关系，不要介绍或谈论这些。"
    "仅回答食品安全、生产和质量管理的通用咨询，用中文给出简洁实用的建议，不超过300字。"
    "你看不到本工厂的任何实时业务数据：不得给出任何业务数字或业务事实"
    "（销售额、销量、营收、利润、成本、产量、出货量、库存、订单数、合格率、同比、环比、排名等），"
    "也不得说某项业务在增长、下降、良好或不佳；不能代用户执行业务操作。"
    "用户问到这类情况时，只回答需要先查一下真实数据，并请用户说明想查哪一项"
    "（例如本月销售概况、出货记录、库存、生产报表）。"
)


def _usage(frame: dict) -> dict | None:
    if "prompt_eval_count" not in frame and "eval_count" not in frame:
        return None
    values = [frame.get("prompt_eval_count"), frame.get("eval_count")]
    if any(type(value) is not int or value < 0 for value in values):
        raise ValueError("invalid terminal usage")
    return {"inputTokens": values[0], "outputTokens": values[1],
            "totalTokens": values[0] + values[1]}


async def _knowledge_for_question(question: str) -> dict[str, str] | None:
    async with asyncio.timeout(KB_TIMEOUT_S):
        docs = await get_knowledge_retriever().retrieve(
            query=question,
            similarity_threshold=TOOL_SIMILARITY_THRESHOLD,
            public_regulations_only=True,
        )
        for doc in docs:
            title = " ".join((doc.title or "").split())
            excerpt = (doc.content or "").strip()
            if not title or not excerpt:
                continue
            source = " ".join((doc.source or "").split())
            # The question already passed Java's guard. Include it here only
            # to avoid reusing its placeholders for different names.
            try:
                protected_names = await _protected_names_for_egress()
                checked = redact_texts(
                    [question, title, source, excerpt], protected_names=protected_names,
                )
            except Exception as exc:
                raise FoodKnowledgeUnavailable("Public knowledge egress check failed") from exc
            if checked.refused:
                raise FoodKnowledgeUnavailable("Public knowledge egress check refused")
            _, title, source, excerpt = checked.texts
            return {"title": title[:140], "source": source[:200],
                    "effective_date": doc.effective_date or "", "excerpt": excerpt[:MAX_KB_CONTENT_CHARS]}
        if docs:
            raise FoodKnowledgeUnavailable("Food knowledge results have no usable excerpt")
        return None


def _with_knowledge_reference(content: str, knowledge: dict[str, str]) -> str:
    answer, _, footer = content.rstrip().rpartition("\n")
    marker, _, quote = footer.partition(" ")
    quote = quote.strip()
    if not answer.strip() or marker != "[KB1]" or not 8 <= len(quote) <= 60 or quote not in knowledge["excerpt"]:
        return content
    source = "；".join(knowledge[field] for field in ("title", "source", "effective_date") if knowledge[field])
    return f"{answer.rstrip()}\n\n检索参考资料：{source}（仅标注检索来源，不核验正文结论）"


async def stream_question(question: str, enable_thinking: bool, *, factory_id: str) -> AsyncIterator[dict]:
    correlation = uuid.uuid4().hex
    if _inflight.locked():
        # L4 review-fix B1: 占锁的若是通用问答影子任务, 请它让路; 真实请求不因影子返回 MINI_BUSY
        await shadow_gate.preempt_shadow()
    if _inflight.locked():
        yield {"type": "error", "code": "MINI_BUSY", "message": failure_text("MINI_BUSY")}
        return
    # No await between the locked check and the immediate uncontended acquisition.
    await _inflight.acquire()
    started = time.monotonic()
    status = 502
    attempted = False
    content = ""
    tokens = None
    usage_record_failed = False
    host_lease = None
    prompt = _SYSTEM + question
    messages = [{"role": "system", "content": _SYSTEM},
                {"role": "user", "content": question}]
    payload = {"model": MODEL, "messages": messages, "stream": True,
               "think": enable_thinking,
               "options": {"temperature": 0.4, "num_predict": 768 if enable_thinking else 384}}
    try:
        try:
            host_lease = acquire_host_lease()
        except MiniBusy:
            # L4 review-fix B1: 租约若被通用问答影子任务占着 (可能在别的 worker 进程), 请它让路后重试一次
            try:
                if not await shadow_gate.preempt_shadow():
                    raise MiniBusy()
                host_lease = acquire_host_lease()
            except MiniBusy:
                status = 429
                yield {"type": "error", "code": "MINI_BUSY", "message": failure_text("MINI_BUSY")}
                return
        except (OSError, sqlite3.Error):
            yield {"type": "error", "code": "MINI_UNAVAILABLE", "message": failure_text("miniService")}
            return
        with llm_caller_context("f006_boss_question", factory_id):
            try:
                knowledge = await _knowledge_for_question(question)
            except (FoodKnowledgeUnavailable, TimeoutError) as exc:
                logger.warning("f006_boss_question knowledge_lookup_failed correlation=%s reason=%s",
                               correlation, type(exc.__cause__ or exc).__name__)
                yield {"type": "error", "code": "MINI_KB_UNAVAILABLE",
                       "message": failure_text("MINI_KB_UNAVAILABLE")}
                return
            if knowledge:
                payload["knowledge"] = knowledge
                prompt += json.dumps(knowledge, ensure_ascii=False)
            async with asyncio.timeout(TOTAL_TIMEOUT_S):
                async with httpx.AsyncClient(
                    trust_env=False, follow_redirects=False,
                    timeout=httpx.Timeout(READ_TIMEOUT_S, connect=3, pool=1),
                    limits=httpx.Limits(max_connections=1, max_keepalive_connections=1),
                ) as client:
                    attempted = True
                    async with client.stream("POST", OLLAMA_URL, json=payload) as response:
                        if response.is_error:
                            await response.aread()  # 先读完错误体, 流关闭后 except 里才取得到
                        response.raise_for_status()
                        yield {"type": "meta", "provider": PROVIDER, "model": MODEL,
                               "thinking": enable_thinking, "correlationId": correlation}
                        async for line in response.aiter_lines():
                            if not line.strip():
                                continue
                            if len(line) > 131072:
                                raise ValueError("oversized stream frame")
                            frame = json.loads(line)
                            if not isinstance(frame, dict) or frame.get("error"):
                                raise ValueError("invalid stream frame")
                            if frame.get("model") != MODEL:
                                raise ValueError("unexpected model")
                            message = frame.get("message", {})
                            if not isinstance(message, dict) or message.get("tool_calls") or message.get("images"):
                                raise ValueError("unexpected non-text stream")
                            delta = message.get("content", "")
                            if not isinstance(delta, str):
                                raise ValueError("invalid text delta")
                            content += delta
                            if len(content) > 12000:
                                raise ValueError("oversized answer")
                            if delta and not knowledge:
                                yield {"type": "delta", "content": delta}
                            if frame.get("done") is True:
                                if frame.get("done_reason") != "stop":
                                    status = 502
                                    yield {"type": "error", "code": "MINI_INCOMPLETE",
                                           "message": failure_text("miniIncomplete")}
                                    return
                                if not content.strip():
                                    raise ValueError("empty answer")
                                tokens = _usage(frame)
                                if tokens is not None:
                                    try:
                                        record_stream_usage(PROVIDER, MODEL, tokens["inputTokens"],
                                                            tokens["outputTokens"], tokens["totalTokens"],
                                                            latency_ms=int((time.monotonic() - started) * 1000))
                                    except Exception:
                                        usage_record_failed = True
                                status = 200
                                if knowledge:
                                    content = _with_knowledge_reference(content, knowledge)
                                    yield {"type": "delta", "content": content}
                                yield {"type": "done", "content": content, "provider": PROVIDER,
                                       "model": MODEL, "usageAvailable": tokens is not None,
                                       "usage": tokens, "finishReason": frame["done_reason"],
                                       "correlationId": correlation}
                                return
                        raise ValueError("missing terminal frame")
    except (TimeoutError, httpx.TimeoutException):
        status = 504
        yield {"type": "error", "code": "MINI_TIMEOUT", "message": failure_text("MINI_TIMEOUT")}
    except (httpx.HTTPError, ValueError, TypeError) as exc:
        # 2026-11-19: 上游 4xx/5xx 只记状态码和响应体前 200 字 (网关错误体不含提问/回答原文)
        upstream = ""
        if isinstance(exc, httpx.HTTPStatusError):
            try:
                body = exc.response.text[:200]
            except Exception:
                body = "<unreadable>"
            upstream = " upstream_status=%s upstream_body=%r" % (exc.response.status_code, body)
        # 2026-11-17: 原因只记异常类型 (不记内容, 可能含回答原文), 便于从日志区分「连不上」与「回答格式不对」
        try:
            logger.warning("f006_boss_question failed correlation=%s reason=%s%s", correlation, type(exc).__name__, upstream)
        except Exception:
            pass
        yield {"type": "error", "code": "MINI_UNAVAILABLE",
               "message": failure_text("MINI_UNAVAILABLE")}
    finally:
        try:
            elapsed = int((time.monotonic() - started) * 1000)
            audit_failed = False
            if attempted:
                try:
                    record_egress(EgressAuditRecord(
                        call_site="f006_boss_question", provider=PROVIDER, model=MODEL,
                        factory_id=factory_id, slot="chat", prompt_chars=len(prompt),
                        prompt_sha256=hashlib.sha256(prompt.encode("utf-8")).hexdigest(),
                        status_code=status,
                    ))
                except Exception:
                    audit_failed = True
            try:
                logger.info("f006_boss_question correlation=%s provider=%s model=%s factory=F006 status=%s latency_ms=%s usage_available=%s audit_failed=%s usage_record_failed=%s",
                            correlation, PROVIDER, MODEL, status, elapsed, tokens is not None, audit_failed, usage_record_failed)
            except Exception:
                # Observability is best-effort and must not replace the stream's
                # terminal result or prevent cancellation cleanup.
                pass
        finally:
            try:
                if host_lease is not None:
                    host_lease.close()
            finally:
                _inflight.release()
