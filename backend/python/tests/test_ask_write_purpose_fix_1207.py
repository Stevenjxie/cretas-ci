"""Real HTTP entry with model I/O stubbed; no network or business execution."""
import logging

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from ai import api, registry
from ai.config import AIConfig
from ai.db import IntentSnapshot, _is_write_row
from ai.matcher import fallback_combo as fc
from ai.matcher.decision import DecisionMatcher
from ai.orchestrator import Orchestrator
from common.llm_router import LLMChainExhausted
from common import llm_router

WRITE = 'SALES_NEED_CREATE'
PURCHASE = 'PROCUREMENT_ORDER_CREATE'
READ = 'CUSTOMER_PRIORITY_QUERY'
ROWS = [dict(id=str(i), intent_code=code, intent_name=code, description=code, keywords=None,
             intent_category='SALES', business_type='FACTORY', factory_id=None, is_active=True,
             sensitivity_level='HIGH' if code in (WRITE, PURCHASE) else 'LOW')
        for i, code in enumerate((WRITE, PURCHASE, READ), 1)]


class Retriever:
    async def match(self, *args, **kwargs):
        from types import SimpleNamespace
        return [SimpleNamespace(intentCode=r['intent_code']) for r in ROWS]


def entry(monkeypatch, distribution, *, query, mode=None, act=0.3775, purpose='ok', router_failure=False, details=None, workspace_pick='CURRENT', write_pick=PURCHASE, choice_calls=None):
    assert _is_write_row(ROWS[0]) and _is_write_row(ROWS[1]) and not _is_write_row(ROWS[2])
    monkeypatch.setattr(api, 'get_current_snapshot', lambda: IntentSnapshot(rows=ROWS))
    monkeypatch.setattr(registry, 'get_registry', lambda: registry.RegistrySnapshot())
    monkeypatch.delenv('AI_DECISION_ACTION_PRIMARY', raising=False)
    monkeypatch.delenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', raising=False)
    matcher = DecisionMatcher()

    async def workspace(state, choices, **kwargs):
        if choice_calls is not None:
            choice_calls.append(list(choices))
        if purpose == 'both_fail':
            raise LLMChainExhausted('workspace', ['account/model: quota_skip'])
        if kwargs['name'] == 'purpose_write_intent' and write_pick is None:
            raise LLMChainExhausted('workspace', ['account/model: quota_skip'])
        picked = write_pick if kwargs['name'] == 'purpose_write_intent' else workspace_pick
        assert picked in dict(choices)
        return {value: float(value == picked) for value, _ in choices}

    async def call(payload, **kwargs):
        if purpose in ('fail', 'both_fail'):
            raise LLMChainExhausted('decision', ['account/model: quota_skip'])
        if purpose == 'bad_json':
            return {'choices': [{'message': {'content': '{bad'}}]}
        return {'choices': [{'message': {'content': '{"purpose":"CURRENT"}'}}]}

    async def shortlist(query, role, visible, history=None):
        return [r['intent_code'] for r in visible]

    async def luna(*args, **kwargs):
        return None

    async def intent(matcher, query, role, options, history, notes, timeout):
        if purpose == 'both_fail':
            raise LLMChainExhausted('decision', ['account/model: quota_skip'])
        return {r['intent_code']: distribution.get(r['intent_code'], 0) for r in options} | {'__NONE__': 0, '__CLARIFY__': 0}

    async def action(*args, **kwargs):
        return {'NEW_TASK': 1-act, 'NEED_CLARIFY': act}

    monkeypatch.setattr(llm_router, 'decision_choice_available', lambda: False)
    monkeypatch.setattr(llm_router, 'call_aliyun_decision_choice', workspace)
    if router_failure:
        async def exhausted(slot, payload, **kwargs):
            assert slot == llm_router.SLOT.DECISION
            raise LLMChainExhausted('decision', [
                'aliyun_b_vl/qwen4-max: quota_exhausted',
                'aliyun_b_vl/deepseek-v4.1-flash-1017: quota_exhausted',
                'aliyun_b_vl/kimi-k3.1-pro: quota_exhausted',
                'aliyun_c_vl/kimi: quota_exhausted', 'aliyun_a_vl/kimi: quota_exhausted',
                'aliyun_c_vl/qwen3.8-max-0902: expired'])
        monkeypatch.setattr(llm_router, 'call_chain', exhausted)
    else:
        monkeypatch.setattr(matcher, '_call', call)
    if details is not None:
        original_log = api._log_decision
        def capture(request, body, result, detail):
            details.update(detail or {})
            return original_log(request, body, result, detail)
        monkeypatch.setattr(api, '_log_decision', capture)
    monkeypatch.setattr(matcher, 'shortlist', shortlist)
    monkeypatch.setattr(matcher, 'choose_luna', luna)
    monkeypatch.setattr(fc, 'aliyun_intent', intent)
    monkeypatch.setattr(fc, 'qwen_act', action)
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)
    app = FastAPI()

    @app.middleware('http')
    async def auth(request: Request, call_next):
        request.state.auth_method = 'internal'
        request.state.factory_id = 'F006'
        return await call_next(request)

    app.include_router(api.router)
    retriever = Retriever()
    app.state.ai_orchestrator = Orchestrator(retriever, None, None, decision_matcher=matcher,
        candidate_retriever=retriever, config=AIConfig(decision_business_types='FACTORY',
                                                       decision_special_options=True, decision_fallback='combo'))
    response = TestClient(app).post('/api/ai/intent/match', json={
        'query': query, 'factoryId': 'F006', 'businessType': 'FACTORY', 'userId': 'u',
        'role': 'operator', 'history': [], 'mode': mode}, headers={'X-Factory-Id': 'F006'})
    assert response.status_code == 200, response.text
    return response.json()['data']


