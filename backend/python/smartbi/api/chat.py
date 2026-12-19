from __future__ import annotations
"""
Chat API for SmartBI

Provides endpoints for AI-powered conversational analysis:
- Drill-down analysis
- Industry benchmarking
- Root cause analysis
- General queries

These endpoints are called by the Java backend's SmartBIIntentService.

Part of SmartBI Phase 6: AI Chat Deep Integration.
"""
from common.ai_failures import failure_text
import asyncio
import hashlib
from contextlib import AsyncExitStack, aclosing, asynccontextmanager, contextmanager
from dataclasses import replace
import json as _json
import logging
import math
from functools import partial
import re
from datetime import date
import time
import unicodedata
from typing import Any, AsyncGenerator, Dict, Iterator, List, Literal, Optional, Sequence, Tuple

from smartbi.services.ask_chart_context import AskChartContext, answer_chart_context
from uuid import UUID

from anyio import CancelScope
from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field, StrictBool
from smartbi.config import coerce_numeric_columns
from smartbi.gold.customer_text import (
    has_displayable_business_result,
    sanitize_customer_ai_text,
)


# Services
from services.cross_analyzer import CrossAnalyzer, DrillDownResult, DimensionHierarchy
from services.industry_benchmark import (
    IndustryBenchmark,
    IndustryCategory
)
from services.insight_dimensions import (
    InsightDimensionAnalyzer,
    InsightDimension,
    InsightReport
)
from services.insight_generator import InsightGenerator
from smartbi.services.insights.llm_client import StreamCompletion
from smartbi.services.question_chart import (
    PRODUCT_SHARE_CACHE_VERSION, explicitly_requested_metrics, is_product_revenue_share, product_revenue_share_month,
)
from smartbi.services.insight_price_visibility import (
    OPERATING_MEASURE, can_view_insight_prices, contains_amount, contains_amount_label, redact_amounts,
    parse_operating_quantity, restricted_chat_scope,
)
from smartbi.services.insights.answer_language import (
    AnswerLanguageError, MESSAGES, business_names, collect_plain_answer, localize_answer, require_language,
    plain_model_answer, verified_source_summary,
)
from common.ai_output_language import DEFAULT_AI_LOCALE, output_prompt, request_ai_locale, valid_output
from common.locale import CONTENT_LANGUAGE
from common.middleware.correlation import get_correlation_id
from common.smartbi_analysis_cache import analysis_result, cached_response, fingerprint, request_scope, result_key
from common.ai_level_context import cache_identity, note_cache_hit
from common.llm_router import LocalModelBusy, is_complete_finish_reason, text_with_finish_reason

# Cache
from common.insight_cache import get_insight_cache

# P2 guardrail (Apr 24 2026): numeric hallucination detection
# C-rec 7 (Apr 25 2026): numeric labeling enforcement (gross/net + basis)
# C-rec 8+9 (Apr 25 2026): concrete actionable recommendations (spec §4.3)
from smartbi.services.llm_guard import (
    ACTION_REC_GUARD_CLAUSE,
    LABELING_GUARD_CLAUSE,
    NUMERIC_GUARD_CLAUSE,
    USER_FRIENDLY_TONE_CLAUSE,
    detect_numeric_hallucination,
)

logger = logging.getLogger(__name__)
_INCOMPLETE_ANALYSIS_NOTICE = "AI 分析未完整生成，请重试。"
_CHINESE_ANSWER_UNAVAILABLE = "暂时无法提供可核实的中文答复，请重试。"
_UPLOAD_LLM_SOFT_TIMEOUT_S = 25.0
_UPLOAD_BOUND_RESULT_PROMPT_VERSION = "upload-bound-result-v7"
_CHAT_WRITEBACK_TIMEOUT_S = 2.5
router = APIRouter(tags=["Chat"])


def _stream_failure_message(err: BaseException) -> str:
    """流式对话失败时给用户的话: 外发被拦 (没有工厂 / 平台账号 / 脱敏失败) 讲清楚没发出, 其余照旧
    (复审 Low 3, Steve 2026-10-29)。"""
    from common.llm_client import EgressRedactionError, egress_refusal_message
    if isinstance(err, LocalModelBusy):
        return str(err)
    if isinstance(err, EgressRedactionError):
        return egress_refusal_message(err)
    return failure_text("chat")



_CHAT_PENDING_BG_TASKS: set[asyncio.Task] = set()


def _spawn_chat_bg(coro) -> asyncio.Task:
    """Anchor chat writebacks without importing the heavy analytics API module."""
    task = asyncio.create_task(coro)
    _CHAT_PENDING_BG_TASKS.add(task)
    task.add_done_callback(_CHAT_PENDING_BG_TASKS.discard)
    return task


@asynccontextmanager
async def _stream_compute_task(coro):
    task = asyncio.create_task(coro)
    try:
        yield task
    finally:
        if not task.done():
            task.cancel()
            # Starlette cancels the response scope on disconnect. Join the task before
            # the caller returns its database connection to the pool.
            with CancelScope(shield=True):
                await asyncio.gather(task, return_exceptions=True)


async def _analysis_events_with_cleanup(source_factory):
    leases = AsyncExitStack()
    source = source_factory(leases)
    try:
        async for event in source:
            yield event
    finally:
        # Disconnect can arrive while reading the next event or while sending one.
        with CancelScope(shield=True):
            try:
                await source.aclose()
            finally:
                await leases.aclose()


async def _log_template_hit_safe(pool, query, factory_id, upload_id, template_code, answer, wall_ms):
    """Safe wrapper around log_template_hit — swallows exceptions so a DB
    hiccup never breaks the SSE stream."""
    try:
        from smartbi.services.llm_fallback_logger import log_template_hit
        return await log_template_hit(
            pool, query, factory_id, upload_id, template_code, answer, wall_ms,
        )
    except Exception as e:
        logger.warning(f"[template-log] wrapper failed: {e}")
        return None


def _build_qa_input_text(query: str, data_context: Optional[str]) -> str:
    """Build a self-contained input_text for chat_qa corpus samples.

    The (input_text → teacher_output) pair must be self-contained so a future
    model learns to answer FROM data, not hallucinate numbers.  A bare user
    query gives zero grounding — we mirror the pattern used by
    ``_corpus_input_text`` in chart_insight_service.py: embed the query PLUS
    a summary of the structured data / aggregates that produced the answer.

    data_context: a pre-built string of aggregated facts / stats (ideally
    key-value pairs like "revenue=¥1.2M, top_item=猪舌×531盒").  If None or
    empty, the query is still captured but tagged quality=3 (bare organic).
    """
    header = "chat_qa|general_analysis"
    if data_context:
        return f"{header}|query:{query}|data_context:{data_context}"
    # No data context available — still useful, but lower quality
    return f"{header}|query:{query}"


def _derive_business_type(factory_id: Optional[str]) -> str:
    """Classify the only supported SmartBI chat domain: food factories."""
    return "factory" if factory_id else "unknown"


def _qa_lint_has_data_context(data_context: Optional[str]) -> bool:
    """Return True if data_context is substantive enough to justify quality=4.

    Criteria (per spec §4 G1): has data context + passes basic no-fake-data
    lint. We check that data_context is non-empty, reasonably long (>20 chars),
    and contains at least one numeric figure (¥ amount, row count, percentage…).
    """
    if not data_context or len(data_context.strip()) < 20:
        return False
    import re
    # Must contain at least one numeric token (number / ¥ / % / 条/行/条)
    return bool(re.search(r'[\d¥%]', data_context))


def _build_qa_data_context(
    data: Optional[list],
    insights_result: Optional[dict],
) -> Optional[str]:
    """Build a compact data-context string from the structured data and analysis
    aggregates that produced the chat answer.

    Mirrors the spirit of ``_corpus_input_text`` in chart_insight_service.py:
    bake the real underlying figures into the input_text so the (input→output)
    pair is self-contained and a future model learns from data, not from
    memorising the question.

    Returns a compact key=value summary string, or None if no usable facts found.
    """
    try:
        parts: list = []
        if data:
            parts.append(f"rows={len(data)}")
            # Column names give domain context
            if data[0] and isinstance(data[0], dict):
                cols = list(data[0].keys())[:8]
                parts.append(f"cols=[{','.join(str(c) for c in cols)}]")
                # Collect numeric column totals / ranges as grounding figures
                import pandas as pd
                try:
                    df = pd.DataFrame(data)
                    numeric_cols = df.select_dtypes(include=["number"]).columns.tolist()
                    for col in numeric_cols[:4]:
                        col_sum = df[col].sum()
                        col_max = df[col].max()
                        if col_sum != 0:
                            parts.append(f"{col}_sum={col_sum:.2f}")
                        elif col_max != 0:
                            parts.append(f"{col}_max={col_max:.2f}")
                except Exception:
                    pass
        if insights_result and isinstance(insights_result, dict):
            summary = insights_result.get("summary", "")
            if summary and summary not in ("数据分析完成。", ""):
                # First 120 chars of summary as grounding context
                parts.append(f"summary_snippet={summary[:120]}")
        if not parts:
            return None
        return "; ".join(parts)
    except Exception:
        return None


NO_CAPTURE_HEADER = "x-no-training-capture"


def _no_capture_requested(http_request) -> bool:
    """Java 内部调用明确要求这次的问答不留存 (平台授权 AI 分析入口, 提示词里有保密产品的成本)。

    只认内部调用: 拿 JWT 来的请求带这个头不算数, 工厂侧默认照旧采集。
    """
    state = getattr(http_request, "state", None)
    if getattr(state, "auth_method", None) != "internal":
        return False
    headers = getattr(http_request, "headers", None)
    return headers is not None and headers.get(NO_CAPTURE_HEADER) == "1"


async def _capture_qa_distillation(
    query: str,
    answer: str,
    http_request,
    *,
    data_context: Optional[str] = None,
) -> None:
    """Capture an AI Q&A teacher pair into the distillation corpus.

    **P0-1 fix (2026-06-11)**:
    - input_text now embeds a data-context summary (not just the bare query)
      so the (input→output) pair teaches FROM data, not hallucination.
    - business_type derived from the trusted factory identity.
    - quality assigned: 4 if data context passes lint (substantive numerics), else 3.

    Fire-and-forget — NEVER raises, never affects the response.
    Only called on freshly-generated LLM answers (cache-hit returns upstream).
    """
    try:
        if not query or not answer or _no_capture_requested(http_request):
            return
        from smartbi.config import get_pg_pool
        from smartbi.services.distillation_capture import persist_distillation_sample
        factory_id = (
            getattr(http_request.state, 'factory_id', None)
            if hasattr(http_request, 'state') else None
        )
        business_type = _derive_business_type(factory_id)
        input_text = _build_qa_input_text(query, data_context)
        locale = request_ai_locale(http_request)
        if locale != DEFAULT_AI_LOCALE:
            input_text = f"Language: {locale}\n{input_text}"
        quality = 4 if _qa_lint_has_data_context(data_context) else 3
        pool = await get_pg_pool()
        await persist_distillation_sample(
            pool,
            source="chat_qa",
            task_type="qa",
            input_text=input_text,
            teacher_output=answer,
            business_type=business_type,
            factory_id=factory_id,
            quality=quality,
            metadata={"has_data_context": data_context is not None and len((data_context or "")) >= 20,
                      "locale": locale},
        )
    except Exception as e:  # belt-and-suspenders; helper already swallows
        logger.debug(f"[distill] qa capture skipped (non-blocking): {e}")


# H4 (Apr 27 2026): shared helpers for v2 conv memory across multiple SSE
# endpoints (drill_down_stream / root_cause_stream / benchmark_stream).
# Keeps the lookup + writeback logic DRY across endpoints.
async def _v2_conv_lookup(http_request, session_id: Optional[str]) -> tuple[Optional[Dict], Optional[str], Optional[int]]:  # noqa: E501
    """Phase 0 v2 conv memory lookup. Returns (parent_dict, factory_id, user_id).

    parent_dict is None when session_id absent / no factory / lookup fails.
    factory_id and user_id are extracted regardless (used by writeback).
    """
    factory_id = (
        getattr(http_request.state, 'factory_id', None)
        if hasattr(http_request, 'state') else None
    )
    raw_user_id = (
        getattr(http_request.state, 'user_id', None)
        if hasattr(http_request, 'state') else None
    )
    from smartbi.services.chat_session_service import parse_trusted_user_id
    user_id = parse_trusted_user_id(raw_user_id)

    # A session without an authenticated numeric user must never degrade to a
    # factory-only lookup. Multiple users can share a factory and even a device;
    # factory-only lookup would reintroduce cross-user conversation disclosure.
    if not session_id or not factory_id or user_id is None:
        return (None, factory_id, user_id)
    try:
        from smartbi.services.chat_session_service import ChatSessionService, parent_for_upload
        from smartbi.config import get_pg_pool as _gp
        pool = await _gp()
        if pool is None:
            return (None, factory_id, user_id)
        parent = await ChatSessionService(pool).lookup(
            session_id, factory_id, user_id=user_id
        )
        return (parent_for_upload(parent, None), factory_id, user_id)
    except Exception:
        logger.warning("[v2-conv-lookup] failed (non-fatal): error_code=SESSION_LOOKUP_FAILED")
        return (None, factory_id, user_id)


def _v2_inject_context(parent: Optional[Dict], user_prompt: str) -> str:
    """Prepend v2 conv memory context to user_prompt if parent available."""
    if not parent:
        return user_prompt
    try:
        from smartbi.services.chat_session_service import build_context_block
        ctx = build_context_block(parent)
        if ctx:
            return ctx + user_prompt
    except Exception as e:
        logger.warning(f"[v2-conv-inject] failed (non-fatal): {e}")
    return user_prompt


def _v2_writeback_bg(session_id: Optional[str], factory_id: Optional[str],
                     user_id: Optional[int], query: str, answer: str,
                     template_code: Optional[str] = None,
                     upload_id: Optional[int] = None) -> None:
    """Fire-and-forget v2 writeback. Anchored in _PENDING_BG_TASKS so survives
    generator cancellation. Skipped silently when session_id or factory_id missing.
    """
    if (
        not session_id
        or not factory_id
        or user_id is None
        or user_id <= 0
        or not answer
    ):
        return
    try:
        from smartbi.services.chat_session_service import ChatSessionService
        from smartbi.config import get_pg_pool as _gp
        from smartbi.api.materialized_analytics import _spawn_bg

        async def _do_upsert():
            pool = await _gp()
            if pool is None:
                return
            await ChatSessionService(pool).upsert(
                session_id=session_id,
                factory_id=factory_id,
                parent_query=query,
                parent_answer_summary=answer,
                parent_template_code=template_code,
                parent_upload_id=upload_id,
                user_id=user_id,
            )
        _spawn_bg(_do_upsert())
    except Exception:
        logger.warning("[v2-conv-writeback] failed (non-fatal): error_code=SESSION_WRITEBACK_FAILED")


# ============================================================================
# Chat Cache Helpers
# ============================================================================

def _make_chat_cache_key(query_type: str, **kwargs) -> str:
    """
    Build a cache key for chat endpoints.

    Combines query_type with arbitrary keyword arguments into a stable
    SHA-256 hash (24-char hex). Data lists use a complete, deterministic,
    order-sensitive digest so a change after the first few rows cannot reuse
    a stale analysis. Rows are hashed incrementally to avoid building a second
    copy of the complete dataset in memory.
    """
    parts: Dict[str, Any] = {"t": query_type}
    for k, v in sorted(kwargs.items()):
        if k == "data" and isinstance(v, list):
            digest = hashlib.sha256()
            for row in v:
                encoded = _json.dumps(
                    row,
                    sort_keys=True,
                    ensure_ascii=False,
                    default=str,
                    separators=(",", ":"),
                ).encode("utf-8")
                digest.update(len(encoded).to_bytes(8, "big"))
                digest.update(encoded)
            parts[k] = {"rows": len(v), "sha256": digest.hexdigest()}
        else:
            parts[k] = v
    raw = _json.dumps(parts, sort_keys=True, ensure_ascii=False, default=str)
    return hashlib.sha256(raw.encode()).hexdigest()[:24]


def _chat_cache_get(key: Optional[str]) -> Optional[Any]:
    """Look up a chat result in InsightCache. Returns payload or None.

    ``key=None`` means this request must not touch the cache (no-capture signal).
    """
    if key is None:
        return None
    entry = get_insight_cache().get(key)
    if entry is not None:
        logger.info(f"[ChatCache] HIT key={key[:12]}...")
        return entry.insights  # stored payload
    return None


def _chat_cache_set(key: Optional[str], payload: Any) -> None:
    """Store a chat result in InsightCache. ``key=None``: see ``_chat_cache_get``."""
    if key is None:
        return
    get_insight_cache().set(key, payload)
    logger.info(f"[ChatCache] SET key={key[:12]}...")


def _trusted_chat_identity(http_request: Request) -> tuple[Optional[str], str, Optional[int]]:
    """Return middleware-authenticated role/user dimensions for chat isolation.

    The JSON body and raw headers are deliberately ignored. Missing/blank roles
    are represented as least privilege, and only a positive numeric trusted user
    may participate in conversation-memory lookup/writeback.
    """
    state = getattr(http_request, "state", None)
    raw_role = getattr(state, "role", None) if state is not None else None
    trusted_role = str(raw_role).strip().lower() if raw_role is not None else ""
    trusted_role = trusted_role or None

    raw_user_id = getattr(state, "user_id", None) if state is not None else None
    from smartbi.services.chat_session_service import parse_trusted_user_id
    session_user_id = parse_trusted_user_id(raw_user_id)
    trusted_user_key = (
        str(session_user_id)
        if session_user_id is not None
        else "__NO_TRUSTED_USER__"
    )

    return trusted_role, trusted_user_key, session_user_id


def _validated_analysis_context(
    context: Optional[Dict[str, Any]],
) -> Dict[str, Any]:
    """Validate the neutral analysis context used by factory analytics."""
    if not context:
        return {}
    fields = {"store_id", "store_name", "start_date", "end_date", "comparison_start_date", "comparison_end_date", "time_anchor_date"}
    date_fields = {"start_date", "end_date", "comparison_start_date", "comparison_end_date", "time_anchor_date"}
    labels = {"store_id": "store id", "store_name": "store name", "start_date": "start date", "end_date": "end date", "comparison_start_date": "comparison start date", "comparison_end_date": "comparison end date", "time_anchor_date": "time anchor date"}
    unknown = sorted(set(context) - fields)
    if unknown:
        raise HTTPException(status_code=422, detail="analysis context field is not supported")

    validated: Dict[str, Any] = {}
    for key in fields:
        raw_value = context.get(key)
        if raw_value is None:
            continue
        field_label = labels[key]
        if not isinstance(raw_value, str):
                raise HTTPException(status_code=422, detail=f"分析上下文的{field_label}格式无效")
        value = raw_value.strip()
        if not value:
            continue
        max_length = 160 if key == "store_name" else 64
        if key in date_fields:
            max_length = 10
        if len(value) > max_length:
            raise HTTPException(status_code=422, detail=f"分析上下文的{field_label}过长")
        if key in date_fields:
            try:
                parsed = date.fromisoformat(value)
            except ValueError:
                raise HTTPException(
                    status_code=422,
                    detail=f"分析上下文的{field_label}必须使用年-月-日格式",
                ) from None
            if parsed.isoformat() != value:
                raise HTTPException(
                    status_code=422,
                    detail=f"分析上下文的{field_label}必须使用年-月-日格式",
                )
            validated[key] = parsed
        else:
            validated[key] = value

    for start_key, end_key in (
        ("start_date", "end_date"),
        ("comparison_start_date", "comparison_end_date"),
    ):
        has_start = start_key in validated
        has_end = end_key in validated
        if has_start != has_end:
            raise HTTPException(status_code=422, detail="分析上下文日期范围必须同时提供开始和结束日期")
        if has_start and validated[start_key] > validated[end_key]:
            raise HTTPException(status_code=422, detail="分析上下文开始日期不能晚于结束日期")
        if has_start and (validated[end_key] - validated[start_key]).days + 1 > 366:
            raise HTTPException(status_code=422, detail="分析上下文的单个日期范围不能超过366天")
    if "comparison_start_date" in validated and "start_date" not in validated:
        raise HTTPException(status_code=422, detail="分析上下文对比日期必须与主日期范围同时提供")

    has_comparison = "comparison_start_date" in validated
    anchor = validated.get("time_anchor_date")
    if has_comparison and anchor is None:
        raise HTTPException(status_code=422, detail="分析上下文日期对比必须提供有效的时间基准日期")
    if has_comparison:
        primary_start = validated["start_date"]
        primary_end = validated["end_date"]
        comparison_start = validated["comparison_start_date"]
        comparison_end = validated["comparison_end_date"]
        ranges_are_disjoint = (
            primary_end < comparison_start
            or comparison_end < primary_start
        )
        if not ranges_are_disjoint:
            raise HTTPException(status_code=422, detail="主日期范围与对比日期范围不能重叠")

    if anchor is not None:
        try:
            earliest_allowed = anchor.replace(year=anchor.year - 2)
        except ValueError:
            # A leap-day anchor maps to the last valid day in February.
            earliest_allowed = anchor.replace(year=anchor.year - 2, day=28)
        ranges = []
        if "start_date" in validated:
            ranges.append((validated["start_date"], validated["end_date"]))
        if has_comparison:
            ranges.append((
                validated["comparison_start_date"],
                validated["comparison_end_date"],
            ))
        if any(end > anchor for _start, end in ranges):
            raise HTTPException(status_code=422, detail="分析上下文日期不能晚于时间基准日期")
        if any(start < earliest_allowed for start, _end in ranges):
            raise HTTPException(status_code=422, detail="分析上下文日期不能早于时间基准日期前两年")
    return validated


# ============================================================================
# Request/Response Models
# ============================================================================

class DrillDownRequest(BaseModel):
    """Request for drill-down analysis"""
    sheet_id: str = Field(..., description="Sheet identifier")
    dimension: str = Field(..., description="Dimension to drill down on")
    filter_value: Optional[str] = Field(None, description="Value to filter on")
    measures: List[str] = Field(default=["amount", "revenue", "profit"], description="Measures to aggregate")
    aggregation: str = Field(default="sum", description="Aggregation method")
    data: Optional[List[Dict[str, Any]]] = Field(None, description="Data to analyze (if not from cache)")
    # P4: Multi-level drill-down fields
    hierarchy_type: Optional[str] = Field(None, description="Hierarchy type: time, geography, organization, product")
    current_level: Optional[int] = Field(None, description="Current level index in hierarchy")
    breadcrumb: Optional[List[Dict[str, str]]] = Field(default=None, description="Breadcrumb trail")
    # H4 (Apr 27 2026): v2 conv memory hook
    session_id: Optional[str] = Field(None, description="v2 conv memory session_id")


class DrillDownResponse(BaseModel):
    """Response for drill-down analysis"""
    success: bool
    error: Optional[str] = None
    result: Optional[Dict[str, Any]] = None
    chart_config: Optional[Dict[str, Any]] = None
    processing_time_ms: int = 0
    # P4: Multi-level drill-down fields
    available_dimensions: List[str] = []
    hierarchy: Optional[Dict[str, Any]] = None
    breadcrumb: List[Dict[str, str]] = []
    current_level: Optional[int] = None
    max_level: Optional[int] = None


class BenchmarkRequest(BaseModel):
    """Request for industry benchmark comparison"""
    sheet_id: str = Field(..., description="Sheet identifier")
    industry: str = Field(..., description="Industry for comparison (food_processing, retail, etc.)")
    metrics: Dict[str, float] = Field(..., description="Company metrics to compare")
    metric_mapping: Optional[Dict[str, str]] = Field(None, description="Optional metric name mapping")
    # H4 (Apr 27 2026): v2 conv memory hook
    session_id: Optional[str] = Field(None, description="v2 conv memory session_id")


class BenchmarkResponse(BaseModel):
    """Response for benchmark comparison"""
    success: bool
    error: Optional[str] = None
    result: Optional[Dict[str, Any]] = None
    sources: List[str] = []
    processing_time_ms: int = 0


class RootCauseRequest(BaseModel):
    """Request for root cause analysis"""
    sheet_id: str = Field(..., description="Sheet identifier")
    kpi: str = Field(..., description="KPI to analyze")
    threshold: float = Field(default=0.1, description="Significance threshold")
    data: Optional[List[Dict[str, Any]]] = Field(None, description="Data to analyze")
    # H4 (Apr 27 2026): v2 conv memory hook
    session_id: Optional[str] = Field(None, description="v2 conv memory session_id")


class RootCauseResponse(BaseModel):
    """Response for root cause analysis"""
    success: bool
    error: Optional[str] = None
    kpi: str = ""
    root_causes: List[Dict[str, Any]] = []
    correlations: List[Dict[str, Any]] = []
    recommendations: List[str] = []
    processing_time_ms: int = 0


class GeneralAnalysisRequest(BaseModel):
    """Request for general analysis (accepts both Python and Java field names)"""
    sheet_id: Optional[str] = Field(None, description="Sheet identifier (optional for standalone queries)")
    upload_explicitly_selected: bool = Field(False, description="True when the caller explicitly selected sheet_id")
    source_scope: Optional[Literal["default_upload"]] = None
    chart_context: Optional[AskChartContext] = None
    auto_select_upload: bool = Field(False, description="Select an upload by model decision after the business lookup")
    query: Optional[str] = Field(None, description="Analysis query/question")
    message: Optional[str] = Field(None, description="Alias for query (Java compat)")
    batch_cost: StrictBool = False
    data: Optional[List[Dict[str, Any]]] = Field(None, description="Data to analyze")
    context: Optional[Dict[str, Any]] = Field(None, description="Additional context")
    fields: Optional[List[Dict[str, str]]] = Field(None, description="Field mappings")

    template_code: Optional[str] = Field(None, description="Materialized analysis selected by a shortcut")
    user_id: Optional[str] = Field(None, description="User ID (Java compat)")
    session_id: Optional[str] = Field(None, description="Session ID (Java compat)")
    turn_id: Optional[UUID] = Field(None, description="Stable browser turn ID shared by retries")
    enable_thinking: Optional[bool] = Field(None, description="Enable thinking mode (Java compat)")
    thinking_budget: Optional[int] = Field(None, description="Thinking budget (Java compat)")
    allow_tenant_data_fallback: bool = Field(
        True,
        description=(
            "Allow loading tenant-owned upload data when no request data was supplied. "
            "Trusted browser flows default to the historical behavior; internal callers "
            "that provide their own context should set this to false."
        ),
    )

    @property
    def effective_query(self) -> str:
        return self.query or self.message or ""

    def has_selected_upload(self, owned_upload_id: Optional[int]) -> bool:
        return owned_upload_id is not None and (
            self.upload_explicitly_selected or self.source_scope == "default_upload"
        )

    def upload_scope(self) -> str:
        if self.auto_select_upload:
            return "automatic_upload"
        return self.source_scope or "current_upload"


class GeneralAnalysisResponse(BaseModel):
    """Response for general analysis (includes Java-compat fields)"""
    success: bool
    error: Optional[str] = None
    warning: Optional[str] = None
    incomplete: bool = False
    incompleteReason: Optional[str] = None
    answer: str = ""
    aiAnalysis: Optional[str] = None
    reasoningContent: Optional[str] = None
    thinkingEnabled: Optional[bool] = None
    sessionId: Optional[str] = None
    messageCount: Optional[int] = None
    insights: List[Dict[str, Any]] = []
    charts: List[Dict[str, Any]] = []
    suggestedFollowups: List[Dict[str, str]] = []
    queryPlanHash: Optional[str] = None
    executedResolvers: List[str] = []
    processing_time_ms: int = 0
    cacheHit: bool = False
    cacheToken: Optional[str] = None
    # Model calls made for this request (provider/model/inputTokens/outputTokens/latencyMs/calls);
    # None when no model was called. Unknown token counts stay None, never 0.
    llmMeta: Optional[Dict[str, Any]] = None
    uploadId: Optional[int] = None
    sourceScope: Optional[str] = None
    chartContextHandled: bool = False
    upload_computed: bool = Field(False, exclude=True)

class MultiDimensionRequest(BaseModel):
    """Request for multi-dimensional insight analysis"""
    sheet_id: str = Field(..., description="Sheet identifier")
    data: List[Dict[str, Any]] = Field(..., description="Data to analyze")
    dimensions: Optional[List[str]] = Field(None, description="Insight dimensions to focus on")
    context: Optional[Dict[str, Any]] = Field(None, description="Analysis context")


class MultiDimensionResponse(BaseModel):
    """Response for multi-dimensional analysis"""
    success: bool
    error: Optional[str] = None
    executive_summary: str = ""
    insights: List[Dict[str, Any]] = []
    risk_alerts: List[Dict[str, Any]] = []
    opportunities: List[Dict[str, Any]] = []
    processing_time_ms: int = 0


# ============================================================================
# Data Store (In-memory cache for demo, replace with proper storage)
# ============================================================================

from cachetools import TTLCache  # noqa: E402

_sheet_data_cache: TTLCache = TTLCache(maxsize=50, ttl=3600)


def get_sheet_data(
    factory_id: str,
    sheet_id: str,
) -> Optional[List[Dict[str, Any]]]:
    """Get cached sheet data from a tenant-scoped namespace."""
    return _sheet_data_cache.get((factory_id, sheet_id))


def cache_sheet_data(
    factory_id: str,
    sheet_id: str,
    data: List[Dict[str, Any]],
) -> None:
    """Cache sheet data without allowing cross-tenant key collisions."""
    _sheet_data_cache[(factory_id, sheet_id)] = data


def _require_trusted_factory_id(http_request: Request) -> str:
    """Return the middleware-authenticated tenant or fail closed.

    General analysis can read cached and persisted uploads, so a tenant supplied
    in the JSON body is never an acceptable authorization source. The only
    trusted identity is the value written to ``request.state`` by
    ``JWTAuthMiddleware``.
    """
    raw_factory_id = (
        getattr(http_request.state, "factory_id", None)
        if hasattr(http_request, "state")
        else None
    )
    factory_id = str(raw_factory_id).strip() if raw_factory_id is not None else ""
    if not factory_id:
        raise HTTPException(status_code=403, detail="TRUSTED_TENANT_REQUIRED")
    return factory_id


async def _require_owned_upload_id(
    sheet_id: Optional[str],
    factory_id: str,
) -> Optional[int]:
    """Validate an optional upload id without revealing cross-tenant existence."""
    if sheet_id is None:
        return None
    try:
        upload_id = int(sheet_id)
    except (TypeError, ValueError):
        raise HTTPException(status_code=404, detail="UPLOAD_NOT_FOUND") from None
    if upload_id <= 0:
        raise HTTPException(status_code=404, detail="UPLOAD_NOT_FOUND")

    from smartbi.config import get_pg_pool

    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(status_code=503, detail="TENANT_OWNERSHIP_UNAVAILABLE")
    try:
        async with pool.acquire() as conn:
            row = await conn.fetchrow(
                """
                SELECT id
                FROM smart_bi_pg_excel_uploads
                WHERE id = $1 AND factory_id = $2
                """,
                upload_id,
                factory_id,
            )
    except Exception as exc:
        logger.error(
            "Upload ownership validation failed: error_code=TENANT_OWNERSHIP_DB_ERROR"
        )
        raise HTTPException(
            status_code=503,
            detail="TENANT_OWNERSHIP_UNAVAILABLE",
        ) from exc
    if row is None:
        raise HTTPException(status_code=404, detail="UPLOAD_NOT_FOUND")
    return upload_id


# ============================================================================
# Endpoints
# ============================================================================

