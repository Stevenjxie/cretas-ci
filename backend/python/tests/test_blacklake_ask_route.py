"""Configured Blacklake question and follow-up contracts through FastAPI."""
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
import pytest

from smartbi.api import financial_dashboard
from smartbi.services import external_production
from smartbi.services.factory_charts import blacklake_cost, conversation_store, cost_scope, detail_store


PATH = '/api/smartbi/financial-dashboard/factory-analysis'
COMPARE = '11月16日到22日和11月23日到29日的产量对比一下'
OVERVIEW = '帮我分析一下黑湖整体表现'
FINISHED_GOOD = 'blacklake-production.finished.good'
DECISIONS = {
    '总成本合计': 'blacklake-cost.work-order-total.total',
    '按产品对比工单总成本': 'blacklake-cost.work-order-total.product',
    '查看每日工单总成本趋势': 'blacklake-cost.work-order-total.trend',
    '工单按生产数量排序': 'blacklake-cost.work-order-output.ranking',
    '生产数量合计': 'blacklake-cost.work-order-output.total',
    '产品良品率排序': 'blacklake-production.finished.good_rate.ranking',
    '不良率趋势': 'blacklake-production.finished.defect_rate',
    COMPARE: 'blacklake-production.finished.good.compare-periods',
}


@pytest.fixture
def defect_quantities():
    return (4, 1)


@pytest.fixture
async def blacklake_route(monkeypatch, request, defect_quantities):
    stamp = datetime.now(timezone.utc)
    production = [
        dict(report_date=date(2026, 11, day), product_code=code, product_name=label,
             process_name='成品入库', unit='KG', good_qty=Decimal(good), defect_qty=Decimal(defect))
        for (day, code, label, good), defect in zip(
            [(17, 'A', '甲', 6), (18, 'B', '乙', 9)], defect_quantities
        )
    ]
    orders = [
        dict(work_order_code=code, product_code=sku, product_name=label, output_unit='KG',
             output_qty=Decimal(qty), total_cost=Decimal(cost), material_cost=Decimal(cost),
             cost_date=date(2026, 11, day))
        for code, sku, label, qty, cost, day in [('WO-A', 'A', '甲', 4, 20, 17), ('WO-B', 'B', '乙', 12, 30, 18)]
    ]
    overview = dict(snapshotCollectedAt=stamp, snapshotReportStart=date(2026, 11, 1),
                    snapshotReportEnd=date(2026, 11, 30), repeatedSnapshot=False, stale=False)

    async def read_production(factory_id, start, end, *, configured_source):
        assert factory_id == 'LIUSHANMEN' and configured_source
        return external_production.ExternalProduction(stamp, [row for row in production
            if (start is None or start <= row['report_date']) and (end is None or row['report_date'] <= end)])

    async def read_cost(factory_id, start, end, *, configured_source):
        assert factory_id == 'LIUSHANMEN' and configured_source
        return SimpleNamespace(work_orders=[row for row in orders
            if (start is None or start <= row['cost_date']) and (end is None or row['cost_date'] <= end)],
                               snapshots={'project_cost': stamp}, issues=[])

    async def decision(slot, model_request, *, content_validator, **kwargs):
        payload = json.loads(model_request['messages'][-1]['content'])
        question = payload['question']
        if 'periodContext' in payload:
            periods = [
                {'start': '2026-11-16', 'end': '2026-11-22', 'label': '前段'},
                {'start': '2026-11-23', 'end': '2026-11-29', 'label': '后段'},
            ] if question == COMPARE else []
            family = DECISIONS[COMPARE] if periods else 'blacklake.period'
            match, = [item for item in payload['catalog'] if item['familyId'] == family]
            content = json.dumps({'selected_ids': [match['id']], 'reason': 'fixture period', 'periods': periods})
            assert content_validator(content) is None
            return {'choices': [{'message': {'content': content}}]}
        families = (f'blacklake-cost.work-order-total.{request.param}', DECISIONS['不良率趋势']) if question == OVERVIEW else (
            DECISIONS[question],
        )
        selected = []
        for family in families:
            matches = [item for item in payload['catalog'] if item['familyId'] == family]
            if question == '按产品对比工单总成本' and not matches:
                matches = [item for item in payload['catalog'] if item['familyId'] == DECISIONS['总成本合计']]
            match, = matches
            selected.append(match['id'])
        content = json.dumps({'selected_ids': selected, 'reason': 'fixture decision'})
        assert content_validator(content) is None
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', decision)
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
        request.state.factory_id = 'LIUSHANMEN'
        request.state.user_id = 42
        request.state.role = 'factory_super_admin'
        return await call_next(request)

    app.include_router(financial_dashboard.router, prefix='/api/smartbi/financial-dashboard')
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        yield client, orders, overview


