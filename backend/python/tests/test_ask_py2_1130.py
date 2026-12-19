"""ASK-PY2-1130: upload-table share questions that were refused or computed over the whole table.

Two roots are pinned here.

1. The fixed rollup refused a share question only because of how the answer should be drawn
   ("..., 用饼图显示") or because the total was spelled out ("占总产量的百分比"). Fixing that with more
   share grammar is a sentence rule (gate), so since 12-01 these keep main's honest refusal with no number
   until a structural fix lands; an unresolved condition after them is still refused by name.
2. A planner that cannot bind a restriction ("只统计夜班") used to have no way to say so, and the
   server then computed over every row. The plan now carries unresolved_condition and the server
   refuses by name before it executes anything.
"""
import json

import pandas as pd
import pytest

from smartbi.services import upload_daily_ask
from smartbi.services.row_level_qa import build_plan_prompt, answer_row_level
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
SHARE_A = {
    "kind": "share",
    "numerator": {"col": "产量", "filters": [{"col": "产品", "op": "==", "value": "A"}]},
    "denominator": {"col": "产量"},
}
COMPOUND = "各产品订单条数占产量的占比"
NIGHT = "，只统计夜班。"


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "各产品产量占比，用饼图显示"),
    ("zh-CN", "各产品产量占比，以饼图展示。"),
    ("zh-CN", "各产品的产量占总产量的百分比"),
    ("en-US", "Show the percentage share of production by product, and show it as a pie chart"),
])
def test_share_with_presentation_or_spelled_out_total_is_refused_without_a_number(locale, question):
    # 降本40 12-01 15:47: the sentence-shape grammar that computed these (3e0f177c40) broke the no-sentence-rules
    # gate, and handing them to the planner (8c72ad8181) could not be evaluated against the real model. Until the
    # structural refusal card (unapplied plan filter => no share) lands, they keep main's behaviour: an honest
    # refusal and never a number.
    assert upload_rollup_intent(question) == "share"
    prepared = _prepare_upload_rollup(question, FRAME, META, locale)
    assert getattr(prepared, "func", None) is upload_daily_ask.upload_rollup_refusal
    text = prepared().text
    assert text and "43.36" not in text and "56.64" not in text and "15.5" not in text, text


def test_pie_tail_does_not_hide_an_unresolved_condition():
    question = "各产品产量占比，用饼图显示，只统计夜班。"
    prepared = _prepare_upload_rollup(question, FRAME, META, "zh-CN")
    assert getattr(prepared, "func", None) is upload_daily_ask.upload_rollup_refusal
    assert "夜班" in prepared().text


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
    # 降本40 12-01: the upload entry keeps main's refusal for compound shares (no planner hand-off yet).
    _assert_rollup_refuses_without_a_number(question)
    # The planner's own guard still refuses an unresolved condition by name on any path that reaches it.
    plan = {"intent": "compute", "publish": "exact", "operation": SHARE_A, "unresolved_condition": "夜班"}
    outcome, calls = await _ask(question, plan)
    assert len(calls) == 1, "a retry could let the planner drop the condition"
    assert outcome.kind == "refuse" and "夜班" in outcome.text
    assert outcome.result is None and not outcome.facts and not outcome.answer


def _assert_rollup_refuses_without_a_number(question):
    prepared = _prepare_upload_rollup(question, FRAME, META, "zh-CN")
    assert getattr(prepared, "func", None) is upload_daily_ask.upload_rollup_refusal
    text = prepared().text
    assert text and not any(number in text for number in ("43.36", "56.64", "15.5", "20.25")), text


async def test_same_compound_share_without_the_condition_is_computed():
    _assert_rollup_refuses_without_a_number(COMPOUND)  # upload entry: main's refusal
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