@router.post("/drill-down", response_model=DrillDownResponse)
async def drill_down(
    request: DrillDownRequest,
    http_request: Request,
) -> DrillDownResponse:
    """
    Perform drill-down analysis on a dimension.

    Called by Java when user asks questions like:
    - "按区域拆分看看"
    - "华东区具体怎么样"
    - "深入分析产品类别"

    Args:
        request: DrillDownRequest with dimension and filter parameters

    Returns:
        DrillDownResponse with detailed breakdown and chart config
    """
    start_time = time.time()

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    # Cache lookup
    cache_key = _make_chat_cache_key(
        "drill_down",
        factory_id=trusted_factory_id,
        sheet_id=request.sheet_id,
        dimension=request.dimension,
        filter_value=request.filter_value,
        measures=request.measures,
        aggregation=request.aggregation,
        hierarchy_type=request.hierarchy_type,
        current_level=request.current_level,
        data=request.data,
    )
    cached = _chat_cache_get(cache_key)
    if cached is not None:
        cached["processing_time_ms"] = 0
        return DrillDownResponse(**cached)

    try:
        # Get data from request or cache
        data = request.data
        if not data:
            data = get_sheet_data(trusted_factory_id, request.sheet_id)

        if not data:
            return DrillDownResponse(
                success=False,
                error=f"No data found for sheet {request.sheet_id}",
                processing_time_ms=int((time.time() - start_time) * 1000)
            )

        # Convert to DataFrame for analysis
        import pandas as pd
        df = coerce_numeric_columns(pd.DataFrame(data))

        # Validate dimension exists
        if request.dimension not in df.columns:
            available = df.columns.tolist()
            return DrillDownResponse(
                success=False,
                error=f"Dimension '{request.dimension}' not found. Available: {available}",
                processing_time_ms=int((time.time() - start_time) * 1000)
            )

        # Find valid measures
        valid_measures = [m for m in request.measures if m in df.columns]
        if not valid_measures:
            # Use all numeric columns as measures
            valid_measures = df.select_dtypes(include=['number']).columns.tolist()

        if not valid_measures:
            return DrillDownResponse(
                success=False,
                error="未检测到数值型字段，无法进行分析",
                processing_time_ms=int((time.time() - start_time) * 1000)
            )

        # P4: Determine child dimension via hierarchy or auto-detection
        detected_hierarchy = auto_detect_hierarchy(df.columns.tolist())
        child_dimension = None
        hierarchy_info = None
        new_breadcrumb = list(request.breadcrumb or [])

        if request.hierarchy_type and request.hierarchy_type in DimensionHierarchy.HIERARCHIES:
            # Explicit hierarchy provided
            levels = DimensionHierarchy.HIERARCHIES[request.hierarchy_type]["levels"]
            current_lvl = request.current_level or 0
            # Map level names to actual column names in data
            level_columns = _map_hierarchy_to_columns(levels, df.columns.tolist())
            if current_lvl + 1 < len(level_columns):
                child_dimension = level_columns[current_lvl + 1]
            hierarchy_info = {
                "type": request.hierarchy_type,
                "levels": level_columns,
                "current_level": current_lvl + 1,
                "max_level": len(level_columns) - 1
            }
        elif detected_hierarchy and request.filter_value:
            # Auto-detected hierarchy
            h_type, h_levels = detected_hierarchy
            current_dim_idx = -1
            for i, lvl in enumerate(h_levels):
                if lvl == request.dimension:
                    current_dim_idx = i
                    break
            if current_dim_idx >= 0 and current_dim_idx + 1 < len(h_levels):
                child_dimension = h_levels[current_dim_idx + 1]
                hierarchy_info = {
                    "type": h_type,
                    "levels": h_levels,
                    "current_level": current_dim_idx + 1,
                    "max_level": len(h_levels) - 1
                }

        # Perform drill-down
        analyzer = CrossAnalyzer()

        if request.filter_value:
            # Determine the target dimension for breakdown
            drill_child = child_dimension or request.dimension  # noqa: F841
            if child_dimension and child_dimension != request.dimension:
                # True hierarchical drill-down: filter parent, break down by child
                result = await analyzer.drill_down(
                    df=df,
                    parent_dimension=request.dimension,
                    parent_value=request.filter_value,
                    child_dimension=child_dimension,
                    measures=valid_measures,
                    aggregation=request.aggregation
                )
            else:
                # Same dimension filter (original behavior)
                result = await analyzer.drill_down(
                    df=df,
                    parent_dimension=request.dimension,
                    parent_value=request.filter_value,
                    child_dimension=request.dimension,
                    measures=valid_measures,
                    aggregation=request.aggregation
                )

            # Update breadcrumb
            new_breadcrumb.append({
                "dimension": request.dimension,
                "value": request.filter_value
            })
        else:
            # Simple aggregation by dimension
            agg_funcs = {m: request.aggregation for m in valid_measures}
            grouped = df.groupby(request.dimension).agg(agg_funcs).reset_index()

            if valid_measures:
                grouped = grouped.sort_values(valid_measures[0], ascending=False)

            result = DrillDownResult(
                success=True,
                parent_dimension="all",
                parent_value="*",
                child_dimension=request.dimension,
                data=grouped.to_dict(orient="records"),
                summary={
                    "dimension": request.dimension,
                    "unique_values": len(grouped),
                    "total_records": len(df),
                    "measure_totals": {m: float(grouped[m].sum()) for m in valid_measures}
                }
            )

            # Generate chart config
            result.chart_config = _generate_bar_chart_config(
                request.dimension, valid_measures, grouped
            )

        # P4: Detect available dimensions for further drill-down
        available_dims = _find_available_dimensions(df, request.dimension, valid_measures)

        response = DrillDownResponse(
            success=result.success,
            error=result.error,
            result=result.to_dict() if result.success else None,
            chart_config=result.chart_config,
            processing_time_ms=int((time.time() - start_time) * 1000),
            available_dimensions=available_dims,
            hierarchy=hierarchy_info,
            breadcrumb=new_breadcrumb,
            current_level=hierarchy_info["current_level"] if hierarchy_info else None,
            max_level=hierarchy_info["max_level"] if hierarchy_info else None
        )

        # Cache successful result
        if response.success:
            _chat_cache_set(cache_key, response.dict())

        return response

    except Exception as e:
        logger.error(f"Drill-down failed: {e}", exc_info=True)
        return DrillDownResponse(
            success=False,
            error=failure_text("chat"),
            processing_time_ms=int((time.time() - start_time) * 1000)
        )


@router.post("/benchmark", response_model=BenchmarkResponse)
async def benchmark(
    request: BenchmarkRequest,
    http_request: Request,
) -> BenchmarkResponse:
    """
    Compare metrics with industry benchmarks.

    Called by Java when user asks questions like:
    - "跟行业比怎么样"
    - "我们的毛利率在行业什么水平"
    - "对标同行业"

    Args:
        request: BenchmarkRequest with industry and metrics

    Returns:
        BenchmarkResponse with comparison results and recommendations
    """
    start_time = time.time()

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    # Cache lookup
    cache_key = _make_chat_cache_key(
        "benchmark",
        factory_id=trusted_factory_id,
        sheet_id=request.sheet_id,
        industry=request.industry,
        metrics=request.metrics,
        metric_mapping=request.metric_mapping,
    )
    cached = _chat_cache_get(cache_key)
    if cached is not None:
        cached["processing_time_ms"] = 0
        return BenchmarkResponse(**cached)

    try:
        # Map industry string to enum
        industry_map = {
            "food_processing": IndustryCategory.FOOD_PROCESSING,
            "food": IndustryCategory.FOOD_PROCESSING,
            "食品加工": IndustryCategory.FOOD_PROCESSING,
            "食品": IndustryCategory.FOOD_PROCESSING,
            "retail": IndustryCategory.RETAIL,
            "零售": IndustryCategory.RETAIL,
            "manufacturing": IndustryCategory.MANUFACTURING,
            "制造": IndustryCategory.MANUFACTURING
        }

        industry_enum = industry_map.get(
            request.industry.lower(),
            IndustryCategory.FOOD_PROCESSING
        )

        # Perform benchmark comparison
        benchmark_service = IndustryBenchmark()
        result = await benchmark_service.compare_with_industry(
            company_metrics=request.metrics,
            industry=industry_enum,
            metric_mapping=request.metric_mapping
        )

        response = BenchmarkResponse(
            success=result.success,
            error=result.error,
            result=result.to_dict() if result.success else None,
            sources=result.data_sources,
            processing_time_ms=int((time.time() - start_time) * 1000)
        )

        # Cache successful result
        if response.success:
            _chat_cache_set(cache_key, response.dict())

        return response

    except Exception as e:
        logger.error(f"Benchmark failed: {e}", exc_info=True)
        return BenchmarkResponse(
            success=False,
            error=failure_text("chat"),
            processing_time_ms=int((time.time() - start_time) * 1000)
        )


@router.post("/root-cause", response_model=RootCauseResponse)
async def root_cause(
    request: RootCauseRequest,
    http_request: Request,
) -> RootCauseResponse:
    """
    Analyze root causes for a KPI change.

    Called by Java when user asks questions like:
    - "为什么利润下降"
    - "分析销售额下滑原因"
    - "利润率降低的原因是什么"

    Args:
        request: RootCauseRequest with KPI and threshold

    Returns:
        RootCauseResponse with identified causes and recommendations
    """
    start_time = time.time()

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    # Cache lookup
    cache_key = _make_chat_cache_key(
        "root_cause",
        factory_id=trusted_factory_id,
        sheet_id=request.sheet_id,
        kpi=request.kpi,
        threshold=request.threshold,
        data=request.data,
    )
    cached = _chat_cache_get(cache_key)
    if cached is not None:
        cached["processing_time_ms"] = 0
        return RootCauseResponse(**cached)

    try:
        # Get data
        data = request.data
        if not data:
            data = get_sheet_data(trusted_factory_id, request.sheet_id)

        if not data:
            return RootCauseResponse(
                success=False,
                error=f"No data found for sheet {request.sheet_id}",
                kpi=request.kpi,
                processing_time_ms=int((time.time() - start_time) * 1000)
            )

        import pandas as pd
        df = coerce_numeric_columns(pd.DataFrame(data))

        # Validate KPI exists
        if request.kpi not in df.columns:
            return RootCauseResponse(
                success=False,
                error=f"KPI '{request.kpi}' not found in data",
                kpi=request.kpi,
                processing_time_ms=int((time.time() - start_time) * 1000)
            )

        # Perform correlation analysis
        numeric_cols = df.select_dtypes(include=['number']).columns.tolist()
        other_cols = [c for c in numeric_cols if c != request.kpi]

        correlations = []
        root_causes = []

        if other_cols:
            # Calculate correlations with KPI
            kpi_values = df[request.kpi]

            for col in other_cols:
                try:
                    corr = kpi_values.corr(df[col])
                    if abs(corr) > request.threshold:
                        correlations.append({
                            "factor": col,
                            "correlation": round(corr, 3),
                            "relationship": "正相关" if corr > 0 else "负相关",
                            "strength": "强" if abs(corr) > 0.7 else "中等" if abs(corr) > 0.4 else "弱"
                        })
                except Exception:
                    continue

            # Sort by correlation strength
            correlations.sort(key=lambda x: abs(x["correlation"]), reverse=True)

            # Convert top correlations to root causes
            for i, corr in enumerate(correlations[:3]):
                direction = "同向变化" if corr["correlation"] > 0 else "反向变化"
                root_causes.append({
                    "rank": i + 1,
                    "factor": corr["factor"],
                    "description": f"{corr['factor']}与{request.kpi}{direction}，相关系数{corr['correlation']:.2f}",
                    "impact": corr["strength"],
                    "correlation": corr["correlation"]
                })

        # Generate recommendations
        recommendations = []
        if root_causes:
            for cause in root_causes[:2]:
                if cause["correlation"] < 0:
                    recommendations.append(f"关注{cause['factor']}的变化，其与{request.kpi}呈负相关")
                else:
                    recommendations.append(f"提升{cause['factor']}可能带动{request.kpi}增长")

        if not recommendations:
            recommendations.append(f"建议进一步收集数据分析{request.kpi}变化原因")

        response = RootCauseResponse(
            success=True,
            kpi=request.kpi,
            root_causes=root_causes,
            correlations=correlations,
            recommendations=recommendations,
            processing_time_ms=int((time.time() - start_time) * 1000)
        )

        # Cache successful result
        _chat_cache_set(cache_key, response.dict())

        return response

    except Exception as e:
        logger.error(f"Root cause analysis failed: {e}", exc_info=True)
        return RootCauseResponse(
            success=False,
            error=failure_text("chat"),
            kpi=request.kpi,
            processing_time_ms=int((time.time() - start_time) * 1000)
        )


async def _general_analysis_rows(request: GeneralAnalysisRequest, factory_id: str, upload_id: Optional[int]):
    rows, _ = await _general_analysis_source(request, factory_id, upload_id)
    return rows


async def _general_analysis_source(request: GeneralAnalysisRequest, factory_id: str, upload_id: Optional[int]):
    if not request.has_selected_upload(upload_id) and (request.data or not request.allow_tenant_data_fallback):
        return request.data, None
    if request.sheet_id:
        cached_rows = get_sheet_data(factory_id, request.sheet_id)
        if cached_rows:
            return cached_rows, upload_id
    try:
        from smartbi.config import get_pg_pool

        pool = await get_pg_pool()
        if not pool:
            return None, None
        async with pool.acquire() as conn:
            if upload_id is None:
                row = await conn.fetchrow(
                    """SELECT id FROM smart_bi_pg_excel_uploads
                       WHERE factory_id = $1 AND upload_status = 'COMPLETED' AND row_count > 0
                       ORDER BY row_count DESC, created_at DESC LIMIT 1""",
                    factory_id,
                )
                if not row:
                    return None, None
                upload_id = row["id"]
            rows = await conn.fetch(
                """SELECT d.row_data FROM smart_bi_dynamic_data d
                   JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                   WHERE d.upload_id = $1 AND u.factory_id = $2 LIMIT 200""",
                upload_id, factory_id,
            )
            return ([_json.loads(row["row_data"]) if isinstance(row["row_data"], str) else row["row_data"]
                     for row in rows], upload_id)
    except Exception:
        logger.warning("Unable to load tenant upload for general analysis", exc_info=True)
        return None, None


# AI prose uses the narrowest list. Summaries veto unsafe columns, previews screen each cell.
_PROSE_DIMENSIONS = {
    "date", "month", "product", "product_name", "category", "store", "region", "channel",
    "日期", "月份", "产品", "产品名称", "分类", "门店", "地区", "渠道",
}
_SUMMARY_DIMENSIONS = _PROSE_DIMENSIONS | {
    "订单日期", "订单时间", "时间", "年月", "下单时间", "生产日期", "销售日期", "发货日期",
    "order_date", "order_time", "time", "datetime", "timestamp", "time_period", "production_date", "sales_date",
    "编码", "编号", "产品编码", "产品编号", "商品编码", "商品编号", "客户编码", "客户编号", "门店编码", "门店编号",
    "供应商编码", "供应商编号", "订单编号", "单号", "规格", "spec", "", "订单号", "批次号", "工单号", "sku", "code", "id", "product_code",
    "product_id", "sku_code", "customer_code", "supplier_code", "store_code", "order_id", "order_no",
    "产品名", "商品名称", "客户", "客户名称", "供应商", "供应商名称", "门店名称", "商品分类", "产品分类", "状态", "订单状态",
    "customer", "customer_name", "supplier", "supplier_name", "store_name", "status", "order_status",
    "省份", "省", "城市", "市", "区域", "网点", "网点名称", "province", "city", "area", "outlet",
    "币种", "币种代码", "货币代码", "currency", "currency_code",
}
# Free-form notes can be previewed but must not become summary dimensions.
_OPERATING_DIMENSIONS = _SUMMARY_DIMENSIONS | {"备注", "note", "notes", "remark", "remarks", "nota"}
# Pin both ISO lists (including legacy JDK codes) so currency prefixes cannot become visible IDs.
_CURRENCY_CODES = frozenset((
    "AED AFN ALL AMD ANG AOA ARS AUD AWG AZN BAM BBD BDT BGN BHD BIF BMD BND BOB BRL BSD BTN BWP "
    "BYN BZD CAD CDF CHF CLP CNY COP CRC CUC CUP CVE CZK DJF DKK DOP DZD EGP ERN ETB EUR FJD FKP "
    "GBP GEL GHS GIP GMD GNF GTQ GYD HKD HNL HRK HTG HUF IDR ILS INR IQD IRR ISK JMD JOD JPY KES "
    "KGS KHR KMF KPW KRW KWD KYD KZT LAK LBP LKR LRD LSL LYD MAD MDL MGA MKD MMK MNT MOP MRO MUR "
    "MVR MWK MXN MYR MZN NAD NGN NIO NOK NPR NZD OMR PAB PEN PGK PHP PKR PLN PYG QAR RON RSD RUB "
    "RWF SAR SBD SCR SDG SEK SGD SHP SLL SOS SRD SSP STD SVC SYP SZL THB TJS TMT TND TOP TRY TTD "
    "TWD TZS UAH UGX USD UYU UZS VEF VND VUV WST XAF XAG XAU XBA XBB XBC XBD XCD XDR XOF XPD XPF "
    "XPT XSU XTS XUA XXX YER ZAR ZMW ZWL MRU STN SLE VES VED UYW ZWG XCG "
    "ADP AFA ATS AYM AZM BEF BGL BOV BYB BYR CHE CHW CLF COU CSD CYP DEM EEK ESP FIM "
    "FRF GHC GRD GWP IEP ITL LTL LUF LVL MGF MTL MXV MZM NLG PTE ROL RUR SDD SIT SKK "
    "SRG TMM TPE TRL USN USS UYI VEB XAD XFO XFU YUM ZMK ZWD ZWN ZWR"
).split())
_UPLOAD_CURRENCY_CODE_FIELDS = {"币种", "币种代码", "货币代码", "currency", "currency_code"}
_CURRENCY_NAMES = {"人民币", "美元", "欧元", "英镑", "日元", "港币", "港元", "澳元", "加元", "新加坡元", "韩元", "新台币", "RMB"}


# Upload-only. Do not broaden AI prose or dashboard finance permissions.
_UPLOAD_CN = "金额|价格|单价|售价|成本|利润|收入|营收|营业|营业额|销售额|总额|毛利|实付|应收|应付|费用|支出|租金|工资|薪酬|薪资|奖金|补贴|社保|税|增值税|税额|发票|报销|预算|实际额"
_UPLOAD_KEYS = "price|cost|amount|revenue|profit|expense|salary|wage|bonus|rent|tax|labor|labour"
_UPLOAD_WORDS = "prices|costs|amounts|revenues|profits|sales|turnover|margins?|prezz[oi]|cost[oi]|import[oi]|ricav[oi]|fatturat[oi]|util[ei]|profitt[oi]|margin[ei]|vendit[ae]"
_UPLOAD_CELL_PRICE_WORDS = re.compile(
    rf"{_UPLOAD_CN}|\b(?:{_UPLOAD_KEYS}|{_UPLOAD_WORDS})\b", re.IGNORECASE
)


def _safe_upload_dimension(field, value):
    """Structured upload cells only. Do not relax the checks on prose or AI responses."""
    if field in _UPLOAD_CURRENCY_CODE_FIELDS:
        if not isinstance(value, str):
            return False
        currency = value.strip().upper()
        return currency in _CURRENCY_CODES or currency in _CURRENCY_NAMES
    code = field.endswith(("编码", "编号", "号", "_id", "_code", "_no")) or field in {"sku", "id", "code"}
    if code:
        from smartbi.services.dashboard_price_projection import names_money
        if names_money(field) or _UPLOAD_CELL_PRICE_WORDS.search(field):
            return False
    if type(value) is int:
        return code and value >= 0
    if not isinstance(value, str):
        return False
    text = unicodedata.normalize("NFKC", value).strip()
    # Match the whole specification before interpreting 千 in 千克 as a scale.
    if field in {"spec", "规格"} and _is_number_with_physical_unit(text):
        return True
    if _UPLOAD_CELL_PRICE_WORDS.search(text) and re.search(rf"[\d{_CN_NUMERALS}]", text):
        return False
    if "元" in text or any(unicodedata.category(c) == "Sc" for c in text) or _restricted_text_has_amount(text):
        return False
    if _valid_cell_date(text) or _valid_cell_time(text):
        return True
    if not re.search(r"\d", text):
        return True
    if code and re.fullmatch(r"[A-Za-z0-9]+(?:[-_][A-Za-z0-9]+)*", text):
        words = re.findall(r"[A-Za-z]+", text.upper())
        return not any(w in _CURRENCY_CODES or w in {"RMB", "RS", "YUAN"} or _UPLOAD_CELL_PRICE_WORDS.search(w) for w in words)
    # Preserve the structured product identifiers accepted by the async preview.
    if field in {"产品名称", "产品名", "产品", "product", "product_name"} and re.fullmatch(
            r"[A-Za-z]+(?:[-_][A-Za-z]+)*[-_]\d+(?:[-_]\d+)*", text):
        words = text.replace("_", " ").replace("-", " ")
        return not (_UPLOAD_CELL_PRICE_WORDS.search(words) or (_PRICE_CODE_PREFIXES | _CURRENCY_CODES).intersection(words.upper().split()))
    return False


def _restricted_operating_rows(rows, *, sample_only=True, structured_dimensions=None) -> list[dict]:
    from smartbi.api.gold_reads import _apply_rbac_strip

    restricted = []
    rows = rows or []
    for row in rows[:200] if sample_only else rows:
        if not isinstance(row, dict):
            continue
        projected = {}
        for key, value in row.items():
            field = key.strip()
            if OPERATING_MEASURE.fullmatch(field):
                number = parse_operating_quantity(value)
                if number is not None:
                    projected[field] = number
            elif structured_dimensions is not None:
                if field.lower() in structured_dimensions and _safe_upload_dimension(field.lower(), value):
                    projected[field] = value
            elif (field.lower() in _PROSE_DIMENSIONS and isinstance(value, str)
                  and not contains_amount_label(value)
                  and (sample_only or not contains_amount(value, include_unqualified=True))):
                projected[field] = value
        # Reuse Gold financial projection without mutating the shared upload cache.
        safe = {key: value for key, value in _apply_rbac_strip(projected, None).items() if value is not None}
        if safe:
            restricted.append(safe)
    return restricted


_PLAIN_NUMBER = re.compile(r"[-+]?\d[\d,]*(?:\.\d+)?")


def _bound_text_digest(text) -> str:
    """A stored bound answer is replayed only if its text still matches what was stored with it."""
    return hashlib.sha256(f"upload-bound-result-v6|{text}".encode("utf-8")).hexdigest() if isinstance(text, str) else ""


# Whole-cell shapes a caller without price access may still see in a text cell.
_PHYSICAL_UNITS = frozenset(
    {unit.casefold() for unit in (
        "g", "kg", "t", "ml", "l", "m", "cm", "mm", "小时", "分钟", "个", "箱", "袋", "件", "批", "卷", "托盘",
        "升", "毫升", "米", "厘米", "毫米", "斤", "两", "市斤", "公斤", "千克", "克", "吨", "秒", "度", "千瓦时", "kwh", "wh", "pcs",
    )}
)
_CELL_NUMBER = re.compile(r"[-+]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?")
_CELL_NUMBER_UNIT = re.compile(r"([-+]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)\s*([^\d\s,.+-]+)")
_YEAR_PART = r"(?:19|20)\d\d"
_CELL_DATE = re.compile(
    rf"{_YEAR_PART}[-/]\d{{1,2}}(?:[-/]\d{{1,2}})?|{_YEAR_PART}年(?:\d{{1,2}}月(?:\d{{1,2}}[日号])?)?"
    r"|\d{1,2}月(?:\d{1,2}[日号])?"
)
_CELL_TIME = re.compile(r"(?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d+)?)?Z?")


def _valid_cell_date(text: str) -> bool:
    if not _CELL_DATE.fullmatch(text):
        return False
    numbers = [int(n) for n in re.findall(r"\d+", text)]
    # For month/day without a year, allow Feb 29 but never Feb 30.
    year = numbers.pop(0) if numbers[0] >= 100 else 2000
    month, day = (numbers + [1, 1])[:2]
    try:
        date(year, month, day)
        return True
    except ValueError:
        return False


def _valid_cell_time(text: str) -> bool:
    if _CELL_TIME.fullmatch(text):
        return True
    stamp = re.fullmatch(rf"({_YEAR_PART}-\d{{1,2}}-\d{{1,2}})[ T](.+)", text)
    return bool(stamp and _valid_cell_date(stamp[1]) and _CELL_TIME.fullmatch(stamp[2]))


_CELL_CODE = re.compile(r"([A-Za-z]{1,4})[-_]?\d+")
# Letter prefixes that name a currency or a price list are not business codes.
_PRICE_CODE_PREFIXES = frozenset({"P", "RMB", "CNY", "USD", "EUR", "HKD", "JPY", "GBP", "PHP", "RS", "INR", "KRW"})


_CN_NUMERALS = "零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟廿卅卌"
_CN_NUMBER_CELL = re.compile(rf"[{_CN_NUMERALS}]+")
_CN_MONEY_UNIT = re.compile(rf"[{_CN_NUMERALS}]\s*[块元圆点]|\d\s*圆")
# Consume the whole run before checking its suffix, so 十一楼 cannot match just 十.
_CN_RUN = re.compile(rf"([{_CN_NUMERALS}]+)\s*([号楼店层期区线路栋室班组]|车间)?")
_CN_SCALE = re.compile(r"[十百千万亿拾佰仟廿卅卌]")


def _restricted_text_has_amount(text) -> bool:
    """One amount judgement for projected cells and the exit check."""
    return bool(contains_amount_label(text) or contains_amount(text)
                or _CN_MONEY_UNIT.search(text) or _CN_NUMBER_CELL.fullmatch(text.strip())
                or any(_CN_SCALE.search(number)
                       # A suffix alone cannot distinguish 一百二层 from an embedded amount.
                       and not (suffix and not re.search("[千仟万亿]", number)
                                and len(number) <= (2 if "百" in number or "佰" in number else 3))
                       for number, suffix in _CN_RUN.findall(text)))


def _is_number_with_physical_unit(text) -> bool:
    match = _CELL_NUMBER_UNIT.fullmatch(text)
    return bool(match) and match.group(2).strip().casefold() in _PHYSICAL_UNITS


def _restricted_cell(field, value):
    """Classify one cell for a caller without price access: keep / missing / drop (restricted).

    Text with an unqualified number is dropped unless the whole cell is a date, a code
    (1-4 letters + digits, never a currency/price prefix) or a number with a registered
    physical unit. Operating-measure text is kept only as a whole number or number+unit.
    """
    if value is None or (isinstance(value, float) and not math.isfinite(value)):
        return "missing"
    if isinstance(value, str) and not value.strip():
        return "missing"
    if isinstance(value, bool):
        return "drop"
    measure = bool(OPERATING_MEASURE.fullmatch(field))
    if isinstance(value, (int, float)):
        return "keep" if measure else "drop"
    if not isinstance(value, str):
        return "drop"
    text = unicodedata.normalize("NFKC", value).strip()
    if _restricted_text_has_amount(text):
        return "drop"
    if measure:
        if not re.search(r"\d", text):
            return "keep"
        return "keep" if _CELL_NUMBER.fullmatch(text) or _is_number_with_physical_unit(text) else "drop"
    if not contains_amount(text, include_unqualified=True):
        return "keep"
    if _valid_cell_date(text) or _is_number_with_physical_unit(text):
        return "keep"
    code = _CELL_CODE.fullmatch(text)
    if code and code.group(1).upper() not in _PRICE_CODE_PREFIXES:
        return "keep"
    return "drop"


def _restricted_upload_frame(frame, field_meta=None):
    """Project the full upload for a caller without price access.

    Row count and missing cells stay those of the original table. Only columns that are
    not approved operating fields, and cells whose text carries an amount, are removed;
    readable business numbers and dimensions ("1,200", "B01", "500g", dates) stay. Cells
    removed for permission are counted per column in ``frame.attrs["restricted_cells"]``
    so no total can pretend to cover them.
    """
    import pandas as pd

    allowed = [col for col in frame.columns
               if OPERATING_MEASURE.fullmatch(str(col).strip()) or str(col).strip().lower() in _PROSE_DIMENSIONS]
    records, dropped = [], {}
    for source in frame[allowed].to_dict("records") if allowed else [{}] * len(frame):
        row = {}
        for col, value in source.items():
            field = str(col).strip()
            state = _restricted_cell(field, value)
            if state == "keep":
                row[col] = value
            elif state == "drop":
                dropped[col] = dropped.get(col, 0) + 1
        records.append(row)
    from smartbi.api.gold_reads import _apply_rbac_strip

    records = [{k: v for k, v in _apply_rbac_strip(row, None).items() if v is not None} for row in records]
    projected = pd.DataFrame(records, columns=allowed, index=frame.index)
    projected.attrs["source_sheet"] = frame.attrs.get("source_sheet")
    projected.attrs["source_columns"] = tuple(allowed)
    projected.attrs["restricted_cells"] = dropped
    # Total/subtotal rows are recognised on the original table: the label column may be one of the
    # columns removed above.
    from smartbi.services.upload_summary_rows import summary_rows

    projected.attrs["upload_summary_rows"] = summary_rows(frame, field_meta)
    return projected


async def _select_upload_facts(generator, prompt, system):
    answer, reason = await text_with_finish_reason(generator._call_llm(prompt, system, max_tokens=450))
    return answer if is_complete_finish_reason(reason) else ""


def _has_restricted_price_text(value):
    if isinstance(value, dict):
        return any(_has_restricted_price_text(item) for item in value.values())
    if isinstance(value, list):
        return any(_has_restricted_price_text(item) for item in value)
    return isinstance(value, str) and (
        contains_amount_label(value) or contains_amount(value, include_unqualified=True)
    )


def _has_unrequested_threshold(plan, allowed_numbers):
    if isinstance(plan, dict):
        value = plan.get("value")
        if type(value) in (int, float) and str(value) not in allowed_numbers:
            return True
        if plan.get("op") == "outside" and isinstance(value, dict):
            if any(str(bound) not in allowed_numbers for bound in value.values()):
                return True
        return any(_has_unrequested_threshold(item, allowed_numbers) for item in plan.values())
    if isinstance(plan, list):
        return any(_has_unrequested_threshold(item, allowed_numbers) for item in plan)
    return False


async def _load_upload_field_meta(conn, upload_id, factory_id):
    """Field roles of this upload, the same rows the stream route reads."""
    try:
        rows = await conn.fetch(
            """SELECT fd.original_name, fd.standard_name, fd.is_measure, fd.is_dimension, fd.is_time
               FROM smart_bi_pg_field_definitions fd
               JOIN smart_bi_pg_excel_uploads u ON u.id = fd.upload_id
               WHERE fd.upload_id = $1 AND u.factory_id = $2
               ORDER BY fd.display_order""",
            upload_id, factory_id,
        )
        metas = [dict(row) for row in rows]
        return [meta for meta in metas if meta.get("original_name")]
    except Exception:
        logger.warning("field definitions lookup failed for JSON upload answer", exc_info=True)
        return []


async def _bound_upload_json(request, factory_id, upload_id, locale, *, restricted=False, query=None,
                             previous_question=None, authorized_frame=None):
    from smartbi.config import get_pg_pool
    from smartbi.services.row_level_qa import all_field_names, answer_row_level, load_upload_frame, parse_plan
    from smartbi.services.upload_answer_binding import (
        bind_upload_answer, bind_upload_product_share, publish_upload_charts, unavailable_upload_answer,
    )
    from smartbi.services.upload_daily_ask import answer_upload_aggregate, daily_request

    started = time.monotonic()
    query = request.effective_query if query is None else query
    reason = "restricted" if restricted else "no_source"
    bound = unavailable_upload_answer(locale, reason)
    outcome = None
    if query and upload_id is not None:
        try:
            pool = await get_pg_pool()
            if pool is not None:
                async with pool.acquire() as conn:
                    frame = (await load_upload_frame(conn, upload_id, factory_id) if authorized_frame is None
                             else authorized_frame)
                    field_meta = await _load_upload_field_meta(conn, upload_id, factory_id)
                if restricted:
                    frame = _restricted_upload_frame(frame, field_meta)
                if not frame.empty:
                    share = None if restricted else bind_upload_product_share(query, frame, locale, upload_id, field_meta)
                    if share is not None:
                        bound = share
                if not frame.empty and share is None:
                    select = partial(_select_upload_facts, InsightGenerator())
                    requested_numbers = set(re.findall(r"[-+]?\d+(?:\.\d+)?", query)) if restricted else set()

                    async def plan(prompt, system):
                        raw = await select(prompt, system)
                        if restricted:
                            parsed = parse_plan(raw)
                            if _has_restricted_price_text(parsed) or _has_unrequested_threshold(parsed, requested_numbers):
                                return ""
                        return raw

                    # A column that lost cells to the permission projection must not feed a
                    # total, a ranking or a grouping: those would silently cover fewer cells.
                    calc_frame = frame
                    if restricted:
                        calc_frame = frame.drop(columns=list(frame.attrs.get("restricted_cells") or {}))
                        calc_frame.attrs["source_columns"] = tuple(calc_frame.columns)
                    outcome = None if restricted else answer_upload_aggregate(query, frame, field_meta, locale)
                    required_calendar = (outcome.refusal or {}).get("required_calendar") if outcome else None
                    if outcome is None or required_calendar is not None:
                        planned = await asyncio.wait_for(answer_row_level(
                            query, calc_frame, all_field_names(field_meta, calc_frame), plan,
                            daily_locale=locale if daily_request(query) else None,
                            bind_answer=not restricted,
                            previous_question=previous_question,
                            required_calendar=required_calendar,
                        ), _UPLOAD_LLM_SOFT_TIMEOUT_S)
                        if outcome is None or planned.kind == "computed":
                            outcome = planned
                    bound = await bind_upload_answer(outcome, query, locale, select,
                                                     timeout=_UPLOAD_LLM_SOFT_TIMEOUT_S,
                                                     previous_question=previous_question,
                                                     source_id=upload_id, restricted=restricted,
                                                     frame=frame, field_meta=field_meta)
                    # Typed results use only approved columns and checked
                    # scopes. Legacy direct renderers still need the full text mask.
                    # The projection above removed every restricted column, so
                    # "missing field" for this caller means "not permitted".
                    if restricted and (_restricted_text_has_amount(bound.text)
                                       or (bound.direct and _has_restricted_price_text(bound.text))
                                       or bound.reason in ("missing_metric", "no_usable_plan")):
                        bound = unavailable_upload_answer(locale, "restricted")
        except asyncio.TimeoutError:
            bound = unavailable_upload_answer(locale, "deadline_exceeded")
        except Exception:
            logger.warning("Unable to bind JSON upload answer", exc_info=True)
    verification_failed = bound.reason == "verification_failed"
    return GeneralAnalysisResponse(success=True, answer=bound.text, aiAnalysis=bound.text,
                                   incomplete=verification_failed,
                                   incompleteReason=bound.reason if verification_failed else None,
                                   uploadId=upload_id, sourceScope=request.upload_scope() if upload_id is not None else None,
                                   upload_computed=bound.computed and not bound.reason,
                                   charts=publish_upload_charts(bound, upload_id, restricted=restricted),
                                   sessionId=request.session_id,
                                   processing_time_ms=int((time.monotonic() - started) * 1000))


