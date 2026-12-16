import asyncio
import datetime
import json
import time
import pytest
from common import llm_router as router
from llm.kb_answer import service

class Response:
    def __init__(self, status, body):
        self.status_code = status
        self.text = json.dumps(body)
    def json(self):
        return json.loads(self.text)

@pytest.fixture
def real_chain(monkeypatch, tmp_path):
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    monkeypatch.setattr(router, '_today', lambda: datetime.date(2026, 12, 7))
    monkeypatch.setattr(router, '_QUOTA_STATE_PATH', str(tmp_path / 'quota.json'))
    monkeypatch.setattr(router, '_QUOTA_EXHAUSTED_UNTIL', {})
    monkeypatch.setattr(router, '_QUOTA_STRIKES', {})
    monkeypatch.setattr(router, '_CB_FAILURES', {})
    monkeypatch.setattr(router, '_CB_LAST_FAIL', {})
    monkeypatch.delenv('KB_ANSWER_QUOTA_LOCAL_FALLBACK', raising=False)
    monkeypatch.setattr(router, '_provider_config', lambda account: ('http://test', 'test-key'))
    async def prefetch():
        return None
    monkeypatch.setattr(router, 'prefetch_names_for_request', prefetch)
    monkeypatch.setattr(router, 'reset_prefetched_names', lambda token: None)
    state = {'mode': '403', 'calls': [], 'fail_model': None}
    class Client:
        def __init__(self, account):
            self.account = account
        async def post(self, url, headers=None, json=None, timeout=None):
            model = json['model']
            state['calls'].append((self.account, model))
            if self.account == 'local_canada':
                return Response(200, {'choices': [{'message': {'content': '这是本地模型的完整回答。'}, 'finish_reason': 'stop'}], 'usage': {}})
            if model == state['fail_model']:
                return Response(500, {'error': {'code': 'server_error'}})
            if state['mode'] == 'body':
                return Response(200, {'error': {'code': 'AllocationQuota', 'message': 'free tier exhausted'}})
            return Response(403, {'code': 'AllocationQuota.FreeTierOnly', 'message': 'free tier exhausted'})
    monkeypatch.setattr(router, '_client_for', lambda account: Client(account))
    return state

def test_r1_real_chain_403(real_chain):
    result = asyncio.run(service.cloud_chat('system', 'question'))
    assert (result.provider, result.model) == ('mac-mini', 'qwen3:8b')
    assert router._refuse_reason('aliyun_c_vl', 'qwen3.8-max-0902') == 'not_allowlisted'
    assert ('local_canada', 'qwen3:8b') in real_chain['calls']

def test_r2_real_chain_quota_body(real_chain):
    real_chain['mode'] = 'body'
    result = asyncio.run(service.cloud_chat('system', 'question'))
    assert (result.provider, result.model) == ('mac-mini', 'qwen3:8b')

def test_r3_real_chain_500(real_chain):
    real_chain['fail_model'] = 'kimi-k3.1-pro'
    with pytest.raises(router.LLMChainExhausted) as caught:
        asyncio.run(service.cloud_chat('system', 'question'))
    assert any('http 500' in error for error in caught.value.errors)
    assert not any(account == 'local_canada' for account, model in real_chain['calls'])

def test_r4_all_neutral(real_chain, monkeypatch):
    monkeypatch.setattr(router, '_DISABLED_ACCOUNTS', set(router._DISABLED_ACCOUNTS) | {'aliyun_a_vl', 'aliyun_b_vl', 'aliyun_c_vl'})
    with pytest.raises(router.LLMChainExhausted) as caught:
        asyncio.run(service.cloud_chat('system', 'question'))
    assert caught.value.errors and all(error.endswith(': provider_disabled') for error in caught.value.errors)
    assert not real_chain['calls']

def test_r5_cb_key_is_model_specific(real_chain):
    marked = 'aliyun_b_vl/qwen4-max'
    failed = 'aliyun_b_vl/kimi-k3.1-pro'
    router._QUOTA_EXHAUSTED_UNTIL[marked] = time.time() + 100
    router._CB_FAILURES[failed] = router.CB_THRESHOLD
    router._CB_LAST_FAIL[failed] = time.time()
    with pytest.raises(router.LLMChainExhausted) as caught:
        asyncio.run(service.cloud_chat('system', 'question'))
    assert f'{failed}: cb_open' in caught.value.errors
    assert not any(account == 'local_canada' for account, model in real_chain['calls'])
