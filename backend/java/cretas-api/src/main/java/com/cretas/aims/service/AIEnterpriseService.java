package com.cretas.aims.service;

import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.execution.IntentPermissionGate;
import com.cretas.aims.service.execution.ClarificationCandidateService;
import com.cretas.aims.security.BusinessRowScope;

import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.dto.MobileDTO;
import com.cretas.aims.dto.AIRequestDTO;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.AIAuditLog;
import com.cretas.aims.entity.AIQuotaUsage;
import com.cretas.aims.entity.config.AIQuotaConfig;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.AIAuditLogRepository;
import com.cretas.aims.repository.AIQuotaUsageRepository;
import com.cretas.aims.repository.config.AIQuotaConfigRepository;
import com.cretas.aims.repository.config.AIReportPromptConfigRepository;
import com.cretas.aims.entity.config.AIReportPromptConfig;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.ai.catalog.FactoryIntentCatalog;
import com.cretas.aims.ai.catalog.PlatformGovernanceAccess;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import jakarta.servlet.http.HttpServletRequest;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * AI企业级服务 - 完整的AI成本分析服务
 *
 * 核心功能：
 * 1. 智能路由：根据报告类型选择合适的处理逻辑
 * 2. 缓存管理：多层级报告缓存（batch/weekly/monthly/historical）
 * 3. 配额管理：每周100次配额，follow-up消耗1次，historical消耗5次
 * 4. 审计日志：完整的请求追踪和分析
 * 5. 定时任务支持：为AIReportScheduler提供报告生成方法
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-11-04
 */
@Service
public class AIEnterpriseService {

    @Autowired
    private BusinessRowScope businessRowScope;

    private List<Long> costCreators(String factoryId, HttpServletRequest request) {
        return businessRowScope.creatorIdsForSubject(factoryId, requireCostActor(request));
    }

    private AuthenticatedActor requireCostActor(HttpServletRequest request) {
        return (request == null ? AuthenticatedActor.fromCurrentExecution() : AuthenticatedActor.current(request))
                .orElseThrow(() -> new BusinessException(401, "缺少已认证数据访问身份"));
    }

    private void checkCostBatch(String factoryId, String batchId, List<Long> creators) {
        if (creators == null) return;
        if (batchId != null) {
            try {
                Long owner = processingService.getBatchById(factoryId, batchId).getCreatedBy();
                if (owner != null && creators.contains(owner)) return;
            } catch (ResourceNotFoundException ignored) {
                // A missing batch and a batch outside the current scope have the same response.
            }
        }
        throw new BusinessException(403, "该批次不存在或不在当前账号的数据范围内");
    }

    private List<Map<String, Object>> timeRangeCostRows(String factoryId,
            LocalDateTime start, LocalDateTime end, List<Long> creators) {
        return creators == null
                ? processingService.getTimeRangeBatchesCostAnalysis(factoryId, start, end)
                : processingService.getScopedTimeRangeBatchesCostAnalysis(factoryId, start, end, creators);
    }

    private Map<String, Object> generateCostAnalysis(String factoryId, Long userId, String batchId,
            Map<String, Object> data, String sessionId, String message,
            boolean thinking, int budget, List<Long> creators) {
        return creators == null
                ? basicAIService.analyzeCost(factoryId, userId, batchId, data, sessionId, message, thinking, budget)
                : basicAIService.analyzeScopedCost(factoryId, userId, batchId, data, message, thinking, budget);
    }
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.intent.AiLevelIntentCachePolicy levelPolicy;
    private static final Logger log = LoggerFactory.getLogger(AIEnterpriseService.class);

    @Autowired
    private com.cretas.aims.service.reports.OperatingReportGenerator operatingReports;
    @Autowired
    private com.cretas.aims.service.reports.OperatingReportProjection operatingProjection;
    @Autowired
    private com.cretas.aims.service.reports.OperatingReportCodec operatingCodec;
    @Autowired
    private com.cretas.aims.service.reports.OperatingReportReadAccess operatingReadAccess;

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.security.PriceMaskResolver costVisibility;

    @Autowired
    private AIAnalysisService basicAIService;

    @Autowired
    private AIAnalysisResultRepository analysisResultRepository;

    @Autowired
    private AIQuotaUsageRepository quotaUsageRepository;

    @Autowired
    private AIAuditLogRepository auditLogRepository;

    @Autowired
    private AIQuotaConfigRepository quotaConfigRepository;

    @Autowired
    private AIReportPromptConfigRepository promptConfigRepository;

    @Autowired
    private ProcessingService processingService;

    @Autowired
    private AIIntentService aiIntentService;

    @Autowired
    private PythonSmartBIClient pythonSmartBIClient;

    /**
     * 数字出处闸 (流式成本分析)。非流式的成本分析都汇合在
     * {@link AIAnalysisService#analyzeCost}, 闸挂在那里; 只有流式这一条不经过它。
     * 默认实例保证裸 new 出来的本类 (单测) 也走闸。
     */
    @Autowired(required = false)
    private com.cretas.aims.ai.grounding.FactoryNumberProvenance numberProvenance =
            new com.cretas.aims.ai.grounding.FactoryNumberProvenance();

    static final String STREAM_PROVENANCE_SITE = "cost-analysis-stream";

    /** 流式成本分析发给 Python (再到大模型) 前脱敏; 单测直接 new 本类时用默认实例。 */
    @Autowired
    private com.cretas.aims.service.consent.LlmEgressGuard llmEgressGuard =
            com.cretas.aims.service.consent.LlmEgressGuard.standalone();

    static final String STREAM_EGRESS_SITE = "cost-analysis-stream";

    /**
     * 工艺保密 (Steve 10-29): 发给模型的批次成本按当前调用者裁剪 —— 负责人 / 有效授权照常带保密产品,
     * 其他人 (含没有用户的定时任务) 去掉保密产品; 单测直接 new 本类时用「没有保密产品」的默认实例。
     * 共享的分析缓存按调用者保密档位分开 (见 {@link #cachedForCaller})。
     */
    @Autowired
    private com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope llmCostScope = com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.standalone();

    /** AI 数据访问审计 (每个请求一条); 单测直接 new 本类时不记录。 */
    @Autowired
    private com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit aiAccessAudit = com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.disabled();

    /** 分档缓存索引 (Redis / 内存); 单测没装时有保密产品的工厂一律不命中。 */
    @Autowired(required = false)
    private CacheService cacheService;

    /**
     * 共享分析缓存按 (工厂, 缓存键, 调用者保密档位) 命中。本厂没有保密产品: 档位为空, 沿用原查询;
     * 有保密产品: 只认本档位记过的结果 id —— 跨档 / 跨厂不命中, 同档复用; 没记档位的旧行一律不命中 (不删)。
     */
    private Optional<AIAnalysisResult> cachedForCaller(String factoryId, com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView view, String cacheKey,
                                                       java.util.function.Predicate<AIAnalysisResult> matches,
                                                       java.util.function.Supplier<Optional<AIAnalysisResult>> legacy) {
        String tier = view.tier();
        if (tier.isEmpty()) return legacy.get();
        if (cacheService == null) return Optional.empty();
        String language = RequestLocaleContext.currentLanguage();
        Long reportId = cacheService.getSecrecyTierIndex(factoryId, localizedCacheKey("scope:factory:" + cacheKey, language), tier);
        if (reportId == null) return Optional.empty();
        return analysisResultRepository.findById(reportId)
                .filter(r -> factoryId.equals(r.getFactoryId()))
                .filter(r -> r.getExpiresAt() != null && r.getExpiresAt().isAfter(LocalDateTime.now()))
                .filter(r -> language.equals(r.getOutputLocale()))
                .filter(matches);
    }

    /** 有保密产品的工厂: 把这次结果登记到生成时 (同一次判定) 调用者的档位下 (有效期跟结果一样长)。 */
    private void rememberForCaller(String factoryId, com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView view, String cacheKey, AIAnalysisResult saved) {
        if (saved == null || saved.getId() == null || cacheService == null) return;
        String tier = view.tier();
        if (tier.isEmpty()) return;
        cacheService.putSecrecyTierIndex(factoryId, localizedCacheKey("scope:factory:" + cacheKey, saved.getOutputLocale()),
                tier, saved.getId(), ttlOf(saved));
    }

    private static String localizedCacheKey(String key, String language) {
        return AiOutputLanguage.foreign(language) ? key + ":locale:" + language : key;
    }

    private static java.time.Duration ttlOf(AIAnalysisResult saved) {
        return saved.getExpiresAt() == null ? null : java.time.Duration.between(LocalDateTime.now(), saved.getExpiresAt());
    }

    /**
     * 有保密产品的工厂: 给新生成的共享分析条目打戳 (生成时的保密产品集合 + 生成者可完整查看的集合),
     * 报告列表 / 详情据此只给能看这些数据的读者 (见 {@link #readableBy})。
     */
    private void stampRow(String factoryId, com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView view, AIAnalysisResult saved) {
        if (saved == null || saved.getId() == null || cacheService == null || view.stamp() == null) return;
        cacheService.putRowSecrecyStamp(factoryId, saved.getId(), view.stamp(), ttlOf(saved));
    }

    /**
     * 报告列表 / 详情: 经营报告快照照常给 (读时按调用者遮, 见 OperatingReportProjection); 其他 AI 分析条目
     * (单批 / 时间范围 / 对比 / 定时报告的正文) 只有读者能看生成者看过的保密产品才给; 没有戳的旧条目只给能看全的读者。
     */
    private boolean readableBy(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView reader, AIAnalysisResult report) {
        if (!reader.factoryHasProtected() || reader.fullForAll()) return true;
        if (operatingCodec != null && operatingCodec.decode(report.getAnalysisText()).isPresent()) return true;
        String stamp = cacheService == null ? null : cacheService.getRowSecrecyStamp(report.getFactoryId(), report.getId());
        return reader.mayRead(stamp);
    }

    private static MobileDTO.AIReportSummary withheldSummary(AIAnalysisResult report) {
        return MobileDTO.AIReportSummary.builder().id(report.getId()).batchId(report.getBatchId())
                .reportType(report.getReportType()).summaryText(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.READ_WITHHELD)
                .periodStart(report.getPeriodStart()).periodEnd(report.getPeriodEnd()).createdAt(report.getCreatedAt())
                .expiresAt(report.getExpiresAt()).isAutoGenerated(report.getIsAutoGenerated()).build();
    }

    /** 去掉了保密行时在提示词最前面注明「不含 N 个保密产品」。 */
    private static String withSecretNote(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows rows, String prompt) {
        return rows.anyExcluded() ? rows.note() + "\n\n" + prompt : prompt;
    }

    @Autowired
    private IntentPermissionGate intentPermissionGate;

    @Autowired
    @org.springframework.context.annotation.Lazy
    private ClarificationCandidateService clarificationCandidates;

    @Autowired
    private AIIntentConfigRepository intentConfigs;

    private record CostDecision(String type, ClarificationCandidateService.Clarification clarification) {
        static CostDecision analyze(String type) {
            return new CostDecision(type, null);
        }
    }

    @Value("${cretas.python.internal-secret:}")
    private String pythonInternalSecret = "";

    @Value("${cretas.ai.service.url:http://localhost:8083}")
    private String aiServiceUrl;

    // SSE 流式处理线程池 — bounded to prevent thread exhaustion
    private final ExecutorService sseExecutor = java.util.concurrent.Executors.newFixedThreadPool(
            4, r -> { Thread t = new Thread(r, "enterprise-sse"); t.setDaemon(true); return t; });

