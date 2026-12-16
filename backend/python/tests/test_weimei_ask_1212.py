"""WEIMEI-ASK-1212 (B471): 味美线上两句问话。

1. 「10月一共生产了多少批，总产量多少公斤」: 批次数与产量分属两个只读功能, 工作空间决策模型把概率压在「以上都不是」
   (线上 none=0.46 / REPORT_PRODUCTION 0.31 / PRODUCTION_BATCH_COUNT_QUERY 0.02, gate=fail:special_winner),
   结果出二选一按钮、一个数都没给。修: 单选没定下时多问一道「要用哪一组只读功能」, 选中组合 ⇒ 交 Java 逐项执行。
2. 意大利语同一句没认出: 候选只来自中文向量 + 重排, 生产类功能没进 10 个候选; 拒答话术是写死的中文。
   修: 请求语言不在召回覆盖语言里 ⇒ 走 LLM 粗选 (看全目录); 决策层自己的话术按请求语言取。

走真实 ``ai.api._do_match`` (Java 两个入口都调同一个 /api/ai/intent/match) + 真实 Orchestrator + 真实 run_fallback;
只替换最外层模型调用。⛔ 不看原话: 这里所有「选不选」都由假模型给的概率决定。
"""
import asyncio
from dataclasses import replace
from types import SimpleNamespace

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")

from ai import api as ai_api
from ai.config import AIConfig
from ai.dto import CandidateIntentDto, IntentMatchRequest, MatchMethod
from ai.matcher.candidates import BlendRetriever
from ai.matcher.decision import CLARIFY_KEY, NONE_KEY, READ_SET_NAME, READ_SET_NONE
from ai.orchestrator import NONE_REPLY, Orchestrator
from ai.replies import REPLY_LOCALE, reply_text
from common import llm_router

from tests.test_ai_decision_fallback_combo import (  # noqa: F401  (_isolate 是 autouse 夹具, 导入即生效)
    CFG, FakeSemantic, LegacyMustNotRun, ScriptedMatcher, _isolate,
)

REPORT = "REPORT_PRODUCTION"
COUNT = "PRODUCTION_BATCH_COUNT_QUERY"
WRITE = "PRODUCTION_BATCH_DELETE"


def _row(i, code, name, desc, **extra):
    return {"id": str(i), "business_type": "FACTORY", "factory_id": None, "intent_code": code, "intent_name": name,
            "intent_category": "PRODUCTION", "description": desc, "keywords": None, "is_active": True,
            "sensitivity_level": "LOW", "required_permission": None, **extra}


ROWS = [
    _row(1, REPORT, "生产报表", "期间产量、成本、日产量; 不统计生产批次数"),
    _row(2, COUNT, "统计生产批次数", "期间生产批次数量; 不是产出数量或重量"),
    _row(3, WRITE, "删除生产批次", "删除生产批次", sensitivity_level="HIGH",
         required_permission="production:read_write"),
]
CODES = [r["intent_code"] for r in ROWS]
# 线上 corr 6d2baafe 的分布 (python-prod.log 2026-12-11 18:40:39)
PROD_DIST = {NONE_KEY: 0.46, CLARIFY_KEY: 0.20, REPORT: 0.31, COUNT: 0.02, WRITE: 0.01}
PROD_ACT = {"NEW_TASK": 0.8525, "NEED_CLARIFY": 0.1475}
BOTH = f"{REPORT}+{COUNT}"


class Matcher(ScriptedMatcher):
    async def shortlist(self, query, role, visible, history=None):
        return [str(r["intent_code"]) for r in visible]


