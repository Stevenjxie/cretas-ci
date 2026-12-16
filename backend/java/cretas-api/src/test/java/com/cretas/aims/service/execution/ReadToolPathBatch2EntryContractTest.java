package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.PriceHistoryQueryTool;
import com.cretas.aims.ai.tool.impl.workprocess.WorkProcessTaskCompleteTool;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.WorkProcessTaskDTO;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.entity.workprocess.WorkProcessTask.Status;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.*;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.service.impl.ConversationServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 读工具新路径第二批 (P2-BATCH2-1211: B429 生产批次数口径 / B635-2 采购价历史 / B207 利润表) 跑在两个真实 HTTP 入口上
 * ({@code /execute} 与 {@code /execute/stream}, 经 AIIntentConfigController → IntentExecutorServiceImpl → 流式管线
 * → {@link ReadToolPath} → {@link ToolDispatchService#executeWithTool})。接线与首批的
 * {@code ReadToolPathEntryContractTest} 相同。
 *
 * <p>真的: 控制器、两个入口、分流点、{@link ReadToolPath} + 开关 + 清单、读权限闸、中央 RBAC、平台默认权限矩阵
 * (出纳的财务读经工厂配置给)、统一执行入口、三个工具类、采购价判定 {@link PriceVisibility}、报表金额判定
 * {@link StatementAmountAccess}、本厂原料解析 {@link FactoryEntityResolver}。
 * 桩: 选工具的模型、条件核对的模型、旧识别、仓库 / 业务服务。响应层按「调用者看得到全部金额」放行
 * ({@code OrchestratorPriceViewTestSupport}), 所以这里的金额拒绝 / 隐藏只可能来自工具自己的现有判定。
 */
@DisplayName("读工具新路径第二批 × 两个真实入口: 批次数口径 / 采购价权限与缺原料追问 / 利润表金额权限 / 本厂范围 / 不支持的条件拒绝")
class ReadToolPathBatch2EntryContractTest {

    private static final String F = "F006";
    private static final String OTHER_FACTORY = "F999";
    private static final long USER = 1709L;
    private static final String WRITE_INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
    private static final String OWN_PRICE = "23.45";
    private static final String OTHER_FACTORY_PRICE = "888.88";
    private static final BigDecimal REVENUE = new BigDecimal("123456.78");
    private static final String PRICE_ARGS =
            "{\"queryMode\":\"material_history\",\"materialTypeId\":\"牛前腱\",\"monthsBack\":3}";
    private static final String PRICE_TURN = "牛前腱最近3个月的采购价是多少";
    private static final String INCOME_ARGS = "{\"startYear\":2026,\"startMonth\":11}";
    private static final String INCOME_TURN = "查2026年11月利润表";

    private final Map<String, ConversationSession> sessions = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final User user = new User();
    private final PythonLLMClient pathModel = mock(PythonLLMClient.class);
    private final DashScopeClient legacyExtractionModel = mock(DashScopeClient.class);
    private final WorkProcessTaskService taskService = mock(WorkProcessTaskService.class);
    private final ProductionBatchRepository batches = mock(ProductionBatchRepository.class);
    private final PurchaseOrderItemRepository purchaseItems = mock(PurchaseOrderItemRepository.class);
    private final PurchaseOrderRepository purchaseOrders = mock(PurchaseOrderRepository.class);
    private final IncomeStatementService incomeStatements = mock(IncomeStatementService.class);
    private final FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
    private final AIIntentService aiIntentService = mock(AIIntentService.class);
    private final Map<String, ToolExecutor> tools = new LinkedHashMap<>();
    private WorkProcessTaskCompleteTool completeTool;
    private ToolDispatchService dispatch;
    private AIIntentConfig complete;
    private SseStreamingService httpPipeline;
    private MockMvc mvc;

    private PermissionServiceImpl wire() {
        user.setId(USER);
        user.setFactoryId(F);
        user.setIsActive(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(inv -> Long.valueOf(USER).equals(inv.getArgument(0))
                ? Optional.of(user) : Optional.empty());
        when(users.findByIdAndFactoryId(anyLong(), anyString())).thenAnswer(inv ->
                Long.valueOf(USER).equals(inv.getArgument(0)) && F.equals(inv.getArgument(1))
                        ? Optional.of(user) : Optional.empty());

        // 平台默认权限矩阵 + 一条工厂配置: 出纳有财务读 (与线上出纳岗一致), 其余角色按默认
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        FactoryModuleConfig config = new FactoryModuleConfig();
        config.setFactoryId(F);
        config.setRoleModuleOverride(Map.of("cashier", Map.of("finance", "r")));
        FactoryModuleConfigRepository factoryConfig =
                (FactoryModuleConfigRepository) ReflectionTestUtils.getField(permissions, "factoryConfigRepo");
        when(factoryConfig.findByFactoryIdAndConfigVersion(F, 1)).thenReturn(List.of(config));

        when(taskService.list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class)))
                .thenReturn(PageResponse.of(List.of(WorkProcessTaskDTO.builder().id(101L).factoryId(F)
                        .status(Status.IN_PROGRESS).productTypeName("红烧肉").batchNumber("B-001").processName("切块")
                        .plannedQuantity(new BigDecimal("100")).plannedUnit("kg")
                        .actualQuantity(new BigDecimal("20")).build()), 1, 50, 1L));
        completeTool = new WorkProcessTaskCompleteTool(taskService);

        // B429 生产批次数
        ProductionBatchCountTool batchCount = new ProductionBatchCountTool(batches, mock(FactoryModuleAccess.class), CLOCK);
        when(batches.countVisibleCreatedBatches(anyString(), any(), any())).thenReturn(7L);
        when(batches.countVisibleCompletedBatches(anyString(), any(), any())).thenReturn(3L);

        // B635-2 采购价历史: 本厂一张已审批采购单 (23.45), 同一原料 ID 下另有别的工厂的一张 (888.88)
        PriceHistoryQueryTool priceHistory = new PriceHistoryQueryTool();
        ReflectionTestUtils.setField(priceHistory, "purchaseOrderItemRepository", purchaseItems);
        ReflectionTestUtils.setField(priceHistory, "purchaseOrderRepository", purchaseOrders);
        ReflectionTestUtils.setField(priceHistory, "priceVisibility", new PriceVisibility(permissions));
        ReflectionTestUtils.setField(priceHistory, "userRepository", users);
        LocalDate thisMonth = LocalDate.now().withDayOfMonth(1);
        when(purchaseItems.findByMaterialTypeId("RMT-1")).thenReturn(List.of(
                purchaseItem(1L, "PO-OWN", OWN_PRICE), purchaseItem(2L, "PO-OTHER", OTHER_FACTORY_PRICE)));
        when(purchaseOrders.findById("PO-OWN")).thenReturn(Optional.of(purchaseOrder("PO-OWN", F, thisMonth)));
        when(purchaseOrders.findById("PO-OTHER"))
                .thenReturn(Optional.of(purchaseOrder("PO-OTHER", OTHER_FACTORY, thisMonth)));
        when(directory.findMaterialRows(F)).thenReturn(List.<Object[]>of(
                new Object[]{"RMT-1", "牛前腱", "M001", "肉类", "kg", true},
                new Object[]{"RMT-2", "牛腩", "M002", "肉类", "kg", true}));
        when(directory.findMaterialRows(OTHER_FACTORY)).thenReturn(List.<Object[]>of(
                new Object[]{"RMT-9", "龙虾", "M009", "水产", "kg", true}));
        FactoryEntityResolver entityResolver =
                new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));

        // B207 利润表: 报表金额判定是真的 (StatementAmountAccess + 默认矩阵), 行级范围按全厂
        IncomeStatementQueryTool income = new IncomeStatementQueryTool();
        ReflectionTestUtils.setField(income, "incomeStatementService", incomeStatements);
        BusinessRowScope wholeFactory = mock(BusinessRowScope.class);
        when(wholeFactory.creatorIdsForExecution(any(), any(), any())).thenReturn(null);
        ReflectionTestUtils.setField(income, "voucherReportScope", new VoucherReportScope(wholeFactory));
        ReflectionTestUtils.setField(income, "statementAmountAccess", new StatementAmountAccess(permissions, users));
        PriceFieldResponseAdvice priceView = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceView, "permissionService", permissions);
        ReflectionTestUtils.setField(priceView, "userRepository", users);
        ReflectionTestUtils.setField(priceView, "objectMapper", json);
        ReflectionTestUtils.setField(income, "priceView", priceView);
        when(incomeStatements.generate(F, 2026, 11, 2026, 11)).thenReturn(IncomeStatementDTO.builder().factoryId(F)
                .startYear(2026).startMonth(11).endYear(2026).endMonth(11)
                .totalRevenue(REVENUE).totalCost(new BigDecimal("100000.00")).totalExpense(BigDecimal.ZERO)
                .grossProfit(new BigDecimal("23456.78")).netProfit(new BigDecimal("23456.78"))
                .grossMarginStatus(IncomeStatementDTO.GrossMarginStatus.CALCULABLE).build());

        for (ToolExecutor tool : List.<ToolExecutor>of(batchCount, priceHistory, income, completeTool)) {
            ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
            tools.put(tool.getToolName(), tool);
        }
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getExecutor(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(tools.get((String) inv.getArgument(0))));
        when(toolRegistry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);

        WriteConversationAdmission admission = mock(WriteConversationAdmission.class);
        ConversationSessionRepository repo = inMemorySessions();
        ConversationServiceImpl conversations = new ConversationServiceImpl(repo,
                mock(AIIntentConfigRepository.class), null, mock(DashScopeClient.class));
        ReflectionTestUtils.setField(conversations, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(conversations, "maxRounds", 5);
        ReflectionTestUtils.setField(conversations, "timeoutMinutes", 10);
        ReflectionTestUtils.setField(conversations, "confidenceThreshold", 0.7);

        dispatch = spy(new ToolDispatchService(
                toolRegistry, new ObjectMapper().findAndRegisterModules(), legacyExtractionModel,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class)));
        ReflectionTestUtils.setField(dispatch, "conversationService", (ConversationService) conversations);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(dispatch, "factoryEntityResolver", entityResolver);
        doAnswer(inv -> new HashMap<String, Object>())
                .when(dispatch).extractParametersWithLLM(anyString(), any(), eq(completeTool), anyMap());

        complete = AIIntentConfig.builder().intentCode(WRITE_INTENT).intentName("完成工序")
                .keywords("[\"报工\",\"报产量\",\"完成工序\"]")
                .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("MEDIUM").isActive(true)
                .requiredPermission("production:read_write")
                .toolName(completeTool.getToolName()).build();
        when(aiIntentService.getIntentByCode(F, WRITE_INTENT)).thenReturn(Optional.of(complete));
        ReadToolPathCatalog.OFFERED.forEach((toolName, intentCode) -> {
            AIIntentConfig read = AIIntentConfig.builder().intentCode(intentCode).intentName(intentCode)
                    .intentCategory("QUERY").businessType("FACTORY").sensitivityLevel("LOW").isActive(true)
                    .toolName(toolName).build();
            when(aiIntentService.getIntentByCode(F, intentCode)).thenReturn(Optional.of(read));
        });
        when(aiIntentService.hasPermission(anyString(), anyString())).thenReturn(true);
        // 旧识别 (回落之后才会走到): 一律认成「完成工序」, 只用来证明回落真的发生了
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any())).thenAnswer(inv -> recognizedWrite(inv.getArgument(0)));
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any(), anyList(), anyMap())).thenAnswer(inv -> recognizedWrite(inv.getArgument(0)));

        IntentKnowledgeBase knowledgeBase = new IntentKnowledgeBase();
        knowledgeBase.initDefaults();

        SemanticCacheService semanticCache = mock(SemanticCacheService.class);
        when(semanticCache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));
        IntentExecutionOrchestrator orchestrator = new IntentExecutionOrchestrator(
                aiIntentService, mock(IntentSemanticsParser.class), semanticCache, mock(RuleEngineService.class),
                conversations, mock(ConversationMemoryService.class), new ObjectMapper(),
                mock(DashScopeClient.class), mock(DashScopeConfig.class), knowledgeBase,
                mock(AIAnalysisResultRepository.class), toolRegistry, mock(AnalysisRouterService.class),
                mock(ComplexityRouter.class), mock(AgentOrchestrator.class), mock(AgenticRAGRouterService.class),
                mock(ResultValidatorService.class), dispatch,
                mock(DynamicToolSelectionService.class), mock(QueryPreprocessorService.class));
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission", admission);
        BusinessTypeGate businessTypeGate = mock(BusinessTypeGate.class);
        when(businessTypeGate.check(any(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", businessTypeGate);
        OrchestratorPriceViewTestSupport.callerSeesAllAmounts(orchestrator);
        FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);
        ConversationTaskStateService taskState = new ConversationTaskStateService(repo);
        ReflectionTestUtils.setField(taskState, "writeConversationAdmission", admission);
        taskState.setEnabled(false);
        taskState.setFactories("F006");

        IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        when(permissionGate.check(any(), any(), any())).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);

        // 新路径: 真的开关 (开) / 清单 / 读权限闸 / 中央 RBAC / 权限矩阵; 只有模型客户端是桩
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        ReadToolPath readToolPath = new ReadToolPath(new ReadToolPathSwitch("on", "chat", 8000L, ""),
                toolRegistry, new ToolReadPermissionGate(null, null, users, permissions, null, null, null), enforcer,
                new WriteGuardService(), permissionGate, aiIntentService, pathModel, LlmEgressGuard.standalone(),
                new ObjectMapper());
        readToolPath.setClock(CLOCK);
        OrdinaryEntryPipeline.bind(orchestrator, taskState, readToolPath);

        httpPipeline = OrdinaryEntryPipeline.pipeline(orchestrator);
        assertThat(ReflectionTestUtils.getField(httpPipeline, "readToolPath")).as("前提: 新路径接在管线上").isSameAs(readToolPath);
        ConversationMemoryService memory = (ConversationMemoryService)
                ReflectionTestUtils.getField(orchestrator, "conversationMemoryService");
        IntentExecutorServiceImpl executor = new IntentExecutorServiceImpl(orchestrator, httpPipeline, null, memory);
        ReflectionTestUtils.setField(executor, "streamTurnCollector", new StreamTurnCollector(httpPipeline, orchestrator));
        JwtUtil jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken(anyString())).thenReturn(USER);
        when(jwt.getRoleFromToken(anyString())).thenAnswer(call -> call.getArgument(0));
        AIIntentConfigController controller = new AIIntentConfigController(
                aiIntentService, executor, null, null, null, jwt, null);
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
        return permissions;
    }

    @AfterEach
    void closeHttpPipeline() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        AuthenticatedActor.trustedAsyncScope(null).close();
        com.cretas.aims.security.PriceSensitiveContext.clear();
        if (httpPipeline != null) httpPipeline.destroy();
    }

    // ------------------------------------------------------------------ B429 生产批次数: 创建 / 完工口径, 批次 / 产量

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B429「按创建时间算，今天新建了多少个生产批次？」: dateField=created + period=today → 只按创建时间数今天, 回答写明口径")
    void batchesCreatedTodayAreCountedByCreationTime(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("production_batch_count",
                "{\"period\":\"today\",\"dateField\":\"created\",\"measure\":\"batch_count\"}"));

        JsonNode result = httpTurn(endpoint, "production_manager", "按创建时间算，今天新建了多少个生产批次？");

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("PRODUCTION_BATCH_COUNT_QUERY");
        verify(batches, times(1)).countVisibleCreatedBatches(F,
                LocalDateTime.of(2026, 12, 9, 0, 0), LocalDateTime.of(2026, 12, 10, 0, 0));
        verify(batches, never()).countVisibleCompletedBatches(anyString(), any(), any());
        assertThat(result.toString()).contains("按批次创建时间统计").contains("7 个生产批次");
        assertThat(recognitionCalls()).as("选中后不再走旧识别").isZero();
        verify(dispatch, never()).extractParametersWithLLM(anyString(), any(), any(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B429「本月生产了多少批？」: 没说完工 → 按创建时间数本月整月, 回答写明是创建口径 (不冒充完工批数)")
    void batchesThisMonthDefaultToCreationTimeAndSaySo(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"month\",\"measure\":\"batch_count\"}"));

        JsonNode result = httpTurn(endpoint, "production_manager", "本月生产了多少批？");

        verify(batches, times(1)).countVisibleCreatedBatches(F,
                LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0));
        verify(batches, never()).countVisibleCompletedBatches(anyString(), any(), any());
        assertThat(result.toString()).contains("按批次创建时间统计").doesNotContain("完工时间统计");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B429 完工口径: dateField=completed → 只按完工时间数已完工批次, 创建口径的查询一次不跑")
    void completedBatchesAreCountedByCompletionTimeOnly(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"month\",\"dateField\":\"completed\",\"measure\":\"batch_count\"}"));

        JsonNode result = httpTurn(endpoint, "production_manager", "本月完工了多少个批次？");

        verify(batches, times(1)).countVisibleCompletedBatches(F,
                LocalDateTime.of(2026, 12, 1, 0, 0), LocalDateTime.of(2027, 1, 1, 0, 0));
        verify(batches, never()).countVisibleCreatedBatches(anyString(), any(), any());
        assertThat(result.toString()).contains("按批次完工时间统计").contains("3 个已完工生产批次");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B429「今天产了多少公斤？」: 模型标 measure=output_quantity → 不拿批次数冒充产量, 回落旧管线, 批次数查询一次不跑")
    void outputQuantityQuestionIsNotAnsweredWithABatchCount(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"today\",\"measure\":\"output_quantity\"}"));

        httpBody(endpoint, "production_manager", "今天产了多少公斤？");

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        assertThat(recognitionCalls()).as("回落后旧识别被调用 (必然发生)").isGreaterThanOrEqualTo(1);
        verify(batches, never()).countVisibleCreatedBatches(anyString(), any(), any());
        verify(batches, never()).countVisibleCompletedBatches(anyString(), any(), any());
        verify(dispatch, never()).executeWithTool(eq(tools.get("production_batch_count")), anyString(), any(), any(),
                any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B429 M2: 模型没填 measure (必填判别值) → 没判出统计量, 回落旧管线, 批次数查询一次不跑 (不拿批次数答公斤问题)")
    void omittedMeasureFallsBackInsteadOfCountingBatches(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"today\"}"));

        httpBody(endpoint, "production_manager", "今天产了多少公斤？");

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        assertThat(recognitionCalls()).as("回落后旧识别被调用 (必然发生)").isGreaterThanOrEqualTo(1);
        verify(batches, never()).countVisibleCreatedBatches(anyString(), any(), any());
        verify(batches, never()).countVisibleCompletedBatches(anyString(), any(), any());
        verify(dispatch, never()).executeWithTool(eq(tools.get("production_batch_count")), anyString(), any(), any(),
                any(), any(), any());
    }

    // ------------------------------------------------------------------ B635-2 采购价历史

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 采购经理: 原料名经本厂主数据换成 ID 后查到本厂采购价; 同一 ID 下别的工厂的采购单不进结果")
    void purchaserGetsOwnFactoryPriceHistoryForTheNamedMaterial(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", PRICE_ARGS));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "procurement_manager", PRICE_TURN);

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("PRICE_HISTORY_QUERY");
        assertThat(result.path("status").asText()).as(result.toString())
                .isNotIn("ERROR", "FAILED", "NO_PERMISSION", "NEED_CLARIFICATION", "NEED_MORE_INFO", "DENIED");
        verify(purchaseItems, times(1)).findByMaterialTypeId("RMT-1");
        verify(directory, atLeastOnce()).findMaterialRows(F);
        verify(directory, never()).findMaterialRows(OTHER_FACTORY);
        assertThat(result.toString()).as("本厂采购价 (阳性对照)").contains(OWN_PRICE);
        assertThat(result.toString()).as("别的工厂的采购价").doesNotContain(OTHER_FACTORY_PRICE);
        assertThat(conditionCheckCalls()).as("执行前核对一次条件").isEqualTo(1);
        assertThat(recognitionCalls()).isZero();
        verify(dispatch, never()).extractParametersWithLLM(anyString(), any(), any(), anyMap());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/execute|material_history", "/execute|rise_ranking",
            "/execute/stream|material_history", "/execute/stream|rise_ranking"})
    @DisplayName("B635-2 工厂仅授权采购经理看采购价，财务经理有采购读仍不得查单或看到价格")
    void callerWithoutPurchasePricePermissionGetsNoPrices(String endpoint, String mode) throws Exception {
        var permissions = wire();
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW, null))
                .thenReturn("procurement_manager");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        modelAnswers(() -> call("price_history_query", "material_history".equals(mode) ? PRICE_ARGS
                : "{\"queryMode\":\"rise_ranking\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        String body = httpBody(endpoint, "finance_manager", PRICE_TURN);

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        verify(dispatch, times(1)).executeWithTool(eq(tools.get("price_history_query")), eq(F), any(), any(),
                eq(USER), anyString(), any());
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
        verify(purchaseItems, never()).findByPurchaseOrderId(any());
        verify(purchaseOrders, never()).findByFactoryIdAndDateRange(anyString(), any(), any());
        assertThat(body).doesNotContain(OWN_PRICE).doesNotContain(OTHER_FACTORY_PRICE);
        assertThat(body).as("不进缺原料追问, 也不把原料名单给他").doesNotContain(ReadToolPathPriceHistory.ASK_MATERIAL)
                .doesNotContain("牛腩");
        assertThat(conditionCheckCalls()).as("看不到采购价的人不再多问一次模型").isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 出纳 (没有采购读): 这个工具不给模型看, 模型硬选也不执行, 采购单一张不查")
    void cashierIsNeverOfferedPriceHistory(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", PRICE_ARGS));

        String body = httpBody(endpoint, "cashier", PRICE_TURN);

        assertThat(modelCalls()).as("这一轮新路径的模型被问了 (必然发生)").isEqualTo(1);
        assertThat(offeredToolNames()).as("给模型看的清单: 出纳有财务读 → 利润表在 (阳性对照), 没有采购读 → 采购价历史不在")
                .contains("income_statement_query").doesNotContain("price_history_query");
        verify(dispatch, never()).executeWithTool(eq(tools.get("price_history_query")), anyString(), any(), any(),
                any(), any(), any());
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
        verify(purchaseOrders, never()).findByFactoryIdAndDateRange(anyString(), any(), any());
        assertThat(body).doesNotContain(OWN_PRICE).doesNotContain(OTHER_FACTORY_PRICE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 没说原料 (不是涨幅排名) → 追问是哪种原料, 不拿全厂涨幅排名顶替, 采购单一张不查")
    void missingMaterialIsAskedForNotGuessed(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", "{\"queryMode\":\"material_history\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "procurement_manager", "历史采购价是多少");

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("PRICE_HISTORY_QUERY");
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains(ReadToolPathPriceHistory.ASK_MATERIAL);
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
        verify(purchaseOrders, never()).findByFactoryIdAndDateRange(anyString(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 阳性对照: 模型标明是涨幅排名 → 不追问原料, 按本厂采购单出排名")
    void riseRankingStillRunsWithoutAMaterial(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", "{\"queryMode\":\"rise_ranking\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "procurement_manager", "哪些原料的采购价涨得最多");

        assertThat(result.path("status").asText()).as(result.toString()).isNotEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).doesNotContain(ReadToolPathPriceHistory.ASK_MATERIAL);
        verify(purchaseOrders, times(1)).findByFactoryIdAndDateRange(eq(F), any(), any());
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 本厂范围: 只在别的工厂主数据里有的原料 → 如实说本厂没有, 不查别厂主数据, 采购单一张不查")
    void materialOfAnotherFactoryIsNotResolved(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", "{\"queryMode\":\"material_history\",\"materialTypeId\":\"龙虾\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "procurement_manager", "龙虾的历史采购价");

        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains("本厂原料里没有找到「龙虾」");
        verify(directory, atLeastOnce()).findMaterialRows(F);
        verify(directory, never()).findMaterialRows(OTHER_FACTORY);
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/execute|reported", "/execute|missing-field", "/execute/stream|reported", "/execute/stream|missing-field"})
    @DisplayName("B635-2 用户点了供应商 (工具没有这个参数) → 如实说不支持; 条件核对没判出来 → 不执行。都不查采购单")
    void priceHistoryWithAnUnsupportedConditionIsRefused(String endpoint, String check) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", "{\"queryMode\":\"material_history\",\"materialTypeId\":\"牛前腱\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "reported".equals(check)
                ? "{\"materialTypeId\":\"牛前腱\",\"unsupportedConditions\":[\"永辉供应商\"]}" : "{}"));

        JsonNode result = httpTurn(endpoint, "procurement_manager", "永辉供应商的牛前腱历史采购价");

        assertThat(conditionCheckCalls()).as("条件核对被问了 (必然发生)").isEqualTo(1);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains("reported".equals(check)
                ? "暂不支持按「永辉供应商」筛选" : ToolDispatchService.UNSUPPORTED_CHECK_UNAVAILABLE);
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
        assertThat(result.toString()).doesNotContain(OWN_PRICE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 L2 请求 context 带别的工厂的 factoryId / 原料 ID → 不被采用: 照样只查本厂, 别厂的价格和原料主数据一次不碰")
    void foreignFactoryAndMaterialInRequestContextAreNotUsed(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", PRICE_ARGS));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        String body = httpBody(endpoint, "procurement_manager", PRICE_TURN,
                Map.of("factoryId", OTHER_FACTORY, "materialTypeId", "RMT-9"));

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        verify(purchaseItems, times(1)).findByMaterialTypeId("RMT-1");
        verify(purchaseItems, never()).findByMaterialTypeId("RMT-9");
        verify(directory, atLeastOnce()).findMaterialRows(F);
        verify(directory, never()).findMaterialRows(OTHER_FACTORY);
        verify(dispatch, never()).executeWithTool(any(), eq(OTHER_FACTORY), any(), any(), any(), any(), any());
        assertThat(body).as("本厂采购价 (阳性对照)").contains(OWN_PRICE).doesNotContain(OTHER_FACTORY_PRICE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 L2 模型没填原料、请求 context 塞了别厂原料 ID → 在本厂主数据里找不到, 如实说没有, 不按那个 ID 查采购单")
    void foreignMaterialIdInContextIsNotQueriedWhenModelGaveNoMaterial(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", "{\"queryMode\":\"material_history\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        String body = httpBody(endpoint, "procurement_manager", "历史采购价是多少",
                Map.of("factoryId", OTHER_FACTORY, "materialTypeId", "RMT-9"));

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        verify(directory, atLeastOnce()).findMaterialRows(F);
        verify(directory, never()).findMaterialRows(OTHER_FACTORY);
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
        assertThat(body).doesNotContain(OWN_PRICE).doesNotContain(OTHER_FACTORY_PRICE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B635-2 L6 涨幅排名 + 同时带了原料 → 不悄悄出单一原料历史也不悄悄丢原料出排名, 追问是哪一种, 采购单一张不查")
    void riseRankingTogetherWithAMaterialAsksWhichOne(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("price_history_query", "{\"queryMode\":\"rise_ranking\",\"materialTypeId\":\"牛前腱\"}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "procurement_manager", "牛前腱的采购价涨幅排名");

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains(ReadToolPathPriceHistory.ASK_MODE_CONFLICT);
        verify(purchaseItems, never()).findByMaterialTypeId(anyString());
        verify(purchaseOrders, never()).findByFactoryIdAndDateRange(anyString(), any(), any());
        assertThat(result.toString()).doesNotContain(OWN_PRICE);
    }

    // ------------------------------------------------------------------ B207 利润表

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B207 财务经理 (有报表金额权限): 模型填的年月进参数 → 只生成本厂 2026-11 利润表, 回答有金额")
    void financeManagerGetsTheIncomeStatementForTheModelFilledPeriod(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("income_statement_query", INCOME_ARGS));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "finance_manager", INCOME_TURN);

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("INCOME_STATEMENT_QUERY");
        verify(incomeStatements, times(1)).generate(F, 2026, 11, 2026, 11);
        verify(incomeStatements, times(1)).generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt());
        assertThat(result.toString()).as("营业收入 (阳性对照)").containsAnyOf("123456.78", "123,456.78");
        assertThat(result.toString()).doesNotContain(StatementAmountAccess.deniedMessage());
        assertThat(recognitionCalls()).isZero();
        verify(dispatch, never()).extractParametersWithLLM(anyString(), any(), any(), anyMap());
    }

    @ParameterizedTest
    @CsvSource({"/execute,cashier", "/execute,procurement_manager",
            "/execute/stream,cashier", "/execute/stream,procurement_manager"})
    @DisplayName("B207 有财务读但没有报表金额权限 (出纳 / 采购经理, 默认) → 现有的「金额不显示」说明, 不生成报表, 没有任何金额也没有 0")
    void callerWithoutStatementAmountPermissionSeesTheHiddenWordingNotZero(String endpoint, String role)
            throws Exception {
        wire();
        modelAnswers(() -> call("income_statement_query", INCOME_ARGS));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, role, INCOME_TURN);

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        verify(dispatch, times(1)).executeWithTool(eq(tools.get("income_statement_query")), eq(F), any(), any(),
                eq(USER), anyString(), any());
        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("INCOME_STATEMENT_QUERY");
        verify(incomeStatements, never()).generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt());
        String text = result.toString();
        assertThat(text).as("现有的隐藏说明").containsAnyOf(StatementAmountAccess.deniedMessage(), "没有可显示的金额");
        assertThat(text).doesNotContain("123456.78").doesNotContain("123,456.78").doesNotContain("23456.78")
                .doesNotContain("¥").doesNotContain("营业收入").doesNotContain("0.00").doesNotContain("0 元");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("B207 用户点了车间 (利润表没有这个参数) → 如实说不支持按它筛选, 不生成全厂利润表")
    void incomeStatementWithAnUnsupportedConditionIsRefused(String endpoint) throws Exception {
        wire();
        modelAnswers(() -> call("income_statement_query", INCOME_ARGS));
        conditionCheckAnswers(() -> call("extract_parameters",
                "{\"startYear\":2026,\"startMonth\":11,\"unsupportedConditions\":[\"冻品车间\"]}"));

        JsonNode result = httpTurn(endpoint, "finance_manager", "冻品车间2026年11月的利润表");

        assertThat(conditionCheckCalls()).as("条件核对被问了 (必然发生)").isEqualTo(1);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains("暂不支持按「冻品车间」筛选");
        verify(incomeStatements, never()).generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt());
        assertThat(result.toString()).doesNotContain("123456.78").doesNotContain("123,456.78");
    }

    // ------------------------------------------------------------------ helpers

    private static PurchaseOrderItem purchaseItem(long id, String orderId, String unitPrice) {
        PurchaseOrderItem item = new PurchaseOrderItem();
        item.setId(id);
        item.setPurchaseOrderId(orderId);
        item.setMaterialTypeId("RMT-1");
        item.setMaterialName("牛前腱");
        item.setUnit("kg");
        item.setQuantity(new BigDecimal("100"));
        item.setUnitPrice(new BigDecimal(unitPrice));
        return item;
    }

    private static PurchaseOrder purchaseOrder(String id, String factoryId, LocalDate orderDate) {
        PurchaseOrder order = new PurchaseOrder();
        order.setId(id);
        order.setFactoryId(factoryId);
        order.setOrderDate(orderDate);
        order.setStatus(PurchaseOrderStatus.APPROVED);
        order.setSupplierName("供应商-" + factoryId);
        order.setOrderNumber(id);
        return order;
    }

    private void modelAnswers(Supplier<ChatCompletionResponse> answer) {
        org.mockito.Mockito.reset(pathModel);
        when(pathModel.chatCompletionWithTools(anyList(), anyList(), any(), any(), any()))
                .thenAnswer(inv -> answer.get());
    }

    /** 统一执行入口里「用户有没有提本工具表达不了的条件」那一次模型调用 (与旧抽参同一个客户端)。 */
    private void conditionCheckAnswers(Supplier<ChatCompletionResponse> answer) {
        when(legacyExtractionModel.chatWithTools(anyString(), anyString(), anyList(), any()))
                .thenAnswer(inv -> answer.get());
    }

    private long conditionCheckCalls() {
        return org.mockito.Mockito.mockingDetails(legacyExtractionModel).getInvocations().stream()
                .filter(i -> "chatWithTools".equals(i.getMethod().getName())).count();
    }

    private long modelCalls() {
        return org.mockito.Mockito.mockingDetails(pathModel).getInvocations().stream()
                .filter(i -> "chatCompletionWithTools".equals(i.getMethod().getName())).count();
    }

    private long recognitionCalls() {
        return org.mockito.Mockito.mockingDetails(aiIntentService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("recognizeIntentWithConfidence")).count();
    }

    private static ChatCompletionResponse call(String toolName, String argumentsJson) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setToolCalls(List.of(ToolCall.of("call-1", toolName, argumentsJson)));
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        choice.setFinishReason("tool_calls");
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("model-under-test");
        response.setChoices(List.of(choice));
        return response;
    }

    private IntentMatchResult recognizedWrite(String input) {
        return IntentMatchResult.builder().userInput(input).bestMatch(complete).confidence(0.985)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).isStrongSignal(true).requiresConfirmation(false)
                .timingMs(Map.of("fallbackWriteToJava", 1L, "fallbackHop", 2L))
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
    }

    /** 整个 HTTP 响应体 (同步入口是 JSON, 流式入口是全部 SSE 事件); 只需要「这些字没出现」时用它, 不挑事件。 */
    private String httpBody(String endpoint, String role, String input) throws Exception {
        return httpBody(endpoint, role, input, null);
    }

    /** 给模型看的工具名 (新路径的模型客户端收到的 tools 参数, 取最后一次调用)。 */
    private List<String> offeredToolNames() {
        List<org.mockito.invocation.Invocation> calls = org.mockito.Mockito.mockingDetails(pathModel).getInvocations()
                .stream().filter(i -> "chatCompletionWithTools".equals(i.getMethod().getName())).toList();
        assertThat(calls).as("模型至少被问过一次 (必然发生)").isNotEmpty();
        return calls.get(calls.size() - 1).<List<com.cretas.aims.ai.dto.Tool>>getArgument(1).stream()
                .map(t -> t.getFunction().getName()).toList();
    }

    private String httpBody(String endpoint, String role, String input, Map<String, Object> context) throws Exception {
        user.setRoleCode(role);
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, role);
        IntentExecuteRequest body = IntentExecuteRequest.builder().userInput(input).context(context).build();
        MvcResult result = mvc.perform(post("/api/mobile/{factoryId}/ai-intents" + endpoint, F)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .header("Authorization", "Bearer " + role).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn();
        if (!endpoint.endsWith("/stream")) {
            return result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        }
        result.getAsyncResult(15_000);
        return mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private JsonNode httpTurn(String endpoint, String role, String input) throws Exception {
        String body = httpBody(endpoint, role, input);
        if (!endpoint.endsWith("/stream")) {
            return json.readTree(body).path("data");
        }
        List<String> lines = body.lines().toList();
        int event = lines.indexOf("event:result");
        assertThat(event).as(body).isGreaterThanOrEqualTo(0);
        return json.readTree(lines.get(event + 1).stripLeading().substring("data:".length()));
    }

    private ConversationSessionRepository inMemorySessions() {
        ConversationSessionRepository r = mock(ConversationSessionRepository.class);
        when(r.save(any(ConversationSession.class))).thenAnswer(inv -> {
            ConversationSession s = inv.getArgument(0);
            if (s.getSessionId() == null) s.setSessionId(UUID.randomUUID().toString());
            if (s.getLastActiveAt() == null) s.setLastActiveAt(LocalDateTime.now());
            sessions.put(s.getSessionId(), s);
            return s;
        });
        when(r.findBySessionIdAndFactoryIdAndUserId(anyString(), anyString(), anyLong()))
                .thenAnswer(inv -> Optional.ofNullable(sessions.get((String) inv.getArgument(0)))
                        .filter(s -> s.getFactoryId().equals(inv.getArgument(1))
                                && s.getUserId().equals(inv.getArgument(2))));
        when(r.findSuspendedByFactoryAndUser(anyString(), anyLong())).thenAnswer(inv -> sessions.values().stream()
                .filter(s -> s.getStatus() == ConversationSession.SessionStatus.SUSPENDED
                        && s.getFactoryId().equals(inv.getArgument(0)) && s.getUserId().equals(inv.getArgument(1)))
                .toList());
        return r;
    }
}
