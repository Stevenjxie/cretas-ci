"""Which share questions the fixed upload rollup keeps, and which it hands to the planner.

A share the fixed grammar does not parse as a whole (here: one named measure plus an unresolved
condition) is handed to the planner since ASK-PY-INTEG-1300-FIX-1201, which refuses the condition by
name through unresolved_condition. A compound share whose numerator is a row count ("订单条数占产量")
names only one measure and is handed to the planner as before.
"""
import pandas as pd
import pytest

from smartbi.services.upload_daily_ask import _prepare_upload_rollup, upload_rollup_intent
from tests.test_upload_daily_ask import assert_complete, post
from tests.test_weimei_retest_r4 import _clean_agg_cache  # noqa: F401

FRAME = pd.DataFrame([
    {"日期": "2026-10-01", "产品": "A", "产量": 10.5},
    {"日期": "2026-10-02", "产品": "B", "产量": 20.25},
    {"日期": "2026-10-02", "产品": "A", "产量": 5.0},
])
META = [
    {"original_name": "日期", "is_dimension": True},
    {"original_name": "产品", "is_dimension": True},
    {"original_name": "产量", "is_measure": True},
]


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "各产品订单条数占产量的占比是多少？"),
    ("zh-CN", "按产品看记录笔数占产量占比。"),
    ("en-US", "Share of row count over production by product"),
])
def test_row_count_over_one_measure_goes_to_the_planner(locale, question):
    assert upload_rollup_intent(question) == "share"  # otherwise the rollup is never asked
    assert _prepare_upload_rollup(question, FRAME, META, locale) is None


@pytest.mark.parametrize("locale,question,condition", [
    ("zh-CN", "用饼图显示各产品产量占比，只统计夜班。", "夜班"),
    ("en-US", "Share of production by product, only for the night shift", "night shift"),
])
async def test_one_measure_with_unresolved_condition_is_refused_by_name(monkeypatch, locale, question, condition):
    # Converted (ASK-PY-INTEG-1300-FIX-1201): no longer the rollup's sentence-shape refusal. The planner gets the
    # question, names the condition it cannot bind, and the real POST/SSE entry refuses by that name.
    assert upload_rollup_intent(question) == "share"
    assert _prepare_upload_rollup(question, FRAME, META, locale) is None
    plan = {"intent": "compute", "publish": "exact", "group_by": ["产品"],
            "metrics": [{"func": "sum", "col": "产量"}], "include_group_share": True,
            "unresolved_condition": condition}
    events, done, prose, planner = await post(monkeypatch, question, FRAME.to_dict("records"), locale=locale,
                                              plans=[plan])
    assert_complete(events, done)
    assert len(planner) == 1 and not prose
    assert condition in done["answer"] and not done["charts"], done
    for number in ("43.36", "56.64", "15.5", "20.25"):
        assert number not in done["answer"], done["answer"]


def test_plain_one_measure_share_is_still_computed_by_the_rollup():
    prepared = _prepare_upload_rollup("各产品产量占比是多少？", FRAME, META, "zh-CN")
    outcome = prepared()
    assert outcome.kind == "computed" and "43.36%" in outcome.answer and "56.64%" in outcome.answer
