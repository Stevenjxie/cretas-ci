import json
from decimal import Decimal

import pandas as pd
import pytest

from smartbi.services.row_level_qa import (
    PlanError, answer_row_level, execute_plan, render_block, render_upload_facts, validate_plan,
)
from smartbi.services.upload_daily_ask import answer_daily_plan


@pytest.fixture
def frame():
    result = pd.DataFrame({
        "日期": ["2024-12-28", "2024-12-29", "2024-12-30", "2025-01-04", "2025-01-05",
               "2025-01-06", "2025-01-11", "2025-01-12"],
        "设备": ["甲", "乙", "甲", "甲", "乙", "丙", "丙", "丙"],
        "车间": ["一", "一", "一", "一", "一", "一", "二", "二"],
        "电量(度)": [8, 9, 4, 5, 0, 5, 2, 3],
        "时长(分钟)": [30, 60, 60, 30, 0, 0, None, "   "],
        "前提": [0, 2, 0, 1, None, 1, " ", 2],
        "抄表": [None, " ", 0, "", None, "bad", None, "12"],
        "净重(吨)": [None, 3, 7, 0, "", 0, 0, 0],
        "毛重(吨)": [2, 4, 8, 10, 5, 4, 4, 4],
    })
    result.attrs["source_sheet"] = 81
    return result


def equality(column, value):
    return {"col": column, "op": "==", "value": value}


def window(start=None, end=None, weekdays=()):
    return {"col": "日期", "start": start, "end": end, "weekdays": list(weekdays)}


def compute(frame, **operation):
    plan = validate_plan({"intent": "compute", "operation": operation}, frame)
    return execute_plan(frame, plan)


def share():
    return {
        "kind": "share", "filters": [equality("车间", "一")],
        "window": window("2024-12-29", "2025-01-05"),
        "numerator": {"col": "电量(度)", "filters": [equality("设备", "甲")],
                      "window": window("2025-01-01", "2025-01-05")},
        "denominator": {"col": "电量(度)", "filters": [equality("设备", "乙")]},
    }


def test_share_uses_independent_sides_and_inclusive_windows(frame):
    outcome = compute(frame, **share())
    fact, = outcome.facts
    assert fact.value == Decimal(5) / Decimal(9)
    assert fact.numerator.value == 5 and fact.numerator.matched_rows == 1
    assert fact.denominator.value == 9 and fact.denominator.matched_rows == 2
    assert fact.numerator.scope.window.start.isoformat() == "2025-01-01"
    assert fact.denominator.scope.window.start.isoformat() == "2024-12-29"
    assert fact.numerator.covered_dates == ("2025-01-04",) * 2
    assert fact.source_dates == ("2024-12-28", "2025-01-12")
    assert fact.sheet == 81 and len(fact.source_fingerprint) == 64
    assert fact == compute(frame, **share()).facts[0]
    changed = frame.copy()
    changed.loc[0, "电量(度)"] = 50
    assert compute(changed, **share()).facts[0].id != fact.id
    paragraph = render_block("", outcome)
    assert "55.56%" in paragraph and "命中/有效行 2/2" in paragraph
    assert "请求窗口" in paragraph and "全表覆盖" in paragraph


def test_self_share_rejects_equivalent_scopes_in_any_order(frame):
    operation = share()
    filters = [equality("设备", "甲"), equality("车间", "一")]
    operation["numerator"].update(filters=filters, window=window("2024-12-01", "2025-01-05"))
    operation["denominator"]["filters"] = filters[::-1]
    with pytest.raises(PlanError, match="除以自身"):
        compute(frame, **operation)
    with pytest.raises(PlanError, match="除以自身"):
        validate_plan({"metrics": [{"func": "ratio", "num": ["电量(度)"], "den": ["电量(度)"]}]}, frame)


@pytest.mark.parametrize(("values", "reason", "valid"), [
    ([0, 0], "zero_denominator", 2), ([None, " "], "no_coverage", 0),
])
def test_share_requires_covered_nonzero_denominator(frame, values, reason, valid):
    frame.loc[[1, 4], "电量(度)"] = values
    fact, = compute(frame, **share()).facts
    assert fact.value is None and fact.unavailable == reason
    assert fact.denominator.matched_rows == 2 and fact.denominator.valid_rows == valid


def test_share_distinguishes_valid_zero_numerator_from_no_coverage(frame):
    frame.loc[3, "电量(度)"] = 0
    assert compute(frame, **share()).facts[0].value == 0
    frame.loc[3, "电量(度)"] = None
    assert compute(frame, **share()).facts[0].unavailable == "no_coverage"


def test_missing_predicate_matches_null_and_blank_with_present_precondition(frame):
    args = {"kind": "missing_count", "col": "抄表", "filters": [{"col": "前提", "op": "present"}]}
    missing, = compute(frame, **args, predicate="is_null").facts
    present, = compute(frame, **args, predicate="present").facts
    assert missing.value == 3 and present.value == 3
    assert missing.numerator.scope.filters == (("前提", "present", None), ("抄表", "is_null", None))
    assert missing.numerator.valid_rows == 3
    assert compute(frame, **args, predicate="is_null", window=window("2025-01-12")).facts[0].value == 0
    with pytest.raises(PlanError):
        compute(frame, kind="missing_count", col="无此字段", predicate="is_null")
    with pytest.raises(PlanError):
        compute(frame, **args, predicate="==")


