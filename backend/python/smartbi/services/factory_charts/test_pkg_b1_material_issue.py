from datetime import date
from decimal import Decimal
from types import SimpleNamespace
from unittest.mock import AsyncMock
import json

import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient

from . import blacklake_cost, conversation, conversation_store, engine
from smartbi.api import financial_dashboard as api
from .test_detail_api import clean_details  # noqa: F401
from .test_blacklake_metric_contract import _rows
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401


def issue(name, code, quantity, cost, day=1):
    return {'issue_date': date(2026, 11, day), 'material_name': name, 'material_code': code,
            'unit': 'KG', 'quantity': Decimal(quantity), 'issue_cost': None if cost is None else Decimal(cost)}


def period_decision(body, start, end, label):
    item = next(item for item in body['catalog'] if item['familyId'] == 'blacklake.period')
    content = json.dumps({'selected_ids': [item['id']], 'periods': [
        {'start': start, 'end': end, 'label': label},
    ]})
    return {'choices': [{'message': {'content': content}}]}


@pytest.mark.asyncio
async def test_november_issue_ranking_snapshot_and_authorization(monkeypatch):
    # Aggregated November snapshot values from organizer's read-only SQL.
    rows = [issue('51厂牛腩', 'YL21', '25234', '1192249.00'),
            issue('盒马牛腩块', 'BCP18', '22902.34', '993784.32'),
            issue('巴西/504厂牛腩', 'YL09', '19446.90', '553779.27'),
            issue('跨期物料', 'out', '1', '9999999', 30)]
    monkeypatch.setattr(blacklake_cost.cost_scope, 'resolve_cost_scope', AsyncMock(return_value=SimpleNamespace(is_full=True)))
    monkeypatch.setattr(blacklake_cost, 'load_external_cost', AsyncMock(return_value=SimpleNamespace(issues=rows)))
    dataset, error = await blacklake_cost.load_issues('factory', date(2026, 11, 1), date(2026, 11, 27), object())
    assert error is None
    charts, gaps = engine._build_dataset(dataset, SimpleNamespace(), True)
    assert not gaps and len(charts) == 1
    facts = conversation.facts_for(charts)
    assert [fact['value'] for fact in facts] == ['1,192,249.00', '993,784.32', '553,779.27']
    answer = conversation.render_answer('11 月领料金额最多的物料', charts, facts, [])
    assert '51厂牛腩（25,234.00 KG）为1,192,249.00元' in answer
    assert '盒马牛腩块' in answer and '993,784.32元' in answer
    assert '巴西/504厂牛腩' in answer and '553,779.27元' in answer
    assert '跨期物料' not in answer
    assert engine._build_dataset(dataset, SimpleNamespace(), False) == ([], [])
    scope = blacklake_cost.cost_scope
    monkeypatch.setattr(scope, 'resolve_cost_scope', AsyncMock(return_value=scope.CostScope(scope.SCOPED)))
    hidden, gap = await blacklake_cost.load_issues('factory', None, None, object())
    assert hidden is None and '未覆盖全部黑湖工单' in gap['missing'][0]


@pytest.mark.asyncio
async def test_finance_denial_reaches_both_blacklake_dashboard_gaps(monkeypatch):
    from . import configured_source, cost_authorization
    monkeypatch.setattr(cost_authorization, "authorize_batches",
                        AsyncMock(side_effect=cost_authorization.CostPermissionDenied()))
    monkeypatch.setattr(configured_source.snapshots, "load_external_production", AsyncMock(return_value=None))
    monkeypatch.setattr(configured_source.blacklake_yield, "read", AsyncMock(return_value=None))
    load = AsyncMock(return_value=SimpleNamespace(work_orders=[{"total_cost": 6789}]))
    monkeypatch.setattr(blacklake_cost, "load_external_cost", load)
    request = SimpleNamespace(start_date=date(2026, 11, 1), end_date=date(2026, 11, 30))
    datasets, errors, gaps = await configured_source.load("factory", request, True, object())
    assert datasets == [] and errors == []
    assert {gap["id"] for gap in gaps if gap["missing"] == ["成本金额需财务权限，已隐藏"]} == {
        "blacklake-material-issue.cost-authorization", "blacklake-cost.cost-authorization"}
    expected = next(gap for gap in gaps if gap["id"] == "blacklake-cost.cost-authorization")
    monkeypatch.setattr(configured_source.snapshots, "has_configured_blacklake", AsyncMock(return_value=True))
    for day, orders in [(1, [{"total_cost": 6789}]), (2, [])]:
        load.return_value = SimpleNamespace(work_orders=orders)
        period = date(2026, 11, day)
        assert await blacklake_cost.load("factory", period, period, object()) == (None, expected)
    monkeypatch.setattr(configured_source.snapshots, "has_configured_blacklake", AsyncMock(return_value=False))
    assert await blacklake_cost.load("factory", None, None, object()) == (None, None)
    load.assert_not_awaited()


