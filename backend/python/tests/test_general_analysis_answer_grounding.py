import re

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask, ask_facts  # noqa: F401


@pytest.fixture(autouse=True)
def local_dependencies(monkeypatch):
    async def no_vector_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_vector_matches)


def fields(rows):
    return [(name, isinstance(value, (int, float)), isinstance(value, str), name == "日期")
            for name, value in rows[0].items()]


def assert_chart_stream(events, charts):
    batches = [data for event, data in events if event == "charts"]
    assert bool(batches) == bool(charts)
    if batches:
        assert batches[-1] == charts
    previous_size = 0
    for batch in batches:
        assert previous_size < len(batch) and batch == charts[:len(batch)]
        previous_size = len(batch)


async def run_bound(monkeypatch, query, rows, old_answer, plan, *, locale="zh-CN"):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    events, done, executed, _ = await ask_facts(
        monkeypatch, query, {71: (rows, fields(rows))}, sheet_id="71", post=True, locale=locale,
        answer=old_answer, plans=[{"intent": "compute", **plan}],
    )
    assert done["success"] and not done.get("incompleteReason")
    assert_chart_stream(events, done["charts"])
    [outcome] = executed
    return events, done, outcome


async def bound_endpoint(monkeypatch, stream, query, rows, plan):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    if stream:
        events, done, _, _ = await ask_facts(
            monkeypatch, query, {71: (rows, fields(rows))}, sheet_id="71",
            plans=[{"intent": "compute", **plan}], post=True,
        )
        assert done["success"] and done["source"] == "upload_bound_facts"
        return events, done
    return (), post_upload(monkeypatch, query, rows, "", plan=plan)


@pytest.mark.parametrize(("locale", "measurement", "judgment", "notice"), [
    ("zh-CN", "温度范围 31–43.2℃", "温湿度均正常，无异常。", "阈值"),
    ("en-US", "The temperature ranged from 31 to 43.2 °C.", "Temperature is within normal limits.", "threshold"),
    ("it-IT", "La temperatura è compresa tra 31 e 43,2 °C.", "La temperatura rientra nella norma.", "soglie"),
    ("it-IT", "La temperatura è compresa tra 31 e 43,2 °C.", "I valori sono normali.", "soglie"),
])
async def test_threshold_judgment_needs_source_threshold(monkeypatch, locale, measurement, judgment, notice):
    rows = [{"日期": "2024-11-05", "温度℃": 31}, {"日期": "2024-11-06", "温度℃": 43.2}]
    answer = f"{measurement}，{judgment}" if locale == "zh-CN" else f"{measurement} {judgment}"
    events, done, outcome = await run_bound(
        monkeypatch, "温度有无异常？", rows, answer,
        {"metrics": [{"func": func, "col": "温度℃"} for func in ("min", "max")]}, locale=locale,
    )
    assert [(fact.operation, fact.value) for fact in outcome.facts] == [("min", 31), ("max", 43.2)]
    minimum, maximum = ("31,00", "43,20") if locale == "it-IT" else ("31.00", "43.20")
    assert len(done["answer"].splitlines()) == 2
    assert all(f"温度℃ = {amount}" in done["answer"] for amount in (minimum, maximum))
    assert judgment not in done["answer"] and notice not in done["answer"]
    assert all(judgment not in chunk and notice not in chunk for event, chunk in events if event == "chunk")


@pytest.mark.parametrize("threshold", [40, "≤40℃", "30–40℃"])
async def test_matching_source_threshold_keeps_judgment(monkeypatch, threshold):
    rows = [{"日期": "2024-11-05", "温度℃": 31, "温度上限℃": threshold}]
    # The test supplies normalized explicit bounds for the three source encodings.
    lower = 30 if threshold == "30–40℃" else None
    limits = [("<=", 40)] if lower is None else [(">=", lower), ("<=", 40)]
    scope = "30 到 40" if lower is not None else "上限 40"
    plan = {"columns": ["日期", "温度℃"], "filters": [{"col": "温度℃", "op": op, "value": value}
                                                       for op, value in limits]}
    events, done, _ = await run_bound(monkeypatch, f"按 {scope}℃ 核对并列出范围内读数。", rows, "", plan)
    valid = [row for row in rows if row["温度℃"] <= 40 and (lower is None or row["温度℃"] >= lower)]
    assert len(valid) == len(rows) == 1
    assert "命中 1 / 1 行" in done["answer"] and f"温度℃: {valid[0]['温度℃']}" in done["answer"]
    assert all("未超标" not in text for kind, text in events if kind == "chunk")


async def test_unrelated_threshold_does_not_authorize_humidity_judgment(monkeypatch):
    rows = [{"日期": "2024-11-05", "湿度%": 81, "温度上限℃": 40}]
    events, done, _ = await run_bound(
        monkeypatch, "湿度有无异常？", rows, "", {"columns": ["日期", "湿度%"]},
    )
    assert f"湿度%: {rows[0]['湿度%']}" in done["answer"]
    assert all("温度上限" not in text and "未超标" not in text and "40" not in text
               for kind, text in events if kind == "chunk")


@pytest.mark.parametrize(("count", "share", "corrected"), [(553, 46.1, True), (3, 70, True),
                                                              (4, 80, True), (3, 60, False)])
async def test_group_counts_and_shares_follow_full_table(monkeypatch, count, share, corrected):
    rows = [{"车间": "乙", "状态": "齐全"}] * 200
    rows += [{"车间": group, "状态": "缺失"} for group in ("甲", "甲", "甲", "乙", "乙")]
    # Human-authored plan. The original variants inject an invalid field through
    # the planner instead of supplying unverified counts and percentages.
    plan = {"intent": "compute", "filters": [{"col": "状态", "op": "==", "value": "缺失"}],
            "group_by": ["车间"], "metrics": [{"func": "count", "name": "缺失趟次"}],
            "include_group_share": True, "include_total": True}
    marker = f"未验证字段_{count}_{share}"
    plans = [{**plan, "group_by": [marker]}, plan] if corrected else [plan]
    memory = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: memory)
    events, done, _, calls = await ask_facts(
        monkeypatch, "有多少趟未登记？各车间分别占多少？", {71: (rows, fields(rows))}, sheet_id="71", plans=plans,
    )
    matched = [row for row in rows if row["状态"] == "缺失"]
    expected = {group: sum(row["车间"] == group for row in matched) for group in ("甲", "乙")}
    assert expected == {"甲": 3, "乙": 2} and len(matched) == 5
    assert not done.get("incompleteReason") and done["source"] == "upload_bound_facts"
    assert len(calls) == (2 if corrected else 1)
    assert f"整个筛选范围 = {len(matched)} 行" in done["answer"]
    for group, value in expected.items():
        assert f"车间={group} = {value} 行" in done["answer"]
        assert f"车间={group} = {value * 100 / len(matched):.2f}%" in done["answer"]
    assert all("状态 == 缺失" in line for line in done["answer"].splitlines())
    assert all(marker not in str(event) and "齐全" not in str(event) for event in events)
    if corrected:
        assert marker in calls[-1]
    else:
        assert marker not in calls[-1]


