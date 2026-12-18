import asyncio
import datetime
import importlib.util
import json
import sqlite3
from contextlib import closing
from pathlib import Path

import httpx
import pytest

from ai.matcher.decision import DecisionMatcher, WriteRequest
from common import stage_decision as stage
from common import llm_router as router
from ai.matcher import fallback_combo as fallback


@pytest.fixture
def stage_env(monkeypatch, tmp_path, aliyun_enabled_offline):
    monkeypatch.setenv('LLM_ALIYUN_ENABLED', '0')
    monkeypatch.delenv('STAGE_DECISION_TIMEOUT_S', raising=False)
    monkeypatch.delenv('STAGE_DECISION_TURN_BUDGET_S', raising=False)
    monkeypatch.setenv('STAGE_DECISION_PROVIDER', 'aliyun_c_vl/glm-5.4')
    monkeypatch.setenv('STAGE_DECISION_CAP', '60')
    monkeypatch.setenv('STAGE_DECISION_COUNTER', str(tmp_path / 'counter.db'))
    monkeypatch.setenv('AI_DECISION_GLM_ENABLED', '1')
    monkeypatch.setenv('LLM_ALIYUN_DECISION_ENABLED', '0')
    monkeypatch.setenv('LLM_ALIYUN_C_API_KEY', 'mock')
    return tmp_path / 'counter.db'


ROWS = [{'intent_code': 'ORDER_LIST', 'intent_name': '订单列表', 'description': '查订单'}]


@pytest.fixture
def transport(stage_env, monkeypatch, egress_as_factory_request):
    monkeypatch.setattr(router, '_today', lambda: datetime.date(2026, 12, 18))
    monkeypatch.setattr(router, '_paid_provider_enabled', lambda account: True)
    monkeypatch.setattr(router, '_CB_FAILURES', {})
    monkeypatch.setattr(router, '_CB_LAST_FAIL', {})
    monkeypatch.setattr(router, '_quota_should_skip', lambda key: False)
    monkeypatch.setattr(router, '_quota_record_success', lambda key: None)
    calls = []

    class Client:
        def __init__(self, account):
            self.account = account

        async def post(self, url, *, headers, timeout, **kwargs):
            payload = kwargs['json']
            name = 'shortlist'
            result = {'candidates': ['ORDER_LIST', 'NOT_VISIBLE']}
            if 'response_format' in payload:
                questions = json.loads(payload['messages'][0]['content'])['questions']
                name, = questions
                winner = {'purpose': 'WRITE_REQUEST', 'purpose_write_intent': 'ADD',
                          'intent': 'ORDER_LIST', 'act': 'NEW_TASK'}[name]
                result = {'probabilities': {k: float(k == winner) for k in questions[name]['criteria']}}
            calls.append((name, self.account, payload['model'], timeout.read))
            return httpx.Response(200, json={'choices': [{'message': {'content': json.dumps(result)}}]})

    monkeypatch.setattr(router, '_client_for', Client)
    return calls


@pytest.mark.parametrize('setting,expected', [(None, 15), ('12.5', 12.5), ('99', 20), ('nan', 15),
                                               ('inf', 15), ('0', 15), ('invalid', 15)])
@pytest.mark.asyncio
async def test_stage_steps_use_reserved_glm_budget(stage_env, transport, monkeypatch, setting, expected):
    if setting is not None:
        monkeypatch.setenv('STAGE_DECISION_TIMEOUT_S', setting)
    matcher = DecisionMatcher(timeout_s=0.01)
    assert not router.decision_choice_enabled()
    assert await matcher.shortlist('test', 'role', ROWS) == ['ORDER_LIST']
    assert await matcher.request_purpose('test', 'role', [], {'ADD': '新增'}) == WriteRequest('ADD')
    result = await fallback.run_fallback(matcher, 'test', 'role', ROWS, [], {'ORDER_LIST': 'READ'},
                                         fallback.FallbackThresholds())
    assert result.intent == 'ORDER_LIST'
    assert transport == [(name, 'aliyun_c_vl', 'glm-5.4', pytest.approx(expected, abs=0.1))
                         for name in ('shortlist', 'purpose', 'purpose_write_intent', 'intent', 'act')]
    assert router._request_chain(router.SLOT.DECISION, None) == []
    with closing(sqlite3.connect(stage_env)) as db:
        assert db.execute('SELECT count FROM calls').fetchall() == [(5,)]


