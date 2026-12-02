"""Which share questions the fixed upload rollup keeps, and which it hands to the planner.

A share with one named measure and an unresolved condition is refused by the rollup, naming
the question. A compound share whose numerator is a row count ("订单条数占产量") names only one
measure but is still handed to the planner.
"""
import pandas as pd
import pytest

from smartbi.services import upload_daily_ask
from smartbi.services.upload_daily_ask import _prepare_upload_rollup, upload_rollup_intent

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
def test_row_count_over_one_measure_is_refused_like_main(locale, question):
    # 降本40 12-01: a compound share handed to the planner would give whole-table shares whenever the model
    # fails to flag a condition, which cannot be evaluated offline. Until the structural guard lands, the
    # upload entry keeps main's honest refusal with no number.
    assert upload_rollup_intent(question) == "share"  # otherwise the rollup is never asked
    prepared = _prepare_upload_rollup(question, FRAME, META, locale)
    assert getattr(prepared, "func", None) is upload_daily_ask.upload_rollup_refusal
    text = prepared().text
    assert text and "%" not in text, text


@pytest.mark.parametrize("locale,question,condition", [
    ("zh-CN", "用饼图显示各产品产量占比，只统计夜班。", "夜班"),
    ("en-US", "Share of production by product, only for the night shift", "night shift"),
])
def test_one_measure_with_unresolved_condition_is_refused_by_name(locale, question, condition):
    assert upload_rollup_intent(question) == "share"
    prepared = _prepare_upload_rollup(question, FRAME, META, locale)
    assert prepared is not None and getattr(prepared, "func", None) is upload_daily_ask.upload_rollup_refusal
    outcome = prepared()
    assert condition in f"{outcome.text or ''}{outcome.answer or ''}"


def test_plain_one_measure_share_is_still_computed_by_the_rollup():
    prepared = _prepare_upload_rollup("各产品产量占比是多少？", FRAME, META, "zh-CN")
    outcome = prepared()
    assert outcome.kind == "computed" and "43.36%" in outcome.answer and "56.64%" in outcome.answer
