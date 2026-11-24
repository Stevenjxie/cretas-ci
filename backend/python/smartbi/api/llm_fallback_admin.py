"""LLM fallback log admin endpoints.

GET  /api/smartbi/admin/fallback-log/stats?days=30
GET  /api/smartbi/admin/fallback-log/recent?limit=100
GET  /api/smartbi/admin/fallback-log/by-similarity?query=xxx&limit=10
POST /api/smartbi/admin/fallback-log/{log_id}/feedback  (value, comment)

Dashboard reads require platform administration. Feedback POST is used by
AIQuery.vue's 👍/👎 buttons and requires an authenticated factory.
"""
from __future__ import annotations

import logging
from typing import Any, Dict, Optional

from fastapi import APIRouter, HTTPException, Query, Request
from pydantic import BaseModel, Field

from common.tenant_identity import caller_factory
from smartbi.api._platform_telemetry import PlatformTelemetryReader
from smartbi.config import get_pg_pool
from smartbi.services.llm_fallback_logger import update_feedback, get_embedding
from smartbi.tenant_ctx import INTERNAL_SENTINEL

logger = logging.getLogger(__name__)
router = APIRouter()


class FeedbackRequest(BaseModel):
    value: int = Field(..., description="1 = 👍, -1 = 👎, 0 = neutral")
    comment: Optional[str] = Field(None, description="Optional free-form text")


@router.get("/stats")
async def stats(read: PlatformTelemetryReader, days: int = Query(30, ge=1, le=90)) -> Dict[str, Any]:
    """Time-bucketed counts + feedback rate for the admin dashboard."""
    async with read() as conn:
        summary = await conn.fetchrow(
            """SELECT
                 COUNT(*) AS total,
                 COUNT(*) FILTER (WHERE user_feedback = 1) AS thumbs_up,
                 COUNT(*) FILTER (WHERE user_feedback = -1) AS thumbs_down,
                 COUNT(*) FILTER (WHERE user_feedback IS NOT NULL) AS feedback_total,
                 AVG(total_wall_ms)::int AS avg_total_ms,
                 COUNT(DISTINCT factory_id) AS distinct_factories
               FROM smart_bi_llm_fallback_log
               WHERE created_at >= NOW() - make_interval(days => $1)""",
            days,
        )
        daily = await conn.fetch(
            """SELECT DATE_TRUNC('day', created_at) AS day, COUNT(*) AS n
               FROM smart_bi_llm_fallback_log
               WHERE created_at >= NOW() - make_interval(days => $1)
               GROUP BY day ORDER BY day ASC""",
            days,
        )
    return {
        "days": days,
        "summary": dict(summary) if summary else {},
        "daily_counts": [
            {"day": r["day"].isoformat(), "n": r["n"]} for r in daily
        ],
    }


@router.get("/recent")
async def recent(read: PlatformTelemetryReader, limit: int = Query(100, ge=1, le=500)) -> Dict[str, Any]:
    """Most recent fallback entries — for spot-checking answer quality."""
    async with read() as conn:
        rows = await conn.fetch(
            """SELECT id, query, factory_id, upload_id,
                      LEFT(answer, 300) AS answer_preview,
                      user_feedback, total_wall_ms, created_at
               FROM smart_bi_llm_fallback_log
               ORDER BY created_at DESC LIMIT $1""",
            limit,
        )
    return {"count": len(rows), "rows": [dict(r) for r in rows]}


@router.get("/by-similarity")
async def by_similarity(
    read: PlatformTelemetryReader,
    query: str = Query(..., min_length=2),
    limit: int = Query(10, ge=1, le=50),
) -> Dict[str, Any]:
    """Given a new query, find historical fallback entries with similar
    embeddings. Preview of what Phase 3 RAG retrieval will do."""
    emb = await get_embedding(query)
    if not emb:
        raise HTTPException(503, "embedding service unavailable")
    emb_literal = f"[{','.join(str(x) for x in emb)}]"
    async with read() as conn:
        rows = await conn.fetch(
            """SELECT id, query, factory_id,
                      LEFT(answer, 300) AS answer_preview,
                      user_feedback, total_wall_ms, created_at,
                      1 - (query_embedding <=> $1::vector) AS similarity
               FROM smart_bi_llm_fallback_log
               WHERE query_embedding IS NOT NULL
               ORDER BY query_embedding <=> $1::vector ASC
               LIMIT $2""",
            emb_literal, limit,
        )
    return {"query": query, "count": len(rows), "rows": [dict(r) for r in rows]}


@router.post("/{log_id}/feedback")
async def feedback(
    log_id: int, req: FeedbackRequest, http_request: Request,
) -> Dict[str, Any]:
    """FE calls this when user clicks 👍/👎.

    Scopes the update to the caller's factory_id so user A of factory X
    can't overwrite feedback on logs owned by factory Y. This signal
    feeds RAG + template promotion in later phases — cross-tenant
    poisoning is a real concern.

    Returns 404 if no row matches (wrong id or wrong factory).
    Returns 500 if the DB call itself fails (update_feedback raises).
    """
    factory_id = caller_factory(http_request)
    if factory_id.strip().upper() in {"", "PLATFORM", INTERNAL_SENTINEL.upper()}:
        raise HTTPException(403, "Factory context required for feedback")
    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(500, "PG pool unavailable")
    try:
        ok = await update_feedback(
            pool, log_id, req.value, req.comment, factory_id=factory_id
        )
    except Exception as e:
        logger.error(f"[feedback] DB error on id={log_id}: {e}")
        raise HTTPException(500, "database error")
    if not ok:
        raise HTTPException(
            404, f"log id {log_id} not found or not owned by your factory"
        )
    return {"ok": True, "log_id": log_id, "value": req.value}
