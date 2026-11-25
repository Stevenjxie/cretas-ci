"""Match API -> actual chooser prompt wiring. Only model/embedding/DB IO is stubbed.

This contract verifies the prompt reaches the real entry. Live frozen-suite and
live prompt-removal mutation measurements establish classification performance.
"""
import json
import re

from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
import pytest

from ai import api, registry
from ai.config import AIConfig
from ai.db import IntentSnapshot
from ai.matcher import candidates
from ai.matcher.candidates import BlendRetriever
from ai.matcher.decision import DecisionMatcher, STRICT_SYSTEM, parse_request_purpose
from ai.orchestrator import Orchestrator

ROW={'id':'1','intent_code':'MATERIAL_BATCH_QUERY','intent_name':'原料库存查询',
     'description':'查询原料库存','keywords':'["库存"]','intent_category':'MATERIAL',
     'business_type':'FACTORY','factory_id':None,'is_active':True,'similarity':.9}

class Connection:
    async def fetch(self,sql,*args):
        return [ROW] if 'FROM ai_intent_configs' in sql else []

class Pool:
    def acquire(self):
        class Context:
            async def __aenter__(self):return Connection()
            async def __aexit__(self,*args):pass
        return Context()

@pytest.mark.parametrize('query,choice,purpose,write,matched',[
    ('请介绍仓库页面上的筛选控件怎么使用','NONE','CURRENT',False,False),
    ('等新品到货以后可能需要预留一些材料，现在先讨论方案','CLARIFY','UNRESOLVED',False,False),
    ('请查当前原料的可用库存','MATERIAL_BATCH_QUERY','INFORMATION_ONLY',False,True),
    ('为安排下一班生产，需要了解目前还剩多少原料','MATERIAL_BATCH_QUERY','UNRESOLVED',False,True),
    ('请查原料库存','MATERIAL_BATCH_QUERY','unavailable',False,True),
    ('现有原料有多少？','MATERIAL_BATCH_QUERY','malformed',False,True),
    ('怎么提交采购审批？','PURCHASE_ORDER_APPROVE','INFORMATION_ONLY',True,False),
    ('这张采购审批怎么弄？','PURCHASE_ORDER_APPROVE','UNRESOLVED',True,False),
    ('审批这张采购订单','PURCHASE_ORDER_APPROVE','unavailable',True,False),
    ('审批采购订单的按钮在哪？','PURCHASE_ORDER_APPROVE','malformed',True,False),
    ('采购审批该怎么处理？','CLARIFY','INFORMATION_ONLY',True,False),
    ('怎么降低成本','NONE','CONSULTATION',False,False),
    ('HACCP 是什么','NONE','CONSULTATION',False,False),
    ('为什么这个月成本高','SMART_INDICATOR_QUERY','CONSULTATION',False,True),
    ('采购审批怎么操作','PURCHASE_ORDER_APPROVE','CONSULTATION',True,False),
    ('谢谢','NONE','SOCIAL',False,False),
    ('谢谢，顺便看一下当前原料库存','MATERIAL_BATCH_QUERY','SOCIAL',False,True),
    ('谢谢','PURCHASE_ORDER_APPROVE','SOCIAL',True,False),
    ('请查当前原料库存','MATERIAL_BATCH_QUERY','CURRENT',False,True),
])
def test_request_purpose_in_real_match_entry(monkeypatch,query,choice,purpose,write,matched):
    observed=[]
    row = ROW
    if write:
        row = {**ROW, 'intent_code': 'PURCHASE_ORDER_APPROVE', 'intent_name': '采购审批',
               'sensitivity_level': 'HIGH', 'required_permission': 'purchase:write'}
    elif choice == 'SMART_INDICATOR_QUERY':
        row = {**ROW, 'intent_code': 'SMART_INDICATOR_QUERY', 'intent_name': '指标查询'}
    code = row['intent_code']
    async def embedding(_query):return [0.0]*768
    monkeypatch.setattr(candidates,'get_embedding_cached',embedding)
    monkeypatch.setattr(api,'get_current_snapshot',lambda:IntentSnapshot(rows=[row]))
    monkeypatch.setattr(registry,'get_registry',lambda:registry.RegistrySnapshot())
    dec=DecisionMatcher()
    async def model(payload,**kwargs):
        observed.append(payload)
        if payload['max_tokens']==32:
            if purpose=='unavailable':raise OSError('local IO test outage')
            if purpose=='malformed':return {'choices':[None]}
            system=payload['messages'][0]['content']
            assert '提到某功能不等于要求现在调用它' in system
            assert '间接表达的真实查询也要理解' in system
            assert '界面位置' in system and '尚未成立的条件' in system
            return {'choices':[{'message':{'content':json.dumps({'purpose':purpose})}}]}
        if payload['max_tokens']!=1:
            return {'choices':[{'message':{'content':json.dumps({'candidates':[code]})}}]}
        system=payload['messages'][0]['content']
        # External model IO contract: distinguish present requests from instructions
        # and untriggered plans, while keeping indirect/contextual requests valid.
        assert system==STRICT_SYSTEM  # Current business requests keep the old chooser.
        options=payload['messages'][1]['content']
        letter=re.search(rf'^([A-T])\. {choice}：',options,re.M).group(1)
        top = [{'token':letter,'logprob':0.0}]
        if choice == 'CLARIFY':
            rel = re.search(rf'^([A-T])\. {code}：', options, re.M).group(1)
            top.append({'token':rel,'logprob':-2.0})
        return {'choices':[{'logprobs':{'content':[{'top_logprobs':top}]}}]}
    monkeypatch.setattr(dec,'_call',model)
    retriever=BlendRetriever(Pool())
    app=FastAPI()
    @app.middleware('http')
    async def local_auth(request:Request,call_next):
        request.state.auth_method='internal';request.state.factory_id='F006'
        return await call_next(request)
    app.include_router(api.router)
    app.state.ai_orchestrator=Orchestrator(retriever,None,None,decision_matcher=dec,
        candidate_retriever=retriever,config=AIConfig(decision_business_types='FACTORY',decision_special_options=True,
            decision_fallback='legacy'))
    response=TestClient(app).post('/api/ai/intent/match',json={
        'query':query,'factoryId':'F006','businessType':'FACTORY','userId':'1686','role':'operator','history':[]},
        headers={'X-Factory-Id':'F006'})
    assert response.status_code==200 and response.json()['success'] is True
    data=response.json()['data']
    assert bool(data['bestMatch'])==matched
    assert {p['max_tokens'] for p in observed} >= {1, 32}
    attempt, = data['decisionTrace']['decisionAttempts']
    assert attempt['selectedIntent'] == (None if choice in ('NONE', 'CLARIFY') else code)
    assert code in attempt['candidateCodes']
    assert attempt['purpose'] == ('UNAVAILABLE' if purpose in ('unavailable', 'malformed') else purpose)
    assert attempt['decisionMs'] >= 0 and attempt['purposeMs'] >= 0
    if purpose in ('CONSULTATION', 'SOCIAL') and not matched:
        expected_type = 'GENERAL_QUESTION' if purpose == 'CONSULTATION' else 'CONVERSATIONAL'
        assert data['questionType'] == expected_type
        assert data['timingMs']['decisionNone'] == 1
        assert data['requiresConfirmation'] is False
        assert data['topCandidates'] == []
        assert data['conversationMessage'] is None
    elif choice == 'NONE':
        assert data['timingMs']['decisionNone']==1
        assert attempt['choice'] == '__NONE__'
        assert data['requiresConfirmation'] is False
    elif choice == 'CLARIFY':
        assert data['requiresConfirmation'] is True
        assert data['clarificationQuestion'] and not data['topCandidates']
        assert attempt['choice'] == '__CLARIFY__'
    elif write:
        assert data['requiresConfirmation'] is True
        assert data['clarificationQuestion']
        assert [candidate['intentCode'] for candidate in data['topCandidates']] == [code]
        assert data['timingMs']['purposeConfirmationOnly'] == 1
        assert data['timingMs']['decisionNone'] == 1
        assert attempt['probabilities'][code] == 1.0
    else:
        assert data['bestMatch']['intentCode'] == code
        assert data['requiresConfirmation'] is False
        if purpose == 'CURRENT':
            assert data['questionType'] == 'OPERATIONAL_COMMAND'
            assert not data['timingMs'].get('purposeReadOnly')
        else:
            assert data['timingMs']['purposeReadOnly'] == 1
            assert not data['timingMs'].get('decisionNone')
            assert not data['timingMs'].get('requestPurposeConsultation')
            assert not data['timingMs'].get('requestPurposeSocial')


