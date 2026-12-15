"""B767 historical inventory catalogue and drill-down contracts."""
import json
from types import SimpleNamespace

import pandas as pd
import pytest

from smartbi.services.factory_charts import engine, finance_sources, ranking
from smartbi.services.factory_charts.test_cashflow_permissions import (
    MASKED_CASH_FLOW_DTO, caller, cards_for, finance_http, recommendations,  # noqa: F401
)
from smartbi.services.factory_charts.test_detail_api import clean_details  # noqa: F401
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401


def records(count=234):
    return [
        {'日期': f'2026-{month:02d}-01', '原料': f'M{i}', '原料名称': f'原料{i}', '单位': 'kg',
         '库存数量': 20, '客供数量': None if month < 10 else 3,
         '自有数量': None if month < 10 else 17}
        for i in range(count) for month in range(6, 11)
    ]


def dataset(rows):
    return engine.Dataset(pd.DataFrame([finance_sources.history_row(row) for row in rows]),
                          'historical-inventory · 历史库存')


def test_per_chart_limit():
    source = dataset([{**r, '期末库存金额': 73591 if r['日期'] >= '2026-09' else None}
                      for r in records()])
    raw, _ = engine.historical_inventory(source, True)
    assert len(raw) == 234 and {engine.chart_size(c) for c in raw} == {5}
    cards, gaps = engine.build([source], SimpleNamespace(), True)
    assert (len(cards), len(gaps)) == (234, 0)
    assert len({c['id'] for c in cards}) == 234
    for card in cards:
        assert '期末自有库存金额' not in card['tableData'][-2]
        assert card['tableData'][-1]['期末自有库存金额'].startswith('73591')
    oversized = [{**records(1)[0], '日期': str(day.date())}
                 for day in pd.date_range('2010-01-01', periods=101, freq='MS')]
    cards, gaps = engine.build([dataset(oversized)], SimpleNamespace(), False)
    assert not cards and '超过100' in str(gaps)


def test_name_fallback_and_price_boundary():
    rows = [{**r, '期末库存金额': 73591, '原料名称': '  ' if r['原料'] == 'M0' else '海盐'}
            for r in records(2)]
    cards, gaps = engine.build([dataset(rows)], SimpleNamespace(), False)
    assert not gaps and len(cards) == 2
    assert '73591' not in str(cards) and '期末自有库存金额' not in str(cards)
    by_title = {c['title']: c for c in cards}
    assert '名称缺失' in str(by_title['M0关账库存余额']['findings']['limitations'])
    named = by_title['海盐关账库存余额']
    assert '海盐' in str(named['chart']['echartsOption']['legend'])
    assert '名称缺失' not in str(named['findings']['limitations'])


@pytest.mark.asyncio
async def test_history_catalogue_and_detail(finance_http):
    responses, _, _ = finance_http
    responses.update(history=records(), AR_AP=False)
    responses['Bearer owner'] = 200, MASKED_CASH_FLOW_DTO, {}
    async with caller(role='viewer') as client:
        catalogue = await recommendations(client, detail_candidate_ids=[])
        cards = cards_for(catalogue, 'historical-inventory')
        assert len(cards) == 234
        chosen = next(c for c in cards if c['title'] == '原料233关账库存余额')
        assert '旧口径，无法拆分' in str(chosen['findings'])
        assert [s['name'] for s in chosen['chart']['echartsOption']['series']] == [
            '实物总量', '客供数量', '自有数量']
        selected = await recommendations(client, detail_candidate_ids=[chosen['id']])
        [card] = [c for c in selected['recommendations'] if c.get('detailContext')]
        assert card['id'] == chosen['id']
        for response in (catalogue, selected):
            body = json.dumps(response, ensure_ascii=False)
            assert '库存金额' not in body and '73591' not in body
    async with caller(role='department_admin') as client:
        selected = await recommendations(client, detail_candidate_ids=[chosen['id']])
        [card] = [c for c in selected['recommendations'] if c.get('detailContext')]
        assert card['id'] == chosen['id']
        detail = await client.post('/factory-details', json={'context_id': card['detailContext']['id']})
        assert detail.status_code == 200
        assert [r['原料'] for r in detail.json()['data']['rows']] == ['M233'] * 5


@pytest.mark.asyncio
async def test_oversized_ranking_skips_model(monkeypatch):
    async def unexpected(*args, **kwargs):
        pytest.fail('oversized ranking must not call the model')

    monkeypatch.setattr('common.llm_router.call_chain', unexpected)
    candidates = [{'id': 'a', 'domain': '库存', 'metric': '盐' * 6000}]
    ordered, status = await ranking.rank(candidates, True)
    assert ordered == candidates and status['mode'] == 'rule'
    assert '超过16000字节，未调用模型' in status['reason']
