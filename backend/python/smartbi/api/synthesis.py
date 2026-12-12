"""P2 综合分析 (multi-dim synthesis) HTTP endpoints.

Path A entrypoint: Java COMPREHENSIVE_SYNTHESIS intent → Java tool →
GoldFinanceClient.fetchComprehensiveSynthesis → POST /api/smartbi/synthesis/comprehensive.

Both a non-streaming (POST /comprehensive) and an SSE streaming
(POST /comprehensive-stream) variant are provided. The stream re-uses the
general-analysis-stream event vocabulary (status / chunk / charts / done) so the
existing FE AIQuery renderer handles it without changes.

Window resolution
-----------------
Reviews aggregate over the full corpus (no date range). Finance/sales need a
(start, end). When the caller doesn't pin a range we default to the factory's
actual Gold data span (data_range) — never "last 7 days from today" (mirror
GoldBackedRestaurantTool.resolveWindow rationale). Falls back to a trailing
12-month window if the factory has no Gold rows yet.

Tenant scope comes from auth middleware. Both routes resolve the authenticated
actor's current price permission before asking the engine to build an answer.
"""
from __future__ import annotations

import asyncio
import json
import logging
import time
from datetime import date, datetime, timedelta
from typing import List, Optional, Tuple

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from smartbi.agent.synthesis_engine import ComprehensiveSynthesisEngine
from smartbi.agent.synthesis_dates import factory_window, unconsumed_factory_period
from smartbi.agent.synthesis_production import (
    has_explicit_factory_product, is_factory_synthesis, localized, production_source, require_factory_analytics,
)
from common.llm_router import LocalModelBusy
from common.ai_output_language import request_ai_locale
from common.smartbi_analysis_cache import request_scope
from smartbi.config import get_pg_pool
from smartbi.shared.retired_tenants import is_retired_tenant
from smartbi.gold import data_range
from smartbi.services.chat_session_service import parse_trusted_user_id
from smartbi.services.external_production import business_today
from smartbi.services.insight_price_visibility import can_view_insight_prices
from smartbi.services.insights.answer_language import MESSAGES

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/synthesis", tags=["Comprehensive Synthesis"])

DEFAULT_QUESTION = "综合分析本工厂的经营情况"


class SynthesisRequest(BaseModel):
    question: Optional[str] = Field(None, description="自由问题; 默认综合分析")
    message: Optional[str] = Field(None, description="question 的别名 (Java compat)")
    start_date: Optional[str] = Field(None, description="YYYY-MM-DD; 不传按 Gold 数据范围")
    end_date: Optional[str] = Field(None, description="YYYY-MM-DD; 不传按 Gold 数据范围")
    factory_id: Optional[str] = Field(None, description="belt-and-suspenders; 默认 JWT 租户")
    # P2 multi-turn memory (2026-07-09): OPTIONAL v2 conv-memory session_id
    # (same mechanism as chat.py's stream handler — see
    # smartbi.services.chat_session_service.ChatSessionService). When present,
    # the last few turns are passed to synthesize() purely to resolve
    # indirect follow-up references ("展开第三点"/"那家店呢"/"它呢"); numbers
    # still come solely from this call's own FactBook. Omitted (None, the
    # default) → no history lookup → behavior identical to before this field
    # existed (backward compat).
    session_id: Optional[str] = Field(None, description="v2 conv memory session_id (optional)")
    # Page context is deliberately separate from ``question``. The old web
    # panel prepended chart summaries to the question, which polluted routing,
    # relative-date parsing and semantic-cache matching.
    page_context: Optional[str] = Field(
        None,
        max_length=2000,
        description="页面展示上下文；仅用于回答阶段，不参与日期解析",
    )
    dimension_hints: List[str] = Field(
        default_factory=list,
        max_length=16,
        description="受控页面维度提示，如 finance/sales/trend/kpi",
    )

    @property
    def effective_question(self) -> str:
        return (self.question or self.message or DEFAULT_QUESTION).strip()


def _parse_date(s: str, field: str) -> date:
    try:
        return datetime.strptime(s, "%Y-%m-%d").date()
    except ValueError:
        raise HTTPException(status_code=400, detail=f"{field} must be YYYY-MM-DD, got {s!r}")


