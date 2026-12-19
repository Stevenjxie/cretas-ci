"""Financial Dashboard API — Chart generation, batch, analysis, PPT/PDF/Excel export."""
import logging
from common.ai_output_language import DEFAULT_AI_LOCALE, output_prompt, request_ai_locale
from common.process_secret_harness import with_process_secret_harness
import json
import copy
from datetime import date
from decimal import Decimal
from functools import partial
from types import SimpleNamespace
from typing import Optional, Dict, List, Any, Literal
from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import JSONResponse, StreamingResponse
from .chart_errors import ChartInputRoute, chart_error
from pydantic import BaseModel, Field, validator, root_validator
import pandas as pd
import io

from smartbi.services.financial_dashboard import FinancialDashboardService
from smartbi.services.insight_price_visibility import can_view_insight_prices, can_view_upload_prices, financial_chart_scope
from smartbi.services.financial.base import _sanitize_for_json
from smartbi.services.financial.export_conclusions import conclusion_rows as _conclusion_rows
from smartbi.services.factory_charts.export_guard import ExportGuardRoute, validate_export
from smartbi.services.factory_charts.details import canonical_period_label
from smartbi.services.factory_charts import blacklake_ask, configured_blacklake_ask, conversation, native_period, planner_catalog
from smartbi.services.insights.answer_language import (
    AnswerLanguageError, MESSAGES, factory_analysis_prompts, require_language,
)
from smartbi.services.factory_charts.cost_authorization import is_manufacturing_cost_column, row_product_ids

logger = logging.getLogger(__name__)
router = APIRouter(route_class=ExportGuardRoute)

# Service singleton
dashboard_service = FinancialDashboardService()


class FactoryChartPeriod(BaseModel):
    year: int = Field(2026, ge=1900, le=2100)
    period_type: Literal['all', 'year', 'month_range'] = 'all'
    start_month: int = Field(1, ge=1, le=12)
    end_month: int = Field(12, ge=1, le=12)

    def check_months(self):
        if self.start_month > self.end_month:
            raise HTTPException(422, '开始月份不能晚于结束月份')
        if self.period_type == 'year' and (self.start_month != 1 or self.end_month != 12):
            raise HTTPException(422, '全年口径必须为1至12月')


class FactoryRecommendationRequest(FactoryChartPeriod):
    source: Literal['upload', 'business'] = 'business'
    upload_id: Optional[int] = Field(None, ge=1)
    inspection_upload_id: Optional[int] = Field(None, ge=1, alias='inspectionUploadId')
    cost_upload_id: Optional[int] = Field(None, ge=1, alias='costUploadId')
    factory_id: Optional[str] = None
    # Optional Shanghai day window inside the month range (relative questions
    # such as 上周).  Part of model_dump(), so it is part of every cache key.
    start_date: Optional[date] = None
    end_date: Optional[date] = None
    include_current_stock: bool = False
    include_optional: bool = True
    use_ai: bool = True
    guided: bool = False
    analysis_subject: Optional[str] = Field(None, max_length=80)
    # None keeps the legacy direct-route behaviour.  An empty list is used by
    # the AI catalogue pass, while a non-empty list lazily allocates only the
    # explicitly selected, already-authorized candidates.
    detail_candidate_ids: Optional[List[str]] = Field(None, max_items=4)

    class Config:
        allow_population_by_field_name = True
        populate_by_name = True

    @root_validator(pre=True)
    def reject_invalid_joint_ids(cls, values):
        source = values.get('source', 'business')
        keys = ('upload_id', 'inspection_upload_id', 'cost_upload_id',
                'uploadId', 'inspectionUploadId', 'costUploadId')
        for key in keys:
            if key in values and isinstance(values[key], bool):
                raise ValueError(f'{key}必须是正整数')
        related = values.get('inspection_upload_id', values.get('inspectionUploadId'))
        cost = values.get('cost_upload_id', values.get('costUploadId'))
        if source != 'upload' and (related is not None or cost is not None):
            raise ValueError('只有upload来源允许联合上传ID')
        return values

    @validator('detail_candidate_ids')
    def valid_detail_candidates(cls, value):
        if value is None:
            return value
        if any(not item or len(item) > 300 for item in value) or len(value) != len(set(value)):
            raise ValueError('详情图表标识必须非空、唯一且不超过300字符')
        return value

    @root_validator(skip_on_failure=True)
    def validate_uploaded_joint_ids(cls, values):
        inspection, cost, anchor = values.get('inspection_upload_id'), values.get('cost_upload_id'), values.get('upload_id')
        if (inspection is None) != (cost is None):
            raise ValueError('inspectionUploadId 与 costUploadId 必须同时提供')
        if inspection is not None and (anchor is None or len({anchor, inspection, cost}) != 3):
            raise ValueError('联合上传必须提供互不相同的 uploadId、inspectionUploadId、costUploadId')
        return values


class FactorySelectionRequest(BaseModel):
    factory_id: Optional[str] = None
    source: Literal['upload', 'business']
    selected_ids: List[str] = Field(..., max_items=100)

    @validator('selected_ids')
    def valid_selection(cls, value):
        if any(not item or len(item) > 300 for item in value) or len(value) != len(set(value)):
            raise ValueError('图表标识必须非空、唯一且不超过300字符')
        return value


class FactoryAnalysisPointFocus(BaseModel):
    metric: Literal['good', 'defect_rate']
    date: date
    process: str = Field(..., min_length=1, max_length=200)
    unit: str = Field(..., min_length=1, max_length=40)
    value: Decimal = Field(..., max_digits=24)
    comparison_start: Optional[date] = Field(None, alias='comparisonStart')
    comparison_end: Optional[date] = Field(None, alias='comparisonEnd')

    @root_validator(skip_on_failure=True)
    def validate_dates(cls, values):
        day, start, end = values['date'], values['comparison_start'], values['comparison_end']
        if not 2000 <= day.year <= 2100:
            raise ValueError('图表点日期超出支持范围')
        if (start is not None or end is not None) and (
            start is None or end is None or not start <= day <= end or (end - start).days >= 366
        ):
            raise ValueError('对照期间须包含图表点日期且最多为 366 天')
        return values


class FactoryAnalysisRequest(BaseModel):
    """Free-question factory analysis request (public camelCase aliases)."""
    question: str = Field(..., min_length=1, max_length=1000)
    source: Optional[Literal['upload', 'business']] = None
    upload_id: Optional[int] = Field(None, ge=1, alias='uploadId')
    inspection_upload_id: Optional[int] = Field(None, ge=1, alias='inspectionUploadId')
    cost_upload_id: Optional[int] = Field(None, ge=1, alias='costUploadId')
    factory_id: Optional[str] = Field(None, alias='factoryId')
    year: Optional[int] = Field(None, ge=1900, le=2100)
    period_type: Optional[Literal['all', 'year', 'month_range']] = Field(None, alias='periodType')
    start_month: Optional[int] = Field(None, ge=1, le=12, alias='startMonth')
    end_month: Optional[int] = Field(None, ge=1, le=12, alias='endMonth')
    analysis_subject: Optional[str] = Field(None, max_length=300, alias='analysisSubject')
    context_id: Optional[str] = Field(None, max_length=200, alias='contextId')
    point_focus: Optional[FactoryAnalysisPointFocus] = Field(None, alias='pointFocus')

    class Config:
        allow_population_by_field_name = True
        populate_by_name = True

    @root_validator(pre=True)
    def reject_invalid_joint_ids(cls, values):
        source = values.get('source', 'business')
        keys = ('upload_id', 'inspection_upload_id', 'cost_upload_id',
                'uploadId', 'inspectionUploadId', 'costUploadId')
        for key in keys:
            if key in values and isinstance(values[key], bool):
                raise ValueError(f'{key}必须是正整数')
        related = values.get('inspection_upload_id', values.get('inspectionUploadId'))
        cost = values.get('cost_upload_id', values.get('costUploadId'))
        if source != 'upload' and (related is not None or cost is not None):
            raise ValueError('只有upload来源允许联合上传ID')
        return values

    @root_validator(skip_on_failure=True)
    def validate_uploaded_joint_ids(cls, values):
        if values.get('point_focus') and (values.get('source') == 'upload' or values.get('context_id')
                                          or values.get('upload_id') or values.get('analysis_subject')):
            raise ValueError('图表点只适用于新的黑湖业务分析')
        inspection, cost, anchor = values.get('inspection_upload_id'), values.get('cost_upload_id'), values.get('upload_id')
        if (inspection is None) != (cost is None):
            raise ValueError('inspectionUploadId 与 costUploadId 必须同时提供')
        if inspection is not None and (anchor is None or len({anchor, inspection, cost}) != 3):
            raise ValueError('联合上传必须提供互不相同的 uploadId、inspectionUploadId、costUploadId')
        return values

    @validator('question')
    def question_is_not_blank(cls, value):
        if not value.strip():
            raise ValueError('问题不能为空')
        return value.strip()


@router.get('/factory-selection')
async def load_factory_selection(http_request: Request, source: Literal['upload', 'business'], factory_id: Optional[str] = None):
    from smartbi.services.factory_charts.selection import access
    return await access(http_request, factory_id, source)


@router.put('/factory-selection')
async def save_factory_selection(request: FactorySelectionRequest, http_request: Request):
    from smartbi.services.factory_charts.selection import access
    return await access(http_request, request.factory_id, request.source, request.selected_ids)


@router.get('/factory-batch-good-rate')
async def factory_batch_good_rate(http_request: Request, factory_id: Optional[str] = None,
                                  period: FactoryChartPeriod = Depends()):
    from common.tenant_identity import require_same_factory
    from smartbi_compat._rbac_role import ANALYTICS_READ_ROLES
    from smartbi.services.factory_charts import engine, sources

    tenant = require_same_factory(http_request, factory_id)
    if getattr(http_request.state, 'role', None) not in ANALYTICS_READ_ROLES:
        raise HTTPException(403, '当前身份没有经营分析查看权限')
    period.check_months()
    try:
        rows = await sources.load_completed_batch_rows(tenant, *sources.dates(period))
    except Exception:
        logger.exception('Factory batch good-product rate source read failed')
        raise HTTPException(503, '生产批次读取失败，请重试') from None
    if len(rows) > 10000:
        raise HTTPException(422, '生产批次超过安全上限，请缩小期间后重试')
    frame = pd.DataFrame([dict(row) for row in rows])
    readings, _ = engine.quantity_ratio_series(
        frame, engine.columns(frame), 'production', 'production.quality', '生产良品率', 'good', 'output')
    return {'success': True, 'data': [
        {'unit': unit, 'rate': series.total} for unit, series in readings if series.total is not None
    ], 'message': ''}


@router.get('/inventory-snapshot-skips')
async def inventory_snapshot_skips(http_request: Request, factory_id: str):
    """Same tenant and analytics scope as the quantity-only history projection."""
    from common.tenant_identity import require_same_factory
    from smartbi_compat._rbac_role import ANALYTICS_READ_ROLES
    from smartbi.services.factory_charts.finance_sources import snapshot_skips

    tenant = require_same_factory(http_request, factory_id)
    if getattr(http_request.state, 'role', None) not in ANALYTICS_READ_ROLES:
        raise HTTPException(403, '当前身份没有经营分析查看权限')
    try:
        rows = await snapshot_skips(tenant)
    except Exception as exc:
        raise HTTPException(503, '无法读取库存快照未计入物料') from exc
    return {'success': True, 'data': rows, 'message': ''}


