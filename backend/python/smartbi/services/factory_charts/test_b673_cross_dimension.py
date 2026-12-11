"""B673 product × month sales regressions through the factory-analysis route (stub planner).

Rows have the SALES_SKU_SQL shape and pass through the production
``sales_sku_frame`` (real ``reconcile_sales_rows``); only the query is stubbed.
"""
import json
import time
from decimal import Decimal

import pytest
from httpx import ASGITransport, AsyncClient

from common import llm_router
from . import operational_sources
from .engine import Dataset
from .test_detail_api import app_for
from .test_native_relative_period import clean_details, harness  # noqa: F401

QUANTITY = 'sales.product-quantity-trend'
AMOUNT = 'sales.product-amount-trend'
PRICE_COLUMNS = ('单价', '折扣率', '报价含税单价', '订单总额')
# day, product id, name, unit, quantity, unit price, saved order total (one line per order)
LINES = {
    'F006': [
        ('2026-09-03', 'P1', '酱牛肉', 'kg', 10, '10.37', '103.70'),
        ('2026-09-20', 'P1', '酱牛肉', 'kg', 5, '11', '55.00'),
        ('2026-09-05', 'P2', '卤鸡爪', 'kg', 60, '5', '300.00'),
        ('2026-10-08', 'P2', '卤鸡爪', 'kg', 20, '5.5', '110.00'),
        ('2026-10-09', 'P3', '礼盒', '盒', 7, '123.45', '864.15'),
        # Two cent-level amounts whose float sum is 0.30000000000000004.
        ('2026-11-05', 'P2', '卤鸡爪', 'kg', 1, '0.1', '0.10'),
        ('2026-11-06', 'P2', '卤鸡爪', 'kg', 1, '0.2', '0.20'),
        # Line sum 30.00 against a saved total of 30.02: the order does not reconcile.
        ('2026-10-20', 'P1', '酱牛肉', 'kg', 3, '10', '30.02'),
    ],
    'F001': [('2026-09-03', 'X1', '他厂产品', 'kg', 999, '1', '999.00'),
             ('2026-10-03', 'X1', '他厂产品', 'kg', 1, '1', '1.00')],
}
KG_QUANTITY = {'卤鸡爪': [60, 20, 2], '酱牛肉': [15, 3, None]}
AMOUNT_TEXT = ('864.15', '123.45', '103.7', '10.37', '158.7')


@pytest.fixture
def sales_lines(monkeypatch, harness):
    state = {'calls': [], 'rows': {factory: list(rows) for factory, rows in LINES.items()}, 'leak_price': False,
             'inject_subtotal': False}

    async def load(factory, _request, can_price):
        state['calls'].append((factory, can_price))
        rows = [{'订单行ID': f'{factory}-L{i}', '订单ID': f'{factory}-O{i}', '日期': day, '产品ID': pid, '产品': name,
                 '单位': unit, '数量': None if qty is None else Decimal(str(qty)), '单价': Decimal(price),
                 '折扣率': Decimal(0), '报价含税单价': Decimal(price), '订单总额': Decimal(total)}
                for i, (day, pid, name, unit, qty, price, total) in enumerate(state['rows'][factory])]
        if not can_price and not state['leak_price']:
            # SALES_SKU_NO_PRICE_SQL never selects these columns.
            rows = [{key: value for key, value in row.items() if key not in PRICE_COLUMNS} for row in rows]
        frame, lines, gaps, currency = operational_sources.sales_sku_frame(rows, can_price)
        if not can_price and state['inject_subtotal']:
            # Not producible by the loader: proves the builder's own price gate.
            frame['订单行小计'] = [Decimal(row[6]) for row in state['rows'][factory]]
            currency = 'CNY'
        return [Dataset(frame, 'sales-sku · 销售订单行 · 逐单对账', currency=currency,
                        quantity_lines=lines)], [], gaps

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


