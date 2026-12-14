"""
LLM call metrics via httpx event_hook.

Captures per-request (model, provider, tokens, latency, caller) and batches
writes to smart_bi_llm_usage. Queue-based so request path is non-blocking.

Enable by passing event_hooks={'response': [metrics_response_hook]} when
creating the shared httpx.AsyncClient in common/llm_client.py.

Caller attribution: set contextvars.ContextVar 'llm_caller' before making
the call; the hook reads it. Default 'unknown'.
"""
from __future__ import annotations

import asyncio
import contextvars
import json
import logging
import time
from typing import Any, Dict, List, Optional
from urllib.parse import urlparse
from uuid import uuid4

import httpx

from common.ai_level_context import LevelTurn, current_level_turn

logger = logging.getLogger(__name__)

# Caller attribution context var — set this before LLM calls, e.g.
#   with llm_caller_context("semantic_mapper"): await client.post(...)
_llm_caller: contextvars.ContextVar[str] = contextvars.ContextVar("llm_caller", default="unknown")
_llm_factory: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar("llm_factory", default=None)
# Optional data-window label (e.g. "2025-12" / "2025-01..2025-12") for egress audit context.
_llm_data_window: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar("llm_data_window", default=None)
# P0: redaction meta of the most recent egress payload (set by the redacting client wrapper,
# read by the egress-audit branch of metrics_response_hook). common.llm_redactor.RedactionMeta.
_egress_redaction_meta: contextvars.ContextVar[Any] = contextvars.ContextVar("egress_redaction_meta", default=None)


def set_egress_redaction_meta(meta: Any) -> None:
    """Stash the RedactionMeta for the in-flight egress so the response hook can audit it.

    Set without a reset token (request-scoped task isolation handles cleanup), mirroring
    the streaming caller-attribution pattern.
    """
    _egress_redaction_meta.set(meta)


def _payload_message_text(payload: Dict[str, Any]) -> str:
    """Concatenate message content text (str or [{text}] shape) for egress audit sha/chars."""
    parts = []
    for m in (payload.get("messages") or []):
        c = m.get("content")
        if isinstance(c, str):
            parts.append(c)
        elif isinstance(c, list):
            for p in c:
                if isinstance(p, dict) and isinstance(p.get("text"), str):
                    parts.append(p["text"])
    return "".join(parts)


#: 外发字段记录里不算「正文」的键 (模型名 / 开关类, 不是用户或业务内容)
_NON_CONTENT_KEYS = frozenset({"model", "stream", "temperature", "top_p", "max_tokens", "logprobs",
                               "top_logprobs", "n", "seed", "type", "name", "value", "role",
                               "enable_thinking", "response_format", "partial"})


def _payload_field_summary(payload: Any, body_bytes: int) -> List[str]:
    """外发请求的字段名 + 字节数 (2026-11-12, INTENT-DISTILL-20261111 Luna 出口线)。

    返回 ``["<路径>:<UTF-8 字节数>", ...]`` (列表元素统一写成 ``[]``, 同一路径的字节数相加, 按路径排序),
    末尾一条 ``__body__:<整个请求体字节数>``。⛔ 只记字段名和长度, 不记任何值。
    用途: Luna (/v1/decisions: input / questions[].instructions / questions[].choices[].description) 和
    阿里云决策 (SystemOne: state / questions.<名>.criteria.<选项>) 都不是 messages 形状, 以前审计行里
    prompt_chars=0、哈希是空串的哈希 —— 事后查不出外发了什么。
    """
    sizes: Dict[str, int] = {}

    def walk(v: Any, path: str, depth: int) -> None:
        if depth > 8:
            sizes[path or "$"] = sizes.get(path or "$", 0) + len(json.dumps(v, ensure_ascii=False).encode("utf-8"))
            return
        if isinstance(v, dict):
            # SystemOne 的 questions.<问题名>.criteria.<选项值>: 键是选项值(意图代码), 不当路径展开
            if path.endswith(".criteria") or path.endswith("questions"):
                for vv in v.values():
                    walk(vv, f"{path}.*", depth + 1)
                return
            for k, vv in v.items():
                walk(vv, f"{path}.{k}" if path else str(k), depth + 1)
        elif isinstance(v, list):
            for vv in v:
                walk(vv, f"{path}[]", depth + 1)
        elif isinstance(v, str):
            sizes[path] = sizes.get(path, 0) + len(v.encode("utf-8"))
        else:
            sizes[path] = sizes.get(path, 0) + len(json.dumps(v).encode("utf-8"))

    try:
        walk(payload, "", 0)
    except Exception:  # noqa: BLE001 - 审计不能拖垮主路径
        return [f"__body__:{body_bytes}"]
    return [f"{k}:{n}" for k, n in sorted(sizes.items())] + [f"__body__:{body_bytes}"]


