import asyncio
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess
import sys
from unittest import mock
import httpx
import pytest
from common import llm_router as r
from common.llm_router import SLOT

pytestmark = pytest.mark.usefixtures('egress_as_factory_request')
P27 = ('local_canada', 'qwen3.8:27b-cretas16k')
P8 = ('local_canada', 'qwen3:8b')

def test_enabled_model_only_extraction_and_before_8b():
    code = '''from common import llm_router as r
p=("local_canada", "qwen3.8:27b-cretas16k")
assert r.local_tier_status()[0]["pair"] == p
assert r._refuse_reason(*p) is None
qwen4 = [(f"aliyun_{team}_vl", "qwen4-35b-a3b") for team in ("a", "c", "b")]
assert r.SLOT_MODELS[r.SLOT.EXTRACTION][-5:] == qwen4 + [p, r._LOCAL_PAIR]
for slot in (r.SLOT.CHAT,r.SLOT.SIMPLE_TEXT,r.SLOT.CHART,r.SLOT.MAPPER): assert p not in r.SLOT_MODELS[slot], slot
'''
    proc = subprocess.run([sys.executable, '-c', code], env=dict(os.environ, LLM_LOCAL_27B_MODEL=P27[1]), capture_output=True, text=True)
    assert proc.returncode == 0, proc.stderr

@pytest.fixture
def wire(monkeypatch):
    monkeypatch.setattr(r, '_LOCAL_27B_PAIR', P27)
    monkeypatch.setattr(r, '_local_inflight', {})
    monkeypatch.setitem(r._SAFE_MODELS, P27, None)
    monkeypatch.setattr(r, '_MINIMAL_SAFE_SET', r._MINIMAL_SAFE_SET | {P27})
    monkeypatch.setitem(r.SLOT_MODELS, SLOT.EXTRACTION, [P27, P8])
    monkeypatch.setattr(r, '_provider_config', lambda account: ('http://local', 'key'))
    monkeypatch.setattr(r, '_log_cache_and_record_budget', lambda *a, **k: None)
    for d in (r._CB_FAILURES, r._CB_LAST_FAIL, r._QUOTA_EXHAUSTED_UNTIL): d.clear()
    calls = []
    async def post(url, json=None, **kw):
        calls.append(json['model'])
        if json['model'] == P27[1]: raise asyncio.TimeoutError()
        return httpx.Response(200, json={'model': P8[1], 'choices': [{'message': {'content': '{"ok":true}'}}]}, request=httpx.Request('POST', url))
    monkeypatch.setattr(r, '_client_for', lambda account: mock.Mock(post=post))
    return calls

def call():
    return asyncio.run(r.call_chain(SLOT.EXTRACTION, {'messages': [{'role': 'user', 'content': 'hi'}]}))

def test_timeout_falls_to_8b(wire):
    assert call()['model'] == P8[1]
    assert wire == [P27[1], P8[1]]

def test_27b_busy_or_circuit_does_not_block_8b(wire):
    assert r._local_try_acquire(P27)
    assert call()['model'] == P8[1] and wire == [P8[1]]
    r._local_release(P27); wire.clear()
    r._CB_FAILURES['/'.join(P27)] = r.CB_THRESHOLD
    r._CB_LAST_FAIL['/'.join(P27)] = r.time.time()
    assert call()['model'] == P8[1] and wire == [P8[1]]

def test_8b_busy_remains_busy(wire):
    assert r._local_try_acquire(P8)
    with pytest.raises(r.LLMChainExhausted, match='local_busy'): call()
    assert wire == [P27[1]]
    r._local_release(P8)