async def _restricted_general_analysis(
    request: GeneralAnalysisRequest, http_request: Request, factory_id: str, upload_id: Optional[int], locale: str,
) -> GeneralAnalysisResponse:
    start = time.monotonic()
    source = getattr(http_request.state, "fallback_source", None)
    source_rows, source_upload_id = source if source is not None else await _general_analysis_source(
        request, factory_id, upload_id)
    rows = _restricted_operating_rows(source_rows)
    internal = getattr(http_request.state, "auth_method", None) == "internal"
    query = request.effective_query
    if contains_amount_label(query):
        query = ""
    else:
        query = redact_amounts(query, include_unqualified=internal)
    # Java message may itself be a formatted cost report. For restricted
    # callers only explicit query text and projected rows reach the model.
    if internal and request.message and not request.query:
        query = ""
    if source_upload_id is not None or request.has_selected_upload(upload_id):
        return await _bound_upload_json(request, factory_id, source_upload_id, locale, restricted=True, query=query)
    scope = None if _no_capture_requested(http_request) else restricted_chat_scope(http_request)
    key = result_key(scope, "chat-general-restricted", (upload_id, rows),
                     prompt_version="v2", model_version="insights-routing-v1", question=query)
    rule_answer = {
        "zh-CN": (f"本次按价格权限仅分析非金额经营数据。可用样本共 {len(rows)} 条。"
                  if rows else "当前价格权限下暂无可分析的非金额经营数据。"),
        "en-US": (f"Only non-monetary operating data was analyzed. Available records: {len(rows)}."
                  if rows else "No non-monetary operating data is available with your current access."),
        "it-IT": (f"Sono stati analizzati solo i dati operativi non monetari. Record disponibili: {len(rows)}."
                  if rows else "Con queste autorizzazioni non ci sono dati operativi non monetari da analizzare."),
    }[locale]
    answer = rule_answer
    response_fields = {}
    if query.strip() and rows:
        instructions = "请按以下问题分析已授权的非金额经营数据。只引用给出的数量，不推测价格、收入、利润或成本。"
        prompt = f"问题：{query}\n经营数据：{_json.dumps(rows, ensure_ascii=False)}"
        async with analysis_result(key) as cached:
            if cached.entry.hit:
                answer = cached.entry.value["answer"]
            else:
                from common.llm_client import EgressRedactionError

                try:
                    generator = InsightGenerator()
                    if locale == DEFAULT_AI_LOCALE:
                        generated, reason = await text_with_finish_reason(
                            generator.generate_text_analysis(f"{instructions}\n{prompt}"),
                        )
                        complete = is_complete_finish_reason(reason)
                        if generated:
                            _require_chinese_model_answer(generated, business_names(rows))
                    else:
                        generated = await collect_plain_answer(
                            generator._call_llm_stream_text, prompt, output_prompt(instructions, locale), max_tokens=1500,
                        )
                        require_language(generated, locale, names=business_names(rows))
                        complete = True
                except AnswerLanguageError:
                    if locale == DEFAULT_AI_LOCALE:
                        return GeneralAnalysisResponse(success=False, answer=_CHINESE_ANSWER_UNAVAILABLE,
                                                       error=_CHINESE_ANSWER_UNAVAILABLE)
                    generated, complete = None, False
                except EgressRedactionError:
                    generated, complete = None, False
                if (complete and generated and generated.strip() and not contains_amount_label(generated)
                        and not contains_amount(generated, include_unqualified=True)):
                    answer = generated
                    await cached.store({"answer": answer})
            response_fields = cached.response_fields
    return GeneralAnalysisResponse(
        success=True, answer=answer, aiAnalysis=answer, sessionId=request.session_id,
        processing_time_ms=int((time.monotonic() - start) * 1000), **response_fields,
    )


async def _ask_chart_answer(request: GeneralAnalysisRequest, upload_id: Optional[int], locale: str):
    try:
        result = await answer_chart_context(
            request.effective_query, request.chart_context, request.session_id, upload_id, locale,
        )
    except Exception:
        logger.warning("Chart follow-up decision unavailable", exc_info=True)
        return None
    if result is None:
        return None
    success, text = result
    return {"success": success, "answer": text, "sessionId": request.session_id, "chartContextHandled": True}


_CHART_PRICE_HIDDEN = {
    "zh-CN": "当前账号没有查看图表数值的权限，未按上张图回答。",
    "en-US": "This account cannot view chart values, so the previous chart was not used to answer.",
    "it-IT": "Questo account non può vedere i valori del grafico, quindi il grafico precedente non è stato usato.",
}


async def _ask_chart_probe(request: GeneralAnalysisRequest, probe: Any, factory_id: str,
                           upload_id: Optional[int], locale: str, can_view_prices: bool) -> GeneralAnalysisResponse:
    """Answer a chart follow-up sent as ``context.ask_chart_probe``; unhandled turns return success=False."""
    from pydantic import ValidationError

    if not isinstance(probe, dict) or set(request.context or {}) != {"ask_chart_probe"}:
        raise HTTPException(status_code=422, detail="Invalid Ask chart context")
    if not can_view_prices:
        return GeneralAnalysisResponse(
            success=False, answer=_CHART_PRICE_HIDDEN.get(locale, _CHART_PRICE_HIDDEN["zh-CN"]),
            sessionId=request.session_id,
        )
    try:
        context = AskChartContext.model_validate(probe)
    except ValidationError as exc:
        raise HTTPException(status_code=422, detail="Invalid Ask chart context") from exc
    chart_source = upload_id
    if chart_source is None and context.upload_id is not None:
        chart_source = await _require_owned_upload_id(str(context.upload_id), factory_id)
    result = await _ask_chart_answer(request.model_copy(update={"chart_context": context}), chart_source, locale)
    if result is None:
        return GeneralAnalysisResponse(success=False, sessionId=request.session_id)
    return GeneralAnalysisResponse(**result)


@router.post("/general-analysis", response_model=GeneralAnalysisResponse)
async def general_analysis(request: GeneralAnalysisRequest, http_request: Request) -> GeneralAnalysisResponse:
    """Opens a per-request model-call collector and returns it as ``llmMeta`` for Java's
    ai_audit_logs (AI-LLM-TOOLS-P01-1130 L2). Not stored in the answer cache."""
    from common import llm_turn_usage
    token = llm_turn_usage.begin_turn()
    try:
        response = await _general_analysis_impl(request, http_request)
        if isinstance(response, GeneralAnalysisResponse):
            response = response.model_copy(update={"llmMeta": llm_turn_usage.summary()})
        return response
    finally:
        llm_turn_usage.end_turn(token)


async def _cached_upload_answer(cache, factory_id, query, upload_id, *, allow_upload_read, **options):
    """Both normal and timeout reads share the same upload policy, even for a null ID."""
    if not allow_upload_read:
        return None
    return await cache.get(factory_id, query, upload_id, **options)


async def _fallback_source(request, http_request, factory_id):
    # Bind the permission decision and the restricted response to the same lookup.
    source = await _general_analysis_source(request, factory_id, None)
    http_request.state.fallback_source = source
    http_request.state.upload_price_scope = source[1] is not None
    return source


async def _general_analysis_impl(request: GeneralAnalysisRequest, http_request: Request) -> GeneralAnalysisResponse:
    factory_id = _require_trusted_factory_id(http_request)
    upload_id = await _require_owned_upload_id(request.sheet_id, factory_id)
    probe = (request.context or {}).get("ask_chart_probe")
    upload_probe = isinstance(probe, dict) and probe.get("upload_id") is not None
    # Without a selected sheet, the general analysis can still read the tenant's latest upload.
    fallback = request.allow_tenant_data_fallback and probe is None and not request.chart_context
    source = None
    if upload_id is not None or request.data or upload_probe:
        http_request.state.upload_price_scope = True
    elif fallback:
        source = await _fallback_source(request, http_request, factory_id)
    if request.source_scope and upload_id is None:
        raise HTTPException(status_code=422, detail="Default upload scope requires an owned sheet_id")
    locale = request_ai_locale(http_request)
    can_view_prices = await can_view_insight_prices(http_request)
    if request.context and "ask_chart_probe" in request.context:
        # Java SSE READ entry (SseStreamingService.resolveAskChart): handled before the
        # neutral analysis-context validation, which does not accept this key.
        return await _ask_chart_probe(request, request.context["ask_chart_probe"], factory_id, upload_id,
                                      locale, can_view_prices)
    if request.has_selected_upload(upload_id):
        analysis_context = _selected_upload_context(request.context, upload_id) or {}
    else:
        analysis_context = _validated_analysis_context(request.context)
    if not can_view_prices:
        return await _restricted_general_analysis(request, http_request, factory_id, upload_id, locale)
    if (chart_answer := await _ask_chart_answer(request, upload_id, locale)) is not None:
        return GeneralAnalysisResponse(**chart_answer)
    selected_upload = request.has_selected_upload(upload_id)
    if selected_upload or (request.allow_tenant_data_fallback and not request.data):
        if source is None:
            if getattr(http_request.state, "upload_price_scope", False):
                source = await _general_analysis_source(request, factory_id, upload_id)
            else:
                source = await _fallback_source(request, http_request, factory_id)
                if source[1] is not None and not await can_view_insight_prices(http_request):
                    return await _restricted_general_analysis(request, http_request, factory_id, upload_id, locale)
        _, source_upload_id = source
        if source_upload_id is not None or selected_upload or upload_id is not None:
            return await _bound_upload_json(
                request, factory_id, source_upload_id, locale,
                previous_question=_upload_history_questions(analysis_context),
            )
    result = await _general_analysis(request, http_request, locale, factory_id, upload_id, analysis_context,
                                     source=source)
    if locale == DEFAULT_AI_LOCALE or result.incomplete:
        return result
    if not result.success:
        return GeneralAnalysisResponse(success=False, error=MESSAGES[locale]["unavailable"])
    scope = _analysis_stream_scope(http_request)
    render = InsightGenerator()._call_llm_stream_text
    names = business_names(request.data)
    try:
        result.answer = await localize_answer(result.answer, locale, scope, render, names=names)
        result.aiAnalysis = result.answer
        for insight in result.insights:
            for field in ("text", "description", "executive_summary", "recommendation"):
                if isinstance(insight.get(field), str):
                    insight[field] = await localize_answer(insight[field], locale, scope, render, names=names)
    except Exception:
        logger.exception("[general_analysis] localized response unavailable")
        return GeneralAnalysisResponse(success=False, error=MESSAGES[locale]["unavailable"])
    return result


async def _general_analysis(
    request: GeneralAnalysisRequest, http_request: Request, locale: str,
    trusted_factory_id: str, validated_upload_id: Optional[int], analysis_context: Dict[str, Any],
    *, source=None,
) -> GeneralAnalysisResponse:
    """
    Perform general analysis based on query.

    Called by Java for general questions about the data.

    Args:
        request: GeneralAnalysisRequest with query and data

    Returns:
        GeneralAnalysisResponse with analysis results
    """
    start_time = time.time()

    # Trusted tenant and optional upload ownership are established before any
    # response-cache or sheet-cache lookup. Body identity fields are ignored.
    (
        trusted_role,
        trusted_user_key,
        trusted_user_id,
    ) = _trusted_chat_identity(http_request)
    # Cache lookup (include query text in key for general-analysis).
    # factory_id MUST be part of the key: when request.data is empty this
    # endpoint falls back to loading the tenant's own upload from DB by
    # factory_id, so two tenants sending empty data would otherwise collide
    # on an identical cache key and leak each other's results (cross-tenant
    # cache pollution).
    # No-capture signal: no cache key at all, so every cache read / write below is a no-op.
    no_capture = _no_capture_requested(http_request)
    selected_upload = request.has_selected_upload(validated_upload_id)
    cache_scope = None if no_capture else request_scope(http_request)
    use_legacy_cache = (locale == DEFAULT_AI_LOCALE and not no_capture and not selected_upload
                        and not getattr(http_request.state, "auth_method", None))
    batch_cost = request.batch_cost and not request.allow_tenant_data_fallback and not selected_upload
    text_version = "chat-general-text-v5" if batch_cost else "chat-general-text-v4"
    cache_key = _make_chat_cache_key(
        "general_analysis_v4",
        text_version=text_version,
        batch_cost=batch_cost,
        factory_id=trusted_factory_id,
        trusted_user_id=trusted_user_key,
        trusted_role=trusted_role or "__LEAST_PRIVILEGE__",
        price_view=True,
        allow_tenant_data_fallback=request.allow_tenant_data_fallback,
        sheet_id=request.sheet_id,
        session_id=request.session_id,
        enable_thinking=request.enable_thinking,
        thinking_budget=request.thinking_budget,
        query=request.effective_query,
        data=request.data,
        context=analysis_context,
        **({"share_version": PRODUCT_SHARE_CACHE_VERSION} if is_product_revenue_share(request.effective_query) else {}),
    ) if use_legacy_cache else None
    cached = _chat_cache_get(cache_key)
    if cached is not None:
        cached["processing_time_ms"] = 0
        return GeneralAnalysisResponse(**cached)

    try:
        data, source_upload_id = source if source is not None else await _general_analysis_source(
            request, trusted_factory_id, validated_upload_id,
        )

        if not data:
            # No SmartBI data — but if there's a message/query, use LLM to analyze it directly
            # (Java cost analysis sends formatted cost data as the message text)
            #
            # 死胡同修复 (May 31 2026): the old `len > 20` gate blocked SHORT
            # questions ("退款", "翻台率", "客户分层" …) from ever reaching the
            # LLM — they fell straight to the "暂无可分析的数据 请先上传Excel"
            # dead-end even when bug3's with-data LLM path could answer. The
            # >20 length was a proxy for "this is Java-injected cost text" but
            # it also discarded every genuine short user question. Relax to a
            # 2-char minimum so a real short query gets a real LLM answer; the
            query = request.effective_query
            if not selected_upload and query and len(query.strip()) >= 2:
                # Use LLM to analyze the text directly
                try:
                    insight_gen = InsightGenerator()
                    completed = False
                    receipt = None
                    from smartbi.services import student_capture

                    async def generate_text():
                        nonlocal completed, receipt
                        if locale == DEFAULT_AI_LOCALE:
                            with student_capture.bind_student_call() as receipt:
                                generation = (insight_gen.generate_text_analysis(query, batch_cost=True)
                                              if batch_cost else insight_gen.generate_text_analysis(query))
                                answer, reason = await text_with_finish_reason(generation)
                            completed = is_complete_finish_reason(reason)
                            if answer:
                                _require_chinese_model_answer(answer)
                            return {"answer": answer}
                        text = await collect_plain_answer(
                            insight_gen._call_llm_stream_text, query, output_prompt(
                                "Answer the question from the supplied facts. State when a fact is missing.", locale
                            ), max_tokens=1500,
                        )
                        completed = True
                        return {"answer": require_language(text, locale, names=business_names(request.data))}

                    key = result_key(cache_scope, "chat-general-text",
                                     (analysis_context, validated_upload_id,
                                      request.enable_thinking, request.thinking_budget, batch_cost),
                                     prompt_version=text_version, model_version="insights-routing-v1",
                                     question=query)
                    generated = await cached_response(
                        key, generate_text,
                        cacheable=lambda value: completed and bool((value["answer"] or "").strip()),
                    )
                    llm_result = generated["answer"]
                    incomplete = not (completed or generated["cacheHit"])
                    answer = (llm_result or "").strip()
                    if incomplete:
                        answer = f"{answer}\n\n{_INCOMPLETE_ANALYSIS_NOTICE}".strip()
                    elif not answer:
                        answer = "分析完成，暂无更多见解。"
                    response = GeneralAnalysisResponse(
                        success=True,
                        warning=_INCOMPLETE_ANALYSIS_NOTICE if incomplete else None,
                        answer=answer,
                        aiAnalysis=answer,
                        sessionId=request.session_id,
                        thinkingEnabled=request.enable_thinking,
                        insights=[],
                        charts=[],
                        processing_time_ms=int((time.time() - start_time) * 1000),
                        cacheHit=generated["cacheHit"],
                        cacheToken=generated.get("cacheToken"),
                    )
                    if not incomplete:
                        _chat_cache_set(cache_key, response.dict())
                    # Distillation capture (training corpus): freshly-generated
                    # LLM answer (text-only, no-data branch). Cache-hit returns
                    # above this point so this is always a fresh teacher pair.
                    # No structured data available → data_context=None → quality=3.
                    if receipt and student_capture.local_student(receipt):
                        # Never put a local student's answer in the existing teacher/cache table.
                        if completed and not generated["cacheHit"] and llm_result.strip() and source_upload_id is None:
                            await student_capture.capture(
                                http_request, request, receipt, answer, trusted_user_id, trusted_role, can_view_insight_prices,
                            )
                    elif llm_result and completed:
                        await _capture_qa_distillation(
                            query, answer, http_request,
                            data_context=None,
                        )
                    return response
                except LocalModelBusy:
                    raise
                except AnswerLanguageError:
                    if locale != DEFAULT_AI_LOCALE:
                        return GeneralAnalysisResponse(success=False, error=MESSAGES[locale]["unavailable"])
                    return GeneralAnalysisResponse(success=False, answer=_CHINESE_ANSWER_UNAVAILABLE,
                                                   error=_CHINESE_ANSWER_UNAVAILABLE)
                except Exception as e:
                    if locale != DEFAULT_AI_LOCALE:
                        return GeneralAnalysisResponse(success=False, error=MESSAGES[locale]["unavailable"])
                    logger.warning("Direct LLM analysis failed: %s", type(e).__name__)
                    msg = _stream_failure_message(e)
                    return GeneralAnalysisResponse(
                        success=False, error=msg, answer=msg, insights=[], charts=[],
                        processing_time_ms=int((time.time() - start_time) * 1000))

            return GeneralAnalysisResponse(
                success=True,
                answer="暂无可分析的数据。请先上传 Excel 文件或在「智能数据分析」页面选择数据源后，再使用 AI 问答功能。",
                insights=[],
                charts=[],
                processing_time_ms=int((time.time() - start_time) * 1000)
            )

        import pandas as pd
        df = coerce_numeric_columns(pd.DataFrame(data))

        # Filter out index/sequence columns before ANY analysis (affects both insight text and charts)
        _idx_patterns = {'行次', '序号', '编号', '行号', '项目编号', 'index', 'no', 'no.', 'id', 'row_num', 'row_number', 'sn'}
        named_measures = explicitly_requested_metrics(request.effective_query, df.columns) if source_upload_id else set()
        cols_to_drop = []
        for col in df.columns:
            lower = col.lower().strip()
            if lower in _idx_patterns:
                cols_to_drop.append(col)
            elif col not in named_measures:
                # Also detect sequential integer columns (1,2,3,...)
                try:
                    vals = pd.to_numeric(df[col].dropna().head(20), errors='coerce').dropna()
                    if len(vals) >= 3:
                        diffs = vals.diff().dropna()
                        if len(diffs) > 0 and all(d == 1 for d in diffs):
                            cols_to_drop.append(col)
                except Exception:
                    pass
        if cols_to_drop:
            logger.info(f"[general_analysis] Dropping index columns: {cols_to_drop}")
            df = df.drop(columns=cols_to_drop, errors='ignore')
            # Also clean the data list for InsightGenerator
            data = [{k: v for k, v in row.items() if k not in cols_to_drop} for row in data]

        # Use insight generator for analysis
        query = request.effective_query
        insight_gen = InsightGenerator()
        # Build analysis context from query + any extra context
        analysis_ctx = _build_analysis_ctx(query, analysis_context if selected_upload else request.context)
        insights_result = await insight_gen.generate_insights(
            data,
            analysis_context=analysis_ctx,
            **({"cache_scope": cache_scope} if cache_scope is not None else {}),
            **({"locale": locale} if locale != DEFAULT_AI_LOCALE else {}),
        )
        if (reason := insights_result.get("reason")) in ("local_busy", "local_unavailable"):
            raise LocalModelBusy("insights", [reason], reason=reason)
        if locale != DEFAULT_AI_LOCALE and not insights_result.get("success"):
            return GeneralAnalysisResponse(success=False, error=MESSAGES[locale]["unavailable"])

        # Format response — prefer executive_summary from first insight over generic "summary"
        answer = insights_result.get("summary", "数据分析完成。")
        insights = insights_result.get("insights", [])
        if answer == "数据分析完成。" and insights:
            for ins in insights:
                if isinstance(ins, dict):
                    better = ins.get("executive_summary") or ins.get("text")
                    if better and len(better) > 10:
                        answer = better
                        break

        # Generate charts using ChartBuilder for proper ECharts options
        charts = []
        try:
            from services.chart_builder import ChartBuilder
            import re as _re
            builder = ChartBuilder()

            # --- Column name humanization (P1-3 fix) ---
            _COLUMN_NAME_MAP = {
                'actual_amount': '实际金额', 'budget_amount': '预算金额',
                'total_amount': '总金额', 'net_profit': '净利润',
                'gross_profit': '毛利润', 'revenue': '营收',
                'cost': '成本', 'expense': '费用', 'sales': '销售额',
                'quantity': '数量', 'price': '单价', 'margin': '利润率',
                'growth_rate': '增长率', 'total': '合计',
            }

            def _humanize_col(name: str) -> str:
                """Translate raw/English column names to readable Chinese labels."""
                if not name:
                    return name
                # Column_XX pattern → try to provide a descriptive fallback
                if _re.match(r'^[Cc]olumn[_\s]?\d+$', name):
                    idx = name.split('_')[-1] if '_' in name else name[-1]
                    return f"数据列{idx}"
                # Date pattern YYYY-MM-DD → M月
                m = _re.match(r'^(\d{4})-(\d{1,2})-\d{1,2}$', name)
                if m:
                    return f"{int(m.group(2))}月"
                # Compound date pattern: YYYY-MM-DD_suffix → M月suffix
                m = _re.match(r'^(\d{4})-(\d{1,2})-\d{1,2}[_\s](.+)$', name)
                if m:
                    suffix = m.group(3)
                    return f"{int(m.group(2))}月{suffix}"
                # English snake_case → Chinese lookup
                lower = name.lower().replace(' ', '_')
                if lower in _COLUMN_NAME_MAP:
                    return _COLUMN_NAME_MAP[lower]
                # underscores → spaces for readability (only pure ASCII)
                if '_' in name and all(c.isascii() for c in name):
                    return name.replace('_', ' ').title()
                return name

            # --- Filter out index/sequence columns (P1-2 fix) ---
            _INDEX_COL_PATTERNS = {'行次', '序号', '编号', '行号', '项目编号', 'index', 'no', 'no.', 'id', 'row_num', 'row_number', 'sn'}  # noqa: E501
            _ID_NAME_FRAGMENTS = ['订单号', '单号', '编码', '工号', '货号', '票号', '凭证号',
                                  'order_id', 'order_no', 'item_id', 'sku_id', 'batch_no']

            def _is_index_column(col_name: str, series) -> bool:
                """Detect if a column is an index/ID/sequence column (not meaningful for Y-axis)."""
                lower = col_name.lower().strip()
                if lower in _INDEX_COL_PATTERNS:
                    return True
                # Name contains ID-like fragments
                if any(frag in lower for frag in _ID_NAME_FRAGMENTS):
                    return True
                try:
                    import pandas as pd
                    vals = pd.to_numeric(series.dropna().head(20), errors='coerce').dropna()
                    if len(vals) >= 3:
                        # Sequential integers (1,2,3,...)
                        diffs = vals.diff().dropna()
                        if len(diffs) > 0 and all(d == 1 for d in diffs):
                            return True
                        # High-cardinality large integers (likely IDs, e.g., 20240101001)
                        if vals.nunique() == len(vals) and vals.min() > 1000 and all(v == int(v) for v in vals):
                            return True
                except Exception:
                    pass
                return False

            numeric_cols = df.select_dtypes(include=['number']).columns.tolist()
            non_numeric_cols = [c for c in df.columns if c not in numeric_cols]

            # Remove index/sequence columns from both lists
            numeric_cols = [c for c in numeric_cols if not _is_index_column(c, df[c])]
            non_numeric_cols = [c for c in non_numeric_cols if not _is_index_column(c, df[c])]

            # Deprioritize auto-generated Column_XX columns (from merged cells / missing headers)
            # Move them to end so meaningful columns are preferred for chart series
            _column_xx_pat = _re.compile(r'^[Cc]olumn[_\s]?\d+$')
            named_numeric = [c for c in numeric_cols if not _column_xx_pat.match(c)]
            unnamed_numeric = [c for c in numeric_cols if _column_xx_pat.match(c)]
            # Use named columns first; only include up to 2 unnamed columns as fallback
            numeric_cols = named_numeric + unnamed_numeric[:2] if named_numeric else unnamed_numeric[:5]

            from smartbi.services.question_chart import pick_chart_category

            def _humanize_echart_option(echart_option: dict) -> dict:
                """Humanize column names in ECharts option (legend, series names, axis labels)."""
                if not echart_option:
                    return echart_option
                opt = dict(echart_option)
                # Humanize legend data
                if 'legend' in opt and isinstance(opt['legend'], dict):
                    leg_data = opt['legend'].get('data', [])
                    if isinstance(leg_data, list):
                        opt['legend'] = {**opt['legend'], 'data': [_humanize_col(str(d)) for d in leg_data]}
                # Humanize series names
                if 'series' in opt and isinstance(opt['series'], list):
                    new_series = []
                    for s in opt['series']:
                        if isinstance(s, dict) and 'name' in s:
                            new_series.append({**s, 'name': _humanize_col(str(s['name']))})
                        else:
                            new_series.append(s)
                    opt['series'] = new_series
                # Humanize title text
                if 'title' in opt and isinstance(opt['title'], dict):
                    t = opt['title'].get('text', '')
                    if t:
                        # Replace raw column patterns in title
                        for raw_col in list(df.columns):
                            h = _humanize_col(raw_col)
                            if h != raw_col and raw_col in t:
                                t = t.replace(raw_col, h)
                        opt['title'] = {**opt['title'], 'text': t}
                return opt

            def _extract_echart_option(chart_result: dict, chart_type: str, title: str):
                """Extract ECharts option from ChartBuilder result and wrap for frontend"""
                if not chart_result or not chart_result.get("success"):
                    return None
                echart_option = chart_result.get("config", {})
                if not echart_option:
                    return None
                # Humanize column names in the ECharts config
                echart_option = _humanize_echart_option(echart_option)
                return {
                    "type": chart_type,
                    "title": title,
                    "option": _sanitize_for_json(echart_option)
                }

            # Limit data to first 50 rows for chart building (avoid oversized charts)
            chart_data = data[:50] if len(data) > 50 else data
            label_field = pick_chart_category(chart_data, non_numeric_cols)

            if "趋势" in query or "变化" in query:
                if numeric_cols and label_field:
                    y_cols = numeric_cols[:3]
                    h_names = '、'.join(_humanize_col(c) for c in y_cols[:2])
                    chart_result = builder.build(
                        "line", chart_data, x_field=label_field, y_fields=y_cols,
                        title=f"{h_names}趋势分析"
                    )
                    chart_entry = _extract_echart_option(chart_result, "line", f"{h_names}趋势")
                    if chart_entry:
                        charts.append(chart_entry)

            elif "对比" in query or "比较" in query or "排名" in query:
                if numeric_cols and label_field:
                    y_cols = numeric_cols[:2]
                    h_names = '、'.join(_humanize_col(c) for c in y_cols[:2])
                    chart_result = builder.build(
                        "bar", chart_data, x_field=label_field, y_fields=y_cols,
                        title=f"{h_names}对比分析"
                    )
                    chart_entry = _extract_echart_option(chart_result, "bar", f"{h_names}对比")
                    if chart_entry:
                        charts.append(chart_entry)

            elif "占比" in query or "构成" in query or "分布" in query:
                if numeric_cols and label_field:
                    h_name = _humanize_col(numeric_cols[0])
                    chart_result = builder.build(
                        "pie", chart_data, x_field=label_field, y_fields=[numeric_cols[0]],
                        title=f"{h_name}占比分析"
                    )
                    chart_entry = _extract_echart_option(chart_result, "pie", f"{h_name}占比")
                    if chart_entry:
                        charts.append(chart_entry)

            # Default: if no specific chart type matched, auto-recommend a bar chart
            if not charts and numeric_cols and label_field:
                y_cols = numeric_cols[:3]
                chart_result = builder.build(
                    "bar", chart_data, x_field=label_field, y_fields=y_cols,
                    title="数据概览"
                )
                chart_entry = _extract_echart_option(chart_result, "bar", "数据概览")
                if chart_entry:
                    charts.append(chart_entry)
        except Exception as chart_err:
            logger.warning(f"Chart generation failed in general_analysis: {chart_err}")
        from smartbi.services.general_analysis_grounding import (
            daily_average_claim_present, group_claim_present, reconcile_free_answer,
        )
        from smartbi.services.question_chart import guard_requested_chart_metrics, is_rate_column, requested_metric_patterns

        if source_upload_id:
            try:
                from smartbi.config import get_pg_pool
                from smartbi.services.row_level_qa import load_upload_frame

                if any(is_rate_column(str(column)) for column in df.columns) or requested_metric_patterns(query):
                    charts = _build_charts_for_query(query, df, data)
                charts = _prefer_question_chart(query, df, charts, locale=locale)
                charts, missing_chart = guard_requested_chart_metrics(query, charts)
                answer, _ = _reconcile_answer_with_question_chart(answer, charts)
                grounding_frame = df
                full_source = False
                if group_claim_present(answer) or daily_average_claim_present(answer):
                    pool = await get_pg_pool()
                    if pool is not None:
                        async with pool.acquire() as conn:
                            grounding_frame = await load_upload_frame(conn, source_upload_id, trusted_factory_id)
                            full_source = True
                checked, _ = reconcile_free_answer(answer, grounding_frame, locale, query=query,
                                                    missing_chart=missing_chart, full_source=full_source)
                checked_insights = [
                    {key: reconcile_free_answer(value, df, locale)[0]
                     if key in {"text", "description", "executive_summary", "recommendation"}
                     and isinstance(value, str) else value for key, value in insight.items()}
                    for insight in insights
                ]
                answer, insights = checked, checked_insights
            except Exception:
                from smartbi.services.upload_answer_binding import unavailable_upload_answer

                logger.warning("[general-analysis] upload answer verification failed", exc_info=True)
                notice = unavailable_upload_answer(locale, "verification_failed").text
                return GeneralAnalysisResponse(success=True, answer=notice, aiAnalysis=notice, incomplete=True,
                                               incompleteReason="verification_failed", sessionId=request.session_id,
                                               processing_time_ms=int((time.time() - start_time) * 1000))
        else:
            charts = _prefer_question_chart(query, df, charts, upload_grounding=False, locale=locale)
            answer, _ = _reconcile_answer_with_question_chart(answer, charts)

        # Sanitize insights to remove NaN/Infinity before JSON serialization
        insights = _sanitize_for_json(insights)
        if locale == DEFAULT_AI_LOCALE and insights_result.get("method") == "llm":
            try:
                _require_chinese_model_answer(answer, business_names(data))
            except AnswerLanguageError:
                return GeneralAnalysisResponse(success=False, answer=_CHINESE_ANSWER_UNAVAILABLE,
                                               error=_CHINESE_ANSWER_UNAVAILABLE)

        response = GeneralAnalysisResponse(
            success=True,
            answer=answer,
            aiAnalysis=answer,
            sessionId=request.session_id,
            thinkingEnabled=request.enable_thinking,
            insights=insights,
            charts=charts,
            processing_time_ms=int((time.time() - start_time) * 1000),
            cacheHit=insights_result.get("cacheHit", False),
            cacheToken=insights_result.get("cacheToken"),
        )

        if insights_result.get("method") == "llm":
            _chat_cache_set(cache_key, response.dict())

        # Distillation capture (training corpus): freshly-generated LLM answer
        # (with-data insights branch). Cache-hit returns near the top of this
        # function, so reaching here means a fresh teacher pair.
        # Build data_context summary so the corpus pair is self-contained:
        # future model learns to answer FROM data, not hallucinate numbers.
        _qa_data_ctx = _build_qa_data_context(data, insights_result)
        if not response.cacheHit and insights_result.get("method") == "llm":
            await _capture_qa_distillation(query, answer, http_request, data_context=_qa_data_ctx)

        return response

    except LocalModelBusy:
        raise
    except Exception as e:
        logger.error(f"General analysis failed: {e}", exc_info=True)
        return GeneralAnalysisResponse(
            success=False,
            error=failure_text("chat"),
            processing_time_ms=int((time.time() - start_time) * 1000)
        )


