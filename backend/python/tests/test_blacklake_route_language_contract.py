"""B130-R2: Blacklake ask-data routes are chosen by the decision model, never by a keyword in one language.

Property under test: for each route class (yield, cost, defects, by process, daily trend, product
ranking, work orders) the zh / en / it versions of the same question
  1. reach the decision model's chart-selection step (no keyword route answers ahead of it),
  2. are shown the same catalogue (a zh keyword route would use a narrower one),
  3. end with the same selected tool, period and numbers.
With the model unavailable the zh keyword route is only a fallback and must still answer.
"""
from datetime import date, datetime, timezone
from decimal import Decimal
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
import pytest

from smartbi.api import financial_dashboard
from smartbi.services import external_production
from smartbi.services.factory_charts import blacklake_cost, conversation, conversation_store, cost_scope, detail_store

PATH = '/api/smartbi/financial-dashboard/factory-analysis'
FACTORY = 'LIUSHANMEN'
NOV = {'start': '2026-11-01', 'end': '2026-11-30', 'label': '2026-11'}
PROD = 'blacklake-production.'
COST = 'blacklake-cost.'

# route class -> (family the decision model picks, {locale: question})
ROUTES = {
    'yield': (None, {
        'zh-CN': '2026年11月出成率是多少？',
        'en-US': 'What was the production yield in November 2026?',
        'it-IT': 'Qual è stata la resa produttiva a novembre 2026?'}),
    'cost': (COST + 'work-order-total.total', {
        'zh-CN': '2026年11月总成本合计是多少？',
        'en-US': 'What was the total work order cost in November 2026?',
        'it-IT': 'Qual è stato il costo totale degli ordini di produzione a novembre 2026?'}),
    'defects': (PROD + 'process.defects', {
        'zh-CN': '2026年11月各工序不良数量是多少？',
        'en-US': 'How many defective units did each process record in November 2026?',
        'it-IT': 'Quante unità difettose ha registrato ogni fase a novembre 2026?'}),
    'by_process': (PROD + 'process.good', {
        'zh-CN': '2026年11月每道工序的良品量是多少？',
        'en-US': 'How much good output did every process record in November 2026?',
        'it-IT': 'Quanta produzione conforme ha registrato ogni fase a novembre 2026?'}),
    'daily_trend': (PROD + 'finished.good', {
        'zh-CN': '2026年11月成品入库每天的良品量是多少？',
        'en-US': 'What was the good quantity received into finished goods each day in November 2026?',
        'it-IT': 'Qual è stata ogni giorno la quantità conforme dei prodotti finiti registrati a novembre 2026?'}),
    'ranking': (PROD + 'finished.ranking', {
        'zh-CN': '2026年11月成品入库良品量最多的产品',
        'en-US': 'Rank the products by good finished goods in November 2026',
        'it-IT': 'Classifica i prodotti per prodotti finiti conformi a novembre 2026'}),
    'work_orders': (COST + 'work-order-output.ranking', {
        'zh-CN': '2026年11月工单按生产数量排序',
        'en-US': 'Rank the work orders by output quantity for November 2026',
        'it-IT': 'Ordina gli ordini di produzione per quantità prodotta a novembre 2026'}),
}


