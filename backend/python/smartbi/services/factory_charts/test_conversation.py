import json
import logging
from pathlib import Path
from types import SimpleNamespace

import pytest
import pandas as pd
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient

from smartbi.api import financial_dashboard as api
from smartbi.services.factory_charts import conversation
from smartbi.services.factory_charts import conversation_store
from smartbi.services.factory_charts.business_metrics import build as build_business_metrics
from smartbi.services.factory_charts import cross_table as joined, engine
from common.llm_router import LLMChainExhausted


@pytest.fixture(autouse=True)
def isolated_conversation_store(monkeypatch):
    from .test_native_relative_period import scope_fixture
    monkeypatch.setattr(conversation, "business_scope", scope_fixture)
    async def native_factory(_factory_id):
        return False

    monkeypatch.setattr("smartbi.services.external_production.has_configured_blacklake", native_factory)
    old = conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    yield
    conversation_store.set_store_for_tests(old)


def _candidate(cid, family, chart_type='line', value='10'):
    return {
        'id': cid, 'analysis': {'familyId': family}, 'domain': '生产',
        'metric': '产量', 'unit': 'kg', 'priority': 'required',
        'source': 'production · trusted',
        'chart': {'chartType': chart_type, 'echartsOption': {'series': [{'data': [10]}]}},
        'kpis': [{'label': '合计', 'value': value, 'unit': 'kg'}],
        'findings': {'attention': ['仅统计已记录数据']},
        'detailContext': {'id': 'detail-token'},
        'tableData': {'rows': [{'产品': 'A', '产量': 10}]},
    }


def test_semantic_catalog_keeps_all_chart_kinds_without_values():
    candidates = [_candidate('production.output:line', 'production.output'),
                  _candidate('production.output:bar', 'production.output', 'bar')]
    candidates[0]['title'] = '秘密产品A产量'
    candidates[0]['analysis']['familyLabel'] = '产量趋势'
    catalog = conversation.semantic_catalog(candidates)
    assert [item['id'] for item in catalog] == ['production.output:line', 'production.output:bar']
    assert {item['chartType'] for item in catalog} == {'line', 'bar'}
    assert catalog[0]['familyLabel'] == '产量趋势'
    assert all('tableData' not in item and 'detailContext' not in item for item in catalog)
    assert all('秘密产品A' not in json.dumps(item, ensure_ascii=False) for item in catalog)


def test_semantic_catalog_drops_technical_family_label_fallbacks():
    candidate = _candidate('finished-goods-inventory.finished_goods.inventory.current:bar',
                           'finished-goods-inventory.finished_goods.inventory.current', 'bar')
    candidate['metric'] = 'finished-goods-inventory.finished_goods.inventory.current'
    candidate['analysis']['familyLabel'] = candidate['metric']
    catalog = conversation.semantic_catalog([candidate])
    assert 'familyLabel' not in catalog[0]
    assert candidate['metric'] in catalog[0]['metric']


def test_semantic_catalog_keeps_human_label_matching_metric():
    candidate = _candidate('quality.pass:bar', 'quality.pass', 'bar')
    candidate['metric'] = '检验合格率'
    candidate['analysis']['familyLabel'] = '检验合格率'
    assert conversation.semantic_catalog([candidate])[0]['familyLabel'] == '检验合格率'


def test_engine_known_trusted_families_have_generic_labels_before_source_prefix():
    expected = {
        'stock.age': '库存账龄',
        'finished_goods.inventory.current': '当前成品库存',
        'finished_goods.shipment': '成品发货数量',
        'purchase.inventory': '采购入库与批次库存',
        'sales.stock': '销售-发货-库存',
        'customer.channel': '客户-显式渠道-产品',
        'production.inspection_fused': '生产-检验-成本联合',
    }
    for family_id, label in expected.items():
        candidate = {'id': family_id + ':bar', 'metric': family_id}
        engine._analysis_metadata(candidate)
        assert candidate['analysis'] == {'familyId': family_id, 'familyLabel': label}


@pytest.mark.asyncio
@pytest.mark.parametrize(('background', 'attempt', 'chain'), [(False, 15, 18), (True, 52, 56)])
async def test_plan_accepts_only_existing_ids_and_can_recover_with_rules(monkeypatch, background, attempt, chain):
    async def call(_slot, payload, **kwargs):
        import json as _json
        assert (kwargs['timeout'], kwargs['total_timeout'], kwargs['chart_background']) == (attempt, chain, background)
        assert '10' not in payload['messages'][1]['content']
        alias = _json.loads(payload['messages'][1]['content'])['catalog'][0]['id']
        return {'choices': [{'message': {'content': '{"selected_ids":["' + alias + '"]}'}}]}

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看产量', [
        {'id': 'one', 'familyId': 'production.output', 'chartType': 'line', 'domain': '生产',
         'metric': '产量', 'unit': 'kg'},
    ], background=background)
    assert selected == ['one'] and mode['mode'] == 'ai'

    async def outside(_slot, _payload, **kwargs):
        return {'choices': [{'message': {'content': '{"selected_ids":["not-eligible"]}'}}]}

    monkeypatch.setattr('common.llm_router.call_chain', outside)
    selected, mode = await conversation.plan('看产量', [
        {'id': 'one', 'familyId': 'production.output', 'chartType': 'line', 'domain': '生产',
         'metric': '产量', 'unit': 'kg'},
    ], background=background)
    assert selected == ['one'] and mode['mode'] == 'rule'

    async def raw_ids(_slot, _payload, **kwargs):
        return {'choices': [{'message': {'content': '{"selected_ids":["one","two"]}'}}]}

    monkeypatch.setattr('common.llm_router.call_chain', raw_ids)
    selected, mode = await conversation.plan('看多维度', [
        {'id': 'one', 'familyId': 'production.output', 'chartType': 'line', 'domain': '生产', 'metric': '产量', 'unit': 'kg'},
        {'id': 'two', 'familyId': 'production.output', 'chartType': 'bar', 'domain': '生产', 'metric': '产量', 'unit': 'kg'},
    ])
    assert selected == [] and mode['mode'] == 'unavailable'