def _payload_content_text(payload: Any) -> str:
    """非 messages 形状 (Decisions / SystemOne) 的正文: 所有字符串叶子按出现顺序拼起来, 跳过模型名之类。"""
    parts: List[str] = []

    def walk(v: Any, key: str) -> None:
        if isinstance(v, dict):
            for k, vv in v.items():
                walk(vv, str(k))
        elif isinstance(v, list):
            for vv in v:
                walk(vv, key)
        elif isinstance(v, str) and key not in _NON_CONTENT_KEYS:
            parts.append(v)

    walk(payload, "")
    return chr(10).join(parts)


class llm_caller_context:
    """Async-safe context manager for LLM caller attribution."""

    def __init__(self, caller: str, factory_id: Optional[str] = None) -> None:
        self.caller = caller
        self.factory_id = factory_id
        self._caller_token: Optional[contextvars.Token] = None
        self._factory_token: Optional[contextvars.Token] = None

    def __enter__(self):
        self._caller_token = _llm_caller.set(self.caller)
        # 没传工厂时沿用请求的工厂 (登录身份): 以前一律设成 None, 这段里的外发就查不到本厂保密产品名
        if self.factory_id is not None:
            self._factory_token = _llm_factory.set(self.factory_id)
        return self

    def __exit__(self, *_exc):
        if self._caller_token is not None:
            _llm_caller.reset(self._caller_token)
        if self._factory_token is not None:
            _llm_factory.reset(self._factory_token)


# Queue of (record_dict) for batched DB writes
_usage_queue: asyncio.Queue = asyncio.Queue(maxsize=10000)
_flush_task: Optional[asyncio.Task] = None
_enabled: bool = False
_level_attempt: contextvars.ContextVar[dict | None] = contextvars.ContextVar("level_attempt", default=None)
_candidate_attempts: contextvars.ContextVar[list[dict] | None] = contextvars.ContextVar(
    "candidate_attempts", default=None,
)


def _level_fields(turn: LevelTurn, attempt_id, *, failed: bool, cache_hit: bool) -> dict:
    return {
        "turn_id": turn.id, "attempt_id": attempt_id, "ai_scene": turn.scene,
        "requested_level": turn.requested, "selected_level": turn.selected, "actual_level": turn.actual,
        "chain_version": turn.route.version if turn.route else "legacy", "level_reason": turn.reason,
        "usage_failed": failed, "cache_hit": cache_hit,
    }


def _enqueue(record: dict) -> None:
    try:
        _usage_queue.put_nowait(record)
    except asyncio.QueueFull:
        logger.warning("LLM usage queue full, dropping record")


def record_level_turn(turn: LevelTurn, status: int) -> None:
    if not _enabled:
        return
    _enqueue({
        "provider": "__request__", "model": "__request__", "caller": turn.scene,
        "input_tokens": 0, "output_tokens": 0, "total_tokens": 0,
        "latency_ms": None, "status_code": status, "factory_id": turn.factory, "error_snippet": None,
        **_level_fields(turn, uuid4(), failed=turn.failed or status >= 400, cache_hit=turn.cache_hit),
    })


def begin_level_attempt(url, payload):
    turn = current_level_turn.get()
    if not _enabled or turn is None or not isinstance(payload, dict) or not payload.get("model"):
        return None
    record = {
        "provider": _guess_provider(urlparse(str(url)).netloc),
        "model": str(payload["model"])[:128], "caller": _llm_caller.get(),
        "input_tokens": 0, "output_tokens": 0, "total_tokens": 0, "latency_ms": None,
        "status_code": None, "factory_id": turn.factory, "error_snippet": None,
        **_level_fields(turn, uuid4(), failed=False, cache_hit=False),
    }
    return _level_attempt.set(record), record, time.monotonic()


def begin_level_candidate():
    if not _enabled or current_level_turn.get() is None:
        return None
    records = []
    return _candidate_attempts.set(records), records


def finish_level_candidate(candidate, *, accepted: bool) -> None:
    if candidate is None:
        return
    token, records = candidate
    _candidate_attempts.reset(token)
    for record in records:
        record["usage_failed"] |= not accepted
        _enqueue(record)


