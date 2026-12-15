from __future__ import annotations
"""
Insight Generation API

Endpoints for AI-powered business insights.
"""
import json
import logging
from typing import Any, Optional, List, Dict

from fastapi import APIRouter, HTTPException, Request
from fastapi.responses import StreamingResponse
from pydantic import BaseModel

from common.responses import ApiException, ErrorCode
from common.tenant_identity import caller_factory
from smartbi.services.insight_price_visibility import (
    OPERATING_MEASURE, can_view_upload_prices as can_view_insight_prices, contains_amount, contains_amount_label, insight_tier_scope,
    is_price_label, parse_operating_quantity,
)
from smartbi.tenant_ctx import get_factory_id, is_real_factory

from services.insight_generator import InsightGenerator

logger = logging.getLogger(__name__)
router = APIRouter()

# Initialize service
insight_generator = InsightGenerator()


class InsightRequest(BaseModel):
    """Insight generation request model"""
    data: List[Dict[str, Any]]
    metrics: Optional[List[dict]] = None
    analysisContext: Optional[str] = None
    insightTypes: Optional[List[str]] = None
    maxInsights: int = 5
    upload_id: Optional[int] = None
    sheet_index: Optional[int] = None


class Insight(BaseModel):
    """Single insight model"""
    type: str
    text: str
    metric: Optional[str] = None
    value: Optional[float] = None
    changeRate: Optional[float] = None
    sentiment: Optional[str] = None
    importance: Optional[float] = None
    recommendation: Optional[str] = None
    action_items: Optional[List[str]] = None
    title: Optional[str] = None
    dimension: Optional[str] = None
    confidence: Optional[float] = None
    source: Optional[str] = None
    # Structured fields from _meta type
    executive_summary: Optional[str] = None
    risk_alerts: Optional[List[dict]] = None
    opportunities: Optional[List[dict]] = None


class InsightResponse(BaseModel):
    """Insight generation response model"""
    success: bool
    insights: List[Insight] = []
    totalGenerated: Optional[int] = None
    method: Optional[str] = None
    message: Optional[str] = None
    error: Optional[str] = None
    cacheHit: bool = False
    cacheToken: Optional[str] = None


# B149/B150 (2026-12-09): the configured price check (Java insight-price-view, same
# decision as chart-insight / general-analysis / synthesis) gates these AI routes.
# Hidden tier: only operating measures reach the model, finance context and stored
# upload context are dropped, and any generated item that still carries an amount is
# withheld. Both tiers use their own cache scope.
RESTRICTED_EMPTY_MESSAGE = "当前价格权限下暂无可分析的非金额经营数据。"
QUICK_SUMMARY_RESTRICTED_MESSAGE = "按价格权限，金额类列已隐藏，仅显示数量类指标。"


def _insight_scope(http_request: Request, can_view_prices: bool):
    return insight_tier_scope(http_request, can_view_prices, "insight")


def _restricted_rows(rows) -> List[Dict[str, Any]]:
    from smartbi.api.chat import _restricted_operating_rows

    return _restricted_operating_rows(rows, sample_only=False)


def _carries_amount(value) -> bool:
    text = json.dumps(value, ensure_ascii=False, default=str)
    return contains_amount_label(text) or contains_amount(text)


def _restricted_view(result: Dict[str, Any]) -> Dict[str, Any]:
    kept = [item for item in result.get("insights", []) or [] if not _carries_amount(item)]
    filtered = {
        "success": bool(result.get("success", False)),
        "insights": kept,
        "totalGenerated": len(kept),
        "method": result.get("method"),
        "cacheHit": bool(result.get("cacheHit", False)),
        "cacheToken": result.get("cacheToken"),
    }
    for field in ("message", "error"):
        value = result.get(field)
        if value:
            filtered[field] = "分析生成失败，请稍后重试" if _carries_amount(value) else value
    return filtered


