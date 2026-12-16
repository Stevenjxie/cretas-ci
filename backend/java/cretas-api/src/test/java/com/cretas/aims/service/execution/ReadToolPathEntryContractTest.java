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
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.ai.tool.impl.quality.QualityStatsQueryTool;
import com.cretas.aims.ai.tool.impl.workprocess.WorkProcessTaskCompleteTool;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.WorkProcessTaskDTO;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.workprocess.WorkProcessTask.Status;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.*;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.entity.FactoryEntityResolver;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 读工具新路径 (ARCH-LLM-TOOLS-P2 首批) 跑在两个真实 HTTP 入口上
 * ({@code /execute} 与 {@code /execute/stream}, 经 AIIntentConfigController → IntentExecutorServiceImpl → 流式管线)。
 *
 * <p>真的: 控制器、两个入口、流式管线里的分流点、{@link ReadToolPath} + 开关、读权限闸与平台默认权限矩阵、
 * {@link ToolDispatchService#executeWithTool} (统一执行入口, 含 W0 写确认)、三个首批工具类与一个写工具类。
 * 桩: 模型 HTTP 客户端 (新路径选工具)、旧识别结果 (Python 匹配)、业务服务 / 仓库。
 *
 * <p>钉的行为: ① 写句子在新路径打开后照旧出写确认卡 (模型转交 / 出错 / 超时 / 选了无权工具都一样), 不变成追问或报错;
 * ② 开关关 = 一次都不问模型; ③ 读句子选中后经统一执行入口真的查到服务层, 筛选条件来自模型填的工具参数,
 * 旧的意图层抽参不再跑; ④ 选中后权限没了 → 如实说没有权限, 不查。
 */
@DisplayName("读工具新路径 × 两个真实入口: 写句子照旧出确认卡 / 开关关不问模型 / 三个读工具端到端 / 执行前复核")
class ReadToolPathEntryContractTest {

    private static final String F = "F006";
    private static final long USER = 1709L;
    private static final String WRITE_INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final String WRITE_TURN = "那道切块做完了，产量100";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T02:00:00Z"), ZoneId.of("Asia/Shanghai"));

    private final Map<String, ConversationSession> sessions = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final User user = new User();
    private final PythonLLMClient pathModel = mock(PythonLLMClient.class);
    private final DashScopeClient legacyExtractionModel = mock(DashScopeClient.class);
    private final WorkProcessTaskService taskService = mock(WorkProcessTaskService.class);
    private final ProductionBatchRepository batches = mock(ProductionBatchRepository.class);
    private final MaterialBatchService materialBatches = mock(MaterialBatchService.class);
    private final AIIntentService aiIntentService = mock(AIIntentService.class);
    private final Map<String, ToolExecutor> tools = new LinkedHashMap<>();
    private WorkProcessTaskCompleteTool completeTool;
    private ToolDispatchService dispatch;
    private AIIntentConfig complete;
    private SseStreamingService httpPipeline;
    private MockMvc mvc;

    /** 每个用例自己决定开关 (属性值 + 可选的配置文件), 其余接线相同。 */
    private void wire(String switchProperty, String switchFile) {
        user.setId(USER);
        user.setFactoryId(F);
        user.setIsActive(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(anyLong())).thenAnswer(inv -> Long.valueOf(USER).equals(inv.getArgument(0))
                ? Optional.of(user) : Optional.empty());

        when(taskService.list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class)))
                .thenReturn(PageResponse.of(List.of(WorkProcessTaskDTO.builder().id(101L).factoryId(F)
                        .status(Status.IN_PROGRESS).productTypeName("红烧肉").batchNumber("B-001").processName("切块")
                        .plannedQuantity(new BigDecimal("100")).plannedUnit("kg")
                        .actualQuantity(new BigDecimal("20")).build()), 1, 50, 1L));
        completeTool = new WorkProcessTaskCompleteTool(taskService);
        ReflectionTestUtils.setField(completeTool, "objectMapper", new ObjectMapper());

        ProductionBatchCountTool batchCount = new ProductionBatchCountTool(batches, mock(FactoryModuleAccess.class), CLOCK);
        when(batches.countVisibleCreatedBatches(anyString(), any(), any())).thenReturn(7L);
        MaterialBatchQueryTool batchQuery = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(batchQuery, "materialBatchService", materialBatches);
        FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(F)).thenReturn(List.<Object[]>of(
                new Object[]{"RMT-1", "牛前腱", "M001", "肉类", "kg", true},
                new Object[]{"RMT-2", "牛腩", "M002", "肉类", "kg", true}));
        ReflectionTestUtils.setField(batchQuery, "entityResolver",
                new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class)));
        PageResponse<com.cretas.aims.dto.material.MaterialBatchDTO> page = new PageResponse<>();
        page.setContent(List.of());
        page.setTotalElements(0L);
        page.setTotalPages(0);
        page.setSize(10);
        when(materialBatches.getMaterialBatchList(eq(F), any(), any())).thenReturn(page);
        MaterialLowStockAlertTool lowStock = new MaterialLowStockAlertTool();
        ReflectionTestUtils.setField(lowStock, "materialBatchService", materialBatches);
        when(materialBatches.assessLowStock(F, null))
                .thenReturn(new MaterialBatchService.LowStockAssessment(0, List.of(), List.of()));
        for (ToolExecutor tool : List.<ToolExecutor>of(batchCount, batchQuery, lowStock, new QualityStatsQueryTool(),
                new CustomerSearchTool(), completeTool)) {
            ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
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
                toolRegistry, new ObjectMapper(), legacyExtractionModel,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class)));
        ReflectionTestUtils.setField(dispatch, "conversationService", (ConversationService) conversations);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        doAnswer(inv -> {
            String input = inv.getArgument(1);
            Map<String, Object> existing = inv.getArgument(3);
            Map<String, Object> out = new HashMap<>();
            if (input != null && input.contains("100") && existing.get("actualQuantity") == null) {
                out.put("actualQuantity", "100");
            }
            return out;
        }).when(dispatch).extractParametersWithLLM(anyString(), any(), eq(completeTool), anyMap());

        complete = AIIntentConfig.builder().intentCode(WRITE_INTENT).intentName("完成工序")
                .keywords("[\"报工\",\"报产量\",\"完成工序\"]")
                .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("MEDIUM").isActive(true)
                .requiredPermission("production:read_write")
                .toolName(completeTool.getToolName()).build();
        when(aiIntentService.getIntentByCode(F, WRITE_INTENT)).thenReturn(Optional.of(complete));
        ReadToolPathCatalog.FIRST_BATCH.forEach((toolName, intentCode) -> {
            AIIntentConfig read = AIIntentConfig.builder().intentCode(intentCode).intentName(intentCode)
                    .intentCategory("QUERY").businessType("FACTORY").sensitivityLevel("LOW").isActive(true)
                    .toolName(toolName).build();
            when(aiIntentService.getIntentByCode(F, intentCode)).thenReturn(Optional.of(read));
        });
        when(aiIntentService.hasPermission(anyString(), anyString())).thenReturn(true);
        // 旧识别 (Python 匹配): 这句写句子认成「完成工序」
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any())).thenAnswer(inv -> recognizedWrite(inv.getArgument(0)));
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any(), anyList(), anyMap())).thenAnswer(inv -> recognizedWrite(inv.getArgument(0)));

        IntentKnowledgeBase knowledgeBase = new IntentKnowledgeBase();
        knowledgeBase.initDefaults();
        assertThat(knowledgeBase.matchPhrase(WRITE_TURN)).as("前提: 写句子不在短语表里, 必须走识别").isEmpty();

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

        // 新路径: 真的开关 / 清单 / 读权限闸 / 中央 RBAC / 平台默认权限矩阵; 只有模型客户端是桩
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        // 统一执行入口里的中央 RBAC 也是真的 (第二道拦截)
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        ReadToolPath readToolPath = new ReadToolPath(new ReadToolPathSwitch(switchProperty, "chat", 8000L, switchFile),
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
    }

    @AfterEach
    void closeHttpPipeline() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        AuthenticatedActor.trustedAsyncScope(null).close();
        if (httpPipeline != null) httpPipeline.destroy();
    }

    // ------------------------------------------------------------------ ① 写句子照旧出写确认卡

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("新路径开 + 模型把写句子转交 → 旧管线识别 → 写确认卡 (不是追问, 不是报错), 确认前零写入")
    void writeSentenceHandedOffStillGetsTheWriteConfirmCard(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call(ReadToolPath.HAND_OFF, "{}"));

        JsonNode result = httpTurn(endpoint, "operator", WRITE_TURN);

        assertThat(modelCalls()).as("阳性对照: 新路径真的问了模型").isEqualTo(1);
        assertWriteConfirmCard(result);
    }

    @ParameterizedTest(name = "{0} 模型 {1}")
    @CsvSource({"/execute,throws", "/execute,error", "/execute,timeout", "/execute,text", "/execute,unpermitted",
            "/execute/stream,throws", "/execute/stream,error", "/execute/stream,timeout", "/execute/stream,text",
            "/execute/stream,unpermitted"})
    @DisplayName("新路径开 + 模型抛异常 / 返回错误 / 超时 / 自己回了一段话 / 选了调用者看不到的工具 → 写句子照旧出写确认卡")
    void writeSentenceSurvivesEveryModelFailure(String endpoint, String failure, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("llm-path.json");
        Files.writeString(file, "{\"read_tools\":{\"factories\":{\"F006\":{\"default\":\"on\"}},\"timeout_ms\":300}}");
        wire("off", file.toString());
        switch (failure) {
            case "throws" -> modelAnswers(() -> {
                throw new IllegalStateException("connection refused");
            });
            case "error" -> modelAnswers(() -> {
                ChatCompletionResponse error = new ChatCompletionResponse();
                ChatCompletionResponse.Error detail = new ChatCompletionResponse.Error();
                detail.setMessage("503");
                error.setError(detail);
                return error;
            });
            case "timeout" -> modelAnswers(() -> {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return call("production_batch_count", "{}");
            });
            case "text" -> modelAnswers(() -> {
                ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
                message.setContent("好的，已经帮您报工 100。");
                ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
                choice.setMessage(message);
                ChatCompletionResponse text = new ChatCompletionResponse();
                text.setChoices(List.of(choice));
                return text;
            });
            // operator 只有生产权限, 看不到原料 / 库存工具
            default -> modelAnswers(() -> call("material_low_stock_alert", "{}"));
        }

        JsonNode result = httpTurn(endpoint, "operator", WRITE_TURN);

        assertThat(modelCalls()).as("阳性对照: 新路径真的问了模型").isEqualTo(1);
        assertWriteConfirmCard(result);
        verify(materialBatches, never()).assessLowStock(anyString(), any());
        verify(batches, never()).countVisibleCreatedBatches(anyString(), any(), any());
    }

    // ------------------------------------------------------------------ ② 开关关 = 行为不变

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("开关关 (默认): 一次都不问模型, 写句子出同一张写确认卡; 只给别的工厂开也不影响本厂")
    void switchOffNeverAsksTheModel(String endpoint, @TempDir Path dir) throws Exception {
        Path file = dir.resolve("llm-path.json");
        Files.writeString(file, "{\"read_tools\":{\"factories\":{\"F999\":{\"default\":\"on\"}}}}");
        wire("off", file.toString());
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}"));

        JsonNode result = httpTurn(endpoint, "operator", WRITE_TURN);

        assertThat(modelCalls()).as("开关关时不问模型").isZero();
        assertWriteConfirmCard(result);
    }

    // ------------------------------------------------------------------ ③ 三个读工具端到端

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    void numberedWeekStopsBeforeBatchCountWithoutSecondCall(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("production_batch_count", "{\"week\":\"W50\",\"measure\":\"batch_count\"}"));
        JsonNode result = httpTurn(endpoint, "production_manager", "W50 创建了多少生产批次");
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.path("resultData").path("unsupportedReadFilter").asBoolean()).as(result.toString()).isTrue();
        verify(batches, never()).countVisibleCreatedBatches(anyString(), any(), any());
        assertThat(modelCalls()).isOne();
        assertThat(conditionCheckCalls()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("生产批次数: 模型选工具并填 period=today → 经统一执行入口查仓库 (今天的起止), 不走旧识别、不跑旧抽参")
    void batchCountRunsThroughTheUnifiedDispatchWithModelFilledPeriod(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}"));

        JsonNode result = httpTurn(endpoint, "production_manager", "今天创建了多少生产批次");

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("PRODUCTION_BATCH_COUNT_QUERY");
        assertThat(result.path("status").asText()).as(result.toString())
                .isNotIn("ERROR", "FAILED", "NO_PERMISSION", "NEED_CLARIFICATION", "NEED_MORE_INFO", "DENIED");
        assertThat(result.toString()).contains("生产批次");
        verify(batches, times(1)).countVisibleCreatedBatches(F,
                LocalDateTime.of(2026, 12, 9, 0, 0), LocalDateTime.of(2026, 12, 10, 0, 0));
        verify(dispatch, times(1)).executeWithTool(eq(tools.get("production_batch_count")), eq(F), any(), any(),
                eq(USER), anyString(), any());
        assertThat(recognitionCalls()).as("选中后不再走旧识别").isZero();
        verify(dispatch, never()).extractParametersWithLLM(anyString(), any(), any(), anyMap());
        assertThat(conditionCheckCalls()).as("不靠条件核对兜底的工具不多问这一次").isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("原料批次: 模型把「牛前腱」填进 materialName → 服务层按它的原料类型筛 (不是查全部), 旧抽参模型一次没调")
    void materialBatchQueryFiltersByTheModelFilledName(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("material_batch_query", "{\"queryScope\":\"FILTERED\",\"materialName\":\"牛前腱\"}"));

        JsonNode result = httpTurn(endpoint, "warehouse_manager", "查一下牛前腱的原料批次");

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("MATERIAL_BATCH_QUERY");
        ArgumentCaptor<MaterialBatchListFilter> filter = ArgumentCaptor.forClass(MaterialBatchListFilter.class);
        verify(materialBatches, times(1)).getMaterialBatchList(eq(F), any(), filter.capture());
        assertThat(filter.getValue().materialTypeId()).isEqualTo("RMT-1");
        assertThat(recognitionCalls()).isZero();
        verify(dispatch, never()).extractParametersWithLLM(anyString(), any(), any(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("低库存预警: 模型选工具 (无参数), 条件核对说没有表达不了的条件 → 服务层全厂评估一次 (阳性对照)")
    void lowStockAlertRunsThroughTheUnifiedDispatch(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("material_low_stock_alert", "{}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[]}"));

        JsonNode result = httpTurn(endpoint, "warehouse_manager", "现在哪些原料库存不足");

        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("MATERIAL_LOW_STOCK_ALERT");
        assertThat(result.path("status").asText()).as(result.toString()).isNotEqualTo("NEED_MORE_INFO");
        verify(materialBatches, times(1)).assessLowStock(F, null);
        assertThat(conditionCheckCalls()).as("这类工具每次都核对一次条件").isEqualTo(1);
        assertThat(recognitionCalls()).isZero();
    }

    // ------------------------------------------------------------------ ③b 说了条件却查宽了 (P0-3) 在新路径上照旧拒绝

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("低库存预警: 用户点了原料名, 模型仍无参数调用 → 如实说不支持按它筛选, 不查全厂")
    void lowStockWithAConditionTheToolCannotExpressIsRefusedNotWidened(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("material_low_stock_alert", "{}"));
        conditionCheckAnswers(() -> call("extract_parameters", "{\"unsupportedConditions\":[\"鸡胸肉\"]}"));

        JsonNode result = httpTurn(endpoint, "warehouse_manager", "鸡胸肉的低库存");

        assertThat(modelCalls()).as("新路径的模型被问了 (必然发生)").isEqualTo(1);
        verify(dispatch, times(1)).executeWithTool(eq(tools.get("material_low_stock_alert")), eq(F), any(), any(),
                eq(USER), anyString(), any());
        assertThat(conditionCheckCalls()).as("条件核对被问了 (必然发生)").isEqualTo(1);
        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("MATERIAL_LOW_STOCK_ALERT");
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains("暂不支持按「鸡胸肉」筛选");
        verify(materialBatches, never()).assessLowStock(anyString(), any());
        assertThat(recognitionCalls()).isZero();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "/execute|null", "/execute|throws", "/execute|no-call", "/execute|not-a-list", "/execute|not-json",
            "/execute|missing-field", "/execute|null-field",
            "/execute/stream|null", "/execute/stream|throws", "/execute/stream|no-call",
            "/execute/stream|not-a-list", "/execute/stream|not-json",
            "/execute/stream|missing-field", "/execute/stream|null-field"})
    @DisplayName("低库存预警: 条件核对没判出来 (无响应 / 异常 / 没按要求回 / 形状不对 / 漏回该字段) → 不执行查询, 如实说没能确认")
    void lowStockIsNotRunWhenTheConditionCheckCannotDecide(String endpoint, String failure) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("material_low_stock_alert", "{}"));
        conditionCheckAnswers(() -> switch (failure) {
            case "null" -> null;
            case "throws" -> throw new IllegalStateException("model down");
            case "no-call" -> new ChatCompletionResponse();
            case "not-a-list" -> call("extract_parameters", "{\"unsupportedConditions\":\"鸡胸肉\"}");
            case "missing-field" -> call("extract_parameters", "{}");
            case "null-field" -> call("extract_parameters", "{\"unsupportedConditions\":null}");
            default -> call("extract_parameters", "not-json");
        });

        JsonNode result = httpTurn(endpoint, "warehouse_manager", "鸡胸肉的低库存");

        assertThat(conditionCheckCalls()).as("条件核对被问了 (必然发生)").isEqualTo(1);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains(ToolDispatchService.UNSUPPORTED_CHECK_UNAVAILABLE);
        verify(materialBatches, never()).assessLowStock(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("质检统计: 用户点了车间, 模型只填了周期 → 如实说不支持按车间筛选, 工具不执行")
    void qualityStatsWithAConditionTheToolCannotExpressIsRefused(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> call("quality_stats_query", "{\"period\":\"week\"}"));
        conditionCheckAnswers(() -> call("extract_parameters",
                "{\"period\":\"week\",\"unsupportedConditions\":[\"冻品车间\"]}"));
        ToolExecutor qualityStats = tools.get("quality_stats_query");

        JsonNode result = httpTurn(endpoint, "quality_inspector", "冻品车间本周质检合格率");

        verify(dispatch, times(1)).executeWithTool(eq(qualityStats), eq(F), any(), any(),
                eq(USER), anyString(), any());
        assertThat(conditionCheckCalls()).isEqualTo(1);
        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo("QUALITY_STATS");
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.toString()).contains("暂不支持按「冻品车间」筛选");
    }

    @Test
    @DisplayName("统一执行入口: 没有「模型已填参」标记时原料批次照旧进意图层抽参 (阳性对照); 有标记时不进, 条件直接到服务层")
    void dispatchSkipsLegacyExtractionOnlyWhenArgumentsCameFromTheModel() {
        wire("on", "");
        user.setRoleCode("warehouse_manager");
        AIIntentConfig intent = aiIntentService.getIntentByCode(F, "MATERIAL_BATCH_QUERY").orElseThrow();
        Map<String, Object> filled = new HashMap<>(Map.of("queryScope", "FILTERED", "materialName", "牛前腱"));

        ToolExecutor tool = tools.get("material_batch_query");

        IntentExecuteRequest legacy = IntentExecuteRequest.builder().userInput("查一下牛前腱的原料批次")
                .context(new HashMap<>(filled)).build();
        dispatch.executeWithTool(tool, F, legacy, intent, USER, "warehouse_manager", null);
        verify(dispatch, atLeastOnce()).extractParametersWithLLM(anyString(), any(), eq(tool), anyMap());

        org.mockito.Mockito.clearInvocations(dispatch, legacyExtractionModel, materialBatches);
        IntentExecuteRequest modelFilled = IntentExecuteRequest.builder().userInput("查一下牛前腱的原料批次")
                .context(new HashMap<>(filled)).build();
        modelFilled.setModelSuppliedToolArguments(true);
        dispatch.executeWithTool(tool, F, modelFilled, intent, USER, "warehouse_manager", null);
        verify(dispatch, never()).extractParametersWithLLM(anyString(), any(), any(), anyMap());
        verifyNoInteractions(legacyExtractionModel);
        ArgumentCaptor<MaterialBatchListFilter> filter = ArgumentCaptor.forClass(MaterialBatchListFilter.class);
        verify(materialBatches, times(1)).getMaterialBatchList(eq(F), any(), filter.capture());
        assertThat(filter.getValue().materialTypeId()).isEqualTo("RMT-1");
    }

    // ------------------------------------------------------------------ ④ 执行前复核

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("选中之后账号被停用 (权限没了) → NO_PERMISSION, 不进统一执行入口、不查仓库; 同一句权限还在时查到 (阳性对照)")
    void permissionLostBetweenSelectionAndExecutionIsRefused(String endpoint) throws Exception {
        wire("on", "");
        modelAnswers(() -> {
            user.setIsActive(false);
            return call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}");
        });

        JsonNode result = httpTurn(endpoint, "production_manager", "今天创建了多少生产批次");

        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NO_PERMISSION");
        assertThat(result.path("intentCode").asText()).isEqualTo("PRODUCTION_BATCH_COUNT_QUERY");
        verify(batches, never()).countVisibleCreatedBatches(anyString(), any(), any());
        verify(dispatch, never()).executeWithTool(eq(tools.get("production_batch_count")), anyString(), any(), any(),
                any(), any(), any());

        user.setIsActive(true);
        modelAnswers(() -> call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}"));
        httpTurn(endpoint, "production_manager", "今天创建了多少生产批次");
        verify(batches, times(1)).countVisibleCreatedBatches(anyString(), any(), any());
    }

    // ------------------------------------------------------------------ helpers

    private void assertWriteConfirmCard(JsonNode result) throws Exception {
        assertThat(recognitionCalls()).as("回落后旧识别被调用 (必然发生)").isGreaterThanOrEqualTo(1);
        assertThat(result.path("intentCode").asText()).as(result.toString()).isEqualTo(WRITE_INTENT);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("WRITE_CONFIRM_REQUIRED");
        assertThat(result.path("metadata").path("previewParams").path("actualQuantity").asText()).isEqualTo("100");
        assertThat(result.path("metadata").path("previewParams").path("taskId").asText()).isEqualTo("101");
        verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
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

    private JsonNode httpTurn(String endpoint, String role, String input) throws Exception {
        user.setRoleCode(role);
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, role);
        IntentExecuteRequest body = IntentExecuteRequest.builder().userInput(input).build();
        MvcResult result = mvc.perform(post("/api/mobile/{factoryId}/ai-intents" + endpoint, F)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .header("Authorization", "Bearer " + role).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn();
        if (!endpoint.endsWith("/stream")) {
            return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
        }
        result.getAsyncResult(15_000);
        String stream = mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        List<String> lines = stream.lines().toList();
        int event = lines.indexOf("event:result");
        assertThat(event).as(stream).isGreaterThanOrEqualTo(0);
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
