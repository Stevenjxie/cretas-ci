"""B466: preserve the source and replay the two possible upload shapes."""

import json

import pandas as pd
import pytest

from smartbi.services.row_level_qa import answer_row_level
from smartbi.services.upload_overview import overview_upload_text
from tests.test_upload_r9_overview_permission import _route


QUESTION = "这个表的明细产量一共是多少？"
SOURCE = [
    {"日期": day, "产线": line, "产量": qty, "手机号": phone}
    for day, line, qty, phone in [
        ("2026-11-11", "QA-ACC-C1211-B466-甲线", 10, "13000000001"),
        (None, "小计", 10, None),
        ("2026-11-12", "QA-ACC-C1211-B466-乙线", 14, "13000000002"),
        (None, "合计", 24, None),
    ]
]
STORED = SOURCE[::2]
PLAN = {"intent": "compute", "metrics": [{"func": "sum", "col": "产量", "name": "产量"}],
        "filters": [], "publish": "exact"}


@pytest.mark.parametrize("rows", [SOURCE, STORED], ids=["source", "stored"])
async def test_detail_sum_prompt_and_published_answer(monkeypatch, rows):
    answer, prompts, _ = await _route(monkeypatch, QUESTION, rows, PLAN, granted=True, stream=True)
    assert "24.00" in answer and "58.00" not in answer
    assert "Default aggregate input: 2 rows" in prompts[0]
    assert f"automatically excluded: {len(rows) - 2}." in prompts[0]
    example = prompts[0].split("in place of COLUMN: ", 1)[1]
    assert json.JSONDecoder().raw_decode(example.replace("COLUMN", "产量"))[0] == PLAN
    overview = overview_upload_text(pd.DataFrame(rows), None, "zh-CN")
    assert "产量：合计 24" in overview
    assert not any("手机号" in line and ("最小" in line or "最大" in line)
                   for line in overview.splitlines())


@pytest.mark.parametrize("rows,expected", [
    (SOURCE, 24),
    (STORED, 24),
    (SOURCE[:-1] + [dict(SOURCE[-1], 产量=25)], 49),
    (STORED + [dict(SOURCE[-1], 产线="联合合计车间")], 48),
])
async def test_planned_scope_matches_computation(rows, expected):
    async def planner(prompt, system):
        return json.dumps(PLAN)

    frame = pd.DataFrame(rows)
    result = await answer_row_level(QUESTION, frame, list(frame), planner, bind_answer=True)
    assert result.kind == "computed"
    assert result.result.rows == [[expected]]
    assert result.result.summary_uncertain == (expected == 49)