@router.post("/general-analysis-stream")
async def general_analysis_stream(request: GeneralAnalysisRequest, http_request: Request):
    """
    SSE streaming version of general_analysis.

    Sends events:
      - {"event": "status", "data": "..."} — progress updates
      - {"event": "chunk", "data": "..."} — LLM text chunks (stream as generated)
      - {"event": "charts", "data": [...]} — chart configs (when ready)
      - {"event": "done", "data": {...}} — final summary with full answer
      - {"event": "error", "data": "..."} — on failure
    """

    # Run security checks before constructing StreamingResponse so failures are
    # real HTTP 403/404 responses, never HTTP 200 followed by an SSE error.
    request_id = get_correlation_id()
    selection_started = time.perf_counter()
    turn = {"turn_id": str(request.turn_id), "attempt_started_ns": time.time_ns()} if request.turn_id else {}
    trusted_factory_id = _require_trusted_factory_id(http_request)
    trusted_role, _, trusted_session_user_id = _trusted_chat_identity(http_request)
    no_capture = _no_capture_requested(http_request)
    locale = request_ai_locale(http_request)
    cache_scope = None if no_capture else request_scope(http_request)
    progressive_charts = getattr(http_request, "headers", {}).get("X-SmartBI-Progressive-Charts") == "1"
    validated_upload_id = await _require_owned_upload_id(
        request.sheet_id,
        trusted_factory_id,
    )
    if validated_upload_id is not None or request.auto_select_upload or request.data:
        http_request.state.upload_price_scope = True
    if request.source_scope and validated_upload_id is None:
        raise HTTPException(status_code=422, detail="Default upload scope requires an owned sheet_id")
    if request.chart_context and await can_view_insight_prices(http_request):
        chart_source = validated_upload_id
        if request.auto_select_upload and request.chart_context.upload_id is not None:
            chart_source = await _require_owned_upload_id(str(request.chart_context.upload_id), trusted_factory_id)
        chart_answer = await _ask_chart_answer(request, chart_source, locale)
        if chart_answer is not None:
            async def chart_events():
                if chart_answer["success"]:
                    yield _sse_event("chunk", chart_answer["answer"])
                yield _sse_event("done", chart_answer)

            return _analysis_stream_response(http_request, chart_events(), prelocalized=True)
    automatic_upload = None
    # One line per stream turn so an answer that skipped automatic selection can be told apart from a refused one.
    logger.info(
        "[upload_auto_select] stream_request %s",
        _json.dumps({"auto_select_upload": bool(request.auto_select_upload), "has_sheet_id": request.sheet_id is not None,
                    "has_data": bool(request.data), "has_template": bool(request.template_code),
                    "has_source_scope": bool(request.source_scope),
                    "allow_tenant_data_fallback": bool(request.allow_tenant_data_fallback)}),
    )
    if request.auto_select_upload:
        from smartbi.config import get_pg_pool
        from smartbi.services.upload_answer_binding import unavailable_upload_answer
        from smartbi.services.upload_auto_select import UploadSelection, decide_upload, load_candidates, load_profiles

        if (request.sheet_id is not None or request.upload_explicitly_selected or request.source_scope or request.data
                or request.template_code or not request.allow_tenant_data_fallback):
            raise HTTPException(status_code=422, detail="Automatic upload selection requires an unbound question")
        selection = UploadSelection(reason="provider_incomplete")
        try:
            pool = await get_pg_pool()
            if pool is not None:
                async with pool.acquire() as conn:
                    candidates = await load_candidates(conn, trusted_factory_id)
                    await load_profiles(conn, trusted_factory_id, candidates)
                history = (request.context or {}).get("history")
                selection = await decide_upload(
                    request.effective_query, candidates, history=history if isinstance(history, list) else (),
                    allow_numeric=await can_view_insight_prices(http_request),
                )
        except Exception:
            logger.warning("Automatic upload source decision failed", exc_info=True)
        automatic_upload = selection.candidate
        if automatic_upload is None:
            async def no_upload_events():
                answer = unavailable_upload_answer(
                    locale, selection.reason, candidate_count=selection.candidate_count, tables=selection.tables)
                result = {"success": False, "answer": answer.text, "incompleteReason": answer.reason}
                if selection.choices:
                    result["uploadChoices"] = [choice.upload_id for choice in selection.choices]
                yield _sse_event("done", result)

            return _analysis_stream_response(http_request, no_upload_events(), prelocalized=True)
        validated_upload_id = await _require_owned_upload_id(str(automatic_upload.upload_id), trusted_factory_id)
        request = request.model_copy(update={"sheet_id": str(validated_upload_id), "upload_explicitly_selected": True})

    def auto_source_event():
        return _sse_event("data_source", {
            "uploadId": automatic_upload.upload_id, "label": automatic_upload.label, "autoSelected": True,
        })

    selected_upload = request.has_selected_upload(validated_upload_id)
    question_context = (
        _selected_upload_context(request.context, validated_upload_id) if selected_upload else request.context
    )
    allow_upload_read = selected_upload or request.allow_tenant_data_fallback
    use_legacy_cache = (locale == DEFAULT_AI_LOCALE and not no_capture and not selected_upload
                        and not getattr(http_request.state, "auth_method", None))

    from smartbi.agent.synthesis_production import is_factory_synthesis, require_factory_analytics
    from smartbi.agent.synthesis_router import match_factory_synthesis

    user_question = (request.effective_query or "").strip()
    product_share = is_product_revenue_share(user_question)
    from smartbi.services.upload_daily_ask import upload_rollup_intent, upload_rollup_refusal
    selected_rollup = validated_upload_id is not None and (selected_upload or not request.data) and upload_rollup_intent(user_question)
    production_synthesis = (not request.template_code and validated_upload_id is None and not request.data and request.allow_tenant_data_fallback
                            and match_factory_synthesis(user_question)
                            and await is_factory_synthesis(trusted_factory_id))
    if production_synthesis:
        from smartbi.api.synthesis import _factory_inputs

        require_factory_analytics(http_request, locale)
        try:
            factory_source, factory_period = await _factory_inputs(trusted_factory_id, user_question, locale)
        except HTTPException as exc:
            if exc.status_code != 503:
                raise
            failure = exc.detail

            async def source_failed():
                yield _sse_event("done", {"success": False, "answer": failure})

            return _analysis_stream_response(http_request, source_failed(), prelocalized=True)
    if production_synthesis:
        allow_upload_read = False
    elif request.allow_tenant_data_fallback and validated_upload_id is None and not request.data:
        source = await _fallback_source(request, http_request, trusted_factory_id)
        # A DB decision must never authorize a later upload selection.
        allow_upload_read = source[1] is not None
    can_view_prices = await can_view_insight_prices(http_request)
    if not can_view_prices and not production_synthesis:
        async def restricted_events():
            if automatic_upload is not None:
                yield auto_source_event()
            progress = MESSAGES.get(locale, {}).get("progress", "正在分析可用的非金额经营数据…")
            yield _sse_event("status", progress)
            try:
                result = await _restricted_general_analysis(
                    request, http_request, trusted_factory_id, validated_upload_id, locale,
                )
                yield _sse_event("chunk", result.answer)
                yield _sse_event("done", {
                    "success": result.success, "answer": result.answer, "charts": result.charts,
                    "processingTimeMs": result.processing_time_ms, "cacheHit": result.cacheHit,
                    "cacheToken": result.cacheToken,
                    "uploadId": result.uploadId, "sourceScope": result.sourceScope,
                })
            except Exception:
                logger.exception("Restricted general analysis failed")
                unavailable = MESSAGES.get(locale, {}).get("unavailable", "分析暂时不可用，请稍后重试。")
                yield _sse_event("error", unavailable)

        return StreamingResponse(restricted_events(), media_type="text/event-stream",
                                 headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no", CONTENT_LANGUAGE: locale})

    pending_turn: Optional[dict] = None

    def stage_turn(query, template_code, upload_id):
        nonlocal pending_turn
        pending_turn = {
            "session_id": request.session_id,
            "factory_id": trusted_factory_id,
            "user_id": trusted_session_user_id,
            "parent_query": query,
            "parent_template_code": template_code,
            "parent_upload_id": upload_id,
            **turn,
        }

    async def remember_displayed_turn(payload):
        writeback = pending_turn
        if (writeback is None or not payload.get("success") or not payload.get("answer")
                or payload.get("incomplete") or payload.get("incompleteReason")):
            return
        from smartbi.services.chat_session_service import ChatSessionService
        from smartbi.config import get_pg_pool

        async def persist_turn():
            pool = await get_pg_pool()
            if pool is not None:
                await ChatSessionService(pool).upsert(parent_answer_summary=payload["answer"], **writeback)

        # Keep successful writeback ordered before done. Cancel a stalled
        # upsert so its transaction can roll back before the stream finishes.
        try:
            await asyncio.wait_for(persist_turn(), timeout=_CHAT_WRITEBACK_TIMEOUT_S)
        except asyncio.TimeoutError:
            logger.warning("[chat-session] displayed turn writeback timed out")
        except Exception:
            logger.warning("[chat-session] displayed turn writeback failed", exc_info=True)

    async def analysis_events(leases: AsyncExitStack) -> AsyncGenerator[str, None]:
        if automatic_upload is not None:
            yield auto_source_event()
        from smartbi.services.upload_answer_binding import (
            BoundUploadAnswer, bind_upload_answer, bind_upload_product_share, publish_upload_charts,
            unavailable_upload_answer,
        )

        start_time = time.time()
        stages = dict.fromkeys(("selection", "planning", "execution", "generation", "verification"), 0.0)

        @contextmanager
        def measure(stage):
            started = time.perf_counter()
            try:
                yield
            finally:
                stages[stage] += time.perf_counter() - started

        def reason_fields(reason):
            if reason is None:
                return {}
            logger.info(
                "[ask] request_id=%s reason=%s select_ms=%.1f plan_ms=%.1f execute_ms=%.1f write_answer_ms=%.1f verify_ms=%.1f",
                request_id, reason, *(stages[stage] * 1000 for stage in stages),
            )
            return {"incompleteReason": reason}

        async def publish_upload(bound, source_id=None, outcome=None, cache_fields=None, *,
                                 daily=False, blocks=None, result_cache=None):
            # The body is already bound to the selected facts. Deliver it
            # before optional chart work or a cache write can delay the answer.
            foreign = locale != DEFAULT_AI_LOCALE
            yield _sse_event("verified-upload-chunk" if foreign else "chunk", bound.text)
            chart_event = "verified-upload-charts" if foreign else "charts"
            charts = publish_upload_charts(bound, source_id)
            if progressive_charts and charts:
                yield _sse_event(chart_event, charts)
            raw_charts = list(bound.charts)
            charts_ready = bound.charts_ready
            if bound.chart_builders and bound.chart_source_id == source_id:
                for build in bound.chart_builders:
                    try:
                        chart = await asyncio.to_thread(build)
                        if chart is None:
                            continue
                        published = publish_upload_charts(replace(bound, charts=[chart]), source_id)
                    except Exception:
                        logger.warning("Unable to render the bound upload chart", exc_info=True)
                        charts_ready = False
                        if not progressive_charts:
                            charts = []
                        break
                    raw_charts.append(chart)
                    charts.extend(published)
                    if progressive_charts:
                        yield _sse_event(chart_event, charts)
            # Existing callers consume a single complete snapshot. Upload
            # clients that render snapshots incrementally opt in to updates.
            if not progressive_charts and charts:
                yield _sse_event(chart_event, charts)
            if result_cache is not None and bound.computed and not daily and charts_ready:
                await result_cache.store({
                    "schema": "upload-bound-result-v6", "text": bound.text, "direct": bound.direct,
                    "digest": _bound_text_digest(bound.text), "daily": daily,
                    "charts": raw_charts, "chart_source_id": bound.chart_source_id, "operation": bound.operation,
                    "blocks": outcome.blocks if outcome else None,
                })
                cache_fields = result_cache.response_fields
            source = "upload_daily_rollup" if daily else "row_level_text" if bound.direct else "upload_bound_facts"
            payload = {
                "success": True, "answer": bound.text, "charts": charts,
                "source": source,
                "processingTimeMs": int((time.time() - start_time) * 1000),
                **(cache_fields or {}), **reason_fields(bound.reason),
            }
            if bound.operation:
                payload["operation"] = bound.operation
            if bound.reason == "verification_failed":
                payload["incomplete"] = True
            if source_id is not None:
                payload.update(uploadId=source_id, sourceScope=request.upload_scope())
            if blocks is not None:
                payload["blocks"] = blocks
            elif bound.computed and not bound.reason and outcome and outcome.blocks:
                payload["blocks"] = outcome.blocks
            if bound.computed and _session_can_persist:
                if turn:
                    stage_turn(request.effective_query or "", None, source_id)
                else:
                    _v2_writeback_bg(request.session_id, trusted_factory_id, trusted_session_user_id,
                                     query=request.effective_query or "", answer=bound.text, upload_id=source_id)
            yield _sse_event("verified-upload-answer" if foreign else "done", payload)

        # Apr 26 2026 v2 conversation memory: Phase 0 session lookup. If FE sent
        # session_id, fetch parent_query + parent_answer_summary so this turn can
        # reference the previous answer (covers "为什么"/"怎么办" follow-ups
        # measured at 2.98/3.15 in S3 audit, vs main 3.94). Tenant isolated by
        # factory_id. Backward compat: no session_id → standalone path.
        chat_session_parent: Optional[Dict[str, Any]] = None
        _session_factory_id = trusted_factory_id
        # H2 (Apr 26 2026): also extract user_id for session binding so same
        # factory + different user on shared device → no context leak.
        _session_user_id = trusted_session_user_id
        _session_can_persist = bool(
            request.session_id
            and _session_factory_id
            and _session_user_id is not None
        )

        if _session_can_persist:
            try:
                from smartbi.services.chat_session_service import ChatSessionService, coerce_turns_history, parent_for_upload
                from smartbi.config import get_pg_pool as _get_pool_session
                _session_pool = await _get_pool_session()
                if _session_pool is not None:
                    _svc = ChatSessionService(_session_pool)
                    chat_session_parent = await _svc.lookup(
                        request.session_id, _session_factory_id,
                        user_id=_session_user_id,
                    )
                    # A7: 上一轮是在另一个数据源上问的, 不能当「延续上一轮」喂给这一轮
                    # (实测切源后新问题原样复读上一题答案)。
                    _parent_before_upload_check = chat_session_parent
                    chat_session_parent = parent_for_upload(
                        chat_session_parent, validated_upload_id, require_same_source=selected_upload,
                    )
                    if _parent_before_upload_check and not chat_session_parent:
                        logger.info(
                            f"[chat-session] DROP parent: data source changed "
                            f"{_parent_before_upload_check.get('parent_upload_id')} -> {validated_upload_id}"
                        )
                    if request.turn_id and chat_session_parent and any(
                        item.get("turn_id") == str(request.turn_id)
                        for item in coerce_turns_history(_parent_before_upload_check.get("turns_history"))
                    ):
                        # The browser already sends the original history snapshot on retries.
                        chat_session_parent = None
                    if chat_session_parent:
                        logger.info(
                            f"[chat-session] HIT session={request.session_id[:8]}... "
                            f"turn={chat_session_parent.get('turn_count')} "
                            f"parent_template={chat_session_parent.get('parent_template_code')}"
                        )
            except Exception as e:
                logger.warning(f"[chat-session] phase 0 lookup failed (non-fatal): {e}")

        try:
            # P2 综合分析 (multi-dim synthesis) router — runs FIRST, BEFORE the
            # single-dataset gold-ops + xlsx template routers, so a free-form
            # "综合分析评价和经营" / "VIP和菜品门店的关系" question is served by the
            # synthesis engine (review + finance/sales → FactBook → grounded LLM +
            # charts) instead of falling through to a single-dataset template.
            # match_comprehensive_synthesis is confident-only: single-dim queries
            # do NOT match here and fall through to the existing accurate routes
            # (per feedback_intent_gate_must_cover_all_execution_paths: this is the
            # Python path B mirror of the Java COMPREHENSIVE_SYNTHESIS intent).
            try:
                user_q = (request.effective_query or "").strip()
                factory_id_hdr = trusted_factory_id
                if not selected_upload and user_q and factory_id_hdr and not request.template_code:
                    from smartbi.agent.synthesis_router import match_comprehensive_synthesis
                    if (
                        production_synthesis or match_comprehensive_synthesis(user_q)
                    ):
                        from smartbi.agent.synthesis_engine import (
                            ComprehensiveSynthesisEngine,
                        )
                        from smartbi.api.synthesis import _production_progress, _resolve_window
                        from smartbi.config import get_pg_pool as _get_pool_syn
                        pool_syn = await _get_pool_syn()
                        if pool_syn:
                            if production_synthesis:
                                window = factory_period
                                engine = ComprehensiveSynthesisEngine(pool_syn, locale=locale, can_view_prices=can_view_prices)
                            else:
                                window = await _resolve_window(pool_syn, factory_id_hdr, None, None, question=user_q)
                                engine = ComprehensiveSynthesisEngine(pool_syn, locale=locale)
                            # P2 multi-turn memory (2026-07-09): pass the
                            # already-looked-up (Phase 0, top of this handler)
                            # bounded turns_history so a follow-up like "展开
                            # 第三点"/"那家店呢"/"它呢" can resolve WHAT it
                            # refers to. 🔒 numbers still come solely from this
                            # turn's FactBook inside synthesize() — history is
                            # never a number source (see synthesis_engine.py
                            # docstrings). chat_session_parent is None when no
                            # session_id/no hit → conversation_history=None →
                            # behavior byte-identical to before this change.
                            _syn_history = (
                                chat_session_parent.get("turns_history")
                                if chat_session_parent else None
                            )
                            syn = await engine.synthesize(
                                factory_id_hdr, user_q, window,
                                conversation_history=_syn_history,
                                cache_scope=cache_scope,
                                allow_legacy_cache=use_legacy_cache,
                                **({"factory_production": factory_source} if production_synthesis else {}),
                            )
                            yield _sse_event("status", _production_progress(locale) if production_synthesis else "综合分析：评价+经营多维")
                            answer_syn = syn.answer or ""
                            chunk_size = 40
                            for i in range(0, len(answer_syn), chunk_size):
                                yield _sse_event("chunk", answer_syn[i:i + chunk_size])
                            if syn.charts:
                                yield _sse_event("charts", syn.charts)
                            wall_ms = int((time.time() - start_time) * 1000)
                            if _session_can_persist and turn and syn.source != "degraded":
                                stage_turn(user_q, "COMPREHENSIVE_SYNTHESIS", None)
                            yield _sse_event("done", {
                                "success": not production_synthesis or syn.source != "degraded",
                                "answer": answer_syn,
                                "charts": syn.charts,
                                "source": "comprehensive_synthesis",
                                "cacheHit": syn.cache_hit,
                                **({"cacheToken": syn.cache_token} if syn.cache_token else {}),
                                "plan": syn.plan,
                                "fact_check": syn.fact_check,
                                "processingTimeMs": wall_ms,
                                "log_id": None,
                            })
                            # v2/v3 conversation memory writeback: so a NEXT
                            # follow-up (chained after this synthesis turn)
                            # also has this turn in its turns_history. Mirrors
                            # the writeback pattern used by the gold ops /
                            # gold trend routes above.
                            if _session_can_persist and not turn:
                                try:
                                    from smartbi.services.chat_session_service import (
                                        ChatSessionService as _CSS_SYN,
                                    )
                                    from smartbi.api.materialized_analytics import _spawn_bg as _spawn_syn
                                    _spawn_syn(_CSS_SYN(pool_syn).upsert(
                                        session_id=request.session_id,
                                        factory_id=_session_factory_id,
                                        parent_query=user_q,
                                        parent_answer_summary=answer_syn,
                                        parent_template_code="COMPREHENSIVE_SYNTHESIS",
                                        parent_upload_id=None,
                                        user_id=_session_user_id,
                                    ))
                                except Exception as _e:
                                    logger.warning(f"[chat-session] writeback (synthesis) failed: {_e}")
                            logger.info(
                                f"[stream] served via synthesis engine: source={syn.source}, "
                                f"wall={wall_ms}ms"
                            )
                            return  # early exit — synthesis served the answer
                        if production_synthesis:
                            yield _sse_event("done", {"success": False, "answer": MESSAGES.get(locale, {}).get("unavailable", "生产记录暂时不可用。")})
                            return
            except LocalModelBusy as exc:
                yield _sse_event("error", str(exc))
                return
            except Exception as e:
                if production_synthesis:
                    logger.exception("Factory synthesis stream failed")
                    detail = e.detail if isinstance(e, HTTPException) else MESSAGES.get(locale, {}).get("unavailable", "生产记录暂时不可用。")
                    yield _sse_event("done", {"success": False, "answer": detail})
                    return
                logger.warning(f"[stream] synthesis router failed, falling through: {e}")
            _auto_pick = None
            try:
                upload_id = (
                    validated_upload_id
                    if allow_upload_read
                    else None
                )
                user_q = (request.effective_query or "").strip()
                # 味美 11-19 (B3): 「全部数据」(没选数据源) 时先按问题和各表列名/表名的重合度
                # 选表; 一份都不沾边才走下面原来的模板匹配 / 行数最多。
                if (
                    allow_upload_read and request.allow_tenant_data_fallback
                    and not upload_id
                    and not request.template_code
                    and user_q
                    and trusted_factory_id
                ):
                    try:
                        from smartbi.services.upload_auto_select import pick_upload_for_question
                        from smartbi.config import get_pg_pool as _get_pool_auto
                        _pool_auto = await _get_pool_auto()
                        if _pool_auto is not None:
                            async with _pool_auto.acquire() as _conn_auto:
                                _auto_pick = await pick_upload_for_question(
                                    _conn_auto, trusted_factory_id, user_q
                                )
                        if _auto_pick is not None:
                            upload_id = _auto_pick.upload_id
                            logger.info(
                                f"[stream] question-matched upload {upload_id} "
                                f"({_auto_pick.label!r}, factory={trusted_factory_id})"
                            )
                            yield _sse_event("data_source", {
                                "uploadId": _auto_pick.upload_id,
                                "label": _auto_pick.label,
                                "autoSelected": True,
                            })
                    except Exception as _ae:
                        logger.warning(f"[stream] question-matched upload select failed: {_ae}")
                        _auto_pick = None
                from smartbi.config import get_pg_pool
                pool = await get_pg_pool()
                matched_code = request.template_code
                use_legacy_materialization = cache_identity() is None
                if allow_upload_read and request.allow_tenant_data_fallback and not upload_id and pool is not None:
                    async with pool.acquire() as conn:
                        if matched_code and use_legacy_materialization:
                            row = await conn.fetchrow(
                                """
                                SELECT u.id
                                FROM smart_bi_pg_excel_uploads u
                                JOIN smart_bi_pg_analysis_results a ON a.upload_id = u.id
                                WHERE u.factory_id = $1 AND a.factory_id = $1
                                  AND a.template_code = $2
                                  AND u.upload_status = 'COMPLETED' AND u.row_count > 0
                                ORDER BY u.row_count DESC, u.created_at DESC
                                LIMIT 1
                                """,
                                trusted_factory_id, matched_code,
                            )
                            if row:
                                upload_id = row["id"]
                        if not upload_id:
                            selection_sql = (
                                """
                                SELECT u.id FROM smart_bi_pg_excel_uploads u
                                WHERE u.factory_id = $1
                                  AND u.upload_status = 'COMPLETED'
                                  AND u.row_count > 0
                                  AND (
                                    EXISTS (
                                      SELECT 1 FROM smart_bi_pg_analysis_results a
                                      WHERE a.upload_id = u.id
                                        AND a.template_code IS NOT NULL
                                    )
                                    OR EXISTS (
                                      SELECT 1 FROM smart_bi_pg_field_definitions fd
                                      WHERE fd.upload_id = u.id
                                    )
                                  )
                                ORDER BY u.row_count DESC, u.created_at DESC
                                LIMIT 1
                                """ if use_legacy_materialization else """
                                SELECT u.id FROM smart_bi_pg_excel_uploads u
                                WHERE u.factory_id = $1
                                  AND u.upload_status = 'COMPLETED'
                                  AND u.row_count > 0
                                  AND EXISTS (
                                    SELECT 1 FROM smart_bi_pg_field_definitions fd
                                    WHERE fd.upload_id = u.id
                                  )
                                ORDER BY u.row_count DESC, u.created_at DESC
                                LIMIT 1
                                """
                            )
                            _row = await conn.fetchrow(selection_sql, trusted_factory_id)
                            if _row:
                                upload_id = _row['id']
                                logger.info(
                                    f"[stream] phase-1 fallback upload {upload_id} "
                                    f"(factory={trusted_factory_id}, "
                                    f"picked largest "
                                    f"upload WITH templates/field_definitions)"
                                )
                            else:
                                # Risk#2 conservative fallback: no upload
                                # has any template/fields — take the
                                # absolute largest non-empty (old behavior)
                                # so we never regress to picking nothing.
                                _row = await conn.fetchrow(
                                    """
                                    SELECT id FROM smart_bi_pg_excel_uploads
                                    WHERE factory_id = $1
                                      AND upload_status = 'COMPLETED'
                                      AND row_count > 0
                                    ORDER BY row_count DESC, created_at DESC
                                    LIMIT 1
                                    """,
                                    trusted_factory_id,
                                )
                                if _row:
                                    upload_id = _row['id']
                                    logger.warning(
                                        f"[stream] phase-1 fallback upload {upload_id} "
                                        f"(factory={trusted_factory_id}, "
                                        f"no upload has "
                                        f"templates/field_definitions; "
                                        f"picked absolute largest non-empty)"
                                    )
                if upload_id and matched_code and use_legacy_materialization:
                    from smartbi.services.materialized_analytics.persistence import load_materialization_results
                    from smartbi.services.materialized_analytics.query_router import format_selected_template

                    if pool is not None:
                        results = await load_materialization_results(pool, upload_id, trusted_factory_id)
                        template = next((row for row in results if row["code"] == matched_code), None)
                        rule_text = template.get("rule_insight") if template is not None else None
                        if isinstance(rule_text, str) and rule_text.strip():
                            payload = format_selected_template(template)
                            yield _sse_event("status", "正在整理已有经营分析...")
                            # Chunk the answer in small pieces for streaming feel
                            answer_text = sanitize_customer_ai_text(payload["answer"])
                            chunk_size = 40
                            for i in range(0, len(answer_text), chunk_size):
                                yield _sse_event("chunk", answer_text[i:i + chunk_size])
                            if payload["charts"]:
                                yield _sse_event("charts", payload["charts"])
                            wall_ms = int((time.time() - start_time) * 1000)
                            # Fire-and-forget template hit log so the user can 👍/👎.
                            # Apr 25 2026 D1.C1 fix: previous code wrapped the coroutine
                            # in asyncio.shield(<coro>) BEFORE asyncio.create_task, but
                            # shield() requires a Future/Task not a coroutine — that
                            # raised TypeError every call, the outer except logged
                            # 'template router failed' as WARNING and silently fell
                            # through to the 60s LLM path. Result: cached templates
                            # were NEVER served via AIQuery despite being materialized.
                            # Use _spawn_bg (the proven detach-and-anchor helper) and
                            # shield only the wait_for, mirroring line 1814 idiom.
                            from smartbi.api.materialized_analytics import _spawn_bg
                            _tpl_log_task = _spawn_bg(_log_template_hit_safe(
                                pool, user_q,
                                trusted_factory_id,
                                upload_id, matched_code, answer_text, wall_ms,
                            ))
                            try:
                                tpl_log_id = await asyncio.wait_for(
                                    asyncio.shield(_tpl_log_task), timeout=1.5
                                )
                            except (asyncio.TimeoutError, Exception):
                                tpl_log_id = None
                            note_cache_hit()
                            if _session_can_persist and turn:
                                stage_turn(user_q, matched_code, upload_id)
                            yield _sse_event("done", {
                                "success": True,
                                "answer": answer_text,
                                "charts": payload["charts"],
                                "kpis": payload["kpis"],
                                "source": "materialized_cache",
                                "template_code": matched_code,
                                "processingTimeMs": wall_ms,
                                "log_id": tpl_log_id,
                            })
                            # Apr 26 2026 v2 conversation memory: write back
                            # parent context for the template cache path.
                            if _session_can_persist and not turn:
                                try:
                                    from smartbi.services.chat_session_service import (
                                        ChatSessionService as _CSS_TPL,
                                    )
                                    from smartbi.api.materialized_analytics import _spawn_bg as _spawn_tpl
                                    _spawn_tpl(_CSS_TPL(pool).upsert(
                                        session_id=request.session_id,
                                        factory_id=_session_factory_id,
                                        parent_query=user_q,
                                        parent_answer_summary=answer_text,
                                        parent_template_code=matched_code,
                                        parent_upload_id=upload_id,
                                        user_id=_session_user_id,  # H2 binding
                                    ))
                                except Exception as _e:
                                    logger.warning(f"[chat-session] writeback (template) failed: {_e}")
                            logger.info(f"[stream] served upload {upload_id} via cache: template={matched_code}, wall={time.time() - start_time:.2f}s, log_id={tpl_log_id}")  # noqa: E501
                            return  # early exit — don't invoke LLM
            except Exception as e:
                # Router is best-effort; fall through to LLM on any error
                logger.warning(f"[stream] template router failed, falling back to LLM: {e}")

            yield _sse_event("status", "📊 加载你的数据中...")

            # ── Data loading (same as general_analysis) ──
            data = None if selected_upload else request.data
            # 问题 51: 下面从库里读的只是前 200 行样本; 按问题出图要对整份上传汇总。
            _question_chart_upload_id: Optional[int] = None
            sheet_cache_source = False
            if allow_upload_read and not data and request.sheet_id:
                data = get_sheet_data(trusted_factory_id, request.sheet_id)
                sheet_cache_source = bool(data and validated_upload_id)

            if not data and allow_upload_read:
                try:
                    from smartbi.config import get_pg_pool as _get_pg_pool

                    pool = await _get_pg_pool()
                    if pool:
                        async with pool.acquire() as conn:
                            upload_id = validated_upload_id or (
                                _auto_pick.upload_id if _auto_pick is not None else None
                            )
                            if not upload_id:
                                # Bug G fix (Apr 26 2026): factory-scoped + largest non-empty upload.
                                factory_id_for_select = trusted_factory_id
                                row = await conn.fetchrow(
                                    """
                                    SELECT id FROM smart_bi_pg_excel_uploads
                                    WHERE factory_id = $1
                                      AND upload_status = 'COMPLETED'
                                      AND row_count > 0
                                    ORDER BY row_count DESC, created_at DESC
                                    LIMIT 1
                                    """,
                                    factory_id_for_select,
                                )
                                if row:
                                    upload_id = row['id']
                            if upload_id:
                                rows = await conn.fetch(
                                    """
                                    SELECT d.row_data
                                    FROM smart_bi_dynamic_data d
                                    JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                                    WHERE d.upload_id = $1 AND u.factory_id = $2
                                    LIMIT 200
                                    """,
                                    upload_id,
                                    trusted_factory_id,
                                )
                                if rows:
                                    data = [_json.loads(r['row_data']) if isinstance(r['row_data'], str) else r['row_data'] for r in rows]  # noqa: E501
                                    logger.info(f"[stream] Loaded {len(data)} rows from upload {upload_id}")
                                    _question_chart_upload_id = int(upload_id)
                                # Bug #17 fix (Apr 17 2026): load field_definitions for prompt
                                # So LLM knows which columns are measures/dimensions/times
                                try:
                                    field_rows = await conn.fetch(
                                        """SELECT fd.original_name, fd.standard_name,
                                                  fd.is_measure, fd.is_dimension, fd.is_time
                                           FROM smart_bi_pg_field_definitions fd
                                           JOIN smart_bi_pg_excel_uploads u
                                             ON u.id = fd.upload_id
                                           WHERE fd.upload_id = $1
                                             AND u.factory_id = $2
                                           ORDER BY fd.display_order""",
                                        upload_id,
                                        trusted_factory_id,
                                    )
                                    field_meta = [dict(r) for r in field_rows]
                                    logger.info(f"[stream] Loaded {len(field_meta)} field defs for upload {upload_id}")
                                except Exception as fe:
                                    logger.warning(f"[stream] field_defs lookup failed: {fe}")
                                    field_meta = []

                                # Heartbeat: resets FE 15s/30s watchdog while全量聚合 is slow.
                                # Phase 5 UX: friendly tone — confirm sample loaded ✓ before
                                # diving into full aggregation, sets expectation that we have
                                # data and are crunching numbers.
                                yield _sse_event(
                                    "status",
                                    f"✓ 已读 {len(data)} 行样本, 正在聚合全量数据..."
                                )

                                # Bug #19 fix (Apr 17 2026): sample LIMIT 200 is insufficient
                                # for aggregation queries ("Top N by dim", "总销售额"). LLM
                                # was echoing partial sums over 200 rows instead of full data,
                                # producing wrong numbers. Fix: compute authoritative aggregates
                                # over ALL rows at DB level and inject into LLM prompt.
                                try:
                                    # Phase B (Apr 21 2026): cache upload-level aggregates to
                                    # avoid re-running 15+4+4 full JSONB scans on every AI
                                    # question against the same upload. Implementation moved
                                    # to smartbi.services.upload_aggregate_cache for clarity.
                                    # Entity-specific lookups below are NOT cached (depend on user_query).
                                    from smartbi.services.upload_aggregate_cache import (
                                        get_cache as _get_agg_cache,
                                        compute_upload_aggregates as _compute_aggs,
                                        load_bundle_from_db as _load_bundle_db,
                                        save_bundle_to_db as _save_bundle_db,
                                    )
                                    from smartbi.config import get_pg_pool as _get_pg_pool_agg
                                    _agg_cache = _get_agg_cache()
                                    _bundle = _agg_cache.get(upload_id)
                                    _pool_ref = await _get_pg_pool_agg() if _bundle is None else None
                                    _hb_text = None
                                    # L2: persistent DB cache (survives Python restarts). Checked
                                    # only when L1 in-memory is cold.
                                    if _bundle is None:
                                        _bundle = await _load_bundle_db(_pool_ref, upload_id)
                                        if _bundle is not None:
                                            _agg_cache.set(upload_id, _bundle)
                                            logger.info(
                                                f"[stream] agg L2 hit upload={upload_id} "
                                                f"(original compute {_bundle.get('compute_time_s', 0):.1f}s)"
                                            )
                                            _hb_text = (
                                                f"⚡ 已读取 {_bundle['real_total_rows']:,} 行预聚合, 正在排名..."
                                            )
                                    # 缓存包是按旧字段角色算的 (L1 内存 / L2 库里持久化): 角色变了就丢掉重算,
                                    # 否则 批号 之类被改成维度的列仍按指标出 Top5 页脚 (味美 11-19 复测)。
                                    from smartbi.services.upload_aggregate_cache import bundle_is_stale_for_field_meta
                                    if _bundle is not None and bundle_is_stale_for_field_meta(_bundle, field_meta):
                                        logger.warning(
                                            f"[stream] agg bundle upload={upload_id} built on outdated field roles; recomputing"
                                        )
                                        _agg_cache.invalidate(upload_id)
                                        _bundle = None
                                        if _pool_ref is None:
                                            _pool_ref = await _get_pg_pool_agg()
                                    if _bundle is None:
                                        # L1+L2 cold: compute can take 30-70s on a 200K-row upload.
                                        # Stream a status heartbeat every 10s to keep the FE SSE
                                        # watchdog (~30s) alive — otherwise FE shows "网络连接不稳定"
                                        # and drops the stream before the compute finishes. Normally
                                        # this path is rare because γ-1c / upload-time materialization
                                        # pre-warms L2 — only first query against a brand-new upload
                                        # (before materialize completes) will land here.
                                        _compute_start = time.time()
                                        async with _stream_compute_task(
                                            _compute_aggs(conn, _pool_ref, upload_id, field_meta, len(data))
                                        ) as _compute_task:
                                            while True:
                                                finished, _ = await asyncio.wait({_compute_task}, timeout=10.0)
                                                if finished:
                                                    _bundle = _compute_task.result()
                                                    break
                                                _elapsed = int(time.time() - _compute_start)
                                                yield _sse_event(
                                                    "status",
                                                    f"正在汇总全量数据 ({_elapsed}s，首次查询较慢)..."
                                                )
                                        _agg_cache.set(upload_id, _bundle)
                                        # Persist to L2 so the NEXT restart finds it pre-computed.
                                        _factory_id_l2 = (
                                            getattr(http_request.state, 'factory_id', None)
                                            if hasattr(http_request, 'state') else None
                                        )
                                        await _save_bundle_db(
                                            _pool_ref, upload_id, _bundle, factory_id=_factory_id_l2
                                        )
                                        logger.info(
                                            f"[stream] agg cold compute upload={upload_id} in "
                                            f"{_bundle['compute_time_s']:.1f}s (L1+L2 populated)"
                                        )
                                        _hb_text = (
                                            f"✓ 聚合完成 ({_bundle['real_total_rows']:,} 行, "
                                            f"耗时 {_bundle['compute_time_s']:.1f}s), 正在排名..."
                                        )
                                        # Release transient allocations back to OS — cold-compute
                                        # path made 15+4+4 full JSONB scans whose result buffers
                                        # can leave ~1GB in glibc arenas.
                                        try:
                                            from smartbi.services.memory_cleanup import release_and_trim
                                            release_and_trim(label=f"chat_cold_{upload_id}")
                                        except Exception:
                                            pass
                                    if _hb_text is None:
                                        logger.info(f"[stream] agg L1 hit upload={upload_id}")
                                        _hb_text = (
                                            f"⚡ 内存命中 ({_bundle['real_total_rows']:,} 行 / <0.1s), 正在排名..."
                                        )
                                    # Unpack bundle into locals that the entity block + prompt builder use
                                    field_meta = _bundle['field_meta']
                                    measures = _bundle['measures']
                                    dims = _bundle['dims']
                                    real_total_rows = _bundle['real_total_rows']
                                    agg_lines = list(_bundle['agg_lines'])  # mutable copy (entity block appends)
                                    top5_by_dim = dict(_bundle['top5_by_dim'])
                                    primary_measure = _bundle['primary_measure']
                                    # #3: AVG for intensive primary measure (星级分/评分/率) in the
                                    # query-scoped aggregates below — a SUM of star points is
                                    # meaningless. Mirror the bundle path (_measure_is_avg).
                                    from smartbi.services.upload_aggregate_cache import _measure_is_avg
                                    _q_agg = "AVG" if _measure_is_avg(primary_measure) else "SUM"
                                    _q_lbl = "平均" if _q_agg == "AVG" else "总计"
                                    # Heartbeat after aggregate phase (cache hit OR fresh compute)
                                    yield _sse_event("status", _hb_text)

                                    # ── C1/C2/C3 query-scoped aggregates (Apr 21 2026) ──
                                    # The cache above is upload-level (global). User queries
                                    # that mention time windows ("3月"), specific dimensions
                                    # ("商品信息"), or subcategories ("饮品") need query-specific
                                    # aggregates because those filters vary per question.
                                    try:
                                        from smartbi.services.query_filters import (
                                            extract_time_filter,
                                            pick_time_column,
                                            time_where_clause,
                                            hoist_mentioned_dims,
                                            classify_product_info,
                                            user_wants_subcategory,
                                        )
                                        _q = (request.effective_query or "")
                                        _tf = extract_time_filter(_q)
                                        _time_col = pick_time_column(field_meta) if _tf else None
                                        _mentioned_dims = hoist_mentioned_dims(_q, dims)
                                        # Top 4 dims after hoist — these drive the focused top5
                                        _dims_focus = _mentioned_dims[:4] if _mentioned_dims else []

                                        # C1: time-filtered totals + top5 per focused dim
                                        if _tf and _time_col and primary_measure:
                                            agg_lines.append(
                                                f"\n## {_tf['label']} 时间段聚合 (权威, 基于全量)"
                                            )
                                            # Grand total for the time window
                                            where_frag, extra = time_where_clause(_tf, "$2", 2)
                                            q_total = (
                                                f"SELECT {_q_agg}((row_data->>$1)::numeric) AS s, "
                                                f"COUNT((row_data->>$1)::numeric) AS c "
                                                f"FROM smart_bi_dynamic_data "
                                                f"WHERE upload_id = $3 "
                                                f"AND row_data->>$1 ~ '^-?[0-9.,]+$' "
                                                f"{where_frag}"
                                            )
                                            try:
                                                tot_row = await conn.fetchrow(
                                                    q_total, primary_measure, _time_col, upload_id, *extra
                                                )
                                                if tot_row and tot_row['s'] is not None:
                                                    agg_lines.append(
                                                        f"- {_tf['label']} {primary_measure} {_q_lbl}: "
                                                        f"{tot_row['s']:,.2f} (行数={tot_row['c']})"
                                                    )
                                            except Exception as e1:
                                                logger.warning(f"[stream] time-total failed: {e1}")
                                            # Per-dim top5 under the time filter
                                            for _dim in _dims_focus:
                                                try:
                                                    # ── Build SQL with time filter injected ──
                                                    # Params: $1=dim, $2=measure, $3=time_col, $4=upload_id
                                                    where_frag2, extra2 = time_where_clause(_tf, "$3", 4)
                                                    q_top = (
                                                        f"SELECT row_data->>$1 AS label, "
                                                        f"{_q_agg}((row_data->>$2)::numeric) AS total "
                                                        f"FROM smart_bi_dynamic_data "
                                                        f"WHERE upload_id = $4 "
                                                        f"AND row_data->>$2 ~ '^-?[0-9.,]+$' "
                                                        f"AND row_data->>$1 IS NOT NULL "
                                                        f"AND row_data->>$1 NOT IN ('合计','总计','Total','TOTAL','小计') "
                                                        f"{where_frag2} "
                                                        f"GROUP BY row_data->>$1 "
                                                        f"ORDER BY total DESC NULLS LAST LIMIT 5"
                                                    )
                                                    rows = await conn.fetch(
                                                        q_top, _dim, primary_measure, _time_col, upload_id, *extra2
                                                    )
                                                    if rows:
                                                        top_str = ", ".join(
                                                            f"{r['label']}={float(r['total'] or 0):,.2f}"
                                                            for r in rows
                                                        )
                                                        agg_lines.append(
                                                            f"- {_tf['label']} Top5 by {_dim} "
                                                            f"(按 {primary_measure}): {top_str}"
                                                        )
                                                        # Also expose as a chart candidate
                                                        top5_by_dim.setdefault(f"{_dim} @ {_tf['label']}", [
                                                            {"label": r['label'],
                                                             "total": float(r['total'] or 0)}
                                                            for r in rows
                                                        ])
                                                except Exception as e2:
                                                    logger.warning(f"[stream] time-top5 {_dim} failed: {e2}")
                                            logger.info(
                                                f"[stream] time-filtered agg done for {_tf['label']} "
                                                f"col={_time_col} dims={_dims_focus[:2]}"
                                            )

                                        # C2: user-mentioned dims that weren't in cached top5
                                        _mentioned_only = [
                                            d for d in _dims_focus if d not in top5_by_dim
                                        ]
                                        if _mentioned_only and primary_measure and not _tf:
                                            for _dim in _mentioned_only:
                                                try:
                                                    rows = await conn.fetch(
                                                        f"""SELECT row_data->>$1 AS label,
                                                                  {_q_agg}((row_data->>$2)::numeric) AS total
                                                           FROM smart_bi_dynamic_data
                                                           WHERE upload_id = $3
                                                             AND row_data->>$2 ~ '^-?[0-9.,]+$'
                                                             AND row_data->>$1 IS NOT NULL
                                                             AND row_data->>$1 NOT IN ('合计','总计','Total','TOTAL','小计')
                                                           GROUP BY row_data->>$1
                                                           ORDER BY total DESC NULLS LAST LIMIT 10""",
                                                        _dim, primary_measure, upload_id
                                                    )
                                                    if rows:
                                                        top_str = ", ".join(
                                                            f"{r['label']}={float(r['total'] or 0):,.2f}"
                                                            for r in rows[:5]
                                                        )
                                                        agg_lines.append(
                                                            f"- Top by {_dim} (按 {primary_measure}, "
                                                            f"query-mentioned): {top_str}"
                                                        )
                                                        top5_by_dim[_dim] = [
                                                            {"label": r['label'],
                                                             "total": float(r['total'] or 0)}
                                                            for r in rows[:5]
                                                        ]
                                                except Exception as e3:
                                                    logger.warning(f"[stream] mentioned-dim {_dim} failed: {e3}")

                                        # C3: 商品信息 subcategory rollup (qhj POS combos)
                                        _subcats = user_wants_subcategory(_q)
                                        _product_col = None
                                        for f in field_meta:
                                            nm = str(f.get('original_name') or '')
                                            if nm in ('商品信息', '商品名称', '菜品名称', '商品名'):
                                                _product_col = nm
                                                break
                                        if _subcats and _product_col and primary_measure:
                                            try:
                                                # Fetch top 500 products + their revenue, then
                                                # classify + rollup by category in Python.
                                                where_frag3, extra3 = ("", [])
                                                if _tf and _time_col:
                                                    where_frag3, extra3 = time_where_clause(_tf, "$3", 3)
                                                    q_prod = (
                                                        f"SELECT row_data->>$1 AS label, "
                                                        f"{_q_agg}((row_data->>$2)::numeric) AS total, "
                                                        f"COUNT(*) AS cnt "
                                                        f"FROM smart_bi_dynamic_data "
                                                        f"WHERE upload_id = $4 "
                                                        f"AND row_data->>$2 ~ '^-?[0-9.,]+$' "
                                                        f"AND row_data->>$1 IS NOT NULL "
                                                        f"{where_frag3} "
                                                        f"GROUP BY row_data->>$1 "
                                                        f"ORDER BY total DESC NULLS LAST LIMIT 500"
                                                    )
                                                    prod_rows = await conn.fetch(
                                                        q_prod, _product_col, primary_measure, _time_col, upload_id, *extra3  # noqa: E501
                                                    )
                                                else:
                                                    prod_rows = await conn.fetch(
                                                        f"""SELECT row_data->>$1 AS label,
                                                                  {_q_agg}((row_data->>$2)::numeric) AS total,
                                                                  COUNT(*) AS cnt
                                                           FROM smart_bi_dynamic_data
                                                           WHERE upload_id = $3
                                                             AND row_data->>$2 ~ '^-?[0-9.,]+$'
                                                             AND row_data->>$1 IS NOT NULL
                                                           GROUP BY row_data->>$1
                                                           ORDER BY total DESC NULLS LAST LIMIT 500""",
                                                        _product_col, primary_measure, upload_id
                                                    )
                                                cat_totals: Dict[str, Dict[str, float]] = {}
                                                for pr in prod_rows:
                                                    cat = classify_product_info(pr['label'])
                                                    entry = cat_totals.setdefault(cat, {"total": 0.0, "cnt": 0, "items": 0})  # noqa: E501
                                                    entry["total"] += float(pr['total'] or 0)
                                                    entry["cnt"] += int(pr['cnt'] or 0)
                                                    entry["items"] += 1
                                                time_label = _tf['label'] if _tf else '全量'
                                                focus_label = "/".join(_subcats)
                                                agg_lines.append(
                                                    f"\n## 商品子品类聚合 ({time_label}, 用户关注: {focus_label})"
                                                )
                                                # Sort by total desc, emit all matched + top 3 others
                                                sorted_cats = sorted(
                                                    cat_totals.items(),
                                                    key=lambda kv: kv[1]["total"],
                                                    reverse=True,
                                                )
                                                for cat, v in sorted_cats:
                                                    mark = " ★" if cat in _subcats else ""
                                                    agg_lines.append(
                                                        f"- {cat}{mark}: 金额={v['total']:,.2f} "
                                                        f"行次={v['cnt']} 品项数={v['items']}"
                                                    )
                                                logger.info(
                                                    f"[stream] subcategory rollup done: {len(sorted_cats)} cats, "
                                                    f"focus={_subcats}, time={_tf}"
                                                )
                                            except Exception as e4:
                                                logger.warning(f"[stream] subcategory rollup failed: {e4}")
                                    except Exception as eouter:
                                        logger.warning(f"[stream] C1/C2/C3 block failed: {eouter}")
                                    # Bug #23 fix (Apr 17 2026): user may mention specific
                                    # entities that aren't in Top-5 (e.g., asks about 南方百联店
                                    # which ranks #12). Scan the query for distinct labels of
                                    # each dimension and inject targeted per-entity aggregates.
                                    try:
                                        user_query = (request.effective_query or "")
                                        if user_query and primary_measure:
                                            mentioned = []  # (dim, label) tuples
                                            for dim in dims[:3]:
                                                labels_rows = await conn.fetch(
                                                    """SELECT DISTINCT row_data->>$1 AS label
                                                       FROM smart_bi_dynamic_data
                                                       WHERE upload_id = $2
                                                         AND row_data->>$1 IS NOT NULL
                                                         AND length(row_data->>$1) >= 3
                                                       LIMIT 500""",
                                                    dim, upload_id
                                                )
                                                for lr in labels_rows:
                                                    lab = lr['label']
                                                    if lab and lab in user_query:
                                                        mentioned.append((dim, lab))
                                            # Dedupe + cap at 6 entities to keep prompt short
                                            seen = set()
                                            uniq_mentioned = []
                                            for dim, lab in mentioned:
                                                key = (dim, lab)
                                                if key in seen:
                                                    continue
                                                seen.add(key)
                                                uniq_mentioned.append((dim, lab))
                                                if len(uniq_mentioned) >= 6:
                                                    break
                                            if uniq_mentioned:
                                                agg_lines.append("## 用户提到的具体实体聚合 (权威, 基于 DB 全量)")
                                                for dim, lab in uniq_mentioned:
                                                    rr = await conn.fetchrow(
                                                        f"""SELECT {_q_agg}((row_data->>$1)::numeric) AS s,
                                                                  COUNT((row_data->>$1)::numeric) AS c
                                                           FROM smart_bi_dynamic_data
                                                           WHERE upload_id = $2
                                                             AND row_data->>$1 ~ '^-?[0-9.,]+$'
                                                             AND row_data->>$3 = $4""",
                                                        primary_measure, upload_id, dim, lab
                                                    )
                                                    if rr and rr['s'] is not None:
                                                        agg_lines.append(
                                                            f"- {dim}={lab}: {primary_measure} {_q_lbl}={rr['s']:,.2f} (行数={rr['c']})"  # noqa: E501
                                                        )
                                                logger.info(f"[stream] Entity aggregates: {len(uniq_mentioned)} entities")  # noqa: E501
                                    except Exception as ee:
                                        logger.warning(f"[stream] entity lookup failed: {ee}")

                                    real_aggregates_text = "\n".join(agg_lines)
                                    logger.info(f"[stream] Computed real aggregates: {len(agg_lines)} lines")
                                except Exception as ae:
                                    logger.warning(f"[stream] real aggregates failed: {ae}")
                                    real_aggregates_text = ""
                except Exception as e:
                    logger.warning(f"[stream] Failed to load upload data: {e}")

            stages["selection"] = time.perf_counter() - selection_started
            if not data:
                if allow_upload_read and (upload_id or validated_upload_id):
                    async for event in publish_upload(unavailable_upload_answer(locale, "no_source")):
                        yield event
                    return
                # No data — try direct LLM text analysis.
                # 死胡同修复 (May 31 2026): relax old `len > 20` gate (which
                # dead-ended every SHORT user question into "暂无数据") to a
                # 2-char minimum so short cache-miss queries still get a real
                # streamed LLM answer instead of the upload-Excel placeholder.
                query = request.effective_query
                if not selected_upload and query and len(query.strip()) >= 2:
                    try:
                        yield _sse_event("status", "正在分析...")
                        full_text = ""
                        cache_fields = {}
                        with measure("generation"):
                            async for chunk in _stream_llm_response(
                                None, query, max_tokens=1500, temperature=0.2,
                                scope=cache_scope, cache_fields=cache_fields,
                                data_version=validated_upload_id,
                                locale=locale,
                                verify_ask_language=True,
                                names=business_names(request.data or request.fields),
                            ):
                                full_text += chunk
                                yield _sse_event("chunk", chunk)
                        yield _sse_event("done", {
                            "success": True,
                            "answer": full_text,
                            "charts": [],
                            **cache_fields,
                            **reason_fields("provider_incomplete" if cache_fields.get("incomplete") else None),
                            "processingTimeMs": int((time.time() - start_time) * 1000)
                        })
                        # Distillation capture (training corpus): freshly-streamed
                        # LLM answer on the no-data direct-LLM branch (mirrors the
                        # non-stream call site). Cache-serve / degraded paths return
                        # earlier, so reaching here means a complete fresh teacher
                        # pair. Guarded on non-empty full_text. Fire-and-forget.
                        if full_text and not cache_fields.get("cacheHit") and not cache_fields.get("incomplete"):
                            await _capture_qa_distillation(
                                request.effective_query, full_text, http_request
                            )
                        return
                    except AnswerLanguageError:
                        if locale != DEFAULT_AI_LOCALE:
                            yield _sse_event("error", MESSAGES[locale]["unavailable"])
                            return
                        for event in _incomplete_chinese_answer(
                            full_text, _CHINESE_ANSWER_UNAVAILABLE, reason_fields("language_mismatch"),
                        ):
                            yield event
                        return
                    except Exception as e:
                        if locale != DEFAULT_AI_LOCALE:
                            if isinstance(e, LocalModelBusy) and e.reason == "local_unavailable":
                                yield _sse_event("local-unavailable", None)
                            else:
                                yield _sse_event("error", MESSAGES[locale]["unavailable"])
                            return
                        logger.warning("[stream] Direct LLM failed: %s", type(e).__name__)
                        if full_text:
                            for event in _incomplete_chinese_answer(
                                full_text, _INCOMPLETE_ANALYSIS_NOTICE, reason_fields("provider_incomplete"),
                            ):
                                yield event
                            return
                        msg = _stream_failure_message(e)
                        yield _sse_event("done", {"success": False, "error": msg, "answer": msg,
                                                  "charts": []})
                        return

                yield _sse_event("done", {
                    "success": True,
                    "answer": "暂无可分析的数据。请先上传 Excel 文件或在「智能数据分析」页面选择数据源后，再使用 AI 问答功能。",
                    "charts": [],
                    "processingTimeMs": int((time.time() - start_time) * 1000)
                })
                return

            import pandas as pd
            df = coerce_numeric_columns(pd.DataFrame(data))
            source_upload_id = _question_chart_upload_id or (validated_upload_id if sheet_cache_source else None)
            upload_grounding = bool(source_upload_id)

            # ── Filter index columns ──
            _idx_patterns = {'行次', '序号', '编号', '行号', '项目编号', 'index', 'no', 'no.', 'id', 'row_num', 'row_number', 'sn'}
            named_measures = explicitly_requested_metrics(request.effective_query, df.columns) if upload_grounding else set()
            cols_to_drop = []
            for col in df.columns:
                lower = col.lower().strip()
                if lower in _idx_patterns:
                    cols_to_drop.append(col)
                elif col not in named_measures:
                    try:
                        vals = pd.to_numeric(df[col].dropna().head(20), errors='coerce').dropna()
                        if len(vals) >= 3:
                            diffs = vals.diff().dropna()
                            if len(diffs) > 0 and all(d == 1 for d in diffs):
                                cols_to_drop.append(col)
                    except Exception:
                        pass
            if cols_to_drop:
                df = df.drop(columns=cols_to_drop, errors='ignore')
                data = [{k: v for k, v in row.items() if k not in cols_to_drop} for row in data]

            # Apr 26 2026 phase 5 (UX): set user expectation for LLM tail wait.
            # Apr 28 2026 (audit): two-stage progress hint reflecting actual
            # SSE behavior. TTFT 3-8s (post prompt-cache optimization), then
            # tokens stream incrementally. Previous "20-30 秒" / "5-8 秒"
            # both misleading — first version too long, second too short for
            # full answer.
            yield _sse_event(
                "status",
                "🤔 AI 正在思考... 首段答案 5-10 秒后开始流出, 完整答案需 15-25 秒"
            )

            # ── Use default qwen-plus but with optimized params ──
            insight_gen = InsightGenerator()

            query = request.effective_query
            analysis_ctx = _build_analysis_ctx(query, question_context)

            # Bug #17 fix: include field_definitions in prompt so LLM knows
            # which columns are measures/dimensions/times for the selected upload.
            # Apr 28 2026 (post-review P1 follow-up): annotate each dim with its
            # cardinality so LLM avoids ranking on cardinality=1 dims (e.g. multi-
            # period single-store pivot where `_门店或时段` is forward-filled to
            # one store across all rows). Without this, LLM falls back to
            # ranking on a numeric measure col misnamed "_门店名称" → labels
            # rows by index instead of saying "data is single-store".
            field_summary = ""
            if 'field_meta' in locals() and field_meta:
                measures_all = [f['original_name'] for f in field_meta if f.get('is_measure')]
                dim_names_all = [f['original_name'] for f in field_meta if f.get('is_dimension')]
                times_all = [f['original_name'] for f in field_meta if f.get('is_time')]
                try:
                    df_for_card = df if 'df' in locals() else None
                except Exception:
                    df_for_card = None
                # Apr 28 2026 (post-review #2 + #3): row-index heuristic.
                # Check measures AND dims AND times — pivot Excel exports
                # often misclassify the row-index column. Pattern: name has
                # entity tokens (名称/门店/客户/员工) but values are sequential
                # integers 1..N within row count + buffer. Flag and tell LLM
                # NOT to use this as ranking/grouping dim.
                _ENTITY_TOKENS = ("名称", "门店", "客户", "员工", "供应商", "店铺")
                row_index_cols: list[dict] = []

                def _is_row_index(col_name: str) -> bool:
                    # Reviewer round 2 P2: dropped redundant guard (line 2127
                    # already covers None case; the prior `not df_for_card is
                    # not None` was a confusing double-negative).
                    if df_for_card is None or col_name not in df_for_card.columns:
                        return False
                    if not any(tok in col_name for tok in _ENTITY_TOKENS):
                        return False
                    try:
                        col_vals = df_for_card[col_name].dropna()
                        int_vals = []
                        for v in col_vals.unique():
                            try:
                                fv = float(v)
                            except (TypeError, ValueError):
                                return False
                            if fv != int(fv):
                                return False
                            int_vals.append(int(fv))
                        if not int_vals:
                            return False
                        int_vals.sort()
                        n_total = len(df_for_card)
                        # Reviewer round 2 P1 #2: actually verify row-index
                        # pattern, not just min/max bounds. A real row index
                        # has values densely packed in a contiguous range AND
                        # has roughly one unique value per row. Without these,
                        # legit small-integer ID columns ({2, 5, 7} or {3, 7})
                        # would false-positive.
                        if len(int_vals) < 2:
                            return False
                        if int_vals[0] < 0:
                            return False
                        if int_vals[-1] > n_total + 5:
                            return False
                        # Density: ≥50% of the int range must be present.
                        # Catches `{1..10}` (1.0), `{1,2,3,4,5,6,7,10}` (0.8),
                        # but rejects `{2, 5, 7}` (0.5 — borderline; combined
                        # with row-coverage check below it fails).
                        span = int_vals[-1] - int_vals[0] + 1
                        if span > 0 and len(int_vals) / span < 0.5:
                            return False
                        # Row coverage: row-index has ~1 unique value per row.
                        # Real entity-ID columns in a small report typically
                        # cover <50% of rows (3 employees in 10-row report).
                        if len(int_vals) < n_total * 0.5:
                            return False
                        return True
                    except Exception:
                        return False

                def _row_index_info(col_name: str) -> dict:
                    col_vals = df_for_card[col_name].dropna()
                    int_vals = sorted(int(float(v)) for v in col_vals.unique())
                    return {"name": col_name, "sample": int_vals[:5],
                            "min": int_vals[0], "max": int_vals[-1]}

                clean_measures: list[str] = []
                clean_dims: list[str] = []
                clean_times: list[str] = []
                seen_row_idx = set()
                for mn in measures_all:
                    if _is_row_index(mn):
                        if mn not in seen_row_idx:
                            row_index_cols.append(_row_index_info(mn))
                            seen_row_idx.add(mn)
                    else:
                        clean_measures.append(mn)
                for dn in dim_names_all:
                    if _is_row_index(dn):
                        if dn not in seen_row_idx:
                            row_index_cols.append(_row_index_info(dn))
                            seen_row_idx.add(dn)
                    else:
                        clean_dims.append(dn)
                for tn in times_all:
                    if _is_row_index(tn):
                        if tn not in seen_row_idx:
                            row_index_cols.append(_row_index_info(tn))
                            seen_row_idx.add(tn)
                    else:
                        clean_times.append(tn)
                # Enrich dims (after row-index filter) with cardinality + sample.
                # Also enrich times (since time fields like _门店或时段 may have
                # been auto-classified as time but user-facing they're a dim).
                dims_enriched: list[str] = []
                single_value_dims: list[str] = []
                for dn in clean_dims + clean_times:
                    if df_for_card is not None and dn in df_for_card.columns:
                        try:
                            uniq = df_for_card[dn].dropna().unique()
                            n_uniq = len(uniq)
                            if n_uniq == 1:
                                sample = str(uniq[0])[:40]
                                dims_enriched.append(f"{dn} (cardinality=1, 单一值: {sample})")
                                single_value_dims.append(f"{dn}={sample}")
                            elif n_uniq <= 5:
                                samples = ", ".join(str(v)[:20] for v in uniq[:5])
                                dims_enriched.append(f"{dn} (cardinality={n_uniq}: {samples})")
                            else:
                                dims_enriched.append(f"{dn} (cardinality={n_uniq})")
                        except Exception:
                            dims_enriched.append(dn)
                    else:
                        dims_enriched.append(dn)
                lines = ["## 当前数据源字段分类 (权威信息，优先使用)"]
                if clean_measures:
                    lines.append(f"可聚合数值字段 (measures, 用于 sum/avg/count): {', '.join(clean_measures)}")
                if dims_enriched:
                    lines.append(f"分类维度/时间字段 (dimensions, 用于分组): {', '.join(dims_enriched)}")
                # Row-index block: explicitly call out columns where name
                # suggests entity but values are row index 1..N.
                if row_index_cols:
                    lines.append("**禁止使用 — 伪实体列 (row-index, 不是真实体)**:")
                    for ri in row_index_cols:
                        sample_str = ", ".join(str(s) for s in ri["sample"])
                        lines.append(
                            f"  - `{ri['name']}` 字段名暗示实体但值是连续整数 {sample_str}... "
                            f"(范围 {ri['min']}-{ri['max']}). 这是行索引/编号, "
                            f"不是真实的门店/客户/员工标识. 当用户问门店/客户/员工排名时, **绝对不要** "
                            f"使用此字段做分组或排名维度. 真实实体见 dimensions 列表的 `_` 前缀字段."
                        )
                    logger.info(f"[stream] row_index_cols flagged: {[ri['name'] for ri in row_index_cols]}")
                # cardinality=1 short-circuit hint
                if single_value_dims:
                    lines.append(
                        f"**重要 — 单一值维度提醒**: {', '.join(single_value_dims)} 在本数据集只有 1 个唯一值, "
                        f"不存在 '排名/对比/最高最低' 的概念. 当用户问这类维度的排名时, 应直接回答 "
                        f"'本数据集只有 1 个 {single_value_dims[0].split('=')[0]} ({single_value_dims[0].split('=', 1)[1]})', "
                        f"然后给出聚合数字 (sum/avg) 而非排名."
                    )
                # Apr 28 2026 (UX audit): date inference safety. When dataset
                # has no explicit per-row date column (only a time-range string
                # like "10.9-10.13" in a single dim), LLM was inferring
                # "row 2 = 10月10日" without basis. Tell LLM to reference rows
                # by index/sequence number, not invented dates.
                has_explicit_time = bool(clean_times) and any(
                    df_for_card is not None and tn in df_for_card.columns
                    and df_for_card[tn].dropna().nunique() > 1
                    for tn in clean_times
                )
                if not has_explicit_time:
                    lines.append(
                        "**日期推断约束**: 本数据集没有逐行的明确日期字段 (per-row date). "
                        "如时间范围出现在某个 dim 字段 (例如 '10.9-10.13'), 不要把行索引/排名编号"
                        "推断为具体日期 ('第 2 行 ≠ 10月10日'). 用户问'哪一天'时, 回答"
                        "'数据没有明确的日期列, 但行 2 (在 X 时段内) 表现最高 / 最低, 具体日期需要"
                        "查询源数据确认' — 不要编造日期."
                    )
                field_summary = "\n".join(lines) + "\n"

            # Apr 26 2026 UX-2: dataset capability hint. Sparse-data tenants
            # (e.g. xmx member-only) used to get "建议补充数据" non-answers when
            # asked cross-domain. Now we tell LLM upfront what's IN/OUT of
            # scope so it answers within scope or says "本数据无 X, 基于 Y..."
            # in 1 sentence instead of a 11s wait + filler.
            capability_hint = ""
            _caps_obj = None
            if 'field_meta' in locals() and field_meta:
                try:
                    from smartbi.services.dataset_capabilities import (
                        detect_capabilities, build_capability_prompt_hint,
                    )
                    _caps_obj = detect_capabilities(field_meta)
                    capability_hint = build_capability_prompt_hint(_caps_obj)
                except Exception as _ce:
                    logger.warning(f"[stream] capability hint build failed: {_ce}")

            # v7 #2 (Apr 26 2026): hard capability mismatch short-circuit.
            # If user query domain (from cache_intent_classifier) maps to a
            # capability the dataset DEFINITELY lacks (e.g. xmx asked about
            # 销售/营业额 but only has 会员储值 fields), skip LLM and emit
            # explainer directly. Saves ~10s per such query + reduces empty
            # answers on sparse-data tenants. xmx v6 had 14% timeout — much
            # of it was LLM thrashing on impossible queries.
            if _caps_obj is not None and request.effective_query and not chat_session_parent:
                try:
                    from smartbi.services.cache_intent_classifier import (
                        classify_query_domain,
                    )
                    from smartbi.services.dataset_capabilities import (
                        should_short_circuit,
                    )
                    _query_domain = classify_query_domain(request.effective_query)
                    from smartbi.services.row_level_qa import all_field_names as _rl_all_fields
                    _short_circuit_msg = should_short_circuit(
                        _query_domain, _caps_obj,
                        field_names=_rl_all_fields(field_meta, df),
                    )
                    if _short_circuit_msg:
                        logger.info(
                            f"[stream] capability short-circuit: domain={_query_domain} "
                            f"missing required capability — skipping LLM"
                        )
                        if upload_grounding:
                            async for event in publish_upload(unavailable_upload_answer(locale, "missing_metric")):
                                yield event
                            return
                        # Stream the message as if generated.
                        for i in range(0, len(_short_circuit_msg), 60):
                            yield _sse_event("chunk", _short_circuit_msg[i:i + 60])
                        yield _sse_event("done", {
                            "success": True,
                            "answer": _short_circuit_msg,
                            "charts": [],
                            "source": "capability_short_circuit",
                            "processingTimeMs": int((time.time() - start_time) * 1000),
                        })
                        return  # early exit — saved the LLM call
                except Exception as _sc_err:
                    logger.warning(f"[stream] capability short-circuit failed: {_sc_err}")

            # 行级确定性计算 (味美实测 A1-A5/A10): 问答原先只拿「全表列统计 + 前几行样本」,
            # 无法定位/筛选/分组。这里由 LLM 出结构化查询计划, 服务端在整份数据上执行,
            # 真实结果行交给 LLM 措辞; 指标缺失直接拒答并列全字段。
            _rl_block = ""
            _rl_active = False
            _rl_text_answer = None
            _rl_answer_charts = []
            _rl_answer_blocks = None
            _upload_aggregate_answer = False
            _rl_result = None  # 已执行的精确计算，供最终正文核对。
            no_usable_plan = False
            _rl_out = None
            bound_cache = None
            bound_share = None
            _rl_df = df
            _rl_fm = field_meta if 'field_meta' in locals() else None
            full_source = False
            from smartbi.services.upload_daily_ask import (
                cached_upload_aggregate, daily_followup, daily_refusal, daily_request, upload_missing_field_blocks,
                single_row_day_lookup,
            )
            from smartbi.services.question_chart import normalize_grouped_total_question, with_ask_chart_title_fit

            grouped_query = normalize_grouped_total_question(request.effective_query or "", df.columns, _rl_fm)
            explicit_grouped_total = upload_grounding and grouped_query != (request.effective_query or "")

            daily_question = None
            bound_parent_question = None
            row_cache_fields = {}
            if request.effective_query:
                try:
                    from smartbi.services.row_level_qa import (
                        all_field_names as _rl_names,
                        answer_row_level as _rl_answer,
                        load_upload_frame as _rl_load,
                        parse_plan as _rl_parse,
                        TooManyRows as _RlTooMany,
                    )
                    row_upload_id = source_upload_id if upload_grounding else _question_chart_upload_id
                    if row_upload_id is not None:
                        # 样本只有 200 行: 行级计算要读该上传的全部行 (按租户过滤)。
                        from smartbi.config import get_pg_pool as _rl_get_pool
                        _rl_pool = await _rl_get_pool()
                        async with _rl_pool.acquire() as _rl_conn:
                            with measure("selection"):
                                _rl_df = await _rl_load(_rl_conn, row_upload_id, trusted_factory_id)
                            full_source = True
                    if upload_grounding and full_source:
                        if chat_session_parent and (selected_upload or
                                str(chat_session_parent.get("parent_upload_id")) == str(row_upload_id)):
                            history = coerce_turns_history(chat_session_parent.get("turns_history"))
                            questions = [turn["q"] for turn in history
                                         if isinstance(turn.get("q"), str) and turn["q"].strip()]
                            bound_parent_question = "\n".join(questions[-6:]) or chat_session_parent.get("parent_query")
                        elif selected_upload:
                            bound_parent_question = _upload_history_questions(question_context)
                        if daily_request(request.effective_query) and not single_row_day_lookup(
                            request.effective_query, _rl_df, _rl_fm,
                        ):
                            daily_question = request.effective_query
                        elif chat_session_parent:
                            daily_question = daily_followup(
                                request.effective_query, chat_session_parent.get("parent_query") or "",
                            )
                    row_data_version = fingerprint(_rl_df.to_dict("records")) if cache_scope is not None else None
                    if upload_grounding and full_source and not chat_session_parent and row_data_version is not None:
                        key = result_key(
                            cache_scope, "chat-upload-bound-result",
                            (row_upload_id, row_data_version, _rl_fm, question_context, locale),
                            question=request.effective_query, prompt_version=_UPLOAD_BOUND_RESULT_PROMPT_VERSION,
                            model_version="insights-routing-v1",
                        )
                        bound_cache = await leases.enter_async_context(analysis_result(key))
                        if bound_cache.entry.hit:
                            cached_bound = bound_cache.entry.value
                            if (cached_bound.get("schema") == "upload-bound-result-v6"
                                    and cached_bound.get("digest") == _bound_text_digest(cached_bound.get("text"))):
                                bound = BoundUploadAnswer(cached_bound["text"], computed=True,
                                                          direct=cached_bound["direct"], charts=cached_bound["charts"],
                                                          chart_source_id=cached_bound["chart_source_id"],
                                                          operation=cached_bound.get("operation"))
                                async for event in publish_upload(
                                    bound, source_upload_id, cache_fields=bound_cache.response_fields,
                                    daily=cached_bound["daily"],
                                    blocks=cached_bound.get("blocks"),
                                ):
                                    yield event
                                return

                    if upload_grounding and full_source and product_share:
                        bound_share = bind_upload_product_share(user_question, _rl_df, locale, row_upload_id, _rl_fm)

                    async def _rl_llm(_p: str, _s: str) -> str:
                        async def generate():
                            answer, reason = await text_with_finish_reason(insight_gen._call_llm(_p, _s, max_tokens=700))
                            return {"answer": answer if is_complete_finish_reason(reason) else ""}

                        key = result_key(cache_scope, "chat-row-grounded",
                                         (_p, _s, upload_id, row_data_version),
                                         prompt_version="row-grounded-daily-v2" if daily_question is not None else "row-grounded-v1",
                                         model_version="insights-routing-v1")
                        value = await cached_response(key, generate,
                                                      cacheable=lambda result: bool(_rl_parse(result["answer"] or "")))
                        row_cache_fields.update(cacheHit=value["cacheHit"])
                        if value.get("cacheToken"):
                            row_cache_fields["cacheToken"] = value["cacheToken"]
                        return value["answer"]

                    _rl_out = None
                    if bound_share is None and upload_grounding and full_source and (
                        not chat_session_parent or explicit_grouped_total or selected_rollup
                        or daily_question == request.effective_query
                    ):
                        with measure("execution"):
                            _rl_out, direct_cache_fields = await cached_upload_aggregate(
                                grouped_query, _rl_df, _rl_fm, locale, cache_scope, row_upload_id, row_data_version,
                            )
                        _upload_aggregate_answer = _rl_out is not None
                        if _upload_aggregate_answer:
                            row_cache_fields.update(direct_cache_fields)
                    required_calendar = ((_rl_out.refusal or {}).get("required_calendar")
                                         if _rl_out is not None and upload_grounding else None)
                    if bound_share is None and (_rl_out is None or required_calendar is not None) and daily_question != "":
                        execution_before = stages["execution"]
                        with measure("planning"):
                            planned = await _rl_answer(
                                daily_question or request.effective_query, _rl_df, _rl_names(_rl_fm, _rl_df), _rl_llm,
                                field_meta=_rl_fm,
                                upload_key=(trusted_factory_id, _question_chart_upload_id)
                                if use_legacy_cache and _question_chart_upload_id is not None else None,
                                daily_locale=locale if daily_question is not None else None,
                                execution_timer=lambda: measure("execution"),
                                bind_answer=upload_grounding,
                                previous_question=bound_parent_question,
                                required_calendar=required_calendar,
                            )
                            if _rl_out is None or planned.kind == "computed":
                                _rl_out = planned
                        stages["planning"] -= stages["execution"] - execution_before
                    if daily_question is not None:
                        if _rl_out is None or not (_rl_out.answer or _rl_out.blocks or _rl_out.kind in ("text_listing", "refuse")):
                            _rl_out = daily_refusal(daily_question or request.effective_query, locale)
                        _upload_aggregate_answer = True
                    if _rl_out is not None and _rl_out.kind == "refuse":
                        if upload_grounding:
                            bound = await bind_upload_answer(
                                _rl_out, request.effective_query, locale, partial(_select_upload_facts, insight_gen),
                                timeout=_UPLOAD_LLM_SOFT_TIMEOUT_S,
                            )
                            async for event in publish_upload(
                                bound, daily=_upload_aggregate_answer,
                                blocks=upload_missing_field_blocks(
                                    _rl_out.missing, request.effective_query, _rl_df, _rl_fm, locale,
                                ) if bound.reason == "missing_metric" and full_source else None,
                            ):
                                yield event
                            return
                        refusal_blocks = upload_missing_field_blocks(
                            _rl_out.missing, request.effective_query, _rl_df, _rl_fm, locale,
                        ) if upload_grounding and full_source else None
                        for i in range(0, len(_rl_out.text), 60):
                            yield _sse_event("chunk", _rl_out.text[i:i + 60])
                        yield _sse_event("done", {
                            "success": True,
                            "answer": _rl_out.text,
                            "charts": [],
                            **({"blocks": refusal_blocks} if refusal_blocks else {}),
                            "source": "field_metric_mismatch_refusal",
                            "processingTimeMs": int((time.time() - start_time) * 1000),
                        })
                        return
                    if _rl_out is not None:
                        _rl_answer_blocks = _rl_out.blocks
                        if _rl_out.kind == "text_listing":
                            _rl_text_answer = _rl_out.text
                        elif _rl_out.answer is not None:
                            _rl_text_answer = _rl_out.answer
                            _rl_answer_charts = _rl_out.charts
                        elif _rl_out.kind in ("computed", "uncomputed"):
                            _rl_block = "\n" + _rl_out.text
                            _rl_active = True
                            _rl_result = _rl_out.result
                            no_usable_plan = _rl_out.kind == "uncomputed"
                except _RlTooMany as _rl_big:
                    no_usable_plan = True
                    _rl_block = (
                        "\n## 行级计算未完成\n数据量超过行级计算上限 (" + str(_rl_big) + ")。"
                        "回答规则: 不得指出具体是哪一天/哪一行/哪个产品, 只可引用全量聚合数字, "
                        "并明说本次未能逐行计算。\n"
                    )
                    _rl_active = True
                except Exception as _rl_err:
                    no_usable_plan = True
                    logger.warning(f"[stream] row-level qa failed: {_rl_err}")
                    _rl_block = (
                        "\n## 行级计算未完成\n本次逐行计算失败。回答规则: 不得指出具体是哪一天/"
                        "哪一行/哪个产品, 不得对比率求平均, 并明说本次未能逐行计算。\n"
                    )
                    _rl_active = True

            if selected_rollup and upload_grounding and not full_source and _rl_text_answer is None:
                _rl_text_answer = upload_rollup_refusal(request.effective_query, locale).text
                _upload_aggregate_answer = True
            if daily_question is not None and _rl_text_answer is None:
                _rl_text_answer = daily_refusal(daily_question or request.effective_query, locale).text
                _upload_aggregate_answer = True

            # The generic chart builder takes at most 50 detail rows. On an
            # upload that would produce a chart (and a browser-generated
            # footer) about a sample, even after the full upload was loaded.
            truncated_upload_chart = upload_grounding and (
                len(data) > 50 or (full_source and len(_rl_df) > len(data))
            )
            complete_chart_data = upload_grounding and full_source and len(_rl_df) == len(data)

            if upload_grounding:
                with measure("verification"):
                    if bound_share is not None:
                        bound = bound_share
                    elif full_source:
                        bound = await bind_upload_answer(
                            _rl_out, request.effective_query, locale, partial(_select_upload_facts, insight_gen),
                            timeout=_UPLOAD_LLM_SOFT_TIMEOUT_S,
                            previous_question=bound_parent_question, source_id=source_upload_id,
                            frame=_rl_df, field_meta=_rl_fm, defer_charts=True,
                        )
                    else:
                        bound = unavailable_upload_answer(locale, "no_source")
                async for event in publish_upload(bound, source_upload_id, _rl_out, row_cache_fields,
                                                  daily=_upload_aggregate_answer, result_cache=bound_cache):
                    yield event
                return

            data_summary = financial_metrics = ""
            if _rl_text_answer is None:
                summary_frame = df
                if upload_grounding and not full_source:
                    summary_frame = None
                elif truncated_upload_chart and not complete_chart_data:
                    summary_frame = coerce_numeric_columns(_rl_df.drop(columns=cols_to_drop, errors="ignore"))
                if summary_frame is None:
                    data_summary = "未取得整表统计。按已核验的计算结果回答，勿从样本推算。"
                else:
                    data_summary = insight_gen._prepare_data_summary(
                        summary_frame, field_meta=_rl_fm, include_examples=not truncated_upload_chart)
                    financial_metrics = insight_gen._compute_financial_context(summary_frame)

            sample_column = any(_UPLOAD_SAMPLE_WORD.search(str(column)) for column in _rl_df.columns)

            def clean_answer(text):
                if not upload_grounding:
                    return text
                cleaned = _without_upload_sample_summary(
                    text, query, truncated=truncated_upload_chart, sample_column=sample_column)
                if text.strip() and not cleaned.strip():
                    return _UPLOAD_NO_VERIFIED_SAMPLE[locale]
                return cleaned

            # Bug #19 fix (Apr 17 2026): inject authoritative full-data aggregates
            # so LLM doesn't guess from 200-row sample.
            real_agg_block = ""
            if 'real_aggregates_text' in locals() and real_aggregates_text:
                real_agg_block = f"\n## 全量数据聚合 (权威，基于 DB 全部行计算，优先引用这些数字)\n{real_aggregates_text}\n"

            # Apr 26 2026 v2 conversation memory: prepend parent (q, a_summary) if
            # session lookup hit in Phase 0. Adds ~500 tokens on follow-up turns
            # but lets the LLM resolve "末位是哪个" / "流失主因" without re-deriving
            # context from scratch (which often timed out at 30s in S3 audit).
            session_context_block = ""
            if chat_session_parent:
                try:
                    from smartbi.services.chat_session_service import build_context_block
                    session_context_block = build_context_block(chat_session_parent)
                except Exception as e:
                    logger.warning(f"[chat-session] context block build failed: {e}")

            # Apr 28 2026 (DeepSeek cache optimization): static format rules +
            # answer-shape constraints moved from per-call user prompt to
            # system_role. DeepSeek's prefix-cache only matches IDENTICAL
            # token sequences, so putting these in user prompt (where data
            # varies every call) bypassed cache entirely. Now they're part
            # of the system_role prefix that every call shares — expected
            # cache hit rate ~23% → ~50%, prompt size 4K → 3K tokens, TTFT
            # 5-15s → 3-8s on cache hit.
            _sample_caveat = (
                "，只用于了解字段样貌，禁止据此回答「哪一行/哪一天/哪个产品」" if _rl_active else ""
            )
            summary_scope = "全表统计" if truncated_upload_chart else f"样本{_sample_caveat}"
            prompt = f"""{session_context_block}用户问题：{analysis_ctx}

{field_summary}
{capability_hint}
## 数据概览 ({summary_scope})
{data_summary}
{real_agg_block}{_rl_block}
{financial_metrics}"""

            from smartbi.services.general_analysis_grounding import (
                ANSWER_RULES, group_claim_present, reconcile_free_answer, upload_line_needs_context,
                upload_sentence_needs_context,
            )
            from smartbi.services.llm_guard import SOURCE_ACTION_REC_GUARD_CLAUSE, strip_unsupported_money_claims
            from smartbi.services.question_chart import guard_requested_chart_metrics, plan_question_chart

            system_role = (
                "你是食品企业的数据分析师。精炼回答，引用数字，给可执行建议。Markdown格式。"
                + NUMERIC_GUARD_CLAUSE
                + LABELING_GUARD_CLAUSE
                + (SOURCE_ACTION_REC_GUARD_CLAUSE + ANSWER_RULES if upload_grounding else ACTION_REC_GUARD_CLAUSE)
                + USER_FRIENDLY_TONE_CLAUSE
                # Apr 28 2026: pulled from user prompt → system_role for
                # DeepSeek prefix-cache. These rules are constant across all
                # calls; previously polluted the variable user prompt.
                + (
                    "\n\n## 回答规则 (基于用户提供的'当前数据源'段)\n"
                    "- 用 measures 做统计 (sum/avg/count)\n"
                    "- 按 dimensions 分组对比\n"
                    "- **不要把 measure 字段的数值当作维度名称引用** — 用户问'门店/品类/客户/员工'"
                    "等实体时, 必须从 dimensions 列表中选 dim 字段名作为分组维度, 即使某个 measure"
                    "字段名含'名称/门店/客户'等字符串也不要选 (它的 values 是数字, 不是真实体名). "
                    "优先使用 `_` 前缀的合成 dim 字段 (例如 `_门店或时段`), 它由 ETL 从段落表头"
                    " forward-fill 而来.\n"
                    "- 涉及总量/排名/占比时, 必须引用'全量数据聚合'段的数字, 不要从样本重新计算\n"
                    "- 不要引用非当前字段列表中的字段名 (避免幻觉)\n"
                    "- 若提供了'上一轮对话'段, 优先延续上一轮的实体和数字, 不要重新介绍\n"
                    "- 遵守'数据集能力边界'段, 不属本数据集的字段不要瞎答\n\n"
                    "## 回答格式 (强制 — 3 段落, 总长 ≤ 200 字)\n"
                    "1. **结论** (1 句话, 含数字): 直接回答 user 的问题\n"
                    "2. **关键发现** (1-2 句, 含数字 + 实体): 解释/支持结论\n"
                    + ("3. **行动建议** (用 - 开头): 具体可做。实施期限必须有源表依据。"
                       if upload_grounding else "3. **行动建议** (2 项, 用 - 开头): 具体可做, 含负责人 + 时间; ")
                    + "金额/收益只许引用数据里出现过的数字, "
                    "没有金额或成本列就不写金额, 写 '需要成本数据才能估算金额'\n\n"
                    "避免: 大段铺陈/套话/'建议补充数据'类废话/超过 200 字. "
                    "严格控制字数 — LLM 输出每多 100 字, 用户多等 3 秒."
                )
            )

            # v4 B2-B (Apr 26 2026): LLM-answer cache lookup BEFORE the LLM
            # call. Skip when v2 conv memory has parent context (different turn
            # → different expected answer). Cache key = (factory_id +
            # normalized_q + upload_id), TTL 24h. ~80% of follow-ups go through
            # LLM costing 10-12s; cache hit returns in 200ms.
            _llm_cache_hit = None
            if (use_legacy_cache and request.allow_tenant_data_fallback
                    and _rl_text_answer is None
                    and not _rl_active  # 行级计算过的问题不读旧缓存 (旧答案可能是样本猜的)
                    and not chat_session_parent and _session_factory_id
                    and request.effective_query):
                try:
                    from smartbi.services.llm_answer_cache import LlmAnswerCache
                    from smartbi.services.query_normalizer import normalize_for_match
                    from smartbi.config import get_pg_pool as _get_pool_lac
                    _normalized_q = normalize_for_match(request.effective_query)
                    _lac_pool = await _get_pool_lac()
                    if _lac_pool is not None:
                        _lac_svc = LlmAnswerCache(_lac_pool)
                        _llm_cache_hit = await _cached_upload_answer(
                            _lac_svc, _session_factory_id, _normalized_q, upload_id,
                            allow_upload_read=allow_upload_read, upload_grounding=upload_grounding,
                            product_share=product_share,
                        )
                        if _llm_cache_hit:
                            logger.info(
                                f"[llm-cache] HIT factory={_session_factory_id} "
                                f"q='{_normalized_q[:30]}' hits={_llm_cache_hit['hit_count']}"
                            )
                except Exception as _lac_err:
                    logger.warning(f"[llm-cache] lookup failed (non-fatal): {_lac_err}")

            if _rl_text_answer is not None or _llm_cache_hit:
                if _rl_text_answer is not None:
                    _ready_text = _rl_text_answer
                    _ready_meta = {
                        "source": "upload_daily_rollup" if _upload_aggregate_answer else "row_level_text",
                        "charts": [with_ask_chart_title_fit(chart) for chart in _rl_answer_charts], **row_cache_fields,
                    }
                else:
                    yield _sse_event("status", "正在读取近期分析结果...")
                    _ready_text = clean_answer(_llm_cache_hit["answer_text"])
                    _ready_meta = {
                        "source": "llm_answer_cache",
                        "charts": _verified_upload_charts(_llm_cache_hit.get("charts", []), truncated_upload_chart),
                        "warning": _llm_cache_hit.get("warning"),
                        "cache_hit_count": _llm_cache_hit["hit_count"],
                    }
                ready_payload = {
                    "success": True,
                    "answer": _ready_text,
                    **({"blocks": _rl_answer_blocks} if _rl_answer_blocks else {}),
                    **_ready_meta,
                    "processingTimeMs": int((time.time() - start_time) * 1000),
                }
                native_foreign_answer = _upload_aggregate_answer and locale != DEFAULT_AI_LOCALE
                if _session_can_persist and turn:
                    stage_turn(request.effective_query or "", None, source_upload_id)
                if native_foreign_answer:
                    yield _sse_event("verified-upload-chunk", _ready_text)
                else:
                    _chunk_size = 80
                    for i in range(0, len(_ready_text), _chunk_size):
                        yield _sse_event("chunk", _ready_text[i:i + _chunk_size])
                    if _ready_meta["charts"]:
                        yield _sse_event("charts", _ready_meta["charts"])
                    yield _sse_event("done", ready_payload)
                # 直接作答或命中缓存时也保留下一轮需要的会话上下文。
                if _session_can_persist and not turn:
                    try:
                        from smartbi.services.chat_session_service import ChatSessionService
                        from smartbi.api.materialized_analytics import _spawn_bg
                        _session_pool = await get_pg_pool()
                        if _session_pool is not None:
                            _spawn_bg(ChatSessionService(_session_pool).upsert(
                                session_id=request.session_id,
                                factory_id=_session_factory_id,
                                parent_query=request.effective_query or "",
                                parent_answer_summary=_ready_text,
                                parent_template_code=None,
                                parent_upload_id=source_upload_id,
                                user_id=_session_user_id,  # H2 binding
                            ))
                    except Exception as _e:
                        logger.warning(f"[chat-session] ready-answer writeback failed: {_e}")
                if native_foreign_answer:
                    yield _sse_event("verified-upload-answer", ready_payload)
                return

            # ── Stream LLM response ──
            # v5 fix (Apr 26 2026): rollback P1-enhanced wait_for(__anext__())
            # pattern which broke stream consumption (v5 verification: 86%
            # empty answers — wait_for somehow consumes chunks but they don't
            # propagate). Back to traditional `async for chunk in stream`.
            # Soft 25s cut-off uses elapsed check between chunks (only fires
            # when LLM produces something then stalls). Pure silent (0-chunk)
            # case is caught by post-loop safety net below.
            key = result_key(cache_scope, "chat-general-sse",
                             (data, prompt, system_role, upload_id,
                              *(("upload-grounding-v8",) if upload_grounding else ()),
                              trusted_session_user_id if chat_session_parent else None,
                              *(("upload-language-v6",) if upload_grounding and locale != DEFAULT_AI_LOCALE else ()),
                              *((PRODUCT_SHARE_CACHE_VERSION,) if product_share else ())),
                             prompt_version="chat-general-sse-v4" if upload_grounding else "chat-general-sse-v2",
                             model_version="insights-routing-v1",
                             question=request.effective_query)
            cached = await leases.enter_async_context(analysis_result(key))
            if cached.entry.hit:
                hit = cached.entry.value
                if upload_grounding:
                    hit = {**hit, "answer": clean_answer(hit["answer"]),
                           "charts": _verified_upload_charts(hit.get("charts", []), truncated_upload_chart)}
                if _session_can_persist and turn and not (upload_grounding and no_usable_plan):
                    stage_turn(request.effective_query, None, source_upload_id)
                elif not turn:
                    _v2_writeback_bg(request.session_id, trusted_factory_id, trusted_session_user_id,
                                     query=request.effective_query, answer=hit["answer"], upload_id=source_upload_id)
                if upload_grounding and locale == DEFAULT_AI_LOCALE:
                    for sentence in _upload_answer_sentences(hit["answer"]):
                        yield _sse_event("chunk", sentence)
                else:
                    yield _sse_event("chunk", hit["answer"])
                if hit.get("charts") and (locale == DEFAULT_AI_LOCALE or not upload_grounding):
                    yield _sse_event("charts", hit["charts"])
                event = "verified-upload-answer" if upload_grounding and locale != DEFAULT_AI_LOCALE else "done"
                yield _sse_event(event, {**hit, **cached.response_fields,
                                          **reason_fields("no_usable_plan" if upload_grounding and no_usable_plan else None),
                                          "processingTimeMs": int((time.time() - start_time) * 1000)})
                return

            full_text = ""
            _llm_start = time.perf_counter()
            soft_timeout = _UPLOAD_LLM_SOFT_TIMEOUT_S if upload_grounding else 25.0
            upload_deadline = asyncio.get_running_loop().time() + soft_timeout if upload_grounding else None
            _llm_truncated = False
            generation_reason = None
            completion = StreamCompletion()
            _silent_timeout = False
            answer_names = business_names(data)
            foreign_upload = upload_grounding and locale != DEFAULT_AI_LOCALE
            chinese_stream = (
                _ChineseAnswerStream(answer_names) if locale == DEFAULT_AI_LOCALE and not upload_grounding else None
            )
            # Chart reconciliation can replace the entire answer, and total
            # reconciliation needs to know which totals the model omitted.
            live_sentences = (upload_grounding and full_source
                              and not (_rl_result and _rl_result.asks_total)
                              and not plan_question_chart(query, df))
            verified_chunk_event = "verified-upload-chunk" if foreign_upload else "chunk"
            streamed = ""
            checked_through = 0
            money_support = prompt[len(session_context_block):] if session_context_block else prompt
            aggregates_for_guard = agg_lines if "agg_lines" in locals() else None
            if locale != DEFAULT_AI_LOCALE:
                system_role = output_prompt(system_role, locale)

            def verified_upload_fallback(reason):
                if locale == DEFAULT_AI_LOCALE or not upload_grounding:
                    raise AnswerLanguageError
                if reason == "language_mismatch":
                    notice = MESSAGES[locale]["unavailable"]
                    return _sse_event("verified-upload-answer", {
                        "success": True, "answer": f"{streamed}\n\n{notice}" if streamed else notice,
                        "incomplete": True, "charts": [],
                        **reason_fields(reason),
                        "processingTimeMs": int((time.time() - start_time) * 1000),
                    })
                if not full_source:
                    raise AnswerLanguageError
                requested = explicitly_requested_metrics(query, _rl_df.columns)
                named = {field for field in _rl_df.columns if str(field).casefold() in query.casefold()}
                available = [field["original_name"] for field in _rl_fm or []
                             if field.get("is_measure") and field["original_name"] in df
                             and field["original_name"] in _rl_df]
                fields = [field for field in available if field in (requested | named)]
                if not fields and len(available) == 1:
                    fields = available
                summary = verified_source_summary(locale, _rl_df, fields[:4])
                return _sse_event("verified-upload-answer", {
                    "success": True, "answer": f"{streamed}\n\n{summary}" if streamed else summary,
                    "incomplete": True, "charts": [], "source": "verified_upload_summary",
                    **reason_fields(reason),
                    "processingTimeMs": int((time.time() - start_time) * 1000),
                })

            if upload_grounding:
                yield _sse_event("status", _UPLOAD_VERIFICATION_PROGRESS[locale])

            # Apr 28 2026: max_tokens 400 → 380. Initial reduction to 320
            # truncated real answers mid-sentence (verified prod test cut
            # at "(约 **170"). p95 of well-formed 3-段 answer is ~340 tokens
            # for CJK with action items + numbers. 380 gives 40-token buffer
            # while still capping rambling models at ~50% of prior 800-token
            # ceiling.
            model_chunks = insight_gen._call_llm_stream_text(
                prompt, system_role, max_tokens=650 if upload_grounding and locale != DEFAULT_AI_LOCALE else 380,
                temperature=0.2, completion=completion,
            )
            if upload_grounding or chinese_stream is not None:
                leases.push_async_callback(model_chunks.aclose)
            while True:
                deadline = None
                upstream_timeout = False
                try:
                    with measure("generation"):
                        if upload_deadline is None:
                            chunk = await anext(model_chunks)
                        else:
                            deadline = asyncio.timeout_at(upload_deadline)
                            async with deadline:
                                chunk = await anext(model_chunks)
                except StopAsyncIteration:
                    break
                except TimeoutError:
                    if upload_deadline is None and chinese_stream is None:
                        raise
                    upstream_timeout = deadline is None or not deadline.expired()
                    chunk = None
                if await http_request.is_disconnected():
                    logger.info("[stream] Client disconnected, stopping")
                    return
                _elapsed = time.perf_counter() - _llm_start
                if chunk is None or (_elapsed > soft_timeout and (upload_grounding or full_text)):
                    _llm_truncated = True
                    generation_reason = "provider_incomplete" if upstream_timeout else "deadline_exceeded"
                    try:
                        from smartbi.services.smartbi_metrics import LLM_SOFT_TIMEOUT
                        if not upstream_timeout:
                            LLM_SOFT_TIMEOUT.labels(
                                silent='true' if not full_text else 'false',
                                has_parent_ctx='true' if chat_session_parent else 'false',
                            ).inc()
                    except Exception:
                        pass
                    if not upstream_timeout:
                        logger.warning("[stream] LLM soft deadline reached (%.1fs)", _elapsed)
                    break
                full_text += chunk
                if chinese_stream is not None:
                    try:
                        for boundary in chinese_stream.advance(full_text):
                            prefix, _ = strip_unsupported_money_claims(full_text[:boundary], money_support)
                            if prefix.startswith(streamed) and prefix != streamed:
                                yield _sse_event("chunk", prefix[len(streamed):])
                                streamed = prefix
                    except AnswerLanguageError:
                        for event in _incomplete_chinese_answer(
                            streamed, _CHINESE_ANSWER_UNAVAILABLE, reason_fields("language_mismatch"),
                        ):
                            yield event
                        return
                elif not upload_grounding:
                    yield _sse_event("chunk", chunk)
                elif live_sentences:
                    closed, newline, open_line = full_text.rpartition("\n")
                    stable_parts = [closed, newline]
                    if not upload_line_needs_context(open_line):
                        sentences = _upload_answer_sentences(open_line)
                        # Ordinary Chinese prose can close at a full stop
                        # during a provider pause. Numeric claims still need
                        # their existing lookahead and reconciliation.
                        if not (open_line.endswith("。") and not re.search(r"\d", open_line)):
                            sentences = sentences[:-1]
                        for sentence in sentences:
                            if upload_sentence_needs_context(sentence):
                                break
                            stable_parts.append(sentence)
                    prefix = "".join(stable_parts)
                    boundary = len(prefix)
                    if boundary <= checked_through:
                        continue
                    checked_through = boundary
                    # Tables and grouped claims share an audit across their rows.
                    if group_claim_present(prefix) or re.search(r"(?m)^[ \t]*\|", prefix):
                        continue
                    verification_started = time.perf_counter()
                    try:
                        from smartbi.services.row_level_qa import strip_code_separators

                        prefix, _ = strip_code_separators(prefix, _rl_result)
                        checked, _ = reconcile_free_answer(
                            prefix, _rl_df, locale, query=query, result=_rl_result, full_source=True,
                            include_notes=False, field_meta=_rl_fm,
                        )
                        if upload_grounding:
                            checked = _without_upload_sample_summary(
                                checked, query, truncated=truncated_upload_chart, sample_column=sample_column)
                        checked, _ = strip_unsupported_money_claims(checked, money_support)
                        if foreign_upload:
                            checked = plain_model_answer(checked)
                        checked = checked.rstrip()
                        if checked.startswith(streamed) and not detect_numeric_hallucination(checked, aggregates_for_guard):
                            for sentence in _upload_answer_sentences(checked[len(streamed):]):
                                if not sentence:
                                    continue
                                if foreign_upload:
                                    require_language(sentence, locale, names=answer_names)
                                else:
                                    prose = _chinese_prose(sentence, answer_names)
                                    if _has_foreign_sentence(prose):
                                        for event in _incomplete_chinese_answer(
                                            streamed, _CHINESE_ANSWER_UNAVAILABLE, reason_fields("language_mismatch"),
                                        ):
                                            yield event
                                        return
                                    if not _contains_chinese(prose):
                                        break
                                streamed += sentence
                                yield _sse_event(verified_chunk_event, sentence)
                    except AnswerLanguageError:
                        # Wait for the full language check if a fragment is too
                        # short or cannot be classified in isolation.
                        pass
                    except Exception:
                        logger.warning("[general-analysis-stream] deferred upload sentence verification", exc_info=True)
                        live_sentences = False
                    finally:
                        stages["verification"] += time.perf_counter() - verification_started

            if locale != DEFAULT_AI_LOCALE:
                if _llm_truncated or not completion.completed or not full_text.strip():
                    yield verified_upload_fallback(generation_reason or "provider_incomplete")
                    return
                try:
                    with measure("verification"):
                        preview = plain_model_answer(full_text) if upload_grounding else full_text
                        require_language(preview, locale, names=answer_names)
                except AnswerLanguageError:
                    yield verified_upload_fallback("language_mismatch")
                    return
            elif upload_grounding and (_llm_truncated or not completion.completed or not full_text.strip()):
                notice = ("\n\n" if streamed else "") + "本次未能生成完整答复。请缩小日期范围或明确要核对的指标后重试。"
                yield _sse_event("chunk", notice)
                yield _sse_event("done", {
                    **_upload_grounding_fallback(streamed + notice, incomplete=True),
                    **reason_fields(generation_reason or "provider_incomplete"),
                })
                return
            if chinese_stream is not None and (_llm_truncated or not completion.completed):
                # Only the text already checked at a sentence boundary is safe to keep.
                full_text = streamed
            if locale == DEFAULT_AI_LOCALE and full_text.strip():
                try:
                    with measure("verification"):
                        _require_chinese_model_answer(full_text, answer_names)
                except AnswerLanguageError:
                    for event in _incomplete_chinese_answer(
                        streamed, _CHINESE_ANSWER_UNAVAILABLE, reason_fields("language_mismatch"),
                    ):
                        yield event
                    return

            # v5 safety net (Apr 26 2026): detect silent 0-chunk LLM completion
            # — happens when call_chain_stream silently returns due to all
            # providers exhausting their CB threshold mid-iteration without
            # raising. v5 verification showed 230+ queries hitting this path.
            # Force truncated state so cache fallback / silent-msg branch fires.
            if not _llm_truncated and not full_text:
                _llm_truncated = True
                _silent_timeout = True
                generation_reason = "provider_incomplete"
                logger.warning("[stream] LLM produced no answer")

            provider_incomplete = not completion.completed and not _llm_truncated
            if provider_incomplete:
                _llm_truncated = True
                generation_reason = "provider_incomplete"
                note = "\n\n" + _INCOMPLETE_ANALYSIS_NOTICE
                full_text += note
                if chinese_stream is None:
                    yield _sse_event("chunk", note)

            if _llm_truncated and not provider_incomplete:
                # G2 (Apr 26 2026): try LLM-answer cache fallback BEFORE
                # serving the timeout message. If the same query has a cached
                # answer from a prior successful run, replace the truncated/
                # empty text with the cached answer + note. Avoids forcing
                # users to re-ask (which doubles LLM cost).
                _cache_fallback = None
                if (use_legacy_cache and request.allow_tenant_data_fallback
                        and _session_factory_id and request.effective_query
                        and not chat_session_parent and not (chinese_stream is not None and streamed)):
                    try:
                        from smartbi.services.llm_answer_cache import LlmAnswerCache as _LAC_FB
                        from smartbi.services.query_normalizer import normalize_for_match
                        _fb_pool = await get_pg_pool()
                        if _fb_pool is not None:
                            _norm_q_fb = normalize_for_match(request.effective_query)
                            _cache_fallback = await _cached_upload_answer(
                                _LAC_FB(_fb_pool), _session_factory_id, _norm_q_fb, upload_id,
                                allow_upload_read=allow_upload_read, upload_grounding=upload_grounding,
                                product_share=product_share,
                            )
                    except Exception as _fb_err:
                        logger.warning(f"[stream] cache fallback lookup failed: {_fb_err}")

                if _cache_fallback:
                    # Use cached answer instead of timeout message.
                    _fb_text = clean_answer(_cache_fallback["answer_text"])
                    _fb_note = (
                        "\n\n*(本次 AI 未生成答复，已显示 24 小时内对相同问题的历史回答。请重试。)*"
                        if _silent_timeout else
                        "\n\n*(本次 AI 思考超时, 已显示 24 小时内对相同问题的历史回答. "
                        "如需最新分析请稍后重试或换种问法.)*"
                    )
                    full_text = _fb_text + _fb_note
                    # FE may have already received a partial chunk — emit a
                    # banner first to indicate the swap, then the cached text.
                    if chinese_stream is None:
                        yield _sse_event("chunk", "\n\n---\n\n")  # visual separator
                        yield _sse_event("chunk", _fb_text)
                        yield _sse_event("chunk", _fb_note)
                    logger.info(
                        f"[stream] truncated LLM → cache fallback served "
                        f"(cached_hits={_cache_fallback['hit_count']})"
                    )
                    if _cache_fallback.get("charts"):
                        charts_to_inject = _cache_fallback["charts"]
                    else:
                        charts_to_inject = None
                    # Override charts later in the flow with cached charts.
                    if charts_to_inject:
                        # Stash for use after chart-build block.
                        _cached_charts_override = charts_to_inject
                elif _silent_timeout:
                    # LLM produced 0 chars and no cache fallback — actionable msg.
                    _silent_msg = _INCOMPLETE_ANALYSIS_NOTICE
                    full_text = _silent_msg
                    if chinese_stream is None:
                        yield _sse_event("chunk", _silent_msg)
                else:
                    # Have partial answer — append truncation note.
                    _trunc_note = "\n\n*(分析超过 25 秒已截断, 可重问获取完整回答)*"
                    full_text += _trunc_note
                    if chinese_stream is None:
                        yield _sse_event("chunk", _trunc_note)

            charts = _build_stream_charts(
                query, df, data, _rl_fm, upload_grounding=upload_grounding, locale=locale,
                truncated_upload_chart=truncated_upload_chart, complete_chart_data=complete_chart_data,
                top5_by_dim=locals().get("top5_by_dim"), primary_measure=locals().get("primary_measure"),
                measures=locals().get("measures"),
            )

            # G2: if cache fallback was served above, prefer cached charts
            # over freshly built ones (the cached ones matched the cached
            # answer text).
            if '_cached_charts_override' in locals() and _cached_charts_override:
                charts = _verified_upload_charts(_cached_charts_override, truncated_upload_chart)

            # 问题 51: 问题点名了维度/指标时, 用全量数据现算那一张图, 换掉
            # 「Top 5 省份」/前 50 行抽样饼图这类和问题对不上的图。
            full_text = clean_answer(full_text)
            original_answer = full_text
            verification_started = time.perf_counter()
            missing_chart = grounding_failed = False
            try:
                if explicit_grouped_total:
                    # The verified rollup returns before this path. Never substitute
                    # a row sample if the requested grouping could not be calculated.
                    charts = []
                elif _question_chart_upload_id is not None:
                    charts = await _prefer_question_chart_for_upload(
                        query, df, charts, _question_chart_upload_id, trusted_factory_id,
                        upload_grounding=upload_grounding, locale=locale,
                    )
                else:
                    charts = _prefer_question_chart(query, df, charts, upload_grounding=upload_grounding, locale=locale)
                if upload_grounding:
                    charts, missing_chart = guard_requested_chart_metrics(query, charts)
            except Exception:
                logger.warning("[general-analysis-stream] upload chart verification failed", exc_info=True)
                charts, grounding_failed = [], True

            # 问题 51: 文字结论必须和图同源。图表口径可能改写结论，因此这类问题先完成核对。
            full_text, _answer_corrected = _reconcile_answer_with_question_chart(full_text, charts)
            formatted_share = next((chart["question_chart"]["display_answer"] for chart in charts
                                    if chart.get("question_chart", {}).get("display_answer")), None)
            if formatted_share and locale != DEFAULT_AI_LOCALE:
                answer_names.update(point["name"] for point in charts[0]["option"]["series"][0]["data"])

            # 味美 11-19 复测: 「全月一共多少卷」答成最大品类的 52 (总数 133)。提示词里已写明合计, 小模型
            # 仍会答错, 所以最终回答里没有代码算的合计就换掉那一句 (done.answer + answer_corrected)。
            try:
                from smartbi.services.row_level_qa import reconcile_answer_with_totals
                full_text, _total_fixed = reconcile_answer_with_totals(full_text, _rl_result, locale=locale)
                if _total_fixed:
                    logger.warning("[row-level-qa] LLM answer missed the computed total; replaced by code total")
                    _answer_corrected = True
                    if locale != DEFAULT_AI_LOCALE:
                        answer_names.update(_rl_result.totals)
            except Exception as _tot_err:
                logger.warning(f"[row-level-qa] total reconcile failed (keep answer): {_tot_err}")

            # 味美 11-19 复测: 产品编码被写成 22,002 / 260,403。编码/批号是标识不是数量, 回答里改回原样。
            try:
                from smartbi.services.row_level_qa import strip_code_separators
                full_text, _code_fixed = strip_code_separators(full_text, _rl_result)
                if _code_fixed:
                    _answer_corrected = True
            except Exception as _code_err:
                logger.warning(f"[row-level-qa] code separator strip failed (keep answer): {_code_err}")

            if upload_grounding and not grounding_failed:
                try:
                    full_text, grounded = reconcile_free_answer(
                        full_text, _rl_df, locale, query=query, result=_rl_result, missing_chart=missing_chart,
                        full_source=full_source, field_meta=_rl_fm,
                    )
                    _answer_corrected = _answer_corrected or grounded
                except Exception:
                    logger.warning("[general-analysis-stream] upload answer verification failed",
                                   exc_info=True)
                    charts, grounding_failed = [], True
            stages["verification"] += time.perf_counter() - verification_started
            if grounding_failed:
                if upload_grounding:
                    if foreign_upload:
                        yield verified_upload_fallback("verification_failed")
                    else:
                        notice = unavailable_upload_answer(locale, "verification_failed").text
                        for event in _incomplete_chinese_answer(streamed, notice, reason_fields("verification_failed")):
                            yield event
                    return
                yield _sse_event("done", {
                    **_upload_grounding_fallback(original_answer, _llm_truncated or bool(streamed)),
                    **cached.response_fields,
                    **reason_fields(generation_reason),
                    "processingTimeMs": int((time.time() - start_time) * 1000),
                })
                return

            if charts and not upload_grounding and chinese_stream is None:
                yield _sse_event("charts", charts)

            # Phase 1 (Apr 23 2026): fire-and-forget log of this LLM fallback.
            # Captured agg_meta mirrors what went into the LLM prompt so Phase 2
            # clustering can re-run the same slice later. Logging must not block
            # the user's answer — 2s soft timeout, exception swallowed.
            _log_id = None
            try:
                from smartbi.services.llm_fallback_logger import (
                    LlmFallbackLogPayload, log_fallback,
                )
                from smartbi.config import get_pg_pool as _get_pg_pool_log

                _log_pool = await _get_pg_pool_log()
                _history = None
                if question_context:
                    _h = question_context.get("history")
                    if isinstance(_h, list):
                        _history = _h
                _factory_for_log = trusted_factory_id
                _upload_for_log = None
                try:
                    if request.sheet_id:
                        _upload_for_log = int(request.sheet_id)
                except (ValueError, TypeError):
                    pass
                _log_payload = LlmFallbackLogPayload(
                    query=request.effective_query,
                    factory_id=_factory_for_log,
                    upload_id=_upload_for_log,
                    answer=full_text,
                    agg_meta={
                        "agg_lines_count": len(agg_lines) if "agg_lines" in locals() else 0,
                        "primary_measure": primary_measure if "primary_measure" in locals() else None,
                        "has_history": bool(_history),
                    },
                    history=_history,
                    total_wall_ms=int((time.time() - start_time) * 1000),
                    llm_wall_ms=int((time.time() - start_time) * 1000),
                )
                # Anchor task in materialized_analytics._PENDING_BG_TASKS to
                # survive function return. Python's event loop only keeps weak
                # refs to tasks — without this, the task can be GC'd mid-write
                # after the 2s wait_for timeout. Same bug class as Apr 23 2026
                # reclassify warm.
                from smartbi.api.materialized_analytics import _spawn_bg
                _log_task = _spawn_bg(log_fallback(_log_pool, _log_payload))
                try:
                    _log_id = await asyncio.wait_for(asyncio.shield(_log_task), timeout=2.0)
                except Exception:
                    _log_id = None
            except Exception as log_err:
                # WARNING (not DEBUG) because this fires when DashScope or DB
                # is down — we want these in monitoring, not silent.
                logger.warning(f"[stream] fallback log skipped: {log_err}")

            # P2 guardrail: flag numeric hallucinations that slipped past the
            # prompt constraint. E.g., qhj_prod upload 4169 previously got
            # "Top 5 合计 3.4 亿元" on a 36M dataset. We can't unspeak the
            # streamed text, but we can carry a warning in the done payload
            # so FE can surface it and ops sees it in the log.
            verification_started = time.perf_counter()
            _guard_warning = None
            try:
                _guard_warning = detect_numeric_hallucination(full_text, aggregates_for_guard)
                if _guard_warning:
                    logger.warning(f"[stream] {_guard_warning}")
            except Exception as guard_err:
                logger.warning(f"[stream] numeric guard check failed: {guard_err}")
                if locale != DEFAULT_AI_LOCALE:
                    raise AnswerLanguageError from guard_err

            # A9: 建议里的金额必须在 LLM 拿到的数据里找得到, 否则改写 (答案已流出, 靠 done 覆盖)。
            _answer_replaced = False
            try:
                _clean_text, _removed_claims = strip_unsupported_money_claims(full_text, money_support)
                if _removed_claims:
                    logger.warning(f"[stream] unsupported money claims rewritten: {_removed_claims}")
                    full_text = _clean_text
                    _answer_replaced = True
            except Exception as _mc_err:
                logger.warning(f"[stream] money-claim check failed (non-fatal): {_mc_err}")
                if locale != DEFAULT_AI_LOCALE:
                    raise AnswerLanguageError from _mc_err

            # A translated stream only publishes verified text, including to the
            # conversation history and training-sample sink.
            if locale != DEFAULT_AI_LOCALE and upload_grounding:
                try:
                    if _guard_warning:
                        raise AnswerLanguageError
                    if full_text != formatted_share:
                        full_text = await localize_answer(
                            plain_model_answer(full_text), locale, cache_scope, insight_gen._call_llm_stream_text,
                            names=answer_names,
                        )
                except AnswerLanguageError:
                    stages["verification"] += time.perf_counter() - verification_started
                    yield verified_upload_fallback("verification_failed")
                    return
            if locale != DEFAULT_AI_LOCALE:
                if _guard_warning:
                    raise AnswerLanguageError
                require_language(full_text, locale, names=answer_names)
            stages["verification"] += time.perf_counter() - verification_started

            if (upload_grounding or chinese_stream is not None) and not full_text.startswith(streamed):
                if foreign_upload:
                    yield verified_upload_fallback("verification_failed")
                    return
                notice = "未能核实完整答复。请缩小日期范围或明确要核对的指标后重试。"
                for event in _incomplete_chinese_answer(streamed, notice, reason_fields("verification_failed")):
                    yield event
                return

            if upload_grounding:
                for sentence in _upload_answer_sentences(full_text[len(streamed):]):
                    if sentence:
                        yield _sse_event(verified_chunk_event, sentence)
                if charts and not foreign_upload:
                    yield _sse_event("charts", charts)
            elif chinese_stream is not None:
                if full_text != streamed:
                    yield _sse_event("chunk", full_text[len(streamed):])
                if charts:
                    yield _sse_event("charts", charts)

            # v4 B2-B (Apr 26 2026): write LLM answer to cache BEFORE done
            # event — async generator gets cancelled by client right after
            # yield done, so any code after yield never runs. _spawn_bg
            # schedules background task which keeps running after this
            # generator closes (anchored in _PENDING_BG_TASKS).
            if (use_legacy_cache and allow_upload_read and request.allow_tenant_data_fallback
                    and not chat_session_parent and _session_factory_id
                    and full_text and completion.completed and not _llm_truncated):
                try:
                    from smartbi.services.llm_answer_cache import LlmAnswerCache as _LAC
                    from smartbi.services.query_normalizer import normalize_for_match
                    from smartbi.api.materialized_analytics import _spawn_bg as _spawn_lac
                    _lac_w_pool = await get_pg_pool()
                    if _lac_w_pool is not None:
                        _normalized_q_w = normalize_for_match(request.effective_query or "")
                        _spawn_lac(_LAC(_lac_w_pool).set(
                            factory_id=_session_factory_id,
                            normalized_q=_normalized_q_w,
                            upload_id=upload_id,
                            answer_text=full_text,
                            charts=charts,
                            warning=_guard_warning,
                            upload_grounding=upload_grounding,
                            product_share=product_share,
                        ))
                except Exception as _lac_w_err:
                    logger.warning(f"[llm-cache] writeback failed (non-fatal): {_lac_w_err}")

            # Apr 26 2026 v2 conversation memory: write back parent context
            # BEFORE done event for the same reason as cache write above.
            if _session_can_persist and turn and completion.completed and not _llm_truncated:
                stage_turn(request.effective_query or "", None, source_upload_id)
            elif _session_can_persist and not turn and full_text and not _llm_truncated:
                try:
                    from smartbi.services.chat_session_service import ChatSessionService
                    from smartbi.config import get_pg_pool as _get_pool_writeback
                    from smartbi.api.materialized_analytics import _spawn_bg
                    _wb_pool = await _get_pool_writeback()
                    if _wb_pool is not None:
                        _wb_svc = ChatSessionService(_wb_pool)
                        _spawn_bg(_wb_svc.upsert(
                            session_id=request.session_id,
                            factory_id=_session_factory_id,
                            parent_query=request.effective_query or "",
                            parent_answer_summary=full_text,
                            parent_template_code=None,  # LLM path, no template
                            parent_upload_id=source_upload_id,
                            user_id=_session_user_id,  # H2 binding
                        ))
                except Exception as e:
                    logger.warning(f"[chat-session] writeback (LLM path) failed: {e}")

            # Distillation capture (training corpus): freshly-streamed LLM
            # answer on the with-data main path. Gated by the SAME condition the
            # LLM-answer-cache writeback uses above (full_text and not
            # _llm_truncated) so we ONLY record a genuine complete fresh teacher
            # pair. This excludes every degraded answer: silent-timeout, soft-
            # timeout truncation, and the cache-fallback swap all set
            # _llm_truncated=True. Cache-serve branches (gold-ops /
            # materialized_cache / llm_answer_cache / capability_short_circuit)
            # return earlier and never reach here. Fire-and-forget — the helper
            # swallows all exceptions and never delays the stream.
            if full_text and completion.completed and not _llm_truncated:
                await _capture_qa_distillation(
                    request.effective_query, full_text, http_request
                )

            # Done event MUST be yielded last — async generator gets cancelled
            # by client immediately after the done payload arrives, so any
            # write-back code after this point would never run. Cache writes
            # + chat-session upsert above use _spawn_bg to schedule background
            # tasks anchored in _PENDING_BG_TASKS, so they survive generator
            # cancellation.
            final = {
                "success": True,
                "answer": full_text,
                "answer_corrected": _answer_corrected,
                "charts": charts,
                "log_id": _log_id,
                "warning": _guard_warning,
                "answer_replaced": _answer_replaced,
                **({"incomplete": True} if _llm_truncated else {}),
            }
            if full_text.strip() and completion.completed and not _llm_truncated and not _guard_warning:
                await cached.store({key: value for key, value in final.items() if key != "log_id"})
            event = "verified-upload-answer" if foreign_upload else "done"
            yield _sse_event(event, {**final, **cached.response_fields,
                                     **reason_fields(generation_reason or (
                                         "no_usable_plan" if upload_grounding and no_usable_plan else None
                                     )),
                                     "processingTimeMs": int((time.time() - start_time) * 1000)})

        except Exception as e:
            logger.error(f"[stream] General analysis stream failed: {e}", exc_info=True)
            yield _sse_event("error", _stream_failure_message(e))

    return _analysis_stream_response(http_request, _analysis_events_with_cleanup(analysis_events),
                                     business_names(request.data),
                                     prelocalized=production_synthesis, on_done=remember_displayed_turn if turn else None,
                                     close_on_disconnect=selected_upload)


async def _observe_done(events, on_done):
    async with aclosing(events):
        async for event in events:
            if event.startswith("event: done\n"):
                await on_done(_json.loads(event.split("\n", 2)[1].removeprefix("data: ")))
            yield event


class _ClosingAnalysisStream(StreamingResponse):
    async def stream_response(self, send):
        try:
            await super().stream_response(send)
        finally:
            # A disconnect may cancel the send while the generator is suspended at a yield.
            with CancelScope(shield=True):
                await self.body_iterator.aclose()


def _analysis_stream_response(http_request, events, names=(), *, prelocalized=False, on_done=None,
                              close_on_disconnect=False):
    locale = request_ai_locale(http_request)
    if locale != DEFAULT_AI_LOCALE and not prelocalized:
        events = _localized_chat_events(events, locale, _analysis_stream_scope(http_request), names)
    if on_done is not None:
        events = _observe_done(events, on_done)
    response_type = _ClosingAnalysisStream if close_on_disconnect else StreamingResponse
    return response_type(
        events,
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
            "Content-Encoding": "identity",  # Bypass GZip middleware buffering
            CONTENT_LANGUAGE: locale,
        }
    )


