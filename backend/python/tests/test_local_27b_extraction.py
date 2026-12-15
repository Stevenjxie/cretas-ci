import time
import asyncio
from contextlib import asynccontextmanager
import importlib.util
import io
import json
from pathlib import Path
from unittest import mock
import httpx
import pytest
from common import llm_router as r
from common.llm_router import SLOT

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", 'egress_as_factory_request')
P27 = ('local_canada', 'qwen3.8:27b-cretas16k')
P8 = ('local_canada', 'qwen3:8b')

def test_enabled_model_is_scoped_to_chat_and_insights(configured_router):
    router = configured_router
    assert router.local_tier_status()[0]['pair'] == P27
    assert router._refuse_reason(*P27) is None
    # B803: EXTRACTION is on the 8B only. A new extraction prompt takes the 27B 6-9 s against a 4 s cap.
    for slot in (router.SLOT.EXTRACTION, router.SLOT.SIMPLE_TEXT, router.SLOT.CHART, router.SLOT.MAPPER, router.SLOT.REVIEW,
                 router.SLOT.REASONING, router.SLOT.DECISION, router.SLOT.VL, router.SLOT.WAREHOUSE_VL):
        assert P27 not in router.SLOT_MODELS[slot], slot
    assert router.SLOT_MODELS[router.SLOT.EXTRACTION][-1] == P8
    for slot in (router.SLOT.CHAT, router.SLOT.INSIGHTS):
        assert router.SLOT_MODELS[slot][-2:] == [P27, P8], slot


def test_cloud_off_extraction_is_8b_only_and_the_other_27b_slots_keep_the_27b(configured_router, monkeypatch):
    router = configured_router
    monkeypatch.delenv('LLM_ALIYUN_ENABLED', raising=False)
    assert router._Q1_LOCAL_27B == [P27]
    assert router._build_chain(router.SLOT.EXTRACTION) == [P8]
    assert router._build_chain(router.SLOT.CHAT) == [P27]
    assert router._build_chain(router.SLOT.INSIGHTS) == [P27]
    assert router._build_chain(router.SLOT.REVIEW) == [P27, P8]


@pytest.mark.parametrize('cloud', ['on', 'off'])
def test_extraction_call_never_reaches_the_27b(configured_router, monkeypatch, cloud):
    router = configured_router
    if cloud == 'off':
        monkeypatch.delenv('LLM_ALIYUN_ENABLED', raising=False)
    attempts = []

    async def post(url, json, timeout, **kwargs):
        account = url.split('/')[3]
        attempts.append(((account, json['model']), timeout.read))
        if account != P8[0]:
            return httpx.Response(503, json={'error': 'unavailable'})
        return httpx.Response(200, json={'model': json['model'], 'choices': [{'message': {'content': '{"ok": true}'}}]})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    body = asyncio.run(router.call_chain(router.SLOT.EXTRACTION, {'messages': [{'role': 'user', 'content': 'hi'}]}))
    local = [(pair, cap) for pair, cap in attempts if pair[0] == P8[0]]
    assert local == [(P8, 8)]
    assert body['model'] == P8[1]
    assert (len(attempts) > 1) == (cloud == 'on')  # cloud on: the cloud hops were really tried before the 8B


@pytest.mark.parametrize('outcome', ['success', 'timeout'])
def test_insights_uses_c_b_35b_then_27b_then_8b(configured_router, monkeypatch, outcome):
    """PHASE 1b: INSIGHTS 云端全败后先 27B(与 8B 同一 8 秒上限, 该槽单跳 30-60 秒), 再 8B。"""
    router = configured_router
    attempts = []

    async def post(url, json, timeout, **kwargs):
        account = url.split('/')[3]
        model = json['model']
        attempts.append(((account, model), timeout.read))
        if account != P27[0]:
            return httpx.Response(503, json={'error': 'unavailable'})
        if model == P27[1] and outcome == 'timeout':
            raise asyncio.TimeoutError()
        return httpx.Response(200, json={'model': model, 'choices': [{'message': {'content': 'a long enough answer'}}]})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    body = asyncio.run(router.call_chain(router.SLOT.INSIGHTS, {'messages': [{'role': 'user', 'content': 'hi'}]}))
    pairs = [pair for pair, _ in attempts]
    assert pairs[-(3 if outcome == 'success' else 4):] == (
        [('aliyun_c_vl', 'qwen4-35b-a3b'), ('aliyun_b_vl', 'qwen4-35b-a3b'), P27] + ([] if outcome == 'success' else [P8]))
    assert ('aliyun_a_vl', 'qwen4-35b-a3b') not in pairs
    assert dict(attempts)[P27] == router._LOCAL_ATTEMPT_TIMEOUT_S == 8
    assert body['model'] == (P27[1] if outcome == 'success' else P8[1])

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
    key = '/'.join(P27)
    for _ in range(3):
        r._cb_record_failure(key)
    assert r._cb_is_open_readonly(key)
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

