"""J3 offline contracts. Only the external model boundary is scripted."""
import asyncio
import json

import pandas as pd
import pytest

from smartbi.services import row_level_qa as qa
from smartbi.services.insights import data_summarizer as ds, prompt_builder as pb
from smartbi.services.upload_auto_select import UploadCandidate, decide_upload
from tests.test_weimei_ask_1212 import (
    BOTH, COUNT, IT, Matcher, PROD_ACT, REPORT, WRITE, ZH, _do_match, _isolate, _models, _row,
)


def test_insight_facts_and_shared_axis():
    frame = pd.DataFrame({"日期": ["2026-10-01", "2026-11-01"], "收入": [7, 9], "费用": [2, 4]})
    user = pb.build_tiered_prompt(tier="small", scenario="financial", benchmark_text="",
        query_block="限定问题", data_summary=ds.prepare_data_summary(frame), financial_metrics="财务口径",
        production_metrics="生产口径", stat_digest="统计摘要", metrics_summary="附加指标",
        excel_context="工作表", kb_context="行业依据")
    for fact in ["限定问题", "财务口径", "生产口径", "统计摘要", "附加指标", "工作表", "行业依据",
                 "2026-10-01 至 2026-11-01", "不是其中某一个月", "最大值 9.00 在 2026-11-01",
                 "最小值 2.00 在 2026-10-01", "总计=16.00", "均值=8.00", "样本数据"]:
        assert fact in user
    assert user.index("限定问题") < user.index("数据概览")
    assert "按月合计（月份顺序 2026-10、2026-11，每月有效行数 1、1）" in user
    assert "收入: 7.00 | 9.00" in user and "费用: 2.00 | 4.00" in user
    assert "2026-10=7.00" not in user


def test_missing_month_is_not_zero():
    frame = pd.DataFrame({"日期": ["2026-10-01", "2026-11-01"], "收入": [7, None]})
    user = pb.build_tiered_prompt(tier="small", scenario="sales", benchmark_text="", query_block="",
        data_summary=ds.prepare_data_summary(frame), financial_metrics="", production_metrics="",
        stat_digest="", metrics_summary="", excel_context="", kb_context="")
    assert "2026-11=缺失(0行)" in user


WINDOW = {"col": "日期", "start": "2026-10-01", "end": "2026-10-31"}


@pytest.mark.parametrize("question,metric,agg,value", [
    ("只看2026年10月，产量平均到每天是多少？", "产量", "mean_day_total", 8),
    ("2026年10月每天的良品数先合计，哪天最高？", "良品数", "max_day_total", 9),
    ("十月份合计成本是多少元？", "成本(元)", "sum", 11),
    ("数一下十月有几条销售明细。", "日期", "count_rows", 3),
])
def test_bound_calendar(question, metric, agg, value):
    df = pd.DataFrame({"日期": ["2026-10-01", "2026-10-01", "2026-10-02", "2026-11-01"],
                       "产量": [4, 5, 7, 90], "良品数": [4, 5, 7, 90], "成本(元)": [4, None, 7, 90]})
    daily = agg.endswith("_day_total")
    prompts = []

    async def model(prompt, system):
        prompts.append(prompt)
        return json.dumps({"intent": "compute", "publish": "exact", "operation": {
            "kind": "calendar", "col": metric, "window": WINDOW, "aggregate": agg}})

    result = asyncio.run(qa.answer_row_level(question, df, list(df), model,
                         daily_locale="zh-CN" if daily else None, bind_answer=True))
    assert result.facts and float(result.facts[0].value) == value
    if daily:
        assert "连接词" in prompts[0] and "必须用 daily" not in prompts[0]
    else:
        assert "count_rows" in prompts[0] and "明细行" in prompts[0]


def test_no_scope_loss_on_retry():
    df = pd.DataFrame({"日期": ["2026-10-01", "2026-10-02"], "产品": ["甲", "乙"], "产量": [4, 7]})
    plans = iter([[{"col": "产品", "op": "==", "value": "夜班"}], []])

    async def model(prompt, system):
        return json.dumps({"intent": "compute", "publish": "exact", "operation": {
            "kind": "calendar", "col": "产量", "window": WINDOW, "filters": next(plans),
            "aggregate": "mean_day_total"}})

    result = asyncio.run(qa.answer_row_level("十月夜班日均产量", df, list(df), model,
                                           daily_locale="zh-CN", bind_answer=True))
    assert not result.facts and not result.answer