def test_incomplete_issue_amount_is_disclosed():
    charts, _ = blacklake_cost.build_issues(blacklake_cost.issue_dataset([
        issue('A', 'A', '1', '10'), issue('B', 'B', '1', None)]))
    assert '1 条领料缺金额' in charts[0]['findings']['limitations'][1]
    charts, _ = blacklake_cost.build_issues(blacklake_cost.issue_dataset([issue('A', 'A', '1', None)]))
    assert charts == []


@pytest.mark.asyncio
async def test_factory_analysis_route_exposes_material_ranking(monkeypatch, analysis_cache):
    rows = [issue('51厂牛腩', 'YL21', '25234', '1192249.00'),
            issue('盒马牛腩块', 'BCP18', '22902.34', '993784.32'),
            issue('巴西/504厂牛腩', 'YL09', '19446.90', '553779.27')]
    monkeypatch.setattr(blacklake_cost.cost_scope, 'resolve_cost_scope', AsyncMock(return_value=SimpleNamespace(is_full=True)))
    monkeypatch.setattr(blacklake_cost, 'load_external_cost', AsyncMock(return_value=SimpleNamespace(issues=rows, work_orders=[], snapshots={})))
    monkeypatch.setattr('smartbi.services.external_production.load_external_production', AsyncMock(return_value=None))
    async def provider(_slot, payload, **kwargs):
        body = json.loads(payload['messages'][1]['content'])
        if isinstance(body, list):
            return {'choices': [{'message': {'content': json.dumps({'rankings': [
                {'id': item['id'], 'reason_code': item['allowed_reason_codes'][0]} for item in body]})}}]}
        if 'periodContext' in body:
            return period_decision(body, '2026-11-01', '2026-11-30', '11月')
        item = next(item for item in body['catalog'] if 'material-issue' in item['familyId'])
        return {'choices': [{'message': {'content': json.dumps({'selected_ids': [item['id']]})}}]}
    monkeypatch.setattr('common.llm_router.call_chain', provider)
    old = conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    app = FastAPI()
    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'TEST', 1, 'factory_super_admin'
        request.state.configured_blacklake_catalogue = True
        return await call_next(request)
    app.include_router(api.router)
    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
            response = await client.post('/factory-analysis', json={'question': '11 月领料金额最多的物料'})
        assert response.status_code == 200, response.text
        data = response.json()['data']
        assert data['status'] == 'answered', json.dumps(data, ensure_ascii=False)
        assert '51厂牛腩' in data['answer'] and '1,192,249.00' in data['answer'], data
        assert '盒马牛腩块' in data['answer'] and '巴西/504厂牛腩' in data['answer'], data
    finally:
        conversation_store.set_store_for_tests(old)


@pytest.mark.asyncio
async def test_defects_followup_uses_week_across_stages(monkeypatch, analysis_cache):
    from smartbi.services import external_production
    from datetime import datetime, timezone
    collected = datetime(2026, 11, 27, tzinfo=timezone.utc)
    async def reports(_factory, start, end, **_kwargs):
        rows = [r for r in _rows() if (not start or r['report_date'] >= start) and (not end or r['report_date'] <= end)]
        return external_production.ExternalProduction(collected, rows)
    monkeypatch.setattr(external_production, 'business_today', lambda: date(2026, 11, 27))
    monkeypatch.setattr(external_production, 'load_external_production', reports)
    monkeypatch.setattr(blacklake_cost, 'load', AsyncMock(return_value=(None, None)))
    monkeypatch.setattr(blacklake_cost, 'load_issues', AsyncMock(return_value=(None, None)))
    coverage = AsyncMock(return_value=' 数据缺口：11-21, 11-22 没有报工。')
    monkeypatch.setattr('smartbi.services.factory_charts.blacklake_gaps.coverage_notice', coverage)
    async def provider(_slot, payload, **_kwargs):
        body = json.loads(payload['messages'][1]['content'])
        if isinstance(body, list):
            return {'choices': [{'message': {'content': json.dumps({'rankings': [
                {'id': item['id'], 'reason_code': item['allowed_reason_codes'][0]} for item in body]})}}]}
        if 'periodContext' in body:
            return period_decision(body, '2026-11-16', '2026-11-22', '上周')
        item = next(item for item in body['catalog'] if item['familyId'].endswith('process.defects'))
        return {'choices': [{'message': {'content': json.dumps({'selected_ids': [item['id']]})}}]}
    monkeypatch.setattr('common.llm_router.call_chain', provider)
    old = conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    app = FastAPI()
    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'TEST', 1, 'factory_super_admin'
        request.state.configured_blacklake_catalogue = True
        return await call_next(request)
    app.include_router(api.router)
    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
            first = (await client.post('/factory-analysis', json={'question': '上周产量是多少'})).json()['data']
            result = (await client.post('/factory-analysis', json={'question': '上周不良有哪些', 'contextId': first['contextId']})).json()['data']
            fresh = (await client.post('/factory-analysis', json={'question': '上周不良有哪些'})).json()['data']
        assert result['status'] == 'answered', json.dumps(result, ensure_ascii=False)
        assert '523' in result['answer'] and '砍排修油' in result['answer'], result
        assert '999' not in result['answer'], result
        assert '11-21, 11-22 没有报工' in result['answer']
        assert coverage.await_args.args[1:3] == (date(2026, 11, 16), date(2026, 11, 22))
        assert fresh['status'] == 'answered' and '砍排修油' in fresh['answer'] and '523' in fresh['answer'], fresh
        assert '999' not in fresh['answer'] and '11-21, 11-22 没有报工' in fresh['answer']
    finally:
        conversation_store.set_store_for_tests(old)