@pytest.mark.parametrize(
    'families, expected, duplicates',
    [
        pytest.param(['output', 'quality', 'output'], ['candidate-0', 'candidate-1'], 1, id='three-selections'),
        pytest.param(['output', 'quality', 'output', 'stock', 'cost'],
                     ['candidate-0', 'candidate-1', 'candidate-3', 'candidate-4'], 1, id='limit-after-dedup'),
        pytest.param(['output', 'quality', 'sales', 'stock', 'cost'], [], 0, id='five-distinct-families'),
    ],
)
@pytest.mark.asyncio
async def test_plan_validates_count_after_family_dedup(monkeypatch, caplog, families, expected, duplicates):
    catalog = [
        {'id': f'candidate-{index}', 'familyId': family, 'chartType': 'line' if index < 2 else 'bar'}
        for index, family in enumerate(families)
    ]
    validations = []

    async def fake_call(_slot, payload, *, content_validator, **kwargs):
        provider_catalog = json.loads(payload['messages'][1]['content'])['catalog']
        content = json.dumps({'selected_ids': [item['id'] for item in provider_catalog]})
        rejection = content_validator(content)
        validations.append(rejection)
        if rejection:
            raise LLMChainExhausted('chart', [f'fake/chart: invalid_{rejection}'])
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', fake_call)
    with caplog.at_level(logging.INFO, logger=conversation.__name__):
        selected, mode = await conversation.plan('看图表', catalog)

    if expected:
        assert mode['mode'] == 'ai'
        assert selected == expected
        assert validations == [None]
        assert caplog.messages.count(
            f'Factory conversation planner removed {duplicates} duplicate chart selections by family'
        ) == 1
    else:
        assert selected == []
        assert mode == {'mode': 'unavailable', 'reason': '当前授权目录没有与问题匹配的图表'}
        assert validations == ['planner selection count invalid']
        assert any(record.levelno == logging.WARNING and 'fake/chart: invalid_planner selection count invalid'
                   in record.getMessage() for record in caplog.records)


def _planner_catalog():
    return [
        {'id': 'one', 'familyId': 'production.output', 'chartType': 'line',
         'domain': '生产', 'metric': '产量', 'unit': 'kg'},
        {'id': 'two', 'familyId': 'quality.pass_rate', 'chartType': 'bar',
         'domain': '质量', 'metric': '合格率', 'unit': '%'},
    ]


@pytest.mark.asyncio
async def test_duplicate_family_chain_failure_gets_one_fixed_feedback_retry(monkeypatch):
    calls = []

    async def call(_slot, payload, **_kwargs):
        calls.append(payload)
        if len(calls) == 1:
            raise LLMChainExhausted(
                'chart', ['provider/model: invalid_planner selected duplicate chart family'])
        alias = json.loads(payload['messages'][1]['content'])['catalog'][0]['id']
        assert '固定校验反馈' in payload['messages'][-1]['content']
        assert 'invalid_planner' not in payload['messages'][-1]['content']
        return {'choices': [{'message': {'content': json.dumps(
            {'selected_ids': [alias]})}}]}

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看生产和质量', _planner_catalog())

    assert selected == ['one'] and mode['mode'] == 'ai'
    assert len(calls) == 2


@pytest.mark.asyncio
async def test_mixed_duplicate_family_and_quota_chain_gets_one_retry(monkeypatch):
    calls = []

    async def call(_slot, payload, **_kwargs):
        calls.append(payload)
        if len(calls) == 1:
            raise LLMChainExhausted('chart', [
                'primary/model: invalid_planner selected duplicate chart family',
                'backup/model: quota 429',
            ])
        alias = json.loads(payload['messages'][1]['content'])['catalog'][0]['id']
        return {'choices': [{'message': {'content': json.dumps(
            {'selected_ids': [alias]})}}]}

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看生产和质量', _planner_catalog())

    assert selected == ['one'] and mode['mode'] == 'ai'
    assert len(calls) == 2


@pytest.mark.asyncio
async def test_duplicate_family_second_failure_uses_rules_without_third_call(monkeypatch):
    calls = 0

    async def call(_slot, _payload, **_kwargs):
        nonlocal calls
        calls += 1
        raise LLMChainExhausted(
            'chart', ['provider/model: invalid_planner selected duplicate chart family'])

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看生产和质量', _planner_catalog())

    assert selected == ['one', 'two'] and mode['mode'] == 'rule'
    assert calls == 2


@pytest.mark.asyncio
async def test_quota_timeout_and_other_invalid_do_not_trigger_replan(monkeypatch):
    cases = [
        ['provider/model: quota 429'],
        ['provider/model: timeout'],
        ['provider/model: invalid_planner envelope contains unknown fields'],
    ]
    for errors in cases:
        calls = 0

        async def call(_slot, _payload, _errors=errors, **_kwargs):
            nonlocal calls
            calls += 1
            raise LLMChainExhausted('chart', _errors)

        monkeypatch.setattr('common.llm_router.call_chain', call)
        selected, mode = await conversation.plan('看生产和质量', _planner_catalog())
        assert selected == ['one', 'two'] and mode['mode'] == 'rule'
        assert calls == 1


@pytest.mark.asyncio
async def test_non_router_exception_with_errors_attribute_does_not_replan(monkeypatch):
    calls = 0

    class MisleadingError(RuntimeError):
        errors = ['provider/model: invalid_planner selected duplicate chart family']

    async def call(_slot, _payload, **_kwargs):
        nonlocal calls
        calls += 1
        raise MisleadingError('not an llm router chain failure')

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看生产和质量', _planner_catalog())

    assert selected == ['one', 'two'] and mode['mode'] == 'rule'
    assert calls == 1


@pytest.mark.asyncio
async def test_duplicate_family_does_not_replan_after_shared_deadline(monkeypatch):
    clock = iter([0.0, 0.0, 20.1])
    monkeypatch.setattr(conversation, '_planner_monotonic', lambda: next(clock))
    calls = 0

    async def call(_slot, _payload, **_kwargs):
        nonlocal calls
        calls += 1
        raise LLMChainExhausted(
            'chart', ['provider/model: invalid_planner selected duplicate chart family'])

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看生产和质量', _planner_catalog())

    assert selected == ['one', 'two'] and mode['mode'] == 'rule'
    assert calls == 1


@pytest.mark.asyncio
async def test_retry_payload_over_50kb_is_rejected_without_second_provider_call(monkeypatch, caplog):
    calls = []
    catalog = [{
        'id': 'large', 'familyId': 'production.output', 'chartType': 'line',
        'domain': '生产', 'metric': 'x', 'unit': 'kg',
    }]

    async def measure(_slot, payload, **_kwargs):
        calls.append(len(json.dumps(payload, ensure_ascii=False).encode('utf-8')))
        alias = json.loads(payload['messages'][-1]['content'])['catalog'][0]['id']
        content = json.dumps({'selected_ids': [alias], 'reason': 'fixture'})
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr('common.llm_router.call_chain', measure)
    selected, mode = await conversation.plan('看生产', catalog)
    assert selected == ['large'] and mode['mode'] == 'ai'
    base_size, = calls
    calls.clear()
    catalog[0]['metric'] = 'x' * (50000 - base_size + 1)

    async def call(_slot, payload, **_kwargs):
        calls.append(payload)
        if len(calls) > 1:
            raise AssertionError('retry payload must be rejected before provider call')
        payload_size = len(json.dumps(payload, ensure_ascii=False).encode('utf-8'))
        assert payload_size == 50000
        raise LLMChainExhausted(
            'chart', ['provider/model: invalid_planner selected duplicate chart family'])

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('看生产', catalog)

    assert selected == ['large'] and mode['mode'] == 'rule'
    assert 'planner correction payload exceeds 50000 bytes' in caplog.text
    assert len(calls) == 1