def test_select_detail_schema(monkeypatch):
    from common import llm_router
    messages = []

    async def model(context, choices, **kwargs):
        messages.append(context)
        return {key: float(key == "table_2") for key, _ in choices}

    monkeypatch.setattr(llm_router, "call_decision_choice", model)
    tables = [UploadCandidate(1, field_names=["月份", "订单数"]),
              UploadCandidate(2, field_names=["日期", "产品", "成本(元)"])]
    assert asyncio.run(decide_upload("数一下十月有几条销售明细", tables)).candidate == tables[1]
    assert "明细行" in messages[-1][0]["content"]


@pytest.mark.usefixtures("aliyun_enabled_offline")
@pytest.mark.parametrize("question,language,codes,clarify", [
    (ZH, "zh-CN", (REPORT, COUNT), False),
    (IT, "it-IT", (REPORT, COUNT), False),
    ("10月销售额和订单数分别是多少", "zh-CN", ("REPORT_SALES_MARGIN_SUMMARY", "ORDER_LIST"), True),
    ("2026年11月1日至30日线上渠道毛利", "zh-CN", ("REPORT_SALES_MARGIN_SUMMARY", "SKU_GROSS_MARGIN"), True),
    ("2026年11月1日至30日线上渠道某客户毛利", "zh-CN", ("REPORT_SALES_MARGIN_SUMMARY", "SKU_GROSS_MARGIN"), True),
])
def test_coverage_audit(monkeypatch, _isolate, question, language, codes, clarify):
    # Simulate a must-clarify signal independently of what the query text says.
    rows = [_row(i, c, c, c) for i, c in enumerate(codes)]
    from ai.matcher.decision import CLARIFY_KEY, NONE_KEY
    dist = {NONE_KEY: .46, CLARIFY_KEY: .2, codes[0]: .31, codes[1]: .03}
    _models(monkeypatch, _isolate, intent=dist, read_set={BOTH: 1.0})
    act = {"NEW_TASK": .4, "NEED_CLARIFY": .6} if clarify else PROD_ACT
    from ai.legacy_exit_metrics import start_decision_trace
    trace = start_decision_trace()
    res = _do_match(Matcher(act=act, qwen_intent={}), question, language=language,
                    rows=rows, monkeypatch=monkeypatch)
    audit = trace["readCoverage"]
    attempt = trace["decisionAttempts"][-1]
    assert set(attempt["candidateCodes"]) == set(codes)
    assert attempt["probabilities"][NONE_KEY] == pytest.approx(.46)
    assert attempt["readCoverage"] == audit
    assert audit["reason"] == ("clarify_signal" if clarify else "complete_set")
    assert not _isolate["read_set_calls"] if clarify else res.isMultiIntent
    assert set(audit["selected"]) == (set() if clarify else set(codes))


