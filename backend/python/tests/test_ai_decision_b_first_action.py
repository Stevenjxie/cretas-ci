import asyncio
import logging
from unittest.mock import AsyncMock

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")

from ai.matcher import fallback_combo as fc
from common import llm_router


@pytest.fixture
def upstream(monkeypatch):
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)
    monkeypatch.delenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', raising=False)
    intent = AsyncMock(return_value=llm_router.DecisionChoiceDistribution(
        {'X': .65, fc.CLARIFY_KEY: .25, fc.NONE_KEY: .1}, 'b'))
    b_act = AsyncMock(return_value={'NEW_TASK': .9, 'NEED_CLARIFY': .01})
    q_act = AsyncMock(return_value={'NEW_TASK': .8, 'NEED_CLARIFY': .21})
    monkeypatch.setattr(fc, 'aliyun_intent', intent)
    monkeypatch.setattr(fc, 'aliyun_act', b_act)
    monkeypatch.setattr(fc, 'qwen_act', q_act)
    matcher = type('Matcher', (), {})()
    matcher.choose_qwen = AsyncMock(return_value={'X': .8, fc.CLARIFY_KEY: .1})
    return intent, b_act, q_act, matcher


def run(upstream, tier=None):
    return asyncio.run(fc.run_fallback(upstream[3], 'input', 'operator', [{'intent_code': 'X'}], [],
                                       {'X': 'READ'}, fc.FallbackThresholds(), ask_policy=tier))


def test_qwen_default_is_identical_to_explicit_switch(monkeypatch, upstream):
    monkeypatch.delenv('AI_DECISION_ACTION_PRIMARY', raising=False)
    a = run(upstream)
    assert upstream[0].await_count == 1 and upstream[2].await_count == 1 and upstream[1].await_count == 0
    for mock in upstream[:3]:
        mock.reset_mock()
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'qwen')
    b = run(upstream)
    assert upstream[0].await_count == 1 and upstream[2].await_count == 1 and upstream[1].await_count == 0
    assert (a.hop, a.outcome, a.intent, a.reason, a.clarify_p, a.failures) == (b.hop, b.outcome, b.intent, b.reason, b.clarify_p, b.failures)
    assert b.outcome == 'CLARIFY' and b.clarify_p == .21
    upstream[2].return_value['NEED_CLARIFY'] = .19
    assert run(upstream).outcome == 'EXECUTE'


@pytest.mark.parametrize('prob,tier,outcome', [(.25, 'aggressive', 'EXECUTE'), (.25, 'conservative', 'CLARIFY'),
                                                (.35, 'aggressive', 'CLARIFY'), (.35, 'conservative', 'CLARIFY')])
def test_b_probability_and_tier(monkeypatch, upstream, caplog, prob, tier, outcome):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    upstream[0].return_value[fc.CLARIFY_KEY] = prob
    with caplog.at_level(logging.INFO, logger=fc.__name__):
        result = run(upstream, tier)
    assert result.outcome == outcome and result.clarify_p == prob
    assert result.timing['askSourceBIntent'] == 1 and result.timing['askThresholdMilli'] == (150 if tier == 'conservative' else 300)
    assert upstream[1].await_count == 1 and upstream[2].await_count == 0
    assert f"askSource=b_intent askThreshold={.15 if tier == 'conservative' else .3}" in caplog.text


def test_b_intent_failure_uses_qwen_threshold(monkeypatch, upstream, caplog):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    upstream[0].side_effect = RuntimeError('offline')
    with caplog.at_level(logging.INFO, logger=fc.__name__):
        result = run(upstream, 'aggressive')
    assert result.outcome == 'CLARIFY' and result.hop == 'qwen_only'
    assert result.timing['askSourceQwenAct'] == 1 and result.timing['askThresholdMilli'] == 200
    assert upstream[2].await_count == 1 and upstream[1].await_count == 0
    assert 'askSource=qwen_act askThreshold=0.2' in caplog.text


def test_b_act_failure_uses_qwen_categories_b_probability(monkeypatch, upstream):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    upstream[1].side_effect = RuntimeError('offline')
    upstream[2].return_value = {'PAGE': .8, 'NEED_CLARIFY': .9}
    result = run(upstream, 'aggressive')
    assert result.outcome == 'EXECUTE' and result.clarify_p == .25 and result.act == 'NEW_TASK'
    assert upstream[2].await_count == 1 and 'aliyun_act' in result.failures
    upstream[2].return_value = {'PAGE': .9, 'NEED_CLARIFY': .8}
    assert run(upstream, 'aggressive').act == 'PAGE'


