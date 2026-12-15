package com.cretas.aims.service.smartbi.impl;

import com.cretas.aims.service.smartbi.GoldDashboardBuilder.GoldReadException;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.client.PythonAnalysisIdentity;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.dto.conversation.ConversationMessage;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.smartbi.*;
import com.cretas.aims.dto.smartbi.ForecastResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.smartbi.*;
import com.cretas.aims.entity.smartbi.enums.ActionType;
import com.cretas.aims.entity.smartbi.enums.BillingMode;
import com.cretas.aims.entity.smartbi.enums.SmartBIIntent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.smartbi.*;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.LlmIntentFallbackClient;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.cretas.aims.service.smartbi.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Collections;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * SmartBI 核心调度服务实现
 *
 * 实现 SmartBI 系统的中央调度功能：
 * - 聚合各分析服务的数据
 * - 统一缓存管理
 * - 配额控制与计费
 * - 自然语言查询处理
 * - AI 洞察生成
 *
 * 设计要点：
 * 1. 缓存优先：减少重复计算，提升响应速度
 * 2. 配额管控：保护系统资源，控制成本
 * 3. 统一入口：门面模式，简化外部调用
 * 4. 可观测性：完整的使用记录和日志
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-18
 */
@Slf4j
@Service
public class SmartBIServiceImpl implements SmartBIService {

    // ==================== 依赖注入 ====================

    private final SalesAnalysisService salesService;
    private final DepartmentAnalysisService deptService;
    private final RegionAnalysisService regionService;
    private final FinanceAnalysisService financeService;
    private final SmartBIIntentService intentService;
    private final SmartBIPromptService promptService;
    private final RecommendationService recommendationService;

    private final SmartBiAnalysisCacheRepository cacheRepository;
    private final SmartBiUsageRecordRepository usageRepository;
    private final SmartBiBillingConfigRepository billingRepository;
    private final SmartBiQueryHistoryRepository queryHistoryRepository;
    private final SmartBiSalesDataRepository salesDataRepository;

    private final ObjectMapper objectMapper;

    // ==================== 新增: AI Chat 能力集成 ====================

    /**
     * LLM Fallback 客户端 - 用于低置信度意图识别
     * 复用 AI Chat 的 LLM 意图分类能力
     */
    @Autowired(required = false)
    private LlmIntentFallbackClient llmFallbackClient;

    /**
     * 对话记忆服务 - 用于多轮对话和指代消解
     * 复用 AI Chat 的会话上下文管理能力
     */
    @Autowired(required = false)
    private ConversationMemoryService conversationMemoryService;

    /**
     * LLM 客户端 - 用于 LLM 洞察生成
     */
    @Autowired(required = false)
    private PythonLLMClient pythonLLMClient;

    @Autowired
    private VersionedAiResultCache versionedAiResultCache;

    @Autowired
    private InsightPriceAccess insightPrices;

    @Autowired
    private ShippedGrossProfitChatQuery shippedGrossProfitChatQuery;

    @Autowired
    private GoldDashboardBuilder goldDashboardBuilder;

    /** LLM 洞察发给模型前脱敏; 单测直接 new 本类时用默认实例。 */
    @Autowired
    private LlmEgressGuard llmEgressGuard = LlmEgressGuard.standalone();

    static final String INSIGHT_EGRESS_SITE = "smartbi-dashboard-insight";
    static final String RESPONSE_TEXT_EGRESS_SITE = "smartbi-response-text";

    /**
     * 预测服务 - 用于 FORECAST 意图处理
     */
    @Autowired(required = false)
    private ForecastService forecastService;

    /**
     * Week 5 Agent layer HTTP client — calls Python /api/smartbi/insights/custom.
     * required=false: works even if Python is down (endpoint returns empty list).
     */
    @Autowired(required = false)
    private com.cretas.aims.client.AgentInsightsClient agentInsightsClient;

    // ==================== 配置参数 ====================

    @Value("${smartbi.llm.enabled:true}")
    private boolean llmEnabled;

    @Value("${smartbi.llm.insight-generation:true}")
    private boolean llmInsightEnabled;

    @Value("${smartbi.llm.fallback-threshold:0.7}")
    private double llmFallbackThreshold;

    @Value("${smartbi.conversation.enabled:true}")
    private boolean conversationEnabled;

    // ==================== 构造函数 ====================

    @Autowired
    public SmartBIServiceImpl(
            SalesAnalysisService salesService,
            DepartmentAnalysisService deptService,
            RegionAnalysisService regionService,
            FinanceAnalysisService financeService,
            SmartBIIntentService intentService,
            SmartBIPromptService promptService,
            RecommendationService recommendationService,
            SmartBiAnalysisCacheRepository cacheRepository,
            SmartBiUsageRecordRepository usageRepository,
            SmartBiBillingConfigRepository billingRepository,
            SmartBiQueryHistoryRepository queryHistoryRepository,
            SmartBiSalesDataRepository salesDataRepository,
            ObjectMapper objectMapper) {
        this.salesService = salesService;
        this.deptService = deptService;
        this.regionService = regionService;
        this.financeService = financeService;
        this.intentService = intentService;
        this.promptService = promptService;
        this.recommendationService = recommendationService;
        this.cacheRepository = cacheRepository;
        this.usageRepository = usageRepository;
        this.billingRepository = billingRepository;
        this.queryHistoryRepository = queryHistoryRepository;
        this.salesDataRepository = salesDataRepository;
        this.objectMapper = objectMapper;
    }

    // ==================== 常量定义 ====================

    /** 缓存类型：仪表盘 */
    private static final String CACHE_TYPE_DASHBOARD = "DASHBOARD";
    /** 缓存类型：销售 */
    private static final String CACHE_TYPE_SALES = "SALES";
    /** 缓存类型：部门 */
    private static final String CACHE_TYPE_DEPARTMENT = "DEPARTMENT";
    /** 缓存类型：区域 */
    private static final String CACHE_TYPE_REGION = "REGION";
    /** 缓存类型：财务 */
    private static final String CACHE_TYPE_FINANCE = "FINANCE";
    /** 缓存类型：全部 */
    private static final String CACHE_TYPE_ALL = "ALL";

    /** 默认每日配额 (Apr 15 2026: 50 → 1000, demo 中老板 30 题就到顶, 远低于 SaaS 业界基线) */
    private static final int DEFAULT_DAILY_QUOTA = 1000;

    // ==================== 经营驾驶舱 ====================

    /** Shared thread pool for parallel dashboard queries (bounded to avoid connection pool exhaustion) */
    private final ExecutorService dashboardExecutor = Executors.newFixedThreadPool(4);

    @PreDestroy
    public void shutdownExecutor() {
        dashboardExecutor.shutdown();
    }

    @Override
    public DashboardResponse getExecutiveDashboard(String factoryId, String period) {
        log.info("获取经营驾驶舱: factoryId={}, period={}", factoryId, period);
        long startTime = System.currentTimeMillis();
        boolean goldPrimary = salesService.servesGoldPrimary(factoryId);

        // 1. 检查缓存
        // The sales facts arrive already masked for callers without price access, so the two tiers must
        // not share a row: a masked build would otherwise be served to callers who may see amounts.
        // Gold masks by a fixed role list, which is not the configured price access: a caller may see amounts
        // and still build from masked facts, and such a build is a third tier.
        // Full customer-dashboard Gold facts need a new tier so existing masked rows cannot be reused.
        boolean platformGoldAmounts = goldPrimary && InsightPriceAccess.platformCustomerDashboardRead(factoryId);
        String tier = InsightPriceAccess.platformDashboardReader()
                .map(actor -> ":platform:" + actor.role() + (platformGoldAmounts ? ":gold-amounts" : ""))
                .orElseGet(() -> insightPrices == null || !insightPrices.current(factoryId) ? ":price-hidden"
                        : com.cretas.aims.service.smartbi.GoldDashboardBuilder.amountsMaskedForCurrentRole() ? ":gold-masked" : "");
        String cacheKey = buildCacheKey("dashboard", period) + tier + (goldPrimary ? ":gold-primary:" + RequestLocaleContext.currentLanguage() : "");
        Optional<Object> cached = getFromCache(factoryId, cacheKey);
        if (cached.isPresent()) {
            log.info("命中驾驶舱缓存: factoryId={}, period={}", factoryId, period);
            recordUsage(factoryId, null, ActionType.DASHBOARD.name(), 0, true);
            return (DashboardResponse) cached.get();
        }

        // 2. 计算日期范围
        DateRange range = calculateDateRange(period);

        // 2.1 检查当前日期范围内是否有数据，如果没有则自动切换到有数据的日期范围
        Long dataCount = goldPrimary ? null : salesDataRepository.countByFactoryIdAndDateRange(
                factoryId, range.getStartDate(), range.getEndDate());
        if (!goldPrimary && (dataCount == null || dataCount == 0)) {
            log.info("当前日期范围无数据: factoryId={}, period={}, 尝试自动检测数据日期范围", factoryId, period);
            DateRange dataRange = getDataDateRange(factoryId);
            if (dataRange != null && dataRange.isValid()) {
                log.info("自动检测到数据日期范围: {} 至 {}", dataRange.getStartDate(), dataRange.getEndDate());
                range = dataRange;
                cacheKey = buildCacheKey("dashboard", "auto_" + range.getStartDate() + "_" + range.getEndDate()) + tier;
            } else {
                log.warn("未检测到任何销售数据: factoryId={}", factoryId);
            }
        }

        DashboardResponse response = buildExecutiveDashboard(factoryId, range, goldPrimary);
        saveToCache(factoryId, cacheKey, response, calculateCacheTtl(period));

        long elapsed = System.currentTimeMillis() - startTime;
        log.info("驾驶舱数据生成完成: factoryId={}, period={}, elapsed={}ms", factoryId, period, elapsed);
        recordUsage(factoryId, null, ActionType.DASHBOARD.name(), 0, false);
        return response;
    }

    @Override
    public DashboardResponse getExecutiveDashboardForRange(String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("获取自定义区间驾驶舱: factoryId={}, {} 至 {}", factoryId, startDate, endDate);
        return buildExecutiveDashboard(factoryId, DateRange.custom(startDate, endDate));
    }

    private DashboardResponse buildExecutiveDashboard(String factoryId, DateRange range) {
        return buildExecutiveDashboard(factoryId, range, salesService.servesGoldPrimary(factoryId));
    }