@pytest.mark.parametrize("query,lang,report,count,write,pick,expected_calls", [
    pytest.param(ZH, "zh-CN", .47, .31, .0, BOTH, 1, id="1a"),
    pytest.param(IT, "it-IT", .27, .60, .0, BOTH, 1, id="1b"),
    pytest.param(ZH, "zh-CN", .47, .31, .0, REPORT, 1, id="single"),
    pytest.param(ZH, "zh-CN", .47, .20, .31, BOTH, 0, id="write-second"),
    pytest.param(ZH, "zh-CN", .31, .20, .47, BOTH, 0, id="write-first"),
    pytest.param(ZH, "zh-CN", .95, .03, .0, BOTH, 0, id="weak-second"),
])
def test_luna_read_admission(monkeypatch, _isolate, caplog, query, lang, report, count, write,
                             pick, expected_calls):
    from ai.matcher.decision import READ_SET_NAME
    from common import llm_router

    scores = {REPORT: report, COUNT: count, WRITE: write, "NONE": .01, "CLARIFY": .01}
    calls = []

    async def choice(messages, choices, *, name, **kwargs):
        calls.append(name)
        if name == READ_SET_NAME:
            key = f"{COUNT}+{REPORT}" if pick == BOTH and count > report else pick
            return {code: float(code == key) for code, _ in choices}
        return {letter: scores[desc.split("：", 1)[0]] for letter, desc in choices}

    async def predicate(*args, **kwargs):
        return 0.0

    _models(monkeypatch, _isolate)
    monkeypatch.setattr(llm_router, "decision_choice_enabled", lambda: True)
    monkeypatch.setattr(llm_router, "decision_choice_available", lambda: True)
    monkeypatch.setattr(llm_router, "call_decision_choice", choice)
    monkeypatch.setattr(llm_router, "call_decision_predicate", predicate)
    caplog.set_level("INFO", logger="ai.orchestrator")
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), query, language=lang, monkeypatch=monkeypatch)
    top = max(scores, key=scores.get)
    assert res.bestMatch.intentCode == top
    assert res.timingMs["lunaWriteToConfirm" if top == WRITE else "lunaReadWithDefaults"] == 1
    assert res.timingMs["lunaAskP"] == 0
    print("choice calls", calls, "fallback read sets", len(_isolate["read_set_calls"]))
    assert calls == ["intent"] + [READ_SET_NAME] * expected_calls
    assert not _isolate["read_set_calls"]
    if expected_calls:
        assert any("intent_multi_read" in m and "lunaReadWithDefaults" in m for m in caplog.messages)
    if expected_calls and pick == BOTH:
        assert res.isMultiIntent and not res.requiresConfirmation
        assert [a.intentCode for a in res.additionalIntents] == [COUNT if top == REPORT else REPORT]
        assert res.timingMs["multiReadExecute"] == res.timingMs["purposeReadOnly"] == 1
    else:
        assert not res.isMultiIntent and not res.additionalIntents
        assert not res.timingMs.get("multiReadExecute")
        if top != WRITE:
            assert not res.requiresConfirmation


@pytest.mark.usefixtures("aliyun_enabled_offline")
def test_failed_italian_shortlist_has_no_read_candidates(monkeypatch, _isolate):
    from ai.legacy_exit_metrics import start_decision_trace

    class FailedMatcher(Matcher):
        async def shortlist(self, *args):
            return None

    _models(monkeypatch, _isolate)
    trace = start_decision_trace()
    res = _do_match(FailedMatcher(act=PROD_ACT), IT, language="it-IT", monkeypatch=monkeypatch)
    assert res.bestMatch is None and not _isolate["read_set_calls"]
    assert trace["shortlistFailure"] == "no_valid_shortlist"
    assert trace["readCoverage"] == {"selected": [], "reason": "shortlist_unavailable"}


def test_daily_replan_cannot_drop_a_filter():
    frame = pd.DataFrame({"日期": ["2026-10-01", "2026-10-01"], "产量": [4, 9]})
    plans = iter([
        {"daily": {"metric": "产量", "stat": ["mean"], "bucket": "none",
                   "filters": [{"col": "班次", "op": "==", "value": "夜班"}]}},
        {"operation": {"kind": "calendar", "col": "产量", "window": WINDOW,
                       "aggregate": "mean_day_total"}},
    ])

    async def model(prompt, system):
        return json.dumps({"intent": "compute", "publish": "exact", **next(plans)})

    result = asyncio.run(qa.answer_row_level("只看2026年10月夜班，产量平均到每天是多少？",
                                           frame, list(frame), model, daily_locale="zh-CN", bind_answer=True))
    assert not result.facts and not result.answer


@pytest.mark.usefixtures("aliyun_enabled_offline")
def test_reject_partial_or_unoffered_read_set(monkeypatch, _isolate):
    """Only offered read operations with valid model scores can cover the question."""
    from ai.legacy_exit_metrics import start_decision_trace

    class InvalidMatcher(Matcher):
        async def read_set(self, *args):
            return {(REPORT, COUNT): float("nan"), (): 0.8}

    _models(monkeypatch, _isolate)
    trace = start_decision_trace()
    res = _do_match(InvalidMatcher(act=PROD_ACT, qwen_intent={}), ZH, monkeypatch=monkeypatch)
    assert not res.isMultiIntent
    assert trace["readCoverage"]["reason"] == "invalid_set"


def test_missing_channel_never_returns_other_channel_amounts():
    df = pd.DataFrame({"渠道": ["网店"], "成本": [70]})

    async def model(prompt, system):
        return json.dumps({"intent": "compute", "unresolved_condition": "门店"})

    result = asyncio.run(qa.answer_row_level("门店的成本", df, list(df), model, bind_answer=True))
    assert result.kind == "refuse" and not result.facts and "70" not in result.text