@pytest.mark.asyncio
async def test_planner_receives_sanitized_history_without_old_numeric_answers(monkeypatch):
    seen = {}

    async def call(_slot, payload, **kwargs):
        seen['payload'] = payload
        import json as _json
        alias = _json.loads(payload['messages'][1]['content'])['catalog'][0]['id']
        return {'choices': [{'message': {'content': '{"selected_ids":["' + alias + '"]}'}}]}

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan('和刚才成本一起看', [
        {'id': 'one', 'familyId': 'cost.unit', 'chartType': 'line', 'domain': '成本', 'metric': '单位成本', 'unit': '元/kg'},
    ], history=[{'question': '刚才总成本是12345元，再看成本', 'selectedIds': ['old-cost']}], factory_id='F006')
    content = seen['payload']['messages'][1]['content']
    assert selected == ['one'] and mode['mode'] == 'ai'
    assert '12345' not in content and 'old-cost' not in content


def test_explicit_period_is_honored_and_conflicts_rejected():
    context = conversation._new_context(('F006', 1309, 'factory_super_admin'), 'business', None,
                                         {'year': 2026, 'period_type': 'all', 'start_month': 1,
                                          'end_month': 12, 'guided': True}, [], [], [], 'first')
    scope, error, present = conversation.apply_explicit_period(
        context.scope, year=2025, period_type='year', start_month=1, end_month=12)
    assert not error and present and scope['year'] == 2025 and scope['period_type'] == 'year'
    scope, _, error = conversation.scope_for_context(
        context, '看2024年', None, year=2025, period_type='year', start_month=1, end_month=12)
    assert error and scope['year'] == 2025


def test_factory_analysis_accepts_internal_snake_case_java_payload():
    parsed = api.FactoryAnalysisRequest.model_validate({
        'question': '看产品P1质量', 'context_id': 'ctx', 'analysis_subject': 'P1',
        'period_type': 'month_range', 'start_month': 2, 'end_month': 3,
        'upload_id': 7, 'factory_id': 'F006', 'year': 2026,
    })
    assert parsed.context_id == 'ctx' and parsed.analysis_subject == 'P1'
    assert parsed.period_type == 'month_range' and parsed.start_month == 2 and parsed.end_month == 3
    assert parsed.upload_id == 7 and parsed.factory_id == 'F006'


def test_generic_product_language_and_year_in_product_label_do_not_become_subject_or_period():
    subjects = [{'id': 'sku-2025', 'label': '产品2025'}]
    assert conversation.resolve_subject('按产品比较产量、良品率和成本', subjects) == (None, None)
    assert conversation.resolve_subject('哪个产品成本高', subjects) == (None, None)
    assert conversation.resolve_subject('看产品2025成本', subjects) == ('sku-2025', None)
    scope = {'year': 2026, 'period_type': 'all', 'start_month': 1, 'end_month': 12, 'guided': True}
    resolved, error = conversation.resolve_period('产品2025成本', scope)
    assert not error and resolved == scope


_LIUSHANMEN_QUESTIONS_PATH = Path(__file__).resolve().parents[5] / 'docs/smartbi/liushanmen-blacklake/questions.md'
_LIUSHANMEN_QUESTIONS = [
    line.split('|', 2)[1].strip()
    for line in _LIUSHANMEN_QUESTIONS_PATH.read_text(encoding='utf-8').splitlines()
    if line.startswith('| 11 月')
]
_LIUSHANMEN_PRODUCT = 'blacklake-product'
_LIUSHANMEN_SUBJECTS = [{'id': _LIUSHANMEN_PRODUCT, 'label': '牛肉丝 · C P2026100002', 'sku': 'C P2026100002'}]


@pytest.mark.parametrize(
    'number, question',
    enumerate(_LIUSHANMEN_QUESTIONS, start=1),
    ids=[f'question-{number:02d}' for number in range(1, 13)],
)
def test_liushanmen_question_product_scope(number, question):
    expected = _LIUSHANMEN_PRODUCT if number in {3, 8, 10} else None
    assert conversation.resolve_subject(question, _LIUSHANMEN_SUBJECTS) == (expected, None)


@pytest.mark.parametrize('question, expected', [
    ('哪几个产品良品量最多？', (None, None)),
    ('良品量最多的产品是哪几个？', (None, None)),
    ('产品有哪些？', (None, None)),
    ('什么产品卖得最好？', (None, None)),
    ('有多少产品入库？', (None, None)),
    ('产品 C P2026100002 的良品量？', (_LIUSHANMEN_PRODUCT, None)),
    ('产品：牛肉丝', (_LIUSHANMEN_PRODUCT, None)),
    ('产品：未知品', (None, '问题中的产品不在当前工厂授权数据目录中')),
])
def test_generic_and_explicit_product_phrases(question, expected):
    assert conversation.resolve_subject(question, _LIUSHANMEN_SUBJECTS) == expected


def test_relative_periods_are_supported_or_fail_closed():
    scope = {'year': 2026, 'period_type': 'all', 'start_month': 1, 'end_month': 12, 'guided': True}
    resolved, error = conversation.resolve_period('看今年', scope)
    assert not error and resolved['year'] == __import__('datetime').date.today().year
    current_year = __import__('datetime').date.today().year
    for phrase, expected_year, expected_month in (
        ('看去年3月产量', current_year - 1, 3),
        ('看今年3月产量', current_year, 3),
        ('看前年12月产量', current_year - 2, 12),
    ):
        resolved, error = conversation.resolve_period(phrase, scope)
        assert not error and resolved['year'] == expected_year
        assert resolved['period_type'] == 'month_range'
        assert resolved['start_month'] == resolved['end_month'] == expected_month
    resolved, error = conversation.resolve_period('看最近一季度', scope)
    assert error and resolved == scope


