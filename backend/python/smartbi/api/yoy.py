from __future__ import annotations
"""
YoY (Year-over-Year) Comparison API

Provides endpoints for comparing financial data across different upload periods.
Aligns rows by financial keywords and computes YoY growth rates.
"""
import logging
import math
import re
from typing import Any, Dict, List, Optional

from fastapi import APIRouter, Request
from pydantic import BaseModel, Field

from common.tenant_identity import require_same_factory
from smartbi.services.insight_price_visibility import (
    OPERATING_MEASURE, can_view_insight_prices, contains_amount, parse_operating_quantity,
)

logger = logging.getLogger(__name__)
router = APIRouter(tags=["YoY Comparison"])


class YoYRequest(BaseModel):
    """Request for YoY comparison"""
    upload_id: int = Field(..., description="Current period upload ID")
    compare_upload_id: Optional[int] = Field(None, description="Previous period upload ID (auto-detect if omitted)")
    # 已废弃: 工厂取登录身份 (这里还用来设 RLS 租户 GUC, 绝不能信任客户端); 传了就必须一致
    factory_id: Optional[str] = Field(default=None, description="Deprecated; taken from the login")


class ComparisonItem(BaseModel):
    """Single row comparison result"""
    label: str
    current_value: Optional[float] = None
    previous_value: Optional[float] = None
    yoy_growth: Optional[float] = None  # percentage
    category: str = "other"  # revenue, cost, profit, expense, other
    measure_kind: str = "amount"
    unit: Optional[str] = None
    # B150 选 A: true when the values were withheld for the caller's price permission (显示「按权限不显示」).
    masked: bool = False


class YoYResponse(BaseModel):
    """YoY comparison response"""
    success: bool
    current_upload_id: int
    compare_upload_id: Optional[int] = None
    current_period: Optional[str] = None
    compare_period: Optional[str] = None
    comparison: List[ComparisonItem] = []
    summary: Optional[Dict[str, Any]] = None
    error: Optional[str] = None
    priceRestricted: Optional[bool] = None


# Financial keyword categories for row matching
FINANCIAL_KEYWORDS = {
    "revenue": ["营业收入", "主营业务收入", "收入合计", "Revenue"],
    "cost": ["营业成本", "主营业务成本", "成本合计"],
    "gross_profit": ["毛利润", "毛利", "Gross Profit"],
    "net_profit": ["净利润", "利润总额", "Net Profit"],
    "expense": ["销售费用", "管理费用", "财务费用", "研发费用"],
}

_LABEL_DIMENSIONS = ("项目", "科目", "指标", "项目名称", "科目名称", "item", "metric", "account")
_PERIOD_VALUE = re.compile(r"(?:本期|当期|上期|同期|20\d{2}[-/]\d{1,2}(?:[-/]\d{1,2})?)\Z")
_UNIT_SUFFIX = re.compile(r"\s*[(（](kg|公斤|千克|g|克|t|吨|件|箱|个)[)）]\s*\Z", re.IGNORECASE)
_NORMALIZED_UNITS = {"kg": "KG", "公斤": "KG", "千克": "KG", "g": "G", "克": "G", "t": "T", "吨": "T"}


def _quantity_label(label: str) -> tuple[bool, Optional[str]]:
    suffix = _UNIT_SUFFIX.search(label)
    name = label[:suffix.start()].strip() if suffix else label.strip()
    if not OPERATING_MEASURE.fullmatch(name):
        return False, None
    unit = suffix.group(1).casefold() if suffix else None
    return True, _NORMALIZED_UNITS.get(unit, unit)


def _label_dimension(current: List[dict], previous: List[dict]) -> Optional[str]:
    for field in _LABEL_DIMENSIONS:
        if all(any(isinstance(row.get(field), str) and row[field].strip() for row in rows)
               for rows in (current, previous)):
            return field
    return None


def _classify_row(label: str) -> str:
    """Classify a financial row by its label"""
    for category, keywords in FINANCIAL_KEYWORDS.items():
        if any(kw in label for kw in keywords):
            return category
    return "other"


def _extract_period_from_columns(columns: List[str]) -> Optional[str]:
    """Extract data period (YYYY-MM) from date-like column names"""
    import re
    for col in columns:
        m = re.match(r'^(\d{4})-(\d{2})', str(col))
        if m:
            return f"{m.group(1)}-{m.group(2)}"
    return None