def request_proxy(mod, model, *, resident=None, **extra):
    handler = object.__new__(mod.H)
    body = json.dumps({'model': model, 'enable_thinking': True, **extra}).encode()
    handler.headers = {'Authorization': 'Bearer test-token', 'Content-Length': str(len(body))}
    handler.path = '/v1/chat/completions'; handler.rfile = io.BytesIO(body); handler.wfile = io.BytesIO()
    handler.send_response = mock.Mock(); handler.send_header = mock.Mock(); handler.end_headers = mock.Mock()
    upstream = mock.Mock(); upstream.getresponse.return_value.status = 200
    upstream.getresponse.return_value.getheader.return_value = 'application/json'; upstream.getresponse.return_value.read.return_value = b'{}'
    if resident is None:
        resident = {mod.MODEL, P27[1]}
    with mock.patch.object(mod.http.client, 'HTTPConnection', return_value=upstream), \
            mock.patch.object(mod, '_resident_models', return_value=resident):
        handler.do_POST()
    return handler, upstream

def test_proxy_default_and_extra(monkeypatch):
    mod = load_proxy(monkeypatch)
    h, up = request_proxy(mod, mod.MODEL); sent = json.loads(up.request.call_args.args[2])
    assert 'keep_alive' not in sent and sent['reasoning_effort'] == 'none' and 'enable_thinking' not in sent
    h, up = request_proxy(mod, P27[1]); assert h.send_response.call_args.args[0] == 400 and not up.request.called
    mod = load_proxy(monkeypatch, P27[1])
    h, up = request_proxy(mod, P27[1]); sent = json.loads(up.request.call_args.args[2])
    assert sent['keep_alive'] == -1 and sent['reasoning_effort'] == 'none' and 'enable_thinking' not in sent
    _, up = request_proxy(mod, P27[1], keep_alive=0)
    assert json.loads(up.request.call_args.args[2])['keep_alive'] == -1
    h, up = request_proxy(mod, P27[1], resident={mod.MODEL})
    assert h.send_response.call_args.args[0] == 503
    assert json.loads(h.wfile.getvalue()) == {'error': 'model_warming'}
    assert not up.request.called
    h, up = request_proxy(mod, 'unknown'); assert h.send_response.call_args.args[0] == 400 and not up.request.called
    h.path = '/v1/models'; h._send = mock.Mock(); h.do_GET()
    assert [x['id'] for x in h._send.call_args.args[1]['data']] == [mod.MODEL, P27[1]]

@pytest.mark.parametrize('enabled, resident, expected', [
    (False, set(), [P8[1]]),
    (True, {P8[1]}, [P8[1], P27[1]]),
    (True, {P8[1], 'qwen3:14b'}, [P8[1]]),
])
def test_warm_respects_two_model_capacity(monkeypatch, enabled, resident, expected):
    mod = load_proxy(monkeypatch, P27[1] if enabled else '')
    conn = mock.Mock()
    conn.getresponse.return_value.status = 200
    monkeypatch.setattr(mod, '_resident_models', lambda: resident)
    monkeypatch.setattr(mod.time, 'sleep', mock.Mock(side_effect=KeyboardInterrupt))
    with mock.patch.object(mod.http.client, 'HTTPConnection', return_value=conn):
        with pytest.raises(KeyboardInterrupt):
            mod._warm()
    assert [json.loads(call.args[2]) for call in conn.request.call_args_list] == [
        {'model': model, 'prompt': '', 'keep_alive': -1} for model in expected
    ]