    private DashboardResponse buildExecutiveDashboard(String factoryId, DateRange range, boolean goldPrimary) {
        // 并行获取各维度数据 (每个 service 方法有自己的 @Transactional)
        //
        // RBAC FIX (Jun 2026): RequestContextHolder is thread-local. The child
        // threads spawned by dashboardExecutor cannot see the caller's request
        // context, so GoldFinanceClient.currentUserRole() returns null in those
        // threads → Python _apply_rbac_strip nulls all revenue → factory
        // dashboards show ¥0. Fix: capture the RequestAttributes on the request
        // thread and bind them into each child thread, then remove after the
        // task completes (prevent context leaks between pooled-thread reuses).
        final RequestAttributes capturedAttrs = RequestContextHolder.getRequestAttributes();

        final DateRange finalRange = range;
        // LSMDEMO-SALES-TREND-1203: Gold 主读工厂的区域排名只取 Gold (与销售趋势同源, 由 Gold 销售概览的
        // rankings.region 给出); 旧表 + 上传合并口径只留给非 Gold 主读工厂。其它页面的 getRegionRanking 不受影响。
        Executor localizedDashboardExecutor = task -> dashboardExecutor.execute(RequestLocaleContext.capture(task));
        CompletableFuture<DashboardResponse> salesFuture = CompletableFuture.supplyAsync(
                () -> {
                    if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                    try {
                        return salesService.getSalesOverview(factoryId, finalRange.getStartDate(), finalRange.getEndDate());
                    } finally {
                        if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes();
                    }
                },
                localizedDashboardExecutor);
        CompletableFuture<List<RankingItem>> deptRankingFuture = CompletableFuture.supplyAsync(
                () -> {
                    if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                    try {
                        return deptService.getDepartmentRanking(factoryId, finalRange.getStartDate(), finalRange.getEndDate());
                    } finally {
                        if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes();
                    }
                },
                localizedDashboardExecutor);
        CompletableFuture<List<RankingItem>> regionRankingFuture = goldPrimary
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.supplyAsync(
                () -> {
                    if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                    try {
                        return regionService.getRegionRanking(factoryId, finalRange.getStartDate(), finalRange.getEndDate());
                    } finally {
                        if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes();
                    }
                },
                localizedDashboardExecutor);
        CompletableFuture<ChartConfig> deptTrendFuture = CompletableFuture.supplyAsync(
                () -> {
                    if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                    try {
                        return deptService.getDepartmentTrendComparison(factoryId, finalRange.getStartDate(), finalRange.getEndDate(), "WEEK");
                    } finally {
                        if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes();
                    }
                },
                localizedDashboardExecutor);

        // 等待所有查询完成 (join+get wrapped in try-catch for serial fallback)
        DashboardResponse salesDashboard;
        List<RankingItem> deptRankings;
        List<RankingItem> regionRankings;
        ChartConfig deptTrendChart;
        try {
            CompletableFuture.allOf(salesFuture, deptRankingFuture, regionRankingFuture, deptTrendFuture).join();
            salesDashboard = salesFuture.join();
            deptRankings = deptRankingFuture.join();
            regionRankings = regionRankingFuture.join();
            deptTrendChart = deptTrendFuture.join();
        } catch (Exception e) {
            if (e.getCause() instanceof GoldReadException goldFailure) {
                throw goldFailure;
            }
            log.error("并行查询异常, 回退到串行: {}", e.getMessage(), e);
            salesDashboard = salesService.getSalesOverview(factoryId, range.getStartDate(), range.getEndDate());
            deptRankings = deptService.getDepartmentRanking(factoryId, range.getStartDate(), range.getEndDate());
            regionRankings = goldPrimary ? null
                    : regionService.getRegionRanking(factoryId, range.getStartDate(), range.getEndDate());
            deptTrendChart = deptService.getDepartmentTrendComparison(factoryId, range.getStartDate(), range.getEndDate(), "WEEK");
        }

        // 4. 组装响应 - 合并排名数据
        Map<String, List<RankingItem>> rankingMap = new HashMap<>();
        if (salesDashboard.getRankings() != null) {
            rankingMap.putAll(salesDashboard.getRankings());
        }
        // Gold 主读时 rankings.region 只来自 Gold 销售概览 (GoldDashboardBuilder); Gold 为空则不显示, 不补旧表/上传。
        if (deptRankings != null && !deptRankings.isEmpty()) {
            rankingMap.put("department", deptRankings);
        }
        if (regionRankings != null && !regionRankings.isEmpty()) {
            rankingMap.put("region", regionRankings);
        }

        // 合并图表数据
        Map<String, ChartConfig> chartMap = new HashMap<>();
        if (salesDashboard.getCharts() != null) {
            chartMap.putAll(salesDashboard.getCharts());
        }
        if (deptTrendChart != null) {
            chartMap.put("department_trend", deptTrendChart);
        }

        // 5. 规则引擎洞察 (快, <100ms) — LLM 洞察已移至独立端点
        List<AIInsight> aiInsights = new ArrayList<>();
        if (salesDashboard.getAiInsights() != null) {
            aiInsights.addAll(salesDashboard.getAiInsights());
        }
        List<AIInsight> ruleInsights = recommendationService.generateInsightSummary(salesDashboard);
        if (ruleInsights != null) {
            aiInsights.addAll(ruleInsights);
        }

        // 6. 组装最终响应
        return DashboardResponse.builder()
                .kpiCards(salesDashboard.getKpiCards())
                .charts(chartMap)
                .rankings(rankingMap)
                .aiInsights(aiInsights)
                .suggestions(salesDashboard.getSuggestions())
                .lastUpdated(LocalDateTime.now())
                .build();

    }

    @Override
    public List<AIInsight> getDashboardLLMInsights(String factoryId, String period) {
        log.info("获取驾驶舱 LLM 洞察: factoryId={}, period={}", factoryId, period);
        long startTime = System.currentTimeMillis();

        // Resolve actual date range (mirrors getDashboard auto-range logic)
        DateRange range = calculateDateRange(period);
        Long dataCount = salesDataRepository.countByFactoryIdAndDateRange(
                factoryId, range.getStartDate(), range.getEndDate());
        if (dataCount == null || dataCount == 0) {
            DateRange dataRange = getDataDateRange(factoryId);
            if (dataRange != null && dataRange.isValid()) {
                range = dataRange;
            }
        }

        // Read current, caller-scoped facts instead of the presentation cache.
        DashboardResponse dashboard = buildExecutiveDashboard(factoryId, range);
        List<AIInsight> llmInsights = generateAIInsights(factoryId, dashboard, range);

        long elapsed = System.currentTimeMillis() - startTime;
        log.info("LLM 洞察生成完成: factoryId={}, count={}, elapsed={}ms", factoryId, llmInsights.size(), elapsed);
        return llmInsights;
    }

