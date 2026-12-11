"""B673 factory-analysis regressions with synthetic rows and a stub planner."""
import json
from dataclasses import replace

import pandas as pd
import pytest
from httpx import ASGITransport, AsyncClient

from client_requirement import completeness_calculator
from common import llm_router
from smartbi.api.financial_dashboard import factory_analysis_prompts
from . import sources
from .engine import Dataset
from .test_detail_api import app_for
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401


@pytest.fixture
def business_rows(monkeypatch, harness):
    load_original = sources.load

    async def load(factory, *args, **kwargs):
        assert factory == 'F006'
        datasets, errors, gaps = await load_original(factory, *args, **kwargs)
        rows = pd.DataFrame([
            {'日期': month + '-02', '产品ID': product, '产品': product, '单位': unit, '产量': amount}
            for month, product, unit, amount in [
                ('2026-09', 'A', 'kg', 10), ('2026-09', 'A', 'kg', 5),
                ('2026-10', 'A', 'kg', 5), ('2026-09', 'B', 'kg', 60),
                ('2026-10', 'B', 'kg', 20), ('2026-09', 'C', '盒', 900),
            ]
        ])
        datasets = [replace(item, frame=rows) if item.source.startswith('production ·') else item for item in datasets]
        datasets.extend([
            Dataset(pd.DataFrame([
                {'日期': '2026-09-02', '原料': '盐', '供应商': '供应商甲', '单位': 'kg',
                 '入库数量': 500, '入库单价': 2, '价格单位': 'kg', '入库金额': 1000},
                {'日期': '2026-10-02', '原料': '糖', '供应商': '供应商乙', '单位': 'kg',
                 '入库数量': 200, '入库单价': 3, '价格单位': 'kg', '入库金额': 600},
            ]), 'purchase · 已确认收货单', currency='CNY'),
            Dataset(pd.DataFrame([
                {'日期': '2026-09-02', '客户': '客户甲', '销售金额': 904},
                {'日期': '2026-10-02', '客户': '客户乙', '销售金额': 1000},
            ]), 'sales · 客户销售订单', currency='CNY'),
        ])
        return datasets, errors, gaps

    monkeypatch.setattr(sources, 'load', load)


def provider(monkeypatch, make_plan):
    calls = []

    async def call(_slot, payload, **_kwargs):
        body = json.loads(payload['messages'][1]['content'])
        if isinstance(body, list):
            decision = {'rankings': [{'id': item['id'], 'reason_code': item['allowed_reason_codes'][0]}
                                     for item in body]}
        else:
            calls.append(body)
            decision = make_plan(body['catalog'])
        return {'choices': [{'message': {'content': json.dumps(decision)}}]}

    monkeypatch.setattr(llm_router, 'call_chain', call)
    return calls


@pytest.mark.parametrize(('question', 'family'), [
    ('各产品的生产量占总生产量的比例', 'production.product-share'),
    ('各产品的生产量变化趋势', 'production.product-trend'),
])
async def test_production_grouping(business_rows, monkeypatch, question, family):
    calls = provider(monkeypatch, lambda catalog: {'selected_ids': [
        next(item['id'] for item in catalog if item['familyId'] == family)
    ]})
    result = await ask(question, source='business', year=2026, periodType='all')
    assert result['status'] == 'answered' and result['analysisSubject'] is None
    assert len(calls) == 1
    assert set(result['followUpQuestions']).isdisjoint(factory_analysis_prompts('zh-CN', 'product'))
    charts = {chart['analysis']['sourceQuantityUnit']: chart for chart in result['recommendations']}
    assert charts.keys() == {'kg', '盒'}
    assert {chart['analysis']['familyId'] for chart in charts.values()} == {family}
    if family.endswith('share'):
        assert charts['kg']['tableData'] == [{'label': 'A', 'value': 20}, {'label': 'B', 'value': 80}]
        assert charts['盒']['tableData'] == [{'label': 'C', 'value': 100}]
        assert {fact['unit'] for fact in result['facts']} == {'%'}
    else:
        option = charts['kg']['chart']['echartsOption']
        assert option['xAxis']['data'] == ['2026-09', '2026-10']
        assert {series['name']: series['data'] for series in option['series']} == {'A': [15, 5], 'B': [60, 20]}
        assert charts['盒']['chart']['echartsOption']['series'][0]['data'] == [900]


@pytest.mark.parametrize('question', [
    '各类原料的采购量',
    '各供应商的采购金额排名/占比',
    '各类原料采购金额占总采购金额的比例',
    '各类原料的月度采购量/采购金额',
    '各类原料的月平均采购单价',
    '同一种原料在不同供应商之间的采购单价差异',
    '各采购订单的订购数量与实际到货数量',
])
@pytest.mark.parametrize(('user', 'role'), [(1551, 'finance_manager'), (1552, 'production_manager')])
async def test_purchase_orders_denied(business_rows, monkeypatch, question, user, role):
    def choose(catalog):
        receipts = next(item for item in catalog if item['sourceKey'] == 'purchase')
        return {'selected_ids': [receipts['id']], 'unsupported': 'purchase_order'}

    calls = provider(monkeypatch, choose)
    checked = []

    async def permission(factory, principal, codes):
        checked.append((factory, principal, codes))
        return False

    monkeypatch.setattr(completeness_calculator, '_java_user_has_any_permission', permission)
    async with AsyncClient(transport=ASGITransport(app=app_for(user=user, role=role)), base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={'question': question, 'source': 'business'})
    assert response.status_code == 200
    result = response.json()['data']
    assert len(calls) == 1
    assert checked == [('F006', user, ['procurement:read', 'procurement:read_write'])]
    assert result['status'] == 'unavailable'
    assert result['answer'] == '当前账号没有按采购订单口径查询的权限。'
    assert not (result['selectedIds'] or result['recommendations'] or result['facts'])