async def _restricted_insights(rows, http_request: Request, insight_types, max_insights) -> Dict[str, Any]:
    permitted = _restricted_rows(rows)
    if not permitted:
        return {"success": True, "insights": [], "totalGenerated": 0,
                "method": "price_restricted", "message": RESTRICTED_EMPTY_MESSAGE}
    result = await insight_generator.generate_insights(
        data=permitted,
        metrics=None,
        analysis_context=None,
        insight_types=insight_types,
        max_insights=max_insights,
        upload_id=None,
        sheet_index=None,
        cache_scope=_insight_scope(http_request, False),
        # BI-PRICE-R2 L1: filter before the result is stored, so the price-hidden scope
        # never holds an unfiltered model output. The second pass covers cache hits.
        finalize=_restricted_view,
    )
    return _restricted_view(result)


def _insight_response(result: Dict[str, Any]) -> "InsightResponse":
    insights = []
    for i in result.get("insights", []):
        try:
            insights.append(Insight(**i))
        except Exception as e:
            logger.warning("Skipping malformed insight: %s — %s", i, e)
    return InsightResponse(
        success=result.get("success", False),
        insights=insights,
        totalGenerated=result.get("totalGenerated"),
        method=result.get("method"),
        cacheHit=result.get("cacheHit", False),
        cacheToken=result.get("cacheToken"),
        message=result.get("message") or result.get("error"),
        error=result.get("error"),
    )


@router.post("/generate", response_model=InsightResponse)
async def generate_insights(request: InsightRequest, http_request: Request):
    """
    Generate AI-powered business insights from data

    - **data**: Data records to analyze
    - **metrics**: Optional pre-calculated metrics (from /metrics/calculate)
    - **analysisContext**: Optional business context for better insights
    - **insightTypes**: Optional filter for insight types:
        - `trend`: Trend analysis insights
        - `anomaly`: Anomaly detection insights
        - `comparison`: Comparison insights
        - `forecast`: Forecast-based insights
        - `recommendation`: Actionable recommendations
        - `summary`: Summary statistics
    - **maxInsights**: Maximum number of insights to return (default: 5)

    Returns AI-generated business insights with importance scores.
    """
    try:
        if not request.data:
            raise ApiException("Data is required", ErrorCode.VALIDATION_ERROR, 400)

        if not await can_view_insight_prices(http_request):
            return _insight_response(await _restricted_insights(
                request.data, http_request, request.insightTypes, request.maxInsights))

        result = await insight_generator.generate_insights(
            data=request.data,
            metrics=request.metrics,
            analysis_context=request.analysisContext,
            insight_types=request.insightTypes,
            max_insights=request.maxInsights,
            upload_id=request.upload_id,
            sheet_index=request.sheet_index,
            cache_scope=_insight_scope(http_request, True),
        )

        # Convert insights to Pydantic models (skip malformed items)
        insights = []
        for i in result.get("insights", []):
            try:
                insights.append(Insight(**i))
            except Exception as e:
                logger.warning("Skipping malformed insight: %s — %s", i, e)

        return InsightResponse(
            success=result.get("success", False),
            insights=insights,
            totalGenerated=result.get("totalGenerated"),
            method=result.get("method"),
            cacheHit=result.get("cacheHit", False),
            cacheToken=result.get("cacheToken"),
            # 失败时 message 也带上说明 (复审 Low 3: 前端有的只读 message)
            message=result.get("message") or result.get("error"),
            error=result.get("error")
        )

    except (HTTPException, ApiException):
        raise
    except Exception as e:
        logger.error(f"Insight generation error: {e}", exc_info=True)
        return InsightResponse(success=False, error="分析生成失败，请稍后重试", message="分析生成失败，请稍后重试")


