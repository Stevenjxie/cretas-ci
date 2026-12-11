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
from common.smartbi_analysis_cache import AnalysisScope
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from . import native_period

PURCHASE_ORDER_PRICE_COLUMNS = {'价格单位', '计价数量', '订单单价', '订单金额'}
# Raw purchase_order_items money columns: none may appear in the no-price SQL text.
PRICE_SQL_NAMES = ('unit_price', 'untaxed_amount_snapshot', 'price_unit', 'quantity_to_price_factor')


def order_row(day, order, line, material, supplier, quantity, received, price=None, unlinked=0):
    row = {'日期': date.fromisoformat(day), '订单ID': order, '订单号': order, '订单行ID': line,
           '物料ID': 'M-' + material, '原料': material, '供应商ID': 'S-' + supplier, '供应商': supplier,
           '单位': 'kg', '订购数量': quantity, '实收数量': received, '收货单位不一致行数': 0,
           '未关联订单行收货行数': unlinked}
    if price is not None:
        row.update({'价格单位': 'kg', '计价数量': quantity, '订单单价': price, '订单金额': quantity * price})
    return row


PURCHASE_ORDER_ROWS = [
    ('2026-09-03', 'PO-1', 1, '盐', '供应商甲', 100, 100, 2),
    ('2026-09-03', 'PO-1', 2, '糖', '供应商甲', 50, 20, 4),
    ('2026-10-05', 'PO-2', 3, '盐', '供应商乙', 100, 0, 3),
]


@pytest.fixture
def orders(business_rows, monkeypatch):  # noqa: F811
    state = {'reads': [], 'permission': [], 'price': [], 'allowed': True, 'can_price': True, 'rows': list(PURCHASE_ORDER_ROWS)}

    async def read_rows(factory, sql, params):
        state['reads'].append((factory, sql, params))
        priced = sql is purchase_order_sources.PRICED_SQL
        return [order_row(*row[:7], row[7] if priced else None, *row[8:]) for row in state['rows']]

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
    assert PURCHASE_ORDER_PRICE_COLUMNS.isdisjoint(purchase_order_sources.QUANTITY_SQL.split('FROM')[0].replace('"', ' ').split())
    assert not [name for name in PRICE_SQL_NAMES if name in purchase_order_sources.QUANTITY_SQL]
    # Positive control: the priced SQL really carries those names.
    assert all(name in purchase_order_sources.PRICED_SQL for name in PRICE_SQL_NAMES)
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


async def test_unverifiable_permission_reads_nothing_and_says_so(orders, monkeypatch):
    from fastapi import HTTPException

    async def unreachable(factory, user, codes):
        orders['permission'].append((factory, user, codes))
        raise HTTPException(503, 'down')

    monkeypatch.setattr(completeness_calculator, '_java_user_has_any_permission', unreachable)
    provider(monkeypatch, order_plan(['order.material-quantity']))
    result = await ask('各类原料的采购量', source='business')
    assert orders['reads'] == [] and orders['price'] == []
    assert len(orders['permission']) == 1
    assert result['status'] == 'unavailable'
    # Not a denial and not "unsupported": the check itself could not be made.
    assert result['answer'] == '暂时无法核实采购订单查询权限，未读取采购订单，请稍后重试。'
    assert not (result['recommendations'] or result['facts'])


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


async def test_receipt_question_answers_from_receipts(orders, monkeypatch):
    seen = []

    def choose(catalog):
        seen.extend(item['sourceKey'] for item in catalog)
        return {'selected_ids': [next(item['id'] for item in catalog if item['familyId'] == 'purchase.quantity')]}

    provider(monkeypatch, choose)
    result = await ask('采购入库数量趋势', source='business')
    assert result['status'] == 'answered'
    # The order source is offered on every business turn; the planner picked receipts.
    assert 'purchase-order' in seen
    assert result['recommendations'] and not [
        chart for chart in result['recommendations'] if chart['source'].startswith('purchase-order')]


def offered_plan(seen, families):
    def choose(catalog):
        seen.append(sorted({item['familyId'].split('.', 1)[1] for item in catalog
                            if item['sourceKey'] == 'purchase-order'}))
        return order_plan(families)(catalog)
    return choose


@pytest.mark.parametrize(('question', 'families'), [
    # "收货" used to trip the sentence gate (inbound) and hide the order source.
    ('采购订单订购数量和收货数量对比', ['order.line-fulfillment']),
    # No "采购" in the sentence: the gate used to skip the order source.
    ('各原料订了多少', ['order.material-quantity']),
])
async def test_order_source_is_offered_without_sentence_gate(orders, monkeypatch, question, families):
    seen = []
    provider(monkeypatch, offered_plan(seen, families))
    result = await ask(question, source='business')
    assert seen and 'order.line-fulfillment' in seen[0] and 'order.material-quantity' in seen[0]
    assert result['status'] == 'answered', result['answer']
    assert sorted(by_family(result)) == families
    assert orders['permission'] == [('F006', 1309, ['procurement:read', 'procurement:read_write'])]