def _upload_grounding_fallback(answer: str, incomplete: bool) -> dict:
    return {
        "success": True,
        "answer": answer,
        "charts": [],
        "answer_corrected": False,
        "answer_replaced": False,
        "warning": None,
        "log_id": None,
        **({"incomplete": True} if incomplete else {}),
    }


def _sse_event(event: str, data) -> str:
    """Format a single SSE event. JSON-encodes data for consistent frontend parsing."""
    payload = _json.dumps(data, ensure_ascii=False, default=str)
    return f"event: {event}\ndata: {payload}\n\n"


def _upload_answer_sentences(text: str) -> list[str]:
    # Split after sentence punctuation while keeping decimal points and Markdown
    # line breaks intact. The last piece may still be a partial model sentence.
    return re.split(r"(?<=[。！？!?])(?![。！？!?」”）》】]|$)|(?<=\.)(?=\s)", text)


_ANSWER_WORDS = re.compile(r"[^\W\d_]+")
_ANSWER_SENTENCE_END = re.compile(r"""(?:[。！？!?]+|(?<!\d)\.(?!\w)|\.(?=\s))[」”）》】"')\]*]*""")
_ANSWER_LABEL_VALUE = re.compile(r"[:：]\s*[+−-]?\d[\d.,]*(?:\s*[%\w]+)?[。.]?$")