def finish_level_attempt(attempt, *, failed: bool, status_code=None) -> None:
    if attempt is None:
        return
    token, record, started = attempt
    status = record["status_code"] if status_code is None else status_code
    failed = failed or status is None or status >= 400 or record["usage_failed"]
    record.update(status_code=status, usage_failed=failed, latency_ms=int((time.monotonic() - started) * 1000))
    records = _candidate_attempts.get()
    if records is None:
        _enqueue(record)
    else:
        records.append(record)
    try:
        _level_attempt.reset(token)
    except ValueError:
        # A cancelled streaming iterator can be closed from a different task.
        pass


def mark_level_stream_incomplete() -> None:
    if (attempt := _level_attempt.get()) is not None:
        attempt["usage_failed"] = True


def _guess_provider(host: str, authorization_header: Optional[str] = None) -> str:
    """Guess provider account for usage attribution.

    Layer-5 fix (2026-07-01): previously only aliyun_a/b were keyed → aliyun_c (the
    freshest account, now in the pool) collapsed into the generic 'dashscope' bucket,
    so smart_bi_llm_usage could not tell C's burn/latency/errors apart. tencent
    (TokenHub) shares no host with dashscope but was also unattributed. Both fixed."""
    h = host.lower()
    # 2026-11-12 (LLM-PROVIDER-SWITCH): the two paid providers that now carry every slot.
    if "api.openai.com" in h:
        return "openai"
    if "api.anthropic.com" in h:
        return "anthropic"
    # Tencent TokenHub — OpenAI-compatible, its own host.
    if "tokenhub" in h or "tencentmaas" in h:
        return "tencent"
    if "dashscope" in h or "aliyuncs" in h or "bailian" in h:
        # Distinguish aliyun_a / _b / _c by API key.
        if authorization_header:
            import os
            key = authorization_header.replace("Bearer ", "").strip()
            if key and key == os.getenv("LLM_ALIYUN_C_API_KEY", "___unset_c___"):
                return "aliyun_c"
            # B 账号 2026-11-25 停用; 这里只认账, 万一还有调用, 账上看得出来。
            if key and key == os.getenv("LLM_ALIYUN_B_API_KEY", "___unset_b___"):
                return "aliyun_b"
            if key and (key == os.getenv("LLM_ALIYUN_A_API_KEY", "___unset_a___") or
                        key == os.getenv("LLM_API_KEY", "___unset_legacy___")):
                return "aliyun_a"
        return "dashscope"  # default when key doesn't match known accounts
    if "deepseek" in h:
        return "deepseek"
    if "bigmodel" in h or "zhipu" in h:
        return "zhipu"
    if "minimax" in h:
        return "minimax"
    if "moonshot" in h:
        return "moonshot"
    return "other"