@router.get("/types")
async def get_insight_types():
    """
    Get available insight types with descriptions
    """
    return {
        "insightTypes": [
            {
                "id": "trend",
                "name": "Trend Analysis",
                "description": "Identifies upward/downward trends in metrics",
                "icon": "trending_up"
            },
            {
                "id": "anomaly",
                "name": "Anomaly Detection",
                "description": "Detects unusual values or patterns",
                "icon": "warning"
            },
            {
                "id": "comparison",
                "name": "Comparison",
                "description": "Compares performance across dimensions",
                "icon": "compare"
            },
            {
                "id": "forecast",
                "name": "Forecast",
                "description": "Predictions based on historical data",
                "icon": "timeline"
            },
            {
                "id": "recommendation",
                "name": "Recommendation",
                "description": "Actionable suggestions for improvement",
                "icon": "lightbulb"
            },
            {
                "id": "summary",
                "name": "Summary",
                "description": "Key statistics and overview",
                "icon": "summarize"
            }
        ]
    }


@router.post("/analyze-metrics")
async def analyze_metrics(metrics: List[dict], http_request: Request):
    """
    Generate insights specifically from pre-calculated metrics

    - **metrics**: List of metric calculation results from /metrics/calculate

    This is a convenience endpoint when you only have metrics without raw data.
    """
    try:
        if not metrics:
            raise ApiException("Metrics are required", ErrorCode.VALIDATION_ERROR, 400)

        if not await can_view_insight_prices(http_request):
            return _insight_response(await _restricted_insights(metrics, http_request, None, 5))

        result = await insight_generator.generate_insights(
            data=metrics,
            metrics=metrics,
            analysis_context="Metrics-based analysis",
            max_insights=5,
            cache_scope=_insight_scope(http_request, True),
        )

        # 外发被拦等失败的说明原样带出 (复审 Low 3, 2026-10-29): 以前丢掉 error, 前端只看到空结果
        return InsightResponse(
            success=result.get("success", False),
            insights=[Insight(**i) for i in result.get("insights", [])],
            totalGenerated=result.get("totalGenerated"),
            method=result.get("method"),
            cacheHit=result.get("cacheHit", False),
            cacheToken=result.get("cacheToken"),
            message=result.get("message") or result.get("error"),
            error=result.get("error"),
        )

    except (HTTPException, ApiException):
        raise
    except Exception as e:
        logger.error(f"Metrics analysis error: {e}", exc_info=True)
        return InsightResponse(success=False, error="分析生成失败，请稍后重试", message="分析生成失败，请稍后重试")


async def _require_quick_summary_upload(upload_id: int, factory_id: str) -> set[str]:
    from smartbi.services.dashboard_price_projection import monetary_fields
    from smartbi.config import get_pg_pool

    if not is_real_factory(factory_id):
        raise HTTPException(status_code=403, detail="A factory identity is required for this upload")
    pool = await get_pg_pool()
    if not pool:
        raise HTTPException(status_code=503, detail="Upload storage unavailable")
    async with pool.acquire() as conn:
        owned = await conn.fetchval(
            "SELECT EXISTS(SELECT 1 FROM smart_bi_pg_excel_uploads WHERE id = $1 AND factory_id = $2)",
            upload_id, factory_id,
        )
        if not owned:
            raise HTTPException(status_code=404, detail="Upload not found")
        return monetary_fields(await conn.fetch(
            """SELECT d.original_name, d.standard_name, d.field_type, d.semantic_type, d.format_pattern
               FROM smart_bi_pg_field_definitions d JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
               WHERE u.id = $1 AND u.factory_id = $2""", upload_id, factory_id,
        ))