async def ask(client, question, *, locale='zh-CN', **scope):
    response = await client.post(PATH, json={'question': question, **scope}, headers={'Accept-Language': locale})
    assert response.status_code == 200, response.text
    result = response.json()['data']
    assert result['status'] == 'answered', result
    assert result['plannerMode']['mode'] == 'ai', result
    return result


@pytest.fixture
def period_route(blacklake_route, monkeypatch):
    client, _, overview = blacklake_route
    stamp = overview['snapshotCollectedAt']
    overview['snapshotReportStart'] = date(2026, 10, 1)
    reads = []
    rows = [
        dict(report_date=date(2026, month, 17), product_code='A', product_name='甲',
             process_name='成品入库', unit='KG', good_qty=Decimal(quantity), defect_qty=Decimal(0))
        for month, quantity in [(10, 100), (11, 160)]
    ]

    async def load(factory_id, start, end, *, configured_source):
        assert factory_id == 'LIUSHANMEN' and configured_source
        reads.append((start, end))
        return external_production.ExternalProduction(stamp, [
            row for row in rows if (start is None or start <= row['report_date'])
            and (end is None or row['report_date'] <= end)
        ])

    async def ask_periods(question, periods, *, compare=False, unsupported=None, unsupported_filter=None,
                          chart_family=DECISIONS['不良率趋势'], **params):
        decisions = []

        async def decision(slot, payload, *, content_validator, **kwargs):
            context = json.loads(payload['messages'][-1]['content'])
            catalog = context['catalog']
            assert context['question'] == question
            if 'periodContext' in context:
                decisions.append(context)
                if periods is ...:
                    raise ValueError('Fixture: no usable model decision, as in the live rule response')
                family = DECISIONS[COMPARE] if compare else 'blacklake.period'
                item = next(item for item in catalog if item['familyId'] == family)
                result = {'selected_ids': [item['id']], 'reason': 'period fixture', 'periods': periods}
                if unsupported:
                    result.update(selected_ids=[], unsupported=unsupported)
                if unsupported_filter and '"unsupportedFilter"' in payload['messages'][0]['content']:
                    result.update(unsupported='filter', unsupportedFilter=unsupported_filter)
            else:
                item = next(item for item in catalog if item['familyId'] == chart_family)
                result = {'selected_ids': [item['id']], 'reason': 'chart fixture'}
            content = json.dumps(result)
            assert content_validator(content) is None
            return {'choices': [{'message': {'content': content}}]}

        monkeypatch.setattr('common.llm_router.call_chain', decision)
        response = await client.post(PATH, json={'question': question, 'source': 'business', 'year': 2026, **params})
        assert response.status_code == 200, response.text
        return response.json()['data'], decisions

    monkeypatch.setattr(external_production, 'load_external_production', load)
    return ask_periods, reads


