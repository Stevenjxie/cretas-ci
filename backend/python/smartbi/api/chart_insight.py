"""Chart Auto-Insight API endpoint (U4 + U1.4 permission_tier server push).

POST /api/smartbi/chart-insight

🔒 RBAC (red-line — must pass Opus review):
- factoryId + role ALWAYS extracted from the verified JWT via request.state
  (set by JWTAuthMiddleware after HS256 decode).
- The request body's factory_id field is IGNORED for all authorization decisions.
- Cross-tenant: if jwt_factory_id != body.factory_id → 403 blocked at endpoint level.
- Missing JWT → 401 (missing factory context, not authenticated).
- U1.4: permission_tier is ALWAYS derived server-side from caller_role.
  body.permission_tier is IGNORED (attacker cannot self-elevate to finance_visible).
  Finance roles → finance_visible; everyone else → finance_hidden.

Auth chain:
  1. JWTAuthMiddleware (auth_middleware.py) verifies Bearer HS256 JWT.
  2. Extracts factoryId + role from JWT claims → stores in request.state.factory_id / .role.
  3. set_factory_id(factory_id) sets the ContextVar for asyncpg RLS (tenant_ctx.py).
  4. This endpoint reads request.state.factory_id as the ONLY trusted factory identifier.
  5. U1.4: endpoint derives permission_tier from request.state.role (NOT body.permission_tier).
  6. ChartInsightService receives jwt_factory_id=trusted_factory_id + server-derived permission_tier.
  7. Service enforces cross-tenant guard internally (ctx.factory_id != jwt_factory_id → None).

No /api/smartbi/chart/ prefix bypass — this endpoint REQUIRES auth (not in PUBLIC_PREFIXES).
"""
from __future__ import annotations

import json
import logging
import re
from typing import Annotated, Any, Dict, List, Optional

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field, field_validator

from common.smartbi_analysis_cache import AnalysisCacheUnavailable, fingerprint, invalidate, request_scope
from smartbi.services.insight_price_visibility import (
    TIERED_SURFACES, can_view_insight_prices, contains_amount_label, financial_chart_scope,
    insight_tier_scope, restricted_chat_scope,
)
from common.ai_output_language import DEFAULT_AI_LOCALE, request_ai_locale
from common.locale import CONTENT_LANGUAGE
from .chart_errors import ChartInputRoute, chart_error
from smartbi.services.insights.chart_facts import chart_number
from smartbi.services.insights.chart_source import resolve_business_chart, resolve_upload_chart

logger = logging.getLogger(__name__)
router = APIRouter(tags=["Chart Auto-Insight"], route_class=ChartInputRoute)

async def _derive_permission_tier(request: Request) -> str:
    return "finance_visible" if await can_view_insight_prices(request) else "finance_hidden"


# ---------------------------------------------------------------------------
# Request / Response models
# ---------------------------------------------------------------------------

class ChartStackSeries(BaseModel):
    name: str = Field(min_length=1, max_length=256)
    values: list[Annotated[float, Field(allow_inf_nan=False)] | None] = Field(max_length=2000)


