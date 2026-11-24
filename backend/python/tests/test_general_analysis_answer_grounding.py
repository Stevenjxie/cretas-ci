import pytest

from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401


@pytest.fixture(autouse=True)
def local_dependencies(monkeypatch):
    async def no_vector_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_vector_matches)


def fields(rows):
    return [(name, isinstance(value, (int, float)), isinstance(value, str), name == "日期")
            for name, value in rows[0].items()]


async def run(monkeypatch, query, rows, answer, plan=None):
    events, done, prompts, _ = await ask(
        monkeypatch, query, {71: (rows, fields(rows))}, sheet_id="71", answer=answer,
        plans=[plan] if plan else None,
    )
    assert done["success"] and len(prompts) == 1
    assert [data for event, data in events if event == "charts"] == ([done["charts"]] if done["charts"] else [])
    return done, prompts[0]


@pytest.mark.parametrize(("locale", "measurement", "judgment", "notice"), [
    ("zh-CN", "温度范围 31–43.2℃", "温湿度均正常，无异常。", "阈值"),
    ("en-US", "The temperature ranged from 31 to 43.2 °C.", "Temperature is within normal limits.", "threshold"),
    ("it-IT", "La temperatura è compresa tra 31 e 43,2 °C.", "La temperatura rientra nella norma.", "soglie"),
    ("it-IT", "La temperatura è compresa tra 31 e 43,2 °C.", "I valori sono normali.", "soglie"),
])
async def test_threshold_judgment_needs_source_threshold(monkeypatch, locale, measurement, judgment, notice):
    from tests import test_weimei_retest_r4 as fixture

    monkeypatch.setattr(fixture._Request, "headers", {"Accept-Language": locale}, raising=False)
    rows = [{"日期": "2024-11-05", "温度℃": 31}, {"日期": "2024-11-06", "温度℃": 43.2}]
    answer = f"{measurement}，{judgment}" if locale == "zh-CN" else f"{measurement} {judgment}"
    done, _ = await run(monkeypatch, "温度有无异常？", rows, answer)
    assert done["answer_corrected"]
    if locale == "zh-CN":
        assert done["answer"].startswith(measurement + "。") and judgment not in done["answer"]
    else:
        assert done["answer"].startswith(answer + "\n\n")  # Standalone sentence is inseparable under 打回 2 B1.
    assert notice in done["answer"]


@pytest.mark.parametrize("threshold", [40, "≤40℃", "30–40℃"])
async def test_matching_source_threshold_keeps_judgment(monkeypatch, threshold):
    rows = [{"日期": "2024-11-05", "温度℃": 31, "温度上限℃": threshold}]
    answer = "最高温度为 31℃，未超标。"
    done, _ = await run(monkeypatch, "温度有无异常？", rows, answer)
    assert done["answer"] == answer and not done["answer_corrected"]


async def test_unrelated_threshold_does_not_authorize_humidity_judgment(monkeypatch):
    rows = [{"日期": "2024-11-05", "湿度%": 81, "温度上限℃": 40}]
    done, _ = await run(monkeypatch, "湿度有无异常？", rows, "湿度为 81%，未超标。")
    assert done["answer_corrected"] and "湿度为 81%" in done["answer"] and "未超标" not in done["answer"]


@pytest.mark.parametrize(("count", "share", "corrected"), [(553, 46.1, True), (3, 70, True),
                                                              (4, 80, True), (3, 60, False)])
async def test_group_counts_and_shares_follow_full_table(monkeypatch, count, share, corrected):
    rows = [{"车间": "乙", "状态": "齐全"}] * 200
    rows += [{"车间": group, "状态": "缺失"} for group in ("甲", "甲", "甲", "乙", "乙")]
    plan = {"intent": "compute", "filters": [{"col": "状态", "op": "==", "value": "缺失"}],
            "group_by": ["车间"], "metrics": [{"func": "count", "name": "缺失趟次"}]}
    answer = f"共有 **5 趟** 未登记。\n\n其中甲车间共 **{count} 趟**，占 **{share}%**。"
    done, prompt = await run(monkeypatch, "有多少趟未登记？", rows, answer, plan)
    assert "| 甲 | 3 |" in prompt
    assert "共有 **5 趟**" in done["answer"]
    assert done["answer_corrected"] is corrected
    if corrected:
        assert "程序核对" in done["answer"] and f"**{count} 趟**，占 **{share}%**" not in done["answer"]
    else:
        assert done["answer"] == answer