@pytest.mark.parametrize(
    'question, start, end, amount',
    [
        ('上周产量', date(2026, 11, 30), date(2026, 12, 6), None),
        ('上周不良', date(2026, 11, 30), date(2026, 12, 6), None),
        ('上周不良', date(2026, 11, 30), date(2026, 12, 6), 0),
        ('上周不良', date(2026, 11, 30), date(2026, 12, 6), 7),
        ('本月产量', date(2026, 12, 1), date(2026, 12, 11), None),
        ('昨天产量', date(2026, 12, 10), date(2026, 12, 10), None),
    ],
)
async def test_all_history_uses_shanghai_relative_window(period_route, monkeypatch, question, start, end, amount):
    ask_periods, reads = period_route
    now = datetime(2026, 12, 10, 23, 55, tzinfo=timezone.utc)

    class FrozenDateTime(datetime):
        @classmethod
        def now(cls, tz=None):
            return now.astimezone(tz)

    monkeypatch.setattr(external_production, 'datetime', FrozenDateTime)
    historical_day = date(2026, 11, 10)
    rows = [dict(report_date=historical_day, product_code='A', product_name='甲',
                 process_name='成品入库', unit='KG', good_qty=Decimal('21685.787'), defect_qty=Decimal(0))]
    if amount is not None:
        rows.append({**rows[0], 'report_date': end, 'good_qty': Decimal(10), 'defect_qty': Decimal(amount)})

    async def load(factory_id, from_day, to_day, *, configured_source):
        assert factory_id == 'LIUSHANMEN' and configured_source
        reads.append((from_day, to_day))
        return external_production.ExternalProduction(now, [
            row for row in rows if (from_day is None or from_day <= row['report_date'])
            and (to_day is None or row['report_date'] <= to_day)
        ])

    monkeypatch.setattr(external_production, 'load_external_production', load)
    old_period = {'start': '2026-11-08', 'end': '2026-11-14', 'label': '上周'}
    reply, decisions = await ask_periods(question, [old_period],
                                         chart_family='blacklake-production.finished.defects',
                                         periodType='all', startMonth=1, endMonth=12, analysisSubject=None)

    assert decisions[0]['periodContext']['today'] == '2026-12-11'
    assert (reply['period']['startDate'], reply['period']['endDate']) == (start.isoformat(), end.isoformat())
    assert set(reads) == {(start, end)}
    if amount is None:
        assert reply['status'] == 'unavailable'
        assert '没有' in reply['answer'] and '不能视为' in reply['answer']
        assert not reply['facts']
    else:
        assert reply['status'] == 'answered'
        assert f'{amount}KG' in reply['answer']
        assert '不能视为' not in reply['answer']


@pytest.mark.parametrize('question', ['上周产量', '上周不良'])
async def test_compare_family_with_single_model_period_still_uses_relative_window(period_route, monkeypatch, question):
    # Production qwen3:8b can pick the compare family for a one-period question; the
    # relative window must follow the period count, not the family, and never fall back.
    ask_periods, reads = period_route
    now = datetime(2026, 12, 10, 23, 55, tzinfo=timezone.utc)

    class FrozenDateTime(datetime):
        @classmethod
        def now(cls, tz=None):
            return now.astimezone(tz)

    monkeypatch.setattr(external_production, 'datetime', FrozenDateTime)
    rows = [dict(report_date=date(2026, 11, 10), product_code='A', product_name='甲',
                 process_name='成品入库', unit='KG', good_qty=Decimal('21685.787'), defect_qty=Decimal(0))]

    async def load(factory_id, from_day, to_day, *, configured_source):
        reads.append((from_day, to_day))
        return external_production.ExternalProduction(now, [
            row for row in rows if (from_day is None or from_day <= row['report_date'])
            and (to_day is None or row['report_date'] <= to_day)
        ])

    monkeypatch.setattr(external_production, 'load_external_production', load)
    old_period = {'start': '2026-11-08', 'end': '2026-11-14', 'label': '上周'}
    reply, _ = await ask_periods(question, [old_period], compare=True,
                                 chart_family='blacklake-production.finished.defects',
                                 periodType='all', startMonth=1, endMonth=12, analysisSubject=None)

    assert (reply['period']['startDate'], reply['period']['endDate']) == ('2026-11-30', '2026-12-06')
    assert set(reads) == {(date(2026, 11, 30), date(2026, 12, 6))}
    assert reply['status'] == 'unavailable' and '没有' in reply['answer'] and not reply['facts']


@pytest.mark.parametrize('periods', [..., [], None], ids=['legacy-rule', 'empty-model-period', 'unresolved-model-period'])
async def test_r2_exact_chinese_day_through_factory_analysis(period_route, periods):
    ask_periods, reads = period_route
    missing, decisions = await ask_periods('2026年11月25日的产量是多少', periods, periodType='all')
    assert missing['status'] == 'unavailable', missing['answer']
    assert missing['period']['startDate'] == missing['period']['endDate'] == '2026-11-25'
    assert reads == [(date(2026, 11, 25), date(2026, 11, 25))] and len(decisions) == 1
    assert missing['facts'] == [] and '160 KG' not in missing['answer']