@pytest.fixture
def configured_router(monkeypatch):
    monkeypatch.setenv('LLM_LOCAL_27B_MODEL', P27[1])
    spec = importlib.util.spec_from_file_location('local_27b_router_test', r.__file__)
    router = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(router)
    monkeypatch.setattr(router, '_provider_config', lambda account: ('http://probe/' + account, 'key'))
    monkeypatch.setattr(router, '_log_cache_and_record_budget', lambda *args: None)
    monkeypatch.setattr(router, '_quota_should_skip', lambda key: False)
    monkeypatch.setattr(router, '_quota_record_exhausted', lambda key: None)
    monkeypatch.setattr(router, '_quota_record_success', lambda key: None)
    return router


@pytest.mark.parametrize('slot_name', ['CHAT'])
@pytest.mark.parametrize('outcome', ['success', 'cold', 'timeout'])
def test_configured_27b_uses_real_chain_and_falls_back(configured_router, monkeypatch, slot_name, outcome):
    router = configured_router
    slot = getattr(router.SLOT, slot_name)
    attempts = []

    async def post(url, json, timeout, **kwargs):
        account = url.split('/')[3]
        model = json['model']
        attempts.append(((account, model), timeout.read))
        if account != P27[0] or (model == P27[1] and outcome == 'cold'):
            return httpx.Response(503, json={'error': 'model_warming'})
        if model == P27[1] and outcome == 'timeout':
            raise asyncio.TimeoutError()
        return httpx.Response(200, json={'model': model, 'choices': [{'message': {'content': '{"ok": true}'}}]})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    body = asyncio.run(router.call_chain(slot, {'messages': [{'role': 'user', 'content': 'hi'}]}))
    pairs = [pair for pair, _ in attempts]
    cloud_fallbacks = [('aliyun_c_vl', 'qwen4-35b-a3b'), ('aliyun_b_vl', 'qwen4-35b-a3b')]
    assert [p for p in pairs if p[1] == 'qwen4-35b-a3b'] == cloud_fallbacks
    expected_local = [P27] if outcome == 'success' else [P27, P8]
    assert [p for p in pairs if p[0] == P27[0]] == expected_local
    assert router._build_chain(slot)[-4:] == cloud_fallbacks + [P27, P8]
    assert dict(attempts)[P27] == 4
    if outcome != 'success':
        assert dict(attempts)[P8] == 8
    assert body['model'] == expected_local[-1][1]


@pytest.mark.parametrize('slot_name, elapsed, cap', [
    ('CHAT', 2.0, 3.0), ('CHAT', 5.0, None),
])
def test_27b_budget_accounts_for_time_already_spent_on_cloud(configured_router, monkeypatch, slot_name, elapsed, cap):
    router = configured_router
    clock = mock.Mock(wraps=router.time)
    clock.monotonic.return_value = 0.0
    monkeypatch.setattr(router, 'time', clock)
    attempts = []

    async def post(url, json, timeout, **kwargs):
        if url.split('/')[3] != P27[0]:
            clock.monotonic.return_value = elapsed
            return httpx.Response(503)
        model = json['model']
        attempts.append((model, timeout.read))
        if model == P27[1]:
            raise asyncio.TimeoutError()
        return httpx.Response(200, json={'model': model, 'choices': [{'message': {'content': '{"ok": true}'}}]})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    slot = getattr(router.SLOT, slot_name)
    body = asyncio.run(router.call_chain(slot, {'messages': [{'role': 'user', 'content': 'hi'}]}))
    assert body['model'] == P8[1]
    assert attempts == ([(P27[1], cap)] if cap is not None else []) + [(P8[1], 8.0)]