def _chinese_prose(text: str, names) -> str:
    for name in sorted(names, key=len, reverse=True):
        text = text.replace(name, "")
    return plain_model_answer(text)


def _contains_chinese(text: str) -> bool:
    # Strip formatting and punctuation before consulting the shared Han check.
    return valid_output("".join(_ANSWER_WORDS.findall(text)), DEFAULT_AI_LOCALE)


def _chinese_answer_ends(text: str) -> Iterator[int]:
    """Yield offsets of closed sentences and lines, keeping table rows intact."""
    start = 0
    for line in text.splitlines(keepends=True):
        if not line.lstrip().startswith("|"):
            for match in _ANSWER_SENTENCE_END.finditer(line):
                yield start + match.end()
        start += len(line)
        if line.endswith("\n"):
            yield start


def _is_foreign_sentence(text: str) -> bool:
    # A closed, substantial sentence is stronger evidence than a bare
    # product label. Table cells and the label: number format are data.
    sentence = text.strip().rstrip('」”）》】"\')]*')
    if (not sentence.endswith((".", "。", "!", "?", "！", "？"))
            or sentence.startswith("|") or _ANSWER_LABEL_VALUE.search(sentence)):
        return False
    words = _ANSWER_WORDS.findall(sentence)
    return len(words) >= 6 and sum(map(len, words)) >= 20 and not _contains_chinese(sentence)


