"""B673 product × month sales regressions through the factory-analysis route (stub planner)."""
import json

import pandas as pd
import pytest
from httpx import ASGITransport, AsyncClient

from common import llm_router
from . import operational_sources
from .engine import Dataset
from .test_detail_api import app_for
from .test_native_relative_period import clean_details, harness  # noqa: F401

QUANTITY = 'sales.product-quantity-trend'
AMOUNT = 'sales.product-amount-trend'
LINES = {
    'F006': [
        ('2026-09-03', 'P1', '酱牛肉', 'kg', 10, 100.0), ('2026-09-20', 'P1', '酱牛肉', 'kg', 5, 55.0),
        ('2026-11-02', 'P1', '酱牛肉', 'kg', 4, 40.0), ('2026-09-05', 'P2', '卤鸡爪', 'kg', 60, 300.0),
        ('2026-10-08', 'P2', '卤鸡爪', 'kg', 20, 110.0), ('2026-10-09', 'P3', '礼盒', '盒', 7, 700.0),
    ],
    'F001': [('2026-09-03', 'X1', '他厂产品', 'kg', 999, 9999.0), ('2026-10-03', 'X1', '他厂产品', 'kg', 1, 1.0)],
}


@pytest.fixture
def sales_lines(monkeypatch, harness):
    state = {'calls': [], 'rows': {factory: list(rows) for factory, rows in LINES.items()}, 'leak_amount': False}

    async def load(factory, _request, can_price):
        state['calls'].append((factory, can_price))
        rows = [{'日期': day, '订单ID': f'{factory}-O{i}', '订单行ID': f'{factory}-L{i}', '产品ID': pid, '产品': name,
                 '单位': unit, '数量': qty, '订单行小计': amount, '订单总额': amount}
                for i, (day, pid, name, unit, qty, amount) in enumerate(state['rows'][factory])]
        frame = pd.DataFrame(rows)
        if not can_price and not state['leak_amount']:
            frame = frame.drop(columns=['订单行小计', '订单总额'])
        return [Dataset(frame, 'sales-sku · 销售订单行 · 逐单对账', currency='CNY' if can_price else '')], [], []

    monkeypatch.setattr(operational_sources, 'load', load)
    return state


def planner(monkeypatch, family):
    seen = []

    async def call(_slot, payload, **_kwargs):
        body = json.loads(payload['messages'][1]['content'])
        if isinstance(body, list):
            decision = {'rankings': [{'id': item['id'], 'reason_code': item['allowed_reason_codes'][0]}
                                     for item in body]}
        else:
            seen.append({item['familyId'] for item in body['catalog']})
            chosen = [item['id'] for item in body['catalog'] if item['familyId'].endswith(family)]
            decision = {'selected_ids': chosen} if chosen else {'selected_ids': [], 'unsupported': 'metric'}
        return {'choices': [{'message': {'content': json.dumps(decision)}}]}

    monkeypatch.setattr(llm_router, 'call_chain', call)
    return seen


async def ask(question, *, factory='F006', role='factory_super_admin'):
    async with AsyncClient(transport=ASGITransport(app=app_for(factory=factory, role=role)),
                           base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={
            'question': question, 'source': 'business', 'year': 2026, 'periodType': 'all'})
    assert response.status_code == 200, response.text
    return response.json()['data']


def series_of(chart):
    option = chart['chart']['echartsOption']
    return option['xAxis']['data'], {line['name']: line['data'] for line in option['series']}


async def test_monthly_sales_quantity_by_product(sales_lines, monkeypatch):
    planner(monkeypatch, QUANTITY)
    result = await ask('各产品的月度销售量变化')
    assert result['status'] == 'answered' and result['analysisSubject'] is None
    charts = {chart['analysis']['sourceQuantityUnit']: chart for chart in result['recommendations']}
    assert charts.keys() == {'kg', '盒'}
    assert {chart['chart']['chartType'] for chart in charts.values()} == {'line'}
    assert all(chart['analysis']['familyId'].endswith(QUANTITY) for chart in charts.values())
    months, lines = series_of(charts['kg'])
    assert months == ['2026-09', '2026-10', '2026-11']
    # A product month without an order line stays empty; it is not a zero sale.
    assert lines == {'卤鸡爪': [60, 20, None], '酱牛肉': [15, None, 4]}
    assert series_of(charts['盒']) == (['2026-10'], {'礼盒': [7]})
    assert any('订单行口径' in note and '不是发货出库量' in note
               for note in charts['kg']['findings']['limitations'])


async def test_monthly_sales_amount_by_product(sales_lines, monkeypatch):
    planner(monkeypatch, AMOUNT)
    result = await ask('各产品的月度销售金额变化')
    assert result['status'] == 'answered'
    (chart,) = result['recommendations']
    assert chart['chart']['chartType'] == 'line' and chart['unit'] == '元'
    months, lines = series_of(chart)
    assert months == ['2026-09', '2026-10', '2026-11']
    assert lines == {'卤鸡爪': [300, 110, None], '礼盒': [None, 700, None], '酱牛肉': [155, None, 40]}


@pytest.mark.parametrize('leak_amount', [False, True])
async def test_no_price_role_gets_quantity_but_no_amount(sales_lines, monkeypatch, leak_amount):
    sales_lines['leak_amount'] = leak_amount
    seen = planner(monkeypatch, AMOUNT)
    result = await ask('各产品的月度销售金额变化', role='viewer')
    assert ('F006', False) in sales_lines['calls']
    assert seen and not any(family.endswith(AMOUNT) for family in seen[0])
    assert any(family.endswith(QUANTITY) for family in seen[0])
    assert result['status'] == 'unavailable'
    assert not (result['recommendations'] or result['facts'])
    assert '元' not in json.dumps(result, ensure_ascii=False)


async def test_other_factory_rows_never_reach_the_answer(sales_lines, monkeypatch):
    planner(monkeypatch, QUANTITY)
    result = await ask('各产品的月度销售量变化', factory='F001')
    assert {factory for factory, _ in sales_lines['calls']} == {'F001'}
    (chart,) = result['recommendations']
    assert series_of(chart) == (['2026-09', '2026-10'], {'他厂产品': [999, 1]})
    text = json.dumps(result, ensure_ascii=False)
    assert '酱牛肉' not in text and '卤鸡爪' not in text


@pytest.mark.parametrize(('family', 'column', 'question'), [
    (QUANTITY, 4, '各产品的月度销售量变化'), (AMOUNT, 5, '各产品的月度销售金额变化'),
])
async def test_missing_operand_is_not_calculable(sales_lines, monkeypatch, family, column, question):
    row = list(sales_lines['rows']['F006'][1])
    row[column] = None
    sales_lines['rows']['F006'][1] = tuple(row)
    seen = planner(monkeypatch, family)
    result = await ask(question)
    assert seen and not any(name.endswith(family) for name in seen[0])
    assert result['status'] == 'unavailable'
    assert not (result['recommendations'] or result['facts'])