async def test_wrong_explicit_total_is_corrected_from_filtered_rows(monkeypatch):
    rows = [{"状态": status} for status in ("缺失", "缺失", "齐全")]
    plan = {"intent": "compute", "filters": [{"col": "状态", "op": "==", "value": "缺失"}],
            "metrics": [{"func": "count", "name": "缺失趟次"}]}
    done, _ = await run(monkeypatch, "有多少趟未登记？", rows, "共有 **5 趟** 未登记。", plan)
    assert done["answer_corrected"] and "共有 **2 趟**" in done["answer"] and "程序核对" in done["answer"]


async def test_source_supported_reason_rollup_and_share_are_preserved(monkeypatch):
    rows = [{"机台": machine, "停机原因": reason, "停机分钟": duration}
            for machine, reason, duration in [("甲线", "传送带", 300), ("甲线", "伺服报警", 243),
                                              ("甲线", "其他", 441), ("乙线", "换线", 37)]]
    plan = {"intent": "compute", "group_by": ["机台"], "breakdown_by": "停机原因",
            "metrics": [{"func": "sum", "col": "停机分钟", "name": "停机时长"}]}
    answer = "甲线停机最长，合计 984 分钟。甲线的传送带和伺服报警合计 543 分钟，占本机总停机时间的 55.2%。"
    done, prompt = await run(monkeypatch, "哪台机停机时间最长？主要是什么原因？", rows, answer, plan)
    assert "传送带=300" in prompt and "伺服报警=243" in prompt
    assert done["answer"] == answer and not done["answer_corrected"]


@pytest.mark.parametrize("mixed", [True, False])
async def test_percentage_never_shares_scaled_weight_axis(monkeypatch, mixed):
    rows = [{"日期": "2024-11-05", "良品kg": 317273.3, "出成率": 0.9742},
            {"日期": "2024-11-06", "良品kg": 126010.3, "出成率": 0.9187}]
    query = "产量与出成率趋势" if mixed else "出成率趋势"
    done, _ = await run(monkeypatch, query, rows, "出成率最高为 97.42%。")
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
    done, _ = await run(monkeypatch, f"哪台机{asked}时间最长？", rows, "已核查机台记录。")
    if available:
        names = {series["name"] for chart in done["charts"] for series in chart["option"]["series"]}
        assert names == ({"停机时长"} if asked == "停机" else {"实际开机分钟"})
    else:
        assert done["charts"] == [] and "未出图" in done["answer"]


@pytest.mark.parametrize(("asked", "wanted"), [("良品", "良品kg"), ("报废", "废品kg"),
                                              ("计划产量", "计划产量kg"), ("实际产量", "实际产量kg")])
async def test_quality_and_plan_axes_do_not_use_the_opposite_measure(monkeypatch, asked, wanted):
    rows = [{"班组": "甲线", "废品kg": 2, "良品kg": 80, "计划产量kg": 100, "实际产量kg": 82},
            {"班组": "乙线", "废品kg": 5, "良品kg": 95, "计划产量kg": 125, "实际产量kg": 100}]
    done, _ = await run(monkeypatch, f"各组{asked}对比", rows, "已核查班组记录。")
    names = {s["name"] for chart in done["charts"] for s in chart["option"]["series"]}
    assert wanted in names
    assert not names.intersection({"良品kg": {"废品kg"}, "废品kg": {"良品kg"},
                                  "计划产量kg": {"实际产量kg"}, "实际产量kg": {"计划产量kg"}}[wanted])