class ChartInsightRequest(BaseModel):
    """Request body for POST /api/smartbi/chart-insight.

    Note: factory_id in the body is used ONLY for the cross-tenant guard check —
    the authoritative factory_id for all DB and RBAC decisions comes from the JWT
    (request.state.factory_id), NOT this field. If body.factory_id != jwt_factory_id → 403.

    U1.4: permission_tier is NOT accepted from the body — it is always derived
    server-side from the caller's configured price access. This prevents a user from
    sending permission_tier='finance_visible' to receive finance-gated templates.
    """
    chart_type: str = Field(..., description="e.g. BAR, LINE, PIE")
    x_dim: str = Field(..., description="time|store|product|channel|category|other")
    y_metric: str = Field(..., description="revenue|quantity|margin|cost|count|pct|other")
    aggregation: str = Field("sum", description="sum|avg|max|count")
    domain: str = Field("factory", description="factory|finance|restaurant")
    data_pattern: str = Field(..., description="Canonical bucket string e.g. ranking:top-share:65-80:n4-8")
    factory_id: str = Field(..., description="Tenant ID (must match JWT factoryId; body value used for context only)")
    series_values: list[Annotated[float, Field(allow_inf_nan=False)] | None] = Field(default_factory=list, max_length=2000)
    series_labels: List[str] = Field(default_factory=list, max_length=2000)
    dataset_id: int | None = Field(default=None, gt=0)
    upload_id: int | None = Field(default=None, gt=0)
    business_query_id: str | None = Field(default=None, max_length=64)
    projected_stack: bool = False
    stack_series: list[ChartStackSeries] = Field(default_factory=list, max_length=8)
    rules_only: bool = False
    possible_total_row: bool = False
    total_indices: list[Annotated[int, Field(ge=0, lt=2000)]] = Field(default_factory=list, max_length=2000)
    series_unit: str = Field("", max_length=32, description="Explicit unit of the numeric series")
    series_metric: str = Field("", max_length=120, description="Display name of the numeric series")
    data_version: str = Field("", max_length=256, description="Source snapshot and requested date range")

    @field_validator("series_values", mode="before")
    @classmethod
    def parse_values(cls, values):
        if not isinstance(values, list) or len(values) > 2000:
            raise ValueError("Invalid series")
        parsed = [chart_number(value) if value is not None else None for value in values]
        if any(raw is not None and value is None for raw, value in zip(values, parsed)):
            raise ValueError("Invalid series value")
        return [float(value) if value is not None else None for value in parsed]


# Include accented Italian vowels (e.g. conformità) without admitting extra punctuation.
_DISPLAY_METRIC_RE = re.compile(r"^[0-9A-Za-zÀÈÉÌÒÓÙàèéìòóù_一-鿿()（）%/· -]{1,40}$")


def _display_metric(raw: str) -> str:
    """B484: 来源没有被服务端核实的图, 数值指标名只作为图下文字的显示名 (不进任何事实判断)。
    只收短的、无换行/标点注入的名字; 不合格就当没给 (回落「指标」)。"""
    text = (raw or "").strip()
    return text if _DISPLAY_METRIC_RE.fullmatch(text) else ""


# ---------------------------------------------------------------------------
# Singleton service (lazy init)
# ---------------------------------------------------------------------------
_service = None


async def _get_service():
    """Lazily create ChartInsightService singleton with the shared pool.

    U1.3 eager init: if pool is None (DB not available), we do NOT cache a
    ChartInsightService with None budget_tracker in _service.  Instead, we
    return None so the endpoint returns 503 and a subsequent call (after DB
    comes up) will re-attempt init.  This prevents caching a broken service
    singleton that would then fail with AttributeError on every call.
    """
    global _service
    if _service is None:
        try:
            from smartbi.config import get_pg_pool
            from smartbi.agent.budget_tracker import AgentBudgetTracker
            from smartbi.services.insights.chart_insight_service import (
                ChartInsightService,
                DEFAULT_PROMOTE_THRESHOLD,
            )
            import os

            pool = await get_pg_pool()
            if _service is not None:
                return _service
            if pool is None:
                # U1.3: pool not ready — do NOT cache a broken service; caller gets 503
                logger.warning(
                    "[chart-insight] _get_service: pool is None — service not initialized, "
                    "will retry on next request"
                )
                return None

            budget_tracker = AgentBudgetTracker(pool)
            # Allow per-deployment threshold override via env
            threshold = int(os.environ.get("CHART_INSIGHT_PROMOTE_THRESHOLD", DEFAULT_PROMOTE_THRESHOLD))
            _service = ChartInsightService(
                pool=pool,
                budget_tracker=budget_tracker,
                promote_threshold=threshold,
            )
        except Exception as exc:
            logger.warning("[chart-insight] service init failed: %s", exc)
            return None
    return _service


