"""What-If Pricing Simulator API.

POST /simulate — accepts upload_id or raw_data + scenario parameters,
returns revenue impact, gross profit impact, breakeven point, and sensitivity matrix.
"""
from __future__ import annotations

import json
import logging
from typing import Optional, List, Dict, Any

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field
import pandas as pd

from common.tenant_identity import require_same_factory
from smartbi.services.insight_price_visibility import can_view_insight_prices, can_view_upload_prices
from smartbi.services.whatif_simulator import MissingCostError, MissingRevenueError, WhatIfSimulator, ScenarioInput

logger = logging.getLogger(__name__)
router = APIRouter()

# Service singleton
simulator = WhatIfSimulator()


# ---------------------------------------------------------------------------
# Request / Response models
# ---------------------------------------------------------------------------

class ScenarioParam(BaseModel):
    """A single simulation scenario."""
    name: str = "custom"
    priceChangePct: float = Field(0, ge=-50, le=50, description="Price change percentage, e.g. 10 = +10%")
    costChangePct: float = Field(0, ge=-50, le=50, description="Cost change percentage")
    trafficChangePct: float = Field(0, ge=-100, le=200, description="Traffic change percentage")


class WhatIfRequest(BaseModel):
    """What-If simulation request."""
    uploadId: Optional[int] = Field(None, description="Upload ID to load data from PostgreSQL")
    rawData: Optional[List[Dict[str, Any]]] = Field(None, max_items=50000, description="Direct data input")
    factoryId: Optional[str] = Field(None, description="Legacy; must match the login's factory if sent")
    scenarios: List[ScenarioParam] = Field(
        default_factory=lambda: [ScenarioParam()],
        max_items=10,
        description="Scenarios to simulate (max 10)"
    )
    elasticity: Optional[float] = Field(None, description="Custom price elasticity coefficient (default -1.2)")


class WhatIfResponse(BaseModel):
    """What-If simulation response."""
    success: bool
    costStructure: Optional[Dict[str, Any]] = None
    scenarios: Optional[List[Dict[str, Any]]] = None
    sensitivityMatrix: Optional[List[Dict[str, Any]]] = None
    comparisonChart: Optional[Dict[str, Any]] = None
    amountsHidden: Optional[bool] = None
    assumptions: Optional[List[Dict[str, Any]]] = None
    error: Optional[str] = None


# ---------------------------------------------------------------------------
# Data loading (same pattern as financial_dashboard.py)
# ---------------------------------------------------------------------------

async def _load_data(request: WhatIfRequest, factory_id: str) -> pd.DataFrame:
    """Load data from rawData, or from an upload owned by the caller's factory.

    B653 (2026-12-10): this used to run ``WHERE upload_id = :id`` on a fresh engine
    with no tenant GUC, which the smart_bi_dynamic_data SELECT policy lets through
    (NULL app.factory_id), so any logged-in user could read any factory's upload.
    Now: the shared pool (sets app.factory_id from the login) plus an explicit
    JOIN on the upload's owner, same as chat.py ``_general_analysis_source``.
    """
    if request.rawData:
        return pd.DataFrame(request.rawData)

    if request.uploadId:
        try:
            from smartbi.config import get_pg_pool

            pool = await get_pg_pool()
            if not pool:
                return pd.DataFrame()
            async with pool.acquire() as conn:
                rows = await conn.fetch(
                    """SELECT d.row_data FROM smart_bi_dynamic_data d
                       JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                       WHERE d.upload_id = $1 AND u.factory_id = $2 LIMIT 50000""",
                    request.uploadId, factory_id,
                )
            data_list = [
                json.loads(row["row_data"]) if isinstance(row["row_data"], str) else row["row_data"]
                for row in rows
            ]
            if data_list:
                return pd.DataFrame(data_list)
        except Exception as e:
            logger.warning("Failed to load upload %s: %s", request.uploadId, type(e).__name__)
            return pd.DataFrame()  # Return empty — caller handles gracefully

    return pd.DataFrame()  # No data source provided — caller handles gracefully


