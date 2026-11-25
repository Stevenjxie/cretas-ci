"""B355-S1A: 决策层的 UPLOAD_ANALYSIS 能力候选 (单一入口第一片, Python 侧)。

全部走真实的 POST /api/ai/intent/match 入口 (真 Orchestrator + 真 DecisionMatcher, 只桩模型 IO 与库)。
守的行为:
  1. 请求带上传源 → 模型看得到 UPLOAD_ANALYSIS, 模型选它就返回它;
  2. 没有上传源 → 候选集里没有它 (模型看不到, 结果里也没有): 老 Java 逐字不变;
  3. 模型选系统能力 → 不被上传表抢走; 模型要先问 → 出按钮, 不默认进上传表;
  4. 模型被禁用 (旧 5-8 级) 时, 即使带了上传源也不会把它选出来。
没有句子规则: 下面每个用例用的是同一句话, 只有「模型给的概率」不同。
"""
import json
import math
import re
from types import SimpleNamespace

import pytest

from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from ai import api, registry
from ai.config import AIConfig
from ai.db import IntentSnapshot
from ai.matcher import candidates
from ai.matcher.candidates import BlendRetriever
from ai.matcher.decision import DecisionMatcher
from ai.orchestrator import Orchestrator

QUERY = '各产品的销售额占比'


def _row(code, name, desc):
    return {'id': code, 'intent_code': code, 'intent_name': name, 'description': desc, 'keywords': '[]',
            'intent_category': 'SALES', 'business_type': 'FACTORY', 'factory_id': None, 'is_active': True,
            'similarity': .9}


ROWS = [_row('SALES_REPORT', '销售报表', '查询系统内的销售统计'), _row('ORDER_QUERY', '订单查询', '查询订单')]


class _Conn:
    def __init__(self, rows):
        self.rows = rows

    async def fetch(self, sql, *args):
        return self.rows if 'FROM ai_intent_configs' in sql else []


class _Pool:
    def __init__(self, rows=None):
        self.rows = ROWS if rows is None else rows

    def acquire(self):
        rows = self.rows

        class Ctx:
            async def __aenter__(self):
                return _Conn(rows)

            async def __aexit__(self, *a):
                pass
        return Ctx()


def _client(monkeypatch, weights, prompts, decision_enabled=True, rows=None, merged=False, recall_all=False):
    rows = ROWS if rows is None else rows
    async def embedding(_q):
        return [0.0] * 768
    monkeypatch.setattr(candidates, 'get_embedding_cached', embedding)
    monkeypatch.setattr(api, 'get_current_snapshot', lambda: IntentSnapshot(rows=rows))
    monkeypatch.setattr(registry, 'get_registry', lambda: registry.RegistrySnapshot())
    dec = DecisionMatcher()

    async def model(payload, **kwargs):
        prompts.append(json.dumps(payload['messages'], ensure_ascii=False))
        if payload['max_tokens'] == 32:  # 目的分类: 当前请求
            return {'choices': [{'message': {'content': '{"purpose": "CURRENT"}'}}]}
        if payload['max_tokens'] == 600:  # 合并理解: 只会列出库里的意图 (8 个候选 + 8 个备选), 不认识上传候选
            codes = [r['intent_code'] for r in rows]
            return {'choices': [{'message': {'content': json.dumps({
                'purpose': 'CURRENT', 'dialogue_act': 'NEW_TASK', 'confidence': 0.2, 'clarify_probability': 0.0,
                'candidates': codes[:8], 'alternatives': codes[8:16], 'parameters': []})}}]}
        if payload['max_tokens'] != 1:  # 粗选: 只会列出库里的意图, 不认识上传候选
            return {'choices': [{'message': {'content': json.dumps({'candidates': [r['intent_code'] for r in rows]})}}]}
        text = payload['messages'][1]['content']
        top = []
        for letter, code in re.findall(r'^([A-T])\. (\w+)：', text, re.M):
            if code in weights:
                top.append({'token': letter, 'logprob': math.log(weights[code])})
        return {'choices': [{'logprobs': {'content': [{'top_logprobs': top}]}}]}
    monkeypatch.setattr(dec, '_call', model)
    retriever = BlendRetriever(_Pool(rows))
    if recall_all:
        async def recall(query, factoryId=None, businessType=None, top_k=None):  # 向量召回把库里的意图全列出来 (不含上传表)
            return [SimpleNamespace(intentCode=r['intent_code']) for r in rows]
        retriever.match = recall
    app = FastAPI()

    @app.middleware('http')
    async def local_auth(request: Request, call_next):
        request.state.auth_method = 'internal'
        request.state.factory_id = 'F006'
        return await call_next(request)
    app.include_router(api.router)
    app.state.ai_orchestrator = Orchestrator(
        retriever, None, None, decision_matcher=dec if decision_enabled else None, candidate_retriever=retriever,
        config=AIConfig(decision_business_types='FACTORY', decision_special_options=True, decision_fallback='legacy',
                        decision_merged=merged))
    return TestClient(app)