def _sum_numeric_values(row: Dict[str, Any], label_field: str, *, quantity: bool) -> Optional[float]:
    """Use report periods when present and keep quantity totals on quantity inputs."""
    period_keys = {key for key in row if _PERIOD_VALUE.fullmatch(str(key))}
    values = []
    for key, val in row.items():
        if key == label_field or (period_keys and key not in period_keys):
            continue
        if quantity:
            if not period_keys and not (OPERATING_MEASURE.fullmatch(str(key).strip()) or key in {"数值", "value"}):
                continue
            number = parse_operating_quantity(val)
            if number is not None:
                values.append(number)
            continue
        try:
            num = float(val) if val is not None else 0.0
            if math.isfinite(num):
                values.append(num)
        except (ValueError, TypeError):
            continue
    return None if quantity and not values else sum(values, 0.0)


async def _amounts_visible(http_request: Request) -> bool:
    """Same configured price check as the other uploaded-table exits; any fault means hidden."""
    try:
        return await can_view_insight_prices(http_request) is True
    except Exception as exc:  # noqa: BLE001 - fail closed
        logger.warning("YoY price check failed (%s); amounts hidden", type(exc).__name__)
        return False


def _restricted_comparison(comparison: List[ComparisonItem], summary: Dict[str, Any]):
    """B150 选 A: without price permission each row's values (row sums of an uploaded sheet) are withheld.

    Only rows whose label is an explicit operating quantity (数量/销量/订单数…) keep their numbers.
    Growth rates of amount rows are withheld too, and the revenue / net-profit summary is null, never 0.
    """
    view = []
    for item in comparison:
        if contains_amount(item.label, include_unqualified=True):
            continue
        if item.measure_kind == "quantity":
            view.append(item)
        else:
            view.append(item.model_copy(update={
                "current_value": None, "previous_value": None, "yoy_growth": None, "masked": True}))
    return view, {key: None for key in summary}