def _models(monkeypatch, state, *, intent=PROD_DIST, read_set=None, read_set_raises=None):
    """工作空间决策模型: 选意图那一问给线上分布; 「哪一组只读功能」那一问按脚本给; 其它 (动作 / 目的) 按不可用。"""
    monkeypatch.setattr(llm_router, "aliyun_decision_enabled", lambda: True)
    state["read_set_calls"] = []

    async def call(st, choices, *, name="intent", timeout=2.0):
        if name == "intent":
            return {v: intent.get(v, 0.0) for v, _d in choices}
        if name == READ_SET_NAME:
            state["read_set_calls"].append({"state": st, "values": [v for v, _d in choices]})
            if read_set_raises is not None:
                raise read_set_raises
            return {v: (read_set or {}).get(v, 0.0) for v, _d in choices}
        raise llm_router.LLMChainExhausted("aliyun_decision", ["aliyun_b_vl/decision-model: not_configured"])
    monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", call)


def _do_match(matcher, query, *, capable=True, language=None, cfg=CFG, rows=ROWS, monkeypatch=None):
    orch = Orchestrator(semantic_matcher=FakeSemantic(), classifier_matcher=FakeSemantic(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=matcher,
                        candidate_retriever=FakeSemantic(), config=cfg)
    monkeypatch.setattr(ai_api, "get_current_snapshot", lambda: SimpleNamespace(rows=list(rows)))
    monkeypatch.setattr(ai_api, "filter_intents_for_request", lambda r, **k: list(r))
    request = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(ai_orchestrator=orch)),
                              headers={"Accept-Language": language} if language else {})
    body = IntentMatchRequest(query=query, factoryId="FOOD_0000_001", userId="7", role="factory_super_admin",
                              businessType="FACTORY", multiReadCapable=capable)
    return asyncio.run(ai_api._do_match(request, body))


ZH = "10月一共生产了多少批，总产量多少公斤"
IT = "Quanti lotti sono stati prodotti in ottobre e quanti kg in totale?"


# ── 1. 两个数的只读问句: 两个功能都执行 ─────────────────────────────────────────────────────────────
def test_two_figure_read_question_hands_both_reads_to_java(monkeypatch, _isolate):
    _models(monkeypatch, _isolate, read_set={BOTH: 0.86, REPORT: 0.08, COUNT: 0.03, READ_SET_NONE: 0.03})
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, monkeypatch=monkeypatch)
    assert res.bestMatch is not None and res.bestMatch.intentCode == REPORT
    assert res.isMultiIntent is True
    assert [a.intentCode for a in res.additionalIntents] == [COUNT]
    assert res.executionStrategy.value == "PARALLEL"
    assert res.timingMs["multiReadExecute"] == 1 and res.timingMs["purposeReadOnly"] == 1
    assert "purposeConfirmationOnly" not in res.timingMs and not res.requiresConfirmation
    # 组合题只列只读功能 (写意图有概率也不进), 原话进的是模型提示词, 代码不看它
    (call,) = _isolate["read_set_calls"]
    assert set(call["values"]) == {REPORT, COUNT, BOTH, READ_SET_NONE}
    assert WRITE not in call["state"]


def test_old_java_without_capability_keeps_the_clarification(monkeypatch, _isolate):
    """阴性对照 + 修前读数: 不带 multiReadCapable (老 Java / 修前) ⇒ 线上那样出按钮, 组合题一次都不问。"""
    _models(monkeypatch, _isolate, read_set={BOTH: 0.86})
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, capable=False, monkeypatch=monkeypatch)
    assert res.bestMatch is None and res.requiresConfirmation
    assert res.timingMs["purposeConfirmationOnly"] == 1
    assert [c.intentCode for c in res.topCandidates][:2] == [REPORT, COUNT]
    assert _isolate["read_set_calls"] == []