async def test_wrong_explicit_total_is_corrected_from_filtered_rows(monkeypatch):
    rows = [{"状态": status} for status in ("缺失", "缺失", "齐全")]
    plan = {"intent": "compute", "filters": [{"col": "状态", "op": "==", "value": "缺失"}],
            "metrics": [{"func": "count", "name": "缺失趟次"}]}
    events, done, outcome = await run_bound(monkeypatch, "有多少趟未登记？", rows, "共有 **5 趟** 未登记。", plan)
    [fact] = outcome.facts
    assert fact.value == 2 and fact.unit == "rows"
    assert fact.numerator.scope.filters == (("状态", "==", "缺失"),)
    assert "行 (状态 == 缺失) = 2 行" in done["answer"]
    assert "5 趟" not in done["answer"]
    assert all("5 趟" not in chunk for event, chunk in events if event == "chunk")


@pytest.mark.parametrize("named", [True, False], ids=["named-subtotal", "plain-breakdown"])
async def test_source_supported_reason_rollup_and_share_are_preserved(monkeypatch, named):
    rows = [{"机台": machine, "停机原因": reason, "停机分钟": duration, "日期": "2026-10-01"}
            for machine, reason, duration in [("甲线", "传送带", 300), ("甲线", "伺服报警", 243),
                                              ("甲线", "其他", 441), ("乙线", "换线", 37)]]
    rows.append({"机台": "甲线", "停机原因": "传送带", "停机分钟": 12000, "日期": "2026-09-30"})
    selected = ("传送带", "伺服报警")
    query = "10月哪台机停机时长最长？按停机原因拆分。"
    # Human-authored plan. The subtotal is only requested in the named case.
    plan = {"filters": [{"col": "日期", "op": "==", "value": "2026-10"}],
            "group_by": ["机台"], "breakdown_by": "停机原因", "limit": 1,
            "metrics": [{"func": "sum", "col": "停机分钟", "name": "停机时长"}]}
    if named:
        query += "另给传送带和伺服报警的小计与占该机台停机时间的比例。"
        plan["breakdown_groups"] = list(selected)
    events, done, outcome = await run_bound(monkeypatch, query, rows, "", plan)
    primary = [row for row in rows if row["机台"] == "甲线" and row["日期"].startswith("2026-10")]
    expected = {reason: sum(row["停机分钟"] for row in primary if row["停机原因"] == reason)
                for reason in {row["停机原因"] for row in primary}}
    total = sum(expected.values())
    subtotal = sum(expected[key] for key in selected)
    percent = f"{100 * subtotal / total:.1f}%"
    assert (total, expected["传送带"], expected["伺服报警"], subtotal, percent) == (984, 300, 243, 543, "55.2%")
    body = done["answer"]
    assert done["source"] == "upload_bound_facts"
    # Contract (round 10): a result cut for display ends with the group-count note only; no total
    # of the groups left out (984 + 37 = 1,021 must not appear). Every line before it is one scoped fact.
    lines = body.splitlines()
    note = [i for i, line in enumerate(lines) if line.startswith("共 2 组")]
    assert len(note) == 1 and lines[note[0] + 1:] == [] and "1,021" not in done["answer"]
    body = "\n".join(lines[:note[0]])
    assert all("日期 == 2026-10" in line and "甲线" in line for line in body.splitlines()), body
    assert f"机台=甲线 = {total:.2f} min" in body
    assert all(f"停机原因={key} = {value:.2f} min" in body for key, value in expected.items())
    assert all(value not in str(events) for value in ("12,000", "乙线 · 停机原因", "53.2%"))
    if named:
        subtotal_line, share_line = body.splitlines()[-2:]
        assert subtotal_line.startswith("小计") and subtotal_line.endswith(f"= {subtotal:.2f} min")
        assert share_line.startswith("占比") and share_line.endswith(f"= {percent}")
        numerator, denominator = share_line.split(" / ")
        assert all(value in numerator for value in (*selected, "机台 in (甲线)"))
        assert "机台 in (甲线)" in denominator and all(value not in denominator for value in selected)
    else:
        assert "小计" not in body and "%" not in body and "543" not in body
    [parent] = outcome.facts
    assert parent.sheet == 71
    assert all((fact.sheet, fact.source_fingerprint) == (71, parent.source_fingerprint)
               for fact in outcome.result.supplemental_facts[parent.id])


@pytest.mark.parametrize("named", [(), ("甲原因",)], ids=["ties-with-unmeasured-component", "unrequested-name"])
async def test_breakdown_preserves_ties_and_rejects_unrequested_subtotals(monkeypatch, named):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    rows = [{"机台": machine, "停机原因": cause, "停机分钟": duration}
            for machine, cause, duration in (("甲线", "甲原因", 40), ("甲线", "不计作零", None), ("乙线", "乙原因", 40))]
    plan = {"intent": "compute", "group_by": ["机台"], "metrics": [{"func": "sum", "col": "停机分钟"}],
            "breakdown_by": "停机原因", "limit": 1, "include_ties": True, "breakdown_groups": list(named)}
    events, done, _, _ = await ask_facts(
        monkeypatch, "列出停机最长的机台和原因，并保留并列。", {71: (rows, fields(rows))},
        sheet_id="71", plans=[plan], post=True,
    )
    body = done["answer"]
    assert "%" not in body and "小计" not in body
    # An unmeasured component is never shown as a number (not as zero): it is listed as having no data.
    chunks = [text for kind, text in events if kind == "chunk"]
    assert not any(re.search(r"不计作零 = *[-0-9]", text) for text in chunks)
    if named:
        assert done["incompleteReason"] == "no_usable_plan" and "40" not in body
    else:
        assert not done.get("incompleteReason")
        assert "停机原因=不计作零 = 无数据" in body
        for row in (rows[0], rows[2]):
            assert f"机台={row['机台']} = {row['停机分钟']:.2f} min" in body
            assert f"机台={row['机台']} · 停机原因={row['停机原因']} = {row['停机分钟']:.2f} min" in body