@router.post('/factory-recommendations')
async def factory_recommendations(request: FactoryRecommendationRequest, http_request: Request):
    from common.tenant_identity import require_same_factory
    from smartbi_compat._rbac_role import ANALYTICS_READ_ROLES
    from smartbi.api.factory_production_gold import _can_view_cost
    from starlette.concurrency import run_in_threadpool
    from smartbi.services.factory_charts import blacklake_production, configured_source, engine, sources, ranking, finance_sources, operational_sources, captured_sources, trusted_business_sources, detail_store, details
    from common.smartbi_analysis_cache import request_scope

    factory_id = require_same_factory(http_request, request.factory_id)
    role = getattr(http_request.state, 'role', None)
    if role not in ANALYTICS_READ_ROLES:
        raise HTTPException(403, '当前身份没有经营分析查看权限')
    request.check_months()
    can_price = _can_view_cost(role)
    stock_ask = getattr(http_request.state, 'native_stock_question', None) if request.source == 'business' else None
    errors, extra_gaps = [], []
    window_records, window_excluded = None, []
    blacklake_catalogue = False
    if request.start_date or request.end_date:
        if request.source == 'upload':
            raise HTTPException(422, '上传报表不支持按日期窗口分析')
        if not (request.start_date and request.end_date) or request.start_date > request.end_date:
            raise HTTPException(422, '日期窗口必须同时给出起止日期，且起不晚于止')
    if request.include_current_stock and (request.source != 'business' or
            ((request.start_date or request.end_date or request.period_type != 'all')
             and not native_period.is_today(request.start_date, request.end_date))):
        raise HTTPException(422, '当前库存只能与今天的日期窗口一起读取')
    if request.source == 'upload':
        if not request.upload_id:
            raise HTTPException(422, '请先选择本厂上传报表')
        if request.inspection_upload_id is not None and not can_price:
            raise HTTPException(403, '当前身份没有成本查看权限，不能读取联合成本上传')
        try:
            load_request = FinancialDashboardRequest(upload_id=request.upload_id)
            if request.inspection_upload_id is None:
                frame = await _load_data(load_request, factory_id, http_request)
            else:
                frame = await _load_data(load_request, factory_id, http_request,
                                         require_cost_authorization=True)
            if request.inspection_upload_id is not None:
                from smartbi.services.factory_charts.uploaded_joint import parse_selection, prepare_uploaded_join, dataset_for_join
                selection = parse_selection({'uploadId': request.upload_id,
                                             'inspectionUploadId': request.inspection_upload_id,
                                             'costUploadId': request.cost_upload_id})
                inspection = await _load_data(FinancialDashboardRequest(upload_id=selection.inspection_upload_id), factory_id,
                                               http_request, require_cost_authorization=True)
                cost = await _load_data(FinancialDashboardRequest(upload_id=selection.cost_upload_id), factory_id, http_request,
                                        require_cost_authorization=True)
                if len(frame) > 20000 or len(inspection) > 20000 or len(cost) > 20000:
                    raise HTTPException(422, '联合上传任一报表超过两万行安全上限，请拆分报表后重试')
                joined, join_gaps = prepare_uploaded_join(
                    engine.Dataset(frame, f'upload-{selection.production_upload_id}'),
                    engine.Dataset(inspection, f'upload-{selection.inspection_upload_id}'),
                    engine.Dataset(cost, f'upload-{selection.cost_upload_id}'))
                if joined is None:
                    return JSONResponse(status_code=422, content={'success': False, 'message': '上传数据无法形成完整生产-质检-成本联合分析', 'data': {'gaps': join_gaps, 'jointUploads': {'inspectionUploadId': selection.inspection_upload_id, 'costUploadId': selection.cost_upload_id}}})
                datasets = [dataset_for_join(selection, joined)]
                extra_gaps.extend(join_gaps)
            else:
                datasets = [engine.Dataset(frame, f'upload-{request.upload_id} · 本厂上传报表',
                                           engine.is_financial(frame), load_request.sheet_name or '')]
        except DataSourceError as e:
            return e.response()
        if len(frame) > 20000:
            raise HTTPException(422, '报表超过两万行安全上限，请拆分报表后重试')
        if request.guided and request.inspection_upload_id is None and not request.analysis_subject:
            http_request.state.factory_upload_frame = (factory_id, request.upload_id, frame)
    else:
        try:
            blacklake_catalogue = await configured_source.is_blacklake(http_request, factory_id)
        except Exception:
            logger.exception("Factory chart source verification failed")
            raise HTTPException(503, "暂时无法核实本厂分析数据来源") from None
        load_key = (factory_id, role, request.start_date, request.end_date, request.year, request.period_type,
                    request.start_month, request.end_month, request.include_current_stock,
                    request.analysis_subject if stock_ask and conversation.is_joint_intent(stock_ask.question) else None)
        loaded = getattr(http_request.state, 'native_stock_load', None) if stock_ask else None
        if blacklake_catalogue:
            datasets, errors, extra_gaps = await configured_source.load(factory_id, request, can_price, http_request)
        elif loaded and loaded[0] == load_key:
            datasets, errors, extra_gaps = [list(items) for items in loaded[1]]
        else:
            datasets, errors, extra_gaps = await sources.load(factory_id, request, can_price, auth_request=http_request)
            from smartbi.services.factory_charts.finance_auth import factory_finance_access
            finance_access = await factory_finance_access(http_request, factory_id)
            extra_data, extra_errors, more_gaps = await finance_sources.load(
                factory_id, request, finance_access, auth_request=http_request, can_view_prices=can_price,
                locale=request_ai_locale(http_request))
            datasets.extend(extra_data)
            errors.extend(extra_errors)
            extra_gaps.extend(more_gaps)
            for loader in (operational_sources.load, captured_sources.load, trusted_business_sources.load):
                more_data, more_errors, source_gaps = await loader(factory_id, request, can_price)
                datasets.extend(more_data)
                errors.extend(more_errors)
                extra_gaps.extend(source_gaps)
            if getattr(http_request.state, 'factory_ask_turn', False):
                # Every business ask turn offers the order source to the planner;
                # no sentence rule decides whether the capability exists.  Java
                # procurement permission and the PURCHASE price policy decide
                # whether order lines and their amounts are read.
                from smartbi.services.factory_charts import purchase_order_sources
                more_data, more_errors, source_gaps = await purchase_order_sources.load(
                    factory_id, request, http_request)
                datasets.extend(more_data)
                errors.extend(more_errors)
                extra_gaps.extend(source_gaps)
            if stock_ask:
                http_request.state.native_stock_load = (load_key, tuple(map(tuple, (datasets, errors, extra_gaps))))
        if not datasets and errors:
            failure = {'sourceErrors': errors}
            if request.start_date and request.end_date:
                failure['period'] = {'label': canonical_period_label(request), 'year': request.year,
                                     'periodType': request.period_type, 'startMonth': request.start_month,
                                     'endMonth': request.end_month, 'startDate': request.start_date.isoformat(),
                                     'endDate': request.end_date.isoformat()}
            return JSONResponse(status_code=503, content={
                'success': False, 'message': '工厂数据来源读取失败，请重试', 'data': failure,
            })
    # The catalogue is deliberately built from the already-authorized datasets;
    # it never asks a broad source for product names.  Apply a selected subject
    # before chart generation so a missing subject cannot silently become a
    # full-factory answer.
    stock_read_at = native_period.read_at() if request.include_current_stock else None
    material_stock = bool(stock_ask and native_period.material_stock_listing(stock_ask.question))
    subject_options = {'material_stock': True} if material_stock else {}
    ar_mask = {}
    if any(gap.get('id') in {'finance.permissions', 'finance.unavailable'} for gap in extra_gaps):
        from smartbi_compat.finance_locale import say
        ar_mask = {'amountsHidden': True, 'receivableAmount': None,
                   'arApAmountNotice': say('AR_AP_DENIED', request_ai_locale(http_request))}
    subjects = engine.analysis_subjects(datasets, can_price, **subject_options)
    scoped_datasets, subject_gap, scope_label = engine.scope_datasets(
        datasets, request, subjects, can_price, **subject_options)
    scoped_gaps = []
    for gap in extra_gaps:
        if gap.get('id') == 'finished_goods.current_snapshot' and '_bySubject' in gap:
            gap = dict(gap)
            by_subject = gap.pop('_bySubject')
            if request.guided and request.analysis_subject:
                if subject_gap and subject_gap.get('id') == 'analysis.subject':
                    continue
                selected = by_subject.get(request.analysis_subject)
                if not selected:
                    continue
                gap.update(selected)
        scoped_gaps.append(gap)
    extra_gaps = scoped_gaps
    if material_stock:
        material_ids = {
            str(value) for dataset in scoped_datasets if dataset.source.startswith("inventory ·")
            for value in dataset.frame.get("物料ID", pd.Series(dtype=str)).dropna()
        } if request.analysis_subject else set()
        http_request.state.native_material_id = next(iter(material_ids)) if len(material_ids) == 1 else None
    stock_datasets = native_period.current_stock_datasets(scoped_datasets) if request.include_current_stock else []
    if stock_ask:
        http_request.state.native_stock_datasets = native_period.current_stock_datasets(scoped_datasets)
    inbound_question = (getattr(http_request.state, 'native_inbound_question', None)
                        if request.source == 'business' else None)
    inbound = None
    if (inbound_question and request.start_date and request.end_date and not subject_gap
            and not any(error.get('source') == 'purchase' for error in errors)):
        inbound = native_period.inbound_totals(
            scoped_datasets, inbound_question, request.start_date, request.end_date)
    if request.source != 'upload' and request.start_date and request.end_date:
        # Names resolve and the product is selected against the full catalogue (same single
        # fetch); only then is the day window applied, so a product with no rows in the window
        # is "no records", not "unknown product", and other products' rows are never credited.
        scoped_datasets, window_excluded, window_records = native_period.apply_to_datasets(
            scoped_datasets, request.start_date, request.end_date)
    production_read = None
    if request.source == 'business' and not blacklake_catalogue and request.start_date and request.end_date:
        production_sources = [item for item in datasets if item.source.split(' · ', 1)[0] == 'production']
        error = next((item for item in errors if item.get('source') == 'production'), None)
        production_read = {'source': 'production', 'label': '已完成生产批次',
                           'startDate': request.start_date.isoformat(), 'endDate': request.end_date.isoformat()}
        if error or not production_sources or any(not item.frame.empty and '日期' not in item.frame
                                                   for item in production_sources):
            production_read.update(status='error', message=error['message'] if error else '未能核实生产批次读取')
        else:
            production_read.update(status='read', rowCount=sum(
                len(item.frame) for item in scoped_datasets if item.source.split(' · ', 1)[0] == 'production'
            ))
    candidates, gaps = await run_in_threadpool(engine.build, scoped_datasets, request, can_price)
    http_request.state.native_inbound_totals = None
    if inbound is not None:
        if native_period.purchase_inbound_question(inbound_question):
            # A trend requires two dates per unit. When the read is empty or
            # has units a single chart cannot represent, answer from the rows.
            if len(inbound) != 1 or not any(
                candidate['id'].startswith('purchase.purchase.quantity@') for candidate in candidates
            ):
                http_request.state.native_inbound_totals = inbound
        elif (inbound and request.start_date == request.end_date
              and not native_period.has_object_evidence({'inbound'}, candidates)):
            http_request.state.native_inbound_totals = inbound
    stock_readings = None
    if request.include_current_stock:
        balances, failed_stock = native_period.stock_totals(stock_datasets)
        failed_stock.update(error['source'] for error in errors
                            if error.get('source') in native_period.CURRENT_STOCK_SOURCES)
        finished_gaps = [gap for gap in extra_gaps if gap.get('id') == 'finished_goods.current_snapshot']
        if finished_gaps:
            failed_stock.add('finished-goods-inventory')
        read_sources = native_period.stock_source_keys(stock_datasets) - failed_stock
        unavailable_stock = native_period.CURRENT_STOCK_SOURCES - read_sources
        stock_readings = {'readAt': stock_read_at, 'balances': balances,
                          'readSources': sorted(read_sources), 'failedSources': sorted(failed_stock),
                          'unavailableSources': sorted(unavailable_stock)}
        stock_readings['negativeFinishedRows'] = sum(
            int(dataset.frame['数量'].lt(0).sum()) for dataset in stock_datasets
            if dataset.source.startswith('finished-goods-inventory ·') and '数量' in dataset.frame)
        stock_readings['missingFinishedQuantityRows'] = sum(gap.get('missingQuantityRows', 0) for gap in finished_gaps)
        if request.start_date and request.end_date:
            stock_readings['production'] = native_period.production_totals(scoped_datasets)
            # Build snapshot charts on their own scope. They cannot take part in
            # any of the date-window builder's cross-source calculations.
            stock_request = request.model_copy(update={'period_type': 'all', 'start_date': None, 'end_date': None})
            stock_candidates, stock_gaps = await run_in_threadpool(engine.build, stock_datasets, stock_request, can_price)
            candidates.extend(stock_candidates)
            gaps.extend(stock_gaps)
            scoped_datasets = [*scoped_datasets, *stock_datasets]
    if subject_gap:
        gaps.append(subject_gap)
    errors.extend({'source': gap['title'], 'message': gap['missing'][0]} for gap in gaps if gap.get('error'))
    rank_version = request.model_dump(exclude={'factory_id', 'detail_candidate_ids', 'include_current_stock'}
                                     | ({'start_date', 'end_date'} if request.start_date is None and request.end_date is None else set()))
    if request.start_date and request.end_date:
        rank_version.update(nativeWindowVersion=native_period.WINDOW_CACHE_VERSION,
                            include_current_stock=request.include_current_stock)
    from common.tenant_identity import caller_user_id
    user_id = caller_user_id(http_request)
    if stock_readings is not None:
        pending_subject = (stock_ask and not request.analysis_subject
                           and conversation.resolve_subject(stock_ask.question, subjects, stock_ask.analysis_subject)[0])
        requested_sources = native_period.stock_sources(stock_ask.question) if stock_ask else native_period.CURRENT_STOCK_SOURCES
        has_balance = any(row['source'] in requested_sources for row in stock_readings['balances'])
        missing_production = (stock_ask and request.start_date and native_period.production_question(stock_ask.question)
                              and not stock_readings.get('production'))
        cache_scope = (request_scope(http_request)
                       if has_balance and not (errors or unavailable_stock or pending_subject or missing_production) else None)
        candidates, order = await ranking.rank_current_stock(
            candidates, request.use_ai and not pending_subject, cache_scope,
            data_version={**rank_version, 'actor': user_id, 'canPrice': can_price},
            stock=stock_readings, content_hash=native_period.stock_fingerprint(stock_datasets))
    else:
        candidates, order = await ranking.rank(candidates, request.use_ai, cache_scope=request_scope(http_request),
                                               data_version=rank_version)
    # These three legacy gaps describe missing capture, not missing data in
    # unrelated datasets. Remove each only after its trusted business adapter
    # has produced the corresponding real candidate for this period.
    proven = set()
    for candidate in candidates:
        source = str(candidate.get('source', '')).split(' · ', 1)[0]
        metric = str(candidate.get('id', ''))
        if source == 'sales-sales_channel' and 'finance.channel_analysis' in metric:
            proven.add('sales.channel')
        if source in ('sales-department_id', 'department') and 'finance.business_unit_analysis' in metric:
            proven.add('finance.unit-source')
        if source in ('oee', 'oee-sheet') and 'production.oee' in metric:
            proven.add('production.oee-source')
    extra_gaps = [gap for gap in extra_gaps if gap.get('id') not in proven]
    if stock_ask and request.detail_candidate_ids == []:
        async def register_current_details(ids):
            if user_id is None or user_id <= 0:
                return []
            chosen = [item for item in candidates if item.get('id') in ids]
            return await detail_store.register_shared(chosen, scoped_datasets, request,
                                                       (factory_id, user_id, role), can_price)

        http_request.state.native_stock_details = register_current_details
    if request.detail_candidate_ids is not None:
        authorized_by_id = {str(item.get('id')): item for item in candidates if item.get('id')}
        requested_ids = list(request.detail_candidate_ids)
        unknown_ids = [item_id for item_id in requested_ids if item_id not in authorized_by_id]
        if unknown_ids:
            raise HTTPException(422, '详情图表不在当前授权目录中')
        detail_candidates = [authorized_by_id[item_id] for item_id in requested_ids]
    else:
        detail_candidates = candidates
    if user_id is not None and user_id > 0 and request.detail_candidate_ids == []:
        # Discovery remains stateless: prepare the same opaque immutable
        # snapshot proof, but do not consume a shared context or touch PG.
        candidates = detail_store.prepare_shared_metadata(
            candidates, scoped_datasets, request, (factory_id, user_id, role), can_price)
    elif user_id is not None and user_id > 0 and (request.detail_candidate_ids is None or detail_candidates):
        try:
            registered = await detail_store.register_shared(detail_candidates, scoped_datasets,
                                                             request, (factory_id, user_id, role), can_price)
            if request.detail_candidate_ids is None:
                candidates = registered
            else:
                registered_by_id = {str(item.get('id')): item for item in registered if item.get('id')}
                candidates = [registered_by_id.get(str(item.get('id')), item) for item in candidates]
        except details.DetailError as exc:
            raise HTTPException(exc.status_code, exc.detail) from None
    from smartbi.services.factory_charts.selection_groups import default_selection
    label = canonical_period_label(request)
    report_scope = blacklake_production.report_scope(datasets, scoped_datasets) if request.guided else None
    return _sanitize_for_json({'success': True, 'data': {
        'factoryId': factory_id, 'source': request.source,
        'uploadId': request.upload_id if request.source == 'upload' else None,
        'jointUploads': ({'inspectionUploadId': request.inspection_upload_id,
                          'costUploadId': request.cost_upload_id}
                         if request.inspection_upload_id is not None else None),
        'sourceLabel': ('黑湖' if blacklake_catalogue else '本厂业务系统')
                       if request.source == 'business' else f'本厂上传报表 #{request.upload_id}',
        'period': {'label': label, 'year': request.year, 'periodType': request.period_type,
                   'startMonth': request.start_month, 'endMonth': request.end_month,
                   **({'startDate': request.start_date.isoformat(), 'endDate': request.end_date.isoformat()}
                      if request.start_date and request.end_date else {})}, 'ranking': order,
        'cacheHit': order.get('cacheHit', False),
        **({'cacheToken': order['cacheToken']} if order.get('cacheToken') else {}),
        'recommendations': candidates, 'defaultSelection': default_selection(candidates, guided=request.guided),
        'subjects': subjects,
        'analysisSubject': request.analysis_subject,
        'analysisScopeLabel': scope_label,
        **({'blacklakeReport': report_scope} if report_scope is not None else {}),
        **({'windowRecords': window_records, 'windowExcluded': window_excluded} if window_records is not None else {}),
        **({'sourceReads': [production_read]} if production_read else {}),
        **({'currentStock': stock_readings} if stock_readings is not None else {}),
        'unavailable': gaps + extra_gaps,
        **ar_mask,
        'sourceErrors': errors,
    }})


def _recommendation_body(response: Any) -> dict[str, Any]:
    """Read the existing recommendation route's JSON without changing its contract."""
    if isinstance(response, JSONResponse):
        status = int(response.status_code)
        raw = response.body
        payload = json.loads(raw.decode('utf-8') if isinstance(raw, bytes) else raw)
        if status >= 400:
            if isinstance(payload.get('data'), dict) and payload['data'].get('sourceErrors'):
                return payload
            raise HTTPException(status, payload.get('message', '工厂图表数据暂不可用'))
        return payload
    if isinstance(response, dict):
        return response
    raise HTTPException(503, '工厂图表数据暂不可用')


def _exact_day_ranges(http_request, source: str, recommendation_data) -> bool:
    """A written day range (YYYY年M月D日至M月D日) resolves on native business questions, not only configured Blacklake.

    The legacy Blacklake report stays month-granular (it answers with a whole-month notice), so it is excluded.
    """
    if getattr(http_request.state, 'configured_blacklake_date_ranges', False):
        return True
    return source == 'business' and recommendation_data.get('blacklakeReport') is None


def _recommendation_request(source: str, upload_id: Optional[int], factory_id: str,
                            scope: dict[str, Any], *, guided: bool = False,
                            analysis_subject: Optional[str] = None,
                            detail_candidate_ids: Optional[List[str]] = (),
                            inspection_upload_id: Optional[int] = None,
                            cost_upload_id: Optional[int] = None) -> FactoryRecommendationRequest:
    window = native_period.window_of(scope)
    include_stock = bool(scope.get(native_period.STOCK_KEY)) and (
        native_period.is_today(*window) if window else scope.get('period_type', 'all') == 'all')
    selection = scope.get('uploadedJoinSelection') if isinstance(scope, dict) else None
    if isinstance(selection, dict):
        inspection_upload_id = inspection_upload_id or selection.get('inspectionUploadId')
        cost_upload_id = cost_upload_id or selection.get('costUploadId')
    return FactoryRecommendationRequest(
        source=source, upload_id=upload_id, factory_id=factory_id,
        year=int(scope.get('year', 2026)),
        period_type=scope.get('period_type', 'all'),
        start_month=int(scope.get('start_month', 1)),
        end_month=int(scope.get('end_month', 12)),
        start_date=window[0] if window else None, end_date=window[1] if window else None,
        include_current_stock=include_stock,
        include_optional=True, use_ai=include_stock, guided=guided,
        analysis_subject=analysis_subject,
        detail_candidate_ids=detail_candidate_ids,
        inspection_upload_id=inspection_upload_id,
        cost_upload_id=cost_upload_id,
    )


def _analysis_response(data: dict[str, Any], *, factory_id: str, source: str,
                      question: str, status: str, answer: str, selected_ids: list[str],
                      recommendations: list[dict[str, Any]], catalog: list[dict[str, Any]],
                      facts: list[dict[str, Any]], limitations: list[str],
                      context_id: str, subjects: list[dict[str, Any]],
                      follow_up_questions: list[str],
                      planner_mode: Optional[dict[str, Any]] = None) -> dict[str, Any]:
    period = data.get('period') or {}
    if period.get('periodType') == 'all' and period.get('startDate') and period.get('endDate'):
        start, end = (date.fromisoformat(period[key]) for key in ('startDate', 'endDate'))
        period = {**period, 'periodType': 'date_range', 'year': start.year,
                  'startMonth': start.month, 'endMonth': end.month}
    # Keep the public response stable and camelCase while selected
    # recommendations remain byte-for-byte the trusted legacy candidates.
    return _sanitize_for_json({'success': True, 'data': {
        'factoryId': factory_id,
        'source': source,
        'uploadId': data.get('uploadId'),
        'sourceLabel': data.get('sourceLabel'),
        'jointUploads': data.get('jointUploads'),
        'period': period,
        'analysisSubject': data.get('analysisSubject'),
        'analysisScopeLabel': data.get('analysisScopeLabel'),
        'question': question,
        'status': status,
        'answer': answer,
        'selectedIds': selected_ids,
        'recommendations': recommendations,
        'catalog': catalog,
        **{key: data[key] for key in ('amountsHidden', 'receivableAmount', 'arApAmountNotice') if key in data},
        'facts': facts,
        'limitations': limitations,
        'sourceErrors': data.get('sourceErrors') or [],
        **({'sourceReads': data['sourceReads']} if data.get('sourceReads') else {}),
        'followUpQuestions': follow_up_questions,
        'contextId': context_id,
        'subjects': subjects,
        'cacheHit': bool(planner_mode and planner_mode.get('cacheHit')),
        **({'cacheToken': planner_mode['cacheToken']} if planner_mode and planner_mode.get('cacheToken') else {}),
        **({'plannerMode': planner_mode} if planner_mode is not None else {}),
    }, 'message': answer if status != 'answered' else '工厂分析完成'})


def _configured_blacklake_response(request, factory_id, context, result, locale):
    ids = [chart['id'] for chart in result.charts]
    catalog = conversation.semantic_catalog(result.catalog_charts)
    conversation.touch_context(context, request.question, ids, scope=result.scope,
                               unresolved_product=result.subject_pending,
                               unresolved_period=bool(result.period_error), period_error=result.period_error)
    return _analysis_response(
        {'sourceLabel': result.source_label, 'period': result.period,
         'analysisSubject': result.scope.get('analysis_subject'), 'analysisScopeLabel': result.subject_label},
        factory_id=factory_id, source=context.source, question=request.question,
        status=result.status, answer=result.text, selected_ids=ids, recommendations=result.charts,
        catalog=catalog, facts=conversation.facts_for(result.charts),
        limitations=conversation.limitations_for(result.charts, catalog, request.question), context_id=context.context_id,
        subjects=result.subjects or [],
        follow_up_questions=blacklake_ask.follow_up_questions(result.catalog_charts, ids, locale),
        planner_mode=result.planner_mode or {'mode': 'rule'},
    )