# ── 2. 阴性对照: 真含糊的照旧问, 写不被自动选 ─────────────────────────────────────────────────────────
@pytest.mark.parametrize("dist", [
    {REPORT: 0.7, BOTH: 0.2, READ_SET_NONE: 0.1},          # 模型说一个功能就够 (只是二选一) ⇒ 照旧出按钮
    {READ_SET_NONE: 0.6, BOTH: 0.3, REPORT: 0.1},          # 模型说都不对
    {BOTH: 0.45, REPORT: 0.3, READ_SET_NONE: 0.25},        # 组合最高但不够把握 (< 0.6)
    {BOTH: 0.4, READ_SET_NONE: 0.4, REPORT: 0.2},          # 组合与「都不对」并列 (门槛放低到 0.3 才轮到并列判定)
], ids=["single_is_enough", "none", "below_threshold", "tie"])
def test_ambiguous_question_still_asks(monkeypatch, _isolate, dist):
    _models(monkeypatch, _isolate, read_set=dist)
    cfg = replace(CFG, multi_read_threshold=0.3) if dist.get(READ_SET_NONE) == 0.4 else CFG
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), "生产的情况", cfg=cfg, monkeypatch=monkeypatch)
    assert res.bestMatch is None and res.requiresConfirmation
    assert res.timingMs["purposeConfirmationOnly"] == 1 and res.timingMs.get("multiReadDeclined") == 1
    assert not res.isMultiIntent and not res.additionalIntents


def test_clarify_signal_never_reaches_the_read_set_question(monkeypatch, _isolate):
    """判断题说这一轮必须先问 (clarify_signal) ⇒ 不问组合题, 照旧出按钮。"""
    _models(monkeypatch, _isolate, read_set={BOTH: 0.99})
    res = _do_match(Matcher(act={"NEW_TASK": 0.4, "NEED_CLARIFY": 0.6}, qwen_intent={}), "那个呢",
                    monkeypatch=monkeypatch)
    assert res.bestMatch is None and res.requiresConfirmation
    assert _isolate["read_set_calls"] == []


def test_read_set_unavailable_keeps_the_clarification(monkeypatch, _isolate):
    _models(monkeypatch, _isolate, read_set_raises=llm_router.LLMChainExhausted("x", ["b: timeout"]))
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, monkeypatch=monkeypatch)
    assert res.bestMatch is None and res.requiresConfirmation
    assert res.timingMs["multiReadUnavailable"] == 1


def test_write_is_never_offered_or_auto_chosen(monkeypatch, _isolate):
    """只有一个只读候选 + 写候选 ⇒ 不足两项只读, 组合题不问; 写永远不进组合。"""
    dist = {NONE_KEY: 0.46, CLARIFY_KEY: 0.1, REPORT: 0.2, WRITE: 0.24}
    _models(monkeypatch, _isolate, intent=dist, read_set={f"{REPORT}+{WRITE}": 0.99})
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), "删掉10月的批次再看产量", monkeypatch=monkeypatch)
    assert _isolate["read_set_calls"] == []
    assert not res.isMultiIntent and not res.additionalIntents
    assert res.bestMatch is None or res.bestMatch.intentCode != WRITE or res.requiresConfirmation


# ── 3. 意大利语: 召回不只靠中文向量 / 重排 ───────────────────────────────────────────────────────────
class FakeBlend(BlendRetriever):
    def __init__(self, order):
        super().__init__(pool=None)
        self.order = order

    async def match(self, query, factoryId, businessType, top_k=None):
        return [CandidateIntentDto(intentCode=c, confidence=0.5, matchMethod=MatchMethod.SEMANTIC) for c in self.order]


class FakeRerank:
    def __init__(self, scores):
        self.scores_out, self.calls = scores, 0

    async def scores(self, query, documents):
        self.calls += 1
        return self.scores_out


class RecallDecision:
    """粗选看全目录 (按语义给出生产类); choose 取候选里概率最高的 —— 候选里没有生产类就选不到。"""

    def __init__(self):
        self.short_calls, self.seen = 0, None

    async def shortlist(self, query, role, visible, history=None):
        self.short_calls += 1
        return [REPORT, COUNT]

    async def choose(self, query, role, options, history=None, special_options=False):
        self.seen = [o["intent_code"] for o in options]
        return {c: (0.9 if c == REPORT else 0.01) for c in self.seen}


OTHER = [_row(10 + i, c, c, "其他") for i, c in enumerate(["UNSUPPORTED_CAPABILITY", "ABACA_WEIGHT_SUMMARY",
                                                           "MATERIAL_BATCH_QUERY"])]
