import json
from unittest.mock import AsyncMock

import pandas as pd
import pytest

from smartbi.services.row_level_qa import answer_row_level
from smartbi.services.upload_answer_binding import bind_upload_answer


@pytest.mark.asyncio
@pytest.mark.parametrize("locale", ["zh-CN", "it-IT", "en-US"])
async def test_out_of_range_week_uses_source_coverage(locale):
    frame = pd.DataFrame({"周": [f"2026-W{i}" for i in range(40, 45)], "完成数": [9, 22, 0, 13, 11]})
    plan = {"intent": "compute", "filters": [{"col": "周", "op": "==", "value": "2026-W50"}],
            "metrics": [{"name": "完成", "func": "sum", "col": "完成数"}]}
    planner = AsyncMock(return_value=json.dumps(plan))
    outcome = await answer_row_level("这周计划达成率多少", frame, list(frame), planner, bind_answer=True)
    answer = await bind_upload_answer(outcome, "这周计划达成率多少", locale, None, timeout=1, frame=frame)
    planner.assert_awaited_once()
    assert not answer.computed
    assert "W50" in answer.text and "W40" in answer.text and "W44" in answer.text
    assert "W41" not in answer.text and "22" not in answer.text


@pytest.mark.asyncio
async def test_operation_scope_does_not_replace_a_missing_week():
    frame = pd.DataFrame({"周": ["2026-W40", "2026-W44"], "完成数": [9, 11], "计划数": [12, 15]})
    plan = {"intent": "compute", "publish": "exact", "operation": {
        "kind": "share", "filters": [{"col": "周", "op": "==", "value": "W50"}],
        "numerator": {"col": "完成数"}, "denominator": {"col": "计划数"}}}
    planner = AsyncMock(return_value=json.dumps(plan))
    outcome = await answer_row_level("这周计划达成率多少", frame, list(frame), planner, bind_answer=True)
    assert outcome.refusal and outcome.refusal["code"] == "missing_week"
    assert outcome.refusal["detail"] == "2026-W40, 2026-W44"


@pytest.mark.asyncio
async def test_existing_week_returns_its_own_count():
    frame = pd.DataFrame({"周": ["2026-W40", "2026-W41", "2026-W42"], "已产出计划品项数": [9, 22, 0]})
    plan = {"intent": "compute", "publish": "exact", "filters": [{"col": "周", "op": "==", "value": "2026-W41"}],
            "metrics": [{"name": "已产出计划品项数", "func": "sum", "col": "已产出计划品项数"}]}
    planner = AsyncMock(return_value=json.dumps(plan))
    question = "W41 计划完成了多少品项"
    outcome = await answer_row_level(question, frame, list(frame), planner, bind_answer=True)
    answer = await bind_upload_answer(outcome, question, "zh-CN", None, timeout=1, frame=frame)
    assert answer.computed and "22" in answer.text and "31" not in answer.text
