import asyncio
import copy
import json
import time
from types import SimpleNamespace
import pytest
from smartbi.services import alert_local_ai
from smartbi.services.dataset_alerts import analyze_dataset

ROWS=[{'工单编码':'T1','产品代码':'P','产品名称':'合成产品','单位':'kg','成品良品量':10,'材料成本':None,'人工成本':0}]

@pytest.fixture(autouse=True)
def private_ai_state(monkeypatch,tmp_path):
    monkeypatch.setenv('SMARTBI_ALERT_AI_STATE_FILE',str(tmp_path/'state.sqlite3'))
    monkeypatch.setattr(alert_local_ai,'_lock',asyncio.Lock());alert_local_ai._cache.clear()

def test_local_ai_facts_omit_records_names_amounts_and_user_labels():
    report=analyze_dataset(ROWS,factory_id='A',source_type='api',source_id='x')
    text=json.dumps(alert_local_ai.facts_for(report),ensure_ascii=False)
    assert '合成产品' not in text and 'T1' not in text and '材料成本' not in text and 'factoryId' not in text

@pytest.mark.parametrize('url',['https://example.com:11434','http://127.0.0.1:11434@evil.com','http://127.0.0.1:11434/api','http://localhost:11434?redirect=evil','http://192.168.1.1:11434'])
def test_ai_cannot_egress_to_unconfigured_external_destination(monkeypatch,url):
    monkeypatch.setenv('SMARTBI_ALERT_AI_TRANSPORT','http');monkeypatch.setenv('SMARTBI_ALERT_AI_BASE_URL',url)
    with pytest.raises(ValueError):alert_local_ai.provider_config()

def test_bad_model_output_leaves_rules_and_discloses_unavailability(monkeypatch):
    monkeypatch.setenv('SMARTBI_ALERT_AI_TRANSPORT','ssh')
    monkeypatch.setattr(alert_local_ai,'_lock',asyncio.Lock());alert_local_ai._cache.clear()
    monkeypatch.setattr(alert_local_ai,'infer',lambda *a:{'reviews':[{'alertId':'invented','check':'CHECK_PAYROLL','priority':'high'}]})
    report=analyze_dataset(ROWS,factory_id='A',source_type='api',source_id='x');before=copy.deepcopy(report['items'])
    asyncio.run(alert_local_ai.enrich(report))
    assert report['ai']['status']=='unavailable' and report['items']==before

def test_partial_model_output_never_claims_complete():
    facts=[{'alertId':'A','allowedChecks':['CHECK_SOURCE_VALUES']},{'alertId':'B','allowedChecks':['CHECK_DUPLICATES']}]
    with pytest.raises(ValueError,match='INCOMPLETE'):
        alert_local_ai.validate_response({'reviews':[{'alertId':'A','check':'CHECK_SOURCE_VALUES','priority':'normal'}]},facts)

def test_same_dataset_cache_is_bound_to_tenant_and_model(monkeypatch):
    monkeypatch.setenv('SMARTBI_ALERT_AI_TRANSPORT','ssh');monkeypatch.setenv('SMARTBI_ALERT_AI_MODEL','qwen3:8b')
    monkeypatch.setattr(alert_local_ai,'_lock',asyncio.Lock());alert_local_ai._cache.clear();calls=[]
    def infer(payload,config):
        calls.append(config['model']);facts=json.loads(payload['messages'][1]['content'])['facts']
        return {'reviews':[{'alertId':f['alertId'],'check':f['allowedChecks'][0],'priority':'normal'} for f in facts]}
    monkeypatch.setattr(alert_local_ai,'infer',infer)
    def run(factory):return asyncio.run(alert_local_ai.enrich(analyze_dataset(ROWS,factory_id=factory,source_type='api',source_id='same')))
    assert run('A')['ai']['cacheHit'] is False and run('A')['ai']['cacheHit'] is True
    assert run('B')['ai']['cacheHit'] is False
    monkeypatch.setenv('SMARTBI_ALERT_AI_MODEL','qwen3.8:27b');assert run('A')['ai']['cacheHit'] is False
    assert calls==['qwen3:8b','qwen3:8b','qwen3.8:27b']

def test_model_identity_is_checked_not_merely_echoed_from_config(monkeypatch):
    monkeypatch.setattr(alert_local_ai.subprocess,'run',lambda *a,**k:SimpleNamespace(returncode=0,stdout=json.dumps({'model':'qwen3:8b','message':{'content':'{}'}})))
    with pytest.raises(RuntimeError,match='MODEL_MISMATCH'):
        alert_local_ai.infer({'model':'qwen3.8:27b'}, {'transport':'ssh','host':'canada-mini','model':'qwen3.8:27b'})

def test_model_serializes_cross_tenant_queue_without_hourly_quotas():
    from concurrent.futures import ThreadPoolExecutor
    from threading import Event
    from smartbi.services.alert_ai_coordination import run
    from smartbi.services.alert_ai_coordination import _connection
    _connection().close()  # Schema fsync is separate from inference scheduling.
    started=Event();release=Event();config={'transport':'ssh','host':'synthetic'}
    def slow(*args):started.set();release.wait(20);return {'ok':True}
    with ThreadPoolExecutor(max_workers=2) as pool:
        first=pool.submit(run,slow,{},config,'A',1)
        assert started.wait(10)
        second=pool.submit(run,lambda *a:{'second':True},{},config,'B',2)
        time.sleep(0.05)
        assert not second.done()
        release.set();assert first.result()['ok']
        assert second.result()['second']
    for _ in range(14):run(lambda *a:None,{},config,'A',1)
