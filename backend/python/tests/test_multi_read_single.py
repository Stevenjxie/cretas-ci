"""B863: real API and orchestration, scripted model responses."""
from dataclasses import replace

import pytest

from ai.matcher.decision import READ_SET_NAME
from common import llm_router
from tests.test_weimei_ask_1212 import CFG, Matcher, PROD_ACT, ROWS, WRITE, _do_match, _isolate, _models, _row

A = "PRODUCTION_LINE_OUTPUT_RANK"
B = "REPORT_COST_VARIANCE"
QUERY = "查询2026年11月生产计划成本差异报表，列出计划成本、实际成本和差异金额。"


@pytest.mark.parametrize("pick,p,threshold,expected", [
    pytest.param(B, .89, .60, B, id="reproduce"),
    pytest.param(B, .60, .60, B, id="boundary"),
    pytest.param(B, .59, .60, A, id="low"),
    pytest.param(B, .50, .40, A, id="tie"),
    pytest.param("NONE", .89, .60, A, id="none"),
    pytest.param(WRITE, .89, .60, A, id="write"),
    pytest.param("HIDDEN_READ", .89, .60, A, id="hidden"),
    pytest.param(f"{A}+{B}", .89, .60, A, id="both"),
])
def test_single_recheck(monkeypatch, _isolate, caplog, pick, p, threshold, expected):
    scores = {A: .21, B: .16, WRITE: .01, "NONE": .01, "CLARIFY": .01}
    rows = [_row(1, A, "产线产量", ""), _row(2, B, "成本差异", ""), ROWS[2]]
    matcher = Matcher(act=PROD_ACT, qwen_intent={})
    offered = []

    async def choice(messages, choices, *, name, **kwargs):
        if name == READ_SET_NAME:
            offered.extend(code for code, _ in choices)
            return {code: p if code == pick else 1 - p if code == A else 0. for code in offered}
        return {letter: scores[desc.split("：", 1)[0]] for letter, desc in choices}

    async def predicate(*args, **kwargs):
        return 0.

    async def invalid_set(query, role, candidates, history):
        # The normal decoder cannot emit an unoffered key. Exercise the consumer too.
        offered.extend(row["intent_code"] for row in candidates)
        return {(pick,): p, (A,): 1 - p}

    _models(monkeypatch, _isolate)
    monkeypatch.setattr(llm_router, "decision_choice_enabled", lambda: True)
    monkeypatch.setattr(llm_router, "decision_choice_available", lambda: True)
    monkeypatch.setattr(llm_router, "call_decision_choice", choice)
    monkeypatch.setattr(llm_router, "call_decision_predicate", predicate)
    invalid = pick in (WRITE, "HIDDEN_READ")
    if invalid:
        monkeypatch.setattr(matcher, "read_set", invalid_set)
    caplog.set_level("INFO", logger="ai.orchestrator")
    res = _do_match(matcher, QUERY, rows=rows, cfg=replace(CFG, multi_read_threshold=threshold),
                    monkeypatch=monkeypatch)
    assert res.bestMatch.intentCode == expected
    assert set(offered) == ({A, B} if invalid else {A, B, f"{A}+{B}", "NONE"})
    assert res.timingMs["lunaReadWithDefaults"] and not res.requiresConfirmation
    logs = [m for m in caplog.messages if "multiReadSingleOverride=" in m]
    if expected == B:
        assert res.confidence == p and res.topCandidates[0].intentCode == B
        assert res.timingMs["purposeReadOnly"] == 1
        assert logs == [f"multiReadSingleOverride=1 from={A} to={B} p={p:.4f}"]
    else:
        assert not logs
    if pick == f"{A}+{B}":
        assert res.isMultiIntent and res.timingMs["multiReadExecute"]
        assert [item.intentCode for item in res.additionalIntents] == [B]
    else:
        assert not res.isMultiIntent and not res.additionalIntents and not res.timingMs.get("multiReadExecute")
