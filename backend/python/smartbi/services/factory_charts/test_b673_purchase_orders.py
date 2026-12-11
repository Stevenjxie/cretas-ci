"""B673 procurement rows 14-20 on the purchase-order basis, through POST /factory-analysis.

Deterministic planner stubs only; no production model is called.  The order
rows come from a stubbed tenant read whose factory/params are recorded, and the
SQL itself is exercised against real PostgreSQL in
``test_b673_purchase_orders_postgres.py``.
"""
import json
from datetime import date

import pytest
from httpx import ASGITransport, AsyncClient

from client_requirement import completeness_calculator
from smartbi.services import insight_price_visibility
from . import purchase_order_sources
from .test_b673_factory_analysis import business_rows, provider  # noqa: F401
from .test_detail_api import app_for
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401

PRICE_COLUMNS = {'价格单位', '计价数量', '订单单价', '订单金额'}


def order_row(day, order, line, material, supplier, quantity, received, price=None):
    row = {'日期': date.fromisoformat(day), '订单ID': order, '订单号': order, '订单行ID': line,
           '物料ID': 'M-' + material, '原料': material, '供应商ID': 'S-' + supplier, '供应商': supplier,
           '单位': 'kg', '订购数量': quantity, '实收数量': received, '收货单位不一致行数': 0}
    if price is not None:
        row.update({'价格单位': 'kg', '计价数量': quantity, '订单单价': price, '订单金额': quantity * price})
    return row


ROWS = [
    ('2026-09-03', 'PO-1', 1, '盐', '供应商甲', 100, 100, 2),
    ('2026-09-03', 'PO-1', 2, '糖', '供应商甲', 50, 20, 4),
    ('2026-10-05', 'PO-2', 3, '盐', '供应商乙', 100, 0, 3),
]


@pytest.fixture
def orders(business_rows, monkeypatch):  # noqa: F811
    state = {'reads': [], 'permission': [], 'price': [], 'allowed': True, 'can_price': True}

    async def read_rows(factory, sql, params):
        state['reads'].append((factory, sql, params))
        priced = sql is purchase_order_sources.PRICED_SQL
        return [order_row(*row[:7], row[7] if priced else None) for row in ROWS]

    async def permission(factory, user, codes):
        state['permission'].append((factory, user, codes))
        return state['allowed']

    async def price(_request, spec):
        state['price'].append(spec)
        return state['can_price']

    monkeypatch.setattr(purchase_order_sources, '_read_rows', read_rows)
    monkeypatch.setattr(completeness_calculator, '_java_user_has_any_permission', permission)
    monkeypatch.setattr(insight_price_visibility, 'can_view_insight_prices_for_spec', price)
    return state


def order_plan(families):
    """Stub planner: pick the named order-basis families, or refuse like the prompt says."""
    def choose(catalog):
        chosen = [item['id'] for item in catalog
                  if item['sourceKey'] == 'purchase-order'
                  and item['familyId'].split('.', 1)[1] in families]
        if not chosen:
            return {'selected_ids': [], 'unsupported': 'purchase_order'}
        return {'selected_ids': chosen, 'purchaseBasis': 'purchase_order'}
    return choose


def by_family(result):
    return {chart['analysis']['familyId'].split('.', 1)[1]: chart for chart in result['recommendations']}


CASES = [
    ('各类原料的采购量', ['order.material-quantity'], 'bar_horizontal'),
    ('各类原料的采购金额', ['order.material-amount'], 'bar_horizontal'),
    ('各类原料采购金额占总采购金额的比例', ['order.material-amount-share'], 'donut'),
    ('各类原料的月度采购量/采购金额', ['order.material-monthly-quantity', 'order.material-monthly-amount'], 'line'),
    ('各类原料的月平均采购单价', ['order.material-monthly-price'], 'line'),
    ('同一种原料在不同供应商之间的采购单价差异', ['order.material-supplier-price'], 'scatter'),
    ('各采购订单的订购数量与实际到货数量', ['order.line-fulfillment'], 'bar_horizontal'),
]