    @Override
    public List<AIInsight> getDashboardLLMInsightsCustomRange(
            String factoryId, LocalDate startDate, LocalDate endDate) {
        log.info("Agent insights custom: factoryId={} range={}..{}", factoryId, startDate, endDate);

        if (agentInsightsClient == null) {
            throw new IllegalStateException("AgentInsightsClient is unavailable");
        }

        try {
            Map<String, Object> resp = agentInsightsClient.fetchInsightsCustom(
                    factoryId, startDate, endDate, null);
            String answer = resp.get("answer") instanceof String ? (String) resp.get("answer") : "";
            String source = resp.get("source") instanceof String ? (String) resp.get("source") : "llm";
            if (answer.isBlank()) {
                return java.util.Collections.emptyList();
            }
            // Degraded responses (budget exhausted / LLM down) map to YELLOW so
            // the UI shows them distinctly from fresh LLM answers.
            String level = "degraded".equals(source) ? "YELLOW" : "INFO";
            String category = "cache".equals(source) ? "AI 分析 (缓存)" : "AI 分析";
            AIInsight insight = AIInsight.builder()
                    .level(level)
                    .category(category)
                    .message(answer)
                    .relatedEntity("range:" + startDate + "~" + endDate)
                    .actionSuggestion(null)
                    .build();
            return java.util.Collections.singletonList(insight);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    // ==================== 自然语言问答 ====================

    @Override
    public NLQueryResponse processQuery(String factoryId, Long userId, NLQueryRequest request) {
        log.info("处理自然语言查询: factoryId={}, userId={}, query={}",
                factoryId, userId, request.getEffectiveQuery());
        long startTime = System.currentTimeMillis();

        // 1. 检查配额 (readOnly query, no transaction needed)
        if (!checkQuota(factoryId)) {
            throw new BusinessException(429, "今日查询配额已用完")
                    .withHint("请明日再试或联系管理员升级套餐");
        }

        // 2. 指代消解 - 解析多轮对话中的指代词（复用 AI Chat 会话记忆能力）
        String resolvedQuery = resolveQueryReferences(request);
        if (!resolvedQuery.equals(request.getEffectiveQuery())) {
            log.info("指代消解: '{}' -> '{}'", request.getEffectiveQuery(), resolvedQuery);
        }

        // 3. 意图识别
        IntentResult intentResult = intentService.recognizeIntent(resolvedQuery);
        log.info("意图识别结果: intent={}, confidence={}", intentResult.getIntent(), intentResult.getConfidence());

        // 4. 处理低置信度情况 - LLM Fallback (HTTP call, outside transaction to avoid holding DB connection)
        if (intentResult.isNeedsLLMFallback()) {
            log.info("触发 LLM Fallback: confidence={}, threshold={}",
                    intentResult.getConfidence(), llmFallbackThreshold);
            Classification classification = tryLLMFallback(factoryId, userId, resolvedQuery, intentResult);
            intentResult = classification.intent();
            if (classification.failureCode() != null) {
                String key = switch (classification.failureCode()) {
                    case "LOCAL_MODEL_BUSY" -> "ai.failure.busy";
                    case "MODEL_TIMEOUT" -> "ai.failure.MINI_TIMEOUT";
                    default -> "ai.failure.unavailable";
                };
                return NLQueryResponse.builder()
                        .parameters(Map.of("failureCode", classification.failureCode()))
                        .responseText(com.cretas.aims.i18n.ErrorMessages.text(key)).build();
            }
        }

        // 5. 根据意图执行查询
        boolean shipmentProfit = ShippedGrossProfitChatQuery.handles(intentResult);
        DateRange range = intentResult.getTimeRange() != null ? intentResult.getTimeRange() : DateRange.thisMonth();
        LocalDate start = range.getStartDate();
        LocalDate end = range.getEndDate();
        boolean usesGoldDailyCoverage = switch (intentResult.getIntent()) {
            case QUERY_SALES_OVERVIEW, QUERY_FINANCE_OVERVIEW -> true;
            default -> false;
        };
        String goldNotice = usesGoldDailyCoverage
                && start != null && end != null && !end.isBefore(start)
                && salesService != null && salesService.servesGoldPrimary(factoryId)
                ? goldDashboardBuilder.emptyPeriodNotice(factoryId, start, end) : null;
        Object data = null;
        boolean financeOverview = intentResult.getIntent() == SmartBIIntent.QUERY_FINANCE_OVERVIEW;
        boolean receivable = intentResult.getIntent() == SmartBIIntent.QUERY_RECEIVABLE;
        // Daily Gold coverage does not describe the current ledger.
        if (goldNotice == null || financeOverview) {
            data = shipmentProfit ? shippedGrossProfitChatQuery.load(factoryId, start, end)
                    : executeIntent(factoryId, intentResult);
        }
        boolean hasData = hasQueryData(data);

        // 6. 生成响应文本
        // FIX BUG #5 (Apr 15 2026): try LLM-summarized analysis first; fall back to template only if LLM fails
        KPICard balance = null;
        String ledgerNotice = null;
        if (financeOverview && data instanceof DashboardResponse dashboard) {
            ledgerNotice = dashboard.getArApAmountNotice();
            if (dashboard.getKpiCards() != null) {
                balance = dashboard.getKpiCards().stream()
                        .filter(card -> card.getArSource() != null).findFirst().orElse(null);
            }
        } else if (receivable && data instanceof List<?> rows && !rows.isEmpty()
                && rows.get(0) instanceof MetricResult metric && metric.getArSource() != null) {
            balance = KPICard.builder().key(metric.getMetricCode()).title(metric.getMetricName())
                    .rawValue(metric.getValue()).value(metric.getFormattedValue()).unit(metric.getUnit())
                    .description(metric.getDescription()).arSource(metric.getArSource()).build();
        }
        String responseText = goldNotice;
        if (balance != null) {
            String amount = balance.getRawValue() == null ? "" : " CNY " + balance.getValue();
            String line = balance.getTitle() + amount + " · " + balance.getDescription();
            responseText = goldNotice == null ? line : goldNotice + "\n" + line;
        }
        if (responseText == null) {
            if (shipmentProfit) {
                // The shipment reader uses null to represent denied access.
                responseText = shippedGrossProfitChatQuery.answer((ShippedGrossProfitDTO) data);
            } else if (!hasData) {
                responseText = ChatReadMessages.text("smartbi.emptyPeriod");
            } else if ((responseText = salesRankingText(intentResult, data, true)) != null) {
                // Fewer rows than the requested top N: the count and the rows are facts, not a model's judgement.
            } else {
                responseText = generateLLMResponseText(factoryId, request.getEffectiveQuery(), intentResult, data);
            }
        }
        if (responseText == null || responseText.isBlank()) {
            responseText = generateResponseText(intentResult, data);
        }

        if (ledgerNotice != null) responseText += "\n" + ledgerNotice;

        // 7. 生成图表配置
        List<ChartConfig> charts = hasData ? generateChartConfig(intentResult, data) : List.of();
        if (!hasData && intentResult.getIntent() == SmartBIIntent.QUERY_COST_ANALYSIS
                && data instanceof ChartConfig chart && chart.getOptions() != null) {
            charts = List.of(chart);
            if (Boolean.TRUE.equals(chart.getOptions().get("amountsHidden"))) {
                responseText = com.cretas.aims.service.smartbi.DashboardPriceProjection.hiddenNotice();
            } else if (chart.getOptions().get("unavailableReason") instanceof String reason) {
                responseText = reason;
            }
        }

        // 8. 生成后续问题建议
        List<String> followUpQuestions = generateFollowUpQuestions(intentResult);

        // 9. 更新对话记忆（复用 AI Chat 会话记忆能力）
        // Never replay a permission-dependent balance from history after a role change.
        boolean privateAnswer = shipmentProfit || receivable || financeOverview;
        if (!privateAnswer) {
            updateConversationMemory(request.getSessionId(), request, intentResult, responseText);
        }

        // 10-11. 保存查询历史 + 记录使用 (transactional writes)
        long elapsed = System.currentTimeMillis() - startTime;
        persistQueryRecord(factoryId, userId, request, intentResult, privateAnswer ? null : responseText, elapsed);

        // 12. 构建响应
        Map<String, Object> parameters = intentResult.getParameters() != null ?
                intentResult.getParameters() : new HashMap<>();
        if (intentResult.getTimeRange() != null) {
            parameters.put("timeRange", intentResult.getTimeRange());
        }

        return NLQueryResponse.builder()
                .data(balance == null ? null : data)
                .responseText(responseText)
                .intent(intentResult.getIntent().getCode())
                .parameters(parameters)
                .charts(charts)
                .followUpQuestions(followUpQuestions)
                .build();
    }

    // Note: no @Transactional needed — saveQueryHistory and recordUsageWithQuery each use
    // repository.save() which auto-commits independently. Try-catch provides error isolation.
    private void persistQueryRecord(String factoryId, Long userId, NLQueryRequest request,
                                       IntentResult intentResult, String responseText, long elapsed) {
        try {
            if (responseText != null) {
                saveQueryHistory(factoryId, userId, request, intentResult, responseText);
            }
            recordUsageWithQuery(factoryId, userId, request.getEffectiveQuery(), intentResult.getIntent().getCode(),
                    0, false, (int) elapsed);
        } catch (Exception e) {
            log.warn("保存查询记录失败 (非关键): {}", e.getMessage());
        }
    }

    // ==================== AI Chat 能力集成方法 ====================

    /**
     * 解析查询中的指代词（复用 ConversationMemoryService）
     *
     * 支持的指代模式：
     * - "这批"、"那批" -> 上一轮提到的批次
     * - "这家"、"那个供应商" -> 上一轮提到的供应商
     * - "这个部门"、"那个区域" -> 上一轮提到的部门/区域
     *
     * @param request 查询请求
     * @return 消解后的查询文本
     */
    private String resolveQueryReferences(NLQueryRequest request) {
        if (!conversationEnabled || conversationMemoryService == null) {
            return request.getEffectiveQuery();
        }

        String sessionId = request.getSessionId();
        if (sessionId == null || sessionId.isEmpty()) {
            return request.getEffectiveQuery();
        }

        try {
            // 调用 AI Chat 的指代消解能力
            String resolved = conversationMemoryService.resolveReference(sessionId, request.getEffectiveQuery());
            return resolved != null ? resolved : request.getEffectiveQuery();
        } catch (Exception e) {
            log.warn("指代消解失败: sessionId={}, error={}", sessionId, e.getMessage());
            return request.getEffectiveQuery();
        }
    }

    private record Classification(IntentResult intent, String failureCode) {}

    /**
     * 尝试 LLM Fallback 意图识别（复用 LlmIntentFallbackClient）
     *
     * 当规则引擎置信度低于阈值时，调用 LLM 进行意图澄清。
     * 参考 AIIntentServiceImpl:1055 的实现。
     *
     * @param factoryId 工厂ID
     * @param userId 用户ID
     * @param query 查询文本
     * @param ruleResult 规则引擎识别结果
     * @return 最终意图识别结果
     */
    private Classification tryLLMFallback(String factoryId, Long userId, String query, IntentResult ruleResult) {
        if (!llmEnabled || llmFallbackClient == null) {
            log.debug("LLM Fallback 未启用或客户端未配置");
            return new Classification(ruleResult, null);
        }

        try {
            // 将 SmartBI 意图转换为 AIIntentConfig 列表
            List<AIIntentConfig> intentConfigs = convertToIntentConfigs(SmartBIIntent.values());

            // 调用 LLM 进行意图分类（参考 AIIntentServiceImpl:1055）
            IntentMatchResult llmResult = llmFallbackClient.classifyIntent(
                    query, intentConfigs, factoryId, userId, null);

            if (!ruleResult.isValid() && llmResult != null && !llmResult.hasMatch()
                    && llmResult.getDecisionTrace() != null
                    && llmResult.getDecisionTrace().get("failureCode") instanceof String code) {
                return new Classification(ruleResult, code);
            }
            if (llmResult != null && llmResult.hasMatch()) {
                log.info("LLM Fallback 成功: intent={}, confidence={}",
                        llmResult.getBestMatch().getIntentCode(), llmResult.getConfidence());

                // 如果 LLM 置信度更高，使用 LLM 结果
                if (llmResult.getConfidence() > ruleResult.getConfidence()) {
                    IntentResult resolved = convertToSmartBIIntentResult(llmResult, query);
                    if (resolved.isValid()) {
                        resolved.setParameters(intentService.extractParameters(query, resolved.getIntent()));
                        resolved.setTimeRange(ruleResult.getTimeRange());
                        resolved.setDimension(ruleResult.getDimension());
                        resolved.setEntities(ruleResult.getEntities());
                        return new Classification(resolved, null);
                    }
                }
            }
        } catch (Exception e) {
            log.error("LLM Fallback 异常: {}", e.getMessage(), e);
            if (!ruleResult.isValid()) {
                return new Classification(ruleResult, "LOCAL_MODEL_UNAVAILABLE");
            }
        }

        return new Classification(ruleResult, null);
    }

    /**
     * 更新对话记忆（复用 ConversationMemoryService）
     *
     * 参考 IntentExecutorServiceImpl:648 的 updateConversationMemory() 实现。
     *
     * @param sessionId 会话ID
     * @param request 查询请求
     * @param intentResult 意图识别结果
     * @param responseText 响应文本
     */
    private void updateConversationMemory(String sessionId, NLQueryRequest request,
                                          IntentResult intentResult, String responseText) {
        if (!conversationEnabled || conversationMemoryService == null) {
            return;
        }

        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }

        try {
            // 记录用户消息
            conversationMemoryService.addMessage(sessionId,
                    ConversationMessage.user(request.getEffectiveQuery()));

            // 记录助手回复
            conversationMemoryService.addMessage(sessionId,
                    ConversationMessage.assistant(responseText, intentResult.getIntent().getCode()));

            // 更新最后意图
            conversationMemoryService.updateLastIntent(sessionId, intentResult.getIntent().getCode());

            log.debug("对话记忆已更新: sessionId={}, intent={}", sessionId, intentResult.getIntent().getCode());
        } catch (Exception e) {
            log.warn("更新对话记忆失败: sessionId={}, error={}", sessionId, e.getMessage());
        }
    }

    /**
     * 将 SmartBIIntent 枚举转换为 AIIntentConfig 列表
     * 用于 LLM Fallback 调用
     */
    private List<AIIntentConfig> convertToIntentConfigs(SmartBIIntent[] intents) {
        List<AIIntentConfig> configs = new ArrayList<>();
        for (SmartBIIntent intent : intents) {
            if (intent == SmartBIIntent.UNKNOWN) {
                continue;
            }
            AIIntentConfig config = AIIntentConfig.builder()
                    .intentCode(intent.getCode())
                    .intentName(intent.getName())
                    .intentCategory(intent.getCategory())
                    .description(switch (intent) {
                        case QUERY_SALES_OVERVIEW -> "查询指定期间全厂的销售总况，包括总营收和账单数，按全厂汇总。";
                        case QUERY_SALES_RANKING -> "查询指定期间按销售员排序的销售业绩、名次或前几名。"
                                + "日期区间是查询范围，查询全厂销售汇总用销售概览。";
                        case QUERY_DEPARTMENT_PERFORMANCE -> "查询明确点名的部门或团队的业绩，或要求按部门分组比较业绩。"
                                + "仅指定期间和销售主题时请选择全厂销售概览。";
                        default -> null;
                    })
                    .build();
            configs.add(config);
        }
        return configs;
    }

    /**
     * 将 AI Chat 的 IntentMatchResult 转换为 SmartBI 的 IntentResult
     */
    private IntentResult convertToSmartBIIntentResult(IntentMatchResult matchResult, String originalQuery) {
        SmartBIIntent intent = SmartBIIntent.fromCode(matchResult.getBestMatch().getIntentCode());

        return IntentResult.builder()
                .intent(intent)
                .confidence(matchResult.getConfidence())
                .originalQuery(originalQuery)
                .needsLLMFallback(false)
                .matchMethod("LLM")
                .build();
    }

    // ==================== 数据下钻 ====================

    @Override
    @Transactional  // 移除 readOnly=true，因为 recordUsage() 需要写入数据库
    public Map<String, Object> processDrillDown(String factoryId, DrillDownRequest request) {
        log.info("处理数据下钻: factoryId={}, dimension={}, filterValue={}",
                factoryId, request.getDimension(), request.getFilterValue());

        Map<String, Object> result = new HashMap<>();
        LocalDate startDate = request.getStartDate();
        LocalDate endDate = request.getEndDate();

        // 使用默认日期范围
        if (startDate == null || endDate == null) {
            DateRange defaultRange = DateRange.thisMonth();
            startDate = defaultRange.getStartDate();
            endDate = defaultRange.getEndDate();
        }

        switch (request.getDimension().toLowerCase()) {
            case "region":
                result = processRegionDrillDown(factoryId, request, startDate, endDate);
                break;

            case "department":
                result = processDepartmentDrillDown(factoryId, request, startDate, endDate);
                break;

            case "product":
                result = processProductDrillDown(factoryId, request, startDate, endDate);
                break;

            case "time":
                result = processTimeDrillDown(factoryId, request, startDate, endDate);
                break;

            case "salesperson":
                result = processSalespersonDrillDown(factoryId, request, startDate, endDate);
                break;

            default:
                throw new BusinessException(400, "不支持的下钻维度: " + request.getDimension())
                        .withHint("请选择支持的下钻维度").withHintTarget("dimension");
        }

        result.put("drillPath", request.getDrillPath());
        result.put("level", request.getLevel());
        result.put("dimension", request.getDimension());

        // 记录使用
        recordUsage(factoryId, null, ActionType.DRILLDOWN.name(), 0, false);

        return result;
    }

    // ==================== 缓存管理 ====================

    @Override
    @Transactional(readOnly = true)
    public Optional<Object> getFromCache(String factoryId, String cacheKey) {
        Optional<SmartBiAnalysisCache> cacheOpt = cacheRepository.findByFactoryIdAndCacheKey(factoryId, cacheKey);

        if (cacheOpt.isEmpty()) {
            return Optional.empty();
        }

        SmartBiAnalysisCache cache = cacheOpt.get();

        // 检查是否过期
        if (cache.isExpired()) {
            log.debug("缓存已过期: factoryId={}, cacheKey={}", factoryId, cacheKey);
            return Optional.empty();
        }

        // 反序列化缓存数据
        try {
            if (cacheKey.startsWith("dashboard:")) {
                DashboardResponse response = objectMapper.readValue(cache.getKpiData(), DashboardResponse.class);
                return Optional.of(response);
            }
            // 其他类型的缓存反序列化
            return Optional.of(cache.getKpiData());
        } catch (JsonProcessingException e) {
            log.error("缓存反序列化失败: factoryId={}, cacheKey={}", factoryId, cacheKey, e);
            return Optional.empty();
        }
    }

    @Override
    @Transactional
    public void saveToCache(String factoryId, String cacheKey, Object data, Duration ttl) {
        log.debug("保存缓存: factoryId={}, cacheKey={}, ttl={}", factoryId, cacheKey, ttl);

        try {
            String jsonData = objectMapper.writeValueAsString(data);
            String analysisType = extractAnalysisTypeFromCacheKey(cacheKey);

            // 查找或创建缓存记录
            //
            // ⚠️ 这里必须用「看得到软删行」的那个查询, 不能用 findByFactoryIdAndCacheKey:
            //    后者被实体上的 @Where(deleted_at IS NULL) 过滤, 而唯一约束 uk_cache_key
            //    看得见软删行 ⇒ 用过滤版会走"新建"分支 → INSERT → 永久撞 duplicate key。
            //    prod 实测该签名近 7 天 2090 次, 是最高频报错。详见 repository 上的注释。
            SmartBiAnalysisCache cache = cacheRepository
                    .findIncludingDeletedByFactoryIdAndCacheKey(factoryId, cacheKey)
                    .orElseGet(() -> SmartBiAnalysisCache.builder()
                            .factoryId(factoryId)
                            .cacheKey(cacheKey)
                            .analysisType(analysisType)
                            .analysisDate(LocalDate.now())
                            .build());

            // 命中的可能是一条被软删的旧行 —— 复活它。缓存行没有审计价值,
            // 而那个键被唯一索引占着, 不复活就只能撞。
            cache.setDeletedAt(null);
            cache.setAnalysisType(analysisType);
            cache.setAnalysisDate(LocalDate.now());
            cache.setKpiData(jsonData);
            cache.setExpiresAt(LocalDateTime.now().plus(ttl));

            cacheRepository.save(cache);
        } catch (JsonProcessingException e) {
            log.error("缓存序列化失败: factoryId={}, cacheKey={}", factoryId, cacheKey, e);
        }
    }

    // ==================== 使用记录 ====================

    @Override
    @Transactional
    public void recordUsage(String factoryId, Long userId, String actionType, int tokenCount, boolean cacheHit) {
        SmartBiUsageRecord record = SmartBiUsageRecord.builder()
                .factoryId(factoryId)
                .userId(userId)
                .actionType(ActionType.valueOf(actionType))
                .tokenCount(tokenCount)
                .cacheHit(cacheHit)
                .success(true)
                .build();

        // 计算费用
        BigDecimal cost = calculateCost(factoryId, tokenCount, cacheHit);
        record.setCostAmount(cost);

        usageRepository.save(record);
    }

    /**
     * 记录查询使用（包含查询详情）
     */
    private void recordUsageWithQuery(String factoryId, Long userId, String queryText,
                                       String intentDetected, int tokenCount, boolean cacheHit,
                                       int responseTimeMs) {
        SmartBiUsageRecord record = SmartBiUsageRecord.builder()
                .factoryId(factoryId)
                .userId(userId)
                .actionType(ActionType.QUERY)
                .queryText(queryText)
                .intentDetected(intentDetected)
                .tokenCount(tokenCount)
                .cacheHit(cacheHit)
                .responseTimeMs(responseTimeMs)
                .success(true)
                .build();

        BigDecimal cost = calculateCost(factoryId, tokenCount, cacheHit);
        record.setCostAmount(cost);

        usageRepository.save(record);
    }

    @Override
    public void recordUnifiedQuery(String factoryId, Long userId, NLQueryRequest request,
                                   String intentCode, String toolName, String responseText, int responseTimeMs) {
        try {
            if (responseText != null && !"report_shipped_gross_profit".equals(toolName)) {
                queryHistoryRepository.save(SmartBiQueryHistory.builder().factoryId(factoryId).userId(userId)
                        .sessionId(request.getSessionId()).queryText(request.getEffectiveQuery())
                        .intent(intentCode).responseText(responseText).build());
            }
            recordUsageWithQuery(factoryId, userId, request.getEffectiveQuery(), intentCode, 0, false, responseTimeMs);
        } catch (Exception e) {
            log.warn("保存查询记录失败 (非关键): {}", e.getMessage());
        }
    }

    // ==================== 配额检查 ====================

    @Override
    @Transactional(readOnly = true)
    public boolean checkQuota(String factoryId) {
        Optional<SmartBiBillingConfig> configOpt = billingRepository.findByFactoryId(factoryId);

        if (configOpt.isEmpty()) {
            // 使用默认配额
            Long todayUsage = usageRepository.countTodayUsage(factoryId, LocalDate.now());
            return todayUsage < DEFAULT_DAILY_QUOTA;
        }

        SmartBiBillingConfig config = configOpt.get();

        if (!config.getIsActive()) {
            return false;
        }

        if (config.isUnlimitedMode()) {
            return true;
        }

        if (config.isQuotaMode()) {
            Long todayUsage = usageRepository.countTodayUsage(factoryId, LocalDate.now());
            return todayUsage < config.getDailyQuota();
        }

        if (config.isPayAsYouGoMode()) {
            // 检查月度费用是否超限
            LocalDateTime monthStart = LocalDate.now().withDayOfMonth(1).atStartOfDay();
            LocalDateTime monthEnd = LocalDateTime.now();
            BigDecimal monthCost = usageRepository.sumCostByPeriod(factoryId, monthStart, monthEnd);
            return monthCost == null || monthCost.compareTo(config.getMonthlyLimit()) < 0;
        }

        return false;
    }

    // ==================== AI 洞察生成 ====================

    @Override
    public List<AIInsight> generateAIInsights(String factoryId, DashboardResponse dashboard) {
        return generateAIInsights(factoryId, dashboard, null);
    }

    private List<AIInsight> generateAIInsights(String factoryId, DashboardResponse dashboard, DateRange range) {
        List<AIInsight> insights = new ArrayList<>();

        if (dashboard == null || dashboard.getKpiCards() == null) {
            return insights;
        }

        boolean canViewPrices = insightPrices != null && insightPrices.current(factoryId);
        // Restricted rules and model inputs use the same explicit set of operating counts.
        List<AIInsight> recommendationInsights = canViewPrices ? recommendationService.generateInsightSummary(dashboard) : List.of();
        if (recommendationInsights != null) {
            insights.addAll(recommendationInsights);
        }

        // 2. LLM 生成洞察（复用 PythonLLMClient）
        if (llmInsightEnabled && pythonLLMClient != null) {
            try {
                List<AIInsight> llmInsights = generateLLMInsights(factoryId, dashboard, range, canViewPrices);
                if (llmInsights != null && !llmInsights.isEmpty()) {
                    insights.addAll(llmInsights);
                    log.info("LLM 洞察生成成功: factoryId={}, count={}", factoryId, llmInsights.size());
                }
            } catch (Exception e) {
                log.warn("LLM 洞察生成失败: factoryId={}, error={}", factoryId, e.getMessage());
            }
        }

        if (!canViewPrices && insights.isEmpty()) {
            return DashboardInsightProjection.rules(dashboard);
        }

        // 3. 去重、限制返回数量，按级别排序
        return insights.stream()
                .distinct()
                .sorted(this::compareInsightLevel)
                .limit(5)
                .collect(Collectors.toList());
    }

    /**
     * 使用 LLM 生成 AI 洞察
     *
     * 调用 PythonLLMClient 分析仪表盘数据，生成 3-5 条关键洞察。
     *
     * @param factoryId 工厂ID
     * @param dashboard 仪表盘数据
     * @return LLM 生成的洞察列表
     */
    private List<AIInsight> generateLLMInsights(String factoryId, DashboardResponse dashboard, DateRange range,
                                                boolean canViewPrices) {
        try {
            // 构建分析提示词
            var counts = DashboardInsightProjection.operatingCounts(dashboard);
            if (!canViewPrices && counts.isEmpty()) {
                return List.of();
            }
            String dataPrompt = canViewPrices
                    ? buildInsightPrompt(dashboard, objectMapper.writeValueAsString(dashboard.getKpiCards()))
                    : "请仅分析以下非金额经营计数，不推测任何价格、金额或成本：\n"
                            + objectMapper.writeValueAsString(counts);
            // 排名里的业务员 / 欠款客户 / 供应商名是已知名字, 换代号再发; 洞察解析前换回; 脱敏不了就不出 LLM 洞察
            LlmEgressRedactor.Result redacted = llmEgressGuard.texts(INSIGHT_EGRESS_SITE, factoryId,
                    canViewPrices ? rankingPartyNames(dashboard) : Map.of(), List.of(dataPrompt));
            if (redacted.refused()) {
                return Collections.emptyList();
            }
            String prompt = redacted.text(0);

            // 系统提示词
            String baseSystemPrompt = "你是一位专业的BI分析师，请基于给定的业务数据生成3-5条关键洞察。\n" +
                    "要求：\n" +
                    "1. 每条洞察包含：level（级别）、category（分类）、message（洞察内容）、relatedEntity（相关实体）、actionSuggestion（建议）\n" +
                    "2. level取值: RED（严重警告）, YELLOW（注意）, GREEN（良好）, INFO（信息）\n" +
                    "3. 优先发现异常和风险（用RED/YELLOW标记）\n" +
                    "4. 提供可操作的行动建议\n" +
                    "5. 返回JSON数组格式：[{\"level\":\"YELLOW\",\"category\":\"销售分析\",\"message\":\"华东区销售增长放缓\",\"relatedEntity\":\"华东区\",\"actionSuggestion\":\"建议加强华东区促销力度\"}]";

            String systemPrompt = AiOutputLanguage.prompt(baseSystemPrompt, RequestLocaleContext.currentLanguage());

            // 调用 LLM — enableThinking(false) 避免 qwen3.5-plus 的 reasoning tokens
            // 撑爆 30s readTimeout (历史事故 2026-04-15: 驾驶舱洞察每次 93s 3x 重试失败)
            ChatCompletionRequest request = ChatCompletionRequest.builder()
                    .messages(List.of(
                            ChatMessage.system(systemPrompt),
                            ChatMessage.user(prompt)
                    ))
                    .temperature(0.3)
                    .maxTokens(1024)
                    .enableThinking(false)
                    .build();

            if (range == null) {
                return requestDashboardInsights(factoryId, request, redacted, null, canViewPrices);
            }
            var identity = PythonAnalysisIdentity.forFactory(factoryId);
            // Include the original prompt in the digest so aliases cannot hide a name change.
            return versionedAiResultCache.reuse("dashboard-insights", identity,
                    List.of(range.getStartDate().toString(), range.getEndDate().toString(),
                            canViewPrices, systemPrompt, dataPrompt, prompt),
                    new TypeReference<List<AIInsight>>() {},
                    () -> requestDashboardInsights(factoryId, request, redacted, identity, canViewPrices));
        } catch (Exception e) {
            log.error("LLM 洞察生成异常: {}", e.getMessage(), e);
        }

        return Collections.emptyList();
    }

    private List<AIInsight> requestDashboardInsights(String factoryId, ChatCompletionRequest request,
                                                     LlmEgressRedactor.Result redacted,
                                                     PythonAnalysisIdentity identity, boolean canViewPrices) {
        if (!checkQuota(factoryId)) {
            return null;
        }
        ChatCompletionResponse response = identity == null
                ? pythonLLMClient.chatCompletion(request)
                : pythonLLMClient.chatCompletionForAnalysis(request, identity);
        if (response == null || !response.isCompleteText()) {
            return null;
        }
        List<AIInsight> insights = parseLLMInsights(redacted.restoreJsonText(response.getContent()));
        if (!canViewPrices && insights.stream().anyMatch(DashboardInsightProjection::hasUnverifiedAmount)) {
            return null;
        }
        return insights.isEmpty() ? null : insights;
    }

    /** 排名表的键说明了名字是谁: salesperson → 人, *customer* / *store* → 客户, *supplier* → 供应商。 */
    static Map<String, LlmEgressRedactor.Party> rankingPartyNames(DashboardResponse dashboard) {
        Map<String, LlmEgressRedactor.Party> names = new LinkedHashMap<>();
        if (dashboard.getRankings() == null) {
            return names;
        }
        dashboard.getRankings().forEach((key, rankings) -> {
            String k = key == null ? "" : key.toLowerCase();
            LlmEgressRedactor.Party party = k.contains("customer") || k.contains("store") || k.contains("dealer")
                    || k.contains("distributor") || k.contains("客户") || k.contains("经销商") || k.contains("门店")
                    ? LlmEgressRedactor.Party.CUSTOMER
                    : k.contains("supplier") || k.contains("vendor") || k.contains("供应商")
                    ? LlmEgressRedactor.Party.SUPPLIER
                    : k.contains("sales") || k.contains("person") || k.contains("employee") || k.contains("operator")
                            || k.contains("员") || k.contains("人")
                    ? LlmEgressRedactor.Party.PERSON : null;
            if (party != null && rankings != null) {
                rankings.forEach(r -> {
                    if (r != null && r.getName() != null && !r.getName().isBlank()) {
                        names.put(r.getName(), party);
                    }
                });
            }
        });
        return names;
    }

    /**
     * 构建 LLM 洞察分析提示词
     */
    private String buildInsightPrompt(DashboardResponse dashboard, String kpiJson) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("请分析以下业务数据并生成洞察：\n\n");

        // KPI 数据
        prompt.append("【KPI指标】\n").append(kpiJson).append("\n\n");

        // 排名数据
        if (dashboard.getRankings() != null && !dashboard.getRankings().isEmpty()) {
            prompt.append("【排名数据】\n");
            new TreeMap<>(dashboard.getRankings()).forEach((key, rankings) -> {
                prompt.append(key).append(": ");
                if (rankings != null && !rankings.isEmpty()) {
                    prompt.append(rankings.stream()
                            .limit(3)
                            .map(r -> r.getName() + "(" + r.getValue() + ")")
                            .collect(Collectors.joining(", ")));
                }
                prompt.append("\n");
            });
        }

        prompt.append("\n请返回JSON数组格式的洞察列表。");
        return prompt.toString();
    }