async def test_follow_up_by_month_keeps_order_basis(orders, monkeypatch):
    seen = []
    turn = {'families': ['order.material-quantity']}

    def choose(catalog):
        return offered_plan(seen, turn['families'])(catalog)

    provider(monkeypatch, choose)
    async with AsyncClient(transport=ASGITransport(app=app_for()), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': '各原料订了多少', 'source': 'business'})
        first_data = first.json()['data']
        assert first_data['status'] == 'answered', first_data['answer']
        turn['families'] = ['order.material-monthly-quantity']
        before = len(seen)
        follow = await client.post('/factory-analysis', json={'question': '按月呢',
                                                               'contextId': first_data['contextId']})
    assert follow.status_code == 200, follow.text
    data = follow.json()['data']
    # The follow-up turn (no procurement words at all) is still offered the order source.
    assert len(seen) > before and 'order.material-monthly-quantity' in seen[-1]
    assert data['status'] == 'answered', data['answer']
    assert sorted(by_family(data)) == ['order.material-monthly-quantity']


async def test_unlinked_receipt_line_leaves_comparison_as_gap(orders, monkeypatch):
    # PO-2 盐 has a confirmed receipt without the order-line link: Java would count it
    # (by unique material, unit-converted); here it must not be shown as received 0.
    orders['rows'] = [PURCHASE_ORDER_ROWS[0], PURCHASE_ORDER_ROWS[1], (*PURCHASE_ORDER_ROWS[2], 1)]
    provider(monkeypatch, order_plan(['order.line-fulfillment']))
    result = await ask('各采购订单的订购数量与实际到货数量', source='business')
    assert result['status'] == 'answered', result['answer']
    chart = by_family(result)['order.line-fulfillment']
    assert [(r['label'], r['received']) for r in chart['tableData']] == [('PO-1 · 盐', 100), ('PO-1 · 糖', 20)]
    assert '未关联订单行的确认收货' in json.dumps(result, ensure_ascii=False)


async def test_fulfillment_chart_is_capped(orders, monkeypatch):
    cap = purchase_order_sources.MAX_FULFILLMENT_LINES
    orders['rows'] = [('2026-09-03', f'PO-{i}', i, '盐', '供应商甲', i, 1, 2) for i in range(1, cap + 11)]
    provider(monkeypatch, order_plan(['order.line-fulfillment']))
    result = await ask('各采购订单的订购数量与实际到货数量', source='business')
    assert result['status'] == 'answered', result['answer']
    chart = by_family(result)['order.line-fulfillment']
    assert len(chart['tableData']) == cap
    assert {r['ordered'] for r in chart['tableData']} == set(range(11, cap + 11))
    kpis = {k['label']: k['value'] for k in chart['kpis']}
    assert str(kpis['订购数量合计']).replace(',', '') in {str(sum(range(1, cap + 11))), f'{sum(range(1, cap + 11))}.0'}
    assert f'图表只列订购数量最大的{cap}行' in json.dumps(result, ensure_ascii=False)


def _order_read_fails(orders, monkeypatch, failure):
    async def read_rows(factory, sql, params):
        orders['reads'].append((factory, sql, params))
        if failure == 'read_failed':
            raise RuntimeError('permission denied for table purchase_orders')
        return [order_row(*PURCHASE_ORDER_ROWS[0][:7])] * 10001

    monkeypatch.setattr(purchase_order_sources, '_read_rows', read_rows)


@pytest.mark.parametrize('failure', ['read_failed', 'too_many'])
async def test_order_read_failure_does_not_touch_unrelated_stock_answer(
        orders, monkeypatch, analysis_cache, harness, failure):  # noqa: F811
    """R3 P2-a: the order source loads on every business turn; its failure must not
    become a shared source error (that would switch off stock-rank caching)."""
    _order_read_fails(orders, monkeypatch, failure)
    monkeypatch.setattr(native_period, 'read_at', lambda: '2026-11-23 17:06')
    monkeypatch.setattr('common.smartbi_analysis_cache.request_scope', lambda _: AnalysisScope('F006', 'viewer', 'en-US'))
    answers = []
    async with AsyncClient(transport=ASGITransport(app=app_for(role='viewer')), base_url='http://test') as client:
        for _ in range(2):
            response = await client.post('/factory-analysis', json={'question': 'How much stock is available now?'},
                                         headers={'Accept-Language': 'en-US'})
            assert response.status_code == 200, response.text
            answers.append(response.json()['data'])
    # Positive control: the order read really ran (and failed) on these turns.
    assert len(orders['reads']) == 2
    first, second = answers
    assert first['status'] == second['status'] == 'answered'
    assert first['answer'] == second['answer']
    assert first['cacheHit'] is False and second['cacheHit'] is True
    assert 'purchase-order' not in json.dumps(answers, ensure_ascii=False)


@pytest.mark.parametrize(('failure', 'message'), [
    ('read_failed', '采购订单读取失败，请重试或联系管理员核对数据服务。'),
    ('too_many', '采购订单明细超过安全上限，请缩小期间后重试。'),
])
async def test_order_read_failure_is_reported_on_order_question(orders, monkeypatch, failure, message):
    _order_read_fails(orders, monkeypatch, failure)
    provider(monkeypatch, order_plan(['order.material-quantity']))
    result = await ask('各类原料的采购量', source='business')
    assert orders['reads']
    assert result['status'] == 'unavailable'
    assert result['answer'] == message
    assert not (result['recommendations'] or result['facts'])


def test_cap_note_appears_once_when_lines_are_also_excluded():
    import pandas as pd

    cap = purchase_order_sources.MAX_FULFILLMENT_LINES
    rows = [order_row('2026-09-03', f'PO-{i}', i, '盐', '供应商甲', i, 1, None, 1 if i <= 2 else 0)
            for i in range(1, cap + 13)]
    frame = pd.DataFrame(rows)
    gaps = []
    (candidate,) = purchase_order_sources._fulfillment(frame, 'kg', 'purchase-order · t', gaps)
    notes = [m for gap in gaps for m in gap['missing']]
    cap_notes = [m for m in notes if '图表只列订购数量最大的' in m]
    assert len(cap_notes) == 1 and '订单行共60行' in cap_notes[0]
    assert sum('未关联订单行的确认收货' in m for m in notes) == 1
    limits = candidate['findings']['limitations']
    assert sum('图表只列订购数量最大的' in m for m in limits) == 1
    assert len(candidate['tableData']) == cap