GROUP_SHARE = {
    "intent": "compute", "publish": "exact", "group_by": ["产品"],
    "metrics": [{"func": "sum", "col": "产量", "name": "总产量"}],
    "include_group_share": True,
}
DAY_FILTER = {"col": "日期", "op": ">=", "value": "2026-10-02"}
WRONG_DAY = {**DAY_FILTER, "value": "2026-10-01"}
REVERSED_DAY = {**DAY_FILTER, "op": "<="}


@pytest.mark.parametrize("plan", [
    {**GROUP_SHARE, "filters": [REVERSED_DAY]},
    {"operation": {**SHARE_A, "window": {"col": "日期", "end": "2026-10-02"}}},
    {"operation": {**SHARE_A,
                   "numerator": {**SHARE_A["numerator"], "filters": [*SHARE_A["numerator"]["filters"], DAY_FILTER]},
                   "denominator": {**SHARE_A["denominator"], "filters": [REVERSED_DAY]}}},
    {**GROUP_SHARE, "filters": [WRONG_DAY]},
    {"operation": {**SHARE_A, "filters": [WRONG_DAY]}},
    {"operation": {**SHARE_A, "window": {"col": "日期", "start": "2026-10-01"}}},
    {"operation": {**SHARE_A,
                   "numerator": {**SHARE_A["numerator"], "filters": [*SHARE_A["numerator"]["filters"], DAY_FILTER]},
                   "denominator": {**SHARE_A["denominator"], "filters": [WRONG_DAY]}}},
])
async def test_share_refuses_wrong_day(plan):
    outcome, calls = await _ask("10月2日以后各产品产量分别占多少", {
        "intent": "compute", "publish": "exact", **plan,
    })
    assert outcome.kind == "refuse", outcome.text
    assert len(calls) == 1 and "10月2日" in outcome.text
    assert not outcome.answer and not outcome.facts and outcome.result is None


END_FILTER = {**REVERSED_DAY, "value": "2026-10-03"}


@pytest.mark.parametrize("bounds,missing", [
    ([], "2026-10-02"),
    ([END_FILTER], "2026-10-02"),
    ([DAY_FILTER], "2026-10-03"),
    ([DAY_FILTER, {**END_FILTER, "col": "交货日期"}], "2026-10-03"),
    ([DAY_FILTER, END_FILTER], None),
])
async def test_share_compact_iso_range(bounds, missing):
    frame = FRAME.assign(交货日期=FRAME["日期"].iloc[::-1].tolist())
    meta = [{**META[0], "is_time": True}, *META[1:], {"original_name": "交货日期", "is_time": True}]
    plan = {"intent": "compute", "publish": "exact", "operation": {**SHARE_A, "filters": bounds}}
    outcome = await answer_row_level("2026-10-02-2026-10-03产品A产量占总产量多少", frame,
                                     list(frame.columns), _planner(plan, []), meta, bind_answer=True)
    if missing:
        assert outcome.kind == "refuse" and missing in outcome.text
        assert outcome.result is None and not outcome.answer and not outcome.facts
    else:
        assert outcome.kind == "computed" and "19.80" in outcome.text


@pytest.mark.parametrize("symbol,op,accepted", [
    ("≥", ">=", True), ("≥", "==", False), ("≥", ">", False),
    (" >= ", ">=", True), ("≤", "<=", True), ("<=", "<", False),
    ("<", "<", True), ("<", "<=", False), (">", ">=", False),
])
async def test_group_share_date_comparison_prefix(symbol, op, accepted):
    plan = {**GROUP_SHARE, "filters": [{**DAY_FILTER, "op": op}]}
    outcome, calls = await _ask(f"日期{symbol}2026-10-02 的各产品产量占比", plan)
    assert len(calls) == 1
    if accepted:
        assert outcome.kind == "computed", outcome.text
    else:
        assert outcome.kind == "refuse" and "2026-10-02" in outcome.text
        assert not outcome.answer and not outcome.facts and outcome.result is None