def quantity_charts(result):
    assert result['status'] == 'answered' and result['analysisSubject'] is None
    charts = {chart['analysis']['sourceQuantityUnit']: chart for chart in result['recommendations']}
    assert charts.keys() == {'kg', '盒'}
    assert {chart['chart']['chartType'] for chart in charts.values()} == {'line'}
    assert all(chart['analysis']['familyId'].endswith(QUANTITY) for chart in charts.values())
    return charts


async def test_monthly_sales_quantity_counts_every_order_line(sales_lines, monkeypatch):
    planner(monkeypatch, QUANTITY)
    charts = quantity_charts(await ask('各产品的月度销售量变化'))
    assert ('F006', True) in sales_lines['calls']
    # October 酱牛肉 is the order that fails amount reconciliation: its quantity still counts.
    # A product month without an order line stays empty; it is not a zero sale.
    assert series_of(charts['kg']) == (['2026-09', '2026-10', '2026-11'], KG_QUANTITY)
    assert series_of(charts['盒']) == (['2026-10'], {'礼盒': [7]})
    note = ''.join(charts['kg']['findings']['limitations'])
    assert '订单行口径' in note and '不是发货出库量' in note and '含全部有效订单行' in note


async def test_monthly_sales_amount_uses_reconciled_orders_in_cents(sales_lines, monkeypatch):
    planner(monkeypatch, AMOUNT)
    result = await ask('各产品的月度销售金额变化')
    assert result['status'] == 'answered'
    (chart,) = result['recommendations']
    assert chart['chart']['chartType'] == 'line' and chart['unit'] == '元'
    months, lines = series_of(chart)
    assert months == ['2026-09', '2026-10', '2026-11']
    # The unreconciled October 酱牛肉 order contributes no amount; 0.1 + 0.2 is shown as 0.3.
    assert lines == {'卤鸡爪': [300, 110, 0.3], '礼盒': [None, 864.15, None], '酱牛肉': [158.7, None, None]}
    assert {row['label']: row['value'] for row in chart['tableData']} == {
        '2026-09 · 卤鸡爪': 300, '2026-09 · 酱牛肉': 158.7, '2026-10 · 卤鸡爪': 110,
        '2026-10 · 礼盒': 864.15, '2026-11 · 卤鸡爪': 0.3}
    assert '仅含已逐单对账的订单' in ''.join(chart['findings']['limitations'])


@pytest.mark.parametrize('leak_price', [False, True])
async def test_no_price_role_gets_the_same_quantities_and_no_amount(sales_lines, monkeypatch, leak_price):
    sales_lines['leak_price'] = leak_price
    seen = planner(monkeypatch, QUANTITY)
    result = await ask('各产品的月度销售量变化', role='viewer')
    assert ('F006', False) in sales_lines['calls']
    assert seen and not any(family.endswith(AMOUNT) for family in seen[0])
    charts = quantity_charts(result)
    assert series_of(charts['kg']) == (['2026-09', '2026-10', '2026-11'], KG_QUANTITY)
    text = json.dumps(result, ensure_ascii=False)
    assert '元' not in text and not [value for value in AMOUNT_TEXT if value in text]


@pytest.mark.parametrize(('leak_price', 'inject_subtotal'), [(False, False), (True, False), (True, True)])
async def test_no_price_role_cannot_get_the_amount_chart(sales_lines, monkeypatch, leak_price, inject_subtotal):
    sales_lines['leak_price'] = leak_price
    sales_lines['inject_subtotal'] = inject_subtotal
    planner(monkeypatch, AMOUNT)
    result = await ask('各产品的月度销售金额变化', role='viewer')
    assert result['status'] == 'unavailable'
    assert not (result['recommendations'] or result['facts'])
    text = json.dumps(result, ensure_ascii=False)
    assert '元' not in text and not [value for value in AMOUNT_TEXT if value in text]