async def test_r2_exact_chinese_day_with_records(period_route):
    ask_periods, reads = period_route
    result, _ = await ask_periods('2026年11月17日的产量是多少', ..., periodType='all')
    assert result['status'] == 'answered' and '160 KG' in result['answer']
    assert '260 KG' not in result['answer'] and '100 KG' not in result['answer']
    assert reads == [(date(2026, 11, 17), date(2026, 11, 17))]


async def test_r2_blacklake_spec_does_not_read_all_production(period_route):
    ask_periods, reads = period_route
    result, decisions = await ask_periods('规格1.5-2.5kg的产品产量', [], periodType='all',
                                         unsupported_filter='1.5-2.5kg')
    assert result['status'] == 'unavailable' and '1.5-2.5kg' in result['answer']
    assert result['facts'] == result['selectedIds'] == result['recommendations'] == []
    assert not reads and len(decisions) == 1


OCTOBER = {'start': '2026-10-01', 'end': '2026-10-31', 'label': '10月'}
NOVEMBER = {'start': '2026-11-01', 'end': '2026-11-30', 'label': '11月'}


async def test_decision_compares_months_through_factory_analysis(period_route):
    ask_periods, reads = period_route
    result, decisions = await ask_periods('10月和11月的产量对比一下', [OCTOBER, NOVEMBER],
                                          compare=True, periodType='all')
    assert result['status'] == 'answered', result
    assert '100 KG' in result['answer'] and '160 KG' in result['answer'], result['answer']
    assert 'KG 60' in result['answer'], result['answer']
    assert result['period']['periods'] == [OCTOBER, NOVEMBER]
    assert reads == [(date(2026, 10, 1), date(2026, 10, 31)), (date(2026, 11, 1), date(2026, 11, 30))]
    assert len(decisions) == 1


async def test_decision_single_exact_period_through_factory_analysis(period_route):
    ask_periods, reads = period_route
    days = {'start': '2026-11-16', 'end': '2026-11-18', 'label': '盘点周'}
    result, decisions = await ask_periods('盘点那三天的产量是多少？', [days], chart_family=FINISHED_GOOD,
                                          periodType='month_range', startMonth=10, endMonth=10)
    assert result['status'] == 'answered', result
    assert result['period']['startDate'] == days['start']
    assert result['period']['endDate'] == days['end']
    assert '160KG' in result['answer'].replace(' ', '')
    assert set(reads) == {(date(2026, 11, 16), date(2026, 11, 18))}
    assert len(decisions) == 1


async def test_report_with_date_question_still_uses_period_decision(period_route):
    ask_periods, reads = period_route
    days = {'start': '2026-11-16', 'end': '2026-11-18', 'label': '盘点周'}
    result, decisions = await ask_periods('盘点那三天的成品入库每日良品量趋势', [days], chart_family=FINISHED_GOOD,
                                          periodType='month_range', startMonth=10, endMonth=10)
    assert len(decisions) == 1
    assert set(reads) == {(date(2026, 11, 16), date(2026, 11, 18))}  # the generic path may read the same window again
    assert result['status'] == 'answered' and '160' in result['answer'] and '100' not in result['answer']


async def test_decision_period_reaches_generic_blacklake_catalogue(period_route):
    ask_periods, reads = period_route
    days = {'start': '2026-11-16', 'end': '2026-11-18', 'label': '盘点周'}
    result, decisions = await ask_periods('帮我分析盘点那三天的黑湖整体表现', [days], periodType='all')
    assert result['status'] == 'answered', result
    assert result['selectedIds'], result
    assert result['period']['startDate'] == days['start']
    assert result['period']['endDate'] == days['end']
    assert set(reads) == {(date(2026, 11, 16), date(2026, 11, 18))}
    assert len(decisions) == 1


async def test_decision_without_period_keeps_chart_period(period_route):
    ask_periods, reads = period_route
    result, decisions = await ask_periods('产量是多少？', [], chart_family=FINISHED_GOOD,
                                          periodType='month_range', startMonth=10, endMonth=10)
    assert result['status'] == 'answered', result
    answer = result['answer'].replace(' ', '')
    assert '100KG' in answer and '160KG' not in answer
    assert set(reads) == {(date(2026, 10, 1), date(2026, 10, 31))}
    assert len(decisions) == 1