@pytest.mark.parametrize("period,bounds", [
    ("10月2日", [{**DAY_FILTER, "op": "=="}]),
    ("≥10月2日", [DAY_FILTER]),
    ("10月2日以后", [DAY_FILTER]),
    ("10月2日至10月3日", [DAY_FILTER, END_FILTER]),
])
@pytest.mark.parametrize("wrong", ["both", "numerator", "denominator", "group", None])
async def test_share_named_date_column(period, bounds, wrong):
    frame = FRAME.rename(columns={"日期": "生产日期"}).assign(交货日期=FRAME["日期"].iloc[::-1].tolist())
    meta = [{"original_name": col, "is_time": True} for col in ("生产日期", "交货日期")] + META[1:]
    operation = dict(SHARE_A)
    for name in ("numerator", "denominator"):
        scope = SHARE_A[name]
        col = "交货日期" if wrong in ("both", name) else "生产日期"
        filters = [{**item, "col": col} for item in bounds]
        operation[name] = {**scope, "filters": [*scope.get("filters", []), *filters]}
    plan = {"intent": "compute", "publish": "exact", "operation": operation}
    question = "生产日期" + period + "产品A产量占总产量多少"
    if wrong == "group":
        plan = {**GROUP_SHARE, "filters": [{**item, "col": "交货日期"} for item in bounds]}
        question = "生产日期" + period + "各产品产量分别占多少"
    outcome = await answer_row_level(question, frame, list(frame.columns), _planner(plan, []), meta,
                                     bind_answer=True)
    if wrong:
        assert outcome.kind == "refuse", outcome.text
        assert "10月2日" in outcome.text and outcome.result is None
        assert not outcome.answer and not outcome.facts
    else:
        assert outcome.kind == "computed" and "19.80" in outcome.text


@pytest.mark.parametrize("field,accepted", [("生产日期", False), ("日期", True), ("", True)])
async def test_share_window_respects_explicit_date_field(field, accepted):
    frame = FRAME.assign(生产日期=FRAME["日期"].iloc[::-1].tolist())
    meta = [{**META[0], "is_time": True}, *META[1:]]
    window = {"col": "日期", "start": "2026-10-02", "end": "2026-10-03"}
    plan = {"intent": "compute", "publish": "exact", "operation": {**SHARE_A, "window": window}}
    outcome = await answer_row_level(field + "10月2日至10月3日产品A产量占总产量多少", frame,
                                     list(frame.columns), _planner(plan, []), meta, bind_answer=True)
    if accepted:
        assert outcome.kind == "computed" and "19.80" in outcome.text
    else:
        assert outcome.kind == "refuse" and outcome.result is None and not outcome.facts


@pytest.mark.parametrize("side", ["both", "numerator", "denominator", "group"])
@pytest.mark.parametrize("lower,upper", [("<=", "<="), (">=", ">="), ("<=", ">="), (">", "<="), (">=", "<")])
async def test_share_refuses_wrong_range_bounds(side, lower, upper):
    wrong = [{**DAY_FILTER, "op": lower}, {**END_FILTER, "op": upper}]
    operation = dict(SHARE_A)
    for name in ("numerator", "denominator"):
        scope = SHARE_A[name]
        bounds = wrong if side in ("both", name) else [DAY_FILTER, END_FILTER]
        operation[name] = {**scope, "filters": [*scope.get("filters", []), *bounds]}
    plan = {"intent": "compute", "publish": "exact", "operation": operation}
    if side == "group":
        plan = {**GROUP_SHARE, "filters": wrong}
    question = "各产品产量分别占多少" if side == "group" else "产品A产量占总产量多少"
    outcome, calls = await _ask("10月2日至10月3日" + question, plan)
    assert outcome.kind == "refuse", outcome.text
    assert len(calls) == 1 and "10月" in outcome.text
    assert "43.36" not in outcome.text
    assert not outcome.answer and not outcome.facts and outcome.result is None