def test_calendar_window_clips_weekends_and_buckets_across_years(frame):
    args = {"kind": "calendar", "col": "电量(度)", "aggregate": "sum",
            "window": window("2024-12-29", "2025-01-05", (6, 7))}
    months = compute(frame, **args, bucket="month").facts
    assert [(fact.group, fact.value) for fact in months] == [
        ((("month", "2024-12"),), 9), ((("month", "2025-01"),), 5)]
    assert months[1].numerator.covered_dates == ("2025-01-04", "2025-01-05")
    weeks = compute(frame, **{**args, "window": window("2024-12-29", "2025-01-05")}, bucket="iso_week").facts
    assert [(fact.group[0][1], fact.value) for fact in weeks] == [("2024-W52", 9), ("2025-W01", 9)]
    assert compute(frame, **{**args, "window": window("2025-02-01", "2025-02-02")}).facts[0].value is None
    with pytest.raises(PlanError):
        compute(frame, **{**args, "window": window("2025-01-04", "2025-01-01")})


def test_date_extremes_are_values_distinct_from_coverage(frame):
    args = {"kind": "calendar", "col": "日期",
            "window": window("2024-12-29", "2025-01-03", (7, 1))}
    low = compute(frame, **args, aggregate="min").facts[0]
    high = compute(frame, **args, aggregate="max").facts[0]
    assert (low.value, high.value) == ("2024-12-29", "2024-12-30")
    assert high.numerator.scope.window.end.isoformat() == "2025-01-03"
    assert high.source_dates[-1] == "2025-01-12"


def test_daily_calendar_uses_typed_facts_and_refuses_adjusted_workdays(frame):
    operation = {"kind": "calendar", "col": "电量(度)", "aggregate": "sum",
                 "window": window("2024-12-29", "2025-01-05", (6, 7))}
    plan = {"intent": "compute", "operation": operation}
    outcome = answer_daily_plan(plan, "周末每日累计电量", frame, None, "zh-CN")
    assert outcome.facts[0].value == 14 and "请求窗口" in outcome.answer
    with pytest.raises(PlanError, match="逐日平均"):
        answer_daily_plan(plan, "日均电量", frame, None, "zh-CN")
    refusal = answer_daily_plan({"operation": {"kind": "unsupported_calendar"}}, "调休工作日",
                                frame, None, "zh-CN")
    assert "调休工作日历" in refusal.answer


def rate():
    return {"kind": "rate", "numerator": {"col": "电量(度)"}, "denominator": {"col": "时长(分钟)"},
            "source_unit": "度/分钟", "output_unit": "度/小时", "coverage": "independent"}


def test_rate_converts_units_and_reports_both_coverage_counts(frame):
    fact, = compute(frame, **rate()).facts
    assert fact.value == Decimal(12)
    assert fact.unit == "kWh/h" and fact.numerator.valid_rows == 8 and fact.denominator.valid_rows == 6
    assert "12.00 度/小时" in render_upload_facts([fact])
    assert "12,00 kWh/h" in render_upload_facts([fact], "it-IT")
    assert "%" not in render_upload_facts([fact])
    paired, = compute(frame, **{**rate(), "coverage": "paired"}).facts
    assert paired.value == Decimal(31) / 3 and paired.numerator.valid_rows == 6


def test_rate_fails_for_zero_denominator_and_incompatible_units(frame):
    assert compute(frame, **rate(), filters=[equality("设备", "丙")]).facts[0].unavailable == "zero_denominator"
    with pytest.raises(PlanError, match="量纲"):
        compute(frame, **{**rate(), "output_unit": "度/公斤"})
    with pytest.raises(PlanError, match="源列单位"):
        compute(frame, **{**rate(), "source_unit": "度/小时"})
    with pytest.raises(PlanError, match="显式量纲率"):
        execute_plan(frame, validate_plan({"metrics": [
            {"func": "ratio", "num": ["电量(度)"], "den": ["时长(分钟)"]}
        ]}, frame))


def test_legacy_ratio_keeps_independent_totals_when_numerator_has_blanks(frame):
    plan = validate_plan({"metrics": [{"func": "ratio", "num": ["净重(吨)"], "den": ["毛重(吨)"]}]}, frame)
    facts = execute_plan(frame, plan).facts
    fact, = facts
    assert fact.value == pytest.approx(10 / 41)
    assert (fact.numerator.valid_rows, fact.denominator.valid_rows) == (6, 8)