@pytest.mark.parametrize('warm', [False, True])
def test_chat_stream_bounds_first_content_and_can_continue_after_it(configured_router, monkeypatch, warm):
    router = configured_router
    monkeypatch.setattr(router, '_LOCAL_27B_ATTEMPT_TIMEOUT_S', 0.05)
    attempts = []

    async def lines(model):
        yield 'data: {"choices":[{"delta":{"role":"assistant"}}]}'
        if model == P27[1] and not warm:
            await asyncio.sleep(1)
        yield 'data: {"choices":[{"delta":{"content":"first"}}]}'
        if model == P27[1]:
            await asyncio.sleep(0.075)
        yield 'data: {"choices":[{"delta":{"content":" second"},"finish_reason":"stop"}]}'
        yield 'data: [DONE]'

    @asynccontextmanager
    async def stream(method, url, json, **kwargs):
        model = json['model']
        attempts.append(model)
        yield mock.Mock(status_code=200, aiter_lines=lambda: lines(model))

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(stream=stream))

    async def collect():
        return [event async for event in router.call_chain_stream(
            router.SLOT.CHAT, {'messages': [{'role': 'user', 'content': 'hi'}]},
            chain=[P27[0]], include_completion=True,
        )]

    events = asyncio.run(collect())
    assert attempts == ([P27[1]] if warm else [P27[1], P8[1]])
    assert ''.join(e['text'] for e in events if e['type'] == 'delta') == 'first second'
    assert events[-1] == {'type': 'complete', 'finish_reason': 'stop'}


@pytest.mark.parametrize('release_at, expect_27b', [(2.0, True), (5.5, False), (None, False)])
def test_chat_busy_wait_and_27b_window_share_one_local_budget(configured_router, monkeypatch, release_at, expect_27b):
    """FREE-CHAIN-1211-r2: busy-wait (6s) and the CHAT 27B window (5s) overlap; they never add up.

    Local tier wall time stays <= LLM_LOCAL_BUSY_WAIT_S + one 8B attempt, with or without 27B.
    """
    router = configured_router
    monkeypatch.setenv('LLM_LOCAL_BUSY_WAIT_S', '6')
    monkeypatch.setattr(router, '_local_inflight', {})
    now = [0.0]
    clock = mock.Mock(wraps=router.time)
    clock.monotonic.side_effect = lambda: now[0]
    monkeypatch.setattr(router, 'time', clock)
    assert router._local_try_acquire(P27) and router._local_try_acquire(P8)
    held = [True]
    real_sleep = asyncio.sleep

    async def fake_sleep(delay, *args, **kwargs):
        now[0] += delay
        if held[0] and release_at is not None and now[0] >= release_at:
            held[0] = False
            router._local_release(P27)
            router._local_release(P8)
        await real_sleep(0)

    monkeypatch.setattr(asyncio, 'sleep', fake_sleep)
    attempts = []

    async def post(url, json, timeout, **kwargs):
        model = json['model']
        attempts.append((model, timeout.read, now[0]))
        if model == P27[1]:
            now[0] += timeout.read
            raise asyncio.TimeoutError()
        return httpx.Response(200, json={'model': model, 'choices': [{'message': {'content': 'working response'}}]})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    payload = {'messages': [{'role': 'user', 'content': 'hi'}]}
    wait_budget, hop_8b = 6.0, router._LOCAL_ATTEMPT_TIMEOUT_S
    if release_at is None:
        with pytest.raises(router.LLMChainExhausted, match='local_busy'):
            asyncio.run(router.call_chain(router.SLOT.CHAT, payload, chain=[P27[0]]))
        assert attempts == [] and now[0] <= wait_budget + 0.3
        return
    body = asyncio.run(router.call_chain(router.SLOT.CHAT, payload, chain=[P27[0]]))
    assert body['model'] == P8[1]
    assert [a[0] for a in attempts] == ([P27[1]] if expect_27b else []) + [P8[1]]
    if expect_27b:
        _, cap, started = attempts[0]
        # 27B only gets what is left of the 5s window after the wait: no second full 4s.
        assert cap == pytest.approx(router._CHAT_27B_WINDOW_S - started) and cap < router._LOCAL_27B_ATTEMPT_TIMEOUT_S
        assert started + cap <= router._CHAT_27B_WINDOW_S + 1e-6
    model, cap, started = attempts[-1]
    assert cap == hop_8b
    assert started + cap <= wait_budget + hop_8b + 1e-6


