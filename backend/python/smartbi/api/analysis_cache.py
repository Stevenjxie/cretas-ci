"""
Analysis Cache API

Provides GET/POST/DELETE endpoints for persisting and retrieving
enrichment results (charts, KPIs, AI analysis) per upload_id.
Enables cache-first loading on the frontend (< 1s vs 30-40s).

Apr 25 2026 (Task C / PROD-1 fix): added /precompute-cache/{upload_id}
endpoint that computes the cheap part of enrichment (KPI summary via
quick_summary, no LLM) and persists as a "partial" enrichment_cache row.
Called by Java γ-2c afterCommit hook on every successful upload, so
200K-row uploads no longer hit the 120s axios timeout on first visit.
The full enrichment (LLM-driven charts + AI insights) still runs lazily
when the user opens the page, but KPIs render in <1s from the partial
cache while LLM enrichment proceeds in the background.

Apr 25 2026 (P3 architecture cleanup): extended the precompute helper to
ALSO populate smart_bi_pg_field_definitions.statistics with per-numeric-
column mean/min/max/sum stats, then re-run infer_agg_strategy with the
freshly populated stats so rating columns (星级分/口味分/服务分/...) get
'mean' agg_strategy in DB. Eliminates the empty-statistics regression
that forced the Apr 24 dual-source design (live-mean fallback in
compute_quick_summary, commit ce30773d9). Single-source-of-truth: the
DB column drives all agg decisions; the live fallback is now defense-
in-depth only.
"""

import json
import logging
from datetime import datetime
from typing import Any, Dict, List, Optional

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field
from common.smartbi_analysis_cache import AnalysisScope, is_revoked, request_scope

from smartbi.database.connection import get_db_context, is_postgres_enabled
from smartbi.database.models import SmartBiPgAnalysisResult, SmartBiPgExcelUpload, SmartBiPgFieldDefinition
from smartbi.services import dashboard_price_projection as price_projection
from smartbi.services.insight_price_visibility import contains_amount, redact_amounts

logger = logging.getLogger(__name__)
router = APIRouter()


# ─── Request / Response Models ───────────────────────────────────

class SaveCacheRequest(BaseModel):
    # Ignored for authorization: the owning factory always comes from the login token.
    # Kept optional so older web-admin builds that still send it keep working.
    factory_id: Optional[str] = None
    charts: Optional[List[Dict[str, Any]]] = None
    kpiSummary: Optional[Dict[str, Any]] = None
    aiAnalysis: Optional[str] = None
    aiCacheToken: Optional[str] = Field(default=None, max_length=97)
    structuredAI: Optional[Dict[str, Any]] = None
    financialMetrics: Optional[Dict[str, Any]] = None


# ─── Tenant gate ──────────────────────────────────────────────────
# 2026-10-22: these routes used to sit in PUBLIC_PREFIXES and filtered only by
# upload_id, so anyone on the internet could read, overwrite or delete any
# factory's cached charts / KPIs / AI analysis by counting upload ids.
# Now they require a login and the upload must belong to the caller's factory.
# Unknown and foreign uploads both answer 404 so ids cannot be probed.

def _caller_factory(request: Request) -> str:
    factory_id = getattr(request.state, "factory_id", None)
    if not factory_id:
        raise HTTPException(status_code=401, detail="Authenticated tenant identity required")
    return str(factory_id)


def _require_own_upload(db, upload_id: int, factory_id: str, *, lock: bool = False) -> None:
    query = db.query(SmartBiPgExcelUpload.id).filter(
        SmartBiPgExcelUpload.id == upload_id,
        SmartBiPgExcelUpload.factory_id == factory_id,
    )
    if lock:
        query = query.with_for_update()
    if query.first() is None:
        raise HTTPException(status_code=404, detail="upload not found")


def require_feedback_upload(upload_id: int, factory_id: str) -> None:
    if is_postgres_enabled():
        with get_db_context() as db:
            _require_own_upload(db, upload_id, factory_id)