async def _selected_upload_analysis(request, http_request, factory_id, owner, scope, upload_id, context=None):
    """Use the shared Ask calculation for a single, unconstrained uploaded report."""
    if (not upload_id or request.inspection_upload_id or scope.get('uploadedJoinSelection')
            or scope.get('period_type') != 'all' or request.analysis_subject or scope.get('analysis_subject')
            or (context and (context.unresolved_product or context.unresolved_period))):
        return None
    authorized = getattr(http_request.state, 'factory_upload_frame', None)
    if authorized is None or authorized[:2] != (factory_id, upload_id):
        return None
    from smartbi.api import chat

    calculation_frame = authorized[2].drop(columns=['员工姓名'], errors='ignore')
    analysis = await chat._bound_upload_json(
        chat.GeneralAnalysisRequest(query=request.question, sheet_id=str(upload_id), upload_explicitly_selected=True),
        factory_id, upload_id, request_ai_locale(http_request),
        restricted=not await can_view_upload_prices(http_request),
        authorized_frame=calculation_frame,
    )
    if not analysis.upload_computed:
        return None
    fresh = context is None
    try:
        if fresh:
            context = await conversation.create_shared_context(owner, 'upload', upload_id, scope)
        conversation.touch_context(context, request.question, [], scope=scope)
        response = _analysis_response(
            {'uploadId': upload_id, 'sourceLabel': f'本厂上传报表 #{upload_id}',
             'period': {'label': '全部历史', 'periodType': 'all', 'year': scope.get('year'),
                        'startMonth': scope.get('start_month'), 'endMonth': scope.get('end_month')}},
            factory_id=factory_id, source='upload', question=request.question, status='answered',
            answer=analysis.answer, selected_ids=[], recommendations=[], catalog=[], facts=[],
            limitations=[], context_id=context.context_id, subjects=[], follow_up_questions=[],
        )
        if fresh:
            await conversation.save_shared_context(context)
        return response
    except Exception as exc:
        if fresh and context is not None:
            await conversation.release_shared_context(context)
        if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
            raise HTTPException(exc.status_code, exc.detail) from None
        raise


async def _business_parameters(request, http_request, factory_id, base, data, history=()):
    """Resolve both turns against this request's metadata, never saved product labels."""
    from common.smartbi_analysis_cache import request_scope

    subjects = data.get('subjects') or []
    mode = await conversation.business_scope(
        request.question, factory_id, base, subjects, data.get('recommendations') or [], history,
        cache_scope=request_scope(http_request))
    subject, error, matches = conversation.planned_subject(
        mode, request.question, subjects, request.analysis_subject)
    result, period_error = _business_period(request, http_request, base, data, mode, subject, error)
    condition = mode.get('requiredFilter')
    items = conversation.metric_items(mode, request.question)
    if mode.get('mode') != 'ai':
        code = 'FA_MODEL_ERROR' if mode.get('scopeFailure') else 'FA_NON_AI'
    elif not _scope_excerpt(condition, request.question):
        code = 'FA_FILTER_TEXT'
    else:
        code = error or period_error or (None if items else 'FA_METRIC')
    _log_business_scope(factory_id, mode, matches, code)
    if code:
        if code == 'FA_MULTIPLE':
            http_request.state.matching_products = list(matches.values())
        if code == error:
            return result, code, None
        return (result if code == 'FA_METRIC' else base), None, code
    if subject:
        result['analysis_subject'] = subject
    http_request.state.business_subject = subject
    http_request.state.business_filter = condition
    http_request.state.business_metrics = items
    return result, None, None


def _log_business_scope(factory_id, mode, matches, code):
    from common.middleware.correlation import get_correlation_id

    def category(key, allowed):
        value = mode.get(key)
        return value if value is None or value in allowed else 'invalid'

    text, periods, metrics = (mode.get(key) for key in ('subjectText', 'periods', 'metrics'))
    state = ('null' if text is None else 'invalid' if not isinstance(text, str)
             else 'nonempty' if text else 'empty')
    record = {
        'factoryId': factory_id, 'traceId': get_correlation_id(),
        'plannerMode': category('mode', ('ai', 'rule', 'unavailable')),
        'model': mode.get('scopeModel'), 'scopeCacheHit': mode.get('cache') == 'hit',
        'subjectKind': category('subjectKind', conversation.SUBJECT_KINDS),
        'subjectTextState': state, 'subjectTextLength': len(text) if isinstance(text, str) else None,
        'matchCount': len(matches) if matches is not None else None,
        'periodKind': category('periodKind', ('range', 'inherit', 'unknown')),
        'periodType': type(periods).__name__,
        'periodCount': len(periods) if isinstance(periods, list) else None,
        'periods': [{key: isinstance(item, dict) and bool(item.get(key)) for key in ('start', 'end')}
                    for item in periods] if isinstance(periods, list) else None,
        'metricType': type(metrics).__name__,
        'metricCount': len(metrics) if isinstance(metrics, list) else None,
        'metricTypes': [type(item).__name__ for item in metrics] if isinstance(metrics, list) else None,
        'reasonCode': code or 'FA_OK',
    }
    if 'subjectKind' in mode and mode['subjectKind'] not in conversation.SUBJECT_KINDS:
        raw = mode['subjectKind']
        if not isinstance(raw, str):
            raw = 'null' if raw is None else type(raw).__name__
        record['subjectKindRaw'] = ''.join(
            ch if 'a' <= ch <= 'z' or ch in '_-' else '?' for ch in raw[:24])
    logger.info("factory_scope %s", json.dumps(record, separators=(',', ':')),
                extra={'correlation_id': record['traceId']})


def _scope_excerpt(value, question):
    return isinstance(value, str) and value in question and (not value or bool(value.strip()))


def _expand_business_month(raw, bounds):
    """Only YYYY-MM denotes a whole month. A missing day-range endpoint is still invalid."""
    from calendar import monthrange

    if not isinstance(raw, list):
        return raw
    # A monthly series may enumerate an independently resolved calendar year.
    # Never fill gaps or collapse arbitrary comparison periods.
    if len(raw) == 12 and bounds and bounds[0]:
        year = bounds[0].year
        if bounds == (date(year, 1, 1), date(year, 12, 31)) and all(
                isinstance(item, dict) and set(item) == {'start', 'end', 'label'}
                and item['start'] == f'{year}-{index:02}' and item['end'] == ''
                and isinstance(item['label'], str) and item['label'].strip()
                for index, item in enumerate(raw, 1)):
            return [dict(start=bounds[0].isoformat(), end=bounds[1].isoformat(), label=str(year))]
    if len(raw) != 1 or not isinstance(raw[0], dict):
        return raw
    item = raw[0]
    start = item.get('start')
    if not isinstance(start, str) or len(start) != 7 or item.get('end') not in (None, ''):
        return raw
    first = date.fromisoformat(start + '-01')
    if first.isoformat()[:7] != start:
        return raw
    last = first.replace(day=monthrange(first.year, first.month)[1])
    if bounds and bounds[0] == first and first <= bounds[1] <= last:
        from smartbi.services.external_production import business_today
        if bounds[1] == business_today():
            last = bounds[1]
    return [dict(item, start=first.isoformat(), end=last.isoformat())]


def _business_period(request, http_request, base, data, mode, subject, error):
    from smartbi.services.factory_charts import sources

    quote = mode.get('periodText')
    question = request.question
    if subject and not error and mode.get('subjectText'):
        question = question.replace(mode['subjectText'], ' ')
    natural, conflict = _natural_analysis_period(
        request, question, base, 'business', _exact_day_ranges(http_request, 'business', data))
    bounds = None
    if not conflict and (native_period.calendar_spans(question) or native_period.has_token(question, 'business')):
        bounds = native_period.window_of(natural) or sources.dates(SimpleNamespace(**natural))
    raw = mode.get('periods')
    if not _scope_excerpt(quote, request.question):
        # A normalized ISO month must agree with both the independent calendar and the plan.
        if not (bounds and bounds[0] and quote == bounds[0].isoformat()[:7] == bounds[1].isoformat()[:7]
                and isinstance(raw, list) and len(raw) == 1 and isinstance(raw[0], dict)
                and raw[0].get('start') == quote):
            return base, 'FA_PERIOD_TEXT'
    if bool(quote) != (mode.get('periodKind') == 'range'):
        return base, 'FA_PERIOD_KIND'
    if conflict:
        http_request.state.period_detail = conflict
        return base, 'FA_NATURAL_PERIOD'
    try:
        periods = configured_blacklake_ask._validated_periods(_expand_business_month(raw, bounds))
    except (ValueError, TypeError):
        return base, 'FA_PERIOD_INVALID'
    if mode.get('periodKind') == 'range' and len(periods) == 1:
        start, end = periods[0].start, periods[0].end
        explicit = request.period_type in {'year', 'month_range'} or (
            request.period_type is None and any(value is not None for value in (
                request.year, request.start_month, request.end_month)))
        if explicit:
            lower, upper = sources.dates(SimpleNamespace(**base))
            if not lower or not (lower <= start <= end <= upper):
                return base, 'FA_EXPLICIT_CONFLICT'
        if bounds and bounds != (start, end):
            return base, 'FA_CALENDAR_CONFLICT'
        result = native_period.window_scope(base, start, end)
        if natural.get(native_period.STOCK_KEY):
            result[native_period.STOCK_KEY] = True
        http_request.state.business_period_resolved = True
    elif mode.get('periodKind') == 'inherit' and not periods:
        result = dict(natural)
    else:
        return base, 'FA_SCOPE_PERIOD'
    return result, None


async def _scope_clarification(request, http_request, factory_id, context, data, subjects, scope, subject_error, code):
    # Preserve the existing history/transit availability notice for stock period conflicts.
    if code == 'FA_NATURAL_PERIOD' and getattr(http_request.state, 'native_stock_question', None):
        response = await _render_factory_analysis_turn(
            request, http_request, factory_id, context, data, subjects, None,
            period_error=http_request.state.period_detail, scope=scope)
        response['data']['reasonCode'] = code
        return response
    locale = request_ai_locale(http_request)
    message, = factory_analysis_prompts(locale, code)
    answer = message
    if code == 'FA_NATURAL_PERIOD' and locale == 'zh-CN':
        answer += ' ' + http_request.state.period_detail
    prompts = []
    if subject_error:
        prompts = factory_analysis_prompts(locale, 'product', 'cancel')
        if code == 'FA_MULTIPLE':
            prompts = [str(item.get('label') or item.get('sku') or item['id'])
                       for item in http_request.state.matching_products]
            answer += ' ' + ' / '.join(prompts)
        elif code == 'FA_CATALOG_MISS':
            answer += factory_analysis_prompts(locale, 'catalog_next')[0]
    pending = code not in ('FA_METRIC', 'FA_FILTER_TEXT', 'FA_MODEL_ERROR', 'FA_NON_AI') and not subject_error
    if pending:
        prompts = factory_analysis_prompts(locale, 'period', 'period_example')
    conversation.touch_context(context, request.question, [], scope=scope,
        unresolved_product=True if subject_error else None,
        unresolved_period=True if pending else (False if getattr(http_request.state, 'business_period_resolved', False) else None),
        period_error=message if pending else None)
    # A validated window is safe to report without querying unfiltered facts.
    window = native_period.window_of(scope)
    period = data.get('period')
    if window:
        start, end = window
        period = configured_blacklake_ask._period_metadata(scope, f'{start} – {end}', start, end)
    response = _analysis_response({
        'period': period, 'sourceErrors': data.get('sourceErrors'), 'sourceLabel': data.get('sourceLabel'),
        **{key: data[key] for key in ('amountsHidden', 'arApAmountNotice') if key in data},
    },
        factory_id=factory_id, source=context.source, question=request.question, status='clarification',
        answer=answer, selected_ids=[], recommendations=[], catalog=[], facts=[], limitations=[message],
        context_id=context.context_id, subjects=subjects if subject_error else [], follow_up_questions=prompts)
    response['data']['reasonCode'] = code
    return response


def _stock_scope_question(question: str) -> str:
    # Normalize complete balance questions only for snapshot scope. Keep the
    # original text for subject resolution, history, and the public response.
    return {
        '成品当前库存': '当前成品库存',
        '半成品当前库存': '当前半成品库存',
    }.get(native_period._stock_sentence(question), question)


def _natural_analysis_period(request, question, base_scope, source, exact_ranges):
    period_query = _stock_scope_question(request.question) if source == 'business' else request.question
    if question == request.question:
        question = period_query
    window_scope, error = native_period.resolve(question, base_scope, source=source, exact_ranges=exact_ranges)
    scope = window_scope
    if not error:
        scope, error = conversation.resolve_period(
            native_period.strip(question, source, exact_ranges=exact_ranges), window_scope)
    if not error:
        scope, error = native_period.finish(question, window_scope, scope, source)
    if not native_period.requests_stock_snapshot(period_query):
        scope.pop(native_period.STOCK_KEY, None)
    hard_explicit = (request.period_type in {'year', 'month_range'} or
                     (request.period_type is None and any(value is not None for value in (
                         request.year, request.start_month, request.end_month))))
    if not error and hard_explicit:
        if native_period.matches_explicit_calendar(question, base_scope, scope):
            scope = base_scope
        elif scope != base_scope and not native_period.exact_range_within_explicit(question, base_scope, scope):
            error = '问题中的自然语言期间与显式期间不一致，请只指定一个期间'
    return scope, error


@router.post('/factory-analysis')
async def factory_analysis(request: FactoryAnalysisRequest, http_request: Request):
    """Grounded free-question chart planning for the authenticated factory."""
    from common.tenant_identity import require_same_factory

    factory_id = require_same_factory(http_request, request.factory_id)
    if native_period.inbound_quantity_question(request.question, native_period.business_objects(request.question)):
        http_request.state.native_inbound_question = request.question
    if native_period.stock_topic(request.question):
        http_request.state.native_stock_question = request
    # Ask-data turn marker: the order-basis source is loaded for the planner on
    # every non-blacklake business turn (B673 R2, no sentence gate).
    http_request.state.factory_ask_turn = True
    owner = conversation._owner(http_request)
    try:
        context = await conversation.claim_shared_context(request.context_id, owner) if request.context_id else None
    except Exception as exc:
        if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
            raise HTTPException(exc.status_code, exc.detail) from None
        raise
    if context is not None:
        # Serialize a turn from context lookup through planner validation.  A
        # second request cannot mix its source/scope with an in-flight turn.
        try:
            async with context.lock:
                response = await _factory_analysis_turn(request, http_request, factory_id, owner, context)
            try:
                await conversation.save_shared_context(context)
            except Exception as exc:
                if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
                    raise HTTPException(exc.status_code, exc.detail) from None
                raise
            return response
        except Exception:
            await conversation.release_shared_context(context)
            raise

    source = request.source or 'business'
    upload_id = request.upload_id
    current_year = date.today().year
    scope = {
        'year': request.year or current_year,
        'period_type': request.period_type or 'all',
        'start_month': request.start_month or 1,
        'end_month': request.end_month or 12,
        'guided': True,
        'analysis_subject': None,
    }
    if request.inspection_upload_id is not None:
        scope['uploadedJoinSelection'] = {
            'uploadId': upload_id,
            'inspectionUploadId': request.inspection_upload_id,
            'costUploadId': request.cost_upload_id,
        }
    explicit_scope, scope_error, explicit_present = conversation.apply_explicit_period(
        scope, year=request.year, period_type=request.period_type,
        start_month=request.start_month, end_month=request.end_month)
    if scope_error:
        raise HTTPException(422, scope_error)
    scope = explicit_scope
    result = await configured_blacklake_ask.answer(request, http_request, factory_id, scope, source)
    if result is not None:
        context = None
        try:
            context = await conversation.create_shared_context(owner, source, upload_id, result.scope)
            response = _configured_blacklake_response(request, factory_id, context, result, request_ai_locale(http_request))
            await conversation.save_shared_context(context)
            return response
        except Exception as exc:
            if context is not None:
                await conversation.release_shared_context(context)
            if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
                raise HTTPException(exc.status_code, exc.detail) from None
            raise
    # A relative day/week word does not depend on the product catalogue, so fetch the
    # catalogue once for that window instead of fetching all-history and then again.
    base_scope = scope
    planned_scope = getattr(http_request.state, 'configured_blacklake_planned_scope', None)
    exact_ranges = getattr(http_request.state, 'configured_blacklake_date_ranges', False)
    if planned_scope is not None:
        scope = planned_scope
    else:
        period_query = _stock_scope_question(request.question) if source == 'business' else request.question
        early_scope, early_error = native_period.resolve(period_query, scope, source=source, exact_ranges=exact_ranges)
        if not early_error:
            scope = early_scope
    rec_request = _recommendation_request(source, upload_id, factory_id, scope, guided=True,
                                           inspection_upload_id=request.inspection_upload_id,
                                           cost_upload_id=request.cost_upload_id)
    recommendation_data = _recommendation_body(await factory_recommendations(rec_request, http_request))['data']
    if source == 'upload':
        bound = await _selected_upload_analysis(request, http_request, factory_id, owner, scope, upload_id)
        if bound is not None:
            return bound
    subjects = list(recommendation_data.get('subjects') or [])
    configured_blacklake = getattr(http_request.state, 'configured_blacklake_catalogue', False)
    business_plan = (source == 'business' and not configured_blacklake and planned_scope is None
                     and recommendation_data.get('blacklakeReport') is None)
    if business_plan:
        natural_scope, subject_error, natural_error = await _business_parameters(
            request, http_request, factory_id, base_scope, recommendation_data)
        resolved_subject = natural_scope.get('analysis_subject')
    else:
        from smartbi.services.factory_charts import cross_dimension
        by_product_charts = any(
            item["familyId"].endswith((cross_dimension.SALES_QUANTITY, cross_dimension.SALES_AMOUNT,
                                       "production.products", "production.product-share"))
            for item in conversation.semantic_catalog(recommendation_data.get('recommendations') or []))
        resolved_subject, subject_error = conversation.resolve_subject(
            request.question, subjects, request.analysis_subject, defer_bare=configured_blacklake,
            grouping_ok=by_product_charts)
        period_question = request.question
        for item in subjects:
            if str(item.get('id')) == resolved_subject:
                period_question = period_question.replace(str(item.get('label', '')), ' ')
                break
        natural_scope, natural_error = (planned_scope, None) if planned_scope is not None else _natural_analysis_period(
            request, period_question, base_scope, source, _exact_day_ranges(http_request, source, recommendation_data))
    if natural_error or (business_plan and subject_error):
        scope = natural_scope if business_plan else base_scope
        try:
            context = await conversation.create_shared_context(owner, source, upload_id, scope)
        except Exception as exc:
            if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
                raise HTTPException(exc.status_code, exc.detail) from None
            raise
        try:
            if business_plan:
                response = await _scope_clarification(request, http_request, factory_id, context, recommendation_data,
                                                subjects, scope, subject_error, subject_error or natural_error)
            else:
                response = await _render_factory_analysis_turn(request, http_request, factory_id, context,
                    recommendation_data, subjects, None, period_error=natural_error, scope=scope)
            try:
                await conversation.save_shared_context(context)
            except Exception as exc:
                if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
                    raise HTTPException(exc.status_code, exc.detail) from None
                raise
            return response
        except Exception:
            await conversation.release_shared_context(context)
            raise
    if natural_scope != scope and not resolved_subject:
        scope = natural_scope
        rec_request = _recommendation_request(source, upload_id, factory_id, scope, guided=True,
                                               analysis_subject=resolved_subject)
        recommendation_data = _recommendation_body(await factory_recommendations(rec_request, http_request))['data']
        subjects = list(recommendation_data.get('subjects') or subjects)
    unresolved = bool(subject_error)
    if resolved_subject:
        scope = {**natural_scope, 'analysis_subject': resolved_subject}
        rec_request = _recommendation_request(source, upload_id, factory_id, scope, guided=True,
                                               analysis_subject=resolved_subject)
        recommendation_data = _recommendation_body(await factory_recommendations(rec_request, http_request))['data']
        subjects = list(recommendation_data.get('subjects') or subjects)
    try:
        context = await conversation.create_shared_context(owner, source, upload_id, scope,
                                                           question=request.question, unresolved_product=unresolved)
    except Exception as exc:
        if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
            raise HTTPException(exc.status_code, exc.detail) from None
        raise
    try:
        response = await _render_factory_analysis_turn(request, http_request, factory_id, context,
            recommendation_data, subjects, subject_error)
        try:
            await conversation.save_shared_context(context)
        except Exception as exc:
            if hasattr(exc, 'status_code') and hasattr(exc, 'detail'):
                raise HTTPException(exc.status_code, exc.detail) from None
            raise
        return response
    except Exception:
        await conversation.release_shared_context(context)
        raise