async def test_explicit_plan_actual_comparison_keeps_both_axes_measures(monkeypatch):
    rows = [{"班组": "甲线", "计划产量kg": 100, "实际产量kg": 82},
            {"班组": "乙线", "计划产量kg": 125, "实际产量kg": 100}]
    done, _ = await run(monkeypatch, "按班组对比计划与实际差多少？", rows, "已核查班组记录。")
    names = {s["name"] for chart in done["charts"] for s in chart["option"]["series"]}
    assert names == {"计划产量kg", "实际产量kg"}


@pytest.mark.parametrize(("query", "rows", "answer"), [
    ("11月总产量多少公斤？一共几批？",
     [{"日期": "2024-11-05", "批次数": 42, "良品kg": 91010.1},
      {"日期": "2024-11-06", "批次数": 54, "良品kg": 226263.2}],
     "11月共 96 批，良品合计 317,273.3 kg。"),
    ("11月哪天出成率最低？当天废品多少公斤？请用一句话回答。",
     [{"日期": "2024-11-05", "出成率": 0.902, "废品kg": 1381},
      {"日期": "2024-11-06", "出成率": 0.973, "废品kg": 800}],
     "2024-11-05 的出成率最低，为 90.20%，当天废品 1,381 kg。"),
    ("这两天分别拌料几趟？",
     [{"日期": "2024-11-05", "品名": "猪肩肉", "拌料趟数": 3},
      {"日期": "2024-11-06", "品名": "鸡肉蔬菜", "拌料趟数": 5}],
     "11-05 猪肩肉 3 趟，11-06 鸡肉蔬菜 5 趟，合计 8 趟。"),
    ("11月哪天人数最多？",
     [{"日期": "2024-11-05", "人数": 52, "良品kg": 120},
      {"日期": "2024-11-06", "人数": 47, "良品kg": 150}],
     "2024-11-05 的人数最多，为 52 人。"),
], ids=["output-total", "lowest-yield", "two-day-count", "headcount"])
async def test_supported_business_answers_remain_intact(monkeypatch, query, rows, answer):
    done, _ = await run(monkeypatch, query, rows, answer)
    assert done["answer"] == answer and not done["answer_corrected"]


@pytest.mark.parametrize("factory", [True, False])
async def test_staff_and_duration_are_grounded(monkeypatch, factory):
    rows = [{"日期": "2024-11-05", "作业人数": 52, "实产kg": 20}] if factory else [
        {"日期": "2024-11-05", "客流量": 52, "试点天数": 14}]
    answer = "共 52 人。\n\n## 行动建议\n- 核查 10 月客流量变化，实施时长：**14 天试点**。"
    done, _ = await run(monkeypatch, "看人数并给出建议", rows, answer)
    assert "52 人" in done["answer"]
    if factory:
        assert done["answer_corrected"] and "14" not in done["answer"] and "客流量" not in done["answer"]
        assert "10 月作业人数" in done["answer"]
    else:
        assert done["answer"] == answer and not done["answer_corrected"]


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
        if surface == "chat-general-sse":
            prior = key_for_result(scope, surface, data, **{**kwargs, "prompt_version": "chat-general-sse-v1"})
            cache.values[prior.field] = ("previous", {"answer": old_answer, "success": True, "charts": []})
        return key_for_result(scope, surface, data, **kwargs)

    monkeypatch.setattr(chat, "result_key", seed_previous_version)

    async def request(sheet_id):
        _, done, prompts, _ = await ask(monkeypatch, query, tables, sheet_id=sheet_id,
                                      answer="温度范围 31–43.2℃，温度完全正常。")
        return done, prompts

    first, prompts = await request("71")
    assert first["cacheHit"] is False and first["answer_corrected"] and len(prompts) == 1
    assert old_answer not in first["answer"] and "阈值" in first["answer"]
    previous_factory = factory
    factory = "QA-SYNTHETIC-B"
    for sheet_id in ("71", "72"):
        fresh, prompts = await request(sheet_id)
        replay, hits = await request(sheet_id)
        assert fresh["cacheHit"] is False and len(prompts) == 1
        assert replay["cacheHit"] is True and hits == [] and replay["answer"] == fresh["answer"]
    factory = previous_factory
    replay, hits = await request("71")
    assert replay["cacheHit"] is True and hits == [] and replay["cacheToken"] == first["cacheToken"]