def test_late_cloud_skips_27b(wire, monkeypatch, caplog):
    caplog.set_level('INFO', logger='common.llm_router')
    cloud = ('aliyun_b_vl', 'qwen4-max')
    monkeypatch.setitem(r.SLOT_MODELS, SLOT.EXTRACTION, [cloud, P27, P8])
    monkeypatch.setattr(r, '_LOCAL_27B_MAX_ELAPSED_S', 0.01)
    async def post(url, json=None, **kw):
        wire.append(json['model'])
        if json['model'] == cloud[1]:
            await asyncio.sleep(0.03)
            return httpx.Response(403, text='quota', request=httpx.Request('POST', url))
        return httpx.Response(200, json={'model': P8[1], 'choices': [{'message': {'content': '{"ok":true}'}}]}, request=httpx.Request('POST', url))
    monkeypatch.setattr(r, '_client_for', lambda account: mock.Mock(post=post))
    monkeypatch.setattr(r, '_refuse_reason', lambda *a, **k: None)
    assert call()['model'] == P8[1] and wire == [cloud[1], P8[1]]
    assert 'skipped_27b_late' in caplog.text

def load_proxy(monkeypatch, extra=''):
    monkeypatch.setenv('CRETAS_LLM_EXTRA_MODELS', extra)
    monkeypatch.delenv('CRETAS_LLM_EXTRA_KEEP_ALIVE', raising=False)
    path = Path(__file__).resolve().parents[3] / 'docs/ops/local-llm-canada-mini/proxy.py'
    spec = importlib.util.spec_from_file_location('local_proxy_test', path)
    mod = importlib.util.module_from_spec(spec)
    with mock.patch('builtins.open', mock.mock_open(read_data='test-token')): spec.loader.exec_module(mod)
    return mod

def request_proxy(mod, model, **extra):
    handler = object.__new__(mod.H)
    body = json.dumps({'model': model, 'enable_thinking': True, **extra}).encode()
    handler.headers = {'Authorization': 'Bearer test-token', 'Content-Length': str(len(body))}
    handler.path = '/v1/chat/completions'; handler.rfile = io.BytesIO(body); handler.wfile = io.BytesIO()
    handler.send_response = mock.Mock(); handler.send_header = mock.Mock(); handler.end_headers = mock.Mock()
    upstream = mock.Mock(); upstream.getresponse.return_value.status = 200
    upstream.getresponse.return_value.getheader.return_value = 'application/json'; upstream.getresponse.return_value.read.return_value = b'{}'
    with mock.patch.object(mod.http.client, 'HTTPConnection', return_value=upstream): handler.do_POST()
    return handler, upstream

def test_proxy_default_and_extra(monkeypatch):
    mod = load_proxy(monkeypatch)
    h, up = request_proxy(mod, mod.MODEL); sent = json.loads(up.request.call_args.args[2])
    assert 'keep_alive' not in sent and sent['reasoning_effort'] == 'none' and 'enable_thinking' not in sent
    h, up = request_proxy(mod, P27[1]); assert h.send_response.call_args.args[0] == 400 and not up.request.called
    mod = load_proxy(monkeypatch, P27[1])
    h, up = request_proxy(mod, P27[1]); sent = json.loads(up.request.call_args.args[2])
    assert sent['keep_alive'] == '30m' and sent['reasoning_effort'] == 'none' and 'enable_thinking' not in sent
    _, up = request_proxy(mod, P27[1], keep_alive='5m'); assert json.loads(up.request.call_args.args[2])['keep_alive'] == '5m'
    h, up = request_proxy(mod, 'unknown'); assert h.send_response.call_args.args[0] == 400 and not up.request.called
    h.path = '/v1/models'; h._send = mock.Mock(); h.do_GET()
    assert [x['id'] for x in h._send.call_args.args[1]['data']] == [mod.MODEL, P27[1]]

def test_warm_only_primary(monkeypatch):
    mod = load_proxy(monkeypatch, P27[1]); conn = mock.Mock()
    with mock.patch.object(mod.http.client, 'HTTPConnection', return_value=conn), mock.patch.object(mod.time, 'sleep', side_effect=KeyboardInterrupt):
        with pytest.raises(KeyboardInterrupt): mod._warm()
    assert json.loads(conn.request.call_args.args[2]) == {'model': mod.MODEL, 'prompt': '', 'keep_alive': -1}