def _post(client, upload=True, phrase_codes=None):
    body = {'query': QUERY, 'factoryId': 'F006', 'businessType': 'FACTORY', 'userId': '1',
            'role': 'factory_super_admin', 'history': []}
    if phrase_codes:
        body['phraseCandidateCodes'] = phrase_codes
    if upload:
        body['uploadSource'] = {'uploadId': 77}
    r = client.post('/api/ai/intent/match', json=body, headers={'X-Factory-Id': 'F006'})
    assert r.status_code == 200 and r.json()['success'] is True
    return r.json()['data']


def test_upload_source_adds_candidate_and_model_can_pick_it(monkeypatch):
    prompts = []
    data = _post(_client(monkeypatch, {'UPLOAD_ANALYSIS': 0.9, 'SALES_REPORT': 0.05}, prompts))
    assert data['bestMatch']['intentCode'] == 'UPLOAD_ANALYSIS', data
    assert data['requiresConfirmation'] is False
    assert any('UPLOAD_ANALYSIS' in p for p in prompts), '决策层没看到上传候选'
    assert all('77' not in p for p in prompts), '上传 id / 内容不能进模型提示词'


def test_no_upload_source_means_no_upload_candidate(monkeypatch):
    # 阴性对照: 同一句话、同一份模型输出, 不带上传源 ⇒ 候选里没有它
    prompts = []
    data = _post(_client(monkeypatch, {'UPLOAD_ANALYSIS': 0.9, 'SALES_REPORT': 0.6}, prompts), upload=False)
    assert prompts, '阳性对照: 模型确实被调用过'
    assert all('UPLOAD_ANALYSIS' not in p for p in prompts)
    codes = [c['intentCode'] for c in data.get('topCandidates') or []]
    assert 'UPLOAD_ANALYSIS' not in codes
    assert (data.get('bestMatch') or {}).get('intentCode') != 'UPLOAD_ANALYSIS'


def test_model_picking_system_capability_is_not_grabbed_by_upload(monkeypatch):
    data = _post(_client(monkeypatch, {'SALES_REPORT': 0.9, 'UPLOAD_ANALYSIS': 0.05}, []))
    assert data['bestMatch']['intentCode'] == 'SALES_REPORT', data


def test_model_asking_to_clarify_does_not_default_into_upload(monkeypatch):
    data = _post(_client(monkeypatch, {'CLARIFY': 0.7, 'UPLOAD_ANALYSIS': 0.15, 'SALES_REPORT': 0.1}, []))
    assert data['requiresConfirmation'] is True
    codes = {c['intentCode'] for c in data['topCandidates']}
    assert codes >= {'UPLOAD_ANALYSIS', 'SALES_REPORT'}, '先问时按钮里系统与上传表都要有, 由用户点'


def test_legacy_path_never_returns_upload_candidate(monkeypatch):
    # 决策层关了 (旧 5-8 级): 带上传源也不能把合成候选选出来
    prompts = []
    data = _post(_client(monkeypatch, {'UPLOAD_ANALYSIS': 0.9}, prompts, decision_enabled=False))
    codes = [c['intentCode'] for c in data.get('topCandidates') or []]
    assert 'UPLOAD_ANALYSIS' not in codes
    assert (data.get('bestMatch') or {}).get('intentCode') != 'UPLOAD_ANALYSIS'


def test_option_set_hash_includes_upload_candidate(monkeypatch):
    # 候选集合变了 ⇒ 摘要必须变 (飞轮按它分题); 不带上传源的摘要与改动前相同
    with_upload = _post(_client(monkeypatch, {'SALES_REPORT': 0.9}, []))['decisionTrace']['optionSetHash']
    without = _post(_client(monkeypatch, {'SALES_REPORT': 0.9}, []), upload=False)['decisionTrace']['optionSetHash']
    assert without == api.option_set_hash(ROWS)
    assert with_upload != without


def _many_rows(n):
    return [_row(f'ROW_{i:02d}', f'功能{i:02d}', f'系统里的第 {i} 个功能') for i in range(n)]


@pytest.mark.parametrize('n', [17, 18, 30])
@pytest.mark.parametrize('path', ['normal', 'phrase_hints', 'merged'])
def test_upload_candidate_survives_the_option_cutoff_on_every_path(monkeypatch, n, path):
    # M1: 候选行数 17 / 18 / 30 三档; 粗选 / 合并理解 / 向量召回都不列上传表。选项表只留前 k-特殊选项数个,
    # 上传候选放末尾会被静默截掉, 模型看不到它, 系统能力直接抢答。同一组模型概率, 只有行数和路径不同。
    rows = _many_rows(n)
    prompts = []
    weights = {'UPLOAD_ANALYSIS': 0.9, 'ROW_00': 0.05}
    client = _client(monkeypatch, weights, prompts, rows=rows, merged=(path == 'merged'), recall_all=True)
    data = _post(client, phrase_codes=['ROW_01', 'ROW_02'] if path == 'phrase_hints' else None)
    choice_prompts = [p for p in prompts if 'UPLOAD_ANALYSIS' in p and 'ROW_00' in p]
    assert choice_prompts, (path, n, '决策层没看到上传候选')
    assert (data.get('bestMatch') or {}).get('intentCode') == 'UPLOAD_ANALYSIS', (path, n, data.get('bestMatch'))
    assert data['requiresConfirmation'] is False
    assert prompts, '阳性对照: 模型确实被调用过'
