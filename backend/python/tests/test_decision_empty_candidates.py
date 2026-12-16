"""Offline API -> Orchestrator.match -> real combo and decision slot."""
import asyncio
from dataclasses import replace
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from ai import api, legacy_exit_metrics
from ai.dto import CandidateIntentDto, IntentMatchRequest, MatchMethod
from ai.matcher.candidates import BlendRetriever
from ai.matcher.decision import DecisionMatcher, RequestPurpose
from ai.orchestrator import Orchestrator
from common import llm_router as router
from tests.test_ai_decision_fallback_combo import CFG, FakeSemantic, LegacyMustNotRun, _boom, _isolate
from tests.test_decision_json_free_tail import ROWS as ORDER_ROWS, env, _ok, _skip_all_but
from tests.test_weimei_ask_1212 import REPORT, COUNT, WRITE, ROWS

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")
WM = "FOOD_0000_001"


def turn(monkeypatch, target, *, factory=WM, locale="it-IT", permissions=(), local=False, vector=False):
    _skip_all_but(monkeypatch, [])
    monkeypatch.delenv("LLM_LOCAL_CANADA_API_KEY", raising=False)
    if local:
        monkeypatch.setenv("LLM_LOCAL_CANADA_API_KEY", "fixture")
    monkeypatch.setattr(router, "decision_choice_available", lambda: True)
    monkeypatch.setattr(router, "decision_choice_enabled", lambda: True)
    luna = AsyncMock(side_effect=_boom("cb_open"))
    monkeypatch.setattr(router, "call_decision_choice_batch", luna)
    monkeypatch.setattr(router, "call_decision_choice", luna)
    monkeypatch.setattr(router, "aliyun_decision_enabled", lambda: True)
    offered = []

    async def workspace(state, choices, *, name="intent", timeout=2.0):
        if name == "intent":
            offered.extend(c for c, _ in choices if c in (REPORT, COUNT, WRITE))
            return {c: float(c == target) for c, _ in choices}
        if name == "act":
            return {"NEW_TASK": 1.0}
        raise _boom("unavailable")

    monkeypatch.setattr(router, "call_aliyun_decision_choice", workspace)
    matcher = DecisionMatcher()
    matcher.request_purpose = AsyncMock(return_value=RequestPurpose.CURRENT)
    retriever = BlendRetriever(None)
    if factory == "F006" or vector:
        retriever.match = AsyncMock(return_value=[
            CandidateIntentDto(intentCode=COUNT, intentName="count", confidence=.9, matchMethod=MatchMethod.SEMANTIC)])
    rerank = SimpleNamespace(scores=AsyncMock(return_value=[.99]))
    orch = Orchestrator(FakeSemantic(), FakeSemantic(), LegacyMustNotRun(), decision_matcher=matcher,
                        candidate_retriever=retriever, rerank_client=rerank,
                        config=replace(CFG, decision_candidates="rerank", decision_k=2))
    rows = [dict(r, business_type="FACTORY", factory_id=None) for r in ORDER_ROWS] if local else [ROWS[2], *ROWS[:2]]
    monkeypatch.setattr(api, "get_current_snapshot", lambda: SimpleNamespace(rows=rows))
    req = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(ai_orchestrator=orch)),
                          headers={"Accept-Language": locale})
    query = "Elimina il lotto" if target == WRITE else "W41 计划完成了多少品项"
    if locale == "it-IT" and target != WRITE:
        query = "Quanti articoli del piano W41 sono stati completati?"
    body = IntentMatchRequest(query="Qual è lo stato dell'ordine?" if local else query,
                              factoryId=factory, userId="7", role="department_admin", businessType="FACTORY",
                              mode="OPERATE", userPermissions=list(permissions))
    result = asyncio.run(api._do_match(req, body))
    assert luna.await_count
    if factory == "F006":
        rerank.scores.assert_awaited_once()
    else:
        rerank.scores.assert_not_awaited()
    return result, offered


@pytest.mark.parametrize("locale", ["zh-CN", "it-IT"])
def test_zero_recall_read(monkeypatch, env, locale):
    result, offered = turn(monkeypatch, REPORT, locale=locale, permissions=["production:read_write"])
    assert sorted(offered) == sorted([WRITE, REPORT])
    assert result.bestMatch.intentCode == REPORT and not result.requiresConfirmation
    assert result.timingMs["emptyCandidatesFallback"] == 1
    assert result.timingMs["rerankSkippedLocale" if locale == "it-IT" else "rerankFallback"] == 1


def test_zero_recall_write_needs_confirmation(monkeypatch, env):
    result, offered = turn(monkeypatch, WRITE, permissions=["production:read_write"])
    assert WRITE in offered
    assert result.requiresConfirmation and result.bestMatch is None
    assert result.topCandidates[0].intentCode == WRITE
    assert "fallbackWriteToJava" not in result.timingMs


def test_zero_recall_excludes_denied_intent(monkeypatch, env):
    result, offered = turn(monkeypatch, REPORT)
    assert WRITE not in offered
    assert sorted(offered) == sorted([REPORT, COUNT]) and result.bestMatch.intentCode == REPORT