# ---------------------------------------------------------------------------
# Endpoint
# ---------------------------------------------------------------------------

@router.post("/chart-insight")
async def chart_insight(request: Request, body: ChartInsightRequest) -> Dict[str, Any]:
    """Generate or retrieve a structured chart insight (Tier 2).

    🔒 Auth: requires valid JWT Bearer token. factoryId + role are read from
    request.state (injected by JWTAuthMiddleware), NOT from the request body.

    Returns:
        {success: true, data: {finding, implication?, suggestion?, source, tier}}
        {success: true, data: null, code, message} when analysis is unavailable
        {success: false, message: "..."} on error
    """
    # ------------------------------------------------------------------
    # 🔒 Step 1: Extract trusted identity from JWT via request.state
    # ------------------------------------------------------------------
    jwt_factory_id: Optional[str] = getattr(request.state, "factory_id", None)
    caller_role: Optional[str] = getattr(request.state, "role", None)
    if not jwt_factory_id:
        return JSONResponse(
            status_code=401,
            content={
                "success": False,
                "message": "Missing authentication: no factory context found. "
                           "Please include a valid Bearer JWT token.",
                "code": "UNAUTHORIZED",
            },
        )

    # ------------------------------------------------------------------
    # 🔒 Step 2: Cross-tenant guard — body.factory_id must match JWT
    # ------------------------------------------------------------------
    if body.factory_id != jwt_factory_id:
        logger.warning(
            "[chart-insight] cross-tenant attempt: jwt=%s body=%s role=%s",
            jwt_factory_id, body.factory_id, caller_role,
        )

        return JSONResponse(
            status_code=403,
            content={
                "success": False,
                "message": "Access denied for this factory.",
                "code": "FACTORY_MISMATCH",
            },
        )
    if body.domain not in {"factory", "finance", "restaurant"}:
        return JSONResponse(
            status_code=400,
            content={
                "success": False,
                "message": "Unsupported chart domain.",
                "code": "UNSUPPORTED_DOMAIN",
            },
        )

    # ------------------------------------------------------------------
    # Step 3: Build context and call service
    # ------------------------------------------------------------------
    from smartbi.services.insights.chart_insight_service import ChartInsightContext

    # Inline upload charts may carry upload_id only. Bind the same ID to policy, evidence and cache.
    dataset_id = body.dataset_id or body.upload_id
    if dataset_id is not None:
        request.state.upload_price_scope = True
    server_permission_tier = await _derive_permission_tier(request)
    locale = request_ai_locale(request)
    stack = [(part.name, part.values) for part in body.stack_series] if body.projected_stack else []
    try:
        if body.business_query_id and not dataset_id and not body.projected_stack:
            measure = await resolve_business_chart(body.business_query_id, jwt_factory_id, caller_role,
                                                   body.data_version, body.series_labels, body.series_values)
        elif body.projected_stack:
            measure = await resolve_upload_chart(
                dataset_id, jwt_factory_id, body.series_labels, body.series_values, stack,
            ) if len(stack) >= 2 else None
        else:
            measure = await resolve_upload_chart(dataset_id, jwt_factory_id, body.series_labels, body.series_values)
    except Exception:
        logger.warning("[chart-insight] source verification unavailable")
        measure = None
    if measure and server_permission_tier == "finance_hidden" and not measure.category_verified:
        measure = None

    verified_values = [float(value) for value in measure.points] if measure and measure.points is not None else None
    if verified_values is None:
        verified_values = stack[0][1] if stack and measure is None else body.series_values
    ctx = ChartInsightContext(
        chart_type=body.chart_type if body.chart_type in {"BAR", "LINE", "PIE"} else "other",
        x_dim="time" if measure and measure.time_axis else "category",
        y_metric=measure.metric if measure else "other",
        aggregation=measure.aggregation if measure else "unknown",
        domain=body.domain,
        data_pattern="source-verified" if measure else "source-unknown",
        permission_tier=server_permission_tier,  # U1.4: server-derived, body ignored
        factory_id=jwt_factory_id,  # Use JWT factoryId, NOT body.factory_id
        series_values=verified_values,
        series_labels=body.series_labels,
        series_unit=measure.unit if measure else "",
        series_metric="" if measure else _display_metric(body.series_metric),
        data_version=f"{dataset_id or body.business_query_id or ''}:{body.data_version}",
        locale=locale,
        source_class=measure.price_class if measure else "unknown",
        rules_only=body.rules_only,
        possible_total_row=body.possible_total_row,
        total_indices=tuple(body.total_indices),
    )
    from smartbi.services.insights.chart_insight_service import InsightUnavailable, can_build_facts

    allowed = can_build_facts(ctx) and (not body.projected_stack or bool(stack))

    async def may_send():
        return allowed and await _derive_permission_tier(request) == server_permission_tier

    async def generate():
        if not await may_send():
            return None
        svc = await _get_service()
        if svc is None:
            return InsightUnavailable.SERVICE_UNAVAILABLE
        return await svc.get_insight(
            ctx,
            caller_role=caller_role,
            jwt_factory_id=jwt_factory_id,  # Pass explicitly for internal cross-tenant guard
            serve_corpus=False,  # Redis is the sole serve cache for HTTP feedback.
            may_continue=may_send,
        )

    if request.headers.get("accept") == "text/event-stream":
        from smartbi.services.insights.chart_insight_service import build_rule_preview

        async def events():
            try:
                preview = build_rule_preview(ctx)
                if preview is not None:
                    if not await may_send():
                        yield _insight_event("final", _insight_response(None, ctx.locale))
                        return
                    yield _insight_event("preview", _insight_response(preview, ctx.locale))
                result = await generate()
                yield _insight_event("final", _insight_response(result if await may_send() else None, ctx.locale))
            except Exception:
                logger.exception("[chart-insight] stream error for factory=%s", jwt_factory_id)
                yield _insight_event("final", _insight_response(InsightUnavailable.SERVICE_UNAVAILABLE, ctx.locale))

        return StreamingResponse(
            events(),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no", CONTENT_LANGUAGE: ctx.locale},
        )

    try:
        result = await generate()
        if not await may_send():
            result = None
    except Exception:
        logger.exception("[chart-insight] unexpected error for factory=%s", jwt_factory_id)
        return chart_error(500, "INTERNAL_ERROR", "Chart analysis failed.")

    if result is InsightUnavailable.SERVICE_UNAVAILABLE:
        return chart_error(503, result.value, "Chart analysis is unavailable.")
    return _insight_response(result, ctx.locale)