@pytest.mark.parametrize('mode', [None, 'EXECUTE', 'OPERATE'])
@pytest.mark.parametrize('code,query', [(WRITE, '创建客户需求'), (PURCHASE, '帮我建一个采购单')])
def test_decisive_write_entry(monkeypatch, code, query, mode):
    data = entry(monkeypatch, {code: .99}, query=query, mode=mode)
    assert data['bestMatch']['intentCode'] == code
    assert data['topCandidates'][0]['intentCode'] == code
    assert not data['requiresConfirmation'] and not data['timingMs'].get('purposeConfirmationOnly')


@pytest.mark.parametrize('distribution,threshold', [({WRITE: .45, READ: .40}, None),
                                                       ({WRITE: .55, READ: .40}, '.5')])
def test_ambiguous_write_clarifies(monkeypatch, distribution, threshold):
    if threshold:
        monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_THRESHOLD', threshold)
    query = '客户需求'
    data = entry(monkeypatch, distribution, query=query, act=.38)
    assert data['requiresConfirmation'] and data['topCandidates'] and data['timingMs'].get('decisionClarify') == 1


def test_decisive_read_still_clarifies(monkeypatch):
    data = entry(monkeypatch, {READ: .99}, query='查询客户优先级')
    assert data['requiresConfirmation'] and data['timingMs'].get('decisionClarify') == 1


def test_switch_off(monkeypatch):
    monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_SKIPS_ASK', '0')
    data = entry(monkeypatch, {WRITE: .99}, query='创建客户需求')
    assert data['requiresConfirmation'] and data['timingMs'].get('decisionClarify') == 1


def test_decisive_margin_env_and_switch_off(monkeypatch):
    monkeypatch.delenv('AI_DECISION_DECISIVE_WRITE_MARGIN', raising=False)
    assert entry(monkeypatch, {WRITE: .92, READ: .5}, query='创建客户需求')['bestMatch']['intentCode'] == WRITE
    monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_MARGIN', '.5')
    assert entry(monkeypatch, {WRITE: .92, READ: .5}, query='创建客户需求')['requiresConfirmation']
    monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_SKIPS_ASK', '0')
    first = entry(monkeypatch, {WRITE: .92, READ: .5}, query='创建客户需求')
    monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_MARGIN', '.01')
    second = entry(monkeypatch, {WRITE: .92, READ: .5}, query='创建客户需求')
    assert first['requiresConfirmation'] and second['requiresConfirmation']
    assert first['bestMatch'] == second['bestMatch'] and first['topCandidates'] == second['topCandidates']


@pytest.mark.parametrize('purpose', ['fail', 'bad_json'])
def test_read_purpose_fallback(monkeypatch, caplog, purpose):
    details = {}
    with caplog.at_level(logging.INFO):
        data = entry(monkeypatch, {READ: .99}, query='最近的入库记录', mode='READ', act=.01, purpose=purpose, details=details)
    assert data['bestMatch']['intentCode'] == READ
    assert 'purpose_parse=workspace_fallback' in caplog.text
    assert any('purpose_source=workspace_decision_fallback' in r.message for r in caplog.records if r.message.startswith('intent_decision_result '))
    assert details['purposeSource'] == 'workspace_decision_fallback'
    assert data['timingMs']['purposeSourceWorkspaceFallback'] == 1
    assert 'request purpose generative unavailable; used workspace purpose' in caplog.text
    assert sum('request purpose generative unavailable; used workspace purpose' in r.message for r in caplog.records) == 1


def test_read_purpose_both_fail(monkeypatch, caplog):
    with caplog.at_level(logging.INFO):
        data = entry(monkeypatch, {READ: .99}, query='最近的入库记录', mode='READ', act=.01, purpose='both_fail')
    assert '系统暂时无法确认您的请求' in str(data)
    assert 'ai_cannot_confirm reason=purpose_unavailable' in caplog.text