def test_router_sends_its_own_attempt_timeout_to_the_local_proxy_only(configured_router, monkeypatch):
    """入口: call_chain。发给 mini 的每次非流式请求带上本次尝试的超时; 发给别家的不带。"""
    router, seen = configured_router, []

    async def post(url, json, timeout, headers=None, **_):
        account = url.split('/')[3]
        seen.append((account, json['model'], timeout.read, (headers or {}).get(router._LOCAL_DEADLINE_HEADER)))
        if account != 'local_canada' or json['model'] == P27[1]:
            return httpx.Response(503, json={'error': 'unavailable'})
        return httpx.Response(200, json={'model': P8[1], 'choices': [{'message': {'content': 'a long enough answer'}}]})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    asyncio.run(router.call_chain(router.SLOT.INSIGHTS, {'messages': [{'role': 'user', 'content': 'hi'}]}))
    local = [row for row in seen if row[0] == 'local_canada']
    assert [row[1] for row in local] == [P27[1], P8[1]] and len(seen) > len(local)        # 两类请求都真的发了
    assert all(row[3] == str(router._local_deadline_ms(row[2])) for row in local)
    assert all(row[2] * 1000 - 500 <= int(row[3]) < row[2] * 1000 for row in local)   # 早于自己的超时, 最多早 0.5s
    assert all(row[3] is None for row in seen if row[0] != 'local_canada')


@pytest.mark.parametrize('body,flag,counted', [
    ({'error': 'local_busy'}, 'busy', False), ({'error': 'local_busy'}, None, True),
    ({'error': 'model_warming'}, None, True), ({'error': 'deadline_exceeded'}, None, True),
], ids=['busy', 'busy_body_without_header', 'warming', 'deadline'])
def test_proxy_busy_is_not_a_breaker_failure_but_real_failures_are(configured_router, monkeypatch, body, flag, counted):
    """入口: call_chain。mini 代理回「到点没轮到槽」(503 local_busy) 说明请求没进模型, 不记熔断;
    别的 503 / 504 照旧记, 连续 2 次后 60 秒内不再发 (阴性对照)。12-14 线上: 决策层全走本地 8B,
    并发下两次排队超时就熔断, 之后全部退成点按钮。"""
    router, sent = configured_router, []

    async def post(url, json, timeout, headers=None, **_):
        account = url.split('/')[3]
        if account != 'local_canada':
            return httpx.Response(503, json={'error': 'unavailable'})
        sent.append(json['model'])
        return httpx.Response(504 if body['error'] == 'deadline_exceeded' else 503, json=body,
                              headers={router._LOCAL_BUSY_HEADER: flag} if flag else None)

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    monkeypatch.setenv('LLM_LOCAL_BUSY_WAIT_S', '0')
    monkeypatch.setenv('LLM_LOCAL_BUSY_STREAK', '99')              # 「连着忙」另有一条测试
    for _ in range(3):
        with pytest.raises(router.LLMChainExhausted):
            asyncio.run(router.call_chain(router.SLOT.INSIGHTS, {'messages': [{'role': 'user', 'content': 'hi'}]}))
    assert sent[:4] == [P27[1], P8[1], P27[1], P8[1]]              # 必然发生: 前两轮两个本地模型都真的发了
    assert sent.count(P8[1]) == (2 if counted else 3), sent        # 记了熔断 ⇒ 第三轮不再发
    assert router._cb_should_skip(f'local_canada/{P8[1]}') is counted