def _insight_event(event: str, payload: Dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"


_ITALIAN_CHART_STATUS = {
    "PERMISSION_DENIED": "Non hai accesso all’analisi di questo grafico.",
    "INSUFFICIENT_DATA": "Servono almeno due punti per il confronto.",
    "BUDGET_EXHAUSTED": "Lo stabilimento ha raggiunto il limite di analisi dei grafici.",
    "SERVICE_UNAVAILABLE": "Il servizio di analisi dei grafici non è disponibile.",
    "RESULT_UNAVAILABLE": "Per questo grafico non è disponibile un’analisi verificata.",
}

_CHINESE_CHART_STATUS = {
    "PERMISSION_DENIED": "当前账号无法查看这张图的分析。",
    "INSUFFICIENT_DATA": "这张图没有可用于分析的数据。",
    "BUDGET_EXHAUSTED": "工厂的图表分析用量已达上限。",
    "SERVICE_UNAVAILABLE": "图表分析服务暂不可用。",
    "RESULT_UNAVAILABLE": "暂时没有可核实的分析结论，请查看图表与明细。",
}


def _insight_response(result, locale: str = DEFAULT_AI_LOCALE) -> Dict[str, Any]:
    from smartbi.services.insights.chart_insight_service import InsightUnavailable

    if result is None or isinstance(result, InsightUnavailable):
        code = "PERMISSION_DENIED" if result is None else result.value
        return {
            "success": True,
            "data": None,
            "code": code,
            "message": (_CHINESE_CHART_STATUS if locale == "zh-CN" else _ITALIAN_CHART_STATUS if locale == "it-IT" else {
                "PERMISSION_DENIED": "Chart analysis access denied.",
                "INSUFFICIENT_DATA": "At least two data points are needed for comparison.",
                "BUDGET_EXHAUSTED": "The factory has reached its chart analysis usage limit.",
                "SERVICE_UNAVAILABLE": "Chart analysis service is unavailable.",
                "RESULT_UNAVAILABLE": "No verified analysis is available for this chart.",
            })[code],
        }

    return {
        "success": True,
        "data": {
            "finding": result.finding,
            "implication": result.implication,
            "suggestion": result.suggestion,
            "source": result.source,
            "tier": result.tier,
            "input_hash": result.input_hash,  # G4: corpus row key for feedback endpoint
            "cacheHit": result.cache_hit,
            **({"cacheToken": result.cache_token} if result.cache_token else {}),
        },
    }


# ---------------------------------------------------------------------------
# G4 — User feedback endpoint
# POST /api/smartbi/insight/feedback
# ---------------------------------------------------------------------------

class InsightFeedbackRequest(BaseModel):
    """Request body for POST /api/smartbi/insight/feedback.

    The frontend sends the input_hash it received in the chart-insight response
    data (or re-computes it from the same context). The vote is "up" or "down".
    factory_id must match the JWT (cross-tenant guard).
    """
    input_hash: str = Field(..., min_length=1, description="sha256 hex of corpus row input_text")
    vote: str = Field(..., description='"up" or "down"')
    factory_id: str = Field(..., description="Tenant ID — must match JWT factoryId")
    cache_token: Optional[str] = Field(default=None, max_length=97)


class AnalysisFeedbackRequest(BaseModel):
    cache_token: str = Field(pattern=r"^[a-f0-9]{64}\.[a-f0-9]{32}$")
    upload_id: Optional[int] = Field(default=None, gt=0)


@router.post("/analysis-feedback")
async def analysis_feedback(request: Request, body: AnalysisFeedbackRequest):
    """Invalidate the specific completed analysis in the caller's scope."""
    scope = request_scope(request)
    if scope is None:
        return JSONResponse(status_code=401, content={"success": False, "code": "UNAUTHORIZED"})
    if body.upload_id is not None:
        from .analysis_cache import require_feedback_upload, revoke_feedback_projection

        require_feedback_upload(body.upload_id, scope.factory)
    try:
        removed = await invalidate(scope, body.cache_token)
        if not removed:
            removed = await invalidate(restricted_chat_scope(request), body.cache_token)
        if not removed:
            # B149/B150/B648: insight and cross-sheet entries live in price-tiered scopes.
            # Only the caller's own tier is searched (fail closed: no grant -> hidden tier).
            # Feedback can omit upload_id. Look up the same tier as the generating surface.
            request.state.upload_price_scope = True
            can_view_prices = await can_view_insight_prices(request)
            request.state.upload_price_scope = False
            for surface in TIERED_SURFACES:
                removed = await invalidate(
                    insight_tier_scope(request, can_view_prices, surface), body.cache_token)
                if removed:
                    break
            if not removed and (can_view_prices or await can_view_insight_prices(request)):
                removed = await invalidate(financial_chart_scope(request), body.cache_token)
    except AnalysisCacheUnavailable:
        return JSONResponse(status_code=503, content={"success": False, "code": "CACHE_UNAVAILABLE"})
    if body.upload_id is not None:
        removed = revoke_feedback_projection(body.upload_id, scope, body.cache_token) or removed
    if not removed:
        return JSONResponse(status_code=404, content={"success": False, "code": "ANALYSIS_NOT_FOUND"})
    return {"success": True, "data": {"invalidated": True}}


# SQL: fetch the row to verify existence + read current metadata
_FEEDBACK_FETCH_SQL = """
    SELECT id, quality, metadata
    FROM smart_bi_distillation_samples
    WHERE input_hash = $1 AND factory_id = $2 AND source = 'chart_insight'
    LIMIT 1
"""

# SQL: update metadata + optionally demote quality
_FEEDBACK_UPDATE_SQL = """
    UPDATE smart_bi_distillation_samples
    SET metadata = $1::jsonb,
        quality  = $2
    WHERE input_hash = $3 AND factory_id = $4 AND source = 'chart_insight'
"""


@router.post("/insight/feedback")
async def insight_feedback(request: Request, body: InsightFeedbackRequest) -> Dict[str, Any]:
    """Record 👍/👎 user feedback for a served corpus insight (G4).

    🔒 Auth: requires valid JWT Bearer token. factory_id cross-check enforced.

    Vote logic:
      👎 down: increment metadata.feedback_down; if feedback_down >= 2 → demote
               quality to min(current_quality, 2) so the row is excluded from
               training export AND skipped by the serve-path.
      👍 up:   increment metadata.feedback_up (positive signal; does NOT inflate
               quality above the row's gate value — feedback records signal only).

    Returns:
        {success: true,  data: {feedback_recorded: true, new_quality: int, vote: str}}
        {success: false, message: "..."} — explicit on row-not-found or bad vote
    """
    # ------------------------------------------------------------------
    # 🔒 Auth: extract JWT identity
    # ------------------------------------------------------------------
    jwt_factory_id: Optional[str] = getattr(request.state, "factory_id", None)
    if not jwt_factory_id:
        return JSONResponse(
            status_code=401,
            content={
                "success": False,
                "message": "Missing authentication: no factory context found.",
                "code": "UNAUTHORIZED",
            },
        )

    # Cross-tenant guard
    if body.factory_id != jwt_factory_id:
        logger.warning(
            "[insight-feedback] cross-tenant attempt: jwt=%s body=%s",
            jwt_factory_id, body.factory_id,
        )
        return JSONResponse(
            status_code=403,
            content={
                "success": False,
                "message": (
                    f"Access denied: your JWT identifies factory '{jwt_factory_id}', "
                    f"but the request body specifies '{body.factory_id}'."
                ),
                "code": "FACTORY_MISMATCH",
            },
        )

    # Validate vote
    vote = body.vote.lower().strip()
    if vote not in ("up", "down"):
        return JSONResponse(
            status_code=400,
            content={
                "success": False,
                "message": f"Invalid vote '{body.vote}': must be 'up' or 'down'.",
                "code": "INVALID_VOTE",
            },
        )

    from smartbi.services.insights.chart_insight_service import chart_analysis_scope

    permission_tier = await _derive_permission_tier(request)
    locale = request_ai_locale(request)
    scope = chart_analysis_scope(jwt_factory_id, permission_tier, locale)

    async def invalidate_requested():
        return await invalidate(scope, body.cache_token, input_hash=body.input_hash)

    async def feedback_without_corpus():
        if vote == "down" and body.cache_token and await invalidate_requested():
            return {"success": True, "data": {"feedback_recorded": True, "vote": vote, "invalidated": True}}
        return {"success": False, "message": "分析结果不存在或已更新", "code": "ROW_NOT_FOUND"}

    # ------------------------------------------------------------------
    # DB update
    # ------------------------------------------------------------------
    svc = await _get_service()
    if svc is None or svc._pool is None:
        if vote == "down" and body.cache_token:
            try:
                return await feedback_without_corpus()
            except AnalysisCacheUnavailable:
                return _feedback_cache_unavailable()
        return JSONResponse(
            status_code=503,
            content={
                "success": False,
                "message": "Feedback service unavailable (pool not initialized)",
                "code": "SERVICE_UNAVAILABLE",
            },
        )

    pool = svc._pool
    try:
        import json as _json

        async with pool.acquire() as conn:
            row = await conn.fetchrow(_FEEDBACK_FETCH_SQL, body.input_hash, jwt_factory_id)
            if row is None:
                return await feedback_without_corpus()

            current_quality: int = int(row["quality"] or 5)
            raw_meta = row["metadata"]
            try:
                meta_dict: Dict[str, Any] = (
                    raw_meta if isinstance(raw_meta, dict) else (
                        _json.loads(raw_meta) if raw_meta else {}
                    )
                )
            except Exception:
                meta_dict = {}

            if meta_dict.get("permission_tier") not in (None, permission_tier):
                return {"success": False, "code": "ROW_NOT_FOUND", "message": "分析结果不存在"}
            if meta_dict.get("locale", DEFAULT_AI_LOCALE) != locale:
                return {"success": False, "code": "ROW_NOT_FOUND", "message": "分析结果不存在"}

            # A retry after a Redis failure must not count the same vote twice.
            duplicate = False
            if vote == "down":
                vote_id = fingerprint((getattr(request.state, "user_id", None), body.cache_token or body.input_hash))
                prior = meta_dict.get("recent_downvotes")
                recent = prior if isinstance(prior, list) else []
                duplicate = vote_id in recent
                if not duplicate:
                    meta_dict["feedback_down"] = int(meta_dict.get("feedback_down", 0)) + 1
                    meta_dict["recent_downvotes"] = [*recent[-31:], vote_id]
                meta_dict["cache_invalidated"] = True
            else:
                meta_dict["feedback_up"] = int(meta_dict.get("feedback_up", 0)) + 1

            # Demote logic (G4):
            # If 👎 count reaches the threshold → set quality = min(quality, 2)
            # quality 2 is below the training export gate (q>=4) AND below the
            # census quality threshold, so this row stops polluting future training.
            new_quality = current_quality
            feedback_down = int(meta_dict.get("feedback_down", 0))
            if vote == "down" and feedback_down >= 2:
                new_quality = min(current_quality, 2)
                meta_dict["demoted_by_feedback"] = True
                logger.info(
                    "[insight-feedback] demoting corpus row input_hash=%s... "
                    "feedback_down=%d → quality %d→%d",
                    body.input_hash[:12], feedback_down, current_quality, new_quality,
                )

            if not duplicate:
                meta_json = _json.dumps(meta_dict, ensure_ascii=False)
                await conn.execute(_FEEDBACK_UPDATE_SQL, meta_json, new_quality, body.input_hash, jwt_factory_id)

        if vote == "down":
            await invalidate_requested()

        logger.info(
            "[insight-feedback] recorded vote=%s input_hash=%s... factory=%s "
            "new_quality=%d feedback_down=%d feedback_up=%d",
            vote, body.input_hash[:12], jwt_factory_id, new_quality,
            int(meta_dict.get("feedback_down", 0)),
            int(meta_dict.get("feedback_up", 0)),
        )
        return {
            "success": True,
            "data": {
                "feedback_recorded": True,
                "vote": vote,
                "new_quality": new_quality,
            },
            "message": "感谢反馈",
        }

    except AnalysisCacheUnavailable:
        return _feedback_cache_unavailable()
    except Exception as exc:
        logger.exception("[insight-feedback] unexpected error for input_hash=%s", body.input_hash[:16])
        return JSONResponse(
            status_code=500,
            content={
                "success": False,
                "message": f"Internal error recording feedback: {exc}",
                "code": "INTERNAL_ERROR",
            },
        )


def _feedback_cache_unavailable():
    return JSONResponse(status_code=503, content={
        "success": False, "code": "CACHE_UNAVAILABLE", "message": "分析缓存暂不可用，请重试",
    })