RECALL_ROWS = [*ROWS[:2], *OTHER]
# 线上意大利语那一轮: 中文向量 + 重排把生产类排到 10 名开外 (这里 top_k=2)
VEC = ["UNSUPPORTED_CAPABILITY", "ABACA_WEIGHT_SUMMARY", "MATERIAL_BATCH_QUERY", REPORT, COUNT]
RERANK_CFG = AIConfig(decision_business_types="FACTORY", decision_auto_threshold=0.7, decision_fallback="legacy",
                      decision_candidates="rerank", rerank_pool_k=50, rerank_top_k=2)


def _recall(locale, cfg=RERANK_CFG, scores=(0.9, 0.8, 0.1, 0.0, 0.0), *,
            query=None, factory="FOOD_0000_001", failed=False):
    dec, rr = RecallDecision(), FakeRerank(list(scores))
    if failed:
        from unittest.mock import AsyncMock
        dec.shortlist = AsyncMock(return_value=None)
    orch = Orchestrator(semantic_matcher=FakeSemantic(), classifier_matcher=FakeSemantic(), llm_matcher=FakeSemantic(),
                        decision_matcher=dec, candidate_retriever=FakeBlend(VEC), config=cfg, rerank_client=rr)
    res = asyncio.run(orch.match(query=query or (IT if locale else ZH), factoryId=factory, businessType="FACTORY",
                                 userId="u", role="factory_super_admin", visible_intents=RECALL_ROWS, history=[],
                                 min_confidence=0.7, enable_llm=True, **({"locale": locale} if locale else {})))
    return res, dec, rr


@pytest.mark.parametrize("factory,locale,query", [
    ("FOOD_0000_001", "it-IT", "W41 计划完成了多少品项"),
    ("F006", "zh-CN", ZH),
    ("LSMDEMO", "zh-CN", IT),
])
def test_recall_uses_chinese_script_without_disabling_covered_ui(factory, locale, query):
    res, dec, rr = _recall(locale, query=query, factory=factory, scores=(0, 0, 0, .9, .8))
    assert rr.calls == 1 and dec.short_calls == 0
    assert dec.seen == [REPORT, COUNT] and res.bestMatch.intentCode == REPORT


@pytest.mark.parametrize("query,covered", [
    ("W41 计划完成了多少品项", True),
    (IT, False),
    ("W41", False),
    ("Quanti articoli del piano 甲 sono pronti?", False),
])
def test_it_ui_shortlist_failure_only_keeps_vectors_for_chinese_text(query, covered):
    token = REPLY_LOCALE.set("it-IT")
    try:
        res, dec, rr = _recall("it-IT", query=query, scores=(), failed=True)
    finally:
        REPLY_LOCALE.reset(token)
    dec.shortlist.assert_awaited_once()
    assert rr.calls == int(covered)
    if covered:
        assert res.timingMs["rerankFallback"] == 1
        assert dec.seen == VEC and res.bestMatch.intentCode == REPORT
    else:
        assert dec.seen is None and res.bestMatch is None
        assert res.conversationMessage == reply_text("shortlistUnavailable", "it-IT")


def test_chinese_text_respects_disabled_chinese_recall():
    res, dec, rr = _recall("it-IT", cfg=replace(RERANK_CFG, recall_locales=""), query=ZH)
    assert rr.calls == 0 and dec.short_calls == 1 and res.bestMatch.intentCode == REPORT


def test_italian_question_reaches_the_production_tool_through_the_llm_shortlist():
    res, dec, rr = _recall("it-IT")
    assert dec.short_calls == 1 and rr.calls == 0
    assert res.timingMs.get("rerankSkippedLocale") == 1
    assert dec.seen[:2] == [REPORT, COUNT]
    assert res.bestMatch is not None and res.bestMatch.intentCode == REPORT


def test_chinese_question_keeps_the_rerank_path_and_reaches_the_same_tool():
    res, dec, rr = _recall(None, scores=(0.1, 0.0, 0.0, 0.9, 0.8))
    assert rr.calls == 1 and dec.short_calls == 0 and "rerankSkippedLocale" not in res.timingMs
    assert res.bestMatch is not None and res.bestMatch.intentCode == REPORT


