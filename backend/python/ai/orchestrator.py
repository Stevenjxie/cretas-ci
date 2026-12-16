"""Intent orchestration, including the legacy classifier/model fallback.

Legacy catalog vectors may contain unreviewed keywords. Their scores can
suggest choices if the model produces no result.

Failure tolerance: each matcher exception is logged and treated as []. One
matcher's failure does not abort the pipeline; orchestration continues to
the next stage.

Builds final IntentMatchResultDto with all 19 top-level fields populated 1:1
with Java IntentMatchResult shape.
"""
from __future__ import annotations

import asyncio
import logging
import time
import unicodedata
from typing import Any, Dict, List, Optional

from ai import legacy_exit_metrics as exit_metrics
from ai import registry as registry_module
from ai.config import default_config
from ai.db import row_to_dto
from ai.factory_catalog import canonical_code, filter_runtime_rows, is_retired
from ai.dto import (
    ActionType,
    AIIntentConfigDto,
    CandidateIntentDto,
    ExecutionStrategy,
    IntentMatchInner,
    IntentMatchResultDto,
    MatchMethod,
    QuestionType,
    ReadOnlyWriteRequestDto,
)
from ai.matcher import fusion as fusion_module
from ai.matcher.candidates import BlendRetriever
from ai.upload_candidate import UPLOAD_ANALYSIS_CODE, has_upload_candidate, upload_first, without_upload_candidate
from ai.matcher.decision import domain_scope, intent_domain_of, with_task_state


def _option_set_hash(rows) -> str:
    from ai.api import option_set_hash  # 函数内导入: ai.api 导入本模块
    return option_set_hash(rows)
from ai.db import _is_write_row
from ai.matcher.decision import (ASK_KEY, ASK_UNAVAILABLE_KEY, CLARIFY_KEY, DIALOGUE_ACTS,
                                 NONE_KEY, NON_INTENT_KEYS, RequestPurpose, WriteRequest,
                                 intent_text, is_unique_choice_winner)
from ai.matcher.fallback_combo import HOPS, FallbackDecision, FallbackThresholds, run_fallback
from ai.ask_policy import AGGRESSIVE, AskTier, resolve as resolve_ask_tier
from ai.replies import join_names, reply_text
from common.locale import DEFAULT_LANGUAGE

# 判「以上都不是」时给用户的话: 不执行, 并告诉他怎么继续 (说「帮助」走 SYSTEM_HELP)。
# 话术按请求语言取 (ai/replies.py, 资源在 common/ai_output_<locale>.json); 这两个常量是默认语言那一份, 供比较与旧测试用。
NONE_REPLY = reply_text("none", DEFAULT_LANGUAGE)


def _mostly_han(query: str) -> bool:
    """Count letters only. A tie or no letters leaves the UI locale in control."""
    han = other = 0
    for char in query:
        if char.isalpha():
            if unicodedata.name(char, "").startswith("CJK UNIFIED IDEOGRAPH-"):
                han += 1
            else:
                other += 1
    return han > other


# WEIMEI-ASK-1212 r2 (F3): Java MultiReadAnswerService.MAX_READS = 3; 配置再大也不超过它 (选项数按 2^n 涨)
JAVA_MULTI_READ_MAX = 3


def multi_read_limit(config) -> int:
    return min(JAVA_MULTI_READ_MAX, max(2, int(getattr(config, "multi_read_max", JAVA_MULTI_READ_MAX))))
# 合并理解判为取消 (CANCEL): 不执行, 也不追问。
CANCEL_REPLY = reply_text("cancel", DEFAULT_LANGUAGE)

# REPORT-WORK-CLARIFY-1201: 「判断用户目的」这一步不可用 (失败 / 空 / 超时 / 坏 JSON, purpose is None) 时,
# 只有主路径选中的报工写意图照常交给 Java, 其余意图仍按受限处理 (写意图压成澄清, 读意图只读)。
# 判断依据是决策层已选定的意图码, 不看原句 (⛔ 不是句子规则, 不加正则 / 关键词)。
# 出处: Java IntentKnowledgeBase phraseToIntentMapping「我要报工 / 我想报工 / 报工，产量」一组 → WORK_PROCESS_TASK_COMPLETE
#      (Steve 2026-11-14 一线报工); 一线默认开放写 FrontlineAiWriteGrantService.PRODUCTION_LINE;
#      权限码 production:read_write (V20261119_88__write_intents_required_permission.sql)。
# 安全理由: 放行只是把意图交给 Java, 不在这里写入。Java 执行期先过意图权限闸 (无权 ⇒ NO_PERMISSION),
#      再按 WriteGuardService.isWriteIntent (码含 _COMPLETE) 出显式写确认卡 / 先列可选工序 (ServerConfirmationMarker 只能
#      由服务端写确认铸出, 调用方上下文里的确认字段被 withoutCallerConfirmation 剥掉), 未确认不调写工具。
# ⛔ 扩这个集合前先确认新意图同样只能经服务端写确认落库。
# 与 Java SseStreamingService.CONTINUATION_OPTIONS 一致 (ContextContinueTool 的三个意图码)。
CONTINUATION_INTENTS = frozenset({"CONTEXT_CONTINUE", "CONTINUE_LAST_OPERATION", "SYSTEM_RESUME_LAST_ACTION"})
PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS = frozenset({"WORK_PROCESS_TASK_COMPLETE"})

logger = logging.getLogger(__name__)


def _accept_missing_action_read(fallback, by_code, purpose, luna_reason, ask_tier, threshold):
    """Only replace forced questions. Explicit asks and cancellations are model decisions."""
    code = fallback.intent
    # The Aliyun slot can also serve local or GLM results. Check the actual source.
    if (fallback.hop != "intent_ask"
            or fallback.reason != "no_act_signal_aliyun" or fallback.intent_source != "aliyun"
            or code not in by_code or _is_write_row(by_code[code])
            or not is_unique_choice_winner(code, fallback.choice_probs)):
        return False
    legacy = FallbackThresholds.from_env().unavailable_action_read
    if legacy > 1:  # Existing invalid-config kill switch
        return False
    score = fallback.choice_probs.get(code)
    if score is None or not 0 < score <= 1:
        return False
    if luna_reason not in ("timeout", "cb_open", "model_refusal"):
        return purpose == RequestPurpose.CURRENT and score >= legacy

    # No action vote, but the intent distribution itself can still ask.
    ask_limit = 0.15 if ask_tier and ask_tier.name.lower() == "conservative" else 0.3
    # Java IntentAskPolicyResolver owns the factory threshold. Default only for older callers.
    minimum = 0.9 if threshold is None else max(0.7, threshold)
    return (purpose in (RequestPurpose.CURRENT, None)
            and fallback.choice_probs.get(CLARIFY_KEY, 0) < ask_limit
            and score >= minimum)


def decision_f2p_execute(probabilities, by_code, fallback, ask_tier, purpose, thresholds):
    """Allow the fallback's read only for the narrowly calibrated B distribution."""
    if not (thresholds.f2p_enabled and fallback is not None and fallback.intent_source == 'aliyun'
            and ask_tier is not None and ask_tier.name == AGGRESSIVE
            and purpose == RequestPurpose.CURRENT and fallback.outcome == 'EXECUTE'
            and fallback.clarify_a is not None and fallback.clarify_a < thresholds.clarify):
        return False
    model_probs = {k: v for k, v in probabilities.items() if k not in (ASK_KEY, ASK_UNAVAILABLE_KEY)}
    if CLARIFY_KEY not in model_probs or not is_unique_choice_winner(CLARIFY_KEY, model_probs):
        return False
    ranked = sorted(((k, v) for k, v in model_probs.items() if k in by_code), key=lambda item: -item[1])
    if not ranked or fallback.intent != ranked[0][0] or _is_write_row(by_code[ranked[0][0]]):
        return False
    second = ranked[1][1] if len(ranked) > 1 else 0.0
    return ranked[0][1] - second >= thresholds.f2p_min_lead


