"""Query-only original-row pages bound to an authenticated chart snapshot."""
from typing import List, Optional, Union

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field, StrictBool, StrictFloat, StrictInt, StrictStr

from common.ai_output_language import request_ai_locale
from smartbi.services.factory_charts import details, detail_store
from smartbi.services.factory_charts.selection import identity
from smartbi.api.factory_production_gold import _can_view_cost

router = APIRouter()


class _StrictModel(BaseModel):
    class Config:
        extra = 'forbid'


class DetailFilter(_StrictModel):
    field: str = Field(..., min_length=1, max_length=200)
    value: Union[StrictStr, StrictInt, StrictFloat, StrictBool, None]


class DetailPoint(_StrictModel):
    name: str = Field(..., min_length=1, max_length=400)
    seriesName: Optional[str] = Field(None, max_length=400)
    dataIndex: Optional[int] = Field(None, ge=0, le=20000)


class FactoryDetailsRequest(_StrictModel):
    context_id: str = Field(..., min_length=8, max_length=128)
    factory_id: Optional[str] = None
    page: int = Field(1, ge=1, le=20000)
    page_size: int = Field(50, ge=1, le=100)
    filters: List[DetailFilter] = Field(default_factory=list, max_length=8)
    point: Optional[DetailPoint] = None


@router.post('/factory-details')
async def factory_details(payload: FactoryDetailsRequest, request: Request):
    factory, user = identity(request, payload.factory_id)
    role = getattr(request.state, 'role', None)
    owner = (factory, user, role)
    can_price = _can_view_cost(role)
    try:
        requirement = await detail_store.finance_requirement_shared(payload.context_id, owner)
        if requirement:
            from smartbi.services.factory_charts.finance_auth import (
                factory_finance_access, permission_unavailable_message,
            )

            if requirement == 'receivables':
                from smartbi.services import insight_price_visibility
                from smartbi_compat.finance_locale import say
                can_price = await insight_price_visibility.can_view_insight_prices_for_spec(request, "AR_AP")
                if not can_price:
                    raise details.DetailError(403, say('AR_AP_DENIED', request_ai_locale(request)))
                requirement = 'full_scope'
            statement_detail = requirement == 'statement_amounts'
            if not (statement_detail or can_price):
                raise details.DetailError(403, '当前身份没有该财务详情查看权限')
            access = await factory_finance_access(request, factory)
            if access.decision_unavailable:
                raise details.DetailError(503, permission_unavailable_message(request_ai_locale(request)))
            if not getattr(access, requirement):
                raise details.DetailError(403, '当前身份没有该财务详情查看权限')
            if statement_detail:
                can_price = access.statement_amounts
        return await detail_store.page_shared(payload.model_dump(exclude_none=True), owner, can_price, True, request)
    except details.DetailError as exc:
        raise HTTPException(exc.status_code, exc.detail) from None
