"""B064-R2 (review P2-b): a Blacklake catalogue question decided as year-on-year.

The configured Blacklake path answers one period.  Before R2 a comparison decision
fell through to "期间没有可用于回答本问题的黑湖记录" although records exist.  Now it
says year-on-year is not supported here, gives no figure, and never claims no records.
Real route + real Blacklake cost catalogue (fixture from test_blacklake_answer_shape_route);
only the decision model is a stub.
"""
import json

import pytest

from tests.test_blacklake_answer_shape_route import PATH, TREND, route  # noqa: F401  (fixture)


@pytest.fixture
def decide(monkeypatch, route):
    seen = []

    async def decision(slot, model_request, *, content_validator, **kwargs):
        payload = json.loads(model_request['messages'][-1]['content'])
        match, = [item for item in payload['catalog'] if item['familyId'] == TREND]
        content = json.dumps({'selected_ids': [match['id']], 'comparison': 'year_over_year'})
        assert content_validator(content) is None  # the envelope itself is valid
        seen.append(payload['question'])
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', decision)
    return route[0], seen


async def test_blacklake_cost_year_over_year_says_unsupported_not_no_records(decide):
    client, seen = decide
    response = await client.post(PATH, json={'question': '每日工单总成本同比怎么样', 'source': 'business',
                                             'periodType': 'all'})
    assert response.status_code == 200, response.text
    data = response.json()['data']
    assert seen, 'the decision stub was not consulted'
    assert data['status'] == 'unavailable', data
    assert '黑湖目录暂不支持同比' in data['answer']
    assert '没有可用于回答本问题的黑湖记录' not in data['answer']
    assert data['facts'] == [] and '1,000' not in data['answer']