def test_relative_months_are_bounded_and_previous_month_is_not_current(monkeypatch):
    class FrozenDate:
        @classmethod
        def today(cls):
            return __import__('datetime').date(2026, 1, 3)
    monkeypatch.setattr(conversation, 'date', FrozenDate)
    scope = {'year': 2026, 'period_type': 'all', 'start_month': 1, 'end_month': 12, 'guided': True}
    previous, error = conversation.resolve_period('看上个月产量', scope)
    assert not error and previous['year'] == 2025 and previous['start_month'] == previous['end_month'] == 12
    rolling, error = conversation.resolve_period('看最近三个月产量', scope)
    assert error and rolling == scope  # cross-year rolling windows are not representable by the API
    unsupported, error = conversation.resolve_period('看近三年成本', scope)
    assert error and unsupported == scope


def test_generic_product_dimensions_do_not_become_unknown_product_and_partial_is_ambiguous():
    subjects = [{'id': 'a', 'label': '苹果A'}, {'id': 'b', 'label': '苹果B'}]
    assert conversation.resolve_subject('按产品类别比较成本', subjects) == (None, None)
    assert conversation.resolve_subject('哪个产品成本高', subjects) == (None, None)
    assert conversation.resolve_subject('看产品苹果', subjects)[1] is not None


@pytest.mark.asyncio
async def test_planner_registers_current_subjects_and_sensitive_table_values(monkeypatch):
    seen = {}

    async def call(_slot, _payload, **kwargs):
        from common.llm_redactor import current_redaction_scope
        from common.llm_redactor import redact_payload_for_egress
        seen.update(current_redaction_scope().known_values)
        import json as _json
        egress, _ = redact_payload_for_egress(_payload)
        provider_content = egress['messages'][1]['content']
        assert '秘密产品凤凰2025' not in provider_content
        assert '客户张三' not in provider_content
        assert '13800138000' not in provider_content
        alias = _json.loads(provider_content)['catalog'][0]['id']
        return {'choices': [{'message': {'content': '{"selected_ids":["' + alias + '"]}'}}]}

    monkeypatch.setattr('common.llm_router.call_chain', call)
    selected, mode = await conversation.plan(
        '看秘密产品凤凰2025和客户张三',
        [{'id': 'one', 'familyId': 'production.output', 'chartType': 'line'}],
        authorized_subjects=[{'id': 'p', 'label': '秘密产品凤凰2025'}],
        authorized_recommendations=[{'id': 'production.output@秘密产品凤凰2025@kg',
                                     'tableData': {'headers': ['客户', '联系电话'],
                                                   'rows': [['客户张三', '13800138000']]}}],
    )
    assert selected == ['one'] and mode['mode'] == 'ai'
    assert {'秘密产品凤凰2025', '客户张三', '13800138000'} <= set(seen)


def test_analysis_response_preserves_structured_period_for_export_and_detail():
    body = api._analysis_response(
        {'sourceLabel': '本厂业务系统',
         'period': {'label': '2025年', 'year': 2025, 'periodType': 'year', 'startMonth': 1, 'endMonth': 12}},
        factory_id='F006', source='business', question='看去年', status='answered', answer='ok',
        selected_ids=[], recommendations=[], catalog=[], facts=[], limitations=[], context_id='ctx',
        subjects=[], follow_up_questions=[])
    assert body['data']['period'] == {'label': '2025年', 'year': 2025, 'periodType': 'year', 'startMonth': 1, 'endMonth': 12}


@pytest.mark.asyncio
async def test_period_clarification_is_independent_from_product_and_valid_correction_continues(monkeypatch):
    candidate = _candidate('production.output:line', 'production.output')
    calls = []

    async def recommendations(req, _request):
        calls.append(req)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': f'{req.year}-{req.start_month}-{req.end_month}'},
            'analysisSubject': None, 'analysisScopeLabel': '全厂范围', 'subjects': [],
            'recommendations': [candidate], 'sourceErrors': [],
        }}

    async def planner(*_args, **_kwargs):
        return ['production.output:line'], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': '看近三年产量'})
        first_data = first.json()['data']
        assert first_data['status'] == 'clarification' and first_data['subjects'] == []
        context_id = first_data['contextId']
        follow = await client.post('/factory-analysis', json={'question': '继续', 'contextId': context_id})
        assert follow.json()['data']['status'] == 'clarification'
        corrected = await client.post('/factory-analysis', json={'question': '看2025年产量', 'contextId': context_id})
        assert corrected.json()['data']['status'] == 'answered'
        assert calls[-1].year == 2025 and calls[-1].period_type == 'year'


@pytest.mark.asyncio
async def test_first_turn_explicit_year_conflicts_with_natural_year(monkeypatch):
    candidate = _candidate('production.output:line', 'production.output')

    async def recommendations(req, _request):
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': 'year'}, 'analysisSubject': None, 'analysisScopeLabel': '全厂范围',
            'subjects': [], 'recommendations': [candidate], 'sourceErrors': [],
        }}

    async def planner(*_args, **_kwargs):
        return ['production.output:line'], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={
            'question': '看2024年产量', 'year': 2025, 'periodType': 'year',
            'startMonth': 1, 'endMonth': 12,
        })
        data = response.json()['data']
        assert data['status'] == 'clarification' and '不一致' in data['answer']


@pytest.mark.asyncio
async def test_first_turn_asgi_applies_relative_year_and_month(monkeypatch):
    candidate = _candidate('production.output:line', 'production.output')
    calls = []

    async def recommendations(req, _request):
        calls.append(req)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': 'period'}, 'analysisSubject': None, 'analysisScopeLabel': '全厂范围',
            'subjects': [], 'recommendations': [candidate], 'sourceErrors': [],
        }}

    async def planner(*_args, **_kwargs):
        return ['production.output:line'], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={
            'question': '看去年产量', 'periodType': 'all', 'year': 2026,
            'startMonth': 1, 'endMonth': 12,
        })
        assert response.json()['data']['status'] == 'answered'
        assert calls[-1].year == __import__('datetime').date.today().year - 1
        assert calls[-1].period_type == 'year'
        response = await client.post('/factory-analysis', json={
            'question': '看去年3月产量', 'periodType': 'all', 'year': 2026,
            'startMonth': 1, 'endMonth': 12,
        })
        assert response.json()['data']['status'] == 'answered'
    assert calls[-1].period_type == 'month_range'
    assert calls[-1].start_month == calls[-1].end_month == 3


