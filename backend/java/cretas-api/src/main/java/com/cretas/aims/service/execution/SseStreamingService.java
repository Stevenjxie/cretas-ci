package com.cretas.aims.service.execution;

import com.cretas.aims.ai.audit.AiDecisionTrace;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;

import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.utils.SecurityUtils;
import com.cretas.aims.ai.client.RoutedLlmClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.capability.FactoryCapabilityPack;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.workdesk.WechatRecordCreateTool;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.conversation.ConversationMessage;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.exception.LlmSchemaValidationException;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.QueryPreprocessorService;
import com.cretas.aims.service.ResultFormatterService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.SlotFillingService;
import com.cretas.aims.service.intent.RoleAwareIntentRepicker;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.util.ErrorSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * SSE 流式执行服务
 *
 * 负责 SseEmitter 管理、流式意图执行、流式对话回复、
 * SSE 事件格式化与发送。拥有独占的 SSE 线程池。
 */
@Slf4j
@Service
public class SseStreamingService {
    @Autowired
    private WriteConversationAdmission writeConversationAdmission;
    @Autowired(required = false)
    private PythonSmartBIClient askChartClient;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.intent.AiLevelIntentCachePolicy levelPolicy;

    private static final long SSE_TIMEOUT_MS = 120_000L;
    private static final int SSE_WORKERS = 8;

    private final ExecutorService sseExecutor = new StreamExecutor();
    private final ScheduledThreadPoolExecutor uploadHeartbeats = new ScheduledThreadPoolExecutor(
            SSE_WORKERS, Thread.ofVirtual().name("intent-sse-upload-heartbeat").factory());
    {
        uploadHeartbeats.setRemoveOnCancelPolicy(true);
    }

    private final class StreamExecutor extends ThreadPoolExecutor {
        private StreamExecutor() {
            super(SSE_WORKERS, SSE_WORKERS, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), work -> {
                Thread thread = new Thread(work, "intent-sse");
                thread.setDaemon(true);
                return thread;
            });
        }

