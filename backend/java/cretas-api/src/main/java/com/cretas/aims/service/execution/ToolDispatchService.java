package com.cretas.aims.service.execution;

import static com.cretas.aims.utils.IntentLogPrivacy.intentInputSummary;

import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.intent.IntentPreprocessor;

import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.ToolReadAccess;
import com.cretas.aims.ai.client.RoutedLlmClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.ToolParameterGroups;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.controller.finance.PaymentWritePermission;
import com.cretas.aims.ai.tool.impl.hr.LeaveRequestWithdrawTool;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.LegacyToolMigrationRegistry;
import com.cretas.aims.ai.tool.gateway.PreviewStateRecheck;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionResult;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.ai.tool.impl.foodsafety.BatchTraceByCustomerDateTool;
import com.cretas.aims.ai.tool.impl.material.MaterialExpiringAlertTool;
import com.cretas.aims.ai.tool.impl.report.ReportBatchYieldRankTool;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.config.BusinessQueryPhrases;
import com.cretas.aims.config.NamedReadPhrases;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.dev.faultinjection.ToolExecutionFaultInjector;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.ai.PreprocessedQuery;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.calibration.CorrectionRecord;
import com.cretas.aims.entity.calibration.ToolCallRecord;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.util.ErrorSanitizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Tool 调度服务
 *
 * 负责直接 Tool 执行、Tool 预览、参数提取（LLM + 规则学习）、
 * 冗余检查、重试 + CRITIC 纠错循环。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ToolDispatchService {
    @Autowired
    private com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview configurationAssistant;
    @Autowired
    private WriteConversationAdmission writeConversationAdmission;
    @Autowired
    private PaymentWritePermission paymentWritePermission;
    @Autowired
    private com.cretas.aims.service.intent.ControlledPurchaseTaskExecutionService controlledPurchase;

    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;
    private final RoutedLlmClient dashScopeClient;

    /** 参数抽取发给模型前脱敏; 单测直接 new 本类时用默认实例。 */
    @Autowired
    private com.cretas.aims.service.consent.LlmEgressGuard llmEgressGuard =
            com.cretas.aims.service.consent.LlmEgressGuard.standalone();

    @Value("${ai.read.unsupported-conditions.enabled:true}")
    private boolean unsupportedConditionsEnabled = true;
    private static final String UNSUPPORTED_CONDITIONS = "unsupportedConditions";
    private static final Map<String, Object> UNSUPPORTED_CONDITIONS_PROPERTY = Map.of(
            "type", "array", "items", Map.of("type", "string"),
            "description", "用户明确提出、把结果限定到其中一部分、而本工具其他字段无法表达的筛选条件，例如某条产线、某个仓库、某个客户或某个产品；照抄用户原话。"
                    + "仅说明查什么的对象、指标或报表名称不是筛选条件，填到 querySubject。限定范围的条件即使也出现在 querySubject 中，仍要列在这里。没有这类条件或全部可表达时返回空数组。");
    /**
     * 抽参合同里和 unsupportedConditions 成对的字段: 用户这次「查什么」(查询对象 / 指标 / 报表名称)。
     * 它只用来把查询主题和限定结果范围的条件分开 (RW-STATS-EXTRACT-1211), 不是工具参数: 不进执行参数, 也不进规则学习。
     */
    static final String QUERY_SUBJECT = "querySubject";
    private static final Map<String, Object> QUERY_SUBJECT_PROPERTY = Map.of(
            "type", "string",
            "description", "用户这次要查的对象、指标或报表名称（查什么数据）：去掉全部筛选条件后照抄用户原话。它说明查的是什么，不限定结果范围。");
    /** 读工具新路径上没能判出「有没有本工具表达不了的条件」时的回答: 不执行查询 (失败即关)。 */
    static final String UNSUPPORTED_CHECK_UNAVAILABLE =
            "暂时没能确认这句话里的筛选条件本查询是否都支持，没有执行查询。请稍后再试。";
    private static final java.util.Set<String> GUARDED_OPTIONAL_TOOLS = java.util.Set.of(
            "quality_stats_query", "report_production", "material_low_stock_alert", "production_progress_dashboard",
            "production_plan_open_list", "report_kpi",
            "income_statement_query", "balance_sheet_query", "cashflow_statement_query",
            "report_sales", "report_finance", "report_inventory");

    // Extraction-only when the business schema has no week field. Never make a numbered
    // week look like the relative period "week" by extending the executable enum.
    static final Map<String, Object> WEEK_FILTER = Map.of("type", "string",
            "description", "仅当用户明确指定带编号的周次（如 W41、week 41、第41周）时按原文填写，不要改为相对周期或默认周期。"
                    + "本周、这周、上周、下周、近一周、最近7天等相对时间由已有时间参数处理，绝不填入 week。未指定编号周次时省略此字段。");

    // Only budget an otherwise absent extraction for a possible ISO week number.
    // Numeric evidence is not a classification (a batch number can overlap). Only the
    // model can assign the week field. Include embedded digits, e.g. alphanumeric IDs.
    private static boolean mayNeedWeekExtraction(String input) {
        if (input == null) return false;
        // Already resolved calendar days are not unbound numbers. Keep the rest
        // of the utterance intact so a date cannot hide a separate week.
        for (var day : com.cretas.aims.service.FormRelativeDateResolver.findAll(
                input, LlmParameterGrounding.relativeDateToday())) {
            input = input.replace(day.phrase(), " ");
        }
        int number = 0;
        for (int i = 0; i < input.length(); i++) {
            int digit = Character.digit(input.charAt(i), 10);
            if (digit >= 0) {
                number = Math.min(54, number * 10 + digit);
            } else {
                if (number > 0 && number <= 53) return true;
                number = 0;
            }
        }
        return (number > 0 && number <= 53) || LlmParameterGrounding.numberMentions(input).stream()
                .map(LlmParameterGrounding.Evidence::value)
                .anyMatch(n -> n.signum() > 0 && n.scale() <= 0 && n.compareTo(java.math.BigDecimal.valueOf(53)) <= 0);
    }

    private static List<String> unsupportedPeriods(Map<String, Object> schema, Map<String, Object> arguments) {
        Map<?, ?> properties = ReadTurnParameters.properties(schema);
        List<String> unsupported = new ArrayList<>();
        for (String key : List.of("week", "period", "startDate", "endDate")) {
            Object value = arguments.get(key);
            if (isBlankParam(value)) continue;
            if (!(properties.get(key) instanceof Map<?, ?> field)
                    || (field.get("enum") instanceof Collection<?> allowed && !allowed.contains(value))) {
                unsupported.add(String.valueOf(value));
            }
        }
        return unsupported;
    }

    static final String PARAM_EGRESS_SITE = "tool-param-extraction";
    private static final java.util.Set<String> ROW_SCOPED_READ_TOOLS = java.util.Set.of(
            "income_statement_query", "balance_sheet_query", "cashflow_statement_query", "report_cost_trend_analysis",
            "lineage_query", "production_demand_query", "report_shipped_gross_profit");
    private static final java.time.ZoneId PURCHASE_FACTORY_ZONE = java.time.ZoneId.of("Asia/Shanghai");
    private java.time.Clock purchaseQueryClock = java.time.Clock.system(PURCHASE_FACTORY_ZONE);

    private java.time.Clock receiptClock = java.time.Clock.systemDefaultZone();

    /**
     * B609: 共享预处理里的相对日期 (没说时间的默认最近 N 天、原话里的「最近 / 昨天 / 上周」) 按工厂时区的「今天」换算,
     * 不用服务器日期。时区取工厂设置 ({@code FactorySettings.timezone}, 建厂默认 Asia/Shanghai); 没有设置行时
     * 才用服务器时区 (与改前一致); 配了但无效 = 明确拒绝, 不猜一个时区出数。
     */
    static final String FACTORY_ZONE_INVALID = "工厂时区设置无效，无法换算查询日期，请在工厂设置里改成有效时区后重试。";
    @Autowired(required = false)
    private com.cretas.aims.repository.FactorySettingsRepository factorySettingsRepository;
    private java.time.Clock factoryDateClock = java.time.Clock.systemDefaultZone();

    /** @throws java.time.DateTimeException 工厂设置里的时区无效 */
    java.time.LocalDateTime factoryNow(String factoryId) {
        String timezone = factorySettingsRepository == null || factoryId == null ? null
                : factorySettingsRepository.findByFactoryId(factoryId)
                        .map(com.cretas.aims.entity.FactorySettings::getTimezone).orElse(null);
        return java.time.LocalDateTime.now(timezone == null || timezone.isBlank()
                ? factoryDateClock : factoryDateClock.withZone(java.time.ZoneId.of(timezone.trim())));
    }

    /** 条件文字里的相对时间只用于判「条件是否已被日期参数带走」; 时区无效时的明确拒绝在取时间范围处 (FACTORY_ZONE_INVALID), 这里退回服务器时间。 */
    java.time.LocalDateTime factoryNowOrServer(String factoryId) {
        try {
            return factoryNow(factoryId);
        } catch (java.time.DateTimeException invalidFactoryZone) {
            return java.time.LocalDateTime.now(factoryDateClock);
        }
    }

    /**
     * 原话里的相对时间按工厂当地时间重算 (识别管线 / 短语直达给的预处理结果是按服务器时间算的)。
     * 重算不出范围时 (预处理服务没接) 用预处理结果原样。
     */
    private TimeNormalizationRules.TimeRange factoryLocalTimeRange(PreprocessedQuery pq, String userInput, String factoryId) {
        TimeNormalizationRules.TimeRange preprocessed = pq.getPrimaryTimeRange();
        if (queryPreprocessorService == null || userInput == null || userInput.isBlank()) {
            return preprocessed;
        }
        PreprocessedQuery local = queryPreprocessorService.preprocessRulesOnly(userInput, factoryNow(factoryId));
        TimeNormalizationRules.TimeRange range = local == null ? null : local.getPrimaryTimeRange();
        return range != null && range.isValid() ? range : preprocessed;
    }
    private final ToolCallRedundancyService redundancyService;
    private final SelfCorrectionService selfCorrectionService;
    private final CorrectionAgentService correctionAgentService;
    private final ExternalVerifierService externalVerifierService;
    private final ToolResultValidatorService toolResultValidatorService;
    private final ParameterExtractionLearningService parameterExtractionLearningService;

    @Autowired(required = false)
    private PreviewTokenService previewTokenService;

    /** LLM 抽出的客户 / 产品 / 员工等名字到本厂主数据落地 (LlmParameterGrounding 规则 3); 没装配时不做这一条。 */
    @Autowired(required = false)
    private com.cretas.aims.service.entity.FactoryEntityResolver factoryEntityResolver;

    /** 实体名落地范围: 工具的读写 (只读工具才可解析到停用对象) + 是否是新建该种实体的工具。 */
    private LlmParameterGrounding.EntityScope entityScope(String factoryId, ToolExecutor tool) {
        return LlmParameterGrounding.EntityScope.of(factoryEntityResolver, factoryId, tool.getToolName(),
                tool.getAccessMode() == ToolExecutor.AccessMode.READ);
    }

    /** 预览追问开参数收集会话用 (见 {@link #openPreviewQuestionSession}); 没有它时预览追问照旧、只是没人接答案。 */
    @Autowired(required = false)
    private ConversationService conversationService;

    /**
     * 短语直达 / 显式意图分支 (matchResult == null) 没经过识别管线的预处理, 「这个批次」「上个月」
     * 到不了工具。这里补跑同样的<b>规则</b>步骤 (时间归一 + 会话指代), 不调大模型。见 {@link #shortcutPreprocess}。
     */
    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private com.cretas.aims.service.QueryPreprocessorService queryPreprocessorService;

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private com.cretas.aims.service.ConversationMemoryService conversationMemoryService;

    // W0 write-guard (intent-w0) — SITE B. This is the direct-Tool execution choke point reached
    // by the main execute() ToolDirect branch AND by executeWithExplicitIntent. The guard blocks a
    // write tool (polymorphic getActionType() WRITE/UPDATE/DELETE) unless previewOnly or confirmed.
    // It is NOT conditioned on forceExecute (defense-in-depth even though Site A also guards the
    // explicit path) — a misroute to a write tool cannot silently execute here.
    @Autowired
    private com.cretas.aims.ai.tool.WriteGuardService writeGuardService;

    // W9 红线 (AI-RBAC 系统性收口) — SITE B: central RBAC enforce for sensitive write tools whose
    // controllers carry @RequirePermission. The legacy tool.requiresPermission()/hasPermission() check
    // below only covers the ~47 tools that override those (default false → vast majority skipped),
    // so customer_delete / order_delete / finance_invoice_approve / transfer_approve / user_* etc.
    // had ZERO AI-path RBAC. This enforcer uses the same PermissionService matrix as HTTP (fail-closed).
    @Autowired
    private com.cretas.aims.ai.tool.ToolRbacEnforcer toolRbacEnforcer;

    // 一线角色 AI 写操作开放名单 (owner 2026-10-06: 先收窄, 管理端可开放)。执行与预览两个入口都问它,
    // 未开放的写操作连确认卡都不出。required=true: 生产上由 Spring 保证接上; 只有裸构造的单测里为 null。
    @Autowired
    private com.cretas.aims.service.intent.FrontlineAiWriteGrantService frontlineWriteGrants;

    /**
     * F5 fault-injection hook (optional). Bean exists only under
     * {@code dev-fault-injection} Spring profile; remains {@code null} in prod.
     * When active, {@link #executeWithTool} throws RuntimeException for tool
     * names listed in {@code MOCK_TOOL_THROW} env var (comma-separated).
     */
    @Autowired(required = false)
    private ToolExecutionFaultInjector toolExecutionFaultInjector;

    @Autowired
    private ToolExecutionGateway toolExecutionGateway;

    @Autowired
    private com.cretas.aims.ai.tool.gateway.ToolRuntimeRegistry toolRuntimeRegistry;

    @Autowired
    private LegacyToolMigrationRegistry legacyToolMigrationRegistry;

    @Autowired
    private AuthenticatedToolPrincipalFactory authenticatedToolPrincipalFactory;

    @Value("${cretas.ai.tool-gateway.intent-dispatch-migration.enabled:false}")
    private boolean intentDispatchGatewayMigrationEnabled;

    // ==================== 公开方法 ====================

    private Optional<IntentExecuteResponse> paymentModuleDenial(ToolExecutor tool, String factoryId, Long userId) {
        return PaymentWritePermission.moduleFor(tool.getToolName())
                .flatMap(rule -> paymentWritePermission.moduleDenial(rule, factoryId, userId));
    }

    /**
     * 使用 Tool 执行意图
     */
    public IntentExecuteResponse executeWithTool(ToolExecutor tool, String factoryId,
                                                  IntentExecuteRequest request,
                                                  AIIntentConfig intent,
                                                  Long userId, String userRole,
                                                  IntentMatchResult matchResult) {
        return executeWithTool(tool, factoryId, request, intent, userId, userRole, matchResult, null);
    }

    private IntentExecuteResponse executeWithTool(ToolExecutor tool, String factoryId,
                                                   IntentExecuteRequest request,
                                                   AIIntentConfig intent,
                                                   Long userId, String userRole,
                                                   IntentMatchResult matchResult,
                                                   ToolReadAccess replayAccess) {
        if (tool != null && tool.getAccessMode() == ToolExecutor.AccessMode.WRITE) {
            var denied = writeConversationAdmission.check(tool, factoryId, userId, intent);
            if (denied.isPresent()) return IntentExecuteResponse.builder().status("NO_PERMISSION")
                    .message(denied.get()).formattedText(denied.get()).executedAt(LocalDateTime.now()).build();
            var moduleDenied = paymentModuleDenial(tool, factoryId, userId);
            if (moduleDenied.isPresent()) return moduleDenied.get();
        }
        // 深层外发 (抽参、纠错、选工具、消歧…) 不带工厂参数: 按本次路径上认定的工厂脱敏 —— 平台账号替某厂
        // 操作时也按那家工厂的保密产品名换代号 (Steve 2026-10-29, LlmEgressGuard.analysing)
        try (var egressFactory = com.cretas.aims.service.consent.LlmEgressGuard.analysing(factoryId)) {
            if (request != null) {
                request.setReadTurnSnapshot(null);
                request.setReadTurnNotices(null);
            }
            IntentExecuteResponse response = executeWithToolInScope(
                    tool, factoryId, request, intent, userId, userRole, matchResult, replayAccess);
            attachReadQuery(request, response);
            attachReadNotices(request, response, tool);
            return response;
        }
    }

    // ==================== INTENT-DISTILL D1: 只读参数来源与分页 ====================

    /**
     * 本轮来源: 请求 context、本轮原话的状态 / 分页、(上一步已放好的) 本轮原话时间。原话要分页而工具不支持分页时,
     * 直接返回明确的拒绝, 不执行。原话点名了工具不支持的口径时按支持的口径执行, 回复开头说明 (Steve 口径 6)。
     */
    private IntentExecuteResponse prepareReadTurn(ToolExecutor tool, AIIntentConfig intent,
                                                  IntentExecuteRequest request, String userInputToUse,
                                                  Map<String, Object> params,
                                                  Map<String, ReadTurnParameters.Source> sources,
                                                  java.util.Set<String> doNotInherit) {
        Map<String, Object> schema = tool.getParametersSchema();
        Map<?, ?> properties = ReadTurnParameters.properties(schema);
        boolean replay = request.getContext() != null
                && Boolean.TRUE.equals(request.getContext().get(ReadPaginationSupport.REPLAY_KEY));
        if (replay) {
            // 服务端翻页重放: 条件全部来自上一轮已执行的参数, 页码由服务端算出; 不再从旧原话里重新读页码
            String pageKey = ReadTurnParameters.pageKey(properties);
            properties.keySet().forEach(k -> {
                if (k instanceof String key && params.get(key) != null) {
                    sources.put(key, key.equals(pageKey) ? ReadTurnParameters.Source.SERVER_PAGE
                            : ReadTurnParameters.Source.INHERITED);
                }
            });
            return null;
        }
        if (com.cretas.aims.ai.tool.OwnFactoryDataOnlyGuard.refuses(tool.getToolName(), request.getUserInput())) {
            return readTurnRefusal(intent, com.cretas.aims.ai.tool.OwnFactoryDataOnlyGuard.STATUS, com.cretas.aims.ai.tool.OwnFactoryDataOnlyGuard.MESSAGE);
        }
        if (request.getContext() != null) {
            request.getContext().keySet().forEach(key -> {
                if (properties.containsKey(key) && params.get(key) != null) {
                    sources.put(key, ReadTurnParameters.Source.CURRENT_TURN);
                }
            });
        }
        if (params.get(com.cretas.aims.ai.tool.TimeRangeFilter.SAID) != null) {
            for (String key : List.of("startDate", "endDate")) {
                if (properties.containsKey(key) && params.get(key) != null) {
                    sources.put(key, ReadTurnParameters.Source.CURRENT_TURN);
                }
            }
        }

        String capability = intent != null && intent.getIntentName() != null ? intent.getIntentName() : tool.getToolName();
        Optional<com.cretas.aims.ai.tool.UnsupportedOptionGuard.Substitution> unsupported =
                com.cretas.aims.ai.tool.UnsupportedOptionGuard.check(schema, request.getUserInput());
        if (unsupported.isPresent()) {
            // Steve 2026-11-12 口径 6: 说明「暂时只能按金额排」, 同时给出按金额的结果 (不再整轮拒绝)
            com.cretas.aims.ai.tool.UnsupportedOptionGuard.Substitution sub = unsupported.get();
            params.put(sub.parameter(), sub.appliedValue());
            sources.put(sub.parameter(), ReadTurnParameters.Source.CURRENT_TURN);
            Map<String, Object> fields = new java.util.LinkedHashMap<>();
            fields.put("parameter", sub.parameter());
            fields.put("requested", sub.requestedValue());
            fields.put("requestedLabel", sub.requestedLabel());
            fields.put("applied", sub.appliedValue());
            fields.put("appliedLabel", sub.appliedLabel());
            addReadNotice(request, com.cretas.aims.ai.tool.ReadReplyNotices.notice(
                    com.cretas.aims.ai.tool.ReadReplyNotices.UNSUPPORTED_OPTION, sub.notice(capability), fields));
        }

        Map<String, Object> statusProperty = com.cretas.aims.ai.tool.StatusFilter.statusProperty(schema);
        if (statusProperty != null && params.get("status") == null) {
            try {
                com.cretas.aims.ai.tool.StatusFilter.fromSentence(statusProperty, userInputToUse)
                        .ifPresent(code -> {
                            params.put("status", code);
                            sources.put("status", ReadTurnParameters.Source.CURRENT_TURN);
                        });
            } catch (RuntimeException unrecognizedStatus) {
                // 说了状态却认不出: 不拿上一轮的状态顶替, 交给工具按原话报同一个错
                doNotInherit.add("status");
            }
        }

        ReadTurnParameters.PageWords words = ReadTurnParameters.pageWords(request.getUserInput());
        if (words.mentioned()) {
            String pageKey = ReadTurnParameters.pageKey(properties);
            String sizeKey = ReadTurnParameters.sizeKey(properties);
            if ((words.page() != null && pageKey == null) || (words.size() != null && sizeKey == null)) {
                return readTurnRefusal(intent, "PAGINATION_REFUSED", "「" + capability + "」不支持"
                        + (words.page() != null ? "按页码查看" : "指定每页条数") + "；未执行查询。");
            }
            String outOfRange = words.page() == null ? null : boundViolation(properties.get(pageKey), words.page(), "页码");
            if (outOfRange == null && words.size() != null) {
                outOfRange = boundViolation(properties.get(sizeKey), words.size(), "每页条数");
            }
            if (outOfRange != null) return readTurnRefusal(intent, "PAGINATION_REFUSED", outOfRange + "；未执行查询。");
            if (words.page() != null) {
                params.put(pageKey, words.page());
                sources.put(pageKey, ReadTurnParameters.Source.CURRENT_TURN);
            }
            if (words.size() != null) {
                params.put(sizeKey, words.size());
                sources.put(sizeKey, ReadTurnParameters.Source.CURRENT_TURN);
            }
        }
        return null;
    }

    /** 模型 / 学习规则不写页码与每页条数 (程序按本轮原话或服务端翻页绑定); 其余抽到的键记为本轮来源。 */
    private static Map<String, Object> withoutModelPaging(Map<String, Object> extracted,
                                                          Map<String, ReadTurnParameters.Source> sources) {
        if (extracted == null || extracted.isEmpty()) return extracted == null ? new HashMap<>() : extracted;
        Map<String, Object> kept = new HashMap<>();
        extracted.forEach((key, value) -> {
            if (key == null || ReadTurnParameters.isPagingKey(key)) return;
            kept.put(key, value);
            sources.putIfAbsent(key, ReadTurnParameters.Source.CURRENT_TURN);
        });
        return kept;
    }

    /** @return false = 工厂时区设置无效, 默认时间窗口换算不了 (调用方明确拒绝, 不执行查询)。 */
    private boolean completeReadTurn(ToolExecutor tool, AIIntentConfig intent, String factoryId, Long userId,
                                     IntentExecuteRequest request, Map<String, Object> params,
                                     Map<String, ReadTurnParameters.Source> sources, java.util.Set<String> doNotInherit) {
        Map<?, ?> properties = ReadTurnParameters.properties(tool.getParametersSchema());
        if (properties.isEmpty() || intent == null) return true;
        boolean replay = request.getContext() != null
                && Boolean.TRUE.equals(request.getContext().get(ReadPaginationSupport.REPLAY_KEY));
        if (!replay && conversationMemoryService != null && request.getSessionId() != null
                && !request.getSessionId().isBlank() && userId != null) {
            try {
                Optional<ReadTurnParameters.Snapshot> previous = ReadTurnParameters.latest(
                        conversationMemoryService.getContext(request.getSessionId()), factoryId, userId,
                        LocalDateTime.now());
                java.util.Set<String> inherited = ReadTurnParameters.inherit(params, sources, properties,
                        previous.orElse(null), intent.getIntentCode(), tool.getToolName(), doNotInherit);
                if (inherited.contains("startDate") && inherited.contains("endDate")) {
                    params.put(com.cretas.aims.ai.tool.TimeRangeFilter.SAID,
                            params.get("startDate") + "~" + params.get("endDate"));
                }
                if (!inherited.isEmpty()) {
                    log.info("只读续句沿用同一目标的已确认条件: intent={}, keys={}", intent.getIntentCode(), inherited);
                }
            } catch (RuntimeException memoryUnavailable) {
                // 读不到会话记忆 = 不沿用 (按本轮原话执行), 不阻断查询
                log.warn("只读续句读取会话记忆失败, 不沿用旧条件: {}", memoryUnavailable.getClass().getSimpleName());
            }
        }
        // 模型抽参不许把被替换的口径改回做不到的那个 (工具会直接报错, 用户拿不到最接近的结果)
        if (request.getReadTurnNotices() != null) {
            for (Map<String, Object> notice : request.getReadTurnNotices()) {
                if (com.cretas.aims.ai.tool.ReadReplyNotices.UNSUPPORTED_OPTION.equals(notice.get("kind"))
                        && notice.get("parameter") instanceof String key) {
                    params.put(key, notice.get("applied"));
                }
            }
        }
        if (!replay) {
            try {
                applyDefaultRecentDays(factoryId, tool.getParametersSchema(), properties, request, params, sources);
            } catch (java.time.DateTimeException invalidFactoryZone) {
                return false;
            }
            applyDefaultPageSize(properties, params, sources);
        }
        ReadTurnParameters.markDefaults(params, sources, properties);
        request.setReadTurnSnapshot(ReadTurnParameters.snapshot(
                intent.getIntentCode(), tool.getToolName(), request.getUserInput(), params, sources, properties));
        return true;
    }

    /** Steve 口径 7: 只读列表默认每页 20 条 (本轮没说、也没沿用时; 不超过工具声明的上限)。 */
    static final int DEFAULT_READ_PAGE_SIZE = 20;

    private static void applyDefaultPageSize(Map<?, ?> properties, Map<String, Object> params,
                                             Map<String, ReadTurnParameters.Source> sources) {
        String sizeKey = ReadTurnParameters.sizeKey(properties);
        if (sizeKey == null || params.get(sizeKey) != null) return;
        int size = DEFAULT_READ_PAGE_SIZE;
        if (properties.get(sizeKey) instanceof Map<?, ?> field && field.get("maximum") instanceof Number max) {
            size = (int) Math.min(size, max.longValue());
        }
        params.put(sizeKey, size);
        sources.put(sizeKey, ReadTurnParameters.Source.DEFAULT);
    }

    /**
     * Steve 口径 1: 没说时间 → 按工具声明的默认最近 N 天查 ({@link com.cretas.aims.ai.tool.TimeRangeFilter#DEFAULT_RECENT_DAYS}),
     * 回复开头写明。只对声明了这个默认、且真的按 startDate/endDate 过滤的工具生效。
     */
    private void applyDefaultRecentDays(String factoryId, Map<String, Object> schema, Map<?, ?> properties,
                                        IntentExecuteRequest request, Map<String, Object> params,
                                        Map<String, ReadTurnParameters.Source> sources) {
        Integer days = com.cretas.aims.ai.tool.TimeRangeFilter.defaultRecentDays(schema);
        if (days == null || !properties.containsKey("startDate") || !properties.containsKey("endDate")
                || !blank(params.get("startDate")) || !blank(params.get("endDate"))) {
            return;
        }
        java.time.LocalDate to = factoryNow(factoryId).toLocalDate();   // 工厂当地的今天 (B609), 不是服务器日期
        java.time.LocalDate from = to.minusDays(days - 1L);
        params.put("startDate", from.toString());
        params.put("endDate", to.toString());
        // 与原话时间同一个标记: 结果按这段时间标 APPLIED, 0 条时回复点名时间
        params.put(com.cretas.aims.ai.tool.TimeRangeFilter.SAID, from + "~" + to);
        sources.put("startDate", ReadTurnParameters.Source.DEFAULT);
        sources.put("endDate", ReadTurnParameters.Source.DEFAULT);
        // 工具据此在默认窗口 0 条时放宽到最近有数据的一段 (用户明确说的时间不放宽)
        params.put(com.cretas.aims.ai.tool.TimeRangeFilter.DEFAULT_WINDOW, Boolean.TRUE);
        addReadNotice(request, com.cretas.aims.ai.tool.ReadReplyNotices.notice(
                com.cretas.aims.ai.tool.ReadReplyNotices.DEFAULT_TIME_RANGE,
                "没说时间，按最近 " + days + " 天（" + from + " 至 " + to + "）查询。",
                Map.of("days", days, "from", from.toString(), "to", to.toString())));
    }

    private static boolean blank(Object value) {
        return value == null || (value instanceof String s && s.isBlank());
    }

    private static void addReadNotice(IntentExecuteRequest request, Map<String, Object> notice) {
        if (request.getReadTurnNotices() == null) request.setReadTurnNotices(new java.util.ArrayList<>());
        request.getReadTurnNotices().add(notice);
    }

    /**
     * 成功的只读执行: 本轮用的默认 / 替换的口径 / 多于一页时的总条数, 进 metadata.readNotices 并加在回复开头。
     */
    private static void attachReadNotices(IntentExecuteRequest request, IntentExecuteResponse response, ToolExecutor tool) {
        if (request == null || response == null || request.getReadTurnSnapshot() == null
                || !("SUCCESS".equals(response.getStatus()) || "COMPLETED".equals(response.getStatus()))) {
            return;
        }
        List<Map<String, Object>> notices = new java.util.ArrayList<>();
        if (request.getReadTurnNotices() != null) notices.addAll(request.getReadTurnNotices());
        Map<String, Object> paged = pagedNotice(response, ReadPaginationSupport.pageBase(tool));
        if (paged != null) notices.add(paged);
        if (notices.isEmpty()) return;
        Map<String, Object> metadata = response.getMetadata() == null
                ? new HashMap<>() : new HashMap<>(response.getMetadata());
        metadata.put(com.cretas.aims.ai.tool.ReadReplyNotices.METADATA_KEY, notices);
        response.setMetadata(metadata);
        List<String> texts = com.cretas.aims.ai.tool.ReadReplyNotices.texts(metadata);
        response.setMessage(com.cretas.aims.ai.tool.ReadReplyNotices.prefix(response.getMessage(), texts));
        response.setFormattedText(com.cretas.aims.ai.tool.ReadReplyNotices.prefix(response.getFormattedText(), texts));
    }

    /** Steve 口径 7: 结果多于一页时写明总条数与本页范围; 工具结果里拿不到总数时不写 (不猜)。 */
    private static Map<String, Object> pagedNotice(IntentExecuteResponse response, Integer base) {
        var pageInfo = response.getReadPage();
        if (pageInfo == null || base == null) return null;
        Object inner = TimeRangeFilter.toolResultOf(response.getResultData());
        if (inner instanceof Map<?, ?> map && !hasTotal(map) && map.get("data") instanceof Map<?, ?> nested) {
            inner = nested;
        }
        if (!(inner instanceof Map<?, ?> data)) return null;
        Long total = null;
        for (String key : List.of("total", "totalElements", "totalCount")) {
            if (data.get(key) instanceof Number n) {
                total = n.longValue();
                break;
            }
        }
        int size = pageInfo.size();
        long page = (long) pageInfo.page() - base + 1;
        if (total == null || page < 1 || total <= page * size) return null;
        long first = (page - 1) * size + 1;
        long last = Math.min(total, page * size);
        return com.cretas.aims.ai.tool.ReadReplyNotices.notice(
                com.cretas.aims.ai.tool.ReadReplyNotices.PAGED_RESULT,
                com.cretas.aims.i18n.ChatReadMessages.text("page.rows", total, first, last, size),
                Map.of("total", total, "page", page, "size", size));
    }

    private static boolean hasTotal(Map<?, ?> map) {
        return map.containsKey("total") || map.containsKey("totalElements") || map.containsKey("totalCount");
    }

    private static String boundViolation(Object definition, int value, String label) {
        if (!(definition instanceof Map<?, ?> field)) return null;
        if (field.get("minimum") instanceof Number min && value < min.longValue()) {
            return label + "不能小于 " + min.longValue();
        }
        if (field.get("maximum") instanceof Number max && value > max.longValue()) {
            return label + "最多 " + max.longValue();
        }
        return null;
    }

    // A confirmed schema mismatch can be retried against a different read source.
    // Ordinary slot questions and failed condition checks must stay on this turn.
    private static IntentExecuteResponse unsupportedReadFilter(AIIntentConfig intent, List<String> unsupported) {
        IntentExecuteResponse response = readTurnRefusal(intent, "NEED_MORE_INFO", "暂不支持按「"
                + String.join("、", unsupported) + "」筛选。可以去掉这些条件后再查询。");
        response.setResultData(Map.of("unsupportedReadFilter", true));
        return response;
    }

    private static IntentExecuteResponse readTurnRefusal(AIIntentConfig intent, String status, String message) {
        if ("PAGINATION_REFUSED".equals(status)) message = ReadPaginationSupport.publicRefusalMessage(message);
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent != null ? intent.getIntentCode() : null)
                .intentName(intent != null ? intent.getIntentName() : null)
                .intentCategory(intent != null ? intent.getIntentCategory() : null)
                .status(status)
                .aiMode("READ")
                .message(message)
                .formattedText(message)
                .executedAt(LocalDateTime.now())
                .build();
    }

    /** 成功的只读执行: 每个最终参数的值与来源进响应 metadata.readQuery (两个入口据此写会话记忆)。 */
    private static void attachReadQuery(IntentExecuteRequest request, IntentExecuteResponse response) {
        if (request == null || response == null || request.getReadTurnSnapshot() == null
                || !("SUCCESS".equals(response.getStatus()) || "COMPLETED".equals(response.getStatus()))) {
            return;
        }
        Map<String, Object> metadata = response.getMetadata() == null
                ? new HashMap<>() : new HashMap<>(response.getMetadata());
        metadata.put(ReadTurnParameters.METADATA_KEY, request.getReadTurnSnapshot());
        response.setMetadata(metadata);
    }

    private IntentExecuteResponse executeWithToolInScope(ToolExecutor tool, String factoryId,
                                                  IntentExecuteRequest request,
                                                  AIIntentConfig intent,
                                                  Long userId, String userRole,
                                                  IntentMatchResult matchResult,
                                                  ToolReadAccess replayAccess) {
        try {
            // Request identity must be checked before parameter extraction or cache lookup.
            // A cached supplier result is subject to the same boundary as a fresh Tool call.
            // 身份门 + 功能开关与澄清候选共用一份判定 (ToolExecutionAdmission), 候选不许比这里放得宽。
            if (ToolExecutionAdmission.supplierIdentityRefused(tool, intent, factoryId, userId)) {
                return admissionRefusalResponse(tool, intent, factoryId, ToolExecutionAdmission.Refusal.SUPPLIER_IDENTITY);
            }

            IntentExecuteResponse frontlineDenied = frontlineWriteDenied(tool, factoryId, intent, userRole);
            if (frontlineDenied != null) {
                return frontlineDenied;
            }

            // previewOnly is a hard no-write contract. If the tool has no explicit safe preview,
            // fail closed here instead of falling through to the normal execute() path.
            if (Boolean.TRUE.equals(request.getPreviewOnly()) && !tool.supportsPreview()) {
                log.warn("Tool preview unsupported; execution blocked: tool={}, intentCode={}",
                        tool.getToolName(), intent != null ? intent.getIntentCode() : null);
                return IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent != null ? intent.getIntentCode() : null)
                        .intentName(intent != null ? intent.getIntentName() : null)
                        .intentCategory(intent != null ? intent.getIntentCategory() : null)
                        .status("PREVIEW_UNSUPPORTED")
                        .message("该工具不支持安全预览，未执行任何操作。")
                        .formattedText("该工具不支持安全预览，未执行任何操作。")
                        .executedAt(LocalDateTime.now())
                        .build();
            }

            // P1 读写分块 §4.4 (SITE B 兜底): 咨询 tab (mode=READ) 路由到写工具/写意图 → 不执行,
            // 返回跳转提示卡。confirm() 二阶段构造的内部请求不带 mode, 不受影响。
            if ("READ".equalsIgnoreCase(request.getMode())
                    && (writeGuardService.isWriteTool(tool)
                        || (intent != null && writeGuardService.isWriteIntent(intent)))) {
                log.info("READ 模式拦截写工具 (tool-dispatch): tool={}", tool.getToolName());
                return IntentTurnSharedSteps.readModeWriteBlockedResponse(intent);
            }

            // W0 write-guard (intent-w0) — SITE B: block a write tool unless safely previewed or confirmed.
            // Runs BEFORE the role-permission check so a misroute to a destructive operation cannot
            // silently execute. NOT conditioned on forceExecute (the multi-intent bypass flag).
            // The bound AIIntentConfig is available here (Site B only) — add a curated-sensitivity
            // backstop so HIGH/CRITICAL write intents (e.g. PROCESSING_WORKER_ASSIGN) are blocked even
            // if the tool-NAME heuristic misses the verb. Sites C/D/E/F lack the bound intent and rely
            // on the expanded WRITE_SUFFIXES list.
            if (tool instanceof LeaveRequestWithdrawTool withdrawal
                    && withdrawal.conflictingSubject(factoryId, request.getContext(), userId)) {
                return withdrawalSubjectRefused(intent);
            }
            Map<String, Object> wgCtx = TrustedExecutionContext.merge(
                    request.getContext(), factoryId, userId, userRole);
            if ((writeGuardService.isWriteTool(tool)
                    || (intent != null && writeGuardService.isWriteIntent(intent)))
                    && !Boolean.TRUE.equals(request.getPreviewOnly())
                    && !writeGuardService.isConfirmed(wgCtx)) {
                log.info("W0 write-guard (tool-dispatch): blocked write tool {} (confirmed=false)", tool.getToolName());
                return IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent != null ? intent.getIntentCode() : null)
                        .status("WRITE_CONFIRM_REQUIRED")
                        .message("该操作会写入/修改数据，执行前需要确认。")
                        .requiresApproval(true)
                        // P1 读写分块: 确认卡属写路径, 显式标记 aiMode
                        .aiMode("WRITE")
                        .executedAt(java.time.LocalDateTime.now())
                        .build();
            }

            // 1. 权限检查 (legacy 角色串判定)。
            // 2026-07-24 修: 声明了 getRequiredPermissions() 的工具跳过本检查, 交给
            // 下方 W9 enforcer 按权限矩阵判定 — 此前 8 个工具的 hasPermission()
            // 无条件 false (本意是"逼调用方走权限码"), 但本检查先于 enforcer 执行,
            // 导致 3 个原料只读查询对所有角色全拒 (超管也拒), 4 个写工具的
            // confirm 终点被拦死。仅保留给只有 legacy 角色逻辑的旧工具。
            // 规则只有一份, 在 ToolPermissionChain —— Skill 路径也问它 (2026-10-06)。
            IntentExecuteResponse legacyRoleRefused = legacyRoleDeniedResponse(tool, intent, userRole);
            if (legacyRoleRefused != null) {
                return legacyRoleRefused;
            }

            // 1.4. W9 红线 (AI-RBAC) — SITE B: central enforce. Covers sensitive write tools that do NOT
            // override requiresPermission() (the legacy check above misses them). Uses the same
            // PermissionService matrix as controller @RequirePermission (fail-closed). Preview admission runs
            // in executeToolPreviewBody for both preview entries.
            if (!Boolean.TRUE.equals(request.getPreviewOnly())) {
                ToolRbacEnforcer.Decision rbac = toolRbacEnforcer.check(tool, wgCtx);
                if (!rbac.isAllowed()) {
                    log.warn("W9 AI-RBAC (tool-dispatch): denied tool={}, requiredAny={}",
                            tool.getToolName(), rbac.getRequiredPermissions());
                    return IntentExecuteResponse.builder()
                            .intentRecognized(true)
                            .intentCode(intent.getIntentCode())
                            .intentName(intent.getIntentName())
                            .intentCategory(intent.getIntentCategory())
                            .status("PERMISSION_DENIED")
                            .message(rbac.getMessage())
                            .formattedText(rbac.getMessage())
                            .executedAt(LocalDateTime.now())
                            .build();
                }
                // Preview checks its data scope in executeToolPreviewBody before reading the switch.
                if (ToolExecutionAdmission.toolDisabled(toolRegistry, factoryId, tool.getToolName())) {
                    return admissionRefusalResponse(tool, intent, factoryId, ToolExecutionAdmission.Refusal.TOOL_DISABLED);
                }
            }

            // The process-local confirmation marker exists only long enough for W0 and RBAC to
            // inspect it. Never serialize or forward it to a Tool; keep the separate legacy
            // business parameter confirmed=true for tools that still require that second check.
            boolean boundConfirmation = writeGuardService.isConfirmed(request.getContext());
            request.setContext(com.cretas.aims.ai.tool.WriteGuardService
                    .withoutServerConfirmationMarker(request.getContext()));

            // 1.5. 预览模式（不支持预览的请求已在上方 fail closed）
            if (Boolean.TRUE.equals(request.getPreviewOnly())) {
                log.info("Tool preview 模式: tool={}, intentCode={}", tool.getToolName(), intent.getIntentCode());
                // 供应商身份 / 一线 / 旧逐工具角色检查已通过，预览本体再验权限和开关
                return executeToolPreviewBody(tool, factoryId, request, intent, userId, userRole);
            }

            // A claimed preview is already the approved command. Do not resolve references or
            // extract new parameters from the synthetic confirmation text after this boundary.
            boolean writeOperation = writeGuardService.isWriteTool(tool)
                    || writeGuardService.isWriteIntent(intent);
            // 2. 构建 ToolCall
            boolean writeOnPriceReplay = replayAccess != null && writeOperation;
            if (writeOnPriceReplay
                    || com.cretas.aims.service.intent.PurchaseTaskGrantService.CANONICAL_TOOL.equals(tool.getToolName())) {
                return IntentExecuteResponse.builder().status("WRITE_CONFIRM_REQUIRED")
                        .message(writeOnPriceReplay ? "当前查询无法按已更新的金额权限重新读取。"
                                : "采购草稿必须通过预览卡的服务端确认入口执行，未创建采购单")
                        .intentCode(intent.getIntentCode()).aiMode("WRITE").build();
            }
            Map<String, Object> params = TrustedExecutionContext.merge(
                    request.getContext(), factoryId, userId, userRole);

            Map<String, Object> parametersSchema = tool.getParametersSchema();
            boolean structuredDates = parametersSchema != null && Boolean.TRUE.equals(parametersSchema.get(STRUCTURED_DATES));
            String userInputToUse = request.getUserInput();
            if (!structuredDates && matchResult != null && matchResult.getPreprocessedQuery() != null) {
                PreprocessedQuery pq = matchResult.getPreprocessedQuery();
                if (pq.getFinalQuery() != null && !pq.getFinalQuery().isEmpty()) {
                    userInputToUse = pq.getFinalQuery();
                    log.info("使用预处理后的查询: '{}' -> '{}'", intentInputSummary(request.getUserInput()), intentInputSummary(userInputToUse));
                }
            }
            if (!boundConfirmation) {
                params.put("userInput", userInputToUse);
                // 预处理会把「上月」等换成日期区间; 工具要判「和上月比」这类说法时读原话
                if (request.getUserInput() != null) {
                    params.put("originalUserInput", request.getUserInput());
                }
            }
            params.put("intentCode", intent.getIntentCode());

            // The purchase page already carries the dates actually used by the preceding page.
            boolean purchaseList = "purchase_order_list".equals(tool.getToolName());
            boolean purchaseListReplay = !writeOperation && purchaseList && request.isServerPaginationReplay();

            // 2.5. 从预处理结果中提取解析的引用
            // 识别分支带着管线的预处理结果; 短语直达 / 显式意图分支没有, 补跑规则预处理 (ERP-S6-10 同因):
            // 以前那条分支上「这个批次」「上个月」直接丢了, 同一句话走哪条分支结果不同。
            PreprocessedQuery preprocessed = structuredDates || boundConfirmation || purchaseListReplay ? null
                    : matchResult != null && matchResult.getPreprocessedQuery() != null
                    ? matchResult.getPreprocessedQuery()
                    : shortcutPreprocess(request, factoryId, userId);
            String normalizedPeriod = null;
            // B678: 临期窗口 / 声明报表期间 / 销售单日历范围的「今天」= 工厂时区的今天 (B609 同一 factoryNow), 不是服务器日期
            LocalDate factoryToday;
            try {
                factoryToday = factoryNow(factoryId).toLocalDate();
            } catch (java.time.DateTimeException invalidFactoryZone) {
                return readTurnRefusal(intent, "FAILED", FACTORY_ZONE_INVALID);
            }
            boolean expiryWindowBound = !boundConfirmation && tool instanceof MaterialExpiringAlertTool
                    && MaterialExpiringAlertTool.applyFutureExpiryWindow(params, request.getUserInput(), factoryToday);
            String originalInput = request.getUserInput();
            if (!structuredDates && !boundConfirmation && !writeOperation && !purchaseListReplay) {
                try {
                    var explicitPeriod = TimeRangeFilter.explicitDeclaredPeriod(parametersSchema, originalInput, factoryToday);
                    if (explicitPeriod != null) {
                        normalizedPeriod = explicitPeriod.getStartDate() + "~" + explicitPeriod.getEndDate();
                    }
                } catch (java.time.format.DateTimeParseException invalidPeriod) {
                    String code = "period.invalid";
                    var refusal = readTurnRefusal(intent, "FAILED", com.cretas.aims.i18n.ChatReadMessages.text(code));
                    refusal.setAuditFailureCode(code);
                    return refusal;
                }
            }
            ReportBatchYieldRankTool lossAnomalyTool = !writeOperation && !boundConfirmation
                    && "REPORT_BATCH_YIELD_RANK".equals(intent.getIntentCode())
                    && tool instanceof ReportBatchYieldRankTool candidate ? candidate : null;
            var explicitLossWindow = lossAnomalyTool == null
                    ? null : PhraseShortcutEligibility.explicitLossAnomalyWindow(originalInput);
            Optional<String> receiptDate = !writeOperation && !boundConfirmation
                    && "material_batch_query".equals(tool.getToolName())
                    ? BusinessQueryPhrases.materialReceiptDate(originalInput) : Optional.empty();
            boolean datedBatch = receiptDate.isPresent();
            if (datedBatch) {
                if (Boolean.TRUE.equals(params.get(ReadPaginationSupport.REPLAY_KEY))) {
                    if (blank(params.get("startDate")) || blank(params.get("endDate"))) {
                        return readTurnRefusal(intent, "PAGINATION_REFUSED", "缺少上次入库日期范围，请重新查询。");
                    }
                } else {
                    try {
                        var window = TimeRangeFilter.orderRangeFromSentence(receiptDate.get(), LocalDate.now(receiptClock));
                        params.put("startDate", window.getStartDate().toString());
                        params.put("endDate", window.getEndDate().toString());
                    } catch (java.time.format.DateTimeParseException invalidDate) {
                        return readTurnRefusal(intent, "FAILED", "入库日期无效，请核对后重试。");
                    }
                }
                params.put(TimeRangeFilter.SAID, params.get("startDate") + "~" + params.get("endDate"));
            }
            com.cretas.aims.util.DateRangeUtils.DateRange orderWindow = null;
            boolean purchaseRead = purchaseList || "purchase_order_period_summary".equals(tool.getToolName());
            if (!writeOperation && !boundConfirmation && !purchaseListReplay
                    && (purchaseRead || "order_list".equals(tool.getToolName()))) {
                try {
                    orderWindow = purchaseRead
                            ? TimeRangeFilter.orderRangeFromSentence(originalInput,
                                    LocalDate.now(purchaseQueryClock.withZone(PURCHASE_FACTORY_ZONE)))
                            : TimeRangeFilter.salesOrderCalendarRange(originalInput, factoryToday);
                } catch (java.time.format.DateTimeParseException invalidDate) {
                    return readTurnRefusal(intent, "FAILED", "参数验证失败: 订单日期无效，请换一种说法，给出具体日期或起止日期。");
                }
                if (orderWindow != null) {
                    LocalDate from = orderWindow.getStartDate();
                    LocalDate to = orderWindow.getEndDate();
                    if (from.isAfter(to)) {
                        return readTurnRefusal(intent, "FAILED", "参数验证失败: 订单开始日期不能晚于结束日期，请核对后重试。");
                    }
                    params.put("startDate", from.toString());
                    params.put("endDate", to.toString());
                    params.put(TimeRangeFilter.SAID, from + "~" + to);
                    params.remove(TimeRangeFilter.DEFAULT_WINDOW);
                }
            }
            if (explicitLossWindow != null) {
                LocalDate from = explicitLossWindow.getStartDate();
                LocalDate to = explicitLossWindow.getEndDate();
                String rejection = lossAnomalyTool.explicitLossAnomalyWindowRejection(from, to);
                if (rejection != null) {
                    return readTurnRefusal(intent, "NEED_CLARIFICATION", rejection);
                }
                params.put("startDate", from.toString());
                params.put("endDate", to.toString());
                params.put(TimeRangeFilter.SAID, from + "~" + to);
                params.put("view", "loss_anomaly");
            }
            // 追溯使用单日 date。通用预处理可能把「9 月 20 日」的前半段识别成整月。
            LocalDate traceDay = null;
            if (!boundConfirmation && tool instanceof BatchTraceByCustomerDateTool
                    && IntentKnowledgeBase.isCustomerDateTrace(originalInput)
                    && PhraseShortcutEligibility.isUnconditionedSimple(originalInput,
                            IntentKnowledgeBase.CUSTOMER_DATE_TRACE_PHRASE, intent.getIntentCode())) {
                traceDay = BatchTraceByCustomerDateTool.dateInSingleTraceQuestion(originalInput);
                if (traceDay != null) {
                    params.put(TimeRangeFilter.SAID, traceDay + "~" + traceDay);
                }
            }
            if (!boundConfirmation && preprocessed != null) {
                PreprocessedQuery pq = preprocessed;
                Map<String, PreprocessedQuery.ResolvedReference> refs = pq.getResolvedReferences();
                if (refs != null && !refs.isEmpty()) {
                    for (Map.Entry<String, PreprocessedQuery.ResolvedReference> entry : refs.entrySet()) {
                        PreprocessedQuery.ResolvedReference ref = entry.getValue();
                        if (ref != null && ref.getEntityType() != null) {
                            switch (ref.getEntityType().toUpperCase()) {
                                case "BATCH":
                                    params.put("batchId", ref.getEntityId());
                                    if (ref.getEntityName() != null) {
                                        params.put("batchNumber", ref.getEntityName());
                                    }
                                    log.info("从上下文解析批次: id={}, number={}", ref.getEntityId(), ref.getEntityName());
                                    break;
                                case "SUPPLIER":
                                    params.put("supplierId", ref.getEntityId());
                                    log.info("从上下文解析供应商: {}", ref.getEntityId());
                                    break;
                                case "PRODUCT":
                                    params.put("productId", ref.getEntityId());
                                    log.info("从上下文解析产品: {}", ref.getEntityId());
                                    break;
                                case "STORE":
                                    params.put("store_name", ref.getEntityName());
                                    if (ref.getEntityId() != null) {
                                        params.put("store_id", ref.getEntityId());
                                    }
                                    log.info("从上下文解析门店: id={}, name={}", ref.getEntityId(), ref.getEntityName());
                                    break;
                                case "DISH":
                                    params.put("dish_name", ref.getEntityName());
                                    if (ref.getEntityId() != null) {
                                        params.put("dish_id", ref.getEntityId());
                                    }
                                    log.info("从上下文解析菜品: id={}, name={}", ref.getEntityId(), ref.getEntityName());
                                    break;
                            }
                        }
                    }
                }

                // 2.6. 从预处理结果中提取时间范围
                // 用户原话里根本没说时间 (预处理按上下文补出的日期不算「你说的」): 不带时间参数, 也不出「不能按时间筛选」提示
                if (normalizedPeriod == null && traceDay == null && !expiryWindowBound && explicitLossWindow == null && orderWindow == null
                        && !datedBatch && pq.hasTimeRange()
                        && com.cretas.aims.ai.tool.TimeRangeFilter.mentionsTime(request.getUserInput())) {
                    TimeNormalizationRules.TimeRange timeRange;
                    try {
                        timeRange = factoryLocalTimeRange(pq, request.getUserInput(), factoryId);
                    } catch (java.time.DateTimeException invalidFactoryZone) {
                        return readTurnRefusal(intent, "FAILED", FACTORY_ZONE_INVALID);
                    }
                    if (timeRange != null && timeRange.isValid()) {
                        if ("production_progress_dashboard".equals(tool.getToolName())
                                && timeRange.getStart().toLocalDate().equals(timeRange.getEnd().toLocalDate())) {
                            params.put("date", timeRange.getStart().toLocalDate().toString());
                            normalizedPeriod = params.get("date") + "~" + params.get("date");
                            params.put(TimeRangeFilter.SAID, normalizedPeriod);
                        } else {
                        params.put("startDate", timeRange.getStart().toLocalDate().toString());
                        params.put("endDate", timeRange.getEnd().toLocalDate().toString());
                        // 标记这是用户说的时间: 工具不支持按时间筛时, 回复要说出来 (见 TimeRangeFilter)
                        normalizedPeriod = params.get("startDate") + "~" + params.get("endDate");
                        params.put(TimeRangeFilter.SAID, normalizedPeriod);
                        log.info("从预处理结果提取时间范围: {} ~ {}", timeRange.getStart(), timeRange.getEnd());
                        }
                    }
                }
            }

            // 2.65. INTENT-DISTILL D1: 只读查询的参数来源 (本轮 > 同一目标已确认 > 默认) 与程序绑定的分页
            boolean readTurn = !writeOperation && !boundConfirmation
                    && tool.getAccessMode() == ToolExecutor.AccessMode.READ;
            Map<String, ReadTurnParameters.Source> readSources = new java.util.LinkedHashMap<>();
            java.util.Set<String> readDoNotInherit = new java.util.HashSet<>();
            if (readTurn) {
                if (datedBatch) readDoNotInherit.addAll(List.of("materialName", "materialTypeId", "batchNumber"));
                IntentExecuteResponse refusal = prepareReadTurn(tool, intent, request, userInputToUse, params,
                        readSources, readDoNotInherit);
                if (refusal != null) return refusal;
                if (explicitLossWindow != null) {
                    readSources.put("view", ReadTurnParameters.Source.CURRENT_TURN);
                }
            }

            // 2.7. 优先使用已学习的规则提取参数
            @SuppressWarnings("unchecked")
            List<String> requiredParams = parametersSchema != null ?
                    (List<String>) parametersSchema.get("required") : null;

            // ARCH-LLM-TOOLS-P2 读工具新路径: 参数已由模型经工具 schema 填好 (在 context 里), 不再跑意图层抽参。
            boolean modelSuppliedArguments = readTurn && request.isModelSuppliedToolArguments();
            if (modelSuppliedArguments && request.getContext() != null) {
                List<String> unsupported = unsupportedPeriods(parametersSchema, request.getContext());
                if (!unsupported.isEmpty()) return unsupportedReadFilter(intent, unsupported);
            }
            Map<String, Object> ruleExtractedParams = new HashMap<>();
            if (!boundConfirmation && !modelSuppliedArguments && requiredParams != null && !requiredParams.isEmpty()) {
                List<String> missingParams = requiredParams.stream()
                        .filter(p -> !params.containsKey(p) ||
                                     params.get(p) == null ||
                                     (params.get(p) instanceof String && ((String) params.get(p)).trim().isEmpty()))
                        .collect(Collectors.toList());

                if (!missingParams.isEmpty()) {
                    ruleExtractedParams = parameterExtractionLearningService.extractWithLearnedRules(
                            factoryId, intent.getIntentCode(), userInputToUse, missingParams);
                    if (readTurn) ruleExtractedParams = withoutModelPaging(ruleExtractedParams, readSources);

                    if (!ruleExtractedParams.isEmpty()) {
                        params.putAll(ruleExtractedParams);
                        log.info("使用学习规则提取参数: {} (无需调用 LLM)", ruleExtractedParams.keySet());
                    }
                }
            }

            // 2.75. 新路径跳过了下面的抽参, 「说了条件却查宽了」这道拒绝不能一起跳过 (P0-3):
            // 只靠这道拒绝兜底的读工具, 仍问一次用户有没有提本工具表达不了的条件; 有 → 如实说不支持,
            // 没判出来 → 不执行。判据是工具参数契约和模型回的结构化结果, 不看句子里的词。
            // 第二批 (B635-2 采购价历史): 选工具时的判别参数到这里为止, 不进工具。看不到采购价的人 (工具自己的同一个判定)
            // 不核对条件、不追问原料, 直接交给工具按现有出口拒绝。
            boolean priceHistoryByModel = modelSuppliedArguments
                    && tool instanceof com.cretas.aims.ai.tool.impl.workdesk.PriceHistoryQueryTool;
            Object priceHistoryMode = modelSuppliedArguments ? params.remove(ReadToolPathCatalog.QUERY_MODE) : null;
            // 原料只认这一轮模型按用户原字填的: 不从上一轮沿用 (排名问句不该被上一轮的原料变成单一原料查询)
            if (priceHistoryByModel) readDoNotInherit.add(ReadToolPathPriceHistory.MATERIAL_KEY);
            boolean priceHistoryVisible = priceHistoryByModel
                    && ((com.cretas.aims.ai.tool.impl.workdesk.PriceHistoryQueryTool) tool).callerMayViewPurchasePrices(
                            factoryId, TrustedExecutionContext.principal(factoryId, userId, userRole));
            if (modelSuppliedArguments && (!priceHistoryByModel || priceHistoryVisible)
                    && (GUARDED_OPTIONAL_TOOLS.contains(tool.getToolName()) // 不受旧开关 ai.read.unsupported-conditions.enabled 影响
                    || ReadToolPathCatalog.CONDITION_CHECKED.contains(tool.getToolName()))) {
                List<String> unsupported = unsupportedConditionsForModelFilledRead(
                        factoryId, userInputToUse, tool, params);
                if (unsupported == null) {
                    log.info("read_unsupported_condition tool={} conditions=UNDETERMINED", tool.getToolName());
                    return readTurnRefusal(intent, "NEED_MORE_INFO", UNSUPPORTED_CHECK_UNAVAILABLE);
                }
                if (!unsupported.isEmpty()) {
                    log.info("read_unsupported_condition tool={} conditions={}", tool.getToolName(), unsupported);
                    return unsupportedReadFilter(intent, unsupported);
                }
            }
            if (priceHistoryVisible) {
                // 条件核对在前 (比的是用户原字), 之后才把原料名换成本厂原料 ID; 缺原料 / 认不出 → 追问, 不查。
                Optional<String> materialQuestion = ReadToolPathPriceHistory.prepare(
                        params, priceHistoryMode, factoryEntityResolver, factoryId);
                if (materialQuestion.isPresent()) {
                    log.info("read_tool_path_price_history tool={} outcome=ASK_MATERIAL", tool.getToolName());
                    return readTurnRefusal(intent, "NEED_MORE_INFO", materialQuestion.get());
                }
            }

            // 2.8. LLM 提取剩余参数
            // 整句入库日和明确损耗区间已经绑定参数。
            Map<String, Object> llmExtractedParams;
            try {
                boolean materialQuery = "material_batch_query".equals(tool.getToolName());
                boolean previouslyBound = boundConfirmation || purchaseListReplay
                        || explicitLossWindow != null || datedBatch;
                llmExtractedParams = modelSuppliedArguments || (!materialQuery && previouslyBound)
                        ? new HashMap<>()
                        : new HashMap<>(extractParametersWithLLM(factoryId, userInputToUse, tool, params));
            } catch (StrictParameterExtractionException failure) {
                // 原料批次 / 客户按名查询的条件抽取失败: 同一个出口 (执行时才知道, 不是权限门)。
                return IntentExecuteResponse.builder().intentRecognized(true)
                        .intentCode(intent.getIntentCode()).status("NEED_MORE_INFO")
                        .message(failure.userMessage())
                        .executedAt(LocalDateTime.now()).build();
            }
            if (readTurn) {
                List<String> unsupported = unsupportedPeriods(parametersSchema, llmExtractedParams);
                if (!unsupported.isEmpty()) return unsupportedReadFilter(intent, unsupported);
                llmExtractedParams = withoutModelPaging(llmExtractedParams, readSources);
            }
            llmExtractedParams = new HashMap<>(llmExtractedParams);
            if ("production_progress_dashboard".equals(tool.getToolName()) && params.containsKey(TimeRangeFilter.SAID)
                    && params.containsKey("date")) llmExtractedParams.remove("date");
            boolean guardUnsupported = unsupportedConditionsEnabled && readTurn
                    && GUARDED_OPTIONAL_TOOLS.contains(tool.getToolName());
            Object extractedUnsupported = guardUnsupported ? llmExtractedParams.remove(UNSUPPORTED_CONDITIONS) : null;
            if (!llmExtractedParams.isEmpty() && (isFollowUpConfirmation(request)
                    || "material_batch_query".equals(tool.getToolName())
                    || "customer_search".equals(tool.getToolName()))) {
                // 追问确认按钮带来的参数是用户在按钮上看见并点了的 (「领用 30 公斤」);
                // 补缺参时 LLM 从原话「再加十公斤」里读出的 10 不许把它改掉。
                llmExtractedParams.keySet().removeIf(key -> params.get(key) != null
                        && !(params.get(key) instanceof String s && s.isBlank()));
            }
            if (structuredDates) {
                // Do not let an optional completion overwrite a bound model decision.
                llmExtractedParams.keySet().removeIf(name -> params.get(name) != null);
                Object from = llmExtractedParams.getOrDefault("startDate", params.get("startDate"));
                Object to = llmExtractedParams.getOrDefault("endDate", params.get("endDate"));
                if ((from != null || to != null) && !params.containsKey("channel")) {
                    try {
                        if (from == null || to == null || LocalDate.parse(from.toString()).isAfter(LocalDate.parse(to.toString()))) {
                            return readTurnRefusal(intent, "NEED_MORE_INFO", com.cretas.aims.i18n.ChatReadMessages.text("period.invalid"));
                        }
                    } catch (java.time.format.DateTimeParseException invalid) {
                        return readTurnRefusal(intent, "NEED_MORE_INFO", com.cretas.aims.i18n.ChatReadMessages.text("period.invalid"));
                    }
                }
            }
            if (!llmExtractedParams.isEmpty()) {
                params.putAll(llmExtractedParams);
                log.info("合并 LLM 提取的参数: {}", llmExtractedParams.keySet());

            }

            if (guardUnsupported) {
                List<String> unsupported = remainingUnsupportedConditions(extractedUnsupported, parametersSchema, params, factoryNowOrServer(factoryId));
                if (!unsupported.isEmpty()) {
                    log.info("read_unsupported_condition tool={} conditions={}", tool.getToolName(), unsupported);
                    return unsupportedReadFilter(intent, unsupported);
                }
            }

            // 2.95. INTENT-DISTILL D1: 本轮来源都已就位, 再按同一目标补本轮没说的已确认条件; 默认值只记来源,
            // 由工具在缺参时补 (合并之后补缺, 不会盖掉本轮或沿用的值)
            if (readTurn) {
                Map<String, Object> declaredPeriod = TimeRangeFilter.declaredPeriodParameters(parametersSchema, normalizedPeriod);
                if (!declaredPeriod.isEmpty()) {
                    params.putAll(declaredPeriod);
                    params.put(TimeRangeFilter.SAID, normalizedPeriod);
                    declaredPeriod.keySet().forEach(key -> readSources.put(key, ReadTurnParameters.Source.CURRENT_TURN));
                }
                if (!completeReadTurn(tool, intent, factoryId, userId, request, params, readSources, readDoNotInherit)) {
                    return readTurnRefusal(intent, "FAILED", FACTORY_ZONE_INVALID);
                }
            }

            // Learned rules, LLM extraction and resolved references are all untrusted inputs.
            // Re-bind the authenticated principal immediately before hashing and Tool execution.
            if (!boundConfirmation) {
                params.put("userInput", userInputToUse);
                if (originalInput != null) params.put("originalUserInput", originalInput);
                else params.remove("originalUserInput");
            }
            TrustedExecutionContext.enforcePrincipal(params, factoryId, userId, userRole);

            // This approved stock READ tool always needs Gateway identity, row and price scope,
            // including ordinary mobile SSE calls while the broad migration flag is disabled.
            // Other tools retain the independent default-off legacy migration allowlist.
            // A selected Gateway attempt never enters legacy cache/retry on denial or failure.
            boolean governed;
            try {
                governed = toolRuntimeRegistry != null && toolRuntimeRegistry.isGoverned(tool.getToolName());
            } catch (RuntimeException unavailablePolicy) {
                log.error("Tool governance unavailable; refusing legacy fallback: tool={}", tool.getToolName(), unavailablePolicy);
                return IntentExecuteResponse.builder().intentRecognized(true)
                        .intentCode(intent.getIntentCode()).status("DENIED")
                        .message("工具执行策略暂时无法核验，未执行操作，请稍后重试。")
                        .executedAt(LocalDateTime.now()).build();
            }
            if (governed
                    || "material_stock_summary".equals(tool.getToolName())
                    || (intentDispatchGatewayMigrationEnabled
                    && legacyToolMigrationRegistry.contains(tool.getToolName()))) {
                return executeThroughMigrationGateway(
                        tool, factoryId, params, intent, userId, userRole);
            }

            String argumentsJson = objectMapper.writeValueAsString(params);
            ToolCall toolCall = ToolCall.of(
                    java.util.UUID.randomUUID().toString(),
                    tool.getToolName(),
                    argumentsJson
            );

            // 3. 构建执行上下文
            Map<String, Object> context = TrustedExecutionContext.merge(
                    null, factoryId, userId, userRole);
            context.put("intentConfig", intent);
            context.put("request", request);

            // 4. 冗余检查 (ET-Agent 行为校准)
            String sessionId = request.getSessionId() != null ? request.getSessionId() : "default";
            boolean boundRead = datedBatch || orderWindow != null || purchaseListReplay;
            var access = replayAccess != null ? replayAccess : toolReadAccess(factoryId, userId, userRole, false);
            var publicationGuard = writeOperation || access == null || replayAccess != null ? null
                    : new ToolReadPriceGuard(access, () -> toolReadAccess(factoryId, userId, userRole, true),
                            decision -> executeWithTool(tool, factoryId, request, intent, userId, userRole, matchResult, decision));
            var accessFingerprint = access == null ? List.of() : access.fingerprint();
            // Session/parameter keys do not carry the current row scope, which can change between turns.
            boolean cacheableRead = !writeOperation && !boundRead && access != null && access.cacheable()
                    // Cached text cannot recheck the request token against operational cost access.
                    && !"processing_batch_detail".equals(tool.getToolName())
                    && !"report_bom_cost".equals(tool.getToolName())
                    && !"report_bom_cost_rank".equals(tool.getToolName())
                    && !"report_trends".equals(tool.getToolName())
                    && !"report_production".equals(tool.getToolName())
                    && !"report_production_weekly_comparison".equals(tool.getToolName())
                    && !"report_finance".equals(tool.getToolName())
                    && !"report_kpi".equals(tool.getToolName())
                    && !"report_benefit_overview".equals(tool.getToolName())
                    && !"finance_stats".equals(tool.getToolName())
                    && !"report_cost_trend_analysis".equals(tool.getToolName())
                    && !"report_finance_ratio".equals(tool.getToolName())
                    && !"finance_roe".equals(tool.getToolName())
                    && !"finance_roa".equals(tool.getToolName())
                    && !"finance_dupont".equals(tool.getToolName())
                    && !"finance_solvency".equals(tool.getToolName())
                    && !"finance_liquidity".equals(tool.getToolName())
                    && !"supply_impact_query".equals(tool.getToolName())
                    && !"payment_status".equals(tool.getToolName())
                    && !"report_payment_status".equals(tool.getToolName())
                    && !SupplierComparisonReadIntent.TOOL.equals(tool.getToolName())
                    && !com.cretas.aims.ai.tool.impl.material.FinishedGoodsReceiptStatusTool.TOOL_NAME.equals(tool.getToolName())
                    && !ROW_SCOPED_READ_TOOLS.contains(tool.getToolName());
            // 工艺保密状态 (开关 / 策略 / 调用者授权) 进缓存键 (B104 终审 H1 / L4): 状态一变, 旧结果不再命中。
            String processSecretState = null;
            if (cacheableRead) {
                try {
                    processSecretState = processSecretCacheState(factoryId);
                } catch (RuntimeException unknownSecretState) {
                    log.warn("[process-secret] cache state unavailable; tool result cache bypassed: tool={}",
                            tool.getToolName(), unknownSecretState);
                    cacheableRead = false;
                }
            }
            var cacheParams = priceScopedCacheParams(params, accessFingerprint, processSecretState);
            if (cacheableRead && replayAccess == null
                    && redundancyService.isRedundant(sessionId, tool.getToolName(), cacheParams)) {
                var cachedResult = redundancyService.getCachedResult(sessionId, tool.getToolName(), cacheParams)
                        .map(json -> PriceScopedToolResult.read(objectMapper, json));
                // 命中后按当前调用者再裁一遍 (同步与 SSE 都经过这里); 不能证明安全就当没命中、真实执行
                String cachedPayload = cachedResult
                        .map(entry -> rescrubCachedToolResult(entry, factoryId, tool.getToolName())).orElse(null);
                if (cachedPayload != null) {
                    try (var readAccess = access.bind()) {
                        cachedPayload = ToolInvocationEntry.replayRead(
                                dispatchInvocation(tool, toolCall, context, wgCtx, intent), cachedPayload);
                    } catch (ToolInvocationEntry.Refused refused) {
                        return invocationRefusal(tool, intent, refused);
                    }
                    log.info("检测到冗余调用，跳过执行: tool={}, session={}", tool.getToolName(), sessionId);
                    // Sprint 12: parse cached JSON to extract message + data, don't leak raw JSON as message text.
                    var cached = cachedResult.get();
                    IntentExecuteResponse parsed = parseToolResultToResponse(cachedPayload, intent);
                    com.cretas.aims.security.PriceSensitiveContext.approveKeys(parsed.getResultData(), cached.visiblePriceKeys());
                    String parsedMsg = parsed.getMessage() != null ? parsed.getMessage() : "操作已完成。";
                    Map<String, Object> cachedMetadata = new HashMap<>();
                    cachedMetadata.put("cached", true);
                    cachedMetadata.put("toolName", tool.getToolName());
                    putLastAction(cachedMetadata, parsed.getStatus(), parsed.getResultData(),
                            intent, tool.getToolName(), params);
                    return IntentExecuteResponse.builder()
                            .intentRecognized(true)
                            .intentCode(intent.getIntentCode())
                            .intentName(intent.getIntentName())
                            .intentCategory(intent.getIntentCategory())
                            .status(parsed.getStatus())
                            .message(parsedMsg)
                            .resultData(parsed.getResultData())
                            .readPage(parsed.getReadPage())
                            .formattedText(parsed.getFormattedText())
                            .metadata(cachedMetadata)
                            .toolReadPriceGuard(publicationGuard)
                            .executedAt(LocalDateTime.now())
                            .build();
                }
            }

            // 5. 执行 Tool（带自动重试）
            // A write may have committed before a transport/verification error. Never retry it.
            final int MAX_RETRIES = writeOperation || replayAccess != null ? 1 : 3;
            String resultJson = null;
            // 工具里按口径判定为可见、已写出的价格属性 (响应层对这一份结果不再按键名剥, 见 PriceSensitiveContext)
            java.util.Set<String> visiblePriceKeys = java.util.Set.of();
            java.util.Set<com.cretas.aims.service.processsecret.ProcessSecretReadTracker.Read> toolSecretReads = null;
            Exception lastException = null;
            int retryCount = 0;
            long totalExecutionTime = 0;

            for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
                try {
                    log.debug("执行 Tool (尝试 {}/{}): name={}, arguments={}",
                            attempt, MAX_RETRIES, tool.getToolName(), argumentsJson);

                    // F5 fault-injection (dev-fault-injection profile only):
                    // throw RuntimeException for tools in MOCK_TOOL_THROW list.
                    // Throws inside the try-block so it follows existing retry +
                    // CRITIC correction loop, mirroring a real Tool failure.
                    if (toolExecutionFaultInjector != null) {
                        toolExecutionFaultInjector.maybeThrow(tool.getToolName());
                    }

                    long startTime = System.currentTimeMillis();
                    // 价格字段按调用者的权限配置隐藏, 与 Gateway 路径 / REST 列表同一口径 (S5-12):
                    // 直调分支以前不设价格上下文, 工具序列化出来的采购价对无采购价权限的角色也照样带着
                    // (响应层的 Map 剥离只认价格容器路径, 不认 content 里的实体字段)。
                    try (var legacyPrices = access == null || access.price() == null ? priceScopeFor(factoryId, userId) : null;
                         var readAccess = access == null ? null : access.bind();
                         // 可缓存的读: 记下工具读过的工艺内容, 缓存命中重放时按同样的读数再裁剪 (B104 终审 H1)
                         var secretReadScope = cacheableRead
                                 ? com.cretas.aims.service.processsecret.ProcessSecretReadTracker.open() : null) {
                        com.cretas.aims.security.PriceSensitiveContext.startRecordingVisible();
                        try {
                            // 统一工具入口 (AI-LLM-TOOLS-P01 ①): 上面的一线门 / W0 / 旧角色 / RBAC 是给用户的卡片式
                            // 早返回; 真正执行前入口按同样口径再判一次 (wgCtx 是剥标记前的那份证据)。
                            resultJson = ToolInvocationEntry.invoke(
                                    dispatchInvocation(tool, toolCall, context, wgCtx, intent));
                        } finally {
                            visiblePriceKeys = com.cretas.aims.security.PriceSensitiveContext.stopRecordingVisible();
                            toolSecretReads = secretReadScope == null ? null
                                    : com.cretas.aims.service.processsecret.ProcessSecretReadTracker.reads();
                        }
                    }
                    long executionTime = System.currentTimeMillis() - startTime;
                    totalExecutionTime += executionTime;
                    boolean toolSucceeded = isToolResultSuccessful(resultJson);
                    if (writeOperation && !toolSucceeded && isOutcomeUnknownResult(resultJson)) {
                        // 工具把异常吞成了 {success:false}, 但出错前已经有写入提交 (AbstractBusinessTool 标的):
                        // 不是失败, 是结果不明 —— 不重试、不进纠错、不报失败
                        log.error("Write tool reported a possibly-committed failure; outcome unknown: tool={}",
                                tool.getToolName());
                        return writeOutcomeUnknownResponse(intent, tool, extractToolFailureMessage(resultJson));
                    }
                    String toolFailureMessage = toolSucceeded ? null : extractToolFailureMessage(resultJson);

                    // 只有显式 Boolean true 才能审计为成功；无法确认的结果不得进入成功缓存。
                    try {
                        // A retry may have replaced the actual tool parameters. Keep its cache key
                        // and audit hash aligned with what executed under the same price and ledger scope.
                        var executionCacheParams = cacheableRead
                                ? priceScopedCacheParams(params, accessFingerprint, processSecretState) : params;
                        ToolCallRecord record = ToolCallRecord.builder()
                                .sessionId(sessionId)
                                .factoryId(factoryId)
                                .userId(userId)
                                .toolName(tool.getToolName())
                                .toolParameters(argumentsJson)
                                .parametersHash(redundancyService.computeParametersHash(executionCacheParams))
                                .executionStatus(toolSucceeded
                                        ? ToolCallRecord.ExecutionStatus.SUCCESS
                                        : ToolCallRecord.ExecutionStatus.FAILED)
                                .errorMessage(toolFailureMessage)
                                .executionTimeMs((int) executionTime)
                                .retryCount(attempt - 1)
                                .recovered(attempt > 1)
                                .build();
                        ToolCallRecord savedRecord = redundancyService.recordToolCall(record);
                        if (cacheableRead && toolSucceeded && savedRecord != null && resultJson != null
                                && toolSecretReads != null) {
                            String cacheValue = objectMapper.writeValueAsString(
                                    new PriceScopedToolResult(resultJson, visiblePriceKeys,
                                            PriceScopedToolResult.secretReadsOf(toolSecretReads)));
                            if (cacheValue.length() <= 16384) {
                                redundancyService.cacheResult(sessionId, tool.getToolName(), executionCacheParams,
                                        cacheValue, savedRecord.getId());
                            }
                        }
                        if (attempt > 1) {
                            log.info("工具调用在第 {} 次尝试后恢复成功: tool={}", attempt, tool.getToolName());
                        }
                    } catch (Exception recordEx) {
                        log.warn("记录工具调用失败: {}", recordEx.getMessage());
                    }

                    // D7: 快速规则验证
                    if (toolSucceeded && resultJson != null && attempt < MAX_RETRIES) {
                        if (isResultClearlyValid(resultJson)) {
                            log.info("[D7-FastValidation] Result clearly valid ({}B), skipping LLM validation for tool={}",
                                    resultJson.length(), tool.getToolName());
                            break;
                        }

                        try {
                            ToolResultValidatorService.ValidationResult validationResult =
                                    toolResultValidatorService.validate(
                                            request.getUserInput(),
                                            tool.getToolName(),
                                            params,
                                            resultJson
                                    );

                            if (!validationResult.isValid()) {
                                log.info("结果验证失败: issue={}, description={}, matchScore={}",
                                        validationResult.issue(),
                                        validationResult.issueDescription(),
                                        validationResult.matchScore());

                                String pseudoError = String.format("[%s] %s",
                                        validationResult.issue(), validationResult.issueDescription());

                                ExternalVerifierService.VerificationResult externalVerification = null;
                                try {
                                    externalVerification = externalVerifierService.verifyToolCall(
                                            factoryId, tool.getToolName(), params, pseudoError);
                                } catch (Exception verifyEx) {
                                    log.warn("外部验证失败: {}", verifyEx.getMessage());
                                }

                                CorrectionAgentService.CorrectionResult correctionResult =
                                        correctionAgentService.analyzeAndCorrect(
                                                request.getUserInput(),
                                                tool.getToolName(),
                                                params,
                                                pseudoError,
                                                externalVerification,
                                                attempt
                                        );

                                log.info("纠错 Agent 结果（结果验证触发）: shouldRetry={}, strategy={}, confidence={}",
                                        correctionResult.shouldRetry(),
                                        correctionResult.correctionStrategy(),
                                        correctionResult.confidence());

                                if (correctionResult.shouldRetry() && correctionResult.correctedParams() != null) {
                                    replaceWithGroundedCorrection(params, correctionResult.correctedParams(), tool,
                                            factoryId, userId, userRole);
                                    params.put("_correctionStrategy", correctionResult.correctionStrategy());
                                    params.put("_retryAttempt", attempt);
                                    params.put("_validationIssue", validationResult.issue().name());

                                    argumentsJson = objectMapper.writeValueAsString(params);
                                    toolCall = ToolCall.of(
                                            java.util.UUID.randomUUID().toString(),
                                            tool.getToolName(),
                                            argumentsJson
                                    );

                                    log.info("结果验证纠错: 准备第 {} 次重试, strategy={}, hint={}",
                                            attempt + 1,
                                            correctionResult.correctionStrategy(),
                                            validationResult.correctionHint());

                                    resultJson = null;
                                    continue;
                                }
                            }
                        } catch (Exception validationEx) {
                            log.warn("结果验证过程出错: {}", validationEx.getMessage());
                        }
                    }

                    break;

                } catch (ToolInvocationEntry.Refused refused) {
                    return invocationRefusal(tool, intent, refused);
                } catch (Exception e) {
                    lastException = e;
                    retryCount = attempt;
                    if (writeOperation) {
                        // The tool may already have committed. Read-side self correction must
                        // never replay a write or turn an uncertain outcome into a retry prompt.
                        log.error("Write tool outcome unknown; not retried: tool={}", tool.getToolName(), e);
                        return writeOutcomeUnknownResponse(intent, tool);
                    }

                    String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                    log.warn("Tool 执行失败 (尝试 {}/{}): tool={}, error={}",
                            attempt, MAX_RETRIES, tool.getToolName(), errorMsg);

                    ExternalVerifierService.VerificationResult verificationResult = null;
                    try {
                        verificationResult = externalVerifierService.verifyToolCall(
                                factoryId, tool.getToolName(), params, errorMsg);
                        log.info("外部验证结果: hasData={}, status={}, suggestion={}",
                                verificationResult.hasData(), verificationResult.dataStatus(), verificationResult.suggestion());
                    } catch (Exception verifyEx) {
                        log.warn("外部验证失败: {}", verifyEx.getMessage());
                    }

                    CorrectionAgentService.CorrectionResult correctionResult = null;
                    try {
                        correctionResult = correctionAgentService.analyzeAndCorrect(
                                request.getUserInput(),
                                tool.getToolName(),
                                params,
                                errorMsg,
                                verificationResult,
                                attempt
                        );
                        log.info("纠错 Agent 结果: shouldRetry={}, strategy={}, confidence={}",
                                correctionResult.shouldRetry(), correctionResult.correctionStrategy(), correctionResult.confidence());
                    } catch (Exception agentEx) {
                        log.warn("纠错 Agent 调用失败: {}", agentEx.getMessage());
                    }

                    boolean shouldRetry = correctionResult != null && correctionResult.shouldRetry() && attempt < MAX_RETRIES;

                    if (shouldRetry && correctionResult.correctedParams() != null) {
                        replaceWithGroundedCorrection(params, correctionResult.correctedParams(), tool,
                                factoryId, userId, userRole);
                        params.put("_correctionStrategy", correctionResult.correctionStrategy());
                        params.put("_retryAttempt", attempt);
                        params.put("_confidence", correctionResult.confidence());

                        try {
                            argumentsJson = objectMapper.writeValueAsString(params);
                            toolCall = ToolCall.of(
                                    java.util.UUID.randomUUID().toString(),
                                    tool.getToolName(),
                                    argumentsJson
                            );
                        } catch (JsonProcessingException je) {
                            log.error("重试时参数序列化失败: {}", je.getMessage());
                            break;
                        }

                        log.info("CRITIC 纠错: 准备第 {} 次重试, strategy={}, confidence={}",
                                attempt + 1, correctionResult.correctionStrategy(), correctionResult.confidence());

                        try {
                            CorrectionRecord.ErrorCategory errorCategory = selfCorrectionService.classifyError(errorMsg, null);
                            selfCorrectionService.createCorrectionRecord(
                                    null, factoryId, sessionId,
                                    errorCategory.name(), errorMsg, correctionResult.errorAnalysis());
                        } catch (Exception recordEx) {
                            log.warn("记录纠错尝试失败: {}", recordEx.getMessage());
                        }
                    } else {
                        String reason = correctionResult != null ? correctionResult.errorAnalysis() : "纠错 Agent 不可用";
                        log.info("纠错 Agent 判断不重试: {}", reason);
                        break;
                    }
                }
            }

            // 所有重试都失败
            if (resultJson == null && lastException != null) {
                try {
                    ToolCallRecord failedRecord = ToolCallRecord.builder()
                            .sessionId(sessionId)
                            .factoryId(factoryId)
                            .toolName(tool.getToolName())
                            .toolParameters(argumentsJson)
                            .executionStatus(ToolCallRecord.ExecutionStatus.FAILED)
                            .errorMessage(lastException.getMessage())
                            .retryCount(retryCount)
                            .build();
                    redundancyService.recordToolCall(failedRecord);
                } catch (Exception recordEx) {
                    log.warn("记录失败调用时出错: {}", recordEx.getMessage());
                }

                String errorMessage = lastException.getMessage() != null ? lastException.getMessage() : lastException.getClass().getSimpleName();
                CorrectionRecord.ErrorCategory errorCategory = selfCorrectionService.classifyError(errorMessage, null);
                CorrectionRecord.CorrectionStrategy strategy = selfCorrectionService.determineStrategy(errorCategory);

                return IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent.getIntentCode())
                        .intentName(intent.getIntentName())
                        .intentCategory(intent.getIntentCategory())
                        .status("FAILED")
                        .message("执行失败 (已重试 " + retryCount + " 次): " + ErrorSanitizer.sanitize(lastException))
                        .metadata(Map.of(
                                "errorCategory", errorCategory.name(),
                                "correctionStrategy", strategy.name(),
                                "retryCount", retryCount,
                                "autoRetryExhausted", true
                        ))
                        .executedAt(LocalDateTime.now())
                        .build();
            }

            // 6. 解析 Tool 结果
            IntentExecuteResponse response = parseToolResultToResponse(resultJson, intent);
            // A failed request or a report scope refusal must never train future requests.
            if ("SUCCESS".equals(response.getStatus()) && retryCount == 0 && !structuredDates && !llmExtractedParams.isEmpty()) {
                try {
                    Map<String, Object> learnableParams = new HashMap<>(llmExtractedParams);
                    if ("material_batch_query".equals(tool.getToolName())) learnableParams.remove("queryScope");
                    if (!learnableParams.isEmpty()) {
                        parameterExtractionLearningService.learnFromLLMExtraction(
                                factoryId, intent.getIntentCode(), userInputToUse, learnableParams, requiredParams);
                    }
                } catch (Exception e) {
                    log.warn("参数提取规则学习失败: {}", e.getMessage());
                }
            }

            // The legacy reply keeps its original field mask; pagination uses the parsed ReadPage.
            if ((access == null || access.price() == null)
                    && response.getReadPage() != null && visiblePriceKeys.contains("currentPage")) {
                visiblePriceKeys = new java.util.HashSet<>(visiblePriceKeys);
                visiblePriceKeys.remove("currentPage");
            }
            com.cretas.aims.security.PriceSensitiveContext.approveKeys(response.getResultData(), visiblePriceKeys);

            // 统一填充 metadata.toolName (P5.6) - 下游 SmartBI chat 适配器读取此字段
            if (response != null) {
                Map<String, Object> metadata = response.getMetadata() != null ?
                        new HashMap<>(response.getMetadata()) : new HashMap<>();
                metadata.put("toolName", tool.getToolName());
                if (retryCount > 0 && "SUCCESS".equals(response.getStatus())) {
                    metadata.put("recoveredAfterRetries", retryCount);
                    metadata.put("totalExecutionTimeMs", totalExecutionTime);
                }
                putLastAction(metadata, response.getStatus(), response.getResultData(),
                        intent, tool.getToolName(), params);
                response.setMetadata(metadata);
                response.setToolReadPriceGuard(publicationGuard);
            }

            return response;

        } catch (JsonProcessingException e) {
            log.error("Tool 参数序列化失败: tool={}, error={}", tool.getToolName(), e.getMessage());
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status("FAILED")
                    .message("参数处理失败: " + e.getMessage())
                    .executedAt(LocalDateTime.now())
                    .build();
        } catch (Exception e) {
            log.error("Tool 执行失败: tool={}, error={}", tool.getToolName(), e.getMessage(), e);

            String sessionId = request.getSessionId() != null ? request.getSessionId() : "default";
            try {
                ToolCallRecord failedRecord = ToolCallRecord.builder()
                        .sessionId(sessionId)
                        .factoryId(factoryId)
                        .toolName(tool.getToolName())
                        .executionStatus(ToolCallRecord.ExecutionStatus.FAILED)
                        .errorMessage(e.getMessage())
                        .build();
                redundancyService.recordToolCall(failedRecord);
            } catch (Exception recordEx) {
                log.warn("记录失败调用时出错: {}", recordEx.getMessage());
            }

            String errorMessage = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            CorrectionRecord.ErrorCategory errorCategory = selfCorrectionService.classifyError(errorMessage, null);
            CorrectionRecord.CorrectionStrategy strategy = selfCorrectionService.determineStrategy(errorCategory);

            log.info("错误分类: category={}, strategy={}", errorCategory, strategy);

            String correctionPrompt = selfCorrectionService.generateCorrectionPrompt(errorCategory, errorMessage);

            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status("FAILED")
                    .message("执行失败: " + ErrorSanitizer.sanitize(e))
                    .metadata(Map.of(
                            "errorCategory", errorCategory.name(),
                            "correctionStrategy", strategy.name(),
                            "correctionHint", correctionPrompt.substring(0, Math.min(200, correctionPrompt.length()))
                    ))
                    .executedAt(LocalDateTime.now())
                    .build();
        }
    }

    /**
     * 身份门 + 功能开关 (与澄清候选共用一份判定 {@link ToolExecutionAdmission}) 的拒绝回复。
     * 执行出口与预览出口都用这一份。
     */
    private IntentExecuteResponse admissionRefusalResponse(ToolExecutor tool, AIIntentConfig intent,
                                                           String factoryId, ToolExecutionAdmission.Refusal admission) {
        // 任何拒绝都不往下执行: switch 表达式对枚举必须穷举 —— 以后新增一种 Refusal 而这里没写,
        // 编译就过不去 (不会落空放行; 候选侧按 isPresent 一律不出) (#1769 终审第 2 条)。
        return switch (admission) {
            case SUPPLIER_IDENTITY -> IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent == null ? null : intent.getIntentCode())
                .status("FORBIDDEN").aiMode("READ")
                .message("供应商价格比较需要绑定的工厂用户身份及正式只读工具")
                .resultData(Map.of("code", "FORBIDDEN", "toolName", tool.getToolName()))
                .executedAt(LocalDateTime.now()).build();
            // Round 8-β Fix: Canvas factory_tool_configs was a "write-only" table.
            // Factory admins toggled tools on/off in Canvas UI (ToolSkillMatrix.vue) but
            // the switch was never read on the execution path. Now a disabled tool
            // returns a clear error instead of silently running.
            case TOOL_DISABLED -> {
                log.warn("Tool disabled for factory: tool={}, factoryId={}", tool.getToolName(), factoryId);
                // Sprint 12: 4-element error UX (≥80-char). Covers both genuine admin-disable
                // and cross-factory cases (e.g. F999 not configured → tool not enabled).
                String disabledMsg = String.format(
                        "「%s」功能当前在工厂 %s 不可用。可能原因: 1. 该功能已被工厂管理员在功能配置中关闭;"
                        + " 2. 当前工厂 (%s) 未开通此模块或工厂编号不存在。"
                        + "建议: 联系工厂管理员在「功能配置」中开启, 或确认已切换到正确的工厂。",
                        intent.getIntentName(), factoryId, factoryId);
                yield IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent.getIntentCode())
                        .intentName(intent.getIntentName())
                        .intentCategory(intent.getIntentCategory())
                        .status("TOOL_DISABLED")
                        .message(disabledMsg)
                        .formattedText(disabledMsg)
                        .executedAt(LocalDateTime.now())
                        .build();
            }
        };
    }

    /** 旧逐工具角色串检查 ({@link ToolPermissionChain#legacyRoleDenied}) 的回复; null = 放行。执行与预览共用。 */
    private IntentExecuteResponse legacyRoleDeniedResponse(ToolExecutor tool, AIIntentConfig intent, String userRole) {
        if (!ToolPermissionChain.legacyRoleDenied(tool, userRole)) {
            return null;
        }
        log.warn("Tool 权限不足: tool={}, userRole={}", tool.getToolName(), userRole);
        // Sprint 12: 4-element error UX (≥80-char) for permission-denied case.
        String permDeniedMsg = ToolPermissionChain.legacyRoleDeniedMessage(userRole,
                intent == null ? null : intent.getIntentName());
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent == null ? null : intent.getIntentCode())
                .intentName(intent == null ? null : intent.getIntentName())
                .intentCategory(intent == null ? null : intent.getIntentCategory())
                .status("PERMISSION_DENIED")
                .message(permDeniedMsg)
                .formattedText(permDeniedMsg)
                .executedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 一线角色 + 写操作 + 未开放 ⇒ 拒绝 (不出确认卡、不执行)。其它情况返回 null, 继续原有流程。
     */
    public IntentExecuteResponse frontlineWriteDenied(ToolExecutor tool, String factoryId,
                                                       AIIntentConfig intent, String userRole) {
        if (frontlineWriteGrants == null) {
            return null;
        }
        java.util.Optional<String> reason = frontlineWriteGrants.denyReason(factoryId, userRole, tool, intent);
        if (reason.isEmpty()) {
            return null;
        }
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent != null ? intent.getIntentCode() : null)
                .intentName(intent != null ? intent.getIntentName() : null)
                .intentCategory(intent != null ? intent.getIntentCategory() : null)
                .status("PERMISSION_DENIED")
                .message(reason.get())
                .formattedText(reason.get())
                .executedAt(LocalDateTime.now())
                .build();
    }

    /**
     * Tool 预览执行
     */
    public IntentExecuteResponse executeToolPreview(ToolExecutor tool, String factoryId,
                                                     IntentExecuteRequest request,
                                                     AIIntentConfig intent,
                                                     Long userId, String userRole) {
        if (tool != null && tool.getAccessMode() == ToolExecutor.AccessMode.WRITE) {
            var denied = writeConversationAdmission.check(tool, factoryId, userId, intent);
            if (denied.isPresent()) return IntentExecuteResponse.builder().status("NO_PERMISSION")
                    .message(denied.get()).formattedText(denied.get()).executedAt(LocalDateTime.now()).build();
            var moduleDenied = paymentModuleDenial(tool, factoryId, userId);
            if (moduleDenied.isPresent()) return moduleDenied.get();
        }
        // 深层外发 (抽参、纠错、选工具、消歧…) 不带工厂参数: 按本次路径上认定的工厂脱敏 —— 平台账号替某厂
        // 操作时也按那家工厂的保密产品名换代号 (Steve 2026-10-29, LlmEgressGuard.analysing)
        try (var egressFactory = com.cretas.aims.service.consent.LlmEgressGuard.analysing(factoryId)) {
            return executeToolPreviewInScope(tool, factoryId, request, intent, userId, userRole);
        }
    }

    private static IntentExecuteResponse withdrawalSubjectRefused(AIIntentConfig intent) {
        return IntentExecuteResponse.builder().intentRecognized(true).intentCode(intent.getIntentCode())
                .status(PREVIEW_BLOCKED).aiMode("WRITE").message("只能撤回本人的请假申请").build();
    }

    /**
     * 直接调预览 (显式意图码的预览分支, 两入口一份) 与执行出口里的预览同一套门: 工具开关 TOOL_DISABLED、
     * 供应商身份 (ToolExecutionAdmission)、一线未开放、旧逐工具角色检查 (ToolPermissionChain)。
     * 过不了的不跑预览、不铸确认令牌 (PR-3b 终审 M1)。只读预览也可能返回业务数据，沿用执行权限。
     */
    private IntentExecuteResponse executeToolPreviewInScope(ToolExecutor tool, String factoryId,
                                                     IntentExecuteRequest request,
                                                     AIIntentConfig intent,
                                                     Long userId, String userRole) {
        if (ToolExecutionAdmission.supplierIdentityRefused(tool, intent, factoryId, userId)) {
            return admissionRefusalResponse(tool, intent, factoryId, ToolExecutionAdmission.Refusal.SUPPLIER_IDENTITY);
        }
        IntentExecuteResponse frontlineDenied = frontlineWriteDenied(tool, factoryId, intent, userRole);
        if (frontlineDenied != null) {
            return frontlineDenied;
        }
        IntentExecuteResponse legacyRoleRefused = legacyRoleDeniedResponse(tool, intent, userRole);
        if (legacyRoleRefused != null) {
            return legacyRoleRefused;
        }
        return executeToolPreviewBody(tool, factoryId, request, intent, userId, userRole);
    }

    /** 「全厂写」工具须全工厂数据范围; 其它工具返回 null。判定只有一份, 在 ToolRbacEnforcer。 */
    private IntentExecuteResponse factoryWideWriteDeniedResponse(ToolExecutor tool, String factoryId,
                                                                 AIIntentConfig intent, Long userId, String userRole) {
        if (!tool.isFactoryWideWrite()) {
            return null;
        }
        ToolRbacEnforcer.Decision scope = toolRbacEnforcer.checkFactoryWideWrite(
                tool, TrustedExecutionContext.merge(null, factoryId, userId, userRole));
        if (scope.isAllowed()) {
            return null;
        }
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent == null ? null : intent.getIntentCode())
                .intentName(intent == null ? null : intent.getIntentName())
                .intentCategory(intent == null ? null : intent.getIntentCategory())
                .status("PERMISSION_DENIED")
                .message(scope.getMessage())
                .formattedText(scope.getMessage())
                .executedAt(LocalDateTime.now())
                .build();
    }

    /** 预览本体 (角色类的门已在调用方判过; 全厂数据范围在这里判, 两条预览路径都经过)。 */
    private IntentExecuteResponse executeToolPreviewBody(ToolExecutor tool, String factoryId,
                                                     IntentExecuteRequest request,
                                                     AIIntentConfig intent,
                                                     Long userId, String userRole) {
        if (tool.getAccessMode() == ToolExecutor.AccessMode.READ || tool.requiresPermissionForPreview()) {
            ToolRbacEnforcer.Decision permission = toolRbacEnforcer.check(
                    tool, TrustedExecutionContext.principal(factoryId, userId, userRole));
            if (!permission.isAllowed()) {
                return IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent.getIntentCode())
                        .intentName(intent.getIntentName())
                        .intentCategory(intent.getIntentCategory())
                        .status("PERMISSION_DENIED")
                        .message(permission.getMessage())
                        .formattedText(permission.getMessage())
                        .executedAt(LocalDateTime.now())
                        .build();
            }
        }
        IntentExecuteResponse scopeDenied = factoryWideWriteDeniedResponse(tool, factoryId, intent, userId, userRole);
        if (scopeDenied != null) {
            return scopeDenied;
        }
        if (ToolExecutionAdmission.toolDisabled(toolRegistry, factoryId, tool.getToolName())) {
            return admissionRefusalResponse(tool, intent, factoryId, ToolExecutionAdmission.Refusal.TOOL_DISABLED);
        }
        if (com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview.SOURCE.equals(request.getSourceScope())
                && com.cretas.aims.ai.tool.impl.config.FactoryConfigAgentTool.NAME.equals(tool.getToolName())) {
            return previewFactoryConfiguration(tool, factoryId, request, intent);
        }
        try {
            Map<String, Object> params = TrustedExecutionContext.merge(
                    request.getContext(), factoryId, userId, userRole);
            params.put("userInput", request.getUserInput());
            params.put("intentCode", intent.getIntentCode());

            if (tool instanceof LeaveRequestWithdrawTool withdrawal
                    && withdrawal.conflictingSubject(factoryId, request.getContext(), userId)) {
                return withdrawalSubjectRefused(intent);
            }
            // F2 修复: preview 路径也要抽参. 否则纯自然语言走 preview 时, 必填参数 (如 productTypeId /
            // workProcessNames) 为 null → tool.preview 内 resolve 抛 422, "NL→配工序"第一步就跑不通.
            // 与主执行路径 (executeWithTool 的 LLM 抽参) 一致: 只填缺失的必填项, 不覆盖 context 已有值.
            try {
                Map<String, Object> llmExtractedParams =
                        extractParametersWithLLM(factoryId, request.getUserInput(), tool, params);
                if (tool instanceof LeaveRequestWithdrawTool withdrawal
                        && withdrawal.conflictingSubject(factoryId, llmExtractedParams, userId)) {
                    return withdrawalSubjectRefused(intent);
                }
                if (tool.getAccessMode() == ToolExecutor.AccessMode.READ) {
                    List<String> unsupported = unsupportedPeriods(tool.getParametersSchema(), llmExtractedParams);
                    if (!unsupported.isEmpty()) return unsupportedReadFilter(intent, unsupported);
                }
                Object unsupportedValue = llmExtractedParams.remove(UNSUPPORTED_CONDITIONS);
                if (unsupportedConditionsEnabled && tool.getAccessMode() == ToolExecutor.AccessMode.READ
                        && GUARDED_OPTIONAL_TOOLS.contains(tool.getToolName())) {
                    Map<String, Object> candidate = new HashMap<>(params);
                    candidate.putAll(llmExtractedParams);
                    List<String> unsupported = remainingUnsupportedConditions(unsupportedValue, tool.getParametersSchema(), candidate, factoryNowOrServer(factoryId));
                    if (!unsupported.isEmpty()) {
                        return unsupportedReadFilter(intent, unsupported);
                    }
                }
                if (!llmExtractedParams.isEmpty()) {
                    for (var entry : llmExtractedParams.entrySet()) {
                        if (isBlankParam(params.get(entry.getKey()))) {
                            params.put(entry.getKey(), entry.getValue());
                        }
                    }
                    log.info("Preview 路径 LLM 抽取参数: {}", llmExtractedParams.keySet());
                }
            } catch (Exception ex) {
                log.warn("Preview 路径参数抽取失败 (继续用已有 params): {}", ex.getMessage());
            }

            // Preview must expose the same principal-bound arguments as real execution.
            TrustedExecutionContext.enforcePrincipal(params, factoryId, userId, userRole);
            if (com.cretas.aims.service.intent.PurchaseTaskGrantService.CANONICAL_TOOL.equals(tool.getToolName())) {
                params = controlledPurchase.previewParameters(factoryId, params);
            }

            // 缺「要操作哪一个」(如报工缺工序任务): 不问内部编号, 工具查出本人可选的对象来选 (见 ParameterChoiceResolver)
            if (tool instanceof com.cretas.aims.ai.tool.ParameterChoiceResolver resolver
                    && isBlankParam(params.get(resolver.choiceParameter()))) {
                IntentExecuteResponse asked = resolveChoiceOrAsk(resolver, tool, factoryId, userId, intent, params,
                        request.getUserInput());
                if (asked != null) {
                    return asked;
                }
            }

            String resultJson = runReadOnlyPreview(tool, intent, params, factoryId, userId, userRole);

            IntentExecuteResponse previewResponse = IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status("PREVIEW")
                    .message(resultJson)
                    .executedAt(LocalDateTime.now())
                    .build();

            // P1.5 (2026-07-23 读写分块 spec §5.2): 预览成功即铸绑定 token 并回
            // confirmableAction — 补齐通用工具 TCC 的最后一环 (此前 token 只在
            // 餐饮 agent 工作流铸, 通用预览无 token → confirm() 无从驱动,
            // 确认卡在前端无米下锅)。只对写工具铸 (读工具预览无确认语义)。
            if (writeGuardService.isWriteTool(tool) || writeGuardService.isWriteIntent(intent)) {
                Map<String, Object> previewData = null;
                try {
                    previewData = objectMapper.readValue(resultJson, Map.class);
                } catch (Exception ignore) {
                    // 预览体非 JSON 对象时 previewData 留空, 前端渲染 message 原文
                }
                // 🔴 预览自己说了「不行」(success=false / canDo=false) 就**不铸 token**。
                //    以前只看是不是写工具: 预览失败、超收、任务已完成……照样拿到一张可确认的票,
                //    前端只能自己去 previewData 里翻 canDo 判断要不要亮「确认」——
                //    一个没翻的客户端就能把一次被业务规则拦下的操作确认出去(确认时才 409 或更糟)。
                //    「能不能确认」由产出端说了算: 没有票就没有确认按钮。
                IntentExecuteResponse blocked = blockedPreviewResponse(previewData, intent);
                if (blocked != null) {
                    log.info("预览未通过, 不铸确认 token: tool={}, status={}, reason={}",
                            tool.getToolName(), blocked.getStatus(), blocked.getMessage());
                    if ("NEED_MORE_INFO".equals(blocked.getStatus())) {
                        openPreviewQuestionSession(tool, factoryId, userId, intent, params, previewData, blocked);
                    }
                    return blocked;
                }
                try {
                    // 先提取改前/改后再铸 token — 让 token 侧也持久化对比数据
                    // (审计追溯: intent_preview_tokens.current_values/new_values)。
                    Map<String, Object> tokenCurrentValues = extractPreviewSection(
                            previewData, "currentValues", "currentValue", "current");
                    Map<String, Object> tokenNewValues = extractPreviewSection(
                            previewData, "newValues", "newValue", "proposed");
                    Map<String, Object> boundParams =
                            request.isDigitalCrewDelegationPreview() && tool.getAccessMode() == ToolExecutor.AccessMode.WRITE
                                    && tool instanceof com.cretas.aims.ai.tool.PreviewParameterBinder binder
                                    ? binder.bindPreviewParameters(params, tokenCurrentValues) : params;
                    PreviewSubject subject = previewSubject(tool, boundParams, previewData);
                    PreviewTokenService.BoundTokenRequest tokenRequest = new PreviewTokenService.BoundTokenRequest(
                                            factoryId, userId, null,
                                            intent.getIntentCode(), intent.getIntentName(),
                                            tool.getToolName(), tool.getVersion(),
                                            ToolExecutionMode.EXECUTE,
                                            subject.entityType(), subject.entityId(), subject.operation(),
                                            boundParams,
                                            priorStateSnapshot(tool, previewData),
                                            tokenNewValues != null ? tokenNewValues : java.util.Map.of(),
                                            300);
                    java.util.UUID sourceTurnId = null;
                    try {
                        String ref = request.getSourceTurnId();
                        if (ref != null && ref.matches("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) sourceTurnId = java.util.UUID.fromString(ref);
                    } catch (IllegalArgumentException ignored) { /* Audit reference is optional. */ }
                    com.cretas.aims.entity.intent.IntentPreviewToken boundToken = sourceTurnId == null
                            ? previewTokenService.createBoundToken(tokenRequest)
                            : previewTokenService.createBoundToken(tokenRequest, sourceTurnId);
                    if (com.cretas.aims.service.intent.PurchaseTaskGrantService.CANONICAL_TOOL.equals(tool.getToolName())) {
                        previewData.put("grantId", com.cretas.aims.service.intent.ControlledPurchaseTaskExecutionService.grantId(boundToken.getId()));
                        previewResponse.setResultData(java.util.Map.of("grantId",
                                com.cretas.aims.service.intent.ControlledPurchaseTaskExecutionService.grantId(boundToken.getId())));
                    }
                    // 写操作影响契约 (2026-07-24): 改前/改后 + 确定性影响说明 —
                    // 前端对比表 + 二次确认弹窗的数据源。
                    String actionType = String.valueOf(tool.getActionType());
                    String riskLevel = String.valueOf(tool.getRiskLevel());
                    String impactSummary = buildImpactSummary(
                            actionType, intent.getIntentName(), tokenCurrentValues, tokenNewValues);
                    previewResponse.setAiMode("WRITE");
                    previewResponse.setConfirmableAction(
                            IntentExecuteResponse.ConfirmableAction.builder()
                                    .confirmToken(boundToken.getToken())
                                    .commandDigest(boundToken.getCommandDigest())
                                    .expiresAt(boundToken.getExpiresAt()
                                            .atZone(java.time.ZoneId.systemDefault()).toInstant())
                                    .expiresInSeconds(300)
                                    .description("确认后将实际执行「" + intent.getIntentName() + "」")
                                    .previewData(previewData)
                                    .currentValues(tokenCurrentValues)
                                    .newValues(tokenNewValues)
                                    .impactSummary(impactSummary)
                                    .actionType(actionType)
                                    .riskLevel(riskLevel)
                                    .build());
                } catch (Exception e) {
                    // fail-safe: 铸 token 失败不破坏预览本身 (无 confirmableAction →
                    // 前端按"暂不支持一键确认"降级提示), 但要留痕排查
                    log.warn("预览 token 铸造失败 (预览照常返回): tool={}, error={}",
                            tool.getToolName(), e.getMessage());
                }
            }

            return previewResponse;

        } catch (Exception e) {
            log.error("Tool preview 失败: tool={}, error={}", tool.getToolName(), e.getMessage(), e);
            String errorMsg = "预览失败: " + ErrorSanitizer.sanitize(e);
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .status("FAILED")
                    .message(errorMsg)
                    .formattedText(errorMsg)
                    .executedAt(LocalDateTime.now())
                    .build();
        }
    }

    private static boolean isBlankParam(Object value) {
        return value == null || (value instanceof String s && s.isBlank());
    }

    /**
     * 真实入口在「通用缺参追问」(Slot Filling) 与「W0 写确认」<b>之前</b>先问「要操作哪一个」。
     *
     * <p>prod 2026-11-14 F006: #1706 的选项只挂在 {@link #executeToolPreview} 里, 而两个真实入口第一轮都到不了它 ——
     * 流式先被 7b Slot Filling 截走 (「需要您提供以下信息：1. 请提供工序任务编号」, 回「1」被当成 taskId=1);
     * 普通入口短语快捷通道 → 显式意图 → W0 直接出空确认卡。这里给两处共用同一个出口 ({@link #resolveChoiceOrAsk}),
     * 口径与预览完全相同 (本人 + 未指派 + 主管)。
     *
     * <ul>
     *   <li>工具不是 {@link com.cretas.aims.ai.tool.ParameterChoiceResolver} / 已经带了要选的参数 → null (原流程不变);</li>
     *   <li>多个 → 返回「列出来选」的追问 (开参数收集会话挂选项, 已给的产量带着走); 一个都没有 → 如实说没有;</li>
     *   <li>只有一个 → 把它和抽到的参数写回 {@code request.context}, 返回 null: 调用方照常往下走,
     *       写操作仍停在 W0 写确认 (⛔ 这里不出、也不绕过写确认);</li>
     *   <li>查询失败 → null, 退回原有追问 (不拿假候选顶替)。</li>
     * </ul>
     *
     * @param extract true = 先用与预览同一个抽参方法补参 (普通入口: 还没抽过); 流式入口 7a.5 已抽过传 false
     */
    public IntentExecuteResponse askWhichOneBeforeWriteGuard(ToolExecutor tool, String factoryId,
                                                             IntentExecuteRequest request, AIIntentConfig intent,
                                                             Long userId, String userRole, boolean extract) {
        if (!(tool instanceof com.cretas.aims.ai.tool.ParameterChoiceResolver resolver)
                || request == null || intent == null || userId == null) {
            return null;
        }
        // HR choices expose leave records. Resolve only inside the permission- and switch-checked preview,
        // where conflicting subjects have been checked before trusted principal replacement.
        if (tool instanceof LeaveRequestWithdrawTool) return null;
        var denied = writeConversationAdmission.check(tool, factoryId, userId, intent);
        if (denied.isPresent()) return IntentExecuteResponse.builder().status("NO_PERMISSION")
                .message(denied.get()).formattedText(denied.get()).executedAt(LocalDateTime.now()).build();
        Map<String, Object> context = request.getContext() == null
                ? new HashMap<>() : new HashMap<>(request.getContext());
        if (!isBlankParam(context.get(resolver.choiceParameter()))) {
            return null;
        }
        // 一线没开放的写操作: 不查、不列, 交给原有的拒绝出口 (它们给的才是准确的话)
        if (frontlineWriteDenied(tool, factoryId, intent, userRole) != null) {
            return null;
        }
        try (var egressFactory = com.cretas.aims.service.consent.LlmEgressGuard.analysing(factoryId)) {
            Map<String, Object> params = TrustedExecutionContext.merge(context, factoryId, userId, userRole);
            if (extract) {
                try {
                    Map<String, Object> extracted =
                            extractParametersWithLLM(factoryId, request.getUserInput(), tool, params);
                    if (extracted != null) {
                        extracted.forEach(params::putIfAbsent);
                        extracted.forEach(context::putIfAbsent);
                    }
                } catch (Exception e) {
                    log.warn("写确认前抽参失败 (继续用已有参数): tool={}, error={}", tool.getToolName(), e.getMessage());
                }
                if (!isBlankParam(params.get(resolver.choiceParameter()))) {
                    // 话里本来就带了是哪一个 (「完成 1827 号工序」): 不列, 原流程照常
                    request.setContext(com.cretas.aims.ai.tool.WriteGuardService.withoutCallerConfirmation(context));
                    return null;
                }
            }
            TrustedExecutionContext.enforcePrincipal(params, factoryId, userId, userRole);
            IntentExecuteResponse asked = resolveChoiceOrAsk(resolver, tool, factoryId, userId, intent, params,
                    request.getUserInput());
            if (asked != null) {
                return asked;
            }
            Object picked = params.get(resolver.choiceParameter());
            if (!isBlankParam(picked)) {
                // 只有一个: 带出来, 写进 context (W0 确认卡的 previewParams / Slot Filling 都从这里读)
                context.put(resolver.choiceParameter(), picked);
            }
            request.setContext(com.cretas.aims.ai.tool.WriteGuardService.withoutCallerConfirmation(context));
            return null;
        }
    }

    /**
     * 工具说「要操作哪一个」这个参数缺了: 查本人可选的对象。
     * <ul>
     *   <li>只有一个 → 直接填进 {@code params}, 返回 null 继续走原有预览 (仍出确认卡, 不自动提交);</li>
     *   <li>多个 → 返回追问 (列成序号), 并开参数收集会话挂上选项: 已给的产量等参数带着走, 回「1」/ 说产品名即选中;</li>
     *   <li>一个都没有 → 如实说没有 (不编造), 不出确认卡;</li>
     *   <li>查询出错 → 返回 null, 退回原有的追问 (不拿假候选顶替)。</li>
     * </ul>
     */
    private IntentExecuteResponse resolveChoiceOrAsk(com.cretas.aims.ai.tool.ParameterChoiceResolver resolver,
                                                     ToolExecutor tool, String factoryId, Long userId,
                                                     AIIntentConfig intent, Map<String, Object> params,
                                                     String userInput) {
        com.cretas.aims.ai.tool.ParameterChoiceResolver.Resolution resolution;
        try {
            resolution = resolver.resolveChoices(factoryId, userId, params, userInput);
        } catch (Exception e) {
            log.warn("查本人可选对象失败, 退回原有追问: tool={}, error={}", tool.getToolName(), e.getMessage());
            return null;
        }
        if (resolution == null) {
            return null;
        }
        String param = resolver.choiceParameter();
        switch (resolution.kind()) {
            case SINGLE: {
                if (resolution.choices().size() != 1) {
                    return null;
                }
                params.put(param, resolution.choices().get(0).value());
                log.info("缺 {} 且本人只有一个可选, 直接带出: tool={}, value={}", param, tool.getToolName(),
                        resolution.choices().get(0).value());
                return null;
            }
            case NONE:
                return IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent.getIntentCode())
                        .intentName(intent.getIntentName())
                        .intentCategory(intent.getIntentCategory())
                        .status(PREVIEW_BLOCKED)
                        .message(resolution.message())
                        .formattedText(resolution.message())
                        .aiMode("WRITE")
                        .executedAt(LocalDateTime.now())
                        .build();
            case MANY: {
                if (resolution.choices().isEmpty()) {
                    return null;
                }
                String body = resolution.message();
                IntentExecuteResponse asked = IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent.getIntentCode())
                        .intentName(intent.getIntentName())
                        .intentCategory(intent.getIntentCategory())
                        .status("NEED_MORE_INFO")
                        .aiMode("WRITE")
                        .executedAt(LocalDateTime.now())
                        .build();
                Map<String, Object> missing = new HashMap<>();
                missing.put("missingParameters", List.of(param));
                openPreviewQuestionSession(tool, factoryId, userId, intent, params, missing, asked);
                if ("NO_PERMISSION".equals(asked.getStatus())) return asked;
                boolean attached = false;
                if (asked.getSessionId() != null && conversationService != null) {
                    List<ConversationService.CandidateInfo> options = new ArrayList<>();
                    for (com.cretas.aims.ai.tool.ParameterChoiceResolver.Choice c : resolution.choices()) {
                        options.add(ConversationService.CandidateInfo.builder()
                                .intentCode(c.value()).intentName(c.label())
                                .description(String.join(
                                        com.cretas.aims.service.ClarificationChoiceMatcher.KEYWORD_SEPARATOR, c.keywords()))
                                .build());
                    }
                    attached = conversationService.attachParameterChoices(
                            factoryId, userId, asked.getSessionId(), param, resolver.choiceLabel(), options);
                    if (!attached) {
                        // 没挂上选项 = 回「1」会被当成别的话: 不带会话 (不留一个答不对的追问)
                        log.warn("选项没挂上会话, 追问不带会话: tool={}, session={}", tool.getToolName(), asked.getSessionId());
                        conversationService.cancelConversation(factoryId, userId, asked.getSessionId());
                        asked.setSessionId(null);
                    }
                }
                // 回复有人接才叫用户「回数字」; 没会话时只能请他重新说一遍
                String hint = attached ? resolution.replyHint() : resolution.rephraseHint();
                String text = hint == null || hint.isBlank() ? body : body + "\n" + hint;
                asked.setMessage(text);
                asked.setFormattedText(text);
                asked.setClarificationQuestions(List.of(text));
                return asked;
            }
            default:
                return null;
        }
    }

    /** 预览被业务规则拦下 (canDo=false) 或预览本身失败 (success=false) 时的状态。 */
    static final String PREVIEW_BLOCKED = "PREVIEW_BLOCKED";

    // ==================== 写入确认: 对象与状态绑定 (Fable 审阅 §8.2 / 建议 5) ====================

    /**
     * 本类唯一的工具预览调用点: 预览铸凭据 ({@link #executeToolPreview}) 与确认前重读状态
     * ({@link #recheckPreviewState}) 都走这里 —— 直调 ToolExecutor 的位置受
     * {@code ToolExecutionArchitectureTest} 棘轮约束, 只许收不许增。参数已由调用方按可信主体收口。
     */
    private String runReadOnlyPreview(ToolExecutor tool, AIIntentConfig intent, Map<String, Object> params,
                                      String factoryId, Long userId, String userRole) throws Exception {
        ToolCall toolCall = ToolCall.of(
                java.util.UUID.randomUUID().toString(),
                tool.getToolName(),
                objectMapper.writeValueAsString(params));
        Map<String, Object> context = TrustedExecutionContext.merge(null, factoryId, userId, userRole);
        context.put("intentConfig", intent);
        return tool.preview(toolCall, context);
    }

    static final String WRITE_OUTCOME_UNKNOWN_MESSAGE = "操作结果暂时无法确认，请先在业务页面核对记录，勿重复提交。";

    /** 写操作结果不明 (可能已写入): 统一回执, 确认流程据此把凭据记 OUTCOME_UNKNOWN。 */
    private static IntentExecuteResponse writeOutcomeUnknownResponse(AIIntentConfig intent, ToolExecutor tool) {
        return writeOutcomeUnknownResponse(intent, tool, null);
    }

    /** 带上工具给的出错原因: 结果不明时用户仍要知道它为什么停下。 */
    private static IntentExecuteResponse writeOutcomeUnknownResponse(AIIntentConfig intent, ToolExecutor tool,
                                                                     String reason) {
        String message = reason == null || reason.isBlank()
                ? WRITE_OUTCOME_UNKNOWN_MESSAGE
                : WRITE_OUTCOME_UNKNOWN_MESSAGE + "出错原因：" + reason;
        return IntentExecuteResponse.builder()
                .intentRecognized(true).intentCode(intent.getIntentCode())
                .status("OUTCOME_UNKNOWN").aiMode("WRITE")
                .message(message)
                .formattedText(message)
                .metadata(Map.of("toolName", tool.getToolName(), "retryable", false))
                .executedAt(LocalDateTime.now()).build();
    }

    private boolean isOutcomeUnknownResult(String resultJson) {
        if (resultJson == null) {
            return false;
        }
        try {
            return flaggedOutcomeUnknown(objectMapper.readTree(resultJson));
        } catch (Exception unparsable) {
            return false;
        }
    }

    private static boolean flaggedOutcomeUnknown(com.fasterxml.jackson.databind.JsonNode payload) {
        return payload != null && payload.isObject()
                && payload.path(com.cretas.aims.ai.tool.AbstractBusinessTool.OUTCOME_UNKNOWN_FLAG).asBoolean(false);
    }

    /** 凭据上的对象: 类型、ID、操作。新建型工具没有已存在的对象, ID 记 {@link #NEW_RECORD_ENTITY_ID}。 */
    record PreviewSubject(String entityType, String entityId, String operation) { }

    static final String NEW_RECORD_ENTITY_ID = "NEW";

    private static final java.util.Set<String> PRINCIPAL_PARAMETER_KEYS = java.util.Set.of(
            "factoryId", "factory_id", "tenantId", "tenant_id", "userId", "user_id");

    /**
     * 铸凭据时把对象类型与对象 ID 填上 (以前三个都传 null, 对象只作为参数的一部分进了哈希)。
     * 类型: 预览自报的 entityType, 否则就是工具名 (工具即对象种类); ID: 预览自报的 entityId,
     * 否则按工具声明的必填参数顺序取第一个以 Id / No 结尾的值 (主体参数); 新建型工具取 NEW。
     */
    PreviewSubject previewSubject(ToolExecutor tool, Map<String, Object> params, Map<String, Object> previewData) {
        String entityType = previewText(previewData, "entityType");
        if (entityType == null) {
            entityType = tool.getToolName();
        }
        String entityId = previewText(previewData, "entityId");
        if (entityId == null && params != null) {
            for (String key : requiredParameterNames(tool)) {
                if (key == null || PRINCIPAL_PARAMETER_KEYS.contains(key)
                        || !(key.endsWith("Id") || key.endsWith("No"))) {
                    continue;
                }
                Object value = params.get(key);
                if (value != null && !String.valueOf(value).isBlank()) {
                    entityId = String.valueOf(value);
                    break;
                }
            }
        }
        if (entityId == null && tool.previewCreatesNewRecordOnly()) {
            entityId = NEW_RECORD_ENTITY_ID;
        }
        String operation = tool.getActionType() != null ? tool.getActionType().name() : null;
        return new PreviewSubject(truncate(entityType, 50), truncate(entityId, 100), truncate(operation, 20));
    }

    private static List<String> requiredParameterNames(ToolExecutor tool) {
        Map<String, Object> schema;
        try {
            schema = tool.getParametersSchema();
        } catch (RuntimeException e) {
            return List.of();
        }
        if (schema != null && schema.get("required") instanceof List<?> required) {
            List<String> names = new ArrayList<>();
            for (Object item : required) {
                if (item instanceof String name) {
                    names.add(name);
                }
            }
            return names;
        }
        return List.of();
    }

    private static String previewText(Map<String, Object> previewData, String key) {
        if (previewData == null) {
            return null;
        }
        Object value = previewData.get(key);
        if (value == null && previewData.get("data") instanceof Map<?, ?> nested) {
            value = nested.get(key);
        }
        return value == null || String.valueOf(value).isBlank() ? null : String.valueOf(value);
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 预览给出的改前值快照: 铸凭据时存进凭据、确认时重算后比对。规则只有一份, 在
     * {@link PreviewStateRecheck#priorStateSnapshot} —— 老确认入口与新执行网关共用。
     */
    Map<String, Object> priorStateSnapshot(ToolExecutor tool, Map<String, Object> previewData) {
        return PreviewStateRecheck.priorStateSnapshot(tool, previewData);
    }

    static final String NOT_COMPARABLE_MESSAGE = PreviewStateRecheck.NOT_COMPARABLE_MESSAGE;

    /**
     * 确认时重读对象当前状态 (老确认入口): 用凭据里绑定的参数, 经本类唯一的预览调用点
     * ({@link #runReadOnlyPreview}, 同样的可信上下文、同样的参数形状) 重跑一次只读预览, 判定规则见
     * {@link PreviewStateRecheck#recheck} —— 与 {@code DefaultToolExecutionGateway} 执行前核对同一份。
     */
    PreviewStateRecheck.ConfirmStateCheck recheckPreviewState(ToolExecutor tool, AIIntentConfig intent,
                                                              String storedCurrentValuesJson,
                                                              Map<String, Object> claimedParameters,
                                                              String factoryId, Long userId, String userRole) {
        return PreviewStateRecheck.recheck(tool, storedCurrentValuesJson, claimedParameters, params -> {
            TrustedExecutionContext.enforcePrincipal(params, factoryId, userId, userRole);
            // 出卡之后数据范围被收窄: 确认前的重读同样不返回全厂汇总数
            IntentExecuteResponse scopeDenied = factoryWideWriteDeniedResponse(tool, factoryId, intent, userId, userRole);
            if (scopeDenied != null) {
                throw new com.cretas.aims.exception.BusinessException(403, scopeDenied.getMessage());
            }
            try {
                return runReadOnlyPreview(tool, intent, params, factoryId, userId, userRole);
            } catch (Exception e) {
                log.warn("确认前重读状态失败, 拒绝执行: tool={}, error={}", tool.getToolName(), e.getMessage());
                throw e;
            }
        }, objectMapper);
    }

    /**
     * 预览没通过时给出的回执; 预览通过 (或判不了) 返回 {@code null}。
     *
     * <p>判据与两端客户端此前各自在前端做的那一份相同 (RN {@code blockedPreviewReason}):
     * <ul>
     *   <li>{@code {success:false, error|message}} —— 工具预览失败 / 缺参数</li>
     *   <li>{@code {success:true, data:{canDo:false, message}}} —— 业务边界 (超收 / 状态不对 …)</li>
     * </ul>
     *
     * <p>回执形状 (字段不变, 只是状态与 confirmableAction 不同):
     * <ul>
     *   <li>{@code status}: 工具说缺参数 → {@code NEED_MORE_INFO} (带 clarificationQuestions,
     *       与执行路径 {@link #parseToolResultToResponse} 的映射一致); 其余 → {@link #PREVIEW_BLOCKED}</li>
     *   <li>{@code message / formattedText}: 原因原文 —— web {@code AIQuery} 对非卡片状态渲染 message,
     *       RN 卡片对非 PREVIEW 状态渲染 formattedText ?? message。⚠️ 若仍回 {@code PREVIEW} 而无
     *       confirmableAction, 两端都只会显示一句通用的「暂不支持一键确认」, 原因丢失</li>
     *   <li>{@code resultData}: 完整预览体, 不丢细节</li>
     *   <li>{@code confirmableAction}: 恒为 null —— 没有票就没有确认按钮</li>
     * </ul>
     *
     * <p>⚠️ previewData 为 null (预览体不是 JSON 对象) 时判不了, 维持原行为 (照常铸 token)。
     */
    @SuppressWarnings("unchecked")
    IntentExecuteResponse blockedPreviewResponse(Map<String, Object> previewData, AIIntentConfig intent) {
        if (previewData == null) {
            return null;
        }
        // 「预览说不行」的判据只有一份 (确认前核对的 PRECONDITION_CHANGED 用的也是它)
        String reason = PreviewStateRecheck.blockedReason(previewData);
        String status = PREVIEW_BLOCKED;
        List<String> questions = null;
        if (Boolean.FALSE.equals(previewData.get("success"))) {
            // 审批意图 (APPROVAL-INTENT-PERM-1203): 授权就是工具里的「当前节点处理人」判定, 预览被它拒 = 没有权限,
            // 不是「业务上暂时不行」, 如实标 PERMISSION_DENIED (仍不铸令牌)。
            if ((com.cretas.aims.ai.tool.impl.config.FactoryConfigAgentTool.INTENT.equals(intent.getIntentCode())
                    || "APPROVAL_ACTION_EXECUTE".equals(intent.getIntentCode()))
                    && Integer.valueOf(403).equals(previewData.get("errorCode"))) {
                status = "PERMISSION_DENIED";
            } else if (com.cretas.aims.ai.tool.impl.config.FactoryConfigAgentTool.INTENT.equals(intent.getIntentCode())
                    && Integer.valueOf(400).equals(previewData.get("errorCode"))) {
                status = "VALIDATION_FAILED";
            } else if (Boolean.TRUE.equals(previewData.get("needMoreInfo"))
                    || "NEED_MORE_INFO".equals(previewData.get("status"))) {
                status = "NEED_MORE_INFO";
                Object q = previewData.get("clarificationQuestions");
                if (q instanceof List) {
                    questions = new ArrayList<>();
                    for (Object item : (List<Object>) q) {
                        if (item instanceof String && !((String) item).isBlank()) {
                            questions.add((String) item);
                        }
                    }
                }
            }
        }
        if (reason == null) {
            return null;
        }
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status(status)
                .message(reason)
                .formattedText(reason)
                .clarificationQuestions(questions)
                .resultData(previewData)
                .aiMode("WRITE")
                .executedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 预览发出的追问也要有人接答案 (2026-10-07, prod 真机: 「领用2015胸肉0.1公斤」→ 预览问「要领用哪个批次？」→
     * 答「MT-20260829-9687」被当一句新话, 识别成批次溯源查询, 0.1 公斤丢了)。
     *
     * <p>SSE 入口的 Slot Filling 缺参会开一个参数收集会话, 下一句由 {@code SseStreamingService#streamSlotContinuation}
     * 接着填槽、继续同一个意图。预览出口 (这里) 以前不开 —— 追问发出去就没了下文。现在同样开一个:
     * 意图 = 被预览的意图; 待问的槽 = 工具说缺的那几个 ({@code missingParameters}); 已收集 = 这一轮预览用到的、
     * 工具 schema 声明过的标量参数 (含 quantity=0.1; 待问的槽不带, 免得把「2015胸肉」这种旧值当答案);
     * 会话 id 放进回执 {@code sessionId}, App 把它原样带回下一句。
     *
     * <p>⛔ 不开会话的情况: 没有会话服务 / 没有主体 / 工具没说缺哪个槽 (答案无处可填, 开了只会截走下一句)。
     * 开会话失败不破坏追问本身 (App 退回老行为: 让用户重新说一遍)。
     */
    @SuppressWarnings("unchecked")
    private void openPreviewQuestionSession(ToolExecutor tool, String factoryId, Long userId, AIIntentConfig intent,
                                            Map<String, Object> params, Map<String, Object> previewData,
                                            IntentExecuteResponse asked) {
        if (tool != null && tool.getAccessMode() == ToolExecutor.AccessMode.WRITE) {
            var denied = writeConversationAdmission.check(tool, factoryId, userId, intent);
            if (denied.isPresent()) {
                asked.setStatus("NO_PERMISSION");
                asked.setMessage(denied.get());
                asked.setFormattedText(denied.get());
                asked.setClarificationQuestions(null);
                return;
            }
        }
        if (conversationService == null || userId == null || factoryId == null || previewData == null) {
            return;
        }
        if (!hasBoundFactoryActor(factoryId, userId)) {
            return;
        }
        List<String> missing = new ArrayList<>();
        if (previewData.get("missingParameters") instanceof List<?> names) {
            for (Object n : names) {
                if (n instanceof String s && !s.isBlank() && !missing.contains(s)) {
                    missing.add(s);
                }
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        Map<String, Object> properties = tool.getParametersSchema() != null
                && tool.getParametersSchema().get("properties") instanceof Map
                ? (Map<String, Object>) tool.getParametersSchema().get("properties") : Map.of();
        List<ConversationService.RequiredParameter> required = new ArrayList<>();
        for (String name : missing) {
            Object def = properties.get(name);
            String type = def instanceof Map<?, ?> d && d.get("type") instanceof String t ? t : null;
            Object description = def instanceof Map<?, ?> d2 ? d2.get("description") : null;
            required.add(ConversationService.RequiredParameter.builder()
                    .name(name)
                    .label(description instanceof String text && !text.isBlank() ? text : name)
                    .type(slotTypeOf(type))
                    .collected(false)
                    .build());
        }
        Map<String, Object> collected = SseStreamingService.declaredScalarParams(params, tool);
        missing.forEach(collected::remove);
        try {
            ConversationService.ConversationResponse started = conversationService.startParameterCollection(
                    factoryId, userId, intent.getIntentCode(), intent.getIntentName(), required,
                    asked.getClarificationQuestions() != null ? asked.getClarificationQuestions() : List.of(),
                    collected);
            if (started != null && started.getSessionId() != null && !started.getSessionId().isBlank()) {
                asked.setSessionId(started.getSessionId());
                log.info("预览追问已开参数收集会话: sessionId={}, intent={}, asking={}, carried={}",
                        started.getSessionId(), intent.getIntentCode(), missing, collected.keySet());
            }
        } catch (Exception e) {
            log.warn("预览追问开会话失败 (追问照常返回): intent={}, error={}", intent.getIntentCode(), e.getMessage());
        }
    }

    private boolean hasBoundFactoryActor(String factoryId, Long userId) {
        return com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution()
                .filter(actor -> actor.type() == com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER)
                .filter(actor -> Objects.equals(actor.id(), userId))
                .filter(actor -> Objects.equals(actor.factoryId(), factoryId))
                .isPresent();
    }

    private static String slotTypeOf(String jsonType) {
        if (jsonType == null) {
            return "TEXT";
        }
        switch (jsonType.toLowerCase()) {
            case "integer": return "INTEGER";
            case "number": return "NUMBER";
            case "boolean": return "BOOLEAN";
            default: return "TEXT";
        }
    }

    /**
     * 写操作影响契约 (2026-07-24): 从 doPreview 结果里提取改前/改后小节 —— 规则在
     * {@link PreviewStateRecheck#previewSection} (改前值快照用的也是它, 只留一份)。
     */
    private Map<String, Object> extractPreviewSection(Map<String, Object> previewData, String... keys) {
        return PreviewStateRecheck.previewSection(previewData, keys);
    }

    /**
     * 确定性影响说明 (无 LLM): 按 ActionType 说清"确认后会发生什么", 有对比
     * 数据时附字段变更数。前端二次确认弹窗原文展示。
     */
    private String buildImpactSummary(String actionType, String intentName,
                                      Map<String, Object> currentValues,
                                      Map<String, Object> newValues) {
        String base;
        switch (actionType == null ? "" : actionType) {
            case "DELETE":
                base = "此操作将删除「" + intentName + "」相关数据，确认后立即生效且不可自动恢复。";
                break;
            case "UPDATE":
                base = "此操作将修改「" + intentName + "」相关的现有数据，确认后立即生效。";
                break;
            case "WRITE":
                base = "此操作将写入「" + intentName + "」相关数据，确认后立即生效。";
                break;
            default:
                base = "此操作确认后将立即执行「" + intentName + "」。";
        }
        if (newValues != null && !newValues.isEmpty()) {
            int changed = 0;
            for (Map.Entry<String, Object> e : newValues.entrySet()) {
                Object cur = currentValues != null ? currentValues.get(e.getKey()) : null;
                if (cur == null || !String.valueOf(cur).equals(String.valueOf(e.getValue()))) {
                    changed++;
                }
            }
            if (changed > 0) {
                base += " 本次共 " + changed + " 项字段变更，详见上方对比。";
            }
        }
        return base;
    }

    private static final String[] EMPTY_RESULT_RANGE_KEYS = {
            "dateRange", "period", "month", "startDate", "endDate", "date", "rangeStart", "rangeEnd"};

    /**
     * 「查询成功但没有数据」: data 是空集合/空 Map, 或非空 Map 但每个值都是 null/空集合/空 Map/空串/数值 0。
     * data 为 null 不算(写操作成功也常常没有 data, 仍走「操作已完成。」)。
     */
    @SuppressWarnings("unchecked")
    static boolean isEmptyQueryData(Object data) {
        if (data == null) return false;
        if (data instanceof java.util.Collection<?> c) return c.isEmpty();
        if (!(data instanceof Map<?, ?> map)) return false;
        if (map.isEmpty()) return true;
        boolean sawEmptyContainer = false;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            Object v = e.getValue();
            if (v == null) continue;
            // 查询范围回显(startDate 等)不算「有数据」
            if (v instanceof String && java.util.Arrays.asList(EMPTY_RESULT_RANGE_KEYS).contains(String.valueOf(e.getKey()))) continue;
            if (v instanceof java.util.Collection<?> c) {
                if (!c.isEmpty()) return false;
                sawEmptyContainer = true;
            } else if (v instanceof Map<?, ?> m) {
                if (!m.isEmpty() && !isEmptyQueryData(m)) return false;
                sawEmptyContainer = true;
            } else if (v instanceof String str) {
                if (!str.isBlank()) return false;
            } else if (v instanceof Number n) {
                if (n.doubleValue() != 0d) return false;
            } else {
                return false;
            }
        }
        return sawEmptyContainer;
    }

    @SuppressWarnings("unchecked")
    private static String buildEmptyResultMessage(AIIntentConfig intent, Object data) {
        String subject = intent != null && intent.getIntentName() != null && !intent.getIntentName().isBlank()
                ? "「" + intent.getIntentName() + "」" : "你查询的内容";
        String range = null;
        if (data instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder();
            for (String k : EMPTY_RESULT_RANGE_KEYS) {
                Object v = map.get(k);
                if (v instanceof String str && !str.isBlank()) {
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(str);
                }
            }
            if (sb.length() > 0) range = sb.toString();
        }
        return "查询已完成，" + (range != null ? "在 " + range + " 内" : "这段时间内")
                + "没有找到" + subject + "相关记录。可以换个时间范围或条件再查。";
    }

    private static List<String> nonBlankStrings(Object value) {
        if (!(value instanceof List<?> items)) return List.of();
        return items.stream().filter(String.class::isInstance).map(String.class::cast)
                .filter(item -> !item.isBlank()).toList();
    }

    /**
     * 解析 Tool 执行结果为 IntentExecuteResponse
     */
    @SuppressWarnings("unchecked")
    public IntentExecuteResponse parseToolResultToResponse(String resultJson, AIIntentConfig intent) {
        try {
            Map<String, Object> result = objectMapper.readValue(resultJson, Map.class);

            // 🔴 2026-08-19: 原来是 `getOrDefault("success", true)` —— 把「工具没说成没成」
            //    翻译成「成功了」。本仓形态 A¹⁰: 读不到就炸, 比读到一个假的成功好。
            //    AbstractTool 的 buildSuccessResult / buildErrorResult **都**显式写 success,
            //    所以缺这个键 = 该工具没走标准出口, 属于需要修的工具, 不该被当成成功放行。
            //    这里不抛异常(会把一次查询变成 500), 而是: 不声称成功 + WARN 点名工具。
            Object rawSuccess = result.get("success");
            Boolean success;
            if (rawSuccess instanceof Boolean b) {
                success = b;
            } else {
                success = false;
                log.warn("Tool 结果缺少 success 字段, 按【未成功】处理 (不再默认 true): intent={}, tool={}, keys={}",
                        intent != null ? intent.getIntentCode() : "null",
                        intent != null ? intent.getToolName() : "null",
                        result.keySet());
            }
            Object data = result.get("data");

            String message = (String) result.get("message");
            if (message == null && data instanceof Map) {
                Map<String, Object> dataMap = (Map<String, Object>) data;
                message = (String) dataMap.get("message");
            }
            // 🔴 2026-08-19: 失败侧的文案键是 "error" 而不是 "message" ——
            //    AbstractTool.buildErrorResult 写的是 {"success":false,"error":"<真实原因>"},
            //    而这里此前只找 "message", 于是**每一次工具失败的真实原因都被丢掉**,
            //    掉进下面那句通用兜底。产出端有、消费端找的是另一个键 (形态 B: 投影丢失)。
            if (message == null) {
                Object err = result.get("error");
                if (err == null && data instanceof Map) {
                    err = ((Map<String, Object>) data).get("error");
                }
                if (err != null) {
                    message = String.valueOf(err);
                }
            }
            if (message == null) {
                // Sprint 12: enriched fallback. Bare "执行失败" violates close-gate
                // "≥80-char structured Chinese with concrete 数字/名称/日期, no placeholder".
                if (success && isEmptyQueryData(data)) {
                    // 查询成功但没有数据 ≠ 查询失败: 不能掉进下面「请补充…重试」的引导文案
                    message = buildEmptyResultMessage(intent, data);
                } else if (success) {
                    message = "操作已完成。";
                } else {
                    message = "本次查询没有获得可展示的结果。请补充明确的业务对象、指标和时间范围后重试；"
                            + "如果这些条件已经明确，可能是当前没有匹配数据或服务暂时繁忙。";
                }
            }

            Boolean needMoreInfo = (Boolean) result.getOrDefault("needMoreInfo", false);
            String resultStatus = (String) result.get("status");

            String status;
            List<String> questions = null;
            List<IntentExecuteResponse.MissingParameter> missing = null;
            if (Boolean.TRUE.equals(needMoreInfo) || "NEED_MORE_INFO".equals(resultStatus)) {
                status = "NEED_MORE_INFO";
                questions = nonBlankStrings(result.get("clarificationQuestions"));
                List<String> names = nonBlankStrings(result.get("missingParameters"));
                if (!names.isEmpty()) {
                    missing = new ArrayList<>();
                    for (String name : names) {
                        // Structured clients render the field description instead of the question list.
                        String description = questions.size() == names.size() ? questions.get(missing.size()) : null;
                        missing.add(IntentExecuteResponse.MissingParameter.builder()
                                .parameterName(name).displayName(NeedMoreInfoQuestions.label(name))
                                .parameterType("STRING").required(true).description(description).build());
                    }
                }
            } else if (Boolean.TRUE.equals(success)) {
                status = "SUCCESS";
            } else if (Integer.valueOf(403).equals(result.get("errorCode"))) {
                // 工具里抛的 403 (如待财审的行级拦截): 与 RBAC 拒绝同一个状态, 不再降成笼统的 FAILED / 400
                status = "PERMISSION_DENIED";
            } else {
                status = "FAILED";
            }

            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status(status)
                    .message(message)
                    .auditFailureCode("FAILED".equals(status) ? toolFailureCode(result.get("errorCode")) : null)
                    .clarificationQuestions(questions)
                    .missingParameters(missing)
                    .resultData(data)
                    .readPage("SUCCESS".equals(status) ? ReadPaginationSupport.readPageFromResult(data) : null)
                    .executedAt(LocalDateTime.now())
                    .build();

        } catch (Exception e) {
            // 🔴 2026-08-19: 这里原来返回 status("SUCCESS") + message("执行完成") ——
            //    **解析失败被报成执行成功**。这是「什么指令都操作成功」最直接的一处:
            //    工具结果读不懂时, 我们对用户说的是"干成了"。
            //    ⚠️ 它同时还骗过运维: 日志里是一条 error, 而用户侧和 status 都是成功。
            //    改成如实 FAILED —— 本仓形态 A¹⁰: 读不到就炸, 比读到一个假的成功好。
            log.error("解析 Tool 结果失败: json={}, error={}", resultJson, e.getMessage());
            return IntentExecuteResponse.builder()
                    .intentRecognized(true)
                    .intentCode(intent.getIntentCode())
                    .intentName(intent.getIntentName())
                    .intentCategory(intent.getIntentCategory())
                    .status("FAILED")
                    .message("操作没有完成：系统读不懂这次的执行结果，因此无法确认它是否生效。"
                            + "请先到对应模块核对数据，再决定是否重试；如果反复出现请联系管理员。")
                    .resultData(resultJson)
                    .executedAt(LocalDateTime.now())
                    .build();
        }
    }

    private static String toolFailureCode(Object code) {
        // AbstractTool supplies integer business codes. Never copy arbitrary strings or identifiers.
        return code instanceof Integer n && n >= 100 && n <= 99999 ? "TOOL_ERROR_" + n : "TOOL_FAILED";
    }

    // ==================== 内部方法 ====================

    /**
     * Normal return is not a success verdict. Require explicit Boolean true,
     * matching the public response parser; absent, malformed and negative
     * verdicts must not enter success audit/cache or result-correction retries.
     */
    private boolean isToolResultSuccessful(String resultJson) {
        try {
            Map<?, ?> result = objectMapper.readValue(resultJson, Map.class);
            return result != null && Boolean.TRUE.equals(result.get("success"));
        } catch (Exception ignored) {
            return false;
        }
    }

    private String extractToolFailureMessage(String resultJson) {
        try {
            Map<?, ?> result = objectMapper.readValue(resultJson, Map.class);
            Object error = result.get("error");
            if (error != null) return String.valueOf(error);
            Object data = result.get("data");
            if (data instanceof Map<?, ?> dataMap) {
                Object code = dataMap.get("code");
                if (code != null) return String.valueOf(code);
            }
        } catch (Exception ignored) {
            // parseToolResultToResponse remains the source of the user-facing fallback.
        }
        return "工具结果未明确返回 success=true，无法确认执行成功";
    }

    /**
     * 使用 LLM Tool Calling 从用户输入中提取参数
     */
    private IntentExecuteResponse executeThroughMigrationGateway(
            ToolExecutor selectedTool,
            String factoryId,
            Map<String, Object> parameters,
            AIIntentConfig intent,
            Long userId,
            String userRole) {
        String toolName = selectedTool.getToolName();
        boolean writeTool = writeGuardService != null && writeGuardService.isWriteTool(selectedTool);
        boolean gatewayInvoked = false;
        try {
            String expectedVersion = "material_stock_summary".equals(toolName)
                    || (toolRuntimeRegistry != null && toolRuntimeRegistry.isGoverned(toolName))
                    ? selectedTool.getVersion()
                    : legacyToolMigrationRegistry.expectedVersion(toolName)
                            .orElseThrow(() -> new SecurityException(
                                    "Legacy migration manifest binding disappeared"));
            String callId = "intent-dispatch-" + java.util.UUID.randomUUID();
            ExecutionPrincipal principal;
            try {
                principal = authenticatedToolPrincipalFactory.create(
                        AuthenticatedToolPrincipalFactory.interactiveType(userId), factoryId, userId, userRole);
            } catch (SecurityException noIdentity) {
                return gatewayFailureResponse(intent, toolName, "没有可确认的执行人，未执行「" + toolName + "」。");
            }
            ToolExecutionCommand command = new ToolExecutionCommand(
                    callId,
                    callId,
                    callId + "-trace",
                    toolName,
                    expectedVersion,
                    objectMapper.valueToTree(parameters),
                    principal,
                    ToolExecutionSource.AI_INTENT_DISPATCH,
                    ToolExecutionMode.EXECUTE,
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    Instant.now().plusSeconds(30));
            gatewayInvoked = true;
            ToolExecutionResult gatewayResult = toolExecutionGateway.execute(command);
            if (writeTool && (gatewayResult.status() == com.cretas.aims.ai.tool.gateway.ToolExecutionStatus.OUTCOME_UNKNOWN
                    || flaggedOutcomeUnknown(gatewayResult.payload()))) {
                log.error("Gateway write outcome unknown: tool={}, status={}", toolName, gatewayResult.status());
                return writeOutcomeUnknownResponse(intent, selectedTool);
            }

            IntentExecuteResponse response;
            if (gatewayResult.payload().isObject()
                    && gatewayResult.payload().path("success").isBoolean()) {
                response = parseToolResultToResponse(
                        objectMapper.writeValueAsString(gatewayResult.payload()), intent);
            } else {
                response = IntentExecuteResponse.builder()
                        .intentRecognized(true)
                        .intentCode(intent.getIntentCode())
                        .intentName(intent.getIntentName())
                        .intentCategory(intent.getIntentCategory())
                        .status(gatewayResult.status().name())
                        .message(gatewayResult.message())
                        .formattedText(gatewayResult.message())
                        .executedAt(LocalDateTime.now())
                        .build();
            }
            Map<String, Object> metadata = response.getMetadata() == null
                    ? new HashMap<>()
                    : new HashMap<>(response.getMetadata());
            metadata.put("toolName", toolName);
            metadata.put("executionBoundary", "TOOL_EXECUTION_GATEWAY");
            metadata.put("gatewayStatus", gatewayResult.status().name());
            metadata.put("gatewayAuditEventId", gatewayResult.auditEventId());
            putLastAction(metadata, response.getStatus(), response.getResultData(), intent, toolName, parameters);
            response.setMetadata(metadata);
            return response;
        } catch (Exception gatewayFailure) {
            // A selected migration call never re-enters legacy cache/retry/correction paths.
            log.error("D11B Gateway migration execution failed: tool={}",
                    toolName, gatewayFailure);
            if (writeTool && gatewayInvoked) {
                // 网关已经开始执行写工具后才抛: 写入可能已落下, 不能报失败
                return writeOutcomeUnknownResponse(intent, selectedTool);
            }
            return gatewayFailureResponse(intent, toolName, "Tool gateway execution failed");
        }
    }

    private IntentExecuteResponse gatewayFailureResponse(AIIntentConfig intent, String toolName, String message) {
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status("FAILED")
                .message(message)
                .formattedText(message)
                .metadata(Map.of(
                        "toolName", toolName,
                        "executionBoundary", "TOOL_EXECUTION_GATEWAY",
                        "gatewayStatus", "FAILED"))
                .executedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 工具执行成功后, 把「这一步做了什么」写进 {@code metadata.lastAction} —— App 带回来,
     * 下一句「好了 / 下一个 / 再加十公斤 / 批了吧」才有东西可解读 (见 {@link FollowUpResolver})。
     * 只在 SUCCESS 时产出; 参数只留白名单里的标识 / 数量键 ({@link LastActionContract}),
     * 主体键与自由文本一律不出去。
     */
    private static void putLastAction(Map<String, Object> metadata, String status, Object resultData,
                                      AIIntentConfig intent, String toolName, Map<String, Object> executedParams) {
        if (!"SUCCESS".equals(status)) {
            return;
        }
        Map<String, Object> lastAction = LastActionContract.build(
                intent, toolName, executedParams, resultData, System.currentTimeMillis());
        if (lastAction != null) {
            metadata.put(LastActionContract.CONTEXT_KEY, lastAction);
        }
    }

    /** 确认按钮点回来的追问 (按钮参数里带着规则 id, App 原样转进 context)。 */
    private static boolean isFollowUpConfirmation(IntentExecuteRequest request) {
        return request != null && request.getContext() != null
                && request.getContext().get(FollowUpResolver.FOLLOW_UP_RULE_KEY) instanceof String rule
                && !rule.isBlank();
    }

    /**
     * CRITIC 纠错给回的整套参数同样是 LLM 产出: 改动过的值也要过 {@link LlmParameterGrounding},
     * 没落地的退回原值 (原来没有就去掉) —— 纠错可以改格式、换成用户说过的数, 不能凭空造数或写备注。
     *
     * <p>整套参数被换掉之后, 主体身份 (factoryId / userId / role 及其别名) 按主路径同一个
     * {@link TrustedExecutionContext#enforcePrincipal} 重新绑定: 纠错代理给回的 factoryId=F999 之类
     * 不许到达工具 (以前换完参数就直接序列化执行, 主体由 LLM 输出决定)。两条重试路径都走这里。
     */
    private void replaceWithGroundedCorrection(Map<String, Object> params, Map<String, Object> corrected,
                                               ToolExecutor tool, String factoryId, Long userId,
                                               String userRole) {
        Map<String, Object> previous = new HashMap<>(params);
        Map<String, Object> changed = new HashMap<>();
        for (Map.Entry<String, Object> e : corrected.entrySet()) {
            if (!java.util.Objects.equals(previous.get(e.getKey()), e.getValue())) {
                changed.put(e.getKey(), e.getValue());
            }
        }
        Object userInput = previous.get("userInput");
        LlmParameterGrounding.Result grounded = LlmParameterGrounding.ground(
                changed, previous, userInput instanceof String s ? s : null, tool.getParametersSchema(),
                entityScope(factoryId, tool));
        params.clear();
        params.putAll(corrected);
        params.putAll(grounded.accepted());
        for (String key : grounded.dropped().keySet()) {
            if (previous.containsKey(key)) {
                params.put(key, previous.get(key));
            } else {
                params.remove(key);
            }
        }
        if (!grounded.dropped().isEmpty()) {
            log.info("纠错参数未落地, 已退回原值: tool={}, dropped={}", tool.getToolName(), grounded.dropped());
        }
        TrustedExecutionContext.enforcePrincipal(params, factoryId, userId, userRole);
    }

    /**
     * 没经过识别管线的分支 (短语直达 / 显式意图) 补跑的预处理: 只跑规则 —— 时间归一
     * ({@code preprocessRulesOnly}) 加上有会话时的指代消解 ({@code resolveReferences}), 不做大模型改写。
     * 两个服务没装配 (切片测试) 或用户原话为空时返回 null, 与以前一样不补参数。
     */
    PreprocessedQuery shortcutPreprocess(IntentExecuteRequest request, String factoryId, Long userId) {
        if (queryPreprocessorService == null || request == null
                || request.getUserInput() == null || request.getUserInput().isBlank()) {
            return null;
        }
        try {
            PreprocessedQuery pq = queryPreprocessorService.preprocessRulesOnly(request.getUserInput());
            if (pq == null) {
                return null;
            }
            Map<String, PreprocessedQuery.ResolvedReference> refs = new HashMap<>();
            if (pq.getResolvedReferences() != null) {
                refs.putAll(pq.getResolvedReferences());
            }
            if (request.getSessionId() != null && conversationMemoryService != null) {
                com.cretas.aims.dto.conversation.ConversationContext context =
                        conversationMemoryService.getContext(request.getSessionId());
                if (context != null) {
                    com.cretas.aims.service.QueryPreprocessorService.ReferenceResolutionResult resolved =
                            queryPreprocessorService.resolveReferences(request.getUserInput(), context);
                    if (resolved != null && resolved.isHasResolutions() && resolved.getResolvedEntities() != null) {
                        resolved.getResolvedEntities().forEach((said, e) -> refs.put(said,
                                PreprocessedQuery.ResolvedReference.of(
                                        e.getEntityType(), e.getEntityId(), e.getEntityName(), said)));
                    }
                }
            }
            pq.setResolvedReferences(refs);
            return pq;
        } catch (RuntimeException e) {
            // 补跑失败不拦查询 (与以前「这条分支不补参数」一致), 但要留痕, 不静默
            log.warn("短语直达分支的规则预处理失败, 本次不补时间/指代参数: tool input='{}', error={}",
                    intentInputSummary(request.getUserInput()), e.toString());
            return null;
        }
    }

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private com.cretas.aims.repository.UserRepository priceUserRepository;

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private com.cretas.aims.service.PermissionService pricePermissionService;

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.security.PriceFieldResponseAdvice toolPriceAdvice;

    @Autowired(required = false)
    private ArApAmountAccess arApAmountAccess;

    /**
     * 工艺保密裁剪器 (B104 终审 H1): 工具结果缓存命中后按当前调用者重新裁剪, 缓存键带保密状态指纹。
     * 生产上它是 {@code @Component}, 且 {@code ProcessSecretToolOutputAspect} 构造注入它 —— 缺了应用起不来;
     * 只有不装配它的单元测试为 null (此时缓存行为与之前相同)。
     */
    @Autowired(required = false)
    private com.cretas.aims.service.processsecret.ProcessSecretPayloadScrubber processSecretScrubber;

    private static Map<String, Object> priceScopedCacheParams(Map<String, Object> params, List<?> fingerprint) {
        Map<String, Object> scopedParams = new HashMap<>(params);
        scopedParams.put("__serverToolPriceScope", fingerprint);
        return scopedParams;
    }

    private static Map<String, Object> priceScopedCacheParams(Map<String, Object> params, List<?> fingerprint,
                                                              String processSecretState) {
        Map<String, Object> scopedParams = priceScopedCacheParams(params, fingerprint);
        if (processSecretState != null) scopedParams.put("__serverToolProcessSecretState", processSecretState);
        return scopedParams;
    }

    /** 当前调用者 (与工具出口同一个取法)。 */
    private static AuthenticatedActor processSecretActor() {
        return AuthenticatedActor.fromCurrentExecution().orElse(null);
    }

    /**
     * 缓存键里的工艺保密状态; 没有裁剪器时为 null (不加键)。算不出来 (查库失败) 抛出, 调用方据此不用缓存。
     */
    private String processSecretCacheState(String factoryId) {
        if (processSecretScrubber == null) return null;
        return processSecretScrubber.toolCacheFingerprint(processSecretActor(), factoryId);
    }

    /**
     * 缓存命中的工具结果按当前调用者重新裁剪 (同步 / SSE 共用 executeWithTool, 两个出口都经过这里)。
     * 返回 null 表示不能证明安全 (旧条目没记读数 / 裁剪出错), 调用方改为真实执行。
     */
    private String rescrubCachedToolResult(PriceScopedToolResult cached, String factoryId, String toolName) {
        if (processSecretScrubber == null) return cached.payload();
        var reads = cached.secretReads();
        if (reads == null) return null;
        try {
            String out = processSecretScrubber.scrubToolResult(cached.payload(), objectMapper,
                    processSecretActor(), factoryId, toolName, reads);
            return com.cretas.aims.service.processsecret.ProcessSecretPayloadScrubber.TOOL_RESULT_UNAVAILABLE.equals(out)
                    ? null : out;
        } catch (RuntimeException e) {
            log.warn("[process-secret] cached tool result could not be re-scrubbed, re-executing: tool={}", toolName, e);
            return null;
        }
    }

    private ToolInvocationEntry.Invocation dispatchInvocation(ToolExecutor tool, ToolCall call,
            Map<String, Object> context, Map<String, Object> wgCtx, AIIntentConfig intent) {
        return ToolInvocationEntry.Invocation.of(ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool, call, context)
                .confirmRequired(writeGuardService, wgCtx)
                .writeIntent(intent != null && writeGuardService.isWriteIntent(intent))
                .role(ToolInvocationEntry.RoleGate.rbacDecision(toolRbacEnforcer, tool, wgCtx));
    }

    private IntentExecuteResponse invocationRefusal(ToolExecutor tool, AIIntentConfig intent,
            ToolInvocationEntry.Refused refused) {
        // 入口拒绝 = 没执行, 不重试、不进纠错 (早返回已按同口径放行, 到这里说明前后判定不一致, 按拒绝收口)。
        log.warn("ToolInvocationEntry refused at SITE B: tool={}, reason={}",
                tool.getToolName(), refused.getReason());
        boolean writeRefused = refused.getReason()
                == ToolInvocationEntry.Reason.WRITE_UNCONFIRMED;
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent != null ? intent.getIntentCode() : null)
                .status(writeRefused ? "WRITE_CONFIRM_REQUIRED" : "PERMISSION_DENIED")
                .message(refused.getMessage())
                .formattedText(refused.getMessage())
                .requiresApproval(writeRefused ? Boolean.TRUE : null)
                .aiMode(writeRefused ? "WRITE" : null)
                .executedAt(LocalDateTime.now())
                .build();
    }

    private ToolReadAccess toolReadAccess(String factoryId, Long userId, String userRole, boolean refreshLedger) {
        if (toolPriceAdvice == null && arApAmountAccess == null) return null;
        var actor = AuthenticatedActor.fromCurrentExecution()
                .filter(identity -> java.util.Objects.equals(identity.id(), userId)
                        && (identity.isPlatformAdmin() || java.util.Objects.equals(identity.factoryId(), factoryId))
                        && java.util.Objects.equals(identity.role(), userRole))
                .orElse(null);
        return ToolReadAccess.resolve(toolPriceAdvice, arApAmountAccess, factoryId, actor, refreshLedger);
    }

    /**
     * 直调分支执行工具时的价格可见性: 与 Gateway (ToolPrincipalPolicy) 同三项 ——
     * 默认价格权限、采购价 (按权限配置, S5-12)、采购或财务价。用户查不到 ⇒ 全部隐藏 (fail closed)。
     * 两个依赖没装配 (切片测试) 时不改上下文。
     */
    com.cretas.aims.security.PriceSensitiveContext.Scope priceScopeFor(String factoryId, Long userId) {
        if (priceUserRepository == null || pricePermissionService == null) {
            return () -> { };
        }
        java.util.Set<String> hidden = new java.util.HashSet<>();
        var actor = AuthenticatedActor.fromCurrentExecution().filter(a ->
                a.type() == com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER
                        && java.util.Objects.equals(a.id(), userId)
                        && factoryId != null && factoryId.equals(a.factoryId())).orElse(null);
        com.cretas.aims.entity.User user = actor == null ? null
                : priceUserRepository.findByIdAndFactoryId(userId, factoryId).orElse(null);
        com.cretas.aims.security.PriceVisibility visibility =
                new com.cretas.aims.security.PriceVisibility(pricePermissionService);
        if (user == null || !pricePermissionService.hasPermission(user,
                com.cretas.aims.security.PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)) {
            hidden.add(com.cretas.aims.security.PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
        }
        if (user == null || !visibility.canView(user, com.cretas.aims.security.PriceSensitive.PURCHASE)) {
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE);
        }
        if (user == null || !visibility.canView(user, com.cretas.aims.security.PriceSensitive.PURCHASE_PRICE)) {
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE_PRICE);
            // Purchase entities still use PURCHASE so approval endpoints can remap them.
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE);
        }
        if (user == null || !visibility.canView(user, com.cretas.aims.security.PriceSensitive.PURCHASE_OR_FINANCE)) {
            hidden.add(com.cretas.aims.security.PriceSensitive.PURCHASE_OR_FINANCE);
        }
        return com.cretas.aims.security.PriceSensitiveContext.scopedSpecs(hidden);
    }

    /** 工具 schema 顶层开关: 只有可选参数的工具要不要在执行前让大模型抽可选参数 (默认不抽)。 */
    public static final String EXTRACT_OPTIONAL_FLAG = "x-llm-extract-optional";
    /**
     * 只有可选参数的工具点名「这几个可选参数由模型按 schema 描述来填」(值是参数名列表)。
     * 与 {@link #EXTRACT_OPTIONAL_FLAG} 的区别: 发给模型的 schema 只剩点名的参数, 模型回的别的参数一律不收 ——
     * 状态 / 日期 / 页码这类已有确定性来源的参数不会被模型顺手「补」一个 (见 StatusFilter 的说明)。
     * 12-15「哪个客户买得最多」: order_list 的 groupBy 只能靠工具里的整句子串猜, 换个说法就落回普通列表。
     */
    public static final String EXTRACT_OPTIONAL_ONLY = "x-llm-extract-optional-only";
    /** Date-only model completion for scope-sensitive reports. */
    public static final String STRUCTURED_DATES = "x-structured-dates-only";

    /** {@link #EXTRACT_OPTIONAL_ONLY} 点名且 schema 里确有的参数名; 有必填参数的工具不适用 (空)。 */
    static List<String> optionalOnlyNames(Map<String, Object> schema, Map<String, Object> properties, boolean optionalOnly) {
        if (!optionalOnly || !(schema.get(EXTRACT_OPTIONAL_ONLY) instanceof Collection<?> names)) return List.of();
        return names.stream().filter(String.class::isInstance).map(String.class::cast)
                .filter(properties::containsKey).distinct().collect(Collectors.toList());
    }

    private abstract static class StrictParameterExtractionException extends RuntimeException {
        abstract String userMessage();
    }
    private static final class MaterialParameterExtractionException extends StrictParameterExtractionException {
        @Override String userMessage() { return "原料批次查询条件暂时无法识别，未执行查询，请稍后重试。"; }
    }
    private static final class CustomerParameterExtractionException extends StrictParameterExtractionException {
        @Override String userMessage() { return "客户查询条件暂时无法识别，未执行查询，请稍后重试。"; }
    }

    /** 严格客户抽取给出的 keyword (规整后) 必须是用户原话的子串, 否则是模型编的, 视为抽取失败。 */
    private static boolean customerKeywordGrounded(String keyword, String userInput) {
        if (userInput == null) return false;
        String key = FactoryEntityResolver.fullKey(keyword);
        if (key.isEmpty() || !FactoryEntityResolver.fullKey(userInput).contains(key)) return false;
        // 单字姓名也可检索，但不能把原话中的助词或通配符当作客户名。
        return key.codePointCount(0, key.length()) > 1
                || (Character.isLetter(key.codePointAt(0)) && !IntentPreprocessor.isStopWord(key));
    }

    public static final String FACTORY_CONFIG_EXTRACTION_UNAVAILABLE =
            "暂时没能识别这句话要修改的设置，没有生成预览，也没有修改任何设置。请稍后再试。";

    private IntentExecuteResponse previewFactoryConfiguration(ToolExecutor tool, String factoryId,
            IntentExecuteRequest request, AIIntentConfig intent) {
        IntentExecuteResponse result;
        try {
            configurationAssistant.requireAccess(factoryId);
            var arguments = extractParametersWithLLM(factoryId, request.getUserInput(), tool, Map.of(),
                    configurationAssistant.parametersSchema());
            // 抽取工具强制调用, action 必填且自带 clarify: 没有 action = 模型没答 (超时 / 脱敏拒发 / 没按要求回),
            // 不是用户没说清。如实报失败, 不让用户反复改写句子。
            result = arguments.get("action") instanceof String
                    ? configurationAssistant.preview(factoryId, request.getUserInput(), arguments)
                    : IntentExecuteResponse.builder().status("FAILED")
                            .message(FACTORY_CONFIG_EXTRACTION_UNAVAILABLE).build();
        } catch (com.cretas.aims.exception.BusinessException error) {
            String status = switch (error.getCode()) {
                case 403 -> "PERMISSION_DENIED";
                case 400 -> "VALIDATION_FAILED";
                default -> "FAILED";
            };
            result = IntentExecuteResponse.builder().status(status).message(error.getMessage()).build();
        }
        result.setIntentRecognized(true);
        result.setIntentCode(intent.getIntentCode());
        result.setIntentName(intent.getIntentName());
        result.setIntentCategory(intent.getIntentCategory());
        return result;
    }

    Map<String, Object> extractParametersWithLLM(String userInput, ToolExecutor tool,
                                                          Map<String, Object> existingParams) {
        return extractParametersWithLLM(null, userInput, tool, existingParams);
    }

    /**
     * @param factoryId 服务端认定的工厂 (路径 / 可信执行上下文, ⛔ 不取请求 context 里客户端给的值):
     *                  按这家的工艺保密产品名脱敏原话。平台账号替某厂执行时必须带, 否则外发被拒 (不抽参)。
     */
    Map<String, Object> extractParametersWithLLM(String factoryId, String userInput, ToolExecutor tool,
                                                 Map<String, Object> existingParams) {
        return extractParametersWithLLM(factoryId, userInput, tool, existingParams, null);
    }

    private Map<String, Object> extractParametersWithLLM(String factoryId, String userInput, ToolExecutor tool,
            Map<String, Object> existingParams, Map<String, Object> schemaOverride) {
        Map<String, Object> extractedParams = new HashMap<>();
        boolean strictMaterial = "material_batch_query".equals(tool.getToolName());
        boolean blankCustomerSearch = "customer_search".equals(tool.getToolName())
                && (existingParams.get("keyword") == null || existingParams.get("keyword").toString().isBlank());
        // 已点名时保留按名档案读取，不能让抽出的 keyword 把它换成模糊搜索。
        Optional<String> target = blankCustomerSearch
                ? com.cretas.aims.ai.tool.NamedReadQuery.structuredTargetInput(userInput, NamedReadPhrases.Domain.CUSTOMER)
                : Optional.empty();
        boolean structuredCustomer = target.isPresent();
        boolean strictCustomer = blankCustomerSearch && !structuredCustomer;
        boolean extractedSuccessfully = false;
        String probeOutcome = null;
        try {
            Map<String, Object> parametersSchema = schemaOverride == null ? tool.getParametersSchema() : schemaOverride;
            boolean guardedOptional = tool.getToolName() != null && GUARDED_OPTIONAL_TOOLS.contains(tool.getToolName());
            boolean checkWeek = schemaOverride == null && tool.getAccessMode() == ToolExecutor.AccessMode.READ
                    && (unsupportedConditionsEnabled || !guardedOptional)
                    && !ReadTurnParameters.properties(parametersSchema).containsKey("week")
                    && mayNeedWeekExtraction(target.orElse(userInput));
            if (structuredCustomer && !checkWeek) return extractedParams;
            if (checkWeek && parametersSchema == null) parametersSchema = Map.of();
            if (!checkWeek && (parametersSchema == null || parametersSchema.isEmpty())) {
                if (strictMaterial) throw new MaterialParameterExtractionException();
                if (strictCustomer) throw new CustomerParameterExtractionException();
                return extractedParams;
            }

            @SuppressWarnings("unchecked")
            List<String> requiredParams = (List<String>) parametersSchema.get("required");
            // Optional-only tools still carry user-specified filters (period, comparison, days).
            Map<String, Object> properties = parametersSchema.get("properties") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            // ⛔ 只对显式声明 x-llm-extract-optional=true 的工具抽可选参数 (organizer 审 #967):
            // 这里每次工具执行都会进来, 不加开关等于给所有只有可选参数的读工具每次多一次大模型调用 (延迟 + 费用)。
            boolean optionalOnly = requiredParams == null || requiredParams.isEmpty();
            List<String> onlyNames = optionalOnlyNames(parametersSchema, properties, optionalOnly);
            if (!onlyNames.isEmpty()) {
                properties = new java.util.LinkedHashMap<>(properties);
                properties.keySet().retainAll(onlyNames);
                parametersSchema = new java.util.LinkedHashMap<>(parametersSchema);
                parametersSchema.put("properties", properties);
            }
            boolean addUnsupported = tool.getAccessMode() == ToolExecutor.AccessMode.READ
                    && guardedOptional && unsupportedConditionsEnabled;
            boolean extractOptional = addUnsupported || ((Boolean.TRUE.equals(parametersSchema.get(EXTRACT_OPTIONAL_FLAG))
                    || !onlyNames.isEmpty()) && !guardedOptional);
            boolean hasAnyOfGroups = !ToolParameterGroups.groups(parametersSchema).isEmpty();
            if (!checkWeek && optionalOnly && !extractOptional && !hasAnyOfGroups) {
                if (strictMaterial) throw new MaterialParameterExtractionException();
                if (strictCustomer) throw new CustomerParameterExtractionException();
                return extractedParams;
            }
            if (addUnsupported) {
                parametersSchema = new java.util.LinkedHashMap<>(parametersSchema);
                properties = new java.util.LinkedHashMap<>(properties);
                properties.putIfAbsent("week", WEEK_FILTER);
                properties.put(QUERY_SUBJECT, QUERY_SUBJECT_PROPERTY);
                properties.put(UNSUPPORTED_CONDITIONS, UNSUPPORTED_CONDITIONS_PROPERTY);
                parametersSchema.put("properties", properties);
            }
            boolean groundRelativeDates = Boolean.TRUE.equals(parametersSchema.get("x-llm-relative-dates"));
            // Writes can opt in to filling optional fields even when the order and amount are already bound.
            boolean fillMissing = Boolean.TRUE.equals(parametersSchema.get("x-llm-extract-missing-optional"));
            Collection<String> candidates = fillMissing ? properties.keySet()
                    : (optionalOnly || (groundRelativeDates && extractOptional))
                    ? (extractOptional ? properties.keySet().stream()
                            .filter(name -> !QUERY_SUBJECT.equals(name)).collect(Collectors.toList()) : List.<String>of())
                    : requiredParams;
            java.util.function.Predicate<String> given = p -> !isBlankParam(existingParams.get(p));
            List<String> missingParams = candidates.stream()
                    .filter(given.negate())
                    .collect(Collectors.toList());
            // 「至少给一个」组 (见 ToolParameterGroups): 必填已齐也要抽, 否则问句里的客户名 / 销售单号到不了工具
            for (String name : ToolParameterGroups.missingMembers(parametersSchema, given)) {
                if (!missingParams.contains(name)) {
                    missingParams.add(name);
                }
            }

            if (addUnsupported && !missingParams.contains(UNSUPPORTED_CONDITIONS)) missingParams.add(UNSUPPORTED_CONDITIONS);
            boolean weekOnly = checkWeek && (structuredCustomer || missingParams.isEmpty());
            if (weekOnly) {
                // No business extraction was pending. Preserve the existing bound
                // arguments even if this optional probe returns no tool call.
                strictMaterial = false;
                strictCustomer = false;
                parametersSchema = Map.of("type", "object", "properties", Map.of("week", WEEK_FILTER));
            } else if (checkWeek && !addUnsupported) {
                parametersSchema = new java.util.LinkedHashMap<>(parametersSchema);
                properties = new java.util.LinkedHashMap<>(properties);
                properties.put("week", WEEK_FILTER);
                parametersSchema.put("properties", properties);
            } else if (missingParams.isEmpty()) {
                return extractedParams;
            }

            log.info("工具 {} 启动 LLM 参数提取: {}", tool.getToolName(), weekOnly ? List.of("week") : missingParams);

            Tool extractionTool = Tool.of(
                    "extract_parameters",
                    "从用户输入中提取 " + tool.getToolName() + " 操作所需的参数",
                    parametersSchema
            );

            String systemPrompt = parameterExtractionPrompt(tool, addUnsupported);
            boolean structuredDates = Boolean.TRUE.equals(parametersSchema.get(STRUCTURED_DATES));
            if (structuredDates) {
                systemPrompt += "\n仅返回 startDate、endDate 两个含首尾的 yyyy-MM-dd 日期。单日两端相同，未指定期间省略。";
            }
            if (groundRelativeDates || structuredDates) {
                systemPrompt += com.cretas.aims.service.FormRelativeDateResolver.calendarForPrompt(
                        LlmParameterGrounding.relativeDateToday());
            }

            // 原话里的号码 / 人名 / 公司名 / 保密产品名换代号再发; 抽出的参数换回真值后再做落地校验; 脱敏不了就不抽
            LlmEgressRedactor.Result redacted = llmEgressGuard.texts(PARAM_EGRESS_SITE, factoryId, systemPrompt, userInput);
            if (redacted.refused()) {
                if (strictMaterial) throw new MaterialParameterExtractionException();
                if (strictCustomer) throw new CustomerParameterExtractionException();
                return extractedParams;
            }
            // 严格抽取必须强制调用抽取工具: 不强制时「模型没调工具」既可能是没参数也可能是失败, 分不清。
            // Count only an additional call, never a field piggybacking on business extraction.
            if (weekOnly) probeOutcome = "empty";
            ChatCompletionResponse response = strictMaterial || strictCustomer || schemaOverride != null
                    ? dashScopeClient.chatWithTools(redacted.text(0), redacted.text(1), List.of(extractionTool),
                            Map.of("type", "function", "function", Map.of("name", "extract_parameters")))
                    : dashScopeClient.chatWithTools(redacted.text(0), redacted.text(1), List.of(extractionTool));

            if (weekOnly && (response == null || response.hasError())) {
                if (response != null) probeOutcome = "error";
                return Map.of();
            }
            if (dashScopeClient.hasToolCalls(response)) {
                ToolCall toolCall = dashScopeClient.getFirstToolCall(response);
                if (toolCall != null && toolCall.getFunction() != null) {
                    String argumentsJson = redacted.restoreJsonText(toolCall.getFunction().getArguments());
                    if (argumentsJson != null && !argumentsJson.isEmpty()) {
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> args = objectMapper.readValue(argumentsJson, Map.class);
                            Map<String, Object> raw = new HashMap<>();
                            for (Map.Entry<String, Object> entry : args.entrySet()) {
                                if (entry.getValue() != null &&
                                    !(entry.getValue() instanceof String && ((String) entry.getValue()).isEmpty())) {
                                    raw.put(entry.getKey(), entry.getValue());
                                }
                            }
                            // Check before optional-name filtering, grounding or entity lookups.
                            if (checkWeek && !isBlankParam(raw.get("week"))) {
                                if (weekOnly) probeOutcome = "filled";
                                return Map.of("week", raw.get("week"));
                            }
                            if (weekOnly) return Map.of();
                            if (!onlyNames.isEmpty()) raw.keySet().retainAll(onlyNames);
                            if (structuredDates && !onlyNames.isEmpty()) {
                                // ISO dates are validated at dispatch. Never derive dates from the utterance.
                                return raw;
                            }
                            // Grounding may discard a conflicting numeric id. Keep the refusal, never the id.
                            if (tool instanceof LeaveRequestWithdrawTool withdrawal
                                    && withdrawal.conflictingSubject(factoryId, raw, existingParams.get(TRUSTED_ACTOR_KEY))) {
                                extractedParams.put("applicantScope", "OTHER");
                                return extractedParams;
                            }
                            if (strictMaterial && raw.get("materialTypeId") instanceof String id
                                    && (userInput == null || !userInput.contains(id))) {
                                raw.remove("materialTypeId");
                            }
                            Object queryScope = strictMaterial ? raw.remove("queryScope") : null;
                            if (queryScope != null && !List.of("ALL", "FILTERED").contains(queryScope)) {
                                throw new MaterialParameterExtractionException();
                            }
                            // LLM 给的数字 / 备注必须在用户原话或上下文里落得了地, 否则丢掉 (参数保持缺失,
                            // 必填的由工具走 NEED_MORE_INFO 追问)。规则只有一份, 见 LlmParameterGrounding。
                            if (addUnsupported) {
                                // 查询主题不是筛选条件: 先按模型自己回的 querySubject 把主题从条件里分出去,
                                // querySubject 本身不是工具参数, 不往下传 (不执行、不学习)。
                                Object subject = raw.remove(QUERY_SUBJECT);
                                if (raw.containsKey(UNSUPPORTED_CONDITIONS)) {
                                    raw.put(UNSUPPORTED_CONDITIONS, rowNarrowingConditions(factoryId, userInput, tool,
                                            raw.get(UNSUPPORTED_CONDITIONS), subject));
                                }
                                // Refusal must precede entity resolution, which can itself read repositories.
                                LlmParameterGrounding.Result preliminary = LlmParameterGrounding.groundForRefusalOnly(
                                        raw, existingParams, userInput, parametersSchema);
                                Map<String, Object> candidateParams = new HashMap<>(existingParams);
                                candidateParams.putAll(preliminary.accepted());
                                List<String> precheck = remainingUnsupportedConditions(
                                        preliminary.accepted().get(UNSUPPORTED_CONDITIONS),
                                        tool.getParametersSchema(), candidateParams, factoryNowOrServer(factoryId));
                                if (!precheck.isEmpty()) {
                                    extractedParams.put(UNSUPPORTED_CONDITIONS, precheck);
                                    return extractedParams;
                                }
                            }
                            if (tool instanceof LeaveRequestWithdrawTool withdrawal) {
                                // The streaming extractor only carries the actor, not the utterance, in existingParams.
                                if (!withdrawal.literalRequestId(userInput, raw.get(withdrawal.choiceParameter()))) {
                                    raw.remove(withdrawal.choiceParameter());
                                }
                            } else {
                                dropUnofferedChoice(tool, factoryId, raw, existingParams);
                            }
                            LlmParameterGrounding.Result grounded = LlmParameterGrounding.ground(
                                    raw, existingParams, userInput, parametersSchema,
                                    entityScope(factoryId, tool));
                            if (strictMaterial && grounded.dropped().containsKey("materialName")) {
                                throw new MaterialParameterExtractionException();
                            }
                            // LlmParameterGrounding 不丢 keyword (自由文本直接放行), 这里自己核:
                            // 非空但不在原话里 (模型编的) 算抽取失败; 全空白当作没给。
                            if (strictCustomer && raw.get("keyword") instanceof String kw && !kw.isBlank()
                                    && !customerKeywordGrounded(kw, userInput)) {
                                throw new CustomerParameterExtractionException();
                            }
                            if (strictCustomer && Boolean.TRUE.equals(raw.get("listAll"))
                                    && !redacted.unchangedExceptPhones(1, userInput)) {
                                throw new CustomerParameterExtractionException();
                            }
                            if (strictCustomer && (!(raw.get("keyword") instanceof String kw) || kw.isBlank())
                                    && !Boolean.TRUE.equals(raw.get("listAll"))) {
                                throw new CustomerParameterExtractionException();
                            }
                            extractedParams.putAll(grounded.accepted());
                            if (fillMissing) extractedParams.keySet().retainAll(missingParams);
                            if ("customer_search".equals(tool.getToolName())) extractedParams.remove("listAll");
                            if (strictMaterial && factoryEntityResolver != null && factoryId != null
                                    && !given.test("batchNumber") && !given.test("materialName")
                                    && !grounded.accepted().containsKey("materialName")
                                    && extractedParams.get("batchNumber") instanceof String batch && !batch.isBlank()
                                    && userInput != null && FactoryEntityResolver.fullKey(userInput)
                                            .contains(FactoryEntityResolver.fullKey(batch))) {
                                var exact = factoryEntityResolver.materialReadCatalog(factoryId).resolveExact(batch.trim());
                                if (exact.status() == FactoryEntityResolver.Status.UNIQUE) {
                                    extractedParams.remove("batchNumber");
                                    extractedParams.put("materialName", batch.trim());
                                    log.info("抽取的批次号精确匹配本厂唯一原料名，改按原料查询: factoryId={}, materialName={}", factoryId, batch.trim());
                                }
                            }
                            if (queryScope != null) extractedParams.put("queryScope", queryScope);
                            extractedSuccessfully = true;
                            if (!grounded.dropped().isEmpty()) {
                                log.info("LLM 参数未落地, 已丢弃: tool={}, dropped={}",
                                        tool.getToolName(), grounded.dropped());
                            }
                            log.info("LLM 参数提取成功: tool={}, extracted={}", tool.getToolName(), extractedParams.keySet());
                        } catch (JsonProcessingException e) {
                            if (weekOnly) {
                                probeOutcome = "error";
                                return Map.of();
                            }
                            log.warn("解析 LLM 返回的参数失败: {}", e.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            if (probeOutcome != null) {
                Throwable cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e);
                probeOutcome = cause instanceof java.net.SocketTimeoutException
                        || cause instanceof java.util.concurrent.TimeoutException
                        || cause instanceof java.net.http.HttpTimeoutException ? "timeout" : "error";
                return Map.of();
            }
            if (strictMaterial) throw new MaterialParameterExtractionException();
            if (strictCustomer) throw new CustomerParameterExtractionException();
            log.error("LLM 参数提取异常: tool={}, error={}", tool.getToolName(), e.getMessage(), e);
        } finally {
            if (probeOutcome != null) {
                log.info("weekExtraction.triggered tool={} outcome={}", tool.getToolName(), probeOutcome);
            }
        }
        if (strictMaterial && !extractedSuccessfully) throw new MaterialParameterExtractionException();
        if (strictCustomer && !extractedSuccessfully) throw new CustomerParameterExtractionException();
        return extractedParams;
    }

    /**
     * B690 (prod 2026-12-12 F006「我要报工，产量100」): 模型把唯一的数字 100 也填进了 taskId, 落地校验让 taskId
     * 先认领了这个数, 产量反被丢掉; 随后 taskId 非空, 列可报工序被整段跳过, 第 1 轮直接出一张用户没选过的确认卡。
     *
     * <p>「要操作哪一个」参数 ({@link com.cretas.aims.ai.tool.ParameterChoiceResolver#choiceParameter()}) 的合法值
     * 只来自工具查出的本人可选集合: 模型给的值不是其中一项 (同厂、同一可信 userId, 见
     * {@link com.cretas.aims.ai.tool.ParameterChoiceResolver#isOfferedChoice}) 就在<b>落地校验之前</b>去掉 ——
     * 它不认领原话里的数, 那个数照常给数量类参数作证; 参数保持缺失, 由列选项出口照常列出来选。
     * 与已有值相同 (上一轮选中带来的) 不动。不知道是谁 / 查询出错 → 同样去掉 (不拿没核过的编号顶替)。
     */
    /**
     * 抽参的已有参数里「服务端认定的操作人」键: 派发层各调用点经 {@link TrustedExecutionContext#merge} 绑定,
     * 流式 7a.5 显式放入 (覆盖客户端给的)。不是任何工具的 schema 参数。
     */
    static final String TRUSTED_ACTOR_KEY = "actorUserId";

    private void dropUnofferedChoice(ToolExecutor tool, String factoryId, Map<String, Object> raw,
                                     Map<String, Object> existingParams) {
        if (!(tool instanceof com.cretas.aims.ai.tool.ParameterChoiceResolver resolver)) {
            return;
        }
        String key = resolver.choiceParameter();
        Object value = raw.get(key);
        if (key == null || value == null) {
            return;
        }
        Object existing = existingParams.get(key);
        if (!isBlankParam(existing) && com.cretas.aims.ai.tool.ParameterChoiceResolver.sameChoiceValue(
                String.valueOf(existing), value)) {
            return;
        }
        Long userId = existingParams.get(TRUSTED_ACTOR_KEY) instanceof Number n ? Long.valueOf(n.longValue()) : null;
        boolean offered;
        try {
            Map<String, Object> scope = new HashMap<>(existingParams);
            scope.remove(key);
            offered = userId != null && resolver.isOfferedChoice(factoryId, userId, scope, value);
        } catch (RuntimeException e) {
            log.warn("核对模型给的 {} 是否本人可选失败, 按没给处理: tool={}, error={}",
                    key, tool.getToolName(), e.getMessage());
            offered = false;
        }
        if (!offered) {
            raw.remove(key);
            log.info("模型给的 {} 不是本人可选的一项, 落地校验前丢弃: tool={}", key, tool.getToolName());
        }
    }

    private static String parameterExtractionPrompt(ToolExecutor tool, boolean reportsUnsupportedConditions) {
        String prompt = baseParameterExtractionPrompt(tool);
        if (!reportsUnsupportedConditions) return prompt;
        return prompt + """

                区分「查什么」和「限定哪一部分」:
                - querySubject 填用户要查的对象、指标或报表名称（查什么数据）。它是查询主题，不是筛选条件
                - unsupportedConditions 只填把结果限定到其中一部分的条件（某个具体的取值范围），
                  并且本工具其他字段表达不了；只说明查什么的词（如报表名里的词）不算限定条件；
                  限定条件即使也写进了 querySubject，仍要列在 unsupportedConditions 里
                - 用户没有提限定条件时，unsupportedConditions 返回空数组
                """;
    }

    private static String baseParameterExtractionPrompt(ToolExecutor tool) {
        return String.format("""
                你是一个参数提取助手。你的任务是从用户的自然语言输入中提取操作所需的参数。

                当前操作: %s
                操作描述: %s

                请仔细分析用户输入，提取其中包含的参数值。
                - 如果用户明确提供了某个参数的值，请提取它
                - 如果用户没有提供某个参数，不要猜测或编造，直接忽略该参数（不要填 0 或默认值）
                - 参数值应该是用户原文中的信息，不要修改或翻译
                - 同一个数字只填给一个参数；备注、原因、说明这类文字参数只照抄用户原话，
                  用户没说就不填，不要写你自己的分析或提示

                请使用 extract_parameters 工具返回提取的参数。
                """, tool.getToolName(), tool.getDescription() != null ? tool.getDescription() : "执行业务操作");
    }

    /**
     * ARCH-LLM-TOOLS-P2 读工具新路径专用: 参数已由选工具的模型填好, 这里只用同一份抽参提示再问一次
     * 「用户有没有提本工具表达不了的条件」, 抽出的其他参数一律不用。
     *
     * @return 本次执行参数 ({@code params}) 带不走的条件; {@code null} = 没判出来 (脱敏拒发、模型没按要求回、
     *         没回 unsupportedConditions 字段、回的不是字符串数组、调用异常), 调用方必须拒绝执行,
     *         不能当成「没有这类条件」
     */
    @SuppressWarnings("unchecked")
    List<String> unsupportedConditionsForModelFilledRead(String factoryId, String userInput, ToolExecutor tool,
                                                         Map<String, Object> params) {
        try {
            Map<String, Object> base = tool.getParametersSchema();
            Map<String, Object> schema = base == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(base);
            Map<String, Object> properties = schema.get("properties") instanceof Map<?, ?> p
                    ? new java.util.LinkedHashMap<>((Map<String, Object>) p) : new java.util.LinkedHashMap<>();
            properties.put(QUERY_SUBJECT, QUERY_SUBJECT_PROPERTY);
            properties.put(UNSUPPORTED_CONDITIONS, UNSUPPORTED_CONDITIONS_PROPERTY);
            properties.putIfAbsent("week", WEEK_FILTER);
            schema.put("type", "object");
            schema.put("properties", properties);
            // 这一次只要这个字段: 标成必填, 没有条件时模型也要明确回空数组
            schema.put("required", List.of(UNSUPPORTED_CONDITIONS));
            Tool extractionTool = Tool.of("extract_parameters",
                    "从用户输入中提取 " + tool.getToolName() + " 操作所需的参数", schema);
            LlmEgressRedactor.Result redacted = llmEgressGuard.texts(PARAM_EGRESS_SITE, factoryId,
                    parameterExtractionPrompt(tool, true), userInput);
            if (redacted.refused()) return null;
            // 强制调用: 不强制时「模型没调工具」分不清是没有条件还是失败
            ChatCompletionResponse response = dashScopeClient.chatWithTools(redacted.text(0), redacted.text(1),
                    List.of(extractionTool),
                    Map.of("type", "function", "function", Map.of("name", "extract_parameters")));
            if (response == null || response.hasError() || response.getChoices() == null
                    || response.getChoices().isEmpty() || response.getChoices().get(0) == null
                    || response.getChoices().get(0).getMessage() == null) return null;
            List<ToolCall> calls = response.getChoices().get(0).getMessage().getToolCalls();
            if (calls == null || calls.size() != 1 || calls.get(0) == null || calls.get(0).getFunction() == null
                    || !"extract_parameters".equals(calls.get(0).getFunction().getName())) return null;
            String argumentsJson = redacted.restoreJsonText(calls.get(0).getFunction().getArguments());
            if (argumentsJson == null || argumentsJson.isBlank()) return null;
            Map<String, Object> args = objectMapper.readValue(argumentsJson, Map.class);
            if (args == null) return null;
            Object reported = args.get(UNSUPPORTED_CONDITIONS);
            // 没回这个字段 = 没判出来 (不是「没有条件」): 没有条件时模型应明确回空数组
            if (!(reported instanceof Collection<?> items)
                    || items.stream().anyMatch(item -> !(item instanceof String))) return null;
            List<String> unsupported = unsupportedPeriods(base, args);
            if (!unsupported.isEmpty()) return unsupported;
            // 只认本次真正要执行的参数带不带得走这些条件; 这次抽出的其他参数不执行, 也不算「带走了」
            return remainingUnsupportedConditions(
                    rowNarrowingConditions(factoryId, userInput, tool, reported, args.get(QUERY_SUBJECT)),
                    base, params == null ? Map.of() : params, factoryNowOrServer(factoryId));
        } catch (Exception failure) {
            log.warn("read_unsupported_condition_check_failed tool={} error={}", tool.getToolName(),
                    failure.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 矛盾核对那一次调用的函数名、回答字段和判定值 (RW-STATS-EXTRACT-1211 r3)。
     * 函数名必须仍是 extract_parameters 且只给这一个工具: Python /api/llm/tool-call 只放行这一种具名强制调用
     * (其余具名 tool_choice 一律 400), 也只按这个函数名把调用路由到抽参槽 —— 换名字就既调不通、也不是同一个模型。
     * 和抽参那次靠回答字段 {@link #CONDITION_ROLE_FIELD} 区分。
     */
    static final String CONDITION_ROLE_TOOL = "extract_parameters";
    /** 用量/审计里和第一次抽参 (无 caller) 区分; Python 仍按工具名路由到抽参槽, caller 只作归属。 */
    static final String CONDITION_ROLE_CALLER = "llm.parameter_extraction.role_check";
    static final String CONDITION_ROLE_FIELD = "decisions";
    static final String CONDITION_ROLE_TOPIC = "topic";
    static final String CONDITION_ROLE_FILTER = "filter";
    static final String SUBJECT_DROP_LOG = "read_unsupported_condition_subject_dropped";
    static final String SUBJECT_OVERLAP_LOG = "read_subject_overlap_check";
    private static final String SUBJECT_DROP_SOURCE = "contradiction_check";

    /**
     * 把查询主题从模型报的「不支持的筛选条件」里分出去 (RW-STATS-EXTRACT-1211)。
     *
     * <p>判据只看模型回的结构化结果, 不看句子里有什么词。模型在 {@code querySubject} 里声明了「查什么」, 这段话
     * 确实是用户原话, 某条条件又整段落在这个主题里 —— 这是模型自相矛盾的输出: 可能是主题的一部分 (「报工产量统计」
     * 里的「报工」), 也可能是模型把真条件连同主题一起抄进了 querySubject (「A线的报工产量统计」里的「A线」)。
     * 只看字符串分不出这两种, 所以只在出现这种矛盾时再问同一个抽参模型一次 ({@link #conditionRoles}),
     * 逐条要「filter / topic」的结构化回答; 只有明确回 topic 的那一条才不当筛选条件。
     * 没有重叠 → 不多调用; 没回、回错、异常、脱敏拒发、超时 → 条件保留, 照旧拒绝 (P0-3 失败即关)。
     * 规范化后只有一个字的条件不参与 (和 {@link #remainingUnsupportedConditions} 的长度门一致)。
     */
    Object rowNarrowingConditions(String factoryId, String userInput, ToolExecutor tool,
                                  Object conditions, Object subject) {
        String toolName = tool == null ? null : tool.getToolName();
        java.util.Set<String> overlap = subjectOverlap(conditions, subject, userInput);
        if (overlap.isEmpty()) {
            logSubjectConditionShape(toolName, factoryId, conditions, subject, userInput, 0, 0);
            return conditions;
        }
        java.util.Set<String> topics = conditionRoles(factoryId, userInput, tool, overlap);
        boolean subjectIsWholeInput = LlmParameterGrounding.normalizeText((String) subject)
                .equals(LlmParameterGrounding.normalizeText(userInput));
        List<Object> narrowing = new ArrayList<>();
        for (Object item : (Collection<?>) conditions) {
            if (item instanceof String condition && topics.contains(condition)) {
                // 不记原话 (隐私 / 脱敏): 只记长度和判定来源, 上线后可按日志数放过了多少条
                log.info(SUBJECT_DROP_LOG + " tool={} factoryId={} conditionLength={} subjectIsWholeInput={} source={}",
                        toolName, factoryId, LlmParameterGrounding.normalizeText(condition).length(),
                        subjectIsWholeInput, SUBJECT_DROP_SOURCE);
                continue;
            }
            narrowing.add(item);
        }
        logSubjectConditionShape(toolName, factoryId, conditions, subject, userInput, overlap.size(),
                ((Collection<?>) conditions).size() - narrowing.size());
        return narrowing;
    }

    static final String SUBJECT_SHAPE_LOG = "read_subject_condition_shape";

    /**
     * 每次抽参结果一行计数日志 (不记原话), 用来看模型有没有把真筛选条件挪进 querySubject 而不报:
     * 数「主题整句等于用户原话且条件为空」「主题有、条件空」「有重叠」各占多少。只记录, 不改判。
     */
    private void logSubjectConditionShape(String toolName, String factoryId, Object conditions, Object subject,
                                          String userInput, int overlaps, int dropped) {
        try {
            String topic = subject instanceof String said ? LlmParameterGrounding.normalizeText(said) : "";
            boolean subjectSet = !topic.isEmpty();
            int conditionCount = conditions instanceof Collection<?> items ? items.size() : -1;
            boolean wholeInput = subjectSet && userInput != null
                    && topic.equals(LlmParameterGrounding.normalizeText(userInput));
            log.info(SUBJECT_SHAPE_LOG + " tool={} factoryId={} subjectSet={} subjectIsWholeInput={} conditions={} "
                            + "conditionsEmpty={} overlaps={} kept={} dropRatio={}",
                    toolName, factoryId, subjectSet, wholeInput, conditionCount, conditionCount == 0, overlaps,
                    conditionCount < 0 ? "NA" : conditionCount - dropped,
                    conditionCount > 0 ? (double) dropped / conditionCount : "NA");
        } catch (RuntimeException ignored) {
            // 观测日志不能影响判定
        }
    }

    /**
     * 同时落在 querySubject 里的条件 (结构比对, 不看词义)。querySubject 不是字符串、为空、不是用户原话 → 空集
     * (不放过任何条件, 也不多调用)。
     */
    static java.util.Set<String> subjectOverlap(Object conditions, Object subject, String userInput) {
        java.util.Set<String> overlap = new java.util.LinkedHashSet<>();
        if (!(conditions instanceof Collection<?> items) || !(subject instanceof String said)) return overlap;
        String topic = LlmParameterGrounding.normalizeText(said);
        if (topic.isEmpty() || userInput == null
                || !LlmParameterGrounding.normalizeText(userInput).contains(topic)) return overlap;
        for (Object item : items) {
            if (!(item instanceof String condition)) continue;
            String normalized = LlmParameterGrounding.normalizeText(condition);
            if (normalized.length() > 1 && topic.contains(normalized)) overlap.add(condition);
        }
        return overlap;
    }

    /**
     * 矛盾核对: 用同一个抽参模型、同一道出境脱敏、强制工具调用, 逐条问「这个词是限定返回哪些行 (filter),
     * 还是只说明查什么 (topic)」。
     *
     * @return 模型对「恰好这条条件原文」明确回 topic 的条件; 任何失败返回空集 (全部保留 → 拒绝)
     */
    @SuppressWarnings("unchecked")
    java.util.Set<String> conditionRoles(String factoryId, String userInput, ToolExecutor tool,
                                         java.util.Set<String> overlap) {
        String toolName = tool == null ? null : tool.getToolName();
        String outcome = "invalid_response";
        String servedModel = "unknown";
        java.util.Set<String> topics = new java.util.LinkedHashSet<>();
        java.util.Set<String> filters = new java.util.LinkedHashSet<>();
        try {
            Map<String, Object> decision = new java.util.LinkedHashMap<>();
            decision.put("type", "object");
            decision.put("properties", Map.of(
                    "condition", Map.of("type", "string", "description", "照抄给出的词，不要改写"),
                    "role", Map.of("type", "string", "enum", List.of(CONDITION_ROLE_FILTER, CONDITION_ROLE_TOPIC),
                            "description", "filter = 把返回的数据限定到其中一部分；topic = 只说明查什么数据，不缩小返回范围")));
            decision.put("required", List.of("condition", "role"));
            Map<String, Object> schema = new java.util.LinkedHashMap<>();
            schema.put("type", "object");
            schema.put("properties", Map.of(CONDITION_ROLE_FIELD, Map.of("type", "array", "items", decision,
                    "description", "每个给出的词回答一次")));
            schema.put("required", List.of(CONDITION_ROLE_FIELD));
            Tool roleTool = Tool.of(CONDITION_ROLE_TOOL, "核对条件作用: 逐条判断给出的词在用户这句查询里是筛选条件还是查询主题", schema);
            String systemPrompt = conditionRolePrompt(tool);
            String userMessage = "用户原话：" + userInput + "\n需要判断的词（JSON 数组）："
                    + objectMapper.writeValueAsString(new ArrayList<>(overlap));
            LlmEgressRedactor.Result redacted = llmEgressGuard.texts(PARAM_EGRESS_SITE, factoryId, systemPrompt, userMessage);
            if (redacted.refused()) {
                outcome = "egress_refused";
                return java.util.Set.of();
            }
            ChatCompletionResponse response = dashScopeClient.chatWithTools(redacted.text(0), redacted.text(1),
                    List.of(roleTool), Map.of("type", "function", "function", Map.of("name", CONDITION_ROLE_TOOL)),
                    CONDITION_ROLE_CALLER);
            if (response != null && response.getModel() != null) servedModel = response.getModel();
            if (response != null && response.hasError()) {
                // 超时 / 链路耗尽 / Python 非 2xx 都落成错误响应: 单独计数, 不混进 invalid_response
                outcome = "provider_error";
                return java.util.Set.of();
            }
            if (response == null || response.getChoices() == null
                    || response.getChoices().isEmpty() || response.getChoices().get(0) == null
                    || response.getChoices().get(0).getMessage() == null) return java.util.Set.of();
            List<ToolCall> calls = response.getChoices().get(0).getMessage().getToolCalls();
            if (calls == null || calls.size() != 1 || calls.get(0) == null || calls.get(0).getFunction() == null
                    || !CONDITION_ROLE_TOOL.equals(calls.get(0).getFunction().getName())) return java.util.Set.of();
            String argumentsJson = redacted.restoreJsonText(calls.get(0).getFunction().getArguments());
            if (argumentsJson == null || argumentsJson.isBlank()) return java.util.Set.of();
            Map<String, Object> args;
            try {
                args = objectMapper.readValue(argumentsJson, Map.class);
            } catch (com.fasterxml.jackson.core.JsonProcessingException unparseable) {
                return java.util.Set.of(); // 回的不是 JSON: outcome 保持 invalid_response, 不记成异常类名
            }
            if (args == null || !(args.get(CONDITION_ROLE_FIELD) instanceof Collection<?> decisions)) return java.util.Set.of();
            for (Object entry : decisions) {
                if (!(entry instanceof Map<?, ?> answer) || !(answer.get("condition") instanceof String condition)
                        || !overlap.contains(condition) || !(answer.get("role") instanceof String role)) continue;
                if (CONDITION_ROLE_TOPIC.equals(role)) topics.add(condition);
                else if (CONDITION_ROLE_FILTER.equals(role)) filters.add(condition);
            }
            topics.removeAll(filters); // 同一条既回 topic 又回 filter: 不算明确, 保留
            outcome = "answered";
            return new java.util.LinkedHashSet<>(topics);
        } catch (Exception failure) {
            outcome = "exception_" + failure.getClass().getSimpleName();
            topics.clear();
            return java.util.Set.of();
        } finally {
            if (!"answered".equals(outcome)) topics.clear();
            log.info(SUBJECT_OVERLAP_LOG + " tool={} factoryId={} overlaps={} topic={} filter={} unanswered={} outcome={} model={}",
                    toolName, factoryId, overlap.size(), topics.size(), filters.size(),
                    overlap.size() - topics.size() - filters.size(), outcome, servedModel);
        }
    }

    private static String conditionRolePrompt(ToolExecutor tool) {
        return String.format("""
                你是查询条件核对助手。前一步把下面这些词同时当成了用户这次「查什么」和「限定哪一部分」，两者矛盾，
                需要你逐条判断每个词在用户这句话里的作用。

                当前查询: %s
                查询描述: %s

                - filter: 这个词把返回的数据限定到其中一部分（只返回某一部分行或记录）。去掉它，查到的范围会变大
                - topic: 这个词只说明要查的是什么数据、指标或报表，本身不缩小返回的范围。去掉它，查到的还是同一批数据
                - 拿不准时回答 filter
                - 每个给出的词回答一次，condition 照抄给出的词，不要改写

                请使用 extract_parameters 工具，在 decisions 里逐条返回。
                """, tool == null ? "" : tool.getToolName(),
                tool == null || tool.getDescription() == null ? "查询业务数据" : tool.getDescription());
    }

    private static List<String> remainingUnsupportedConditions(Object value, Map<String, Object> schema,
                                                                  Map<String, Object> params) {
        return remainingUnsupportedConditions(value, schema, params, LocalDateTime.now());
    }

    /** B678: {@code now} 由调用方按工厂时区给出, 条件里的「本周 / 昨天」按工厂当地日期换算。 */
    private static List<String> remainingUnsupportedConditions(Object value, Map<String, Object> schema,
                                                                  Map<String, Object> params, LocalDateTime now) {
        if (!(value instanceof Collection<?> conditions)) return List.of();
        Map<?, ?> properties = schema != null && schema.get("properties") instanceof Map<?, ?> p ? p : Map.of();
        List<String> remaining = new ArrayList<>();
        for (Object item : conditions) {
            if (!(item instanceof String condition)) continue;
            String normalized = LlmParameterGrounding.normalizeText(condition);
            if (normalized.isEmpty()) continue;
            boolean carried = properties.keySet().stream().anyMatch(key -> {
                Object field = params.get(key);
                if (field == null) return false;
                String text = LlmParameterGrounding.normalizeText(String.valueOf(field));
                return !text.isEmpty() && (text.equals(normalized) || (normalized.length() > 1 && text.contains(normalized)));
            });
            if (!carried) {
                var parsed = new TimeNormalizationRules().extractAndReplace(condition, now);
                var period = parsed.getFirstRange();
                var formatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
                boolean purePeriod = period.isPresent()
                        && parsed.getProcessedText().equals("[" + period.get().getStart().format(formatter)
                                + " 至 " + period.get().getEnd().format(formatter) + "]");
                if (purePeriod) {
                    String start = period.get().getStart().toLocalDate().toString();
                    String end = period.get().getEnd().toLocalDate().toString();
                    carried = properties.keySet().stream().anyMatch(key -> {
                        String name = String.valueOf(key).toLowerCase(java.util.Locale.ROOT);
                        Object field = params.get(key);
                        if (field == null || !(name.contains("date") || name.contains("period") || name.contains("time"))) return false;
                        String text = String.valueOf(field);
                        return (start.equals(end) && start.equals(text))
                                || (text.contains(start) && text.contains(end));
                    });
                    for (String[] pair : List.of(new String[]{"startDate", "endDate"}, new String[]{"dateFrom", "dateTo"})) {
                        if (properties.containsKey(pair[0]) && properties.containsKey(pair[1])
                                && start.equals(String.valueOf(params.get(pair[0])))
                                && end.equals(String.valueOf(params.get(pair[1])))) carried = true;
                    }
                }
            }
            if (!carried) remaining.add(condition);
        }
        return remaining;
    }

    /**
     * D7: Quick rule-based check — skip LLM validation when result is clearly valid.
     */
    boolean isResultClearlyValid(String resultJson) {
        if (resultJson == null || resultJson.isBlank()) return false;
        if (resultJson.length() < 10) return false;
        try {
            Object parsed = objectMapper.readValue(resultJson, Object.class);
            if (parsed instanceof Map) {
                Map<?, ?> map = (Map<?, ?>) parsed;
                if (map.containsKey("data") && map.get("data") != null) {
                    Object data = map.get("data");
                    if (data instanceof List && !((List<?>) data).isEmpty()) return true;
                    if (data instanceof Map && !((Map<?, ?>) data).isEmpty()) return true;
                }
                if (map.containsKey("content") && map.get("content") != null) return true;
                if (map.containsKey("result") && map.get("result") != null) return true;
                if (Boolean.TRUE.equals(map.get("success"))) return true;
            }
            if (parsed instanceof List && !((List<?>) parsed).isEmpty()) return true;
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    /**
     * 构建 "无 Tool" 响应
     *
     * <p>Sprint 11 Round 4 P1 fix (Bug 2) — surface diagnostic info instead of
     * generic "暂不支持此类型的意图执行: RESTAURANT_OPS". Per Sprint 10.5 PR #182
     * pattern (Skill 失败 surface 真实错误) and .claude/rules/fool-proof-design.md
     * "跨规则铁律 4 位一体" — error message must include actionable next-step,
     * not generic category name.
     *
     * <p>Triggered when:
     * <ul>
     *   <li>intent.tool_name was bound but Tool not found in ToolRegistry</li>
     *   <li>intent.tool_name=NULL AND no Skill routed AND no dynamic Tool selection</li>
     * </ul>
     *
     * <p>The customer-facing message tells the user the intent was recognized
     * (so they know AI understood them) but execution is not configured yet,
     * with an actionable hint to contact admin / try alternative phrasing.
     */
    public IntentExecuteResponse buildNoToolResponse(AIIntentConfig intent) {
        String intentName = intent.getIntentName() != null ? intent.getIntentName()
                : intent.getIntentCode();
        String boundTool = intent.getToolName();
        String diagnostic;
        String customerMessage;
        if (boundTool != null && !boundTool.isBlank()) {
            // tool_name configured but Tool not registered — likely missing @Component
            // or naming mismatch.
            diagnostic = String.format(
                "意图\"%s\"(%s)已识别，但配置的 Tool [%s] 未注册。"
                + "请联系管理员检查 Tool 注册或意图配置。",
                intentName, intent.getIntentCode(), boundTool);
            customerMessage = "已理解您的问题，但这项分析能力暂时不可用。请稍后重试；"
                    + "如果持续出现，请联系管理员检查分析能力配置。";
        } else {
            // tool_name=NULL and all dispatch paths exhausted — intent recognized
            // but no executor wired (Tool/Skill/dynamic selection all failed).
            diagnostic = String.format(
                "意图\"%s\"(%s)已识别，但暂未配置执行器（类别: %s）。"
                + "请联系管理员配置 Tool 或 Skill，或尝试更具体的提问方式。",
                intentName, intent.getIntentCode(), intent.getIntentCategory());
            customerMessage = "已理解您的问题，但当前还不能完成这项分析。"
                    + "请补充具体的业务对象、指标和时间范围后重试；如果条件已经明确，请联系管理员。";
        }
        log.warn("[ToolDispatch] customer-safe no-tool response; diagnostic={}", diagnostic);
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName())
                .intentCategory(intent.getIntentCategory())
                .status("FAILED")
                .message(customerMessage)
                .formattedText(customerMessage)
                .executedAt(LocalDateTime.now())
                .build();
    }
}
