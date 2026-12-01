"""ASK-PY2-1130: upload-table share questions that were refused or computed over the whole table.

Two roots are pinned here.

1. The fixed rollup refused a share question only because of how the answer should be drawn
   ("..., 用饼图显示") or because the total was spelled out ("占总产量的百分比"). Since
   ASK-PY-INTEG-1300-FIX-1201 the fixed share grammar is unchanged (no sentence rule): a share it does not
   parse as a whole goes to the planner, which computes it from its structured plan and asks for a pie with
   the plan's chart field. An unresolved condition after the pie request is refused by name by the planner.
2. A planner that cannot bind a restriction ("只统计夜班") used to have no way to say so, and the
   server then computed over every row. The plan now carries unresolved_condition and the server
   refuses by name before it executes anything.
"""
import json

import pandas as pd
import pytest

from smartbi.services import upload_daily_ask
from smartbi.services.row_level_qa import build_plan_prompt, answer_row_level, validate_plan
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
SHARE_A = {
    "kind": "share",
    "numerator": {"col": "产量", "filters": [{"col": "产品", "op": "==", "value": "A"}]},
    "denominator": {"col": "产量"},
}
COMPOUND = "各产品订单条数占产量的占比"
NIGHT = "，只统计夜班。"


ROWS = FRAME.to_dict("records")
GROUP_SHARE = {"intent": "compute", "publish": "exact", "group_by": ["产品"],
               "metrics": [{"func": "sum", "col": "产量"}], "include_group_share": True}
PIE = {**GROUP_SHARE, "chart": "pie"}


async def _post(monkeypatch, question, plan, locale="zh-CN"):
    events, done, prose, planner = await post(monkeypatch, question, ROWS, locale=locale, plans=[plan])
    assert_complete(events, done)
    assert not prose
    return done, planner


@pytest.mark.parametrize("locale,question,plan,chart", [
    ("zh-CN", "各产品产量占比，用饼图显示", PIE, "pie"),
    ("zh-CN", "各产品产量占比，以饼图展示。", PIE, "pie"),
    ("zh-CN", "各产品的产量占总产量的百分比", GROUP_SHARE, "bar"),
    ("en-US", "Show the percentage share of production by product, and show it as a pie chart", PIE, "pie"),
])
async def test_share_with_presentation_or_spelled_out_total_is_computed(monkeypatch, locale, question, plan, chart):
    # Converted (ASK-PY-INTEG-1300-FIX-1201) from the regex rollup to the planner's structured plan on the real
    # POST/SSE entry: the fixed grammar does not claim the sentence, the stubbed planner returns the plan, the
    # server computes it. Same numbers as before; the pie comes from the plan's chart field, not the sentence.
    assert upload_rollup_intent(question) == "share"
    assert _prepare_upload_rollup(question, FRAME, META, locale) is None  # handed on, never refused
    done, planner = await _post(monkeypatch, question, plan, locale)
    assert len(planner) == 1 and done.get("source") == "upload_bound_facts", done
    assert "43.36%" in done["answer"] and "56.64%" in done["answer"], done["answer"]
    [drawn] = done["charts"]
    [series] = drawn["option"]["series"]
    assert drawn["type"] == series["type"] == chart
    if chart == "pie":
        assert {item["name"]: item["value"] for item in series["data"]} == {"A": 15.5, "B": 20.25}
    else:
        assert dict(zip(drawn["option"]["xAxis"]["data"], series["data"])) == {"A": 15.5, "B": 20.25}


async def test_pie_tail_does_not_hide_an_unresolved_condition(monkeypatch):
    question = "各产品产量占比，用饼图显示，只统计夜班。"
    assert _prepare_upload_rollup(question, FRAME, META, "zh-CN") is None
    done, planner = await _post(monkeypatch, question, {**PIE, "unresolved_condition": "夜班"})
    assert len(planner) == 1
    assert "夜班" in done["answer"] and not done["charts"], done
    assert "43.36" not in done["answer"] and "15.5" not in done["answer"] and "20.25" not in done["answer"]


async def test_pie_field_on_a_plan_without_shares_draws_no_pie(monkeypatch):
    # Negative control: chart=pie only changes how a whole split into shares is drawn. Plain group totals
    # (no include_group_share) keep the bar.
    plan = {key: value for key, value in PIE.items() if key != "include_group_share"}
    done, _ = await _post(monkeypatch, "各产品产量，用饼图显示", plan)
    assert [chart["type"] for chart in done["charts"]] == ["bar"]


THREE = [
    {"日期": "2026-10-01", "产品": "Alpha", "产量": 50.0},
    {"日期": "2026-10-02", "产品": "Beta", "产量": 30.0},
    {"日期": "2026-10-03", "产品": "Gamma", "产量": 20.0},
]
TOP2_PIE = {**PIE, "sort_by": "产量", "order": "desc", "limit": 2}