async def _factory_analysis_turn(request: FactoryAnalysisRequest, http_request: Request,
                                 factory_id: str, owner: tuple[str, int, str],
                                 context: conversation.ConversationContext):
    if request.source is not None and request.source != context.source:
        raise HTTPException(403, '对话上下文数据源不可切换')
    if request.upload_id is not None and request.upload_id != context.upload_id:
        raise HTTPException(403, '对话上下文上传数据源不可切换')
    if (context.unresolved_product and not request.analysis_subject and not conversation.is_cancel(request.question)
            and await conversation.is_independent_after_subject_clarification(request.question, context)):
        context.unresolved_product = False
    # Every turn re-enters the old authorized recommendation route, so current
    # price permission, source errors, and changed business data are rechecked.
    base_scope = dict(context.scope)
    base_scope['guided'] = True
    explicit_scope, scope_error, _ = conversation.apply_explicit_period(
        base_scope, year=request.year, period_type=request.period_type,
        start_month=request.start_month, end_month=request.end_month)
    if not scope_error or base_scope.get('configuredExternalSource'):
        result = await configured_blacklake_ask.answer(
            request, http_request, factory_id, explicit_scope, context.source,
            require_subject=context.unresolved_product,
            pending_period=context.period_error if context.unresolved_period else None,
            scope_error=scope_error,
            history=context.history,
        )
        if result is not None:
            return _configured_blacklake_response(request, factory_id, context, result, request_ai_locale(http_request))
    locale = request_ai_locale(http_request)
    had_stock = context.source == 'business' and bool(base_scope.get(native_period.STOCK_KEY))
    period_query = _stock_scope_question(request.question) if context.source == 'business' else request.question
    allow_stock = native_period.requests_stock_snapshot(period_query)
    if had_stock and not allow_stock:
        base_scope.pop(native_period.STOCK_KEY, None)
        explicit_scope.pop(native_period.STOCK_KEY, None)
        http_request.state.native_stock_question = request
    planned_scope = getattr(http_request.state, 'configured_blacklake_planned_scope', None)
    discovery_scope = planned_scope if planned_scope is not None else base_scope
    if (planned_scope is None and context.source == 'business'
            and (had_stock or native_period.stock_topic(request.question)) and not scope_error):
        early_scope, early_error = native_period.resolve(period_query, explicit_scope, source=context.source)
        if not early_error:
            discovery_scope = early_scope
    base_request = _recommendation_request(context.source, context.upload_id, factory_id, discovery_scope,
                                           guided=True, analysis_subject=discovery_scope.get('analysis_subject'))
    recommendation_data = _recommendation_body(await factory_recommendations(base_request, http_request))['data']
    if context.source == 'upload' and not scope_error:
        bound = await _selected_upload_analysis(
            request, http_request, factory_id, owner, explicit_scope, context.upload_id, context,
        )
        if bound is not None:
            return bound
    subjects = list(recommendation_data.get('subjects') or [])
    # Product resolution must use this turn's authorized catalogue; retaining
    # only subject metadata in the context is not permission to reuse it.
    current_subject_ids = {str(item.get('id')) for item in subjects if item.get('id')}
    if context.scope.get('analysis_subject') and context.scope.get('analysis_subject') not in current_subject_ids:
        explicit_scope = {**explicit_scope, 'analysis_subject': None}
        context.scope = {**context.scope, 'analysis_subject': None, 'guided': True}
        context.unresolved_product = True
    configured_blacklake = getattr(http_request.state, 'configured_blacklake_catalogue', False)
    if (context.source == 'business' and not configured_blacklake and planned_scope is None
            and recommendation_data.get('blacklakeReport') is None):
        if scope_error:
            scope, subject_error, period_error = base_scope, None, scope_error
        else:
            scope, subject_error, period_error = await _business_parameters(
                request, http_request, factory_id, explicit_scope, recommendation_data, context.history)
            if subject_error or period_error:
                if not allow_stock:
                    scope.pop(native_period.STOCK_KEY, None)
                return await _scope_clarification(request, http_request, factory_id, context, recommendation_data,
                    subjects, scope, subject_error, subject_error or period_error)
    else:
        subject, subject_error = conversation.resolve_subject(
            request.question, subjects, request.analysis_subject, defer_bare=configured_blacklake)
        if planned_scope is not None:
            scope, period_error = dict(planned_scope), None
            if subject:
                scope['analysis_subject'] = subject
        else:
            scope, _, period_error = conversation.scope_for_context(
                context, request.question, request.analysis_subject, subjects,
                exact_ranges=_exact_day_ranges(http_request, context.source, recommendation_data),
                defer_bare_subject=configured_blacklake,
                year=request.year, period_type=request.period_type,
                start_month=request.start_month, end_month=request.end_month)
    if not allow_stock:
        scope.pop(native_period.STOCK_KEY, None)
    if period_error:
        conversation.touch_context(context, request.question, [], unresolved_product=context.unresolved_product,
                                    unresolved_period=True, period_error=period_error)
        return await _render_factory_analysis_turn(request, http_request, factory_id, context,
                                                    recommendation_data, [], None, period_error=period_error, scope=scope)
    if subject_error:
        scope_error = subject_error
        if conversation.is_cancel(request.question):
            conversation.touch_context(context, request.question, [], unresolved_product=False)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='clarification',
                                      answer='已取消本轮产品限定分析。若要继续，请明确指定产品。', selected_ids=[],
                                      recommendations=[], catalog=conversation.semantic_catalog(recommendation_data.get('recommendations') or []),
                                      facts=[], limitations=[scope_error], context_id=context.context_id,
                                      subjects=subjects, follow_up_questions=factory_analysis_prompts(locale, 'product'))
        conversation.touch_context(context, request.question, [], unresolved_product=True,
                                   unresolved_period=False, period_error=None)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='clarification',
                                  answer=scope_error + '。请明确一个当前工厂产品，或明确取消。', selected_ids=[],
                                  recommendations=[], catalog=conversation.semantic_catalog(recommendation_data.get('recommendations') or []),
                                  facts=[], limitations=[scope_error], context_id=context.context_id,
                                  subjects=subjects, follow_up_questions=factory_analysis_prompts(locale, 'product', 'cancel'))
    # An unsupported period must be corrected before a bare follow-up can
    # broaden to the saved baseline.  A valid explicit/NL period clears it.
    has_period_correction = (planned_scope is not None or getattr(http_request.state, 'business_period_resolved', False)
                             or native_period.has_token(request.question, context.source)
                             or native_period.calendar_spans(request.question)
                             or request.period_type in {'year', 'month_range'})
    if context.unresolved_period and not has_period_correction:
        conversation.touch_context(context, request.question, [], unresolved_product=False,
                                   unresolved_period=True, period_error=context.period_error)
        return await _render_factory_analysis_turn(request, http_request, factory_id, context,
                                                    recommendation_data, [], None,
                                                    period_error=context.period_error, scope=scope)
    if context.unresolved_product and (not scope.get('analysis_subject') or (
            getattr(http_request.state, 'business_metrics', None) and not getattr(http_request.state, 'business_subject', None))):
        if conversation.is_cancel(request.question):
            conversation.touch_context(context, request.question, [], unresolved_product=False)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='clarification',
                                      answer='已取消本轮产品限定分析。', selected_ids=[], recommendations=[],
                                      catalog=conversation.semantic_catalog(recommendation_data.get('recommendations') or []),
                                      facts=[], limitations=['本轮分析已取消'], context_id=context.context_id,
                                      subjects=subjects, follow_up_questions=factory_analysis_prompts(locale, 'continue_product'))
        conversation.touch_context(context, request.question, [], unresolved_product=True)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='clarification',
                                  answer='上一轮产品尚未明确，不能继续扩大到全厂。请指定产品或明确取消。', selected_ids=[],
                                  recommendations=[], catalog=conversation.semantic_catalog(recommendation_data.get('recommendations') or []),
                                  facts=[], limitations=['产品范围未解析'], context_id=context.context_id,
                                  subjects=subjects, follow_up_questions=factory_analysis_prompts(locale, 'product', 'cancel'))
    if scope != discovery_scope:
        final_request = _recommendation_request(context.source, context.upload_id, factory_id, scope, guided=True,
                                                analysis_subject=scope.get('analysis_subject'))
        recommendation_data = _recommendation_body(await factory_recommendations(final_request, http_request))['data']
        subjects = list(recommendation_data.get('subjects') or subjects)
    return await _render_factory_analysis_turn(request, http_request, factory_id, context,
                                                recommendation_data, subjects, None,
                                                period_error=None, scope=scope)


def _stock_analysis_text(data, question, window, locale):
    stock = data['currentStock']
    sources = native_period.stock_sources(question)

    def fact(label, source, row):
        candidate_id = next((item['id'] for item in data.get('recommendations', [])
                             if item['id'].startswith(native_period.QUANTITY_CHART_PREFIXES[source])
                             and item['unit'] == row['unit']), '')
        return conversation.quantity_fact(label, source, row, candidate_id) | {'source': label}

    facts = [fact(native_period.stock_label(row['source'], locale), row['source'], row)
             for row in stock['balances'] if row['source'] in sources]

    def render(fact):
        return f"{fact['label']}: {conversation.render_quantity(fact['value'], fact['unit'], locale)}"

    lines = [native_period.stock_opening(stock['readAt'], locale)]
    finished_label = native_period.stock_label('finished-goods-inventory', locale)
    stock_lines = [render(fact) for fact in facts if fact['value'] != '0' or fact['label'] == finished_label]
    lines.extend(stock_lines)
    if facts and not stock_lines:
        lines.append({
            'en-US': 'There are no on-hand quantities.',
            'it-IT': 'Non ci sono quantità in giacenza.',
        }.get(locale, '没有在库数量。'))
    read_sources = sources.intersection(stock['readSources'])
    required_sources = native_period.CORE_STOCK_SOURCES if sources == native_period.CURRENT_STOCK_SOURCES else sources
    confirmed_empty = (not facts and required_sources <= read_sources
                       and not sources.intersection(stock['failedSources']))
    if confirmed_empty:
        lines.append(native_period.stock_empty_notice(read_sources, locale))
    elif not facts:
        lines.append({
            'en-US': 'Current stock quantities are unavailable.',
            'it-IT': 'Le quantità attuali di magazzino non sono disponibili.',
        }.get(locale, '当前库存数量暂不可用。'))
    missing_sources = sources.intersection(stock['unavailableSources'])
    limitations = [native_period.stock_partial_notice(missing_sources, locale)] if missing_sources else []
    if 'finished-goods-inventory' in sources:
        limitations.extend(native_period.finished_stock_notices(stock, locale))
    lines.extend(limitations)
    if window and native_period.production_question(question):
        lines.append(native_period.opening(*window, locale))
        production_label = {'en-US': 'Production quantity', 'it-IT': 'Quantità prodotta'}.get(locale, '产量')
        production = [fact(production_label, 'production', row) for row in stock['production']]
        lines.extend(map(render, production))
        facts.extend(production)
        if not production:
            lines.append({
                'en-US': 'No production quantities are available for this period.',
                'it-IT': 'Nessuna quantità prodotta disponibile per questo periodo.',
            }.get(locale, '该期间没有可核验的产量。'))
    return '\n'.join(lines), facts, limitations, 'answered' if facts or confirmed_empty else 'unavailable'


async def _render_factory_analysis_turn(request, http_request, factory_id, context, recommendation_data,
                                        subjects, subject_error, period_error=None, scope=None):
    items = getattr(http_request.state, 'business_metrics', None)
    condition = getattr(http_request.state, 'business_filter', '')
    # Refuse before any renderer can emit unrelated facts or save a substitute selection.
    if items and not (subject_error or period_error) and (
            condition or all(item['familyId'] is None for item in items)):
        locale = request_ai_locale(http_request)
        reason = 'filter' if condition else 'metric'
        mode = {'mode': 'unavailable', 'unsupported': reason}
        if condition:
            answer = conversation.unsupported_scope_message(reason, locale, condition)
        else:
            coverage, notes = conversation.metric_evidence(items, [], [], locale)
            mode['metrics'] = coverage
            answer = '\n'.join(notes)
        conversation.touch_context(context, request.question, [], scope=scope or context.scope)
        return _analysis_response(
            recommendation_data, factory_id=factory_id, source=context.source, question=request.question,
            status='unavailable', answer=answer, selected_ids=[], recommendations=[], catalog=[], facts=[],
            limitations=[answer], context_id=context.context_id, subjects=subjects, follow_up_questions=[],
            planner_mode=mode)
    response = await _render_scoped_analysis(
        request, http_request, factory_id, context, recommendation_data, subjects, subject_error,
        period_error=period_error, scope=scope)
    data = response['data']
    if items and data['status'] != 'clarification' and (len(items) > 1 or items[0]['unit']):
        coverage, notes = conversation.metric_evidence(
            items, data['recommendations'], data['facts'], request_ai_locale(http_request))
        data['plannerMode'] = {**(data.get('plannerMode') or {}), 'metrics': coverage}
        data['answer'] = '\n'.join([*notes, data['answer']])
        data['limitations'].extend(note for row, note in zip(coverage, notes) if row['status'] != 'supported')
    return response