async def _load_upload_data(
    upload_id: int, limit: int = 50000, *, factory_id: Optional[str] = None,
) -> List[Dict[str, Any]]:
    """Load rows from an upload owned by the request or ingest factory."""
    factory_id = factory_id or get_factory_id()
    if not is_real_factory(factory_id):
        return []
    try:
        from smartbi.config import get_pg_pool
        import json as _json

        pool = await get_pg_pool()
        if not pool:
            return []
        async with pool.acquire() as conn:
            rows = await conn.fetch(
                """SELECT d.row_data FROM smart_bi_dynamic_data d
                   JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                   WHERE u.id = $1 AND u.factory_id = $2 ORDER BY d.id LIMIT $3""",
                upload_id, factory_id, limit,
            )
            if rows:
                return [_json.loads(r['row_data']) if isinstance(r['row_data'], str) else r['row_data'] for r in rows]
    except Exception as e:
        logger.warning(f"_load_upload_data({upload_id}) failed: {e}")
    return []


async def _load_agg_strategy_map(upload_id: int, *, factory_id: Optional[str] = None) -> Dict[str, str]:
    """Load persisted agg_strategy map for an upload's columns.

    Apr 25 2026 — replaces inline regex+stats heuristic. Falls back to {} on
    any error (caller defaults each numeric col to 'sum').
    """
    out: Dict[str, str] = {}
    factory_id = factory_id or get_factory_id()
    if not is_real_factory(factory_id):
        return out
    try:
        from smartbi.config import get_pg_pool
        pool = await get_pg_pool()
        if not pool:
            return out
        async with pool.acquire() as conn:
            rows = await conn.fetch(
                """SELECT d.original_name, d.agg_strategy
                   FROM smart_bi_pg_field_definitions d
                   JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                   WHERE u.id = $1 AND u.factory_id = $2""",
                int(upload_id), factory_id,
            )
            for r in rows:
                out[r["original_name"]] = (r["agg_strategy"] or "sum")
    except Exception as _e:
        logger.warning(f"[_load_agg_strategy_map({upload_id})] failed: {_e}")
    return out


def _restricted_summary_rows(rows, monetary_names=()) -> tuple[List[Dict[str, Any]], List[str]]:
    """Row-aligned restricted projection for quick-summary (B150 选 A).

    Each source row maps to exactly one projected row (``{}`` when nothing is visible), so
    rowCount / nullCount stay true. Dropped columns whose header is a price label are
    returned as masked columns; their values never enter the summary.
    """
    from smartbi.api.chat import _SUMMARY_DIMENSIONS, _restricted_operating_rows

    unsafe = set()
    projected: List[Dict[str, Any]] = []
    seen: Dict[str, None] = {}
    numeric: set = set()
    for row in rows or []:
        if not isinstance(row, dict):
            continue
        for key, value in row.items():
            name = str(key).strip()
            seen.setdefault(name, None)
            if _numeric_cell(value):
                numeric.add(name)
        safe = _restricted_operating_rows(
            [{key: value for key, value in row.items() if key.strip() not in monetary_names}],
            sample_only=False, structured_dimensions=_SUMMARY_DIMENSIONS)
        kept_row = safe[0] if safe else {}
        for key, value in row.items():
            name = key.strip()
            if (name.lower() in _SUMMARY_DIMENSIONS and value is not None
                    and not (isinstance(value, str) and not value.strip()) and kept_row.get(name) != value):
                unsafe.add(name)
        projected.append(kept_row)
    if unsafe:
        for row in projected:
            for name in unsafe:
                row.pop(name, None)
    kept = {key for row in projected for key in row}
    # Review F7: every dropped column that held numbers (总价/采购价/GMV/均价…) or carries a price label is
    # listed as masked, so the page says 按权限不显示 instead of the column silently vanishing.
    masked = [name for name in seen if name not in kept
              and (name in unsafe or name in monetary_names or name in numeric or is_price_label(name))]
    return projected, masked


def _numeric_cell(value) -> bool:
    if isinstance(value, bool):
        return False
    if isinstance(value, (int, float)):
        return True
    if isinstance(value, str):
        try:
            float(value.replace(",", "").strip())
            return True
        except ValueError:
            return False
    return False