def test_f006_reranks_normally(monkeypatch, env):
    result, offered = turn(monkeypatch, COUNT, factory="F006", locale="zh-CN")
    assert offered == [COUNT] and result.bestMatch.intentCode == COUNT
    assert result.timingMs["rerankOk"] == 1 and "emptyCandidatesFallback" not in result.timingMs


def test_italian_local_shortlist_precedes_catalog(monkeypatch, env, caplog):
    with caplog.at_level("INFO"):
        result, _ = turn(monkeypatch, "ORDER_STATUS", local=True)
    assert result.bestMatch.intentCode == "ORDER_STATUS"
    assert result.timingMs["rerankSkippedLocale"] == result.timingMs["shortlistOk"] == 1
    assert "emptyCandidatesFallback" not in result.timingMs
    assert env == [(*router._LOCAL_PAIR, False)]
    assert "slot=decision OK via local_canada/qwen3:8b" in caplog.text


def test_italian_failed_shortlist_discards_uncovered_vector(monkeypatch, env, caplog):
    with caplog.at_level("INFO"):
        result, offered = turn(monkeypatch, REPORT, vector=True, permissions=["production:read_write"])
    assert COUNT not in offered and result.bestMatch.intentCode == REPORT
    assert "emptyCandidatesFallback=1 count=2 visible=3 cap=2 order=visible_first" in caplog.text


def test_local_json_only(monkeypatch, env):
    _skip_all_but(monkeypatch, [])
    monkeypatch.setenv("LLM_LOCAL_CANADA_API_KEY", "fixture")
    matcher = DecisionMatcher()
    assert asyncio.run(matcher.shortlist("query", "department_admin", ORDER_ROWS)) == ["ORDER_STATUS"]
    with pytest.raises(router.LLMChainExhausted):
        asyncio.run(matcher.choose_qwen("query", "department_admin", ROWS))
    with pytest.raises(router.LLMChainExhausted):
        asyncio.run(router.call_chain(router.SLOT.DECISION, {"messages": []}))
    assert env == [(*router._LOCAL_PAIR, False)]


def test_purpose_unavailable_never_uses_local_tail(monkeypatch, env):
    _skip_all_but(monkeypatch, [])
    monkeypatch.setenv("LLM_LOCAL_CANADA_API_KEY", "fixture")
    monkeypatch.setattr(router, "decision_choice_available", lambda: True)
    monkeypatch.setattr(router, "aliyun_decision_enabled", lambda: False)
    luna = AsyncMock(side_effect=_boom("cb_open"))
    monkeypatch.setattr(router, "call_decision_choice", luna)
    monkeypatch.setattr(router, "call_decision_choice_batch", luna)
    monkeypatch.setattr("tests.test_decision_json_free_tail._ok", lambda _: _ok('{"purpose":"CURRENT"}'))
    matcher = DecisionMatcher()
    purpose = asyncio.run(matcher.request_purpose("test", "department_admin"))
    luna.assert_awaited_once()
    assert purpose is None
    assert env == []
    monkeypatch.setattr("tests.test_decision_json_free_tail._ok", _ok)
    assert asyncio.run(matcher.shortlist("test", "department_admin", ORDER_ROWS)) == ["ORDER_STATUS"]
    assert env == [(*router._LOCAL_PAIR, False)]


def test_valid_empty_shortlist_keeps_no_candidates(monkeypatch, env):
    shortlists = []
    shortlist = DecisionMatcher.shortlist

    async def observe(*args, **kwargs):
        result = await shortlist(*args, **kwargs)
        shortlists.append(result)
        return result

    monkeypatch.setattr(DecisionMatcher, "shortlist", observe)
    monkeypatch.setattr(LegacyMustNotRun, "match", AsyncMock(return_value=[]))
    reasons = []
    original = legacy_exit_metrics.set_decision_none_reason

    def record(reason):
        reasons.append(reason)
        original(reason)

    monkeypatch.setattr(legacy_exit_metrics, "set_decision_none_reason", record)
    monkeypatch.setattr("tests.test_decision_json_free_tail._ok", lambda _: _ok('{"candidates":[]}'))
    result, offered = turn(monkeypatch, "ORDER_STATUS", local=True)
    assert shortlists == [[]]
    assert "emptyCandidatesFallback" not in result.timingMs
    assert "decision_no_candidates" in reasons and result.bestMatch is None and not offered


def test_domain_scope_before_cap(monkeypatch, env, caplog):
    monkeypatch.setattr("ai.orchestrator.domain_scope", lambda query, rows, *a, **kw:
                        SimpleNamespace(narrowed=True, rows=rows[1:], domains={"production"}))
    with caplog.at_level("INFO"):
        result, offered = turn(monkeypatch, COUNT, permissions=["production:read_write"])
    assert sorted(offered) == sorted([REPORT, COUNT])
    assert result.bestMatch.intentCode == COUNT
    assert "visibleBeforeScope=3 visibleAfterScope=2" in caplog.text