async def test_other_factory_rows_never_reach_the_answer(sales_lines, monkeypatch):
    planner(monkeypatch, QUANTITY)
    result = await ask('各产品的月度销售量变化', factory='F001')
    assert {factory for factory, _ in sales_lines['calls']} == {'F001'}
    (chart,) = result['recommendations']
    assert series_of(chart) == (['2026-09', '2026-10'], {'他厂产品': [999, 1]})
    text = json.dumps(result, ensure_ascii=False)
    assert '酱牛肉' not in text and '卤鸡爪' not in text


@pytest.mark.parametrize('role', ['factory_super_admin', 'viewer'])
async def test_line_without_quantity_makes_quantity_not_calculable(sales_lines, monkeypatch, role):
    row = list(sales_lines['rows']['F006'][1])
    row[4] = None
    sales_lines['rows']['F006'][1] = tuple(row)
    seen = planner(monkeypatch, QUANTITY)
    result = await ask('各产品的月度销售量变化', role=role)
    assert seen and not any(name.endswith(QUANTITY) for name in seen[0])
    assert result['status'] == 'unavailable'
    assert not (result['recommendations'] or result['facts'])


async def test_all_orders_unreconciled_still_answers_quantity_and_names_the_amount_gap(sales_lines, monkeypatch):
    sales_lines['rows']['F006'] = [(day, pid, name, unit, qty, price, '999999.99')
                                   for day, pid, name, unit, qty, price, _ in LINES['F006']]
    seen = planner(monkeypatch, QUANTITY)
    result = await ask('各产品的月度销售量变化')
    assert seen and not any(family.endswith(AMOUNT) for family in seen[0])
    assert series_of(quantity_charts(result)['kg']) == (['2026-09', '2026-10', '2026-11'], KG_QUANTITY)
    assert '所选期间没有来源记录' not in json.dumps(result, ensure_ascii=False)


def test_quantity_lines_stay_off_frame_attrs_and_filters_stay_fast():
    rows = [{'订单行ID': f'L{i}', '订单ID': f'O{i}', '日期': '2026-09-03', '产品ID': f'P{i % 7}', '产品': '酱牛肉',
             '单位': 'kg', '数量': Decimal(1), '单价': Decimal(2), '折扣率': Decimal(0), '报价含税单价': Decimal(2),
             '订单总额': Decimal('2.00')} for i in range(10000)]
    frame, lines, gaps, _currency = operational_sources.sales_sku_frame(rows, True)
    assert len(frame) == len(lines) == 10000 and not gaps
    # pandas deep-copies attrs on every operation; rows there cost ~330 ms per filter.
    assert frame.attrs == {} and lines.attrs == {}
    mask = frame['产品ID'] == 'P3'
    started = time.perf_counter()
    for _ in range(20):
        frame[mask]
    assert time.perf_counter() - started < 1.0


# Monday 2026-11-23 is "today" in the harness, so 上周 is 2026-11-16 .. 2026-11-22.
WINDOW_LINES = [
    ('2026-11-05', 'P1', '酱牛肉', 'kg', 100, '10', '1000.00'),  # same month, outside the window
    ('2026-11-17', 'P1', '酱牛肉', 'kg', 4, '10', '40.00'),
    ('2026-11-20', 'P1', '酱牛肉', 'kg', 2, '10', '20.00'),
    ('2026-11-18', 'P2', '卤鸡爪', 'kg', 6, '5', '30.02'),  # in the window, does not reconcile
]


@pytest.mark.parametrize('role', ['factory_super_admin', 'viewer'])
async def test_day_window_quantities_match_across_price_tiers(sales_lines, monkeypatch, role):
    sales_lines['rows']['F006'] = list(WINDOW_LINES)
    planner(monkeypatch, QUANTITY)
    result = await ask('上周各产品的销售量变化', role=role)
    assert (result['period']['startDate'], result['period']['endDate']) == ('2026-11-16', '2026-11-22')
    assert result['status'] == 'answered'
    (chart,) = result['recommendations']
    assert chart['analysis']['familyId'].endswith(QUANTITY)
    assert series_of(chart) == (['2026-11'], {'卤鸡爪': [6], '酱牛肉': [6]})