def test_non_stream_http_answer_and_insights_are_verified(monkeypatch):
    rows = [{"日期": "2024-11-05", "温度℃": 31}, {"日期": "2024-11-06", "温度℃": 43.2}]
    body = post_upload(monkeypatch, "温度有无异常？", rows, "温度范围 31–43.2℃，全部正常。", [{"text": "温度正常。"}])
    assert "31–43.2℃" in body["answer"] and "阈值" in body["answer"]
    assert "正常" not in body["answer"]
    assert body["insights"][0]["text"] == "温度正常。\n\n源表没有该指标的阈值，无法确认相关判定。"


def post_upload(monkeypatch, query, rows, answer, items=(), *, inline=False, auto=False,
                cacheable_generator=None):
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
    if cacheable_generator is None:
        monkeypatch.setattr(chat.InsightGenerator, "generate_insights", insights)
    else:
        monkeypatch.setattr(chat.InsightGenerator, "_generate_insights", cacheable_generator)
    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    source = {"data": rows, "allow_tenant_data_fallback": False} if inline else {} if auto else {"sheet_id": "71"}
    response = _client().post(ROUTE, headers=INTERNAL, json={"query": query, **source})
    assert response.status_code == 200
    body = response.json()
    assert body["success"] and body["answer"] == body["aiAnalysis"]
    return body


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("failure_point", ["general_analysis_grounding.reconcile_free_answer",
                                           "question_chart.guard_requested_chart_metrics"])
async def test_review_postprocessor_failure_returns_original(monkeypatch, caplog, stream, failure_point):
    def fail(*args, **kwargs):
        raise ValueError("review injected failure")

    monkeypatch.setattr(f"smartbi.services.{failure_point}", fail)
    rows = [{"温度℃": 43}]
    answer = "温度为 43℃，无异常。"
    result = (await run(monkeypatch, "温度是否正常？", rows, answer))[0] if stream else post_upload(
        monkeypatch, "温度是否正常？", rows, answer)
    assert result["answer"] == answer and "review injected failure" in caplog.text


@pytest.mark.parametrize("stream", [True, False])
async def test_review_duplicate_threshold_columns(monkeypatch, stream):
    import pandas as pd
    from smartbi.services import general_analysis_grounding as grounding

    original = grounding.reconcile_free_answer

    def duplicate(answer, frame, locale, **kwargs):
        return original(answer, pd.concat([frame, frame[["温度标准"]]], axis=1), locale, **kwargs)

    monkeypatch.setattr(grounding, "reconcile_free_answer", duplicate)
    rows = [{"温度℃": 43, "温度标准": "未知"}]
    answer = "最高 43℃，温度未超标。"
    result = (await run(monkeypatch, "温度是否正常？", rows, answer))[0] if stream else post_upload(
        monkeypatch, "温度是否正常？", rows, answer)
    assert "43℃" in result["answer"] and "未超标" not in result["answer"] and "阈值" in result["answer"]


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
@pytest.mark.parametrize(("answer", "expected"), [
    ("共有 5 趟。甲车间共 3 趟，占 60%。乙车间 2 趟，占 2/5。", "共有 5 趟。甲车间共 3 趟，占 60%。乙车间 2 趟，占 2/5。"),
    ("甲车间 3 趟，甲车间另有 99 趟。甲车间占总数 0.99。乙车间占总数 99/100。",
     "甲车间 3 趟，甲车间共 3 趟。甲车间占总数 0.60。乙车间占总数 2/5。"),
    ("| 车间 | 趟次 | 占比 |\n|---|---|---|\n| 甲 | 99 | 99% |\n- 乙：99", "| 甲 | 3 | 60% |\n- 乙：2"),
    ("丙车间 99 趟，占 99%。", "丙车间 99 趟，占 99%。"),
])
async def test_review_group_claim_formats(monkeypatch, stream, answer, expected):
    rows = [{"车间": group} for group in ("甲", "甲", "甲", "乙", "乙")]
    query = "各车间多少趟，各占总数多少？"
    result = (await run(monkeypatch, query, rows, answer))[0] if stream else post_upload(monkeypatch, query, rows, answer)
    if "99" in answer and "99" not in expected:
        assert expected in result["answer"] and "99" not in result["answer"] and "程序核对" in result["answer"]
    else:
        assert result["answer"] == expected