async def _amounts_visible(http_request: Request, *, uploaded: bool) -> bool:
    """Price permission for this caller; any failure of the check means hidden."""
    try:
        check = can_view_upload_prices if uploaded else can_view_insight_prices
        return await check(http_request) is True
    except Exception as exc:  # fail closed
        logger.warning("What-If price check failed (%s); amounts hidden", type(exc).__name__)
        return False


_MASKED_SCENARIO_KEEP = ("name", "priceChangePct", "costChangePct", "trafficChangePct")


def _mask_result(result: Dict[str, Any]) -> Dict[str, Any]:
    """Without price permission every figure derived from the data is null (never 0).

    Revenue/cost/profit, margins and ratios, breakeven and the sensitivity / comparison
    series all come from the upload's money columns, so all of them are hidden; only
    the caller's own scenario inputs and the chart labels are returned.
    """
    cost_structure = {key: None for key in (result.get("costStructure") or {})}
    scenarios = [
        {key: (s.get(key) if key in _MASKED_SCENARIO_KEEP else None) for key in s}
        for s in (result.get("scenarios") or [])
    ]
    sensitivity = [
        {**cell, "grossProfit": None, "grossMargin": None}
        for cell in (result.get("sensitivityMatrix") or [])
    ]
    chart = dict(result.get("comparisonChart") or {})
    for key in ("revenues", "costs", "profits"):
        if key in chart:
            chart[key] = [None for _ in chart[key]]
    return {
        "costStructure": cost_structure,
        "scenarios": scenarios,
        "sensitivityMatrix": sensitivity,
        "comparisonChart": chart,
    }


# ---------------------------------------------------------------------------
# API endpoint
# ---------------------------------------------------------------------------

@router.post("/simulate", response_model=WhatIfResponse)
async def simulate(request: WhatIfRequest, http_request: Request):
    """Run What-If pricing simulation.

    Accepts either an upload_id (loads from PostgreSQL) or raw_data (direct).
    Returns projected revenue, cost, gross profit for each scenario,
    plus a sensitivity matrix and 3-scenario comparison chart data.
    Factory comes from the login (401 without one, 403 if the body names another);
    figures are null with ``amountsHidden`` when the caller may not see prices.
    """
    factory_id = require_same_factory(http_request, request.factoryId)
    try:
        df = await _load_data(request, factory_id)

        if df.empty:
            return WhatIfResponse(success=False, error="上传数据为空，无法进行模拟")

        # Convert request scenarios to internal ScenarioInput
        scenario_inputs = [
            ScenarioInput(
                name=s.name,
                priceChangePct=s.priceChangePct,
                costChangePct=s.costChangePct,
                trafficChangePct=s.trafficChangePct,
            )
            for s in request.scenarios
        ]

        # Use custom elasticity if provided
        sim = simulator
        if request.elasticity is not None:
            sim = WhatIfSimulator(elasticity=request.elasticity)

        try:
            result = sim.simulate(df, scenario_inputs)
        except (MissingRevenueError, MissingCostError) as missing:
            # B676: no revenue / no cost in the upload -> say so; never a made-up baseline.
            return WhatIfResponse(success=False, error=str(missing))
        visible = await _amounts_visible(http_request, uploaded=bool(request.uploadId))
        # Assumptions are model inputs, not upload amounts: shown to every caller.
        assumptions = result.get("assumptions")
        if not visible:
            result = _mask_result(result)

        return WhatIfResponse(
            success=True,
            amountsHidden=not visible,
            costStructure=result["costStructure"],
            scenarios=result["scenarios"],
            sensitivityMatrix=result["sensitivityMatrix"],
            comparisonChart=result["comparisonChart"],
            assumptions=assumptions,
        )

    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"What-If simulation error: {e}", exc_info=True)
        return WhatIfResponse(success=False, error="模拟计算失败，请稍后重试")