@pytest.mark.parametrize("mixed", [True, False])
async def test_percentage_never_shares_scaled_weight_axis(monkeypatch, mixed):
    rows = [{"日期": "2024-11-05", "良品kg": 317273.3, "出成率": 0.9742},
            {"日期": "2024-11-06", "良品kg": 126010.3, "出成率": 0.9187}]
    query = "产量与出成率趋势" if mixed else "出成率趋势"
    columns = ["日期", "良品kg", "出成率"] if mixed else ["日期", "出成率"]
    _, done, outcome = await run_bound(monkeypatch, query, rows, "出成率最高为 97.42%。", {"columns": columns})
    assert outcome.result.rows == [[row[column] for column in columns] for row in rows]
    assert all(day in done["answer"] and f"出成率: {value}%" in done["answer"]
               for day, value in (("2024-11-05", "97.42"), ("2024-11-06", "91.87")))
    option = done["charts"][-1]["option"]
    names = [series["name"] for series in option["series"]]
    if mixed:
        assert names == ["良品kg", "出成率"]
        assert option["yAxis"][0]["axisLabel"]["formatter"] == "{value}万kg"
        assert option["yAxis"][1]["name"] == "%"
        weight, rate = option["series"]
        assert weight.get("yAxisIndex", 0) == 0 and rate["yAxisIndex"] == 1
        assert rate["data"] == [97.42, 91.87] and rate["label"]["formatter"] == "{c}%"
        assert "{c0}万kg" in option["tooltip"]["formatter"] and "{c1}%" in option["tooltip"]["formatter"]
    else:
        assert names == ["出成率"]
        assert option["yAxis"]["name"] == "%"
        assert option["series"][0]["data"] == [97.42, 91.87]


@pytest.mark.parametrize(("asked", "available"), [("停机", True), ("停机", False), ("开机", True)])
async def test_machine_chart_matches_requested_metric(monkeypatch, asked, available):
    rows = [{"机台": "甲线", "实际开机分钟": 96, "停机原因": "换线"},
            {"机台": "乙线", "实际开机分钟": 84, "停机原因": "故障"},
            {"机台": "丙线", "实际开机分钟": 75, "停机原因": "故障"}]
    if available:
        for minutes, row in enumerate(rows, start=1):
            row["停机时长"] = minutes
    query = f"哪台机{asked}时间最长？"
    column = "停机时长" if asked == "停机" else "实际开机分钟"
    if available:
        plan = {"columns": ["机台", column], "sort_by": column, "limit": 1}
        _, done, _ = await run_bound(monkeypatch, query, rows, "", plan)
        names = {series["name"] for chart in done["charts"] for series in chart["option"]["series"]}
        assert names == {column}
        winner = max(rows, key=lambda row: row[column])
        assert f"机台: {winner['机台']} · {column}: {winner[column]}" in done["answer"]
        assert f"命中 {len(rows)} / {len(rows)} 行" in done["answer"]
    else:
        events, done, _, _ = await ask_facts(monkeypatch, query, {71: (rows, fields(rows))}, sheet_id="71",
                                             plans=[{"intent": "no_metric", "missing": column}])
        assert done["charts"] == [] and done["incompleteReason"] == "missing_metric"
        shown = [str(event) for event in events if event[0] in ("chunk", "done", "charts")]
        # The field-list block may name the column; no value or series of it may appear.
        assert not column_leaks(shown, rows, "实际开机分钟")


def column_leaks(texts, rows, column):
    """Texts that show a value of `column` (the bare column name is allowed)."""
    values = {str(row[column]) for row in rows}
    return [text for text in texts
            if any(re.search(rf"(?<![0-9.]){re.escape(value)}(?![0-9.])", text.replace(column, ""))
                   for value in values)]


def test_column_leak_check_flags_a_substituted_value():
    # Negative control for the property above: an answer that answers with the other
    # column's number must be caught, while merely listing the column name is allowed.
    rows = [{"机台": "甲线", "实际开机分钟": 96}, {"机台": "乙线", "实际开机分钟": 84}]
    assert column_leaks(["可用字段：机台、实际开机分钟"], rows, "实际开机分钟") == []
    assert column_leaks(["甲线停机时间最长，为 96 分钟"], rows, "实际开机分钟")
    assert column_leaks(["{'series': [{'name': '实际开机分钟', 'data': [96, 84]}]}"], rows, "实际开机分钟")


@pytest.mark.parametrize(("asked", "wanted"), [("良品", "良品kg"), ("报废", "废品kg"),
                                              ("计划产量", "计划产量kg"), ("实际产量", "实际产量kg")])
async def test_quality_and_plan_axes_do_not_use_the_opposite_measure(monkeypatch, asked, wanted):
    rows = [{"班组": "甲线", "废品kg": 2, "良品kg": 80, "计划产量kg": 100, "实际产量kg": 82},
            {"班组": "乙线", "废品kg": 5, "良品kg": 95, "计划产量kg": 125, "实际产量kg": 100}]
    _, done, outcome = await run_bound(
        monkeypatch, f"各组{asked}对比", rows, "已核查班组记录。",
        {"group_by": ["班组"], "metrics": [{"func": "sum", "col": wanted}]},
    )
    assert {fact.group[0][1]: (fact.value, fact.unit) for fact in outcome.facts} == {
        row["班组"]: (row[wanted], "kg") for row in rows
    }
    assert all(f"班组={row['班组']} = {row[wanted]:.2f} kg" in done["answer"] for row in rows)
    names = {s["name"] for chart in done["charts"] for s in chart["option"]["series"]}
    assert wanted in names
    assert not names.intersection({"良品kg": {"废品kg"}, "废品kg": {"良品kg"},
                                  "计划产量kg": {"实际产量kg"}, "实际产量kg": {"计划产量kg"}}[wanted])


async def test_explicit_plan_actual_comparison_keeps_both_axes_measures(monkeypatch):
    rows = [{"班组": "甲线", "计划产量kg": 100, "实际产量kg": 82},
            {"班组": "乙线", "计划产量kg": 125, "实际产量kg": 100}]
    cols = ("计划产量kg", "实际产量kg")
    _, done, outcome = await run_bound(
        monkeypatch, "按班组对比计划与实际差多少？", rows, "已核查班组记录。",
        {"group_by": ["班组"], "metrics": [{"func": "sum", "col": column} for column in cols]},
    )
    assert {fact.numerator.scope.col: fact.value for fact in outcome.facts} == {col: rows[0][col] for col in cols}
    assert all(f"{col} · 班组=甲线 = {rows[0][col]:.2f} kg" in done["answer"] for col in cols)
    names = {s["name"] for chart in done["charts"] for s in chart["option"]["series"]}
    assert names == {"计划产量kg", "实际产量kg"}