async def test_unsupported_scope_with_periods_does_not_read_blacklake_totals(period_route):
    ask_periods, reads = period_route
    result, decisions = await ask_periods('10月和11月仅统计指定规格的产量', [OCTOBER, NOVEMBER],
                                          unsupported='filter', periodType='all')
    assert result['status'] == 'unavailable', result
    assert result['plannerMode']['unsupported'] == 'filter'
    assert '筛选条件' in result['answer']
    assert result['selectedIds'] == result['facts'] == []
    assert reads == []
    assert len(decisions) == 1


@pytest.mark.parametrize('invalid', [
    {**NOVEMBER, 'start': '2026-12-01'},
    {**NOVEMBER, 'end': '2027-11-02'},
    {**NOVEMBER, 'end': '2101-01-01'},
    {**NOVEMBER, 'end': '2026-11-31'},
])
async def test_decision_rejects_invalid_period_before_reading(period_route, invalid):
    ask_periods, reads = period_route
    result, decisions = await ask_periods('帮我看一下产量', [invalid], periodType='all')
    assert result['status'] == 'clarification', result
    assert '日期' in result['answer']
    assert reads == []
    assert len(decisions) == 1


POINT_CASES = [
    pytest.param(
        '只看「成品入库良品」在 2026-10-28 这一点（2,682.13 KG）：这个数是怎么来的？和其他日期相比是否异常？可能原因是什么？\n'
        '该点原始行：日期=2026-10-28，产品=牛肉丝/片缓化料 · BCP2026100003，工序=成品入库，合格数=2,682.13 KG，不良数=0 KG',
        'good', '2026-10-28', '成品入库', 'KG', 2682.13, '良品', '2,682.13 KG', id='finished-good',
    ),
    pytest.param(
        '只看「砍排修油报工不良率（盒）」在 2026-11-08 这一点（11.8 %）：这个数是怎么来的？和其他日期相比是否异常？可能原因是什么？\n'
        '该点原始行：日期=2026-11-08，产品=嫩滑牛肉片 · CP202610120011，工序=砍排修油，合格数=2,055.79 盒，不良数=275 盒',
        'defect_rate', '2026-11-08', '砍排修油', '盒', 27500 / 2330.79, '不良率', '11.8%', id='stage-defect-rate',
    ),
]


@pytest.fixture
def point_route(blacklake_route, monkeypatch):
    client, _, _ = blacklake_route
    stamp = datetime.now(timezone.utc)
    rows = [
        ('2026-10-28', 'BCP2026100003', '牛肉丝/片缓化料', '成品入库', 'KG', '2682.13', '0'),
        ('2026-10-29', 'OTHER', '对照产品', '成品入库', 'KG', '3200', '0'),
        ('2026-11-08', 'CP202610120011', '嫩滑牛肉片', '砍排修油', '盒', '2055.79', '275'),
        ('2026-11-09', 'OTHER', '对照产品', '砍排修油', '盒', '90', '10'),
        ('2026-11-08', 'OTHER', '对照产品', '成品入库', '盒', '400', '20'),
        ('2026-11-08', 'OTHER', '对照产品', '砍排修油', 'KG', '500', '100'),
    ]
    reads = []

    async def read_production(factory_id, start, end, *, configured_source):
        assert factory_id == 'LIUSHANMEN' and configured_source
        reads.append((start, end))
        return external_production.ExternalProduction(stamp, [
            dict(report_date=day, product_code=code, product_name=name, process_name=process, unit=unit,
                 good_qty=Decimal(good), defect_qty=Decimal(defect))
            for report_date, code, name, process, unit, good, defect in rows
            for day in [date.fromisoformat(report_date)]
            if (start is None or start <= day) and (end is None or day <= end)
        ])

    monkeypatch.setattr(external_production, 'load_external_production', read_production)
    return client, reads