def test_mixed_measurements_never_pretend_partial_values_are_a_total():
    df = pd.DataFrame({"日期": ["2026-01-01"] * 6,
                       "重量(kg)": ["1,200", "200 kg", "0.2 t", "10%", "junk", 0]})
    args = {"kind": "calendar", "col": "重量(kg)", "aggregate": "sum", "window": window()}
    result = compute(df, **args)
    fact, = result.facts
    assert fact.unavailable == "invalid_reading" and fact.value is None
    assert fact.numerator.valid_rows == 4 and fact.numerator.matched_rows == 6
    assert "不可算" in render_block("", result) and "1,600" not in render_block("", result)
    legacy = validate_plan({"metrics": [{"func": "sum", "col": "重量(kg)"}]}, df)
    with pytest.raises(PlanError, match="不兼容的读数"):
        execute_plan(df, legacy)

    convertible = df.iloc[[0, 1, 2, 5]]
    fact, = compute(convertible, **args).facts
    assert (fact.value, fact.unit, fact.numerator.valid_rows) == (1600, "kg", 4)
    assert execute_plan(convertible, legacy).rows == [[1600]]

    df["重量(kg)"] = ["1,234", "2,345", None, "", " ", None]
    assert compute(df, **args).facts[0].value == 3579
    assert "仅覆盖有效读数 2/6" in render_block("", compute(df, **args))


def test_inconsistent_row_units_refuse_even_if_groups_individually_agree():
    df = pd.DataFrame({"日期": ["2026-01-01"] * 2, "重量": [1, 2],
                       "单位": ["kg", "t"], "类别": ["甲", "乙"]})
    args = {"kind": "calendar", "col": "重量", "aggregate": "sum", "window": window()}
    result = compute(df, **args)
    assert result.facts[0].unavailable == "mixed_units" and result.facts[0].value is None
    assert "无法统一的行单位" in render_block("", result)
    for group_by in ([], ["类别"]):
        with pytest.raises(PlanError, match="无法统一的行单位"):
            execute_plan(df, validate_plan({"metrics": [{"func": "sum", "col": "重量"}], "group_by": group_by}, df))
    df["单位"] = ["kg", "公斤"]
    fact, = compute(df, **args).facts
    assert (fact.value, fact.unit) == (3, "kg")


def test_numeric_threshold_is_numeric_and_equivalent_scopes_are_rejected():
    df = pd.DataFrame({"日期": ["2026-01-01"] * 3, "number": [2, 10, 20]})
    args = {"kind": "calendar", "col": "number", "aggregate": "sum", "window": window()}
    assert compute(df, **args, filters=[{"col": "number", "op": ">=", "value": "10"}]).facts[0].value == 30
    assert compute(df, **args, filters=[{"col": "number", "op": "contains", "value": "[0-9]"}]).facts[0].value is None
    legacy = {"metrics": [{"func": "sum", "col": "number"}],
              "filters": [{"col": "number", "op": ">=", "value": "10"}]}
    assert execute_plan(df, validate_plan(legacy, df)).rows == [[30]]
    for invalid in ("not numeric", True, {"a": 1}):
        with pytest.raises(PlanError):
            compute(df, **args, filters=[{"col": "number", "op": ">=", "value": invalid}])
    with pytest.raises(PlanError, match="除以自身"):
        compute(df, kind="share",
                numerator={"col": "number", "filters": [equality("number", 10)]},
                denominator={"col": "number", "filters": [equality("number", "10")]})


@pytest.mark.parametrize(("intent", "column", "op", "value"), [
    (True, "前提", "==", 1), ("query", "前提", "==", 1), ("compute", ["前提"], "==", 1),
    ("compute", "前提", ["=="], 1), ("compute", "前提", "between", 1), ("compute", "前提", "==", {}),
])
def test_typed_plan_malformed_inputs_fail_closed(frame, intent, column, op, value):
    with pytest.raises(PlanError):
        validate_plan({"intent": intent, "operation": {"kind": "missing_count", "col": "抄表",
                      "predicate": "is_null", "filters": [{"col": column, "op": op, "value": value}]}}, frame)


@pytest.mark.asyncio
async def test_existing_planner_entry_hands_verified_operation_to_the_prompt(frame):
    async def planner(prompt, system):
        assert "missing_count" in prompt
        return json.dumps({"intent": "compute", "operation": {
            "kind": "missing_count", "col": "抄表", "predicate": "is_null",
        }}, ensure_ascii=False)

    outcome = await answer_row_level("还有几条没填？", frame, list(frame), planner)
    assert outcome.kind == "computed" and outcome.facts[0].value == 5
    assert "5 行" in outcome.text and outcome.facts[0].id in outcome.text


@pytest.mark.asyncio
async def test_old_process_plan_cache_is_ignored(frame, monkeypatch):
    from smartbi.services import row_level_qa as qa

    question = "Review cached upload total"
    upload = ("F006", 81)
    schema = tuple((str(col), str(dtype)) for col, dtype in frame.dtypes.items())
    old = json.dumps({"metrics": [{"func": "sum", "col": "电量(度)"}]}, ensure_ascii=False)
    monkeypatch.setattr(qa, "_PLAN_CACHE", {(upload, question, schema, ()): old})
    calls = []

    async def fresh(prompt, system):
        calls.append(prompt)
        return json.dumps({"metrics": [{"func": "count"}]})

    for _ in range(2):
        outcome = await answer_row_level(question, frame, list(frame), fresh, upload_key=upload)
        assert outcome.result.rows == [[8]]
    assert len(calls) == 1