@pytest.mark.parametrize(("query", "rows", "mode"), [
    ("11月总产量多少公斤？一共几批？",
     [{"日期": "2024-11-05", "批次数": 42, "良品kg": 91010.1},
      {"日期": "2024-11-06", "批次数": 54, "良品kg": 226263.2}],
     "total"),
    ("11月哪天出成率最低？当天废品多少公斤？请用一句话回答。",
     [{"日期": "2024-11-05", "出成率": 0.902, "废品kg": 1381},
      {"日期": "2024-11-06", "出成率": 0.973, "废品kg": 800}],
     "yield"),
    ("这两天分别拌料几趟？",
     [{"日期": "2024-11-05", "品名": "猪肩肉", "拌料趟数": 3},
      {"日期": "2024-11-06", "品名": "鸡肉蔬菜", "拌料趟数": 5}],
     "daily"),
    ("11月哪天人数最多？",
     [{"日期": "2024-11-05", "人数": 52, "良品kg": 120},
      {"日期": "2024-11-06", "人数": 47, "良品kg": 150}],
     "people"),
], ids=["output-total", "lowest-yield", "two-day-count", "headcount"])
async def test_supported_business_answers_remain_intact(monkeypatch, query, rows, mode):
    # Each structured plan below is human-authored; values are derived from
    # the fixture without reading the returned facts.
    if mode == "total":
        calculations = {"批次数": (96, "批"), "良品kg": (317273.3, "kg")}
        plan = {"metrics": [{"func": "sum", "col": column} for column in calculations],
                "filters": [{"col": "日期", "op": "==", "value": "2024-11"}]}
        expected = [f"{column} (日期 == 2024-11) = {sum(row[column] for row in rows):,.2f} {unit}"
                    for column, (value, unit) in calculations.items()]
        assert [round(sum(row[column] for row in rows), 2) for column in calculations] == [96, 317273.3]
    elif mode == "daily":
        plan = {"metrics": [{"func": "sum", "col": "拌料趟数"}], "group_by": ["日期", "品名"], "include_total": True}
        expected = [f"日期={row['日期']} · 品名={row['品名']} = {row['拌料趟数']:.2f} 趟" for row in rows]
        total = sum(row["拌料趟数"] for row in rows)
        assert total == 8
        expected.append(f"整个筛选范围 = {total:.2f} 趟")
    else:
        columns = ["日期", "出成率", "废品kg"] if mode == "yield" else ["日期", "人数"]
        plan = {"columns": columns, "sort_by": columns[1], "descending": mode == "people", "limit": 1,
                "filters": [{"col": "日期", "op": "==", "value": "2024-11"}]}
        selected = sorted(rows, key=lambda row: row[columns[1]], reverse=mode == "people")[0]
        assert selected["日期"] == "2024-11-05"
        expected = [f"日期: {selected['日期']}", "日期 == 2024-11"]
        expected += ([f"出成率: {selected['出成率']:.2%}", f"废品kg: {selected['废品kg']:,}"]
                     if mode == "yield" else [f"人数: {selected['人数']}"])
    events, done, _ = await run_bound(monkeypatch, query, rows, "", plan)
    assert done["source"] == "upload_bound_facts"
    assert all(value in done["answer"] for value in expected)
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


@pytest.mark.parametrize("factory", [True, False])
async def test_staff_and_duration_are_grounded(monkeypatch, factory):
    rows = [{"日期": "2024-11-05", "作业人数": 52, "实产kg": 20}] if factory else [
        {"日期": "2024-11-05", "客流量": 52, "试点天数": 14}]
    column = "作业人数" if factory else "客流量"
    query = f"核对 {column}，并给出可证实的观察。"
    events, done, _ = await run_bound(monkeypatch, query, rows, "", {"columns": ["日期", column]})
    assert f"{column}: {rows[0][column]}" in done["answer"] and rows[0]["日期"] in done["answer"]
    if factory:
        assert "客流量" not in done["answer"] and "10 月" not in done["answer"]
    else:
        assert "作业人数" not in done["answer"] and rows[0]["试点天数"] == 14
    assert all("14" not in text and "行动建议" not in text for kind, text in events if kind == "chunk")


async def test_old_answer_cache_misses_and_new_results_are_reused_per_factory_and_sheet(monkeypatch):
    import smartbi.api.chat as chat
    from common import smartbi_analysis_cache as storage
    from tests import test_weimei_retest_r4 as fixture
    from tests.analysis_cache_fixtures import MemoryCache

    cache = MemoryCache()
    monkeypatch.setattr(storage, "get_cache", lambda: cache)
    identity = fixture._Request.__init__
    factory = "QA-SYNTHETIC-A"
    query = "温度有无异常？"
    old_answer = "温度完全正常。"
    rows = [{"日期": "2024-11-05", "温度℃": 31}, {"日期": "2024-11-06", "温度℃": 43.2}]
    tables = {71: (rows, fields(rows)), 72: (rows, fields(rows))}

    def authenticated(request):
        identity(request)
        request.state.factory_id = factory
        request.state.auth_method = "jwt"

    monkeypatch.setattr(fixture._Request, "__init__", authenticated)
    key_for_result = chat.result_key

    def seed_previous_version(scope, surface, data, **kwargs):
        if surface == "chat-upload-bound-result":
            prior = key_for_result(scope, "chat-general-sse", data, **{**kwargs, "prompt_version": "chat-general-sse-v1"})
            cache.values[prior.field] = ("previous", {"answer": old_answer, "success": True, "charts": []})
        return key_for_result(scope, surface, data, **kwargs)

    monkeypatch.setattr(chat, "result_key", seed_previous_version)

    async def request(sheet_id):
        plan = {"intent": "compute", "publish": "exact",
                "metrics": [{"func": action, "col": "温度℃"} for action in ("min", "max")]}
        events, done, prompts, calls = await ask(monkeypatch, query, tables, sheet_id=sheet_id, plans=[plan])
        assert not prompts and old_answer not in str(events)
        assert "".join(text for event, text in events if event == "chunk") == done["answer"]
        assert all(f"温度℃ = {value:.2f}" in done["answer"]
                   for value in (min(row["温度℃"] for row in rows), max(row["温度℃"] for row in rows)))
        assert not done.get("incompleteReason")
        return done, calls

    first, prompts = await request("71")
    assert first["cacheHit"] is False and len(prompts) == 1 and first["cacheToken"]
    assert old_answer not in first["answer"] and "38.00" not in first["answer"]
    previous_factory = factory
    factory = "QA-SYNTHETIC-B"
    for sheet_id in ("71", "72"):
        fresh, prompts = await request(sheet_id)
        replay, hits = await request(sheet_id)
        assert fresh["cacheHit"] is False and len(prompts) == 1
        assert fresh["cacheToken"] != first["cacheToken"]
        assert replay["cacheHit"] is True and hits == [] and replay["answer"] == fresh["answer"]
        assert replay["charts"] == fresh["charts"] and replay.get("blocks") == fresh.get("blocks")
    factory = previous_factory
    replay, hits = await request("71")
    assert replay["cacheHit"] is True and hits == [] and replay["cacheToken"] == first["cacheToken"]


def test_non_stream_http_answer_and_insights_are_verified(monkeypatch):
    rows = [{"日期": "2024-11-05", "温度℃": 31}, {"日期": "2024-11-06", "温度℃": 43.2}]
    plan = {"metrics": [{"func": func, "col": "温度℃"} for func in ("min", "max")]}
    body = post_upload(monkeypatch, "温度有无异常？", rows, "温度范围 31–43.2℃，全部正常。", [{"text": "温度正常。"}],
                       plan=plan)
    assert "温度℃ = 31.00" in body["answer"] and "温度℃ = 43.20" in body["answer"]
    assert "正常" not in body["answer"] and not body.get("insights")