@pytest.mark.parametrize('question,metric,day,process,unit,value,label,expected', POINT_CASES)
async def test_fixed_chart_point_uses_structured_metric(point_route, question, metric, day, process, unit, value, label, expected):
    client, reads = point_route
    next_day = (date.fromisoformat(day) + timedelta(days=1)).isoformat()
    response = await client.post(PATH, json={
        'source': 'business', 'periodType': 'all', 'question': question,
        'pointFocus': {'metric': metric, 'date': day, 'process': process, 'unit': unit, 'value': value,
                       'comparisonStart': day, 'comparisonEnd': next_day},
    })
    assert response.status_code == 200, response.text
    result = response.json()['data']
    assert result['status'] == 'answered', result['answer']
    assert label in result['answer'] and expected in result['answer'], result['answer']
    assert result['period']['startDate'] == result['period']['endDate'] == day
    assert process in result['answer'] and next_day in result['answer']
    assert '无法确认异常原因' in result['answer']
    assert reads == [(date.fromisoformat(day), date.fromisoformat(next_day))]


async def test_hand_typed_unknown_period_still_clarifies(point_route, monkeypatch):
    client, reads = point_route
    monkeypatch.setattr('common.llm_router.call_chain', AsyncMock(side_effect=TimeoutError))
    response = await client.post(PATH, json={'question': '上上周成品入库良品是多少？', 'periodType': 'all'})
    assert response.status_code == 200, response.text
    result = response.json()['data']
    assert result['status'] == 'clarification', result['answer']
    assert '请用上周、本周或 YYYY-MM-DD 日期范围提问。' in result['answer']
    assert not reads


@pytest.mark.parametrize(('blacklake_route', 'view', 'locale', 'cost', 'defects'), [
    ('trend', '趋势', 'zh-CN', '黑湖工单总成本合计为50元', '成品入库报工不良率（累计口径）为25%'),
    ('product', '对比', 'zh-CN', '黑湖工单总成本合计为50元', '成品入库报工不良率（累计口径）为25%'),
    ('trend', '趋势', 'en-US', 'Blacklake work order cost, total: 50 CNY.',
     'Reported defect rate at finished goods receipt, cumulative value: 25%.'),
    ('trend', '趋势', 'it-IT', 'Costo degli ordini di produzione Blacklake, totale: 50 CNY.',
     "Tasso di difettosità dichiarato all'ingresso dei prodotti finiti, valore cumulativo: 25%."),
], indirect=['blacklake_route'])
async def test_blacklake_overview_names_aggregate_metrics(blacklake_route, view, locale, cost, defects):
    client, _, _ = blacklake_route
    result = await ask(client, OVERVIEW, locale=locale)
    charts = {chart['analysis']['familyId']: chart for chart in result['recommendations']}
    cost_family = DECISIONS['查看每日工单总成本趋势' if view == '趋势' else '按产品对比工单总成本']
    assert set(charts) == {cost_family, DECISIONS['不良率趋势']}
    assert view in charts[cost_family]['title']
    assert '趋势' in charts[DECISIONS['不良率趋势']]['title']
    assert {(fact['label'], fact['value']) for fact in result['facts']} == {('合计', '50'), ('累计口径', '25')}
    answer = result['answer']
    assert cost in answer and defects in answer
    assert not any(word in answer for word in ('趋势（合计）', '对比（合计）', '趋势（累计口径）', '趋势合计'))


@pytest.mark.asyncio
async def test_blacklake_cost_comparison_trend_and_total(blacklake_route):
    client, _, _ = blacklake_route
    result = await ask(client, '总成本合计')
    assert result['facts'][0]['value'] == '50'
    assert '工单总成本合计' in result['answer']
    # B130-R2: the model picked from the whole Blacklake catalogue, so production cards may follow the cost cards.
    assert result['followUpQuestions'][:2] == ['按产品对比工单总成本', '查看每日工单总成本趋势']
    # A comparison reads from the highest cost down (乙 30 > 甲 20), not in product-code order; a trend reads by date.
    for card, labels in zip(result['followUpQuestions'], [('乙 · B', '甲 · A'), ('2026-11-17', '2026-11-18')]):
        followup = await ask(client, card, contextId=result['contextId'])
        # B130-R2 (coordinator): with the model available the facts carry the per-product / per-day rows too.
        assert [row['label'] for row in followup['facts']] == list(labels)
        assert all(label in followup['answer'] for label in labels)
        positions = [followup['answer'].index(label) for label in labels]
        assert positions == sorted(positions)
    assert '最高为2026-11-18 30元' in followup['answer']
    assert '最低为2026-11-17 20元' in followup['answer']


