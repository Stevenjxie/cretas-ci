"""REPORT-WORK-CLARIFY-1201: 「目的这一步不可用」不等于「目的判成不是当前任务」。

目的一步失败 / 空 / 超时 / 坏 JSON 时, 已选中的写意图不能被压成单按钮澄清, 要照常交给后续写前确认;
目的明确判成非当前任务时仍压住写意图 (阴性对照)。
  - 单元: Orchestrator + FakeDecision (目的一步 None / 抛异常);
  - 真实入口: POST /api/ai/intent/match + 真 DecisionMatcher, 只桩掉模型 IO (空 / 坏 JSON / 抛异常 / 正常非 CURRENT)。
"""
import asyncio
import json
import re

import pytest
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from ai import api, registry
from ai.config import AIConfig
from ai.db import IntentSnapshot
from ai.dto import CandidateIntentDto, MatchMethod
from ai.matcher import candidates
from ai.matcher.candidates import BlendRetriever
from ai.matcher.decision import DecisionMatcher, RequestPurpose
from ai.orchestrator import Orchestrator

WRITE = "REPORT_WORK_CREATE"
WROW = {"id": "9", "intent_code": WRITE, "intent_name": "我要报工", "description": "登记生产报工产量",
        "keywords": None, "intent_category": "PRODUCTION", "business_type": "FACTORY", "factory_id": None,
        "sensitivity_level": "HIGH", "is_active": True, "similarity": .9}
CFG = AIConfig(decision_business_types="FACTORY", decision_auto_threshold=0.7, decision_fallback="legacy",
               decision_special_options=True)


@pytest.fixture(autouse=True)
def _empty_registry():
    registry.set_registry(registry.RegistrySnapshot())
    yield
    registry.set_registry(registry.RegistrySnapshot())


class _Sem:
    async def match(self, *a, **k):
        return []


class _Fake:
    def __init__(self, purpose):
        self.purpose = purpose

    async def request_purpose(self, query, role, history=None):
        if isinstance(self.purpose, Exception):
            raise self.purpose
        return self.purpose

    async def shortlist(self, query, role, visible, history=None):
        return [WRITE]

    async def choose(self, query, role, options, history=None, special_options=False):
        return {WRITE: 0.95}


def _unit(purpose):
    orch = Orchestrator(semantic_matcher=_Sem(), classifier_matcher=_Sem(), llm_matcher=_Sem(),
                        decision_matcher=_Fake(purpose), candidate_retriever=_Sem(), config=CFG)
    return asyncio.run(orch.match(query="我要报工，产量100", factoryId="F006", businessType="FACTORY", userId="u",
                                  role="operator", visible_intents=[WROW], history=[], min_confidence=0.7,
                                  enable_llm=True))


def _assert_write_goes_on(timing_result):
    r = timing_result
    assert r.bestMatch is not None and r.bestMatch.intentCode == WRITE
    assert [c.intentCode for c in r.topCandidates][:1] == [WRITE]
    assert not r.timingMs.get("purposeConfirmationOnly")
    assert not r.timingMs.get("requestPurposeUnavailable") and not r.timingMs.get("decisionNone")


def test_unit_purpose_none_does_not_downgrade_selected_write():
    _assert_write_goes_on(_unit(None))


def test_unit_purpose_raises_is_handled_like_unavailable():
    # request_purpose 自己吞掉异常返回 None; 这里模拟的是决策层之上的 None 形态, 抛异常由真实入口测试覆盖
    class Swallow(_Fake):
        async def request_purpose(self, query, role, history=None):
            try:
                raise TimeoutError("purpose timeout")
            except Exception:  # noqa: BLE001
                return None
    orch = Orchestrator(semantic_matcher=_Sem(), classifier_matcher=_Sem(), llm_matcher=_Sem(),
                        decision_matcher=Swallow(None), candidate_retriever=_Sem(), config=CFG)
    r = asyncio.run(orch.match(query="我要报工，产量100", factoryId="F006", businessType="FACTORY", userId="u",
                               role="operator", visible_intents=[WROW], history=[], min_confidence=0.7,
                               enable_llm=True))
    _assert_write_goes_on(r)