async def _render_scoped_analysis(request: FactoryAnalysisRequest, http_request: Request,
                                        factory_id: str, context: conversation.ConversationContext,
                                        recommendation_data: dict[str, Any], subjects: list[dict[str, Any]],
                                        subject_error: Optional[str],
                                        period_error: Optional[str] = None,
                                        scope: Optional[dict[str, Any]] = None):
    catalog = conversation.semantic_catalog(recommendation_data.get('recommendations') or [])
    effective_scope = scope or context.scope
    locale = request_ai_locale(http_request)
    stock_topic = context.source == 'business' and native_period.stock_topic(request.question)
    if stock_topic and locale == 'zh-CN':
        stock_term = native_period._stock_topic_match(request.question)
        if stock_term and stock_term.lastgroup == 'it':
            locale = 'it-IT'

    def clarify(answer, prompt, *, period=False):
        conversation.touch_context(context, request.question, [], scope=None if period else effective_scope,
                                   unresolved_period=period, period_error=answer if period else None)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='clarification', answer=answer,
                                  selected_ids=[], recommendations=[], catalog=[], facts=[],
                                  limitations=[answer], context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=[prompt] if prompt else [])

    period_question = request.question
    for item in subjects:
        if str(item.get('id')) == effective_scope.get('analysis_subject'):
            period_question = period_question.replace(str(item.get('label', '')), ' ')
            break
    window = native_period.window_of(effective_scope)
    period_phrase = None
    if (getattr(http_request.state, 'configured_blacklake_planned_scope', None) is None
            and not getattr(http_request.state, 'business_period_resolved', False)):
        consumed = native_period.calendar_spans(period_question)
        if window and _exact_day_ranges(http_request, context.source, recommendation_data):
            consumed.extend(match.span() for match in configured_blacklake_ask.blacklake_ask.CHINESE_EXACT_DAY_RANGE.finditer(period_question))
        if window:
            consumed.extend(native_period.relative_spans(period_question, context.source))
        elif request.period_type in {'year', 'month_range'}:
            if request.start_month and request.end_month:
                consumed.extend(native_period.selected_quarter_spans(period_question, request.start_month, request.end_month))
            parsed, error = native_period.resolve(period_question, effective_scope, source=context.source)
            if not error and native_period.matches_explicit_calendar(period_question, effective_scope, parsed):
                consumed.extend(native_period.relative_spans(period_question, context.source))
        period_phrase = native_period.unconsumed_period(
            period_question, consumed, bounded=bool(window or effective_scope.get('period_type') != 'all'))
    question_locale = configured_blacklake_ask._question_locale(request.question, locale)

    if stock_topic and (period_error or native_period.stock_change_question(request.question)
                        or native_period.stock_in_transit_question(request.question)):
        if native_period.stock_in_transit_question(request.question):
            answer, follow_ups = native_period.transit_notice(locale), []
        else:
            answer, prompt = native_period.history_notice(locale)
            follow_ups = [prompt]
        conversation.touch_context(context, request.question, [], scope=effective_scope,
                                   unresolved_period=False, period_error=None)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable', answer=answer,
                                  selected_ids=[], recommendations=[], catalog=[], facts=[],
                                  limitations=[answer], context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=follow_ups)
    required_joint_families = (conversation.joint_family_requirements(request.question)
                               if conversation.is_joint_intent(request.question) else set())
    if any(family.startswith('production.') for family in required_joint_families) and not effective_scope.get('analysis_subject'):
        conversation.touch_context(context, request.question, [], unresolved_product=True,
                                    unresolved_period=False, period_error=None, scope=effective_scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='clarification',
                                  answer='联合/多维度分析需要先明确一个当前工厂产品，不能把独立图表冒充联合结果。',
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                  limitations=['请先指定产品后再验证生产、质量、良品率与成本的真实联合关系'],
                                  context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=factory_analysis_prompts(locale, 'product'))
    if period_error:
        conversation.touch_context(context, request.question, [], unresolved_product=False,
                                    unresolved_period=True, period_error=period_error, scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='clarification',
                                  answer=period_error + '。请明确年份或月份区间。', selected_ids=[],
                                  recommendations=[], catalog=catalog, facts=[], limitations=[period_error],
                                  context_id=context.context_id, subjects=[],
                                  follow_up_questions=factory_analysis_prompts(locale, 'period', 'period_example'))
    # B130-R2: once the decision model has resolved the period for a configured Blacklake factory, the keyword
    # report route must not pick the tool ahead of the model; it stays as the fallback when the model gave no decision.
    model_decided = getattr(http_request.state, 'configured_blacklake_planned_scope', None) is not None
    intent = (blacklake_ask.recognize(request.question)
              if not model_decided and not conversation.is_joint_intent(request.question) else None)
    report = recommendation_data.get('blacklakeReport')
    if intent and report is not None:
        from smartbi.services.factory_charts.engine import _subject_id

        subject_id = effective_scope.get('analysis_subject')
        explicit_code = blacklake_ask.explicit_code(request.question)
        product = next((item['sku'] for item in subjects if item['id'] == subject_id and item.get('sku')), None)
        if explicit_code and subject_id == _subject_id('id', f'blacklake:{explicit_code}'):
            product = explicit_code
        # An exact external code missing from the current period still has a
        # meaningful answer when the authorized snapshot read succeeded.
        absent_code = (subject_error == '问题中的产品不在当前工厂授权数据目录中'
                       and not request.analysis_subject and explicit_code
                       and not any(item.get('sku') == explicit_code for item in subjects))
        if (not subject_error and (not subject_id or product)) or absent_code:
            # Keep the selected SKU readable even when the current period's
            # catalogue only contains other products.
            if product and not any(item['id'] == subject_id for item in subjects):
                subjects = [*subjects, {'id': subject_id, 'label': product, 'sku': product}]
            locale = request_ai_locale(http_request)
            period = blacklake_ask.period_name(recommendation_data['period'], locale)
            stages = set() if absent_code else set(report['stages'])
            answer = blacklake_ask.limited_answer(
                intent, period, stages, product or (explicit_code if absent_code else None), locale,
            )
            selected_ids = [] if answer else intent.select(catalog)
            by_id = conversation._catalog_by_id(recommendation_data['recommendations'])
            selected = [by_id[item_id] for item_id in selected_ids]
            if not answer:
                answer = blacklake_ask.render(request.question, intent, selected, list(by_id.values()), period, locale)
            status = 'answered' if answer else 'unavailable'
            answer = answer or blacklake_ask.no_data_answer(period, locale)
            if intent.kind == 'compare':
                selected, selected_ids = [], []
            facts = conversation.facts_for(selected) if intent.metric in {'good', 'defects'} else []
            limitations = conversation.limitations_for(selected, catalog, request.question)
            notice = blacklake_ask.day_range_notice(request.question, locale)
            if notice:
                answer = f'{notice}\n{answer}'
                limitations.insert(0, notice)
            conversation.touch_context(context, request.question, selected_ids, scope=scope,
                                       unresolved_product=bool(absent_code), unresolved_period=False,
                                       period_error=None)
            return _analysis_response(
                recommendation_data, factory_id=factory_id, source=context.source,
                question=request.question, status=status, answer=answer, selected_ids=selected_ids,
                recommendations=selected, catalog=catalog, facts=facts,
                limitations=limitations,
                context_id=context.context_id, subjects=subjects, follow_up_questions=[],
                planner_mode={'mode': 'rule'},
            )
    if subject_error:
        conversation.touch_context(context, request.question, [], unresolved_product=True,
                                   unresolved_period=False, period_error=None, scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='clarification',
                                  answer=subject_error + '。请明确一个当前工厂产品，或明确取消。', selected_ids=[],
                                  recommendations=[], catalog=catalog, facts=[], limitations=[subject_error],
                                  context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=factory_analysis_prompts(locale, 'product', 'cancel'))
    stock_question = (context.source == 'business' and native_period.stock_question(_stock_scope_question(request.question))
                      and conversation._joint_axes(request.question) <= {'production', 'inventory'})
    current_stock_scope = 'currentStock' in recommendation_data or (
        effective_scope.get(native_period.STOCK_KEY)
        and (native_period.is_today(*window) if window else effective_scope.get('period_type', 'all') == 'all')
    )
    requested_listing = native_period.stock_listing_mode(request.question) if stock_topic else None
    historical_stock = stock_topic and (
        native_period.historical_stock_question(request.question)
        or ((stock_question or requested_listing) and (window or effective_scope.get('period_type', 'all') != 'all')
            and not current_stock_scope)
    )
    history_notice, history_prompt = native_period.history_notice(locale) if historical_stock else ('', '')
    stock_fallback, stock_prompt = native_period.history_notice(locale) if stock_topic else ('', '')
    stock_analysis = (stock_question and not historical_stock and 'currentStock' in recommendation_data
                      and (window or not native_period.production_question(request.question)))
    # Explicit combined questions keep their existing multi-metric response.
    guard_stock_selection = stock_topic and not (
        stock_question or historical_stock or native_period.production_question(request.question)
        or conversation.is_joint_intent(request.question)
    )
    if stock_question and not historical_stock and current_stock_scope and 'currentStock' not in recommendation_data:
        answer = {
            'en-US': 'Current stock is unavailable. Please retry the source read.',
            'it-IT': 'La giacenza attuale non è disponibile. Riprova a leggere i dati.',
        }.get(locale, '当前库存暂不可用，来源读取失败，请稍后重试。')
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable', answer=answer,
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                  limitations=[answer], context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=[])
    if historical_stock and (not native_period.production_question(request.question)
                             or (window and recommendation_data.get('windowRecords') == 0)):
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable', answer=history_notice,
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                  limitations=[history_notice], context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=[history_prompt])
    if stock_analysis:
        # Quantities use the authorized source rows, even for a single SKU or
        # unit with too few points to draw a chart.
        stock_sources = native_period.stock_sources(request.question)
        stock_chart_ids = [item['id'] for item in catalog
                           if item['sourceKey'] in stock_sources
                           and item['id'].startswith(native_period.QUANTITY_CHART_PREFIXES[item['sourceKey']])]
        if window and native_period.production_question(request.question):
            stock_chart_ids += [item['id'] for item in catalog
                                if item['familyId'] == 'production.products' and item['sourceKey'] == 'production']
        stock_chart_ids = stock_chart_ids[:conversation.MAX_SELECTED_CHARTS]
        stock_mode = {'mode': 'rule', 'cacheHit': recommendation_data.get('cacheHit', False)}
        if recommendation_data.get('cacheToken'):
            stock_mode['cacheToken'] = recommendation_data['cacheToken']
        if not stock_chart_ids:
            answer, facts, limitations, status = _stock_analysis_text(recommendation_data, request.question, window, locale)
            conversation.touch_context(context, request.question, [], scope=scope)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status=status,
                                      answer=answer, selected_ids=[], recommendations=[], catalog=catalog, facts=facts,
                                      limitations=limitations, context_id=context.context_id, subjects=subjects,
                                      follow_up_questions=[], planner_mode=stock_mode)
    inbound = getattr(http_request.state, 'native_inbound_totals', None)
    production_read = next(iter(recommendation_data.get('sourceReads') or []), None)
    if (window and production_read and not period_phrase and not stock_analysis and not stock_topic
            and native_period.production_question(request.question) and not conversation.is_joint_intent(request.question)
            and (production_read['status'] == 'error' or production_read.get('rowCount') == 0)):
        conversation.touch_context(context, request.question, [], scope=scope)
        if production_read['status'] == 'read':
            text = native_period.empty_answer(*window, locale)
        else:
            text = native_period.opening(*window, locale) + {
                'zh-CN': '生产批次来源读取失败，无法确认该期间是否有记录。',
                'en-US': ' The production batch source could not be read; record availability is unverified.',
                'it-IT': ' Impossibile leggere la fonte dei lotti di produzione e verificare se ci sono registrazioni.',
            }[locale]
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable', answer=text,
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                  limitations=[text], context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=factory_analysis_prompts(locale, 'different_period'))
    if (window and not period_phrase and not stock_analysis
            and (inbound == [] or (recommendation_data.get('windowRecords') == 0
                                  and not recommendation_data.get('sourceErrors')))):
        # Relative period with no source rows at all: say so, never widen to all history or show 0.
        # (Rows but too few for any chart is a different case and keeps the normal path.)
        conversation.touch_context(context, request.question, [], scope=scope)
        text = stock_fallback or native_period.empty_answer(*window, locale, purchase=inbound == [])
        if getattr(http_request.state, 'configured_blacklake_catalogue', False):
            text += ' ' + blacklake_ask.localized_text(
                locale, '缺失记录不能视为零值。', 'Missing records cannot be treated as zero.',
                'Le registrazioni mancanti non equivalgono a valori pari a zero.')
        notice = '' if stock_fallback else native_period.excluded_notice(
            recommendation_data.get('windowExcluded') or [], request.question, locale)
        if notice:
            text += ' ' + notice
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable', answer=text,
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                  limitations=[text], context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=[stock_prompt] if stock_prompt else factory_analysis_prompts(locale, 'different_period'))
    from common.smartbi_analysis_cache import request_scope

    cache_scope = None if period_phrase else request_scope(http_request)
    objects = native_period.business_objects(request.question) if context.source == 'business' else set()
    focus_stock = guard_stock_selection and objects == {'inventory'}
    if 'cost' in objects:
        from smartbi.api.factory_production_gold import _can_view_cost

        if not _can_view_cost(getattr(http_request.state, 'role', None)):
            objects.discard('cost')
    if stock_analysis or historical_stock:
        objects.difference_update({'inventory', 'production'})
    if inbound and not period_phrase and window:
        label = {'en-US': 'Purchase receipt quantity', 'it-IT': 'Quantità ricevuta da acquisti'}.get(locale, '采购入库数量')
        facts = [conversation.quantity_fact(label, row['source'], row, '') for row in inbound]
        readings = [f"{label}: {conversation.render_quantity(fact['value'], fact['unit'], locale)}" for fact in facts]
        answer = '\n'.join([native_period.opening(*window, locale), *readings])
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='answered', answer=answer,
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=facts, limitations=[],
                                  context_id=context.context_id, subjects=subjects, follow_up_questions=[],
                                  planner_mode={'mode': 'rule'})
    omitted_units: list[str] = []
    configured_blacklake = getattr(http_request.state, 'configured_blacklake_catalogue', False)
    if stock_analysis:
        selected_ids, planner_mode = stock_chart_ids, stock_mode
    else:
        planning_catalog = catalog
        planning_candidates = recommendation_data.get('recommendations') or []
        if window and 'currentStock' in recommendation_data:
            # The snapshot catalogue is available to the dedicated stock
            # renderer. A different topic must not select it as a daily fact.
            planning_catalog = [item for item in catalog
                                if item['sourceKey'] not in native_period.CURRENT_STOCK_SOURCES]
            planning_ids = {item['id'] for item in planning_catalog}
            planning_candidates = [item for item in planning_candidates if item['id'] in planning_ids]
        candidates_by_id = conversation._catalog_by_id(planning_candidates)

        def selection_cacheable(ids):
            if focus_stock and native_period.focused_stock_ids(request.question, ids) != ids:
                return False
            return native_period.has_object_evidence(objects, (candidates_by_id[i] for i in ids if i in candidates_by_id))

        configured_blacklake = getattr(http_request.state, 'configured_blacklake_catalogue', False)
        product_scope = 'selected subject' if effective_scope.get('analysis_subject') else 'all products'
        planning_catalog = [{**item, 'productScope': product_scope} for item in planning_catalog]
        selected_ids, planner_mode = await conversation.plan(
            request.question, planning_catalog, context.history, factory_id=factory_id,
            authorized_subjects=subjects,
            authorized_recommendations=planning_candidates,
            cache_scope=cache_scope,
            allow_cache=cache_scope is not None,
            **({'selection_cacheable': selection_cacheable} if objects else {}),
            data_version={
                'scope': effective_scope, 'source': context.source, 'uploadId': context.upload_id,
                'period': recommendation_data.get('period'), 'blacklake': report,
                'unavailable': recommendation_data.get('unavailable'),
                'sourceErrors': recommendation_data.get('sourceErrors'),
                **({'nativeWindowVersion': native_period.WINDOW_CACHE_VERSION} if window else {}),
            })
        if configured_blacklake and planner_mode.get('mode') == 'rule':
            selected_ids = []
            planner_mode = {'mode': 'unavailable', 'reason': '暂时无法完成黑湖分析选项匹配'}
        if not focus_stock:
            # One analysis exists once per unit; answer with every unit, not the one the planner named.
            selected_ids, omitted_units = conversation.unit_partitions(selected_ids, planning_candidates)
            if selected_ids:
                # Native and configured-Blacklake paths alike (NATIVE-UNIT-1212). The question's own unit scope ("按 KG 计量", same extraction as the rule selection) narrows the
                # per-unit partitions; it reaches the generic path the way it reached the keyword route.
                items = getattr(http_request.state, 'business_metrics', None)
                scoped = None if items else planner_catalog._UNIT_SCOPE.search(request.question.casefold())
                if items:
                    family_by_id = {item['id']: item['familyId'] for item in conversation.semantic_catalog(planning_candidates)}
                    by_id = conversation._catalog_by_id(planning_candidates)
                    for family in {item['familyId'] for item in items if item['familyId']}:
                        units = {planner_catalog._unit(item['unit']) for item in items if item['familyId'] == family}
                        if '' in units:
                            continue
                        ids = [cid for cid in selected_ids if family_by_id.get(cid) == family]
                        matching = [cid for cid in ids if planner_catalog._unit(str(
                            (by_id[cid].get('analysis') or {}).get('sourceQuantityUnit') or by_id[cid].get('unit') or '')) in units]
                        if matching:
                            selected_ids = [cid for cid in selected_ids if cid not in ids or cid in matching]
                        elif ids:
                            named = next(item['unit'] for item in items if item['familyId'] == family)
                            omitted_units = [*omitted_units, blacklake_ask.localized_text(
                                locale, f'本期没有按 {named} 计量的数据，以下为其他单位',
                                f'There is no data measured in {named} for this period; showing the other units',
                                f'Per questo periodo non ci sono dati misurati in {named}; di seguito le altre unità')]
                if scoped:
                    wanted = planner_catalog._unit(scoped[1])
                    by_unit = conversation._catalog_by_id(planning_candidates)

                    def unit_of(item_id):
                        item = by_unit.get(item_id) or {}
                        analysis = item.get('analysis') if isinstance(item.get('analysis'), dict) else {}
                        return planner_catalog._unit(str(analysis.get('sourceQuantityUnit') or item.get('unit') or ''))

                    in_unit = [item_id for item_id in selected_ids if unit_of(item_id) == wanted]
                    if in_unit:
                        selected_ids, omitted_units = in_unit, []
                    else:
                        # Nothing is measured in the requested unit: say so, and never pass the others off as it.
                        named = scoped[1]
                        omitted_units = [*omitted_units, blacklake_ask.localized_text(
                            locale, f'本期没有按 {named} 计量的数据，以下为其他单位',
                            f'There is no data measured in {named} for this period; showing the other units',
                            f'Per questo periodo non ci sono dati misurati in {named}; di seguito le altre unità')]
    if period_phrase:
        return clarify(*native_period.rephrase_period(period_phrase, question_locale), period=True)
    unsupported = planner_mode.get('unsupported')
    if 'outbound' in objects and unsupported == 'metric':
        unsupported = 'shipment'
        planner_mode = {'mode': 'unavailable', 'unsupported': unsupported}
    if 'outbound' in objects and selected_ids:
        chosen = [item for item in catalog if item['id'] in selected_ids]
        if (native_period.has_object_evidence({'sales'}, chosen)
                and not native_period.has_object_evidence({'outbound'}, chosen)):
            unsupported = 'shipment'
            planner_mode = {'mode': 'unavailable', 'unsupported': unsupported}
    stock_datasets = getattr(http_request.state, 'native_stock_datasets', ())
    if planner_mode.get('aggregation') == 'minimum':
        answer, facts = conversation.stock_minimum_answer(stock_datasets, catalog, selected_ids, locale)
        if facts and not historical_stock:
            conversation.touch_context(context, request.question, selected_ids, scope=effective_scope)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='answered', answer=answer,
                                      selected_ids=[], recommendations=[], catalog=catalog, facts=facts,
                                      limitations=[], context_id=context.context_id, subjects=subjects,
                                      follow_up_questions=[], planner_mode=planner_mode)
        unsupported = 'metric'
        planner_mode = {'mode': 'unavailable', 'unsupported': unsupported}
    if unsupported == 'purchase_order' and context.source == 'business':
        from client_requirement.completeness_calculator import _java_user_has_any_permission
        from smartbi.services.factory_charts import purchase_order_sources

        # Reuse the answer the order-source loader already got from Java.
        can_read_orders = getattr(http_request.state, purchase_order_sources.ACCESS_STATE, 'unchecked')
        if can_read_orders == 'unchecked':
            try:
                can_read_orders = await _java_user_has_any_permission(
                    factory_id, context.user_id, list(purchase_order_sources.PERMISSION_CODES))
            except HTTPException:
                can_read_orders = None
        if can_read_orders is False or can_read_orders is None:
            # A confirmed denial and "Java could not answer" stay distinct.
            unsupported = 'purchase_order_denied' if can_read_orders is False else 'purchase_order_unverified'
            planner_mode = {**planner_mode, 'unsupported': unsupported}
        else:
            # Allowed, but the order read failed or exceeded the safety cap: the
            # loader kept that out of the shared source errors; say it here.
            failure = getattr(http_request.state, purchase_order_sources.LOAD_FAILURE_STATE, None)
            if failure in ('read_failed', 'too_many'):
                unsupported = f'purchase_order_{failure}'
                planner_mode = {**planner_mode, 'unsupported': unsupported}
    if unsupported:
        answer = conversation.unsupported_scope_message(unsupported, locale, planner_mode.get('unsupportedFilter', ''))
        # Data-based: the catalogue build recorded amount charts withheld by the price permission.
        if unsupported == 'metric' and any(
                gap.get('permission') == 'amount' for gap in recommendation_data.get('unavailable') or []):
            answer = conversation.amount_permission_message(locale)
        conversation.touch_context(context, request.question, [], scope=effective_scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable', answer=answer,
                                  selected_ids=[], recommendations=[], catalog=[], facts=[], limitations=[answer],
                                  context_id=context.context_id, subjects=subjects, follow_up_questions=[],
                                  planner_mode=planner_mode)
    listing_mode = (requested_listing if focus_stock and
                    (current_stock_scope or effective_scope.get('period_type', 'all') == 'all') else None)
    listing_answer, listing_limits = '', []
    if listing_mode:
        listing_sources = native_period.stock_listing_sources(request.question)
        prefixes = tuple(prefix for source in listing_sources for prefix in native_period.QUANTITY_CHART_PREFIXES[source])
        verified_ids = [item['id'] for item in catalog if item['id'].startswith(prefixes)]
        if (listing_mode == 'low' and listing_sources == {'inventory'}
                and not getattr(http_request.state, 'configured_blacklake_catalogue', False)):
            from asyncpg import PostgresError

            from smartbi.services.factory_charts import sources

            material_id = getattr(http_request.state, 'native_material_id', None)
            if effective_scope.get('analysis_subject') and not material_id:
                _, prompt = native_period.stock_rephrase(request.question, locale)
                return clarify('所选物料当前没有可按主体限定的明细数据。', prompt)
            try:
                minimum_rows = await (sources.load_stock_minimums(factory_id, material_id) if material_id
                                      else sources.load_stock_minimums(factory_id))
            except (RuntimeError, ValueError, OSError, PostgresError):
                logger.warning('Stock minimum source unavailable', exc_info=True)
            else:
                listing_answer, listing_limits = conversation.render_stock_minimums(minimum_rows, locale)
        elif listing_mode != 'low':
            listing_answer = conversation.render_stock_order(
                listing_mode, native_period.named_stock_balances(stock_datasets, listing_sources), locale,
                finished=listing_sources == {'finished-goods-inventory'})
        if 'finished-goods-inventory' in listing_sources:
            listing_limits.extend(native_period.finished_stock_notices(recommendation_data.get('currentStock') or {}, locale))
        if listing_answer and listing_sources == {'inventory'} and not effective_scope.get('analysis_subject'):
            scope_label = {
                'en-US': 'Scope: all factory materials. ',
                'it-IT': 'Ambito: tutti i materiali dello stabilimento. ',
            }.get(locale, '范围：全厂物料。')
            listing_answer = scope_label + listing_answer
        if not listing_answer or not verified_ids:
            answer = listing_answer or {
                'en-US': 'The stock information needed to answer is unavailable.',
                'it-IT': 'Le informazioni di giacenza necessarie non sono disponibili.',
            }.get(locale, '暂时没有可核对的库存数据来回答这个问题。')
            answer = '\n'.join([answer, *listing_limits])
            conversation.touch_context(context, request.question, [], scope=scope)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='answered' if listing_answer else 'unavailable',
                                      answer=answer, selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                      limitations=listing_limits, context_id=context.context_id, subjects=subjects,
                                      follow_up_questions=[], planner_mode={'mode': 'rule'})
        if not any(item_id in verified_ids for item_id in selected_ids):
            selected_ids, planner_mode = verified_ids[:conversation.MAX_SELECTED_CHARTS], {'mode': 'rule'}
    if configured_blacklake and not selected_ids and context.source == 'business':
        # The decision model found nothing to pick. Only now may the keyword route tell a cost / work-order question
        # from the rest, so a role without cost access gets the permission wording instead of "planning unavailable".
        from smartbi.api.factory_production_gold import _can_view_cost
        if (configured_blacklake_ask._metric(request.question) in {'cost', 'orders'}
                and not _can_view_cost(getattr(http_request.state, 'role', None))):
            tr = partial(blacklake_ask.localized_text, locale)
            denied = configured_blacklake_ask.cost_denied_message(tr)
            conversation.touch_context(context, request.question, [], scope=scope)
            return _analysis_response({**recommendation_data, 'sourceLabel': tr('黑湖', 'Blacklake', 'Blacklake')},
                                      factory_id=factory_id, source=context.source, question=request.question,
                                      status='unavailable', answer=denied, selected_ids=[], recommendations=[],
                                      catalog=catalog, facts=[], limitations=[denied], planner_mode=planner_mode,
                                      context_id=context.context_id, subjects=subjects, follow_up_questions=[])
    if planner_mode.get('mode') not in {'ai', 'rule'} or not selected_ids:
        reason = planner_mode.get('reason', '图表规划不可用')
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable',
                                  answer=stock_fallback or reason + '。', selected_ids=[],
                                  recommendations=[], catalog=catalog, facts=[],
                                  limitations=[stock_fallback or reason], planner_mode=planner_mode,
                                  context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=[stock_prompt] if stock_prompt else factory_analysis_prompts(locale, 'retry_catalog'))
    by_id = conversation._catalog_by_id(recommendation_data.get('recommendations') or [])
    if any(item_id not in by_id for item_id in selected_ids):
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable',
                                  answer='当前授权数据已变化，所选图表无法重新验证。', selected_ids=[],
                                  recommendations=[], catalog=catalog, facts=[],
                                  limitations=['所选图表不在当前授权目录中'], context_id=context.context_id,
                                  subjects=subjects, follow_up_questions=factory_analysis_prompts(locale, 'ask_again'))
    if focus_stock:
        selected_ids = native_period.focused_stock_ids(request.question, selected_ids)
        if listing_mode and not any(item_id in verified_ids for item_id in selected_ids):
            selected_ids = verified_ids[:conversation.MAX_SELECTED_CHARTS]
    # The planner only saw a metadata catalogue.  Re-read the same authorized
    # source/scope and lazily allocate contexts for its actual 1-4 selections.
    # This second pass also prevents stale IDs, source changes, or unit changes
    # from gaining a detail context through an old recommendation response.
    selected_request = _recommendation_request(
        context.source, context.upload_id, factory_id, effective_scope,
        guided=True, analysis_subject=effective_scope.get('analysis_subject'),
        detail_candidate_ids=selected_ids,
    )
    try:
        register_current = getattr(http_request.state, 'native_stock_details', None)
        if register_current:
            from smartbi.services.factory_charts import details
            try:
                registered = {item['id']: item for item in await register_current(selected_ids)}
            except details.DetailError as exc:
                raise HTTPException(exc.status_code, exc.detail) from None
            selected_data = {**recommendation_data, 'recommendations': [
                registered.get(item['id'], item) for item in recommendation_data['recommendations']
            ]}
        else:
            selected_data = _recommendation_body(
                await factory_recommendations(selected_request, http_request)
            )['data']
    except HTTPException as exc:
        if exc.status_code != 422 or exc.detail != '详情图表不在当前授权目录中':
            raise
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable',
                                  answer='当前授权数据已变化，所选图表无法重新验证。',
                                  selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                  limitations=['所选图表已不在当前授权目录中，请重新提问'],
                                  context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=factory_analysis_prompts(locale, 'ask_again'))
    if selected_data.get('period') != recommendation_data.get('period') \
            or selected_data.get('source') != recommendation_data.get('source'):
        conversation.touch_context(context, request.question, [], scope=scope)
        return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                  question=request.question, status='unavailable',
                                  answer='当前授权数据已变化，所选图表无法重新验证。', selected_ids=[],
                                  recommendations=[], catalog=catalog, facts=[],
                                  limitations=['所选图表来源或范围已变化'],
                                  context_id=context.context_id, subjects=subjects,
                                  follow_up_questions=factory_analysis_prompts(locale, 'ask_again'))
    fresh_by_id = conversation._catalog_by_id(selected_data.get('recommendations') or [])
    for item_id in selected_ids:
        old_item = by_id[item_id]
        fresh_item = fresh_by_id.get(item_id)
        if fresh_item is None or str(fresh_item.get('source', '')) != str(old_item.get('source', '')) \
                or str(fresh_item.get('unit', '')) != str(old_item.get('unit', '')):
            conversation.touch_context(context, request.question, [], scope=scope)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='unavailable',
                                      answer='当前授权数据已变化，所选图表无法重新验证。', selected_ids=[],
                                      recommendations=[], catalog=catalog, facts=[],
                                      limitations=['所选图表来源、范围或单位已变化'],
                                      context_id=context.context_id, subjects=subjects,
                                      follow_up_questions=factory_analysis_prompts(locale, 'ask_again'))
    recommendation_data = selected_data
    catalog = conversation.semantic_catalog(recommendation_data.get('recommendations') or [])
    by_id = fresh_by_id
    selected = [by_id[item_id] for item_id in selected_ids]
    if not stock_analysis and conversation.is_joint_intent(request.question):
        required_families = required_joint_families
        fused_ids = {str(item.get('id')) for item in catalog
                     if str(item.get('familyId', '')) in required_families}
        available_families = {str(item.get('familyId', '')) for item in catalog}
        if not required_families or not required_families.issubset(available_families):
            conversation.touch_context(context, request.question, [], unresolved_product=False,
                                       unresolved_period=False, period_error=None, scope=scope)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='unavailable',
                                      answer='当前授权数据缺少本问题所需的已验证联合图表，未将独立图表冒充联合分析。',
                                      selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                      limitations=[f'缺少满足同厂、同产品、同单位且真实对齐的 {", ".join(sorted(required_families - available_families))} 联合关系'],
                                      context_id=context.context_id, subjects=subjects,
                                      follow_up_questions=factory_analysis_prompts(locale, 'one_dimension'))
        selected_families = {conversation._canonical_family(item) for item in selected}
        if not required_families.issubset(selected_families) or not all(item_id in fused_ids for item_id in selected_ids):
            conversation.touch_context(context, request.question, [], unresolved_product=False,
                                       unresolved_period=False, period_error=None, scope=scope)
            return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                                      question=request.question, status='unavailable',
                                      answer='当前规划未选择已验证的联合图表，未将独立图表冒充联合分析。',
                                      selected_ids=[], recommendations=[], catalog=catalog, facts=[],
                                      limitations=[f'联合分析必须由 {", ".join(sorted(required_families))} 真实候选共同支撑'],
                                      context_id=context.context_id, subjects=subjects,
                                      follow_up_questions=factory_analysis_prompts(locale, 'joint'))
    # Blacklake work-order cost comparisons/trends keep their per-product / per-day rows (as the keyword fallback
    # does), not only the total row; a multi-chart overview and every other candidate keep the summary facts.
    facts = [fact for item in selected for fact in conversation.facts_for(
        [item], summarize=not (len(selected) == 1 and item.get('pointSummary') and str(item.get('source', '')).startswith('blacklake-cost')))]
    if guard_stock_selection and not native_period.has_stock_evidence(selected, facts):
        return clarify(*native_period.stock_rephrase(request.question, locale))
    if objects and not native_period.has_object_evidence(objects, [*selected, *facts]):
        return clarify(*native_period.rephrase_object(objects, question_locale, request.question))
    if planner_mode.get('comparison') == native_period.YEAR_OVER_YEAR:
        return await _year_over_year_response(
            request, http_request, context, factory_id, effective_scope, recommendation_data, catalog,
            selected_ids, subjects, planner_mode, scope, locale,
            native=(context.source == 'business' and not stock_analysis
                    and not getattr(http_request.state, 'configured_blacklake_catalogue', False)))
    limitations = [*omitted_units, *conversation.limitations_for(selected, catalog, request.question)]
    if conversation.is_joint_intent(request.question):
        required_families = required_joint_families
        for gap in recommendation_data.get('unavailable') or []:
            if isinstance(gap, dict) and str(gap.get('id')) in required_families:
                missing = gap.get('missing') if isinstance(gap.get('missing'), list) else []
                limitations.extend(str(item) for item in missing[:8] if item)
        limitations = list(dict.fromkeys(limitations))[:16]
    notice = (native_period.excluded_notice(recommendation_data.get('windowExcluded') or [], request.question,
                                            locale) if window else '')
    if listing_answer:
        limitations = [*listing_limits, *limitations]
        answer = "\n".join([listing_answer, *limitations])
    else:
        answer = conversation.render_answer(
            request.question, selected, facts, limitations, locale=locale,
        )
    status = 'answered'
    if stock_analysis:
        answer, facts, limitations, status = _stock_analysis_text(recommendation_data, request.question, window, locale)
    elif window and not listing_answer:
        answer = f'{native_period.opening(*window, locale)}{answer}'
    if notice and not stock_analysis:
        # Appended after rendering: the English/Italian renderer replaces free-text limitations.
        answer = f'{answer}\n{notice}'
        limitations = [*limitations, notice]
    if planner_mode.get('unsupportedPart') and not stock_analysis:
        # The decision model marked part of a mixed question as outside this read-only catalogue.
        part_note = conversation.unsupported_part_note(
            planner_mode['unsupportedPart'], locale, planner_mode.get('unsupportedPartText', ''))
        answer = f'{answer}\n{part_note}'
        limitations = [*limitations, part_note]
    if history_notice:
        answer = f'{answer}\n{history_notice}'
        limitations = [*limitations, history_notice]
    if planner_mode.get('reason') == conversation.RULE_FALLBACK_REASON:
        # B064-R2: the keyword fallback cannot tell a 同比 question apart, so say so.
        rule_note = conversation.rule_fallback_note(locale)
        answer = f'{answer}\n{rule_note}'
        limitations = [*limitations, rule_note]
    if any(str(item.get('source', '')).split(' · ', 1)[0] in
           {'blacklake-production', 'blacklake-cost', 'blacklake-material-issue'} for item in selected):
        from smartbi.services.factory_charts import blacklake_gaps, sources
        coverage_window = window or sources.dates(SimpleNamespace(**effective_scope))
        if all(coverage_window):
            coverage = await blacklake_gaps.coverage_notice(
                factory_id, *coverage_window, partial(blacklake_ask.localized_text, locale))
            if coverage:
                answer += coverage
                limitations.append(coverage.strip())
    conversation.touch_context(context, request.question, selected_ids, unresolved_product=False,
                               unresolved_period=False, period_error=None, scope=scope)
    follow_up_questions = factory_analysis_prompts(locale, 'quality', 'dimension', 'charts')
    if getattr(http_request.state, 'configured_blacklake_catalogue', False):
        follow_up_questions = blacklake_ask.follow_up_questions(
            recommendation_data.get('recommendations') or [], selected_ids, locale)
    elif history_prompt:
        follow_up_questions = [history_prompt]
    elif stock_analysis:
        follow_up_questions = []
    return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                              question=request.question, status=status,
                              answer=answer,
                              selected_ids=selected_ids, recommendations=selected, catalog=catalog,
                              facts=facts, limitations=limitations, context_id=context.context_id,
                              subjects=subjects, planner_mode=planner_mode,
                              follow_up_questions=follow_up_questions)