@pytest.mark.parametrize("field", ["yieldRate", "resa", "quota", "湿度（％）", "Humidity (％)", "passPct"])
async def test_review_multilingual_ratio_axis(monkeypatch, field):
    rows = [{"日期": "2024-11-05", "Weight kg": 300000, field: 0.97},
            {"日期": "2024-11-06", "Weight kg": 150000, field: 0.91}]
    done, _ = await run(monkeypatch, "数据概览", rows, "生产数据汇总。")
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
    assert done["answer"] == answer and not done["answer_corrected"]


@pytest.mark.parametrize(("locale", "query", "observation", "judgments", "note"), [
    ("zh-CN", "温湿度是否正常？", "温度最高 43℃。", "温度没有问题。湿度在可接受范围。", "无法确认相关判定"),
    ("en-US", "Is temperature normal?", "The temperature reached 43 °C.", "Temperature has no issues. Humidity is acceptable.", "cannot be confirmed"),
    ("it-IT", "La temperatura è nella norma?", "La temperatura raggiunge 43 °C.",
     "La temperatura non presenta problemi. L'umidità è accettabile.", "non può essere confermata"),
])
async def test_review_judgment_synonyms_and_unusable_thresholds(monkeypatch, locale, query, observation, judgments, note):
    from tests import test_weimei_retest_r4 as fixture

    monkeypatch.setattr(fixture._Request, "headers", {"Accept-Language": locale}, raising=False)
    rows = [{"温度℃": 43, "湿度%": 80, "温度标准": "未知", "湿度标准": ""}]
    done, _ = await run(monkeypatch, query, rows, f"{observation}\n{judgments}")
    assert done["answer"].startswith(f"{observation}\n{judgments}\n\n")
    assert note in done["answer"]


async def test_review_source_field_status_and_question_quotes_are_literal(monkeypatch):
    rows = [{"异常原因": "故障", "状态": "正常"}, {"异常原因": "复核", "状态": "达标"}]
    answer = "异常原因是故障。状态列取值为『正常』或『达标』。列『异常原因』有 2 条记录。问题引用了『异常』。"
    done, _ = await run(monkeypatch, "是否有『正常』状态？请列出『异常』原因。", rows, answer)
    assert done["answer"] == answer and not done["answer_corrected"]


async def test_r2_unrecognized_wording_remains_byte_identical(monkeypatch):
    done, _ = await run(monkeypatch, "温度有无异常？", [{"温度℃": 43}], "温度最高 43℃，波动不大。")
    assert done["answer"] == "温度最高 43℃，波动不大。" and not done["answer_corrected"]


async def test_review_query_range_keeps_source_based_judgment(monkeypatch):
    answer = "肉温超出3到5度的有 8 趟。甲班组的肉温超标 3 趟。"
    done, _ = await run(monkeypatch, "肉温有无超出3–5℃的？", [{"肉温超出3到5度趟次": 8}], answer)
    assert done["answer"] == answer and not done["answer_corrected"]


async def test_r2_quoted_verdict_is_protected_even_when_not_in_the_table(monkeypatch):
    done, _ = await run(monkeypatch, "温度是否正常？", [{"温度℃": 43}], "温度最高 43℃，温度为「正常」。")
    assert done["answer"] == "温度最高 43℃，温度为「正常」。" and not done["answer_corrected"]


async def test_review_user_temperature_range_does_not_license_humidity_judgment(monkeypatch):
    done, _ = await run(monkeypatch, "温度有无超出3–5℃，湿度是否正常？", [{"温度℃": 7, "湿度%": 80}],
                        "温度为7℃，已超标。湿度为80%，正常。")
    assert done["answer"].startswith("温度为7℃，已超标。湿度为80%。") and "范围与极值" in done["answer"]