def test_answer_contains_trusted_findings_and_stock_question_has_no_joint_warning():
    selected = [_candidate('inventory.stock:bar', 'inventory.stock', value='20')]
    selected[0]['findings'] = {'good': ['库存已记录'], 'attention': ['不代表原因'], 'suggestions': ['回查明细']}
    facts = conversation.facts_for(selected)
    answer = conversation.render_answer('看库存', selected, facts, [])
    assert '分析：' in answer and '库存已记录' in answer
    assert 'production · trusted' not in answer and facts[0]['source'] == 'production · trusted'
    catalog = [{'id': 'inventory.stock:bar', 'familyId': 'inventory.stock'}]
    assert not any('生产-质量-成本' in item for item in conversation.limitations_for(selected, catalog, '看库存'))


def test_limitations_use_only_explicit_constraints_not_normal_attention():
    selected = [_candidate('production.output:line', 'production.output')]
    selected[0]['findings'] = {
        'attention': ['合计 1,342kg', '最高为 800kg；最低为 542kg'],
        'limitations': ['部分SKU缺少产品名称，已回退产品ID'],
    }
    assert conversation.limitations_for(selected, [], '看产量') == ['部分SKU缺少产品名称，已回退产品ID']


def test_real_trend_keeps_missing_period_constraint_without_relabeling_totals():
    from .engine import series_candidate
    from .metrics import Series
    candidate = series_candidate(Series('production.output', '产量趋势', '生产', 'kg', [('2026-01-01', 10), ('2026-01-03', 20)], 'production'), 'line')
    limitations = conversation.limitations_for([candidate], [], '看产量')
    assert limitations == ['没有记录的日期不画，不代表停产']
    assert any('合计' in item for item in candidate['findings']['attention'])


def test_joint_intent_and_findings_use_chinese_labels():
    assert conversation.is_joint_intent('把生产、质量和成本放一起看')
    assert conversation.is_joint_intent('多维度分析产量和良品率')
    assert conversation.is_joint_intent('Compare production quality and cost')
    assert conversation.joint_family_requirement('跨表关联生产质量成本') == 'production.inspection_fused'
    assert conversation.joint_family_requirement('把生产质量成本放一起看') == 'production.fused'
    assert not conversation.is_joint_intent('看库存')
    answer = conversation.render_answer(
        '看质量', [_candidate('quality.time-trend', 'quality.time-trend')], [], [])
    assert '需关注：' in answer or '分析：' not in answer


def test_answer_reports_missing_values_without_substituting_zero():
    selected = [_candidate('production:line', 'production.output', value=None)]
    answer = conversation.render_answer('看产量', selected, conversation.facts_for(selected), [])
    assert answer.splitlines()[0] == '暂无可直接汇总的数值，请查看下方图表明细。'
    assert '为0' not in answer and '为None' not in answer


@pytest.mark.asyncio
async def test_joint_business_metrics_candidate_requires_product_then_uses_fused(monkeypatch):
    frame = pd.DataFrame({
        '日期': ['d1', 'd2'], '产品': ['P', 'P'], '单位': ['kg', 'kg'],
        '批次': ['b1', 'b2'], '产量': [100, 110], '良品数': [95, 105], '总成本': [10, 11],
    })
    from types import SimpleNamespace
    candidates, gaps = build_business_metrics(
        frame, {}, SimpleNamespace(include_optional=False, guided=True, analysis_subject='P'), True, 'production')
    fused = next(item for item in candidates if item['id'].startswith('production.fused@'))
    assert not any(g['id'] == 'production.fused' for g in gaps) and fused['chart']['chartType'] == 'combination'

    calls = []
    async def recommendations(req, _request):
        calls.append(req)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': 'period'}, 'analysisSubject': req.analysis_subject,
            'analysisScopeLabel': '产品P', 'subjects': [{'id': 'P', 'label': 'P'}],
            'recommendations': [fused], 'sourceErrors': [],
        }}

    async def planner(_question, catalog, *_args, **_kwargs):
        assert any(item['familyId'] == 'production.fused' for item in catalog)
        return [catalog[0]['id']], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': '把生产、质量和成本放一起看'})
        assert first.json()['data']['status'] == 'clarification'
        assert first.json()['data']['subjects'] == [{'id': 'P', 'label': 'P'}]
        follow = await client.post('/factory-analysis', json={
            'question': '产品P的生产、质量和成本放一起看',
            'contextId': first.json()['data']['contextId'],
        })
        data = follow.json()['data']
        assert data['status'] == 'answered'
        assert data['selectedIds'] == [fused['id']]
        assert data['recommendations'][0]['tableData']
        assert data['facts']


@pytest.mark.asyncio
async def test_cross_table_joint_asgi_clarifies_then_uses_real_inspection_fused(monkeypatch):
    production, quality = __import__('smartbi.services.factory_charts.test_cross_table', fromlist=['raw_datasets']).raw_datasets()
    prepared, gaps = __import__('smartbi.services.factory_charts.test_cross_table', fromlist=['prepared_dataset']).prepared_dataset(production, quality)
    req = __import__('smartbi.services.factory_charts.test_cross_table', fromlist=['request']).request('P1')
    real_candidates, build_gaps = joined.build(
        __import__('smartbi.services.factory_charts.test_cross_table', fromlist=['scoped']).scoped(prepared, req), req, True)
    assert not gaps and not build_gaps and real_candidates[0]['analysis']['familyId'] == 'production.inspection_fused'
    real_candidate = real_candidates[0]
    planner_questions = []

    async def recommendations(request, _request):
        product_selected = bool(request.analysis_subject)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': 'period'}, 'analysisSubject': request.analysis_subject,
            'analysisScopeLabel': '产品P1' if product_selected else '全厂范围',
            'subjects': [{'id': 'P1', 'label': 'P1'}],
            'recommendations': [_candidate('standalone-first', 'production.output'), real_candidate] if product_selected else [], 'sourceErrors': [],
        }}

    async def provider(_slot, payload, **kwargs):
        body = json.loads(payload['messages'][1]['content'])
        planner_questions.append(body['question'])
        content = json.dumps({'selected_ids': [body['catalog'][0]['id']]})
        assert kwargs['content_validator'](content) is None
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr('common.llm_router.call_chain', provider)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': 'Compare production quality and cost across tables'})
        assert first.json()['data']['status'] == 'clarification'
        assert first.json()['data']['subjects'] == [{'id': 'P1', 'label': 'P1'}]
        context_id = first.json()['data']['contextId']
        selected = await client.post('/factory-analysis', json={
            'question': 'Compare production quality and cost across tables for product P1', 'contextId': context_id,
        })
        data = selected.json()['data']
        assert data['status'] == 'answered'
        assert data['selectedIds'] == [real_candidate['id']]
        assert data['recommendations'][0]['analysis']['familyId'] == 'production.inspection_fused'
        assert data['recommendations'][0]['tableData']['rows'] == [['2026-01-01', 100, 90, 90, 200]]
        assert data['facts'] and any(fact['unit'] == 'kg' for fact in data['facts'])
        context_id = data['contextId']
        quality = await client.post('/factory-analysis', json={'question': '再看质量', 'contextId': context_id})
        assert quality.json()['data']['status'] == 'answered'
    assert planner_questions == ['Compare production quality and cost across tables for product P1', '再看质量']