def revoke_feedback_projection(upload_id: int, scope: AnalysisScope, token: str) -> bool:
    """Retain a workbook vote when its saved result outlives the shared cache."""
    if not is_postgres_enabled():
        return False
    with get_db_context() as db:
        _require_own_upload(db, upload_id, scope.factory, lock=True)
        row = db.query(SmartBiPgAnalysisResult).filter_by(
            upload_id=upload_id, factory_id=scope.factory, analysis_type="enrichment_cache",
        ).first()
        if row is None:
            return False
        document = dict(row.analysis_result or {})
        scoped_ai = dict(document.get("aiByScope") or {})
        for tier in (scope.prefix, scope.prefix + _HIDDEN_TIER):
            ai = scoped_ai.get(tier, {})
            if ai.get("aiCacheToken") == token:
                scoped_ai[tier] = {**ai, "revokedToken": token}
                row.analysis_result = {**document, "aiByScope": scoped_ai}
                return True
        return False


# A caller without price access keeps its own text and charts beside the shared ones: the same role can hold price
# access a moment later (grant, outage of the permission check), and must then find its full analysis untouched.
_HIDDEN_TIER = ":price-hidden"
_RESTRICTED_VIEW = "restrictedView"
_SHARED = ("charts", "chartConfig", "kpiSummary", "financialMetrics")


def _redacted(node: Any) -> Any:
    """Text written without price access: a count stays, an explicit amount is masked."""
    if isinstance(node, dict):
        return {key: None if price_projection.names_money(key) else _redacted(value)
                for key, value in node.items()}
    if isinstance(node, list):
        return [_redacted(item) for item in node]
    return redact_amounts(node) if isinstance(node, str) and contains_amount(node) else node


def _restricted_ai(own: Dict[str, Any]) -> Dict[str, Any]:
    if own:
        return {**own, **{key: _redacted(own[key]) for key in ("aiAnalysis", "structuredAI") if key in own}}
    # A priced narrative can contain bare figures with no currency label. Never reuse it across tiers.
    return {}


def _restricted_result(result: Dict[str, Any], monetary_names: set[str], scope: Optional[AnalysisScope]) -> Dict[str, Any]:
    """A copy for a caller without price access; the stored document is not touched."""
    # Unscoped legacy browser projections cannot be attributed to this role.
    saved = (result.get(_RESTRICTED_VIEW) or {}).get(scope.prefix, {}) if scope else {}
    charts = result.get("charts") or saved.get("charts")
    summary = price_projection.restrict_summary(result.get("kpiSummary") or saved.get("kpiSummary"), monetary_names)
    blocked = monetary_names.union(name.strip() for name in (summary or {}).get("maskedColumns", [])
                                   if isinstance(name, str))
    kept = [chart for chart in charts if price_projection.operating_chart(chart, blocked=blocked)] if charts else charts
    return {
        "charts": kept,
        "kpiSummary": summary,
        "chartConfig": price_projection.first_chart_config(kept),
    }


# ─── GET: Load cached enrichment result ──────────────────────────