    /**
     * AI成本分析 - 主入口（智能路由）
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @param request 请求参数
     * @param httpRequest HTTP请求（用于审计）
     * @return AI分析响应
     */
    @Transactional
    public MobileDTO.AICostAnalysisResponse analyzeCost(String factoryId, Long userId,
                                                         MobileDTO.AICostAnalysisRequest request,
                                                         HttpServletRequest httpRequest) {
        List<Long> creators = costCreators(factoryId, httpRequest);
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.beginOrNoop(aiAccessAudit, factoryId, com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Entry.ENTERPRISE_ANALYSIS)) {
            MobileDTO.AICostAnalysisResponse response = analyzeCostUnaudited(factoryId, userId, request, httpRequest, creators);
            auditAnalyzeCostOutcome(ai, factoryId, request.getBatchId(), response);
            return response;
        }
    }

    /**
     * 单批分析入口结果的审计: 因保密整次未发; 缓存命中 (不经过成本分析汇合点) —— 没有单批 (历史 / 追问) 时与时间范围、
     * 对比同一口径 (有保密产品的工厂按牵涉记), 有单批时按这一批是否保密补判 (与调用者无关)。
     */
    void auditAnalyzeCostOutcome(com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai, String factoryId, String batchId,
                                 MobileDTO.AICostAnalysisResponse response) {
        auditWithheld(ai, response);
        if (batchId == null) {
            auditCacheHit(ai, factoryId, response);
            return;
        }
        if (response != null && Boolean.TRUE.equals(response.getCacheHit())) {
            try {
                var all = llmCostScope.allProtected(factoryId);
                if (!all.isEmpty()) {
                    com.cretas.aims.entity.ProductionBatch batch = processingService.getBatchById(factoryId, batchId);
                    ai.involvesProtected(all.coversBatch(batch.getProductTypeId(), batch.getProductionPlanId()));
                }
            } catch (RuntimeException e) {
                ai.involvementUnknown();
            }
        }
    }

    /** 入口结果里能看出的审计信息: 因工艺保密整次未发给 AI。 */
    private static void auditWithheld(com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai, MobileDTO.AICostAnalysisResponse response) {
        if (response == null || response.getErrorMessage() == null) return;
        String error = response.getErrorMessage();
        if (error.equals(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.WITHHELD_REASON)
                || error.contains("都是工艺保密产品")) {
            ai.withheld();
        }
    }

    /** 全厂范围的缓存命中: 条目当初用的数据这里看不到, 有保密产品的工厂按牵涉记 (审计宁可多记)。 */
    private void auditCacheHit(com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai, String factoryId, MobileDTO.AICostAnalysisResponse response) {
        if (response == null || !Boolean.TRUE.equals(response.getCacheHit())) return;
        try {
            ai.involvesProtected(llmCostScope.factoryHasProtected(factoryId));
        } catch (RuntimeException e) {
            ai.involvementUnknown();
        }
    }

    private MobileDTO.AICostAnalysisResponse analyzeCostUnaudited(String factoryId, Long userId,
                                                                  MobileDTO.AICostAnalysisRequest request,
                                                                  HttpServletRequest httpRequest, List<Long> creators) {
        long startTime = System.currentTimeMillis();
        checkCostBatch(factoryId, request.getBatchId(), creators);
        CostDecision decision = determineQuestionType(factoryId, request, httpRequest);
        var clarification = decision.clarification();
        if (clarification != null) {
            logAuditRecord(factoryId, userId, request, clarification.status(), true, 0,
                    System.currentTimeMillis() - startTime, false, httpRequest);
            return MobileDTO.AICostAnalysisResponse.builder()
                    .success(true).status(clarification.status()).message(clarification.message())
                    .suggestedActions(clarification.actions()).build();
        }
        String questionType = decision.type();
        if (creators != null && "historical".equals(questionType)) {
            throw new BusinessException(403, "旧历史成本报告需要全工厂数据范围，请使用区间成本分析");
        }
        boolean cacheHit = false;
        boolean success = false;
        String errorMessage = null;
        AIAnalysisResult cachedResult = null;

        try {
            // 工艺保密视角: 本次调用只判定一次, 读缓存 / 写缓存 / 给结果打戳都用它
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView secretView = llmCostScope.readerView(factoryId);
            // 0. 工艺保密: 当前账号无权查看的保密产品批次, 成本不发给 AI (追问同样), 也不回放缓存; 判定在读缓存之前
            //    (负责人 / 有效授权照常分析)
            if (!"historical".equals(questionType) && request.getBatchId() != null
                    && !llmCostScope.forCurrentCaller(factoryId).isEmpty()) {
                com.cretas.aims.entity.ProductionBatch batch = processingService.getBatchById(factoryId, request.getBatchId());
                if (llmCostScope.isProtectedBatch(factoryId, batch.getProductTypeId(), batch.getProductionPlanId())) {
                    return MobileDTO.AICostAnalysisResponse.builder()
                            .success(false)
                            .errorMessage(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.WITHHELD_REASON)
                            .build();
                }
            }

            // 1. 检查缓存（default和followup类型）
            if (creators == null && ("default".equals(questionType) || "followup".equals(questionType))) {
                String batchKey = request.getBatchId();
                cachedResult = "default".equals(questionType)
                        ? cachedForCaller(factoryId, secretView, "batch:" + batchKey,
                                r -> "batch".equals(r.getReportType()) && batchKey != null && batchKey.equals(r.getBatchId()),
                                () -> Optional.ofNullable(checkCache(factoryId, batchKey, questionType, request.getQuestion())))
                            .orElse(null)
                        : checkCache(factoryId, batchKey, questionType, request.getQuestion());
                if (cachedResult != null) {
                    cacheHit = true;
                    success = true;
                    log.info("AI分析缓存命中: factoryId={}, batchId={}, type={}",
                            factoryId, request.getBatchId(), questionType);

                    // 记录审计日志（缓存命中不消耗配额）
                    logAuditRecord(factoryId, userId, request, questionType, true, null,
                                   System.currentTimeMillis() - startTime, cacheHit, httpRequest);

                    return buildResponseFromCache(cachedResult, factoryId);
                }
            }

            // 2. 配额检查（followup和historical消耗配额）
            if ("followup".equals(questionType) || "historical".equals(questionType)) {
                checkQuotaOrThrow(factoryId, questionType);
            }

            // 3. 调用AI服务生成分析
            String aiAnalysis;
            // Shared provider conversations may contain data from a previous, wider scope.
            String sessionId = creators == null ? request.getSession_id() : null;
            Integer messageCount = 0;

            // 思考模式参数（默认开启）
            Boolean enableThinking = request.getEnableThinking() != null ? request.getEnableThinking() : true;
            Integer thinkingBudget = request.getThinkingBudget() != null ? request.getThinkingBudget() : 50;

            if ("historical".equals(questionType)) {
                // 生成历史综合报告
                aiAnalysis = generateHistoricalReport(
                        factoryId, userId, request.getStartDate(), request.getEndDate());
            } else {
                // 获取成本数据并调用AI（传递思考模式参数）
                Map<String, Object> costData = processingService.getBatchCostAnalysis(factoryId, request.getBatchId());
                long aiServiceStart = System.currentTimeMillis();
                Map<String, Object> aiResult = generateCostAnalysis(
                        factoryId, userId, request.getBatchId(), costData,
                        sessionId, request.getQuestion(),
                        enableThinking, thinkingBudget, creators);
                com.cretas.aims.ai.audit.AiTurnLlmUsage.recordStage("aiServiceMs",
                        System.currentTimeMillis() - aiServiceStart);

                if (aiResult != null && Boolean.TRUE.equals(aiResult.get("success"))) {
                    aiAnalysis = (String) aiResult.get("aiAnalysis");
                    sessionId = (String) aiResult.get("sessionId");
                    messageCount = (Integer) aiResult.get("messageCount");
                    success = true;
                } else {
                    throw new RuntimeException("AI服务返回错误: " + aiResult.get("error"));
                }
            }

            // 4. 消耗配额
            if ("followup".equals(questionType) || "historical".equals(questionType)) {
                int quotaCost = getQuotaCostFromConfig(factoryId, questionType);
                consumeQuota(factoryId, quotaCost);
            }

            // The legacy report table describes whole-factory results only.
            AIAnalysisResult savedResult = AIAnalysisResult.builder().analysisText(aiAnalysis).build();
            if (creators == null) {
                savedResult = saveAnalysisResult(factoryId, request.getBatchId(), questionType, aiAnalysis, sessionId, request);
                if ("default".equals(questionType)) {
                    rememberForCaller(factoryId, secretView, "batch:" + request.getBatchId(), savedResult);
                }
                stampRow(factoryId, secretView, savedResult);
            }

            // 6. 记录审计日志
            int quotaCost = ("followup".equals(questionType) || "historical".equals(questionType))
                    ? getQuotaCostFromConfig(factoryId, questionType) : 0;
            logAuditRecord(factoryId, userId, request, questionType, true, quotaCost,
                           System.currentTimeMillis() - startTime, false, httpRequest);

            // 7. 构建响应
            return buildSuccessResponse(savedResult, factoryId, creators == null ? sessionId : null, messageCount,
                                        System.currentTimeMillis() - startTime);

        } catch (QuotaExceededException e) {
            errorMessage = e.getMessage();
            logAuditRecord(factoryId, userId, request, questionType, false, 0,
                           System.currentTimeMillis() - startTime, cacheHit, httpRequest);
            throw e;
        } catch (Exception e) {
            errorMessage = e.getMessage();
            log.error("AI分析失败: factoryId={}, batchId={}, error={}",
                     factoryId, request.getBatchId(), e.getMessage(), e);
            logAuditRecord(factoryId, userId, request, questionType, false, 0,
                           System.currentTimeMillis() - startTime, cacheHit, httpRequest);

            return MobileDTO.AICostAnalysisResponse.builder()
                    .success(false)
                    .errorMessage("AI分析失败: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 生成周报告（定时任务调用）
     */
    @Transactional
    public void generateWeeklyReport(String factoryId, LocalDate weekStart, LocalDate weekEnd) {
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = beginReportAudit(factoryId)) {
            generateWeeklyReportUnaudited(factoryId, weekStart, weekEnd);
        }
    }

    /**
     * 定时生成的日、周、月报告与手动生成的经营报告: 一次生成一条 AI 访问记录 (定时任务没有调用者, 记为 UNKNOWN)。
     * 报告正文里保密产品的批次由 {@code withoutProtectedBatches} 排除 —— 排除时会把这一条标为「牵涉」;
     * 经营报告 (工厂) 的提示词在 OperatingReportGenerator 里按调用者裁剪, 这里看不到逐行, 有保密产品的工厂按牵涉记。
     */
    private com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access beginReportAudit(String factoryId) {
        return beginReportAudit(factoryId, false);
    }

    /** {@code operatingReport}: 调用方已知走经营报告 (手动生成) —— 不再问 isFactory, 直接按经营报告口径判牵涉。 */
    private com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access beginReportAudit(String factoryId, boolean operatingReport) {
        com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.beginOrNoop(aiAccessAudit, factoryId, com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Entry.REPORT_GENERATION);
        try {
            if (operatingReport || (operatingReports != null && operatingReports.isFactory(factoryId))) {
                ai.involvesProtected(llmCostScope.factoryHasProtected(factoryId));
            }
        } catch (RuntimeException e) {
            ai.involvementUnknown();
        }
        return ai;
    }

    private void generateWeeklyReportUnaudited(String factoryId, LocalDate weekStart, LocalDate weekEnd) {
        if (operatingReports.isFactory(factoryId)) {
            operatingReports.scheduled(factoryId, "weekly", weekStart, weekEnd);
            return;
        }
        try {
            log.info("开始生成周报告: factoryId={}, week={} to {}",
                    factoryId, weekStart, weekEnd);

            // 1. 获取本周所有批次的成本数据
            List<Map<String, Object>> weeklyBatches = processingService.getWeeklyBatchesCost(
                    factoryId,
                    weekStart.atStartOfDay(),
                    weekEnd.atTime(23, 59, 59));

            // 2. 调用AI生成周报告
            String weeklyAnalysis = callAIForWeeklyReport(factoryId, weeklyBatches, weekStart, weekEnd);

            // 3. 保存周报告（30���有效期）
            AIAnalysisResult weeklyReport = AIAnalysisResult.builder()
                    .factoryId(factoryId)
                    .reportType("weekly")
                    .analysisText(weeklyAnalysis)
                    .outputLocale(RequestLocaleContext.currentLanguage())
                    .periodStart(weekStart.atStartOfDay())
                    .periodEnd(weekEnd.atTime(23, 59, 59))
                    .expiresAt(LocalDateTime.now().plusDays(30))
                    .isAutoGenerated(true)
                    .build();
            stampRow(factoryId, llmCostScope.readerView(factoryId), analysisResultRepository.save(weeklyReport));

            log.info("周报告生成成功: factoryId={}, reportId={}", factoryId, weeklyReport.getId());

        } catch (Exception e) {
            log.error("周报告生成失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
        }
    }

    /**
     * 生成月报告（定时任务调用）
     */
    @Transactional
    public void generateMonthlyReport(String factoryId, LocalDate monthStart, LocalDate monthEnd) {
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = beginReportAudit(factoryId)) {
            generateMonthlyReportUnaudited(factoryId, monthStart, monthEnd);
        }
    }

    private void generateMonthlyReportUnaudited(String factoryId, LocalDate monthStart, LocalDate monthEnd) {
        if (operatingReports.isFactory(factoryId)) {
            operatingReports.scheduled(factoryId, "monthly", monthStart, monthEnd);
            return;
        }
        try {
            log.info("开始生成月报告: factoryId={}, month={} to {}",
                    factoryId, monthStart, monthEnd);

            // 1. 获取本月所有批次的成本数据
            List<Map<String, Object>> monthlyBatches = processingService.getWeeklyBatchesCost(
                    factoryId,
                    monthStart.atStartOfDay(),
                    monthEnd.atTime(23, 59, 59));

            // 2. 调用AI生成月报告
            String monthlyAnalysis = callAIForMonthlyReport(factoryId, monthlyBatches, monthStart, monthEnd);

            // 3. 保存月报告（90天有效期）
            AIAnalysisResult monthlyReport = AIAnalysisResult.builder()
                    .factoryId(factoryId)
                    .reportType("monthly")
                    .analysisText(monthlyAnalysis)
                    .outputLocale(RequestLocaleContext.currentLanguage())
                    .periodStart(monthStart.atStartOfDay())
                    .periodEnd(monthEnd.atTime(23, 59, 59))
                    .expiresAt(LocalDateTime.now().plusDays(90))
                    .isAutoGenerated(true)
                    .build();
            stampRow(factoryId, llmCostScope.readerView(factoryId), analysisResultRepository.save(monthlyReport));

            log.info("月报告生成成功: factoryId={}, reportId={}", factoryId, monthlyReport.getId());

        } catch (Exception e) {
            log.error("月报告生成失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
        }
    }

    /**
     * 生成日报告（定时任务调用）
     *
     * 聚焦当日生产运营数据，包括：
     * - 当日生产批次统计 (完成数、进行中、待处理)
     * - 当日质量检查结果 (合格率、不合格批次)
     * - 当日原料消耗和库存变动
     * - 当日设备运行状态和告警
     * - 当日出货统计
     *
     * @param factoryId 工厂ID
     */
    @Transactional
    public void generateDailyReport(String factoryId) {
        LocalDate today = LocalDate.now();
        generateDailyReport(factoryId, today);
    }

    /**
     * 生成指定日期的日报告
     *
     * @param factoryId 工厂ID
     * @param reportDate 报告日期
     */
    @Transactional
    public void generateDailyReport(String factoryId, LocalDate reportDate) {
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = beginReportAudit(factoryId)) {
            generateDailyReportUnaudited(factoryId, reportDate);
        }
    }

    @Transactional
    public void retryBusyDailyReport(String factoryId, LocalDate day) {
        if (!operatingReports.isFactory(factoryId)) return;
        var target = operatingReports.busyDailyId(factoryId, day);
        if (target.isEmpty()) return;
        try (var ai = beginReportAudit(factoryId, true)) {
            operatingReports.retryBusyDaily(factoryId, day, target.get());
        }
    }

    private void generateDailyReportUnaudited(String factoryId, LocalDate reportDate) {
        if (operatingReports.isFactory(factoryId)) {
            operatingReports.scheduled(factoryId, "daily", reportDate, reportDate);
            return;
        }
        try {
            LocalDateTime dayStart = reportDate.atStartOfDay();
            LocalDateTime dayEnd = reportDate.atTime(23, 59, 59);

            log.info("开始生成日报告: factoryId={}, date={}",
                    factoryId, reportDate);

            // 1. 获取当日所有批次的数据
            List<Map<String, Object>> dailyBatches = processingService.getWeeklyBatchesCost(
                    factoryId,
                    dayStart,
                    dayEnd);

            // 2. 获取可配置的提示词模板
            AIReportPromptConfig config = promptConfigRepository
                    .findFirstByFactoryIdIsNullAndReportTypeAndIsActiveTrueOrderByPriorityDesc("daily")
                    .orElse(null);

            // 如果有工厂级别配置，优先使用
            AIReportPromptConfig factoryConfig = promptConfigRepository
                    .findFirstByFactoryIdAndReportTypeAndIsActiveTrueOrderByPriorityDesc(factoryId, "daily")
                    .orElse(null);
            if (factoryConfig != null) {
                config = factoryConfig;
            }

            String promptTemplate = config != null ? config.getPromptTemplate() : getDefaultDailyPrompt();

            // 3. 调用AI生成日报告
            String dailyAnalysis = callAIForDailyReport(factoryId, dailyBatches, reportDate, promptTemplate);

            // 4. 保存日报告（2天有效期，便于查看昨日报告）
            AIAnalysisResult dailyReport = AIAnalysisResult.builder()
                    .factoryId(factoryId)
                    .reportType("daily")
                    .analysisText(dailyAnalysis)
                    .outputLocale(RequestLocaleContext.currentLanguage())
                    .periodStart(dayStart)
                    .periodEnd(dayEnd)
                    .dimension("daily")
                    .expiresAt(LocalDateTime.now().plusDays(2))
                    .isAutoGenerated(true)
                    .build();
            stampRow(factoryId, llmCostScope.readerView(factoryId), analysisResultRepository.save(dailyReport));

            log.info("日报告生成成功: factoryId={}, reportId={}, date={}",
                    factoryId, dailyReport.getId(), reportDate);

        } catch (Exception e) {
            log.error("日报告生成失败: factoryId={}, date={}, error={}",
                    factoryId, reportDate, e.getMessage(), e);
        }
    }

    /**
     * 获取默认的日报告提示词模板
     */
    private String getDefaultDailyPrompt() {
        return "请基于以上数据，生成一份简洁的日度运营报告，包括：\n" +
               "1. 今日生产概况（批次完成情况、产量）\n" +
               "2. 质量检查结果（合格率、异常批次）\n" +
               "3. 成本效率分析（单位成本、资源利用率）\n" +
               "4. 重点关注事项（需要立即处理的问题）\n" +
               "5. 明日生产建议";
    }

    /**
     * 调用AI生成日报告
     */
    @SuppressWarnings("unchecked")
    private String callAIForDailyReport(String factoryId, List<Map<String, Object>> batches,
                                        LocalDate reportDate, String promptTemplate) {
        try {
            // 0. 工艺保密: 保密产品的批次整行不发, 合计只在剩下的批次上累加
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, batches);
            batches = secretRows.allowed();

            // 1. 格式化日数据为AI Prompt
            String promptMessage = withSecretNote(secretRows, formatDailyReportPrompt(batches, reportDate, promptTemplate));

            // 2. 构建虚拟costData
            Map<String, Object> dailyData = new HashMap<>();
            dailyData.put("reportType", "daily");
            dailyData.put("batches", batches);
            dailyData.put("periodStart", reportDate.atStartOfDay());
            dailyData.put("periodEnd", reportDate.atTime(23, 59, 59));

            // 3. 调用AI分析
            Map<String, Object> aiResult = basicAIService.analyzeScheduledCostReport(factoryId, dailyData, promptMessage);

            // 4. 返回AI分析文本
            if (aiResult != null && Boolean.TRUE.equals(aiResult.get("success"))) {
                return (String) aiResult.get("aiAnalysis");
            } else {
                log.error("AI日报告生成失败: {}", aiResult);
                throw new RuntimeException("AI日报告生成失败");
            }
        } catch (Exception e) {
            log.error("调用AI生成日报告失败: {}", e.getMessage(), e);
            throw new RuntimeException("日报告生成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 格式化日报告Prompt
     */
    @SuppressWarnings("unchecked")
    private String formatDailyReportPrompt(List<Map<String, Object>> batches,
                                           LocalDate reportDate, String promptTemplate) {
        StringBuilder sb = new StringBuilder();
        sb.append("【今日成本分析报告】\n\n");
        sb.append("日期: ").append(reportDate).append("\n");
        sb.append("批次总数: ").append(batches.size()).append("\n\n");

        if (batches.isEmpty()) {
            sb.append("今日暂无生产数据\n");
            return sb.toString();
        }

        // 汇总统计
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal avgYieldRate = BigDecimal.ZERO;
        int completedCount = 0;
        int inProgressCount = 0;
        int pendingCount = 0;

        for (Map<String, Object> batch : batches) {
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");
            if (costSummary != null) {
                Object totalCostObj = costSummary.get("totalCost");
                if (totalCostObj != null) {
                    totalCost = totalCost.add((BigDecimal) totalCostObj);
                }
            }

            Object quantityObj = batch.get("actualQuantity");
            if (quantityObj != null) {
                totalQuantity = totalQuantity.add((BigDecimal) quantityObj);
            }

            Object yieldObj = batch.get("yieldRate");
            if (yieldObj != null) {
                avgYieldRate = avgYieldRate.add((BigDecimal) yieldObj);
            }

            // 统计批次状态
            Object statusObj = batch.get("status");
            if (statusObj != null) {
                String status = statusObj.toString().toLowerCase();
                if (status.contains("completed") || status.contains("完成")) {
                    completedCount++;
                } else if (status.contains("progress") || status.contains("进行中")) {
                    inProgressCount++;
                } else {
                    pendingCount++;
                }
            }
        }

        sb.append("【批次状态统计】\n");
        sb.append("已完成: ").append(completedCount).append(" 批次\n");
        sb.append("进行中: ").append(inProgressCount).append(" 批次\n");
        sb.append("待处理: ").append(pendingCount).append(" 批次\n\n");

        sb.append("【汇总数据】\n");
        sb.append("总成本: ").append(String.format("%.2f", totalCost)).append("\n");
        if (!batches.isEmpty()) {
            sb.append("平均批次成本: ").append(String.format("%.2f",
                    totalCost.divide(BigDecimal.valueOf(batches.size()), 2, RoundingMode.HALF_UP))).append("\n");
        }
        sb.append("总产量: ").append(String.format("%.2f", totalQuantity)).append(" kg\n");
        if (completedCount > 0) {
            sb.append("平均良品率: ").append(String.format("%.2f",
                    avgYieldRate.divide(BigDecimal.valueOf(completedCount), 2, RoundingMode.HALF_UP)))
                    .append("%\n");
        }

        // 批次列表（显示前8个，日报告更紧凑）
        sb.append("\n【批次详情】\n");
        int displayCount = Math.min(batches.size(), 8);
        for (int i = 0; i < displayCount; i++) {
            Map<String, Object> batch = batches.get(i);
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");

            sb.append((i + 1)).append(". ")
              .append(batch.get("batchNumber")).append(" - ")
              .append(batch.get("productName")).append("\n")
              .append("   状态: ").append(batch.get("status"))
              .append(", 成本: ").append(costSummary != null ? costSummary.get("totalCost") : "N/A")
              .append(", 良品率: ").append(batch.get("yieldRate")).append("%\n");
        }

        if (batches.size() > 8) {
            sb.append("... 还有 ").append(batches.size() - 8).append(" 个批次\n");
        }

        // 使用配置的提示词模板
        sb.append("\n").append(promptTemplate);

        return sb.toString();
    }

    public boolean supportsOperatingReports(String factoryId) {
        return operatingReports.isFactory(factoryId);
    }

    public MobileDTO.AICostAnalysisResponse generateOperatingReport(String factoryId, com.cretas.aims.entity.User actor,
                                                                    AIRequestDTO.ReportGenerationRequest request) {
        // 手动生成经营报告 (POST /reports/generate, 工厂租户): 在请求线程上, 记录挂在请求上、带调用者
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = beginReportAudit(factoryId, true)) {
            return generateOperatingReportUnaudited(factoryId, actor, request);
        }
    }

    private MobileDTO.AICostAnalysisResponse generateOperatingReportUnaudited(String factoryId, com.cretas.aims.entity.User actor,
                                                                             AIRequestDTO.ReportGenerationRequest request) {
        LocalDate start = request.getStartDate();
        LocalDate end = request.getEndDate();
        if ("daily".equals(request.getReportType())) {
            if (start == null) start = LocalDate.now();
            if (end == null) end = start;
        }
        checkQuotaOrThrow(factoryId, "time_range");
        AIAnalysisResult record = operatingReports.manual(factoryId, actor, request.getReportType(), start, end);
        if (operatingCodec.decode(record.getAnalysisText()).orElseThrow().status()
                == com.cretas.aims.service.reports.OperatingReportSnapshot.Status.SUCCESS) {
            consumeQuota(factoryId, getQuotaCostFromConfig(factoryId, "time_range"));
        }
        return operatingProjection.detail(record, true);
    }

    /**
     * 获取工厂的AI报告列表
     */
    public MobileDTO.AIReportListResponse getReportList(String factoryId,
                                                        MobileDTO.AIReportListRequest request) {
        return getReportList(factoryId, request, false);
    }

    public MobileDTO.AIReportListResponse getReportList(String factoryId,
                                                        MobileDTO.AIReportListRequest request, boolean canViewPrices) {
        boolean legacyContract = operatingReports.usesLegacyReportContract(factoryId);
        List<AIAnalysisResult> reports;

        if (request.getReportType() != null) {
            // 按类型查询
            reports = analysisResultRepository
                    .findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(factoryId, LocalDateTime.now())
                    .stream()
                    .filter(r -> request.getReportType().equals(r.getReportType()))
                    .collect(Collectors.toList());
        } else {
            // 查询所有有效报告
            reports = analysisResultRepository
                    .findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(factoryId, LocalDateTime.now());
        }

        // 工艺保密: 读者视角判定一次; 读者看不了的 AI 分析条目给「已保密」占位, 不回落到原文
        com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView reader = llmCostScope.readerView(factoryId);
        boolean fullCostScope = BusinessRowScope.creators(businessRowScope, factoryId) == null;
        // 转换为摘要格式
        List<MobileDTO.AIReportSummary> summaries = reports.stream()
                .filter(r -> fullCostScope || isScheduledReport(r) || operatingCodec.decode(r.getAnalysisText()).isPresent())
                .filter(r -> legacyContract || request.getStartDate() == null || (r.getPeriodStart() != null && !r.getPeriodStart().isBefore(request.getStartDate())))
                .filter(r -> legacyContract || request.getEndDate() == null || (r.getPeriodEnd() != null && !r.getPeriodEnd().isAfter(request.getEndDate())))
                .map(r -> !readableBy(reader, r) ? withheldSummary(r)
                        : canUseLegacyReportBody(r, legacyContract, canViewPrices) ? toReportSummary(r)
                        : operatingProjection.summary(r, canViewPrices))
                .collect(Collectors.toList());

        return MobileDTO.AIReportListResponse.builder()
                .reports(summaries)
                .total(summaries.size())
                .build();
    }

    /**
     * 获取工厂配额信息
     */
    public MobileDTO.AIQuotaInfo getQuotaInfo(String factoryId) {
        LocalDate weekStart = getWeekStart(LocalDate.now());
        Optional<AIQuotaUsage> quotaOpt = quotaUsageRepository.findByFactoryIdAndWeekStart(factoryId, weekStart);

        AIQuotaUsage quota = quotaOpt.orElseGet(() -> createNewQuota(factoryId, weekStart));

        LocalDate nextMonday = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.MONDAY));

        return MobileDTO.AIQuotaInfo.builder()
                .total(quota.getQuotaLimit())
                .used(quota.getUsedCount())
                .remaining(quota.getRemainingQuota())
                .usageRate(quota.getUsageRate())
                .resetDate(nextMonday.atStartOfDay())
                .exceeded(quota.isExceeded())
                .build();
    }

    /**
     * 获取AI报告详情
     *
     * @param factoryId 工厂ID
     * @param reportId 报告ID
     * @return AI报告详情
     */
    public MobileDTO.AICostAnalysisResponse getReportDetail(String factoryId, Long reportId) {
        return getReportDetail(factoryId, reportId, false);
    }

    public MobileDTO.AICostAnalysisResponse getReportDetail(String factoryId, Long reportId, boolean canViewPrices) {
        // 1. 查询报告
        AIAnalysisResult report = analysisResultRepository.findById(reportId)
                .orElseThrow(() -> new RuntimeException("报告不存在: reportId=" + reportId));

        // 2. 权限验证
        if (!report.getFactoryId().equals(factoryId)) {
            throw new RuntimeException("无权访问此报告: factoryId=" + factoryId + ", reportFactoryId=" + report.getFactoryId());
        }

        if (!isScheduledReport(report) && BusinessRowScope.creators(businessRowScope, factoryId) != null
                && operatingCodec.decode(report.getAnalysisText()).isEmpty()) {
            throw new BusinessException(403, "旧成本分析报告需要全工厂数据范围");
        }

        // 3. 检查是否过期
        if (report.getExpiresAt().isBefore(LocalDateTime.now())) {
            log.warn("尝试访问已过期报告: reportId={}, expiresAt={}", reportId, report.getExpiresAt());
            throw new RuntimeException("报告已过期: expiresAt=" + report.getExpiresAt());
        }

        log.info("获取AI报告详情成功: factoryId={}, reportId={}, reportType={}",
                factoryId, reportId, report.getReportType());

        // 4. 工艺保密: 读者看不了这条 AI 分析 → 「已保密」占位, 不回落到原文
        if (!readableBy(llmCostScope.readerView(factoryId), report)) {
            return MobileDTO.AICostAnalysisResponse.builder().reportId(report.getId()).success(true)
                    .analysis(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.READ_WITHHELD).cacheHit(true).processingTimeMs(0L)
                    .generatedAt(report.getCreatedAt()).expiresAt(report.getExpiresAt()).build();
        }
        // 5. 构建响应
        return canUseLegacyReportBody(report, operatingReports.usesLegacyReportContract(factoryId), canViewPrices)
                ? buildLegacyReportResponse(report, factoryId) : operatingProjection.detail(report, canViewPrices);
    }

    /**
     * AI时间范围成本分析
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @param startDate 开始日期
     * @param endDate 结束日期
     * @param dimension 分析维度（overall/daily/weekly）
     * @param question 用户问题（可选）
     * @param httpRequest HTTP请求
     * @return AI分析结果
     */
    @Transactional
    public MobileDTO.AICostAnalysisResponse analyzeTimeRangeCost(
            String factoryId, Long userId,
            LocalDateTime startDate, LocalDateTime endDate,
            String dimension, String question,
            HttpServletRequest httpRequest) {
        return analyzeTimeRangeCostWithScope(factoryId, userId, startDate, endDate, dimension, question,
                httpRequest, costCreators(factoryId, httpRequest));
    }

    @Transactional
    public MobileDTO.AICostAnalysisResponse analyzeTimeRangeCostForTool(
            String factoryId, AuthenticatedActor subject, LocalDateTime startDate, LocalDateTime endDate,
            String dimension, String question) {
        List<Long> creators = businessRowScope.creatorIdsForSubject(factoryId, subject);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(subject)) {
            return analyzeTimeRangeCostWithScope(factoryId, subject.id(), startDate, endDate, dimension, question, null, creators);
        }
    }

    private MobileDTO.AICostAnalysisResponse analyzeTimeRangeCostWithScope(
            String factoryId, Long userId, LocalDateTime startDate, LocalDateTime endDate,
            String dimension, String question, HttpServletRequest httpRequest, List<Long> creators) {
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.beginOrNoop(aiAccessAudit, factoryId, com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Entry.ENTERPRISE_ANALYSIS)) {
            MobileDTO.AICostAnalysisResponse response = analyzeTimeRangeCostUnaudited(factoryId, userId, startDate, endDate,
                    dimension, question, httpRequest, creators);
            auditWithheld(ai, response);
            auditCacheHit(ai, factoryId, response);
            return response;
        }
    }

    private MobileDTO.AICostAnalysisResponse analyzeTimeRangeCostUnaudited(
            String factoryId, Long userId,
            LocalDateTime startDate, LocalDateTime endDate,
            String dimension, String question,
            HttpServletRequest httpRequest, List<Long> creators) {

        long startTime = System.currentTimeMillis();

        try {
            log.info("开始时间范围成本分析: factoryId={}, userId={}, 时间段={} to {}, 维度={}",
                    factoryId, userId, startDate.toLocalDate(), endDate.toLocalDate(), dimension);

            // 1. 检查缓存（基于时间范围和维度，仅在无question时）
            String actualDimension = dimension != null ? dimension : "overall";
            String timeRangeKey = "time_range:" + startDate + ":" + endDate + ":" + actualDimension;
            String language = RequestLocaleContext.currentLanguage();
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView secretView = llmCostScope.readerView(factoryId);
            java.util.function.Predicate<AIAnalysisResult> sameRange = r -> "time_range".equals(r.getReportType())
                    && language.equals(r.getOutputLocale())
                    && r.getPeriodStart() != null && r.getPeriodEnd() != null
                    && r.getPeriodStart().equals(startDate) && r.getPeriodEnd().equals(endDate)
                    && actualDimension.equals(r.getDimension() != null ? r.getDimension() : "overall");
            if (creators == null && (question == null || question.trim().isEmpty())) {
                Optional<AIAnalysisResult> cachedResult = cachedForCaller(factoryId, secretView, timeRangeKey, sameRange,
                        () -> analysisResultRepository
                                .findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(factoryId, LocalDateTime.now())
                                .stream().filter(sameRange).findFirst());

                if (cachedResult.isPresent()) {
                    log.info("时间范围分析缓存命中: factoryId={}, startDate={}, endDate={}, dimension={}",
                            factoryId, startDate, endDate, actualDimension);

                    // 记录审计日志（缓存命中不消耗配额）
                    logAuditRecord(factoryId, userId, null, "time_range", true, 0,
                            System.currentTimeMillis() - startTime, true, httpRequest);

                    return buildResponseFromCache(cachedResult.get(), factoryId);
                }
            }

            // 2. 配额检查（时间范围分析消耗2次配额）
            checkQuotaOrThrow(factoryId, "time_range");

            // 3. 获取时间范围内的批次成本数据
            List<Map<String, Object>> batchesData = timeRangeCostRows(factoryId, startDate, endDate, creators);

            if (batchesData.isEmpty()) {
                // 无数据时返回友好提示，而不是抛出异常
                log.info("时间范围内无批次数据，返回友好提示: factoryId={}, startDate={}, endDate={}",
                        factoryId, startDate, endDate);

                String noDataMessage = creators != null ? "当前账号的数据范围内没有可分析的批次成本记录。" : String.format(
                    "在 %s 至 %s 期间，系统未检索到任何生产批次记录。\n\n" +
                    "**可能的原因：**\n" +
                    "- 该时间段内工厂没有进行生产活动\n" +
                    "- 生产数据尚未录入系统\n\n" +
                    "**建议：**\n" +
                    "- 尝试选择其他时间范围进行查询\n" +
                    "- 确认生产记录是否已完整录入",
                    startDate.toLocalDate(), endDate.toLocalDate());

                return MobileDTO.AICostAnalysisResponse.builder()
                    .success(true)
                    .analysis(noDataMessage)
                    .sessionId(java.util.UUID.randomUUID().toString())
                    .processingTimeMs(System.currentTimeMillis() - startTime)
                    .cacheHit(false)
                    .quotaConsumed(0)
                    .build();
            }

            // 3.5 工艺保密: 保密产品的批次整行不发, 合计只在剩下的批次上累加
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, batchesData);
            batchesData = secretRows.allowed();
            if (batchesData.isEmpty()) {
                return MobileDTO.AICostAnalysisResponse.builder()
                        .success(false)
                        .errorMessage("该时间段内的批次都是工艺保密产品，成本数据不提供给 AI 分析")
                        .build();
            }

            // 4. 格式化为AI Prompt
            String promptMessage = withSecretNote(secretRows,
                    formatTimeRangePrompt(batchesData, startDate, endDate, dimension, question));

            // 5. 调用AI分析
            Map<String, Object> costData = new java.util.HashMap<>();
            costData.put("timeRangeBatches", batchesData);
            costData.put("startDate", startDate);
            costData.put("endDate", endDate);
            costData.put("dimension", dimension);

            Map<String, Object> aiResult = generateCostAnalysis(
                    factoryId, userId, null, costData, null, promptMessage, true, 50, creators);

            if (aiResult == null || !Boolean.TRUE.equals(aiResult.get("success"))) {
                throw new RuntimeException("AI服务返回错误: " + (aiResult != null ? aiResult.get("error") : "unknown"));
            }

            String aiAnalysis = (String) aiResult.get("aiAnalysis");
            String sessionId = (String) aiResult.get("sessionId");

            // 6. 消耗配额（从配置读取）
            int quotaCost = getQuotaCostFromConfig(factoryId, "time_range");
            consumeQuota(factoryId, quotaCost);

            // 7. 保存结果到缓存（7天有效期，包含维度信息）
            AIAnalysisResult result = AIAnalysisResult.builder()
                    .factoryId(factoryId)
                    .reportType("time_range")
                    .analysisText(aiAnalysis)
                    .sessionId(sessionId)
                    .periodStart(startDate)
                    .periodEnd(endDate)
                    .dimension(actualDimension)
                    .outputLocale(language)
                    .expiresAt(LocalDateTime.now().plusDays(7))
                    .isAutoGenerated(false)
                    .build();
            if (creators == null) {
                AIAnalysisResult savedTimeRange = analysisResultRepository.save(result);
                rememberForCaller(factoryId, secretView, timeRangeKey, savedTimeRange);
                stampRow(factoryId, secretView, savedTimeRange);
            }

            // 8. 记录审计日志
            logAuditRecord(factoryId, userId, null, "time_range", true, quotaCost,
                    System.currentTimeMillis() - startTime, false, httpRequest);

            log.info("时间范围成本分析完成: factoryId={}, reportId={}, 批次数={}",
                    factoryId, result.getId(), batchesData.size());

            // 9. 构建响应
            return buildSuccessResponse(result, factoryId, creators == null ? sessionId : null, null,
                    System.currentTimeMillis() - startTime);

        } catch (QuotaExceededException e) {
            log.error("时间范围成本分析配额不足: factoryId={}, error={}", factoryId, e.getMessage());
            logAuditRecord(factoryId, userId, null, "time_range", false, 0,
                    System.currentTimeMillis() - startTime, false, httpRequest);
            throw e;
        } catch (Exception e) {
            log.error("时间范围成本分析失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
            logAuditRecord(factoryId, userId, null, "time_range", false, 0,
                    System.currentTimeMillis() - startTime, false, httpRequest);

            return MobileDTO.AICostAnalysisResponse.builder()
                    .success(false)
                    .errorMessage("时间范围成本分析失败: " + e.getMessage())
                    .build();
        }
    }

    static final String PLATFORM_NO_BATCHES_MESSAGE = "该时间段内没有批次数据，未发给 AI 分析";
    static final String PLATFORM_ALL_FAILED_MESSAGE = "该时间段内的批次成本数据都没有取到，未发给 AI 分析";
    static final String PLATFORM_ALL_CUSTOMER_HELD_MESSAGE = "该时间段内的批次都是客户侧保管产品，核心工艺不在云端，无法读取，未发给 AI 分析";

    /**
     * 平台专用入口的时间范围成本分析 (Steve 2026-11-04)。唯一调用方是
     * {@code PlatformFactoryAiAnalysisService}: 谁能用、留痕都在那里判, 这里只取数和分析。
     * 调用时它已经打开 {@code ProcessSecretPlatformAiScope}: 保密产品照常进数据, 只有客户侧保管 (B 档) 读不到。
     *
     * <p>⛔ 不要改走 {@link #analyzeTimeRangeCost}: 那条路扣工厂的配额, 并写一条 7 天的共享结果, 工厂用户能读到
     * 平台问出来的回答。这里不碰配额、不读不写 {@link AIAnalysisResult}。
     *
     * <p>不开事务: 这段里有一次模型调用, 不占着数据库连接等模型。
     *
     * @throws BusinessException 没有批次 / 全部批次读不到 / 脱敏拒绝 / 模型不可用: 消息原样给调用者, 没有替代结果
     */
    public MobileDTO.AICostAnalysisResponse analyzeTimeRangeForPlatform(
            String factoryId, LocalDateTime startDate, LocalDateTime endDate, String dimension, String question) {
        long startTime = System.currentTimeMillis();

        ProcessingService.TimeRangeBatches found = processingService
                .getTimeRangeBatchesWithCounts(factoryId, startDate, endDate);
        List<Map<String, Object>> fetched = found.rows();
        if (fetched.isEmpty()) {
            if (found.failed() > 0) {
                throw new BusinessException(503, PLATFORM_ALL_FAILED_MESSAGE);
            }
            throw new BusinessException(404, PLATFORM_NO_BATCHES_MESSAGE);
        }

        // 作用域里只剩客户侧保管 (B 档) 读不到: 那些批次整行不发, 合计只在剩下的批次上累加, 响应里明说
        com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows =
                llmCostScope.withoutProtectedBatches(factoryId, fetched);
        List<Map<String, Object>> batches = secretRows.allowed();
        if (batches.isEmpty()) {
            throw new BusinessException(403, PLATFORM_ALL_CUSTOMER_HELD_MESSAGE);
        }

        // 取数这一步能说清的先写进提示词; 30 天统计里的情况要等汇合点拼完提示词才知道, 只进响应
        String dataNotice = platformDataNotice(found, secretRows);
        String body = formatTimeRangePrompt(batches, startDate, endDate, dimension, question);
        String prompt = dataNotice.isEmpty() ? body : dataNotice + "\n\n" + body;
        Map<String, Object> costData = new java.util.HashMap<>();
        costData.put("timeRangeBatches", batches);
        costData.put("startDate", startDate);
        costData.put("endDate", endDate);
        costData.put("dimension", dimension);

        Map<String, Object> aiResult = basicAIService.analyzeCostForPlatformEntry(factoryId, costData, prompt);
        if (aiResult == null || !Boolean.TRUE.equals(aiResult.get("success"))) {
            throw platformAnalysisFailure(aiResult);
        }
        if (!(aiResult.get("aiAnalysis") instanceof String analysis) || analysis.isBlank()) {
            throw new BusinessException(503, ErrorMessages.text("ai.failure.unavailable")).withCode("AI_UNAVAILABLE");
        }

        return MobileDTO.AICostAnalysisResponse.builder()
                .success(true)
                .analysis(analysis)
                .notice(platformNotice(dataNotice, aiResult))
                .sessionId((String) aiResult.get("sessionId"))
                .processingTimeMs(System.currentTimeMillis() - startTime)
                .cacheHit(false)
                .quotaConsumed(0)
                .build();
    }

    /** 时间段这一节的说明: 截断、取数失败、读不到的客户侧保管批次。都没有就是空串。 */
    private static String platformDataNotice(ProcessingService.TimeRangeBatches found,
                                             com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows rows) {
        List<String> parts = new java.util.ArrayList<>();
        if (found.overLimit() > 0) {
            parts.add("该时间段共 " + found.found() + " 个批次，超过上限，只取了其中 "
                    + (found.found() - found.overLimit()) + " 个");
        }
        if (found.failed() > 0) {
            parts.add("有 " + found.failed() + " 个批次取成本数据失败，未计入");
        }
        if (rows.anyExcluded()) {
            String which = rows.excludedProducts() > 0 ? rows.excludedProducts() + " 个客户侧保管产品" : "客户侧保管产品";
            parts.add("该时间段内 " + which + "的批次无法读取（核心工艺不在云端），这些批次和同计划的批次未计入");
        }
        return parts.isEmpty() ? "" : "说明：" + String.join("；", parts) + "。";
    }

    /** 响应里的说明 = 时间段这一节 + 30 天统计这一节 (那里还列产品名和产量, 只有成本标为保密)。 */
    private static String platformNotice(String dataNotice, Map<String, Object> aiResult) {
        int withheld = aiResult.get(AIAnalysisService.CONTEXT_WITHHELD_PRODUCTS) instanceof Integer count ? count : 0;
        if (withheld == 0) {
            return dataNotice.isEmpty() ? null : dataNotice;
        }
        // 这个数是成本被隐藏的产品行数, 不只是保密产品: 所以不说「N 个客户侧保管产品」, 把三种来源都写上
        String context = "说明：近 30 天生产统计里有 " + withheld + " 个产品的成本和工艺无法读取"
                + "（客户侧保管产品、与它们同计划的产品，或认不出的产品），未计入；这些产品的名称和产量仍在统计里。";
        return dataNotice.isEmpty() ? context : dataNotice + context;
    }

    /** 保密 / 脱敏不让发是「不给」(403), 其余是模型这边的问题 (503); 消息都是成本分析汇合点给的那一句。 */
    private static BusinessException platformAnalysisFailure(Map<String, Object> aiResult) {
        Object error = aiResult == null ? null : aiResult.get("error");
        String message = error instanceof String text && !text.isBlank() ? text : ErrorMessages.text("ai.failure.unavailable");
        boolean refused = aiResult != null && (Boolean.TRUE.equals(aiResult.get("processSecret"))
                || AIAnalysisService.EGRESS_REFUSED_MESSAGE.equals(message));
        BusinessException failure = new BusinessException(refused ? 403 : 503, message);
        return !refused && (aiResult == null || "AI_UNAVAILABLE".equals(aiResult.get("errorCode"))
                || message.equals(ErrorMessages.text("ai.failure.unavailable")))
                ? failure.withCode("AI_UNAVAILABLE") : failure;
    }

    /**
     * AI时间范围成本分析 - 流式响应版本 (SSE)
     *
     * 实时返回AI分析过程，包括思考过程和最终答案
     * 适用于需要实时展示分析进度的场景
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @param startDate 开始日期
     * @param endDate 结束日期
     * @param dimension 分析维度（overall/daily/weekly）
     * @param question 用户问题（可选）
     * @param enableThinking 是否启用 AI 思考过程（false 可显著加速响应，推荐默认关闭）
     * @param thinkingBudget 思考预算 Token 数（仅 enableThinking=true 时有效）
     * @param httpRequest HTTP请求
     * @return SseEmitter 流式响应发射器
     */
    public SseEmitter analyzeTimeRangeCostStream(
            String factoryId, Long userId,
            LocalDateTime startDate, LocalDateTime endDate,
            String dimension, String question,
            boolean enableThinking, int thinkingBudget,
            HttpServletRequest httpRequest) {
        List<Long> creators = costCreators(factoryId, httpRequest);

        // 创建 SSE Emitter，5分钟超时
        SseEmitter emitter = new SseEmitter(300_000L);
        long startTime = System.currentTimeMillis();
        String trustedUserRole = requestIdentity(httpRequest, "role");

        log.info("开始流式时间范围成本分析: factoryId={}, userId={}, 时间段={} to {}, 维度={}",
                factoryId, userId, startDate.toLocalDate(), endDate.toLocalDate(), dimension);

        // 异步处理，避免阻塞主线程
        // 工艺保密按调用者裁剪: 把请求线程上的调用者带进流式工作线程 (取不到 = 按无权处理)
        AuthenticatedActor streamCaller = (httpRequest == null ? AuthenticatedActor.fromCurrentExecution()
                : AuthenticatedActor.current(httpRequest)).orElseThrow();
        // AI-LLM-TOOLS-P01-1130 INT: logAuditRecord runs on this worker; carry the request's turn so it sees tools/model calls
        sseExecutor.execute(com.cretas.aims.ai.audit.AiTurnContext.propagate(RequestLocaleContext.capture(com.cretas.aims.client.AiLevelRequest.capture(
                levelPolicy != null && levelPolicy.bypassLegacyCache(factoryId), () -> {
          try (com.cretas.aims.security.AuthenticatedActor.ActorScope callerScope =
                       com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(streamCaller);
               // 流式在执行线程上跑, 不在请求里: 这一次流式分析结束时写一条 (调用者已带进来)
               com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.beginOrNoop(aiAccessAudit, factoryId, com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Entry.STREAM_ANALYSIS)) {
            try {
                // 1. 发送开始事件
                emitter.send(SseEmitter.event()
                        .name("start")
                        .data("{\"type\":\"start\",\"message\":\"开始AI分析...\"}"));

                // 2. 配额检查
                try {
                    checkQuotaOrThrow(factoryId, "time_range");
                } catch (QuotaExceededException e) {
                    emitter.send(SseEmitter.event()
                            .name("error")
                            .data("{\"type\":\"error\",\"message\":\"配额不足: " + e.getMessage() + "\"}"));
                    emitter.complete();
                    return;
                }

                // 3. 获取批次数据
                emitter.send(SseEmitter.event()
                        .name("progress")
                        .data("{\"type\":\"progress\",\"message\":\"正在获取生产数据...\"}"));

                List<Map<String, Object>> fetchedBatches = timeRangeCostRows(factoryId, startDate, endDate, creators);

                if (fetchedBatches.isEmpty()) {
                    // 无数据时返回友好提示，而不是错误
                    String noDataMessage = creators != null ? "当前账号的数据范围内没有可分析的批次成本记录。" : String.format(
                        "在 %s 至 %s 期间，系统未检索到任何生产批次记录。\n\n" +
                        "**可能的原因：**\n" +
                        "- 该时间段内工厂没有进行生产活动\n" +
                        "- 生产数据尚未录入系统\n\n" +
                        "**建议：**\n" +
                        "- 尝试选择其他时间范围进行查询\n" +
                        "- 确认生产记录是否已完整录入",
                        startDate.toLocalDate(), endDate.toLocalDate());

                    emitter.send(SseEmitter.event()
                            .name("content")
                            .data("{\"type\":\"content\",\"content\":\"" + noDataMessage.replace("\n", "\\n").replace("\"", "\\\"") + "\"}"));
                    emitter.send(SseEmitter.event()
                            .name("done")
                            .data("{\"type\":\"done\"}"));
                    emitter.complete();

                    log.info("时间范围内无数据，已返回友好提示: factoryId={}, startDate={}, endDate={}",
                            factoryId, startDate, endDate);
                    return;
                }

                // 工艺保密: 保密产品的批次整行不发 (提示词和随附的结构化数据都不带), 合计只在剩下的批次上累加
                com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, fetchedBatches);
                List<Map<String, Object>> batchesData = secretRows.allowed();
                try {
                    ai.involvesProtected(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.mentions(
                            llmCostScope.allProtected(factoryId), batchesData));
                } catch (RuntimeException e) {
                    ai.involvementUnknown();
                }
                if (batchesData.isEmpty()) {
                    ai.withheld();
                    emitter.send(SseEmitter.event().name("error").data(Map.of(
                            "type", "error", "message", "该时间段内的批次都是工艺保密产品，成本数据不提供给 AI 分析")));
                    emitter.complete();
                    return;
                }
                // 兜底 (流式不经过 AIAnalysisService.analyzeCost 的中央闸): 要发的数据里还夹着保密行就整次不发、不扣配额
                if (llmCostScope.containsProtected(factoryId, batchesData)) {
                    log.warn("[process-secret] 流式时间范围分析的数据里仍有保密产品, 不发给 AI: factoryId={}", factoryId);
                    ai.withheld();
                    emitter.send(SseEmitter.event().name("error").data(Map.of(
                            "type", "error", "message", com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.WITHHELD_REASON)));
                    emitter.complete();
                    return;
                }

                emitter.send(SseEmitter.event()
                        .name("progress")
                        .data("{\"type\":\"progress\",\"message\":\"获取到 " + batchesData.size() + " 个批次数据\"}"));

                // 4. 格式化 Prompt (使用精简版以减少Token，加速AI响应)
                String promptMessage = llmCostScope.harnessFor(factoryId) + withSecretNote(secretRows,
                        formatCompactTimeRangePrompt(batchesData, startDate, endDate, dimension, question));

                emitter.send(SseEmitter.event()
                        .name("progress")
                        .data("{\"type\":\"progress\",\"message\":\"正在进行AI分析，请稍候...\"}"));

                // 批次成本数据 (含供应商名 / 联系人) 与提示词共用一套代号再发; 脱敏不了就不发、不扣配额
                com.cretas.aims.service.consent.LlmEgressRedactor.Result redacted = llmEgressGuard.combined(
                        STREAM_EGRESS_SITE, factoryId, batchesData, Map.of(), List.of(promptMessage));
                if (redacted.refused()) {
                    emitter.send(SseEmitter.event().name("error").data(Map.of(
                            "type", "error", "message", "成本数据里有无法脱敏的内容, 未发给 AI")));
                    emitter.complete();
                    return;
                }
                List<Map<String, Object>> sentBatches = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                        redacted.payload(), new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() {});

                // 5. 调用固定、认证且有界的 Python general-analysis SSE 端点。
                PythonSmartBIClient.GeneralAnalysisCall streamRequest =
                        new PythonSmartBIClient.GeneralAnalysisCall(
                                redacted.text(0),
                                sentBatches,
                                "time_range_cost",
                                null,
                                enableThinking,
                                thinkingBudget,
                                false);
                // 正文分片先缓存、不转发: 数字出处闸要看完整正文才能判定, 而已经推给
                // 客户端的分片收不回来。代价是正文不再逐字出现 (进度事件照常推送)。
                StringBuilder bufferedAnswer = new StringBuilder();
                PythonSmartBIClient.GeneralAnalysisEventConsumer forward = event -> forwardGeneralAnalysisEvent(
                        event, emitter, bufferedAnswer, batchesData, promptMessage, redacted);
                if (creators == null) {
                    pythonSmartBIClient.streamGeneralAnalysis(factoryId,
                            userId != null ? userId.toString() : null, trustedUserRole, streamRequest, forward);
                } else {
                    pythonSmartBIClient.streamGeneralAnalysisForScopedRead(factoryId, streamRequest, forward);
                }

                // 6. 消耗配额
                int quotaCost = getQuotaCostFromConfig(factoryId, "time_range");
                consumeQuota(factoryId, quotaCost);

                // 7. 记录审计日志
                logAuditRecord(factoryId, userId, null, "time_range_stream", true, quotaCost,
                        System.currentTimeMillis() - startTime, false, httpRequest);

                log.info("流式时间范围成本分析完成: factoryId={}, 批次数={}, 耗时={}ms",
                        factoryId, batchesData.size(), System.currentTimeMillis() - startTime);

            } catch (Exception e) {
                log.error("流式分析失败: factoryId={}, code=PYTHON_STREAM_UNAVAILABLE", factoryId);
                try {
                    emitter.send(SseEmitter.event()
                            .name("error")
                            .data(Map.of(
                                    "type", "error",
                                    "errorCode", "AI_ANALYSIS_UNAVAILABLE",
                                    "message", ErrorMessages.text("ai.failure.analysis"))));
                    emitter.complete();
                } catch (Exception ex) {
                    emitter.completeWithError(ex);
                }
            }
          }
        }))));

        // 设置超时和完成回调
        emitter.onTimeout(() -> {
            log.warn("SSE 连接超时: factoryId={}", factoryId);
            emitter.complete();
        });

        emitter.onCompletion(() -> {
            log.info("SSE 连接完成: factoryId={}", factoryId);
        });

        emitter.onError((ex) -> {
            log.error("SSE 连接错误: factoryId={}, error={}", factoryId, ex.getMessage());
        });

        return emitter;
    }

    private void forwardGeneralAnalysisEvent(
            PythonSmartBIClient.GeneralAnalysisStreamEvent event,
            SseEmitter emitter,
            StringBuilder bufferedAnswer,
            Object costSource,
            String llmInput,
            com.cretas.aims.service.consent.LlmEgressRedactor.Result redacted) throws java.io.IOException {
        switch (event.event()) {
            case "ai_turn" -> emitter.send(SseEmitter.event().name("ai_turn").data(event.data()));
            case "status" -> emitter.send(SseEmitter.event()
                    .name("progress")
                    .data(Map.of(
                            "type", "progress",
                            "message", event.data().asText("正在分析..."))));
            case "chunk" -> bufferedAnswer.append(event.data().asText());
            case "charts" -> emitter.send(SseEmitter.event()
                    .name("progress")
                    .data(Map.of(
                            "type", "progress",
                            "message", "分析图表已生成")));
            case "done" -> {
                String answer = event.data().path("answer").asText();
                if (answer == null || answer.isBlank()) {
                    answer = bufferedAnswer.toString();
                }
                // 代号换回真名后再过数字出处闸 (闸的源是没脱敏的原数据)
                answer = redacted.restore(answer);
                String checked = numberProvenance.enforceTextWithUnits(
                        STREAM_PROVENANCE_SITE, answer, costSource, llmInput);
                emitter.send(SseEmitter.event()
                        .name("answer")
                        .data(Map.of(
                                "type", "answer",
                                "content", checked)));
                Map<String, Object> completion = new HashMap<>();
                completion.put("type", "complete");
                completion.put("analysis", checked);
                if (event.data().has("processingTimeMs")) {
                    completion.put("responseTimeMs", event.data().path("processingTimeMs").asLong());
                }
                emitter.send(SseEmitter.event().name("complete").data(completion));
                emitter.complete();
            }
            default -> throw new java.io.IOException("Unsupported general analysis stream event");
        }
    }

    private String requestIdentity(HttpServletRequest request, String attributeName) {
        if (request == null) {
            return null;
        }
        Object value = request.getAttribute(attributeName);
        return value != null ? value.toString() : null;
    }

    /**
     * 精简版时间范围Prompt - 用于SSE流式响应，减少Token提升AI响应速度
     * 相比完整版减少约50%的Token数量
     */
    private String formatCompactTimeRangePrompt(List<Map<String, Object>> batchesData,
                                                LocalDateTime startDate, LocalDateTime endDate,
                                                String dimension, String question) {
        StringBuilder sb = new StringBuilder();
        String actualDimension = dimension != null ? dimension : "overall";

        // 计算汇总数据
        java.math.BigDecimal totalCost = batchesData.stream()
                .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

        java.math.BigDecimal avgCost = batchesData.isEmpty() ? java.math.BigDecimal.ZERO :
                totalCost.divide(java.math.BigDecimal.valueOf(batchesData.size()), 2, java.math.RoundingMode.HALF_UP);

        // 单行紧凑格式头部
        sb.append("成本分析|").append(startDate.toLocalDate()).append("~").append(endDate.toLocalDate())
          .append("|批次:").append(batchesData.size())
          .append("|总成本:¥").append(String.format("%.0f", totalCost))
          .append("|均值:¥").append(String.format("%.0f", avgCost)).append("\n");

        // 根据维度添加精简的数据视图
        switch (actualDimension) {
            case "daily":
                appendCompactDailyView(sb, batchesData);
                break;
            case "weekly":
                appendCompactWeeklyView(sb, batchesData);
                break;
            default:
                appendCompactOverallView(sb, batchesData);
                break;
        }

        // 用户问题
        if (question != null && !question.trim().isEmpty()) {
            sb.append("问:").append(question).append("\n");
        }

        // 简短分析指导
        sb.append("请简洁分析成本状况并给出建议。");

        return sb.toString();
    }

    /**
     * 精简版综合视图 - 仅显示Top3批次
     */
    private void appendCompactOverallView(StringBuilder sb, List<Map<String, Object>> batchesData) {
        int displayCount = Math.min(batchesData.size(), 3);
        sb.append("Top").append(displayCount).append("批次:");
        for (int i = 0; i < displayCount; i++) {
            Map<String, Object> batch = batchesData.get(i);
            Map costSummary = (Map) batch.get("costSummary");
            sb.append(batch.get("batchNumber")).append("/¥").append(costSummary.get("totalCost"));
            if (i < displayCount - 1) sb.append(",");
        }
        sb.append("\n");
    }

    /**
     * 精简版日分析视图 - 单行显示每日汇总
     */
    private void appendCompactDailyView(StringBuilder sb, List<Map<String, Object>> batchesData) {
        Map<java.time.LocalDate, java.math.BigDecimal> dailyCosts = batchesData.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        b -> {
                            Object createdAt = b.get("createdAt");
                            if (createdAt instanceof LocalDateTime) return ((LocalDateTime) createdAt).toLocalDate();
                            if (createdAt instanceof java.time.LocalDate) return (java.time.LocalDate) createdAt;
                            return java.time.LocalDate.now();
                        },
                        java.util.stream.Collectors.reducing(
                                java.math.BigDecimal.ZERO,
                                b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"),
                                java.math.BigDecimal::add
                        )
                ));

        sb.append("日成本:");
        dailyCosts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .limit(7)
                .forEach(e -> sb.append(e.getKey().getDayOfMonth()).append("日/¥").append(String.format("%.0f", e.getValue())).append(","));
        sb.setLength(sb.length() - 1); // 移除最后逗号
        sb.append("\n");
    }

    /**
     * 精简版周分析视图 - 单行显示每周汇总
     */
    private void appendCompactWeeklyView(StringBuilder sb, List<Map<String, Object>> batchesData) {
        Map<Integer, java.math.BigDecimal> weeklyCosts = batchesData.stream()
                .collect(java.util.stream.Collectors.groupingBy(
                        b -> {
                            Object createdAt = b.get("createdAt");
                            java.time.LocalDate date;
                            if (createdAt instanceof LocalDateTime) date = ((LocalDateTime) createdAt).toLocalDate();
                            else if (createdAt instanceof java.time.LocalDate) date = (java.time.LocalDate) createdAt;
                            else date = java.time.LocalDate.now();
                            return date.get(java.time.temporal.WeekFields.ISO.weekOfYear());
                        },
                        java.util.stream.Collectors.reducing(
                                java.math.BigDecimal.ZERO,
                                b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"),
                                java.math.BigDecimal::add
                        )
                ));

        sb.append("周成本:");
        weeklyCosts.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> sb.append("W").append(e.getKey()).append("/¥").append(String.format("%.0f", e.getValue())).append(","));
        sb.setLength(sb.length() - 1);
        sb.append("\n");
    }

    /**
     * 格式化时间范围Prompt - 根据维度生成不同的分析视图
     */
    private String formatTimeRangePrompt(List<Map<String, Object>> batchesData,
                                        LocalDateTime startDate, LocalDateTime endDate,
                                        String dimension, String question) {
        StringBuilder sb = new StringBuilder();
        String actualDimension = dimension != null ? dimension : "overall";

        sb.append("【时间范围成本分析】\n\n");
        sb.append("时间范围: ").append(startDate.toLocalDate())
          .append(" 至 ").append(endDate.toLocalDate()).append("\n");
        sb.append("分析维度: ").append(getDimensionLabel(actualDimension)).append("\n");
        sb.append("批次数量: ").append(batchesData.size()).append("\n\n");

        // 根据维度生成不同的数据视图
        switch (actualDimension) {
            case "daily":
                appendDailyAnalysis(sb, batchesData);
                break;
            case "weekly":
                appendWeeklyAnalysis(sb, batchesData);
                break;
            case "overall":
            default:
                appendOverallAnalysis(sb, batchesData);
                break;
        }

        // 用户问题
        if (question != null && !question.trim().isEmpty()) {
            sb.append("\n【用户问题】\n").append(question).append("\n");
        }

        // 添加维度特定的分析指导
        sb.append("\n").append(getDimensionPrompt(actualDimension));

        return sb.toString();
    }

    /**
     * 获取维度的中文标签
     */
    private String getDimensionLabel(String dimension) {
        switch (dimension) {
            case "daily": return "按日分析";
            case "weekly": return "按周分析";
            default: return "综合分析";
        }
    }

    /**
     * 获取维度特定的分析指导Prompt
     */
    private String getDimensionPrompt(String dimension) {
        switch (dimension) {
            case "daily":
                return "请重点分析每日成本变化趋势，识别成本波动较大的日期和可能原因，提供日度成本优化建议。";
            case "weekly":
                return "请重点分析每周成本变化规律，对比不同周的成本效率和生产特征，提供周度成本管控建议。";
            default:
                return "请从整体角度分析成本结构，识别主要成本驱动因素，评估成本效率并提供综合优化建议。";
        }
    }

    /**
     * 综合分析视图 - 保持现有逻辑，展示汇总和批次详情
     */
    private void appendOverallAnalysis(StringBuilder sb, List<Map<String, Object>> batchesData) {
        // 汇总统计
        java.math.BigDecimal totalCost = batchesData.stream()
                .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

        sb.append("【汇总数据】\n");
        sb.append("总成本: ¥").append(String.format("%.2f", totalCost)).append("\n");
        if (!batchesData.isEmpty()) {
            sb.append("平均批次成本: ¥").append(String.format("%.2f",
                    totalCost.divide(java.math.BigDecimal.valueOf(batchesData.size()), 2, java.math.RoundingMode.HALF_UP))).append("\n\n");
        }

        // 批次列表（显示前10个）
        sb.append("【批次详情】\n");
        int displayCount = Math.min(batchesData.size(), 10);
        for (int i = 0; i < displayCount; i++) {
            Map<String, Object> batch = batchesData.get(i);
            Map batchInfo = (Map) batch.get("batchInfo");
            Map costSummary = (Map) batch.get("costSummary");

            sb.append((i + 1)).append(". ")
              .append(batch.get("batchNumber")).append(" - ")
              .append(batch.get("productName")).append("\n")
              .append("   状态: ").append(batch.get("status"))
              .append(", 成本: ¥").append(costSummary.get("totalCost"))
              .append(", 良品率: ").append(batchInfo.get("yieldRate")).append("%\n");
        }

        if (batchesData.size() > 10) {
            sb.append("... 还有 ").append(batchesData.size() - 10).append(" 个批次\n");
        }
    }

    /**
     * 按日分析视图 - 按日期分组聚合，展示每日成本趋势
     */
    private void appendDailyAnalysis(StringBuilder sb, List<Map<String, Object>> batchesData) {
        // 按日期分组
        Map<java.time.LocalDate, List<Map<String, Object>>> byDate = batchesData.stream()
                .collect(java.util.stream.Collectors.groupingBy(b -> {
                    Object createdAt = b.get("createdAt");
                    if (createdAt instanceof LocalDateTime) {
                        return ((LocalDateTime) createdAt).toLocalDate();
                    } else if (createdAt instanceof java.time.LocalDate) {
                        return (java.time.LocalDate) createdAt;
                    }
                    return java.time.LocalDate.now();
                }));

        sb.append("【每日成本统计】\n");
        sb.append("| 日期 | 批次数 | 总成本(元) | 平均成本(元) |\n");
        sb.append("|------|--------|------------|------------|\n");

        // 按日期排序
        byDate.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    java.time.LocalDate date = entry.getKey();
                    List<Map<String, Object>> dailyBatches = entry.getValue();

                    java.math.BigDecimal dailyTotal = dailyBatches.stream()
                            .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

                    java.math.BigDecimal avgCost = dailyBatches.isEmpty() ? java.math.BigDecimal.ZERO :
                            dailyTotal.divide(java.math.BigDecimal.valueOf(dailyBatches.size()), 2, java.math.RoundingMode.HALF_UP);

                    sb.append(String.format("| %s | %d | ¥%.2f | ¥%.2f |\n",
                            date, dailyBatches.size(), dailyTotal, avgCost));
                });

        // 显示日成本波动信息
        if (byDate.size() > 1) {
            sb.append("\n【日成本波动分析】\n");
            java.math.BigDecimal maxDailyCost = java.math.BigDecimal.ZERO;
            java.math.BigDecimal minDailyCost = null;
            java.time.LocalDate maxDate = null, minDate = null;

            for (Map.Entry<java.time.LocalDate, List<Map<String, Object>>> entry : byDate.entrySet()) {
                java.math.BigDecimal dailyTotal = entry.getValue().stream()
                        .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                        .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

                if (dailyTotal.compareTo(maxDailyCost) > 0) {
                    maxDailyCost = dailyTotal;
                    maxDate = entry.getKey();
                }
                if (minDailyCost == null || dailyTotal.compareTo(minDailyCost) < 0) {
                    minDailyCost = dailyTotal;
                    minDate = entry.getKey();
                }
            }

            sb.append("最高日成本: ").append(maxDate).append(" - ¥").append(String.format("%.2f", maxDailyCost)).append("\n");
            sb.append("最低日成本: ").append(minDate).append(" - ¥").append(String.format("%.2f", minDailyCost)).append("\n");
        }
    }

    /**
     * 按周分析视图 - 按周分组聚合，展示每周成本对比
     */
    private void appendWeeklyAnalysis(StringBuilder sb, List<Map<String, Object>> batchesData) {
        // 按周分组 (使用 ISO 周)
        java.time.temporal.WeekFields weekFields = java.time.temporal.WeekFields.ISO;

        Map<String, List<Map<String, Object>>> byWeek = batchesData.stream()
                .collect(java.util.stream.Collectors.groupingBy(b -> {
                    Object createdAt = b.get("createdAt");
                    java.time.LocalDate date;
                    if (createdAt instanceof LocalDateTime) {
                        date = ((LocalDateTime) createdAt).toLocalDate();
                    } else if (createdAt instanceof java.time.LocalDate) {
                        date = (java.time.LocalDate) createdAt;
                    } else {
                        date = java.time.LocalDate.now();
                    }
                    int year = date.getYear();
                    int week = date.get(weekFields.weekOfWeekBasedYear());
                    return String.format("%d-W%02d", year, week);
                }));

        sb.append("【每周成本统计】\n");
        sb.append("| 周次 | 批次数 | 总成本(元) | 平均成本(元) |\n");
        sb.append("|------|--------|------------|------------|\n");

        // 按周排序
        byWeek.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {
                    String weekLabel = entry.getKey();
                    List<Map<String, Object>> weeklyBatches = entry.getValue();

                    java.math.BigDecimal weeklyTotal = weeklyBatches.stream()
                            .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

                    java.math.BigDecimal avgCost = weeklyBatches.isEmpty() ? java.math.BigDecimal.ZERO :
                            weeklyTotal.divide(java.math.BigDecimal.valueOf(weeklyBatches.size()), 2, java.math.RoundingMode.HALF_UP);

                    sb.append(String.format("| %s | %d | ¥%.2f | ¥%.2f |\n",
                            weekLabel, weeklyBatches.size(), weeklyTotal, avgCost));
                });

        // 显示周成本对比信息
        if (byWeek.size() > 1) {
            sb.append("\n【周成本对比分析】\n");
            java.math.BigDecimal maxWeeklyCost = java.math.BigDecimal.ZERO;
            java.math.BigDecimal minWeeklyCost = null;
            String maxWeek = null, minWeek = null;

            for (Map.Entry<String, List<Map<String, Object>>> entry : byWeek.entrySet()) {
                java.math.BigDecimal weeklyTotal = entry.getValue().stream()
                        .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                        .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

                if (weeklyTotal.compareTo(maxWeeklyCost) > 0) {
                    maxWeeklyCost = weeklyTotal;
                    maxWeek = entry.getKey();
                }
                if (minWeeklyCost == null || weeklyTotal.compareTo(minWeeklyCost) < 0) {
                    minWeeklyCost = weeklyTotal;
                    minWeek = entry.getKey();
                }
            }

            sb.append("最高周成本: ").append(maxWeek).append(" - ¥").append(String.format("%.2f", maxWeeklyCost)).append("\n");
            sb.append("最低周成本: ").append(minWeek).append(" - ¥").append(String.format("%.2f", minWeeklyCost)).append("\n");

            // 计算周环比变化
            if (byWeek.size() >= 2) {
                List<String> weeks = byWeek.keySet().stream().sorted().collect(java.util.stream.Collectors.toList());
                if (weeks.size() >= 2) {
                    String lastWeek = weeks.get(weeks.size() - 1);
                    String prevWeek = weeks.get(weeks.size() - 2);

                    java.math.BigDecimal lastWeekCost = byWeek.get(lastWeek).stream()
                            .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
                    java.math.BigDecimal prevWeekCost = byWeek.get(prevWeek).stream()
                            .map(b -> (java.math.BigDecimal) ((Map) b.get("costSummary")).get("totalCost"))
                            .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);

                    if (prevWeekCost.compareTo(java.math.BigDecimal.ZERO) > 0) {
                        java.math.BigDecimal changePercent = lastWeekCost.subtract(prevWeekCost)
                                .divide(prevWeekCost, 4, java.math.RoundingMode.HALF_UP)
                                .multiply(java.math.BigDecimal.valueOf(100));
                        sb.append("周环比变化: ").append(String.format("%+.1f%%", changePercent)).append("\n");
                    }
                }
            }
        }
    }

    /**
     * 批次对比分析
     */
    @Transactional
    public MobileDTO.AICostAnalysisResponse compareBatchCosts(
            String factoryId, Long userId, List<String> batchIds,
            String question, HttpServletRequest httpRequest) {
        List<Long> creators = costCreators(factoryId, httpRequest);
        try (com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Access ai = com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.beginOrNoop(aiAccessAudit, factoryId, com.cretas.aims.service.processsecret.ProcessSecretAiAccessAudit.Entry.ENTERPRISE_ANALYSIS)) {
            MobileDTO.AICostAnalysisResponse response = compareBatchCostsUnaudited(factoryId, userId, batchIds, question, httpRequest, creators);
            auditWithheld(ai, response);
            auditCacheHit(ai, factoryId, response);
            return response;
        }
    }

    private MobileDTO.AICostAnalysisResponse compareBatchCostsUnaudited(
            String factoryId, Long userId, List<String> batchIds,
            String question, HttpServletRequest httpRequest, List<Long> creators) {

        long startTime = System.currentTimeMillis();

        try {
            log.info("开始批次对比分析: factoryId={}, userId={}, batchIds={}", factoryId, userId, batchIds);

            // 1. 参数校验
            if (batchIds == null || batchIds.size() < 2) {
                throw new IllegalArgumentException("至少需要2个批次进行对比分析");
            }
            if (batchIds.size() > 5) {
                throw new IllegalArgumentException("最多支持5个批次进行对比分析");
            }
            if (creators != null) {
                batchIds.forEach(batchId -> checkCostBatch(factoryId, batchId, creators));
            }

            // 2. 检查缓存（仅在无question时）
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.ReaderView secretView = llmCostScope.readerView(factoryId);
            if (creators == null && (question == null || question.trim().isEmpty())) {
                String cacheKey = String.join(",", batchIds);
                String language = RequestLocaleContext.currentLanguage();
                java.util.function.Predicate<AIAnalysisResult> sameBatches =
                        r -> "comparison".equals(r.getReportType()) && cacheKey.equals(r.getBatchId())
                                && language.equals(r.getOutputLocale());
                Optional<AIAnalysisResult> cachedResult = cachedForCaller(factoryId, secretView, "comparison:" + cacheKey, sameBatches,
                        () -> analysisResultRepository
                                .findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(factoryId, LocalDateTime.now())
                                .stream().filter(sameBatches).findFirst());

                if (cachedResult.isPresent()) {
                    log.info("命中缓存: 批次对比分析");
                    return buildResponseFromCache(cachedResult.get(), factoryId);
                }
            }

            // 3. 配额检查（对比分析消耗3次配额）
            checkQuotaOrThrow(factoryId, "comparison");

            // 4. 获取批次对比数据
            List<Map<String, Object>> fetchedBatches = processingService
                    .getComparativeBatchesCostAnalysis(factoryId, batchIds);

            // 4.5 工艺保密: 保密产品的批次不参与对比 (成本不发给 AI); 剩下不足 2 个就不对比
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, fetchedBatches);
            List<Map<String, Object>> batchesData = secretRows.allowed();
            if (batchesData.size() < 2) {
                return MobileDTO.AICostAnalysisResponse.builder()
                        .success(false)
                        .errorMessage("所选批次里有工艺保密产品，成本数据不提供给 AI；剩下的批次不足 2 个，无法对比")
                        .build();
            }

            // 5. 格式化为AI Prompt（表格格式）
            String promptMessage = withSecretNote(secretRows, formatComparisonPrompt(batchesData, question));

            // 6. 构造虚拟costData用于调用AI (使用第一个批次ID作为主体)
            Map<String, Object> virtualCostData = new java.util.HashMap<>();
            virtualCostData.put("comparisonData", batchesData);
            virtualCostData.put("type", "comparison");

            // 7. 调用AI分析
            Object firstBatchId = batchesData.get(0).get("batchId");
            Map<String, Object> aiResult = generateCostAnalysis(
                    factoryId, userId, firstBatchId != null ? firstBatchId.toString() : batchIds.get(0), virtualCostData,
                    null, promptMessage, true, 50, creators);

            String aiAnalysis = (String) aiResult.get("aiAnalysis");
            String sessionId = (String) aiResult.get("sessionId");
            Integer messageCount = (Integer) aiResult.getOrDefault("messageCount", 1);

            // 8. 消耗配额（从配置读取）
            int quotaCost = getQuotaCostFromConfig(factoryId, "comparison");
            consumeQuota(factoryId, quotaCost);

            // 9. 保存结果到缓存（7天有效期）
            String cacheKey = String.join(",", batchIds);
            AIAnalysisResult result = AIAnalysisResult.builder()
                    .factoryId(factoryId)
                    .batchId(cacheKey)  // 使用批次ID组合作为key
                    .outputLocale(RequestLocaleContext.currentLanguage())
                    .reportType("comparison")
                    .analysisText(aiAnalysis)
                    .sessionId(sessionId)
                    .expiresAt(LocalDateTime.now().plusDays(7))
                    .build();
            if (creators == null) {
                AIAnalysisResult savedComparison = analysisResultRepository.save(result);
                rememberForCaller(factoryId, secretView, "comparison:" + cacheKey, savedComparison);
                stampRow(factoryId, secretView, savedComparison);
            }

            // 10. 记录审计日志
            MobileDTO.AICostAnalysisRequest dummyRequest = new MobileDTO.AICostAnalysisRequest();
            dummyRequest.setBatchId(cacheKey);
            dummyRequest.setQuestion(question);
            logAuditRecord(factoryId, userId, dummyRequest, "comparison", true, quotaCost,
                          System.currentTimeMillis() - startTime, false, httpRequest);

            log.info("批次对比分析完成: reportId={}", result.getId());

            return MobileDTO.AICostAnalysisResponse.builder()
                    .success(true)
                    .reportId(result.getId())
                    .analysis(aiAnalysis)
                    .sessionId(creators == null ? sessionId : null)
                    .messageCount(messageCount)
                    .generatedAt(LocalDateTime.now())
                    .processingTimeMs(System.currentTimeMillis() - startTime)
                    .quotaConsumed(quotaCost)
                    .build();

        } catch (QuotaExceededException e) {
            log.warn("配额不足: factoryId={}, error={}", factoryId, e.getMessage());
            throw e;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.error("批次对比分析失败: factoryId={}, batchIds={}, error={}",
                    factoryId, batchIds, e.getMessage(), e);

            return MobileDTO.AICostAnalysisResponse.builder()
                    .success(false)
                    .errorMessage("批次对比分析失败: " + e.getMessage())
                    .build();
        }
    }

    /**
     * 格式化批次对比Prompt（表格格式）
     */
    private String formatComparisonPrompt(List<Map<String, Object>> batchesData, String question) {
        StringBuilder sb = new StringBuilder();

        sb.append("# 批次对比分析\n\n");
        sb.append("以下是").append(batchesData.size()).append("个批次的详细成本数据对比：\n\n");

        // 表头
        sb.append("| 指标 | ");
        for (int i = 0; i < batchesData.size(); i++) {
            Map<String, Object> batch = batchesData.get(i);
            sb.append(batch.get("batchNumber")).append(" | ");
        }
        sb.append("\n");

        // 分隔线
        sb.append("|------|");
        for (int i = 0; i < batchesData.size(); i++) {
            sb.append("------|");
        }
        sb.append("\n");

        // 数据行
        String[] metrics = {
            "产品名称:productName",
            "状态:status",
            "总成本:totalCost",
            "原材料成本:materialCost",
            "人工成本:laborCost",
            "设备成本:equipmentCost",
            "能源成本:energyCost",
            "包装成本:packagingCost",
            "单位成本:unitCost",
            "良品率:yieldRate",
            "生产效率:efficiency",
            "批次大小:batchSize"
        };

        for (String metric : metrics) {
            String[] parts = metric.split(":");
            String label = parts[0];
            String key = parts[1];

            sb.append("| ").append(label).append(" | ");
            for (Map<String, Object> batch : batchesData) {
                Object value = batch.get(key);
                sb.append(value != null ? value : "N/A").append(" | ");
            }
            sb.append("\n");
        }

        if (question != null && !question.trim().isEmpty()) {
            sb.append("\n用户问题：").append(question).append("\n");
        }

        sb.append("\n请基于以上数据，提供：\n");
        sb.append("1. 成本对比分析（哪个批次成本最优？原因是什么？）\n");
        sb.append("2. 效率对比分析（哪个批次效率最高？关键因素是什么？）\n");
        sb.append("3. 质量对比分析（良品率差异及改进建议）\n");
        sb.append("4. 综合优化建议（如何将低效批次改进到最优水平？）\n");

        return sb.toString();
    }

    // ========== 私有辅助方法 ==========

    /**
     * 判断问题类型
     *
     * 增强版：使用AI意图识别服务进行智能路由
     * 1. 优先使用显式指定的reportType
     * 2. 使用统一意图服务匹配
     * 3. 验证当前工厂的意图权限
     * 4. 根据敏感度决定是否需要审批
     *
     * @param factoryId 工厂ID (用于多租户隔离)
     * @param request 请求参数
     * @param httpRequest HTTP请求 (用于提取用户角色)
     * @return Analysis type or a terminal clarification.
     */
    private CostDecision determineQuestionType(String factoryId, MobileDTO.AICostAnalysisRequest request,
                                         HttpServletRequest httpRequest) {
        String explicit = request.getReportType();
        if (explicit != null && !explicit.isEmpty()) {
            return switch (explicit) {
                case "batch", "default", "followup", "historical" -> CostDecision.analyze(explicit);
                default -> authorizeCostIntent(factoryId, explicit, requireCostActor(httpRequest), true);
            };
        }

        // 2. 如果没有问题，返回默认
        String question = request.getQuestion();
        if (question == null || question.trim().isEmpty()) {
            return CostDecision.analyze("default");
        }

        AuthenticatedActor actor = requireCostActor(httpRequest);
        String userRole = actor.role();
        IntentMatchResult matchResult = aiIntentService.recognizeIntentWithConfidence(
                question, factoryId, 3, actor.id(), userRole);
        if (matchResult.needsCandidateSelection()
                || Boolean.TRUE.equals(matchResult.getRequiresConfirmation())
                || (matchResult.getClarificationQuestion() != null && !matchResult.getClarificationQuestion().isBlank())) {
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                return new CostDecision(null, clarificationCandidates.clarifyCost(
                        matchResult, factoryId, actor.id(), userRole));
            }
        }
        if (!matchResult.hasMatch()) {
            log.debug("No intent matched for question: {}, falling back to 'followup'", question);
            return CostDecision.analyze("followup");
        }

        return authorizeCostIntent(factoryId, matchResult.getBestMatch().getIntentCode(), actor, false);
    }

    private CostDecision authorizeCostIntent(String factoryId, String intentCode, AuthenticatedActor actor,
                                             boolean explicit) {
        String userRole = actor.role();
        AIIntentConfig intent = aiIntentService.getIntentByCode(factoryId, intentCode).orElse(null);
        if (intent == null || !Boolean.TRUE.equals(intent.getIsActive())) {
            // The active lookup omits disabled rows. Only consult this factory and the platform catalog.
            String canonical = FactoryIntentCatalog.canonicalCode(intentCode);
            if (explicit && intent == null && !FactoryIntentCatalog.canonicalCodes().contains(canonical)
                    && !intentConfigs.existsByIntentCodeInFactoryScope(canonical, factoryId)) {
                throw new BusinessException(400, "未知的 reportType");
            }
            throw new BusinessException(403, "当前工厂未开放此类 AI 分析");
        }

        IntentPermissionGate.PermissionCheck access;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            if (explicit && FactoryIntentCatalog.isPlatformOnlyIntent(intentCode)) {
                PlatformGovernanceAccess.requireAdmin();
            }
            access = intentPermissionGate.check(intent, actor.id(), userRole);
        }
        if (access.isDenied() || (access.isLegacy()
                && !aiIntentService.hasPermission(factoryId, intentCode, userRole))) {
            log.warn("User role '{}' does not have permission for intent: {}", userRole, intentCode);
            throw new BusinessException(403, "您没有权限执行此类AI操作: " + intent.getIntentName())
                    .withHint("请联系管理员申请所需权限");
        }

        // 5. 检查是否需要审批 (CRITICAL敏感度)
        if (aiIntentService.requiresApproval(factoryId, intentCode)) {
            log.info("Intent '{}' requires approval, sensitivity level: {}",
                    intentCode, intent.getSensitivityLevel());
            // 这里可以触发审批流程，暂时记录日志
            // TODO: 集成 ApprovalChainService 触发审批
        }

        return CostDecision.analyze(intentCode);
    }

    /**
     * 检查缓存
     */
    private AIAnalysisResult checkCache(String factoryId, String batchId, String type, String question) {
        if ("default".equals(type)) {
            return analysisResultRepository
                    .findFirstByFactoryIdAndBatchIdAndReportTypeAndOutputLocaleOrderByCreatedAtDesc(
                            factoryId, batchId, "batch", RequestLocaleContext.currentLanguage())
                    .filter(r -> r.getExpiresAt().isAfter(LocalDateTime.now()))
                    .orElse(null);
        }
        // followup不缓存，每次都调用AI
        return null;
    }

    /**
     * 检查配额
     */
    private void checkQuotaOrThrow(String factoryId, String questionType) {
        checkQuotaOrThrow(factoryId, getQuotaCostFromConfig(factoryId, questionType));
    }

    private void checkQuotaOrThrow(String factoryId, int required) {
        LocalDate weekStart = getWeekStart(LocalDate.now());
        AIQuotaUsage quota = quotaUsageRepository
                .findByFactoryIdAndWeekStart(factoryId, weekStart)
                .orElseGet(() -> createNewQuota(factoryId, weekStart));

        if (quota.getUsedCount() + required > quota.getQuotaLimit()) {
            throw new QuotaExceededException(
                    String.format("本周配额不足。已使用: %d/%d，需要: %d",
                            quota.getUsedCount(), quota.getQuotaLimit(), required));
        }
    }

    /**
     * 从数据库配置获取配额消耗次数
     * 优先使用工厂级别配置，否则使用全局默认配置
     */
    private int getQuotaCostFromConfig(String factoryId, String questionType) {
        List<AIQuotaConfig> configs = quotaConfigRepository
                .findByFactoryIdAndQuestionType(factoryId, questionType);

        if (!configs.isEmpty()) {
            // 返回第一个匹配的配置 (已按优先级排序)
            return configs.get(0).getQuotaCost();
        }

        // 如果没有工厂级别配置，查询全局默认配置
        return getGlobalDefaultQuotaCost(questionType);
    }

    /**
     * 获取全局默认配额成本 (从 factory_id='*' 的配置读取)
     * V-001 修复: 移除硬编码默认值，从数据库配置表读取
     */
    private int getGlobalDefaultQuotaCost(String questionType) {
        List<AIQuotaConfig> globalConfigs = quotaConfigRepository
                .findByFactoryIdAndQuestionType("*", questionType);

        if (!globalConfigs.isEmpty()) {
            return globalConfigs.get(0).getQuotaCost();
        }

        // 仅作为最后保底（理论上不应到达这里，因为初始化脚本已插入全局默认值）
        log.warn("未找到全局配额配置: questionType={}, 使用保底默认值1", questionType);
        return 1;
    }

    /**
     * 消耗配额
     */
    private void consumeQuota(String factoryId, int count) {
        LocalDate weekStart = getWeekStart(LocalDate.now());
        quotaUsageRepository.incrementUsedCount(factoryId, weekStart, count);
    }

    /**
     * 生成历史综合报告
     */
    @SuppressWarnings("unchecked")
    private String generateHistoricalReport(String factoryId, Long userId,
                                            LocalDateTime startDate, LocalDateTime endDate) {
        try {
            log.info("生成历史综合报告: factoryId={}, startDate={}, endDate={}",
                     factoryId, startDate, endDate);

            // 1. 获取历史批次数据
            List<Map<String, Object>> historicalBatches = processingService.getWeeklyBatchesCost(
                    factoryId, startDate, endDate
            );

            if (historicalBatches == null || historicalBatches.isEmpty()) {
                log.warn("没有历史批次数据: factoryId={}, startDate={}, endDate={}",
                         factoryId, startDate, endDate);
                return "该时间段内暂无生产数据";
            }

            // 工艺保密: 保密产品的批次整行不发, 合计只在剩下的批次上累加
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, historicalBatches);
            historicalBatches = secretRows.allowed();

            // 2. 格式化为AI Prompt
            String promptMessage = withSecretNote(secretRows,
                    formatHistoricalReportPrompt(historicalBatches, startDate, endDate));

            // 3. 构建数据
            Map<String, Object> historicalData = new HashMap<>();
            historicalData.put("reportType", "historical");
            historicalData.put("batches", historicalBatches);
            historicalData.put("periodStart", startDate);
            historicalData.put("periodEnd", endDate);

            // 4. 调用AI分析
            Map<String, Object> aiResult = basicAIService.analyzeCost(
                    factoryId, userId, null, historicalData,
                    null, promptMessage, true, 50);

            // 5. 返回AI分析
            if (aiResult != null && Boolean.TRUE.equals(aiResult.get("success"))) {
                return (String) aiResult.get("aiAnalysis");
            } else {
                log.error("历史报告AI分析失败: {}", aiResult);
                throw new RuntimeException("历史报告生成失败");
            }
        } catch (Exception e) {
            log.error("生成历史综合报告失败: {}", e.getMessage(), e);
            throw new RuntimeException("历史报告生成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 调用AI生成周报告
     */
    @SuppressWarnings("unchecked")
    private String callAIForWeeklyReport(String factoryId, List<Map<String, Object>> batches,
                                        LocalDate weekStart, LocalDate weekEnd) {
        try {
            // 0. 工艺保密: 保密产品的批次整行不发, 合计只在剩下的批次上累加
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, batches);
            batches = secretRows.allowed();

            // 1. 格式化周数据为AI Prompt
            String promptMessage = withSecretNote(secretRows, formatWeeklyReportPrompt(batches, weekStart, weekEnd));

            // 2. 构建虚拟costData
            Map<String, Object> weeklyData = new HashMap<>();
            weeklyData.put("reportType", "weekly");
            weeklyData.put("batches", batches);
            weeklyData.put("periodStart", weekStart.atStartOfDay());
            weeklyData.put("periodEnd", weekEnd.atTime(23, 59, 59));

            // 3. 调用AI分析
            Map<String, Object> aiResult = basicAIService.analyzeScheduledCostReport(factoryId, weeklyData, promptMessage);

            // 4. 返回AI分析文本
            if (aiResult != null && Boolean.TRUE.equals(aiResult.get("success"))) {
                return (String) aiResult.get("aiAnalysis");
            } else {
                log.error("AI周报告生成失败: {}", aiResult);
                throw new RuntimeException("AI周报告生成失败");
            }
        } catch (Exception e) {
            log.error("调用AI生成周报告失败: {}", e.getMessage(), e);
            throw new RuntimeException("周报告生成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 调用AI生成月报告
     */
    @SuppressWarnings("unchecked")
    private String callAIForMonthlyReport(String factoryId, List<Map<String, Object>> batches,
                                         LocalDate monthStart, LocalDate monthEnd) {
        try {
            // 0. 工艺保密: 保密产品的批次整行不发, 合计只在剩下的批次上累加
            com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Rows secretRows = llmCostScope.withoutProtectedBatches(factoryId, batches);
            batches = secretRows.allowed();

            // 1. 格式化月数据为AI Prompt
            String promptMessage = withSecretNote(secretRows, formatMonthlyReportPrompt(batches, monthStart, monthEnd));

            // 2. 构建虚拟costData
            Map<String, Object> monthlyData = new HashMap<>();
            monthlyData.put("reportType", "monthly");
            monthlyData.put("batches", batches);
            monthlyData.put("periodStart", monthStart.atStartOfDay());
            monthlyData.put("periodEnd", monthEnd.atTime(23, 59, 59));

            // 3. 调用AI分析
            Map<String, Object> aiResult = basicAIService.analyzeScheduledCostReport(factoryId, monthlyData, promptMessage);

            // 4. 返回AI分析文本
            if (aiResult != null && Boolean.TRUE.equals(aiResult.get("success"))) {
                return (String) aiResult.get("aiAnalysis");
            } else {
                log.error("AI月报告生成失败: {}", aiResult);
                throw new RuntimeException("AI月报告生成失败");
            }
        } catch (Exception e) {
            log.error("调用AI生成月报告失败: {}", e.getMessage(), e);
            throw new RuntimeException("月报告生成失败: " + e.getMessage(), e);
        }
    }

    /**
     * 保存分析结果
     */
    private AIAnalysisResult saveAnalysisResult(String factoryId, String batchId, String type,
                                               String analysis, String sessionId,
                                               MobileDTO.AICostAnalysisRequest request) {
        int expireDays = "batch".equals(type) ? 7 : 30;

        AIAnalysisResult result = AIAnalysisResult.builder()
                .factoryId(factoryId)
                .batchId(batchId)
                .reportType(type)
                .analysisText(analysis)
                .outputLocale(RequestLocaleContext.currentLanguage())
                .sessionId(sessionId)
                .expiresAt(LocalDateTime.now().plusDays(expireDays))
                .isAutoGenerated(false)
                .build();

        return analysisResultRepository.save(result);
    }

    /**
     * 记录审计日志
     */
    private void logAuditRecord(String factoryId, Long userId, MobileDTO.AICostAnalysisRequest request,
                               String questionType, boolean success, Integer quotaCost,
                               long responseTime, boolean cacheHit, HttpServletRequest httpRequest) {
        AIAuditLog log = AIAuditLog.builder()
                .factoryId(factoryId)
                .userId(userId)
                .batchId(request != null ? request.getBatchId() : null)
                .questionType(questionType)
                .question(request != null ? request.getQuestion() : null)
                .sessionId(request != null ? request.getSession_id() : null)
                .consumedQuota(quotaCost != null && quotaCost > 0)
                .quotaCost(quotaCost != null ? quotaCost : 0)
                .isSuccess(success)
                .responseTimeMs(responseTime)
                .cacheHit(cacheHit)
                .ipAddress(getClientIP(httpRequest))
                .userAgent(httpRequest != null ? httpRequest.getHeader("User-Agent") : null)
                .build();
        // AI-LLM-TOOLS-P01-1130 L2: model / tokens / tools / stage timings of this turn (null when unknown)
        com.cretas.aims.ai.audit.AiTurnAuditFields.applyAndClear(log);

        auditLogRepository.save(log);
    }

    /**
     * 从缓存构建响应
     */
    private MobileDTO.AICostAnalysisResponse buildResponseFromCache(AIAnalysisResult cached, String factoryId) {
        if (operatingCodec.decode(cached.getAnalysisText()).isPresent()) {
            return operatingProjection.detail(cached, operatingReadAccess.current(factoryId));
        }
        // Batch and range calls already checked their row scope. A tool worker has no servlet request.
        if (isScheduledReport(cached) ? !operatingReadAccess.current(factoryId)
                : !isManualPeriodReport(cached) && com.cretas.aims.ai.tool.OperationalCostVisibility.masked(costVisibility)) {
            return operatingProjection.detail(cached, false);
        }
        return buildLegacyReportResponse(cached, factoryId);
    }

    private boolean canUseLegacyReportBody(AIAnalysisResult report, boolean legacyContract, boolean canViewPrices) {
        // Structured operating snapshots always go through the caller's financial projection.
        return legacyContract && (canViewPrices || isManualPeriodReport(report))
                && operatingCodec.decode(report.getAnalysisText()).isEmpty();
    }

    private boolean isManualPeriodReport(AIAnalysisResult report) {
        return !isScheduledReport(report) && report.getBatchId() == null
                && ("weekly".equals(report.getReportType()) || "monthly".equals(report.getReportType())
                || "daily".equals(report.getReportType()));
    }

    private MobileDTO.AICostAnalysisResponse buildLegacyReportResponse(AIAnalysisResult cached, String factoryId) {
        return MobileDTO.AICostAnalysisResponse.builder()
                .success(true)
                .analysis(cached.getAnalysisText())
                .sessionId(cached.getSessionId())
                .quota(getQuotaInfo(factoryId))
                .cacheHit(true)
                .processingTimeMs(0L)
                .generatedAt(cached.getCreatedAt())
                .expiresAt(cached.getExpiresAt())
                .build();
    }

    private boolean isScheduledReport(AIAnalysisResult report) {
        return Boolean.TRUE.equals(report.getIsAutoGenerated());
    }

    /**
     * 构建成功响应
     */
    private MobileDTO.AICostAnalysisResponse buildSuccessResponse(AIAnalysisResult result, String factoryId,
                                                                  String sessionId, Integer messageCount,
                                                                  long responseTime) {
        return MobileDTO.AICostAnalysisResponse.builder()
                .success(true)
                .analysis(result.getAnalysisText())
                .sessionId(sessionId)
                .messageCount(messageCount)
                .quota(getQuotaInfo(factoryId))
                .cacheHit(false)
                .processingTimeMs(responseTime)
                .generatedAt(result.getCreatedAt())
                .expiresAt(result.getExpiresAt())
                .build();
    }

    /**
     * 转换为报告摘要
     */
    private MobileDTO.AIReportSummary toReportSummary(AIAnalysisResult result) {
        String summary = result.getAnalysisText();
        if (summary != null && summary.length() > 200) {
            summary = summary.substring(0, 200) + "...";
        }

        return MobileDTO.AIReportSummary.builder()
                .id(result.getId())
                .batchId(result.getBatchId())
                .reportType(result.getReportType())
                .summaryText(summary)
                .periodStart(result.getPeriodStart())
                .periodEnd(result.getPeriodEnd())
                .createdAt(result.getCreatedAt())
                .expiresAt(result.getExpiresAt())
                .isAutoGenerated(result.getIsAutoGenerated())
                .build();
    }

    /**
     * 获取本周一日期
     */
    private LocalDate getWeekStart(LocalDate date) {
        return date.with(DayOfWeek.MONDAY);
    }

    /**
     * 创建新配额记录
     * V-001 修复: 从配置表读取默认周配额限制，而非硬编码
     */
    private AIQuotaUsage createNewQuota(String factoryId, LocalDate weekStart) {
        int weeklyLimit = getDefaultWeeklyLimit(factoryId);
        AIQuotaUsage newQuota = AIQuotaUsage.builder()
                .factoryId(factoryId)
                .weekStart(weekStart)
                .usedCount(0)
                .quotaLimit(weeklyLimit)
                .build();
        return quotaUsageRepository.save(newQuota);
    }

    /**
     * 获取默认周配额限制 (优先工厂级别，然后全局默认)
     * V-001 修复: 从数据库配置表读取，而非硬编码 100
     */
    private int getDefaultWeeklyLimit(String factoryId) {
        // 1. 先查工厂级别的 weeklyLimit 配置
        List<AIQuotaConfig> factoryConfigs = quotaConfigRepository
                .findByFactoryIdAndQuestionType(factoryId, "default");
        for (AIQuotaConfig config : factoryConfigs) {
            if (config.getWeeklyLimit() != null && config.getEnabled()) {
                return config.getWeeklyLimit();
            }
        }

        // 2. 再查全局默认配置
        List<AIQuotaConfig> globalConfigs = quotaConfigRepository
                .findByFactoryIdAndQuestionType("*", "default");
        for (AIQuotaConfig config : globalConfigs) {
            if (config.getWeeklyLimit() != null && config.getEnabled()) {
                return config.getWeeklyLimit();
            }
        }

        // 3. 仅作为最后保底
        log.warn("未找到周配额限制配置: factoryId={}, 使用保底默认值100", factoryId);
        return 100;
    }

    /**
     * 更新工厂的AI配额限制（平台管理员功能）
     *
     * @param factoryId 工厂ID
     * @param newQuotaLimit 新的配额限制
     */
    @Transactional
    public void updateQuotaLimit(String factoryId, Integer newQuotaLimit) {
        log.info("更新工厂AI配额: factoryId={}, newQuotaLimit={}", factoryId, newQuotaLimit);

        // 参数校验
        if (newQuotaLimit == null || newQuotaLimit < 0) {
            throw new IllegalArgumentException("配额限制不能为负数");
        }
        if (newQuotaLimit > 1000) {
            throw new IllegalArgumentException("配额限制不能超过1000");
        }

        // 获取当前周的配额记录
        LocalDate weekStart = getWeekStart(LocalDate.now());
        AIQuotaUsage quota = quotaUsageRepository
                .findByFactoryIdAndWeekStart(factoryId, weekStart)
                .orElseGet(() -> createNewQuota(factoryId, weekStart));

        // 更新配额限制
        int oldLimit = quota.getQuotaLimit();
        quota.setQuotaLimit(newQuotaLimit);
        quotaUsageRepository.save(quota);

        log.info("工厂AI配额已更新: factoryId={}, oldLimit={}, newLimit={}, usedCount={}",
                factoryId, oldLimit, newQuotaLimit, quota.getUsedCount());
    }

    /**
     * 获取客户端IP
     */
    private String getClientIP(HttpServletRequest request) {
        if (request == null) return null;

        String ip = request.getHeader("X-Forwarded-For");
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getHeader("X-Real-IP");
        }
        if (ip == null || ip.isEmpty() || "unknown".equalsIgnoreCase(ip)) {
            ip = request.getRemoteAddr();
        }
        return ip;
    }

    /**
     * 格式化周报告Prompt
     */
    @SuppressWarnings("unchecked")
    private String formatWeeklyReportPrompt(List<Map<String, Object>> batches,
                                           LocalDate weekStart, LocalDate weekEnd) {
        StringBuilder sb = new StringBuilder();
        sb.append("【本周成本分析报告】\n\n");
        sb.append("时间范围: ").append(weekStart).append(" 至 ").append(weekEnd).append("\n");
        sb.append("批次总数: ").append(batches.size()).append("\n\n");

        if (batches.isEmpty()) {
            sb.append("本周暂无生产数据\n");
            return sb.toString();
        }

        // 汇总统计
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal avgYieldRate = BigDecimal.ZERO;
        int completedCount = 0;

        for (Map<String, Object> batch : batches) {
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");
            if (costSummary != null) {
                Object totalCostObj = costSummary.get("totalCost");
                if (totalCostObj != null) {
                    totalCost = totalCost.add((BigDecimal) totalCostObj);
                }
            }

            Object quantityObj = batch.get("actualQuantity");
            if (quantityObj != null) {
                totalQuantity = totalQuantity.add((BigDecimal) quantityObj);
            }

            Object yieldObj = batch.get("yieldRate");
            if (yieldObj != null) {
                avgYieldRate = avgYieldRate.add((BigDecimal) yieldObj);
                completedCount++;
            }
        }

        sb.append("【汇总数据】\n");
        sb.append("总成本: ¥").append(String.format("%.2f", totalCost)).append("\n");
        sb.append("平均批次成本: ¥").append(String.format("%.2f",
                totalCost.divide(BigDecimal.valueOf(batches.size()), 2, java.math.RoundingMode.HALF_UP))).append("\n");
        sb.append("总产量: ").append(String.format("%.2f", totalQuantity)).append(" kg\n");
        if (completedCount > 0) {
            sb.append("平均良品率: ").append(String.format("%.2f",
                    avgYieldRate.divide(BigDecimal.valueOf(completedCount), 2, java.math.RoundingMode.HALF_UP)))
                    .append("%\n");
        }

        // 批次列表（显示前10个）
        sb.append("\n【批次详情】\n");
        int displayCount = Math.min(batches.size(), 10);
        for (int i = 0; i < displayCount; i++) {
            Map<String, Object> batch = batches.get(i);
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");

            sb.append((i + 1)).append(". ")
              .append(batch.get("batchNumber")).append(" - ")
              .append(batch.get("productName")).append("\n")
              .append("   状态: ").append(batch.get("status"))
              .append(", 成本: ¥").append(costSummary.get("totalCost"))
              .append(", 良品率: ").append(batch.get("yieldRate")).append("%\n");
        }

        if (batches.size() > 10) {
            sb.append("... 还有 ").append(batches.size() - 10).append(" 个批次\n");
        }

        sb.append("\n请基于以上数据，提供本周的成本分析和优化建议。");

        return sb.toString();
    }

    /**
     * 格式化月报告Prompt
     */
    @SuppressWarnings("unchecked")
    private String formatMonthlyReportPrompt(List<Map<String, Object>> batches,
                                            LocalDate monthStart, LocalDate monthEnd) {
        StringBuilder sb = new StringBuilder();
        sb.append("【本月成本分析报告】\n\n");
        sb.append("时间范围: ").append(monthStart).append(" 至 ").append(monthEnd).append("\n");
        sb.append("批次总数: ").append(batches.size()).append("\n\n");

        if (batches.isEmpty()) {
            sb.append("本月暂无生产数据\n");
            return sb.toString();
        }

        // 汇总统计（与周报告相同逻辑）
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal avgYieldRate = BigDecimal.ZERO;
        int completedCount = 0;

        for (Map<String, Object> batch : batches) {
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");
            if (costSummary != null) {
                Object totalCostObj = costSummary.get("totalCost");
                if (totalCostObj != null) {
                    totalCost = totalCost.add((BigDecimal) totalCostObj);
                }
            }

            Object quantityObj = batch.get("actualQuantity");
            if (quantityObj != null) {
                totalQuantity = totalQuantity.add((BigDecimal) quantityObj);
            }

            Object yieldObj = batch.get("yieldRate");
            if (yieldObj != null) {
                avgYieldRate = avgYieldRate.add((BigDecimal) yieldObj);
                completedCount++;
            }
        }

        sb.append("【汇总数据】\n");
        sb.append("总成本: ¥").append(String.format("%.2f", totalCost)).append("\n");
        sb.append("平均批次成本: ¥").append(String.format("%.2f",
                totalCost.divide(BigDecimal.valueOf(batches.size()), 2, java.math.RoundingMode.HALF_UP))).append("\n");
        sb.append("总产量: ").append(String.format("%.2f", totalQuantity)).append(" kg\n");
        if (completedCount > 0) {
            sb.append("平均良品率: ").append(String.format("%.2f",
                    avgYieldRate.divide(BigDecimal.valueOf(completedCount), 2, java.math.RoundingMode.HALF_UP)))
                    .append("%\n");
        }

        // 批次列表
        sb.append("\n【批次详情】(显示前15个)\n");
        int displayCount = Math.min(batches.size(), 15);
        for (int i = 0; i < displayCount; i++) {
            Map<String, Object> batch = batches.get(i);
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");

            sb.append((i + 1)).append(". ")
              .append(batch.get("batchNumber")).append(" - ")
              .append(batch.get("productName")).append("\n")
              .append("   状态: ").append(batch.get("status"))
              .append(", 成本: ¥").append(costSummary.get("totalCost"))
              .append(", 良品率: ").append(batch.get("yieldRate")).append("%\n");
        }

        if (batches.size() > 15) {
            sb.append("... 还有 ").append(batches.size() - 15).append(" 个批次\n");
        }

        sb.append("\n请基于以上数据，提供本月的深度成本分析和战略性优化建议。");

        return sb.toString();
    }

    /**
     * 格式化历史报告Prompt
     */
    @SuppressWarnings("unchecked")
    private String formatHistoricalReportPrompt(List<Map<String, Object>> batches,
                                               LocalDateTime startDate, LocalDateTime endDate) {
        StringBuilder sb = new StringBuilder();
        sb.append("【历史综合成本分析报告】\n\n");
        sb.append("时间范围: ").append(startDate.toLocalDate())
          .append(" 至 ").append(endDate.toLocalDate()).append("\n");
        sb.append("批次总数: ").append(batches.size()).append("\n\n");

        if (batches.isEmpty()) {
            sb.append("该时间段内暂无生产数据\n");
            return sb.toString();
        }

        // 统计和趋势分析
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalQuantity = BigDecimal.ZERO;
        BigDecimal maxCost = BigDecimal.ZERO;
        BigDecimal minCost = null;
        BigDecimal avgYieldRate = BigDecimal.ZERO;
        int completedCount = 0;

        for (Map<String, Object> batch : batches) {
            Map<String, Object> costSummary = (Map<String, Object>) batch.get("costSummary");
            if (costSummary != null) {
                BigDecimal batchTotalCost = (BigDecimal) costSummary.get("totalCost");
                if (batchTotalCost != null) {
                    totalCost = totalCost.add(batchTotalCost);
                    if (batchTotalCost.compareTo(maxCost) > 0) {
                        maxCost = batchTotalCost;
                    }
                    if (minCost == null || batchTotalCost.compareTo(minCost) < 0) {
                        minCost = batchTotalCost;
                    }
                }
            }

            Object quantityObj = batch.get("actualQuantity");
            if (quantityObj != null) {
                totalQuantity = totalQuantity.add((BigDecimal) quantityObj);
            }

            Object yieldObj = batch.get("yieldRate");
            if (yieldObj != null) {
                avgYieldRate = avgYieldRate.add((BigDecimal) yieldObj);
                completedCount++;
            }
        }

        sb.append("【汇总统计】\n");
        sb.append("总批次数: ").append(batches.size()).append("\n");
        sb.append("总成本: ¥").append(String.format("%.2f", totalCost)).append("\n");
        sb.append("平均批次成本: ¥").append(String.format("%.2f",
                totalCost.divide(BigDecimal.valueOf(batches.size()), 2, java.math.RoundingMode.HALF_UP))).append("\n");
        sb.append("最高成本: ¥").append(String.format("%.2f", maxCost)).append("\n");
        if (minCost != null) {
            sb.append("最低成本: ¥").append(String.format("%.2f", minCost)).append("\n");
        }
        sb.append("总产量: ").append(String.format("%.2f", totalQuantity)).append(" kg\n");
        if (completedCount > 0) {
            sb.append("平均良品率: ").append(String.format("%.2f",
                    avgYieldRate.divide(BigDecimal.valueOf(completedCount), 2, java.math.RoundingMode.HALF_UP)))
                    .append("%\n");
        }

        sb.append("\n请基于历史数据进行深度分析，提供战略性的优化建议，包括：\n");
        sb.append("1. 成本变化趋势\n");
        sb.append("2. 主要成本驱动因素\n");
        sb.append("3. 成本优化的关键领域\n");
        sb.append("4. 长期改进计划\n");

        return sb.toString();
    }

    /**
     * 配额超额异常
     */
    public static class QuotaExceededException extends RuntimeException {
        public QuotaExceededException(String message) {
            super(message);
        }
    }

    // ========== AI 工厂批量初始化 ==========

    /**
     * AI 工厂批量初始化 - 根据自然语言描述生成完整配置
     *
     * 调用 Python AI 服务的 /api/ai/factory/batch-initialize 端点
     *
     * @param factoryId 工厂ID
     * @param factoryName 工厂名称
     * @param description 工厂描述
     * @param industryHint 行业提示
     * @param includeBusinessData 是否包含业务数据建议
     * @return AI 生成的完整配置
     */
    public Map<String, Object> batchInitializeFactory(
            String factoryId,
            String factoryName,
            String description,
            String industryHint,
            Boolean includeBusinessData) {

        log.info("AI工厂批量初始化: factoryId={}, description长度={}",
                factoryId, description != null ? description.length() : 0);

        try {
            // 1. 构建请求体
            Map<String, Object> requestBody = new HashMap<>();
            requestBody.put("factory_description", description);
            requestBody.put("factory_id", factoryId);
            requestBody.put("factory_name", factoryName);
            if (industryHint != null) {
                requestBody.put("industry_hint", industryHint);
            }
            requestBody.put("include_business_data", includeBusinessData != null ? includeBusinessData : true);

            // 2. 调用 Python AI 服务
            String url = aiServiceUrl + "/api/ai/factory/batch-initialize";
            String jsonBody = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(requestBody);

            log.debug("调用AI批量初始化: url={}", url);

            URL urlObj = new URL(url);
            HttpURLConnection connection = (HttpURLConnection) urlObj.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("X-Internal-Secret", pythonInternalSecret);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept-Language", RequestLocaleContext.currentLanguage());
            connection.setDoOutput(true);
            connection.setConnectTimeout(30_000);  // 30秒连接超时
            connection.setReadTimeout(120_000);    // 2分钟读取超时（AI生成较慢）

            // 发送请求
            try (java.io.OutputStream os = connection.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                os.flush();
            }

            // 读取响应
            int responseCode = connection.getResponseCode();
            if (responseCode != 200) {
                String errorBody = readErrorStream(connection);
                log.error("AI批量初始化失败: responseCode={}, error={}", responseCode, errorBody);
                throw new RuntimeException("AI服务返回错误: " + responseCode);
            }

            String responseBody;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                responseBody = sb.toString();
            }

            // 3. 解析响应
            @SuppressWarnings("unchecked")
            Map<String, Object> result = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(responseBody, Map.class);

            log.info("AI工厂批量初始化成功: factoryId={}, schemasCount={}",
                    factoryId, result.get("schemas") != null ? ((List<?>) result.get("schemas")).size() : 0);

            return result;

        } catch (Exception e) {
            log.error("AI工厂批量初始化失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
            throw new RuntimeException("AI工厂初始化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 读取错误流
     */
    private String readErrorStream(HttpURLConnection connection) {
        try {
            java.io.InputStream errorStream = connection.getErrorStream();
            if (errorStream == null) return "No error body";

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(errorStream, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
                return sb.toString();
            }
        } catch (Exception e) {
            return "Error reading error stream: " + e.getMessage();
        }
    }
}