def _has_foreign_sentence(text: str) -> bool:
    start = 0
    for end in _chinese_answer_ends(text):
        if _is_foreign_sentence(text[start:end]):
            return True
        start = end
    return _is_foreign_sentence(text[start:])


def _require_chinese_model_answer(text: str, names=()) -> None:
    prose = _chinese_prose(text, names)
    if (not text.strip() or (_ANSWER_WORDS.search(prose) and not _contains_chinese(prose))
            or _has_foreign_sentence(prose)):
        raise AnswerLanguageError


class _ChineseAnswerStream:
    """Keep ambiguous names before the first Chinese line in the pending prefix."""

    def __init__(self, names):
        self.names = names
        self.checked = 0
        self.has_chinese = False

    def advance(self, text: str) -> Iterator[int]:
        start = self.checked
        for offset in _chinese_answer_ends(text[start:]):
            end = start + offset
            prose = _chinese_prose(text[self.checked:end], self.names)
            if _is_foreign_sentence(prose):
                raise AnswerLanguageError
            self.checked = end
            self.has_chinese |= _contains_chinese(prose)
            if self.has_chinese:
                yield end


def _incomplete_chinese_answer(prefix: str, notice: str, reason: dict) -> Iterator[str]:
    suffix = f"\n\n{notice}" if prefix else notice
    yield _sse_event("chunk", suffix)
    yield _sse_event("done", {**_upload_grounding_fallback(prefix + suffix, incomplete=True), **reason})


_UPLOAD_SAMPLE_SUMMARY = re.compile(
    r"共\s*[\d,.]+\s*条[，,、 ]+(?:最高|最大)|"
    r"\b[\d,.]+\s+(?:records|rows|rilevazioni|righe)\s*[,;]?\s*"
    r"(?:and (?:the )?|e (?:il )?)?(?:highest|maximum|massimo)\b", re.I,
)


_UPLOAD_PREFIX_ROWS = re.compile(
    r"前\s*(?P<zh>\d+)\s*(?:条|行)|\bfirst\s+(?P<en>\d+)\s+(?:rows?|records?|entries)\b|"
    r"\bprim[ei]\s+(?P<it>\d+)\s+(?:righe|record|rilevazioni)\b", re.I,
)
_UPLOAD_SAMPLE_WORD = re.compile(r"样本|抽样|\b(?:sampl(?:e[sd]?|ing)|campion\w*)\b", re.I)
_UPLOAD_NO_VERIFIED_SAMPLE = {
    "zh-CN": "无法从上传表核实这项统计。",
    "en-US": "This statistic could not be verified from the uploaded table.",
    "it-IT": "Non è stato possibile verificare questa statistica nella tabella caricata.",
}


def _without_upload_sample_summary(answer: str, query: str, *, truncated: bool, sample_column: bool = False) -> str:
    """Keep explicit requested row scopes and remove unsolicited sample-based figures."""
    filter_sample_words = truncated and not (sample_column or _UPLOAD_SAMPLE_WORD.search(query or ""))
    if not (_UPLOAD_PREFIX_ROWS.search(answer) or (filter_sample_words and _UPLOAD_SAMPLE_WORD.search(answer))
            or (truncated and _UPLOAD_SAMPLE_SUMMARY.search(answer))):
        return answer
    requested = {match[match.lastgroup].lstrip("0") for match in _UPLOAD_PREFIX_ROWS.finditer(query or "")}

    def sample_claim(sentence):
        if truncated and _UPLOAD_SAMPLE_SUMMARY.search(sentence):
            return True
        scopes = list(_UPLOAD_PREFIX_ROWS.finditer(sentence))
        numeric = re.search(r"(?<![A-Za-z0-9_-])\d", _UPLOAD_PREFIX_ROWS.sub("", sentence))
        if not numeric:
            return False
        if scopes:
            return any(match[match.lastgroup].lstrip("0") not in requested for match in scopes)
        return bool(filter_sample_words and _UPLOAD_SAMPLE_WORD.search(sentence))

    return "".join(sentence for sentence in _upload_answer_sentences(answer) if not sample_claim(sentence))


def _verified_upload_charts(charts, truncated):
    if not truncated:
        return charts
    return [chart for chart in charts or [] if chart.get("question_chart") or chart.get("title", "").startswith("Top 5 ")]


_UPLOAD_VERIFICATION_PROGRESS = {
    "zh-CN": "正在核对答复…",
    "en-US": "Verifying the answer…",
    "it-IT": "Verifica della risposta in corso…",
}


async def _localized_chat_events(events, locale, scope, names):
    """Forward verified upload chunks and localize other answers at completion."""
    sent_progress = False
    sent_charts = False
    verified_prefix = ""
    try:
        async for raw in events:
            event_line, data_line = raw.splitlines()[:2]
            kind = event_line.removeprefix("event: ")
            if kind == "chunk":
                continue
            if kind == "status":
                if _json.loads(data_line.removeprefix("data: ")) == _UPLOAD_VERIFICATION_PROGRESS[locale]:
                    yield raw
                elif not sent_progress:
                    yield _sse_event("status", MESSAGES[locale]["progress"])
                sent_progress = True
                continue
            if kind == "local-unavailable":
                yield _sse_event("error", LocalModelBusy.UNAVAILABLE[locale])
                return
            if kind == "error":
                raise AnswerLanguageError
            if kind == "verified-upload-chunk":
                text = _json.loads(data_line.removeprefix("data: "))
                verified_prefix += text
                yield _sse_event("chunk", text)
                continue
            if kind == "verified-upload-charts":
                sent_charts = True
                yield _sse_event("charts", _json.loads(data_line.removeprefix("data: ")))
                continue
            if kind == "verified-upload-answer":
                payload = _json.loads(data_line.removeprefix("data: "))
                if not payload["answer"].startswith(verified_prefix):
                    raise AnswerLanguageError
                remainder = payload["answer"][len(verified_prefix):]
                if remainder:
                    yield _sse_event("chunk", remainder)
                if payload["charts"] and not sent_charts:
                    yield _sse_event("charts", payload["charts"])
                yield _sse_event("done", payload)
                return
            if kind != "done":
                yield raw
                continue
            payload = _json.loads(data_line.removeprefix("data: "))
            if not payload.get("success") or payload.get("warning"):
                raise AnswerLanguageError
            text = await localize_answer(
                payload.get("answer", ""), locale, scope, InsightGenerator()._call_llm_stream_text, names=names
            )
            if text:
                payload["answer"] = text
                yield _sse_event("chunk", text)
            yield _sse_event("done", payload)
    except Exception:
        logger.exception("[chat] localized stream unavailable")
        yield _sse_event("error", MESSAGES[locale]["unavailable"])
    finally:
        await events.aclose()


async def _stream_llm_response(
    system_prompt: Optional[str],
    user_prompt: str,
    max_tokens: int = 1500,
    temperature: float = 0.2,
    *,
    scope=None,
    cache_fields=None,
    data_version=None,
    locale=DEFAULT_AI_LOCALE,
    verify_ask_language=False,
    names=(),
) -> AsyncGenerator[str, None]:
    """
    Shared helper: calls InsightGenerator._call_llm_stream_text and yields SSE-formatted strings.

    Yields:
        SSE chunk events as text chunks arrive from the LLM.
        Caller is responsible for sending the final "done" and "error" events.
    """
    name_scope = (sorted(names),) if verify_ask_language and locale == DEFAULT_AI_LOCALE and names else ()
    key = result_key(scope, "chat-text-stream",
                     (system_prompt, user_prompt, max_tokens, temperature, data_version, *name_scope),
                     prompt_version="chat-text-stream-v2" if verify_ask_language else "chat-text-stream-v1",
                     model_version="insights-routing-v1")
    async with analysis_result(key) as cached:
        if cached.entry.hit:
            yield cached.entry.value["text"]
        else:
            insight_gen = InsightGenerator()
            completion = StreamCompletion()
            if locale != DEFAULT_AI_LOCALE:
                system_prompt = output_prompt(system_prompt, locale)
            chinese_stream = _ChineseAnswerStream(names) if locale == DEFAULT_AI_LOCALE and verify_ask_language else None
            streamed_through = 0
            text = ""
            model_chunks = insight_gen._call_llm_stream_text(
                user_prompt, system_prompt, max_tokens=max_tokens, temperature=temperature, completion=completion,
            )
            async with aclosing(model_chunks):
                async for chunk in model_chunks:
                    text += chunk
                    if chinese_stream is not None:
                        for boundary in chinese_stream.advance(text):
                            yield text[streamed_through:boundary]
                            streamed_through = boundary
                    elif locale == DEFAULT_AI_LOCALE:
                        yield chunk
            if locale != DEFAULT_AI_LOCALE:
                if not completion.completed:
                    raise AnswerLanguageError
                require_language(text, locale)
            elif chinese_stream is not None and completion.completed:
                _require_chinese_model_answer(text, names)
            if text.strip() and completion.completed:
                await cached.store({"text": text})
            if not completion.completed:
                if cache_fields is not None:
                    cache_fields["incomplete"] = True
                yield "\n\n" + _INCOMPLETE_ANALYSIS_NOTICE
            if locale != DEFAULT_AI_LOCALE:
                yield text
            elif chinese_stream is not None and completion.completed and len(text) > streamed_through:
                yield text[streamed_through:]
        if cache_fields is not None:
            cache_fields.update(cached.response_fields)


def _analysis_stream_scope(http_request: Request):
    return None if _no_capture_requested(http_request) else request_scope(http_request)


def _selected_upload_context(context: Optional[Dict[str, Any]], upload_id: Optional[int]) -> Optional[Dict[str, Any]]:
    """Pass only browser history tagged with the validated upload ID."""
    history = (context or {}).get("history")
    if not isinstance(history, list):
        return None
    selected_history = [
        {"role": item["role"], "content": item["content"], "upload_id": upload_id}
        for item in history if isinstance(item, dict)
        and type(item.get("upload_id")) is int and item["upload_id"] == upload_id
        and item.get("role") in ("user", "assistant")
        and isinstance(item.get("content"), str) and item["content"].strip()
    ]
    return {"history": selected_history} if selected_history else None


def _upload_history_questions(context):
    history = (context or {}).get("history", [])
    questions = [item["content"][:400] for item in history if item["role"] == "user"]
    return "\n".join(questions[-6:]) or None


def _build_analysis_ctx(query: str, context: Optional[Dict[str, Any]]) -> str:
    """Build the analysis_ctx string that gets injected into the LLM prompt.

    Handles conversation history in context.history (Fix 2, Apr 23 2026):
    FE buffers last 3 Q+A and passes them so LLM can resolve pronouns
    like "这个月" / "它" / "那家" back to specific entities from the
    previous turn.

    Falls back to the original `{query}\\n补充信息: {context}` stringify
    when context is not dict-shaped or has no history key.
    """
    if not context:
        return query
    if isinstance(context, dict):
        history = context.get("history")
        if isinstance(history, list) and history:
            # Keep the last 6 turns (3 Q+A pairs) to balance context vs token cost
            history_lines: List[str] = []
            for msg in history[-6:]:
                if not isinstance(msg, dict):
                    continue
                role = msg.get("role") or msg.get("from")
                content = str(msg.get("content") or msg.get("text") or "").strip()
                if not content:
                    continue
                # Cap each message to 400 chars so a long previous answer
                # doesn't blow out the prompt.
                if len(content) > 400:
                    content = content[:400] + "..."
                if role in ("user", "human"):
                    history_lines.append(f"[前一轮用户问]: {content}")
                elif role in ("assistant", "ai", "bot"):
                    history_lines.append(f"[前一轮我答]: {content}")
            if history_lines:
                return (
                    "之前对话历史 (供指代消解, 请据此理解 '这个月'/'它'/'那家' 等指代):\n"
                    + "\n".join(history_lines)
                    + f"\n\n当前用户问题: {query}"
                )
    # Legacy behavior for non-history context
    return f"{query}\n补充信息: {context}"


@router.post("/drill-down-stream")
async def drill_down_stream(request: DrillDownRequest, http_request: Request):
    """
    SSE streaming version of drill_down.

    Sends events:
      - {"event": "status", "data": "..."} — progress updates
      - {"event": "chunk", "data": "..."} — LLM text chunks
      - {"event": "done", "data": {...}} — final result summary
      - {"event": "error", "data": "..."} — on failure

    Skips InsightCache (streaming responses are not cached).
    """

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    async def event_stream() -> AsyncGenerator[str, None]:
        start_time = time.time()
        # H4: v2 conv memory phase 0
        v2_parent, v2_factory, v2_user = await _v2_conv_lookup(http_request, request.session_id)
        try:
            yield _sse_event("status", "正在加载数据...")

            data = request.data
            if not data:
                data = get_sheet_data(trusted_factory_id, request.sheet_id)

            if not data:
                yield _sse_event("done", {
                    "success": False,
                    "error": f"No data found for sheet {request.sheet_id}",
                    "processingTimeMs": int((time.time() - start_time) * 1000)
                })
                return

            import pandas as pd
            df = coerce_numeric_columns(pd.DataFrame(data))

            if request.dimension not in df.columns:
                available = df.columns.tolist()
                yield _sse_event("done", {
                    "success": False,
                    "error": f"Dimension '{request.dimension}' not found. Available: {available}",
                    "processingTimeMs": int((time.time() - start_time) * 1000)
                })
                return

            valid_measures = [m for m in request.measures if m in df.columns]
            if not valid_measures:
                valid_measures = df.select_dtypes(include=['number']).columns.tolist()

            if not valid_measures:
                yield _sse_event("done", {
                    "success": False,
                    "error": "未检测到数值型字段，无法进行分析",
                    "processingTimeMs": int((time.time() - start_time) * 1000)
                })
                return

            # Build a concise data summary for LLM streaming
            filter_desc = f"筛选条件: {request.dimension}={request.filter_value}" if request.filter_value else f"维度: {request.dimension}"  # noqa: E501
            measures_desc = "、".join(valid_measures[:3])
            sample_rows = data[:10]
            data_preview = _json.dumps(sample_rows, ensure_ascii=False, default=str)[:800]

            system_prompt = (
                "你是食品企业的数据分析师。请用中文Markdown回答，300字以内，引用具体数字，给出可执行建议。"
                + NUMERIC_GUARD_CLAUSE
                + LABELING_GUARD_CLAUSE
                + ACTION_REC_GUARD_CLAUSE
                + USER_FRIENDLY_TONE_CLAUSE
            )
            user_prompt = f"""请对以下维度拆分数据进行分析：
{filter_desc}
指标: {measures_desc}
数据样本（前10行）:
{data_preview}

请总结各维度的表现，找出异常点，并给出业务建议。"""
            # H4: inject v2 parent context if session has prior turn
            user_prompt = _v2_inject_context(v2_parent, user_prompt)

            yield _sse_event("status", "正在分析...")

            full_text = ""
            cache_fields = {}
            async for chunk in _stream_llm_response(
                system_prompt, user_prompt, max_tokens=1200, scope=_analysis_stream_scope(http_request),
                cache_fields=cache_fields, data_version=("drill-down", data, request.sheet_id, v2_user),
                locale=request_ai_locale(http_request),
            ):
                if await http_request.is_disconnected():
                    logger.info("[drill-down-stream] Client disconnected, stopping")
                    return
                full_text += chunk
                yield _sse_event("chunk", chunk)

            # H4: write back BEFORE done event (async generator gets cancelled after done)
            _v2_writeback_bg(
                request.session_id, v2_factory, v2_user,
                query=f"drill-down: {filter_desc}",
                answer=full_text,
                upload_id=int(request.sheet_id) if request.sheet_id and request.sheet_id.isdigit() else None,
            )

            yield _sse_event("done", {
                "success": True,
                "answer": full_text,
                "dimension": request.dimension,
                "filter_value": request.filter_value,
                **cache_fields,
                "processingTimeMs": int((time.time() - start_time) * 1000)
            })

        except Exception as e:
            logger.error(f"[drill-down-stream] Failed: {e}", exc_info=True)
            yield _sse_event("error", _stream_failure_message(e))

    return _analysis_stream_response(http_request, event_stream(), business_names(request.data))


