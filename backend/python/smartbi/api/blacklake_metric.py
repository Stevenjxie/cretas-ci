"""Internal structured Blacklake metric API for the Java unified AI entry (B476).

Only Java calls this, with ``X-Internal-Secret`` + ``X-Factory-Id`` / ``X-User-Role`` / ``X-User-Id``
(auth_middleware INTERNAL_ONLY_PREFIXES). The body carries the decision model's structured
parameters; nothing here reads the user's sentence.
"""
from __future__ import annotations

import logging
from datetime import date
from typing import Literal, Optional

from fastapi import APIRouter, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field

from common.ai_output_language import request_ai_locale
from smartbi.services.factory_charts import blacklake_metric

logger = logging.getLogger(__name__)

PREFIX = "/api/internal/smartbi/blacklake-metric"
router = APIRouter(prefix=PREFIX)


class MetricBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    factory_id: str = Field(alias="factoryId", min_length=1, max_length=128)
    metric: Literal["good", "defects", "defect_rate", "yield"]
    start_date: date = Field(alias="startDate")
    end_date: date = Field(alias="endDate")
    scope: Optional[Literal["finished", "process", "all_stages"]] = None
    unit: Optional[str] = Field(default=None, max_length=16)


def _fail(status: int, code: str, message: str) -> JSONResponse:
    return JSONResponse(status_code=status, content={"success": False, "code": code, "message": message, "data": None})


@router.post("/query")
async def query_metric(body: MetricBody, request: Request):
    from smartbi_compat._rbac_role import ANALYTICS_READ_ROLES

    state = request.state
    if getattr(state, "auth_method", None) != "internal":
        return _fail(401, "INTERNAL_AUTH_REQUIRED", "Internal authentication required")
    if getattr(state, "factory_id", None) != body.factory_id:
        return _fail(403, "FACTORY_MISMATCH", "X-Factory-Id 与请求工厂不一致")
    if getattr(state, "role", None) not in ANALYTICS_READ_ROLES:
        return _fail(403, "ROLE_DENIED", "当前身份没有经营分析查看权限")
    query = blacklake_metric.MetricQuery(body.metric, body.start_date, body.end_date, body.scope, body.unit or "")
    try:
        query.validate()
    except ValueError as exc:
        return _fail(422, "INVALID_QUERY", str(exc))
    try:
        result = await blacklake_metric.answer(request, body.factory_id, query, request_ai_locale(request))
    except Exception:
        logger.warning("[blacklake-metric] read failed for %s", body.factory_id, exc_info=True)
        return _fail(503, "SOURCE_UNAVAILABLE", "黑湖快照读取失败")
    if result.status == "not_configured":
        return _fail(409, "NOT_CONFIGURED", result.text)
    return {
        "success": True,
        "message": None,
        "data": {
            "answer": result.text, "status": result.status, "metric": body.metric, "scope": result.scope,
            "startDate": body.start_date.isoformat(), "endDate": body.end_date.isoformat(),
            "source": "blacklake", "collectedAt": result.collected_at, "stale": result.stale,
        },
    }
