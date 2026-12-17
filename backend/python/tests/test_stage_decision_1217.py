import asyncio
import importlib.util
import sqlite3
from pathlib import Path

import pytest

from common import stage_decision as stage
from common import llm_router as router
from ai.matcher import fallback_combo as fallback


@pytest.fixture
def stage_env(monkeypatch, tmp_path):
    monkeypatch.setenv('STAGE_DECISION_PROVIDER', 'aliyun_c_vl/glm-5.4')
    monkeypatch.setenv('STAGE_DECISION_CAP', '60')
    monkeypatch.setenv('STAGE_DECISION_COUNTER', str(tmp_path / 'counter.db'))
    monkeypatch.setenv('AI_DECISION_GLM_ENABLED', '1')
    monkeypatch.setenv('LLM_ALIYUN_DECISION_ENABLED', '0')
    monkeypatch.setenv('LLM_ALIYUN_C_API_KEY', 'mock')
    return tmp_path / 'counter.db'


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
