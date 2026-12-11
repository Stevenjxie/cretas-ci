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
