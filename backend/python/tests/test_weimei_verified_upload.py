"""Ensure uploaded-table findings use the full source and reach the customer SSE route."""

from datetime import date, timedelta
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r3b import FILM_FIELDS, FILM_PLAN, FILM_Q, film_rows
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401


@pytest.fixture(autouse=True)
def no_remote_templates(monkeypatch, analysis_cache):
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))


async def test_daily_minimum_and_companion_come_from_same_full_source_row(monkeypatch):
    rows = [{"日期": f"2026-10-{day:02}", "出成率(良品/投入)": rate, "废品kg": waste}
            for day, rate, waste in [(1, .991, 15), (7, .902, 1381), (9, .961, 3)]]
    events, done, prompts, planner_calls = await ask(
        monkeypatch, "10月哪天出成率最低？当天废品多少公斤？", {5319: (rows, fields(rows))},
        sheet_id="5319", answer="10-01 废品 15 kg。", complete=False,
    )
    assert not prompts and not planner_calls
    assert not done.get("incomplete") and done["source"] == "row_level_text"
    assert "2026-10-07" in done["answer"] and "90.20%" in done["answer"] and "1,381" in done["answer"]
    assert not any("10-01" in payload for kind, payload in events if kind == "chunk")


async def test_incomplete_upload_narrative_never_reaches_chunk_or_answer(monkeypatch):
    rows = [{"日期": "2026-10-01", "良品kg": 570}]
    events, done, prompts, _ = await ask(
        monkeypatch, "良品重量的变化原因是什么？", {5319: (rows, fields(rows))}, sheet_id="5319",
        answer="根据样本猜测共 999999 kg。", complete=False,
    )
    assert len(prompts) == 1 and done["incomplete"] and "未能生成完整答复" in done["answer"]
    assert "999999" not in done["answer"]
    assert all("999999" not in payload for kind, payload in events if kind == "chunk")


async def test_batch_summary_uses_iso_week_totals_and_weighted_rates(monkeypatch):
    rows = [{"日期": date, "批次数": batches, "良品kg": good, "废品kg": waste, "次品kg": 0,
             "出成率(良品/(良品+废品+次品))": good / (good + waste)}
            for date, batches, good, waste in [("2026-10-04", 5, 190, 10), ("2026-10-05", 7, 900, 100),
                                               ("2026-10-06", 8, 0, 50), ("2026-11-02", 99, 900, 0)]]
    _, done, prompts, planner_calls = await ask(
        monkeypatch, "10月一共生产了多少批？总产量多少？", {5319: (rows, fields(rows))}, sheet_id="5319",
        answer="周均 6.67 批，最高单周 8 批。",
    )
    assert not prompts and not planner_calls
    assert "20 批" in done["answer"] and "1,090 kg" in done["answer"]
    assert "ISO 周平均 10 批" in done["answer"] and "最高单周 15 批（2026-W41）" in done["answer"]
    assert "87.20%" in done["answer"] and "跨月周可能不完整" in done["answer"]


async def test_batch_summary_respects_total_output_and_input_based_rate(monkeypatch):
    rows = [{"日期": "2026-10-05", "批次数": 4, "总产量kg": 95, "良品kg": 90,
             "废品kg": 5, "次品kg": 0, "投入kg": 100, "出成率(良品/投入)": 0.9}]
    _, done, prompts, _ = await ask(
        monkeypatch, "10月共生产多少批？总产量多少？",
        {5319: (rows, fields(rows))}, sheet_id="5319",
    )
    assert not prompts and "总产量合计 95 kg" in done["answer"] and "90.00%" in done["answer"]