def test_a_slot_that_stays_busy_does_open_the_breaker_and_a_success_resets_the_run(configured_router, monkeypatch):
    """复审 P1-b + r3 P1: 槽被占死时 (不带截止时间的流可以占几分钟) 每个请求都先白等一个完整排队时间再回退。
    从成功之后第一个「没轮到」起过了 LLM_LOCAL_BUSY_STUCK_AFTER_S 且已有 3 个, 才开始记故障; 记到 2 熔断打开,
    之后立刻走下一跳。中间有一次成功就重新算。"""
    router, sent, script = configured_router, [], []

    async def post(url, json, timeout, headers=None, **_):
        account = url.split('/')[3]
        if account != 'local_canada' or json['model'] == P27[1]:
            return httpx.Response(503, json={'error': 'unavailable'})
        sent.append(json['model'])
        if script.pop(0) == 'ok':
            return httpx.Response(200, json={'model': P8[1], 'choices': [{'message': {'content': 'a long enough answer'}}]})
        return httpx.Response(503, json={'error': 'local_busy'}, headers={router._LOCAL_BUSY_HEADER: 'busy'})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    monkeypatch.setenv('LLM_LOCAL_BUSY_WAIT_S', '0')
    key = f'local_canada/{P8[1]}'

    def ask():
        try:
            asyncio.run(router.call_chain(router.SLOT.INSIGHTS, {'messages': [{'role': 'user', 'content': 'hi'}]}))
        except router.LLMChainExhausted:
            pass

    monkeypatch.setenv('LLM_LOCAL_BUSY_STUCK_AFTER_S', '0.4')
    script[:] = ['busy', 'busy', 'busy', 'ok', 'busy', 'busy', 'busy', 'busy', 'busy']
    ask()
    time.sleep(0.45)
    ask()                                                          # 时间到了, 但只有 2 个: 个数不够, 不记
    assert len(sent) == 2 and router._CB_FAILURES.get(key, 0) == 0
    ask()                                                          # 第 3 个, 时间也到了: 记 1 次
    assert router._CB_FAILURES.get(key, 0) == 1 and not router._cb_should_skip(key)
    ask()                                                          # 成功: 清掉这一段
    assert router._CB_FAILURES.get(key, 0) == 0
    for _ in range(3):
        ask()
    assert router._CB_FAILURES.get(key, 0) == 0                    # 成功之后重新算, 时间又没到
    time.sleep(0.45)
    ask()
    assert router._CB_FAILURES.get(key, 0) == 1
    ask()                                                          # 记到 2, 熔断打开
    assert len(sent) == 9 and router._cb_should_skip(key)
    ask()                                                          # 打开后不再发给它
    assert len(sent) == 9


def test_a_burst_of_busy_right_after_a_success_does_not_open_the_breaker(configured_router, monkeypatch):
    """复审 r3 P1: 同一秒进来十个决策调用, 8B 6 秒做完 3 个 (约 2/4/6 秒各成功一次), 其余 7 个在最后一次成功
    之后的一秒内全部「没轮到」。这是正常排队, 不是槽坏了: 一次熔断都不能记 (默认 15 秒判定时间)。"""
    router, sent, script = configured_router, [], []

    async def post(url, json, timeout, headers=None, **_):
        account = url.split('/')[3]
        if account != 'local_canada' or json['model'] == P27[1]:
            return httpx.Response(503, json={'error': 'unavailable'})
        sent.append(json['model'])
        if script.pop(0) == 'ok':
            return httpx.Response(200, json={'model': P8[1], 'choices': [{'message': {'content': 'a long enough answer'}}]})
        return httpx.Response(503, json={'error': 'local_busy'}, headers={router._LOCAL_BUSY_HEADER: 'busy'})

    monkeypatch.setattr(router, '_client_for', lambda account: mock.Mock(post=post))
    monkeypatch.setenv('LLM_LOCAL_BUSY_WAIT_S', '0')
    monkeypatch.delenv('LLM_LOCAL_BUSY_STUCK_AFTER_S', raising=False)
    key = f'local_canada/{P8[1]}'
    script[:] = ['ok', 'ok', 'ok'] + ['busy'] * 7
    for _ in range(10):
        try:
            asyncio.run(router.call_chain(router.SLOT.INSIGHTS, {'messages': [{'role': 'user', 'content': 'hi'}]}))
        except router.LLMChainExhausted:
            pass
    assert len(sent) == 10                                         # 7 个「没轮到」都真的发到了它, 没被熔断跳过
    assert router._CB_FAILURES.get(key, 0) == 0 and not router._cb_should_skip(key)