@router.post("/root-cause-stream")
async def root_cause_stream(request: RootCauseRequest, http_request: Request):
    """
    SSE streaming version of root_cause.

    Sends events:
      - {"event": "status", "data": "..."} — progress updates
      - {"event": "chunk", "data": "..."} — LLM text chunks
      - {"event": "done", "data": {...}} — final result summary
      - {"event": "error", "data": "..."} — on failure

    Skips InsightCache (streaming responses are not cached).
    """

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    async def event_stream() -> AsyncGenerator[str, None]:
        start_time = time.time()
        # H4: v2 conv memory phase 0
        v2_parent, v2_factory, v2_user = await _v2_conv_lookup(http_request, request.session_id)
        try:
            yield _sse_event("status", "正在加载数据...")

            data = request.data
            if not data:
                data = get_sheet_data(trusted_factory_id, request.sheet_id)

            if not data:
                yield _sse_event("done", {
                    "success": False,
                    "error": f"No data found for sheet {request.sheet_id}",
                    "kpi": request.kpi,
                    "processingTimeMs": int((time.time() - start_time) * 1000)
                })
                return

            import pandas as pd
            df = coerce_numeric_columns(pd.DataFrame(data))

            if request.kpi not in df.columns:
                yield _sse_event("done", {
                    "success": False,
                    "error": f"KPI '{request.kpi}' not found in data",
                    "kpi": request.kpi,
                    "processingTimeMs": int((time.time() - start_time) * 1000)
                })
                return

            # Compute basic correlations to enrich the LLM prompt
            numeric_cols = df.select_dtypes(include=['number']).columns.tolist()
            other_cols = [c for c in numeric_cols if c != request.kpi]
            corr_summary_lines = []
            kpi_values = df[request.kpi]
            for col in other_cols[:6]:
                try:
                    corr = kpi_values.corr(df[col])
                    if abs(corr) > request.threshold:
                        direction = "正相关" if corr > 0 else "负相关"
                        corr_summary_lines.append(f"- {col}: 相关系数 {corr:.3f}（{direction}）")
                except Exception:
                    continue
            corr_text = "\n".join(corr_summary_lines) if corr_summary_lines else "未发现显著相关因素"

            kpi_stats = df[request.kpi].describe()
            stats_text = (
                f"均值={kpi_stats.get('mean', 0):.2f}, "
                f"最大={kpi_stats.get('max', 0):.2f}, "
                f"最小={kpi_stats.get('min', 0):.2f}, "
                f"标准差={kpi_stats.get('std', 0):.2f}"
            )

            system_prompt = (
                "你是食品企业的数据分析师。请用中文Markdown分析KPI变动的根本原因，300字以内，给出可执行建议。"
                + NUMERIC_GUARD_CLAUSE
                + LABELING_GUARD_CLAUSE
                + ACTION_REC_GUARD_CLAUSE
                + USER_FRIENDLY_TONE_CLAUSE
            )
            user_prompt = f"""请分析 KPI「{request.kpi}」变动的根本原因：

KPI统计: {stats_text}

与{request.kpi}的相关因素:
{corr_text}

请结合以上数据，给出根因分析和改进建议。"""
            # H4: inject v2 parent context if session has prior turn
            user_prompt = _v2_inject_context(v2_parent, user_prompt)

            yield _sse_event("status", "正在分析根本原因...")

            full_text = ""
            cache_fields = {}
            async for chunk in _stream_llm_response(
                system_prompt, user_prompt, max_tokens=1200, scope=_analysis_stream_scope(http_request),
                cache_fields=cache_fields, data_version=("root-cause", data, request.sheet_id, v2_user),
                locale=request_ai_locale(http_request),
            ):
                if await http_request.is_disconnected():
                    logger.info("[root-cause-stream] Client disconnected, stopping")
                    return
                full_text += chunk
                yield _sse_event("chunk", chunk)

            # H4: write back BEFORE done event
            _v2_writeback_bg(
                request.session_id, v2_factory, v2_user,
                query=f"root-cause: {request.kpi}",
                answer=full_text,
                upload_id=int(request.sheet_id) if request.sheet_id and request.sheet_id.isdigit() else None,
            )

            yield _sse_event("done", {
                "success": True,
                "kpi": request.kpi,
                "answer": full_text,
                **cache_fields,
                "processingTimeMs": int((time.time() - start_time) * 1000)
            })

        except Exception as e:
            logger.error(f"[root-cause-stream] Failed: {e}", exc_info=True)
            yield _sse_event("error", _stream_failure_message(e))

    return _analysis_stream_response(http_request, event_stream(), business_names(request.data))


@router.post("/benchmark-stream")
async def benchmark_stream(request: BenchmarkRequest, http_request: Request):
    """
    SSE streaming version of benchmark.

    Sends events:
      - {"event": "status", "data": "..."} — progress updates
      - {"event": "chunk", "data": "..."} — LLM text chunks
      - {"event": "done", "data": {...}} — final result summary
      - {"event": "error", "data": "..."} — on failure

    Skips InsightCache (streaming responses are not cached).
    """

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    async def event_stream() -> AsyncGenerator[str, None]:
        start_time = time.time()
        # H4: v2 conv memory phase 0
        v2_parent, v2_factory, v2_user = await _v2_conv_lookup(http_request, request.session_id)
        try:
            yield _sse_event("status", "正在加载行业基准数据...")

            # Resolve industry name for display
            industry_display_map = {
                "food_processing": "食品加工",
                "food": "食品加工",
                "食品加工": "食品加工",
                "食品": "食品加工",
                "retail": "零售",
                "零售": "零售",
                "manufacturing": "制造",
                "制造": "制造",
            }
            industry_label = industry_display_map.get(request.industry.lower(), request.industry)

            # Apply optional metric mapping for display
            metrics_display = {}
            for k, v in request.metrics.items():
                display_key = (request.metric_mapping or {}).get(k, k)
                metrics_display[display_key] = v

            metrics_text = "\n".join(f"- {k}: {v}" for k, v in metrics_display.items())

            system_prompt = (
                "你是食品企业的数据分析师。请用中文Markdown对比企业指标与行业基准，300字以内，指出差距并给出改进建议。"
                + NUMERIC_GUARD_CLAUSE
                + LABELING_GUARD_CLAUSE
                + ACTION_REC_GUARD_CLAUSE
                + USER_FRIENDLY_TONE_CLAUSE
            )
            user_prompt = f"""请分析企业指标与{industry_label}行业基准的差距：

企业当前指标:
{metrics_text}

请根据行业通行标准，评估各指标所处水平（优秀/良好/一般/偏低），并给出针对性的改进建议。"""
            # H4: inject v2 parent context if session has prior turn
            user_prompt = _v2_inject_context(v2_parent, user_prompt)

            yield _sse_event("status", "正在对标分析...")

            full_text = ""
            cache_fields = {}
            async for chunk in _stream_llm_response(
                system_prompt, user_prompt, max_tokens=1200, scope=_analysis_stream_scope(http_request),
                cache_fields=cache_fields, data_version=("benchmark", request.metrics, request.sheet_id, v2_user),
                locale=request_ai_locale(http_request),
            ):
                if await http_request.is_disconnected():
                    logger.info("[benchmark-stream] Client disconnected, stopping")
                    return
                full_text += chunk
                yield _sse_event("chunk", chunk)

            # H4: write back BEFORE done event
            _v2_writeback_bg(
                request.session_id, v2_factory, v2_user,
                query=f"benchmark: {industry_label}",
                answer=full_text,
                upload_id=int(request.sheet_id) if request.sheet_id and request.sheet_id.isdigit() else None,
            )

            yield _sse_event("done", {
                "success": True,
                "industry": request.industry,
                "answer": full_text,
                **cache_fields,
                "processingTimeMs": int((time.time() - start_time) * 1000)
            })

        except Exception as e:
            logger.error(f"[benchmark-stream] Failed: {e}", exc_info=True)
            yield _sse_event("error", _stream_failure_message(e))

    return _analysis_stream_response(http_request, event_stream())


@router.post("/multi-dimension-stream")
async def multi_dimension_analysis_stream(request: MultiDimensionRequest, http_request: Request):
    """
    SSE streaming version of multi_dimension_analysis.

    Sends events:
      - {"event": "status", "data": "..."} — progress updates
      - {"event": "chunk", "data": "..."} — LLM text chunks
      - {"event": "done", "data": {...}} — final result summary
      - {"event": "error", "data": "..."} — on failure

    Skips InsightCache (streaming responses are not cached).
    """

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    async def event_stream() -> AsyncGenerator[str, None]:
        start_time = time.time()
        try:
            yield _sse_event("status", "正在分析多维度数据...")

            import pandas as pd
            df = pd.DataFrame(request.data)

            # Summarise data for the LLM prompt
            numeric_cols = df.select_dtypes(include=['number']).columns.tolist()
            non_numeric_cols = [c for c in df.columns if c not in numeric_cols]  # noqa: F841

            stats_lines = []
            for col in numeric_cols[:5]:
                try:
                    s = df[col].describe()
                    stats_lines.append(
                        f"- {col}: 均值={s.get('mean', 0):.2f}, 最大={s.get('max', 0):.2f}, 最小={s.get('min', 0):.2f}"
                    )
                except Exception:
                    continue
            stats_text = "\n".join(stats_lines) if stats_lines else "（无数值列统计）"

            sample_rows = request.data[:8]
            data_preview = _json.dumps(sample_rows, ensure_ascii=False, default=str)[:600]

            # Focus dimensions hint
            dims_hint = ""
            if request.dimensions:
                dim_label_map = {
                    "what_happened": "发生了什么（描述性）",
                    "why_happened": "为什么发生（诊断性）",
                    "forecast": "预测走势",
                    "recommendation": "建议行动",
                    "anomaly": "异常检测",
                }
                dim_labels = [dim_label_map.get(d, d) for d in request.dimensions]
                dims_hint = f"\n请重点分析以下维度: {', '.join(dim_labels)}"

            context_hint = ""
            if request.context:
                context_hint = f"\n背景信息: {_json.dumps(request.context, ensure_ascii=False, default=str)}"

            system_prompt = (
                "你是食品企业的数据分析师。请用中文Markdown进行多维度分析，400字以内，结构清晰，引用数字，给出可执行建议。"
                + NUMERIC_GUARD_CLAUSE
                + LABELING_GUARD_CLAUSE
                + ACTION_REC_GUARD_CLAUSE
                + USER_FRIENDLY_TONE_CLAUSE
            )
            user_prompt = f"""请对以下数据进行多维度分析：{dims_hint}{context_hint}

数值列统计:
{stats_text}

数据样本（前8行）:
{data_preview}

请按照「发生了什么 → 为什么 → 预测 → 建议」结构输出分析。"""

            yield _sse_event("status", "正在生成多维度洞察...")

            full_text = ""
            cache_fields = {}
            async for chunk in _stream_llm_response(
                system_prompt, user_prompt, scope=_analysis_stream_scope(http_request),
                cache_fields=cache_fields, data_version=("multi-dimension", request.data, request.sheet_id),
                locale=request_ai_locale(http_request),
            ):
                if await http_request.is_disconnected():
                    logger.info("[multi-dimension-stream] Client disconnected, stopping")
                    return
                full_text += chunk
                yield _sse_event("chunk", chunk)

            yield _sse_event("done", {
                "success": True,
                "answer": full_text,
                "dimensions": request.dimensions,
                **cache_fields,
                "processingTimeMs": int((time.time() - start_time) * 1000)
            })

        except Exception as e:
            logger.error(f"[multi-dimension-stream] Failed: {e}", exc_info=True)
            yield _sse_event("error", _stream_failure_message(e))

    return _analysis_stream_response(http_request, event_stream(), business_names(request.data))


def _build_stream_charts(query, df, data, field_meta, *, upload_grounding, locale,
                         truncated_upload_chart, complete_chart_data, top5_by_dim,
                         primary_measure, measures):
    charts = []
    try:
        # Bug #24 (Apr 17 2026): prepend DB-aggregated Top-5 chart so user
        # sees accurate Top-N even if sample-based chart builder misfires
        # (e.g., label_field picks a column with nulls in first 50 rows).
        if top5_by_dim and primary_measure:
            # 味美 11-19: primary_measure 只是第一个指标列时, Top5 页脚与问题无关 (固定「各周人数」)。
            try:
                from smartbi.services.question_chart import top5_chart_relevant
                if not top5_chart_relevant(query or "", measures or [],
                                          primary_measure, upload_grounding=upload_grounding):
                    logger.info(f"[chart-gate] Skipping Top-5 chart — measure {primary_measure!r} unrelated to question")
                    top5_by_dim = {}
            except Exception as _t5_err:
                logger.warning(f"[chart] top5 relevance check failed (keep chart): {_t5_err}")
        if top5_by_dim and primary_measure:
            # Bug #346 fix (Apr 20 2026, Layer A4 extension): pick the
            # first dim with at least 2 distinct labels. Single-store
            # uploads (cardinality=1 on 门店名称) would otherwise render
            # a meaningless single-bar "Top 5 门店名称" chart — the exact
            # case Layer A4 gate blocks in chart_recommender, now also
            # guarded here in the chat streaming path.
            from smartbi.services.question_chart import meaningful_chart_category
            primary_dim = None
            top5 = None
            for _dim, _t5 in top5_by_dim.items():
                if meaningful_chart_category(_dim.split(" @ ", 1)[0], (row["label"] for row in _t5)):
                    primary_dim = _dim
                    top5 = _t5
                    break
            if primary_dim is None or not top5:
                # All dims have ≤1 distinct value — skip the Top-N chart
                # entirely. The answer text still carries the analysis;
                # caller can rely on `charts_extra` below for alt views.
                logger.info(
                    f"[chart-gate] Skipping Top-5 chart — no dim has "
                    f">=2 distinct values (dims tried: {list(top5_by_dim.keys())})"
                )
                primary_dim = None  # skip the append below
        if top5_by_dim and primary_measure and primary_dim:  # noqa: E501
            charts.append({
                "type": "bar",
                "title": f"Top 5 {primary_dim} (按 {primary_measure})",
                "option": {
                    "title": {"text": f"Top 5 {primary_dim}", "left": "center"},
                    "xAxis": {
                        "type": "category",
                        "data": [t["label"] for t in top5],
                        "axisLabel": {"rotate": 30, "overflow": "truncate", "width": 120},
                    },
                    "yAxis": {"type": "value", "name": primary_measure},
                    "series": [{
                        "name": primary_measure,
                        "type": "bar",
                        "data": [t["total"] for t in top5],
                        "label": {"show": True, "position": "top"},
                    }],
                    "tooltip": {"trigger": "axis"},
                    "grid": {"left": "3%", "right": "4%", "bottom": "3%", "containLabel": True},
                }
            })
        if not truncated_upload_chart or complete_chart_data:
            charts.extend(_build_charts_for_query(
                query, df, data, field_meta,
                upload_grounding=upload_grounding, locale=locale, complete_detail=complete_chart_data))
        # (debug logging removed after Bug #20/#24 verified)
    except Exception as chart_err:
        logger.warning(f"[stream] Chart generation failed: {chart_err}")
    return charts


def _prefer_question_chart(query: Optional[str], df, charts: List[Dict[str, Any]], *,
                           upload_grounding: bool = True, locale: str = DEFAULT_AI_LOCALE) -> List[Dict[str, Any]]:
    """问题点名了维度时返回 [按问题现算的那张图]; 认不出就原样返回 charts。"""
    try:
        from smartbi.services.question_chart import build_question_chart, guard_requested_chart_metrics
        qchart = build_question_chart(query or "", df, **({"locale": locale} if locale != DEFAULT_AI_LOCALE else {}))
    except Exception as exc:  # 出图失败不影响文字答案
        logger.warning(f"[question-chart] build failed (keep generic charts): {exc}")
        return charts
    if not qchart or (upload_grounding and guard_requested_chart_metrics(query, [qchart])[1]):
        return charts
    logger.info(f"[question-chart] {qchart.get('question_chart')}")
    return [_sanitize_for_json(qchart)]


def _reconcile_answer_with_question_chart(answer: str, charts: List[Dict[str, Any]]) -> Tuple[str, bool]:
    """图是按问题现算的 (question_chart) 时, 文字里的占比必须出自同一份图数据; 对不上换代码结论。"""
    try:
        from smartbi.services.question_chart import reconcile_answer_with_chart
        for c in charts or []:
            if isinstance(c, dict) and c.get("question_chart"):
                fixed, changed = reconcile_answer_with_chart(answer or "", c)
                if changed:
                    logger.warning("[question-chart] LLM answer disagreed with chart data; replaced by code conclusion")
                return fixed, changed
    except Exception as exc:
        logger.warning(f"[question-chart] reconcile failed (keep answer): {exc}")
    return answer, False


async def _prefer_question_chart_for_upload(
    query: Optional[str], sample_df, charts: List[Dict[str, Any]],
    upload_id: int, factory_id: str,
    *, upload_grounding: bool = True, locale: str = DEFAULT_AI_LOCALE,
) -> List[Dict[str, Any]]:
    """同 _prefer_question_chart, 但 sample_df 只是样本: 数在库里对整份上传汇总。"""
    try:
        from smartbi.config import get_pg_pool as _get_pool_qc
        from smartbi.services.question_chart import build_question_chart_for_upload, guard_requested_chart_metrics
        pool = await _get_pool_qc()
        if pool is None:
            return charts
        async with pool.acquire() as conn:
            qchart = await build_question_chart_for_upload(
                conn, upload_id, factory_id, query or "", sample_df,
                **({"locale": locale} if locale != DEFAULT_AI_LOCALE else {}),
            )
    except Exception as exc:  # 出图失败不影响文字答案
        logger.warning(f"[question-chart] upload aggregate failed (keep generic charts): {exc}")
        return charts
    if not qchart or (upload_grounding and guard_requested_chart_metrics(query, [qchart])[1]):
        return charts
    logger.info(f"[question-chart] upload={upload_id} {qchart.get('question_chart')}")
    return [_sanitize_for_json(qchart)]


def _build_charts_for_query(query: str, df, data: list, field_meta: Optional[list] = None, *,
                            upload_grounding: bool = True, locale: str = DEFAULT_AI_LOCALE,
                            complete_detail: bool = False) -> List[Dict[str, Any]]:
    """Build charts based on the query keywords — extracted to share between stream and non-stream endpoints."""
    import re as _re
    from services.chart_builder import ChartBuilder
    from smartbi.services.question_chart import (
        build_general_axis_chart, format_ask_chart_annotations, is_rate_column, meaningful_chart_category,
        pick_chart_category, requested_metric_patterns,
    )
    builder = ChartBuilder()

    _COLUMN_NAME_MAP = {
        'actual_amount': '实际金额', 'budget_amount': '预算金额',
        'total_amount': '总金额', 'net_profit': '净利润',
        'gross_profit': '毛利润', 'revenue': '营收',
        'cost': '成本', 'expense': '费用', 'sales': '销售额',
        'quantity': '数量', 'price': '单价', 'margin': '利润率',
        'growth_rate': '增长率', 'total': '合计',
    }

    def _humanize_col(name: str) -> str:
        if not name:
            return name
        if _re.match(r'^[Cc]olumn[_\s]?\d+$', name):
            idx = name.split('_')[-1] if '_' in name else name[-1]
            return f"数据列{idx}"
        m = _re.match(r'^(\d{4})-(\d{1,2})-\d{1,2}$', name)
        if m:
            return f"{int(m.group(2))}月"
        m = _re.match(r'^(\d{4})-(\d{1,2})-\d{1,2}[_\s](.+)$', name)
        if m:
            return f"{int(m.group(2))}月{m.group(3)}"
        lower = name.lower().replace(' ', '_')
        if lower in _COLUMN_NAME_MAP:
            return _COLUMN_NAME_MAP[lower]
        if '_' in name and all(c.isascii() for c in name):
            return name.replace('_', ' ').title()
        return name

    _INDEX_COL_PATTERNS = {'行次', '序号', '编号', '行号', '项目编号', 'index', 'no', 'no.', 'id', 'row_num', 'row_number', 'sn'}
    _ID_NAME_FRAGMENTS = ['订单号', '单号', '编码', '工号', '货号', '票号', '凭证号',
                          'order_id', 'order_no', 'item_id', 'sku_id', 'batch_no']

    def _is_index_column(col_name: str, series) -> bool:
        import pandas as pd
        lower = col_name.lower().strip()
        if lower in _INDEX_COL_PATTERNS:
            return True
        if any(frag in lower for frag in _ID_NAME_FRAGMENTS):
            return True
        try:
            vals = pd.to_numeric(series.dropna().head(20), errors='coerce').dropna()
            if len(vals) >= 3:
                diffs = vals.diff().dropna()
                if len(diffs) > 0 and all(d == 1 for d in diffs):
                    return True
                if vals.nunique() == len(vals) and vals.min() > 1000 and all(v == int(v) for v in vals):
                    return True
        except Exception:
            pass
        return False

    def _humanize_echart_option(echart_option: dict) -> dict:
        if not echart_option:
            return echart_option
        opt = dict(echart_option)
        if 'legend' in opt and isinstance(opt['legend'], dict):
            leg_data = opt['legend'].get('data', [])
            if isinstance(leg_data, list):
                opt['legend'] = {**opt['legend'], 'data': [_humanize_col(str(d)) for d in leg_data]}
        if 'series' in opt and isinstance(opt['series'], list):
            new_series = []
            for s in opt['series']:
                if isinstance(s, dict) and 'name' in s:
                    new_series.append({**s, 'name': _humanize_col(str(s['name']))})
                else:
                    new_series.append(s)
            opt['series'] = new_series
        if 'title' in opt and isinstance(opt['title'], dict):
            t = opt['title'].get('text', '')
            if t:
                for raw_col in list(df.columns):
                    h = _humanize_col(raw_col)
                    if h != raw_col and raw_col in t:
                        t = t.replace(raw_col, h)
                opt['title'] = {**opt['title'], 'text': t}
        return opt

    def _extract_echart_option(chart_result: dict, chart_type: str, title: str):
        if not chart_result or not chart_result.get("success"):
            return None
        echart_option = chart_result.get("config", {})
        if not echart_option:
            return None
        echart_option = _humanize_echart_option(echart_option)
        format_ask_chart_annotations(echart_option, locale)
        return {
            "type": chart_type,
            "title": title,
            "option": _sanitize_for_json(echart_option)
        }

    numeric_cols = df.select_dtypes(include=['number']).columns.tolist()
    non_numeric_cols = [c for c in df.columns if c not in numeric_cols]

    named_measures = explicitly_requested_metrics(query, numeric_cols) if upload_grounding else set()
    numeric_cols = [c for c in numeric_cols if c in named_measures or not _is_index_column(c, df[c])]
    non_numeric_cols = [c for c in non_numeric_cols if not _is_index_column(c, df[c])]
    # 页脚只对指标列聚合: 字段定义里不是 is_measure 的数值列 (批号等) 不进图
    try:
        from smartbi.services.question_chart import measure_columns_only
        numeric_cols = measure_columns_only(numeric_cols, field_meta)
    except Exception as _mc_err:
        logger.warning(f"[chart] measure-only filter failed (keep columns): {_mc_err}")

    _column_xx_pat = _re.compile(r'^[Cc]olumn[_\s]?\d+$')
    named_numeric = [c for c in numeric_cols if not _column_xx_pat.match(c)]
    unnamed_numeric = [c for c in numeric_cols if _column_xx_pat.match(c)]
    numeric_cols = named_numeric + unnamed_numeric[:2] if named_numeric else unnamed_numeric[:5]

    chart_data = data if complete_detail else data[:50]
    label_field = pick_chart_category(chart_data, non_numeric_cols)
    charts: List[Dict[str, Any]] = []

    # 页脚「数据驱动」按图里的数现算: 图的指标要跟问题相关 (问产量就画良品, 不是永远取前 3 个数值列)。
    # 对不上任何列时保持原来的默认选列。
    _asked_cols = []
    _n_measures_before = len(numeric_cols)
    try:
        from smartbi.services.question_chart import relevant_measure_columns
        _asked_cols = relevant_measure_columns(query or "", numeric_cols, upload_grounding=upload_grounding)
    except Exception as _rel_err:
        logger.warning(f"[chart] relevant column pick failed (keep default): {_rel_err}")
    if _asked_cols or (upload_grounding and requested_metric_patterns(query)):
        numeric_cols = _asked_cols
    if _asked_cols:
        if not upload_grounding:
            scaled = [c for c in _asked_cols if '率' in c and df[c].notna().any() and df[c].abs().max() <= 1.5]
            if scaled:
                chart_data = [
                    {**row, **{c: round(row[c] * 100, 2) for c in scaled if isinstance(row.get(c), (int, float))}}
                    for row in chart_data
                ]
        if any(w in (query or "") for w in ("哪天", "哪一天", "每天", "每日", "逐日", "各天")):
            _date_like = next((c for c in df.columns if any(w in str(c) for w in ("日期", "date", "Date"))), None)
            if _date_like and meaningful_chart_category(str(_date_like), (row.get(_date_like) for row in chart_data)):
                label_field = _date_like

    if not label_field:
        return charts

    def build_axes(kind, columns, title):
        if upload_grounding:
            return build_general_axis_chart(builder, kind, chart_data, df, label_field, columns, title)
        return builder.build(kind, chart_data, x_field=label_field, y_fields=columns, title=title)

    if "趋势" in query or "变化" in query:
        if numeric_cols:
            y_cols = numeric_cols[:3]
            h_names = '、'.join(_humanize_col(c) for c in y_cols[:2])
            chart_result = build_axes("line", y_cols, f"{h_names}趋势分析")
            chart_entry = _extract_echart_option(chart_result, "line", f"{h_names}趋势")
            if chart_entry:
                charts.append(chart_entry)
    elif "对比" in query or "比较" in query or "排名" in query:
        if numeric_cols and label_field:
            y_cols = numeric_cols[:2]
            h_names = '、'.join(_humanize_col(c) for c in y_cols[:2])
            chart_result = build_axes("bar", y_cols, f"{h_names}对比分析")
            chart_entry = _extract_echart_option(chart_result, "bar", f"{h_names}对比")
            if chart_entry:
                charts.append(chart_entry)
    elif "占比" in query or "构成" in query or "分布" in query:
        if numeric_cols and label_field and (not upload_grounding or not is_rate_column(numeric_cols[0])):
            h_name = _humanize_col(numeric_cols[0])
            chart_result = builder.build("pie", chart_data, x_field=label_field, y_fields=[numeric_cols[0]], title=f"{h_name}占比分析")  # noqa: E501
            chart_entry = _extract_echart_option(chart_result, "pie", f"{h_name}占比")
            if chart_entry:
                charts.append(chart_entry)

    # 兜底的「数据概览」取前 3 个数值列, 与问题无关时页脚只会固定讲同一句 (味美日汇总: 不管问什么都是「各周人数」)。
    # 有字段定义的上传, 问题点不出任何指标列、又不是概览类问法时, 不出这张图/页脚。
    _skip_unrelated_overview = False
    try:
        from smartbi.services.question_chart import is_unrelated_to_measures
        _skip_unrelated_overview = bool(field_meta) and is_unrelated_to_measures(
            query or "", bool(_asked_cols), _n_measures_before)
    except Exception as _ov_err:
        logger.warning(f"[chart] overview relevance check failed (keep chart): {_ov_err}")

    if not charts and numeric_cols and label_field and not _skip_unrelated_overview:
        y_cols = numeric_cols[:3]
        chart_result = build_axes("bar", y_cols, "数据概览")
        chart_entry = _extract_echart_option(chart_result, "bar", "数据概览")
        if chart_entry:
            charts.append(chart_entry)

    return charts


@router.post("/multi-dimension", response_model=MultiDimensionResponse)
async def multi_dimension_analysis(
    request: MultiDimensionRequest,
    http_request: Request,
) -> MultiDimensionResponse:
    """
    Perform multi-dimensional insight analysis.

    Generates insights across multiple dimensions:
    - What happened (descriptive)
    - Why it happened (diagnostic)
    - What will happen (predictive)
    - What to do (prescriptive)

    Args:
        request: MultiDimensionRequest with data and optional dimensions

    Returns:
        MultiDimensionResponse with comprehensive insights
    """
    start_time = time.time()

    trusted_factory_id = _require_trusted_factory_id(http_request)
    await _require_owned_upload_id(request.sheet_id, trusted_factory_id)

    # Cache lookup
    cache_key = _make_chat_cache_key(
        "multi_dimension",
        factory_id=trusted_factory_id,
        sheet_id=request.sheet_id,
        dimensions=request.dimensions,
        data=request.data,
    )
    cached = _chat_cache_get(cache_key)
    if cached is not None:
        cached["processing_time_ms"] = 0
        return MultiDimensionResponse(**cached)

    try:
        import pandas as pd
        df = pd.DataFrame(request.data)

        # Parse dimensions
        focus_dims = None
        if request.dimensions:
            focus_dims = []
            dim_map = {
                "what_happened": InsightDimension.WHAT_HAPPENED,
                "why_happened": InsightDimension.WHY_HAPPENED,
                "forecast": InsightDimension.FORECAST,
                "recommendation": InsightDimension.RECOMMENDATION,
                "anomaly": InsightDimension.ANOMALY
            }
            for d in request.dimensions:
                if d in dim_map:
                    focus_dims.append(dim_map[d])

        # Perform analysis
        analyzer = InsightDimensionAnalyzer()
        report: InsightReport = analyzer.analyze(
            df,
            context=request.context,
            focus_dimensions=focus_dims
        )

        response = MultiDimensionResponse(
            success=True,
            executive_summary=report.executive_summary,
            insights=[i.to_dict() for i in report.insights],
            risk_alerts=[i.to_dict() for i in report.risk_alerts],
            opportunities=[i.to_dict() for i in report.opportunities],
            processing_time_ms=int((time.time() - start_time) * 1000)
        )

        # Cache successful result
        _chat_cache_set(cache_key, response.dict())

        return response

    except Exception as e:
        logger.error(f"Multi-dimension analysis failed: {e}", exc_info=True)
        return MultiDimensionResponse(
            success=False,
            error=failure_text("chat"),
            processing_time_ms=int((time.time() - start_time) * 1000)
        )


@router.get("/health")
async def health_check():
    """Health check endpoint"""
    return {"status": "healthy", "service": "smartbi-chat"}


# ============================================================================
# Helper Functions
# ============================================================================

import math  # noqa: E402


def _sanitize_for_json(obj):
    """Recursively replace NaN/Infinity with None to prevent JSON serialization errors."""
    if isinstance(obj, float):
        if math.isnan(obj) or math.isinf(obj):
            return None
        return obj
    if isinstance(obj, dict):
        return {k: _sanitize_for_json(v) for k, v in obj.items()}
    if isinstance(obj, (list, tuple)):
        return [_sanitize_for_json(v) for v in obj]
    return obj


def _generate_bar_chart_config(
    dimension: str,
    measures: List[str],
    data: 'pd.DataFrame'  # noqa: F821
) -> Dict[str, Any]:
    """Generate bar chart configuration for drill-down results"""

    # Determine chart orientation based on data size
    chart_type = "bar" if len(data) <= 10 else "bar_horizontal"

    series = []
    for measure in measures:
        if measure in data.columns:
            series.append({
                "name": measure,
                "type": "bar",
                "data": data[measure].tolist()
            })

    return {
        "type": chart_type,
        "title": f"按{dimension}分析",
        "xAxis": {
            "type": "category",
            "data": data[dimension].tolist()
        },
        "yAxis": {
            "type": "value"
        },
        "series": series,
        "tooltip": {
            "trigger": "axis"
        }
    }


# P4: Hierarchy keyword mappings for auto-detection
_HIERARCHY_KEYWORDS = {
    "time": {
        "年": 0, "年度": 0, "year": 0,
        "季": 1, "季度": 1, "quarter": 1,
        "月": 2, "月份": 2, "month": 2,
        "周": 3, "week": 3,
        "日": 4, "日期": 4, "天": 4, "day": 4, "date": 4,
    },
    "geography": {
        "国家": 0, "country": 0,
        "区域": 1, "大区": 1, "region": 1,
        "省": 2, "省份": 2, "province": 2,
        "市": 3, "城市": 3, "city": 3,
        "区": 4, "区县": 4, "district": 4,
    },
    "organization": {
        "公司": 0, "company": 0,
        "事业部": 1, "division": 1,
        "部门": 2, "department": 2, "dept": 2,
        "团队": 3, "team": 3, "组": 3,
    },
    "product": {
        "大类": 0, "品类": 0, "category": 0,
        "小类": 1, "子类": 1, "subcategory": 1,
        "产品": 2, "product": 2, "商品": 2,
        "SKU": 3, "sku": 3, "规格": 3,
    },
    "financial": {
        "项目": 0, "会计科目": 0, "科目": 0,
        "明细": 1, "子项目": 1, "子科目": 1,
        "行次": 2,
    },
}


def auto_detect_hierarchy(columns: List[str]) -> Optional[tuple]:
    """
    Scan column names to detect which hierarchy they belong to.
    Returns (hierarchy_type, matched_columns_sorted_by_level) or None.
    """
    best_match = None
    best_count = 0

    for h_type, keyword_map in _HIERARCHY_KEYWORDS.items():
        matched = []
        # Sort by keyword length descending to avoid ambiguous substring matches
        sorted_keywords = sorted(keyword_map.items(), key=lambda x: len(x[0]), reverse=True)
        for col in columns:
            col_lower = col.lower().strip()
            for keyword, level in sorted_keywords:
                if keyword in col_lower or col_lower == keyword:
                    matched.append((level, col))
                    break

        if len(matched) >= 2 and len(matched) > best_count:
            best_count = len(matched)
            # Sort by level, extract column names
            matched.sort(key=lambda x: x[0])
            best_match = (h_type, [m[1] for m in matched])

    return best_match


def _map_hierarchy_to_columns(levels: List[str], columns: List[str]) -> List[str]:
    """Map hierarchy level names to actual DataFrame column names"""
    result = []
    col_lower_map = {c.lower(): c for c in columns}
    for level in levels:
        if level in columns:
            result.append(level)
        elif level.lower() in col_lower_map:
            result.append(col_lower_map[level.lower()])
        else:
            # Try keyword matching
            for col in columns:
                if level.lower() in col.lower():
                    result.append(col)
                    break
    return result


def _find_available_dimensions(
    df: 'pd.DataFrame',  # noqa: F821
    current_dimension: str,
    current_measures: List[str]
) -> List[str]:
    """
    Find other categorical columns that could be drilled into.
    Excludes current dimension and numeric measures.
    """
    available = []
    for col in df.columns:
        if col == current_dimension or col in current_measures:
            continue
        # Check if column is categorical (non-numeric with reasonable cardinality)
        if df[col].dtype == 'object' or str(df[col].dtype) == 'category':
            nunique = df[col].nunique()
            if 2 <= nunique <= 50:
                available.append(col)
    return available[:8]  # Limit to 8 suggestions