async def test_orders_authorized_but_basis_unavailable(business_rows, monkeypatch):
    provider(monkeypatch, lambda _catalog: {'selected_ids': [], 'unsupported': 'purchase_order'})

    async def permission(*_args):
        return True

    reads = []

    async def no_order_rows(*args):
        # The order read succeeds (nothing in range); a failed read has its own
        # answer (purchase_order_read_failed, R3 P2-a).
        reads.append(args)
        return []

    from . import purchase_order_sources
    monkeypatch.setattr(purchase_order_sources, '_read_rows', no_order_rows)
    monkeypatch.setattr(completeness_calculator, '_java_user_has_any_permission', permission)
    result = await ask('各采购订单的订购数量与实际到货数量', source='business')
    assert len(reads) == 1
    assert result['status'] == 'unavailable'
    assert result['answer'] == '当前问数暂不支持按采购订单口径查询此指标。'
    assert not (result['selectedIds'] or result['recommendations'] or result['facts'])


async def test_old_receipt_selection_without_purchase_basis_is_rejected(business_rows, monkeypatch):
    def choose(catalog):
        receipts = next(item for item in catalog if item['sourceKey'] == 'purchase')
        return {'selected_ids': [receipts['id']]}

    calls = provider(monkeypatch, choose)

    async def permission(*_args):
        return False

    monkeypatch.setattr(completeness_calculator, '_java_user_has_any_permission', permission)
    result = await ask('各类原料的采购量', source='business')
    assert calls[0]['purchaseBasisRequired'] is True
    assert result['status'] == 'unavailable'
    assert result['answer'] == '当前账号没有按采购订单口径查询的权限。'
    assert not (result['selectedIds'] or result['recommendations'] or result['facts'])


async def test_explicit_receipt_quantity_keeps_receipt_basis(business_rows, monkeypatch):
    calls = provider(monkeypatch, lambda catalog: {'selected_ids': [
        next(item['id'] for item in catalog if item['familyId'] == 'purchase.quantity')
    ]})

    checks = []

    async def permission(*args):
        # B673 R2: the order source is offered on every business turn (no
        # sentence gate), so the permission is checked once; the receipt
        # question must still be answered from receipts, never from orders.
        checks.append(args)
        return True

    async def no_order_rows(*_args):
        return []

    from . import purchase_order_sources
    monkeypatch.setattr(purchase_order_sources, '_read_rows', no_order_rows)
    monkeypatch.setattr(completeness_calculator, '_java_user_has_any_permission', permission)
    result = await ask('采购入库数量趋势', source='business')
    assert len(checks) == 1
    assert 'purchaseBasisRequired' not in calls[0]
    assert result['status'] == 'answered'
    assert len(result['recommendations']) == 1
    assert result['recommendations'][0]['source'].startswith('purchase ·')
    assert '采购入库数量' in result['answer']


NATIVE_UNIT_NOTICE = {
    'zh-CN': '本期没有按 袋 计量的数据，以下为其他单位',
    'en-US': 'There is no data measured in 袋 for this period; showing the other units',
    'it-IT': 'Per questo periodo non ci sono dati misurati in 袋; di seguito le altre unità',
}


def _share_planner(monkeypatch):
    return provider(monkeypatch, lambda catalog: {'selected_ids': [
        next(item['id'] for item in catalog if item['familyId'] == 'production.product-share')
    ]})


@pytest.mark.parametrize('locale', sorted(NATIVE_UNIT_NOTICE))
async def test_native_unit_scope_without_data_in_unit_is_disclosed(business_rows, monkeypatch, locale):
    # NATIVE-UNIT-1212: data exists in kg and 盒 only; the question scopes to 袋.
    _share_planner(monkeypatch)
    result = await ask('各产品的生产量占总生产量的比例，按 袋 计量', locale=locale,
                       source='business', year=2026, periodType='all')
    assert result['status'] == 'answered'
    assert NATIVE_UNIT_NOTICE[locale] in result['limitations'], result['limitations']
    assert {chart['analysis']['sourceQuantityUnit'] for chart in result['recommendations']} == {'kg', '盒'}
    assert all(fact['unit'] != '袋' for fact in result['facts'])


@pytest.mark.parametrize('unit', ['公斤', '千克', 'kg'])
async def test_native_unit_scope_narrows_to_the_unit_with_data(business_rows, monkeypatch, unit):
    _share_planner(monkeypatch)
    result = await ask(f'各产品的生产量占总生产量的比例，按 {unit} 计量', source='business', year=2026, periodType='all')
    assert result['status'] == 'answered'
    assert {chart['analysis']['sourceQuantityUnit'] for chart in result['recommendations']} == {'kg'}
    assert not [text for text in result['limitations'] if '没有按' in text or '另有' in text]


async def test_native_question_without_unit_scope_is_unaffected(business_rows, monkeypatch):
    _share_planner(monkeypatch)
    result = await ask('各产品的生产量占总生产量的比例', source='business', year=2026, periodType='all')
    assert {chart['analysis']['sourceQuantityUnit'] for chart in result['recommendations']} == {'kg', '盒'}
    assert not [text for text in result['limitations'] if '没有按' in text]