@pytest.mark.parametrize("bounds", [
    {"filters": [END_FILTER, DAY_FILTER]},
    {"window": {"col": "日期", "start": "2026-10-02", "end": "2026-10-03"}},
])
async def test_share_accepts_closed_range(bounds):
    plan = {"intent": "compute", "publish": "exact", "operation": {**SHARE_A, **bounds}}
    meta = [{**META[0], "is_time": True}, *META[1:]]
    outcome = await answer_row_level("10月2日至10月3日产品A产量占总产量多少", FRAME, list(FRAME.columns),
                                     _planner(plan, []), meta, bind_answer=True)
    assert outcome.kind == "computed", outcome.text
    assert "19.80" in outcome.text and "43.36" not in outcome.text


async def test_share_refuses_range_split_between_columns():
    frame = FRAME.assign(交货日期=FRAME["日期"])
    plan = {**GROUP_SHARE, "filters": [DAY_FILTER, {**END_FILTER, "col": "交货日期"}]}
    outcome = await answer_row_level("10月2日至10月3日各产品产量分别占多少", frame, list(frame.columns),
                                     _planner(plan, []), META, bind_answer=True)
    assert outcome.kind == "refuse", outcome.text
    assert "10月3日" in outcome.text and outcome.result is None


@pytest.mark.parametrize("period,missing", [
    ("10月2日以前", "10月2日"),
    ("2025年10月2日以后", "2025年10月2日"),
    ("10月2日至10月3日", "10月3日"),
])
async def test_share_requires_each_explicit_date(period, missing):
    outcome, _ = await _ask(period + "各产品产量分别占多少", {**GROUP_SHARE, "filters": [DAY_FILTER]})
    assert outcome.kind == "refuse", outcome.text
    assert missing in outcome.text and outcome.result is None


@pytest.mark.parametrize("period,bounds", [
    ("10月2日", [{**DAY_FILTER, "op": "=="}]),
    ("10月2日至10月3日", [DAY_FILTER, END_FILTER]),
])
async def test_share_whole_table_denominator(period, bounds):
    numerator = SHARE_A["numerator"]
    operation = {**SHARE_A, "numerator": {**numerator, "filters": [*numerator["filters"], *bounds]}}
    outcome, calls = await _ask(period + "产品A产量占整张表总产量多少", {
        "intent": "compute", "publish": "exact", "operation": operation,
    })
    assert outcome.kind == "computed", outcome.text
    assert len(calls) == 1 and "13.99" in outcome.text  # 5 / 35.75
    assert "19.80" not in outcome.text and "43.36" not in outcome.text


@pytest.mark.parametrize("subject,total,common", [
    ("10月2日产品A产量", "整张表总产量", []),
    ("10月2日产品A产量", "整张表总产量", [{**DAY_FILTER, "op": "=="}]),
    ("产品A产量", "整张表10月2日总产量", []),
])
async def test_share_whole_table_denominator_rejects_wrong_scope(subject, total, common):
    outcome, _ = await _ask(subject + "占" + total + "多少", {
        "intent": "compute", "publish": "exact", "operation": {**SHARE_A, "filters": common},
    })
    assert outcome.kind == "refuse", outcome.text
    assert "10月2日" in outcome.text and outcome.result is None


@pytest.mark.parametrize("side", ["numerator", "denominator"])
async def test_share_refuses_day_bound_on_only_one_side(side):
    scope = SHARE_A[side]
    operation = {**SHARE_A, side: {**scope, "filters": [*scope.get("filters", []), DAY_FILTER]}}
    outcome, calls = await _ask("10月2日以后产品A产量占总产量多少", {
        "intent": "compute", "publish": "exact", "operation": operation,
    })
    assert outcome.kind == "refuse", outcome.text
    assert len(calls) == 1 and "10月2日" in outcome.text
    assert not outcome.answer and not outcome.facts and outcome.result is None