async def _year_over_year_response(request, http_request, context, factory_id, effective_scope,
                                   recommendation_data, catalog, selected_ids, subjects, planner_mode,
                                   scope, locale, *, native: bool):
    """B064: the planner decided year-on-year was asked; re-read both spans, compute it.

    Both spans go through ``factory_recommendations`` with the login's factory and the
    caller's own price permission, exactly like the first read; amounts the caller may
    not see never reach a candidate, so nothing here can show them.
    """
    from smartbi.services.factory_charts.engine import NATIVE_METRIC_LABELS

    windows = native_period.year_over_year_windows(effective_scope) if native else None
    facts: list[dict[str, Any]] = []
    if windows is None:
        answer = {
            'en-US': 'Year-on-year needs one named period of the factory business data (for example this month or this year).',
            'it-IT': 'Il confronto anno su anno richiede un periodo preciso dei dati aziendali (ad esempio questo mese o quest’anno).',
        }.get(locale, '同比需要指定一个工厂业务数据期间（例如本月或今年），当前问题无法计算同比。')
        limitations = [answer]
    else:
        async def read_span(start, end):
            span_request = _recommendation_request(
                context.source, context.upload_id, factory_id,
                native_period.window_scope(effective_scope, start, end), guided=True,
                analysis_subject=effective_scope.get('analysis_subject'))
            span = _recommendation_body(await factory_recommendations(span_request, http_request))['data']
            return conversation._catalog_by_id(span.get('recommendations') or []), span.get('unavailable') or []

        (current, current_gaps), (prior, prior_gaps) = [await read_span(*window) for window in windows]
        # B064-R2 (review P2-e): records in the prior span that start after its first
        # day may only mean the factory's data starts there.  If the 90 days before the
        # span hold no record of the metric either, last year is incomplete: no rate.
        # B064-R3 (P1-c): "has records" is read from the span's gaps too, so a span whose
        # day chart was too large (or had one point) is not mistaken for no history.
        maybe_partial = [item_id for item_id in selected_ids
                         if native_period.prior_may_be_partial(prior.get(item_id), windows[1])]
        partial_prior: list[str] = []
        if maybe_partial:
            earlier, earlier_gaps = await read_span(*native_period.history_before(windows[1]))
            partial_prior = [item_id for item_id in maybe_partial
                             if not native_period.span_has_records(item_id, earlier, earlier_gaps)]
        answer, facts, limitations = native_period.year_over_year_answer(
            selected_ids, current, prior, *windows, locale, labels=NATIVE_METRIC_LABELS,
            partial_prior=partial_prior,
            too_large=(native_period.too_large_heads(current_gaps), native_period.too_large_heads(prior_gaps)))
    if planner_mode.get('unsupportedPart'):
        # BI-FA-ASK x B064 (stacked in v8): a year-on-year answer still says which part was not done.
        part_note = conversation.unsupported_part_note(
            planner_mode['unsupportedPart'], locale, planner_mode.get('unsupportedPartText', ''))
        answer = f'{answer}\n{part_note}'
        limitations = [*limitations, part_note]
    status = 'answered' if facts else 'unavailable'
    conversation.touch_context(context, request.question, selected_ids if facts else [], unresolved_product=False,
                               unresolved_period=False, period_error=None, scope=scope)
    return _analysis_response(recommendation_data, factory_id=factory_id, source=context.source,
                              question=request.question, status=status, answer=answer,
                              selected_ids=selected_ids if facts else [], recommendations=[], catalog=catalog,
                              facts=facts, limitations=limitations, context_id=context.context_id,
                              subjects=subjects, planner_mode=planner_mode, follow_up_questions=[])


class FinancialDashboardRequest(BaseModel):
    upload_id: Optional[int] = None
    raw_data: Optional[List[Dict[str, Any]]] = Field(None, max_items=50000)  # Direct data input, max 50k rows
    chart_type: str = "all"  # specific type, "all", or "auto"
    year: int = 2026
    period_type: str = "year"  # month|quarter|year|month_range
    start_month: int = Field(1, ge=1, le=12)
    end_month: int = Field(12, ge=1, le=12)
    # 租户以登录身份为准; 只有不带工厂的身份 (平台管理员) 才需要显式传。
    factory_id: Optional[str] = None
    filters: Optional[Dict[str, List[str]]] = None  # Fix 72: Global slicer filters {col: [values]}
    # raw_data 调用方可以传工作表名; upload_id 时以库里记录的工作表名为准
    sheet_name: Optional[str] = None


