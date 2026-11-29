package com.cretas.aims.service.impl;

import com.cretas.aims.config.IntentKnowledgeBase;

import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.dto.intent.IntentFeedbackRequest;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.MultiIntentResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationTurn;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.cretas.aims.service.conversation.ConversationStateService;
import com.cretas.aims.service.execution.ClarificationCandidateService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.IntentFeedbackLearningService;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import com.cretas.aims.service.intent.RestaurantClarificationInputGuard;
import com.cretas.aims.service.intent.RoleAwareIntentRepicker;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * AI Intent Service Facade
 *
 * Thin delegation layer that preserves the AIIntentService interface contract.
 * All business logic has been refactored into 6 focused sub-services:
 *
 * 1. IntentRecognitionPipelineService  - orchestrates the recognition flow
 * 2. PhraseMatchingService             - exact/phrase/regex/keyword matching
 * 3. SemanticMatchingService           - embedding/classifier/router/RAG
 * 4. IntentScoringService              - parallel scoring, LLM reranking/fallback
 * 5. IntentConfigManagementService     - CRUD, permissions, quota, cache
 * 6. IntentFeedbackLearningService     - feedback recording, auto-learning
 *
 * The pipeline service internally uses services 2-4 for recognition.
 * This facade only needs to inject the pipeline, config management, and feedback services.
 *
 * @author Cretas Team
 * @version 2.0.0 (Facade pattern refactoring)
 * @since 2025-12-31
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AIIntentServiceImpl implements AIIntentService {

    private final IntentRecognitionPipelineService pipelineService;
    private final IntentConfigManagementService configService;
    private final IntentFeedbackLearningService feedbackService;
    /**
     * P4 Task 4.3: optional conversation context service.
     * Non-final so Spring can inject it independently of @RequiredArgsConstructor.
     * required=false ensures existing tests without a Redis bean still work.
     */
    @Autowired(required = false)
    private ConversationStateService conversationStateService;
    /**
     * Phase 2B-α (T20): optional Python AI matcher client.
     * required=false so existing tests + production-without-Python-deployed still work.
     * Activates only when {@link #usePythonMatcher} is true.
     */
    @Autowired(required = false)
    private PythonAiMatcherClient pythonClient;

    /** 发给 Python 识别 (可能回落到大模型) 的原话与历史先脱敏; 单测直接 new 本类时用默认实例。 */
    @Autowired
    private com.cretas.aims.service.consent.LlmEgressGuard llmEgressGuard =
            com.cretas.aims.service.consent.LlmEgressGuard.standalone();

    static final String PYTHON_MATCH_EGRESS_SITE = "intent-python-match";

    /**
     * Phase 2B-α (T20): optional in-process LRU cache for Python results.
     * Cache hit short-circuits both the Python HTTP call AND the legacy pipeline.
     * required=false so unit tests that don't load the cache bean still work.
     */
    @Autowired(required = false)
    private IntentResultCache intentResultCache;
    @Autowired(required = false)
    private com.cretas.aims.service.intent.AiLevelIntentCachePolicy levelCachePolicy;

    /**
     * spec §8.2 识别层候选过滤器。required=false 以免裸构造的单测被迫提供。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.intent.IntentAccessModeFilter accessModeFilter;

    @Autowired(required = false)
    @Lazy
    private ClarificationCandidateService clarificationCandidates;

    /**
     * 2026-10-07: 选中的意图执行门会拒绝这个人时, 在他能用的读意图里按同一句话重选
     * (仓库员「查库存」被短语表选成库存报表 → 没权限)。三个来源 (缓存 / Python / 旧管线) 的出口都过它。
     * required=false 以免裸构造的单测被迫提供。
     */
    @Autowired(required = false)
    private RoleAwareIntentRepicker roleRepicker;

    /**
     * 本厂 AI 先问档位 (Steve 2026-11-14): 随 Python 识别请求下发。required=false 以免裸构造的单测被迫提供;
     * 为 null 时不带档位, Python 按默认档并计数 (不静默)。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.intent.IntentAskPolicyResolver askPolicyResolver;


    /**
     * Phase 2B-α (T20): feature flag controlling Python matcher dispatch.
     * Default false — legacy in-process matching only. Toggling true causes
     * {@link #recognizeIntentWithConfidence(String, String, int, Long, String, String)}
     * to consult the cache + Python service before falling back to the legacy
     * pipeline. Configured via {@code ai.use-python-matcher} application
     * property (env: {@code AI_USE_PYTHON_MATCHER}).
     */
    @Value("${ai.use-python-matcher:false}")
    private boolean usePythonMatcher;

    /**
     * Phase 2B canary rollout (#73 §1.4 / #29 §3.1): comma-separated factoryId
     * whitelist controlling which factories actually dispatch to the Python matcher
     * when {@link #usePythonMatcher} is true.
     *
     * <p>Empty (default) = all factories dispatch when the flag is on, preserving
     * the existing boolean-flag semantics for backward compatibility. Setting
     * {@code ai.python-matcher-factories=F999} stages a single-factory canary
     * (stage 2). Setting it to {@code F999,F001,F123} stages a multi-factory
     * canary (stage 3). After full rollout the property is cleared again so the
     * flag governs all factories.
     *
     * <p>Whitespace around comma-separated entries is trimmed defensively, so
     * {@code F999, F001} works the same as {@code F999,F001}.
     */
    @Value("${ai.python-matcher-factories:}")
    private String pythonMatcherFactories;

    /**
     * Phase 2B canary helper: decide whether the given factory should dispatch
     * to the Python matcher. Returns {@code false} when the master
     * {@link #usePythonMatcher} flag is off. When the flag is on:
     * <ul>
     *   <li>Empty whitelist ({@link #pythonMatcherFactories}) → {@code true} for
     *       every factory (backward-compatible with the original boolean flag).</li>
     *   <li>Non-empty whitelist → {@code true} only when {@code factoryId}
     *       (case-sensitive) appears in the comma-separated list.</li>
     * </ul>
     */
    private boolean shouldUsePythonMatcher(String factoryId) {
        if (!usePythonMatcher) {
            return false;
        }
        if (pythonMatcherFactories == null || pythonMatcherFactories.isEmpty()) {
            return true;
        }
        if (factoryId == null) {
            return false;
        }
        return Arrays.stream(pythonMatcherFactories.split(","))
                .map(String::trim)
                .anyMatch(factoryId::equals);
    }

    /**
     * Phase 2B-α (T24): Micrometer counter for stage-hit observability.
     *
     * <p>Records which stage produced the final result so prod can validate
     * the spec §6.5 assumption "stages 1-4 hit rate 70-80%". Tag values:
     * <ul>
     *   <li>{@code PYTHON_CACHE_HIT} — Java in-process LRU cache short-circuit
     *   <li>{@code PYTHON_MATCH} — Python /api/ai/intent/match returned a hit
     *   <li>{@code EXACT / PHRASE_MATCH / REGEX / KEYWORD / SEMANTIC / CLASSIFIER /
     *       FUSION / SIMILAR / LLM / DOMAIN_DEFAULT / NONE} — legacy pipeline,
     *       tag mirrors {@link IntentMatchResult.MatchMethod#name()}
     * </ul>
     * required=false so unit tests without an autowired MeterRegistry still pass;
     * {@link #recordStageHit(String)} treats a null registry as a no-op.
     */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /**
     * 旧出口计数 (INTENT-DISTILL-20261111): 只计数、只打日志, 不改结果。required=false: 裸构造的单测为 null = no-op。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.intent.LegacyIntentExitMetrics legacyExitMetrics;

    private void exitPass(String site) {
        if (legacyExitMetrics != null) {
            legacyExitMetrics.recordPass(site);
        }
    }

    private void exitHit(String site, String exit, String factoryId, IntentMatchResult result, String reason) {
        if (legacyExitMetrics == null) {
            return;
        }
        AIIntentConfig best = result == null ? null : result.getBestMatch();
        String rw = com.cretas.aims.service.intent.LegacyIntentExitMetrics.rw(best,
                () -> accessModeFilter == null ? unknownWrite() : accessModeFilter.isWriteIntent(best));
        legacyExitMetrics.recordExit(site, exit, factoryId, rw, reason);
    }

    /** accessModeFilter 没注入时不猜读写: 抛出 ⇒ rw=unknown。 */
    private static boolean unknownWrite() {
        throw new IllegalStateException("no access mode filter");
    }

    /**
     * Phase 2B-α (T24): record one stage-hit increment.
     *
     * <p>No-op if MeterRegistry isn't autowired (test environments). Defensive
     * try/catch swallows any registry exception so metrics never block the
     * primary intent-matching path.
     */
    private void recordStageHit(String stage) {
        com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.noteStage(stage);   // 意图飞轮痕迹 (只记)
        if (meterRegistry == null || stage == null) {
            return;
        }
        try {
            meterRegistry.counter("intent.match.stage.hit", "stage", stage).increment();
        } catch (Exception e) {
            log.debug("recordStageHit({}) failed — continuing without metric: {}", stage, e.getMessage());
        }
    }

    /**
     * Python 决策层明确判「以上都不是」: 没有 bestMatch, 且 timingMs.decisionNone == 1。
     * 只有这一种空结果是「结论」; 其余空结果 (超时 / 没拿到概率) 照旧回落旧路径。
     */
    static boolean isDecisionNone(IntentMatchResult result) {
        return result != null && !result.hasMatch() && result.getTimingMs() != null
                && Long.valueOf(1L).equals(result.getTimingMs().get("decisionNone"));
    }

    // ==================== Intent Recognition ====================

    /**
     * P4 Task 4.3: recognizeIntent with conversation context support.
     *
     * <p>When userId is non-null AND conversationStateService is available:
     * - Loads recent 20 turns before matching (bounded conversation context)
     * - Appends the recognized turn after successful dispatch
     *
     * <p>Fail-open: any ConversationStateService exception is swallowed and logged.
     * Intent recognition is the primary concern — context tracking is best-effort.
     *
     * <p>When userId is null or conversationStateService is null, delegates directly
     * to {@link #recognizeIntent(String, String)} — zero-overhead backward compat.
     */
    @Override
    public Optional<AIIntentConfig> recognizeIntent(
            String factoryId, String userInput, String userId) {
        // Fast path: no user ID or no context service → delegate directly
        if (userId == null || conversationStateService == null) {
            return recognizeIntent(factoryId, userInput);
        }

        // Load recent context and feed into LLM prompt via ThreadLocal (best-effort)
        java.util.List<ConversationTurn> recent = java.util.Collections.emptyList();
        try {
            recent = conversationStateService.loadRecent(factoryId, userId, 20);
            if (log.isDebugEnabled()) {
                log.debug("Loaded {} conversation turns for {}/{}",
                        recent.size(), factoryId, userId);
            }
            // P4 Task 4.4: set ThreadLocal so LLM prompt builder can inject conversation history
            LlmIntentFallbackClientImpl.conversationTurnsHolder.set(recent);
        } catch (Exception e) {
            log.warn("Failed to load conversation context for {}/{}, proceeding without: {}",
                    factoryId, userId, e.getMessage());
        }

        // Dispatch through normal intent matching
        Optional<AIIntentConfig> result;
        try {
            result = recognizeIntent(factoryId, userInput);
        } finally {
            // Always clean up ThreadLocal to avoid cross-request leaks
            LlmIntentFallbackClientImpl.conversationTurnsHolder.remove();
        }

        // Append turn on success (best-effort — swallow exceptions)
        if (result.isPresent()) {
            try {
                AIIntentConfig cfg = result.get();
                ConversationTurn turn = new ConversationTurn(
                        userInput,
                        cfg.getIntentCode(),
                        cfg.getToolName(),
                        null,   // skillName — populated by executor later
                        null,   // response  — populated by executor later
                        System.currentTimeMillis()
                );
                conversationStateService.appendTurn(factoryId, userId, turn);
            } catch (Exception e) {
                log.warn("Failed to append conversation turn for {}/{}: {}",
                        factoryId, userId, e.getMessage());
            }
        }

        return result;
    }

    @Override
    public Optional<AIIntentConfig> recognizeIntent(String userInput) {
        return pipelineService.recognizeIntent(userInput);
    }

    @Override
    public Optional<AIIntentConfig> recognizeIntent(String factoryId, String userInput) {
        return pipelineService.recognizeIntent(factoryId, userInput);
    }

    @Override
    public IntentMatchResult recognizeIntentWithConfidence(String userInput, int topN) {
        // Delegate to the canonical 6-arg overload so Python branch coverage is uniform.
        return recognizeIntentWithConfidence(userInput, null, topN, null, null, null);
    }

    @Override
    public IntentMatchResult recognizeIntentWithConfidence(String userInput, String factoryId,
                                                            int topN, Long userId, String userRole) {
        // Delegate to the canonical 6-arg overload so Python branch coverage is uniform.
        return recognizeIntentWithConfidence(userInput, factoryId, topN, userId, userRole, null);
    }

    /**
     * Canonical recognition entry point.
     *
     * <p><b>Phase 2B-α (T20) integration:</b> when
     * {@link #shouldUsePythonMatcher(String)} returns true (master flag on AND
     * factory passes the canary whitelist — see {@link #pythonMatcherFactories})
     * AND both {@link #pythonClient} and {@link #intentResultCache} beans are
     * available, the flow is:
     * <ol>
     *   <li>Resolve {@code businessType} via {@link IntentConfigManagementService#resolveBusinessDomain(String)}</li>
     *   <li>Look up {@link IntentResultCache} by (query, factoryId, role, businessType) —
     *       on hit, return cached result and skip both Python and the legacy pipeline.</li>
     *   <li>Call {@link PythonAiMatcherClient#match(PythonIntentMatchRequest)} —
     *       on a real match ({@link IntentMatchResult#hasMatch()}), cache it and return.</li>
     *   <li>On Python returning empty / null / throwing → fall through to the legacy
     *       in-process pipeline ({@link IntentRecognitionPipelineService}).</li>
     * </ol>
     *
     * <p>The legacy {@link IntentRecognitionPipelineService} call below is the
     * preserved authoritative path; it is never deleted, only optionally
     * preceded by a Python branch. This guarantees zero regression risk when
     * the feature flag is off (default).
     */
    @Override
    public IntentMatchResult recognizeIntentWithConfidence(String userInput, String factoryId, int topN,
                                                            Long userId, String userRole, String sessionId) {
        return recognizeIntentWithConfidence(userInput, factoryId, topN, userId, userRole, sessionId, null, null);
    }

    /**
     * spec §8.2: 8 参版是真正的实现, 6 参版以 mode=null 委派进来 (行为不变)。
     */
    @Override
    public IntentMatchResult recognizeIntentWithConfidence(String userInput, String factoryId, int topN,
                                                            Long userId, String userRole, String sessionId,
                                                            String mode, java.util.Set<String> userPermissions) {
        return recognizeIntentWithConfidence(userInput, factoryId, topN, userId, userRole, sessionId,
                mode, userPermissions, Collections.emptyList());
    }

    /**
     * 第 3b 步 (2026-10-03): 9 参版是真正的实现。{@code history} 非空 = 这一句依赖上下文:
     * 下发给 Python, 并且不读也不写按 (原话, 工厂, 角色, 业态) 缓存的识别结果。
     */
    @Override
    public IntentMatchResult recognizeIntentWithConfidence(String userInput, String factoryId, int topN,
                                                            Long userId, String userRole, String sessionId,
                                                            String mode, java.util.Set<String> userPermissions,
                                                            List<Map<String, String>> history) {
        return recognizeIntentWithConfidence(userInput, factoryId, topN, userId, userRole, sessionId,
                mode, userPermissions, history, Map.of());
    }

    /**
     * INTENT-DISTILL-20261111 第二批: 10 参版是真正的实现。{@code taskState} 是 TaskStateSummary 的白名单结构,
     * 参数值与原话一起过同一道外发脱敏后下发 Python {@code taskState} 字段; 非空 = 带上下文, 不读不写原话缓存。
     */
    @Override
    public IntentMatchResult recognizeIntentWithConfidence(String userInput, String factoryId, int topN,
                                                            Long userId, String userRole, String sessionId,
                                                            String mode, java.util.Set<String> userPermissions,
                                                            List<Map<String, String>> history,
                                                            Map<String, Object> taskState) {
        List<Map<String, String>> turns = history == null ? Collections.emptyList() : history;
        Map<String, Object> taskSummary = taskState == null ? Map.of() : taskState;
        boolean contextual = !turns.isEmpty() || !taskSummary.isEmpty();
        List<String> phraseCodes = pipelineService.phraseCandidateCodes(userInput, factoryId);
        boolean hasPhraseCandidates = !phraseCodes.isEmpty();
        // ===== Phase 2B-α: optional Python matcher branch =====
        // shouldUsePythonMatcher(factoryId) honours both the master flag and
        // the Phase 2B canary whitelist (#73 §1.4) so stage 2/3 can dispatch
        // to Python only for whitelisted factoryIds.
        boolean pythonCandidate = shouldUsePythonMatcher(factoryId) && pythonClient != null
                && intentResultCache != null && userInput != null && factoryId != null;
        // 旧出口计数: 下面走到 Java 旧管线时, 这是「为什么没用 Python 决策层的结果」
        String legacyReason = pythonCandidate ? "python_empty" : "python_disabled";
        Map<?, ?> fallbackLevelEvidence = null;
        String rejectedExactCode = null;
        // 2026-10-07: Python /api/ai/intent/match 的 userId 是必填项。没有调用者身份时发出去的请求
        // 必然 422, 而且会被熔断器记成一次失败 (拖累其它租户的正常识别)。⛔ 不用 0 / 空串顶替身份 ——
        // 明确选择: 不调 Python, 走权威的旧路径, 并留一条可观测的告警 + 计数。
        if (pythonCandidate && userId == null) {
            log.warn("识别请求没有调用者 userId, 跳过 Python 匹配直接走旧路径: factoryId={}", factoryId);
            recordStageHit("PYTHON_SKIPPED_NO_USER");
            legacyReason = "no_user";
        }
        if (pythonCandidate && userId != null) {
            String role = userRole != null ? userRole : "";
            String businessType;
            try {
                businessType = configService.resolveBusinessDomain(factoryId);
                if (businessType == null) {
                    businessType = "";
                }
            } catch (Exception e) {
                log.warn("resolveBusinessDomain failed for factoryId={}: {} (using empty)",
                        factoryId, e.getMessage());
                businessType = "";
            }

            boolean requiresSessionContext = requiresContextAwareRestaurantRecognition(
                    userInput, businessType, sessionId);
            // Context-dependent restaurant turns must use the legacy pipeline because it owns
            // conversation-memory coreference. Python carries neither sessionId nor entity slots.
            if (!requiresSessionContext) {
            boolean levelResolutionRequired = levelCachePolicy != null && levelCachePolicy.bypassLegacyCache(factoryId);
            // B355-S1A: 服务端已验证的上传源随这一次识别请求走; 带上传源的请求不读不写按原话缓存 (缓存键不含上传源)
            Long verifiedUploadId = com.cretas.aims.service.execution.UploadRecognitionScope.current();
            boolean readMode = "READ".equalsIgnoreCase(mode);
            boolean bypassLegacyCache = contextual || levelResolutionRequired || hasPhraseCandidates
                    || verifiedUploadId != null || readMode;
            boolean legacyLevelAllowed = false;
                // 1) Cache check — short-circuits both Python and legacy
                //    带上下文的轮次跳过: 缓存键不含上下文, 读到的是别人上一次说同一句话的结果。
            try {
                IntentMatchResult cached = bypassLegacyCache ? null
                        : intentResultCache.get(userInput, factoryId, role, businessType);
                if (cached != null && cached.getMatchMethod() != IntentMatchResult.MatchMethod.EXACT) {
                    cached = withCatalogAccess(cached, factoryId);
                    if (!needsAuthorizedReadDecision(cached, userId, userRole)) {
                        log.debug("IntentResultCache hit for query='{}' factoryId={}", userInput, factoryId);
                        recordStageHit("PYTHON_CACHE_HIT");
                        exitPass(com.cretas.aims.service.intent.LegacyIntentExitMetrics.SITE_RECOGNIZE_PIPELINE);
                        return applyAccessModeFilter(
                                applyRoleRepick(enforcePythonPurposeReadOnly(cached), userInput, factoryId, userId, userRole),
                                factoryId, mode, userPermissions);
                    }
                }
            } catch (Exception e) {
                log.warn("IntentResultCache.get failed (ignoring, will hit Python): {}", e.getMessage());
            }

            // 2) Python call — circuit-breaker fallback returns empty rather than null,
            //    but defensive null-check + try/catch covers both the configured-fallback
            //    and any unexpected synchronous throw.
            try {
                // Python 侧识别可能回落到大模型: 原话与历史 (里面有此前回答换回的真名) 先脱敏;
                // 脱敏不了抛错, 由下面的 catch 回落到本机管线 —— 不发
                // 历史只带用户自己说过的话: 助手的回答是换回真名后的查询结果 (表格里的人名、店名没有岗位 / 后缀,
                // 文本脱敏认不出来), 发出去就是把上一轮藏住的名字再交出去
                List<Map<String, String>> userTurns = new ArrayList<>();
                for (Map<String, String> turn : turns) {
                    if (turn != null && "user".equalsIgnoreCase(turn.get("role"))) {
                        userTurns.add(turn);
                    }
                }
                List<String> egressTexts = new ArrayList<>();
                egressTexts.add(userInput);
                for (Map<String, String> turn : userTurns) {
                    egressTexts.add(turn.get("content"));
                }
                // 任务状态里的字符串值 (编号 / 数字) 排在原话与历史之后, 同一次脱敏 (代号前后一致)
                List<String> taskValues = com.cretas.aims.service.execution.TaskStateEgress.stringValues(taskSummary);
                int taskValueOffset = egressTexts.size();
                egressTexts.addAll(taskValues);
                com.cretas.aims.service.consent.LlmEgressRedactor.Result redacted =
                        llmEgressGuard.texts(PYTHON_MATCH_EGRESS_SITE, factoryId, Map.of(), egressTexts);
                if (redacted.refused()) {
                    throw new IllegalStateException("intent query could not be redacted, not sending");
                }
                List<Map<String, String>> sentTurns = new ArrayList<>();
                for (int i = 0; i < userTurns.size(); i++) {
                    Map<String, String> copy = new LinkedHashMap<>(userTurns.get(i));
                    copy.put("content", redacted.text(i + 1));
                    sentTurns.add(copy);
                }
                PythonIntentMatchRequest req = PythonIntentMatchRequest.builder()
                        .query(redacted.text(0))
                        .factoryId(factoryId)
                        .userId(String.valueOf(userId))   // 上面的闸保证非空; Python 侧必填
                        .username(null)
                        .role(role)
                        .businessType(businessType)
                        .history(sentTurns)
                        .phraseCandidateCodes(hasPhraseCandidates ? phraseCodes : null)
                        .requireDecision(userInput.equals(redacted.text(0)) ? null : Boolean.TRUE)
                        .taskState(com.cretas.aims.service.execution.TaskStateEgress.withRedactedValues(taskSummary, redacted::text, taskValueOffset))
                        // spec §8.2 洞②接线: 这两个字段自 Phase 2B-α 起就存在且有 javadoc
                        // ("READ=剔除写意图候选 | OPERATE=按 userPermissions 剔除无权限写意图"),
                        // 但在此之前全仓库没有任何一处给它们赋过值 —— Python 侧目录过滤一直是死的。
                        .mode(mode)
                        .userPermissions(userPermissions == null ? null : List.copyOf(userPermissions))
                        .readCandidateModes(clarificationCandidates != null && readMode
                                ? clarificationCandidates.matcherReadCatalog(factoryId, businessType)
                                : null)
                        .askPolicy(askPolicyResolver == null ? null : askPolicyResolver.resolve(factoryId))
                        // PR-4 业务域: 版本对上 Python 才按业务域缩小决策层候选 (只缩小给模型看的列表, 不授权任何东西)
                        .catalogVersion(com.cretas.aims.ai.catalog.IntentDomainTable.catalogVersion().orElse(null))
                        .uploadSource(verifiedUploadId == null ? null
                                : PythonIntentMatchRequest.UploadSource.builder().uploadId(verifiedUploadId).build())
                        .options(PythonIntentMatchRequest.Options.builder()
                                .enableLlmFallback(Boolean.TRUE)
                                .timeoutMs(30000)
                                .minConfidence(0.7)
                                .build())
                        .build();

                IntentMatchResult pyResult = withCatalogAccess(pythonClient.match(req), factoryId);
                if (isExactShortcut(pyResult) && !isVerifiedReadExact(pyResult, req)) {
                    rejectedExactCode = pyResult.getBestMatch().getIntentCode();
                    if (req.getRequireDecision() == null) {
                        req.setRequireDecision(Boolean.TRUE);
                        pyResult = withCatalogAccess(pythonClient.match(req), factoryId);
                    }
                }
                Map<String, Object> pythonTrace = pyResult == null ? null : pyResult.getDecisionTrace();
                fallbackLevelEvidence = pythonTrace != null && pythonTrace.get("aiLevel") instanceof Map<?, ?> level
                        ? level : null;
                // A worker can drop an assignment one refresh earlier than Java.
                // A legacy response from that worker follows the legacy fallback.
                legacyLevelAllowed = pythonTrace != null && !pythonTrace.containsKey("aiLevel");
                if (!readMode && levelResolutionRequired && !contextual && !hasPhraseCandidates
                        && verifiedUploadId == null && pythonTrace != null
                        && (fallbackLevelEvidence == null
                            || "config_unavailable".equals(fallbackLevelEvidence.get("reason")))) {
                    IntentMatchResult cached = intentResultCache.get(userInput, factoryId, role, businessType);
                    if (cached != null && cached.getMatchMethod() != IntentMatchResult.MatchMethod.EXACT) {
                        cached = enforcePythonPurposeReadOnly(withCatalogAccess(cached, factoryId));
                        if (!needsAuthorizedReadDecision(cached, userId, userRole)) {
                            recordStageHit("PYTHON_CACHE_HIT");
                            return applyAccessModeFilter(
                                    applyRoleRepick(withLevelEvidence(cached, fallbackLevelEvidence),
                                            userInput, factoryId, userId, userRole),
                                    factoryId, mode, userPermissions);
                        }
                    }
                }
                if (pyResult != null && verifiedUploadId != null) {
                    // 只有这一轮 (UploadRecognitionScope 已开) 才盖章; 缓存里没有 (带上传源不读不写缓存)
                    pyResult.setVerifiedUploadSourceId(verifiedUploadId);
                }
                if (pyResult != null) {
                    pyResult = restorePythonMatch(pyResult, userInput, redacted);
                }
                if (pyResult != null && pyResult.getReadOnlyWriteRequest() != null && "READ".equalsIgnoreCase(mode)) {
                    return pyResult;
                }
                if (pyResult != null && Long.valueOf(1L).equals(
                        pyResult.getTimingMs() == null ? null : pyResult.getTimingMs().get("purposeConfirmationOnly"))) {
                    return applyAccessModeFilter(pyResult, factoryId, mode, userPermissions);
                }
                if (pyResult != null && pyResult.getTimingMs() != null
                        && Long.valueOf(1L).equals(pyResult.getTimingMs().get("catalogHintsOnly"))) {
                    return applyAccessModeFilter(pyResult, factoryId, mode, userPermissions);
                }
                if (verifiedUploadId != null && com.cretas.aims.service.execution.UploadAnalysisEntryService
                        .choseUpload(pyResult)) {
                    // 上传表是读能力、没有意图配置行: 不走角色重选 / 意图权限过滤 (归属与金额权由上传入口与 Python 上传流验)
                    recordStageHit("PYTHON_MATCH");
                    com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.noteRecognition(pyResult);
                    return pyResult;
                }
                if (pyResult != null && pyResult.hasMatch()
                        && (!hasPhraseCandidates || Long.valueOf(1L).equals(
                                pyResult.getTimingMs() == null ? null : pyResult.getTimingMs().get("phraseDecisionRouting")))
                        && (!isExactShortcut(pyResult) || isVerifiedReadExact(pyResult, req))) {
                    try {
                        if (!bypassLegacyCache && (pyResult.getDecisionTrace() == null
                                || !pyResult.getDecisionTrace().containsKey("aiLevel"))) {
                            intentResultCache.put(userInput, factoryId, role, businessType, pyResult);
                        }
                    } catch (Exception cachePutEx) {
                        log.warn("IntentResultCache.put failed (returning result anyway): {}",
                                cachePutEx.getMessage());
                    }
                    recordStageHit("PYTHON_MATCH");
                    exitPass(com.cretas.aims.service.intent.LegacyIntentExitMetrics.SITE_RECOGNIZE_PIPELINE);
                    // The cache key omits user ID and mode. Keep permission-specific results out of it.
                    // Keep the first READ decision role-independent. Retry once after an authorization denial.
                    IntentMatchResult selected = pyResult;
                    if (readMode) {
                        if (verifiedUploadId == null && roleRepicker != null && clarificationCandidates != null
                                && roleRepicker.needsAuthorizedReadDecision(pyResult, userId, userRole,
                                        best -> clarificationCandidates.registeredReadDeniedByPermissions(
                                                best, factoryId, userId, userRole))) {
                            selected = retryForAuthorizedRead(pyResult, req, userId, userRole, userInput, redacted);
                        }
                    } else {
                        selected = verifiedUploadId == null && needsAuthorizedReadDecision(pyResult, userId, userRole)
                                ? retryForAuthorizedRead(pyResult, req, userId, userRole, userInput, redacted)
                                : applyRoleRepick(pyResult, userInput, factoryId, userId, userRole);
                    }
                    return applyAccessModeFilter(selected, factoryId, mode, userPermissions);
                }
                // 决策层明确判「以上都不是」(2026-10-03, 防曲解): 这是一个结论, 不是「没答出来」——
                // 回落旧路径会让它去猜一个意图 (「先别入库」被猜成入库)。不缓存, 原样返回。
                if (isDecisionNone(pyResult)) {
                    // Older Python versions labeled all NONE replies as casual chat.
                    if (pyResult.getQuestionType() == IntentKnowledgeBase.QuestionType.CONVERSATIONAL
                            && !Long.valueOf(1L).equals(pyResult.getTimingMs().get("requestPurposeSocial"))) {
                        pyResult.setQuestionType(null);
                    }
                    recordStageHit("PYTHON_DECISION_NONE");
                    exitPass(com.cretas.aims.service.intent.LegacyIntentExitMetrics.SITE_RECOGNIZE_PIPELINE);
                    com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.noteRecognition(pyResult);
                    return pyResult;
                }
                if (pyResult != null && !pyResult.hasMatch() && pyResult.getDecisionTrace() != null
                        && pyResult.getDecisionTrace().get("aiLevel") instanceof Map<?, ?> level
                        && level.get("actualLevel") instanceof String actual) {
                    if (!"legacy".equals(actual)) {
                        // A configured decision must stay within the selected chain.
                        return applyAccessModeFilter(pyResult, factoryId, mode, userPermissions);
                    }
                    Object reason = level.get("reason");
                    legacyLevelAllowed = "shadow".equals(reason) || "invalid_level".equals(reason)
                            || "config_unavailable".equals(reason);
                }
                log.info("Python matcher returned empty for query='{}' — falling back to legacy pipeline",
                        userInput);
            } catch (Exception e) {
                log.warn("Python matcher exception for query='{}' — falling back to legacy pipeline: {}",
                        userInput, e.getMessage());
                legacyReason = com.cretas.aims.service.intent.LegacyIntentExitMetrics.exceptionReason(
                        "python_exception", e);
            }
            if (levelResolutionRequired && !legacyLevelAllowed && !hasPhraseCandidates && rejectedExactCode == null) {
                recordStageHit("PYTHON_LEVEL_UNAVAILABLE");
                return IntentMatchResult.empty(userInput);
            }
            } else {
                log.debug("Restaurant contextual reference bypasses Python matcher/cache: query='{}', sessionId={}",
                        userInput, sessionId);
                legacyReason = "restaurant_context";
            }
        }
        // ===== END Python branch =====

        if (hasPhraseCandidates || rejectedExactCode != null) {
            List<IntentMatchResult.CandidateIntent> candidates = java.util.stream.Stream.concat(
                            phraseCodes.stream(), java.util.stream.Stream.ofNullable(rejectedExactCode))
                    .map(com.cretas.aims.ai.catalog.FactoryIntentCatalog::canonicalCode)
                    .distinct()
                    .map(code -> configService.getIntentByCode(factoryId, code).orElse(null))
                    .filter(config -> config != null && Boolean.TRUE.equals(config.getIsActive())
                            && config.getDeletedAt() == null
                            && (config.getFactoryId() == null || factoryId.equals(config.getFactoryId())))
                    .limit(3)
                    .map(config -> IntentMatchResult.CandidateIntent.fromConfig(config, 0.0, 0,
                            List.of(), IntentMatchResult.MatchMethod.PHRASE_MATCH))
                    .toList();
            IntentMatchResult clarification = IntentMatchResult.empty(userInput).toBuilder()
                    .topCandidates(candidates).requiresConfirmation(true)
                    .timingMs(Map.of("purposeConfirmationOnly", 1L)).build();
            return applyAccessModeFilter(withLevelEvidence(clarification, fallbackLevelEvidence),
                    factoryId, mode, userPermissions);
        }

        // Legacy in-process pipeline (unchanged behavior — authoritative fallback path)
        IntentMatchResult legacyResult = pipelineService.recognizeIntentWithConfidence(
                userInput, factoryId, topN, userId, userRole, sessionId);

        // T24: record which legacy stage emitted the result. matchMethod mirrors the
        // 12-value MatchMethod enum (EXACT / PHRASE_MATCH / REGEX / KEYWORD / SEMANTIC /
        // CLASSIFIER / FUSION / SIMILAR / LLM / DOMAIN_DEFAULT / REJECTED / NONE).
        if (legacyResult != null && legacyResult.getMatchMethod() != null) {
            recordStageHit(legacyResult.getMatchMethod().name());
        } else {
            recordStageHit("NONE");
        }
        exitHit(com.cretas.aims.service.intent.LegacyIntentExitMetrics.SITE_RECOGNIZE_PIPELINE,
                "java_legacy_" + (legacyResult != null && legacyResult.getMatchMethod() != null
                        ? legacyResult.getMatchMethod().name() : "NONE"),
                factoryId, legacyResult, legacyReason);
        // legacy pipeline 也必须过滤: Python 分支默认关闭 (canary 白名单), 绝大多数流量走这里,
        // 只在 Python 侧过滤等于没接线。
        IntentMatchResult selected = withLevelEvidence(legacyResult, fallbackLevelEvidence);
        selected = applyRoleRepick(selected, userInput, factoryId, userId, userRole,
                "READ".equalsIgnoreCase(mode));
        return applyAccessModeFilter(selected, factoryId, mode, userPermissions);
    }

    private static boolean isExactShortcut(IntentMatchResult result) {
        return result != null && result.hasMatch() && result.getMatchMethod() == IntentMatchResult.MatchMethod.EXACT;
    }

    private boolean isVerifiedReadExact(IntentMatchResult result, PythonIntentMatchRequest request) {
        return !Boolean.TRUE.equals(request.getRequireDecision())
                && result.getTimingMs() != null
                && Long.valueOf(1L).equals(result.getTimingMs().get("phraseDecisionRouting"))
                && accessModeFilter != null
                && !accessModeFilter.isWriteIntent(result.getBestMatch());
    }

    private static IntentMatchResult withLevelEvidence(IntentMatchResult result, Map<?, ?> evidence) {
        if (result == null || evidence == null) {
            return result;
        }
        Map<String, Object> trace = result.getDecisionTrace() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(result.getDecisionTrace());
        trace.put("aiLevel", evidence);
        return result.toBuilder().decisionTrace(trace).build();
    }


    /**
     * 选中的意图这个人用不了 → 在他能用的读意图里重选 (见 {@code RoleAwareIntentRepicker})。
     * 重选器缺失 (裸构造单测) 或出错时原样返回: 执行门照旧拒绝, 不会因此多放行任何东西。
     */
    private IntentMatchResult applyRoleRepick(IntentMatchResult result, String userInput, String factoryId,
                                              Long userId, String userRole) {
        return applyRoleRepick(result, userInput, factoryId, userId, userRole, false);
    }

    private IntentMatchResult applyRoleRepick(IntentMatchResult result, String userInput, String factoryId,
                                              Long userId, String userRole, boolean readMode) {
        if (result == null || roleRepicker == null) {
            return result;
        }
        try {
            if (readMode) {
                if (clarificationCandidates == null) {
                    return result;
                }
                return roleRepicker.repick(result, userInput, factoryId, userRole,
                        best -> clarificationCandidates.registeredReadDeniedByPermissions(
                                best, factoryId, userId, userRole),
                        candidate -> ClarificationCandidateService.isBusinessOption(candidate.getIntentCode())
                                && clarificationCandidates.canUseRegisteredRead(
                                candidate, factoryId, userId, userRole));
            }
            return roleRepicker.repick(result, userInput, factoryId, userId, userRole);
        } catch (Exception e) {
            log.warn("角色重选失败, 回落原识别结果 (执行门照旧鉴权): err={}", e.getMessage());
            return result;
        }
    }

    private boolean needsAuthorizedReadDecision(IntentMatchResult result, Long userId, String userRole) {
        return roleRepicker != null && roleRepicker.needsAuthorizedReadDecision(result, userId, userRole);
    }

    private IntentMatchResult retryForAuthorizedRead(IntentMatchResult original, PythonIntentMatchRequest request,
                                                     Long userId, String userRole, String userInput,
                                                     LlmEgressRedactor.Result redacted) {
        String factoryId = request.getFactoryId();
        try {
            boolean readMode = "READ".equalsIgnoreCase(request.getMode());
            Predicate<AIIntentConfig> admitted = candidate -> clarificationCandidates.canUseRegisteredRead(
                    candidate, factoryId, userId, userRole);
            List<String> allowed = readMode
                    ? roleRepicker.authorizedReadCodes(factoryId, userId, userRole, admitted)
                    : roleRepicker.authorizedReadCodes(factoryId, userId, userRole);
            if (allowed.isEmpty()) {
                return original;
            }
            IntentMatchResult retry = pythonClient.match(request.toBuilder()
                    .allowedReadIntentCodes(allowed).requireDecision(true).build());
            if (retry == null || !retry.hasMatch() || retry.getMatchMethod() != IntentMatchResult.MatchMethod.LLM
                    || Boolean.TRUE.equals(retry.getRequiresConfirmation()) || retry.getTimingMs() == null
                    || !Long.valueOf(1L).equals(retry.getTimingMs().get(RoleAwareIntentRepicker.AUTHORIZED_READ_OPTIONS))
                    || !Long.valueOf(1L).equals(retry.getTimingMs().get("decisionLayer"))
                    || Long.valueOf(1L).equals(retry.getTimingMs().get("decisionFallback"))) {
                return original;
            }
            String code = retry.getBestMatch().getIntentCode();
            // A system exit can express that the model found no equivalent read.
            // Keep the original match so the execution entry returns its permission denial.
            if (!allowed.contains(code) || (readMode && !ClarificationCandidateService.isBusinessOption(code))) {
                return original;
            }
            return roleRepicker.authorizedRead(factoryId, code, userId, userRole)
                    .filter(candidate -> !readMode || admitted.test(candidate))
                    .map(selected -> RoleAwareIntentRepicker.markRepicked(
                            restorePythonMatch(retry.toBuilder().bestMatch(selected).build(), userInput, redacted)))
                    .orElse(original);
        } catch (RuntimeException e) {
            log.warn("权限过滤后的读意图重选失败: factoryId={}, errorType={}", factoryId, e.getClass().getSimpleName());
            return original;
        }
    }

    private IntentMatchResult restorePythonMatch(IntentMatchResult result, String userInput,
                                                 LlmEgressRedactor.Result redacted) {
        result.setUserInput(userInput);
        result.setClarificationQuestion(redacted.restore(result.getClarificationQuestion()));
        result.setConversationMessage(redacted.restore(result.getConversationMessage()));
        result.setTargetEntity(redacted.restore(result.getTargetEntity()));
        return enforcePythonPurposeReadOnly(result);
    }

    /**
     * The access rule of a Python-selected intent comes from this factory's own intent configuration.
     * A response (or a cached one) that omits the permission code must not fall back to the looser role rule.
     */
    private IntentMatchResult withCatalogAccess(IntentMatchResult result, String factoryId) {
        if (result == null || result.getBestMatch() == null || result.getBestMatch().getIntentCode() == null) {
            return result;
        }
        AIIntentConfig selected = result.getBestMatch();
        configService.getIntentByCode(factoryId, selected.getIntentCode()).ifPresent(config -> {
            selected.setRequiredPermission(config.getRequiredPermission());
            selected.setRequiredRoles(config.getRequiredRoles());
        });
        return result;
    }

    /** A purpose-conflicted Python result is eligible only for a read, as declared by Java's tool registry. */
    private IntentMatchResult enforcePythonPurposeReadOnly(IntentMatchResult result) {
        if (result.getBestMatch() == null || result.getTimingMs() == null
                || !Long.valueOf(1L).equals(result.getTimingMs().get("purposeReadOnly"))) {
            return result;
        }
        if (accessModeFilter != null && !accessModeFilter.isWriteIntent(result.getBestMatch())) {
            return result;
        }
        Map<String, Long> timing = new LinkedHashMap<>(result.getTimingMs());
        timing.put("decisionNone", 1L);
        timing.put("purposeConfirmationOnly", 1L);
        return IntentMatchResult.empty(result.getUserInput()).toBuilder()
                .matchMethod(IntentMatchResult.MatchMethod.LLM)
                .requiresConfirmation(true)
                .clarificationQuestion("请明确说明是否要办理这项操作。当前不会进行业务操作。")
                .topCandidates(result.getTopCandidates() == null ? List.of() : result.getTopCandidates().stream()
                        .filter(c -> c != null && Objects.equals(result.getBestMatch().getIntentCode(), c.getIntentCode()))
                        .limit(1).toList())
                .decisionTrace(result.getDecisionTrace())
                .timingMs(timing)
                .build();
    }

    /**
     * spec §8.2 消费点①: 识别层候选过滤。filter bean 缺失 (裸构造单测) 时原样返回。
     */
    private IntentMatchResult applyAccessModeFilter(IntentMatchResult result, String factoryId,
                                                    String mode, java.util.Set<String> userPermissions) {
        IntentMatchResult filtered = applyAccessModeFilterUnrecorded(result, factoryId, mode, userPermissions);
        // 意图飞轮: 识别层交给下游的最终结果 (只记, 不改)
        com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.noteRecognition(filtered);
        return filtered;
    }

    private IntentMatchResult applyAccessModeFilterUnrecorded(IntentMatchResult result, String factoryId,
                                                              String mode, java.util.Set<String> userPermissions) {
        result = com.cretas.aims.ai.catalog.FactoryIntentCatalog.filterResult(result);
        if (result == null || mode == null || accessModeFilter == null) {
            return result;
        }
        try {
            return accessModeFilter.filterForMode(result, factoryId, mode, userPermissions);
        } catch (Exception e) {
            // 过滤失败不能"放行" —— 但也不能把整次识别打挂。退回未过滤结果, 由下游执行门
            // (IntentExecutionOrchestrator 的 READ 拦截 + W0 写确认) 兜底, 并留告警。
            log.warn("识别层候选过滤失败, 回落未过滤结果 (下游写闸仍生效): mode={}, err={}",
                    mode, e.getMessage());
            return result;
        }
    }

    static boolean requiresContextAwareRestaurantRecognition(
            String userInput, String businessType, String sessionId) {
        if (!"RESTAURANT".equalsIgnoreCase(businessType)
                || sessionId == null || sessionId.isBlank()
                || userInput == null || userInput.isBlank()) {
            return false;
        }
        return RestaurantClarificationInputGuard.requiresSessionAwareRecognition(
                    userInput, businessType, sessionId)
                || containsAny(userInput,
                "它", "那家店", "这家店", "该店", "那个店", "这个店", "该门店",
                "那道菜", "这道菜", "该菜品", "这个菜", "那个菜", "这款菜", "那款菜",
                "沿用刚才的门店", "沿用刚才的菜品");
    }

    private static boolean containsAny(String text, String... candidates) {
        for (String candidate : candidates) {
            if (text.contains(candidate)) {
                return true;
            }
        }
        return false;
    }

    // ==================== Multi-Intent Recognition ====================

    @Override
    public MultiIntentResult recognizeMultiIntent(String userInput, String factoryId) {
        return pipelineService.recognizeMultiIntent(userInput, factoryId);
    }

    @Override
    public MultiIntentResult recognizeMultiIntent(String userInput, String factoryId, double threshold) {
        return pipelineService.recognizeMultiIntent(userInput, factoryId, threshold);
    }

    @Override
    public List<AIIntentConfig> recognizeAllIntents(String factoryId, String userInput) {
        return pipelineService.recognizeAllIntents(factoryId, userInput);
    }

    @Override
    @Deprecated
    public List<AIIntentConfig> recognizeAllIntents(String userInput) {
        return pipelineService.recognizeAllIntents(userInput);
    }

    // ==================== Intent Queries ====================

    @Override
    public Optional<AIIntentConfig> getIntentByCode(String factoryId, String intentCode) {
        return configService.getIntentByCode(factoryId, intentCode);
    }

    @Override
    @Deprecated
    public Optional<AIIntentConfig> getIntentByCode(String intentCode) {
        return configService.getIntentByCode(intentCode);
    }

    @Override
    public List<AIIntentConfig> getAllIntents(String factoryId) {
        return configService.getAllIntents(factoryId);
    }

    @Override
    @Deprecated
    public List<AIIntentConfig> getAllIntents() {
        return configService.getAllIntents();
    }

    @Override
    public List<AIIntentConfig> getIntentsByCategory(String factoryId, String category) {
        return configService.getIntentsByCategory(factoryId, category);
    }

    @Override
    @Deprecated
    public List<AIIntentConfig> getIntentsByCategory(String category) {
        return configService.getIntentsByCategory(category);
    }

    @Override
    public List<AIIntentConfig> getIntentsBySensitivity(String factoryId, String sensitivityLevel) {
        return configService.getIntentsBySensitivity(factoryId, sensitivityLevel);
    }

    @Override
    @Deprecated
    public List<AIIntentConfig> getIntentsBySensitivity(String sensitivityLevel) {
        return configService.getIntentsBySensitivity(sensitivityLevel);
    }

    @Override
    public List<String> getAllCategories(String factoryId) {
        return configService.getAllCategories(factoryId);
    }

    @Override
    @Deprecated
    public List<String> getAllCategories() {
        return configService.getAllCategories();
    }

    // ==================== Permission & Quota ====================

    @Override
    public boolean hasPermission(String factoryId, String intentCode, String userRole) {
        return configService.hasPermission(factoryId, intentCode, userRole);
    }

    @Override
    @Deprecated
    public boolean hasPermission(String intentCode, String userRole) {
        return configService.hasPermission(intentCode, userRole);
    }

    @Override
    public boolean requiresApproval(String factoryId, String intentCode) {
        return configService.requiresApproval(factoryId, intentCode);
    }

    @Override
    @Deprecated
    public boolean requiresApproval(String intentCode) {
        return configService.requiresApproval(intentCode);
    }

    @Override
    public Optional<String> getApprovalChainId(String factoryId, String intentCode) {
        return configService.getApprovalChainId(factoryId, intentCode);
    }

    @Override
    @Deprecated
    public Optional<String> getApprovalChainId(String intentCode) {
        return configService.getApprovalChainId(intentCode);
    }

    @Override
    public int getQuotaCost(String factoryId, String intentCode) {
        return configService.getQuotaCost(factoryId, intentCode);
    }

    @Override
    @Deprecated
    public int getQuotaCost(String intentCode) {
        return configService.getQuotaCost(intentCode);
    }

    @Override
    public int getCacheTtl(String factoryId, String intentCode) {
        return configService.getCacheTtl(factoryId, intentCode);
    }

    @Override
    @Deprecated
    public int getCacheTtl(String intentCode) {
        return configService.getCacheTtl(intentCode);
    }

    // ==================== Intent Management ====================

    @Override
    public AIIntentConfig createIntent(AIIntentConfig intentConfig) {
        return configService.createIntent(intentConfig);
    }

    @Override
    public AIIntentConfig updateIntent(AIIntentConfig intentConfig) {
        return configService.updateIntent(intentConfig);
    }

    @Override
    public void deleteIntent(String factoryId, String intentCode) {
        configService.deleteIntent(factoryId, intentCode);
    }

    @Override
    public void setIntentActive(String factoryId, String intentCode, boolean active) {
        configService.setIntentActive(factoryId, intentCode, active);
    }

    // ==================== Cache Management ====================

    @Override
    public void clearCache() {
        configService.clearCache();
    }

    @Override
    public void refreshCache() {
        configService.refreshCache();
    }

    // ==================== Feedback ====================

    @Override
    public void recordPositiveFeedback(String factoryId, String intentCode, List<String> matchedKeywords) {
        feedbackService.recordPositiveFeedback(factoryId, intentCode, matchedKeywords);
    }

    @Override
    public void recordNegativeFeedback(String factoryId, String rejectedIntentCode,
                                        String selectedIntentCode, List<String> matchedKeywords) {
        feedbackService.recordNegativeFeedback(factoryId, rejectedIntentCode,
                selectedIntentCode, matchedKeywords);
    }

    @Override
    public void processIntentFeedback(String factoryId, Long userId, IntentFeedbackRequest request) {
        feedbackService.processIntentFeedback(factoryId, userId, request);
    }
}
