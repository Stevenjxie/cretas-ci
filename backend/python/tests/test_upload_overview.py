"""Server-side overview: description questions are answered from this turn's facts, never refused."""

import pandas as pd
import pytest

from smartbi.services.upload_overview import overview_upload_text
from tests.test_upload_daily_ask import assert_complete, post

ROWS = [
    {"日期": "2026-10-01", "产品": "甲", "产量kg": 10, "备注": "a"},
    {"日期": "2026-10-03", "产品": "乙", "产量kg": 32.5, "备注": None},
    {"日期": "2026-10-02", "产品": "甲", "产量kg": 7, "备注": "c"},
]


@pytest.mark.parametrize("locale,rows_text,range_text,total_text,missing_text", [
    ("zh-CN", "数据表共 3 行、4 列", "2026-10-01 至 2026-10-03", "合计 49.50 kg", "缺失行数：备注 1"),
    ("en-US", "The table has 3 rows and 4 columns", "2026-10-01 to 2026-10-03", "total 49.50 kg", "missing values: 备注 1"),
    ("it-IT", "La tabella ha 3 righe e 4 colonne", "da 2026-10-01 a 2026-10-03", "totale 49,50 kg", "mancanti: 备注 1"),
])
def test_overview_states_rows_dates_totals_and_missing(locale, rows_text, range_text, total_text, missing_text):
    text = overview_upload_text(pd.DataFrame(ROWS), None, locale)
    assert rows_text in text and range_text in text and total_text in text and missing_text in text
    assert "最小 7" in text or "min 7" in text or "minimo 7" in text


def test_overview_has_nothing_to_say_without_a_frame():
    assert overview_upload_text(pd.DataFrame(), None, "zh-CN") is None
    assert overview_upload_text(None, None, "zh-CN") is None


async def test_description_question_is_answered_by_the_server_not_refused_and_not_written_by_the_model(monkeypatch):
    events, done, prompts, _ = await post(monkeypatch, "请概述源表记录。", ROWS, answer="The model wrote this.", plans=[{"intent": "overview"}])
    assert_complete(events, done)
    assert not prompts and not done.get("incompleteReason")
    assert done["source"] == "upload_bound_facts"
    assert "数据表共 3 行" in done["answer"] and "49.50 kg" in done["answer"]
    assert "The model wrote this" not in done["answer"]


async def test_model_prose_posing_as_a_computed_answer_is_not_published():
    """Only server-marked deterministic answers are published; text alone never is."""
    from smartbi.services.row_level_qa import RowLevelOutcome
    from smartbi.services.upload_answer_binding import bind_upload_answer

    async def select(prompt, system):
        raise AssertionError("no model call is allowed")

    disguised = RowLevelOutcome("computed", answer="The model wrote this: total is 999.")
    bound = await bind_upload_answer(disguised, "总量？", "zh-CN", select, timeout=1, frame=pd.DataFrame(ROWS))
    assert bound.reason == "no_usable_plan" and "999" not in bound.text and not bound.computed
    marked = RowLevelOutcome("computed", answer="产量: 49.50 kg", direct_computed=True)
    published = await bind_upload_answer(marked, "总量？", "zh-CN", select, timeout=1, frame=pd.DataFrame(ROWS))
    assert published.reason is None and published.text == "产量: 49.50 kg"


async def test_planner_intent_none_is_refused_but_explicit_overview_is_answered(monkeypatch):
    for intent, refused in (("none", True), ("overview", False)):
        events, done, prompts, _ = await post(
            monkeypatch, "给个周比值的建议", ROWS, answer="The model wrote this.", plans=[{"intent": intent}],
        )
        assert not prompts
        assert (done.get("incompleteReason") == "no_usable_plan") is refused, intent
        assert "The model wrote this" not in done["answer"]
        if not refused:
            assert done["operation"] == "overview" and "数据表共 3 行" in done["answer"]


async def test_restricted_caller_with_no_projected_columns_is_refused_not_described():
    from smartbi.services.row_level_qa import RowLevelOutcome
    from smartbi.services.upload_answer_binding import bind_upload_answer

    async def select(prompt, system):
        raise AssertionError("no model call is allowed")

    outcome = RowLevelOutcome("none", plan={"intent": "overview"}, overview=True)
    bound = await bind_upload_answer(outcome, "概述", "zh-CN", select, timeout=1, restricted=True,
                                     frame=pd.DataFrame())
    assert bound.reason == "restricted" and not bound.computed


async def test_failed_planner_is_refused_not_answered_with_free_prose(monkeypatch):
    events, done, prompts, _ = await post(
        monkeypatch, "请概述源表记录。", ROWS, answer="The model wrote this.", plans=[{"intent": "garbage"}],
    )
    assert not prompts
    assert done.get("incompleteReason") == "no_usable_plan"
    assert "The model wrote this" not in done["answer"]
