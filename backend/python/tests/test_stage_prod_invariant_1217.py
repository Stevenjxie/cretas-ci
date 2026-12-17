"""Compare flag-off behavior against the pre-stage implementation, offline.

After an approved production routing change, review the flag-off diff, pin BASE
to the reviewed commit, update explicit expectations and rerun the mutations.
"""
import ast
import asyncio
import subprocess
from pathlib import Path
from types import SimpleNamespace

import pytest

from ai import legacy_exit_metrics as metrics
from ai.matcher import decision, fallback_combo as fallback
from common import llm_router as router, stage_decision

BASE = '2b4f9f9f96'
ROOT = Path(__file__).resolve().parents[3]


def base_function(module, path, name, cls=None):
    source = subprocess.check_output(['git', 'show', f'{BASE}:{path}'], cwd=ROOT, text=True, encoding='utf-8')
    tree = ast.parse(source)
    body = next(n.body for n in tree.body if isinstance(n, ast.ClassDef) and n.name == cls) if cls else tree.body
    node = next(n for n in body if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef)) and n.name == name)
    node.decorator_list = []
    namespace = dict(module.__dict__)
    exec(compile(ast.fix_missing_locations(ast.Module(body=[node], type_ignores=[])), path, 'exec',
                 flags=__import__('__future__').annotations.compiler_flag), namespace)
    return namespace[name]


@pytest.fixture(autouse=True)
def flag_off(monkeypatch):
    for name in ('STAGE_DECISION_PROVIDER', 'STAGE_DECISION_CAP', 'STAGE_DECISION_COUNTER'):
        monkeypatch.delenv(name, raising=False)
    # A timeout setting alone must not activate the stage-only code.
    monkeypatch.setenv('STAGE_DECISION_TIMEOUT_S', '27')
    monkeypatch.setenv('STAGE_DECISION_TURN_BUDGET_S', '1')

    def forbidden(*args, **kwargs):
        pytest.fail('flag-off path accessed stage budget, counter or HTTP')

    monkeypatch.setattr(stage_decision, 'timeout_s', forbidden)
    monkeypatch.setattr(stage_decision, 'monotonic', forbidden)
    monkeypatch.setattr(stage_decision, 'reserve', forbidden)
    monkeypatch.setattr(router, '_client_for', forbidden)


@pytest.mark.asyncio
async def test_match_intent_ignores_stage_budget_without_provider(monkeypatch):
    from ai import api
    from ai.dto import IntentMatchRequest, IntentMatchResultDto

    async def match(request, body):
        return IntentMatchResultDto.empty(userInput=body.query)

    monkeypatch.setattr(api, '_do_match', match)
    old = base_function(api, 'backend/python/ai/api.py', 'match_intent')
    request = SimpleNamespace(state=SimpleNamespace(auth_method='internal', factory_id='F006'), headers={})
    body = IntentMatchRequest(query='test', factoryId='F006', userId='u', role='operator', businessType='FACTORY')
    expected = await old(request, body)
    assert expected['success']
    assert await api.match_intent(request, body) == expected


@pytest.mark.asyncio
async def test_stage_only_entrypoints_refuse_without_provider():
    with pytest.raises(router.LLMChainExhausted, match='stage_decision_not_configured'):
        router._reserve_stage_decision()
    with pytest.raises(router.LLMChainExhausted, match='stage_decision_not_configured'):
        await router.call_stage_shortlist({}, lambda _: None)
    assert router._CHOICE_PAIR.get() is None


@pytest.mark.parametrize('paid', [False, True])
def test_luna_enabled_matches_base(monkeypatch, paid):
    monkeypatch.setattr(router, '_paid_provider_enabled', lambda account: paid)
    old = base_function(router, 'backend/python/common/llm_router.py', 'decision_choice_enabled')
    assert router.decision_choice_enabled() == old() == paid