def test_invalid_tier_warns_once(monkeypatch, upstream, caplog):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    with caplog.at_level(logging.WARNING):
        result = run(upstream, 'invalid')
    assert result.outcome == 'EXECUTE'
    assert sum('Invalid decision ask tier' in r.message for r in caplog.records) == 1


def test_clarify_act_winner_does_not_promote_cancel(monkeypatch, upstream):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    upstream[1].return_value = {'NEED_CLARIFY': .5, 'CANCEL': .3, 'NEW_TASK': .2}
    result = run(upstream)
    assert result.outcome == 'EXECUTE' and result.act == 'NEW_TASK'


@pytest.mark.parametrize('with_candidates', [False, True])
def test_missing_clarify_falls_back_to_qwen(monkeypatch, upstream, with_candidates):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    monkeypatch.setenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', '1' if with_candidates else '0')
    upstream[0].return_value = {'X': .9, fc.NONE_KEY: .1}
    result = run(upstream)
    assert result.hop == 'qwen_only' and result.outcome == 'CLARIFY'
    assert result.timing['askSourceQwenAct'] == 1 and result.timing['askThresholdMilli'] == 200
    assert upstream[3].choose_qwen.await_count == 1 and upstream[2].await_count == 1
    assert upstream[1].await_count == 0
    if with_candidates:
        assert upstream[2].await_args.kwargs['candidates'] == [{'intent_code': 'X'}]


def test_b_with_candidates_keeps_b_first(monkeypatch, upstream):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    monkeypatch.setenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', '1')
    result = run(upstream, 'conservative')
    assert result.outcome == 'CLARIFY' and result.timing['askSourceBIntent'] == 1
    assert upstream[1].await_count == 1 and upstream[2].await_count == 0


@pytest.mark.parametrize('answer', ['b', 'c'])
def test_actual_workspace_is_recorded(monkeypatch, upstream, caplog, answer):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    # Exercise the actual B -> C router and carry its result through run_fallback.
    async def pair(pair, *args, **kwargs):
        if pair == llm_router.ALIYUN_B_DECISION_PAIR and answer == 'c':
            raise llm_router.LLMChainExhausted('test', ['unavailable'])
        return {'X': .7, fc.CLARIFY_KEY: .2, fc.NONE_KEY: .1}
    monkeypatch.setattr(llm_router, '_call_aliyun_decision_pair', pair)
    async def intent(*args, **kwargs):
        return await llm_router.call_aliyun_decision_choice('state', [('X', 'x')])
    monkeypatch.setattr(fc, 'aliyun_intent', intent)
    with caplog.at_level(logging.INFO, logger=fc.__name__):
        result = run(upstream)
    assert result.timing['askSource' + answer.upper() + 'Intent'] == 1
    assert f'askSource={answer}_intent' in caplog.text


@pytest.mark.parametrize('requested,global_policy,threshold,asked', [
    ('CONSERVATIVE', 'factory', 150, True),
    (None, 'factory', 300, False),
    ('AGGRESSIVE', 'v3', 150, True),
    ('CONSERVATIVE', 'v4', 300, False),
])
def test_orchestrator_passes_resolved_tier(monkeypatch, upstream, requested, global_policy, threshold, asked):
    from ai.config import AIConfig
    from ai.orchestrator import Orchestrator
    from ai.matcher.decision import RequestPurpose
    from tests.test_ai_decision_ask_policy_tiers import Matcher, Empty, LegacyMustNotRun, ROWS, CODES

    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    upstream[0].return_value = llm_router.DecisionChoiceDistribution(
        {CODES[0]: .7, fc.CLARIFY_KEY: .2, fc.NONE_KEY: .1}, 'b')
    matcher = Matcher()
    matcher.choose_luna = AsyncMock(return_value=None)
    matcher.request_purpose = AsyncMock(return_value=RequestPurpose.CURRENT)
    orch = Orchestrator(semantic_matcher=Empty(), classifier_matcher=Empty(), llm_matcher=LegacyMustNotRun(),
                        decision_matcher=matcher, candidate_retriever=Empty(),
                        config=AIConfig(decision_business_types='FACTORY', decision_special_options=True,
                                        decision_fallback='combo', decision_luna_policy=global_policy))
    result = asyncio.run(orch.match('query', 'F_TEST', 'FACTORY', '7', 'warehouse_worker', ROWS, [], 0.0,
                                    ask_policy=requested))
    assert result.timingMs['askThresholdMilli'] == threshold
    assert result.requiresConfirmation is asked
    assert result.timingMs['askSourceBIntent'] == 1