def _masked_column(name: str) -> Dict[str, Any]:
    """An amount column shown as 按权限不显示: listed, every statistic null, never 0."""
    return {"name": name, "type": "masked", "masked": True, "nullCount": None, "uniqueCount": None,
            "min": None, "max": None, "mean": None, "sum": None, "semanticType": None,
            "aggStrategy": None, "trend": None, "trendPercent": None}


def _rate_summary(df, name, retained=()):
    """Use source operands only. Rounded row percentages cannot provide weights."""
    import math
    import pandas as pd
    from smartbi.services.row_level_qa import _plan_count_columns
    from smartbi.services.upload_ask.schema_card import _formula

    result = {"aggStrategy": "ratio", "semanticType": "percentage", "sum": None, "ratio": None}
    num, den = _formula(name, [c for c in df if c != name])
    if not num and "/" not in name and name.endswith(("达成率", "完成率")):
        pair = _plan_count_columns([c for c in df if "计划外" not in c])
        stem = name[:-3]
        if pair and stem and all(stem in c for c in pair):
            den, num = (pair[0],), (pair[1],)
    if not num or not den:
        return dict(result, ratioReason="无法确定分子和分母列")

    def total(cols):
        values = df[list(cols)].apply(pd.to_numeric, errors="coerce")
        return values.sum(axis=1, min_count=len(cols))

    denominator = total(den)
    valid = denominator.notna() & denominator.ne(0)
    if not valid.any():
        return dict(result, ratioReason="分母均为空或为零")
    numerator = total(num)[valid]
    weight = denominator[valid].sum()
    if numerator.isna().any() or not weight or not math.isfinite(weight):
        return dict(result, ratioReason="分子缺失或分母合计无效")
    ratio = float(numerator.sum() / weight)
    if not math.isfinite(ratio):
        return dict(result, ratioReason="比率超出有效数值范围")
    if df.index[valid].isin(retained).any():
        result["possibleTotalRow"] = True
    return dict(result, ratio=ratio)