def _resolve_factory_window(question, locale, start_date=None, end_date=None):
    from smartbi.services.factory_charts import configured_blacklake_ask, native_period

    phrase = unconsumed_factory_period(question)
    if phrase:
        wording_locale = configured_blacklake_ask._question_locale(question, locale)
        answer, _ = native_period.rephrase_period(phrase, wording_locale)
        raise HTTPException(400, answer)
    if has_explicit_factory_product(question):
        return None, None  # The shared synthesis gate refers the user before reading any facts.
    try:
        window = factory_window(question, business_today(), locale=locale)
        if start_date and end_date:
            start, end = _parse_date(start_date, "start_date"), _parse_date(end_date, "end_date")
            if start <= end and window in ((None, None), (start, end)):
                return start, end
        elif not start_date and not end_date:
            return window
    except ValueError:
        pass
    raise HTTPException(400, localized(
        locale, "请换一种说法，只指定一个期间，例如「2026年10月」「上周」「本月」或「最近7天」。",
        "Please rephrase with one period, such as October 2026, last week, this month, or 最近7天 (the last seven days).",
        "Indica un solo periodo, ad esempio ottobre 2026, settimana scorsa, questo mese o 最近7天 (gli ultimi sette giorni).",
    ))


async def _factory_inputs(factory_id, question, locale, start_date=None, end_date=None):
    try:
        source = await production_source(factory_id)
    except Exception:
        logger.warning("Could not read configured production source", exc_info=True)
        raise HTTPException(503, localized(
            locale, "生产来源暂时无法读取，请重试。",
            "The production source is unavailable. Please try again.",
            "La fonte di produzione non è disponibile. Riprova.",
        )) from None
    return source, _resolve_factory_window(question, locale, start_date, end_date)


def _production_progress(locale):
    return localized(locale, "正在汇总生产记录…", "Summarizing production records…",
                     "Riepilogo delle registrazioni di produzione…")


def _resolve_sales_date_range(question: str, *, today: date) -> Tuple[Tuple[date, date], str]:
    """Resolve the small, domain-neutral relative-date vocabulary used by synthesis."""
    text = str(question or "")
    if "今天" in text or "今日" in text:
        return (today, today), "今天"
    if "上个月" in text or "上月" in text:
        first = today.replace(day=1)
        end = first - timedelta(days=1)
        return (end.replace(day=1), end), "上个月"
    if "两个月" in text or "两个月" in text or "俩月" in text:
        return (today - timedelta(days=59), today), "最近60天"
    import re
    match = re.search(r"最近\s*(\d+)\s*天", text)
    if match:
        days = max(1, int(match.group(1)))
        return (today - timedelta(days=days - 1), today), f"最近{days}天"
    return (None, None), ""


async def _resolve_window(
    pool, factory_id: str, start_date: Optional[str], end_date: Optional[str],
    *, question: Optional[str] = None,
) -> Tuple[date, date]:
    """Resolve the analysis window.

    Priority: pinned range (both dates) > relative-time phrase in the question
    ("这两个月" / "上个月" / "最近30天", anchored to the data's max date, not today —
    demo/historical data lives in the past) > full factory Gold data span >
    trailing 12mo. No phrase → full data span (unchanged legacy behaviour).
    """
    if start_date and end_date:
        s = _parse_date(start_date, "start_date")
        e = _parse_date(end_date, "end_date")
        if s > e:
            raise HTTPException(status_code=400, detail="start_date > end_date")
        return s, e
    try:
        dr = await data_range(pool, factory_id)
        mn, mx = dr.get("min_date"), dr.get("max_date")
        if mn and mx:
            data_min, data_max = date.fromisoformat(mn), date.fromisoformat(mx)
            # F1: honor an owner's relative-time phrase if present. Anchor to
            # data_max (reuse the ops router's battle-tested parser incl. 俩月/仨月),
            # then clamp to the available span. Phrase absent → (None,None) → full span.
            if question:
                try:
                    (rs, re_), _lbl = _resolve_sales_date_range(question, today=data_max)
                    # A bare "今天"/"今日" (single-day) is almost always an action
                    # clause ("综合看看经营，今天先做哪几家店"), NOT a request to
                    # analyze one day — the parser is tuned for sales prompts where
                    # 1 day is valid. Ignore it for multi-dim synthesis (audit A#2).
                    if rs and re_ and _lbl not in ("今天",):
                        s = max(rs, data_min)
                        e = min(re_, data_max)
                        if s <= e:
                            return s, e
                        # Parsed window has NO overlap with available data (owner
                        # asked "上个月" but no data there). Return the honest empty
                        # window — never silently substitute full history and label
                        # all-time numbers as if answering the phrase (audit A#1,
                        # 禁止降级/no-fake-data). Empty factbook → honest "no data".
                        return rs, re_
                except Exception as _rex:  # parser must never break window resolution
                    logger.warning("[synthesis] relative-window parse failed: %s", _rex)
            return data_min, data_max
    except Exception as e:
        logger.warning("[synthesis] data_range failed for %s: %s", factory_id, e)
    end = date.today()
    return end - timedelta(days=365), end