@pytest.mark.asyncio
@pytest.mark.parametrize('native', [None, ['A']])
async def test_shortlist_matches_base(monkeypatch, native):
    old = base_function(decision, 'backend/python/ai/matcher/decision.py', 'shortlist', 'DecisionMatcher')
    matcher = decision.DecisionMatcher()
    calls = []

    async def luna(*args):
        calls.append('luna')
        return native

    async def chain(slot, payload, **kwargs):
        calls.append((slot, payload, kwargs['timeout'], kwargs['total_timeout'],
                      kwargs['content_validator']('invalid')))
        return {'choices': [{'message': {'content': '{"candidates":["A"]}'}}]}

    monkeypatch.setattr(matcher, '_shortlist_native', luna)
    monkeypatch.setattr(router, 'call_chain', chain)
    args = ('test', 'role', [{'intent_code': 'A', 'intent_name': 'a'}])
    assert await old(matcher, *args) == ['A']
    expected = list(calls)
    calls.clear()
    assert await matcher.shortlist(*args) == ['A']
    assert calls == expected
    assert calls[0] == 'luna'
    if native is None:
        assert calls[1][0] == router.SLOT.DECISION
        assert calls[1][2:] == (6.0, 6.0, 'bad_shortlist_json')
    else:
        assert len(calls) == 1


@pytest.mark.asyncio
@pytest.mark.parametrize('writes', [None, {'ADD': '新增'}])
async def test_request_purpose_order_and_deadline_match_base(monkeypatch, writes):
    old = base_function(decision, 'backend/python/ai/matcher/decision.py', 'request_purpose', 'DecisionMatcher')
    matcher = decision.DecisionMatcher()
    calls = []

    async def choice(*args, deadline=None):
        calls.append(('choice', deadline is not None))
        return None

    async def generate(payload, **kwargs):
        calls.append(('generate', decision.CALL_BUDGET.get() is not None))
        return {'choices': [{'message': {'content': '{"purpose":"CURRENT"}'}}]}

    monkeypatch.setattr(router, 'decision_choice_available', lambda: False)
    monkeypatch.setattr(matcher, '_request_purpose_workspace', choice)
    monkeypatch.setattr(matcher, '_call', generate)
    args = ('test', 'role', [], writes)
    assert await old(matcher, *args) == decision.RequestPurpose.CURRENT
    expected = list(calls)
    calls.clear()
    assert await matcher.request_purpose(*args) == decision.RequestPurpose.CURRENT
    assert calls == expected == ([('generate', False)] if writes else [('choice', True), ('generate', True)])


def test_router_flag_off_matches_base(monkeypatch):
    path = 'backend/python/common/llm_router.py'
    monkeypatch.setenv('AI_DECISION_GLM_ENABLED', '1')
    monkeypatch.setattr(router, '_provider_config', lambda account: ('https://example.invalid', 'mock'))
    for name in ('_glm_accounts', '_request_chain', '_refuse_reason'):
        old = base_function(router, path, name)
        new = getattr(router, name)
        args = {'_glm_accounts': [()], '_request_chain': [(router.SLOT.DECISION, None), (router.SLOT.CHAT, None)],
                '_refuse_reason': [('aliyun_c_vl', 'glm-5.4'), ('aliyun_b_vl', 'decision-model'), ('local_canada', 'qwen3:8b')]}[name]
        for arg in args:
            assert new(*arg) == old(*arg)


@pytest.mark.parametrize('account', ['aliyun_a_vl', 'aliyun_c_vl'])
def test_glm_decision_guard_flag_off_matches_base(monkeypatch, account):
    monkeypatch.setattr(router, 'glm_choice_enabled', lambda: True)
    old = base_function(router, 'backend/python/common/llm_router.py', '_refuse_reason')
    pair = (account, 'glm-5.4')
    token = router._CHOICE_PAIR.set(pair)
    try:
        expected = old(*pair, fallback_slot='decision')
        assert expected != 'choice_only'
        assert router._refuse_reason(*pair, fallback_slot='decision') == expected
    finally:
        router._CHOICE_PAIR.reset(token)