    /**
     * 解析 LLM 返回的洞察 JSON
     */
    private List<AIInsight> parseLLMInsights(String llmResponse) {
        List<AIInsight> insights = new ArrayList<>();

        try {
            // 提取 JSON 数组（处理可能的 markdown 代码块）
            String jsonContent = llmResponse;
            if (jsonContent.contains("```json")) {
                jsonContent = jsonContent.substring(jsonContent.indexOf("```json") + 7);
                int closeIdx = jsonContent.indexOf("```");
                if (closeIdx < 0) return List.of();
                jsonContent = jsonContent.substring(0, closeIdx);
            } else if (jsonContent.contains("```")) {
                jsonContent = jsonContent.substring(jsonContent.indexOf("```") + 3);
                int closeIdx = jsonContent.indexOf("```");
                if (closeIdx < 0) return List.of();
                jsonContent = jsonContent.substring(0, closeIdx);
            }
            jsonContent = jsonContent.trim();

            // 解析 JSON 数组
            List<Map<String, Object>> insightMaps = objectMapper
                    .readerFor(new TypeReference<List<Map<String, Object>>>() {})
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(jsonContent);

            for (Map<String, Object> map : insightMaps) {
                // AIInsight 字段: level, category, message, relatedEntity, actionSuggestion
                AIInsight insight = AIInsight.builder()
                        .level((String) map.getOrDefault("level", "INFO"))
                        .category((String) map.getOrDefault("category", "LLM_INSIGHT"))
                        .message((String) map.getOrDefault("content",
                                (String) map.getOrDefault("message", "")))
                        .relatedEntity((String) map.getOrDefault("relatedEntity",
                                (String) map.getOrDefault("title", "")))
                        .actionSuggestion((String) map.getOrDefault("actionSuggestion",
                                (String) map.getOrDefault("suggestion", "")))
                        .build();
                if (insight.getMessage() == null || insight.getMessage().isBlank()) return List.of();
                insights.add(insight);
            }
        } catch (Exception e) {
            log.warn("解析 LLM 洞察响应失败: {}", e.getMessage());
            return List.of();
        }

        return insights;
    }