@router.get("/analysis-cache/{upload_id}")
async def get_analysis_cache(upload_id: int, request: Request):
    """
    Retrieve cached enrichment result for a given upload_id.
    Merges chart_recommendation + insight_generation + kpi_calculation records
    into a single response that matches the frontend EnrichResult shape.
    """
    factory_id = _caller_factory(request)
    if not is_postgres_enabled():
        return {"success": False, "cached": False, "message": "PostgreSQL not enabled"}

    try:
        with get_db_context() as db:
            _require_own_upload(db, upload_id, factory_id)
            rows = db.query(SmartBiPgAnalysisResult).filter(
                SmartBiPgAnalysisResult.upload_id == upload_id,
                SmartBiPgAnalysisResult.factory_id == factory_id,
                SmartBiPgAnalysisResult.analysis_type.in_([
                    "enrichment_cache"
                ])
            ).all()

            if not rows:
                return {"success": False, "cached": False}

            # We store all enrichment data in a single "enrichment_cache" record
            row = rows[0]
            result = dict(row.analysis_result or {})
            cached_at = row.created_at.isoformat() if row.created_at else None
            field = SmartBiPgFieldDefinition
            monetary_names = price_projection.monetary_fields(db.query(
                field.original_name, field.standard_name, field.field_type, field.semantic_type, field.format_pattern,
            ).join(SmartBiPgExcelUpload, field.upload_id == SmartBiPgExcelUpload.id).filter(
                field.upload_id == upload_id, SmartBiPgExcelUpload.factory_id == factory_id,
            ).all())

        platform = price_projection.platform_reader(request)
        # A platform reader may see the existing chart facts, but does not adopt a factory role's AI cache scope.
        scope = None if platform else request_scope(request)
        scoped_ai = result.get("aiByScope") or {}
        own: Dict[str, Any] = {}
        if scoped_ai:
            ai = scoped_ai.get(scope.prefix, {}) if scope else {}
            own = scoped_ai.get(scope.prefix + _HIDDEN_TIER, {}) if scope else {}
            missing = not ai
        else:
            # Older documents did not identify the role that generated the AI text.
            ai = {}
            missing = bool(result.get("aiAnalysis") or result.get("structuredAI") or result.get("aiCacheToken"))
        # B150 选 A / Steve 12-09: a platform account sees uploaded-table amounts masked, the same as the
        # row data (Java InsightPriceAccess) and quick-summary. Only the dashboard keeps its platform exception.
        request.state.upload_price_scope = True
        visible = False if platform else await price_projection.amounts_visible(request)
        if not visible:
            ai = _restricted_ai(own)
            # Text left out for its amounts is not finished work for this caller: it still needs its own.
            missing = not ai and (missing or bool(scoped_ai))
            result = {**_restricted_result(result, monetary_names, scope), "_partial": result.get("_partial")}
        token = ai.get("aiCacheToken")
        invalidated = bool(token) and (
            token == ai.get("revokedToken") or await is_revoked(scope, token)
        )
        return {
            "success": True,
            "cached": True,
            "cachedAt": cached_at,
            "charts": result.get("charts"),
            "kpiSummary": result.get("kpiSummary"),
            "aiAnalysis": None if invalidated else ai.get("aiAnalysis"),
            "aiCacheToken": None if invalidated else token,
            "structuredAI": None if invalidated else ai.get("structuredAI"),
            "financialMetrics": result.get("financialMetrics"),
            "chartConfig": result.get("chartConfig"),
            "_partial": bool(invalidated or missing or (not scoped_ai and result.get("_partial"))),
            **({} if visible else {price_projection.HIDDEN_MARKER: True}),
        }

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Failed to get analysis cache for upload {upload_id}: {e}", exc_info=True)
        return {"success": False, "cached": False, "message": "处理失败，请稍后重试"}


# ─── POST: Save enrichment result to cache ───────────────────────