        @Override
        public void execute(Runnable work) {
            // AI-LLM-TOOLS-P01-1130 INT: tools / model calls on this worker go into the submitter's turn
            String correlationId = org.slf4j.MDC.get("correlationId");
            Runnable correlated = () -> {
                String previous = org.slf4j.MDC.get("correlationId");
                try {
                    if (correlationId == null) org.slf4j.MDC.remove("correlationId");
                    else org.slf4j.MDC.put("correlationId", correlationId);
                    work.run();
                } finally {
                    if (previous == null) org.slf4j.MDC.remove("correlationId");
                    else org.slf4j.MDC.put("correlationId", previous);
                }
            };
            Runnable traced = com.cretas.aims.ai.audit.AiTurnContext.propagate(correlated);
            super.execute(arApAmountAccess == null ? traced : arApAmountAccess.capture(traced));
        }
    }

    @Autowired(required = false)
    private com.cretas.aims.security.ArApAmountAccess arApAmountAccess;

    private final Map<SseEmitter, StreamLifecycle> streamLifecycles =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** Serializes writes with the timeout callback. Disconnect can signal cancellation without taking the write lock. */
    private static final class StreamLifecycle {
        private final F006BossQuestionClient.Cancellation cancellation;
        private final F006BossQuestionClient.Cancellation timeoutDelivery = new F006BossQuestionClient.Cancellation();
        private final ReentrantLock heartbeatWrite = new ReentrantLock();
        private boolean terminalStarted;
        private volatile boolean terminalFinished;

        private StreamLifecycle(F006BossQuestionClient.Cancellation cancellation) {
            this.cancellation = cancellation;
        }

        private boolean closed() {
            return terminalFinished || cancellation.isCancelled();
        }

        private void disconnect() {
            timeoutDelivery.cancel();
            cancellation.cancel();
        }
    }

    private final AIIntentService aiIntentService;
    private final SemanticCacheService semanticCacheService;
    private final IntentKnowledgeBase knowledgeBase;
    private final AnalysisRouterService analysisRouterService;
    private final ObjectMapper objectMapper;
    private final ToolRegistry toolRegistry;
    private final ToolDispatchService toolDispatchService;

    @Autowired
    private ToolRbacEnforcer toolRbacEnforcer;
    private final DynamicToolSelectionService dynamicToolSelectionService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private IntentToolGroups intentToolGroups;

    /** Only routes a claimed pick to verification. This flag never authorizes execution. */
    boolean isConfiguredGroupButton(IntentExecuteRequest request) {
        return intentToolGroups != null && request.getIntentCode() != null
                    && intentToolGroups.candidates(request.getIntentCode()) != null
                    && request.getContext() != null
                    && Boolean.TRUE.equals(request.getContext().get("clarificationSelection"));
    }
    private final RoutedLlmClient dashScopeClient;

    /** 流式闲聊 / 咨询发给模型前脱敏; 单测直接 new 本类时用默认实例。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.consent.LlmEgressGuard llmEgressGuard =
            com.cretas.aims.service.consent.LlmEgressGuard.standalone();

    static final String CONVERSATIONAL_EGRESS_SITE = "conversational-reply-stream";
    static final String MINI_EGRESS_SITE = "f006-boss-question";
    static final String KB_EGRESS_SITE = "kb-answer";
    static final String EGRESS_REFUSED_REPLY = "抱歉，这句话里有无法脱敏的内容，没有发给 AI。您可以换个说法，或直接使用系统的查询功能。";

    /**
     * 闲聊 / 咨询 / F006 老板提问 (都没有工具查询结果) 的业务事实护栏, 与普通入口同一个类。
     * 流式回复先攒齐、过闸后才下发, 被拦的回复一个 token 也不会到用户那里。默认实例保证裸构造的单测也走闸。
     */
    @Autowired(required = false)
    private com.cretas.aims.ai.grounding.ChatBusinessFactGuard chatBusinessFactGuard =
            new com.cretas.aims.ai.grounding.ChatBusinessFactGuard();

    static final String CHAT_FACT_GUARD_SITE = "conversational-no-data-stream";
    static final String MINI_FACT_GUARD_SITE = "f006-boss-question";
    static final String GENERATING_PROGRESS_MESSAGE = "正在生成回答...";
    private final DashScopeConfig dashScopeConfig;

    @Autowired(required = false)
    private ResultFormatterService resultFormatterService;

    /** B355-S1A 单一入口第一片: 上传表作为决策候选 (开关默认关)。 */
    @Autowired(required = false)
    private UploadAnalysisEntryService uploadAnalysisEntry;

    @Autowired(required = false)
    private SlotFillingService slotFillingService;

    // Sprint 13 #305 业态门控: shared gate so the SSE path gates identically to /execute.
    @Autowired
    private BusinessTypeGate businessTypeGate;

    /** Default-off boundary shared with the non-streaming execute path. */
    @Autowired
    private FactoryCapabilityPackRoutingPolicy factoryCapabilityPackRoutingPolicy;

    @Autowired
    private WriteGuardService writeGuardService;

    // 一线角色写操作开放名单 (#939)。入场 (7a.5) 就问: 没对这个角色开放的写操作, 不先抽参、不追问参数,
    // 直接告诉他 (2026-10-06 真机: 操作员说「创建生产批次」被追问产品和数量, 答完才被拒)。
    // required=true: 生产上由 Spring 保证接上; 只有裸构造的单测里为 null。
    @Autowired
    private com.cretas.aims.service.intent.FrontlineAiWriteGrantService frontlineWriteGrants;

    @Autowired(required = false)
    private FactoryFollowUpService factoryFollowUpService;

    // 声明优先的写意图判定 (与 /execute 同一份实现)。required=false: 裸构造的单测不提供时
    // 回落纯 writeGuardService 启发式, 与 IntentExecutionOrchestrator 的处理一致。
    @Autowired(required = false)
    private com.cretas.aims.service.intent.IntentAccessModeFilter intentAccessModeFilter;

    /**
     * 意图级权限码门 (与 /execute 的 checkIntentPermission 同一份实现)。
     * 2026-10-03 前流式路径只查 requiredRoles —— 意图声明的 required_permission 在 App 实际走的
     * 这条路上从未被检查。required=false: 裸构造的单测不提供时回落旧的角色判定。
     */
    @Autowired(required = false)
    private IntentPermissionGate intentPermissionGate;

    /** Canonical candidate builder shared with the non-stream clarification path. */
    @Autowired(required = false)
    private ClarificationCandidateService clarificationCandidateService;

    /** 澄清按钮点选回写到 Python (学习样本)。缺席时不记录, 不影响执行。 */
    @Autowired(required = false)
    private com.cretas.aims.client.PythonAiMatcherClient pythonAiMatcherClient;

    /** 识别用最近对话的唯一来源 (与普通入口共用)。裸构造的单测缺席时只读 App 的 recentTurns。 */
    @Autowired(required = false)
    private RecognitionHistoryResolver recognitionHistoryResolver;

    /** Optional for bare SSE tests; required in the real Spring path for server-owned sessions. */
    @Autowired(required = false)
    private com.cretas.aims.service.ConversationMemoryService conversationMemoryService;

    @Autowired(required = false)
    private com.cretas.aims.ai.client.F006BossQuestionClient f006BossQuestionClient;

    /** 通用问答新路径 (大模型 + 知识库检索), 开关 ai.llm-path.kb; 缺席 (裸构造的单测) 时只走旧路径。 */
    @Autowired(required = false)
    private com.cretas.aims.ai.kbanswer.KbAnswerPath kbAnswerPath;

    /**
     * 读工具新路径 (大模型 + 工具调用, ARCH-LLM-TOOLS-P2), 开关 ai.llm-path.read-tools (工厂 × 入口, 默认 off);
     * 缺席 (裸构造的单测) 或开关关时只走旧意图管线。
     */
    @Autowired(required = false)
    private ReadToolPath readToolPath;

    /** WEIMEI-ASK-1212: 一句话几项只读数据逐项执行并合成一条回答。缺席 (裸构造的单测) 时只走单项原流程。 */
    @Autowired(required = false)
    private MultiReadAnswerService multiReadAnswerService;

    @org.springframework.beans.factory.annotation.Value("${ai.llm-path.kb-abstain:on}")
    private String kbAbstain = "on";

    @org.springframework.beans.factory.annotation.Value("${ai.llm-path.kb-clarification-notice-enabled:true}")
    private boolean kbClarificationNoticeEnabled = true;

    /** 追问解读规则表 (纯函数, 无依赖)。 */
    private final FollowUpResolver followUpResolver = new FollowUpResolver();

    /**
     * 参数收集会话 (缺参追问) 的读写。缺席时 (裸构造的单测) 不做缺参续轮, 行为同旧版。
     * 会话由 7b 的 SlotFillingService 建, 这里只负责「下一句是不是在回答它」。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.ConversationService conversationService;

    /** 任务状态 (挂起 / 恢复 / 识别摘要)。缺席时 (裸构造的单测) 被打断 = 取消, 行为同旧版。 */
    @Autowired(required = false)
    private ConversationTaskStateService taskStateService;

    /** Optional in bare SSE tests; required by the real supplier comparison resolution path. */
    @Autowired(required = false)
    private AIIntentConfigRepository intentConfigRepository;

    /** 短语快捷通道判否定说法用 (与 /execute 同一个服务)。裸构造的单测缺席时不做否定判断。 */
    @Autowired(required = false)
    private QueryPreprocessorService queryPreprocessorService;

    /**
     * 原普通入口独有、PR-3 起两个入口都跑的步骤 (Drools 校验、NEED_MORE_INFO 补问、对话记忆、早期通用问法路由):
     * 单一实现在编排器里, 本管线 (App 流式与 /execute 同一条) 每一轮都调。
     * {@code @Lazy}: 编排器不依赖本类, 不成环; 只有裸构造的单测缺席 (这些步骤不跑)。
     * 生产上必须在 (PR-3 复审 L2): 缺了 Drools / 补问 / 对话记忆 / 早期路由 (含分析流准入) 会被悄悄跳过,
     * 所以是必需依赖, 且本 bean 建好时由 {@link #verifyTurnStepsWired} 实际解析一次 —— 解析不到应用就起不来 (fail closed)。
     */
    @Autowired
    @Lazy
    private IntentExecutionOrchestrator turnSteps;

    /** 只给启动校验用: 懒代理本身永远非 null, 要问容器「到底有没有这个 bean」。 */
    @Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<IntentExecutionOrchestrator> turnStepsBean;

    /**
     * 启动校验: 每轮共用步骤的编排器必须真的在。缺了就让本 bean 创建失败 (普通 profile 下即启动失败) ——
     * ⛔ 不带着「Drools / 记忆 / 分析流准入都不跑」的管线对外服务。
     * ⛔ 不要改回 SmartInitializingSingleton: Spring Boot 的懒加载后处理器对该接口的 bean 一律不懒,
     * lineage-backfill (全局懒加载) 进程会因此在启动时建出本类并带出调度器 / 工具路由等副作用组件
     * (LineageBackfillProcessIsolationTest 在 #1790 上就是这样红的)。{@code @PostConstruct} 只在本 bean 真被建出时跑。
     */
    @jakarta.annotation.PostConstruct
    public void verifyTurnStepsWired() {
        IntentExecutionOrchestrator resolved = turnStepsBean == null ? null : turnStepsBean.getIfAvailable();
        if (resolved == null) {
            throw new IllegalStateException(
                    "SseStreamingService: 每轮共用步骤 (IntentExecutionOrchestrator) 未装配, 流式管线不能对外服务");
        }
    }

    /** Workdesk / Skill 编排输出的摘要 (文字兜底的最后一步, 与原普通入口同一个 bean)。缺席时不做摘要。 */
    @Autowired(required = false)
    private WorkdeskOutputSummarizer workdeskOutputSummarizer;

    @Autowired
    public SseStreamingService(@Lazy AIIntentService aiIntentService,
                               SemanticCacheService semanticCacheService,
                               IntentKnowledgeBase knowledgeBase,
                               AnalysisRouterService analysisRouterService,
                               ObjectMapper objectMapper,
                               ToolRegistry toolRegistry,
                               ToolDispatchService toolDispatchService,
                               DynamicToolSelectionService dynamicToolSelectionService,
                               RoutedLlmClient dashScopeClient,
                               DashScopeConfig dashScopeConfig) {
        this.aiIntentService = aiIntentService;
        this.semanticCacheService = semanticCacheService;
        this.knowledgeBase = knowledgeBase;
        this.analysisRouterService = analysisRouterService;
        this.objectMapper = objectMapper;
        this.toolRegistry = toolRegistry;
        this.toolDispatchService = toolDispatchService;
        this.dynamicToolSelectionService = dynamicToolSelectionService;
        this.dashScopeClient = dashScopeClient;
        this.dashScopeConfig = dashScopeConfig;
    }

    @PreDestroy
    public void destroy() {
        log.info("关闭 SSE 执行器线程池...");
        sseExecutor.shutdown();
        uploadHeartbeats.shutdownNow();
    }

    /**
     * SSE 线程池 — 暴露给 MultiIntentExecutionService 用于并行执行
     */
    public ExecutorService getSseExecutor() {
        return sseExecutor;
    }

    // ==================== 公开方法 ====================

    /**
     * SSE 流式执行意图
     */
    /** Optional so partial contexts / unit constructions keep working; null means "do not trace". */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.agentops.FactoryAgentTraceRecorder factoryTraceRecorder;

    /** The last streamed "result" per emitter; the app's AI chat runs here, not through the facade. */
    private final Map<SseEmitter, IntentExecuteResponse> lastStreamedResult =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * The intent the router resolved for a streamed run. Skill/report branches stream the skill's own
     * response, which carries no intent code, so the trace needs this to name the run.
     */
    private final Map<SseEmitter, String> streamedIntentCode =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * The "complete" status per emitter. A no-match stream sends its "result" as NEED_CLARIFICATION (to show the
     * clarification text) but completes as NO_MATCH, which is the only place the two cases differ.
     */
    private final Map<SseEmitter, String> streamedCompleteStatus =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    void noteStreamedIntent(SseEmitter emitter, String intentCode) {
        if (intentCode != null) {
            streamedIntentCode.put(emitter, intentCode);
        }
    }

    public SseEmitter executeStream(String factoryId, IntentExecuteRequest request,
                                     Long userId, String userRole) {
        SseEmitter emitter = new com.cretas.aims.util.Utf8SseEmitter(SSE_TIMEOUT_MS);

        var miniCancellation = new F006BossQuestionClient.Cancellation();
        registerStreamLifecycle(emitter, miniCancellation);
        long startedAt = System.currentTimeMillis();
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var asyncRequest = WebAsyncUtils.getAsyncManager(attributes.getRequest()).getAsyncWebRequest();
            if (asyncRequest != null) {
                // Register before MVC installs its emitter callback, which marks the emitter complete before invoking onTimeout.
                asyncRequest.addTimeoutHandler(RequestLocaleContext.capture(
                        com.cretas.aims.ai.audit.AiTurnContext.propagate(
                                () -> streamTimeout(emitter, request.getSessionId(), startedAt))));
            }
        }
        // 流在 intent-sse 工作线程上跑, 没有 Servlet 请求, SecurityUtils.currentUserId() 读不到人 ——
        // 库存等「必须有登录上下文」的服务 (#921) 会抛 "Authenticated inventory context is required"
        // (2026-10-06 prod: 仓库员「查库存」每次失败; #944 用 SecurityContext 传递没生效, 因为身份读的是这里)。
        // userId 来自控制器已认证的请求, 在工作线程上绑成「可信用户」作用域, 结束时还原 (线程池复用线程)。
        var actor = com.cretas.aims.security.AuthenticatedActor.fromCurrentRequest().orElse(null);
        var ledgerDecision = arApAmountAccess == null ? null : arApAmountAccess.forActor(factoryId, actor);
        Runnable streamWork = RequestLocaleContext.capture(com.cretas.aims.client.AiLevelRequest.capture(
                levelPolicy != null && levelPolicy.bypassLegacyCache(factoryId),
                com.cretas.aims.security.ArApAmountAccess.carry(ledgerDecision, () -> {
            // 工作线程上的深层外发按路径上的工厂脱敏 (平台账号替某厂对话时同样按那家, Steve 2026-10-29)
            try (var actorScope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(actor);
                 SecurityUtils.Scope ignored = SecurityUtils.trustedUserIdScope(userId);
                 var egressFactory = com.cretas.aims.service.consent.LlmEgressGuard.analysing(factoryId);
                 var flywheel = com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.open()) {
                long startedNanos = System.nanoTime();
                try {
                    executeStreamAsync(emitter, factoryId, request, userId, userRole, miniCancellation);
                } finally {
                    recordStreamedFlywheel(emitter, factoryId, userId, request, flywheel.turn(), startedNanos);
                    recordStreamedFactoryTrace(emitter, factoryId, userId, userRole, startedNanos);
                }
            }
        })));
        try (var ledgerScope = com.cretas.aims.security.ArApAmountAccess.bind(ledgerDecision)) {
            sseExecutor.execute(streamWork);
        }

        return emitter;
    }

    // ==================== 内部方法 ====================

    /**
     * 异步执行流式意图处理
     */
    private void executeStreamAsync(SseEmitter emitter, String factoryId,
                                     IntentExecuteRequest request, Long userId, String userRole) {
        executeStreamAsync(emitter, factoryId, request, userId, userRole, new F006BossQuestionClient.Cancellation());
    }

    private StreamLifecycle registerStreamLifecycle(SseEmitter emitter, F006BossQuestionClient.Cancellation cancellation) {
        return streamLifecycles.computeIfAbsent(emitter, key -> {
            var lifecycle = new StreamLifecycle(cancellation);
            key.onCompletion(lifecycle::disconnect);
            key.onTimeout(lifecycle::disconnect);
            key.onError(error -> lifecycle.disconnect());
            return lifecycle;
        });
    }

    /** package-private so the trace wiring can be tested through the real executeStream worker */
    void executeStreamAsync(SseEmitter emitter, String factoryId,
                                     IntentExecuteRequest request, Long userId, String userRole,
                                     com.cretas.aims.ai.client.F006BossQuestionClient.Cancellation miniCancellation) {
        StreamLifecycle lifecycle = registerStreamLifecycle(emitter, miniCancellation);
        if (lifecycle.closed()) return;
        try {
            long startTime = System.currentTimeMillis();

            // Stateless platform execution still requires a server-resolved principal ID.
            // A missing principal must not be forwarded to a model/provider selector.
            if (userId == null) {
                streamTerminalResponse(emitter, sessionOwnershipFailureResponse(request), startTime);
                return;
            }
            if (com.cretas.aims.util.RetiredAnalysisContext.isRetiredIdentity(factoryId, userRole)
                    || com.cretas.aims.ai.catalog.FactoryIntentCatalog.isRetiredIntent(request.getIntentCode())) {
                streamTerminalResponse(emitter, retiredTenantResponse(), startTime);
                return;
            }
            String tenantDomain = resolveFactoryDomainForTenantCheck(factoryId);
            try {
                com.cretas.aims.util.RetiredAnalysisContext.requireFactory(factoryId, tenantDomain, userRole);
            } catch (com.cretas.aims.exception.BusinessException unavailable) {
                streamTerminalResponse(emitter, unavailable.getCode() == 410
                        ? retiredTenantResponse() : tenantTypeUnavailableResponse(), startTime);
                return;
            }
            // 个人工资明细: 识别之前整轮拒答 (与非流式入口 IntentExecutionOrchestrator.executeInScope 同一守卫)
            if (request != null && com.cretas.aims.ai.tool.PersonalPayRefusalGuard.refuses(request.getUserInput())) {
                streamTerminalResponse(emitter, IntentExecutionOrchestrator.personalPayRefusalResponse(), startTime);
                return;
            }
            // 问别家的成本 / 价格 / 毛利: 识别和权限判定之前整轮拒答 (与非流式入口同一守卫)
            if (request != null && com.cretas.aims.ai.tool.OwnFactoryDataOnlyGuard.refusesBeforeRouting(request.getUserInput())) {
                streamTerminalResponse(emitter, IntentExecutionOrchestrator.externalDataRefusalResponse("stream", factoryId), startTime);
                return;
            }
            boolean trustedFactoryActor = hasBoundFactoryActor(factoryId, userId);
            boolean requestNamesSession = request != null && request.getSessionId() != null
                    && !request.getSessionId().isBlank();
            if (request != null && request.getPageAction() != null && !requestNamesSession) {
                streamTerminalResponse(emitter, ReadPaginationSupport.refusal(isPreviousPaginationRequest(request),
                        "当前会话没有可继续的成功列表查询。"), startTime);
                return;
            }
            if (requestNamesSession && !trustedFactoryActor) {
                streamTerminalResponse(emitter, sessionOwnershipFailureResponse(request), startTime);
                return;
            }
            // Platform/stateless callers may still use unrelated no-session routes. They must
            // never turn their numeric userId into a conversation lookup; only a typed,
            // factory-scoped actor may establish or access server-owned conversation state.
            // 普通入口 /execute 没带 sessionId = 独立一问 (该入口的契约): 不建立、不接上会话 —— 否则
            // getOrCreateContext(sessionId=null) 会接上本人最近一次 (App) 会话, 「100」被当成那边报工追问的回答
            // (#1782 终审 中-1)。App 流式不带 sessionId 时建立新会话。
            boolean standaloneTurn = !requestNamesSession && StreamTurnCollector.standaloneTurnOnCurrentThread();
            ConversationContext sessionContext = trustedFactoryActor && !standaloneTurn
                    ? establishOwnedSession(factoryId, request, userId)
                    : null;
            if (trustedFactoryActor && !standaloneTurn && conversationMemoryService != null && (sessionContext == null
                    || !java.util.Objects.equals(factoryId, sessionContext.getFactoryId())
                    || !java.util.Objects.equals(userId, sessionContext.getUserId())
                    || sessionContext.getSessionId() == null || sessionContext.getSessionId().isBlank())) {
                streamTerminalResponse(emitter, sessionOwnershipFailureResponse(request), startTime);
                return;
            }
            // 识别用最近对话: 与普通入口同一个解析器 (App 的 recentTurns 优先, 否则本人会话记忆里的用户话)
            if (recognitionHistoryResolver != null) {
                recognitionHistoryResolver.materialize(factoryId, trustedFactoryActor ? userId : null, request);
            }

            // 1. 开始事件
            Map<String, Object> startEvent = new LinkedHashMap<>();
            startEvent.put("message", "开始处理...");
            startEvent.put("timestamp", LocalDateTime.now().toString());
            if (request.getSessionId() != null && !request.getSessionId().isBlank()) {
                startEvent.put("sessionId", request.getSessionId());
            }
            sendSseEvent(emitter, "start", startEvent);

            String userInput = request.getUserInput();

            if (isPaginationRequest(request)) {
                executePaginationRequest(emitter, factoryId, request, userId, userRole, startTime);
                return;
            }

            FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute =
                    evaluateFactoryPackRoute(factoryId, request, userRole);
            if (factoryPackRoute.shouldBlock()) {
                streamTerminalResponse(
                        emitter,
                        buildFactoryPackNoMatch(factoryPackRoute, factoryPackRoute.reason()),
                        startTime);
                return;
            }
            boolean factoryPackConstrained = factoryPackRoute.isConstrained();

            // The stream historically ignored explicit intent codes. A constrained Factory Pack
            // must converge explicit and recognized intents before any Restaurant/general/skill
            // route can run, without adding an LLM call.
            // 2026-10-03: 非能力包工厂也认显式意图码 —— 澄清按钮点选后 App 带着「意图码 + 原话」
            // 回来 (此前 App 把按钮上的名字当一句新话再识别一遍, 原话里的数量等信息就丢了)。
            // 显式码只换掉「识别」这一步: 权限码 / 审批 / 业态门 / W0 写确认 / 咨询页拦写
            // 全部照常在 executeAndStreamResult 及其下游执行。查意图只认在用未删的。
            // 澄清选项的文字回复 (「1」「完成工序」) = 点了那个按钮: 换成「原话 + 选中的意图码」, 走下面的显式意图路径
            // (普通入口同一个方法, 见 ClarificationCandidateService.applyChoicePick)
            // 1.2 否定说法 (W1b, 两入口一份 —— PR-3 前只有原普通入口在这个时机判; PR-2b C 类 #9):
            //     显式意图码 (按钮点选 / 确认后执行) 不判, 用户明确选了要做什么。
            //     VETO_READ (「别查库存了」) → 先澄清, 不认选项回复、不续缺参、不恢复任务、不出追问确认按钮;
            //     VETO_WRITE (「不要报工」) → 不认选项回复、不恢复任务、不出追问确认按钮、不进早期闲聊 / 短语快捷,
            //     交给识别层 (它自己的否决闸把写变成只读孪生 / 域外, 从不执行写)。缺参续轮照常 (同原普通入口)。
            QueryPreprocessorService.NegationKind negation = request.getIntentCode() == null
                    || request.getIntentCode().isBlank()
                    ? detectNegation(userInput) : QueryPreprocessorService.NegationKind.NONE;
            if (negation == QueryPreprocessorService.NegationKind.VETO_READ) {
                log.info("[W1b] VETO_READ → clarification (no shortcut, no continuation, no execution)");
                streamTerminalResponse(emitter, IntentTurnSharedSteps.negationVetoClarification(), startTime);
                return;
            }
            boolean negationVetoWrite = negation == QueryPreprocessorService.NegationKind.VETO_WRITE;
            // B355-S1A: 点的是选项会话里的「分析已选的表」(按钮 / 回「1」/ 回名称): 按会话里存的 uploadId 先验后落选,
            // 验不过 = 同一句拒绝且选项会话原样保留; 不信客户端 intentCode / uploadId。
            // 按钮 (intentCode 以 UPLOAD_ANALYSIS 开头) 而选项会话已用 / 过期 / 作废 / 验不出 = 一个失效终态,
            // 不落识别、不续办、不开流 (否则会静默改由系统能力回答, 用户以为是表里的数)。
            boolean uploadButton = uploadAnalysisEntry != null
                    && UploadAnalysisEntryService.isChoiceCode(request.getIntentCode());
            if (uploadAnalysisEntry != null
                    && (uploadButton || (!factoryPackConstrained && trustedFactoryActor && !negationVetoWrite))) {
                UploadAnalysisEntryService.Pick uploadPick = !factoryPackConstrained && trustedFactoryActor && !negationVetoWrite
                        ? uploadAnalysisEntry.peekPick(conversationService, request, factoryId, userId) : null;
                if (uploadPick == null && uploadButton) {
                    streamTerminalResponse(emitter, UploadAnalysisEntryService.expiredChoice(), startTime);
                    return;
                }
                if (uploadPick != null) {
                    UploadAnalysisEntryService.Verification pickVerification =
                            uploadAnalysisEntry.verifyPick(factoryId, uploadPick, request);
                    if (!pickVerification.ok()) {
                        streamTerminalResponse(emitter, pickVerification.denial(), startTime);
                        return;
                    }
                    java.util.Optional<com.cretas.aims.service.ConversationService.ClarificationPick> settled =
                            conversationService.resolveClarificationChoice(
                                    factoryId, userId, request.getSessionId(), uploadPick.reply());
                    if (settled.isPresent() && settled.get().getIntentCode() != null
                            && settled.get().getIntentCode().equals(
                                    UploadAnalysisEntryService.CHOICE_PREFIX + pickVerification.uploadId())) {
                        request.setIntentCode(null);
                        request.setUserInput(settled.get().getOriginalInput());
                        closeOpenSlotSession(factoryId, userId, settled.get().getPriorSlotSessionId());
                        IntentExecuteResponse picked = streamUpload(
                                emitter, lifecycle, factoryId, request, userId, userRole, pickVerification.uploadId());
                        if (lifecycle.closed()) return;
                        streamTerminalResponse(emitter, picked, startTime);
                        return;
                    }
                    if (uploadButton) {
                        streamTerminalResponse(emitter, UploadAnalysisEntryService.expiredChoice(), startTime);
                        return;
                    }
                }
            }
            // A SELECT_INTENT button repeats the original question. Convert only a stored
            // option to its ordinal so the same admission and consumption as a typed pick run.
            boolean groupButton = isConfiguredGroupButton(request);
            String buttonCode = request.getIntentCode();
            String buttonQuestion = request.getUserInput();
            if (groupButton) {
                var stored = trustedFactoryActor && !factoryPackConstrained && !negationVetoWrite
                        && conversationService != null && request.getSessionId() != null
                        ? conversationService.getSession(factoryId, userId, request.getSessionId()).orElse(null) : null;
                if (stored != null && stored.isClarificationChoice() && !stored.isExpired()
                        && stored.getStatus() == com.cretas.aims.entity.conversation.ConversationSession.SessionStatus.ACTIVE
                        && buttonQuestion != null && !buttonQuestion.isBlank() && buttonQuestion.equals(stored.getOriginalInput())) {
                    var options = stored.getCandidates();
                    for (int i = 0; i < options.size(); i++) {
                        if (buttonCode.equals(options.get(i).getIntentCode())) {
                            request.setUserInput(Integer.toString(i + 1));
                            request.setIntentCode(null);
                            break;
                        }
                    }
                }
            }
            boolean authorizedClarificationChoice = false;
            if (!factoryPackConstrained && trustedFactoryActor && !negationVetoWrite && conversationService != null
                    && (request.getIntentCode() == null || request.getIntentCode().isBlank())
                    && request.getSessionId() != null && request.getUserInput() != null) {
                var choice = conversationService.peekClarificationChoice(factoryId, userId,
                        request.getSessionId(), request.getUserInput());
                if (choice != null && choice.isPresent()) {
                    var chosenIntent = writeConversationAdmission.resolveForChoice(factoryId, choice.get());
                    var denied = chosenIntent.isEmpty() ? Optional.of("没有权限继续：无法确认操作权限。")
                            : chosenIntent.get().getToolName() == null || chosenIntent.get().getToolName().isBlank()
                            ? clarificationCandidateService == null ? Optional.of("没有权限继续：无法确认 Skill 权限。")
                                : clarificationCandidateService.skillChoiceRefusal(chosenIntent.get(), factoryId, userId, userRole)
                            : writeConversationAdmission.byIntent(factoryId, userId, choice.get());
                    if (denied.isPresent()) {
                        streamTerminalResponse(emitter, IntentExecuteResponse.builder().status("NO_PERMISSION")
                                .message(denied.get()).formattedText(denied.get())
                                .executedAt(LocalDateTime.now()).build(), startTime);
                        return;
                    }
                    authorizedClarificationChoice = true;
                } else {
                    // An unrelated new question still cancels a live choice, as before. Do not
                    // let the resolver write TIMEOUT for an expired choice before admission.
                    var existing = conversationService.getSession(factoryId, userId, request.getSessionId());
                    if (existing != null && existing.isPresent() && existing.get().isClarificationChoice()
                            && (existing.get().isExpired() || existing.get().getStatus()
                                != com.cretas.aims.entity.conversation.ConversationSession.SessionStatus.ACTIVE)) {
                        var options = existing.get().getCandidates();
                        int index = com.cretas.aims.service.ClarificationChoiceMatcher.match(request.getUserInput(), options);
                        if (index >= 0 && intentToolGroups != null && intentToolGroups.candidates(options.get(index).getIntentCode()) != null) {
                            streamTerminalResponse(emitter, DynamicToolSelectionService.groupUnavailable(), startTime);
                            return;
                        }
                    }
                    authorizedClarificationChoice = existing != null && existing.filter(s ->
                            s.isClarificationChoice() && !s.isExpired()).isPresent();
                }
            }
            boolean pickedChoice = authorizedClarificationChoice
                    && ClarificationCandidateService.applyChoicePick(conversationService, request, factoryId, userId);
            if (pickedChoice && intentToolGroups != null && intentToolGroups.candidates(request.getIntentCode()) != null
                    && (request.getUserInput() == null || request.getUserInput().isBlank())) {
                streamTerminalResponse(emitter, DynamicToolSelectionService.groupUnavailable(), startTime);
                return;
            }
            if (groupButton && (!pickedChoice || !buttonCode.equals(request.getIntentCode())
                    || !buttonQuestion.equals(request.getUserInput()))) {
                streamTerminalResponse(emitter, DynamicToolSelectionService.groupUnavailable(), startTime);
                return;
            }
            if (pickedChoice) {
                log.info("[SSE] 澄清选项文字回复已按选中处理: session={}, intent={}",
                        request.getSessionId(), request.getIntentCode());
            }
            Optional<AIIntentConfig> explicitIntent =
                    request.getIntentCode() == null || request.getIntentCode().isBlank()
                            ? Optional.empty()
                            : resolveStreamingIntentByCode(factoryId, request.getIntentCode());
            if (SupplierComparisonReadIntent.CODE.equals(request.getIntentCode())
                    && explicitIntent.isEmpty()) {
                streamSupplierIntentUnavailable(emitter, startTime);
                return;
            }
            if (explicitIntent.isPresent()
                    && SupplierComparisonReadIntent.CODE.equals(explicitIntent.get().getIntentCode())) {
                String admissionDenied = permissionDeniedMessage(
                        factoryId, explicitIntent.get(), userId, userRole);
                if (admissionDenied != null) {
                    streamNoPermission(emitter, explicitIntent.get(), admissionDenied, startTime);
                    return;
                }
            }
            // A confirmed selection is bound to its resolved code. A stale selection must
            // never be reinterpreted as a new query. forceExecute alone confirms nothing.
            if (!factoryPackConstrained && explicitIntent.isEmpty()
                    && request.getIntentCode() != null && !request.getIntentCode().isBlank()
                    && (pickedChoice || Boolean.TRUE.equals(request.getForceExecute())
                        || (request.getContext() != null
                            && Boolean.TRUE.equals(request.getContext().get("clarificationSelection"))))) {
                streamTerminalResponse(emitter, buildClarificationResponseForStream(
                        IntentMatchResult.empty(userInput), factoryId, userId, userRole, request.getMode()), startTime);
                return;
            }
            if (!factoryPackConstrained && explicitIntent.isPresent()) {
                AIIntentConfig intent = explicitIntent.get();
                if (intent.getToolName() != null) {
                    ToolExecutor tool = toolRegistry.getExecutor(intent.getToolName()).orElse(null);
                    if (tool != null && tool.getAccessMode() == ToolExecutor.AccessMode.WRITE) {
                        var denied = writeConversationAdmission.check(tool, factoryId, userId, intent);
                        if (denied.isPresent()) {
                            streamNoPermission(emitter, intent, denied.get(), startTime);
                            return;
                        }
                    }
                }
                sendSseEvent(emitter, "intent_recognized", intentRecognizedEvent(intent, 1.0d,
                        "EXPLICIT"));
                recordClarificationSelection(factoryId, userId, userRole, request, intent);
                // 点了按钮 = 用户自己选了要做什么; 之前没答完的缺参追问作废, 免得下一个数字被它截走
                closeOpenSlotSession(factoryId, userId, request, "explicit-intent");
                executeAndStreamResult(
                        emitter, factoryId, request, intent, userId, userRole, startTime,
                        IntentMatchResult.builder()
                                .bestMatch(intent)
                                .confidence(1.0d)
                                .matchMethod(IntentMatchResult.MatchMethod.EXACT)
                                .requiresConfirmation(false)
                                .questionType(QuestionType.OPERATIONAL_COMMAND)
                                .build(),
                        factoryPackRoute, false, true, pickedChoice);
                return;
            }
            if (factoryPackConstrained
                    && request.getIntentCode() != null
                    && !request.getIntentCode().isBlank()) {
                if (explicitIntent.isEmpty()) {
                    streamTerminalResponse(
                            emitter,
                            buildFactoryPackNoMatch(factoryPackRoute, "explicit-intent-not-found"),
                            startTime);
                    return;
                }
                AIIntentConfig intent = explicitIntent.get();
                IntentMatchResult explicitMatch = IntentMatchResult.builder()
                        .bestMatch(intent)
                        .confidence(1.0d)
                        .matchMethod(IntentMatchResult.MatchMethod.EXACT)
                        .requiresConfirmation(false)
                        .questionType(QuestionType.OPERATIONAL_COMMAND)
                        .build();
                sendSseEvent(emitter, "intent_recognized", intentRecognizedEvent(intent, 1.0d,
                        "EXPLICIT"));
                executeAndStreamResult(
                        emitter, factoryId, request, intent, userId, userRole, startTime,
                        explicitMatch, factoryPackRoute, false, true, false);
                return;
            }


            // 2026-10-04 追问解读: 「好了 / 下一个 / 再加十公斤 / 批了吧」+ App 带回的 lastAction
            // → 确认按钮 (不执行)。在早期问题类型检测之前 —— 否则「好了」会被当闲聊流式回复;
            // 显式意图码 (点了按钮回来) 已在上面处理, 不会再进这里。能力包受限路由与餐饮租户不走。
            // 2026-10-06 缺参续轮在它前面: 上一轮刚问了「请提供工序任务ID」, 「1827」是在回答那个问题。
            // 任务状态 (终审 S1): 这一轮开始时有没有正在问参数的任务。有 → 这一轮要么回答它、要么打断它,
            // 不在同一轮里再恢复 (同一句话既打断又恢复 = 原地吞话)。
            // 只查一次会话: 续轮用的就是这一份 (再查一次会读到另一份 —— 中间可能已被别的请求改过)
            Optional<com.cretas.aims.entity.conversation.ConversationSession> openAtStart = factoryPackConstrained
                    ? Optional.empty() : openSlotSession(factoryId, userId, request);
            boolean openTaskAtStart = openAtStart.isPresent();
            String priorSlotSessionId = openAtStart.map(
                    com.cretas.aims.entity.conversation.ConversationSession::getSessionId).orElse(null);
            if (!factoryPackConstrained
                    && streamSlotContinuation(emitter, factoryId, request, userId, userRole, startTime,
                            factoryPackRoute, openAtStart)) {
                return;
            }
            // 已有的栈顶/明确任务名恢复。其余表述继续进入识别。
            if (!factoryPackConstrained && trustedFactoryActor && !openTaskAtStart && !negationVetoWrite
                    && streamTaskResume(emitter, factoryId, request, userId, null, false, startTime)) {
                return;
            }
            if (!factoryPackConstrained && !negationVetoWrite
                    && streamFollowUpConfirmation(emitter, factoryId, request, userId, userRole, startTime)) {
                return;
            }
            // 2. 查询语义缓存
            // 第 3b 步: 带最近对话的轮次也不读语义缓存 (缓存键只有工厂+原话, 不含上下文)。
            boolean skipCacheForScopedRequest = factoryPackConstrained
                    || !recentTurns(request).isEmpty();
            SemanticCacheHit cacheHit = skipCacheForScopedRequest
                    ? SemanticCacheHit.miss(0L)
                    : semanticCacheService.queryCache(factoryId, userInput);

            if (!skipCacheForScopedRequest && cacheHit.isHit()) {
                sendSseEvent(emitter, "cache_hit", Map.of(
                        "hitType", cacheHit.getHitType(),
                        "similarity", cacheHit.getSimilarity() != null ? cacheHit.getSimilarity() : 1.0,
                        "latencyMs", cacheHit.getLatencyMs()
                ));

                // The factory/input cache has no actor, permissions, mode or conversation
                // scope. A hit is metadata only, as on /execute: never replay business rows
                // or old intent configuration/parameters. Continue fresh recognition so
                // clarification, current admission and tool scope checks all run below.
                // ⛔ 工艺保密 (Steve 2026-10-29): 缓存里是按「工厂 + 原话」存的完整执行结果, 不分调用者;
                // 回放前必须先按调用者的保密访问档位隔离 (工厂 + 调用者能 FULL 查看的保密产品集合),
                // 没有这层隔离不许回放 (见 SemanticCacheServiceImpl.cacheResult)。
            } else {
                sendSseEvent(emitter, "cache_miss", Map.of(
                        "latencyMs", cacheHit.getLatencyMs()
                ));
            }

            // 4. 意图识别
            sendSseEvent(emitter, "progress", Map.of(
                    "stage", "intent_recognition",
                    "message", "正在识别意图..."
            ));

            // B355-S1A 单一入口: 新契约 + 已选上传表 + 本厂开关打开时, 已验证的上传源并进下面这一次正常识别
            // (不单独再识别); 归属 / 状态不过 = 同一句拒绝、零模型请求。位置在会话续问 / 点选 / 确认 / 分页之后。
            Long verifiedUpload = null;
            if (uploadAnalysisEntry != null && uploadAnalysisEntry.wantsUploadEntry(request)
                    && (!trustedFactoryActor || factoryPackConstrained
                    || !uploadAnalysisEntry.applies(factoryId, request))) {
                // B355-S1B M4: 页面按「开」发了, 但入口现在不可用: 明确终态, 不落识别 (否则系统能力会静默回答)。
                streamTerminalResponse(emitter, UploadAnalysisEntryService.entryOff(), startTime);
                return;
            }
            if (uploadAnalysisEntry != null && trustedFactoryActor && !factoryPackConstrained
                    && uploadAnalysisEntry.applies(factoryId, request)) {
                UploadAnalysisEntryService.Verification verification =
                        uploadAnalysisEntry.verify(factoryId, request.getUploadId());
                if (!verification.ok()) {
                    streamTerminalResponse(emitter, verification.denial(), startTime);
                    return;
                }
                verifiedUpload = verification.uploadId();
            }

            if (trustedFactoryActor && !factoryPackConstrained && verifiedUpload == null
                    && "READ".equalsIgnoreCase(request.getMode())) {
                IntentExecuteResponse chartAnswer = resolveAskChart(factoryId, userId, userRole, request, userInput);
                if (chartAnswer != null) {
                    streamTerminalResponse(emitter, chartAnswer, startTime);
                    return;
                }
            }

            // 任务状态摘要 (白名单, 见 TaskStateSummary): 开关关 / 没有任务时为空。
            Map<String, Object> taskState = taskStateService != null && trustedFactoryActor
                    ? taskStateService.summary(factoryId, userId, request.getSessionId()) : Map.of();
            // 3.9 读工具新路径 (ARCH-LLM-TOOLS-P2): 开关开时, 先让模型在「调用者有权限的首批读工具」里选一个并填参数。
            //     选中 → 按绑定意图走与识别分支同一个执行入口 (意图权限 / 咨询页拦写 / 审批 / 业态门 / RBAC / 读权限闸 / 审计照旧);
            //     其余 (转交、出错、超时、参数不合) → 什么都不发, 原样落到下面的旧识别。写操作因此仍由旧管线出确认卡。
            //     这里没有任何句子规则: 条件都是结构性的 (开关、身份、没有在办任务、没有显式意图码 / 翻页 / 上传表)。
            if (readToolPath != null && trustedFactoryActor && !factoryPackConstrained && verifiedUpload == null
                    && negation == QueryPreprocessorService.NegationKind.NONE && !openTaskAtStart
                    && taskState.isEmpty() && request.getPageAction() == null
                    && (request.getIntentCode() == null || request.getIntentCode().isBlank())
                    && !Boolean.TRUE.equals(request.getPreviewOnly())
                    && streamReadToolPath(emitter, factoryId, request, userId, userRole, userInput, startTime,
                            factoryPackRoute)) {
                return;
            }

            IntentMatchResult matchResult;
            try (UploadRecognitionScope uploadScope = verifiedUpload == null ? null
                    : UploadRecognitionScope.open(verifiedUpload);
                 // WEIMEI-ASK-1212 r2: 只有这里的识别声明能合成多项只读回答 (下面的挂钩); 其它识别调用方不声明
                 MultiReadRecognitionScope multiReadScope = MultiReadRecognitionScope.open()) {
                // spec §8.2 洞②: 流式路径同样把 tab 模式带进识别层, 否则咨询 tab 走 SSE 时
                // 候选集里仍然留着写意图 (多意图执行/兜底重排会用到它们)。
                Long recognizerUserId = trustedFactoryActor ? userId : null;
                String recognizerSessionId = trustedFactoryActor ? request.getSessionId() : null;
                // 识别候选按权限收窄 (操作 tab): 与普通入口同一个方法 (IntentTurnSharedSteps)
                java.util.Set<String> filterPermissions = IntentTurnSharedSteps.recognitionPermissionFilter(
                        request.getMode(), userId, factoryId, intentPermissionGate);
                matchResult = taskState.isEmpty()
                        ? aiIntentService.recognizeIntentWithConfidence(
                                userInput, factoryId, 3, recognizerUserId, userRole, recognizerSessionId,
                                request.getMode(), filterPermissions, recentTurns(request))
                        : aiIntentService.recognizeIntentWithConfidence(
                                userInput, factoryId, 3, recognizerUserId, userRole, recognizerSessionId,
                                request.getMode(), filterPermissions, recentTurns(request), taskState);
            } catch (LlmSchemaValidationException e) {
                IntentExecuteResponse validationFailureResponse = buildValidationFailureResponse(e);
                sendSseEvent(emitter, "result", validationFailureResponse);
                sendSseEvent(emitter, "complete", Map.of(
                        "status", "VALIDATION_FAILED",
                        "cacheHit", false,
                        "totalLatencyMs", System.currentTimeMillis() - startTime
                ));
                completeStream(emitter);
                return;
            }

            String levelTicket = com.cretas.aims.client.AiLevelRequest.takeResponseTicket();
            if (levelTicket != null && !(verifiedUpload != null && UploadAnalysisEntryService.choseUpload(matchResult))) {
                sendSseEvent(emitter, "ai_turn", Map.of("turnId", levelTicket));
            }
            com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.noteRecognition(matchResult);

            if ("READ".equalsIgnoreCase(request.getMode()) && matchResult.getReadOnlyWriteRequest() != null) {
                String code = matchResult.getReadOnlyWriteRequest().intentCode();
                AIIntentConfig writeIntent = code == null ? null : aiIntentService.getIntentByCode(factoryId, code)
                        .filter(candidate -> intentAccessModeFilter != null && intentAccessModeFilter.isWriteIntent(candidate))
                        .orElse(null);
                boolean canOperate = trustedFactoryActor && !factoryPackConstrained && writeIntent != null
                        && !Boolean.TRUE.equals(writeIntent.getRequiresApproval()) && intentPermissionGate != null
                        && intentPermissionGate.check(writeIntent, userId, userRole).isAllowed();
                streamTerminalResponse(emitter,
                        IntentTurnSharedSteps.readModeWriteBlockedResponse(writeIntent, canOperate), startTime);
                return;
            }

            // Only short-circuit paths that skip the ordinary clarification check.
            // Matched turns below still need validated resume and explicit-note handling.
            if (matchResult.getBestMatch() != null && matchResult.asksForClarification()
                    && (factoryPackConstrained || verifiedUpload != null || MultiReadAnswerService.requested(matchResult)
                        || !matchResult.hasMatch())) {
                if (factoryPackConstrained) {
                    streamTerminalResponse(emitter, buildFactoryPackNoMatch(factoryPackRoute, "intent-not-allowed"), startTime);
                } else {
                    streamRecognitionClarification(emitter, factoryId, userId, userRole, request,
                            matchResult, trustedFactoryActor, startTime, priorSlotSessionId);
                }
                return;
            }

            // 这一次识别选了上传表: 逐块转发上传流, 恰好一个终态; 选了系统能力 / 先问则照原流程用这一次结果继续
            if (verifiedUpload != null && UploadAnalysisEntryService.choseUpload(matchResult)) {
                IntentExecuteResponse uploadResult = streamUpload(
                        emitter, lifecycle, factoryId, request, userId, userRole, verifiedUpload);
                if (lifecycle.closed()) return;
                streamTerminalResponse(emitter, uploadResult, startTime);
                return;
            }

            if (verifiedUpload != null && matchResult.getBestMatch() != null
                    && UploadAnalysisEntryService.CODE.equals(matchResult.getBestMatch().getIntentCode())) {
                IntentExecuteResponse upClarify = buildClarificationResponseForStream(
                        matchResult, factoryId, userId, userRole, request.getMode());
                upClarify = ClarificationCandidateService.attachChoiceSession(
                        conversationService, upClarify, factoryId, userId, userInput, priorSlotSessionId);
                streamTerminalResponse(emitter, upClarify, startTime);
                return;
            }

            if (negationVetoWrite && matchResult.hasMatch()
                    && IntentExecutionOrchestrator.isWriteIntentDeclarationAware(
                            matchResult.getBestMatch(), intentAccessModeFilter, writeGuardService)) {
                streamTerminalResponse(emitter, IntentTurnSharedSteps.negationVetoClarification(), startTime);
                return;
            }

            // WEIMEI-ASK-1212: 决策层判这句话要几项只读数据 ⇒ 逐项走显式意图路径 (权限 / 遮价照旧) 再合成一条。
            // r2: 不合并 (有写 / 认不出 / 某项要用户再动一步 / 本轮条件不允许) ⇒ 回到改动前的澄清按钮,
            // ⛔ 不单独执行 bestMatch (悄悄少答一项, 第一项还会再执行一次)。
            boolean multiReadDeclined = false;
            if (MultiReadAnswerService.requested(matchResult)) {
                IntentExecuteResponse multi = multiReadAnswerService != null && !factoryPackConstrained
                        && trustedFactoryActor && !negationVetoWrite
                        ? multiReadAnswerService.answer(factoryId, request, matchResult, userId, userRole)
                        : null;
                if (multi != null) {
                    noteStreamedIntent(emitter, multi.getIntentCode());
                    streamTerminalResponse(emitter, multi, startTime);
                    return;
                }
                matchResult = MultiReadAnswerService.asClarification(matchResult);
                multiReadDeclined = true;
            }

            // SUSPEND-RESUME-1212: 决策模型给的是「请选择」(没有选中), 但它候选里排在最前的那件事 —— 直接是最近挂起的
            // 那个任务, 或排在「继续上一件事」类选项之后紧跟着的就是它; 两种先后都要求候选里有继续类选项 (B687) —— 指向任务状态里的栈顶挂起任务: 按「模型选中了
            // 那个挂起任务」走下面与选中时同一条准入 + 恢复 (意图权限 / 写准入 / 只读页拦写 / 审批 / 新值不恢复全部照旧;
            // 只恢复槽位, 补齐后仍出写确认)。依据只有模型的候选顺序与结构化任务状态, 不看原话。没有挂起任务 = 原样澄清。
            IntentMatchResult modelClarification = null;
            // WEIMEI-ASK-1212 × SUSPEND-RESUME: 多项只读没合并而回到按钮时不走挂起任务恢复 (模型选的是一组只读, 不是「请选择」),
            // 多项只读请求永远接不到挂起的写任务。
            // CONTINUE-RESUME-1215: 模型直接选中了「继续上一件事」类选项 (不是「请选择」) 时同样处理 —— 见 continuationSelected。
            if (!multiReadDeclined && (!matchResult.hasMatch() || continuationSelected(matchResult))
                    && trustedFactoryActor && !factoryPackConstrained && !openTaskAtStart
                    && !negationVetoWrite && verifiedUpload == null && !Boolean.TRUE.equals(request.getPreviewOnly())
                    && !Boolean.TRUE.equals(request.getSkipSlotFilling())) {
                IntentMatchResult chosen = clarificationChoosingSuspendedTask(factoryId, matchResult, taskState);
                if (chosen != null) {
                    log.info("[SSE][TaskResume] 模型澄清候选指向栈顶挂起任务, 按选中该任务处理: intent={}",
                            chosen.getBestMatch().getIntentCode());
                    modelClarification = matchResult;
                    matchResult = chosen;
                }
            }

            // 5. 处理识别结果
            if (!matchResult.hasMatch()) {
                if (factoryPackConstrained) {
                    String reason = matchResult.getQuestionType() == QuestionType.GENERAL_QUESTION
                            || matchResult.getQuestionType() == QuestionType.CONVERSATIONAL
                            ? "general-analysis-not-allowed"
                            : "intent-not-allowed";
                    streamTerminalResponse(
                            emitter, buildFactoryPackNoMatch(factoryPackRoute, reason), startTime);
                } else if (matchResult.getTimingMs() != null
                        && Long.valueOf(1L).equals(matchResult.getTimingMs().get("purposeConfirmationOnly"))) {
                    // Only a grounded, cited KB answer may precede this model-requested
                    // clarification. No hit or any failure leaves the original choices intact.
                    KbFallback[] fallback = {KbFallback.DISABLED};
                    if (!negationVetoWrite && !"off".equalsIgnoreCase(kbAbstain)
                            && Long.valueOf(1L).equals(matchResult.getTimingMs().get("kbClarificationNoneWinner"))
                            && matchResult.getMatchMethod() != IntentMatchResult.MatchMethod.REJECTED
                            && strictKbAnswered(emitter, factoryId, userId, userRole, request.getSessionId(),
                                    userInput, matchResult.getQuestionType(), startTime, new boolean[]{false}, false, true, fallback)) {
                        return;
                    }
                    streamClarification(emitter, matchResult, factoryId, userId, userRole, request.getMode(),
                            userInput, trustedFactoryActor, fallback[0], startTime, priorSlotSessionId);
                } else {
                    boolean[] kbAttempted = {false};
                    if (matchResult.getMatchMethod() != IntentMatchResult.MatchMethod.REJECTED
                            && !Boolean.TRUE.equals(matchResult.getRequiresConfirmation())
                            && strictKbAnswered(emitter, factoryId, userId, userRole, request.getSessionId(),
                                    userInput, matchResult.getQuestionType(), startTime, kbAttempted, false, false)) {
                        return;
                    }
                    if (!negationVetoWrite && turnSteps != null
                            && matchResult.getMatchMethod() != IntentMatchResult.MatchMethod.REJECTED
                            && !Boolean.TRUE.equals(matchResult.getRequiresConfirmation())) {
                        IntentExecuteResponse routed = turnSteps.routeEarlyGeneralQuestion(
                                factoryId, userInput, matchResult.getQuestionType(), request, userId, userRole);
                        if (routed != null) {
                            streamTerminalResponse(emitter, routed, startTime);
                            return;
                        }
                    }
                    if (IntentTurnSharedSteps.answersGeneralQuestionDirectly(matchResult, userInput)) {
                        streamConversationalResponse(emitter, factoryId, userId, userRole,
                                request.getSessionId(), userInput, matchResult.getQuestionType(),
                                request.getEnableThinking(), request.getThinkingBudget(), startTime, miniCancellation, kbAttempted);
                    } else {
                        IntentExecuteResponse noMatchResponse = buildNoMatchResponseForStream(matchResult, factoryId);
                        boolean abstained = matchResult.getTimingMs() != null
                                && Long.valueOf(1L).equals(matchResult.getTimingMs().get("decisionModelAbstained"))
                                && matchResult.getBestMatch() == null
                                && !Boolean.TRUE.equals(matchResult.getRequiresConfirmation())
                                && matchResult.getMatchMethod() != IntentMatchResult.MatchMethod.REJECTED
                                && !Long.valueOf(1L).equals(matchResult.getTimingMs().get("mergedCancel"));
                        if (abstained && !"off".equalsIgnoreCase(kbAbstain) && kbAnswerPath != null && !kbAttempted[0]) {
                            String entry = StreamTurnCollector.standaloneTurnOnCurrentThread() ? "execute" : "stream";
                            var mode = kbAnswerPath.mode(factoryId, entry);
                            KbFallback[] fallback = {KbFallback.DISABLED};
                            if (mode == com.cretas.aims.ai.kbanswer.KbAnswerMode.ON
                                    && strictKbAnswered(emitter, factoryId, userId, userRole, request.getSessionId(),
                                            userInput, matchResult.getQuestionType(), startTime, kbAttempted, true, true,
                                            fallback)) return;
                            // The JSON client can otherwise send this unresolved turn to general analysis.
                            if (emitter instanceof StreamTurnCollector.CollectingEmitter
                                    && kbClarificationNoticeEnabled && fallback[0] == KbFallback.CANNOT_CONFIRM) {
                                streamClarification(emitter, matchResult, factoryId, userId, userRole, request.getMode(),
                                        userInput, trustedFactoryActor, fallback[0], startTime, priorSlotSessionId);
                                return;
                            }
                            if (mode == com.cretas.aims.ai.kbanswer.KbAnswerMode.SHADOW) {
                                var redacted = llmEgressGuard.texts(KB_EGRESS_SITE, factoryId, userInput);
                                if (!redacted.refused()) kbAnswerPath.shadow(factoryId, entry, userId, userRole,
                                        redacted.text(0), noMatchResponse.getMessage());
                            }
                        }
                        sendSseEvent(emitter, "result", noMatchResponse);
                        sendSseEvent(emitter, "complete", Map.of(
                                "status", noMatchCompleteStatus(matchResult),
                                "cacheHit", false,
                                "totalLatencyMs", System.currentTimeMillis() - startTime
                        ));
                        completeStream(emitter);
                    }
                }
                return;
            }

            AIIntentConfig intent = matchResult.getBestMatch();
            Optional<AIIntentConfig> canonicalIntent = canonicalizeStreamingIntent(factoryId, intent);
            if (canonicalIntent.isEmpty()) {
                streamSupplierIntentUnavailable(emitter, startTime);
                return;
            }
            noteStreamedIntent(emitter, canonicalIntent.get().getIntentCode());
            if (canonicalIntent.get() != intent) {
                intent = canonicalIntent.get();
                matchResult = matchResult.toBuilder().bestMatch(intent).build();
            }
            if (SupplierComparisonReadIntent.CODE.equals(intent.getIntentCode())) {
                String admissionDenied = permissionDeniedMessage(factoryId, intent, userId, userRole);
                if (admissionDenied != null) {
                    streamNoPermission(emitter, intent, admissionDenied, startTime);
                    return;
                }
            }
            sendSseEvent(emitter, "intent_recognized", intentRecognizedEvent(intent, matchResult.getConfidence(),
                    matchResult.getMatchMethod() != null ? matchResult.getMatchMethod().name() : "UNKNOWN"));

            // Pack-constrained intents authorize and terminate here. This deliberately precedes
            // generic confirmation, legacy Skill and slot-filling branches so none can bypass the
            // Pack allowlist or turn a declared workflow mutation into execution.
            if (factoryPackConstrained) {
                executeAndStreamResult(
                        emitter, factoryId, request, intent, userId, userRole, startTime,
                        matchResult, factoryPackRoute);
                return;
            }

            // 6. 识别澄清。整句明确指定的微信内部备注已经消除意图歧义，仍须经过下方写操作的全部准入。
            Map<String, Object> explicitWechatNote = trustedFactoryActor
                    && "WECHAT_CREATE".equals(intent.getIntentCode())
                    && "wechat_record_create".equals(intent.getToolName())
                    ? WechatRecordCreateTool.explicitInternalNoteParameters(request.getUserInput()) : Map.of();
            Map<String, Object> existingContext = request.getContext();
            boolean conflictingWechatParameters = existingContext != null && explicitWechatNote.entrySet().stream()
                    .anyMatch(e -> !e.getValue().equals(existingContext.getOrDefault(e.getKey(), e.getValue())));
            boolean needsClarification = conflictingWechatParameters || (explicitWechatNote.isEmpty()
                    && matchResult.asksForClarification());
            boolean mayResumeSelectedTask = trustedFactoryActor && !openTaskAtStart && !negationVetoWrite
                    && verifiedUpload == null && explicitWechatNote.isEmpty()
                    && !Boolean.TRUE.equals(request.getPreviewOnly()) && !Boolean.TRUE.equals(request.getSkipSlotFilling())
                    && mayResumeSelectedTask(matchResult, intent.getIntentCode(), taskState);
            if (needsClarification && !mayResumeSelectedTask) {
                if (trustedFactoryActor && IntentExecutionOrchestrator.isWriteIntentDeclarationAware(
                        intent, intentAccessModeFilter, writeGuardService)) {
                    String denied = permissionDeniedMessage(factoryId, intent, userId, userRole);
                    if (denied != null) {
                        streamNoPermission(emitter, intent, denied, startTime);
                        return;
                    }
                }
                streamRecognitionClarification(emitter, factoryId, userId, userRole, request,
                        modelClarification != null ? modelClarification : matchResult,
                        trustedFactoryActor, startTime, priorSlotSessionId);
                return;
            }

            // 6.5 意图权限 → 咨询 tab 拦写 → 审批, 与普通入口同序同判定 (IntentTurnSharedSteps):
            //     先于 Skill / 抽参 / 缺参追问 —— 咨询 tab 的写意图不追问参数, 需审批的不进执行层。
            String intentDenied = permissionDeniedMessage(factoryId, intent, userId, userRole);
            if (intentDenied != null) {
                streamNoPermission(emitter, intent, intentDenied, startTime);
                return;
            }
            // A bound write tool must pass the same RBAC gate as execution before any
            // parameter extraction, clarification, task resume, or confirmation card.
            ToolExecutor admissionTool = intent.getToolName() == null ? null
                    : toolRegistry.getExecutor(intent.getToolName()).orElse(null);
            if (admissionTool != null && admissionTool.getAccessMode() == ToolExecutor.AccessMode.WRITE) {
                var denied = writeConversationAdmission.check(admissionTool, factoryId, userId, intent);
                if (denied.isPresent()) {
                    streamNoPermission(emitter, intent, denied.get(), startTime);
                    return;
                }
            }
            IntentExecuteResponse readModeBlocked = IntentTurnSharedSteps.readModeWriteBlocked(
                    request, intent, intentAccessModeFilter, writeGuardService);
            if (readModeBlocked != null) {
                streamTerminalResponse(emitter, readModeBlocked, startTime);
                return;
            }
            if (IntentTurnSharedSteps.stopsForApproval(intent, request)) {
                streamTerminalResponse(emitter,
                        IntentTurnSharedSteps.approvalResponse(intent, writeGuardService, toolRegistry), startTime);
                return;
            }
            // 6.6 Drools 校验 (只读查询不进; 短语快捷不跑, 同原普通入口) —— PR-3 起 App 流式也跑 (PR-2b C 类 #10)
            if (turnSteps != null) {
                IntentExecuteResponse droolsBlocked = turnSteps.droolsValidationBlock(
                        factoryId, intent, request, userId, userRole);
                if (droolsBlocked != null) {
                    streamTerminalResponse(emitter, droolsBlocked, startTime);
                    return;
                }
            }

            // /execute 经 StreamTurnCollector 也到这里。只复用已挂起会话，补齐参数时仍走原有写确认。
            if (mayResumeSelectedTask) {
                String admissionDenied = frontlineWriteDenied(factoryId, userRole, intent);
                if (admissionDenied != null) {
                    streamNoPermission(emitter, intent, admissionDenied, startTime);
                    return;
                }
                prefillWriteToolParameters(factoryId, request, intent, userId);
                boolean hasNewParameters = org.springframework.util.StringUtils.hasText(matchResult.getTargetEntity())
                        || hasToolParameters(request, intent);
                if (streamTaskResume(emitter, factoryId, request, userId, intent.getIntentCode(),
                        hasNewParameters, startTime)) {
                    return;
                }
                if (needsClarification) {
                    streamRecognitionClarification(emitter, factoryId, userId, userRole, request,
                            modelClarification != null ? modelClarification : matchResult,
                            trustedFactoryActor, startTime, priorSlotSessionId);
                    return;
                }
            }

            // 7a. Skill 路由 —— 与 /execute (IntentExecutionOrchestrator 3.5) 同一前提:
            // 只给「没绑工具」的意图 (WORKDESK 类, Skill 就是它的执行器), 且意图权限先过。
            // 2026-10-06 生产: 这里曾对所有意图都先跑关键词 Skill, 操作员说「上班打卡」(已识别为
            // CLOCK_IN) 被 0.30 分的人员排班 Skill 抢走, 跑了管理员级考勤统计, 卡没打上。
            String streamBoundToolName = intent.getToolName();
            boolean intentHasNoTool = streamBoundToolName == null || streamBoundToolName.isBlank();
            if (dynamicToolSelectionService.isSkillsEnabled() && intentHasNoTool) {
                try {
                    // 排产的「几个班」也是缺产分析的输入，按已定意图绑定 Skill，避免被排班关键词改道。
                    boolean preferBoundSkill = "PRODUCTION_DEMAND_ANALYSIS".equals(intent.getIntentCode())
                            && com.cretas.aims.config.BusinessQueryPhrases.productionDemandQuestion(request.getUserInput());
                    IntentExecuteResponse skillResponse = preferBoundSkill
                            ? dynamicToolSelectionService.tryExplicitSkillRouteForIntent(
                                    intent, request.getUserInput(), factoryId, userId, userRole)
                            : dynamicToolSelectionService.trySkillRoute(request.getUserInput(), factoryId, userId, userRole);
                    if (skillResponse == null && preferBoundSkill) {
                        skillResponse = dynamicToolSelectionService.trySkillRoute(
                                request.getUserInput(), factoryId, userId, userRole);
                    } else if (skillResponse == null) {
                        skillResponse = dynamicToolSelectionService.tryExplicitSkillRouteForIntent(
                                intent, request.getUserInput(), factoryId, userId, userRole);
                    }
                    if (skillResponse != null) {
                        skillResponse = enrichNeedMoreInfo(skillResponse, request, intent, factoryId, userId);
                        applySharedResultSteps(skillResponse, intent, streamBoundToolName, factoryId, userId);
                        sendSseEvent(emitter, "result", skillResponse);
                        sendSseEvent(emitter, "complete", Map.of(
                                "status", skillResponse.getStatus(),
                                "cacheHit", false,
                                "totalLatencyMs", System.currentTimeMillis() - startTime
                        ));
                        completeStream(emitter);
                        return;
                    }
                } catch (Exception e) {
                    log.warn("[SSE] Skill 路由异常，回退到 Tool: {}", e.getMessage());
                }
            }

            // 7a.5 写意图先抽参 —— 与显式意图路径 (/preview、按钮点选) 同一个方法, 结果留在 context:
            //      Slot Filling 只追问真正没抽到的; 被 W0 拦下时随确认卡带去预览 (见 attachPreviewParams)。
            //      ⛔ 先过意图权限再抽: 没权限的请求不许碰执行层 (SseSemanticCacheAdmissionContractTest 守的就是这条),
            //      也不该为一个注定被拒的请求花一次 LLM 抽参、再追问参数。权限只算这一次, 结果带进 7c (不重算)。
            if (!mayResumeSelectedTask) {
                String admissionDenied = frontlineWriteDenied(factoryId, userRole, intent);
                if (admissionDenied != null) {
                    streamNoPermission(emitter, intent, admissionDenied, startTime);
                    return;
                }
                if (explicitWechatNote.isEmpty()) {
                    prefillWriteToolParameters(factoryId, request, intent, userId);
                }
            }
            if (!explicitWechatNote.isEmpty()) {
                Map<String, Object> context = request.getContext() == null
                        ? new HashMap<>() : new HashMap<>(request.getContext());
                context.putAll(explicitWechatNote);
                request.setContext(WriteGuardService.withoutCallerConfirmation(context));
            }

            // 7a.6 缺「要操作哪一个」(报工缺工序任务): 先列出本人可选的让他选, 再轮到通用缺参追问 ——
            //      否则 7b 会问「请提供工序任务编号」, 回「1」被当成 taskId=1 (prod 2026-11-14 F006)。
            //      只有一个时带出来写进 context, 照常往下走, 写操作仍停在 W0 写确认。
            if (trustedFactoryActor && streamWriteChoiceAsked(emitter, factoryId, request, intent, userId, userRole,
                    startTime)) {
                return;
            }

            // 7b. Slot Filling
            if (trustedFactoryActor && !Boolean.TRUE.equals(request.getSkipSlotFilling())
                    && slotFillingService != null) {
                try {
                    IntentExecuteResponse slotFillingResponse = slotFillingService.checkAndStartSlotFilling(
                            factoryId, userId, intent, request, matchResult);
                    if (slotFillingResponse != null) {
                        log.info("[SSE] 触发 Slot Filling: intentCode={}", intent.getIntentCode());
                        if (slotFillingResponse.getFormattedText() == null
                                && slotFillingResponse.getMessage() != null
                                && slotFillingResponse.getMessage().length() >= 5) {
                            slotFillingResponse.setFormattedText(slotFillingResponse.getMessage());
                        }
                        IntentTurnSharedSteps.applyAiModeStamp(slotFillingResponse, intent, intent.getToolName(),
                                writeGuardService, toolRegistry);
                        sendSseEvent(emitter, "result", slotFillingResponse);
                        sendSseEvent(emitter, "complete", Map.of(
                                "status", "NEED_MORE_INFO",
                                "cacheHit", false,
                                "totalLatencyMs", System.currentTimeMillis() - startTime
                        ));
                        completeStream(emitter);
                        return;
                    }
                } catch (Exception e) {
                    log.warn("[SSE] Slot Filling 异常，直接执行 Tool: {}", e.getMessage());
                }
            }

            // 7c. 执行意图 (Tool) —— 权限已在 7a.5 判过
            try (var uploadToolScope = verifiedUpload == null ? null : UploadedToolScope.open()) {
                executeAndStreamResult(
                        emitter, factoryId, request, intent, userId, userRole, startTime,
                        matchResult, factoryPackRoute, true);
            }

        } catch (Exception e) {
            if (lifecycle.closed()) return;
            log.error("SSE 执行失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
            try {
                sendSseEvent(emitter, "error", Map.of(
                        "message", ErrorSanitizer.sanitize(e),
                        "type", ErrorSanitizer.getSafeTypeName(e)
                ));
            } catch (Exception ignored) {
            }
            if (!lifecycle.cancellation.isCancelled()) emitter.completeWithError(e);
        }
    }

    private QueryPreprocessorService.NegationKind detectNegation(String userInput) {
        if (queryPreprocessorService == null || userInput == null || userInput.isBlank()) {
            return QueryPreprocessorService.NegationKind.NONE;
        }
        try {
            QueryPreprocessorService.NegationKind kind = queryPreprocessorService.detectNegationVeto(userInput, knowledgeBase);
            return kind == null ? QueryPreprocessorService.NegationKind.NONE : kind;
        } catch (Exception e) {
            log.warn("[W1b] detectNegationVeto failed, fail-open NONE: {}", e.getClass().getSimpleName());
            return QueryPreprocessorService.NegationKind.NONE;
        }
    }

    /** 最近几轮对话最多带几轮、每轮最多几个字 —— 只为消歧, 不是完整会话。 */
    static final int MAX_RECENT_TURNS = RecognitionHistoryResolver.MAX_RECENT_TURNS;
    static final int MAX_TURN_CHARS = RecognitionHistoryResolver.MAX_TURN_CHARS;

    /**
     * 只读问数里「上张图」追问: 把前端带来的已渲染图上下文交 Python 判断并回答。
     * Python 未处理 / 不可用时返回 null, 本轮照常走识别。
     */
    IntentExecuteResponse resolveAskChart(String factoryId, Long userId, String userRole,
                                         IntentExecuteRequest request, String question) {
        if (askChartClient == null || request.getContext() == null
                || !(request.getContext().get("askChartContext") instanceof Map<?, ?> chart)
                || request.getSessionId() == null || !request.getSessionId().equals(chart.get("session_id"))) {
            return null;
        }
        try {
            var result = askChartClient.analyzeGeneral(factoryId, String.valueOf(userId), userRole,
                    new PythonSmartBIClient.GeneralAnalysisCall(question, null, null, null,
                            request.getSessionId(), null, null, false, Map.of("ask_chart_probe", chart)));
            if (result == null || !result.isChartContextHandled() || !result.hasAnalysis()) {
                return null;
            }
            return IntentExecuteResponse.builder().intentRecognized(false)
                    .status(result.isSuccess() ? "COMPLETED" : "NEED_CLARIFICATION")
                    .message(result.getEffectiveAnalysis()).formattedText(result.getEffectiveAnalysis())
                    .sessionId(request.getSessionId()).executedAt(LocalDateTime.now()).build();
        } catch (java.io.IOException | RuntimeException e) {
            log.warn("Chart context resolution unavailable for the Ask turn");
            return null;
        }
    }

    /**
     * 本轮识别用的最近对话: 入口已解析就用解析结果 (与普通入口同一份),
     * 否则退回只读 App 带来的 {@code context.recentTurns}。见 {@link RecognitionHistoryResolver}。
     */
    static java.util.List<Map<String, String>> recentTurns(IntentExecuteRequest request) {
        return RecognitionHistoryResolver.effective(request);
    }

    /**
     * 澄清按钮点选 → 学习样本 (异步、尽力而为)。只有 App 在 context 里标了
     * {@code clarificationSelection=true} 才记, 普通的显式意图调用不算「用户替系统做了选择」。
     */
    void recordClarificationSelection(String factoryId, Long userId, String userRole,
                                      IntentExecuteRequest request, AIIntentConfig intent) {
        if (pythonAiMatcherClient == null || request == null || request.getContext() == null
                || !Boolean.TRUE.equals(request.getContext().get("clarificationSelection"))) {
            return;
        }
        // 追问确认按钮不是学习样本: 「好了 → 完成工序」只在「刚开始了一道工序」这个上下文里成立,
        // 记成「好了」的无条件样本会把别人的「好了」也往完成工序上拉。
        if (request.getContext().get(FollowUpResolver.FOLLOW_UP_RULE_KEY) != null) {
            return;
        }
        Object rawCandidates = request.getContext().get("clarificationCandidates");
        java.util.List<String> candidates = new java.util.ArrayList<>();
        if (rawCandidates instanceof java.util.Collection<?> c) {
            for (Object o : c) {
                if (o != null && candidates.size() < 10) {
                    candidates.add(String.valueOf(o));
                }
            }
        }
        String query = request.getUserInput();
        java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(
                () -> pythonAiMatcherClient.recordSelection(factoryId, userId, userRole, query, intent.getIntentCode(), candidates)));
    }

    private ConversationContext establishOwnedSession(String factoryId,
                                                       IntentExecuteRequest request,
                                                       Long userId) {
        if (conversationMemoryService == null) return null;
        if (request == null || factoryId == null || factoryId.isBlank() || userId == null) return null;
        String sessionId = request.getSessionId();
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = java.util.UUID.randomUUID().toString();
        }
        ConversationContext context = conversationMemoryService.getOrCreateContext(factoryId, userId, sessionId);
        if (context != null) request.setSessionId(context.getSessionId());
        return context;
    }

    private IntentExecuteResponse sessionOwnershipFailureResponse() {
        return sessionOwnershipFailureResponse(null);
    }

    private IntentExecuteResponse sessionOwnershipFailureResponse(IntentExecuteRequest request) {
        String message = isPaginationRequest(request)
                ? ReadPaginationSupport.publicRefusalMessage("翻页会话身份核验失败")
                : "当前 AI 会话身份已失效或不属于当前工厂，未执行查询。请重新发起会话。";
        return IntentExecuteResponse.builder()
                .intentRecognized(false)
                .status("SESSION_OWNERSHIP_DENIED")
                .message(message)
                .formattedText(message)
                .executedAt(LocalDateTime.now())
                .build();
    }

    private boolean isPaginationRequest(IntentExecuteRequest request) {
        if (request == null) return false;
        if (request.getPageAction() != null) return true;
        if ("PAGINATION_NEXT".equalsIgnoreCase(request.getIntentCode())
                || "NAVIGATION_NEXT_PAGE".equalsIgnoreCase(request.getIntentCode())) return true;
        if ("PAGINATION_PREVIOUS".equalsIgnoreCase(request.getIntentCode())
                || "NAVIGATION_PREVIOUS_PAGE".equalsIgnoreCase(request.getIntentCode())) return true;
        String input = request.getUserInput() == null ? "" : request.getUserInput().trim();
        return Set.of("下一页", "翻页", "翻到下一页", "更多", "上一页", "翻到上一页").contains(input);
    }

    private void executePaginationRequest(SseEmitter emitter, String factoryId,
                                          IntentExecuteRequest request, Long userId, String userRole,
                                          long startTime)
            throws IOException {
        boolean previous = isPreviousPaginationRequest(request);
        // 页码与条件的唯一一份规则, 普通入口用同一个 (INTENT-DISTILL D1)
        ReadPaginationSupport.Plan plan = ReadPaginationSupport.plan(previous, conversationMemoryService,
                toolRegistry, writeGuardService, code -> resolveStreamingIntentByCode(factoryId, code),
                factoryId, userId, request);
        if (plan.refused()) {
            streamTerminalResponse(emitter, plan.refusal(), startTime);
            return;
        }
        // Reauthorize the stored query using the current role and tenant. The button label is presentation text.
        FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute =
                evaluateFactoryPackRoute(factoryId, plan.replay(), userRole);
        if (factoryPackRoute.shouldBlock()) {
            streamTerminalResponse(emitter, buildFactoryPackNoMatch(factoryPackRoute, factoryPackRoute.reason()), startTime);
            return;
        }
        AIIntentConfig intent = plan.intent();
        if (SupplierComparisonReadIntent.CODE.equals(intent.getIntentCode())) {
            String admissionDenied = permissionDeniedMessage(factoryId, intent, userId, userRole);
            if (admissionDenied != null) {
                streamNoPermission(emitter, intent, admissionDenied, startTime);
                return;
            }
        }
        sendSseEvent(emitter, "intent_recognized", Map.of(
                "intentCode", intent.getIntentCode(),
                "intentName", intent.getIntentName() == null ? intent.getIntentCode() : intent.getIntentName(),
                "confidence", 1.0d,
                "matchMethod", "SERVER_SESSION"));
        executeAndStreamResult(emitter, factoryId, plan.replay(), intent, userId, userRole,
                startTime, plan.match(), factoryPackRoute);
    }

    private IntentExecuteResponse paginationRefusal(String message) {
        return paginationRefusal(false, message);
    }

    private IntentExecuteResponse paginationRefusal(boolean previous, String message) {
        return ReadPaginationSupport.refusal(previous, message);
    }

    private boolean isPreviousPaginationRequest(IntentExecuteRequest request) {
        if (request == null) return false;
        if (request.getPageAction() != null) {
            return request.getPageAction() == IntentExecuteRequest.PageAction.PREVIOUS;
        }
        if ("PAGINATION_PREVIOUS".equalsIgnoreCase(request.getIntentCode())
                || "NAVIGATION_PREVIOUS_PAGE".equalsIgnoreCase(request.getIntentCode())) return true;
        String input = request.getUserInput() == null ? "" : request.getUserInput().trim();
        return Set.of("上一页", "翻到上一页").contains(input);
    }

    private String stringValue(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private int numberValue(Object value, int fallback) {
        if (value instanceof Number number) return number.intValue();
        try { return value == null ? fallback : Integer.parseInt(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    static final String READ_TOOL_PATH_MATCH_METHOD = "LLM_TOOL";

    /**
     * 读工具新路径: 模型选中首批读工具时执行并返回 true; 否则不发任何事件、返回 false (调用方走旧识别)。
     * 选择阶段的任何异常都按「没选中」处理 (fail closed 到旧管线); 执行阶段的失败由统一执行入口如实返回, 不回落重跑。
     */
    private boolean streamReadToolPath(SseEmitter emitter, String factoryId, IntentExecuteRequest request,
                                       Long userId, String userRole, String userInput, long startTime,
                                       FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute)
            throws IOException {
        String entry = StreamTurnCollector.standaloneTurnOnCurrentThread() ? "execute" : "stream";
        ReadToolPath.Decision decision;
        try {
            if (!readToolPath.enabled(factoryId, entry)) {
                return false;
            }
            decision = readToolPath.decide(factoryId, userId, userRole, entry, userInput, recentTurns(request));
        } catch (RuntimeException failure) {
            log.warn("[SSE] 读工具新路径选择失败, 回旧意图管线: {}", failure.getClass().getSimpleName());
            return false;
        }
        if (decision == null || !decision.selected()) {
            return false;
        }
        AIIntentConfig intent = decision.intent();
        // 二次拦截 (与读权限闸的 shadow / enforce 模式无关): 可见性之后到执行之前再判一次, 判不过如实说没有权限。
        if (readToolPath.denyBeforeExecute(decision.tool(), factoryId, userId, userRole, entry).isPresent()) {
            streamNoPermission(emitter, intent, "您没有权限查看这项数据，没有执行查询。", startTime);
            return true;
        }
        Map<String, Object> context = request.getContext() == null
                ? new HashMap<>() : new HashMap<>(request.getContext());
        context.putAll(decision.arguments());
        request.setContext(context);
        request.setModelSuppliedToolArguments(true);
        IntentMatchResult matchResult = IntentMatchResult.builder()
                .bestMatch(intent)
                .confidence(1.0)
                .matchMethod(IntentMatchResult.MatchMethod.LLM)
                .userInput(userInput)
                .sessionId(request.getSessionId())
                .build();
        // 与旧识别分支同样的三样: 轮次票据 (有才发)、飞轮记一次识别、前端进度事件; matchMethod 用独立值便于统计区分
        String levelTicket = com.cretas.aims.client.AiLevelRequest.takeResponseTicket();
        if (levelTicket != null) {
            sendSseEvent(emitter, "ai_turn", Map.of("turnId", levelTicket));
        }
        com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.noteRecognition(matchResult);
        sendSseEvent(emitter, "intent_recognized", intentRecognizedEvent(intent, 1.0d, READ_TOOL_PATH_MATCH_METHOD));
        executeAndStreamResult(emitter, factoryId, request, intent, userId, userRole, startTime,
                matchResult, factoryPackRoute, false);
        return true;
    }

    /**
     * 执行意图并流式返回结果
     */
    private void executeAndStreamResult(SseEmitter emitter, String factoryId,
                                         IntentExecuteRequest request, AIIntentConfig intent,
                                         Long userId, String userRole, long startTime,
                                         IntentMatchResult matchResult,
                                         FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute)
            throws IOException {
        executeAndStreamResult(emitter, factoryId, request, intent, userId, userRole, startTime,
                matchResult, factoryPackRoute, false, false, false);
    }

    private void executeAndStreamResult(SseEmitter emitter, String factoryId,
                                         IntentExecuteRequest request, AIIntentConfig intent,
                                         Long userId, String userRole, long startTime,
                                         IntentMatchResult matchResult,
                                         FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute,
                                         boolean permissionAlreadyChecked)
            throws IOException {
        executeAndStreamResult(emitter, factoryId, request, intent, userId, userRole, startTime,
                matchResult, factoryPackRoute, permissionAlreadyChecked, false, false);
    }

    /**
     * @param permissionAlreadyChecked 调用方刚用 {@link #permissionDeniedMessage} 判过且放行 —— 不重算
     *        (每个请求只算一次意图权限; 其它入口一律传 false)。
     * @param explicitIntentCode 请求带了意图码 (App 澄清按钮点选): 执行前的停步走编排器
     *        {@link IntentExecutionOrchestrator#explicitIntentStopBeforeExecution} —— 与 /execute 显式意图路径同一份
     *        (先判审批再出写确认、先列可选对象、预览分支; PR-3b)。识别分支传 false (它在 7a.5 / 7a.6 已抽参、列过选项)。
     */
    private void executeAndStreamResult(SseEmitter emitter, String factoryId,
                                         IntentExecuteRequest request, AIIntentConfig intent,
                                         Long userId, String userRole, long startTime,
                                         IntentMatchResult matchResult,
                                         FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute,
                                         boolean permissionAlreadyChecked,
                                         boolean explicitIntentCode, boolean verifiedChoice)
            throws IOException {
        if (!permissionAlreadyChecked) {
            String deniedMessage = permissionDeniedMessage(factoryId, intent, userId, userRole);
            if (deniedMessage != null) {
                streamNoPermission(emitter, intent, deniedMessage, startTime);
                return;
            }
        }

        IntentExecuteResponse factoryPackResponse =
                applyFactoryPackDecision(factoryPackRoute, intent);
        if (factoryPackResponse != null) {
            streamTerminalResponse(emitter, factoryPackResponse, startTime);
            return;
        }

        if (explicitIntentCode && turnSteps != null) {
            // 显式意图码: 咨询页拦写 → 审批 → 业态门 → 先列可选对象 → 一线未开放 → W0 写确认卡 → 预览,
            // 与 /execute 显式意图路径同一个方法。生产上 turnSteps 必在 (启动校验 verifyTurnStepsWired);
            // 只有裸构造的单测缺席, 那时退回下面的咨询页拦写 / 审批 / 业态门 (顺序同样是先审批)。
            IntentExecuteResponse stopped = turnSteps.explicitIntentStopBeforeExecution(
                    factoryId, request, intent, userId, userRole, factoryPackRoute);
            if (stopped != null) {
                streamTerminalResponse(emitter, stopped, startTime);
                return;
            }
        } else {
            // 咨询 tab 拦写 + 审批: 与普通入口同一个方法、同一个谓词 (IntentTurnSharedSteps)。
            // 识别分支到这里已判过 6.5, 再判结果相同。
            IntentExecuteResponse readModeBlocked = IntentTurnSharedSteps.readModeWriteBlocked(
                    request, intent, intentAccessModeFilter, writeGuardService);
            if (readModeBlocked != null) {
                streamTerminalResponse(emitter, readModeBlocked, startTime);
                return;
            }
            if (IntentTurnSharedSteps.stopsForApproval(intent, request)) {
                streamTerminalResponse(emitter,
                        IntentTurnSharedSteps.approvalResponse(intent, writeGuardService, toolRegistry), startTime);
                return;
            }

            // 业态门控 (Sprint 13 #305): domain-exclusive intent on a mismatched factory.type →
            // honest empty-state + domain next-action, instead of executing a tool with no data.
            if (!factoryPackRoute.isConstrained()) {
                Optional<IntentExecuteResponse> gate = businessTypeGate.check(factoryId, intent);
                if (gate.isPresent()) {
                    IntentExecuteResponse gateResponse = gate.get();
                    sendSseEvent(emitter, "result", gateResponse);
                    sendSseEvent(emitter, "complete", Map.of(
                            "status", gateResponse.getStatus() != null ? gateResponse.getStatus() : "NOT_APPLICABLE",
                            "totalLatencyMs", System.currentTimeMillis() - startTime
                    ));
                    completeStream(emitter);
                    return;
                }
            }
        }

        // 发送执行中事件
        Map<String, Object> executingEvent = new LinkedHashMap<>();
        executingEvent.put("intentCode", intent.getIntentCode());
        if (intent.getIntentName() != null) executingEvent.put("intentName", intent.getIntentName());
        sendSseEvent(emitter, "executing", executingEvent);

        // 路由到 Tool
        String toolName = intent.getToolName();
        IntentExecuteResponse response;

        java.util.Set<String> configuredGroup = intentToolGroups == null ? null : intentToolGroups.candidates(intent.getIntentCode());
        if (configuredGroup != null && UploadedToolScope.active()) {
            configuredGroup = new java.util.HashSet<>(configuredGroup);
            configuredGroup.add(intentToolGroups.uploadOnlyTool());
        }
        if (configuredGroup != null && ((!explicitIntentCode && permissionAlreadyChecked) || verifiedChoice)) {
            if (verifiedChoice && !configuredGroup.stream().allMatch(name -> toolRegistry.getExecutor(name)
                    .filter(t -> t.getAccessMode() == ToolExecutor.AccessMode.READ).isPresent())) {
                streamTerminalResponse(emitter, DynamicToolSelectionService.groupUnavailable(), startTime);
                return;
            }
            response = verifiedChoice
                    ? dynamicToolSelectionService.executeConfiguredGroup(factoryId, request, intent, matchResult,
                            userId, userRole, configuredGroup, toolDispatchService, true)
                    : dynamicToolSelectionService.executeConfiguredGroup(factoryId, request, intent, matchResult,
                            userId, userRole, configuredGroup, toolDispatchService);
            String selectedName = response == null || response.getMetadata() == null ? null : java.util.Objects.toString(response.getMetadata().get("toolName"), null);
            if (selectedName != null) {
                var selectedExecutor = toolRegistry.getExecutor(selectedName);
                if (selectedExecutor.isPresent()) attachPreviewParams(response, request, selectedExecutor.get());
            }
        } else if (toolName != null && !toolName.isEmpty()) {
            Optional<ToolExecutor> toolOpt = toolRegistry.getExecutor(toolName);
            if (toolOpt.isPresent()) {
                log.info("[SSE] 使用 Tool 执行: intentCode={}, toolName={}", intent.getIntentCode(), toolName);
                response = toolDispatchService.executeWithTool(toolOpt.get(), factoryId, request, intent, userId, userRole, matchResult);
                attachPreviewParams(response, request, toolOpt.get());
            } else {
                log.warn("[SSE] Tool 未找到: toolName={}", toolName);
                response = toolDispatchService.buildNoToolResponse(intent);
            }
        } else if (permissionAlreadyChecked
                && dynamicToolSelectionService.requiresDynamicSelection(matchResult)) {
            // 没绑工具 + 需要动态选工具 (识别分支才有, 显式意图码路径不选, 同原普通入口) —— PR-3 起 App 流式也选 (C 类 #11)。
            // permissionAlreadyChecked 只有识别分支 (7c) 传 true。
            log.info("[SSE] 动态工具选择: intentCode={}", intent.getIntentCode());
            response = dynamicToolSelectionService.executeWithDynamicToolSelection(
                    factoryId, request, intent, matchResult, userId, userRole);
        } else {
            // Sprint 9 P0.1 fix (2026-05-21): tool_name=NULL — 走 explicit Skill fallback (cover
            // 7a Skill route 已尝试但仍 fall through 到 executeAndStreamResult 的 corner case).
            IntentExecuteResponse explicitSkillFallback = dynamicToolSelectionService
                    .tryExplicitSkillRouteForIntent(intent, request.getUserInput(), factoryId, userId, userRole);
            if (explicitSkillFallback != null) {
                log.info("[SSE] 显式 Skill 路由 (executeAndStreamResult fallback) 成功: intentCode={}",
                        intent.getIntentCode());
                response = explicitSkillFallback;
            } else {
                log.warn("[SSE] 无 Tool 绑定 + 无 Skill 匹配: intentCode={}", intent.getIntentCode());
                response = toolDispatchService.buildNoToolResponse(intent);
            }
        }

        // NEED_MORE_INFO 补问 (追问问题 + 参数收集会话) —— PR-3 起 App 流式也补 (C 类 #11)
        response = enrichNeedMoreInfo(response, request, intent, factoryId, userId);

        java.util.function.Consumer<IntentExecuteResponse> prepare = result -> {
            if (turnSteps != null) {
                turnSteps.captureReadMemory(request, result, intent);
            }
            applySharedResultSteps(result, intent, toolName, factoryId, userId);
            if (factoryFollowUpService != null
                    && com.cretas.aims.util.RetiredAnalysisContext.isKnownFactoryDomain(resolveFactoryDomainForTenantCheck(factoryId))) {
                try {
                    result.setFollowUps(factoryFollowUpService.suggest(factoryId, userId, userRole, intent, result.getStatus()));
                } catch (Exception e) {
                    // An unavailable suggestion dependency must not discard the completed business answer.
                    log.warn("[SSE] Factory follow-up lookup unavailable: {}", e.getMessage());
                    result.setFollowUps(List.of());
                }
            }
        };
        response = ToolReadPriceGuard.beforeSend(response, prepare);
        if (request.getSessionId() != null && !request.getSessionId().isBlank()) {
            response.setSessionId(request.getSessionId());
        }
        // Record only the answer selected by the publication check.
        if (turnSteps != null) {
            turnSteps.recordExecutedTurnMemory(factoryId, request, response, matchResult, userId);
        }
        sendSseEvent(emitter, "result", response);

        // Cache recognition only; business responses belong to the current actor.
        if (("COMPLETED".equals(response.getStatus()) || "SUCCESS".equals(response.getStatus()))
                && recentTurns(request).isEmpty()      // 带上下文的结果不写入按原话缓存
                && (request.getIntentCode() == null || request.getIntentCode().isBlank())) {
            // 显式意图码 (澄清按钮点选) 也不写: 那是这一个人的选择, 写进去会按原话回放给所有人
            try {
                semanticCacheService.cacheIntentResult(factoryId, request.getUserInput(), matchResult);
            } catch (Exception e) {
                log.warn("缓存意图结果失败: {}", e.getMessage());
            }
        }

        Map<String, Object> complete = new LinkedHashMap<>();
        complete.put("status", response.getStatus());
        complete.put("cacheHit", false);
        complete.put("totalLatencyMs", System.currentTimeMillis() - startTime);
        if (request.getSessionId() != null && !request.getSessionId().isBlank()) {
            complete.put("sessionId", request.getSessionId());
        }
        sendSseEvent(emitter, "complete", complete);
        completeStream(emitter);
    }

    private IntentExecuteResponse enrichNeedMoreInfo(IntentExecuteResponse response,
                                                     IntentExecuteRequest request, AIIntentConfig intent,
                                                     String factoryId, Long userId) {
        return turnSteps == null ? response
                : turnSteps.enrichNeedMoreInfo(response, request, intent, factoryId, userId);
    }

    // ==================== 普通入口 (/execute) 同线程跑本管线 (PR-2b) ====================

    /** 一轮跑完后取回的东西: 最后一个 result、complete 状态、路由定下的意图码、是否走了 error 出口。 */
    record CollectedTurn(IntentExecuteResponse result, String completeStatus, String resolvedIntentCode,
                         boolean errorExit, String errorMessage) {
    }

    /**
     * 在当前线程上跑一整轮流式管线 (不另开工作线程, 不记 STREAM 飞轮 / trace —— 由普通入口门面按 NORMAL 记),
     * 跑完取回并清掉这个 emitter 的读数。只给 {@link StreamTurnCollector} 用。
     */
    CollectedTurn runOnCurrentThread(SseEmitter emitter, String factoryId, IntentExecuteRequest request,
                                     Long userId, String userRole) {
        executeStreamAsync(emitter, factoryId, request, userId, userRole,
                new com.cretas.aims.ai.client.F006BossQuestionClient.Cancellation());
        IntentExecuteResponse result = lastStreamedResult.remove(emitter);
        String completeStatus = streamedCompleteStatus.remove(emitter);
        String resolvedIntent = streamedIntentCode.remove(emitter);
        String errorMessage = erroredEmitters.remove(emitter);
        return new CollectedTurn(result, completeStatus, resolvedIntent, errorMessage != null,
                errorMessage == null || errorMessage.isEmpty() ? null : errorMessage);
    }

    /** 走了 error 出口的 emitter → error 事件里的 message (没有则空串; sendSseEvent 记)。 */
    private final Map<SseEmitter, String> erroredEmitters =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /**
     * intent_recognized 事件: 意图配置里名称 / 分类允许为空 (Map.of 遇 null 会让整轮走 error 出口 —— PR-3 起 /execute
     * 也经这里, 编排器原路径不发这个事件、不会因此失败)。空的字段不放进事件。
     */
    private static Map<String, Object> intentRecognizedEvent(AIIntentConfig intent, Object confidence, Object matchMethod) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("intentCode", intent.getIntentCode());
        if (intent.getIntentName() != null) event.put("intentName", intent.getIntentName());
        if (intent.getIntentCategory() != null) event.put("intentCategory", intent.getIntentCategory());
        if (confidence != null) event.put("confidence", confidence);
        if (matchMethod != null) event.put("matchMethod", matchMethod);
        return event;
    }

    /**
     * 执行结果下发前的共用收尾 (与普通入口 applyCallerPriceView → applyResultFormatting → 兜底 → aiMode 同序):
     * 先把 resultData 换成这个人看得到的那一份, 再格式化 —— 格式化按 resultData 写文字, 先格式化再在线上遮
     * resultData, 文字里的价格已经出去了。
     */
    private void applySharedResultSteps(IntentExecuteResponse response, AIIntentConfig intent, String toolName,
                                        String factoryId, Long userId) {
        if (response == null) {
            return;
        }
        boolean priceMasked = IntentTurnSharedSteps.applyCallerPriceView(priceView, response, userId);
        boolean isSuccessStatus = "SUCCESS".equals(response.getStatus()) || "COMPLETED".equals(response.getStatus());
        if (resultFormatterService != null && isSuccessStatus && response.getResultData() != null) {
            try {
                resultFormatterService.formatAndSet(response, userId);
            } catch (Exception e) {
                log.warn("[SSE] 结果格式化异常: {}", e.getMessage());
            }
        }
        IntentTurnSharedSteps.applyTextFallback(response, workdeskOutputSummarizer, factoryId, priceMasked);
        IntentTurnSharedSteps.applyAiModeStamp(response, intent, toolName, writeGuardService, toolRegistry);
    }

    /**
     * 权限检查: 意图声明了权限码 → 走权限码门 (fail-closed, 与 /execute 同源);
     * 没声明 → 保留 requiredRoles 旧判定。返回 null 表示放行, 否则是给用户看的拒绝原因。
     * 执行前 ({@link #executeAndStreamResult}) 与追问确认按钮出按钮前共用这一份。
     */
    private void streamNoPermission(SseEmitter emitter, AIIntentConfig intent, String deniedMessage,
                                    long startTime) throws IOException {
        IntentExecuteResponse noPermissionResponse = IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .status("NO_PERMISSION")
                .message(deniedMessage)
                .formattedText(deniedMessage)
                .executedAt(LocalDateTime.now())
                .build();
        sendSseEvent(emitter, "result", noPermissionResponse);
        sendSseEvent(emitter, "complete", Map.of(
                "status", noPermissionResponse.getStatus(),
                "totalLatencyMs", System.currentTimeMillis() - startTime
        ));
        completeStream(emitter);
    }

    private String permissionDeniedMessage(String factoryId, AIIntentConfig intent, Long userId, String userRole) {
        String supplierActorDenied = supplierActorDeniedMessage(factoryId, intent, userId);
        if (supplierActorDenied != null) return supplierActorDenied;
        String requiredPermission = intent.getRequiredPermission();
        if (requiredPermission != null && !requiredPermission.isBlank() && intentPermissionGate != null) {
            IntentPermissionGate.PermissionCheck check = intentPermissionGate.check(intent, userId, userRole);
            if (check.isDenied()) {
                log.info("[SSE] 意图权限拒绝: intent={}, userId={}, role={}, requiredPermission={}",
                        intent.getIntentCode(), userId, userRole, check.requiredPermission());
                return IntentTurnSharedSteps.intentPermissionDeniedMessage(
                        intent, intentAccessModeFilter, writeGuardService);
            }
        } else if (!(SupplierComparisonReadIntent.CODE.equals(intent.getIntentCode())
                ? aiIntentService.hasPermission(factoryId, intent.getIntentCode(), userRole)
                : aiIntentService.hasPermission(intent.getIntentCode(), userRole))) {
            return "您没有权限执行此操作。需要角色: " + com.cretas.aims.ai.tool.RoleDisplay.listOf(intent.getRequiredRoles());
        }
        return null;
    }

    private String supplierActorDeniedMessage(String factoryId, AIIntentConfig intent, Long userId) {
        if (intent != null && SupplierComparisonReadIntent.CODE.equals(intent.getIntentCode())
                && !hasBoundSupplierFactoryActor(factoryId, userId)) {
            return "您没有权限执行此操作。需要绑定的工厂用户身份。";
        }
        return null;
    }

    private boolean streamSupplierSlotAdmissionDenied(SseEmitter emitter, String factoryId,
                                                      String intentCode, Long userId, String userRole,
                                                      long startTime) throws IOException {
        Optional<AIIntentConfig> configured = resolveStreamingIntentByCode(factoryId, intentCode);
        if (configured.isEmpty() && hasBoundSupplierFactoryActor(factoryId, userId)) return false;
        AIIntentConfig supplierIntent = configured.orElseGet(() -> AIIntentConfig.builder()
                .intentCode(SupplierComparisonReadIntent.CODE)
                .intentName("供应商价格比较")
                .build());
        String denied = permissionDeniedMessage(factoryId, supplierIntent, userId, userRole);
        if (denied == null) return false;
        streamNoPermission(emitter, supplierIntent, denied, startTime);
        return true;
    }

    private Optional<AIIntentConfig> resolveStreamingIntentByCode(String factoryId, String intentCode) {
        if (SupplierComparisonReadIntent.CODE.equals(intentCode)) {
            return SupplierComparisonReadIntent.resolve(factoryId, toolRegistry, intentConfigRepository);
        }
        return aiIntentService.getIntentByCode(factoryId, intentCode);
    }

    private Optional<AIIntentConfig> canonicalizeStreamingIntent(String factoryId, AIIntentConfig intent) {
        if (intent == null || !SupplierComparisonReadIntent.CODE.equals(intent.getIntentCode())) {
            return Optional.ofNullable(intent);
        }
        return resolveStreamingIntentByCode(factoryId, intent.getIntentCode());
    }

    private boolean hasBoundSupplierFactoryActor(String factoryId, Long userId) {
        return hasBoundFactoryActor(factoryId, userId);
    }

    private boolean hasBoundFactoryActor(String factoryId, Long userId) {
        return AuthenticatedActor.fromCurrentExecution()
                .filter(actor -> actor.type() == AuthenticatedActorType.FACTORY_USER)
                .filter(actor -> java.util.Objects.equals(actor.id(), userId))
                .filter(actor -> java.util.Objects.equals(actor.factoryId(), factoryId))
                .isPresent();
    }

    private void streamSupplierIntentUnavailable(SseEmitter emitter, long startTime) throws IOException {
        IntentExecuteResponse response = IntentExecuteResponse.builder()
                .intentRecognized(false)
                .status("NO_MATCH")
                .message("供应商价格比较当前不可用，请联系工厂管理员核对功能配置。")
                .formattedText("供应商价格比较当前不可用，请联系工厂管理员核对功能配置。")
                .executedAt(LocalDateTime.now())
                .build();
        streamTerminalResponse(emitter, response, startTime);
    }

    /**
     * 追问解读 (2026-10-04): App 带着 {@code context.lastAction} 来, 这一句又是
     * {@link FollowUpResolver} 规则表里的短句 → 不识别、不执行, 直接回一个「您是要 X 吗？」
     * 和<b>一个</b> SELECT_INTENT 确认按钮。用户点了按钮, App 用「原话 + 意图码 + 按钮参数」
     * 回来, 走上面的显式意图分支 —— 权限 / 审批 / 业态门 / W0 写确认全部照常。
     *
     * <p>目标意图不在用 / 当前角色没权限 → 不出按钮, 返回 false 让正常识别流程接着跑。
     *
     * @return true 表示已经流出确认响应, 调用方必须就地 return
     */
    private boolean streamFollowUpConfirmation(SseEmitter emitter, String factoryId,
                                               IntentExecuteRequest request, Long userId, String userRole,
                                               long startTime) throws IOException {
        if (request.getContext() == null || !request.getContext().containsKey(LastActionContract.CONTEXT_KEY)) {
            return false;
        }
        Optional<FollowUpResolver.FollowUp> resolved = followUpResolver.resolve(
                request.getUserInput(), request.getContext().get(LastActionContract.CONTEXT_KEY),
                System.currentTimeMillis());
        if (resolved.isEmpty()) {
            return false;
        }
        FollowUpResolver.FollowUp followUp = resolved.get();
        Optional<AIIntentConfig> target = resolveStreamingIntentByCode(factoryId, followUp.intentCode());
        if (target.isEmpty()) {
            log.info("[SSE][FollowUp] 规则 {} 命中但目标意图不在用: {}", followUp.ruleId(), followUp.intentCode());
            return false;
        }
        AIIntentConfig intent = target.get();
        if (permissionDeniedMessage(factoryId, intent, userId, userRole) != null) {
            log.info("[SSE][FollowUp] 规则 {} 命中但当前角色无权执行 {}, 交回正常流程",
                    followUp.ruleId(), followUp.intentCode());
            return false;
        }

        var denied = writeConversationAdmission.byIntent(factoryId, userId, intent.getIntentCode());
        if (denied.isPresent()) {
            streamTerminalResponse(emitter, IntentExecuteResponse.builder().status("NO_PERMISSION")
                    .message(denied.get()).formattedText(denied.get()).executedAt(LocalDateTime.now()).build(), startTime);
            return true;
        }

        String intentName = intent.getIntentName() != null ? intent.getIntentName() : intent.getIntentCode();
        String detail = followUp.summary() == null || followUp.summary().isBlank()
                ? "" : "（" + followUp.summary() + "）";
        Map<String, Object> buttonParams = new LinkedHashMap<>();
        buttonParams.put("intentCode", intent.getIntentCode());
        buttonParams.putAll(followUp.params());
        buttonParams.put(FollowUpResolver.FOLLOW_UP_RULE_KEY, followUp.ruleId());
        IntentExecuteResponse.SuggestedAction confirm = IntentExecuteResponse.SuggestedAction.builder()
                .actionCode("SELECT_INTENT")
                .actionName(intentName + detail)
                .description("点一下确认; 不是的话直接告诉我您要做什么")
                .endpoint("/api/mobile/" + factoryId + "/ai-intents/execute")
                .parameters(buttonParams)
                .build();
        String message = "您是要「" + intentName + "」吗？" + detail;
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(FollowUpResolver.FOLLOW_UP_RULE_KEY, followUp.ruleId());
        log.info("[SSE][FollowUp] 规则 {} → 确认按钮 {} (不直接执行)", followUp.ruleId(), intent.getIntentCode());
        streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status("NEED_CLARIFICATION")
                .message(message)
                .formattedText(message)
                .suggestedActions(List.of(confirm))
                .metadata(metadata)
                .sessionId(request.getSessionId())
                .executedAt(LocalDateTime.now())
                .build(), startTime);
        return true;
    }

    /**
     * 缺参续轮 (2026-10-06)。上一轮 Slot Filling 问了「请提供工序任务ID」并建了参数收集会话,
     * 结果里的 {@code sessionId} 就是那个会话 —— App 把它当会话 id 原样带回来。这一句「1827」要接着
     * 填进那个槽、继续<b>同一个意图</b>, 而不是当一句新话重新识别 (prod 实测: 会话建了, 从没被读过,
     * 「1827」出了澄清按钮「开始工序 / 查询温度记录」)。
     *
     * <h3>规则 —— 什么时候算「在回答那个问题」</h3>
     * <ol>
     *   <li>请求带的 sessionId 指向一个参数收集会话, 按 工厂 + 本人 查得到 (别人的 / 别厂的查不到);</li>
     *   <li>会话仍 ACTIVE 且没超时 (cretas.ai.conversation.timeout-minutes, 默认 10 分钟);</li>
     *   <li>这句话「像一个值」({@link SlotAnswerRule}): 数字型槽位 = 去掉数字和包装词后什么都不剩。</li>
     * </ol>
     * 1、2 不满足 → 当没有会话, 正常识别。3 不满足 → 用户换话题了: 关掉这个会话再正常识别 ——
     * 否则十分钟内随便一个数字都会被这个旧问题截走。显式意图码 (点了按钮) 不进这里, 见
     * {@link #closeOpenSlotSession}。
     *
     * <p>补齐之后用「会话里已收集的全部参数」(含首句抽到的, 见 SlotFillingServiceImpl) 走显式意图执行:
     * 权限 / 审批 / 业态门 / W0 写确认全部照常, 写操作照样只出确认卡。
     *
     * @return true 表示已经流出响应, 调用方必须就地 return
     */
    private boolean streamSlotContinuation(SseEmitter emitter, String factoryId, IntentExecuteRequest request,
                                           Long userId, String userRole, long startTime,
                                           FactoryCapabilityPackRoutingPolicy.Route factoryPackRoute,
                                           Optional<com.cretas.aims.entity.conversation.ConversationSession> open)
            throws IOException {
        if (open == null || open.isEmpty()) {
            return false;
        }
        com.cretas.aims.entity.conversation.ConversationSession session = open.get();
        String slotSessionId = session.getSessionId();
        var slotDenied = writeConversationAdmission.byIntent(factoryId, userId, session.getKnownIntentCode());
        if (SupplierComparisonReadIntent.CODE.equals(session.getKnownIntentCode())
                && streamSupplierSlotAdmissionDenied(emitter, factoryId, session.getKnownIntentCode(),
                userId, userRole, startTime)) {
            return true;
        }
        List<com.cretas.aims.entity.conversation.ConversationSession.RequiredParameter> pending =
                session.getRequiredParameters().stream().filter(p -> !p.isCollected()).toList();
        // 续轮规则与普通入口共用一份 (TaskContinuationRule): 不像回答 = 打断。开关开时挂起待恢复, 关时取消 (旧行为)
        TaskContinuationRule.Action action = taskStateService != null
                ? taskStateService.classify(session, request.getUserInput(),
                        text -> knowledgeBase.matchPhrase(text).isPresent(), knowledgeBase::matchPhrase,
                        intentNames(factoryId))
                : TaskContinuationRule.forActive(request.getUserInput(), pending,
                        text -> knowledgeBase.matchPhrase(text).isPresent());
        if (slotDenied.isPresent()) {
            if (action == TaskContinuationRule.Action.INTERRUPT) return false;
            streamTerminalResponse(emitter, IntentExecuteResponse.builder().status("NO_PERMISSION")
                    .message(slotDenied.get()).formattedText(slotDenied.get())
                    .executedAt(LocalDateTime.now()).build(), startTime);
            return true;
        }
        if (action == TaskContinuationRule.Action.REPEAT) {
            // 「继续完成工序」时它正问着: 不挂起、不另起一份同意图的收集, 把这一问再问一遍 (会话 id 不变)
            String message = ConversationTaskStateService.repeatMessage(session, intentNames(factoryId), paramLabels(factoryId));
            streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                    .intentRecognized(true).intentCode(session.getKnownIntentCode())
                    .status("NEED_MORE_INFO").message(message).formattedText(message)
                    .sessionId(slotSessionId)
                    .metadata(Map.of("taskResumed", true, "sessionId", slotSessionId))
                    .executedAt(LocalDateTime.now()).build(), startTime);
            return true;
        }
        if (action == TaskContinuationRule.Action.INTERRUPT) {
            log.info("[SSE][SlotContinuation] 这句不像在回答缺参问题, 打断后正常识别: session={}, pending={}",
                    slotSessionId, pending.stream().map(p -> p.getName()).toList());
            if (taskStateService != null) {
                try {
                    taskStateService.interrupt(factoryId, userId, session);
                } catch (RuntimeException concurrent) {
                    // 乐观锁 (终审 S3): 同一会话的并发请求刚改过这一行 —— 不拿旧副本覆盖, 这句照常当新话识别
                    log.warn("[SSE][SlotContinuation] 挂起时会话已被并发修改, 不覆盖: session={}, error={}",
                            slotSessionId, concurrent.getMessage());
                }
            } else {
                conversationService.cancelConversation(factoryId, userId, slotSessionId);
            }
            return false;
        }
        Optional<AIIntentConfig> target = session.getKnownIntentCode() == null
                ? Optional.empty()
                : resolveStreamingIntentByCode(factoryId, session.getKnownIntentCode());
        if (target.isEmpty()) {
            log.info("[SSE][SlotContinuation] 会话的意图已不在用, 关闭会话: session={}, intent={}",
                    slotSessionId, session.getKnownIntentCode());
            conversationService.cancelConversation(factoryId, userId, slotSessionId);
            if (SupplierComparisonReadIntent.CODE.equals(session.getKnownIntentCode())) {
                streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                        .intentRecognized(false).intentCode(SupplierComparisonReadIntent.CODE)
                        .status("NO_MATCH").message("供应商比较能力当前不可用，请核对当前工厂配置。")
                        .executedAt(LocalDateTime.now()).build(), startTime);
                return true;
            }
            return false;
        }
        AIIntentConfig intent = target.get();

        com.cretas.aims.service.ConversationService.ConversationResponse reply =
                conversationService.continueConversation(factoryId, userId, slotSessionId, request.getUserInput());
        if (reply != null && reply.getMessage() != null && reply.getMessage().startsWith("没有权限")) {
            streamNoPermission(emitter, intent, reply.getMessage(), startTime);
            return true;
        }
        if (reply == null || reply.getStatus() == null
                || reply.getStatus() == com.cretas.aims.entity.conversation.ConversationSession.SessionStatus.CANCELLED
                || reply.getStatus() == com.cretas.aims.entity.conversation.ConversationSession.SessionStatus.TIMEOUT) {
            return false;
        }

        if (reply.isCompleted()) {
            Map<String, Object> context = new HashMap<>();
            if (request.getContext() != null) {
                context.putAll(request.getContext());
            }
            // 会话里记的是服务端自己收集的值, 盖过同名的客户端字段
            conversationService.getSession(factoryId, userId, slotSessionId)
                    .map(com.cretas.aims.entity.conversation.ConversationSession::getCollectedParameters)
                    .ifPresent(context::putAll);
            request.setContext(com.cretas.aims.ai.tool.WriteGuardService.withoutCallerConfirmation(context));
            request.setIntentCode(intent.getIntentCode());
            log.info("[SSE][SlotContinuation] 缺参已补齐, 继续原意图: session={}, intent={}, params={}",
                    slotSessionId, intent.getIntentCode(), context.keySet());
            Map<String, Object> recognized = new LinkedHashMap<>();
            recognized.put("intentCode", intent.getIntentCode());
            recognized.put("intentName", intent.getIntentName());
            recognized.put("intentCategory", intent.getIntentCategory());
            recognized.put("confidence", 1.0d);
            recognized.put("matchMethod", "SLOT_CONTINUATION");
            sendSseEvent(emitter, "intent_recognized", recognized);
            executeAndStreamResult(emitter, factoryId, request, intent, userId, userRole, startTime,
                    IntentMatchResult.builder()
                            .bestMatch(intent)
                            .confidence(1.0d)
                            .matchMethod(IntentMatchResult.MatchMethod.EXACT)
                            .requiresConfirmation(false)
                            .questionType(QuestionType.OPERATIONAL_COMMAND)
                            .build(),
                    factoryPackRoute);
            return true;
        }

        // 还缺别的 / 轮次用尽: 把会话的下一问 (或结束语) 原样流出, 会话 id 不变
        String message = reply.getMessage() == null ? "" : reply.getMessage().replace("**", "").strip();
        boolean stillCollecting = reply.getStatus()
                == com.cretas.aims.entity.conversation.ConversationSession.SessionStatus.ACTIVE;
        streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status(stillCollecting ? "NEED_MORE_INFO" : reply.getStatus().name())
                .message(message)
                .formattedText(message)
                .sessionId(slotSessionId)
                .executedAt(LocalDateTime.now())
                .build(), startTime);
        return true;
    }

    private boolean mayResumeSelectedTask(IntentMatchResult match, String code, Map<String, Object> taskState) {
        Map<String, Long> timing = match.getTimingMs() == null ? Map.of() : match.getTimingMs();
        // 退路和 Luna 的写阈值都会保留已选写目标。这里只允许恢复槽位，补齐后仍走写确认。
        // Luna 明确选择先问时返回 lunaAsk，不会返回 lunaWriteWeak。
        boolean selectedWriteHeld = Long.valueOf(1L).equals(timing.get("fallbackWriteHeld"))
                || Long.valueOf(1L).equals(timing.get("lunaWriteWeak"));
        // A model clarification may still select the top suspended task. Only the
        // most recently suspended task is eligible; slot collection is reopened,
        // and streamTaskResume separately rejects new values and checks admission.
        // SUSPEND-RESUME-1212: 「排在最前」跳过模型排在它前面的「继续上一件事」类选项 (见 leadingTaskCandidate)。
        boolean topSuspendedCandidate = code.equals(leadingTaskCandidate(match))
                && code.equals(topSuspendedIntent(taskState));
        // RESUME-NEAR-TIE-1215: 「几个候选分数接近」(B540) 不再拦「回到栈顶挂起任务」, 条件是模型候选里有继续类选项、
        // 且排在最前的那件事就是栈顶挂起任务。12-15 02:11 线上: 完成工序 0.26 / 用户没权限的周转筐报损 0.22 / 继续 0.08,
        // 首选低于间隔 0.3 时任何对手都算「接近」, 这条规则在 Luna 主路上几乎不可能生效 (退路没有这个否决)。
        // 恢复只是把缺的那一项再问一遍; 权限 / 写准入 / 只读页拦写 / 写确认照旧。候选里没有继续类选项, 或排在最前的
        // 不是栈顶挂起任务 ⇒ 照旧不恢复、出选项。
        boolean nearTieBlocks = Long.valueOf(1L).equals(timing.get("lunaWriteNearTie"))
                && !(topSuspendedCandidate && continuationOffered(match));
        if (match.getMatchMethod() != IntentMatchResult.MatchMethod.LLM || Boolean.TRUE.equals(match.getIsMultiIntent())
                || nearTieBlocks
                || Long.valueOf(1L).equals(timing.get(RoleAwareIntentRepicker.REPICK_MARKER))
                || (Boolean.TRUE.equals(match.getRequiresConfirmation()) && !selectedWriteHeld && !topSuspendedCandidate)) {
            return false;
        }
        return taskState.get("tasks") instanceof List<?> tasks && tasks.stream().anyMatch(
                task -> task instanceof Map<?, ?> summary && code.equals(summary.get("intentCode"))
                        && summary.get("level") instanceof Integer level && level > 0);
    }

    /**
     * 「继续上一件事」类会话选项 (ContextContinueTool 的三个意图码)。决策模型把它排在最前 = 它认为用户在接着刚才的事;
     * 本身不是一件可办的业务, 所以找「模型排在最前的那件事」时跳过它。只看模型输出的意图码, 不看原话。
     */
    static final Set<String> CONTINUATION_OPTIONS =
            Set.of("CONTEXT_CONTINUE", "CONTINUE_LAST_OPERATION", "SYSTEM_RESUME_LAST_ACTION");

    /**
     * 模型候选 (按模型给的顺序) 里排在最前的那件事: 跳过排在它前面的 {@link #CONTINUATION_OPTIONS},
     * 取第一个其它意图码。候选为空 / 只有「继续」类选项 / 遇到空项 = null。
     */
    static String leadingTaskCandidate(IntentMatchResult match) {
        if (match == null || match.getTopCandidates() == null) return null;
        for (IntentMatchResult.CandidateIntent candidate : match.getTopCandidates()) {
            if (candidate == null || candidate.getIntentCode() == null || candidate.getIntentCode().isBlank()) {
                return null;
            }
            if (!CONTINUATION_OPTIONS.contains(candidate.getIntentCode())) return candidate.getIntentCode();
        }
        return null;
    }

    /** 模型候选里有没有分数大于 0 的「继续上一件事」类选项 (只看意图码与模型给的分数; 0 分 = 模型没把它当回事)。 */
    static boolean continuationOffered(IntentMatchResult match) {
        return match != null && match.getTopCandidates() != null && match.getTopCandidates().stream()
                .anyMatch(c -> c != null && CONTINUATION_OPTIONS.contains(c.getIntentCode())
                        && c.getConfidence() != null && c.getConfidence() > 0.0);
    }

    /** 任务状态摘要里的栈顶挂起任务 (level 1 = 最近挂起的) 的意图码; 没有 = null。 */
    static String topSuspendedIntent(Map<String, Object> taskState) {
        if (taskState == null || !(taskState.get("tasks") instanceof List<?> tasks)) return null;
        for (Object task : tasks) {
            if (task instanceof Map<?, ?> summary && Integer.valueOf(1).equals(summary.get("level"))
                    && summary.get("intentCode") instanceof String code && !code.isBlank()) {
                return code;
            }
        }
        return null;
    }

    /**
     * SUSPEND-RESUME-1212: 决策模型给了「请选择」而没有选中任何意图, 但它排在最前的那件事 ({@link #leadingTaskCandidate})
     * 就是栈顶挂起任务 → 返回「选中了该任务」的识别结果 (置信度 = 模型给该候选的分, 仍要求确认), 交给与选中时同一条
     * 准入 + 恢复路径; 其余情况 (没有挂起任务、排在最前的是别的事、不是模型给的、模型没给分、意图已停用) = null, 原样澄清。
     */
    private IntentMatchResult clarificationChoosingSuspendedTask(String factoryId, IntentMatchResult match,
                                                                 Map<String, Object> taskState) {
        boolean continuation = continuationSelected(match);
        if (match == null || (match.getBestMatch() != null && !continuation)
                || match.getMatchMethod() != IntentMatchResult.MatchMethod.LLM
                || (!continuation && !Boolean.TRUE.equals(match.getRequiresConfirmation()))) {
            return null;
        }
        // 有意覆盖模型的「以上都不是」(none 分最高): 要求模型候选里有「继续上一件事」类选项 (继续的依据);
        // 候选里完全没有继续类选项 = 没有「接着刚才」的证据 (如「报工怎么填」), 照旧出选项 (复审 N1)。
        // B687-RESUME-1212: 「继续」与挂起任务本身是同一个意思 (要回那件事), 模型对两者的先后是随机的
        // (线上 [WPTC 0.23, CONTEXT_CONTINUE 0.15] 与 [CONTEXT_CONTINUE 0.21, WPTC 0.16] 交替) ⇒ 排第一的只要是
        // 继续类选项或栈顶挂起任务本身就算; 有别的事排在两者之前 = 不恢复。
        List<IntentMatchResult.CandidateIntent> ranked = match.getTopCandidates();
        String suspended = topSuspendedIntent(taskState);
        if (suspended == null || ranked == null || ranked.isEmpty() || ranked.get(0) == null) return null;
        String first = ranked.get(0).getIntentCode();
        boolean continuationOffered = ranked.stream()
                .anyMatch(c -> c != null && CONTINUATION_OPTIONS.contains(c.getIntentCode()));
        if (!continuationOffered || !(CONTINUATION_OPTIONS.contains(first) || suspended.equals(first))) {
            return null;
        }
        String code = leadingTaskCandidate(match);
        if (code == null || !code.equals(suspended)) return null;
        double confidence = match.getTopCandidates().stream()
                .filter(c -> c != null && code.equals(c.getIntentCode()) && c.getConfidence() != null)
                .mapToDouble(IntentMatchResult.CandidateIntent::getConfidence).findFirst().orElse(0.0);
        if (!(confidence > 0)) return null;
        Optional<AIIntentConfig> config = aiIntentService.getIntentByCode(factoryId, code)
                .filter(c -> Boolean.TRUE.equals(c.getIsActive()));
        if (config.isEmpty()) return null;
        // requiresConfirmation(true): 恢复没发生 (带了新值等) 时走澄清, 不拿模型没选中的写任务直接开办。
        IntentMatchResult chosen = match.toBuilder().bestMatch(config.get()).confidence(confidence)
                .requiresConfirmation(true).build();
        return mayResumeSelectedTask(chosen, code, taskState) ? chosen : null;
    }

    /**
     * CONTINUE-RESUME-1215: 模型选中的就是「继续上一件事」类选项 ({@link #CONTINUATION_OPTIONS})。有挂起任务时它与
     * 「回到那个挂起任务」是同一个意思 (B687: 模型对两者的先后是随机的); 12-15 线上: Luna 超时后退路把
     * CONTEXT_CONTINUE 排第一 (0.74)、挂起的完成工序排第二 (0.26) 并直接执行, 用户说「继续报工」得到的是重查上一张报表。
     * 是否改去恢复仍由 {@link #clarificationChoosingSuspendedTask} 按候选顺序与任务状态决定, 只看意图码, 不看原话。
     */
    static boolean continuationSelected(IntentMatchResult match) {
        return match != null && match.getBestMatch() != null
                && match.getMatchMethod() == IntentMatchResult.MatchMethod.LLM
                && CONTINUATION_OPTIONS.contains(match.getBestMatch().getIntentCode());
    }

    private boolean hasToolParameters(IntentExecuteRequest request, AIIntentConfig intent) {
        Map<String, Object> context = request.getContext();
        String toolName = intent.getToolName();
        if (context == null || context.isEmpty() || toolName == null || toolName.isBlank()) return false;
        Map<?, ?> properties = toolRegistry.getExecutor(toolName).map(ToolExecutor::getParametersSchema)
                .map(ReadTurnParameters::properties).orElse(Map.of());
        return properties.keySet().stream().map(context::get)
                .anyMatch(value -> value != null && !value.toString().isBlank());
    }

    private void streamRecognitionClarification(SseEmitter emitter, String factoryId, Long userId, String userRole,
                                                IntentExecuteRequest request, IntentMatchResult match,
                                                boolean trustedFactoryActor, long startTime, String priorSlotSessionId) throws IOException {
        IntentExecuteResponse response = buildClarificationResponseForStream(
                match, factoryId, userId, userRole, request.getMode());
        if (trustedFactoryActor) {
            String input = request.getUserInput();
            response = ClarificationCandidateService.attachChoiceSession(conversationService, response, factoryId, userId,
                    input != null && !input.isBlank() ? input : match.getUserInput(), priorSlotSessionId);
        }
        streamTerminalResponse(emitter, response, startTime);
    }

    /** 恢复只返回原会话和下一问，下一轮继续走原来的参数收集与写确认。 */
    private boolean streamTaskResume(SseEmitter emitter, String factoryId, IntentExecuteRequest request,
                                     Long userId, String selectedCode, boolean hasNewParameters, long startTime)
            throws IOException {
        if (taskStateService == null || !taskStateService.isEnabledFor(factoryId) || userId == null
                || request.getUserInput() == null || request.getUserInput().isBlank()) {
            return false;
        }
        Optional<ConversationTaskStateService.Resumed> resumed;
        try {
            resumed = selectedCode == null
                    ? taskStateService.tryResume(factoryId, userId, request.getUserInput(),
                            knowledgeBase::matchPhrase, intentNames(factoryId), paramLabels(factoryId))
                    : taskStateService.tryResumeSelectedTask(factoryId, userId, selectedCode, request.getUserInput(),
                            hasNewParameters, intentNames(factoryId), paramLabels(factoryId));
        } catch (Exception e) {
            log.warn("[SSE][TaskResume] 恢复或权限校验失败: {}", e.getMessage());
            streamTerminalResponse(emitter, IntentExecuteResponse.builder().status("NO_PERMISSION")
                    .message("没有权限继续，或权限校验暂不可用。")
                    .formattedText("没有权限继续，或权限校验暂不可用。")
                    .executedAt(LocalDateTime.now()).build(), startTime);
            return true;
        }
        if (resumed.isEmpty()) {
            return false;
        }
        if (resumed.get().denied()) {
            streamTerminalResponse(emitter, IntentExecuteResponse.builder().status("NO_PERMISSION")
                    .message(resumed.get().message()).formattedText(resumed.get().message())
                    .executedAt(LocalDateTime.now()).build(), startTime);
            return true;
        }
        com.cretas.aims.entity.conversation.ConversationSession session = resumed.get().session();
        streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(session.getKnownIntentCode())
                .status("NEED_MORE_INFO")
                .message(resumed.get().message())
                .formattedText(resumed.get().message())
                .sessionId(session.getSessionId())
                .metadata(Map.of("taskResumed", true, "sessionId", session.getSessionId()))
                .executedAt(LocalDateTime.now())
                .build(), startTime);
        return true;
    }

    /** (意图码, 参数名) → 绑定工具的参数说明, 恢复/重问时不把字段名说给用户 (两个入口同一个来源)。 */
    private java.util.function.BiFunction<String, String, String> paramLabels(String factoryId) {
        return ConversationTaskStateService.toolParamLabels(
                code -> aiIntentService.getIntentByCode(factoryId, code), toolRegistry);
    }

    private java.util.function.Function<String, List<String>> intentNames(String factoryId) {
        return code -> aiIntentService.getIntentByCode(factoryId, code)
                .map(ConversationTaskStateService::namesOf).orElse(List.of());
    }

    /** 请求点名的、本人本厂的、仍在收集参数且没超时的会话。查询失败一律当没有。 */
    private Optional<com.cretas.aims.entity.conversation.ConversationSession> openSlotSession(
            String factoryId, Long userId, IntentExecuteRequest request) {
        if (conversationService == null || userId == null || request == null
                || request.getSessionId() == null || request.getSessionId().isBlank()
                || request.getUserInput() == null || request.getUserInput().isBlank()) {
            return Optional.empty();
        }
        try {
            return conversationService.getSession(factoryId, userId, request.getSessionId())
                    .filter(com.cretas.aims.entity.conversation.ConversationSession::isParameterCollectionMode)
                    .filter(s -> s.getStatus()
                            == com.cretas.aims.entity.conversation.ConversationSession.SessionStatus.ACTIVE)
                    .filter(s -> !s.isExpired());
        } catch (Exception e) {
            log.warn("[SSE][SlotContinuation] 查参数收集会话失败, 按没有会话处理: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 用户点了按钮 (显式意图码): 之前没答完的缺参追问作废。 */
    private void closeOpenSlotSession(String factoryId, Long userId, IntentExecuteRequest request, String reason) {
        var open = openSlotSession(factoryId, userId, request);
        if (open.isPresent()) {
            log.info("[SSE][SlotContinuation] 关闭未答完的缺参追问: session={}, reason={}",
                    open.get().getSessionId(), reason);
            conversationService.cancelConversation(factoryId, userId, open.get().getSessionId());
        }
    }

    private void closeOpenSlotSession(String factoryId, Long userId, String priorSlotSessionId) {
        if (priorSlotSessionId == null) return;
        try {
            conversationService.closeClarificationSlot(factoryId, userId, priorSlotSessionId);
        } catch (org.springframework.dao.OptimisticLockingFailureException concurrent) {
            log.debug("[SSE][SlotContinuation] Session changed during upload selection: {}", priorSlotSessionId);
        }
    }

    /**
     * 写意图在流式入口先抽参 (2026-10-06)。调用的是显式意图路径用的<b>同一个方法</b>
     * ({@link ToolDispatchService#extractParametersWithLLM}) —— 抽什么、接受什么由那里定, 这里不复制。
     *
     * <p>为什么只对写: 写意图在 executeWithTool 里先被 W0 拦下, 走不到它自己的抽参步骤;
     * 以前这一步要等 App 再调 /preview 时重新抽一遍, prod 2026-10-06 那一次 (/api/llm/tool-call 500)
     * 失败了, 于是「开始1827号工序任务」被反问任务号, 而流式这边其实已经抽到了 1827。
     * 读意图不提前: executeWithTool 会先用学习规则、再用同一个方法补缺, 提前跑会绕过学习规则。
     * 抽到的只补 context 里没有的键。
     */
    private void prefillWriteToolParameters(String factoryId, IntentExecuteRequest request, AIIntentConfig intent,
                                            Long userId) {
        String toolName = intent.getToolName();
        if (toolName == null || toolName.isBlank()
                || request.getUserInput() == null || request.getUserInput().isBlank()) {
            return;
        }
        Optional<ToolExecutor> tool = toolRegistry.getExecutor(toolName);
        if (tool.isEmpty() || writeGuardService == null
                || !(writeGuardService.isWriteTool(tool.get()) || writeGuardService.isWriteIntent(intent))) {
            return;
        }
        Map<String, Object> context = new HashMap<>();
        if (request.getContext() != null) {
            context.putAll(request.getContext());
        }
        Map<String, Object> extracted;
        try {
            // 带服务端认定的工厂 (不是 context 里客户端给的): 按这家的保密产品名脱敏; 平台账号也能正确脱敏
            // 「要操作哪一个」参数要按本人可选集合核对 (B690): 带上服务端认定的操作人 (actorUserId, 覆盖客户端给的),
            // 只给抽参看, 不写回 context; 其余已有参数原样 (不加 userId, 免得把以 userId 为目标人的工具当成已给)
            Map<String, Object> existing = new HashMap<>(context);
            existing.put(ToolDispatchService.TRUSTED_ACTOR_KEY, userId);
            extracted = toolDispatchService.extractParametersWithLLM(factoryId, request.getUserInput(), tool.get(),
                    existing);
        } catch (Exception e) {
            log.warn("[SSE] 写意图抽参失败, 交给 Slot Filling: intentCode={}, error={}",
                    intent.getIntentCode(), e.getMessage());
            return;
        }
        if (extracted == null || extracted.isEmpty()) {
            return;
        }
        extracted.forEach(context::putIfAbsent);
        request.setContext(com.cretas.aims.ai.tool.WriteGuardService.withoutCallerConfirmation(context));
        log.info("[SSE] 写意图抽参: intentCode={}, keys={}", intent.getIntentCode(), extracted.keySet());
    }

    /**
     * 7a.6: 写意图缺「要操作哪一个」时先列选项 (见 {@link ToolDispatchService#askWhichOneBeforeWriteGuard})。
     * 抽参已在 7a.5 做过, 这里不再抽。
     *
     * @return true 表示已经流出响应 (选项 / 没有可选的), 调用方必须就地 return
     */
    private boolean streamWriteChoiceAsked(SseEmitter emitter, String factoryId, IntentExecuteRequest request,
                                           AIIntentConfig intent, Long userId, String userRole, long startTime)
            throws IOException {
        String toolName = intent.getToolName();
        if (toolName == null || toolName.isBlank() || writeGuardService == null
                || Boolean.TRUE.equals(request.getPreviewOnly())) {
            return false;
        }
        Optional<ToolExecutor> tool = toolRegistry.getExecutor(toolName);
        if (tool.isEmpty() || !(writeGuardService.isWriteTool(tool.get()) || writeGuardService.isWriteIntent(intent))) {
            return false;
        }
        IntentExecuteResponse asked;
        try {
            asked = toolDispatchService.askWhichOneBeforeWriteGuard(
                    tool.get(), factoryId, request, intent, userId, userRole, false);
        } catch (RuntimeException e) {
            log.warn("[SSE] 列可选对象失败, 交给 Slot Filling: intentCode={}, error={}",
                    intent.getIntentCode(), e.getMessage());
            return false;
        }
        if (asked == null) {
            return false;
        }
        log.info("[SSE] 写意图缺要操作的对象, 列出可选项: intentCode={}, status={}, session={}",
                intent.getIntentCode(), asked.getStatus(), asked.getSessionId());
        streamTerminalResponse(emitter, asked, startTime);
        return true;
    }

    /** 主体键与确认类键不随确认卡带去预览 (预览端会按 JWT 重新绑定, 这里也不给它们出门的机会)。 */
    private static final Set<String> PREVIEW_PARAM_EXCLUDED = Set.of(
            "factoryId", "factory_id", "tenantId", "tenant_id", "userId", "user_id",
            "actorUserId", "actor_user_id", "userRole", "user_role", "role",
            "userInput", "intentCode", "confirmed", "forceExecute", "force_execute");
    private static final int MAX_PREVIEW_PARAM_CHARS = 200;

    /**
     * 写操作被 W0 拦下 (WRITE_CONFIRM_REQUIRED) 时, 把这一轮已经定下来的工具参数写进
     * {@code metadata.previewParams}。App 请求 /preview 时原样放进 context —— 预览不用再从原话
     * 重新抽一遍 (那一遍可能失败, 也可能抽得和这里不一样), 追问确认按钮带来的 taskId 也到得了预览。
     *
     * <p>只带工具 schema 里声明的参数、只带标量。这些值本来就来自这个用户自己的话 / 他点的按钮,
     * /preview 也本来就接受 context; 带回去不给任何新权限 —— 预览端照样重绑主体、照样出确认卡。
     */
    static void attachPreviewParams(IntentExecuteResponse response, IntentExecuteRequest request, ToolExecutor tool) {
        if (response == null || !"WRITE_CONFIRM_REQUIRED".equals(response.getStatus())
                || request == null || request.getContext() == null || tool == null) {
            return;
        }
        Map<String, Object> previewParams = declaredScalarParams(request.getContext(), tool);
        if (previewParams.isEmpty()) {
            return;
        }
        Map<String, Object> metadata = response.getMetadata() != null
                ? new LinkedHashMap<>(response.getMetadata()) : new LinkedHashMap<>();
        metadata.put("previewParams", previewParams);
        response.setMetadata(metadata);
    }

    /**
     * 从 {@code source} 里挑出「工具 schema 声明过、且是标量」的参数, 去掉主体键与确认类键。
     * 随确认卡带去预览 ({@link #attachPreviewParams}) 与预览追问开会话时记下已收集的参数
     * ({@code ToolDispatchService#openPreviewQuestionSession}) 共用这<b>一份</b>规则 —— 两处各写一份会漂。
     */
    static Map<String, Object> declaredScalarParams(Map<String, Object> source, ToolExecutor tool) {
        Map<String, Object> picked = new LinkedHashMap<>();
        if (source == null || tool == null) {
            return picked;
        }
        Map<String, Object> schema = tool.getParametersSchema();
        if (schema == null || !(schema.get("properties") instanceof Map<?, ?> properties) || properties.isEmpty()) {
            return picked;
        }
        for (Map.Entry<String, Object> e : source.entrySet()) {
            String key = e.getKey();
            Object value = e.getValue();
            if (key == null || !properties.containsKey(key) || PREVIEW_PARAM_EXCLUDED.contains(key)) {
                continue;
            }
            if (value instanceof Number || value instanceof Boolean
                    || (value instanceof String s && !s.isBlank() && s.length() <= MAX_PREVIEW_PARAM_CHARS)) {
                picked.put(key, value);
            }
        }
        return picked;
    }

    /**
     * 流式生成对话回复
     */
    /** Strict ON check precedes all early GENERAL routing; false means explicit no-hit or disabled. */
    private enum KbFallback { DISABLED, NO_HITS, CANNOT_CONFIRM, FAILED }

    private boolean strictKbAnswered(SseEmitter emitter, String factoryId, Long userId, String userRole,
                                     String sessionId, String userInput, QuestionType questionType,
                                     long startTime, boolean[] kbAttempted, boolean forceOn, boolean abstained) throws IOException {
        return strictKbAnswered(emitter, factoryId, userId, userRole, sessionId, userInput, questionType,
                startTime, kbAttempted, forceOn, abstained, new KbFallback[]{KbFallback.DISABLED});
    }

    private boolean strictKbAnswered(SseEmitter emitter, String factoryId, Long userId, String userRole,
                                     String sessionId, String userInput, QuestionType questionType,
                                     long startTime, boolean[] kbAttempted, boolean forceOn, boolean abstained,
                                     KbFallback[] fallback) throws IOException {
        if ((!abstained && questionType != QuestionType.GENERAL_QUESTION) || kbAnswerPath == null) return false;
        String entry = StreamTurnCollector.standaloneTurnOnCurrentThread() ? "execute" : "stream";
        if (!forceOn && kbAnswerPath.mode(factoryId, entry) != com.cretas.aims.ai.kbanswer.KbAnswerMode.ON) return false;
        kbAttempted[0] = true;
        var redacted = llmEgressGuard.texts(KB_EGRESS_SITE, factoryId, userInput);
        var answer = redacted.refused() ? java.util.Optional.<com.cretas.aims.ai.kbanswer.KbAnswerClient.Result>empty()
                : kbAnswerPath.ask(factoryId, userId, userRole, redacted.text(0));
        if (answer.isPresent() && !answer.get().hit() && "no_hits".equals(answer.get().reason())) {
            fallback[0] = KbFallback.NO_HITS;
            if (abstained) log.info("intent_kb_on_abstain corr={} factory={} outcome=no_hits", org.slf4j.MDC.get("correlationId"), factoryId);
            return false;
        }
        var result = answer.orElse(null);
        boolean supported = result != null && result.hit() && result.grounded()
                && result.citations() != null && !result.citations().isEmpty();
        if (abstained) log.info("intent_kb_on_abstain corr={} factory={} outcome={}",
                org.slf4j.MDC.get("correlationId"), factoryId, supported ? "grounded"
                        : redacted.refused() ? "refused" : result == null ? "error" : "cannot_confirm");
        if (abstained && !supported) {
            fallback[0] = result != null && !redacted.refused() ? KbFallback.CANNOT_CONFIRM : KbFallback.FAILED;
            return false;
        }
        String content = supported ? redacted.restore(result.answer())
                : "法规知识库暂时无法确认，请查阅官方原文。";
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("path", "kb-answer");
        source.put("grounded", supported);
        source.put("citations", supported ? result.citations() : java.util.List.of());
        source.put("provider", result == null ? null : result.provider());
        source.put("model", result == null ? null : result.model());
        streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                .intentRecognized(false).status("COMPLETED").sessionId(sessionId)
                .message(content).formattedText(content).resultData(source)
                .executedAt(LocalDateTime.now()).build(), startTime);
        return true;
    }

    private void streamConversationalResponse(SseEmitter emitter, String factoryId,
                                               Long userId, String userRole, String sessionId,
                                               String userInput, QuestionType questionType,
                                               Boolean enableThinking, Integer thinkingBudget,
                                               long startTime,
                                               com.cretas.aims.ai.client.F006BossQuestionClient.Cancellation miniCancellation,
                                               boolean[] kbAttempted) throws IOException {
        if (questionType != QuestionType.GENERAL_QUESTION || kbAnswerPath == null) {
            streamConversationalResponseLegacy(emitter, factoryId, userId, userRole, sessionId, userInput,
                    questionType, enableThinking, thinkingBudget, startTime, miniCancellation);
            return;
        }
        // 到这里「是通用问答」已由决策层判完; 这里只按开关 ai.llm-path.kb 选新旧路径, 不看句子内容
        String entry = StreamTurnCollector.standaloneTurnOnCurrentThread() ? "execute" : "stream";
        var mode = kbAnswerPath.mode(factoryId, entry);
        if (mode == com.cretas.aims.ai.kbanswer.KbAnswerMode.ON && !kbAttempted[0]
                && strictKbAnswered(emitter, factoryId, userId, userRole, sessionId, userInput,
                        questionType, startTime, kbAttempted, true, false)) return;
        if (mode != com.cretas.aims.ai.kbanswer.KbAnswerMode.SHADOW) {
            streamConversationalResponseLegacy(emitter, factoryId, userId, userRole, sessionId, userInput,
                    questionType, enableThinking, thinkingBudget, startTime, miniCancellation);
            return;
        }
        var redacted = llmEgressGuard.texts(KB_EGRESS_SITE, factoryId, userInput);
        try {
            streamConversationalResponseLegacy(emitter, factoryId, userId, userRole, sessionId, userInput,
                    questionType, enableThinking, thinkingBudget, startTime, miniCancellation);
        } finally {
            if (mode == com.cretas.aims.ai.kbanswer.KbAnswerMode.SHADOW && !redacted.refused()) {
                IntentExecuteResponse legacy = lastStreamedResult.get(emitter);
                kbAnswerPath.shadow(factoryId, entry, userId, userRole, redacted.text(0),
                        legacy == null ? null : (legacy.getFormattedText() != null
                                ? legacy.getFormattedText() : legacy.getMessage()));
            }
        }
    }

    private void streamConversationalResponseLegacy(SseEmitter emitter, String factoryId,
                                               Long userId, String userRole, String sessionId,
                                               String userInput, QuestionType questionType,
                                               Boolean enableThinking, Integer thinkingBudget,
                                               long startTime,
                                               com.cretas.aims.ai.client.F006BossQuestionClient.Cancellation miniCancellation) throws IOException {
        if (questionType == QuestionType.GENERAL_QUESTION && f006BossQuestionClient != null
                && f006BossQuestionClient.shouldRoute(factoryId, userId, userRole)) {
            // 会话已由入口建立并核过归属; /execute 的独立一问 (没带 sessionId) 本来就不建会话, 照样可以问
            if (!StreamTurnCollector.standaloneTurnOnCurrentThread()
                    && (conversationMemoryService == null || sessionId == null || sessionId.isBlank())) {
                streamTerminalResponse(emitter, sessionOwnershipFailureResponse(), startTime);
                return;
            }
            streamF006MiniQuestion(emitter, factoryId, userId, userRole, sessionId,
                    userInput, Boolean.TRUE.equals(enableThinking), startTime, miniCancellation);
            return;
        }
        String systemPrompt;
        if (questionType == QuestionType.GENERAL_QUESTION) {
            systemPrompt = com.cretas.aims.ai.grounding.ChatBusinessFactGuard.PERSONA
                    + com.cretas.aims.ai.grounding.ChatBusinessFactGuard.NO_DATA_RULES + """

                用户正在询问一个关于生产管理、质量控制或食品安全的通用咨询问题。

                请根据以下原则回答：
                1. 提供专业、实用的建议
                2. 结合食品加工行业的最佳实践
                3. 如果问题涉及具体数据查询，建议用户使用系统的具体功能
                4. 回答简洁明了，不超过300字
                5. 使用中文回答

                注意：这不是一个具体的系统操作指令，而是通用知识咨询。
                """;
        } else {
            systemPrompt = com.cretas.aims.ai.grounding.ChatBusinessFactGuard.PERSONA
                    + com.cretas.aims.ai.grounding.ChatBusinessFactGuard.NO_DATA_RULES + """

                用户发起了一个日常对话。

                请根据以下原则回答：
                1. 友好、亲切地回应
                2. 如果用户打招呼，简单回应并询问是否需要帮助
                3. 适时引导用户使用系统功能
                4. 回答简洁，不超过100字
                5. 使用中文回答
                """;
        }

        boolean useThinking = Boolean.TRUE.equals(enableThinking)
                && questionType == QuestionType.GENERAL_QUESTION
                && dashScopeConfig.isThinkingEnabled();

        String model = useThinking ? dashScopeConfig.getModel() : dashScopeConfig.getFastModel();
        int maxTokens = useThinking ? 2000 : 500;
        String language = RequestLocaleContext.currentLanguage();
        systemPrompt = AiOutputLanguage.prompt(systemPrompt, language);

        // 原话里的号码 / 人名 / 公司名 / 保密产品名换代号再发; 流式 token 攒到代号闭合再换回; 脱敏不了就不发
        com.cretas.aims.service.consent.LlmEgressRedactor.Result redacted =
                llmEgressGuard.texts(CONVERSATIONAL_EGRESS_SITE, factoryId, systemPrompt, userInput);
        if (redacted.refused()) {
            String refusal = AiOutputLanguage.egressRefused(language, EGRESS_REFUSED_REPLY);
            streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                    .intentRecognized(false).status("COMPLETED")
                    .message(refusal).formattedText(refusal)
                    .executedAt(LocalDateTime.now()).build(), startTime);
            return;
        }

        ChatCompletionRequest aiRequest = ChatCompletionRequest.builder()
                .model(model)
                .messages(List.of(ChatMessage.system(redacted.text(0)), ChatMessage.user(redacted.text(1))))
                .temperature(0.7)
                .maxTokens(maxTokens)
                .extraBody(ChatCompletionRequest.ExtraBody.builder()
                        .enableThinking(useThinking).build())
                .build();

        // AI-NAME-EXIT-GATE-1130 r2: 真实模型名只进服务端日志, 不上线路 (Steve 11-24: 按能力等级卖, 不露模型名)
        log.info("Conversational stream meta: model={}, thinking={}, questionType={}", model, useThinking, questionType);
        sendSseEvent(emitter, "meta", Map.of(
                "thinking", useThinking,
                "questionType", questionType.name()));

        // 等上游完整正文通过完成态和业务事实校验后再下发。
        // 攒的这段时间用户看不到 token: 先发 progress (沿用既有事件类型), 免得首字等待像卡住
        sendSseEvent(emitter, "progress", Map.of("stage", "generating",
                "message", AiOutputLanguage.generating(language, GENERATING_PROGRESS_MESSAGE)));
        try {
            dashScopeClient.chatCompletionStream(aiRequest,
                ignored -> {},
                response -> {
                    try {
                        if (response == null || !response.isCompleteText()) {
                            sendSseEvent(emitter, "error", Map.of("message", AiOutputLanguage.unavailable(language)));
                            completeStream(emitter);
                            return;
                        }
                        String modelContent = redacted.restore(response.getContent());
                        String fullContent = chatBusinessFactGuard.enforce(CHAT_FACT_GUARD_SITE, userInput,
                                modelContent, questionType == QuestionType.GENERAL_QUESTION);
                        Integer tokensUsed = response.getUsage() != null
                                ? response.getUsage().getTotalTokens() : null;
                        if (!AiOutputLanguage.valid(redacted.withoutRestoredNames(fullContent), language)) {
                            sendSseEvent(emitter, "error", Map.of("message", AiOutputLanguage.unavailable(language)));
                            completeStream(emitter);
                            return;
                        }
                        String finishReason = response.getChoices().getFirst().getFinishReason();
                        if (!fullContent.isEmpty()) sendSseEvent(emitter, "token", fullContent);

                        IntentExecuteResponse fullResult = IntentExecuteResponse.builder()
                                .intentRecognized(false)
                                .status("COMPLETED")
                                .message(fullContent)
                                .formattedText(fullContent)
                                .executedAt(LocalDateTime.now())
                                .build();
                        sendSseEvent(emitter, "result", fullResult);

                        sendSseEvent(emitter, "complete", Map.of(
                                "status", "SUCCESS",
                                "fullContent", fullContent,
                                "tokensUsed", tokensUsed != null ? tokensUsed : 0,
                                "finishReason", finishReason,
                                "totalLatencyMs", System.currentTimeMillis() - startTime
                        ));
                        completeStream(emitter);
                    } catch (Exception e) {
                        log.debug("Error sending stream complete: {}", e.getMessage());
                    }
                });
        } catch (Exception e) {
            AiDecisionTrace.current().checkTimeout(e);
            log.error("Stream conversational response failed: {}", e.getClass().getSimpleName());
            String fallback = AiOutputLanguage.foreign(language) ? AiOutputLanguage.unavailable(language)
                    : questionType == QuestionType.GENERAL_QUESTION
                    ? "抱歉，我暂时无法回答您的问题。您可以尝试询问具体的系统操作。"
                    : "您好！有什么可以帮您的吗？";

            IntentExecuteResponse fallbackResult = IntentExecuteResponse.builder()
                    .intentRecognized(false)
                    .status("COMPLETED")
                    .message(fallback)
                    .formattedText(fallback)
                    .executedAt(LocalDateTime.now())
                    .build();
            sendSseEvent(emitter, "result", fallbackResult);
            sendSseEvent(emitter, "complete", Map.of(
                    "status", "LLM_ERROR",
                    "fullContent", fallback,
                    "totalLatencyMs", System.currentTimeMillis() - startTime
            ));
            completeStream(emitter);
        }
    }

    /** The enabled pilot is terminal: errors cannot fall through to another provider. */
    private void streamF006MiniQuestion(SseEmitter emitter, String factoryId, Long userId,
                                        String userRole, String sessionId, String userInput,
                                        boolean thinking, long startTime,
                                        com.cretas.aims.ai.client.F006BossQuestionClient.Cancellation cancellation) throws IOException {
        if (cancellation.isCancelled()) return;
        // 问题里的号码 / 人名 / 公司名 / 保密产品名换代号再发 (Python 侧取数自己的; 这里只管原话); 脱敏不了就不发
        com.cretas.aims.service.consent.LlmEgressRedactor.Result redacted =
                llmEgressGuard.texts(MINI_EGRESS_SITE, factoryId, userInput);
        String language = RequestLocaleContext.currentLanguage();
        if (redacted.refused()) {
            String refusal = AiOutputLanguage.egressRefused(language, EGRESS_REFUSED_REPLY);
            streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                    .intentRecognized(false).status("COMPLETED").sessionId(sessionId)
                    .message(refusal).formattedText(refusal)
                    .executedAt(LocalDateTime.now()).build(), startTime);
            return;
        }
        // 老板提问同样没有工具查询结果: token 先攒着, 整段过了业务事实护栏才下发
        StringBuilder held = new StringBuilder();
        com.cretas.aims.service.consent.LlmEgressRedactor.StreamRestorer restorer =
                redacted.streamRestorer(held::append);
        try {
            try {
                sendSseEvent(emitter, "progress", Map.of("stage", "generating",
                        "message", AiOutputLanguage.generating(language, GENERATING_PROGRESS_MESSAGE)));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e); // 客户端断开: 走下面的断开出口, 不当成上游失败
            }
            var answer = f006BossQuestionClient.stream(factoryId, userId, userRole, redacted.text(0), thinking,
                    metadata -> {
                        try {
                            // AI-NAME-EXIT-GATE-1130 r2: provider/model 只进服务端日志, 不上线路
                            log.info("F006 Mini meta: provider={}, model={}, correlationId={}",
                                    metadata.provider(), metadata.model(), metadata.correlationId());
                            sendSseEvent(emitter, "meta", Map.of(
                                    "thinking", metadata.thinking(), "correlationId", metadata.correlationId(),
                                    "questionType", QuestionType.GENERAL_QUESTION.name()));
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }, restorer, cancellation);
            restorer.flush();
            String content = chatBusinessFactGuard.enforce(MINI_FACT_GUARD_SITE, userInput,
                    redacted.restore(answer.content()), true);
            if (!ChatCompletionResponse.isCompleteText(answer.finishReason(), answer.content())
                    || !AiOutputLanguage.valid(redacted.withoutRestoredNames(content), language)) {
                sendSseEvent(emitter, "error", Map.of("message", AiOutputLanguage.unavailable(language)));
                completeStream(emitter);
                return;
            }
            if (content != null && !content.isEmpty()) {
                try {
                    sendSseEvent(emitter, "token", content);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e); // 客户端断开: 不发结果, 走下面的断开出口
                }
            }
            // AI-NAME-EXIT-GATE-1130 r2: provider/model 不进 resultData/complete (用户线路), 只记日志
            log.info("F006 Mini answer source: provider={}, model={}, correlationId={}",
                    answer.provider(), answer.model(), answer.correlationId());
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("correlationId", answer.correlationId());
            source.put("usageAvailable", answer.usage() != null);
            source.put("usage", answer.usage());
            sendSseEvent(emitter, "result", IntentExecuteResponse.builder()
                    .intentRecognized(false).status("COMPLETED").sessionId(sessionId)
                    .message(content).formattedText(content)
                    .resultData(source).executedAt(LocalDateTime.now()).build());
            Map<String, Object> complete = new LinkedHashMap<>(source);
            complete.put("status", "SUCCESS");
            complete.put("sessionId", sessionId);
            complete.put("fullContent", content);
            complete.put("tokensUsed", answer.usage() == null ? null : answer.usage().totalTokens());
            complete.put("finishReason", answer.finishReason());
            complete.put("totalLatencyMs", System.currentTimeMillis() - startTime);
            sendSseEvent(emitter, "complete", complete);
            completeStream(emitter);
            log.info("F006 Mini question completed: userId={}, correlationId={}, usageAvailable={}",
                    userId, answer.correlationId(), answer.usage() != null);
        } catch (java.io.UncheckedIOException disconnected) {
            // Throwing from the transport callback closes the upstream response immediately.
            throw disconnected.getCause();
        } catch (IOException unavailable) {
            if (cancellation.isCancelled()) return;
            if (unavailable instanceof java.net.SocketTimeoutException
                    || (unavailable instanceof InterruptedIOException && "timeout".equalsIgnoreCase(unavailable.getMessage()))) {
                streamTimeout(emitter, sessionId, startTime);
                return;
            }
            log.warn("F006 Mini question failed: userId={}, elapsedMs={}",
                    userId, System.currentTimeMillis() - startTime);
            // 说明先脱敏再下发 (两入口同一句; 本地通道地址 / 内部类名不出门)
            sendSseEvent(emitter, "error", Map.of("status", "FAILED",
                    "message", ErrorSanitizer.sanitize(unavailable.getMessage())));
            completeStream(emitter);
        }
    }

    private void streamTimeout(SseEmitter emitter, String sessionId, long startedAt) {
        StreamLifecycle lifecycle = streamLifecycles.get(emitter);
        if (lifecycle.closed()) return;
        // Cancel the upstream read before waiting for an in-flight heartbeat.
        // The heartbeat still owns the event monitor until its write succeeds or disconnects.
        boolean acquired = lifecycle.heartbeatWrite.tryLock();
        if (!acquired) {
            lifecycle.cancellation.cancel();
        }
        try {
            sendTimeoutResponse(emitter, sessionId, startedAt, lifecycle, acquired);
        } finally {
            if (acquired) lifecycle.heartbeatWrite.unlock();
        }
    }

    private void sendTimeoutResponse(SseEmitter emitter, String sessionId, long startedAt,
                                     StreamLifecycle lifecycle, boolean acquiredHeartbeatLock) {
        synchronized (lifecycle) {
            if (lifecycle.terminalFinished || lifecycle.timeoutDelivery.isCancelled()) return;
            if (acquiredHeartbeatLock && lifecycle.cancellation.isCancelled()) return;
            // Stop the worker before any servlet I/O. Only this writer may finish the timed-out stream.
            lifecycle.cancellation.cancel();
            String language = RequestLocaleContext.currentLanguage();
            AiDecisionTrace.current().timeout();
            String guidance = AiOutputLanguage.foreign(language) ? AiOutputLanguage.unavailable(language)
                    : "AI 响应超时，暂时无法完成查询。请缩小查询范围、指定日期或指标后重试。";
            IntentExecuteResponse result = lifecycle.terminalStarted ? lastStreamedResult.get(emitter) : null;
            try {
                if (result == null) {
                    result = IntentExecuteResponse.builder().intentRecognized(false).status("FAILED").sessionId(sessionId)
                            .message(guidance).formattedText(guidance).executedAt(LocalDateTime.now()).build();
                    writeSseEvent(emitter, "result", result, lifecycle.timeoutDelivery);
                    lifecycle.terminalStarted = true;
                }
                Map<String, Object> complete = new LinkedHashMap<>();
                complete.put("status", result.getStatus() == null ? "COMPLETED" : result.getStatus());
                if (result.getSessionId() != null) complete.put("sessionId", result.getSessionId());
                complete.put("fullContent", result.getFormattedText() == null ? result.getMessage() : result.getFormattedText());
                complete.put("totalLatencyMs", System.currentTimeMillis() - startedAt);
                writeSseEvent(emitter, "complete", complete, lifecycle.timeoutDelivery);
                lifecycle.terminalFinished = true;
                if (!lifecycle.timeoutDelivery.isCancelled()) completeStream(emitter);
            } catch (IOException | IllegalStateException disconnected) {
                log.debug("SSE timeout response could not be delivered: {}", disconnected.getMessage());
            }
        }
    }

    private IntentExecuteResponse streamUpload(SseEmitter emitter, StreamLifecycle lifecycle, String factoryId,
                                               IntentExecuteRequest request, Long userId, String userRole,
                                               Long uploadId) {
        // Servlet containers discover a disconnected peer on a write, even when Python is silent.
        var heartbeat = uploadHeartbeats.scheduleWithFixedDelay(() -> {
            synchronized (lifecycle) {
                if (lifecycle.closed() || !lifecycle.heartbeatWrite.tryLock()) return;
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IOException | IllegalStateException disconnected) {
                    lifecycle.disconnect();
                } finally {
                    lifecycle.heartbeatWrite.unlock();
                }
            }
        }, 5, 5, TimeUnit.SECONDS);
        try {
            return com.cretas.aims.client.PythonSmartBIClient.withGeneralAnalysisCancellation(lifecycle.cancellation,
                    () -> uploadAnalysisEntry.stream(factoryId, request, userId, userRole, uploadId,
                            (eventName, eventData) -> sendSseEvent(emitter, eventName, eventData)));
        } finally {
            heartbeat.cancel(false);
        }
    }

    // ==================== 工具方法 ====================

    private FactoryCapabilityPackRoutingPolicy.Route evaluateFactoryPackRoute(
            String factoryId, IntentExecuteRequest request, String userRole) {
        if (factoryCapabilityPackRoutingPolicy == null) {
            return new FactoryCapabilityPackRoutingPolicy.Route(
                    FactoryCapabilityPackRoutingPolicy.RouteStatus.DISABLED,
                    null,
                    null,
                    null,
                    "feature-disabled");
        }
        return factoryCapabilityPackRoutingPolicy.evaluate(
                factoryId, userRole, request != null ? request.getUserInput() : null);
    }

    private IntentExecuteResponse applyFactoryPackDecision(
            FactoryCapabilityPackRoutingPolicy.Route route, AIIntentConfig intent) {
        if (route == null || !route.isConstrained()) {
            return null;
        }
        boolean writeIntent = writeGuardService.isWriteIntent(intent);
        FactoryCapabilityPackRoutingPolicy.ExecutionDecision decision =
                factoryCapabilityPackRoutingPolicy.authorize(
                        route, intent.getIntentCode(), intent.getToolName(), writeIntent);
        return switch (decision.status()) {
            case ALLOW_READ, NOT_APPLICABLE -> null;
            case GUIDANCE -> buildFactoryPackWorkflowGuidance(
                    route, intent, decision.workflowReference());
            case NO_MATCH -> buildFactoryPackNoMatch(route, decision.reason());
        };
    }

    private IntentExecuteResponse buildFactoryPackNoMatch(
            FactoryCapabilityPackRoutingPolicy.Route route, String reason) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("routeType", "FACTORY_CAPABILITY_PACK");
        metadata.put("policyResult", "NO_MATCH");
        metadata.put("reason", reason == null ? "not-allowed" : reason);
        if (route != null && route.pack() != null) {
            metadata.put("packId", route.pack().packId());
            metadata.put("packVersion", route.pack().version());
        }
        String message = "该请求不在当前工厂岗位能力包的受控范围内。"
                + "请改为询问本岗位已配置的查询、表单或固定导航事项。";
        return IntentExecuteResponse.builder()
                .intentRecognized(false)
                .status("FACTORY_PACK_NO_MATCH")
                .message(message)
                .formattedText(message)
                .metadata(Map.copyOf(metadata))
                .executedAt(LocalDateTime.now())
                .build();
    }

    private IntentExecuteResponse buildFactoryPackWorkflowGuidance(
            FactoryCapabilityPackRoutingPolicy.Route route,
            AIIntentConfig intent,
            FactoryCapabilityPack.WorkflowReference reference) {
        boolean mutation = reference.mutation();
        String message = mutation
                ? "该请求涉及业务写入，AI 助手不会代为执行。请通过受控入口「"
                        + reference.referenceId() + "」核对并确认。"
                : "请通过能力包声明的固定入口「" + reference.referenceId() + "」继续。";

        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("workflowReference", reference.referenceId());
        parameters.put("workflowType", reference.type().name());
        parameters.put("requiresUserConfirmation", mutation);
        parameters.put("approvalRequired", reference.approvalRequired());

        IntentExecuteResponse.SuggestedAction action =
                IntentExecuteResponse.SuggestedAction.builder()
                        .actionCode("OPEN_FACTORY_WORKFLOW")
                        .actionName(mutation ? "打开确认入口" : "打开固定入口")
                        .description(message)
                        .parameters(Map.copyOf(parameters))
                        .build();

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("routeType", "FACTORY_CAPABILITY_PACK");
        metadata.put("policyResult", "WORKFLOW_GUIDANCE");
        metadata.put("packId", route.pack().packId());
        metadata.put("packVersion", route.pack().version());
        metadata.put("workflowReference", reference.referenceId());
        metadata.put("workflowType", reference.type().name());
        metadata.put("mutation", mutation);
        metadata.put("approvalRequired", reference.approvalRequired());

        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .sensitivityLevel(intent.getSensitivityLevel())
                .status("FACTORY_PACK_WORKFLOW_GUIDANCE")
                .message(message)
                .formattedText(message)
                .requiresApproval(reference.approvalRequired())
                .suggestedActions(List.of(action))
                .metadata(Map.copyOf(metadata))
                .executedAt(LocalDateTime.now())
                .build();
    }

    private void streamTerminalResponse(
            SseEmitter emitter, IntentExecuteResponse response, long startTime) throws IOException {
        sendSseEvent(emitter, "result", response);
        sendSseEvent(emitter, "complete", Map.of(
                "status", response.getStatus() != null ? response.getStatus() : "COMPLETED",
                "cacheHit", false,
                "totalLatencyMs", System.currentTimeMillis() - startTime));
        completeStream(emitter);
    }

    void sendSseEvent(SseEmitter emitter, String eventName, Object data) throws IOException {
        if ("result".equals(eventName) && data instanceof IntentExecuteResponse result
                && "WRITE_CONFIRM_REQUIRED".equals(result.getStatus()) && result.getSourceTurnId() == null) {
            result.setSourceTurnId(java.util.UUID.randomUUID().toString());
        }
        StreamLifecycle lifecycle = streamLifecycles.get(emitter);
        if (lifecycle == null) {
            writeSseEvent(emitter, eventName, data, null);
            return;
        }
        synchronized (lifecycle) {
            if (lifecycle.closed()) return;
            boolean terminalEnd = "complete".equals(eventName) || "error".equals(eventName);
            writeSseEvent(emitter, eventName, data, lifecycle.cancellation);
            if (terminalEnd || "result".equals(eventName)) lifecycle.terminalStarted = true;
            if (terminalEnd) lifecycle.terminalFinished = true;
        }
    }

    /** 模型 / 提供商名出口闸 (AI-NAME-EXIT-GATE-1130): 每条流一个, 扣住可能被切开的名字开头。 */
    private final Map<SseEmitter, ModelNameExitGate.Stream> modelNameStreams =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    static final String MODEL_NAME_EXIT = "ai-stream";

    /**
     * 流式 AI 回答发给用户的唯一出口: token 逐片过闸 (名字被切在两片之间也认), 其它事件先放出扣住的 token 结尾,
     * 再改写回答文字字段 (result 的 message/formattedText…, complete/error 的 fullContent/message)。
     * 普通入口 /execute 经 {@link StreamTurnCollector} 也走这里 (result 对象原地改写)。
     */
    private void writeSseEvent(SseEmitter emitter, String eventName, Object data,
                               F006BossQuestionClient.Cancellation cancellation) throws IOException {
        if ("token".equals(eventName) && data instanceof String token) {
            String safe = modelNameStreams.computeIfAbsent(emitter, e -> ModelNameExitGate.stream(MODEL_NAME_EXIT))
                    .feed(token);
            if (safe.isEmpty()) return;
            writeWireEvent(emitter, eventName, safe, cancellation);
            return;
        }
        ModelNameExitGate.Stream tokens = modelNameStreams.get(emitter);
        if (tokens != null) {
            String tail = tokens.flush();
            if (!tail.isEmpty()) writeWireEvent(emitter, "token", tail, cancellation);
        }
        if ("complete".equals(eventName) || "error".equals(eventName)) {
            modelNameStreams.remove(emitter);
        }
        writeWireEvent(emitter, eventName, ModelNameExitGate.rewriteEventData(data, MODEL_NAME_EXIT), cancellation);
    }

    /**
     * 结束一条流 (本类里所有 {@code emitter.complete()} 都走这里): 没发 complete / error 就直接收尾时,
     * 先把名字闸扣住的 token 结尾放出去 (r3 P3, 否则最后几个字会丢)。发过终止事件的流这里已经没有扣住的字。
     */
    void completeStream(SseEmitter emitter) {
        ModelNameExitGate.Stream tokens = modelNameStreams.remove(emitter);
        if (tokens != null) {
            String tail = tokens.flush();
            if (!tail.isEmpty()) {
                try {
                    writeWireEvent(emitter, "token", tail, null);
                } catch (IOException | IllegalStateException disconnected) {
                    log.debug("SSE 收尾补发扣住的结尾失败 (连接已断): {}", disconnected.getMessage());
                }
            }
        }
        emitter.complete();
    }

    private void writeWireEvent(SseEmitter emitter, String eventName, Object data,
                                F006BossQuestionClient.Cancellation cancellation) throws IOException {
        data = AiDecisionTrace.current().event(eventName, data, streamedIntentCode.get(emitter));
        String json;
        try {
            json = objectMapper.writeValueAsString(priceMaskedWire(eventName, data));
        } catch (JsonProcessingException e) {
            log.warn("序列化 SSE 事件数据失败: {}", e.getMessage());
            throw new IOException("Failed to serialize SSE event data", e);
        }
        try {
            if (cancellation != null && cancellation.isCancelled()) return;
            emitter.send(SseEmitter.event().name(eventName).data(json));
        } catch (IOException | IllegalStateException disconnected) {
            if (cancellation != null) cancellation.cancel();
            throw disconnected;
        }
        if ("result".equals(eventName) && data instanceof IntentExecuteResponse streamed) {
            lastStreamedResult.put(emitter, streamed); // read back once, when the streamed run ends
        } else if ("complete".equals(eventName) && data instanceof Map<?, ?> done
                && done.get("status") instanceof String completeStatus) {
            streamedCompleteStatus.put(emitter, completeStatus);
        } else if ("error".equals(eventName)) {
            // The run ended in the error exit without ever sending a result: still a (failed) run.
            var failure = IntentExecuteResponse.builder().status("FAILED").build();
            // The collecting facade sanitizes error messages separately. On a live stream
            // measure the actual error event, without persisting its message.
            if (!(emitter instanceof StreamTurnCollector.CollectingEmitter)
                    && data instanceof Map<?, ?> fields && fields.get("message") instanceof String text) {
                failure.setMessage(text);
                AiDecisionTrace.current().label(failure);
            }
            lastStreamedResult.putIfAbsent(emitter, failure);
            if (emitter instanceof StreamTurnCollector.CollectingEmitter) {
                // 普通入口要知道这一轮走的是 error 出口, 以及要给用户看的那句说明
                Object message = data instanceof Map<?, ?> error ? error.get("message") : null;
                erroredEmitters.put(emitter, message instanceof String text ? text : "");
            }
        }
    }

    /** 价格 / 财务可见性的唯一判定 (与 HTTP 响应层同一个); 切片测试里可能没有。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.security.PriceFieldResponseAdvice priceView;

    /**
     * SSE 不经过 HTTP 响应层的 PriceFieldResponseAdvice, 推送的 result 要自己按看的人遮蔽:
     * resultData 换成该用户看得到的那一份 (同一个判定, 作用在副本上, 原对象不动)。看的人取流的可信作用域;
     * 取不到 ⇒ 按全部不可见 (ERP-S6-MSG-TEXT-PRICE-LEAK-001)。
     */
    private Object priceMaskedWire(String eventName, Object data) {
        if (priceView == null || !"result".equals(eventName)
                || !(data instanceof IntentExecuteResponse response) || response.getResultData() == null
                || response.isToolReadPriceVerified()) {
            return data;
        }
        com.fasterxml.jackson.databind.node.ObjectNode tree = objectMapper.valueToTree(response);
        tree.set("resultData", objectMapper.valueToTree(
                priceView.maskedViewFor(response.getResultData(), SecurityUtils.currentUserId())));
        return tree;
    }

    /** 意图飞轮 (INTENT-DISTILL-20261111): 流式入口每轮一条; null = 不记。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder flywheelRecorder;

    /** 在 {@link #recordStreamedFactoryTrace} 取走结果之前读 (只读, 不移除); 从不抛。 */
    private void recordStreamedFlywheel(SseEmitter emitter, String factoryId, Long userId, IntentExecuteRequest request,
                                        com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext.Turn turn,
                                        long startedNanos) {
        if (flywheelRecorder == null) {
            return;
        }
        try {
            IntentExecuteResponse streamed = lastStreamedResult.get(emitter);
            String completeStatus = streamedCompleteStatus.get(emitter);
            String resolvedIntent = streamedIntentCode.get(emitter);
            // 保存结论及实际展示的选项，飞轮据此区分文字澄清与按钮。
            String status = streamed == null ? (completeStatus == null ? "UNKNOWN" : completeStatus) : streamed.getStatus();
            if ("NO_MATCH".equals(completeStatus) && streamed != null && "NEED_CLARIFICATION".equals(streamed.getStatus())) {
                status = "NO_MATCH";
            }
            IntentExecuteResponse recorded = IntentExecuteResponse.builder()
                    .status(status)
                    .intentCode(streamed != null && streamed.getIntentCode() != null ? streamed.getIntentCode() : resolvedIntent)
                    .sessionId(streamed == null ? null : streamed.getSessionId())
                    .confirmableAction(streamed == null ? null : streamed.getConfirmableAction())
                    .sourceTurnId(streamed == null ? null : streamed.getSourceTurnId())
                    .suggestedActions(streamed == null ? null : streamed.getSuggestedActions())
                    .build();
            flywheelRecorder.recordTurn(com.cretas.aims.entity.intent.IntentFlywheelTurn.Entry.STREAM, factoryId, userId,
                    request, recorded, turn, (System.nanoTime() - startedNanos) / 1_000_000L);
        } catch (RuntimeException e) {
            log.warn("[flywheel] 流式入口记录失败 (不影响回答): factory={}, reason={}", factoryId,
                    com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder.errorKind(e));
        }
    }

    /** S6-07: streamed runs (the app's AI chat) leave the same trace as facade runs; never throws. */
    private void recordStreamedFactoryTrace(SseEmitter emitter, String factoryId, Long userId,
                                            String userRole, long startedNanos) {
        IntentExecuteResponse streamed = lastStreamedResult.remove(emitter);
        String resolvedIntent = streamedIntentCode.remove(emitter);
        String completeStatus = streamedCompleteStatus.remove(emitter);
        recordStreamedTurnAuditRow(factoryId, userId, streamed, resolvedIntent, completeStatus, startedNanos);
        if (factoryTraceRecorder == null || streamed == null) {
            return;
        }
        if ("NO_MATCH".equals(completeStatus) && "NEED_CLARIFICATION".equals(streamed.getStatus())) {
            // genuinely nothing matched (not a negation clarification): an unresolved final answer
            streamed = IntentExecuteResponse.builder().intentRecognized(false).status("NO_MATCH").build();
        }
        factoryTraceRecorder.record(factoryId, userId, userRole, streamed,
                (System.nanoTime() - startedNanos) / 1_000_000L, resolvedIntent);
    }

    /** AI-TURN-AUDIT-ROW-1202: per-turn ai_audit_logs row; null = 不记 (部分上下文 / 单测直接构造)。 */
    @Autowired(required = false)
    private com.cretas.aims.ai.audit.AiTurnAuditRowWriter turnAuditRowWriter;

    /**
     * AI-TURN-AUDIT-ROW-1202: one ai_audit_logs row (question_type AI_TURN) per streamed turn, written on the
     * worker while it still carries the request's turn (tools / model calls). Never throws.
     */
    private void recordStreamedTurnAuditRow(String factoryId, Long userId, IntentExecuteResponse streamed,
                                            String resolvedIntent, String completeStatus, long startedNanos) {
        if (turnAuditRowWriter == null) {
            return;
        }
        try {
            String intentCode = streamed != null && streamed.getIntentCode() != null
                    ? streamed.getIntentCode() : resolvedIntent;
            turnAuditRowWriter.recordOutcome(factoryId, userId, intentCode, streamed == null ? null : streamed.getSessionId(),
                    streamed, completeStatus,
                    (System.nanoTime() - startedNanos) / 1_000_000L);
        } catch (RuntimeException e) {
            log.warn("[ai-turn-audit] 流式每轮审计行失败 (不影响回答): factory={}, reason={}",
                    factoryId, e.getClass().getSimpleName());
        }
    }

    private IntentExecuteResponse buildValidationFailureResponse(LlmSchemaValidationException e) {
        return IntentExecuteResponse.builder()
                .intentRecognized(false)
                .status("VALIDATION_FAILED")
                .message("AI 无法准确理解您的意图，请重新描述或从常用操作中选择。")
                .executedAt(LocalDateTime.now())
                .build();
    }

    /**
     * Select the streamed no-match message. Priority: conversationMessage → clarificationQuestion → generic.
     * W1b: a negation VETO_READ (e.g. "不用查库存了"/"别给我看订单") produces a REJECTED result
     * (bestMatch=null → hasMatch()=false reaches the no-match branch) that carries a clarificationQuestion.
     * Surface it so the streaming chat reply is the negation clarification, NOT the generic "我没有理解您的意图".
     */
    static String selectNoMatchStreamMessage(IntentMatchResult matchResult) {
        if (matchResult.getConversationMessage() != null && !matchResult.getConversationMessage().isEmpty()) {
            return matchResult.getConversationMessage();
        }
        if (matchResult.getClarificationQuestion() != null && !matchResult.getClarificationQuestion().isEmpty()) {
            return matchResult.getClarificationQuestion();
        }
        return com.cretas.aims.i18n.ChatReadMessages.text("clarify.notUnderstood");
    }

    /**
     * Returns the SSE complete-event status string for a no-match result.
     * W1b: when the no-match carries a clarificationQuestion (negation VETO_READ), the complete
     * status must be NEED_CLARIFICATION to match the result event — not the generic NO_MATCH.
     * Mirrors the selectNoMatchStreamMessage priority: conversationMessage → clarificationQuestion → generic.
     */
    static String noMatchCompleteStatus(IntentMatchResult matchResult) {
        boolean isNegationClarification = matchResult.getClarificationQuestion() != null
                && !matchResult.getClarificationQuestion().isEmpty();
        return isNegationClarification ? "NEED_CLARIFICATION" : "NO_MATCH";
    }

    private IntentExecuteResponse buildNoMatchResponseForStream(IntentMatchResult matchResult, String factoryId) {
        String message = selectNoMatchStreamMessage(matchResult);
        return IntentExecuteResponse.builder()
                .intentRecognized(false)
                .status("NEED_CLARIFICATION")
                .message(message)
                .formattedText(message)
                .executedAt(LocalDateTime.now())
                .build();
    }

    /** B643 知识库无依据的独立回答; 跟请求语言 (中文原文不变, 见 chat-read clarify.kbNoBasis)。 */
    static String kbNoBasisMessage() {
        return com.cretas.aims.i18n.ChatReadMessages.text("clarify.kbNoBasis");
    }

    private void streamClarification(
            SseEmitter emitter, IntentMatchResult matchResult, String factoryId, Long userId, String userRole,
            String mode, String userInput, boolean trustedFactoryActor, KbFallback fallback, long startTime, String priorSlotSessionId)
            throws IOException {
        if (kbClarificationNoticeEnabled && fallback == KbFallback.CANNOT_CONFIRM) {
            // B643: 走到这里的前提是决策模型自己判了「以上都不是」(NONE 居首) 且知识库检索到相关条目
            // 但给不出依据。排在 NONE 后面的业务候选按模型自己的结论就不是用户要的, 不再附上, 只说明
            // 没有依据。kbOutcome 是结构化终态, Web 据此不再续接上传分析。
            String noBasis = kbNoBasisMessage();
            streamTerminalResponse(emitter, IntentExecuteResponse.builder()
                    .intentRecognized(false)
                    .status("NEED_CLARIFICATION")
                    .message(noBasis)
                    .formattedText(noBasis)
                    .kbOutcome("cannot_confirm")
                    .confidence(matchResult.getConfidence())
                    .executedAt(LocalDateTime.now())
                    .build(), startTime);
            return;
        }
        IntentExecuteResponse clarification = buildClarificationResponseForStream(
                matchResult, factoryId, userId, userRole, mode,
                !"READ".equalsIgnoreCase(mode) || fallback == KbFallback.DISABLED || fallback == KbFallback.NO_HITS);
        if (trustedFactoryActor) {
            clarification = ClarificationCandidateService.attachChoiceSession(
                    conversationService, clarification, factoryId, userId, userInput, priorSlotSessionId);
        }
        streamTerminalResponse(emitter, clarification, startTime);
    }

    private IntentExecuteResponse buildClarificationResponseForStream(
            IntentMatchResult matchResult, String factoryId, Long userId, String userRole, String mode) {
        return buildClarificationResponseForStream(matchResult, factoryId, userId, userRole, mode, true);
    }

    private IntentExecuteResponse buildClarificationResponseForStream(
            IntentMatchResult matchResult, String factoryId, Long userId, String userRole, String mode,
            boolean reportPermissionDenial) {
        AIIntentConfig matchedIntent = matchResult.getBestMatch();
        // 与普通入口同一份: 全被权限滤掉 ⇒ PERMISSION_DENIED + 标准拒答; 确实没有 ⇒ 澄清 + 可问的示例
        ClarificationCandidateService.Clarification clarification =
                clarificationCandidateService == null
                        ? ClarificationCandidateService.rephraseOnlyClarification()
                        : clarificationCandidateService.clarify(
                                matchResult, factoryId, userId, userRole, mode, reportPermissionDenial);
        List<IntentExecuteResponse.SuggestedAction> candidateActions = clarification.actions();
        String clarificationMessage = clarification.message();
        return IntentExecuteResponse.builder()
                .intentRecognized(matchedIntent != null)
                .intentCode(matchedIntent == null ? null : matchedIntent.getIntentCode())
                .intentName(matchedIntent == null ? null : matchedIntent.getIntentName())
                .intentCategory(matchedIntent == null ? null : matchedIntent.getIntentCategory())
                .status(clarification.status())
                .permissionDenialSource(permissionDenialSource(matchResult, mode, clarification.status()))
                .message(clarificationMessage)
                .formattedText(clarificationMessage)
                .confidence(matchResult.getConfidence())
                .suggestedActions(candidateActions)
                .executedAt(LocalDateTime.now())
                .build();
    }

    // Attribute only after the existing permission decision. A missing bestMatch alone
    // is not abstention: Python also clears it for low-confidence business winners.
    private static String permissionDenialSource(IntentMatchResult result, String mode, String status) {
        if (!"READ".equalsIgnoreCase(mode) || !ClarificationCandidateService.STATUS_PERMISSION_DENIED.equals(status)) {
            return null;
        }
        if (result.getBestMatch() != null) {
            return "MODEL_CHOICE";
        }
        // The merged matcher records the final clarification separately. In that
        // case decisionAttempts.choice only ranks the buttons, even for a business code.
        var timing = result.getTimingMs();
        var trace = result.getDecisionTrace();
        Map<?, ?> last = trace != null && trace.get("decisionAttempts") instanceof List<?> attempts
                && !attempts.isEmpty() && attempts.getLast() instanceof Map<?, ?> attempt ? attempt : Map.of();
        if (last.get("selectedIntent") != null) {
            return "MODEL_CHOICE";
        }
        if (timing != null && Long.valueOf(1L).equals(timing.get("mergedClarify"))) {
            return "PREFLIGHT";
        }
        if (last.get("choice") instanceof String choice && !choice.isBlank()) {
            return "__NONE__".equals(choice) || "__CLARIFY__".equals(choice) ? "PREFLIGHT" : "MODEL_CHOICE";
        }
        return timing != null && Long.valueOf(1L).equals(timing.get("kbClarificationNoneWinner"))
                ? "PREFLIGHT" : null;
    }

    /** 一线角色 + 写操作 + 本厂未开放 ⇒ 拒绝说明; 否则 null。与执行入口 (ToolDispatchService) 同一判定。 */
    private String frontlineWriteDenied(String factoryId, String userRole, AIIntentConfig intent) {
        if (frontlineWriteGrants == null || intent == null) {
            return null;
        }
        ToolExecutor tool = intent.getToolName() == null || intent.getToolName().isBlank()
                ? null : toolRegistry.getExecutor(intent.getToolName()).orElse(null);
        return frontlineWriteGrants.denyReason(factoryId, userRole, tool, intent).orElse(null);
    }

    /** Resolve server-owned metadata before admitting an analysis request. */
    private String resolveFactoryDomainForTenantCheck(String factoryId) {
        if (businessTypeGate == null) return null;
        try {
            return businessTypeGate.resolveDomain(factoryId);
        } catch (RuntimeException e) {
            log.warn("SSE tenant domain resolution failed: factoryId={}", factoryId, e);
            return null;
        }
    }

    private IntentExecuteResponse tenantTypeUnavailableResponse() {
        return IntentExecuteResponse.builder().intentRecognized(false)
                .status("TENANT_TYPE_UNAVAILABLE")
                .message("无法确认租户业务类型，暂不可执行意图")
                .metadata(Map.of("errorCode", "TENANT_TYPE_UNAVAILABLE", "httpStatus", 503))
                .executedAt(LocalDateTime.now()).build();
    }

    private IntentExecuteResponse retiredTenantResponse() {
        return IntentExecuteResponse.builder().intentRecognized(false)
                .status("UNSUPPORTED_CAPABILITY")
                .message("该业务能力已退役，请使用工厂业务功能。")
                .executedAt(LocalDateTime.now()).build();
    }
}