@pytest.mark.asyncio
async def test_purpose_chain_matches_base_and_keeps_b(monkeypatch):
    old = base_function(decision, 'backend/python/ai/matcher/decision.py', '_request_purpose_workspace', 'DecisionMatcher')
    old_choice = base_function(router, 'backend/python/common/llm_router.py', 'call_aliyun_decision_choice')
    monkeypatch.setattr(router, 'decision_choice_available', lambda: True)
    monkeypatch.setattr(router, 'aliyun_decision_enabled', lambda: True)
    monkeypatch.setattr(router, 'decision_cloud_enabled', lambda: True)
    monkeypatch.setattr(router, 'glm_choice_enabled', lambda: True)
    monkeypatch.setattr(router, '_glm_accounts', lambda: [])
    monkeypatch.setattr(router, 'time', SimpleNamespace(monotonic=lambda: 100.0))
    from common import ai_level_context
    monkeypatch.setattr(ai_level_context, 'configured_chain', lambda slot: None)
    calls = []
    budgets = []
    async def luna(*args, **kwargs):
        budgets.append(kwargs['timeout'])
        calls.append(('luna', 'choice'))
        raise RuntimeError('offline')
    async def pair(pair, *args, **kwargs):
        budgets.append(kwargs['timeout'])
        calls.append(pair)
        raise router.LLMChainExhausted('offline', ['offline'])
    async def local(state, choices, **kwargs):
        budgets.append(kwargs['timeout'])
        calls.append(('local', 'choice'))
        return {value: float(value == 'CURRENT') for value, _ in choices}
    monkeypatch.setattr(router, 'call_decision_choice', luna)
    monkeypatch.setattr(router, '_call_aliyun_decision_pair', pair)
    monkeypatch.setattr(router, 'local_choice', local)
    def no_network(*args, **kwargs):
        pytest.fail('unexpected HTTP client access')
    monkeypatch.setattr(router, 'get_llm_http_client', no_network)
    async def run(purpose, choice):
        calls.clear()
        monkeypatch.setattr(router, 'call_aliyun_decision_choice', choice)
        result = await purpose(decision.DecisionMatcher(), 'test', 'role', [])
        return result, list(calls)
    current_choice = router.call_aliyun_decision_choice
    old.__globals__.update(decision.__dict__)
    old_choice.__globals__.update(router.__dict__)
    baseline = await run(old, old_choice)
    current = await run(decision.DecisionMatcher._request_purpose_workspace, current_choice)
    assert current == baseline
    assert budgets == [2.0] * 8  # Luna/B/C/local, first the base and then the current code.
    assert current[1] == [('luna', 'choice'), ('aliyun_b_vl', 'decision-model'),
                          ('aliyun_c_vl', 'decision-model'), ('local', 'choice')]
    monkeypatch.setattr(router, 'decision_cloud_enabled', lambda: False)
    assert await run(old, old_choice) == await run(decision.DecisionMatcher._request_purpose_workspace, current_choice) == (None, [])


@pytest.mark.asyncio
async def test_fallback_and_failure_classification_match_base(monkeypatch):
    old = base_function(fallback, 'backend/python/ai/matcher/fallback_combo.py', 'run_fallback')
    old_reason = base_function(fallback, 'backend/python/ai/matcher/fallback_combo.py', '_reason')
    old_note = base_function(metrics, 'backend/python/ai/legacy_exit_metrics.py', 'note_decision_failure')
    trace = {}
    monkeypatch.setattr(metrics, 'get_decision_trace', lambda: trace)
    old_note.__globals__.update(metrics.__dict__)
    error = router.LLMChainExhausted('test', ['decision_cap_hit'])
    old_note(error)
    expected = dict(trace)
    trace.clear()
    metrics.note_decision_failure(error)
    assert trace == expected == {'_degraded_reason': 'ROUTES_EXHAUSTED'}
    assert fallback._reason(error) == old_reason(error)
    monkeypatch.setattr(router, 'decision_cloud_enabled', lambda: False)
    monkeypatch.setattr(router, 'aliyun_decision_enabled', lambda: False)
    async def fail(*args, **kwargs):
        raise LookupError('offline')
    timeouts = []
    async def record_intent(*args):
        timeouts.append(args[-1])
        raise LookupError('offline')
    monkeypatch.setattr(fallback, 'aliyun_intent', record_intent)
    monkeypatch.setattr(fallback, 'qwen_act', fail)
    old.__globals__.update(fallback.__dict__)
    class Matcher:
        choose_qwen = staticmethod(fail)
    thresholds = fallback.FallbackThresholds()
    args = (Matcher(), 'test', 'role', [], [], {}, thresholds)
    a, b = await old(*args), await fallback.run_fallback(*args)
    assert thresholds.aliyun_timeout_s == 2.0
    assert timeouts == [thresholds.aliyun_timeout_s] * 2
    a.timing = b.timing = {}
    assert a == b