@pytest.mark.parametrize("wording", ["近一半", "大约一半", "超过一半", "近五成"])
async def test_group_share_is_computed_from_group_52_and_total_133(monkeypatch, wording):
    _, done, prompts, _ = await ask(
        monkeypatch, FILM_Q, {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321", plans=[FILM_PLAN],
        answer=f"FIL20-C 用量位居榜首，为 52 卷。鉴于 FIL20-C 用量占全月 133 卷中的{wording}，建议关注库存。",
    )
    assert prompts and "卷中的39.1%" in done["answer"] and wording not in done["answer"]
    assert "52 卷" in done["answer"] and "133 卷" in done["answer"]


async def test_share_requires_the_executed_group_and_whole_table_denominator(monkeypatch):
    _, done, _, _ = await ask(
        monkeypatch, FILM_Q, {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321", plans=[FILM_PLAN],
        answer="FIL20-C 用量为 52 卷，占全月 133 卷的不超过一半。"
               "FIL20-C 占 FIL 系列的近一半。FIL20-C 占近半年总用量的 39.1%。",
    )
    assert "占全月 133 卷的39.1%" in done["answer"]
    assert "占 FIL 系列的近一半" in done["answer"] and "近半年总用量" in done["answer"]


async def test_unseparated_judgments_get_an_unconfirmed_notice(monkeypatch):
    rows = [{"日期": "2026-10-01", "平均醒发分钟": 53.35, "温度℃": 43.2, "湿度%": 99}]
    answer = ("醒发平均 53.35 分钟；温湿度存在显著异常，温度最高 43.2℃，湿度最高 99%。"
              "表明部分批次严重偏离标准区间。\n醒发平均仍为 53.35 分钟，建议温度控制在 35～40℃。"
              "\n湿度超过 90% 的有 1 天。\n\n## 行动建议\n- 筛查温度 <35℃ 或 >40℃、湿度 <60% 或 >90%，核对日期。")
    events, done, _, _ = await ask(
        monkeypatch, "10月醒发平均多少分钟？温湿度有无异常？", {5336: (rows, fields(rows))}, sheet_id="5336",
        answer=answer,
    )
    assert done["answer"] == answer + "\n\n源表没有该指标的阈值，无法确认相关判定。"
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


async def test_mixed_verdict_gets_a_notice_for_an_uncovered_metric(monkeypatch):
    rows = [{"日期": "2026-10-03", "醒发分钟": 53.35, "醒发分钟标准": 60, "温度℃": 43.2}]
    answer = ("醒发分钟符合标准，温度没有问题。源表缺少温度阈值，建议温度控制在 35 到 40℃。"
              "温度常规区间为 35℃～40℃。\n## 行动建议\n- 温度严重异常，筛查温度 >=40℃。")
    _, done, _, _ = await ask(
        monkeypatch, "请说明醒发时长和温度表现", {5336: (rows, fields(rows))}, sheet_id="5336",
        answer=answer,
    )
    assert done["answer"] == answer + "\n\n源表没有该指标的阈值，无法确认相关判定。"


@pytest.mark.parametrize("query,answer,expected", [
    ("醒发表温湿度情况如何？", "筛查发现湿度超过 90% 的有 1 天。建议湿度控制在 85% 以下。",
     "筛查发现湿度超过 90% 的有 1 天。建议湿度控制在 85% 以下。"),
    ("温度是否正常，上限 40℃？湿度是否正常？",
     "温度超过 40℃ 的有 1 天，建议控制在不超过 40℃。湿度最高 99%，属于异常。",
     "温度超过 40℃ 的有 1 天，建议控制在不超过 40℃。湿度最高 99%。\n\n源表没有该指标的阈值，以上只描述范围与极值。"),
    ("温度是否正常？", "温度最高 43.2℃ 属于异常。",
     "温度最高 43.2℃ 属于异常。\n\n源表没有该指标的阈值，无法确认相关判定。"),
    ("良品重量是否正常？", "良品重量最高 52 kg 属于异常。",
     "良品重量最高 52 kg 属于异常。\n\n源表没有该指标的阈值，无法确认相关判定。"),
], ids=["observed-count", "user-limit", "measured-maximum", "measured-weight"])
async def test_post_keeps_measurements_and_checks_verdicts(monkeypatch, query, answer, expected):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99, "良品kg": 52},
            {"日期": "2026-10-02", "温度℃": 32, "湿度%": 65, "良品kg": 45}]
    events, done, prompts, _ = await ask(monkeypatch, query, {91: (rows, fields(rows))}, sheet_id="91",
                                         answer=answer, post=True)
    assert len(prompts) == 1 and not done.get("incomplete")
    assert done["answer"] == expected
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