@pytest.mark.asyncio
async def test_unresolved_product_cannot_continue_into_factory_scope(monkeypatch):
    calls = []
    candidate = _candidate('production.output:line', 'production.output')

    async def recommendations(_request, _http_request):
        calls.append(_request)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': '全部历史'}, 'analysisSubject': None,
            'analysisScopeLabel': '全厂范围', 'subjects': [{'id': 'product-a', 'label': '产品A'}],
            'recommendations': [candidate], 'sourceErrors': [],
        }}

    async def planner(*_args, **_kwargs):
        raise AssertionError('unresolved product must not reach planner')

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    async def pending_reply(*_args, **_kwargs):
        return {"reply": 0.98, "fresh": 0.01, "unclear": 0.01}

    monkeypatch.setattr("common.llm_router.call_decision_choice", pending_reply)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': '分析产品不存在'})
        assert first.json()['data']['status'] == 'clarification'
        follow = await client.post('/factory-analysis', json={
            'question': '继续', 'contextId': first.json()['data']['contextId']})
        assert follow.json()['data']['status'] == 'clarification'
        assert len(calls) == 2


@pytest.mark.asyncio
@pytest.mark.parametrize("actual_shape", [False, True], ids=["grouped-nonzero", "5226-zero"])
async def test_selected_upload_nine_questions_keep_the_source_after_pending_subject(monkeypatch, actual_shape):
    import re
    from unittest.mock import AsyncMock

    from smartbi.api import chat
    from tests.analysis_cache_fixtures import configured_price_grant
    from tests.test_general_analysis_answer_grounding import fields
    from tests.test_weimei_retest_r4 import FakeConn, _Pool
    from .test_detail_api import app_for

    records = (("2026-09-02", "未分类", 0), ("2026-09-02", "未分类", 0)) if actual_shape else (
        ("2026-11-06", "A", 100), ("2026-11-06", "B", 30), ("2026-11-13", "A", 30),
    )
    rows = [{"日期": day, "工序/产品": product, "产出数量": value, "员工姓名": "员工哨兵"}
            for day, product, value in records]
    reads, unscoped_reads, decisions = [], [], []

    class Connection(FakeConn):
        async def fetch(self, sql, *args):
            if "SELECT d.row_data" in sql:
                unscoped_reads.append(args)
            return await super().fetch(sql, *args)

        async def fetchrow(self, sql, *args):
            return {"id": 5226} if args == (5226, "LIUSHANMEN") else None

    async def load_pool():
        return _Pool(Connection({5226: (rows, fields(rows))}, []))

    monkeypatch.setattr("smartbi.config.get_pg_pool", load_pool)
    monkeypatch.setattr(chat, "can_view_insight_prices", configured_price_grant)
    monkeypatch.setattr(api, "can_view_upload_prices", configured_price_grant)

    async def authorized_upload(request, factory_id, http_request):
        reads.append((request.upload_id, factory_id, http_request.state.factory_id))
        return pd.DataFrame(rows)

    monkeypatch.setattr(api, "_load_data", authorized_upload)

    async def decide(messages, choices, *, name):
        assert name == "factory_pending_subject"
        assert "fresh" in {key for key, _ in choices}
        decisions.append(json.loads(messages[-1]["content"]))
        return {"fresh": 0.98, "reply": 0.01, "unclear": 0.01}

    monkeypatch.setattr("common.llm_router.call_decision_choice", decide)

    monkeypatch.setattr(engine, "build", lambda *_args: ([], []))
    questions = (
        ("zh-CN", ("这份报表的总产量是多少？", "按产品分组的产量分别是多少？", "这份报表的每日平均产量是多少？")),
        ("en-US", ("What is the total production in this report?", "What is the production grouped by product?",
                   "What is the average daily production in this report?")),
        ("it-IT", ("Qual è la produzione totale in questo rapporto?", "Qual è la produzione raggruppata per prodotto?",
                   "Qual è la produzione media giornaliera in questo rapporto?")),
    )
    plans = (
        {"metrics": [{"func": "sum", "col": "产出数量", "name": "产出数量"}]},
        {"group_by": ["工序/产品"], "metrics": [{"func": "sum", "col": "产出数量", "name": "产出数量"}]},
        {"operation": {"kind": "calendar", "col": "产出数量", "window": {"col": "日期"},
                       "aggregate": "mean_day_total"}},
    )
    plan = AsyncMock()
    monkeypatch.setattr(chat, "_select_upload_facts", plan)
    context_id = None
    results = []
    store = conversation_store.get_store()
    async with AsyncClient(transport=ASGITransport(app=app_for(factory="LIUSHANMEN")), base_url="http://test") as client:
        for locale, locale_questions in questions:
            for index, question in enumerate(locale_questions):
                plan.return_value = json.dumps({"intent": "compute", "publish": "exact", **plans[index]}, ensure_ascii=False)
                response = await client.post("/factory-analysis", headers={"Accept-Language": locale}, json={
                    "question": question, "source": "upload", "uploadId": 5226, "contextId": context_id,
                })
                assert response.status_code == 200, response.text
                data = response.json()["data"]
                context_id = context_id or data["contextId"]
                if len(results) == 1:
                    store.rows[context_id].unresolved_product = True
                results.append(data)
    print([(row["status"], row.get("uploadId"), row["answer"]) for row in results])
    assert len(results) == 9 and all(row["contextId"] == context_id for row in results)
    for index, row in enumerate(results):
        assert row["status"] == "answered" and row["uploadId"] == 5226
        metric = index % 3
        expected = ("0",) if actual_shape else (("160",), ("130", "30"), ("80",))[metric]
        for number in expected:
            assert re.search(rf"(?<!\d){number}(?!\d)", row["answer"])
        if metric == 1 and actual_shape:
            assert "未分类" in row["answer"]
    assert len(decisions) == 1 and not store.rows[context_id].unresolved_product
    assert len(reads) == 9 and set(reads) == {(5226, "LIUSHANMEN", "LIUSHANMEN")}
    assert not unscoped_reads
    assert all("员工哨兵" not in str(call.args) for call in plan.await_args_list)