    // ==================== 私有辅助方法 ====================

    /**
     * 构建缓存键
     */
    private String buildCacheKey(String type, String... params) {
        return type + ":" + String.join(":", params);
    }

    /**
     * 从缓存键提取分析类型
     */
    private String extractAnalysisTypeFromCacheKey(String cacheKey) {
        if (cacheKey.startsWith("dashboard:")) {
            return CACHE_TYPE_DASHBOARD;
        } else if (cacheKey.startsWith("sales:")) {
            return CACHE_TYPE_SALES;
        } else if (cacheKey.startsWith("department:")) {
            return CACHE_TYPE_DEPARTMENT;
        } else if (cacheKey.startsWith("region:")) {
            return CACHE_TYPE_REGION;
        } else if (cacheKey.startsWith("finance:")) {
            return CACHE_TYPE_FINANCE;
        }
        return CACHE_TYPE_DASHBOARD;
    }

    /**
     * 计算日期范围
     */
    private DateRange calculateDateRange(String period) {
        switch (period.toLowerCase()) {
            case "today":
                return DateRange.today();
            case "yesterday":
                return DateRange.yesterday();
            case "week":
            case "this_week":
                return DateRange.thisWeek();
            case "last_week":
                return DateRange.lastWeek();
            case "month":
            case "this_month":
                return DateRange.thisMonth();
            case "last_month":
                return DateRange.lastMonth();
            case "quarter":
            case "this_quarter":
                return DateRange.thisQuarter();
            case "year":
            case "this_year":
                return DateRange.thisYear();
            case "last_year":
                return DateRange.lastYear();
            default:
                return DateRange.thisMonth();
        }
    }