@pytest.fixture
async def route(monkeypatch):
    stamp = datetime.now(timezone.utc)
    production = [
        dict(report_date=date(2026, 11, day), product_code=code, product_name=label, process_name=stage,
             unit='KG', good_qty=Decimal(good), defect_qty=Decimal(defect))
        for day, code, label, stage, good, defect in [
            (17, 'A', '甲', '切配', 8, 1), (17, 'A', '甲', '成品入库', 6, 1), (18, 'B', '乙', '成品入库', 9, 0)]
    ]
    orders = [
        dict(work_order_code=code, product_code=sku, product_name=label, output_unit='KG', output_qty=Decimal(qty),
             total_cost=Decimal(cost), material_cost=Decimal(cost), cost_date=date(2026, 11, day))
        for code, sku, label, qty, cost, day in [('WO-A', 'A', '甲', 4, 20, 17), ('WO-B', 'B', '乙', 12, 30, 18)]
    ]
    overview = dict(snapshotCollectedAt=stamp, snapshotReportStart=date(2026, 11, 1),
                    snapshotReportEnd=date(2026, 11, 30), repeatedSnapshot=False, stale=False)

    async def read_production(factory_id, start, end, *, configured_source):
        return external_production.ExternalProduction(stamp, [
            row for row in production
            if (start is None or start <= row['report_date']) and (end is None or row['report_date'] <= end)])

    async def read_cost(factory_id, start, end, *, configured_source):
        return SimpleNamespace(work_orders=[
            row for row in orders if (start is None or start <= row['cost_date']) and (end is None or row['cost_date'] <= end)],
            snapshots={'project_cost': stamp}, issues=[])

    asked = []  # one entry per chart-selection call: (question, sorted catalogue families, chosen family)
    wanted = {}  # question -> family the decision model picks (None = nothing fits)

    async def decision(slot, model_request, *, content_validator=None, **kwargs):
        payload = json.loads(model_request['messages'][-1]['content'])
        question, catalog = payload['question'], payload['catalog']
        if 'periodContext' in payload:
            chosen = next(item for item in catalog if not item['id'].endswith('compare-periods'))
            body = {'selected_ids': [chosen['id']], 'periods': [NOV]}
        else:
            family = wanted[question]
            ids = [next(item['id'] for item in catalog if item['familyId'] == family)] if family else []
            asked.append((question, tuple(sorted({item['familyId'] for item in catalog})), family))
            body = {'selected_ids': ids, 'reason': 'fixture decision'}
        return {'choices': [{'message': {'content': json.dumps(body)}}]}

    monkeypatch.setattr('common.llm_router.call_chain', decision)
    monkeypatch.setattr(external_production, 'business_today', lambda: date(2026, 11, 24))
    monkeypatch.setattr(external_production, 'has_configured_blacklake', AsyncMock(return_value=True))
    monkeypatch.setattr(external_production, 'load_external_production', read_production)
    monkeypatch.setattr(external_production, 'load_external_cost', read_cost)
    monkeypatch.setattr(external_production, 'load_external_production_overview', AsyncMock(return_value=overview))
    monkeypatch.setattr(blacklake_cost, 'load_external_cost', read_cost)
    monkeypatch.setattr(cost_scope, 'resolve_cost_scope', AsyncMock(return_value=cost_scope.CostScope(cost_scope.FULL)))
    monkeypatch.setattr('smartbi.services.factory_charts.blacklake_gaps.coverage_notice', AsyncMock(return_value=''))
    monkeypatch.setattr(conversation_store, '_STORE', conversation_store.MemoryConversationStore())

    async def register_detail(candidates, *_args):
        return candidates

    monkeypatch.setattr(detail_store, 'register_shared', register_detail)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id = FACTORY
        request.state.user_id = 42
        request.state.role = 'factory_super_admin'
        return await call_next(request)

    app.include_router(financial_dashboard.router, prefix='/api/smartbi/financial-dashboard')
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        yield client, asked, wanted, monkeypatch


async def _ask(client, question, locale):
    conversation.clear_contexts()
    response = await client.post(PATH, headers={'Accept-Language': locale}, json={
        'question': question, 'source': 'business', 'year': 2026, 'period_type': 'all'})
    assert response.status_code == 200, response.text
    return response.json()['data']


@pytest.mark.asyncio
@pytest.mark.parametrize('name', list(ROUTES))
async def test_route_class_picks_the_same_tool_in_every_language(route, name):
    client, asked, wanted, _ = route
    family, questions = ROUTES[name]
    data = {}
    for locale, question in questions.items():
        wanted[question] = family
        data[locale] = await _ask(client, question, locale)

    # 1. The model was consulted for every language: no keyword route answered ahead of it.
    assert [item[0] for item in asked] == list(questions.values()), asked
    # 2. Every language saw the same catalogue (a narrower, keyword-chosen catalogue would differ).
    assert len({item[1] for item in asked}) == 1, asked
    # 3. Same tool, period and numbers.
    for locale, item in data.items():
        assert 'plannerMode' in item, (locale, item['status'], item['answer'])
        assert item['plannerMode']['mode'] == ('ai' if family else 'unavailable'), (locale, item['plannerMode'])
        assert (item['period']['startDate'], item['period']['endDate']) == ('2026-11-01', '2026-11-30'), locale
    assert len({tuple(chart['id'].split('@')[0].split(':')[0] for chart in item['recommendations']) for item in data.values()}) == 1
    assert len({item['status'] for item in data.values()}) == 1
    assert len({tuple((fact['value'], fact['unit']) for fact in item['facts']) for item in data.values()}) == 1
    if family:
        assert {chart['id'].split('@')[0].split(':')[0] for chart in data['en-US']['recommendations']} == {family}
        assert data['en-US']['facts'], 'the picked tool must produce numbers'


@pytest.mark.asyncio
@pytest.mark.parametrize('name', list(ROUTES))
async def test_zh_keyword_route_still_answers_when_the_model_is_unavailable(route, name):
    client, asked, wanted, patch = route
    patch.setattr('common.llm_router.call_chain', AsyncMock(side_effect=TimeoutError('decision model unavailable')))
    question = ROUTES[name][1]['zh-CN']
    data = await _ask(client, question, 'zh-CN')
    assert data['plannerMode']['mode'] != 'ai', data['plannerMode']
    assert data['answer'] and data['status'] in {'answered', 'unavailable', 'clarification'}, data
    if name in {'defects', 'by_process', 'daily_trend', 'ranking'}:
        assert data['status'] == 'answered', data['answer']  # cost / work orders need the model to read the catalogue
    assert asked == []