@pytest.mark.parametrize("locale,answer", [
    ("zh-CN", "FIL20-C 占全月用量的比例没有超过一半。全月一共用了 133 卷。"),
    ("zh-CN", "FIL20-C 占全月用量的比例并未超过一半。全月一共用了 133 卷。"),
    ("zh-CN", "FIL20-C 占全月用量的 39.1% 且其中过半在上旬使用。全月一共用了 133 卷。"),
    ("en-US", "The share of the total for FIL20-C is not exceeding half. In total 133 rolls."),
])
async def test_post_share_does_not_turn_other_claims_into_numbers(monkeypatch, locale, answer):
    _, done, prompts, _ = await ask(
        monkeypatch, FILM_Q, {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321", plans=[FILM_PLAN],
        answer=answer, post=True, locale=locale,
    )
    assert prompts and not done.get("incomplete") and done["answer"] == answer


@pytest.mark.parametrize("locale,claim,exact,total", [
    ("en-US", "FIL20-C accounts for nearly half of the total.",
     "FIL20-C accounts for 39.1% of the total.", "In total 133 rolls."),
    ("it-IT", "FIL20-C rappresenta quasi la metà del totale.",
     "FIL20-C rappresenta 39,1% del totale.", "Il totale è di 133 rotoli."),
    ("zh-CN", "全月用量中 FIL20-C 占近一半。",
     "全月用量中 FIL20-C 占39.1%。", "全月一共用了 133 卷。"),
    ("zh-CN", "FIL20-C 占近一半总用量。",
     "FIL20-C 占总用量的39.1%。", "全月一共用了 133 卷。"),
    ("zh-CN", "鉴于 **FIL20-C** 用量占全月 **133** 卷中的近一半，建议关注库存。",
     "鉴于 **FIL20-C** 用量占全月 **133** 卷中的39.1%，建议关注库存。", "全月一共用了 133 卷。"),
])
async def test_r3_share_verifies_natural_whole_source_word_order(monkeypatch, locale, claim, exact, total):
    _, done, prompts, _ = await ask(
        monkeypatch, FILM_Q, {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321", plans=[FILM_PLAN],
        answer=f"{claim} {total}", post=True, locale=locale,
    )
    assert prompts and not done.get("incomplete")
    assert exact in done["answer"] and claim not in done["answer"]


@pytest.mark.parametrize("scope", [
    "FIL 类总用量的", "某供应商总用量的", "上旬总用量的", "全月 120 卷的", "全月 133 箱的",
])
async def test_r3_share_preserves_a_different_or_wrong_denominator(monkeypatch, scope):
    answer = f"FIL20-C 占{scope}近一半。全月一共用了 133 卷。"
    _, done, prompts, _ = await ask(
        monkeypatch, FILM_Q, {5321: (film_rows(), FILM_FIELDS)}, sheet_id="5321", plans=[FILM_PLAN],
        answer=answer, post=True,
    )
    assert prompts and not done.get("incomplete") and done["answer"] == answer


@pytest.mark.parametrize("locale,observed,claim,note", [
    ("zh-CN", "温度最高 43.2℃。", "建议温度控制在 40℃ 左右。", ""),
    ("zh-CN", "温度最高 43.2℃。", "温度应在 38℃。", ""),
    ("en-US", "The temperature reached 43.2 °C.", "The temperature must be 4 °C.", ""),
    ("it-IT", "La temperatura raggiunge 43,2 °C.", "La temperatura deve essere 4 °C.", ""),
    ("zh-CN", "温度最高 43.2℃。", "温度偏离工艺区间。", ""),
    ("zh-CN", "温度最高 43.2℃。", "温度超出工艺范围。", ""),
    ("zh-CN", "温度最高 43.2℃。", "若温度异常，立即停机检查。", "源表没有该指标的阈值，无法确认相关判定。"),
    ("zh-CN", "温度最高 43.2℃。", "如果温度超过 40℃，立即停机检查。", ""),
    ("en-US", "The temperature reached 43.2 °C.", "If the temperature is abnormal, stop production.",
     "The source has no threshold for this metric. The assessment cannot be confirmed."),
    ("it-IT", "La temperatura raggiunge 43,2 °C.", "Se la temperatura è anomala, fermare la produzione.",
     "La fonte non indica soglie per questa metrica. La valutazione non può essere confermata."),
])
async def test_standalone_threshold_text_and_actions_use_main_notice(monkeypatch, locale, observed, claim, note):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2}, {"日期": "2026-10-02", "温度℃": 31}]
    answer = f"{observed}\n{claim}"
    _, done, prompts, _ = await ask(
        monkeypatch, "温度情况如何？", {91: (rows, fields(rows))}, sheet_id="91",
        answer=answer, post=True, locale=locale,
    )
    assert prompts and not done.get("incomplete")
    assert done["answer"] == (f"{answer}\n\n{note}" if note else answer)