@pytest.mark.parametrize("plan,chart", [(TOP2_PIE, "bar"), (PIE, "pie")])
async def test_pie_only_when_the_slices_are_the_whole(monkeypatch, plan, chart):
    # Review of ASK-PY-INTEG-1300-FIX-1201: a top-N share result drawn as a pie showed 62.5%/37.5% while the
    # text said 50%/30%. A cut result keeps the bar; the same table with every group still draws the pie.
    events, done, prose, _ = await post(monkeypatch, "产量前两名的产品各占多少，用饼图显示", THREE,
                                        locale="zh-CN", plans=[plan])
    assert_complete(events, done)
    assert "50.00%" in done["answer"] and "30.00%" in done["answer"], done["answer"]
    [drawn] = done["charts"]
    assert drawn["type"] == drawn["option"]["series"][0]["type"] == chart, drawn
    if chart == "bar":
        assert drawn["option"]["xAxis"]["data"] == ["Alpha", "Beta"]


def test_chart_field_is_presentation_only_and_kept_only_for_pie():
    kept = validate_plan(dict(PIE), FRAME)
    assert kept["chart"] == "pie"
    for other in ("bar", "Pie", 1, None, ["pie"]):
        assert "chart" not in validate_plan({**GROUP_SHARE, "chart": other}, FRAME)
    without = validate_plan(dict(GROUP_SHARE), FRAME)
    assert {k: v for k, v in kept.items() if k != "chart"} == without
    prompt = build_plan_prompt("各产品产量占比，用饼图显示", FRAME)
    assert '"chart": "pie"' in prompt


def _planner(plan, calls):
    async def call(prompt, system):
        calls.append(prompt)
        return json.dumps(plan, ensure_ascii=False)
    return call


async def _ask(question, plan):
    calls = []
    outcome = await answer_row_level(question, FRAME, list(FRAME.columns), _planner(plan, calls), META,
                                     bind_answer=True)
    return outcome, calls


async def test_compound_share_reaches_the_planner_and_unparseable_condition_is_refused_by_name():
    question = COMPOUND + NIGHT
    assert upload_rollup_intent(question) == "share"
    assert _prepare_upload_rollup(question, FRAME, META, "zh-CN") is None  # not the rollup's to answer
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE_A, "unresolved_condition": "夜班"}
    outcome, calls = await _ask(question, plan)
    assert len(calls) == 1, "a retry could let the planner drop the condition"
    assert outcome.kind == "refuse" and "夜班" in outcome.text
    assert outcome.result is None and not outcome.facts and not outcome.answer


async def test_same_compound_share_without_the_condition_is_computed():
    assert _prepare_upload_rollup(COMPOUND, FRAME, META, "zh-CN") is None
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE_A}
    outcome, _ = await _ask(COMPOUND, plan)
    assert outcome.kind == "computed" and outcome.facts
    assert "43.36" in outcome.text


@pytest.mark.parametrize("blank", ["", "  ", None])
async def test_an_empty_unresolved_condition_does_not_block_a_computable_plan(blank):
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE_A, "unresolved_condition": blank}
    outcome, _ = await _ask(COMPOUND, plan)
    assert outcome.kind == "computed"


@pytest.mark.parametrize("marker, shown", [
    (["夜班"], "夜班"),
    (["夜班", "B线"], "夜班、B线"),
    ({"班次": "夜班"}, "夜班"),
    ({"shift": {"nested": 1}}, "问题里的限定条件"),
    (True, "问题里的限定条件"),
    (1, "问题里的限定条件"),
    ([{"col": "班次", "value": "夜班"}], "班次、夜班"),
    ([True, {"x": None}], "问题里的限定条件"),
    ([["夜班"], "夜班"], "夜班"),
])
async def test_any_non_empty_unresolved_condition_marker_refuses_whatever_its_json_type(marker, shown):
    # Review F2 (11-30): only str markers used to refuse; list / dict / true computed over every row.
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE_A, "unresolved_condition": marker}
    outcome, calls = await _ask(COMPOUND + NIGHT, plan)
    assert len(calls) == 1
    assert outcome.kind == "refuse" and shown in outcome.text
    # Review F2-delta (11-30): never show a Python repr to the customer.
    for leak in ("{", "}", "[", "]", "'", "True", "None"):
        assert leak not in outcome.text, f"raw repr fragment {leak!r} leaked: {outcome.text}"
    assert outcome.result is None and not outcome.facts and not outcome.answer


@pytest.mark.parametrize("blank", [[], {}, False, ["", "  "], (), [None, False, [], ""]])
async def test_empty_non_string_markers_still_compute(blank):
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE_A, "unresolved_condition": blank}
    outcome, _ = await _ask(COMPOUND, plan)
    assert outcome.kind == "computed" and "43.36" in outcome.text


def test_the_planner_prompt_offers_the_unresolved_condition_way_out():
    prompt = build_plan_prompt(COMPOUND + NIGHT, FRAME)
    daily = build_plan_prompt(COMPOUND + NIGHT, FRAME, daily=True)
    assert "unresolved_condition" in prompt and "unresolved_condition" in daily