class AnalyzeRequest(BaseModel):
    chart_type: str
    analysis_context: str
    chart_result: Optional[Dict] = None
    follow_up_question: Optional[str] = None
    previous_analysis: Optional[str] = None


class PPTExportRequest(BaseModel):
    _export_limits = root_validator(pre=True, allow_reuse=True)(validate_export)
    chart_titles: Dict[str, str] = Field(default_factory=dict)
    period_label: Optional[str] = None
    report_title: Optional[str] = None
    upload_id: Optional[int] = None
    year: int = 2026
    period_type: str = "year"
    start_month: int = 1
    end_month: int = 12
    chart_images: Dict[str, str] = Field(default_factory=dict)  # {chartType: base64PNG}
    headline: Optional[Dict[str, Any]] = None
    findings: Optional[Dict[str, List[str]]] = None
    analysis_results: Dict[str, str] = Field(default_factory=dict)
    template: str = "default"
    company_name: str = "白垩纪科技"
    kpi_summary: Optional[Dict] = None


class DataSourceError(Exception):
    """数据源不可用: 带 HTTP 状态码与给用户看的原文。"""

    def __init__(self, status_code: int, message: str):
        super().__init__(message)
        self.status_code = status_code
        self.message = message

    def response(self) -> JSONResponse:
        return JSONResponse(status_code=self.status_code,
                            content={"success": False, "message": self.message, "error": self.message})


def _resolve_factory_id(http_request: Request, requested: Optional[str]) -> str:
    """租户取自登录身份 (JWTAuthMiddleware 写入 request.state); 请求体不能改写它。"""
    factory_id = getattr(http_request.state, "factory_id", None)
    if not factory_id and getattr(http_request.state, "auth_method", None) == "internal":
        # 只有内部调用 (未带 X-Factory-Id) 可以显式指定; 没有工厂的令牌不行。
        factory_id = requested
    if not factory_id:
        raise DataSourceError(400, "无法确定当前工厂，请重新登录")
    if requested and requested != factory_id:
        logger.warning("financial-dashboard factory mismatch: token=%s body=%s", factory_id, requested)
        raise DataSourceError(403, "无权访问其他工厂的数据")
    return factory_id


# Resolve aliases from jsonb_object_keys so bracketed/parenthesized engine
# labels (for example 产品ID（单位）) use the same canonical identity as the
# in-memory engine.  Only keys whose normalized name is a stable ID are read;
# cost values are never enumerated as metadata.
_UPLOAD_ID_KEY_NORM = "lower(regexp_replace(k.key_name, '[（(][^（）()]*[）)]', '', 'g'))"
_UPLOAD_ID_NAMES_SQL = "'产品id','产品编号','产品编码','sku','sku编码','product_id','productid','product_type_id','producttypeid','产品类型id'"
_UPLOAD_ID_EXPR = "(SELECT NULLIF(BTRIM(d.row_data->>k.key_name),'') FROM jsonb_object_keys(d.row_data) AS k(key_name) WHERE {_norm} IN ({_names}) ORDER BY k.key_name LIMIT 1)".format(_norm=_UPLOAD_ID_KEY_NORM, _names=_UPLOAD_ID_NAMES_SQL)
_UPLOAD_ID_CONFLICT_EXPR = "(SELECT COUNT(DISTINCT BTRIM(d.row_data->>k.key_name)) FROM jsonb_object_keys(d.row_data) AS k(key_name) WHERE {_norm} IN ({_names}) AND BTRIM(d.row_data->>k.key_name) <> '') > 1".format(_norm=_UPLOAD_ID_KEY_NORM, _names=_UPLOAD_ID_NAMES_SQL)


async def _load_data(request: FinancialDashboardRequest, factory_id: Optional[str], auth_request=None,
                     require_cost_authorization: bool = False) -> pd.DataFrame:
    """Load data from raw_data, or from the uploaded rows of upload_id (one row_data per Excel row).

    upload_id 时把库里的工作表名写回 request.sheet_name (工作表名用于推断无科目表的口径)。
    """
    if request.raw_data:
        return pd.DataFrame(request.raw_data)

    if not request.upload_id:
        raise DataSourceError(400, "请先选择已上传的数据源")

    # 模块属性访问而不是 from-import: 测试与运行期替换连接池都要能生效
    import smartbi.config as smartbi_config
    try:
        pool = await smartbi_config.get_pg_pool()
        if pool is None:
            raise DataSourceError(503, "SmartBI 数据库未配置，无法读取上传数据")
        async with pool.acquire() as conn:
            params = [request.upload_id, factory_id]
            product_ids = []
            cost_keys = []
            hidden_cost_keys = []
            rows_preloaded = False
            low_cost_role = False
            authorized_product_ids = set()
            unscoped_authorized = False
            # Metadata-only pass for every stored upload.  It reads only stable
            # product IDs and JSON key names; row values are fetched below.
            id_rows = await conn.fetch(
                    """
                    SELECT DISTINCT {_id_expr} AS product_id,
                        {_conflict} AS id_conflict,
                        d.row_data->>'productId' AS "productId", d.row_data->>'产品ID' AS "产品ID",
                        d.row_data->>'产品编号' AS "产品编号", d.row_data->>'产品编码' AS "产品编码",
                        d.row_data->>'product_id' AS "product_id", d.row_data->>'productTypeId' AS "productTypeId",
                        d.row_data->>'product_type_id' AS "product_type_id", d.row_data->>'产品类型id' AS "产品类型id",
                        d.row_data->>'SKU' AS "SKU", d.row_data->>'sku' AS "sku", d.row_data->>'sku编码' AS "sku编码",
                        key_name
                    FROM smart_bi_dynamic_data d
                    JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                    LEFT JOIN LATERAL jsonb_object_keys(d.row_data) AS keys(key_name) ON TRUE
                    WHERE d.upload_id = $1 AND u.factory_id = $2 AND d.factory_id = $2
                      AND u.upload_status = 'COMPLETED'
                    """.format(_id_expr=_UPLOAD_ID_EXPR, _conflict=_UPLOAD_ID_CONFLICT_EXPR), request.upload_id, factory_id)
            product_ids = sorted({value for row in id_rows for value in row_product_ids(dict(row))[0]})
            has_unidentified_cost_rows = any(not row_product_ids(dict(row))[0] or bool(row.get('id_conflict')) for row in id_rows
                                             if is_manufacturing_cost_column(row.get('key_name')))
            cost_keys = sorted({str(row['key_name']) for row in id_rows
                                if is_manufacturing_cost_column(row.get('key_name'))})
            if cost_keys:
                if auth_request is None:
                    raise DataSourceError(403, '无法验证上传制造成本授权')
                from smartbi.api.factory_production_gold import _can_view_cost
                role = getattr(getattr(auth_request, 'state', None), 'role', None)
                if not _can_view_cost(role):
                    low_cost_role = True
                    hidden_cost_keys = list(cost_keys)
                    rows = await conn.fetch(
                        """
                        SELECT CASE WHEN FALSE THEN d.row_data ELSE d.row_data - $3::text[] END AS row_data, d.sheet_name
                        FROM smart_bi_dynamic_data d
                        JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                        WHERE d.upload_id = $1 AND u.factory_id = $2 AND d.factory_id = $2
                          AND u.upload_status = 'COMPLETED'
                        ORDER BY d.row_index
                        """, request.upload_id, factory_id, cost_keys)
                    cost_keys = []
                    rows_preloaded = True
            if cost_keys:
                from smartbi.services.factory_charts.cost_authorization import authorize_batches as authorize, CostAuthorizationError
                try:
                    authority = await authorize(auth_request, factory_id, product_ids,
                                                unscoped=(not product_ids or has_unidentified_cost_rows))
                except CostAuthorizationError:
                    raise DataSourceError(403, '当前授权不能读取上传制造成本')
                allowed = sorted(authority.allowed_product_ids)
                authorized_product_ids = set(allowed)
                unscoped_authorized = authority.unscoped_cost_allowed
                if not product_ids and authority.unscoped_cost_allowed:
                    rows = await conn.fetch(
                        """
                        SELECT d.row_data, d.sheet_name
                        FROM smart_bi_dynamic_data d
                        JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                        WHERE d.upload_id = $1 AND u.factory_id = $2 AND d.factory_id = $2
                          AND u.upload_status = 'COMPLETED'
                        ORDER BY d.row_index
                        """, request.upload_id, factory_id)
                else:
                    rows = await conn.fetch(
                    """
                    SELECT CASE WHEN NOT {_conflict} AND ({_id_expr} = ANY($3::text[])
                                OR ({_id_expr} IS NULL AND $5::boolean))
                                THEN d.row_data ELSE d.row_data - $4::text[] END AS row_data, d.sheet_name
                    FROM smart_bi_dynamic_data d
                    JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                    WHERE d.upload_id = $1 AND u.factory_id = $2 AND d.factory_id = $2
                      AND u.upload_status = 'COMPLETED'
                    ORDER BY d.row_index
                        """.format(_conflict=_UPLOAD_ID_CONFLICT_EXPR, _id_expr=_UPLOAD_ID_EXPR),
                        request.upload_id, factory_id, allowed, cost_keys, authority.unscoped_cost_allowed)
            else:
                if rows_preloaded:
                    pass
                else:
                    rows = await conn.fetch(
                    """
                    SELECT d.row_data, d.sheet_name
                    FROM smart_bi_dynamic_data d
                    JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                    WHERE d.upload_id = $1 AND u.factory_id = $2 AND d.factory_id = $2
                      AND u.upload_status = 'COMPLETED'
                    ORDER BY d.row_index
                    """, request.upload_id, factory_id)
    except DataSourceError:
        raise
    except Exception as e:
        logger.error(f"Failed to load upload {request.upload_id} for {factory_id}: {e}", exc_info=True)
        raise DataSourceError(500, "读取上传数据失败，请稍后重试")

    if not rows:
        raise DataSourceError(404, f"未找到数据源 {request.upload_id}，或它不属于当前工厂")

    import json
    records = [json.loads(r["row_data"]) if isinstance(r["row_data"], str) else r["row_data"] for r in rows]
    sheet_names = {r["sheet_name"] for r in rows if r["sheet_name"]}
    if len(sheet_names) == 1:
        request.sheet_name = sheet_names.pop()
    frame = pd.DataFrame(records)
    if low_cost_role:
        frame = frame.drop(columns=[column for column in frame.columns
                                    if column in hidden_cost_keys or is_manufacturing_cost_column(column)], errors='ignore')
    elif cost_keys and authorized_product_ids is not None:
        for index, record in enumerate(records):
            ids, conflict = row_product_ids(dict(record))
            permitted = (not conflict and bool(ids) and ids <= authorized_product_ids) or (
                not conflict and not ids and unscoped_authorized)
            if not permitted:
                for column in cost_keys:
                    if column in frame.columns:
                        frame.loc[index, column] = None
    return frame


def _apply_filters(df: pd.DataFrame, filters: Optional[Dict[str, List[str]]]) -> pd.DataFrame:
    """Fix 72: Apply global slicer filters to DataFrame."""
    if not filters:
        return df
    for col, values in filters.items():
        if col in df.columns and values:
            df = df[df[col].isin(values)]
    return df


def _natural_sort_key(value: Any):
    """「1月 2月 … 10月」按数字顺序排, 不按字符串排成「10月 11月 12月 1月」。"""
    import re
    text = str(value)
    return [(0, int(part), "") if part.isdigit() else (1, 0, part) for part in re.split(r"(\d+)", text) if part]


def _extract_dimensions(df: pd.DataFrame) -> List[Dict[str, Any]]:
    """Fix 72: Extract available filter dimensions from DataFrame."""
    dims = []
    mapping = dashboard_service.normalizer.detect_columns(df.columns.tolist(), df)
    measures = set(mapping.actual_cols + mapping.budget_cols + mapping.last_year_cols
                   + mapping.last_year_budget_cols)
    # Amount-aware normalization may prefer revenue/cost over the ratio columns.
    # Those original percentage measures are still measures, never dimensions.
    measures.update(col for col in df.columns
                    if any(key in str(col).lower() for key in
                           dashboard_service.normalizer.RATIO_HEADER_KEYWORDS + ('ratio', 'margin', 'percent')))
    for col in df.columns:
        if col in measures:
            continue
        if df[col].dtype == 'object':
            unique_vals = df[col].dropna().unique().tolist()
            if 2 <= len(unique_vals) <= 20:
                dims.append({"name": col, "values": sorted(unique_vals, key=_natural_sort_key)})
    return dims


async def _hidden_upload(request, http_request: Request) -> bool:
    return request.upload_id is not None and not await can_view_upload_prices(http_request)


async def _quantity_dashboard(request, factory_id, frame, *, batch):
    """Never feed restricted data to finance builders: they can infer money from bare month columns."""
    from smartbi.api.chat import _restricted_upload_frame
    from smartbi.api.insight import _require_quick_summary_upload
    from smartbi.services.insight_price_visibility import OPERATING_MEASURE, parse_operating_quantity

    blocked = await _require_quick_summary_upload(request.upload_id, factory_id)
    safe = _restricted_upload_frame(frame.drop(columns=[c for c in frame if c.strip() in blocked]))
    dimensions = _extract_dimensions(safe) if batch and len(safe.columns) else []
    # Apply slicers only after projection, so filtering by a hidden price cannot reveal matches.
    safe = _apply_filters(safe, request.filters)
    date_col = next((c for c in safe if c.strip().lower() in {"日期", "月份", "date", "month"}), None)
    if date_col and not safe.empty and request.period_type != "all":
        normalizer = dashboard_service.normalizer
        parts = [normalizer._extract_year_month(value) for value in safe[date_col]]
        dates = pd.DataFrame(parts, columns=["year", "month"], index=safe.index)
        dates["year"] = dates["year"].fillna(request.year)
        dates["quarter"] = dates["month"].map(lambda m: f"Q{(int(m) - 1) // 3 + 1}" if pd.notna(m) else None)
        period = request.model_dump(include={"period_type", "year", "start_month", "end_month"})
        safe = safe.loc[normalizer._apply_period_filter(dates, period).index]
    quantities = [c for c in safe if OPERATING_MEASURE.fullmatch(c.strip())]
    labels = [c for c in safe if c not in quantities]
    series = [{"name": c, "type": "bar", "data": [parse_operating_quantity(v) for v in safe[c]]}
              for c in quantities]
    option = {}
    if series:
        axis = safe[labels[0]].tolist() if labels else list(range(1, len(safe) + 1))
        option = {"xAxis": {"type": "category", "data": axis}, "yAxis": {"type": "value"}, "series": series}
    chart = {
        "success": True, "amountsHidden": True, "chartType": "upload_quantities",
        "title": "上传表明细（金额按权限不显示）", "kpis": [], "analysisContext": "",
        "echartsOption": option, "tableData": {"headers": list(safe), "rows": safe.values.tolist()} if len(safe.columns) else None,
    }
    if not batch:
        return _sanitize_for_json(chart)
    charts = [chart] if len(safe.columns) else []
    return _sanitize_for_json({
        "success": True, "amountsHidden": True, "headline": None, "findings": None,
        "charts": charts, "availableDimensions": dimensions, "availableTypes": [], "unavailableCharts": [],
        "totalCharts": len(charts), "successCount": len(charts),
    })


@router.post("/generate")
async def generate_chart(request: FinancialDashboardRequest, http_request: Request):
    """Generate a single financial chart or all charts."""
    try:
        factory_id = _resolve_factory_id(http_request, request.factory_id)
        df = await _load_data(request, factory_id, http_request)
        if await _hidden_upload(request, http_request):
            return await _quantity_dashboard(request, factory_id, df, batch=request.chart_type == "all")
        df = _apply_filters(df, request.filters)  # Fix 72
        result = dashboard_service.generate_chart(
            chart_type=request.chart_type,
            raw_data=df,
            year=request.year,
            period_type=request.period_type,
            start_month=request.start_month,
            end_month=request.end_month,
            sheet_name=request.sheet_name,
            filters=request.filters,
        )
        return _sanitize_for_json(result)
    except DataSourceError as e:
        return e.response()
    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Chart generation failed: {e}", exc_info=True)
        return {"success": False, "error": "图表生成失败，请检查数据格式后重试"}


@router.post("/batch")
async def batch_generate(request: FinancialDashboardRequest, http_request: Request):
    """Generate all available charts (batch mode)."""
    try:
        request.chart_type = "all"
        factory_id = _resolve_factory_id(http_request, request.factory_id)
        df = await _load_data(request, factory_id, http_request)
        if await _hidden_upload(request, http_request):
            return await _quantity_dashboard(request, factory_id, df, batch=True)
        # Fix 72: Extract dimensions before filtering
        dimensions = _extract_dimensions(df)
        # Fix 72: Apply slicer filters
        df = _apply_filters(df, request.filters)
        result = dashboard_service.generate_dashboard(
            raw_data=df,
            year=request.year,
            period_type=request.period_type,
            start_month=request.start_month,
            end_month=request.end_month,
            sheet_name=request.sheet_name,
            filters=request.filters,
        )
        # Fix 72: Attach available dimensions to response
        if isinstance(result, dict):
            result["availableDimensions"] = dimensions
        return _sanitize_for_json(result)
    except DataSourceError as e:
        return e.response()
    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Batch generation failed: {e}", exc_info=True)
        return {"success": False, "error": "批量生成失败，请检查数据格式后重试"}


_chart_analysis_router = APIRouter(route_class=ChartInputRoute)


@_chart_analysis_router.post("/analyze")
async def analyze_chart(request: AnalyzeRequest, http_request: Request):
    """AI analysis for a single chart, with optional follow-up conversation."""
    from common.smartbi_analysis_cache import cached_response, result_key

    def denied():
        return chart_error(403, "PERMISSION_DENIED", "当前账号无法查看这张图的分析。")

    if not await can_view_insight_prices(http_request):
        return denied()

    locale = request_ai_locale(http_request)
    key = result_key(
        financial_chart_scope(http_request), "financial-chart-analysis",
        request.model_dump(exclude={'follow_up_question'}),
        prompt_version="financial-analysis-v2" if locale == DEFAULT_AI_LOCALE else "financial-analysis-v3",
        model_version="insights-routing-v1",
        question=request.follow_up_question or "",
    )
    try:
        result = await cached_response(key, lambda: _analyze_chart(request, locale),
                                      cacheable=lambda value: value["success"] and bool(value["analysis"].strip()))
    except AnswerLanguageError:
        return chart_error(502, "RESULT_UNAVAILABLE", MESSAGES[locale]["unavailable"])
    return result if await can_view_insight_prices(http_request) else denied()