async def test_r3_observed_range_survives_without_a_user_or_source_limit(monkeypatch):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2}, {"日期": "2026-10-02", "温度℃": 31}]
    answer = "本月温度保持在 31℃～43.2℃。"
    _, done, prompts, _ = await ask(
        monkeypatch, "温度情况如何？", {91: (rows, fields(rows))}, sheet_id="91", answer=answer, post=True,
    )
    assert prompts and not done.get("incomplete") and done["answer"] == answer


async def test_post_streams_verified_sentences_before_model_finishes(monkeypatch):
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99}]
    streamed = []
    observed_while_model_running = []

    async def fragments():
        yield "温度最高 43."
        yield "2℃，属于异常。湿度"
        observed_while_model_running.extend(streamed)
        yield "最高 99%。建议复核记录。"

    def collect(event):
        if event[0] == "chunk":
            streamed.append(event[1])

    _, done, prompts, _ = await ask(
        monkeypatch, "温度湿度是否正常？", {91: (rows, fields(rows))}, sheet_id="91",
        answer=fragments(), post=True, observe_event=collect,
    )
    assert len(prompts) == 1
    assert observed_while_model_running == ["温度最高 43.2℃。"]
    assert len(streamed) >= 2 and "".join(streamed) == done["answer"]
    assert "异常" not in done["answer"] and "湿度最高 99%" in done["answer"]


async def test_upload_soft_timeout_ends_with_notice_and_without_cache_fallback(monkeypatch, caplog):
    from smartbi.api import chat
    from smartbi.services.llm_answer_cache import LlmAnswerCache

    now = 1000
    monkeypatch.setattr(chat, "time", SimpleNamespace(time=lambda: now, perf_counter=lambda: now))
    lookup = AsyncMock(side_effect=[None, {"answer_text": "旧缓存中的估算为 999。"}])
    monkeypatch.setattr(LlmAnswerCache, "get", lookup)
    rows = [{"日期": "2026-10-01", "温度℃": 43.2, "湿度%": 99}]

    async def fragments():
        nonlocal now
        yield "实测温度最高 43.2℃。后续"
        now += 26
        yield "估算为 999。"

    events, done, prompts, _ = await ask(
        monkeypatch, "温度湿度是否正常？", {91: (rows, fields(rows))}, sheet_id="91", answer=fragments(),
    )
    assert len(prompts) == 1 and done["incomplete"]
    assert "未能生成完整答复" in done["answer"] and "999" not in done["answer"]
    assert "LLM soft deadline reached (26.0s)" in caplog.text
    lookup.assert_awaited_once()
    assert not done.get("cacheHit")
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


async def test_daily_rank_plot_uses_scoped_rows_beyond_the_sample(monkeypatch):
    dates = [date(2026, 8, 1) + timedelta(days=offset) for offset in range(61)]
    rows = [{"日期": day.isoformat(), "出成率(良品/投入)": .82 if day == dates[-1] else .95,
             "废品kg": 18 if day == dates[-1] else 5} for day in dates]
    _, done, prompts, _ = await ask(
        monkeypatch, "9月哪天出成率最低？当天废品多少公斤？", {91: (rows, fields(rows))}, sheet_id="91", post=True,
    )
    assert not prompts and "2026-09-30" in done["answer"] and "82.00%" in done["answer"]
    chart, = done["charts"]
    assert chart["option"]["xAxis"]["data"] == [day.isoformat() for day in dates[31:]]
    assert {series["name"]: series["data"][-1] for series in chart["option"]["series"]} == {
        "出成率(良品/投入)": 82, "废品kg": 18,
    }


@pytest.mark.parametrize("rate_on_workday,expected", [(0.8, "80.00%"), (0.0, "0.00%")])
async def test_daily_yield_rank_excludes_shutdown_but_keeps_real_zero_yield(monkeypatch, rate_on_workday, expected):
    rows = [
        {"日期": "2026-10-01", "批次数": 0, "出成率(良品/投入)": 0, "投入kg": 0, "良品kg": 0, "废品kg": 0},
        {"日期": "2026-10-02", "批次数": 1, "出成率(良品/投入)": rate_on_workday,
         "投入kg": 100, "良品kg": 100 * rate_on_workday, "废品kg": 100 * (1 - rate_on_workday)},
    ]
    _, done, prompts, _ = await ask(
        monkeypatch, "10月哪天出成率最低？当天废品多少公斤？", {91: (rows, fields(rows))}, sheet_id="91", post=True,
    )
    assert not prompts and "2026-10-02" in done["answer"] and expected in done["answer"]
    assert "2026-10-01" not in done["answer"]