@pytest.mark.parametrize("purpose", [RequestPurpose.INFORMATION_ONLY, RequestPurpose.UNRESOLVED])
def test_unit_explicit_non_current_purpose_still_holds_the_write(purpose):
    r = _unit(purpose)
    assert r.bestMatch is None and r.requiresConfirmation
    assert r.timingMs["purposeConfirmationOnly"] == 1
    assert [c.intentCode for c in r.topCandidates] == [WRITE]


# ---------------- 真实入口 ----------------

class _Connection:
    async def fetch(self, sql, *args):
        return [WROW] if "FROM ai_intent_configs" in sql else []


class _Pool:
    def acquire(self):
        class Context:
            async def __aenter__(self):
                return _Connection()

            async def __aexit__(self, *args):
                pass
        return Context()


def _app(monkeypatch, purpose_mode):
    async def embedding(_query):
        return [0.0] * 768
    monkeypatch.setattr(candidates, "get_embedding_cached", embedding)
    monkeypatch.setattr(api, "get_current_snapshot", lambda: IntentSnapshot(rows=[WROW]))
    monkeypatch.setattr(registry, "get_registry", lambda: registry.RegistrySnapshot())
    dec = DecisionMatcher()

    async def model(payload, **kwargs):
        if payload["max_tokens"] == 32:  # 目的一步
            if purpose_mode == "raise":
                raise OSError("purpose timeout")
            content = {"empty": "", "bad_json": "{not json", "unresolved": json.dumps({"purpose": "UNRESOLVED"})
                       }[purpose_mode]
            return {"choices": [{"message": {"content": content}}]}
        if payload["max_tokens"] != 1:
            return {"choices": [{"message": {"content": json.dumps({"candidates": [WRITE]})}}]}
        letter = re.search(rf"^([A-T])\. {WRITE}：", payload["messages"][1]["content"], re.M).group(1)
        return {"choices": [{"logprobs": {"content": [{"top_logprobs": [{"token": letter, "logprob": 0.0}]}]}}]}
    monkeypatch.setattr(dec, "_call", model)
    retriever = BlendRetriever(_Pool())
    app = FastAPI()

    @app.middleware("http")
    async def local_auth(request: Request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = "F006"
        return await call_next(request)
    app.include_router(api.router)
    app.state.ai_orchestrator = Orchestrator(retriever, None, None, decision_matcher=dec,
                                             candidate_retriever=retriever, config=CFG)
    return app


def _post(app):
    response = TestClient(app).post("/api/ai/intent/match", json={
        "query": "我要报工，产量100", "factoryId": "F006", "businessType": "FACTORY", "userId": "1686",
        "role": "operator", "history": []}, headers={"X-Factory-Id": "F006"})
    assert response.status_code == 200 and response.json()["success"] is True
    return response.json()["data"]


@pytest.mark.parametrize("mode", ["empty", "bad_json", "raise"])
def test_entry_purpose_step_unavailable_does_not_downgrade_write(monkeypatch, mode):
    data = _post(_app(monkeypatch, mode))
    assert data["decisionTrace"]["decisionAttempts"][0]["purpose"] == "UNAVAILABLE"  # 仪器: 目的一步确实没出结果
    assert data["bestMatch"]["intentCode"] == WRITE
    assert data["topCandidates"][0]["intentCode"] == WRITE
    assert not data["timingMs"].get("purposeConfirmationOnly")
    assert not data["timingMs"].get("requestPurposeUnavailable")


def test_entry_explicit_non_current_purpose_still_holds_write(monkeypatch):
    data = _post(_app(monkeypatch, "unresolved"))
    assert data["decisionTrace"]["decisionAttempts"][0]["purpose"] == "UNRESOLVED"
    assert data["bestMatch"] is None and data["requiresConfirmation"]
    assert data["timingMs"]["purposeConfirmationOnly"] == 1