def test_recall_locales_are_configuration_not_code():
    """加一种语言的召回覆盖只改配置 (AI_CANDIDATE_RECALL_LOCALES), 代码不认任何语言。"""
    res, dec, rr = _recall("it-IT", cfg=replace(RERANK_CFG, recall_locales="zh-CN,it-IT"))
    assert rr.calls == 1 and dec.short_calls == 0
    assert AIConfig().recall_covers(None) and AIConfig().recall_covers("zh-CN")
    assert not AIConfig().recall_covers("it-IT") and not AIConfig().recall_covers("en-US")


def test_request_language_reaches_the_orchestrator(monkeypatch):
    seen = {}

    class Recording:
        async def match(self, **kw):
            from ai.replies import REPLY_LOCALE
            seen.update(kw, reply_locale=REPLY_LOCALE.get())
            from ai.dto import IntentMatchResultDto
            return IntentMatchResultDto.empty(userInput=kw["query"])
    monkeypatch.setattr(ai_api, "get_current_snapshot", lambda: SimpleNamespace(rows=list(ROWS)))
    monkeypatch.setattr(ai_api, "filter_intents_for_request", lambda r, **k: list(r))
    for language, expected in (("it-IT", "it-IT"), ("zh-CN", None), (None, None)):
        seen.clear()
        request = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(ai_orchestrator=Recording())),
                                  headers={"Accept-Language": language} if language else {})
        body = IntentMatchRequest(query=IT, factoryId="FOOD_0000_001", userId="7", role="r", businessType="FACTORY")
        asyncio.run(ai_api._do_match(request, body))
        assert seen.get("locale") == expected
        assert seen["reply_locale"] == (language or "zh-CN")
        assert "multi_read" not in seen   # 不带 multiReadCapable 的调用与改动前逐字相同


# ── 4. 决策层自己的话术跟请求语言 ────────────────────────────────────────────────────────────────────
def test_none_reply_follows_the_request_language(monkeypatch, _isolate):
    _models(monkeypatch, _isolate, intent={NONE_KEY: 0.9, REPORT: 0.05, COUNT: 0.05})
    act = {"NEW_TASK": 0.99, "NEED_CLARIFY": 0.01}
    it = _do_match(Matcher(act=act, qwen_intent={}), IT, language="it-IT", monkeypatch=monkeypatch)
    zh = _do_match(Matcher(act=act, qwen_intent={}), ZH, language="zh-CN", monkeypatch=monkeypatch)
    assert it.bestMatch is None and it.timingMs.get("decisionNone") == 1
    assert it.conversationMessage == reply_text("none", "it-IT")
    assert not any("一" <= ch <= "鿿" for ch in it.conversationMessage)
    assert zh.conversationMessage == NONE_REPLY   # 中文逐字不变


def test_every_decision_reply_exists_in_every_language():
    from common.ai_output_language import PROFILES
    keys = set(PROFILES["zh-CN"]["decisionReplies"])
    assert keys >= {"none", "cancel", "askWhat", "lookupOptions", "listSeparator", "howToOrDoNow",
                    "discussOrDo", "purposeUnavailable"}
    for code, profile in PROFILES.items():
        assert set(profile.get("decisionReplies", {})) == keys, code


# ── r2 (独立审查 F2-F5) ─────────────────────────────────────────────────────────────────────────────
THIRD = "PRODUCTION_DAILY_OUTPUT_QUERY"
ROWS3 = [*ROWS[:2], _row(4, THIRD, "日产量", "每日产出数量"), ROWS[2]]
DIST3 = {NONE_KEY: 0.40, CLARIFY_KEY: 0.10, REPORT: 0.25, COUNT: 0.15, THIRD: 0.08, WRITE: 0.02}
ALL3 = f"{REPORT}+{COUNT}+{THIRD}"