async def metrics_response_hook(response: httpx.Response) -> None:
    """httpx event hook — called on every response. Non-blocking: parses +
    enqueues. DB write happens in background flusher."""
    from common import llm_turn_usage
    if not _enabled and not llm_turn_usage.active():
        return
    url = str(response.url)
    if "/chat/completions" not in url and "/v1/" not in url:
        return  # only track chat/completions + v1 endpoints

    try:
        request = response.request
        payload: Dict[str, Any] = {}
        try:
            if request.content:
                payload = json.loads(request.content)
        except Exception:
            pass

        model = payload.get("model", "unknown")
        host = urlparse(url).netloc
        auth_header = request.headers.get("Authorization") or request.headers.get("authorization")
        provider = _guess_provider(host, auth_header)

        # Parse usage from response body (OpenAI-compatible schema)
        # In event_hook, body may not yet be read; call .aread() first
        input_tok = output_tok = total_tok = 0
        input_known = output_known = False
        attempt = _level_attempt.get()
        # httpx runs this hook before stream.__aenter__ returns. Reading SSE
        # here blocks first content until EOF, including outside level turns.
        # The router records stream usage from the final usage event.
        if not payload.get("stream"):
            try:
                if not hasattr(response, "_content") or response._content is None:
                    await response.aread()
                body = response.json()
                usage = body.get("usage") or {}
                raw_in = usage.get("prompt_tokens", usage.get("input_tokens"))
                raw_out = usage.get("completion_tokens", usage.get("output_tokens"))
                # turn collector: a usage object without the field is "unknown", not 0
                input_known, output_known = raw_in is not None, raw_out is not None
                input_tok = int(usage.get("prompt_tokens") or usage.get("input_tokens") or 0)
                output_tok = int(usage.get("completion_tokens") or usage.get("output_tokens") or 0)
                total_tok = int(usage.get("total_tokens") or (input_tok + output_tok))
            except Exception:
                pass

        # elapsed may raise if called before response is closed; skip quietly
        latency_ms = None
        try:
            elapsed = response.elapsed
            if elapsed is not None:
                latency_ms = int(elapsed.total_seconds() * 1000)
        except Exception:
            pass

        # AI audit (AI-LLM-TOOLS-P01-1130 L2): per-request turn collector for Java's ai_audit_logs.
        # Streams are recorded by record_stream_usage at end of stream. Missing usage stays None.
        if not payload.get("stream") and response.status_code < 400:
            llm_turn_usage.record(provider, model if isinstance(model, str) else str(model),
                                  input_tok if input_known else None,
                                  output_tok if output_known else None, latency_ms)
        if not _enabled:
            return

        error_snippet = None
        if response.status_code >= 400 and attempt is None:
            try:
                if not hasattr(response, "_content") or response._content is None:
                    await response.aread()
                error_snippet = response.text[:200]
            except Exception:
                error_snippet = f"status={response.status_code}"

        record = {
            "provider": provider,
            "model": model,
            "caller": _llm_caller.get(),
            "input_tokens": input_tok,
            "output_tokens": output_tok,
            "total_tokens": total_tok,
            "latency_ms": latency_ms,
            "status_code": response.status_code,
            "factory_id": _llm_factory.get(),
            "error_snippet": error_snippet,
        }
        # 流式响应: 钩子在响应头触发时 usage 还没到 (body 未读完 → 全 0)。这会记一条假
        # 0-token 记录 (ai_query_chat 3972 次记成 0 的根因)。改为: 流式跳过这里, 由
        # call_chain_stream 在流末尾用真实 usage 记账 (record_stream_usage), 避免假 0 + 双记。
        if attempt is not None:
            attempt.update(provider=provider, status_code=response.status_code)
            if not payload.get("stream"):
                attempt.update(input_tokens=input_tok, output_tokens=output_tok, total_tokens=total_tok)
        elif not payload.get("stream"):
            _enqueue(record)

        # P0 数据主权: egress audit (universal — every LLM call through the shared client).
        # Reads the redaction meta the redacting client wrapper stashed for this egress.
        try:
            from common.llm_egress_audit import (
                EgressAuditRecord, record_egress, sha256_of,
            )
            meta = _egress_redaction_meta.get()
            msg_text = _payload_message_text(payload)
            if not msg_text and isinstance(payload, dict) and not payload.get("messages"):
                msg_text = _payload_content_text(payload)
            body_bytes = len(request.content or b"")
            field_keys = _payload_field_summary(payload, body_bytes)
            if provider == "openai" or "/systemone" in url or "/decisions" in url:
                # 决策模型外发 (Luna / 阿里云决策): journal 也留一行, ⛔ 只有字段名/字节数/哈希/租户
                logger.info("[egress-audit] decision egress %s", json.dumps({
                    "provider": provider, "model": model, "factory": _llm_factory.get(),
                    "caller": _llm_caller.get(), "sanitized": bool(getattr(meta, "sanitized", False)),
                    "redacted_count": int(getattr(meta, "redacted_count", 0) or 0),
                    "chars": len(msg_text), "sha256_12": sha256_of(msg_text)[:12],
                    "fields": field_keys, "status": response.status_code}, ensure_ascii=False))
            record_egress(EgressAuditRecord(
                call_site=_llm_caller.get(),
                provider=provider,
                model=model if isinstance(model, str) else str(model),
                slot="decision" if request.extensions.get("cretas_decision") else None,
                factory_id=_llm_factory.get(),
                sanitized=bool(getattr(meta, "sanitized", False)),
                redacted_count=int(getattr(meta, "redacted_count", 0) or 0),
                redacted_fields=list(getattr(meta, "redacted_fields", []) or []),
                sent_field_keys=field_keys,
                data_window=_llm_data_window.get(),
                prompt_chars=len(msg_text),
                prompt_sha256=sha256_of(msg_text),
                status_code=response.status_code,
            ))
        except Exception as e:
            logger.debug("egress audit record failed (non-fatal): %s", e)
    except Exception as e:
        logger.warning(f"metrics_response_hook failed (non-fatal): {e}")