def compute_quick_summary(
    data: List[Dict[str, Any]],
    agg_by_name: Optional[Dict[str, str]] = None,
) -> Dict[str, Any]:
    """Pure-compute quick summary (no LLM, no DB I/O).

    Extracted Apr 25 2026 (Task C / PROD-1 fix) so the same logic can drive
    both the HTTP /quick-summary endpoint AND the Python ingest-time
    precompute-cache hook (which pre-warms enrichment_cache so 200K-row
    uploads avoid the 120s axios timeout on first visit).

    Returns the same shape as the legacy /quick-summary endpoint:
      {success, rowCount, columnCount, columns: [{name, type, min, max,
       mean, sum, semanticType, aggStrategy, sparkline, trend, trendPercent,
       nullCount, uniqueCount}, ...]}
    """
    if not data:
        return {"success": False, "rowCount": 0, "columnCount": 0, "columns": [], "message": "暂无数据"}

    import pandas as pd
    from smartbi.config import coerce_numeric_columns

    df = pd.DataFrame(data)
    for name in df.columns:
        if OPERATING_MEASURE.fullmatch(str(name).strip()):
            df[name] = df[name].map(parse_operating_quantity)
    df = coerce_numeric_columns(df)
    from smartbi.services.question_chart import is_rate_column
    from smartbi.services.upload_summary_rows import affected_total_columns, summary_rows

    agg_by_name = agg_by_name or {}
    retained = summary_rows(df).retained_index(df)
    affected = affected_total_columns(df, df.columns, retained=retained)

    summary: Dict[str, Any] = {
        "success": True,
        "rowCount": len(df),
        "columnCount": len(df.columns),
        "columns": [],
    }

    for col in df.columns:
        col_info: Dict[str, Any] = {
            "name": col,
            "type": str(df[col].dtype),
            "nullCount": int(df[col].isna().sum()),
            "uniqueCount": int(df[col].nunique()),
        }

        numeric = pd.api.types.is_numeric_dtype(df[col])
        strategy = agg_by_name.get(col, "sum")
        if strategy != "none" and (strategy == "ratio" or (
                is_rate_column(str(col)) and (numeric or df[col].isna().all()))):
            col_info.update(_rate_summary(df, col, retained))
            summary["columns"].append(col_info)
            continue

        if numeric:
            if strategy != "none" and col in affected:
                col_info["possibleTotalRow"] = True
            col_min = df[col].min()
            col_max = df[col].max()
            col_mean = df[col].mean()
            col_sum = df[col].sum()
            # Apr 26 2026 — DB is now the single source of truth for agg_strategy.
            # The γ-2c precompute hook (analysis_cache.precompute_enrichment_cache_for_upload)
            # populates statistics + re-runs infer_agg_strategy at upload ingest, so
            # rating cols land in DB as 'mean' before this code ever sees them.
            # The prior live name-suffix + value-range fallback was retired on Apr 26
            # after verifying prod has 0 rating-suspect rows still relying on it
            # (uploads 4147/4148 review fields explicitly migrated to 'mean').
            agg_strategy = agg_by_name.get(col, "sum")
            emit_sum = agg_strategy == "sum"
            semantic_type_hint = "rating" if agg_strategy == "mean" else None
            col_info.update({
                "min": float(col_min) if pd.notna(col_min) else None,
                "max": float(col_max) if pd.notna(col_max) else None,
                "mean": float(col_mean) if pd.notna(col_mean) else None,
                "sum": float(col_sum) if (emit_sum and pd.notna(col_sum)) else None,
                "semanticType": semantic_type_hint,
                "aggStrategy": agg_strategy,
            })

            values = df[col].dropna().tolist()
            if len(values) >= 3:
                step = max(1, len(values) // 12)
                sparkline = [round(float(v), 2) for v in values[::step]][:12]
                col_info["sparkline"] = sparkline

                if len(sparkline) >= 2:
                    meaningful = [v for v in sparkline if v != 0]
                    if len(meaningful) >= 2:
                        prev_val = meaningful[-2]
                        last_val = meaningful[-1]
                        pct = ((last_val - prev_val) / abs(prev_val)) * 100
                        if abs(pct) >= 95:
                            col_info["trend"] = "flat"
                            col_info["trendPercent"] = None
                        else:
                            col_info["trend"] = "up" if pct > 5 else ("down" if pct < -5 else "flat")
                            col_info["trendPercent"] = round(pct, 1)
                    else:
                        col_info["trend"] = "flat"
                        col_info["trendPercent"] = None
                else:
                    col_info["trend"] = "flat"
                    col_info["trendPercent"] = None

        summary["columns"].append(col_info)

    return summary


@router.post("/quick-summary")
async def quick_summary(request: Request):
    """
    Generate a quick summary of the data.

    Accepts EITHER:
    - A raw JSON array of rows (backward compat)
    - A JSON object with optional `upload_id` (loads from PG) and/or `data` array

    Returns basic statistical insights without LLM analysis.
    Faster than full insight generation.
    """
    try:
        body = await request.json()

        # Determine data source
        data: List[Dict[str, Any]] = []
        upload_id_for_agg: Optional[int] = None
        monetary_names: set[str] = set()
        factory_id: Optional[str] = None
        if isinstance(body, list):
            data = body
        elif isinstance(body, dict):
            data = body.get("data", [])
            upload_id = body.get("upload_id")
            if upload_id is not None:
                try:
                    upload_id_for_agg = int(upload_id)
                except (TypeError, ValueError):
                    raise ApiException(f"Invalid upload_id: {upload_id}", ErrorCode.VALIDATION_ERROR, 400)
                factory_id = caller_factory(request)
                monetary_names = await _require_quick_summary_upload(upload_id_for_agg, factory_id)
            if not data and upload_id_for_agg is not None:
                data = await _load_upload_data(upload_id_for_agg, factory_id=factory_id)
        else:
            raise ApiException("Expected JSON array or object with upload_id", ErrorCode.VALIDATION_ERROR, 400)

        if not data:
            return {"success": False, "rowCount": 0, "columnCount": 0, "columns": [], "message": "暂无数据"}

        # B648 / B150 选 A (2026-12-09): same configured price check as the AI insight routes.
        # Without it only operating quantities (and plain dimensions) are summarised; amount
        # columns stay listed with every statistic null and ``masked: True`` (never zeroed),
        # so the page can say 按权限不显示 instead of silently dropping or summing them.
        can_view_prices = await can_view_insight_prices(request)
        masked_columns: List[str] = []
        if not can_view_prices:
            data, masked_columns = _restricted_summary_rows(data, monetary_names)
            if not masked_columns and not any(data):
                return {"success": False, "rowCount": 0, "columnCount": 0, "columns": [],
                        "priceRestricted": True, "message": RESTRICTED_EMPTY_MESSAGE}

        agg_by_name: Dict[str, str] = {}
        if upload_id_for_agg is not None:
            agg_by_name = await _load_agg_strategy_map(upload_id_for_agg, factory_id=factory_id)

        if can_view_prices:
            return compute_quick_summary(data, agg_by_name)
        if any(data):
            summary = compute_quick_summary(data, agg_by_name)
        else:
            summary = {"success": True, "rowCount": len(data), "columnCount": 0, "columns": []}
        # F1: rowCount is the real row count, not the number of rows that still had a visible value.
        summary["rowCount"] = len(data)
        summary["columns"].extend(_masked_column(name) for name in masked_columns)
        summary["columnCount"] = len(summary["columns"])
        summary["maskedColumns"] = masked_columns
        summary["priceRestricted"] = True
        summary["amountsHidden"] = True
        summary["message"] = QUICK_SUMMARY_RESTRICTED_MESSAGE
        return summary

    except (HTTPException, ApiException):
        raise
    except Exception as e:
        logger.error(f"Quick summary error: {e}", exc_info=True)
        return {"success": False, "data": None, "message": "分析生成失败，请稍后重试"}


@router.post("/generate-stream")
async def generate_insights_stream(request: InsightRequest, http_request: Request):
    """
    Stream AI insights via SSE (Server-Sent Events).

    Returns a text/event-stream with:
    - event: chunk — raw LLM text as it's generated
    - event: done  — final parsed JSON with structured insights

    This allows the frontend to show AI analysis text progressively
    instead of waiting 5-10s for the full response.
    """
    if not request.data:
        raise ApiException("Data is required", ErrorCode.VALIDATION_ERROR, 400)

    if not await can_view_insight_prices(http_request):
        # Raw model chunks cannot be checked before they are sent, so the hidden tier
        # receives only the final, filtered result.
        async def restricted_events():
            result = await _restricted_insights(
                request.data, http_request, request.insightTypes, request.maxInsights)
            payload = json.dumps(result, ensure_ascii=False, default=str).replace("\n", "\\n")
            yield f"event: done\ndata: {payload}\n\n"

        return StreamingResponse(
            restricted_events(),
            media_type="text/event-stream",
            headers={"Cache-Control": "no-cache", "Connection": "keep-alive", "X-Accel-Buffering": "no"},
        )

    async def event_generator():
        async for event in insight_generator.generate_insights_stream(
            data=request.data,
            metrics=request.metrics,
            analysis_context=request.analysisContext,
            max_insights=request.maxInsights,
            upload_id=request.upload_id,
            sheet_index=request.sheet_index,
            insight_types=request.insightTypes,
            cache_scope=_insight_scope(http_request, True),
        ):
            evt_type = event.get("event", "chunk")
            evt_data = event.get("data", "")
            # SSE format: escape newlines in data
            safe_data = evt_data.replace("\n", "\\n")
            yield f"event: {evt_type}\ndata: {safe_data}\n\n"

    return StreamingResponse(
        event_generator(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        }
    )