router.include_router(_chart_analysis_router)


async def _analyze_chart(request: AnalyzeRequest, locale: str):
    try:
        from common.llm_router import call_chain, SLOT
        from common.llm_metrics import llm_caller_context

        system_msg = "你是服务于食品加工企业CFO的资深财务分析师。"
        if locale == DEFAULT_AI_LOCALE:
            system_msg += "请用简洁的中文回复。"
        else:
            system_msg = output_prompt(system_msg, locale)

        if request.follow_up_question and request.previous_analysis:
            # Follow-up: multi-turn conversation with history
            messages = [
                {"role": "system", "content": with_process_secret_harness(system_msg)},
                {"role": "user", "content": (
                    f"请对以下财务数据进行分析：\n"
                    f"图表类型：{request.chart_type}\n"
                    f"数据摘要：{request.analysis_context}"
                )},
                {"role": "assistant", "content": request.previous_analysis},
                {"role": "user", "content": request.follow_up_question},
            ]
        else:
            # Initial analysis
            prompt = (
                f"请对以下财务数据进行专业分析：\n\n"
                f"图表类型：{request.chart_type}\n"
                f"数据摘要：{request.analysis_context}\n\n"
                f"请提供：\n"
                f"1. 核心发现（3-5条）\n"
                f"2. 风险预警（如有）\n"
                f"3. 改进建议（2-3条）\n\n"
                f"要求：结合食品加工行业特点，数据驱动，具体可操作。"
            )
            messages = [
                {"role": "system", "content": with_process_secret_harness(system_msg + "请用要点列表格式。")},
                {"role": "user", "content": prompt},
            ]

        # 走 call_chain(SLOT.INSIGHTS): 免费 fallback 链 + 熔断。原 OpenAI SDK 同步直连
        # (在 async endpoint 内阻塞) 改为 async router 调用。model 由 router 按 slot 注入。
        payload = {
            "messages": messages,
            "max_tokens": 2000,
            "temperature": 0.3,
        }
        with llm_caller_context("financial_dashboard_analyze"):
            data = await call_chain(SLOT.INSIGHTS, payload, timeout=60.0)

        analysis_text = require_language(data["choices"][0]["message"]["content"], locale)
        return {
            "success": True,
            "chartType": request.chart_type,
            "analysis": analysis_text,
        }
    except Exception:
        logger.error("Financial chart analysis failed")
        raise


@router.get("/templates")
async def list_templates():
    """List all available chart templates."""
    return {
        "success": True,
        "templates": dashboard_service.list_templates(),
    }


async def _export_view(request, http_request):
    """Raster images and free text cannot be split safely into money and quantity parts."""
    from smartbi.services.dashboard_price_projection import card_view, operating_card, safe_text

    if not await _hidden_upload(request, http_request):
        return request, {}
    items = (request.kpi_summary or {}).get("items")
    counters = []
    if isinstance(items, list):
        for item in items:
            if isinstance(item, dict) and operating_card(item):
                view = card_view(item)
                if view.get("label") and view.get("value") is not None:
                    counters.append({k: view[k] for k in ("label", "value", "unit") if view.get(k) is not None})
    return request.model_copy(update={
        "chart_images": {}, "analysis_results": {}, "chart_titles": {}, "findings": None,
        "headline": {"text": "金额按权限不显示"}, "kpi_summary": {"items": counters} if counters else None,
        "report_title": None, "period_label": None,
        "company_name": request.company_name if safe_text(request.company_name) else "",
    }), {"X-Amounts-Hidden": "true", "Cache-Control": "private, no-store"}


@router.post("/export-ppt")
async def export_ppt(request: PPTExportRequest, http_request: Request):
    """Export financial dashboard to PPTX file."""
    from smartbi.services.financial.ppt_locale import PPT_TEXT

    locale = request_ai_locale(http_request)
    text = PPT_TEXT[locale]
    try:
        from smartbi.services.ppt_generator import FinancialPPTGenerator
        request, visibility_headers = await _export_view(request, http_request)
        generator = FinancialPPTGenerator()
        pptx_bytes = generator.generate(
            chart_images=request.chart_images,
            headline=request.headline,
            findings=request.findings,
            analysis_results=request.analysis_results,
            company_name=request.company_name,
            year=request.year,
            period_type=request.period_type,
            start_month=request.start_month,
            end_month=request.end_month,
            kpi_summary=request.kpi_summary,
            template=request.template,
            chart_titles=request.chart_titles,
            period_label=request.period_label,
            report_title=request.report_title,
            locale=locale,
        )
        from urllib.parse import quote
        filename = text["filename"].format(year=request.year, start=request.start_month, end=request.end_month)
        filename_ascii = f"report_{request.year}_{request.start_month}-{request.end_month}.pptx"
        filename_encoded = quote(filename)
        return StreamingResponse(
            io.BytesIO(pptx_bytes),
            media_type="application/vnd.openxmlformats-officedocument.presentationml.presentation",
            headers={
                **visibility_headers,
                "Content-Disposition": f"attachment; filename=\"{filename_ascii}\"; filename*=UTF-8''{filename_encoded}",  # noqa: E501
            },
        )
    except Exception as e:
        logger.error(f"PPT export failed: {e}", exc_info=True)
        return {"success": False, "error": text["error"]}


class ExcelExportRequest(BaseModel):
    _export_limits = root_validator(pre=True, allow_reuse=True)(validate_export)
    chart_titles: Dict[str, str] = Field(default_factory=dict)
    period_label: Optional[str] = None
    report_title: Optional[str] = None
    charts: List[Dict[str, Any]] = Field(default_factory=list)  # Chart results from batch
    analysis_results: Dict[str, str] = Field(default_factory=dict)
    # 看板上的页首结论与规则结论 (/batch 原样回传): 导出报告里要和页面上读到的是同一组话
    headline: Optional[Dict[str, Any]] = None
    findings: Optional[Dict[str, List[str]]] = None
    company_name: str = "白垩纪科技"
    year: int = 2026
    period_type: str = "year"
    start_month: int = 1
    end_month: int = 12


@router.post("/export-excel")
async def export_excel(request: ExcelExportRequest):
    """Export financial dashboard data to Excel with multiple sheets."""
    try:
        import openpyxl
        from openpyxl.styles import Font, PatternFill, Alignment, Border, Side
        from openpyxl.worksheet.properties import PageSetupProperties

        wb = openpyxl.Workbook()
        if request.report_title:
            info = wb.create_sheet('报告信息')
            info.append(['报告', request.report_title])
            info.append(['工厂', request.company_name])
            info.append(['期间', request.period_label or f'{request.year}年{request.start_month}–{request.end_month}月'])
            info.append(['说明', '仅包含页面当前显示且选中的图表；逐图来源、单位与规则分析见明细及分析表'])
            info.column_dimensions['A'].width = 18
            info.column_dimensions['B'].width = 72

        def excel_wrap_lines(value, width):
            """Split mixed Chinese/ASCII text into visible Excel lines."""
            lines = []
            for paragraph in str(value).splitlines() or ['']:
                current = []
                used = 0
                for char in paragraph:
                    char_width = 2 if ord(char) > 127 else 1
                    if current and used + char_width > width:
                        lines.append(''.join(current))
                        current, used = [], 0
                    current.append(char)
                    used += char_width
                lines.append(''.join(current))
            return lines

        def configure_print_layout(ws):
            """Keep each sheet readable in print preview without dropping columns."""
            ws.sheet_view.showGridLines = False
            ws.sheet_properties.pageSetUpPr = PageSetupProperties(fitToPage=True, autoPageBreaks=False)
            ws.page_setup.orientation = 'landscape'
            ws.page_setup.paperSize = ws.PAPERSIZE_A4
            ws.page_setup.fitToWidth = 1
            ws.page_setup.fitToHeight = 0
            ws.page_margins.left = 0.25
            ws.page_margins.right = 0.25
            ws.page_margins.top = 0.45
            ws.page_margins.bottom = 0.45
            ws.print_options.horizontalCentered = False
            if ws.max_row and ws.max_column:
                ws.print_area = f'A1:{ws.cell(ws.max_row, ws.max_column).coordinate}'
                ws.print_title_rows = '1:1'

        def wrap_sheet_text(ws):
            """Wrap long source/fact cells and give print engines a deterministic row height."""
            for row in ws.iter_rows():
                max_lines = 1
                for cell in row:
                    if isinstance(cell.value, str):
                        cell.alignment = Alignment(
                            horizontal=cell.alignment.horizontal or 'left',
                            vertical='top',
                            wrap_text=True,
                        )
                        width = ws.column_dimensions[cell.column_letter].width or 10
                        max_lines = max(max_lines, len(excel_wrap_lines(cell.value, max(8, int(width)))))
                if max_lines > 1:
                    ws.row_dimensions[row[0].row].height = 15 * max_lines

        # Header styles
        header_font = Font(bold=True, color="FFFFFF", size=11)
        header_fill = PatternFill(start_color="1B65A8", end_color="1B65A8", fill_type="solid")
        header_align = Alignment(horizontal="center", vertical="center")
        thin_border = Border(  # noqa: F841
            left=Side(style="thin", color="D9D9D9"),
            right=Side(style="thin", color="D9D9D9"),
            top=Side(style="thin", color="D9D9D9"),
            bottom=Side(style="thin", color="D9D9D9"),
        )

        # Sheet 1: 分析结论 (有页首结论或规则结论时)
        conclusion_rows = _conclusion_rows(request.headline, request.findings)
        if conclusion_rows:
            ws_conc = wb.active
            ws_conc.title = "分析结论"
            ws_conc.append(["类别", "内容"])
            for cell in ws_conc[1]:
                cell.font = header_font
                cell.fill = header_fill
                cell.alignment = header_align
            for row in conclusion_rows:
                ws_conc.append(row)
            ws_conc.column_dimensions["A"].width = 14
            ws_conc.column_dimensions["B"].width = 90
            ws_summary = wb.create_sheet(title="KPI汇总")
        else:
            ws_summary = wb.active
            ws_summary.title = "KPI汇总"
        ws_summary.append(["图表类型", "指标", "数值", "单位", "趋势"])
        for cell in ws_summary[1]:
            cell.font = header_font
            cell.fill = header_fill
            cell.alignment = header_align

        for chart in request.charts:
            chart_type = chart.get("chartType", "")
            title = chart.get("title", chart_type)
            for kpi in chart.get("kpis", []):
                ws_summary.append([
                    title,
                    kpi.get("label", ""),
                    kpi.get("value", ""),
                    kpi.get("unit", ""),
                    {"up": "↑", "down": "↓", "flat": "→"}.get(kpi.get("trend", ""), ""),
                ])

        # Auto-width for summary
        for col in ws_summary.columns:
            max_len = max(len(str(cell.value or "")) for cell in col) + 2
            ws_summary.column_dimensions[col[0].column_letter].width = min(max_len, 30)
        for column, width in {'A': 40, 'B': 20, 'C': 14, 'D': 12, 'E': 10}.items():
            ws_summary.column_dimensions[column].width = width

        # Sheet per chart with tableData
        from smartbi.services.ppt_generator import CHART_DISPLAY_NAMES
        for chart in request.charts:
            chart_type = chart.get("chartType", "")
            table_data = chart.get("tableData")
            if not table_data:
                continue

            display_name = chart.get('title') or request.chart_titles.get(chart_type) or CHART_DISPLAY_NAMES.get(chart_type, chart_type)
            # Sheet name max 31 chars
            import re
            sheet_name = re.sub(r'[\\/*?:\[\]]', ' ', str(display_name)).strip()[:31] or '图表明细'
            ws = wb.create_sheet(title=sheet_name)
            if request.report_title:
                for label, value in [('来源',chart.get('source','')),('期间',chart.get('period',request.period_label or '')),
                                     ('单位',chart.get('unit','')),('规则依据',chart.get('reason',''))]:
                    ws.append([label,value])

            # 明细表里的金额按图表显示倍率缩放过 (万/亿), 必须写明单位, 否则拿去求和对账会错一万倍
            unit_note = _table_unit_note(chart)
            if unit_note:
                ws.append([unit_note])
            header_row = ws.max_row + 1 if unit_note or request.report_title else 1
            ws.append(table_data.get("headers", []))
            for cell in ws[header_row]:
                cell.font = header_font
                cell.fill = header_fill
                cell.alignment = header_align

            # 构建器的明细行有两种形状: {"label", "values"} 或整行列表
            for row in table_data.get("rows", []):
                if isinstance(row, dict):
                    ws.append([row.get("label", "")] + list(row.get("values") or []))
                elif isinstance(row, (list, tuple)):
                    ws.append(list(row))
                else:
                    raise ValueError(f"无法识别的明细行格式: {type(row).__name__}")

            for col in ws.columns:
                max_len = max(len(str(cell.value or "")) for cell in col) + 2
                # Source/rule columns need room to wrap without clipping the
                # provenance that makes a number auditable in print preview.
                ws.column_dimensions[col[0].column_letter].width = min(max(max_len, 18), 58 if col[0].column == 2 else 34)

        # Sheet: AI Analysis
        if request.analysis_results:
            ws_ai = wb.create_sheet(title="逐图规则与来源" if request.report_title else "AI分析")
            ws_ai.append(["图表", "分析内容"])
            for cell in ws_ai[1]:
                cell.font = header_font
                cell.fill = header_fill
            for chart_type, analysis in request.analysis_results.items():
                display_name = request.chart_titles.get(chart_type) or CHART_DISPLAY_NAMES.get(chart_type, chart_type)
                text = analysis if request.report_title else analysis[:5000]
                # Keep each physical row to a bounded number of wrapped lines;
                # this avoids relying on Excel's implicit auto-fit for long
                # source/fact paragraphs, which can clip at PDF render time.
                lines = excel_wrap_lines(text, 76)
                for start in range(0, len(lines), 8):
                    ws_ai.append([display_name if start == 0 else '', '\n'.join(lines[start:start + 8])])
            ws_ai.column_dimensions["A"].width = 32
            ws_ai.column_dimensions["B"].width = 88

        # Treat uploaded strings as text in every sheet, including exports
        # without a report title.  Never let user content become a formula.
        import re
        for sheet in wb:
            wrap_sheet_text(sheet)
            configure_print_layout(sheet)
            for row in sheet:
                for cell in row:
                    if isinstance(cell.value, str) and re.match(r'^\s*[=+@-]', cell.value):
                        cell.value = "'" + cell.value
        output = io.BytesIO()
        wb.save(output)
        output.seek(0)

        from urllib.parse import quote
        filename = f"财务分析数据_{request.year}年{request.start_month}-{request.end_month}月.xlsx"
        filename_ascii = f"financial_data_{request.year}_{request.start_month}-{request.end_month}.xlsx"

        return StreamingResponse(
            output,
            media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            headers={
                "Content-Disposition": f"attachment; filename=\"{filename_ascii}\"; filename*=UTF-8''{quote(filename)}",
            },
        )
    except ImportError:
        return _export_error("服务器未安装 openpyxl，请联系管理员")
    except Exception as e:
        logger.error(f"Excel export failed: {e}", exc_info=True)
        return _export_error("Excel 导出失败，请稍后重试")


def _export_error(message: str) -> JSONResponse:
    # 非 200: 前端据此不会把错误 JSON 当成 .xlsx 下载并提示成功
    return JSONResponse(status_code=500, content={"success": False, "message": message, "error": message})


def _table_unit_note(chart: Dict[str, Any]) -> Optional[str]:
    """图表明细的金额单位说明 (元 / 万元 / 亿元)。"""
    scale = (chart.get("metadata") or {}).get("scale")
    suffix = scale.get("suffix") if isinstance(scale, dict) else scale
    if suffix in ("万", "亿"):
        return f"金额单位：{suffix}元（百分比列除外）"
    if suffix == "":
        return "金额单位：元（百分比列除外）"
    return None


class PDFExportRequest(BaseModel):
    upload_id: Optional[int] = None
    _export_limits = root_validator(pre=True, allow_reuse=True)(validate_export)
    chart_titles: Dict[str, str] = Field(default_factory=dict)
    period_label: Optional[str] = None
    report_title: Optional[str] = None
    chart_images: Dict[str, str] = Field(default_factory=dict)  # {chartType: base64PNG}
    headline: Optional[Dict[str, Any]] = None
    findings: Optional[Dict[str, List[str]]] = None
    analysis_results: Dict[str, str] = Field(default_factory=dict)
    company_name: str = "白垩纪科技"
    year: int = 2026
    period_type: str = "year"
    start_month: int = 1
    end_month: int = 12
    kpi_summary: Optional[Dict] = None


@router.post("/export-pdf")
async def export_pdf(request: PDFExportRequest, http_request: Request):
    """Export financial dashboard to PDF with chart images and analysis."""
    try:
        from smartbi.services.pdf_generator import FinancialPDFGenerator
        request, visibility_headers = await _export_view(request, http_request)
        generator = FinancialPDFGenerator()
        pdf_bytes = generator.generate(
            chart_images=request.chart_images,
            headline=request.headline,
            findings=request.findings,
            analysis_results=request.analysis_results,
            company_name=request.company_name,
            year=request.year,
            period_type=request.period_type,
            start_month=request.start_month,
            end_month=request.end_month,
            kpi_summary=request.kpi_summary,
            chart_titles=request.chart_titles,
            period_label=request.period_label,
            report_title=request.report_title,
        )

        from urllib.parse import quote
        filename = f"财务分析报告_{request.year}年{request.start_month}-{request.end_month}月.pdf"
        filename_ascii = f"report_{request.year}_{request.start_month}-{request.end_month}.pdf"

        return StreamingResponse(
            io.BytesIO(pdf_bytes),
            media_type="application/pdf",
            headers={
                **visibility_headers,
                "Content-Disposition": f"attachment; filename=\"{filename_ascii}\"; filename*=UTF-8''{quote(filename)}",
            },
        )
    except ImportError as e:
        logger.error(f"PDF export import failed: {e}")
        return {"success": False, "error": "PDF 导出依赖未安装，请联系管理员"}
    except Exception as e:
        logger.error(f"PDF export failed: {e}", exc_info=True)
        return {"success": False, "error": "PDF 导出失败，请稍后重试"}


# Same authenticated namespace; query-only pages never modify source records.
from smartbi.api.factory_chart_details import router as _factory_details_router
router.include_router(_factory_details_router)
