from datetime import date
from unittest.mock import AsyncMock

import pandas as pd
import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient

from smartbi.api import financial_dashboard as api
from smartbi.services.factory_charts import (
    captured_sources, engine, finance_auth, finance_sources, operational_sources,
    sources, trusted_business_sources,
)


@pytest.mark.asyncio
async def test_kpi_and_chart_share_selected_batch_period_and_rate_by_unit(monkeypatch):
    rows = [
        {'日期': date(2026, 9, 30), '产品': 'C', '单位': 'kg', '良品数': 0, '产量': 1000},
        {'日期': date(2026, 10, 1), '产品': 'A', '单位': 'kg', '良品数': 10, '产量': 20},
        {'日期': date(2026, 10, 31), '产品': 'B', '单位': 'kg', '良品数': 9732, '产量': 9980},
        {'日期': date(2026, 10, 1), '产品': 'A', '单位': 'box', '良品数': 0, '产量': 5},
        {'日期': date(2026, 10, 1), '产品': 'A', '单位': 'case', '良品数': None, '产量': 5},
    ]

    async def batch_rows(factory_id, start, end):
        assert factory_id == 'F-BATCH-KPI'
        return [row for row in rows if start <= row['日期'] <= end]

    async def chart_source(factory_id, request, can_price, auth_request):
        selected = await sources.load_completed_batch_rows(factory_id, *sources.dates(request))
        return [engine.Dataset(pd.DataFrame(selected), 'production · completed batches', currency='CNY')], [], []

    read = AsyncMock(side_effect=batch_rows)
    monkeypatch.setattr(sources, 'load_completed_batch_rows', read)
    monkeypatch.setattr(sources, 'load', chart_source)
    monkeypatch.setattr(finance_auth, 'factory_finance_access', AsyncMock())
    for source in (finance_sources, operational_sources, captured_sources, trusted_business_sources):
        monkeypatch.setattr(source, 'load', AsyncMock(return_value=([], [], [])))

    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id = 'F-BATCH-KPI'
        request.state.role = request.headers.get('x-test-role', 'viewer')
        request.state.configured_blacklake_catalogue = False
        return await call_next(request)

    app.include_router(api.router, prefix='/api/smartbi/financial-dashboard')
    transport = ASGITransport(app=app)
    base = '/api/smartbi/financial-dashboard'
    october = {'factory_id': 'F-BATCH-KPI', 'year': 2026, 'period_type': 'month_range',
               'start_month': 10, 'end_month': 10}
    async with AsyncClient(transport=transport, base_url='http://test') as client:
        kpi = await client.get(f'{base}/factory-batch-good-rate', params=october)
        chart = await client.post(f'{base}/factory-recommendations', json={**october, 'use_ai': False})
        assert kpi.status_code == chart.status_code == 200
        rates = {item['unit']: item['rate'] for item in kpi.json()['data']}
        chart_rates = {
            item['analysis']['sourceQuantityUnit']: float(item['kpis'][0]['value'])
            for item in chart.json()['data']['recommendations']
            if item['id'].startswith('production.production.quality@')
        }
        assert rates == chart_rates == {'kg': 97.42, 'box': 0}
        assert read.await_count == 2
        read.assert_awaited_with('F-BATCH-KPI', date(2026, 10, 1), date(2026, 10, 31))

        empty = await client.get(f'{base}/factory-batch-good-rate', params={
            **october, 'start_month': 11, 'end_month': 11,
        })
        assert empty.status_code == 200 and empty.json()['data'] == []

        foreign = await client.get(f'{base}/factory-batch-good-rate', params={**october, 'factory_id': 'OTHER'})
        denied = await client.get(f'{base}/factory-batch-good-rate', params=october, headers={'x-test-role': 'unknown'})
        invalid = await client.get(f'{base}/factory-batch-good-rate', params={**october, 'end_month': 9})
        assert foreign.status_code == denied.status_code == 403
        assert invalid.status_code == 422
        assert read.await_count == 3