def post_upload(monkeypatch, query, rows, answer, items=(), *, inline=False, auto=False, plan=None):
    import json
    import smartbi.api.chat as chat
    from tests.test_chat_general_analysis_no_capture import INTERNAL, ROUTE, _client
    from tests.test_weimei_retest_r4 import FakeConn, _Pool

    async def granted(_request):
        return True

    async def insights(*args, **kwargs):
        return {"summary": answer, "insights": list(items)}

    async def pool():
        class UploadConn(FakeConn):
            async def fetchrow(self, sql, *args):
                return {"id": args[0] if args and isinstance(args[0], int) else 71}

        return _Pool(UploadConn({71: (rows, fields(rows)), 72: (rows, fields(rows))}, ()))

    monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL["X-Internal-Secret"])
    monkeypatch.setattr(chat, "can_view_insight_prices", granted)
    monkeypatch.setattr(chat.InsightGenerator, "generate_insights", insights)
    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    if plan is not None:
        async def structured(*_args):
            return json.dumps({"intent": "compute", "publish": "exact", **plan}, ensure_ascii=False)

        monkeypatch.setattr(chat, "_select_upload_facts", structured)
    source = {"data": rows, "allow_tenant_data_fallback": False} if inline else {} if auto else {"sheet_id": "71"}
    response = _client().post(ROUTE, headers=INTERNAL, json={"query": query, **source})
    assert response.status_code == 200
    body = response.json()
    assert body["success"] and body["answer"] == body["aiAnalysis"]
    return body


def test_json_upload_verifier_failure_marks_answer_incomplete(monkeypatch):
    from smartbi.services import upload_answer_binding

    rows = [{"温度℃": 43.2}]
    plan = {"metrics": [{"func": "max", "col": "温度℃"}]}
    query = "解释最高实测温度。"
    draft = "温度最高 43.2℃ 属于异常，工艺上限是 38℃。"

    def fail(_outcome):
        raise RuntimeError("synthetic upload verifier failure")

    with monkeypatch.context() as fault:
        fault.setattr(upload_answer_binding, "_executed_selections", fail)
        body = post_upload(fault, query, rows, draft, plan=plan)
        assert body["incomplete"] is True and body["incompleteReason"] == "verification_failed"
        assert not body["charts"] and not body["insights"] and not any(c.isdecimal() for c in body["answer"])

    verified = post_upload(monkeypatch, query, rows, draft, plan=plan)
    assert not verified.get("incomplete") and "43.20" in verified["answer"] and draft not in verified["answer"]


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("failure_point", ["missing-measure", "invalid-filter"])
async def test_review_postprocessor_failure_returns_original(monkeypatch, stream, failure_point):
    # The old text postprocessor is gone; check the equivalent boundary with
    # an invalid metric or unbound filter before publication.
    rows = [{"温度℃": 43}]
    if failure_point == "missing-measure":
        plan = {"metrics": [{"func": "max", "col": "伪造观测8822"}]}
    else:
        plan = {"metrics": [{"func": "max", "col": "温度℃"}],
                "filters": [{"col": "温度℃", "op": "outside", "value": {"lower": 43, "upper": 30}}]}
    events, done = await bound_endpoint(monkeypatch, stream, "温度是否正常？", rows, plan)
    assert done["success"] and not any(char.isdecimal() for char in done["answer"])
    assert "伪造观测" not in done["answer"] and "无异常" not in done["answer"]
    assert all("8822" not in text for kind, text in events if kind == "chunk")
    if stream:
        assert done["incompleteReason"] == "no_usable_plan"


@pytest.mark.parametrize("stream", [True, False])
async def test_review_duplicate_threshold_columns(monkeypatch, stream):
    rows = [{"温度℃": 43, "温度标准": "未知", "温度标准（供应商）": 45}]
    plan = {"metrics": [{"func": "max", "col": "温度℃"}]}
    events, done = await bound_endpoint(monkeypatch, stream, "温度是否正常？", rows, plan)
    expected = max(row["温度℃"] for row in rows)
    assert expected == 43 and f"温度℃ = {expected:.2f}" in done["answer"]
    assert all(word not in done["answer"] for word in ("45", "未超标", "温度标准"))
    assert all("温度标准" not in text for kind, text in events if kind == "chunk")


@pytest.mark.parametrize("stream", [True, False])
async def test_review_inline_data_is_unchanged(monkeypatch, stream):
    rows = [{"温度℃": 43}]
    answer = "温度为 43℃，无异常。\n- 建议立即复核。"
    query = "温度是否正常？"
    if stream:
        _, done, prompts, _ = await ask(monkeypatch, query, {}, answer=answer,
                                      request_options={"data": rows, "allow_tenant_data_fallback": False})
        assert prompts and not done["answer_corrected"]
    else:
        done = post_upload(monkeypatch, query, rows, answer, inline=True)
    assert done["answer"] == answer


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("variation", ["all", "scoped", "missing-field", "absent-group"])
async def test_review_group_claim_formats(monkeypatch, stream, variation):
    rows = [{"车间": group} for group in ("甲", "甲", "甲", "乙", "乙")]
    query = "各车间多少趟，各占总数多少？"
    plan = {"group_by": ["车间"], "metrics": [{"func": "count"}],
            "include_group_share": True, "include_total": True}
    expected = {group: sum(row["车间"] == group for row in rows) for group in ("甲", "乙")}
    if variation in {"scoped", "absent-group"}:
        group = "甲" if variation == "scoped" else "丙"
        query = f"{group}车间范围内分别有多少趟，占同一筛选范围多少？"
        expected = {label: value for label, value in expected.items() if label == group}
        plan["filters"] = [{"col": "车间", "op": "==", "value": group}]
    elif variation == "missing-field":
        plan["group_by"] = ["伪造统计99"]
    events, result = await bound_endpoint(monkeypatch, stream, query, rows, plan)
    body = result["answer"]
    assert all("99" not in text for kind, text in events if kind == "chunk")
    assert "99" not in body and "伪造统计" not in body
    if variation == "missing-field":
        assert not any(char.isdecimal() for char in body)
        if stream:
            assert result["incompleteReason"] == "no_usable_plan"
    elif variation == "absent-group":
        assert not any("车间=丙" in line or "%" in line for line in body.splitlines())
        assert not any(f"= {value} 行" in body for value in (2, 3, 5))
    else:
        total = sum(expected.values())
        assert f"整个筛选范围 = {total} 行" in body
        assert all(f"车间={group} = {value} 行" in body and f"车间={group} = {value * 100 / total:.2f}%" in body
                   for group, value in expected.items())