@pytest.mark.parametrize("has_claim", [False, True])
async def test_review_group_aggregation_runs_only_once_if_needed(monkeypatch, has_claim):
    from smartbi.services import general_analysis_grounding as service

    calls = []
    original = service._row_counts

    def record(series):
        calls.append(len(series))
        return original(series)

    monkeypatch.setattr(service, "_row_counts", record)
    rows = [{"车间": key} for key in ("甲", "乙") for _ in range(25000)]
    answer = "甲车间共 9 趟，占 99%。乙车间共 1 趟，占 1%。" if has_claim else "源表有 50,000 条记录。"
    done, _ = await run(monkeypatch, "各车间各有多少趟？", rows, answer)
    assert calls == ([50000] if has_claim else [])
    if has_claim:
        assert done["answer"].startswith("甲车间共 25000 趟，占 50%。乙车间共 25000 趟，占 50%。")
    else:
        assert done["answer"] == answer


async def test_review_standalone_advice_keeps_complete_text_and_markdown(monkeypatch):
    answer = "## 建议\n\n- 建议立即复核，**实施时间为 14 天试点**。\n- **下周**汇总数据。"
    done, _ = await run(monkeypatch, "请给建议", [{"生产人数": 52}], answer)
    assert done["answer"] == "## 建议\n\n- 建议按实际安排复核。\n- 按实际安排汇总数据。"


@pytest.mark.parametrize(("text", "query"), [
    ("缺陷类别为异常。", "请列出压片线的缺陷类别。"),
    ("建议复核**温度异常**原因并检查传感器。", "温度是否正常？"),
    ("## 改进\n\n温度异常。", "温度是否正常？"),
    ("温度最高 43℃，缺陷类别为异常。", "温度是否正常？"),
    ("温度最高 43℃，按返工口径判断为异常。", "温度是否正常？"),
    ("温度最高 43℃，结论是「正常」。", "温度是否正常？"),
])
async def test_r2_protected_context_keeps_verdict_verbatim(monkeypatch, text, query):
    rows = [{"温度℃": 43, "缺陷类别": "异常", "质检流向": "返工"}]
    done, _ = await run(monkeypatch, query, rows, text)
    assert done["answer"] == text and not done["answer_corrected"]


@pytest.mark.parametrize("threshold", ["待定", "暂无", "见质检备注", "—", "", "TBD", "N/A", "未知"])
async def test_r2_nonnumeric_threshold_does_not_authorize_verdict(monkeypatch, threshold):
    answer = "温度最高 43℃，温度未超标。"
    done, _ = await run(monkeypatch, "温度须复核吗？", [{"温度℃": 43, "温度标准": threshold}], answer)
    assert done["answer"].startswith("温度最高 43℃。") and "阈值" in done["answer"]


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("query", ["对比各车间的良品件数。", "各车间分别有多少条？"])
async def test_r2_correct_numeric_sums_survive_row_count_audit(monkeypatch, stream, query):
    rows = [{"车间": group, "良品件数": quantity} for group, quantity in
            [("甲", 100), ("甲", 100), ("甲", 100), ("乙", 100), ("乙", 100)]]
    unit = "件" if "良品" in query else "条"
    answer = f"甲车间良品共 300 {unit}，占 60%。乙车间良品共 200 {unit}，占 40%。"
    result = (await run(monkeypatch, query, rows, answer))[0] if stream else post_upload(monkeypatch, query, rows, answer)
    assert result["answer"] == answer


@pytest.mark.parametrize("stream", [True, False])
async def test_r2_numeric_share_is_preserved_even_when_row_share_differs(monkeypatch, stream):
    rows = [{"车间": group, "退货条数": quantity} for group, quantity in
            [("甲", 100), ("甲", 100), ("甲", 100), ("乙", 350), ("乙", 350)]]
    answer = "甲车间 300 条，占 30%。乙车间 700 条，占 70%。"
    query = "各车间各有多少条，占总数多少？"
    result = (await run(monkeypatch, query, rows, answer))[0] if stream else post_upload(monkeypatch, query, rows, answer)
    assert result["answer"] == answer