@pytest.mark.asyncio
@pytest.mark.parametrize('setting,seconds', [(None, 45), ('100', 60), ('4.5', 4.5),
                                             ('nan', 45), ('0', 45), ('bad', 45)])
async def test_match_shares_one_deadline_across_tasks(stage_env, transport, monkeypatch, setting, seconds):
    from types import SimpleNamespace
    from ai import api
    from ai.dto import IntentMatchRequest, IntentMatchResultDto

    if setting is not None:
        monkeypatch.setenv('STAGE_DECISION_TURN_BUDGET_S', setting)
    now = 100.0
    monkeypatch.setattr(stage, 'monotonic', lambda: now)
    matcher = DecisionMatcher(timeout_s=0.01)

    async def match(request, body):
        nonlocal now
        now += seconds - 2.5
        await asyncio.gather(matcher.shortlist('test', 'role', ROWS),
                             router.call_aliyun_decision_choice('test', [('ORDER_LIST', '订单列表')]))
        now += 2
        await router.call_aliyun_decision_choice('test', [('NEW_TASK', 'new')], name='act')
        now += 0.5
        with monkeypatch.context() as patch:
            patch.setattr(stage, 'reserve', lambda: pytest.fail('reserved after deadline'))
            with pytest.raises(router.LLMChainExhausted, match='stage_decision_turn_exhausted'):
                await router.call_stage_shortlist({}, lambda _: None)
            with pytest.raises(router.LLMChainExhausted, match='stage_decision_turn_exhausted'):
                await router.call_aliyun_decision_choice('test', [('NONE', 'none')], name='read_set')
        return IntentMatchResultDto.empty(userInput=body.query)

    monkeypatch.setattr(api, '_do_match', match)
    request = SimpleNamespace(state=SimpleNamespace(auth_method='internal', factory_id='F006'), headers={})
    body = IntentMatchRequest(query='test', factoryId='F006', userId='u', role='operator', businessType='FACTORY')
    assert (await api.match_intent(request, body))['success']
    assert stage.remaining_s(15) == 15
    assert len(transport) == 3
    assert {name: value for name, _, _, value in transport} == pytest.approx(
        {'shortlist': 2.5, 'intent': 2.5, 'act': 0.5}, abs=0.05)
    with closing(sqlite3.connect(stage_env)) as db:
        assert db.execute('SELECT count FROM calls').fetchall() == [(3,)]


@pytest.mark.asyncio
async def test_stage_choice_overrides_short_caller_timeout(transport):
    result = await router.call_aliyun_decision_choice('test', [('ORDER_LIST', '订单列表')], timeout=0.2)
    assert result == {'ORDER_LIST': 1.0}
    assert transport == [('intent', 'aliyun_c_vl', 'glm-5.4', pytest.approx(15, abs=0.1))]


@pytest.mark.asyncio
async def test_shortlist_timeout_spends_last_reservation(stage_env, transport, monkeypatch):
    for _ in range(59):
        stage.reserve()

    async def timeout(*args, **kwargs):
        transport.append(kwargs['json']['model'])
        raise asyncio.TimeoutError()

    monkeypatch.setattr(router._client_for, 'post', timeout)
    matcher = DecisionMatcher()
    assert await matcher.shortlist('test', 'role', ROWS) is None
    assert router._CHOICE_PAIR.get() is None
    with closing(sqlite3.connect(stage_env)) as db:
        assert db.execute('SELECT count FROM calls').fetchall() == [(60,)]
    assert await matcher.shortlist('test', 'role', ROWS) is None
    with pytest.raises(router.LLMChainExhausted, match='decision_cap_hit'):
        await router.call_aliyun_decision_choice('test', [('A', 'a')])
    assert transport == ['glm-5.4']


@pytest.mark.asyncio
async def test_incomplete_stage_refuses_shortlist(stage_env, transport, monkeypatch):
    monkeypatch.delenv('STAGE_DECISION_CAP')
    assert await DecisionMatcher().shortlist('test', 'role', ROWS) is None
    assert transport == [] and not stage_env.exists()