@pytest.mark.parametrize("field", ["yieldRate", "resa", "quota", "湿度（％）", "Humidity (％)", "passPct"])
async def test_review_multilingual_ratio_axis(monkeypatch, field):
    rows = [{"日期": "2024-11-05", "Weight kg": 300000, field: 0.97},
            {"日期": "2024-11-06", "Weight kg": 150000, field: 0.91}]
    columns = list(rows[0])
    _, done, outcome = await run_bound(monkeypatch, "数据概览", rows, "生产数据汇总。", {"columns": columns})
    assert outcome.result.rows == [list(row.values()) for row in rows]
    option = done["charts"][-1]["option"]
    assert option["yAxis"][1]["name"] == "%"
    assert option["series"][1]["data"] == [97, 91] and option["series"][1]["yAxisIndex"] == 1


async def test_review_synthesis_fallback_with_default_upload_keeps_original(monkeypatch, caplog):
    from smartbi.agent import synthesis_router
    from smartbi.api import synthesis

    def matches(query):
        return True

    async def unavailable(*args, **kwargs):
        raise RuntimeError("synthesis fixture unavailable")

    monkeypatch.setattr(synthesis_router, "match_comprehensive_synthesis", matches)
    monkeypatch.setattr(synthesis, "_resolve_window", unavailable)
    answer = "温度为 43℃，无异常。\n- 建议立即复核。"
    rows = [{"温度℃": 43}]
    _, done, _, _ = await ask(
        monkeypatch, "综合分析温度是否正常？", {71: (rows, fields(rows))}, sheet_id="71", answer=answer,
        request_options={"upload_explicitly_selected": False}, post=True,
    )
    assert "synthesis fixture unavailable" in caplog.text
    # Round 9 (M5) replaces "keeps the original model prose": an uploaded table never gets model prose,
    # even after the synthesis engine fails. With no server-verified facts the answer is a refusal.
    assert done["answer"] != answer and "43" not in done["answer"] and "建议立即复核" not in done["answer"]
    assert done.get("incompleteReason") == "no_usable_plan" and done["source"] != "llm"


@pytest.mark.parametrize(("locale", "query", "observation", "judgments", "note"), [
    ("zh-CN", "温湿度是否正常？", "温度最高 43℃。", "温度没有问题。湿度在可接受范围。", "无法确认相关判定"),
    ("en-US", "Is temperature normal?", "The temperature reached 43 °C.", "Temperature has no issues. Humidity is acceptable.", "cannot be confirmed"),
    ("it-IT", "La temperatura è nella norma?", "La temperatura raggiunge 43 °C.",
     "La temperatura non presenta problemi. L'umidità è accettabile.", "non può essere confermata"),
])
async def test_review_judgment_synonyms_and_unusable_thresholds(monkeypatch, locale, query, observation, judgments, note):
    rows = [{"温度℃": 43, "湿度%": 80, "温度标准": "未知", "湿度标准": ""}]
    plan = {"metrics": [{"func": "max", "col": "温度℃"}]}
    events, done, _ = await run_bound(monkeypatch, query, rows, "", plan, locale=locale)
    actual = max(row["温度℃"] for row in rows)
    number = f"{actual:.2f}".replace(".", ",") if locale == "it-IT" else f"{actual:.2f}"
    assert f"温度℃ = {number}" in done["answer"] and actual == 43
    assert all(token not in done["answer"] for token in (judgments, note, "未知"))
    assert all(judgments not in text for kind, text in events if kind == "chunk")


async def test_review_source_field_status_and_question_quotes_are_literal(monkeypatch):
    rows = [{"异常原因": "故障", "状态": "正常"}, {"异常原因": "复核", "状态": "达标"}]
    _, done, _ = await run_bound(monkeypatch, "是否有『正常』状态？请列出『异常』原因。", rows, "",
                                 {"columns": ["异常原因", "状态"]})
    assert f"命中 {len(rows)} / {len(rows)} 行" in done["answer"]
    assert all(f"异常原因: {row['异常原因']} · 状态: {row['状态']}" in done["answer"] for row in rows)
    assert "问题引用了" not in done["answer"]


async def test_r2_unrecognized_wording_does_not_replace_scoped_temperature_fact(monkeypatch):
    rows = [{"日期": "2024-11-05", "温度℃": 43}, {"日期": "2024-11-06", "温度℃": 98}]
    plan = {"intent": "compute", "publish": "exact",
            "filters": [{"col": "日期", "op": "==", "value": "2024-11-05"}],
            "metrics": [{"func": "max", "col": "温度℃"}]}
    events, done, _, _ = await ask(
        monkeypatch, "2024-11-05 的最高温度？", {71: (rows, fields(rows))},
        sheet_id="71", plans=[plan], answer="最高温度 98℃，波动不大。",
    )
    assert "最大值" in done["answer"] and "温度℃" in done["answer"] and "43.00" in done["answer"]
    assert "2024-11-05" in done["answer"]
    assert "98" not in done["answer"] and "波动不大" not in done["answer"]
    assert "".join(text for event, text in events if event == "chunk") == done["answer"]


async def test_review_query_range_keeps_source_based_judgment(monkeypatch):
    column = "肉温超出3到5度趟次"
    rows = [{column: 8}]
    events, done, _ = await run_bound(monkeypatch, "肉温有无超出3–5℃的？", rows, "",
                                      {"metrics": [{"func": "sum", "col": column}]})
    assert f"{column} = {sum(row[column] for row in rows):.2f}" in done["answer"]
    assert "甲班组" not in done["answer"] and all("3 趟" not in text for kind, text in events if kind == "chunk")


async def test_r2_quoted_verdict_is_protected_even_when_not_in_the_table(monkeypatch):
    rows = [{"温度℃": 43}]
    _, done, _ = await run_bound(monkeypatch, "温度是否正常？", rows, "",
                                 {"metrics": [{"func": "max", "col": "温度℃"}]})
    assert f"温度℃ = {rows[0]['温度℃']:.2f}" in done["answer"] and "「正常」" not in done["answer"]


async def test_review_user_temperature_range_does_not_license_humidity_judgment(monkeypatch):
    rows = [{"温度℃": 7, "湿度%": 80}]
    plan = {"columns": ["温度℃", "湿度%"],
            "filters": [{"col": "温度℃", "op": "outside", "value": {"lower": 3, "upper": 5}}]}
    _, done, _ = await run_bound(monkeypatch, "温度有无超出3–5℃，湿度是否正常？", rows, "", plan)
    assert "outside" in done["answer"] and "温度℃: 7" in done["answer"] and "湿度%: 80" in done["answer"]
    assert "命中 1 / 1 行" in done["answer"] and "正常" not in done["answer"]