@pytest.mark.parametrize('role', ['factory_super_admin', 'viewer'])
async def test_day_window_with_only_unreconciled_orders_shows_no_whole_month_quantity(sales_lines, monkeypatch, role):
    sales_lines['rows']['F006'] = [WINDOW_LINES[0], WINDOW_LINES[3]]
    planner(monkeypatch, QUANTITY)
    result = await ask('上周各产品的销售量变化', role=role)
    assert (result['period']['startDate'], result['period']['endDate']) == ('2026-11-16', '2026-11-22')
    # The subject catalogue may still list the product; no chart or fact may carry its month total.
    shown = json.dumps([result['recommendations'], result['facts']], ensure_ascii=False)
    assert '酱牛肉' not in shown and '100' not in shown
    assert [series_of(chart) for chart in result['recommendations']] == [(['2026-11'], {'卤鸡爪': [6]})]


# XDIM-R5-1212: 「各产品/每个产品」 is the grouping axis, never a product name.
@pytest.mark.parametrize('question', ['2026年各产品每月销量趋势', '2026年每个产品每月销量趋势'])
async def test_full_year_each_product_monthly_quantity_is_grouping_not_a_product_name(sales_lines, monkeypatch, question):
    planner(monkeypatch, QUANTITY)
    result = await ask(question)
    assert result['status'] == 'answered', result['answer']
    assert '不在当前工厂授权数据目录' not in json.dumps(result, ensure_ascii=False)
    quantity_charts(result)


async def test_full_year_each_product_monthly_amount_picks_the_amount_trend(sales_lines, monkeypatch):
    planner(monkeypatch, AMOUNT)
    result = await ask('2026年各产品每月销售金额趋势')
    assert result['status'] == 'answered', result['answer']
    (chart,) = result['recommendations']
    assert chart['analysis']['familyId'].endswith(AMOUNT)


async def test_full_year_amount_for_viewer_states_permission_not_missing_product(sales_lines, monkeypatch):
    planner(monkeypatch, AMOUNT)
    result = await ask('2026年各产品每月销售金额趋势', role='viewer')
    assert result['status'] == 'unavailable' and not result['recommendations']
    assert '不在当前工厂授权数据目录' not in json.dumps(result, ensure_ascii=False)
    assert '权限' in result['answer'], result['answer']


async def test_unsupported_metric_names_the_permission_only_when_amount_charts_were_withheld(sales_lines, monkeypatch):
    # Planner refuses; the viewer still has withheld amount charts, so only the data-based gap decides the wording.
    planner(monkeypatch, 'no-such-family')
    result = await ask('2026年各产品每月销量趋势', role='viewer')
    assert result['status'] == 'unavailable' and '权限' in result['answer']
    # A priced role has nothing withheld, so the same refusal keeps the generic wording.
    result = await ask('2026年各产品每月销量趋势')
    assert result['status'] == 'unavailable' and '权限' not in result['answer'], result['answer']


async def test_unknown_named_product_still_gets_the_honest_not_in_catalogue(sales_lines, monkeypatch):
    planner(monkeypatch, QUANTITY)
    result = await ask('2026年产品蓝莓果酱每月销量趋势')
    assert result['status'] == 'clarification' and '不在当前工厂授权数据目录' in result['answer']


async def test_existing_named_product_still_narrows_to_that_product(sales_lines, monkeypatch):
    planner(monkeypatch, QUANTITY)
    result = await ask('2026年酱牛肉每月销量趋势')
    # The cross-product trend is built only without a subject, so a narrowed question is unavailable, not a clarification.
    assert result['status'] != 'clarification', result['answer']
    assert result['analysisSubject'] is not None