def record_stream_usage(
    provider: str,
    model: str,
    input_tokens: int,
    output_tokens: int,
    total_tokens: int,
    status_code: int = 200,
    latency_ms: Optional[int] = None,
) -> None:
    """记录一次**流式** LLM 调用的 usage。

    metrics_response_hook 抓不到流式 usage (在响应头触发, usage 在流末尾的 trailer 才到),
    所以流式调用一直被记成 0-token (ai_query_chat 3972 次记成 0 的根因)。
    call_chain_stream 在解析到最后的 usage 事件时调本函数, 让流式 token 被真实记账。
    复用 _llm_caller / _llm_factory ContextVar (与非流式同源) + 同一 _usage_queue/flush。
    """
    from common import llm_turn_usage
    if status_code < 400:
        llm_turn_usage.record(provider, model, input_tokens, output_tokens, latency_ms)
    if not _enabled:
        return
    if (attempt := _level_attempt.get()) is not None:
        attempt.update(provider=provider, model=model,
                       input_tokens=int(input_tokens or 0), output_tokens=int(output_tokens or 0),
                       total_tokens=int(total_tokens or 0))
        return
    record = {
        "provider": provider,
        "model": model,
        "caller": _llm_caller.get(),
        "input_tokens": int(input_tokens or 0),
        "output_tokens": int(output_tokens or 0),
        "total_tokens": int(total_tokens or 0),
        "latency_ms": latency_ms,
        "status_code": status_code,
        "factory_id": _llm_factory.get(),
        "error_snippet": None,
    }
    _enqueue(record)


async def write_usage_batch(connection, batch: list[dict]) -> None:
    columns = (
        "provider", "model", "caller", "input_tokens", "output_tokens", "total_tokens", "latency_ms",
        "status_code", "factory_id", "error_snippet", "turn_id", "attempt_id", "ai_scene", "requested_level",
        "selected_level", "actual_level", "chain_version", "level_reason", "usage_failed", "cache_hit",
    )
    # Keep the original insert shape while the levels migration is absent or
    # the batch belongs entirely to unconfigured factories.
    has_level_rows = any(record.get("attempt_id") is not None for record in batch)
    if not has_level_rows:
        columns = columns[:10]
    placeholders = ", ".join(f"${i}" for i in range(1, len(columns) + 1))
    # An explicit arbiter requires SELECT RLS on prospective rows. The
    # writer uses DO NOTHING without reading the conflicting record.
    conflict = " ON CONFLICT DO NOTHING" if has_level_rows else ""
    insert = f"INSERT INTO smart_bi_llm_usage ({', '.join(columns)}) VALUES ({placeholders})"
    await connection.executemany(
        insert + conflict, [tuple(record.get(column) for column in columns) for record in batch],
        timeout=3,
    )


async def _persist_usage_batch(batch):
    from smartbi.config import get_pg_pool
    from smartbi.tenant_ctx import cross_tenant_scope

    pool = await asyncio.wait_for(get_pg_pool(), timeout=2)
    if pool is None:
        logger.warning("No pg_pool available, dropping %d LLM usage records", len(batch))
        return
    with cross_tenant_scope("flush server-collected LLM usage across factories"):
        async with pool.acquire(timeout=2) as connection:
            await asyncio.wait_for(write_usage_batch(connection, batch), timeout=4)


async def _flush_loop() -> None:
    """Background task: batches up to 100 records every 5s, writes to DB."""
    while True:
        try:
            first = await _usage_queue.get()
            batch = [first]
            deadline = time.time() + 5.0
            while len(batch) < 100 and time.time() < deadline:
                try:
                    nxt = await asyncio.wait_for(_usage_queue.get(), timeout=deadline - time.time())
                    batch.append(nxt)
                except asyncio.TimeoutError:
                    break

            await _persist_usage_batch(batch)
        except asyncio.CancelledError:
            raise
        except Exception as e:
            logger.warning(f"LLM usage flush failed: {e}")
            await asyncio.sleep(1.0)


def enable_llm_metrics() -> None:
    """Call during app startup (lifespan) AFTER pg pool is ready."""
    global _enabled, _flush_task
    if _enabled:
        return
    _enabled = True
    _flush_task = asyncio.create_task(_flush_loop(), name="llm_metrics_flusher")
    logger.info("LLM metrics enabled (httpx event_hook + async DB flush)")


async def disable_llm_metrics() -> None:
    global _enabled, _flush_task
    _enabled = False
    if _flush_task is not None:
        _flush_task.cancel()
        try:
            await _flush_task
        except (asyncio.CancelledError, Exception):
            pass
        _flush_task = None
