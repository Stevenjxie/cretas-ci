"""REPORT-WORK-CLARIFY-1201: 「目的这一步不可用」不等于「目的判成不是当前任务」。

目的一步失败 / 空 / 超时 / 坏 JSON 时, 只有已选中的报工写意图 (PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS)
照常交给 Java 写确认; 其余写意图仍压成澄清、读意图仍走 purposeReadOnly (fail closed, 阴性对照);
目的明确判成非当前任务时报工也压住 (阴性对照)。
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

from ai.db import _is_write_row
from ai.orchestrator import PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS

# 真实报工意图码与生产形态 (V20260516_07 sensitivity LOW + V20261119_88 production:read_write)
WRITE = "WORK_PROCESS_TASK_COMPLETE"
WROW = {"id": "9", "intent_code": WRITE, "intent_name": "完成工序", "description": "车间操作工报工",
        "keywords": None, "intent_category": "PRODUCTION", "business_type": "FACTORY", "factory_id": None,
        "sensitivity_level": "LOW", "required_permission": "production:read_write", "is_active": True,
        "similarity": .9}
# 非报工写意图 (阴性对照): 目的不可用时仍要受限
OTHER_WRITE = "PURCHASE_ORDER_APPROVE"
OROW = {**WROW, "id": "10", "intent_code": OTHER_WRITE, "intent_name": "采购审批", "description": "审批采购订单",
        "intent_category": "PROCUREMENT", "sensitivity_level": "HIGH", "required_permission": None}
# 读意图 (阴性对照): 目的不可用时仍走只读 (purposeReadOnly)
READ = "MATERIAL_BATCH_QUERY"
RROW = {**WROW, "id": "11", "intent_code": READ, "intent_name": "原料库存查询", "description": "查原料库存",
        "intent_category": "MATERIAL", "sensitivity_level": "LOW", "required_permission": None}


def test_rows_are_shaped_as_intended():
    # 仪器: 行形态确实是 写 / 写 / 读, 报工在放行集合里、另两个不在
    assert _is_write_row(WROW) and _is_write_row(OROW) and not _is_write_row(RROW)
    assert WRITE in PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS
    assert OTHER_WRITE not in PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS and READ not in PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS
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
    def __init__(self, purpose, code=WRITE):
        self.purpose = purpose
        self.code = code

    async def request_purpose(self, query, role, history=None):
        if isinstance(self.purpose, Exception):
            raise self.purpose
        return self.purpose

    async def shortlist(self, query, role, visible, history=None):
        return [self.code]

    async def choose(self, query, role, options, history=None, special_options=False):
        return {self.code: 0.95}


def _unit(purpose, row=WROW, query="我要报工，产量100"):
    orch = Orchestrator(semantic_matcher=_Sem(), classifier_matcher=_Sem(), llm_matcher=_Sem(),
                        decision_matcher=_Fake(purpose, row["intent_code"]), candidate_retriever=_Sem(), config=CFG)
    return asyncio.run(orch.match(query=query, factoryId="F006", businessType="FACTORY", userId="u",
                                  role="operator", visible_intents=[row], history=[], min_confidence=0.7,
                                  enable_llm=True))


def _assert_write_goes_on(timing_result):
    r = timing_result
    assert r.bestMatch is not None and r.bestMatch.intentCode == WRITE
    assert [c.intentCode for c in r.topCandidates][:1] == [WRITE]
    assert not r.timingMs.get("purposeConfirmationOnly")
    assert not r.timingMs.get("requestPurposeUnavailable") and not r.timingMs.get("decisionNone")
    # 放行 = 交给 Java 写确认, 不是 Python 判成「现在办」/ 不带任何已确认标记
    assert r.timingMs.get("purposeUnavailableWriteToConfirm") == 1
    assert r.readOnlyWriteRequest is None
    assert r.questionType is None or r.questionType.value != "OPERATIONAL_COMMAND"


def test_unit_purpose_none_still_holds_non_report_write():
    r = _unit(None, OROW, "审批采购订单的按钮在哪？")
    assert r.bestMatch is None and r.requiresConfirmation
    assert r.timingMs["purposeConfirmationOnly"] == 1
    assert [c.intentCode for c in r.topCandidates] == [OTHER_WRITE]
    assert not r.timingMs.get("purposeUnavailableWriteToConfirm")


def test_unit_purpose_none_keeps_read_on_read_only_path():
    r = _unit(None, RROW, "请查原料库存")
    assert r.bestMatch is not None and r.bestMatch.intentCode == READ
    assert r.timingMs["purposeReadOnly"] == 1  # 73c3db08d3 的 KeyError 'purposeReadOnly' 就是这里没走到
    assert not r.timingMs.get("purposeUnavailableWriteToConfirm")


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
    assert not r.timingMs.get("purposeUnavailableWriteToConfirm")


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
    assert data["timingMs"].get("purposeUnavailableWriteToConfirm") == 1
    assert data.get("readOnlyWriteRequest") is None


def test_entry_explicit_non_current_purpose_still_holds_write(monkeypatch):
    data = _post(_app(monkeypatch, "unresolved"))
    assert data["decisionTrace"]["decisionAttempts"][0]["purpose"] == "UNRESOLVED"
    assert data["bestMatch"] is None and data["requiresConfirmation"]
    assert data["timingMs"]["purposeConfirmationOnly"] == 1
    assert not data["timingMs"].get("purposeUnavailableWriteToConfirm")