class Orchestrator:
    """Composes the 4 stage matchers into a short-circuit pipeline.

    β extension: optionally accepts a SemanticRouter for pre-stage 3-tier routing.
    If router=None, behaves as α (runs all stages 5-8 short-circuit).
    """

    def __init__(self, semantic_matcher, classifier_matcher, llm_matcher,
                 semantic_router=None, llm_tier_selector=None,
                 calibrator=None, scorer=None,
                 rag_retriever=None, rag_evaluator=None,
                 decision_matcher=None, candidate_retriever=None, config=None, rerank_client=None):
        self.semantic_matcher = semantic_matcher
        self.classifier_matcher = classifier_matcher
        self.llm_matcher = llm_matcher
        self.semantic_router = semantic_router  # β: optional pre-stage router
        self.llm_tier_selector = llm_tier_selector  # β C2: optional cheap/expensive picker
        self.calibrator = calibrator  # β C4: optional per-stage confidence calibrator
        self.scorer = scorer  # β C4: optional combined-score reranker
        self.rag_retriever = rag_retriever  # β C5: optional RAG retriever
        self.rag_evaluator = rag_evaluator  # β C5: optional CRAG-style quality evaluator
        # 三层识别 (2026-10): 第②层决策器 + 候选召回器 (向量只提供候选, ⛔ 不拍板)
        self.decision_matcher = decision_matcher
        self.candidate_retriever = candidate_retriever
        self.config = config or default_config
        # 候选重排 (2026-10-04): 配了且 decision_candidates == "rerank" 才用; 失败退回 LLM 粗选
        self.rerank_client = rerank_client

    async def match(
        self,
        query: str,
        factoryId: str,
        businessType: str,
        userId: str,
        role: str,
        visible_intents: List[Dict[str, Any]],
        history: List[Dict[str, Any]],
        min_confidence: float,
        enable_llm: bool = True,
        task_state: Optional[Dict[str, Any]] = None,
        ask_policy: Optional[str] = None,
        fallback_accept_threshold: Optional[float] = None,
        catalog_version: Optional[str] = None,
        phrase_candidate_codes: Optional[List[str]] = None,
        require_decision: bool = False,
        upload_candidate: bool = False,
        write_options: Optional[Dict[str, str]] = None,
        locale: Optional[str] = None,
        multi_read: bool = False,
    ) -> IntentMatchResultDto:
        """三层识别对开启的业态生效; 其余业态 (以及三层拿不到结果时) 走旧的 5-8 级。

        ``task_state``: 服务端任务状态摘要 (Java TaskStateSummary 白名单), 只给决策层提示词; 旧 5-8 级不用。
        ``ask_policy``: 本厂先问档位 (Java 读 factory_thresholds ai.intent.ask_policy), 见 ai/ask_policy.py。
        ``catalog_version``: Java 业务域表的版本 (PR-4)。与本进程的表版本相同才按业务域缩小决策层候选;
        没带 / 不同 ⇒ 不收窄 (Java 与 Python 分开发布, 版本对不上时宁可放宽)。旧 5-8 级不用。
        """
        # Matchers/classifiers may return historical head IDs; final matching
        # must still obey the reviewed retirement policy while preserving
        # tenant-owned non-restaurant custom rows.
        visible_intents = filter_runtime_rows(visible_intents)
        by_code = {str(row["intent_code"]): row for row in visible_intents}
        snap = registry_module.get_registry()
        scope = (factoryId, (businessType or "").upper())
        literal_code = snap.literal_phrases.get(scope, {}).get(registry_module.literal_sentence(query))
        registry_code, _ = registry_module.lookup(snap, query, factoryId, businessType)
        hints = list(dict.fromkeys(canonical_code(code) for code in
                                   [*(phrase_candidate_codes or []), literal_code, registry_code] if code))
        hints = [code for code in hints if code in by_code]
        # B355-S1A: 有上传候选时 visible_intents 里多了合成的 UPLOAD_ANALYSIS 行。旧 5-8 级看不到它 (决策层给不出时
        # 不默认抢进上传表), 审核精确句也不抢答 (显式选表上下文不得被系统精确句抢答): 交给决策层定。
        legacy_rows = without_upload_candidate(visible_intents) if upload_candidate else visible_intents
        if (not require_decision and not upload_candidate and snap.available and literal_code in by_code
                and not _is_write_row(by_code[literal_code])
                and enable_llm and self.decision_matcher is not None
                and self.config.decision_enabled_for(businessType)):
            row = by_code[literal_code]
            return self._build_result(
                query=query, top_candidates=[CandidateIntentDto(
                    intentCode=literal_code, intentName=row.get("intent_name") or literal_code,
                    intentCategory=row.get("intent_category"), confidence=1.0,
                    matchMethod=MatchMethod.EXACT, description=row.get("description"),
                )], method=MatchMethod.EXACT, visible_intents=visible_intents, min_confidence=0.0,
                timing={"registryHit": 1, "decisionLayer": 1, "phraseDecisionRouting": 1},
            )

        if (self.decision_matcher is not None and enable_llm
                and self.config.decision_enabled_for(businessType)):
            # 旧出口计数 (INTENT-DISTILL-20261111): 只计数、只打日志, 不改结果
            exit_metrics.record_decision_site_request()
            exit_metrics.set_decision_none_reason(None)
            exit_metrics.set_luna_failure_reason(None)
            fallback_reason = None
            scope_state: Dict[str, Any] = {}
            try:
                result = await self._match_decision(query, factoryId, businessType, role, visible_intents,
                                                    history, task_state=task_state, ask_policy=ask_policy,
                                                    fallback_accept_threshold=fallback_accept_threshold,
                                                    catalog_version=catalog_version, scope_state=scope_state, phrase_hints=hints,
                                                    upload_candidate=upload_candidate, write_options=write_options,
                                                    locale=locale, multi_read=multi_read)
                if (scope_state.get("used") and not scope_state.get("purposeRestricted")
                        and self._wants_wide_retry(result)):
                    # 业务域收窄后判成「以上都不是 / 先问清楚 / 没答出来」: 可能是域判错把对的意图挤掉了。
                    # 不许静默答「没有这个功能」(不降级原则) ⇒ 用全部可见意图再判一次 (宁可放宽)。
                    result = await self._match_decision(query, factoryId, businessType, role, visible_intents,
                                                        history, task_state=task_state, ask_policy=ask_policy,
                                                        fallback_accept_threshold=fallback_accept_threshold,
                                                        catalog_version=catalog_version, scope_state=scope_state,
                                                        widen=True, phrase_hints=hints,
                                                        upload_candidate=upload_candidate, write_options=write_options,
                                                        locale=locale, multi_read=multi_read)
                    if result is not None:
                        result.timingMs = {**(result.timingMs or {}), "domainRetryWide": 1}
            except Exception as ex:
                logger.exception("decision layer failed, falling back to legacy stages")
                fallback_reason = "decision_" + exit_metrics.classify_exception(ex)
                result = None
            if result is not None:
                result.timingMs = {**(result.timingMs or {}), "phraseDecisionRouting": 1}
                exit_metrics.observe_decision_answered()
                # 决策层输出业务域 (飞轮按域分组): 选中意图的主域 / 次域, 表外意图为 None (只对带表版本的请求)
                if catalog_version is not None:
                    chosen = result.bestMatch.intentCode if result.bestMatch is not None else None
                    for key, value in intent_domain_of(chosen).items():
                        exit_metrics.note_trace(key, value)
                return result
            if phrase_candidate_codes or hints:
                return self._phrase_clarification(query, hints, by_code)
            if scope_state.get("used") and not scope_state.get("widened"):
                # 决策层没答出来、旧路径答 ⇒ 这次的候选集合不是缩小后的那份 (L1)
                exit_metrics.note_trace("domainScope", "narrowed_legacy_fallback")
                exit_metrics.note_trace("optionSetHash", _option_set_hash(visible_intents))
            legacy = await self._match_legacy(query, factoryId, businessType, userId, role, legacy_rows,
                                              history, min_confidence, enable_llm)
            # 回落要留痕: 「三层答的」与「三层没答出来、旧路径答的」在结果上必须分得开
            legacy.timingMs = {**(legacy.timingMs or {}), "decisionFallback": 1}
            exit_metrics.record_legacy_exit(
                legacy, factoryId,
                fallback_reason or exit_metrics.get_decision_none_reason() or "decision_returned_none",
                visible_intents)
            return legacy
        if phrase_candidate_codes or hints:
            return self._phrase_clarification(query, hints, by_code)
        legacy = await self._match_legacy(query, factoryId, businessType, userId, role, legacy_rows,
                                          history, min_confidence, enable_llm)
        # 决策层没对这个业态 / 这次请求开 ⇒ 旧四级就是主路径 (配置使然, 不进告警分子)
        exit_metrics.record_legacy_exit(
            legacy, factoryId,
            "llm_disabled" if (self.decision_matcher is not None and not enable_llm) else "decision_not_enabled",
            visible_intents, observe_alarm=False)
        return legacy

    @staticmethod
    def _phrase_clarification(query, hints, by_code):
        return IntentMatchResultDto(
            userInput=query, confidence=0.0, matchMethod=MatchMethod.NONE, requiresConfirmation=True,
            topCandidates=[CandidateIntentDto(
                intentCode=code, intentName=by_code[code].get("intent_name") or code,
                intentCategory=by_code[code].get("intent_category"), confidence=0.0,
                matchMethod=MatchMethod.PHRASE_MATCH,
            ) for code in hints[:3]],
            timingMs={"purposeConfirmationOnly": 1, "phraseDecisionRouting": 1},
        )

    async def _match_decision(
        self,
        query: str,
        factoryId: str,
        businessType: str,
        role: str,
        visible_intents: List[Dict[str, Any]],
        history: Optional[List[Dict[str, Any]]] = None,
        task_state: Optional[Dict[str, Any]] = None,
        ask_policy: Optional[str] = None,
        fallback_accept_threshold: Optional[float] = None,
        catalog_version: Optional[str] = None,
        scope_state: Optional[Dict[str, Any]] = None,
        widen: bool = False,
        phrase_hints: Optional[List[str]] = None,
        upload_candidate: bool = False,
        write_options: Optional[Dict[str, str]] = None,
        locale: Optional[str] = None,
        multi_read: bool = False,
    ) -> Optional[IntentMatchResultDto]:
        """① 已审核精确表 → ② 读概率决策 → ③ 置信不够则 requiresConfirmation (Java 出按钮)。

        ``history`` (最近几轮对话) 进粗选与决策两个提示词; 精确表与向量召回只看这一句本身。

        返回 None = 这一路没有产出 (无候选 / 决策链拿不到概率), 调用方回落旧路径。
        """
        t0 = time.time()
        timing: Dict[str, int] = {"decisionLayer": 1, "historyTurns": len(history or [])}
        # 最近对话只看真实轮次 (计数、是否跳过重排); 提示词里用接上了任务状态的那份 (白名单清洗在 with_task_state)
        turns = history
        history = with_task_state(turns, task_state)
        if len(history) > len(turns or []):
            timing["taskState"] = 1
        by_code = {str(r.get("intent_code")): r for r in visible_intents}
        if not by_code and write_options is None:
            exit_metrics.set_decision_none_reason("decision_no_visible_intents")
            return None

        # ===== 第 1 层: 业务域缩小「给模型看的」候选 (PR-4) =====
        # 只换粗选 / 合并理解提示词里列的意图。by_code 仍是全部可见意图: 精确表 (上面) 与语义召回补足的候选
        # 不受业务域限制 (语义召回 = 兜底), 权限 / 写确认 / 审批仍全在 Java 侧照旧。
        state = scope_state if scope_state is not None else {}
        if widen:
            scope = None
        elif not getattr(self.config, "domain_scope_enabled", True):
            scope = None
            if catalog_version is not None:
                exit_metrics.note_trace("domainScope", "disabled")
        else:
            scope = domain_scope(query, visible_intents, catalog_version,
                                 contextual=bool(turns) or bool(task_state))
        narrowed = scope is not None and scope.narrowed
        llm_visible = scope.rows if narrowed else visible_intents
        upload_row = by_code.get(UPLOAD_ANALYSIS_CODE) if upload_candidate else None
        if upload_row is not None:
            exit_metrics.note_trace("uploadCandidate", 1)
            if narrowed and not has_upload_candidate(llm_visible):
                # 业务域表不认识它: 收窄后的列表也必须带上, 决策层才看得到
                llm_visible = [*llm_visible, upload_row]
        if catalog_version is not None:
            # 只有带了业务域表版本的请求 (PR-4 起的 Java) 才记业务域痕迹; 老请求的痕迹与改动前逐字相同
            exit_metrics.note_trace("catalogVersion", catalog_version)
            if widen:
                exit_metrics.note_trace("domainScope", "narrowed_retry_wide")
                exit_metrics.note_trace("optionSetHash", _option_set_hash(visible_intents))
                state["widened"] = True
            elif scope is not None:
                exit_metrics.note_trace("domains", sorted(scope.domains))
                # 收窄了但还没交给模型: 先记「没用上」, 真交给粗选 / 合并理解时才改成 narrowed (L1)
                exit_metrics.note_trace("domainScope", "narrowed_unused" if narrowed else scope.reason)

        def use_scope() -> None:
            """粗选 / 合并理解真的拿缩小后的列表去问模型时调用: 这时才算收窄生效。"""
            if not narrowed:
                return
            state["used"] = True
            timing["domainNarrowed"] = 1
            timing["domainCandidates"] = len(llm_visible)
            exit_metrics.note_trace("domainScope", "narrowed")
            exit_metrics.note_trace("domainCandidates", len(llm_visible))
            # 候选集合变了 ⇒ 这道题的「选项集合」跟着变 (飞轮蒸馏按它分题)
            exit_metrics.note_trace("optionSetHash", _option_set_hash(llm_visible))

        retriever = self.candidate_retriever or self.semantic_matcher
        if getattr(self.config, "decision_merged", False) and not phrase_hints:
            use_scope()
            merged = await self._match_merged(query, factoryId, businessType, role, visible_intents, history,
                                              retriever, by_code, timing, t0, state, llm_visible=llm_visible,
                                              upload_row=upload_row, write_options=write_options)
            if merged is not None:
                return merged
            # 合并调用拿不到合法输出 ⇒ 回落下面原来的分开调用 (留痕, 不猜)
            timing["mergedFallback"] = 1
        # Determine the speech act separately from choosing a related function.
        # This generates a semantic disposition, not confidence or execution permission.
        # organizer 2026-10-09: 与候选召回、决策选择并行跑 (串行时 p50 684→1124ms); 只在用到结论时才 await。
        purpose_meta = {"parse": "fail", "source": "none"}
        async def measure_purpose():
            from ai.matcher.decision import PURPOSE_PARSE, PURPOSE_SOURCE
            PURPOSE_PARSE.set("fail")
            PURPOSE_SOURCE.set("none")
            started = time.perf_counter()
            purpose = await self.decision_matcher.request_purpose(
                query, role, history, **({"write_options": write_options} if write_options is not None else {}))
            purpose_meta["parse"] = PURPOSE_PARSE.get()
            purpose_meta["source"] = PURPOSE_SOURCE.get()
            if purpose_meta["source"] == "workspace_decision_fallback":
                timing["purposeSourceWorkspaceFallback"] = 1
            timing["requestPurposeMs"] = int((time.perf_counter() - started) * 1000)
            return purpose

        special = bool(getattr(self.config, "decision_special_options", False))
        purpose_task = asyncio.create_task(measure_purpose()) if special or write_options is not None else None

        # ===== ② 候选 (重排路): 向量 Top-N → 微调重排 → 前 K, 0 token =====
        # 带对话历史的轮次不走这条: 重排只看这一句, LLM 粗选能看到前文。
        # B859: keep covered UI locales unchanged. Only extend Chinese retrieval
        # to Han-dominant queries, without changing the request's reply locale.
        recall_covered = self.config.recall_covers(locale) or (
            self.config.recall_covers("zh-CN") and _mostly_han(query)
        )
        codes = None
        if (getattr(self.config, "decision_candidates", "shortlist") == "rerank" and self.rerank_client is not None
                and isinstance(retriever, BlendRetriever)):
            if turns:
                timing["rerankSkippedHistory"] = 1
            elif not recall_covered:
                # WEIMEI-ASK-1212: 向量 (gte-base-zh) 与微调重排只覆盖中文; 别的语言只靠它们会把对的功能挤出候选
                # (线上意大利语原话 10 个候选里没有生产类)。改走 LLM 粗选 (看全目录) + 向量补足, 与带对话历史的轮次同一条路。
                timing["rerankSkippedLocale"] = 1
            else:
                codes = await self._rerank_candidates(query, factoryId, businessType, retriever, by_code, timing)

        # ===== ② 候选: LLM 粗选 ‖ 向量召回 (并行), 合并去重 =====
        t = time.time()
        if codes is None:
            use_scope()
            sem, short = await asyncio.gather(
                retriever.match(query, factoryId=factoryId, businessType=businessType),
                self.decision_matcher.shortlist(query, role, llm_visible, history),
                return_exceptions=True,
            )
            timing["retrievalMs"] = int((time.time() - t) * 1000)
            if isinstance(sem, BaseException):
                logger.warning("decision: candidate retrieval failed: %s", sem)
                sem = []
            if short is None or isinstance(short, BaseException):
                exit_metrics.note_trace("shortlistFailure", exit_metrics.classify_exception(short)
                                        if isinstance(short, Exception) else "no_valid_shortlist")
                short = None
            timing["shortlistOk"] = 0 if short is None else 1
            if short is None and not recall_covered:
                # SHORTLIST-LUNA-1215: 粗选没成 + 这门语言向量不覆盖 ⇒ 剩下的候选只是中文向量按字面凑的, 对的功能多半不在里面
                # (12-15 线上意大利语 5 条全中)。不拿它们去选, 如实说这句没认出来。中文仍用向量候选 (向量懂中文)。
                # 组合决策仍可看可见目录，不能按中文向量筛选或排序。
                timing["shortlistFailedNoRecall"] = 1
                if not llm_visible or getattr(self.config, "decision_fallback", "legacy") != "combo":
                    exit_metrics.note_trace("readCoverage", {"selected": [], "reason": "shortlist_unavailable"})
                    if purpose_task is not None:
                        purpose_task.cancel()
                    exit_metrics.set_decision_none_reason("shortlist_unavailable")
                    return self._none_result(query, timing, t0, message=reply_text("shortlistUnavailable"))
                sem = []  # Never let Chinese-only vectors select or order the fallback.
            codes = []
            for c in list(short or []) + [s.intentCode for s in sem]:
                if c in by_code and c not in codes:
                    codes.append(c)
                if len(codes) >= self.config.decision_k:
                    break
            if (short is None and not codes and llm_visible
                    and getattr(self.config, "decision_fallback", "legacy") == "combo"):
                # Reuse the scoped shortlist rows. A valid [] is not an outage.
                visible_codes = list(dict.fromkeys(row["intent_code"] for row in llm_visible))
                codes = visible_codes[:self.config.decision_k]
                timing["emptyCandidatesFallback"] = 1
                logger.info("emptyCandidatesFallback=1 count=%d visible=%d cap=%d order=visible_first "
                            "visibleBeforeScope=%d visibleAfterScope=%d",
                            len(codes), len(visible_codes), self.config.decision_k,
                            len(visible_intents), len(llm_visible))
        if phrase_hints:
            limit = self.config.decision_k
            hint_limit = min(3, max(1, limit - 1))
            codes = list(dict.fromkeys([*phrase_hints[:hint_limit], *(codes or [])]))[:limit]
        if upload_row is not None and codes is not None:
            # 粗选 / 召回只认库里的意图: 上传候选由请求带来, 放最前、在截断之内, 决策层才一定看得到 (选不选仍由模型定)
            codes = upload_first(codes, self.config.decision_k)
        if not codes:
            exit_metrics.set_decision_none_reason("decision_no_candidates")

        # ===== ② 决策: 读概率 =====
        t = time.time()
        probs = None
        fallback = None
        ask_tier = None  # 本厂先问档位; 只有 Luna 主路径 (combo) 用得上
        if codes and getattr(self.config, "decision_fallback", "legacy") == "combo":
            # Luna → 组合退路 (阿里云意图 ‖ qwen 动作/先问 → qwen 单用 → 保守先问 → 按钮), 见 fallback_combo
            options = [by_code[c] for c in codes]
            ask_tier, ask_source = resolve_ask_tier(self.config, ask_policy)
            if ask_tier is not None:
                timing["askTier" + ask_tier.name.capitalize()] = 1
                if ask_source.startswith("default"):
                    timing["askPolicyDefaulted"] = 1  # 请求没带 / 认不出档位 ⇒ 默认档 (已计数 + WARNING)
            probs = await self.decision_matcher.choose_luna(
                query, role, options, history, special_options=special,
                ask=ask_tier is not None, ask_rules=ask_tier.rules if ask_tier is not None else None)
            if probs is not None and ASK_UNAVAILABLE_KEY in probs:
                timing["lunaPredicateUnavailable"] = 1
                probs = {code: p for code, p in probs.items() if code != ASK_UNAVAILABLE_KEY} or None
            if probs is None:
                luna_reason = exit_metrics.get_luna_failure_reason()  # None = 没启用 Luna
                modes = {c: ("WRITE" if _is_write_row(by_code[c]) else "READ") for c in codes}
                fallback = await run_fallback(self.decision_matcher, query, role, options, history, modes,
                                              FallbackThresholds.from_env(),
                                              ask_policy=ask_tier.name.lower() if ask_tier else 'aggressive')
                if (timing.get("emptyCandidatesFallback") and fallback.outcome == "EXECUTE"
                        and modes.get(fallback.intent) == "WRITE"):
                    fallback.outcome = "CLARIFY"
                # This counter records the original outcome before any promotion.
                exit_metrics.record_fallback(fallback.hop, fallback.outcome, fallback.failures)
                if luna_reason is not None:
                    exit_metrics.record_luna_outcome(luna_reason, "fallback_" + fallback.hop)
        elif codes and special:
            probs = await self.decision_matcher.choose(query, role, [by_code[c] for c in codes], history,
                                                       special_options=True)
        elif codes:
            probs = await self.decision_matcher.choose(query, role, [by_code[c] for c in codes], history)
        timing["decisionMs"] = int((time.time() - t) * 1000)
        purpose = await purpose_task if purpose_task is not None else None
        if isinstance(purpose, WriteRequest):
            trace = exit_metrics.get_decision_trace()
            if trace is not None:
                trace['_decision_log'] = {
                    'probabilities': fallback.choice_probs if fallback is not None else (probs or {}),
                    'codes': codes or [], 'purpose': 'WRITE_REQUEST', 'purpose_parse': purpose_meta['parse'], 'purposeSource': purpose_meta['source'],
                    'b_available': fallback is not None and fallback.intent_source == 'aliyun',
                    'clarify_a': fallback.clarify_a if fallback is not None else None,
                    'fallback_outcome': fallback.outcome if fallback is not None else None,
                    'fallback_intent': fallback.intent if fallback is not None else None,
                    'gate': 'not_evaluated',
                }
            return self._blocked_write_result(query, timing, t0, state, purpose)
        if not special:
            purpose = None
        if fallback is not None:
            score = fallback.choice_probs.get(fallback.intent)
            if _accept_missing_action_read(fallback, by_code, purpose, luna_reason, ask_tier,
                                           fallback_accept_threshold):
                fallback.outcome = "EXECUTE"
                fallback.reason = "unavailable_action_confident_read"
                timing["fallbackUnavailableActionRead"] = 1
                exit_metrics.record_unavailable_action_read_promotion()
                # Java checks its live registry before allowing this read.
                timing["purposeReadOnly"] = 1
            logger.info("fallbackAccepted=%s provider=%s score=%s model=%s",
                        "true" if fallback.outcome == "EXECUTE" else "false",
                        getattr(fallback.choice_probs, "account", None) or fallback.intent_source, score,
                        fallback.intent_model)
        if (not probs and phrase_hints and (fallback is None or fallback.reason == "no_model_signal")
                and purpose not in (RequestPurpose.CONSULTATION, RequestPurpose.SOCIAL)):
            return None
        result = None
        if fallback is not None:
            result = self._result_from_fallback(fallback, query, by_code, visible_intents, timing, t0)
        elif probs:
            result = self._result_from_probs(probs, special, query, by_code, visible_intents, timing, t0,
                                             ask_tier=ask_tier)
        elif codes:
            exit_metrics.set_decision_none_reason(
                "decision_no_probs_" + (exit_metrics.get_luna_failure_reason() and "after_luna" or "qwen_only"))


        if (timing.get("emptyCandidatesFallback") and result and result.bestMatch
                and _is_write_row(by_code[result.bestMatch.intentCode])):
            result.bestMatch = None
            result.requiresConfirmation = True
        probabilities = fallback.choice_probs if fallback is not None else (probs or {})
        resolved = self._resolve_decision(
            result, probabilities,
            codes, by_code, query, timing, t0, state, purpose,
            purpose_enabled=special, purpose_ms=timing.get("requestPurposeMs"),
            fallback=fallback, ask_tier=ask_tier, purpose_parse=purpose_meta["parse"], purpose_source=purpose_meta["source"],
        )
        if multi_read:
            both = await self._multi_read(resolved, query, role, history, probabilities, codes, by_code,
                                          visible_intents, timing, t0, state, purpose, special, fallback, ask_tier)
            if both is not None:
                return both
        return resolved

    async def _multi_read(self, resolved, query, role, history, probabilities, codes, by_code, visible_intents,
                          timing, t0, state, purpose, purpose_enabled, fallback, ask_tier):
        """单选待澄清或默认执行有第二个可信只读候选时，问模型是否同时要几项只读数据。

        线上「10月一共生产了多少批，总产量多少公斤」: 批次数与产量分属两个只读功能, 没有一个功能两样都给,
        模型就把概率压在「以上都不是」(0.46) 上, 结果出了二选一的按钮, 一个数都没给。
        模型选中的是 ≥2 项的组合、概率够且唯一最高 ⇒ 交 Java 逐项只读执行
        (Java 再按自己的工具登记核一遍是不是只读, 逐项过权限与遮价)。
        同样门槛的单项只可纠正已有默认读，不能替代澄清或写确认。
        ⛔ 不看原话: 候选、组合、选不选都由模型给的概率定; 写意图不进组合; 「必须先问」的信号在时不问这道题。
        """
        audit = {"selected": [], "reason": "not_applicable"}
        exit_metrics.note_trace("readCoverage", audit)
        trace = exit_metrics.get_decision_trace()
        if trace and trace.get("decisionAttempts"):
            trace["decisionAttempts"][-1]["readCoverage"] = audit

        def decline(reason):
            audit["reason"] = reason
            return None

        # A capped catalog can rescue a single choice, but cannot establish
        # coverage for expanding an uncovered-language request to multiple reads.
        if timing.get("shortlistFailedNoRecall") and timing.get("emptyCandidatesFallback"):
            return decline("shortlist_unavailable")
        threshold = getattr(self.config, "multi_read_threshold", 0.0)
        if threshold <= 0 or resolved is None or state.get("purposeRestricted"):
            return decline("not_eligible")
        marks = resolved.timingMs or {}
        defaults = (resolved.bestMatch is not None and not resolved.requiresConfirmation
                    and marks.get("lunaReadWithDefaults") and ask_tier is not None)
        if not defaults and (resolved.bestMatch is not None or not resolved.requiresConfirmation):
            return decline("not_eligible")
        if any(marks.get(k) for k in ("requestPurposeUnresolved", "requestPurposeUnavailable",
                                      "requestPurposeInformation", "mergedCancel")):
            return decline("purpose_guard")
        if purpose_enabled and purpose != RequestPurpose.CURRENT:
            return decline("purpose_not_current")
        if fallback is not None and fallback.outcome == "CLARIFY" and fallback.reason == "clarify_signal":
            return decline("clarify_signal")  # 判断题说这一轮必须先问 (指代不明 / 查还是改两可 …): 真含糊的照旧问
        if (ask_tier is not None and ASK_KEY in probabilities
                and probabilities[ASK_KEY] >= ask_tier.ask_threshold):
            return decline("ask_threshold")
        model_probs = {k: v for k, v in probabilities.items() if k not in NON_INTENT_KEYS}
        ranked = sorted((c for c in (codes or []) if c in by_code and model_probs.get(c, 0.0) > 0),
                        key=lambda c: -model_probs[c])
        # Check the original pair before filtering writes. A third read cannot replace a write.
        if defaults and (len(ranked) < 2 or model_probs[ranked[1]] < ask_tier.read_threshold
                         or any(_is_write_row(by_code[c]) for c in ranked[:2])):
            return decline("no_second_read")
        reads = [c for c in ranked if not _is_write_row(by_code[c])][:multi_read_limit(self.config)]
        audit["candidates"] = reads
        if len(reads) < 2:
            return decline("insufficient_reads")
        audit["admission"] = "lunaReadWithDefaults" if defaults else "clarification"
        logger.info("intent_multi_read reason=%s reads=%s", audit["admission"], ",".join(reads))
        started = time.time()
        dist = await self.decision_matcher.read_set(query, role, [by_code[c] for c in reads], history)
        timing["multiReadMs"] = int((time.time() - started) * 1000)
        if not dist:
            timing["multiReadUnavailable"] = 1
            return decline("unavailable")
        # Check the model's complete-set choice against exactly the offered reads.
        # Invalid probabilities (including NaN) must not win by bypassing comparisons.
        if any(not 0 <= score <= 1 or any(code not in reads for code in group)
               or len(group) != len(set(group)) for group, score in dist.items()):
            timing["multiReadDeclined"] = 1
            return decline("invalid_set")
        winner = max(dist, key=dist.get)
        p = dist[winner]
        log = trace.get("_decision_log") if trace is not None else None
        readable = {"+".join(k) or "NONE": round(v, 4) for k, v in dist.items()}
        audit["probabilities"] = readable
        # 只记意图码与概率, 不记原话
        logger.info("intent_multi_read reads=%s winner=%s p=%.4f dist=%s", ",".join(reads),
                    "+".join(winner) or "NONE", p, readable)
        if isinstance(log, dict):
            log["multi_read"] = readable
        single = len(winner) == 1
        if (not winner or (single and not defaults) or p < threshold
                or any(v >= p for k, v in dist.items() if k != winner)):
            timing["multiReadDeclined"] = 1
            return decline("incomplete_or_uncertain")
        # r2 (F4): 与 bestMatch 同一份规范化 (_build_result 也这样做); 退役 / 规范化后重复 / 不在可见意图里 ⇒ 不合并
        canonical = [canonical_code(c) for c in winner]
        if (any(is_retired(c) for c in winner) or len(set(canonical)) != len(canonical)
                or any(c not in by_code for c in canonical)):
            timing["multiReadDeclined"] = 1
            return decline("invalid_set")
        winner = tuple(canonical)
        if single:
            original = resolved.bestMatch.intentCode
            if (original not in by_code or _is_write_row(by_code[original])
                    or winner[0] not in reads or _is_write_row(by_code[winner[0]])):
                return decline("invalid_set")
            if winner[0] == original:
                return decline("same_read")
        cands = [CandidateIntentDto(
            intentCode=c, intentName=by_code[c].get("intent_name") or c, intentCategory=by_code[c].get("intent_category"),
            confidence=round(float(p), 4), matchMethod=MatchMethod.LLM, description=by_code[c].get("description"),
        ) for c in winner]
        # 副本: 原来的澄清结果与 timing 共用同一个字典, 下面放弃时它必须原样 (仍带 purposeConfirmationOnly)
        multi_timing = {k: v for k, v in timing.items()
                        if k not in ("decisionNoSelection", "purposeConfirmationOnly", "decisionMultiChoiceOnly",
                                     "decisionNone")}
        multi_timing.update({"purposeReadOnly": 1, "totalMs": int((time.time() - t0) * 1000)})
        if not single:
            multi_timing.update({"multiRead": 1, "multiReadExecute": 1, "multiReadCount": len(winner)})
        result = self._build_result(query=query, top_candidates=cands, method=MatchMethod.LLM,
                                    visible_intents=visible_intents, min_confidence=0.0, timing=multi_timing)
        if result.bestMatch is None or result.bestMatch.intentCode != winner[0]:
            timing["multiReadDeclined"] = 1
            return decline("invalid_primary")
        if single:
            result.questionType = resolved.questionType
            result.timingMs["multiReadSingleOverride"] = 1
            audit.update(reason="single_override", selected=list(winner))
            if isinstance(log, dict):
                log["gate"] = "multi_read_single"
            logger.info("multiReadSingleOverride=1 from=%s to=%s p=%.4f", original, winner[0], p)
            return result
        audit.update(reason="complete_set", selected=list(winner))
        # r2 (F2): Java 不合并时回到改动前的澄清按钮 —— 按钮用的就是这份候选 (改动前那次澄清的 topCandidates)
        result.topCandidates = list(resolved.topCandidates or [])
        result.questionType = QuestionType.OPERATIONAL_COMMAND
        result.isMultiIntent = True
        result.additionalIntents = [IntentMatchInner(
            intentCode=c, intentName=by_code[c].get("intent_name") or c, confidence=round(float(p), 4),
            executionOrder=i + 2) for i, c in enumerate(winner[1:])]
        result.executionStrategy = ExecutionStrategy.PARALLEL
        if isinstance(log, dict):
            log["gate"] = "multi_read"
        return result

    def _resolve_decision(self, result, probabilities, codes, by_code, query, timing, t0, state,
                          purpose, *, purpose_enabled=True, purpose_ms=None, merged=None, fallback=None, ask_tier=None, purpose_parse="fail", purpose_source="none"):
        # Presentation candidates are not decisions. A business intent is selected
        # only when it wins the model's full distribution and actually reaches the result.
        model_probs = {k: v for k, v in probabilities.items() if k not in (ASK_KEY, ASK_UNAVAILABLE_KEY)}
        choice = max(model_probs, key=model_probs.get) if any(v > 0 for v in model_probs.values()) else None
        # Only a returned model NONE, never cancellation or a purpose restriction.
        if (result is not None and timing.get("decisionModelAbstained")
                and purpose_enabled and purpose != RequestPurpose.CURRENT):
            timing.pop("decisionModelAbstained", None)
        winner = choice
        if merged is not None and (merged.act == "NEED_CLARIFY" or timing.get("mergedClarify")):
            winner = CLARIFY_KEY
        unique_business_winner = winner in by_code and is_unique_choice_winner(winner, model_probs)
        selected = (winner if unique_business_winner and result is not None and result.bestMatch is not None
                    and result.bestMatch.intentCode == winner and result.confidence else None)
        f2_prime = (result is not None and result.bestMatch is not None and not result.requiresConfirmation
                    and fallback is not None and result.bestMatch.intentCode == fallback.intent
                    and decision_f2p_execute(probabilities, by_code, fallback, ask_tier, purpose,
                                             FallbackThresholds.from_env()))
        if f2_prime:
            selected = fallback.intent
            result.timingMs['decisionF2pExecute'] = 1
            # Java's live registry can classify additional tools as writes.
            result.timingMs['purposeReadOnly'] = 1
        trace = exit_metrics.get_decision_trace()
        if trace is not None:
            trace['_decision_log'] = {
                'probabilities': probabilities, 'codes': codes or [], 'purpose_parse': purpose_parse, 'purposeSource': purpose_source,
                'b_available': fallback is not None and fallback.intent_source == 'aliyun',
                'purpose': purpose.value if purpose is not None else ('UNAVAILABLE' if purpose_enabled else 'DISABLED'),
                'clarify_a': fallback.clarify_a if fallback is not None else None,
                'fallback_outcome': fallback.outcome if fallback is not None else None,
                'fallback_intent': fallback.intent if fallback is not None else None,
                'f2_prime': int(f2_prime),
                'gate': ('pass' if selected else 'fail:no_signal' if winner is None else
                         'fail:special_winner' if winner not in by_code else
                         'fail:tie' if not unique_business_winner else 'fail:not_selected'),
            }
            attempt = {
                "choice": choice, "selectedIntent": selected, "candidateCodes": codes,
                "probabilities": probabilities, "decisionMs": timing["decisionMs"],
                "purpose": (purpose.value if purpose is not None
                            else "UNAVAILABLE" if purpose_enabled else "DISABLED"),
                "purposeMs": purpose_ms,
            }
            if fallback is not None:
                attempt["fallbackReason"] = fallback.reason
            if merged is not None:
                attempt["understanding"] = {
                    "target": merged.target, "confidence": merged.confidence, "act": merged.act,
                    "clarifyProbability": merged.clarify_probability, "elapsedMs": timing["understandMs"],
                }
            trace.setdefault("decisionAttempts", []).append(attempt)

        if purpose_parse == "write_choice_fail":
            state["purposeRestricted"] = True
            return self._purpose_result(None, query, timing, t0)

        # purpose None = 目的这一步没出结果 (失败/空/超时/坏 JSON), 不是「判成不是当前任务」。
        unavailable_report = (purpose_enabled and purpose is None
                              and selected in PURPOSE_UNAVAILABLE_WRITE_PASS_INTENTS
                              and _is_write_row(by_code[selected]))
        # B855: fallback_combo scores cannot authorize a write handoff without purpose.
        unavailable_write_pass = unavailable_report and fallback is None
        if unavailable_report:
            from common.llm_router import ALIYUN_B_DECISION_PAIR, ALIYUN_DECISION_PAIR, DECISION_CHOICE_PAIR
            if fallback is not None:
                account = getattr(fallback.choice_probs, "account", None)
                provider = {"b": ALIYUN_B_DECISION_PAIR[0], "c": ALIYUN_DECISION_PAIR[0]}.get(
                    account, fallback.intent_source)
                model = fallback.intent_model
                timing.pop("fallbackWriteToJava", None)
            elif merged is None and self.config.decision_fallback == "combo":
                provider, model = DECISION_CHOICE_PAIR
            else:
                provider, model = ("merged" if merged else "legacy"), None
            logger.info("purposeUnavailableWriteToConfirm=%d provider=%s model=%s",
                        int(unavailable_write_pass), provider, model)
        restricted = (purpose_enabled and purpose != RequestPurpose.CURRENT
                      and not unavailable_write_pass)
        if unavailable_write_pass:
            # 可观测点: 本轮是「目的不可用 + 报工」放行, 交给 Java 写确认 (不是目的判成现在办)。
            if result.timingMs is None:
                result.timingMs = {}
            result.timingMs["purposeUnavailableWriteToConfirm"] = 1
        if restricted:
            # Keep a second purpose classification from authorizing a write on a wide retry.
            state["purposeRestricted"] = True

        # Keep a selected read on the normal permission-checked path. The
        # response mode only handles unselected requests and holds writes.
        question_type = {
            RequestPurpose.CONSULTATION: QuestionType.GENERAL_QUESTION,
            RequestPurpose.SOCIAL: QuestionType.CONVERSATIONAL,
        }.get(purpose)
        selected_read = selected is not None and not _is_write_row(by_code[selected])
        if (question_type is not None and not selected_read
                and not timing.get("mergedCancel") and not (
                    result is not None and result.conversationMessage in (CANCEL_REPLY, reply_text("cancel")))):
            answer = self._none_result(query, timing, t0)
            answer.questionType = question_type
            answer.conversationMessage = None
            answer.timingMs["requestPurposeConsultation" if purpose == RequestPurpose.CONSULTATION
                            else "requestPurposeSocial"] = 1
            return answer

        if result is not None and purpose == RequestPurpose.CURRENT:
            result.questionType = QuestionType.OPERATIONAL_COMMAND
        if result is not None and timing.get("decisionNone"):
            return result

        if selected is None:
            if result is None and not restricted and (merged is not None or not purpose_enabled):
                return None  # Keep the configured fallback path on an unavailable matcher.
            # Fallback's explicit ask signal has already passed its own threshold.
            # Its Choice distribution ranks buttons independently of the winning label.
            fallback_asks = (fallback is not None and fallback.outcome == "CLARIFY"
                             and fallback.reason == "clarify_signal")
            if (result is not None and result.requiresConfirmation
                    and (fallback_asks or winner not in (None, NONE_KEY))):
                candidates = [c for c in result.topCandidates if c.confidence and model_probs.get(c.intentCode, 0) > 0]
                parent_buttons = purpose == RequestPurpose.UNRESOLVED and bool(timing.get("decisionClarify"))
                if len(candidates) >= 2 and (not restricted or parent_buttons):
                    clarification = self._none_result(query, timing, t0)
                    clarification.conversationMessage = None
                    clarification.requiresConfirmation = True
                    clarification.topCandidates = candidates
                    clarification.timingMs["purposeConfirmationOnly"] = 1
                    clarification.timingMs["decisionMultiChoiceOnly"] = 1
                    # Preserve both model signals: the ask predicate still owns the
                    # clarification, but a decisive NONE vote can try grounded KB first.
                    if (purpose == RequestPurpose.CURRENT and fallback_asks
                            and winner == NONE_KEY and model_probs.get(NONE_KEY, 0) >= 0.5
                            and is_unique_choice_winner(NONE_KEY, model_probs)):
                        clarification.timingMs["kbClarificationNoneWinner"] = 1
                    if restricted:
                        clarification.timingMs["requestPurposeUnresolved"] = 1
                        clarification.timingMs["purposeUnresolvedButtons"] = 1
                    return clarification
            if restricted:
                return self._purpose_result(purpose, query, timing, t0)
            if codes:
                timing["decisionNoSelection"] = 1
                clarification = self._none_result(query, timing, t0)
                clarification.conversationMessage = None
                clarification.requiresConfirmation = True
                clarification.clarificationQuestion = reply_text("askWhat")
                # A model abstention remains an abstention: offer its ranked business
                # alternatives for an explicit user choice, never execute one here.
                ranked = sorted((c for c in codes if c in by_code and model_probs.get(c, 0.0) > 0),
                                key=lambda c: -model_probs.get(c, 0.0))[:5]
                clarification.topCandidates = [CandidateIntentDto(
                    intentCode=c, intentName=by_code[c].get("intent_name") or c,
                    intentCategory=by_code[c].get("intent_category"),
                    confidence=float(model_probs.get(c, 0.0)),
                    matchMethod=MatchMethod.LLM, description=by_code[c].get("description"),
                ) for c in ranked]
                lookup_names = [by_code[c].get("intent_name") or c for c in ranked
                                if not _is_write_row(by_code[c])][:3]
                if lookup_names:
                    clarification.clarificationQuestion = reply_text("lookupOptions", names=join_names(lookup_names))
                if ranked:
                    clarification.timingMs["purposeConfirmationOnly"] = 1
                    # B643: the model's own vote was "none of these functions" (NONE is the
                    # unique winner of the full distribution) and nothing was selected. Let
                    # grounded KB try before the ranked alternatives are offered; on a KB
                    # no-basis outcome Java states that instead of listing them.
                    if (purpose == RequestPurpose.CURRENT and winner == NONE_KEY
                            and is_unique_choice_winner(NONE_KEY, model_probs)):
                        clarification.timingMs["kbClarificationNoneWinner"] = 1
                return clarification
            return result

        if not restricted:
            return result
        if _is_write_row(by_code[selected]):
            held = self._purpose_result(purpose, query, timing, t0)
            held.topCandidates = result.topCandidates[:1]
            held.timingMs["purposeConfirmationOnly"] = 1
            return held
        result.topCandidates = [c for c in result.topCandidates if not _is_write_row(by_code[c.intentCode])]
        # Java has the live tool registry, which may mark additional intents as write.
        result.timingMs["purposeReadOnly"] = 1
        return result

    @staticmethod
    def _wants_wide_retry(result: Optional[IntentMatchResultDto]) -> bool:
        """收窄后的结论是否该用全部意图重判: 没答出来 / 以上都不是 / 先问清楚 (按钮澄清) ⇒ 是;
        直接办 ⇒ 否; 说话目的不是「现在办」或明确取消 ⇒ 否 (那与候选是哪些无关)。"""
        if result is None:
            return True
        timing = result.timingMs or {}
        if any(timing.get(k) for k in ("mergedCancel", "decisionNoSelection", "requestPurposeInformation", "requestPurposeUnresolved",
                                       "requestPurposeUnavailable")):
            return False
        return result.bestMatch is None or bool(result.requiresConfirmation)

    async def _match_merged(self, query, factoryId, businessType, role, visible_intents, history,
                            retriever, by_code, timing, t0, state,
                            llm_visible: Optional[List[Dict[str, Any]]] = None,
                            upload_row: Optional[Dict[str, Any]] = None,
                            write_options: Optional[Dict[str, str]] = None) -> Optional[IntentMatchResultDto]:
        """合并理解 (1 次) → 只在需要时 Choice (第 2 次)。返回 None = 合并输出不可用, 调用方走分开调用。

        Choice 触发条件 (INTENT-DISTILL E, 门槛来由见 config / PR 回执):
          - 本轮要先问 (clarify_probability >= decision_clarify_threshold): 按钮要真实概率排序;
          - 没有 target, 或 target 把握 < decision_choice_below。
        「给出了 alternatives」**不**触发: 开发集上它几乎每轮都有 (ORDER_LIST 旁边总挂着 ORDER_STATUS),
        触发后 Choice 的分布很平、过不了 0.8 自动门槛, 72% 的轮次变成多余的澄清。
        调了 Choice 且不是先问: Choice 首选 == 合并 target ⇒ 两个独立判断一致, 执行; 否则按原 Choice 规则
        (以上都不是 / 先问清楚 / 置信不够出按钮)。
        其余轮次直接按合并输出的 target 交给 Java; 权限过滤 / 读写判定 / 参数落地校验仍在 Java 侧照旧执行。
        """
        t = time.time()
        sem_task = asyncio.ensure_future(retriever.match(query, factoryId=factoryId, businessType=businessType))
        # llm_visible: 按业务域缩小后给提示词的候选 (PR-4); 没给 = 全部可见意图
        u = await self.decision_matcher.understand(query, role, llm_visible if llm_visible is not None else visible_intents,
                                                   history, **({"write_options": write_options}
                                                               if write_options is not None else {}))
        timing["understandMs"] = int((time.time() - t) * 1000)
        if u is None:
            sem_task.cancel()
            return None
        try:
            sem = await sem_task
        except Exception as ex:  # noqa: BLE001
            logger.warning("decision: candidate retrieval failed: %s", ex)
            sem = []
        timing["merged"] = 1
        timing["mergedAct"] = DIALOGUE_ACTS.index(u.act)
        timing["mergedConfidence"] = int(round(u.confidence * 1000))
        timing["mergedClarifyP"] = int(round(u.clarify_probability * 1000))

        codes: List[str] = []
        for c in ([u.target] if u.target in by_code else []) + list(u.candidates) + list(u.alternatives) + [s.intentCode for s in sem]:
            if c in by_code and c not in codes:
                codes.append(c)
            if len(codes) >= self.config.decision_k:
                break
        if upload_row is not None and codes:
            codes = upload_first(codes, self.config.decision_k)  # 与分开调用同一保证: 上传候选放最前、在截断之内
        timing["decisionMs"] = timing["understandMs"]
        if u.write_request is not None and u.act != "CANCEL":
            trace = exit_metrics.get_decision_trace()
            if trace is not None:
                trace['_decision_log'] = {'probabilities': {}, 'codes': codes, 'purpose': 'WRITE_REQUEST',
                                          'purpose_parse': 'strict', 'purposeSource': 'generative'}
            return self._blocked_write_result(query, timing, t0, state, u.write_request)

        def finish(result, probabilities):
            return self._resolve_decision(result, probabilities, codes, by_code, query, timing, t0, state,
                                          u.purpose, purpose_ms=timing["understandMs"], merged=u,
                                          purpose_parse="strict", purpose_source="generative")

        if u.act == "CANCEL":
            timing["mergedCancel"] = 1
            return finish(self._none_result(query, timing, t0, reply_text("cancel")), {})
        if not codes:
            return finish(None, {})
        clarify = u.act == "NEED_CLARIFY" or u.clarify_probability >= self.config.decision_clarify_threshold
        need_choice = (clarify or u.target not in by_code or u.confidence < self.config.decision_choice_below)
        evidence = {u.target: u.confidence} if u.target in by_code else {}
        if need_choice:
            started = time.time()
            probs = await self.decision_matcher.choose(query, role, [by_code[c] for c in codes], history,
                                                       special_options=True)
            timing["decisionMs"] += int((time.time() - started) * 1000)
            timing["choiceCalled"] = 1
            if not probs:
                return finish(None, {})
            evidence = probs
            if clarify:
                timing["mergedClarify"] = 1
                ranked = {k: v for k, v in probs.items() if k not in NON_INTENT_KEYS}
                ranked[CLARIFY_KEY] = 1.0  # Choice ranks buttons for the explicit merged clarification.
                return finish(self._result_from_probs(ranked, True, query, by_code, visible_intents, timing, t0), probs)
            if max(probs, key=probs.get) != u.target:
                return finish(self._result_from_probs(probs, True, query, by_code, visible_intents, timing, t0), probs)
            timing["choiceAgrees"] = 1
        else:
            timing["choiceSkipped"] = 1
        row = by_code[u.target]
        cand = CandidateIntentDto(
            intentCode=u.target, intentName=row.get("intent_name") or u.target,
            intentCategory=row.get("intent_category"), confidence=round(float(u.confidence), 4),
            matchMethod=MatchMethod.LLM, description=row.get("description"),
        )
        timing["totalMs"] = int((time.time() - t0) * 1000)
        result = self._build_result(query=query, top_candidates=[cand], method=MatchMethod.LLM,
                                    visible_intents=visible_intents, min_confidence=0.0, timing=timing)
        return finish(result, evidence)

    def _blocked_write_result(self, query, timing, t0, state, write_request):
        state["purposeRestricted"] = True  # A wider read catalog cannot make this operation executable.
        exit_metrics.note_trace("requestPurpose", "WRITE_REQUEST")
        timing["totalMs"] = int((time.time() - t0) * 1000)
        result = IntentMatchResultDto.empty(userInput=query)
        result.matchMethod = MatchMethod.LLM
        result.timingMs = timing
        result.readOnlyWriteRequest = ReadOnlyWriteRequestDto(intentCode=write_request.intent_code)
        return result

    @staticmethod
    def _purpose_result(purpose: Optional[RequestPurpose], query: str, timing: Dict[str, int],
                        t0: float) -> Optional[IntentMatchResultDto]:
        """purpose != CURRENT ⇒「先问清楚」的结论; CURRENT ⇒ None。分开调用与合并调用共用这一份。"""
        if purpose == RequestPurpose.CURRENT:
            return None
        result = IntentMatchResultDto.empty(userInput=query)
        result.matchMethod = MatchMethod.LLM
        # Java recognizes this as an explicit no-business-action conclusion,
        # rather than falling back to its legacy keyword/vector guesses.
        timing["decisionNone"] = 1
        if purpose == RequestPurpose.INFORMATION_ONLY:
            timing["requestPurposeInformation"] = 1
            result.requiresConfirmation = True
            result.clarificationQuestion = reply_text("howToOrDoNow")
        else:
            if purpose is None:
                logger.info("ai_cannot_confirm reason=purpose_unavailable")
            timing["requestPurposeUnresolved" if purpose is not None else "requestPurposeUnavailable"] = 1
            result.requiresConfirmation = True
            result.clarificationQuestion = reply_text("discussOrDo" if purpose is not None else "purposeUnavailable")
        timing["totalMs"] = int((time.time() - t0) * 1000)
        result.timingMs = timing
        return result

    def _none_result(self, query: str, timing: Dict[str, int], t0: float,
                     message: Optional[str] = None) -> IntentMatchResultDto:
        timing["decisionNone"] = 1
        timing["totalMs"] = int((time.time() - t0) * 1000)
        result = IntentMatchResultDto.empty(userInput=query)
        result.matchMethod = MatchMethod.LLM
        result.conversationMessage = reply_text("none") if message is None else message
        result.timingMs = timing
        return result

    def _result_from_probs(self, probs: Dict[str, float], special: bool, query: str, by_code: Dict[str, Any],
                           visible_intents: List[Dict[str, Any]], timing: Dict[str, int],
                           t0: float, ask_tier: Optional[AskTier] = None) -> IntentMatchResultDto:
        """Choice 概率 -> 结论 (以上都不是 / 先问清楚 / 置信不够出按钮 / 执行)。两条路径共用。"""
        probs = dict(probs)
        p_none = float(probs.pop(NONE_KEY, 0.0) or 0.0)
        p_clarify = float(probs.pop(CLARIFY_KEY, 0.0) or 0.0)
        p_ask = probs.pop(ASK_KEY, None)
        ranked = sorted(probs.items(), key=lambda kv: -kv[1])
        top_real = ranked[0][1] if ranked else 0.0
        if special:
            timing["decisionNoneP"] = int(round(p_none * 1000))
            timing["decisionClarifyP"] = int(round(p_clarify * 1000))
        # 「以上都不是」最大且过半 → 明确判无对应功能: 不执行、不回落旧路径猜一个 (Java 认 decisionNone)
        if special and p_none >= 0.5 and p_none > top_real and p_none >= p_clarify:
            timing["decisionModelAbstained"] = 1
            return self._none_result(query, timing, t0)
        # 「需要先问清楚」最大 → 一律出按钮 (不管真实第一名的概率是多少)
        auto_threshold = self.config.decision_auto_threshold
        # 12-15: 「要不要先问」那一次调用没回来 (背压 / 超时), 但 Luna 的选择题已经有结果。
        # 只读目标、选择题自己的「需要先问清楚」低于本厂先问门槛、首选过只读门槛并且领先第二名够多 (两条都要, 比判断题在手时更严) ⇒ 按默认值办,
        # 并打 purposeReadOnly 让 Java 按工具声明再核一次只读。⛔ 写 / 删 / 审批目标不走这里: 判断题没回来照旧先问。
        ask_missing_read = False
        if special and ask_tier is not None and p_ask is None and ranked:
            first_code, first_p = ranked[0]
            runner_up = ranked[1][1] if len(ranked) > 1 else 0.0
            first_row = by_code.get(first_code)
            ask_missing_read = (
                first_row is not None and not _is_write_row(first_row)
                and first_p > p_clarify and first_p > p_none and first_p > runner_up
                and p_clarify < ask_tier.ask_threshold
                and first_p >= ask_tier.read_threshold and first_p - runner_up >= ask_tier.margin
            )
        if ask_missing_read:
            timing["lunaAskMissingRead"] = 1
            timing["purposeReadOnly"] = 1
            auto_threshold = 0.0
        force_clarify = (bool(timing.get("lunaPredicateUnavailable")) and not ask_missing_read) or (
            special and p_clarify > top_real and p_clarify >= p_none
        )
        if p_ask is not None and ranked and ask_tier is not None:
            # Luna 判断题在手: 先问 / 按默认直接办 / 写确认卡; 门槛按本厂档位 (ai/ask_policy.py)
            timing["lunaPolicyV3"] = 1
            timing["lunaAskP"] = int(round(float(p_ask) * 1000))
            top_code, p_top = ranked[0]
            p_second = ranked[1][1] if len(ranked) > 1 else 0.0
            if float(p_ask) >= ask_tier.ask_threshold:
                timing["lunaAsk"] = 1
                force_clarify = True
            elif not force_clarify:
                if _is_write_row(by_code[top_code]):
                    go = p_top >= ask_tier.write_threshold and p_top >= p_clarify
                    timing["lunaWriteToConfirm" if go else "lunaWriteWeak"] = 1
                    if not go and p_second > 0.0 and p_top - p_second < ask_tier.margin:
                        timing["lunaWriteNearTie"] = 1
                else:
                    go = p_top >= ask_tier.read_threshold or p_top - p_second >= ask_tier.margin
                    timing["lunaReadWithDefaults" if go else "lunaTwoWay"] = 1
                if go:
                    auto_threshold = 0.0  # 只把首选交给 Java: 读按默认执行并写明默认, 写一律走确认卡
                else:
                    force_clarify = True
        if force_clarify:
            timing["decisionClarify"] = 1
        min_confidence = 1.01 if force_clarify else auto_threshold
        if round(float(top_real), 4) < min_confidence:
            # 同分按钮按意图码排序。是否直接执行仍用原始模型顺序判断。
            ranked.sort(key=lambda kv: (-kv[1], kv[0]))
        candidates = []
        for i, (code, p) in enumerate(ranked[:5]):
            if i >= 2 and p < 0.03:  # 澄清按钮至少两个, 其余只留有分量的
                break
            row = by_code[code]
            candidates.append(CandidateIntentDto(
                intentCode=code, intentName=row.get("intent_name") or code,
                intentCategory=row.get("intent_category"), confidence=round(float(p), 4),
                matchMethod=MatchMethod.LLM, description=row.get("description"),
            ))
        timing["totalMs"] = int((time.time() - t0) * 1000)
        # ③ 置信不够 → requiresConfirmation=true, Java 走 buildClarificationResponse 出候选按钮
        return self._build_result(query=query, top_candidates=candidates, method=MatchMethod.LLM,
                                  visible_intents=visible_intents,
                                  min_confidence=min_confidence,
                                  timing=timing)

    def _result_from_fallback(self, fb: FallbackDecision, query: str, by_code: Dict[str, Any],
                              visible_intents: List[Dict[str, Any]], timing: Dict[str, int],
                              t0: float) -> IntentMatchResultDto:
        """退路结论 -> 结果。EXECUTE 交给 Java 一个选中意图; CLARIFY / 没信号出按钮 (requiresConfirmation)。

        写目标 (decide_v3 的 write_to_confirm) 与读目标一样只交一个意图给 Java, 不在这里转按钮
        (AI-DECISION-FIX4-1130: 转按钮让「我要报工」拿不到 Java 的工序追问 / 写确认卡, viewer 也拿不到 NO_PERMISSION)。
        「交给 Java」不等于写入: Java 执行期先过意图权限闸 (无权 ⇒ NO_PERMISSION), 写意图再出显式写确认卡,
        未确认不调写工具; 缺字段由 Java 写流程追问。弱写目标在 act 判「要先问」时仍是 CLARIFY。
        """
        timing.update(fb.timing)
        timing["fallbackHop"] = HOPS.index(fb.hop) + 1  # 1 combo / 2 qwen_only / 3 intent_ask / 4 buttons
        for side in sorted(fb.failures):
            timing["fallbackFail_" + side] = 1
        if fb.clarify_p is not None:
            timing["fallbackClarifyP"] = int(round(fb.clarify_p * 1000))
        if fb.act in DIALOGUE_ACTS:
            timing["fallbackAct"] = DIALOGUE_ACTS.index(fb.act)
        if fb.outcome == "NONE":
            if fb.reason == "choice_none" and fb.choice_probs and max(fb.choice_probs, key=fb.choice_probs.get) == NONE_KEY:
                timing["decisionModelAbstained"] = 1
            return self._none_result(query, timing, t0, reply_text("cancel" if fb.reason == "act_cancel" else "none"))
        if fb.outcome == "EXECUTE" and fb.intent in by_code:
            row = by_code[fb.intent]
            if _is_write_row(row):
                timing["fallbackWriteToJava"] = 1
            cand = CandidateIntentDto(
                intentCode=fb.intent, intentName=row.get("intent_name") or fb.intent,
                intentCategory=row.get("intent_category"),
                confidence=round(float(fb.intent_probs.get(fb.intent, 0.0)), 4),
                matchMethod=MatchMethod.LLM, description=row.get("description"),
            )
            timing["totalMs"] = int((time.time() - t0) * 1000)
            ranked = [cand]
            if fb.intent in CONTINUATION_INTENTS:
                # CONTINUE-RESUME-1215: 选中的是「继续上一件事」时把模型排在它后面的几件事也带回去 —— Java 要看
                # 紧跟着的是不是被挂起的那个任务 (是则回到那个任务, 不是重查上一次查询)。只带意图码和模型给的分。
                for code, p in sorted(fb.intent_probs.items(), key=lambda kv: -kv[1]):
                    if len(ranked) >= 5:
                        break
                    if code != fb.intent and code in by_code and isinstance(p, (int, float)) and p > 0:
                        other = by_code[code]
                        ranked.append(CandidateIntentDto(
                            intentCode=code, intentName=other.get("intent_name") or code,
                            intentCategory=other.get("intent_category"), confidence=round(float(p), 4),
                            matchMethod=MatchMethod.LLM, description=other.get("description")))
            return self._build_result(query=query, top_candidates=ranked, method=MatchMethod.LLM,
                                      visible_intents=visible_intents, min_confidence=0.0, timing=timing)
        if fb.hop == "buttons":
            timing["fallbackNoSignal"] = 1
        codes: List[str] = []
        for c in ([fb.intent] if fb.intent else []) + list(fb.top):
            if c in by_code and c not in codes:
                codes.append(c)
        candidates = []
        for c in codes[:5]:
            row = by_code[c]
            candidates.append(CandidateIntentDto(
                intentCode=c, intentName=row.get("intent_name") or c, intentCategory=row.get("intent_category"),
                confidence=round(float(fb.intent_probs.get(c, 0.0)), 4),
                matchMethod=MatchMethod.LLM, description=row.get("description"),
            ))
        timing["decisionClarify"] = 1
        timing["totalMs"] = int((time.time() - t0) * 1000)
        return self._build_result(query=query, top_candidates=candidates, method=MatchMethod.LLM,
                                  visible_intents=visible_intents, min_confidence=1.01, timing=timing)

    async def _rerank_candidates(self, query, factoryId, businessType, retriever, by_code, timing):
        """向量 Top-N → 重排 → 前 K 个意图码; 任何一步拿不到结果 → None (调用方走 LLM 粗选)。"""
        t = time.time()
        try:
            pool = await retriever.match(query, factoryId=factoryId, businessType=businessType,
                                         top_k=self.config.rerank_pool_k)
        except Exception as ex:  # noqa: BLE001
            logger.warning("decision: rerank pool retrieval failed: %s", ex)
            pool = []
        pool_codes = [c.intentCode for c in pool if c.intentCode in by_code]
        scores = None
        if pool_codes:
            # 文档格式与训练时逐字一致: intent_text (名称：说明 常见说法) 截到 120 字
            docs = [intent_text(by_code[c])[:120] for c in pool_codes]
            scores = await self.rerank_client.scores(query, docs)
        timing["rerankMs"] = int((time.time() - t) * 1000)
        if not scores:
            timing["rerankFallback"] = 1
            return None
        timing["rerankOk"] = 1
        ranked = [c for c, _ in sorted(zip(pool_codes, scores), key=lambda kv: -kv[1])]
        return ranked[: self.config.rerank_top_k]

    async def _match_legacy(
        self,
        query: str,
        factoryId: str,
        businessType: str,
        userId: str,
        role: str,
        visible_intents: List[Dict[str, Any]],
        history: List[Dict[str, Any]],
        min_confidence: float,
        enable_llm: bool = True,
    ) -> IntentMatchResultDto:
        """Run stages 5-8 short-circuit, return Java-shaped result.

        β: if a semantic_router was provided, runs pre-stage routing first and
        honors its decision (DIRECT_EXECUTE / NEED_RERANKING / NEED_FULL_LLM).
        Without a router, behaves identically to α.
        """
        t0 = time.time()
        timing: Dict[str, int] = {}

        # ===== β Stage 0: SemanticRouter (optional) =====
        router_candidates = []
        if self.semantic_router is not None:
            t_router = time.time()
            try:
                decision = await self.semantic_router.route(
                    query=query, visible_intents=visible_intents,
                    factoryId=factoryId, businessType=businessType,
                )
            except Exception:
                logger.exception("SemanticRouter failed, falling through to all stages")
                decision = None
            timing["routerMs"] = int((time.time() - t_router) * 1000)

            # β F2 fix (I1): surface OOD signal via timingMs side-channel.
            # Cannot add a 20th top-level field (would break F999/F001 byte-shape).
            # timingMs is Map<String,Long> in Java (Jackson tolerates extras) and
            # the contract test strips timingMs via VOLATILE_KEYS, so adding a
            # key here is golden-safe. Only emit when ood_detected=True so the
            # default-path response stays clean.
            if decision is not None and decision.ood_detected:
                timing["oodDetected"] = 1

            if decision is not None and decision.method != "NEED_FULL_LLM":
                router_candidates = decision.candidates

        # ===== Stage 5 SEMANTIC =====
        t_stage_start = time.time()
        try:
            sem_candidates = await self.semantic_matcher.match(
                query, factoryId=factoryId, businessType=businessType
            )
        except Exception:
            logger.exception("Stage 5 SEMANTIC failed, treating as empty")
            sem_candidates = []
        timing["semanticMs"] = int((time.time() - t_stage_start) * 1000)

        # ===== Stage 6 CLASSIFIER =====
        t_stage_start = time.time()
        try:
            cls_candidates = await self.classifier_matcher.match(
                query, factoryId=factoryId, businessType=businessType
            )
        except Exception:
            logger.exception("Stage 6 CLASSIFIER failed, treating as empty")
            cls_candidates = []
        timing["classifierMs"] = int((time.time() - t_stage_start) * 1000)

        # ===== Stage 7 FUSION =====
        if cls_candidates and not sem_candidates and not router_candidates:
            fused = fusion_module.fuse([], cls_candidates)
            if fusion_module.is_strong_signal(fused):
                logger.info(
                    "Stage 7 FUSION short-circuit (confidence=%.3f)",
                    fused[0].confidence,
                )
                timing["totalMs"] = int((time.time() - t0) * 1000)
                fused = self._apply_calibration(fused, factoryId)
                return self._build_result(
                    query=query,
                    top_candidates=fused,
                    method=MatchMethod.FUSION,
                    visible_intents=visible_intents,
                    min_confidence=min_confidence,
                    timing=timing,
                )

        # ===== Stage 8 LLM =====
        if enable_llm:
            # β C2: pick LLM tier (cheap/expensive) before stage 8
            tier = None
            if self.llm_tier_selector is not None:
                try:
                    tier = await self.llm_tier_selector.select(query=query)
                except Exception:
                    logger.exception("LlmTierSelector failed, llm_matcher uses default tier")
                    tier = None

            # β C5: RAG retrieval + evaluation, inject HIGH/MEDIUM cases into LLM prompt
            rag_cases = []
            if self.rag_retriever is not None and self.rag_evaluator is not None:
                try:
                    cases = await self.rag_retriever.retrieve(
                        query=query, factory_id=factoryId, top_k=5,
                    )
                    quality = self.rag_evaluator.evaluate(cases)
                    from ai.rag.evaluator import RAGQuality
                    if quality in (RAGQuality.HIGH, RAGQuality.MEDIUM):
                        rag_cases = cases
                        logger.info("RAG quality=%s, injecting %d cases", quality, len(cases))
                    else:
                        logger.debug("RAG quality=%s (UNRELIABLE), skipping", quality)
                except Exception:
                    logger.exception("RAG failed, continuing without enrichment")

            t_stage_start = time.time()
            try:
                llm_candidates = await self.llm_matcher.match(
                    query, visible_intents=visible_intents, history=history,
                    tier=tier, rag_cases=rag_cases,
                )
            except Exception:
                logger.exception("Stage 8 LLM failed, treating as empty")
                llm_candidates = []
            timing["llmMs"] = int((time.time() - t_stage_start) * 1000)

            if llm_candidates:
                logger.info(
                    "Stage 8 LLM result: %s @ %.3f",
                    llm_candidates[0].intentCode,
                    llm_candidates[0].confidence,
                )
                timing["totalMs"] = int((time.time() - t0) * 1000)
                llm_candidates = self._apply_calibration(llm_candidates, factoryId)
                return self._build_result(
                    query=query,
                    top_candidates=llm_candidates,
                    method=MatchMethod.LLM,
                    visible_intents=visible_intents,
                    min_confidence=min_confidence,
                    timing=timing,
                )

        timing["totalMs"] = int((time.time() - t0) * 1000)
        visible_codes = {row["intent_code"] for row in visible_intents}
        hints = [candidate for candidate in (sem_candidates or router_candidates)
                 if not is_retired(candidate.intentCode) and canonical_code(candidate.intentCode) in visible_codes]
        if hints:
            return IntentMatchResultDto(
                userInput=query, confidence=0.0, matchMethod=MatchMethod.NONE, requiresConfirmation=True,
                topCandidates=hints[:3], timingMs={**timing, "catalogHintsOnly": 1},
            )
        logger.info("All stages 5-8 returned empty for query=%r", query[:80])
        result = IntentMatchResultDto.empty(userInput=query)
        result.timingMs = timing
        return result

    def _apply_calibration(self, candidates, factory_id):
        """β: calibrate each candidate's confidence per (matcher, factory_id) coef.
        If calibrator is None, return unchanged. If scorer is set, re-rank by combined score."""
        if self.calibrator is None:
            return candidates
        for c in candidates:
            method_name = c.matchMethod.value if c.matchMethod else "NONE"
            c.confidence = self.calibrator.calibrate(
                raw=c.confidence, matcher=method_name, factory_id=factory_id,
            )
        if self.scorer is not None:
            candidates.sort(
                key=lambda c: -self.scorer.score(
                    calibrated_confidence=c.confidence,
                    matched_keyword_count=len(c.matchedKeywords or []),
                    priority=80,
                    confidence_boost=0.0,
                ),
            )
        return candidates

    def _build_result(
        self,
        query: str,
        top_candidates: List[CandidateIntentDto],
        method: MatchMethod,
        visible_intents: List[Dict[str, Any]],
        min_confidence: float,
        timing: Dict[str, int],
    ) -> IntentMatchResultDto:
        """Build full IntentMatchResultDto from top candidates.

        Populates all 19 top-level fields per Java IntentMatchResult shape.
        Falls back to IntentMatchResultDto.empty() if top_candidates is empty
        (defensive — should not happen on the matched path).
        """
        # I2 fix: filter candidates to visible scope (info-leak prevention).
        # Classifier (stage 6) returns predictions for any trained intent_code,
        # including codes outside this user's factory/business scope. Strip them
        # before they reach topCandidates / bestMatch, otherwise an out-of-scope
        # code can leak via topCandidates[0].intentCode even when bestMatch is
        # None (the downstream meta lookup already filters bestMatch).
        visible_codes = {i.get("intent_code") for i in visible_intents}
        normalized_candidates = []
        for candidate in top_candidates:
            if is_retired(candidate.intentCode):
                continue
            candidate.intentCode = canonical_code(candidate.intentCode)
            if candidate.intentCode in visible_codes:
                normalized_candidates.append(candidate)
        top_candidates = normalized_candidates

        if not top_candidates:
            result = IntentMatchResultDto.empty(userInput=query)
            result.timingMs = timing
            return result

        top1 = top_candidates[0]
        top1_conf = top1.confidence or 0.0

        # Find full config row for top1 → convert via row_to_dto for byte-shape
        # parity with Java AIIntentConfig serialization.
        meta = next(
            (i for i in visible_intents if i.get("intent_code") == top1.intentCode),
            None,
        )
        best_match: Optional[AIIntentConfigDto] = (
            row_to_dto(meta) if meta else None
        )

        # Strong signal: confidence >= 0.7 AND (only 1 candidate OR top1-top2
        # gap > 0.3). Mirrors Java IntentMatchResult.isStrongSignal heuristic.
        is_strong = False
        if top1_conf >= 0.7:
            if len(top_candidates) < 2:
                is_strong = True
            else:
                top2_conf = top_candidates[1].confidence or 0.0
                gap = top1_conf - top2_conf
                is_strong = gap > 0.3

        # requiresConfirmation: top1 confidence below caller's threshold →
        # caller (Java side) should ask user to confirm/disambiguate.
        requires_confirmation = top1_conf < min_confidence

        return IntentMatchResultDto(
            bestMatch=best_match,
            topCandidates=top_candidates[:5],  # cap to top-5 for response
            confidence=top1_conf,
            matchMethod=method,
            matchedKeywords=top1.matchedKeywords or [],
            isStrongSignal=is_strong,
            requiresConfirmation=requires_confirmation,
            clarificationQuestion=None,  # Java side generates dynamically
            userInput=query,
            actionType=ActionType.QUERY,  # default; Java may infer better
            targetEntity=None,
            sessionId=None,
            conversationMessage=None,
            isMultiIntent=False,
            additionalIntents=None,
            executionStrategy=None,
            timingMs=timing,
            preprocessedQuery=None,
        )


__all__ = ["Orchestrator"]