def test_generative_source(monkeypatch, caplog):
    details = {}
    with caplog.at_level(logging.INFO):
        data = entry(monkeypatch, {READ: .99}, query='查询客户优先级', mode='READ', act=.01, details=details)
    assert details['purposeSource'] == 'generative'
    assert 'purposeSourceWorkspaceFallback' not in data['timingMs']
    assert any('purpose_source=generative' in r.message for r in caplog.records if r.message.startswith('intent_decision_result '))


@pytest.mark.parametrize('purpose,source', [('fail', 'workspace_decision_fallback'), ('both_fail', 'none')])
def test_dead_generative_chain_real_entry(monkeypatch, caplog, purpose, source):
    import sys
    inventory = 'MATERIAL_BATCH_QUERY'
    monkeypatch.setattr(sys.modules[__name__], 'ROWS', [*ROWS[:2], dict(ROWS[2], intent_code=inventory,
                        intent_name='原料批次查询', description='查原料库存')])
    details = {}
    with caplog.at_level(logging.INFO):
        data = entry(monkeypatch, {inventory: .99}, query='今天原料库存多少', mode='READ', act=.01,
                     purpose=purpose, router_failure=True, details=details)
    assert details['purposeSource'] == source
    assert any('purpose_source=' + source in r.message for r in caplog.records if r.message.startswith('intent_decision_result '))
    if purpose == 'fail':
        assert data['bestMatch']['intentCode'] == inventory and not data['requiresConfirmation']
        assert '系统暂时无法确认您的请求' not in str(data)
    else:
        assert '系统暂时无法确认您的请求' in str(data)


def test_read_purpose_fallback_never_returns_write(monkeypatch, caplog):
    details = {}
    with caplog.at_level(logging.INFO):
        data = entry(monkeypatch, {PURCHASE: .99, READ: .99}, query='帮我建一个采购单', mode='READ', act=.01,
                     purpose='fail', router_failure=True, workspace_pick='WRITE_REQUEST', details=details)
    assert data['readOnlyWriteRequest']['intentCode'] == PURCHASE
    assert data['bestMatch'] is None
    assert details['purposeSource'] == 'workspace_decision_fallback'
    assert any('purpose_source=workspace_decision_fallback' in r.message for r in caplog.records if r.message.startswith('intent_decision_result '))


def test_read_purpose_write_choice_failure_is_unresolved(monkeypatch, caplog):
    with caplog.at_level(logging.INFO):
        data = entry(monkeypatch, {READ: .99}, query='帮我建一个采购单', mode='READ', act=.01,
                     purpose='fail', router_failure=True, workspace_pick='WRITE_REQUEST', write_pick=None)
    assert '系统暂时无法确认您的请求' in str(data)
    assert data['bestMatch'] is None
    assert 'purpose_parse=write_choice_fail' in caplog.text


def test_workspace_legacy_choices_unchanged(monkeypatch):
    from ai.matcher.decision import PURPOSE_OPTIONS, RequestPurpose
    calls = []
    entry(monkeypatch, {READ: .99}, query='查询客户优先级', act=.01, choice_calls=calls)
    described = dict(item.split('=', 1) for item in PURPOSE_OPTIONS.rstrip('。').split('；'))
    assert calls == [[(p.value, described[p.value]) for p in RequestPurpose]]


@pytest.mark.parametrize('top,second,none,clar,act,prev,expected', [
    (.9, 0, 0, 0, 'NEW_TASK', None, 'EXECUTE'),
    (.89, 0, 0, 0, 'NEW_TASK', None, 'CLARIFY'),
    (.95, .7, 0, 0, 'NEW_TASK', None, 'CLARIFY'),
    (.9, 0, .91, 0, 'NEW_TASK', None, 'CLARIFY'),
    (.9, 0, 0, .91, 'NEW_TASK', None, 'CLARIFY'),
    (.9, 0, 0, 0, 'CANCEL', None, 'NONE'),
    (.9, 0, 0, 0, 'PAGE', 'OLD', 'CLARIFY'),
])
def test_boundaries(top, second, none, clar, act, prev, expected):
    sig = {'intent': {WRITE: top, READ: second, '__NONE__': none, '__CLARIFY__': clar},
           'act': {act: 1}, 'clarify_p': .38}
    result = fc.decide_v3(sig, .2, .05, prev_intent=prev, modes={WRITE: 'WRITE'}, decisive_write_t=.9)
    assert result['outcome'] == expected


def test_env_switch(monkeypatch):
    for value in ('1', 'true', 'on'):
        monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_SKIPS_ASK', value)
        assert fc.FallbackThresholds.from_env().decisive_write == .9
    monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_THRESHOLD', '.95')
    assert fc.FallbackThresholds.from_env().decisive_write == .95
    for value in ('0', 'false', 'off'):
        monkeypatch.setenv('AI_DECISION_DECISIVE_WRITE_SKIPS_ASK', value)
        assert fc.FallbackThresholds.from_env().decisive_write is None
