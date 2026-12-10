"""B619: an answer must speak for the whole selected analysis.

Live readings on LIUSHANMEN (2026-12-09, read-only) showed every "answered"
reply built from a slice of the chart the decision model had chosen:

* compare / trend listed the first 8 rows in storage order (product code,
  earliest dates), so the highest-cost product and the latest days were absent;
* sort questions returned one arbitrary unit (3 of 301 work orders, 2 products),
  because an analysis is built once per unit and the model names one chart per family.

The decision stub below is production-shaped: it receives the real planner
payload and, like the live model, names a single chart of the 袋 partition while
most rows are in KG.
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
from smartbi.services.factory_charts import blacklake_cost, conversation_store, cost_scope, detail_store


PATH = '/api/smartbi/financial-dashboard/factory-analysis'
OVERVIEW = '帮我分析一下黑湖整体表现'
TOTAL = 'blacklake-cost.work-order-total.total'
TREND = 'blacklake-cost.work-order-total.trend'
PRODUCT = 'blacklake-cost.work-order-total.product'
COUNT = 'blacklake-cost.work-order.count'
OUTPUT_RANKING = 'blacklake-cost.work-order-output.ranking'
GOOD_RATE = 'blacklake-production.finished.good_rate.ranking'
DEFECT_RATE = 'blacklake-production.finished.defect_rate'
# What the live decision model selected for each question (families read from the production responses).
DECISIONS = {
    OVERVIEW: (TOTAL, TREND, COUNT, OUTPUT_RANKING),
    '按产品对比工单总成本': (PRODUCT,),
    '查看每日工单总成本趋势': (TREND,),
    '工单按生产数量排序': (OUTPUT_RANKING,),
    '产品良品率排序': (GOOD_RATE,),
    '查看每日不良率趋势': (DEFECT_RATE,),
}
PARTITIONED = {OUTPUT_RANKING, GOOD_RATE, DEFECT_RATE}
# Twelve KG work orders on twelve days; the costliest day (11-10) and product (BCP10) come late in storage order.
KG_COSTS = [10, 20, 30, 40, 50, 60, 70, 80, 90, 1000, 110, 120]


def _orders():
    orders = [
        dict(work_order_code=f'WO-K{i:02d}', product_code=f'BCP{(i - 1) % 10 + 1:02d}',
             product_name=f'产品{(i - 1) % 10 + 1:02d}', output_unit='KG', output_qty=Decimal(100 + i),
             total_cost=Decimal(cost), material_cost=Decimal(cost), cost_date=date(2026, 11, i))
        for i, cost in enumerate(KG_COSTS, start=1)
    ]
    orders += [
        dict(work_order_code=f'WO-B{i}', product_code=f'CP{16 + i}', product_name=f'袋装{i}', output_unit='袋',
             output_qty=Decimal(qty), total_cost=Decimal(i), material_cost=Decimal(i), cost_date=date(2026, 11, 3))
        for i, qty in enumerate([3830, 207, 107], start=1)
    ]
    return orders


def _production():
    rows = [('KG', 'A', '甲', 17, 6, 4), ('KG', 'B', '乙', 18, 9, 1), ('KG', 'C', '丙', 19, 8, 0),
            ('袋', 'Q1', '袋一', 17, 5, 0), ('袋', 'Q2', '袋二', 18, 7, 0)]
    return [dict(report_date=date(2026, 11, day), product_code=code, product_name=name, process_name='成品入库',
                 unit=unit, good_qty=Decimal(good), defect_qty=Decimal(defect))
            for unit, code, name, day, good, defect in rows]


@pytest.fixture
async def route(monkeypatch):
    stamp = datetime.now(timezone.utc)
    production, orders = _production(), _orders()
    decided = []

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
        selected = []
        for family in DECISIONS[payload['question']]:
            matches = [item for item in payload['catalog'] if item['familyId'] == family]
            if family in PARTITIONED:
                # Positive control: the catalogue really offers this analysis once per unit.
                units = {item.get('sourceQuantityUnit') or item['unit'] for item in matches}
                assert units == {'KG', '袋'}, (family, matches)
                matches = [item for item in matches if (item.get('sourceQuantityUnit') or item['unit']) == '袋']
            match, = matches
            selected.append(match['id'])
        decided.append(len(selected))
        content = json.dumps({'selected_ids': selected, 'reason': 'live-shaped decision'})
        assert content_validator(content) is None
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', decision)
    monkeypatch.setattr(external_production, 'has_configured_blacklake', AsyncMock(return_value=True))
    monkeypatch.setattr(external_production, 'load_external_production', read_production)
    monkeypatch.setattr(external_production, 'load_external_cost', read_cost)
    monkeypatch.setattr(external_production, 'load_external_production_overview', AsyncMock(return_value=dict(
        snapshotCollectedAt=stamp, snapshotReportStart=date(2026, 11, 1), snapshotReportEnd=date(2026, 11, 30),
        repeatedSnapshot=False, stale=False)))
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
        yield client, decided


async def ask(route, question):
    client, decided = route
    response = await client.post(PATH, json={'question': question, 'source': 'business', 'periodType': 'all'})
    assert response.status_code == 200, response.text
    result = response.json()['data']
    assert result['status'] == 'answered', result
    assert result['plannerMode']['mode'] == 'ai', result
    assert decided, 'the decision stub was not consulted'
    return result


def _families(result):
    return [chart['analysis']['familyId'] for chart in result['recommendations']]


def _units(result):
    return [chart['analysis'].get('sourceQuantityUnit') or chart['unit'] for chart in result['recommendations']]


async def test_product_comparison_reads_from_the_highest_cost_down(route):
    result = await ask(route, '按产品对比工单总成本')
    facts = [(fact['label'], fact['value']) for fact in result['facts']]
    # 13 products; storage order is product code, where the costliest (BCP10) is tenth.
    assert facts[0] == ('产品10 · BCP10', '1,000')
    assert [value for _, value in facts] == ['1,000', '140', '120', '90', '80', '70', '60', '50']
    answer = result['answer']
    assert '黑湖产品工单总成本对比（共13项，按数值从高到低，列出前8项）：产品10 · BCP10为1,000元' in answer
    assert '合计' not in answer


async def test_cost_trend_covers_the_whole_period_not_the_first_days(route):
    result = await ask(route, '查看每日工单总成本趋势')
    # Earliest, latest, highest, lowest of 12 days; the first-eight slice ended on 11-08.
    assert [fact['label'] for fact in result['facts']] == ['2026-11-01', '2026-11-12', '2026-11-10', '2026-11-01']
    answer = result['answer']
    assert '黑湖每日工单总成本趋势（共12天，列出首尾和最高最低）：最早 2026-11-01为10元' in answer
    assert '最近 2026-11-12为120元' in answer and '最高 2026-11-10为1,000元' in answer
    assert '2026-11-08为' not in answer


async def test_work_order_sort_answers_every_unit(route):
    result = await ask(route, '工单按生产数量排序')
    # The model named the 袋 chart only; KG holds 12 of the 15 work orders.
    assert _families(result) == [OUTPUT_RANKING, OUTPUT_RANKING]
    assert _units(result) == ['袋', 'KG']
    answer = result['answer']
    assert '工单生产数量降序（袋）（共3项，按数值从高到低）：WO-B1为3,830袋；WO-B2为207袋；WO-B3为107袋。' in answer
    assert '工单生产数量降序（KG）（共12项，按数值从高到低，列出前8项）：WO-K12为112KG；WO-K11为111KG' in answer
    assert '未在本次列出' not in answer


async def test_product_good_rate_sort_answers_every_unit(route):
    result = await ask(route, '产品良品率排序')
    assert _families(result) == [GOOD_RATE, GOOD_RATE]
    assert _units(result) == ['袋', 'KG']
    answer = result['answer']
    assert '产品良品率降序（KG）（共3项，按数值从高到低）：丙 · C为100%；乙 · B为90%；甲 · A为60%。' in answer
    assert '产品良品率降序（袋）（共2项，按数值从高到低）：' in answer and '袋一 · Q1为100%' in answer


async def test_defect_rate_trend_answers_every_unit(route):
    result = await ask(route, '查看每日不良率趋势')
    assert _families(result) == [DEFECT_RATE, DEFECT_RATE]
    assert _units(result) == ['袋', 'KG']
    # KG: (4 + 1 + 0) / (10 + 10 + 8); 袋 has no defects.
    assert {(fact['label'], fact['value']) for fact in result['facts']} == {('累计口径', '0'), ('累计口径', '17.86')}
    # Each figure names its unit; two units with the same rate must not read as one line.
    assert '成品入库报工不良率（按 袋）（累计口径）为0%' in result['answer']
    assert '成品入库报工不良率（按 KG）（累计口径）为17.86%' in result['answer']


async def test_overview_names_each_list_and_discloses_units_left_out(route):
    result = await ask(route, OVERVIEW)
    assert _families(result) == [TOTAL, TREND, COUNT, OUTPUT_RANKING]
    answer = result['answer']
    # The total chart and the trend chart carry the same total: say it once.
    assert answer.count('1,686元') == 1, answer
    assert '工单生产数量降序（袋）（共3项，按数值从高到低）：WO-B1为3,830袋' in answer
    # Four charts are already shown, so the KG partition cannot be added; it must be disclosed.
    assert '工单生产数量降序（袋）另有 KG 单位的数据未在本次列出，不同单位不合并' in answer
    attention = next((line for line in answer.splitlines() if line.startswith('需关注：')), '')
    assert '黑湖工单总成本：最高为2026-11-10 1,000元' in attention, answer