@pytest.mark.asyncio
@pytest.mark.parametrize('question,family,expected,legacy', [
    ('上周不良有哪些', 'process.defects', '砍排修油', False),
    ('上周不良有哪些', 'finished.defects', '成品入库', False),
    ('上周成品入库不良有哪些', 'finished.defects', '成品入库', True),
])
async def test_defect_scope_planner_sees_server_descriptions(monkeypatch, analysis_cache, question, family, expected, legacy):
    from datetime import datetime, timezone
    from smartbi.services import external_production

    async def reports(_factory, start, end, **_kwargs):
        return external_production.ExternalProduction(
            datetime(2026, 11, 27, tzinfo=timezone.utc),
            [r for r in _rows() if (not start or r['report_date'] >= start) and (not end or r['report_date'] <= end)])

    monkeypatch.setattr(external_production, 'business_today', lambda: date(2026, 11, 27))
    monkeypatch.setattr(external_production, 'load_external_production', reports)
    monkeypatch.setattr(blacklake_cost, 'load', AsyncMock(return_value=(None, None)))
    monkeypatch.setattr(blacklake_cost, 'load_issues', AsyncMock(return_value=(None, None)))
    monkeypatch.setattr('smartbi.services.factory_charts.blacklake_gaps.coverage_notice', AsyncMock(return_value=''))
    seen = []

    async def provider(_slot, payload, **_kwargs):
        if legacy:
            # B130: the keyword route answers only when the decision model gives no decision.
            raise TimeoutError('fixture decision model unavailable')
        body = json.loads(payload['messages'][1]['content'])
        if isinstance(body, list):
            return {'choices': [{'message': {'content': json.dumps({'rankings': [
                {'id': item['id'], 'reason_code': item['allowed_reason_codes'][0]} for item in body]})}}]}
        if 'periodContext' in body:
            return period_decision(body, '2026-11-16', '2026-11-22', '上周')
        by_family = {item['familyId'].split('blacklake-production.')[-1]: item for item in body['catalog']}
        seen.append(by_family)
        # Replay the observed wrong selection when the catalogue loses its
        # scope descriptions; with them, return the requested structured plan.
        selected_family = family
        if family == 'process.defects' and '全部工序' not in by_family[family]['metric']:
            selected_family = 'finished.defects'
        item = by_family[selected_family]
        return {'choices': [{'message': {'content': json.dumps({'selected_ids': [item['id']], 'reason': '按工序范围选择'})}}]}

    monkeypatch.setattr('common.llm_router.call_chain', provider)
    old = conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    app = FastAPI()
    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'TEST', 1, 'factory_super_admin'
        request.state.configured_blacklake_catalogue = True
        return await call_next(request)
    app.include_router(api.router)
    try:
        async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
            data = (await client.post('/factory-analysis', json={'question': question})).json()['data']
        assert data['status'] == 'answered', data
        assert expected in data['answer']
        if not legacy:
            assert data.get('plannerMode', {}).get('mode') == 'ai', data
            assert seen and '全部工序' in seen[0]['process.defects']['metric']
            assert '仅成品入库' in seen[0]['finished.defects']['metric']
            assert all(item['analysis']['familyId'].endswith(family) for item in data['recommendations'])
        if family == 'process.defects':
            assert '523' in data['answer'] and '仅纳入成品入库工序的报工' not in data['answer']
        else:
            assert '砍排修油' not in data['answer'] and '523' not in data['answer']
    finally:
        conversation_store.set_store_for_tests(old)