@router.post("/analysis-cache/{upload_id}")
async def save_analysis_cache(upload_id: int, body: SaveCacheRequest, request: Request):
    """
    Merge non-empty shared fields into the upload's JSONB cache.
    Null, {} and [] are frontend placeholders. To clear the cache, use
    DELETE /analysis-cache/{upload_id} (refresh analysis).
    """
    factory_id = _caller_factory(request)
    if body.factory_id and body.factory_id != factory_id:
        raise HTTPException(status_code=403, detail="cross-tenant access denied")
    if not is_postgres_enabled():
        return {"success": False, "message": "PostgreSQL not enabled"}

    try:
        scope = request_scope(request)
        ai = body.model_dump(include={"aiAnalysis", "aiCacheToken", "structuredAI"}, exclude_none=True)

        request.state.upload_price_scope = True
        visible = await price_projection.amounts_visible(request)
        with get_db_context() as db:
            _require_own_upload(db, upload_id, factory_id, lock=True)
            existing = db.query(SmartBiPgAnalysisResult).filter(
                SmartBiPgAnalysisResult.upload_id == upload_id,
                SmartBiPgAnalysisResult.factory_id == factory_id,
                SmartBiPgAnalysisResult.analysis_type == "enrichment_cache"
            ).first()
            previous = (existing.analysis_result or {}) if existing else {}
            payload = dict(previous)
            if visible:
                shared = body.model_dump(include=set(_SHARED))
                changes = {key: value for key, value in shared.items() if value}
                payload.update(changes)
                if "charts" in changes:
                    payload["chartConfig"] = changes["charts"][0].get("config")
                # Only a real chart or KPI update makes role-specific fallbacks stale.
                if "charts" in changes or "kpiSummary" in changes:
                    payload.pop(_RESTRICTED_VIEW, None)
                # Only a complete pair can retire the precompute flag. Scoped AI below
                # always restores it for readers predating role-scoped results.
                if payload.get("charts") and payload.get("kpiSummary"):
                    payload.pop("_partial", None)
            else:
                # A restricted caller only holds a projected view: the shared document stays exactly as stored, and
                # what this caller built is kept apart for the next caller like it.
                view = {key: value for key, value in (("charts", body.charts), ("kpiSummary", body.kpiSummary)) if value}
                if view and scope and not payload.get("charts"):
                    views = dict(previous.get(_RESTRICTED_VIEW) or {})
                    views[scope.prefix] = {**views.get(scope.prefix, {}), **view}
                    payload[_RESTRICTED_VIEW] = views
                if not any(payload.get(key) for key in _SHARED):
                    payload["_partial"] = True
            tier = scope.prefix + ("" if visible else _HIDDEN_TIER) if scope else None
            scoped_ai = dict(previous.get("aiByScope") or {})
            if tier and ai:
                revoked_token = scoped_ai.get(tier, {}).get("revokedToken")
                if revoked_token:
                    ai["revokedToken"] = revoked_token
                scoped_ai[tier] = ai
            if scoped_ai:
                payload["aiByScope"] = scoped_ai
                if visible:
                    # A legacy top-level answer has no owner. Never carry it into
                    # a scoped document that an older reader might open.
                    for key in ("aiAnalysis", "aiCacheToken", "structuredAI"):
                        payload.pop(key, None)
                # Older versions only read top-level AI fields. Ask them to
                # enrich again if a rollback encounters this scoped document.
                payload["_partial"] = True

            if existing:
                existing.analysis_result = payload
                existing.factory_id = factory_id
                existing.created_at = datetime.utcnow()
                logger.info(f"Updated enrichment cache for upload {upload_id}")
            else:
                record = SmartBiPgAnalysisResult(
                    factory_id=factory_id,
                    upload_id=upload_id,
                    analysis_type="enrichment_cache",
                    analysis_result=payload,
                )
                db.add(record)
                logger.info(f"Created enrichment cache for upload {upload_id}")

        return {"success": True}

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Failed to save analysis cache for upload {upload_id}: {e}", exc_info=True)
        return {"success": False, "message": "处理失败，请稍后重试"}


# ─── DELETE: Invalidate cache (for "refresh analysis") ──────────

@router.delete("/analysis-cache/{upload_id}")
async def delete_analysis_cache(upload_id: int, request: Request):
    """
    Delete all cached enrichment results for an upload_id.
    Called when the user clicks "刷新分析" to force re-enrichment.
    """
    factory_id = _caller_factory(request)
    if not is_postgres_enabled():
        return {"success": False, "message": "PostgreSQL not enabled"}

    try:
        with get_db_context() as db:
            _require_own_upload(db, upload_id, factory_id, lock=True)
            deleted = db.query(SmartBiPgAnalysisResult).filter(
                SmartBiPgAnalysisResult.upload_id == upload_id,
                SmartBiPgAnalysisResult.factory_id == factory_id,
                SmartBiPgAnalysisResult.analysis_type == "enrichment_cache"
            ).delete()
            logger.info(f"Deleted {deleted} cache record(s) for upload {upload_id}")

        return {"success": True, "deleted": deleted}

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Failed to delete analysis cache for upload {upload_id}: {e}", exc_info=True)
        return {"success": False, "message": "处理失败，请稍后重试"}


# ─── Shared precompute helper (callable from materialized_analytics route) ──