def _trusted_user_id(request: Request) -> Optional[int]:
    """Return the authenticated positive user id attached by auth middleware.

    Conversation memory must never infer identity from the request body or
    headers. A missing or malformed middleware principal disables memory for
    the request while leaving the stateless synthesis response available.
    """
    return parse_trusted_user_id(getattr(request.state, "user_id", None))


async def _lookup_conversation_history(
    pool,
    session_id: Optional[str],
    factory_id: str,
    user_id: Optional[int],
):
    """Optional read-side of P2 multi-turn memory for the HTTP endpoints below.

    Returns the bounded turns_history (list of {q, a_summary, ts} dicts, see
    ChatSessionService.upsert) if session_id is present and the session hits;
    None otherwise (no session_id, miss, or lookup error). Never raises —
    mirrors the other non-fatal chat_session_service call sites (chat.py).
    Only a READ — this endpoint has no write-back; the FE conversational flow
    (chat.py's stream handler) already looks up + writes back for its own
    session_id, and body.session_id here is for direct/Java callers that want
    the same reference-resolution benefit without owning their own writeback.
    """
    if not session_id or user_id is None or user_id <= 0:
        return None
    try:
        from smartbi.services.chat_session_service import ChatSessionService, turns_for_upload
        parent = await ChatSessionService(pool).lookup(
            session_id,
            factory_id,
            user_id=user_id,
        )
        return turns_for_upload(parent.get("turns_history"), None, include_legacy=True) if parent else None
    except Exception as e:
        logger.warning(f"[synthesis] conversation_history lookup failed (non-fatal): {e}")
        return None


async def _write_conversation_turn(
    pool,
    session_id: Optional[str],
    factory_id: str,
    user_id: Optional[int],
    query: str,
    answer: str,
    source: Optional[str] = None,
):
    if not session_id or user_id is None or user_id <= 0:
        return
    # Don't record a degraded (budget-exhausted / LLM-unavailable) turn - its
    # placeholder answer would occupy a slot in the bounded last-3-turn window and
    # evict a real answered turn, silently breaking the next pronoun follow-up.
    if source == "degraded":  # RESULT_SOURCE_DEGRADED
        return
    try:
        from smartbi.services.chat_session_service import ChatSessionService
        await ChatSessionService(pool).upsert(
            session_id=session_id,
            factory_id=factory_id,
            parent_query=(query or "")[:500],
            parent_answer_summary=answer or "",
            parent_template_code="COMPREHENSIVE_SYNTHESIS",
            user_id=user_id,
        )
    except Exception as e:
        logger.warning("[synthesis] session writeback skipped: %s", e)


def _factory_id(request: Request, override: Optional[str]) -> str:
    fid = getattr(request.state, "factory_id", None)
    if not fid:
        raise HTTPException(status_code=401, detail="tenant context not set")
    if override and override != fid:
        raise HTTPException(
            status_code=403,
            detail=f"factory_id {override!r} doesn't match JWT tenant {fid!r}",
        )
    return fid


def _reject_retired_restaurant_ai(factory_id: str) -> None:
    if is_retired_tenant(factory_id):
        raise HTTPException(status_code=410, detail="RESTAURANT_AI_RETIRED")


@router.post("/comprehensive")
async def comprehensive(request: Request, body: SynthesisRequest):
    """Non-streaming multi-dim synthesis. Returns answer + charts + plan + fact_check."""
    fid = _factory_id(request, body.factory_id)
    _reject_retired_restaurant_ai(fid)
    q = body.effective_question
    if len(q) > 500:
        raise HTTPException(status_code=400, detail="question too long (max 500 chars)")
    language = request_ai_locale(request)
    production = await is_factory_synthesis(fid)
    if production:
        require_factory_analytics(request, language)
    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(status_code=503, detail="database not available")
    if production:
        source, window = await _factory_inputs(fid, q, language, body.start_date, body.end_date)
    else:
        window = await _resolve_window(pool, fid, body.start_date, body.end_date, question=q)
    can_view_prices = await can_view_insight_prices(request)
    engine = ComprehensiveSynthesisEngine(pool, locale=language, can_view_prices=can_view_prices)
    user_id = _trusted_user_id(request)
    conversation_history = await _lookup_conversation_history(
        pool,
        body.session_id,
        fid,
        user_id,
    )
    resp = await engine.synthesize(
        fid,
        q,
        window,
        conversation_history=conversation_history,
        page_context=body.page_context,
        dimension_hints=body.dimension_hints,
        cache_scope=request_scope(request),
        allow_legacy_cache=False,
        **({"factory_production": source} if production else {}),
    )
    await _write_conversation_turn(
        pool,
        body.session_id,
        fid,
        user_id,
        (body.question or body.message or ""),
        resp.answer or "",
        resp.source,
    )
    return resp.to_dict()