def test_counter_limit_reset_and_failure(stage_env, monkeypatch):
    for _ in range(60):
        stage.reserve()
    with pytest.raises(RuntimeError, match='decision_cap_hit'):
        stage.reserve()
    with sqlite3.connect(stage_env) as db:
        db.execute("UPDATE calls SET day='2000-01-01'")
    stage.reserve()
    monkeypatch.setenv('STAGE_DECISION_COUNTER', str(stage_env / 'bad'))
    with pytest.raises(RuntimeError, match='counter_unavailable'):
        stage.reserve()


def test_accounts_and_router_guard(stage_env, monkeypatch):
    monkeypatch.setenv('LLM_ALIYUN_A_API_KEY', 'mock')
    monkeypatch.setenv('LLM_ALIYUN_B_API_KEY', 'mock')
    assert router._glm_accounts() == ['aliyun_c_vl']
    token = router._CHOICE_PAIR.set(('aliyun_c_vl', 'glm-5.4'))
    try:
        assert router._request_chain(router.SLOT.DECISION, None) == [('aliyun_c_vl', 'glm-5.4')]
        monkeypatch.delenv('STAGE_DECISION_CAP')
        assert router._request_chain(router.SLOT.DECISION, None) == []
        assert router._glm_accounts() == []
    finally:
        router._CHOICE_PAIR.reset(token)
    monkeypatch.delenv('STAGE_DECISION_PROVIDER')
    assert router._glm_accounts() == ['aliyun_a_vl', 'aliyun_c_vl', 'aliyun_b_vl']


def test_cap_hit_has_no_fallback(stage_env, monkeypatch):
    for _ in range(60):
        stage.reserve()
    async def forbidden(*args, **kwargs):
        pytest.fail('another provider was called')
    monkeypatch.setattr(router, '_typed_choice', forbidden)
    monkeypatch.setattr(fallback, 'qwen_act', forbidden)
    monkeypatch.setattr(fallback, 'aliyun_act', forbidden)
    async def intent(*args, **kwargs):
        return await router.call_aliyun_decision_choice('state', [('a', 'A')])
    monkeypatch.setattr(fallback, 'aliyun_intent', intent)
    result = asyncio.run(fallback.run_fallback(None, 'query', 'role', [], [], {}, fallback.FallbackThresholds()))
    assert result.reason == 'decision_cap_hit'
    assert result.intent is None


def test_registry_assert_rejects_always_on_glm(monkeypatch):
    script = Path(__file__).resolve().parents[3] / 'scripts/stage/decision-check.py'
    spec = importlib.util.spec_from_file_location('stage_decision_check', script)
    check = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(check)
    monkeypatch.delenv('AI_DECISION_GLM_ENABLED', raising=False)
    monkeypatch.delenv('STAGE_DECISION_PROVIDER', raising=False)
    check.assert_registry(router)
    monkeypatch.setattr(router, '_decision_pool', lambda: [('aliyun_c_vl', 'glm-5.4')])
    with pytest.raises(AssertionError):
        check.assert_registry(router)


def test_incomplete_stage_config_blocks_purpose_even_with_cloud(stage_env, monkeypatch):
    from ai.matcher.decision import DecisionMatcher
    monkeypatch.delenv('STAGE_DECISION_CAP')
    assert stage.requested() and not stage.enabled()
    for name in ('decision_cloud_enabled', 'decision_choice_available', 'aliyun_decision_enabled'):
        monkeypatch.setattr(router, name, lambda: True)

    async def forbidden(*args, **kwargs):
        pytest.fail('incomplete stage configuration must not call a provider')

    monkeypatch.setattr(router, 'call_decision_choice', forbidden)
    monkeypatch.setattr(router, 'call_aliyun_decision_choice', forbidden)
    assert asyncio.run(DecisionMatcher()._request_purpose_workspace('test', 'role', [])) is None


def test_purpose_stage_choice_when_cloud_disabled(stage_env, monkeypatch):
    from ai.matcher.decision import DecisionMatcher, RequestPurpose
    calls = []
    async def choice(state, options, **kwargs):
        calls.append(kwargs['name'])
        return {value: float(value == RequestPurpose.CURRENT.value) for value, _ in options}
    monkeypatch.setattr(router, 'call_aliyun_decision_choice', choice)
    monkeypatch.setattr(router, 'decision_choice_available', lambda: False)
    result = asyncio.run(DecisionMatcher()._request_purpose_workspace('test', 'role', []))
    assert result == RequestPurpose.CURRENT
    assert calls == ['purpose']