async def test_r2_explicit_non_count_units_in_list_and_table_are_left_alone(monkeypatch):
    rows = [{"车间": g, "良品件数": 100} for g in ("甲", "甲", "甲", "乙", "乙")]
    answer = "| 车间 | 数量（件） | 占比 |\n|---|---|---|\n| 甲 | 999 | 99% |\n\n- 乙：999 件，99%"
    done, _ = await run(monkeypatch, "各车间各有多少条？", rows, answer)
    assert done["answer"] == answer and not done["answer_corrected"]


@pytest.mark.parametrize("stream", [True, False])
async def test_r2_generated_question_chart_guard_failure_returns_answer(monkeypatch, caplog, stream):
    import httpx
    from smartbi.api import chat
    from smartbi.services import question_chart
    from tests.test_chat_general_analysis_no_capture import INTERNAL, ROUTE, _client
    from tests.test_weimei_retest_r4 import _parse_sse

    chart = {"question_chart": {"measure": "停机分钟"}, "option": {"series": [{"name": "停机分钟"}]}}
    seen = []
    later_guards = []

    def fail(_query, charts):
        assert chart in charts
        seen.append(charts)
        raise ValueError("generated question chart guard failed")

    async def build_upload(*args):
        return chart

    def later_guard(*args):
        later_guards.append(True)
        return "must not replace the fallback answer"

    monkeypatch.setattr(question_chart, "build_question_chart", lambda *args: chart)
    monkeypatch.setattr(question_chart, "build_question_chart_for_upload", build_upload)
    monkeypatch.setattr(question_chart, "guard_requested_chart_metrics", fail)
    monkeypatch.setattr(chat, "detect_numeric_hallucination", later_guard)
    rows = [{"温度℃": 43}]
    query, answer = "温度是否正常？", "温度为 43℃，无异常。"
    if stream:
        from tests import test_weimei_retest_r4 as fixture

        async def via_asgi(request, _):
            from fastapi.responses import StreamingResponse

            async with httpx.AsyncClient(transport=httpx.ASGITransport(app=_client().app),
                                         base_url="http://offline.test") as client:
                response = await client.post(ROUTE + "-stream", headers=INTERNAL, json=request.model_dump())
            assert response.status_code == 200
            events = _parse_sse(response.text)
            assert [kind for kind, _ in events].count("done") == 1 and not any(kind == "error" for kind, _ in events)

            async def body():
                yield response.text

            return StreamingResponse(body())

        monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL["X-Internal-Secret"])
        # Replace the test adapter's route call, not the ASGI router's registered endpoint.
        monkeypatch.setattr(fixture.chat_mod, "general_analysis_stream", via_asgi)
        result = (await run(monkeypatch, query, rows, answer))[0]
    else:
        result = post_upload(monkeypatch, query, rows, answer)
    assert len(seen) == 1 and result["answer"] == answer and result["charts"] == []
    assert later_guards == []
    assert "generated question chart guard failed" in caplog.text


def test_r2_http_cached_narrative_still_goes_through_postprocessing(monkeypatch):
    from common import smartbi_analysis_cache as storage
    from smartbi.services import general_analysis_grounding
    from tests.analysis_cache_fixtures import MemoryCache

    cache = MemoryCache()
    monkeypatch.setattr(storage, "get_cache", lambda: cache)
    generated, observed = [], []
    answer = "温度为 43℃，无异常。"

    async def generate(*args, **kwargs):
        generated.append(True)
        return {"summary": answer, "insights": [{"source": "llm"}]}

    original = general_analysis_grounding.reconcile_free_answer

    def observe(text, *args, **kwargs):
        observed.append(text)
        return original(text, *args, **kwargs)

    monkeypatch.setattr(general_analysis_grounding, "reconcile_free_answer", observe)
    query, rows = "温度是否正常？", [{"温度℃": 43}]
    first = post_upload(monkeypatch, query, rows, answer, cacheable_generator=generate)
    second = post_upload(monkeypatch, query, rows, answer, cacheable_generator=generate)
    assert [first["cacheHit"], second["cacheHit"]] == [False, True] and len(generated) == 1
    assert observed == [answer, answer] and first["answer"] == second["answer"]
    assert "无异常" not in second["answer"] and "阈值" in second["answer"]