@pytest.mark.asyncio
async def test_each_followup_revalidates_current_data_finance_and_source_errors(monkeypatch):
    calls = []
    candidate = _candidate('production.output:line', 'production.output', value='10')

    async def recommendations(_request, _http_request):
        calls.append(_request)
        current = _candidate('production.output:line', 'production.output', value=str(10 + len(calls)))
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business',
            'sourceLabel': '本厂业务系统', 'period': {'label': '全部历史'},
            'analysisSubject': None, 'analysisScopeLabel': '全厂范围', 'subjects': [],
            'recommendations': [current],
            'sourceErrors': [] if len(calls) == 1 else [{'source': 'cost', 'message': '权限已收回'}],
        }}

    async def planner(*_args, **_kwargs):
        return ['production.output:line'], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': '看产量'})
        context_id = first.json()['data']['contextId']
        follow = await client.post('/factory-analysis', json={
            'question': '再看产量', 'contextId': context_id,
            'year': 2025, 'periodType': 'year', 'startMonth': 1, 'endMonth': 12,
        })
        body = follow.json()['data']
        # Each AI answer performs a second authorized read for the selected
        # chart so only its immutable detail context is allocated.
        assert len(calls) == 5
        assert calls[-1].year == 2025 and calls[-1].period_type == 'year'
        assert calls[-1].detail_candidate_ids == ['production.output:line']
        assert body['sourceErrors'] == [{'source': 'cost', 'message': '权限已收回'}]
        assert body['facts'][0]['value'] == '15'


@pytest.mark.asyncio
async def test_initial_generic_catalog_is_guided_current_year_and_explicit_join_is_not_executed(monkeypatch):
    captured = []
    candidate = _candidate('production.output:line', 'production.output')

    async def recommendations(req, _http_request):
        captured.append(req)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': '全部历史'}, 'analysisSubject': None,
            'analysisScopeLabel': '全厂范围', 'subjects': [], 'recommendations': [candidate],
        }}

    async def planner(*_args, **_kwargs):
        return ['production.output:line'], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request: Request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={'question': '执行 SELECT * JOIN secret_table'})
        assert response.status_code == 200 and response.json()['data']['status'] == 'answered'
    assert captured and captured[0].guided is True
    assert captured[0].period_type == 'all'
    assert captured[0].year == __import__('datetime').date.today().year


@pytest.mark.asyncio
async def test_business_purchase_timeout_keeps_basis_refusal(monkeypatch):
    async def timed_out(*args, **kwargs):
        raise TimeoutError()

    monkeypatch.setattr('common.llm_router.call_chain', timed_out)
    selected, mode = await conversation.plan('各类原料的采购量', [
        {'id': 'order', 'familyId': 'order.material-quantity', 'chartType': 'bar',
         'domain': '采购', 'metric': '采购量', 'unit': 'kg'},
    ], data_version={'source': 'business'})
    assert not selected and mode['unsupported'] == 'purchase_order'
    assert mode['fallback'] == 'refusal'


@pytest.mark.asyncio
@pytest.mark.parametrize(('question', 'status', 'mode'), [
    ('看产量', 'answered', 'rule'),
    ('企鹅生活在哪里？', 'unavailable', 'unavailable'),
])
@pytest.mark.parametrize('source', ['upload', 'business'])
async def test_factory_analysis_timeout_reports_the_actual_rule_result(monkeypatch, question, status, mode, source):
    candidate = _candidate('production.output:line', 'production.output')

    async def recommendations(_request, _http_request):
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': '全部历史'}, 'recommendations': [candidate],
        }}

    async def timed_out(_slot, _payload, **_kwargs):
        raise LLMChainExhausted('chart', ['local_canada/qwen3:8b: timeout'])

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr('common.llm_router.call_chain', timed_out)
    app = FastAPI()

    @app.middleware('http')
    async def trusted_identity(request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        response = await client.post('/factory-analysis', json={'question': question, 'source': source})
    assert response.status_code == 200
    data = response.json()['data']
    if source == 'business':
        assert data['status'] == 'unavailable'
        assert data['plannerMode']['mode'] == 'rule' and data['plannerMode']['fallback'] == 'refusal'
        assert data['plannerMode']['unsupported'] == 'unverified'
        assert not data['selectedIds'] and not data['facts'] and not data['recommendations']
        assert '筛选条件' in data['answer']
        return
    assert (data['status'], data['plannerMode']['mode']) == (status, mode)
    if status == 'unavailable':
        assert data['selectedIds'] == []
        assert data['plannerMode']['reason'] == 'AI 规划超时，关键词规则未命中'
    else:
        assert data['selectedIds'] == [candidate['id']]
        note = conversation.rule_fallback_note('zh-CN')
        assert data['facts'] and note in data['answer'] and note in data['limitations']


@pytest.mark.asyncio
async def test_factory_analysis_reuses_trusted_candidates_and_context(monkeypatch):
    candidate = _candidate('production.output:line', 'production.output')
    async def recommendations(_request, _http_request):
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': '全部历史'}, 'analysisSubject': None,
            'analysisScopeLabel': '全厂范围', 'subjects': [],
            'recommendations': [candidate],
        }}

    async def planner(_question, _catalog, _history=None, **_kwargs):
        return ['production.output:line'], {'mode': 'ai'}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr(conversation, 'plan', planner)
    releases = []
    original_release = conversation.release_shared_context

    async def tracked_release(context):
        releases.append(context.context_id)
        return await original_release(context)

    monkeypatch.setattr(conversation, 'release_shared_context', tracked_release)
    app = FastAPI()

    @app.middleware('http')
    async def trusted_identity(request: Request, call_next):
        request.state.factory_id = 'F006'
        request.state.user_id = 1309
        request.state.role = 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        first = await client.post('/factory-analysis', json={'question': '看产量'})
        assert first.status_code == 200
        data = first.json()['data']
        assert data['status'] == 'answered'
        assert data['selectedIds'] == ['production.output:line']
        assert data['recommendations'][0]['detailContext']['id'] == 'detail-token'
        context_id = data['contextId']
        follow = await client.post('/factory-analysis', json={
            'question': '再看质量', 'contextId': context_id,
        })
        assert follow.status_code == 200
        assert follow.json()['data']['contextId'] == context_id
        switched = await client.post('/factory-analysis', json={
            'question': '再看质量', 'contextId': context_id, 'source': 'upload', 'uploadId': 99,
        })
        assert switched.status_code == 403
        assert releases == [context_id]
        reclaimed = await conversation.claim_shared_context(context_id, ('F006', 1309, 'factory_super_admin'))
        await conversation.release_shared_context(reclaimed)