async def precompute_enrichment_cache_for_upload(
    upload_id: int, factory_id: str
) -> Dict[str, Any]:
    """Pre-materialize KPI-only enrichment_cache for a given upload.

    Apr 25 2026 (Task C / PROD-1 fix). Idempotent. Pure compute (no LLM).
    Lives here next to the rest of the cache CRUD so the persistence
    shape stays consistent with save_analysis_cache. The HTTP route is
    on materialized_analytics.router (which is JWT/X-Factory-Id
    protected); it was placed there while analysis_cache.router was public
    (it now requires a login too, 2026-10-22).

    Apr 25 2026 (P3 architecture cleanup): also populates
    smart_bi_pg_field_definitions.statistics + re-runs infer_agg_strategy
    so 'mean' for rating cols ends up in DB rather than relying on the
    live fallback in compute_quick_summary. Order:
      1. compute_quick_summary (uses current persisted agg_strategy)
      2. extract per-numeric-col {mean, min, max, sum, nullCount, uniqueCount}
      3. UPDATE field_def.statistics (single transaction)
      4. re-run infer_agg_strategy(name, semantic_type, is_measure, statistics);
         UPDATE field_def.agg_strategy where it changed
      5. if any agg_strategy flipped, recompute summary so cached
         kpiSummary reflects the new aggregation choice
      6. persist enrichment_cache as before

    Returns the response body dict (success, cached, partial, ...).
    Caller is responsible for tenant gating (factory_id ↔ upload check).
    """
    if not is_postgres_enabled():
        return {"success": False, "message": "PostgreSQL not enabled"}

    # Lazy import to avoid circular deps at module load time.
    from smartbi.api.insight import (
        compute_quick_summary,
        _load_upload_data,
        _load_agg_strategy_map,
    )
    from smartbi.config import get_pg_pool
    from smartbi.services.field_classifier import infer_agg_strategy

    data = await _load_upload_data(upload_id, factory_id=factory_id)
    if not data:
        logger.info(f"[precompute-cache] upload {upload_id} has no data, skipping")
        return {
            "success": False,
            "cached": False,
            "message": "upload has no rows",
        }

    agg_by_name = await _load_agg_strategy_map(upload_id, factory_id=factory_id)

    # Pure compute — no LLM, no further DB I/O.
    summary = compute_quick_summary(data, agg_by_name)
    if not summary.get("success"):
        return {
            "success": False,
            "cached": False,
            "message": summary.get("message") or "summary failed",
        }

    # ── P3 cleanup: populate statistics + re-classify agg_strategy ───
    # Build a per-column stats map from compute_quick_summary's per-column
    # output. Only numeric columns have meaningful stats (mean/min/max);
    # non-numeric cols don't produce these keys so they're filtered out.
    stats_by_name: Dict[str, Dict[str, Any]] = {}
    for col_info in summary.get("columns", []):
        col_name = col_info.get("name")
        if not col_name:
            continue
        # Only persist when at least one numeric stat was produced.
        col_mean = col_info.get("mean")
        col_min = col_info.get("min")
        col_max = col_info.get("max")
        if col_mean is None and col_min is None and col_max is None:
            continue
        stats_by_name[col_name] = {
            "mean": col_mean,
            "min": col_min,
            "max": col_max,
            "sum": col_info.get("sum"),
            "nullCount": col_info.get("nullCount"),
            "uniqueCount": col_info.get("uniqueCount"),
        }

    agg_strategy_changes: List[Dict[str, Any]] = []
    new_agg_by_name = dict(agg_by_name)  # mutable copy for re-summary
    pool = await get_pg_pool() if stats_by_name else None
    if pool is not None and stats_by_name:
        try:
            # Load field_def rows once so we can both persist statistics and
            # re-derive agg_strategy in one round-trip per upload.
            async with pool.acquire() as conn:
                field_rows = await conn.fetch(
                    """SELECT original_name, field_type, semantic_type,
                              is_measure, agg_strategy
                       FROM smart_bi_pg_field_definitions
                       WHERE upload_id = $1""",
                    int(upload_id),
                )

                async with conn.transaction():
                    for fr in field_rows:
                        name = fr["original_name"]
                        if name not in stats_by_name:
                            continue
                        new_stats = stats_by_name[name]

                        # 1. Persist statistics JSONB
                        await conn.execute(
                            """UPDATE smart_bi_pg_field_definitions
                               SET statistics = $1::jsonb
                               WHERE upload_id = $2 AND original_name = $3""",
                            json.dumps(new_stats),
                            int(upload_id), name,
                        )

                        # 2. Re-derive agg_strategy with the new stats. Use the
                        # PERSISTED is_measure / semantic_type (γ-1c reclassify
                        # has already run, so these are authoritative). Falling
                        # back to classify_column would risk reverting role
                        # decisions made by reclassify with finer context.
                        new_agg = infer_agg_strategy(
                            name=name,
                            semantic_type=fr["semantic_type"],
                            is_measure=bool(fr["is_measure"]),
                            statistics=new_stats,
                        )
                        old_agg = fr["agg_strategy"] or "sum"
                        if new_agg != old_agg:
                            await conn.execute(
                                """UPDATE smart_bi_pg_field_definitions
                                   SET agg_strategy = $1
                                   WHERE upload_id = $2 AND original_name = $3""",
                                new_agg,
                                int(upload_id), name,
                            )
                            agg_strategy_changes.append({
                                "name": name,
                                "old": old_agg,
                                "new": new_agg,
                            })
                            new_agg_by_name[name] = new_agg
        except Exception as e:
            # Stats persistence is a nice-to-have; don't block the cache write.
            logger.warning(
                f"[precompute-cache] stats/agg persistence failed for upload "
                f"{upload_id} (continuing with cache write): {e}"
            )

    # If any agg_strategy flipped (e.g. rating cols 'sum' → 'mean'), recompute
    # the summary so the cached kpiSummary reflects the new aggregation. This
    # avoids a stale 'sum' summary surviving in cache after the DB has been
    # corrected.
    if agg_strategy_changes:
        logger.info(
            f"[precompute-cache] upload {upload_id}: agg_strategy changed for "
            f"{len(agg_strategy_changes)} cols (e.g. {agg_strategy_changes[:3]}), "
            "recomputing summary"
        )
        summary = compute_quick_summary(data, new_agg_by_name)
        if not summary.get("success"):
            # Defensive: shouldn't happen since first call succeeded with same
            # data, but guard anyway.
            logger.warning(
                f"[precompute-cache] upload {upload_id}: recompute failed, "
                "cache will reflect pre-update agg"
            )
            summary = compute_quick_summary(data, agg_by_name)  # fall back

    # Persist as enrichment_cache row with only kpiSummary populated.
    # _partial=true tells the FE that LLM-driven fields are missing and
    # the regular enrichment pipeline should still run to fill them.
    kpi_summary = {
        "rowCount": summary["rowCount"],
        "columnCount": summary["columnCount"],
        "columns": summary["columns"],
    }
    payload: Dict[str, Any] = {
        "kpiSummary": kpi_summary,
        "_partial": True,
        "_source": "precompute",
    }

    with get_db_context() as db:
        _require_own_upload(db, upload_id, factory_id, lock=True)
        existing = db.query(SmartBiPgAnalysisResult).filter(
            SmartBiPgAnalysisResult.upload_id == upload_id,
            SmartBiPgAnalysisResult.factory_id == factory_id,
            SmartBiPgAnalysisResult.analysis_type == "enrichment_cache"
        ).first()

        if existing:
            # Don't clobber a richer (full LLM) cache with a partial one.
            # Only overwrite if the existing row is also partial (idempotent
            # re-run) or empty.
            existing_payload = existing.analysis_result or {}
            is_existing_partial = bool(existing_payload.get("_partial"))
            has_llm_content = bool(
                existing_payload.get("charts")
                or existing_payload.get("aiAnalysis")
                or existing_payload.get("structuredAI")
            )
            if existing_payload.get("aiByScope") or (has_llm_content and not is_existing_partial):
                logger.info(
                    f"[precompute-cache] upload {upload_id} already has full "
                    "LLM cache, refreshing only kpiSummary in-place"
                )
                # Refresh just the KPI summary inside the existing payload so
                # repeat calls keep KPIs in sync with the latest agg_strategy
                # without dropping LLM artifacts.
                existing.analysis_result = {**existing_payload, "kpiSummary": kpi_summary}
            else:
                existing.analysis_result = payload
            existing.factory_id = factory_id
            existing.created_at = datetime.utcnow()
        else:
            record = SmartBiPgAnalysisResult(
                factory_id=factory_id,
                upload_id=upload_id,
                analysis_type="enrichment_cache",
                analysis_result=payload,
            )
            db.add(record)

    logger.info(
        f"[precompute-cache] upload {upload_id} (factory={factory_id}): "
        f"kpiSummary cached, {summary['rowCount']} rows, "
        f"{summary['columnCount']} cols, "
        f"stats_persisted={len(stats_by_name)}, "
        f"agg_strategy_changes={len(agg_strategy_changes)}"
    )
    return {
        "success": True,
        "cached": True,
        "upload_id": upload_id,
        "rowCount": summary["rowCount"],
        "columnCount": summary["columnCount"],
        "partial": True,
        "stats_persisted": len(stats_by_name),
        "agg_strategy_changes": len(agg_strategy_changes),
    }