def test_three_reads_are_handed_over_together(monkeypatch, _isolate):
    _models(monkeypatch, _isolate, intent=DIST3, read_set={ALL3: 0.8, BOTH: 0.1, READ_SET_NONE: 0.1})
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, rows=ROWS3, monkeypatch=monkeypatch)
    assert res.bestMatch.intentCode == REPORT
    assert [a.intentCode for a in res.additionalIntents] == [COUNT, THIRD]
    (call,) = _isolate["read_set_calls"]
    assert len(call["values"]) == 2 ** 3   # 7 个单项 / 组合 + 都不对


def test_configured_max_is_clamped_to_the_java_cap(monkeypatch, _isolate):
    """F3: AI_DECISION_MULTI_READ_MAX 配到 9 也只列前 3 个只读 (Java MAX_READS=3), 选项不按 2^n 涨。"""
    extra = [_row(20 + i, f"EXTRA_READ_{i}", f"读{i}", "只读") for i in range(3)]
    dist = {**DIST3, **{r["intent_code"]: 0.01 for r in extra}}
    _models(monkeypatch, _isolate, intent=dist, read_set={ALL3: 0.8, READ_SET_NONE: 0.2})
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, rows=[*ROWS3, *extra],
                    cfg=replace(CFG, multi_read_max=9), monkeypatch=monkeypatch)
    (call,) = _isolate["read_set_calls"]
    assert len(call["values"]) == 2 ** 3
    assert len([res.bestMatch, *res.additionalIntents]) == 3


def test_multi_result_carries_the_pre_change_clarification_candidates(monkeypatch, _isolate):
    """F2: Java 不合并时按钮要与改动前一样 —— 多项结果的 topCandidates 就是改动前那次澄清的候选。"""
    _models(monkeypatch, _isolate, read_set={})
    before = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, capable=False, monkeypatch=monkeypatch)
    _models(monkeypatch, _isolate, read_set={BOTH: 0.86, READ_SET_NONE: 0.14})
    after = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, monkeypatch=monkeypatch)
    assert after.isMultiIntent
    assert [c.intentCode for c in after.topCandidates] == [c.intentCode for c in before.topCandidates]


@pytest.mark.parametrize("patch", ["retired", "collapses"])
def test_non_canonical_or_retired_codes_are_declined(monkeypatch, _isolate, patch):
    """F4: 与 bestMatch 同一份规范化; 退役或规范化后重复 ⇒ 不合并, 保留原来的澄清。"""
    import ai.orchestrator as orch_module
    if patch == "retired":
        monkeypatch.setattr(orch_module, "is_retired", lambda c: c == COUNT)
    else:
        real = orch_module.canonical_code
        monkeypatch.setattr(orch_module, "canonical_code", lambda c: REPORT if c == COUNT else real(c))
    _models(monkeypatch, _isolate, read_set={BOTH: 0.9, READ_SET_NONE: 0.1})
    res = _do_match(Matcher(act=PROD_ACT, qwen_intent={}), ZH, monkeypatch=monkeypatch)
    assert not res.isMultiIntent and not res.additionalIntents
    assert res.bestMatch is None and res.requiresConfirmation


def test_read_set_asks_the_native_decision_model_first_when_available(monkeypatch, _isolate):
    """F5: 与交际目的同一顺序 —— 原生决策能用就先问它, 工作空间决策模型不被调用。"""
    _models(monkeypatch, _isolate, read_set={READ_SET_NONE: 1.0})
    native_calls = []

    async def native(messages, choices, *, name="intent", timeout=6.0):
        assert name == READ_SET_NAME
        native_calls.append([v for v, _d in choices])
        return {v: (0.9 if v == BOTH else 0.1 / (len(choices) - 1)) for v, _d in choices}
    monkeypatch.setattr(llm_router, "decision_choice_available", lambda: True)
    monkeypatch.setattr(llm_router, "call_decision_choice", native)
    from ai.matcher.decision import DecisionMatcher
    rows = ROWS[:2]
    dist = asyncio.run(DecisionMatcher().read_set(ZH, "factory_super_admin", rows))
    assert len(native_calls) == 1 and _isolate["read_set_calls"] == []
    assert max(dist, key=dist.get) == (REPORT, COUNT)