@router.post("/yoy-comparison", response_model=YoYResponse)
async def yoy_comparison(request: YoYRequest, http_request: Request):
    """
    Compare two uploads for Year-over-Year analysis.

    Matches financial rows by keyword and computes growth rates.
    If compare_upload_id is not provided, attempts to find the most recent
    previous upload with a similar sheet structure.
    """
    factory_id = require_same_factory(http_request, request.factory_id)
    try:
        from smartbi.config import get_settings
        settings = get_settings()

        if not settings.postgres_enabled:
            return YoYResponse(
                success=False,
                current_upload_id=request.upload_id,
                error="PostgreSQL not enabled. YoY comparison requires database access."
            )

        from smartbi.config import get_pg_pool
        pool = await get_pg_pool()
        if not pool:
            return YoYResponse(
                success=False, current_upload_id=request.upload_id,
                error="Database pool not available"
            )

        async with pool.acquire() as conn:
            # Explicitly set tenant GUC — asyncpg pool `setup` runs only on
            # connection creation (not per-acquire), so the GUC may be stale.
            # smart_bi_pg_excel_uploads has FORCE ROW LEVEL SECURITY; without
            # the correct factory_id the SELECT returns 0 rows silently.
            await conn.execute(
                "SELECT set_config('app.factory_id', $1, false)",
                factory_id
            )

            # 1. Load current upload metadata
            current_meta = await conn.fetchrow(
                "SELECT id, file_name, sheet_name, created_at FROM smart_bi_pg_excel_uploads WHERE id = $1",
                request.upload_id
            )
            if not current_meta:
                return YoYResponse(
                    success=False,
                    current_upload_id=request.upload_id,
                    error=f"Upload {request.upload_id} not found"
                )

            # 2. Find comparison upload
            compare_id = request.compare_upload_id
            if not compare_id:
                candidates = await conn.fetch(
                    """SELECT id, created_at FROM smart_bi_pg_excel_uploads
                       WHERE factory_id = $1 AND sheet_name = $2 AND id != $3
                       ORDER BY created_at DESC LIMIT 5""",
                    factory_id, current_meta['sheet_name'], request.upload_id
                )
                if candidates:
                    compare_id = candidates[0]['id']

            if not compare_id:
                return YoYResponse(
                    success=False,
                    current_upload_id=request.upload_id,
                    error="No comparable upload found. Please specify compare_upload_id."
                )

            # 3. Load both datasets
            current_rows = await conn.fetch(
                "SELECT row_data FROM smart_bi_dynamic_data WHERE upload_id = $1 ORDER BY id",
                request.upload_id
            )
            compare_rows = await conn.fetch(
                "SELECT row_data FROM smart_bi_dynamic_data WHERE upload_id = $1 ORDER BY id",
                compare_id
            )

            if not current_rows or not compare_rows:
                return YoYResponse(
                    success=False,
                    current_upload_id=request.upload_id,
                    compare_upload_id=compare_id,
                    error="One or both uploads have no data rows"
                )

            # 4. Parse JSONB row_data
            import json
            current_data = [json.loads(r['row_data']) if isinstance(r['row_data'], str) else r['row_data'] for r in current_rows]  # noqa: E501
            compare_data = [json.loads(r['row_data']) if isinstance(r['row_data'], str) else r['row_data'] for r in compare_rows]  # noqa: E501

            # Match rows on an explicit report dimension present in both uploads.
            label_field = _label_dimension(current_data, compare_data)

            if not label_field:
                return YoYResponse(
                    success=False,
                    current_upload_id=request.upload_id,
                    compare_upload_id=compare_id,
                    error="Cannot detect label field in upload data"
                )

            # 6. Build label -> values maps
            current_map: Dict[str, Optional[float]] = {}
            compare_map: Dict[str, Optional[float]] = {}

            for row in current_data:
                raw_label = row.get(label_field)
                label = raw_label.strip() if isinstance(raw_label, str) else ""
                if label:
                    current_map[label] = _sum_numeric_values(row, label_field, quantity=_quantity_label(label)[0])

            for row in compare_data:
                raw_label = row.get(label_field)
                label = raw_label.strip() if isinstance(raw_label, str) else ""
                if label:
                    compare_map[label] = _sum_numeric_values(row, label_field, quantity=_quantity_label(label)[0])

            # 7. Match and compute YoY
            comparison: List[ComparisonItem] = []
            all_labels = list(dict.fromkeys(list(current_map.keys()) + list(compare_map.keys())))

            for label in all_labels:
                curr = current_map.get(label, 0.0)
                prev = compare_map.get(label, 0.0)
                yoy = (curr - prev) / abs(prev) * 100 if curr is not None and prev else None
                category = _classify_row(label)
                quantity, unit = _quantity_label(label)

                comparison.append(ComparisonItem(
                    label=label,
                    current_value=round(curr, 2) if curr is not None else None,
                    previous_value=round(prev, 2) if prev is not None else None,
                    yoy_growth=round(yoy, 2) if yoy is not None else None,
                    category=category,
                    measure_kind="quantity" if quantity else "amount",
                    unit=unit if quantity else "元",
                ))

            # 8. Summary metrics
            rev_item = next((c for c in comparison if c.category == "revenue"), None)
            np_item = next((c for c in comparison if c.category == "net_profit"), None)
            summary = {}
            if rev_item:
                summary["revenue_current"] = rev_item.current_value
                summary["revenue_previous"] = rev_item.previous_value
                summary["revenue_yoy"] = rev_item.yoy_growth
            if np_item:
                summary["net_profit_current"] = np_item.current_value
                summary["net_profit_previous"] = np_item.previous_value
                summary["net_profit_yoy"] = np_item.yoy_growth

            current_cols = list(current_data[0].keys()) if current_data else []
            compare_cols = list(compare_data[0].keys()) if compare_data else []

            restricted = not await _amounts_visible(http_request)
            if restricted:
                comparison, summary = _restricted_comparison(comparison, summary)

            return YoYResponse(
                success=True,
                current_upload_id=request.upload_id,
                compare_upload_id=compare_id,
                current_period=_extract_period_from_columns(current_cols),
                compare_period=_extract_period_from_columns(compare_cols),
                comparison=comparison,
                summary=summary,
                priceRestricted=True if restricted else None,
            )

    except Exception as e:
        logger.error(f"YoY comparison failed: {e}", exc_info=True)
        return YoYResponse(
            success=False,
            current_upload_id=request.upload_id,
            error="处理失败，请稍后重试"
        )