@pytest.mark.parametrize("has_claim", [False, True])
async def test_review_group_aggregation_runs_only_once_if_needed(monkeypatch, has_claim):
    from smartbi.services import row_level_qa as service

    calls = []
    original = service._metric_value

    def record(frame, metric, roles=None):
        calls.append(len(frame))
        return original(frame, metric, roles)

    monkeypatch.setattr(service, "_metric_value", record)
    rows = [{"车间": key} for key in ("甲", "乙") for _ in range(25000)]
    plan = {"metrics": [{"func": "count"}]}
    query = "源表有多少条记录？"
    if has_claim:
        query = "各车间各有多少趟，各占总记录数多少？"
        plan.update(group_by=["车间"], include_group_share=True)
    _, done, _ = await run_bound(monkeypatch, query, rows, "", plan)
    body = done["answer"]
    assert calls == ([25000, 25000, 50000] if has_claim else [50000])
    if has_claim:
        for group in ("甲", "乙"):
            amount = sum(row["车间"] == group for row in rows)
            assert f"车间={group} = {amount:,} 行" in body
            assert f"车间={group} = {100 * amount / len(rows):.2f}%" in body
    else:
        assert f"= {len(rows):,} 行" in body and "%" not in body


async def test_review_standalone_advice_keeps_complete_text_and_markdown(monkeypatch):
    events, done = await bound_endpoint(monkeypatch, True, "请给出试点实施时长和建议", [{"生产人数": 52}],
                                        {"intent": "none"})
    assert done["incompleteReason"] == "no_usable_plan" and done["charts"] == []
    assert all(word not in text for kind, text in events if kind == "chunk" for word in ("14 天", "下周", "52"))


@pytest.mark.parametrize(("text", "query"), [
    ("缺陷类别为异常。", "请列出压片线的缺陷类别。"),
    ("建议复核**温度异常**原因并检查传感器。", "温度是否正常？"),
    ("## 改进\n\n温度异常。", "温度是否正常？"),
    ("温度最高 43℃，缺陷类别为异常。", "温度是否正常？"),
    ("温度最高 43℃，按返工口径判断为异常。", "温度是否正常？"),
    ("温度最高 43℃，结论是「正常」。", "温度是否正常？"),
])
async def test_r2_protected_context_keeps_verdict_verbatim(monkeypatch, text, query):
    rows = [{"温度℃": 43, "缺陷类别": "异常", "质检流向": "返工", "产线": "压片线"}]
    if "缺陷类别" in query:
        plan = {"columns": ["产线", "缺陷类别"], "filters": [{"col": "产线", "op": "==", "value": "压片线"}]}
        expected = f"产线: {rows[0]['产线']} · 缺陷类别: {rows[0]['缺陷类别']}"
    else:
        plan = {"metrics": [{"func": "max", "col": "温度℃"}]}
        expected = f"温度℃ = {rows[0]['温度℃']:.2f}"
    events, done, _ = await run_bound(monkeypatch, query, rows, "", plan)
    assert expected in done["answer"]
    assert text not in done["answer"] and "建议复核" not in done["answer"]
    assert all(text not in value for kind, value in events if kind == "chunk")


@pytest.mark.parametrize("threshold", ["待定", "暂无", "见质检备注", "—", "", "TBD", "N/A", "未知"])
async def test_r2_nonnumeric_threshold_does_not_authorize_verdict(monkeypatch, threshold):
    answer = "温度最高 43℃，温度未超标。"
    events, done, outcome = await run_bound(
        monkeypatch, "温度须复核吗？", [{"温度℃": 43, "温度标准": threshold}], answer,
        {"metrics": [{"func": "max", "col": "温度℃"}]},
    )
    [fact] = outcome.facts
    assert fact.value == 43 and fact.numerator.scope.col == "温度℃"
    assert "温度℃ = 43.00" in done["answer"] and "未超标" not in done["answer"]
    assert all("未超标" not in chunk and "温度标准" not in chunk for event, chunk in events if event == "chunk")


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("query", ["对比各车间的良品件数。", "各车间分别有多少条？"])
async def test_r2_correct_numeric_sums_survive_row_count_audit(monkeypatch, stream, query):
    rows = [{"车间": group, "良品件数": quantity} for group, quantity in
            [("甲", 100), ("甲", 100), ("甲", 100), ("乙", 100), ("乙", 100)]]
    # The second question names the same quantity and its unit explicitly.
    if "良品" not in query:
        rows = [{"车间": row["车间"], "良品条数": row["良品件数"]} for row in rows]
        query += "按良品条数而不是记录数。"
    column = next(key for key in rows[0] if key != "车间")
    await assert_grouped_quantity_shares(monkeypatch, stream, query, rows, column, (300, 200), (60, 40))


@pytest.mark.parametrize("stream", [True, False])
async def test_r2_numeric_share_is_preserved_even_when_row_share_differs(monkeypatch, stream):
    rows = [{"车间": group, "退货条数": quantity} for group, quantity in
            [("甲", 100), ("甲", 100), ("甲", 100), ("乙", 350), ("乙", 350)]]
    query = "各车间退货各有多少条，占退货总条数多少？"
    await assert_grouped_quantity_shares(monkeypatch, stream, query, rows, "退货条数", (300, 700), (30, 70))


async def assert_grouped_quantity_shares(monkeypatch, stream, query, rows, column, totals, shares):
    # Human-authored plan for additive measures; physical row counts differ.
    plan = {"group_by": ["车间"], "metrics": [{"func": "sum", "col": column}], "include_group_share": True}
    if stream:
        events, done, _ = await run_bound(monkeypatch, query, rows, "", plan)
        assert not any("行 (" in str(event) for event in events)
    else:
        done = post_upload(monkeypatch, query, rows, "", plan=plan)
    groups = ("甲", "乙")
    expected = tuple(sum(row[column] for row in rows if row["车间"] == group) for group in groups)
    assert expected == totals and tuple(value * 100 / sum(expected) for value in expected) == shares
    body = done["answer"]
    unit = "pcs" if column.endswith("件数") else "条"
    for group, amount, share in zip(groups, expected, shares):
        assert f"{column} · 车间={group} = {amount:.2f} {unit}" in body
        assert f"车间={group} = {share:.2f}%" in body
    assert body.count(f" / {column} · ") == 2


async def test_r2_explicit_non_count_units_in_list_and_table_are_left_alone(monkeypatch):
    rows = [{"车间": g, "良品件数": 100} for g in ("甲", "甲", "甲", "乙", "乙")]
    await assert_grouped_quantity_shares(monkeypatch, True, "各车间各有多少件良品、占多少？",
                                         rows, "良品件数", (300, 200), (60, 40))


