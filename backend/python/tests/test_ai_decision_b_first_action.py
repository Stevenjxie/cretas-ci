import asyncio
import logging
from unittest.mock import AsyncMock

import pytest

from ai.matcher import fallback_combo as fc
from common import llm_router


@pytest.fixture
def upstream(monkeypatch):
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)
    monkeypatch.delenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', raising=False)
    intent = AsyncMock(return_value={'X': .65, fc.CLARIFY_KEY: .25, fc.NONE_KEY: .1})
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
    assert result.outcome == 'EXECUTE' and result.clarify_p == .25 and result.act == 'PAGE'
    assert upstream[2].await_count == 1 and 'aliyun_act' in result.failures


def test_invalid_tier_warns_once(monkeypatch, upstream, caplog):
    monkeypatch.setenv('AI_DECISION_ACTION_PRIMARY', 'b')
    with caplog.at_level(logging.WARNING):
        result = run(upstream, 'invalid')
    assert result.outcome == 'EXECUTE'
    assert sum('Invalid decision ask tier' in r.message for r in caplog.records) == 1