@pytest.mark.parametrize('raw',['{}','{"purpose":"CURRENT","confidence":1}','{"purpose":"unknown"}','null','garbled'])
def test_unknown_purpose_is_not_current(raw):
    assert parse_request_purpose(raw) is None
    assert parse_request_purpose('{"purpose":"CURRENT"}').value=='CURRENT'


def test_purpose_runs_concurrently_with_chooser(monkeypatch):
    """organizer 2026-10-09: 串行时线上 p50 684→1124ms。两次模型调用必须重叠, 总时长约等于较慢的那一个。"""
    import asyncio, time
    async def embedding(_query):return [0.0]*768
    monkeypatch.setattr(candidates,'get_embedding_cached',embedding)
    monkeypatch.setattr(api,'get_current_snapshot',lambda:IntentSnapshot(rows=[ROW]))
    monkeypatch.setattr(registry,'get_registry',lambda:registry.RegistrySnapshot())
    dec=DecisionMatcher()
    spans={}
    async def model(payload,**kwargs):
        kind={32:'purpose',1:'choose'}.get(payload['max_tokens'],'shortlist')
        start=time.perf_counter()
        if kind in ('purpose','choose'):
            await asyncio.sleep(0.3)
        spans[kind]=(start,time.perf_counter())
        if kind=='purpose':
            return {'choices':[{'message':{'content':json.dumps({'purpose':'CURRENT'})}}]}
        if kind=='shortlist':
            return {'choices':[{'message':{'content':json.dumps({'candidates':['MATERIAL_BATCH_QUERY']})}}]}
        letter=re.search(r'^([A-T])\. MATERIAL_BATCH_QUERY：',payload['messages'][1]['content'],re.M).group(1)
        return {'choices':[{'logprobs':{'content':[{'top_logprobs':[{'token':letter,'logprob':0.0}]}]}}]}
    monkeypatch.setattr(dec,'_call',model)
    retriever=BlendRetriever(Pool())
    app=FastAPI()
    @app.middleware('http')
    async def local_auth(request:Request,call_next):
        request.state.auth_method='internal';request.state.factory_id='F006'
        return await call_next(request)
    app.include_router(api.router)
    app.state.ai_orchestrator=Orchestrator(retriever,None,None,decision_matcher=dec,
        candidate_retriever=retriever,config=AIConfig(decision_business_types='FACTORY',decision_special_options=True,
            decision_fallback='legacy'))  # 守说话意图接线; 假模型只认旧选择器, 组合退路另测
    response=TestClient(app).post('/api/ai/intent/match',json={
        'query':'请查当前原料的可用库存','factoryId':'F006','businessType':'FACTORY','userId':'1686','role':'operator','history':[]},
        headers={'X-Factory-Id':'F006'})
    data=response.json()['data']
    assert data['bestMatch']['intentCode']=='MATERIAL_BATCH_QUERY'   # 必发生: 现在办的请求照常选中
    assert 'purpose' in spans and 'choose' in spans
    p0,p1=spans['purpose']; c0,c1=spans['choose']
    assert c0 < p1, f'选择器在说话意图结束后才开始 = 串行 (purpose {p0:.3f}-{p1:.3f}, choose {c0:.3f}-{c1:.3f})'