@pytest.mark.parametrize("stream", [True, False])
async def test_r2_generated_question_chart_guard_failure_returns_answer(monkeypatch, caplog, stream):
    from smartbi.api import chat
    from smartbi.services import upload_answer_binding

    seen = []
    later_guards = []

    def fail(selection, _result, _locale):
        seen.extend(fact.value for fact in selection.facts)
        raise ValueError("generated question chart guard failed")

    def later_guard(*args):
        later_guards.append(True)
        return "must not replace the fallback answer"

    monkeypatch.setattr(upload_answer_binding, "_chart_selection", fail)
    monkeypatch.setattr(chat, "detect_numeric_hallucination", later_guard)
    rows = [{"温度℃": 43}]
    plan = {"metrics": [{"func": "max", "col": "温度℃"}]}
    events, result = await bound_endpoint(monkeypatch, stream, "温度是否正常？", rows, plan)
    assert seen == [43] and result["charts"] == []
    assert f"温度℃ = {rows[0]['温度℃']:.2f}" in result["answer"] and "无异常" not in result["answer"]
    assert later_guards == []
    assert "generated question chart guard failed" in caplog.text
    assert not any(kind in ("error", "charts") for kind, _ in events)


def test_r2_http_cached_narrative_still_goes_through_postprocessing(monkeypatch):
    from unittest.mock import AsyncMock
    from smartbi.services.llm_answer_cache import LlmAnswerCache

    stale = "温度为 998812℃，无异常。"
    legacy = AsyncMock(return_value={"answer_text": stale, "charts_json": []})
    monkeypatch.setattr(LlmAnswerCache, "get", legacy)
    query, rows = "温度是否正常？", [{"温度℃": 43}]
    plan = {"metrics": [{"func": "max", "col": "温度℃"}]}
    first = post_upload(monkeypatch, query, rows, "", plan=plan)
    second = post_upload(monkeypatch, query, rows, "", plan=plan)
    assert first["answer"] == second["answer"]
    assert f"温度℃ = {rows[0]['温度℃']:.2f}" in first["answer"]
    assert all(word not in str(second) for word in ("998812", "无异常"))
    legacy.assert_not_awaited()


@pytest.mark.parametrize("stream", [True, False])
async def test_r2_auto_selected_owned_upload_still_uses_grounding(monkeypatch, stream):
    from smartbi.services.upload_auto_select import UploadCandidate

    query = "温度是否正常？"
    rows = [{"温度℃": 43}]
    plan = {"intent": "compute", "metrics": [{"func": "max", "col": "温度℃"}]}
    if stream:
        candidate = UploadCandidate(71, "温度", "温度.xlsx", 1, ["温度℃"])
        events, result, _, _ = await ask_facts(monkeypatch, query, {71: (rows, fields(rows))},
                                               plans=[plan], candidates=[candidate])
        assert any(kind == "data_source" and item["uploadId"] == 71 for kind, item in events)
        assert result["source"] == "upload_bound_facts" and not result.get("incompleteReason")
    else:
        result = post_upload(monkeypatch, query, rows, "", auto=True, plan=plan)
    assert f"温度℃ = {rows[0]['温度℃']:.2f}" in result["answer"] and "无异常" not in result["answer"]


async def test_r2_removed_deadline_section_does_not_leave_its_heading(monkeypatch):
    answer = "## 实施时间\n- **实施时长：14 天试点**。\n\n## 行动建议\n- 整理班组异常登记。"
    rows = [{"班组": "A01", "生产人数": 52}, {"班组": "B01", "生产人数": 18}]
    plan = {"intent": "compute", "publish": "exact",
            "filters": [{"col": "班组", "op": "==", "value": "A01"}],
            "metrics": [{"func": "sum", "col": "生产人数"}]}
    events, done, _, _ = await ask(
        monkeypatch, "A01 班组的生产人数合计？", {71: (rows, fields(rows))},
        sheet_id="71", plans=[plan], answer=answer,
    )
    assert "合计" in done["answer"] and "A01" in done["answer"] and "生产人数" in done["answer"]
    assert "52.00" in done["answer"] and all(value not in done["answer"] for value in ("18", "14", "实施时间"))
    assert "".join(text for event, text in events if event == "chunk") == done["answer"]


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("heading", ["**建议**", "**行动建议**", "**Recommendations**", "**Raccomandazioni**", "建议："])
async def test_r3_advice_heading_protects_verdict_only_until_next_title(monkeypatch, stream, heading):
    query = "冷库设定温度是否正常？"
    rows = [{"冷库设定温度℃": 9}]
    advice = f"{heading}\n- 下次复核冷库设定温度 9℃，正常。\n- 下周整理记录。"
    answer = f"{advice}\n\n**测量结果**\n冷库设定温度为 9℃，正常。"
    plan = {"metrics": [{"func": "max", "col": "冷库设定温度℃"}]}
    if stream:
        events, result, outcome = await run_bound(monkeypatch, query, rows, answer, plan)
        assert [(fact.value, fact.numerator.scope.col) for fact in outcome.facts] == [(9, "冷库设定温度℃")]
    else:
        events, result = (), post_upload(monkeypatch, query, rows, answer, plan=plan)
    assert "冷库设定温度℃ = 9.00" in result["answer"]
    for text in [result["answer"], *(chunk for kind, chunk in events if kind == "chunk")]:
        assert all(fragment not in text for fragment in (heading, "下周", "建议", "正常", "按实际安排"))


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize(("query", "rows", "scope"), [
    pytest.param(
        "概述处理进度",
        [{"车间": "南", "处理状态": "已完成"}] * 12 + [{"车间": "北", "处理状态": "待处理"}] * 20,
        "处理状态",
        id="different-status",
    ),
    pytest.param(
        "比较两年的记录",
        [{"车间": "南", "年份": "2025", "状态": "完成"}] * 12
        + [{"车间": "北", "年份": "2026", "状态": "完成"}] * 20,
        "年份",
        id="different-year",
    ),
    pytest.param(
        "按车间汇总本月记录",
        [{"车间": "北", "件数": 16}, {"车间": "南", "件数": 38}],
        "日期",
        id="record-count-table",
    ),
])
async def test_r4_group_claim_preserved_without_matching_source_scope(monkeypatch, stream, query, rows, scope):
    plan = ({"intent": "no_metric", "missing": scope} if scope == "日期" else
            {"group_by": ["车间", scope], "metrics": [{"func": "count"}]})
    events, result = await bound_endpoint(monkeypatch, stream, query, rows, plan)
    body = result["answer"]
    if scope == "日期":
        assert all(scope not in row for row in rows)
        assert not any(char.isdecimal() for char in body)
        assert result["charts"] == []
        if stream:
            assert result["incompleteReason"] == "missing_metric"
    else:
        scopes = {(row["车间"], row[scope]) for row in rows}
        expected = {(group, label): sum(row["车间"] == group and row[scope] == label for row in rows)
                    for group, label in scopes}
        assert set(expected.values()) == {12, 20}
        assert all(f"车间={group} · {scope}={label} = {count} 行" in body
                   for (group, label), count in expected.items())
        assert "%" not in body and "32 行" not in body
    assert all("90%" not in str(event) for event in events if event[0] in ("chunk", "done"))
