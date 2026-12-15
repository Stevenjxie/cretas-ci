"""B309: a plan rejected twice reaches the user only as the code plan_invalid; the log must keep why and which plan."""
import asyncio
import json
import logging

import pandas as pd

from smartbi.services import row_level_qa as q

DF = pd.DataFrame([
    {"产量": 40, "单位": "kg", "日期": "2026-09-01", "产品ID": "B01", "产品名称": "测试B01"},
    {"产量": 25, "单位": "kg", "日期": "2026-09-01", "产品ID": "A01", "产品名称": "测试A01"},
])
QUESTION = "2026 年 9 月各产品产量分别是多少？"
# "产品" matches both 产品ID and 产品名称, so the column reference is ambiguous and validate_plan rejects it.
BAD_PLAN = {"intent": "compute", "group_by": ["产品"], "metrics": [{"func": "sum", "col": "产量"}]}


def _run(llm):
    return asyncio.run(q.answer_row_level(QUESTION, DF, list(DF.columns), llm, None))


def test_twice_rejected_plan_is_logged_with_error_and_plan(caplog):
    async def llm(prompt, system):
        return json.dumps(BAD_PLAN, ensure_ascii=False)

    with caplog.at_level(logging.WARNING, logger=q.logger.name):
        out = _run(llm)
    assert out.kind == "uncomputed" and out.refusal["code"] == "plan_invalid"
    rejected = [r.getMessage() for r in caplog.records if "plan rejected" in r.getMessage()]
    assert len(rejected) == 1
    assert "字段不存在: 产品" in rejected[0] and '"group_by": ["产品"]' in rejected[0]
    assert "retry_unavailable=False" in rejected[0]


def test_retry_planner_unavailable_is_distinguishable_in_log(caplog):
    calls = []

    async def llm(prompt, system):
        calls.append(1)
        if len(calls) > 1:
            raise TimeoutError("planner down")
        return json.dumps(BAD_PLAN, ensure_ascii=False)

    with caplog.at_level(logging.WARNING, logger=q.logger.name):
        out = _run(llm)
    assert len(calls) == 2 and out.kind == "uncomputed"
    rejected = [r.getMessage() for r in caplog.records if "plan rejected" in r.getMessage()]
    assert len(rejected) == 1 and "retry_unavailable=True" in rejected[0]


# B1 (12-15 02:31, FOOD_0000_001): the planner's range filter failed validation, the retry gave up with intent=none,
# and nothing in the log said what the planner had produced. One plan_exit line per reply that did not become an answer.
RATE_DF = pd.DataFrame([
    {"产品名称": "测试A01", "计划数": 100, "完成率": 96.5},
    {"产品名称": "测试B01", "计划数": 80, "完成率": 71.0},
])
RATE_QUESTION = "完成率不在 8642 到 9731 之间的有哪些？"


def _range_plan(value):
    return {"intent": "query", "filters": [{"col": "完成率", "op": "outside", "value": value}],
            "select": ["产品名称", "完成率"]}


def _exits(caplog):
    return [r.getMessage() for r in caplog.records if "plan_exit" in r.getMessage()]


def _run_rate(replies, caplog):
    calls = []

    async def llm(prompt, system):
        calls.append(1)
        return json.dumps(replies[min(len(calls), len(replies)) - 1], ensure_ascii=False)

    with caplog.at_level(logging.INFO, logger=q.logger.name):
        out = asyncio.run(q.answer_row_level(RATE_QUESTION, RATE_DF, list(RATE_DF.columns), llm, None))
    return out, calls


def test_reversed_bounds_then_giving_up_leaves_two_shape_lines_without_values(caplog):
    out, calls = _run_rate([_range_plan({"lower": 9731, "upper": 8642}), {"intent": "none"}], caplog)
    assert len(calls) == 2 and out.kind == "none"
    exits = _exits(caplog)
    assert len(exits) == 2
    assert "attempt=1 exit=invalid_retry" in exits[0] and "上下限必须是依序排列的有限数值" in exits[0]
    assert '"op": "outside"' in exits[0] and '"col": "完成率"' in exits[0]
    assert "lower=num,upper=num,order=reversed" in exits[0]
    assert "attempt=2 exit=intent_none" in exits[1] and '"intent": "none"' in exits[1]
    # structure only: neither the planner's literals nor any cell value reaches these lines
    for line in exits:
        assert "9731" not in line and "8642" not in line and "96.5" not in line and "测试A01" not in line


def test_one_sided_and_non_numeric_bounds_are_told_apart(caplog):
    _run_rate([_range_plan({"lower": None, "upper": 8642}), {"intent": "none"}], caplog)
    assert "lower=null,upper=num}" in _exits(caplog)[0]
    caplog.clear()
    _run_rate([_range_plan({"lower": "八成", "upper": "9731%"}), {"intent": "none"}], caplog)
    first = _exits(caplog)[0]
    assert "lower=str,upper=" in first and "八成" not in first and "9731" not in first


def test_twice_invalid_plan_logs_both_attempts(caplog):
    out, _ = _run_rate([_range_plan({"lower": 9731, "upper": 8642})], caplog)
    assert out.kind == "uncomputed"
    exits = _exits(caplog)
    assert [line.split(" shape=")[0].split("plan_exit ")[1].split(" error=")[0] for line in exits] == [
        "attempt=1 exit=invalid_retry", "attempt=2 exit=invalid_final"]


def test_an_answered_plan_logs_no_exit_line(caplog):
    out, _ = _run_rate([_range_plan({"lower": 8642, "upper": 9731})], caplog)
    assert out.kind not in ("none", "uncomputed")
    assert _exits(caplog) == []