@pytest.mark.parametrize("plan", [
    {"operation": {**SHARE_A, "filters": [REVERSED_DAY]}},
    {**GROUP_SHARE, "filters": [DAY_FILTER]},
    {"operation": {**SHARE_A, "filters": [{**DAY_FILTER, "op": "!="}]}},
    {"operation": {**SHARE_A, "window": {"col": "日期", "end": "2026-10-02"}}},
])
async def test_share_refuses_non_exact_single_day(plan):
    question = "10月2日各产品产量分别占多少" if plan.get("include_group_share") else "10月2日产品A产量占总产量多少"
    outcome, calls = await _ask(question, {"intent": "compute", "publish": "exact", **plan})
    assert outcome.kind == "refuse", outcome.text
    assert len(calls) == 1 and "10月2日" in outcome.text
    assert "43.36" not in outcome.text
    assert not outcome.answer and not outcome.facts and outcome.result is None


@pytest.mark.parametrize("filters", [
    [{**DAY_FILTER, "op": "=="}],
    [DAY_FILTER, REVERSED_DAY],
])
async def test_share_accepts_exact_single_day(filters):
    outcome, _ = await _ask("10月2日产品A产量占总产量多少", {
        "intent": "compute", "publish": "exact", "operation": {**SHARE_A, "filters": filters},
    })
    assert outcome.kind == "computed", outcome.text
    assert "19.80" in outcome.text and "43.36" not in outcome.text


async def test_share_accepts_common_day_contains():
    operation = {**SHARE_A, "filters": [{**DAY_FILTER, "op": "contains"}]}
    outcome, _ = await _ask("10月2日产品A产量占总产量多少", {
        "intent": "compute", "publish": "exact", "operation": operation,
    })
    assert outcome.kind == "computed", outcome.text
    assert "19.80" in outcome.text


@pytest.mark.parametrize("question", [
    "10月2日以后各产品产量分别占多少",
    "各产品的产量占总产量的百分比，只统计10月2日以后。",
])
@pytest.mark.parametrize("plan", [
    GROUP_SHARE,
    {"intent": "compute", "publish": "exact", "operation": SHARE_A},
])
async def test_share_cannot_publish_when_planner_drops_explicit_day(question, plan):
    outcome, calls = await _ask(question, plan)
    assert outcome.kind == "refuse", outcome.text
    assert len(calls) == 1 and "10月2日" in outcome.text
    assert not outcome.answer and not outcome.facts and outcome.result is None


@pytest.mark.parametrize("plan", [
    {**GROUP_SHARE, "filters": [DAY_FILTER]},
    {"intent": "compute", "publish": "exact", "operation": {**SHARE_A, "filters": [DAY_FILTER]}},
])
async def test_share_scoped_to_explicit_day_uses_filtered_total(plan):
    outcome, _ = await _ask("10月2日以后各产品产量分别占多少", plan)
    assert outcome.kind == "computed", outcome.text
    if plan.get("include_group_share"):
        shares = [fact for group in outcome.result.supplemental_facts.values() for fact in group]
        assert sorted((float(f.numerator.value), float(f.denominator.value)) for f in shares) == [
            (5, 25.25), (20.25, 25.25),
        ]
    else:
        assert "19.80" in outcome.text
    assert "43.36" not in outcome.text


def test_percentage_with_date_is_already_refused_at_fixed_rollup_entry():
    _assert_rollup_refuses_without_a_number("各产品的产量占总产量的百分比，只统计10月2日以后。")


async def test_c6_stream_never_publishes_unfiltered_shares(monkeypatch):
    from tests.test_upload_daily_ask import assert_complete, post

    monkeypatch.setattr("smartbi.services.row_level_qa._PLAN_CACHE", {})
    events, done, _, planner = await post(
        monkeypatch, "10月2日以后各产品产量分别占多少", FRAME.to_dict("records"),
        plans=[GROUP_SHARE], answer="43.36% / 56.64%", locale="zh-CN",
    )
    assert_complete(events, done)
    assert planner and "10月2日" in done["answer"]
    assert not done["charts"] and "%" not in done["answer"]