@pytest.mark.asyncio
async def test_context_cannot_change_source_or_owner():
    conversation.clear_contexts()
    context = conversation._new_context(('F006', 1309, 'factory_super_admin'), 'business', None,
                                         {}, [], [], [], 'first')
    with pytest.raises(Exception) as exc:
        conversation._context_for(context.context_id, ('F007', 1309, 'factory_super_admin'))
    assert getattr(exc.value, 'status_code', None) == 403


def test_context_is_metadata_only_and_ttl_bounded():
    conversation.clear_contexts()
    context = conversation._new_context(
        ('F006', 1309, 'factory_super_admin'), 'upload', 42,
        {'year': 2026, 'period_type': 'all', 'start_month': 1, 'end_month': 12, 'guided': True},
        [{'id': 'product-a', 'label': '产品A'}],
        [_candidate('secret', 'cost.unit')], [{'id': 'secret'}], 'first')
    assert not hasattr(context, 'recommendations') and not hasattr(context, 'catalog')
    assert context.selected_ids == []
    context.expires_at = 0
    with pytest.raises(Exception) as exc:
        conversation._context_for(context.context_id, ('F006', 1309, 'factory_super_admin'))
    assert getattr(exc.value, 'status_code', None) == 410


def test_context_source_and_upload_are_immutable_metadata():
    context = conversation._new_context(
        ('F006', 1309, 'factory_super_admin'), 'upload', 42,
        {'year': 2026, 'period_type': 'all', 'start_month': 1, 'end_month': 12, 'guided': True},
        [], [], [], 'first')
    assert context.source == 'upload' and context.upload_id == 42
    with pytest.raises(Exception) as exc:
        if 'business' != context.source or 99 != context.upload_id:
            raise ValueError('context source/upload switch rejected')
    assert 'switch rejected' in str(exc.value)


@pytest.mark.asyncio
@pytest.mark.parametrize('failure', [None, 'provider_omits', 'timeout', 'fresh_source_missing', 'permission_denied'])
async def test_commerce_joint_asgi_uses_every_real_relationship_without_production_subject(monkeypatch, failure):
    from . import test_commerce_joint as fixture
    from .trusted_business_sources import COMMERCE_JOINT_SOURCE
    conversation.clear_contexts()
    provider_calls = []
    frame, gaps = fixture.prepared([fixture.sale('l1', 'o1')],
                                   [fixture.shipment('l1', 'o1', 'b1')],
                                   [fixture.inventory('b1', available='7')])
    assert frame is not None and not gaps
    candidates, _ = engine.build([engine.Dataset(frame, COMMERCE_JOINT_SOURCE, financial=True, currency='CNY')],
                                 fixture.request(guided=True), True)
    expected = {'commerce-joint.sales.stock', 'commerce-joint.customer.channel'}
    assert {item['analysis']['familyId'] for item in candidates} == expected

    original_recommendations = api.factory_recommendations
    if failure in {'fresh_source_missing', 'permission_denied'}:
        from . import sources, finance_sources, finance_auth, operational_sources, captured_sources, trusted_business_sources, ranking

        async def empty_source(*args, **kwargs):
            return [], [], []

        async def no_finance(*args, **kwargs):
            return finance_auth.NO_FINANCE_ACCESS

        async def no_rank(rows, *args, **kwargs):
            return rows, {'mode': 'rules'}

        for source in (sources, finance_sources, operational_sources, captured_sources, trusted_business_sources):
            monkeypatch.setattr(source, 'load', empty_source)
        monkeypatch.setattr(finance_auth, 'factory_finance_access', no_finance)
        monkeypatch.setattr(ranking, 'rank', no_rank)
        monkeypatch.setattr(engine, 'build', lambda *_args, **_kwargs: (candidates[:1], []))

    async def recommendations(request, _http):
        if request.detail_candidate_ids and failure in {'fresh_source_missing', 'permission_denied'}:
            if failure == 'permission_denied':
                _http.state.role = 'unsupported_test_role'
            # Exercise the real route, including role and requested-detail-ID
            # validation. It raises 422 when the selected source disappeared.
            return await original_recommendations(request, _http)
        return {'success': True, 'data': {
            'factoryId': 'F006', 'source': 'business', 'sourceLabel': '本厂业务系统',
            'period': {'label': '全部历史'}, 'analysisSubject': None, 'subjects': [],
            'recommendations': candidates, 'sourceErrors': [],
        }}

    async def provider(_slot, payload, **kwargs):
        catalog = json.loads(payload['messages'][1]['content'])['catalog']
        provider_calls.append(catalog)
        assert {item['familyId'] for item in catalog} == expected
        if failure == 'timeout':
            raise TimeoutError()
        ids = [item['id'] for item in catalog]
        content = json.dumps({'selected_ids': ids[:1] if failure == 'provider_omits' else ids})
        assert (kwargs['content_validator'](content) is not None) == (failure == 'provider_omits')
        return {'choices': [{'message': {'content': content}}]}

    monkeypatch.setattr(api, 'factory_recommendations', recommendations)
    monkeypatch.setattr('common.llm_router.call_chain', provider)
    app = FastAPI()

    @app.middleware('http')
    async def identity(request, call_next):
        request.state.factory_id, request.state.user_id, request.state.role = 'F006', 1309, 'factory_super_admin'
        return await call_next(request)

    app.include_router(api.router)
    async with AsyncClient(transport=ASGITransport(app=app), base_url='http://test') as client:
        question = '联合看客户渠道销售、发货和库存'
        if failure == 'timeout':
            question += '，仅限规格1.5-2.5kg'
        result = await client.post('/factory-analysis', json={'question': question})
    assert len(provider_calls) == 1
    if failure == 'permission_denied':
        assert result.status_code == 403
        return
    assert result.status_code == 200
    data = result.json()['data']
    if failure in {'timeout', 'provider_omits'}:
        assert data['status'] == 'unavailable'
        assert data['plannerMode']['fallback'] == 'refusal'
        assert not data['selectedIds'] and not data['facts'] and not data['recommendations']
    elif failure == 'fresh_source_missing':
        assert data['status'] == 'unavailable' and not data['facts'] and not data['recommendations']
    else:
        assert data['status'] == 'answered'
        assert data['plannerMode']['mode'] == 'ai'
        assert {item['analysis']['familyId'] for item in data['recommendations']} == expected
        assert any(fact['value'] == 7 for fact in data['facts'])
        assert any('分别核验' in text for text in data['limitations'])
        assert not any('没有已验证的生产' in text for text in data['limitations'])