@pytest.mark.asyncio
async def test_blacklake_single_product_day_suppresses_comparison_cards(blacklake_route):
    client, orders, _ = blacklake_route
    orders.pop()
    result = await ask(client, '总成本合计')
    assert not [card for card in result['followUpQuestions'] if '工单总成本' in card]  # no cost comparison/trend card
    fallback = await ask(client, '按产品对比工单总成本', contextId=result['contextId'])
    assert '20' in fallback['answer'] and '对比' not in fallback['recommendations'][0]['title']
    assert '趋势' not in fallback['recommendations'][0]['title']


@pytest.mark.asyncio
@pytest.mark.parametrize('coverage, zero_expected', [
    ('normal', True), ('missing', False), ('repeated', True), ('outside_window', False),
    ('repeated_after_last_report', True), ('stale_repeated_after_last_report', False),
])
async def test_blacklake_period_comparison(blacklake_route, coverage, zero_expected):
    client, _, overview = blacklake_route
    collected_at = overview['snapshotCollectedAt'].astimezone(timezone(timedelta(hours=8)))
    if coverage == 'missing':
        overview['snapshotCollectedAt'] = None
    elif coverage == 'repeated':
        overview['repeatedSnapshot'] = True
    elif coverage == 'outside_window':
        overview['snapshotReportStart'] = date(2026, 11, 30)
    elif coverage in ('repeated_after_last_report', 'stale_repeated_after_last_report'):
        overview.update(snapshotReportEnd=date(2026, 11, 18), repeatedSnapshot=True,
                        stale=coverage == 'stale_repeated_after_last_report')
    result = await ask(client, COMPARE, year=2026)
    assert '2026-11-16 至 2026-11-22：15 KG' in result['answer']
    assert f'依据：报工快照采集时间 {collected_at.isoformat(timespec="minutes")}' in result['answer']
    if zero_expected:
        assert '2026-11-23 至 2026-11-29：该时段无报工记录，按 0 计' in result['answer']
        assert '该时段数据有缺口' not in result['answer']
        assert '后段减前段' in result['answer'] and 'KG -15' in result['answer']
    else:
        assert '2026-11-23 至 2026-11-29：该时段数据有缺口' in result['answer']
        assert '按 0 计' not in result['answer'] and 'KG -15' not in result['answer']


@pytest.mark.asyncio
async def test_blacklake_work_order_sort_and_total(blacklake_route):
    client, _, _ = blacklake_route
    ranked = await ask(client, '工单按生产数量排序')
    assert [(row['label'], row['value']) for row in ranked['facts']] == [('WO-B', '12'), ('WO-A', '4')]
    total = await ask(client, '生产数量合计', contextId=ranked['contextId'])
    assert [(row['label'], row['value']) for row in total['facts']] == [('生产数量合计', '16')]


@pytest.mark.asyncio
async def test_blacklake_product_good_rate_sort_and_defect_trend(blacklake_route):
    client, _, _ = blacklake_route
    ranked = await ask(client, '产品良品率排序')
    assert [(row['label'], row['value']) for row in ranked['facts']] == [('乙 · B', '90'), ('甲 · A', '60')]
    assert '良品数÷（良品数＋不良数）' in ranked['answer']
    trend = await ask(client, '不良率趋势', contextId=ranked['contextId'])
    assert trend['recommendations'][0]['chart']['chartType'] == 'line'
    assert [point['value'] for point in trend['recommendations'][0]['tableData']] == [40, 10]


@pytest.mark.parametrize('defect_quantities', [
    pytest.param((0, 0), id='all-zero'),
    pytest.param((0, 1), id='partly-zero'),
])
async def test_blacklake_defect_trend_zero_findings(blacklake_route, defect_quantities):
    client, _, _ = blacklake_route
    trend = await ask(client, '不良率趋势')
    assert trend['recommendations'][0]['chart']['chartType'] == 'line'
    answer = trend['answer']
    if defect_quantities == (0, 0):
        assert '成品入库报工不良率全部为 0（共 2 天）' in answer
        assert all(text not in answer for text in ('最高为', '最低为', '先回查'))
    else:
        assert '最高为2026-11-18 10%' in answer
        assert '最低为2026-11-17 0%' in answer
        assert '全部为 0' not in answer