@pytest.mark.parametrize("stream", [True, False])
async def test_r2_auto_selected_owned_upload_still_uses_grounding(monkeypatch, stream):
    from smartbi.services.upload_auto_select import UploadCandidate

    query, answer = "温度是否正常？", "温度为 43℃，无异常。"
    rows = [{"温度℃": 43}]
    if stream:
        candidate = UploadCandidate(71, "温度", "温度.xlsx", 1, ["温度℃"])
        _, result, prompts, _ = await ask(monkeypatch, query, {71: (rows, fields(rows))},
                                         answer=answer, candidates=[candidate])
        assert len(prompts) == 1
    else:
        result = post_upload(monkeypatch, query, rows, answer, auto=True)
    assert "43℃" in result["answer"] and "阈值" in result["answer"] and "无异常" not in result["answer"]


async def test_r2_removed_deadline_section_does_not_leave_its_heading(monkeypatch):
    answer = "## 实施时间\n- **实施时长：14 天试点**。\n\n## 行动建议\n- 整理班组异常登记。"
    done, _ = await run(monkeypatch, "请给建议", [{"生产人数": 52}], answer)
    assert done["answer"] == "## 行动建议\n- 整理班组异常登记。"


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize("heading", ["**建议**", "**行动建议**", "**Recommendations**", "**Raccomandazioni**", "建议："])
async def test_r3_advice_heading_protects_verdict_only_until_next_title(monkeypatch, stream, heading):
    query = "冷库设定温度是否正常？"
    rows = [{"冷库设定温度℃": 9}]
    advice = f"{heading}\n- 下次复核冷库设定温度 9℃，正常。\n- 下周整理记录。"
    answer = f"{advice}\n\n**测量结果**\n冷库设定温度为 9℃，正常。"
    result = (await run(monkeypatch, query, rows, answer))[0] if stream else post_upload(monkeypatch, query, rows, answer)
    assert result["answer"] == (
        advice.replace("下周", "按实际安排")
        + "\n\n**测量结果**\n冷库设定温度为 9℃。\n\n源表没有该指标的阈值，以上只描述范围与极值。"
    )


@pytest.mark.parametrize("stream", [True, False])
@pytest.mark.parametrize(("query", "rows", "answer"), [
    pytest.param(
        "概述处理进度",
        [{"车间": "南", "处理状态": "已完成"}] * 12 + [{"车间": "北", "处理状态": "待处理"}] * 20,
        "共有 12 条已完成记录。北车间共有 20 条待处理记录。",
        id="different-status",
    ),
    pytest.param(
        "比较两年的记录",
        [{"车间": "南", "年份": "2025", "状态": "完成"}] * 12
        + [{"车间": "北", "年份": "2026", "状态": "完成"}] * 20,
        "共有 12 条 2025 年完成记录。北车间共有 20 条 2026 年完成记录。",
        id="different-year",
    ),
    pytest.param(
        "按车间汇总本月记录",
        [{"车间": "北", "件数": 16}, {"车间": "南", "件数": 38}],
        "共有 12 条记录。\n| 车间 | 记录数 | 占比 |\n| --- | --- | --- |\n| 北 | 30 | 90% |\n| 南 | 8 | 66.7% |",
        id="record-count-table",
    ),
])
async def test_r4_group_claim_preserved_without_matching_source_scope(monkeypatch, stream, query, rows, answer):
    result = (await run(monkeypatch, query, rows, answer))[0] if stream else post_upload(monkeypatch, query, rows, answer)
    assert result["answer"] == answer