    /**
     * 计算缓存 TTL
     */
    private Duration calculateCacheTtl(String period) {
        switch (period.toLowerCase()) {
            case "today":
                return Duration.ofMinutes(15);
            case "week":
            case "this_week":
            case "month":
            case "this_month":
                return Duration.ofHours(1);
            case "quarter":
            case "this_quarter":
            case "year":
            case "this_year":
                return Duration.ofHours(4);
            default:
                return Duration.ofHours(1);
        }
    }

    /**
     * 根据意图执行查询.
     *
     * <p><strong>P6 TECH DEBT — legacy switch-case.</strong> This method hard-codes
     * the routing for ~15 {@link SmartBIIntent} enum cases (sales / finance /
     * department / forecast etc). It does <em>not</em> go through
     * {@link com.cretas.aims.service.IntentExecutorService} and therefore does
     * not participate in the Tool-Skill pipeline. Adding a new intent here
     * requires: (a) extending {@link SmartBIIntent} enum, (b) adding a case
     * branch here, (c) wiring a dedicated analysis Service. The rest of the
     * system (AI Chat, mobile app, CRM etc.) uses Tool-Skill via
     * {@code IntentExecutorService.execute()} and can add intents via a Flyway
     * migration + {@code @Component Tool} class alone.
     *
     * <p>Intent execution remains on the factory SmartBI legacy contract. New
     * capabilities must be added through the shared Tool-Skill registry.
     * <ol>
     *   <li>Convert all 15 legacy handlers (salesService / financeService /
     *       etc) into {@code AbstractBusinessTool} implementations with
     *       {@code @Component} registration</li>
     *   <li>Add Flyway migrations binding each {@link SmartBIIntent} enum code
     *       to its new tool_name in {@code ai_intent_configs}</li>
     *   <li>Replace this method with a single
     *       shared Tool-Skill registry rather than this legacy switch</li>
     *   <li>Delete the {@link SmartBIIntent} enum and this method</li>
     * </ol>
     * Estimated effort: 2-3 weeks, ~2000 LOC touched. Tracked in P6 plan.
     */
    private Object executeIntent(String factoryId, IntentResult intentResult) {
        DateRange range = intentResult.getTimeRange();
        if (range == null) {
            range = DateRange.thisMonth();
        }

        SmartBIIntent intent = intentResult.getIntent();
        LocalDate startDate = range.getStartDate();
        LocalDate endDate = range.getEndDate();

        switch (intent) {
            case QUERY_SALES_OVERVIEW:
                return salesService.getSalesOverview(factoryId, startDate, endDate);

            case QUERY_SALES_RANKING:
                return salesService.getSalespersonRanking(factoryId, startDate, endDate);

            case QUERY_SALES_TREND:
                return salesService.getSalesTrendChart(factoryId, startDate, endDate, "DAY");

            case QUERY_DEPARTMENT_PERFORMANCE:
                return deptService.getDepartmentRanking(factoryId, startDate, endDate);

            case QUERY_REGION_ANALYSIS:
                return regionService.getRegionRanking(factoryId, startDate, endDate);

            case QUERY_FINANCE_OVERVIEW:
                var finance = financeService.getFinanceOverview(factoryId, startDate, endDate);
                return finance == null ? null : com.cretas.aims.service.smartbi.CostStructureChart.attach(
                        finance, financeService.getCostStructureChart(factoryId, startDate, endDate));

            case QUERY_PROFIT_ANALYSIS:
                return financeService.getProfitMetrics(factoryId, startDate, endDate);

            case QUERY_COST_ANALYSIS:
                return financeService.getCostStructureChart(factoryId, startDate, endDate);

            case QUERY_RECEIVABLE:
                return financeService.getReceivableMetrics(factoryId, endDate);

            case QUERY_PRODUCT_ANALYSIS:
                return salesService.getProductRanking(factoryId, startDate, endDate);

            case COMPARE_PERIOD:
                return handlePeriodComparison(factoryId, intentResult);

            case COMPARE_DEPARTMENT:
                return handleDepartmentComparison(factoryId, intentResult, startDate, endDate);

            case COMPARE_REGION:
                return handleRegionComparison(factoryId, intentResult, startDate, endDate);

            case DRILL_DOWN:
                return handleDrillDownIntent(factoryId, intentResult);

            case FORECAST:
                return handleForecastIntent(factoryId, intentResult, startDate, endDate);

            default:
                log.warn("未支持的意图类型: {}", intent);
                throw new BusinessException(400, "暂不支持该查询类型: " + intent.getName())
                        .withHint("请尝试其他查询方式, 或联系管理员添加该查询类型支持");
        }
    }

    /**
     * 处理预测分析意图
     */
    private Object handleForecastIntent(String factoryId, IntentResult intentResult,
                                        LocalDate startDate, LocalDate endDate) {
        if (forecastService == null) {
            throw new BusinessException(503, "预测服务未配置")
                    .withHint("请联系管理员开启预测服务");
        }

        // 默认预测未来7天
        int forecastDays = 7;
        Object forecastDaysParam = intentResult.getParameters() != null ?
                intentResult.getParameters().get("forecastDays") : null;
        if (forecastDaysParam instanceof Number) {
            forecastDays = ((Number) forecastDaysParam).intValue();
        }

        // 获取预测指标类型，默认为销售额
        String metricType = intentResult.getStringParameter("metricType");
        if (metricType == null || metricType.isEmpty()) {
            metricType = "SALES";
        }

        log.info("执行预测分析: factoryId={}, metricType={}, forecastDays={}",
                factoryId, metricType, forecastDays);

        // 调用预测服务
        if ("SALES".equalsIgnoreCase(metricType)) {
            return forecastService.forecastSales(factoryId, startDate, endDate, forecastDays);
        } else {
            return forecastService.forecastMetric(factoryId, metricType, startDate, endDate, forecastDays);
        }
    }

    /**
     * 处理时期对比
     */
    private Object handlePeriodComparison(String factoryId, IntentResult intentResult) {
        // 获取当期和对比期数据
        DateRange currentRange = intentResult.getTimeRange() != null ?
                intentResult.getTimeRange() : DateRange.thisMonth();
        DateRange previousRange = DateRange.lastMonth();

        Map<String, Object> result = new HashMap<>();
        result.put("current", salesService.getSalesOverview(
                factoryId, currentRange.getStartDate(), currentRange.getEndDate()));
        result.put("previous", salesService.getSalesOverview(
                factoryId, previousRange.getStartDate(), previousRange.getEndDate()));
        result.put("currentPeriod", currentRange.getOriginalExpression());
        result.put("previousPeriod", previousRange.getOriginalExpression());

        return result;
    }

    /**
     * 处理部门对比
     */
    private Object handleDepartmentComparison(String factoryId, IntentResult intentResult,
                                               LocalDate startDate, LocalDate endDate) {
        List<String> departments = intentResult.getEntities();
        if (departments == null || departments.isEmpty()) {
            // 返回所有部门排名
            return deptService.getDepartmentRanking(factoryId, startDate, endDate);
        }
        // 返回部门详情对比
        Map<String, Object> result = new HashMap<>();
        for (String dept : departments) {
            result.put(dept, deptService.getDepartmentDetail(factoryId, dept, startDate, endDate));
        }
        return result;
    }

    /**
     * 处理区域对比
     */
    private Object handleRegionComparison(String factoryId, IntentResult intentResult,
                                           LocalDate startDate, LocalDate endDate) {
        List<String> regions = intentResult.getEntities();
        if (regions == null || regions.isEmpty()) {
            return regionService.getRegionRanking(factoryId, startDate, endDate);
        }
        Map<String, Object> result = new HashMap<>();
        for (String region : regions) {
            result.put(region, regionService.getRegionDetail(factoryId, region, startDate, endDate));
        }
        return result;
    }

    /**
     * 处理下钻意图
     */
    private Object handleDrillDownIntent(String factoryId, IntentResult intentResult) {
        String dimension = intentResult.getDimension();
        DateRange range = intentResult.getTimeRange() != null ?
                intentResult.getTimeRange() : DateRange.thisMonth();

        DrillDownRequest request = DrillDownRequest.builder()
                .dimension(dimension != null ? dimension : "region")
                .filterValue(intentResult.getEntities() != null && !intentResult.getEntities().isEmpty() ?
                        intentResult.getEntities().get(0) : null)
                .startDate(range.getStartDate())
                .endDate(range.getEndDate())
                .build();

        return processDrillDown(factoryId, request);
    }