@router.post("/comprehensive-stream")
async def comprehensive_stream(request: Request, body: SynthesisRequest):
    """SSE streaming multi-dim synthesis.

    Events (reuse general-analysis-stream vocabulary):
      event: status  — progress
      event: chunk   — answer text (chunked; synthesis builds the full answer
                       then streams it in fixed-size slices, same as the
                       restaurant_ops gold path)
      event: charts  — chart configs
      event: alerts  — 🔒 反回扣(anti-kickback) alerts (see
                       ComprehensiveSynthesisEngine.collect_alerts); also
                       included in the final `done` frame for a client that
                       only reads `done` (mirrors the `charts` dual-emit).
      event: done    — final summary
      event: error   — on failure
    """
    fid = _factory_id(request, body.factory_id)
    _reject_retired_restaurant_ai(fid)
    user_id = _trusted_user_id(request)
    q = body.effective_question
    if len(q) > 500:
        raise HTTPException(status_code=400, detail="question too long (max 500 chars)")

    language = request_ai_locale(request)
    messages = MESSAGES.get(language)
    production = await is_factory_synthesis(fid)
    source_error = None
    if production:
        require_factory_analytics(request, language)
        try:
            source, factory_window_value = await _factory_inputs(fid, q, language, body.start_date, body.end_date)
        except HTTPException as exc:
            if exc.status_code != 503:
                raise
            source_error = exc.detail

    def _sse(event: str, data) -> str:
        return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False, default=str)}\n\n"

    async def gen():
        t0 = time.time()
        try:
            if source_error:
                yield _sse("done", {"success": False, "answer": source_error})
                return
            pool = await get_pg_pool()
            if pool is None:
                unavailable = messages["unavailable"] if messages else "数据库暂时不可用，请稍后重试"
                if production:
                    yield _sse("done", {"success": False, "answer": unavailable})
                else:
                    yield _sse("error", unavailable)
                return
            window = (factory_window_value if production
                      else await _resolve_window(pool, fid, body.start_date, body.end_date, question=q))
            progress = messages["progress"] if messages else "正在汇总评价与经营多维数据…"
            yield _sse("status", _production_progress(language) if production else progress)
            can_view_prices = await can_view_insight_prices(request)
            engine = ComprehensiveSynthesisEngine(pool, locale=language, can_view_prices=can_view_prices)
            conversation_history = await _lookup_conversation_history(
                pool,
                body.session_id,
                fid,
                user_id,
            )
            resp = await engine.synthesize(
                fid,
                q,
                window,
                conversation_history=conversation_history,
                page_context=body.page_context,
                dimension_hints=body.dimension_hints,
                cache_scope=request_scope(request),
                allow_legacy_cache=False,
                **({"factory_production": source} if production else {}),
            )
            # Stream the (already redaction-restored) answer in fixed slices.
            answer = resp.answer or ""
            chunk_size = 40
            for i in range(0, len(answer), chunk_size):
                yield _sse("chunk", answer[i:i + chunk_size])
                # Pace the slices so the (already-computed, reconciled) answer
                # visibly types out on the client instead of arriving in one blob.
                if not production and not resp.cache_hit:
                    await asyncio.sleep(0.04)
            if resp.charts:
                yield _sse("charts", resp.charts)
            if resp.alerts:
                yield _sse("alerts", resp.alerts)
            yield _sse("done", {
                "success": not production or resp.source != "degraded",
                "answer": answer,
                "charts": resp.charts,
                "alerts": resp.alerts,
                "source": resp.source,
                "plan": resp.plan,
                "tokens": resp.tokens,
                "fact_check": resp.fact_check,
                "cacheHit": resp.cache_hit,
                **({"cacheToken": resp.cache_token} if resp.cache_token else {}),
                "processingTimeMs": int((time.time() - t0) * 1000),
            })
            await _write_conversation_turn(
                pool,
                body.session_id,
                fid,
                user_id,
                (body.question or body.message or ""),
                answer,
                resp.source,
            )
        except LocalModelBusy as exc:
            yield _sse("error", str(exc))
        except Exception as e:
            logger.exception("[synthesis] stream failed: %s", e)
            yield _sse("error", messages["unavailable"] if messages else "综合分析处理失败，请稍后重试")

    return StreamingResponse(
        gen(),
        media_type="text/event-stream",
        headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no", "Content-Language": language},
    )