@pytest.mark.parametrize(('question', 'families', 'chart_type'), CASES)
async def test_order_basis_answers(orders, monkeypatch, question, families, chart_type):
    calls = provider(monkeypatch, order_plan(families))
    result = await ask(question, source='business')
    assert calls and calls[0]['purchaseBasisRequired'] is True
    assert result['status'] == 'answered', result['answer']
    charts = by_family(result)
    assert sorted(charts) == sorted(families)
    assert {chart['chart']['chartType'] for chart in charts.values()} == {chart_type}
    assert all(chart['source'].startswith('purchase-order ·') for chart in charts.values())
    # Tenant read: the authenticated factory only, priced SQL only after the PURCHASE policy allowed it.
    assert orders['permission'] == [('F006', 1309, ['procurement:read', 'procurement:read_write'])]
    assert orders['price'] and set(orders['price']) == {'PURCHASE'}
    assert orders['reads'] and {(r[0], r[2][0]) for r in orders['reads']} == {('F006', 'F006')}
    assert {r[1] for r in orders['reads']} == {purchase_order_sources.PRICED_SQL}
    table = {family: {row['label']: row['value'] for row in chart['tableData']} for family, chart in charts.items()}
    option = {family: chart['chart']['echartsOption'] for family, chart in charts.items()}
    if 'order.material-quantity' in charts:
        assert table['order.material-quantity'] == {'盐': 200, '糖': 50}
    if 'order.material-amount' in charts:
        assert table['order.material-amount'] == {'盐': 500, '糖': 200}
        assert charts['order.material-amount']['unit'] == '元'
    if 'order.material-amount-share' in charts:
        assert table['order.material-amount-share'] == {'盐': 71.43, '糖': 28.57}
    if 'order.material-monthly-quantity' in charts:
        assert option['order.material-monthly-quantity']['xAxis']['data'] == ['2026-09', '2026-10']
        assert {s['name']: s['data'] for s in option['order.material-monthly-quantity']['series']} == {
            '盐': [100, 100], '糖': [50, None]}
        assert {s['name']: s['data'] for s in option['order.material-monthly-amount']['series']} == {
            '盐': [200, 300], '糖': [200, None]}
    if 'order.material-monthly-price' in charts:
        assert charts['order.material-monthly-price']['unit'] == '元/kg'
        assert {s['name']: s['data'] for s in option['order.material-monthly-price']['series']} == {
            '盐': [2.0, 3.0], '糖': [4.0, None]}
    if 'order.material-supplier-price' in charts:
        assert table['order.material-supplier-price'] == {'盐 · 供应商甲': 2.0, '盐 · 供应商乙': 3.0, '糖 · 供应商甲': 4.0}
        assert option['order.material-supplier-price']['xAxis']['data'] == ['盐', '糖']
        assert {s['name']: s['data'] for s in option['order.material-supplier-price']['series']} == {
            '供应商甲': [2.0, 4.0], '供应商乙': [3.0, None]}
    if 'order.line-fulfillment' in charts:
        rows = charts['order.line-fulfillment']['tableData']
        assert [(r['label'], r['ordered'], r['received'], r['completionRate']) for r in rows] == [
            ('PO-1 · 盐', 100, 100, 100.0), ('PO-1 · 糖', 50, 20, 40.0), ('PO-2 · 盐', 100, 0, 0.0)]
        assert [s['name'] for s in option['order.line-fulfillment']['series']] == ['订购数量', '实收数量']


@pytest.mark.parametrize(('question', 'families', 'chart_type'), CASES)
async def test_no_purchase_price_permission_shows_quantities_only(orders, monkeypatch, question, families, chart_type):
    orders['can_price'] = False
    seen = []

    def choose(catalog):
        seen.extend(item for item in catalog if item['sourceKey'] == 'purchase-order')
        return order_plan(families)(catalog)

    provider(monkeypatch, choose)
    result = await ask(question, source='business')
    assert {r[1] for r in orders['reads']} == {purchase_order_sources.QUANTITY_SQL}
    assert PRICE_COLUMNS.isdisjoint(purchase_order_sources.QUANTITY_SQL.split('FROM')[0].replace('"', ' ').split())
    offered = {item['familyId'].split('.', 1)[1] for item in seen}
    assert offered == {'order.material-quantity', 'order.material-monthly-quantity', 'order.line-fulfillment'}
    assert all(item['unit'] == 'kg' for item in seen)
    order_items = [item for key in ('catalog', 'recommendations') for item in result.get(key) or []
                   if str(item.get('sourceKey') or item.get('source') or '').startswith('purchase-order')]
    body = json.dumps(order_items, ensure_ascii=False)
    assert '元' not in body and '单价' not in body and '订单金额' not in body
    assert all(fact.get('unit') != '元' for fact in result['facts'])
    if set(families) & offered:
        # Quantity part answered (e.g. monthly quantity of "月度采购量/采购金额"); no money part.
        assert result['status'] == 'answered'
        assert sorted(by_family(result)) == sorted(set(families) & offered)
        assert all(chart['unit'] == 'kg' for chart in result['recommendations'])
    else:
        assert result['status'] == 'unavailable'
        assert result['answer'] == '当前问数暂不支持按采购订单口径查询此指标。'
        assert not (result['recommendations'] or result['facts'])


async def test_without_procurement_permission_orders_are_not_read(orders, monkeypatch):
    orders['allowed'] = False
    seen = []

    def choose(catalog):
        seen.extend(item['sourceKey'] for item in catalog)
        return order_plan(['order.material-quantity'])(catalog)

    provider(monkeypatch, choose)
    async with AsyncClient(transport=ASGITransport(app=app_for(user=1552, role='production_manager')),
                           base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={'question': '各类原料的采购量', 'source': 'business'})
    result = response.json()['data']
    assert 'purchase-order' not in seen
    assert orders['reads'] == [] and orders['price'] == []
    # One Java check, reused by the refusal path.
    assert orders['permission'] == [('F006', 1552, ['procurement:read', 'procurement:read_write'])]
    assert result['status'] == 'unavailable'
    assert result['answer'] == '当前账号没有按采购订单口径查询的权限。'
    assert not (result['selectedIds'] or result['recommendations'] or result['facts'])


@pytest.mark.parametrize('envelope', ['no_basis', 'receipts_as_orders'])
async def test_planner_must_pair_order_basis_with_order_lines(orders, monkeypatch, envelope):
    def choose(catalog):
        order = next(item['id'] for item in catalog if item['sourceKey'] == 'purchase-order')
        receipt = next(item['id'] for item in catalog if item['sourceKey'] == 'purchase')
        if envelope == 'no_basis':
            return {'selected_ids': [order]}
        return {'selected_ids': [receipt], 'purchaseBasis': 'purchase_order'}

    provider(monkeypatch, choose)
    result = await ask('各类原料的采购量', source='business')
    assert result['status'] == 'unavailable'
    assert result['answer'] == '当前问数暂不支持按采购订单口径查询此指标。'
    assert not (result['recommendations'] or result['facts'])


async def test_receipt_question_does_not_read_orders(orders, monkeypatch):
    provider(monkeypatch, lambda catalog: {'selected_ids': [
        next(item['id'] for item in catalog if item['familyId'] == 'purchase.quantity')]})
    result = await ask('采购入库数量趋势', source='business')
    assert result['status'] == 'answered'
    assert orders['permission'] == [] and orders['reads'] == []