    /**
     * BUG #5 FIX (Apr 15 2026): generate analytical responseText via LLM instead of static template.
     * Returns null on any failure so caller falls back to {@link #generateResponseText}.
     *
     * Performance: ~3-8s LLM round-trip (qwen3.5-plus). Timeout protection inside PythonLLMClient.
     * Quota guard: shares the same daily quota check as insights pipeline.
     */
    private String generateLLMResponseText(String factoryId, String userQuery, IntentResult intentResult, Object data) {
        // Preserve the coverage of legacy profit metrics before asking the model to summarize them.
        if (intentResult.getIntent() == SmartBIIntent.QUERY_PROFIT_ANALYSIS && data instanceof List<?> metrics) {
            String coverageNotice = metrics.stream().filter(MetricResult.class::isInstance).map(MetricResult.class::cast)
                    .filter(metric -> MetricCalculatorService.GROSS_PROFIT.equals(metric.getMetricCode()))
                    .findFirst().map(ChatReadMessages::profitCoverageNotice).orElse(null);
            if (coverageNotice != null) return coverageNotice;
        }
        if (!llmInsightEnabled || pythonLLMClient == null) return null;
        if (data == null) return null;
        if (!checkQuota(factoryId)) return null;

        try {
            // 数据按结构脱敏 (工厂 / 客户 / 人名换代号, 联系方式与备注不发); 脱敏不了回退模板
            LlmEgressRedactor.Result redacted = llmEgressGuard.combined(RESPONSE_TEXT_EGRESS_SITE, factoryId, data,
                    Map.of(), List.of(userQuery == null ? "" : userQuery));
            if (redacted.refused() || redacted.payload() == null) {
                return null;
            }
            String dataJson = redacted.payload();
            userQuery = redacted.text(0);
            // Avoid huge payloads — truncate if needed
            if (dataJson.length() > 6000) {
                dataJson = dataJson.substring(0, 6000) + "...(truncated)";
            }

            String intentName = intentResult.getIntent() != null ? intentResult.getIntent().name() : "UNKNOWN";
            String systemPrompt = "你是食品工厂的 AI 经营助手, 用 60-200 字直接回答经营问题。\n" +
                    "要求:\n" +
                    "1. 引用具体业务数字 (金额/百分比/门店名/菜品名), 不要泛泛而谈\n" +
                    "2. 找出 1-2 个关键发现, 给具体可执行建议\n" +
                    "3. 用口语化中文, 不要 markdown 标题\n" +
                    "4. 数据为空时直接说所问期间无数据; 数据条数少于用户要求时, 如实说明实际有几条并逐条列出, 不要说数据不足\n" +
                    "5. 不要说\"以下是 XX 分析\"这种空话开头\n" +
                    "6. 只用简体中文, 不要出现繁体字";
            String userPrompt = String.format(
                    "用户问: %s\n意图: %s\n数据片段(JSON): %s\n请直接回答。",
                    userQuery, intentName, dataJson
            );

            ChatCompletionRequest request = ChatCompletionRequest.builder()
                    .messages(List.of(
                            ChatMessage.system(systemPrompt),
                            ChatMessage.user(userPrompt)
                    ))
                    .temperature(0.4)
                    .maxTokens(400)
                    .enableThinking(false)
                    .build();

            ChatCompletionResponse response = pythonLLMClient.chatCompletion(request);
            if (response != null && response.getChoices() != null && !response.getChoices().isEmpty()) {
                String content = response.getChoices().get(0).getMessage().getContent();
                if (content != null && !content.isBlank() && content.length() > 30) {
                    if (hasTraditionalOnlyHan(content)) {
                        log.warn("LLM responseText 含繁体字, 回退模板: factoryId={}, intent={}", factoryId, intentName);
                        return null;
                    }
                    log.info("LLM responseText 生成成功: factoryId={}, intent={}, len={}",
                            factoryId, intentName, content.length());
                    String answer = redacted.restore(content.trim());
                    return intentResult.getIntent() == SmartBIIntent.QUERY_PROFIT_ANALYSIS
                            ? ChatReadMessages.text("finance.uploadedProfitAnswer", answer)
                            : answer;
                }
            }
        } catch (Exception e) {
            log.warn("LLM responseText 生成失败, 回退模板: factoryId={}, error={}", factoryId, e.getMessage());
        }
        return null;
    }

    /**
     * True when the text has a Han character outside GB2312 (the simplified-Chinese standard set), i.e. a
     * traditional-only form. Checked on the model text before names are restored.
     */
    static boolean hasTraditionalOnlyHan(String text) {
        if (text == null) return false;
        java.nio.charset.CharsetEncoder gb2312 = java.nio.charset.Charset.forName("GB2312").newEncoder();
        return text.codePoints().anyMatch(cp ->
                Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN
                        && !gb2312.canEncode(new String(Character.toChars(cp))));
    }

    /**
     * Deterministic sales-ranking answer listing the real rows. With {@code onlyWhenShort} it answers only when
     * fewer rows came back than the explicit top N the user asked for; otherwise returns null.
     */
    private static String salesRankingText(IntentResult intentResult, Object data, boolean onlyWhenShort) {
        if (intentResult.getIntent() != SmartBIIntent.QUERY_SALES_RANKING || !(data instanceof List<?> list)) {
            return null;
        }
        List<RankingItem> rows = list.stream().filter(RankingItem.class::isInstance).map(RankingItem.class::cast)
                .toList();
        if (rows.isEmpty()) return null;
        Object requested = intentResult.getParameters() == null ? null : intentResult.getParameters().get("topN");
        int limit = requested instanceof Number n && n.intValue() > 0 ? n.intValue() : rows.size();
        boolean shortOfRequest = rows.size() < limit;
        if (onlyWhenShort && !shortOfRequest) return null;
        List<String> items = new ArrayList<>();
        for (int i = 0; i < rows.size() && i < limit; i++) {
            RankingItem row = rows.get(i);
            items.add(ChatReadMessages.text("smartbi.salesRanking.item",
                    String.valueOf(row.getRank() != null ? row.getRank() : i + 1),
                    row.getName() == null ? "" : row.getName(),
                    row.getValue() == null ? "" : String.format("%,.2f", row.getValue())).trim());
        }
        String period = intentResult.getTimeRange() != null && intentResult.getTimeRange().getOriginalExpression() != null
                ? intentResult.getTimeRange().getOriginalExpression() : "本月";
        String joined = String.join("；", items);
        return shortOfRequest
                ? ChatReadMessages.text("smartbi.salesRanking.short", period, String.valueOf(rows.size()), joined)
                : ChatReadMessages.text("smartbi.salesRanking.list", period, joined);
    }

    private static boolean hasQueryData(Object data) {
        return switch (data) {
            case null -> false;
            case ChartConfig chart -> hasQueryData(chart.getData());
            case DashboardResponse dashboard -> hasQueryData(dashboard.getKpiCards())
                    || hasQueryData(dashboard.getCharts()) || hasQueryData(dashboard.getRankings());
            case ForecastResult forecast -> hasQueryData(forecast.getForecastPoints());
            case Map<?, ?> map -> {
                if (map.containsKey("drillPath")) {
                    yield hasQueryData(map.get("data")) || hasQueryData(map.get("chart"));
                }
                // Comparison labels describe the requested periods without supplying query results.
                yield map.values().stream().filter(value -> !(value instanceof CharSequence))
                        .anyMatch(SmartBIServiceImpl::hasQueryData);
            }
            case Collection<?> rows -> rows.stream().anyMatch(Objects::nonNull);
            default -> true;
        };
    }

    /**
     * 生成响应文本
     */
    private String generateResponseText(IntentResult intentResult, Object data) {
        SmartBIIntent intent = intentResult.getIntent();
        DateRange range = intentResult.getTimeRange();
        String periodDesc = range != null ? range.getOriginalExpression() : "本月";

        // 根据意图类型生成不同的响应文本
        switch (intent) {
            case QUERY_SALES_OVERVIEW:
                if (data instanceof DashboardResponse dashboard && dashboard.getKpiCards() != null) {
                    String figures = dashboard.getKpiCards().stream()
                            .filter(Objects::nonNull)
                            .filter(card -> card.getRawValue() != null && card.getValue() != null
                                    && card.getUnit() != null && card.getTitle() != null)
                            .map(card -> card.getTitle() + " " + card.getValue()
                                    + (card.getValue().endsWith(card.getUnit()) ? "" : card.getUnit()))
                            .collect(Collectors.joining("，"));
                    if (!figures.isEmpty()) {
                        return String.format("%s的销售概览：%s。", periodDesc, figures);
                    }
                }
                return String.format("以下是%s的销售概览数据：", periodDesc);

            case QUERY_SALES_RANKING:
                String ranked = salesRankingText(intentResult, data, false);
                return ranked != null ? ranked : String.format("以下是%s的销售员排名：", periodDesc);

            case QUERY_SALES_TREND:
                return String.format("以下是%s的销售趋势分析：", periodDesc);

            case QUERY_DEPARTMENT_PERFORMANCE:
                return String.format("以下是%s各部门的业绩表现：", periodDesc);

            case QUERY_REGION_ANALYSIS:
                return String.format("以下是%s各区域的销售分析：", periodDesc);

            case QUERY_FINANCE_OVERVIEW:
                return String.format("以下是%s的财务概览：", periodDesc);

            case QUERY_PROFIT_ANALYSIS:
                return ChatReadMessages.text("finance.uploadedProfitSummary", periodDesc);


            case COMPARE_PERIOD:
                return "以下是环比/同比对比分析结果：";

            case COMPARE_DEPARTMENT:
                return "以下是部门对比分析结果：";

            case COMPARE_REGION:
                return "以下是区域对比分析结果：";

            default:
                return "以下是查询结果：";
        }
    }

    /**
     * 生成图表配置
     */
    private List<ChartConfig> generateChartConfig(IntentResult intentResult, Object data) {
        List<ChartConfig> charts = new ArrayList<>();

        // 如果数据本身包含图表，直接返回
        if (data instanceof DashboardResponse) {
            DashboardResponse dashboard = (DashboardResponse) data;
            if (dashboard.getCharts() != null) {
                return new ArrayList<>(dashboard.getCharts().values());
            }
        }

        if (data instanceof ChartConfig) {
            charts.add((ChartConfig) data);
            return charts;
        }

        // 根据意图类型生成默认图表
        SmartBIIntent intent = intentResult.getIntent();
        if (intent.isQueryIntent() && data instanceof List<?> rows) {
            // 生成排名类图表; 没有行数据的图是空壳, 不返回
            List<Map<String, Object>> points = new ArrayList<>();
            for (Object row : rows) {
                if (row instanceof RankingItem item && item.getName() != null && item.getValue() != null) {
                    Map<String, Object> point = new LinkedHashMap<>();
                    point.put("name", item.getName());
                    point.put("value", item.getValue());
                    points.add(point);
                }
            }
            if (!points.isEmpty()) {
                charts.add(ChartConfig.builder()
                        .chartType("BAR")
                        .title(intent.getName())
                        .xAxisField("name")
                        .yAxisField("value")
                        .data(points)
                        .build());
            }
        }

        return charts;
    }

    /**
     * 生成后续问题建议
     */
    private List<String> generateFollowUpQuestions(IntentResult intentResult) {
        List<String> questions = new ArrayList<>();
        SmartBIIntent intent = intentResult.getIntent();

        switch (intent) {
            case QUERY_SALES_OVERVIEW:
                questions.add("各部门的销售情况如何？");
                questions.add("哪个销售员表现最好？");
                questions.add("和上月相比增长了多少？");
                break;

            case QUERY_SALES_RANKING:
                questions.add("第一名的详细数据是什么？");
                questions.add("按部门分组看排名");
                questions.add("最近的销售趋势如何？");
                break;

            case QUERY_DEPARTMENT_PERFORMANCE:
                questions.add("哪个部门完成率最低？");
                questions.add("部门之间的对比如何？");
                questions.add("人均产出是多少？");
                break;

            case QUERY_REGION_ANALYSIS:
                questions.add("华东区域的详细数据");
                questions.add("各省份的销售排名");
                questions.add("哪个区域增长最快？");
                break;

            default:
                questions.add("查看销售概览");
                questions.add("查看部门业绩");
                questions.add("查看区域分析");
        }

        return questions.stream().limit(3).collect(Collectors.toList());
    }

    /**
     * 保存查询历史
     */
    private void saveQueryHistory(String factoryId, Long userId, NLQueryRequest request,
                                   IntentResult intentResult, String responseText) {
        try {
            SmartBiQueryHistory history = SmartBiQueryHistory.builder()
                    .factoryId(factoryId)
                    .userId(userId)
                    .sessionId(request.getSessionId())
                    .queryText(request.getEffectiveQuery())
                    .intent(intentResult.getIntent().getCode())
                    .parameters(objectMapper.writeValueAsString(intentResult.getParameters()))
                    .context(request.getContext() != null ?
                            objectMapper.writeValueAsString(request.getContext()) : null)
                    .responseText(responseText)
                    .build();

            queryHistoryRepository.save(history);
        } catch (JsonProcessingException e) {
            log.error("保存查询历史失败", e);
        }
    }

    /**
     * 计算费用
     */
    private BigDecimal calculateCost(String factoryId, int tokenCount, boolean cacheHit) {
        if (cacheHit) {
            return BigDecimal.ZERO;
        }

        Optional<SmartBiBillingConfig> configOpt = billingRepository.findByFactoryId(factoryId);
        if (configOpt.isEmpty()) {
            return BigDecimal.ZERO;
        }

        SmartBiBillingConfig config = configOpt.get();
        if (config.isUnlimitedMode()) {
            return BigDecimal.ZERO;
        }

        return config.getPricePerQuery();
    }

    /**
     * 处理区域下钻
     */
    private Map<String, Object> processRegionDrillDown(String factoryId, DrillDownRequest request,
                                                         LocalDate startDate, LocalDate endDate) {
        Map<String, Object> result = new HashMap<>();

        if (request.getFilterValue() == null || request.getFilterValue().isEmpty()) {
            // 第一层：大区
            result.put("data", regionService.getRegionRanking(factoryId, startDate, endDate));
            result.put("nextLevel", "province");
        } else if (request.getLevel() == null || request.getLevel() <= 1) {
            // 第二层：省份
            result.put("data", regionService.getProvinceRanking(
                    factoryId, request.getFilterValue(), startDate, endDate));
            result.put("nextLevel", "city");
        } else {
            // 第三层：城市
            result.put("data", regionService.getCityRanking(
                    factoryId, request.getFilterValue(), startDate, endDate));
            result.put("nextLevel", null);
        }

        return result;
    }

    /**
     * 处理部门下钻
     */
    private Map<String, Object> processDepartmentDrillDown(String factoryId, DrillDownRequest request,
                                                             LocalDate startDate, LocalDate endDate) {
        Map<String, Object> result = new HashMap<>();

        if (request.getFilterValue() == null || request.getFilterValue().isEmpty()) {
            // 第一层：部门
            result.put("data", deptService.getDepartmentRanking(factoryId, startDate, endDate));
            result.put("nextLevel", "salesperson");
        } else {
            // 第二层：部门详情（包含销售员）
            result.put("data", deptService.getDepartmentDetail(
                    factoryId, request.getFilterValue(), startDate, endDate));
            result.put("nextLevel", null);
        }

        return result;
    }

    /**
     * 处理产品下钻
     */
    private Map<String, Object> processProductDrillDown(String factoryId, DrillDownRequest request,
                                                          LocalDate startDate, LocalDate endDate) {
        Map<String, Object> result = new HashMap<>();

        // 产品排名
        result.put("data", salesService.getProductRanking(factoryId, startDate, endDate));
        result.put("chart", salesService.getProductDistributionChart(factoryId, startDate, endDate));
        result.put("nextLevel", null);

        return result;
    }

    /**
     * 处理时间下钻
     */
    private Map<String, Object> processTimeDrillDown(String factoryId, DrillDownRequest request,
                                                       LocalDate startDate, LocalDate endDate) {
        Map<String, Object> result = new HashMap<>();

        String period = "DAY";
        if (request.getLevel() != null) {
            switch (request.getLevel()) {
                case 1:
                    period = "MONTH";
                    break;
                case 2:
                    period = "WEEK";
                    break;
                default:
                    period = "DAY";
            }
        }

        result.put("data", salesService.getSalesTrendChart(factoryId, startDate, endDate, period));
        result.put("period", period);

        return result;
    }

    /**
     * 处理销售员下钻
     */
    private Map<String, Object> processSalespersonDrillDown(String factoryId, DrillDownRequest request,
                                                              LocalDate startDate, LocalDate endDate) {
        Map<String, Object> result = new HashMap<>();

        if (request.getFilterValue() == null || request.getFilterValue().isEmpty()) {
            result.put("data", salesService.getSalespersonRanking(factoryId, startDate, endDate));
        } else {
            result.put("data", salesService.getSalespersonMetrics(
                    factoryId, request.getFilterValue(), startDate, endDate));
        }

        return result;
    }

    /**
     * 比较洞察级别（用于排序）
     */
    private int compareInsightLevel(AIInsight a, AIInsight b) {
        Map<String, Integer> levelOrder = Map.of(
                "RED", 0,
                "YELLOW", 1,
                "GREEN", 2,
                "INFO", 3
        );
        int orderA = levelOrder.getOrDefault(a.getLevel(), 4);
        int orderB = levelOrder.getOrDefault(b.getLevel(), 4);
        return Integer.compare(orderA, orderB);
    }

    // ==================== 数据日期范围检测 ====================

    @Override
    @Transactional(readOnly = true)
    public DateRange getDataDateRange(String factoryId) {
        log.debug("检测数据日期范围: factoryId={}", factoryId);

        try {
            Object result = salesDataRepository.findDateRangeByFactoryId(factoryId);
            log.debug("查询结果类型: {}, 值: {}", result != null ? result.getClass().getName() : "null", result);

            if (result == null) {
                log.debug("未找到销售数据日期范围: factoryId={}", factoryId);
                return null;
            }

            // 处理不同的返回格式
            LocalDate minDate = null;
            LocalDate maxDate = null;

            if (result instanceof Object[]) {
                Object[] dateRange = (Object[]) result;
                log.debug("Object[] 长度: {}", dateRange.length);

                // 检查是否为嵌套数组 [[minDate, maxDate]]
                if (dateRange.length == 1 && dateRange[0] instanceof Object[]) {
                    Object[] innerArray = (Object[]) dateRange[0];
                    log.debug("嵌套 Object[] 长度: {}", innerArray.length);
                    if (innerArray.length >= 2 && innerArray[0] != null && innerArray[1] != null) {
                        minDate = convertToLocalDate(innerArray[0]);
                        maxDate = convertToLocalDate(innerArray[1]);
                    }
                } else if (dateRange.length >= 2 && dateRange[0] != null && dateRange[1] != null) {
                    // 直接 [minDate, maxDate] 格式
                    minDate = convertToLocalDate(dateRange[0]);
                    maxDate = convertToLocalDate(dateRange[1]);
                }
            } else if (result instanceof java.util.List) {
                // JPA 可能返回 List<Object[]>
                java.util.List<?> list = (java.util.List<?>) result;
                if (!list.isEmpty()) {
                    Object first = list.get(0);
                    if (first instanceof Object[]) {
                        Object[] dateRange = (Object[]) first;
                        if (dateRange.length >= 2 && dateRange[0] != null && dateRange[1] != null) {
                            minDate = convertToLocalDate(dateRange[0]);
                            maxDate = convertToLocalDate(dateRange[1]);
                        }
                    }
                }
            }

            if (minDate == null || maxDate == null) {
                log.debug("未找到有效的日期范围: factoryId={}", factoryId);
                return null;
            }

            log.info("检测到数据日期范围: factoryId={}, minDate={}, maxDate={}", factoryId, minDate, maxDate);

            return DateRange.builder()
                    .startDate(minDate)
                    .endDate(maxDate)
                    .granularity(DateRange.custom(minDate, maxDate).getGranularity())
                    .originalExpression("数据范围 " + minDate + " 至 " + maxDate)
                    .relative(false)
                    .build();
        } catch (Exception e) {
            log.error("检测数据日期范围失败: factoryId={}, error={}", factoryId, e.getMessage(), e);
            return null;
        }
    }

    /**
     * 将数据库返回的日期对象转换为 LocalDate
     */
    private LocalDate convertToLocalDate(Object dateObj) {
        if (dateObj == null) return null;
        if (dateObj instanceof LocalDate) return (LocalDate) dateObj;
        if (dateObj instanceof java.sql.Date) return ((java.sql.Date) dateObj).toLocalDate();
        if (dateObj instanceof java.util.Date) {
            return ((java.util.Date) dateObj).toInstant().atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        }
        log.warn("未知的日期类型: {}", dateObj.getClass().getName());
        return null;
    }
}
