package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.workprocess.WorkProcessTaskCompleteTool;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.config.IntentSlotConfiguration;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.WorkProcessTaskDTO;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.conversation.ConversationSession.SessionStatus;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.workprocess.WorkProcessTask.Status;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.*;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.ConversationServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.SlotFillingServiceImpl;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * prod 2026-11-14 16:28 F006: #1706 合并部署后, 两个真实入口第一轮「我要报工，产量100」都没列可报工序:
 * <ul>
 *   <li>流式: 7b Slot Filling 先问「需要您提供以下信息：1. 请提供工序任务编号」, 回「1」被收成 taskId=1;</li>
 *   <li>普通: 短语快捷通道 → 显式意图 → W0 直接出空确认卡「「完成工序」是写入/修改操作，执行前需要确认。」。</li>
 * </ul>
 * #1706 的选项只挂在 {@code ToolDispatchService#executeToolPreview}, 它的入口测试从第 2 轮手工开好的选项会话起步、
 * 工具分发整个打桩 —— 第 1 轮真正经过的 Slot Filling / W0 都没跑, 所以全绿。
 *
 * <p>这里从<b>第 1 轮</b>起跑在真实入口上: 真的 SseStreamingService (含 7a.5 抽参、7b Slot Filling = 真
 * SlotFillingServiceImpl) / 真的 IntentExecutionOrchestrator (含短语快捷通道 = 真 IntentKnowledgeBase、W0 写确认、
 * 3.6 Slot Filling 入口)、真的 ToolDispatchService (列选项)、真的 WorkProcessTaskCompleteTool、真的
 * ConversationServiceImpl。桩只有: 工序任务服务 (给出 2 道 / 1 道 / 0 道进行中)、LLM 抽参 (抽到产量 100)、
 * 会话表 (内存)、识别 (普通入口非短语那条)、流式第 2 轮之后的工具执行 (它之前的都是真的)。
 */
@DisplayName("报工第 1 轮跑在真实入口上: 先列可报工序 (不问编号、不出空确认卡), 回「1」= 选第 1 项")
class ReportWorkChoiceFirstTurnEntryContractTest {

    private static final String F = "F006";
    private static final long USER = 1707L;
    private static final String ROLE = "operator";
    private static final String INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final String TURN1 = "我要报工，产量100";
    private static final String REPORT_TURN = "本周生产报表";
    private static final String RESUME_TURN = "继续报工";

    private final Map<String, ConversationSession> sessions = new LinkedHashMap<>();
    private WorkProcessTaskService taskService;
    private WorkProcessTaskCompleteTool completeTool;
    private ToolRegistry toolRegistry;
    private ConversationServiceImpl conversations;
    private ConversationSessionRepository repo;
    private ToolDispatchService dispatch;
    private AIIntentService aiIntentService;
    private AIIntentConfig complete;
    private IntentKnowledgeBase knowledgeBase;
    private WriteConversationAdmission admission;
    private DashScopeClient llm;

    @BeforeEach
    void commonSetUp() {
        admission = mock(WriteConversationAdmission.class);
        org.mockito.stubbing.Answer<Optional<String>> admissionAnswer = call ->
                AuthenticatedActor.fromCurrentExecution().filter(a -> "viewer".equals(a.role())).isPresent()
                        ? Optional.of("没有权限 production:read_write") : Optional.empty();
        when(admission.check(any(), any(), any(), any())).thenAnswer(admissionAnswer);
        when(admission.byIntent(any(), any(), any())).thenAnswer(admissionAnswer);
        taskService = mock(WorkProcessTaskService.class);
        completeTool = new WorkProcessTaskCompleteTool(taskService);
        ReflectionTestUtils.setField(completeTool, "objectMapper", new ObjectMapper());
        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getExecutor(completeTool.getToolName())).thenReturn(Optional.of(completeTool));

        repo = inMemorySessions();
        conversations = new ConversationServiceImpl(repo, mock(AIIntentConfigRepository.class), null,
                mock(DashScopeClient.class));
        ReflectionTestUtils.setField(conversations, "maxRounds", 5);
        ReflectionTestUtils.setField(conversations, "timeoutMinutes", 10);
        ReflectionTestUtils.setField(conversations, "confidenceThreshold", 0.7);
        ReflectionTestUtils.setField(conversations, "writeConversationAdmission", admission);

        llm = mock(DashScopeClient.class);
        // 真的派发层 (列选项的出口); 只把 LLM 抽参换成「抽到产量 100」
        dispatch = spy(new ToolDispatchService(
                toolRegistry, new ObjectMapper(), llm,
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

        aiIntentService = mock(AIIntentService.class);
        complete = AIIntentConfig.builder().intentCode(INTENT).intentName("完成工序")
                .keywords("[\"报工\",\"报产量\",\"完成工序\"]")
                .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("LOW").isActive(true)
                .toolName(completeTool.getToolName()).build();
        when(aiIntentService.getIntentByCode(F, INTENT)).thenReturn(Optional.of(complete));
        when(aiIntentService.hasPermission(anyString(), eq(ROLE))).thenReturn(true);

        knowledgeBase = new IntentKnowledgeBase();
        knowledgeBase.initDefaults();
        assertThat(knowledgeBase.matchPhrase(TURN1)).as("前提: 「我要报工，产量100」在短语表里指向报工").contains(INTENT);
    }

    // ================================================================== 流式入口 (App 实际走的 executeStreamAsync)

    @Nested
    @DisplayName("流式入口")
    class Stream {
        private SseStreamingService service;
        private final SseEmitter emitter = mock(SseEmitter.class);
        private final List<Map<String, Object>> executedContexts = new java.util.ArrayList<>();

        @BeforeEach
        void setUp() throws Exception {
            FactoryRepository factoryRepository = mock(FactoryRepository.class);
            Factory factory = new Factory();
            factory.setId(F);
            factory.setType(FactoryType.FACTORY);
            factory.setIsActive(true);
            when(factoryRepository.findById(anyString())).thenReturn(Optional.of(factory));
            SemanticCacheService semanticCache = mock(SemanticCacheService.class);
            when(semanticCache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));

            IntentSlotConfiguration slotConfiguration = new IntentSlotConfiguration();
            slotConfiguration.init();
            // 真的通用缺参追问 (prod 第 1 轮就是它问了「请提供工序任务编号」)
            SlotFillingServiceImpl slotFilling = new SlotFillingServiceImpl(slotConfiguration, toolRegistry,
                    conversations, mock(ParameterExtractionLearningService.class));

            service = spy(new SseStreamingService(
                    aiIntentService, semanticCache, knowledgeBase,
                    mock(AnalysisRouterService.class), new ObjectMapper(), toolRegistry, dispatch,
                    mock(DynamicToolSelectionService.class), mock(DashScopeClient.class), mock(DashScopeConfig.class)));
            ReflectionTestUtils.setField(service, "factoryCapabilityPackRoutingPolicy",
                    new FactoryCapabilityPackRoutingPolicy(factoryRepository,
                            new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false));
            ReflectionTestUtils.setField(service, "writeGuardService", new WriteGuardService());
            ReflectionTestUtils.setField(service, "businessTypeGate", mock(BusinessTypeGate.class));
            ReflectionTestUtils.setField(service, "slotFillingService", slotFilling);
            ReflectionTestUtils.setField(service, "conversationService", conversations);
            ReflectionTestUtils.setField(service, "writeConversationAdmission", admission);
            ConversationTaskStateService taskState = new ConversationTaskStateService(repo);
            ReflectionTestUtils.setField(taskState, "writeConversationAdmission", admission);
            taskState.setEnabled(false);
            ReflectionTestUtils.setField(service, "taskStateService", taskState);
            doNothing().when(service).sendSseEvent(any(), anyString(), any());
            FactoryAnalysisTestMetadata.bindNamedFactories(service);

            // 识别兜底: 万一短语通道没接住, 识别也给出报工 (两条路都得列选项)
            when(aiIntentService.recognizeIntentWithConfidence(anyString(), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), any())).thenAnswer(inv -> recognized(inv.getArgument(0)));
            when(aiIntentService.recognizeIntentWithConfidence(anyString(), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), any(), anyMap())).thenAnswer(inv -> recognized(inv.getArgument(0)));

            // 选中之后的工具执行 (它之前的 Slot Filling / 续轮 / 选项匹配都是真的): 记下收到的参数, 回写确认
            doAnswer(inv -> {
                IntentExecuteRequest req = inv.getArgument(2);
                executedContexts.add(req.getContext() == null ? Map.of() : new LinkedHashMap<>(req.getContext()));
                return IntentExecuteResponse.builder().intentRecognized(true).intentCode(INTENT)
                        .status("WRITE_CONFIRM_REQUIRED").message("该操作会写入/修改数据，执行前需要确认。").build();
            }).when(dispatch).executeWithTool(eq(completeTool), eq(F), any(), eq(complete), eq(USER), eq(ROLE), any());
        }

        @Test
        @DisplayName("2 道可报: 第 1 轮列「产品·批次·工序·计划/已报」, 不问编号; 回「1」选中第 1 项 (101, 不是 taskId=1), 产量 100 保留, 停在写确认")
        @SuppressWarnings("unchecked")
        void listsOnTheFirstTurnAndReplyOnePicksTheFirstOption() throws Exception {
            twoTasks();

            IntentExecuteResponse first = stream(TURN1, null);

            assertThat(first.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(first.getMessage())
                    .contains("产量 100 我先记着")
                    .contains("1. 红烧肉 · 批次 B-001 · 切块 · 计划 100kg，已报 20kg")
                    .contains("2. 卤鸭腿 · 批次 B-002 · 腌制 · 计划 50kg，还没报过")
                    .doesNotContain("编号").doesNotContain("需要您提供以下信息").doesNotContain("taskId");
            assertThat(first.getSessionId()).isNotBlank();
            // 必发生: 查的是本人 (+未指派) 的进行中工序
            verify(taskService).list(eq(F), eq(Status.IN_PROGRESS), eq(null), eq(USER), any(Pageable.class));
            assertThat(executedContexts).as("第 1 轮没去执行写工具").isEmpty();

            IntentExecuteResponse second = stream("1", first.getSessionId());

            assertThat(executedContexts).hasSize(1);
            assertThat(executedContexts.get(0)).containsEntry("taskId", "101").containsEntry("actualQuantity", "100");
            assertThat(second.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            Map<String, Object> previewParams = (Map<String, Object>) second.getMetadata().get("previewParams");
            assertThat(previewParams).containsEntry("taskId", "101").containsEntry("actualQuantity", "100");
            assertThat(sessions.get(first.getSessionId()).getStatus()).isEqualTo(SessionStatus.COMPLETED);
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("只有 1 道可报: 第 1 轮直接带出 (taskId=101 + 产量 100), 不追问, 仍停在写确认卡")
        @SuppressWarnings("unchecked")
        void singleTaskIsCarriedButStillNeedsConfirmation() throws Exception {
            oneTask();

            IntentExecuteResponse first = stream(TURN1, null);

            assertThat(first.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(executedContexts).hasSize(1);
            assertThat(executedContexts.get(0)).containsEntry("taskId", "101").containsEntry("actualQuantity", "100");
            Map<String, Object> previewParams = (Map<String, Object>) first.getMetadata().get("previewParams");
            assertThat(previewParams).containsEntry("taskId", "101").containsEntry("actualQuantity", "100");
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("一道都没有: 如实说没有、提示先开工, 不问编号、不执行")
        void noTaskSaysSo() throws Exception {
            when(taskService.list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class)))
                    .thenReturn(page(List.of()));

            IntentExecuteResponse first = stream(TURN1, null);

            assertThat(first.getMessage()).contains("没有进行中的工序任务").doesNotContain("编号");
            assertThat(executedContexts).isEmpty();
            verify(taskService).list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class));
        }

        @ParameterizedTest(name = "[{index}] {0} / model={1}")
        @CsvSource(delimiter = '|', value = {
                "我要报工，产量100|{\"taskId\":100}",
                "我要报工，产量100|{\"taskId\":100,\"actualQuantity\":100}",
                "完成303号工序，产量100|{\"taskId\":303,\"actualQuantity\":100}"})
        @DisplayName("B690 流式: 模型把数填进 taskId 但不是本人可报的一道 → 当没给, 第 1 轮照常列选项, 不出写确认")
        void modelTaskIdOutsideTheChoicesStillLists(String input, String modelArguments) throws Exception {
            twoTasks();
            realExtractionReturns(modelArguments);

            IntentExecuteResponse first = stream(input, null);

            verify(llm, org.mockito.Mockito.atLeastOnce()).chatWithTools(anyString(), anyString(), anyList());
            assertThat(first.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(first.getMessage()).contains("1. 红烧肉 · 批次 B-001 · 切块").contains("2. 卤鸭腿 · 批次 B-002 · 腌制");
            if (modelArguments.contains("actualQuantity")) {
                // 100 没被 taskId 用掉: 照常给产量作证
                assertThat(first.getMessage()).contains("产量 100 我先记着");
            }
            assertThat(executedContexts).as("第 1 轮没去执行写工具 (不出用户没选过的确认卡)").isEmpty();
        }

        @Test
        @DisplayName("B690 对照 流式: 模型给的 taskId 是本人可报的一道 (话里说了 202) → 照旧带着往下走, 停在写确认")
        void modelTaskIdThatIsAChoiceIsKept() throws Exception {
            twoTasks();
            realExtractionReturns("{\"taskId\":202,\"actualQuantity\":100}");

            IntentExecuteResponse first = stream("完成202号工序，产量100", null);

            assertThat(first.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(executedContexts).hasSize(1);
            assertThat(String.valueOf(executedContexts.get(0).get("taskId"))).isEqualTo("202");
            assertThat(String.valueOf(executedContexts.get(0).get("actualQuantity"))).isEqualTo("100");
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        private IntentExecuteResponse stream(String input, String sessionId) throws Exception {
            org.mockito.Mockito.clearInvocations(service);
            doNothing().when(service).sendSseEvent(any(), anyString(), any());
            IntentExecuteRequest request = IntentExecuteRequest.builder().userInput(input).sessionId(sessionId).build();
            try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE))) {
                ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", emitter, F, request, USER, ROLE);
            }
            ArgumentCaptor<Object> result = ArgumentCaptor.forClass(Object.class);
            verify(service, org.mockito.Mockito.atLeastOnce()).sendSseEvent(eq(emitter), eq("result"), result.capture());
            List<Object> all = result.getAllValues();
            return (IntentExecuteResponse) all.get(all.size() - 1);
        }
    }

    // ================================================================== 普通入口 (/execute → orchestrator.execute)

    @Nested
    @DisplayName("普通入口")
    class Ordinary {
        private IntentExecutionOrchestrator orchestrator;
        private SseStreamingService httpPipeline;
        private MockMvc mvc;
        private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

        @BeforeEach
        void setUp() {
            SemanticCacheService semanticCache = mock(SemanticCacheService.class);
            when(semanticCache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));
            orchestrator = new IntentExecutionOrchestrator(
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
            OrdinaryEntryPipeline.bind(orchestrator, taskState);

            when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                    any(), any(), any())).thenAnswer(inv -> recognized(inv.getArgument(0)));
            when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                    any(), any(), any(), anyList(), anyMap())).thenAnswer(inv -> recognized(inv.getArgument(0)));
            // PR-3: /execute 与 App 同一条管线 —— 选中之后到工具层, 写操作停在 W0 写确认 (SITE B, 与流式用例同一个桩)
            doAnswer(inv -> IntentExecuteResponse.builder().intentRecognized(true).intentCode(INTENT)
                    .status("WRITE_CONFIRM_REQUIRED").message("该操作会写入/修改数据，执行前需要确认。").build())
                    .when(dispatch).executeWithTool(eq(completeTool), eq(F), any(), eq(complete), eq(USER), eq(ROLE), any());
        }

        @AfterEach
        void closeHttpPipeline() {
            if (httpPipeline != null) httpPipeline.destroy();
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void modelSelectedReportResumesTheOriginalTaskAndStillRequiresWriteConfirmation(String endpoint)
                throws Exception {
            assertModelSelectionResumesOriginalReport(endpoint, Map.of("fallbackWriteHeld", 1L));
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void lunaSelectionWithoutFallbackWriteHoldResumesTheOriginalTask(String endpoint) throws Exception {
            assertModelSelectionResumesOriginalReport(endpoint, Map.of());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void lunaSelectionBelowWriteThresholdResumesTheOriginalTask(String endpoint) throws Exception {
            assertModelSelectionResumesOriginalReport(endpoint,
                    Map.of("lunaWriteWeak", 1L, "decisionClarify", 1L, "lunaAskP", 30L));
        }

        private void assertModelSelectionResumesOriginalReport(String endpoint, Map<String, Long> decisionFlags)
                throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), any(),
                    any(), any(), any(), anyList(), anyMap()))
                    .thenReturn(recognized(RESUME_TURN).toBuilder().requiresConfirmation(!decisionFlags.isEmpty())
                            .timingMs(decisionFlags).build());

            JsonNode resumed = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);

            assertThat(resumed.path("status").asText()).isEqualTo("NEED_MORE_INFO");
            assertThat(resumed.path("sessionId").asText()).isEqualTo(sessionId);
            assertThat(resumed.path("metadata").path("taskResumed").asBoolean()).isTrue();
            assertThat(resumed.path("message").asText())
                    .contains("回到刚才的「完成工序」", "100")
                    .doesNotContain("上次您查询的是", "actualQuantity", "taskId");
            assertThat(sessions.values().stream().filter(s -> INTENT.equals(s.getKnownIntentCode())))
                    .containsExactly(sessions.get(sessionId));
            assertThat(sessions.get(sessionId).getStatus()).isEqualTo(SessionStatus.ACTIVE);
            assertThat(sessions.get(sessionId).getCollectedParameters()).containsEntry("actualQuantity", "100");
            verify(aiIntentService).recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), eq(USER), eq(ROLE),
                    eq(sessionId), any(), any(), anyList(), anyMap());
            verify(dispatch, never()).executeWithTool(eq(completeTool), anyString(), any(), any(), any(), any(), any());

            JsonNode confirm = httpTurn(endpoint, "1", sessionId, ROLE);
            assertThat(confirm.path("status").asText()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(confirm.path("metadata").path("previewParams").path("actualQuantity").asText()).isEqualTo("100");
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void newNumberDoesNotResumeTheSuspendedTask(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);

            JsonNode result = httpTurn(endpoint, "继续报工1830", sessionId, ROLE);

            assertThat(result.path("intentCode").asText()).isEqualTo(INTENT);
            assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
            assertThat(result.path("sessionId").asText()).isNotEqualTo(sessionId);
            assertStillSuspended(result, sessionId);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void newlyExtractedValueWithoutDigitsDoesNotResumeTheSuspendedTask(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            doReturn(Map.of("taskId", "101")).when(dispatch)
                    .extractParametersWithLLM(eq(F), eq("继续报工，红烧肉"), eq(completeTool), anyMap());

            JsonNode result = httpTurn(endpoint, "继续报工，红烧肉", sessionId, ROLE);

            assertThat(result.path("intentCode").asText()).isEqualTo(INTENT);
            assertThat(result.path("status").asText()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(result.path("metadata").path("previewParams").path("taskId").asText()).isEqualTo("101");
            assertStillSuspended(result, sessionId);
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void differentModelSelectionLeavesTheReportSuspended(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);

            JsonNode result = httpTurn(endpoint, "继续盘点", sessionId, ROLE);

            assertThat(result.path("intentCode").asText()).isEqualTo("REPORT_INVENTORY");
            assertThat(result.path("status").asText()).isEqualTo("SUCCESS");
            assertStillSuspended(result, sessionId);
        }

        @ParameterizedTest
        @CsvSource({"/execute, fallbackWriteHeld", "/execute/stream, fallbackWriteHeld",
                "/execute, lunaWriteWeak", "/execute/stream, lunaWriteWeak"})
        void viewerCannotRestoreOrExecuteTheSuspendedWrite(String endpoint, String decisionFlag) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), eq("viewer"),
                    any(), any(), any(), anyList(), anyMap()))
                    .thenReturn(recognized(RESUME_TURN).toBuilder().requiresConfirmation(true)
                            .timingMs(Map.of(decisionFlag, 1L, "decisionClarify", 1L)).build());

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, "viewer");

            assertThat(result.path("status").asText()).isEqualTo("NO_PERMISSION");
            // SSE-DENY-WORDING-1203-r2: 从字面「消息含 production:read_write」抬到性质 —— 拒绝本身不变 (NO_PERMISSION;
            // 回包字段照旧: 这条入口不带 requiredPermission, 码只进日志); 给人看的话有业务名、说「执行此操作」、不露任何权限码, 也不露挂起的产量。
            assertThat(result.path("requiredPermission").isMissingNode() || result.path("requiredPermission").isNull())
                .as("这条入口的回包本来就不带 requiredPermission 字段 (1203 前后都没写它), 钉住不变: " + result).isTrue();
            assertThat(result.path("message").asText())
                    .contains("完成工序").contains("你没有执行此操作的权限")
                    .doesNotContainPattern("[a-z_]+:(read|write|read_write)\\b")
                    .doesNotContain("100");
            assertStillSuspended(result, sessionId);
            verify(dispatch, never()).executeWithTool(eq(completeTool), anyString(), any(), any(), any(), any(), any());
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void closeWeakWriteCandidatesLeaveTheTaskSuspended(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), anyList(), anyMap()))
                    .thenReturn(recognized(RESUME_TURN).toBuilder().requiresConfirmation(true)
                            .topCandidates(List.of(
                                    IntentMatchResult.CandidateIntent.builder().intentCode(INTENT)
                                            .intentName("完成工序").confidence(0.39).build(),
                                    IntentMatchResult.CandidateIntent.builder().intentCode("REPORT_PRODUCTION")
                                            .intentName("生产报表").confidence(0.36).build()))
                            .timingMs(Map.of("lunaWriteWeak", 1L, "lunaWriteNearTie", 1L, "decisionClarify", 1L))
                            .build());

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);

            assertThat(result.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @Test
        void platformActorWithTheSameNumericIdCannotResumeTheFactoryUsersReport() throws Exception {
            setupResumeHttp();
            String endpoint = "/execute/stream";
            String sessionId = suspendReportThroughHttp(endpoint);
            AuthenticatedActor platformActor = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN,
                    USER, null, "platform_admin");
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), eq(null),
                    eq(platformActor.role()), eq(null), any(), any()))
                    .thenReturn(recognized(RESUME_TURN).toBuilder().requiresConfirmation(true)
                            .timingMs(Map.of("fallbackWriteHeld", 1L)).build());
            clearInvocations(repo);

            // Omit the session ID so the turn reaches recognition instead of the earlier ownership rejection.
            JsonNode result = httpTurn(endpoint, RESUME_TURN, null, platformActor);

            verify(aiIntentService).recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), eq(null),
                    eq(platformActor.role()), eq(null), any(), any());
            verify(repo, never()).findSuspendedByFactoryAndUser(F, USER);
            assertThat(result.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void ambiguousModelCandidateDoesNotResume(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            String input = "我还要处理那道工序";
            when(aiIntentService.recognizeIntentWithConfidence(eq(input), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), anyList(), anyMap()))
                    .thenReturn(recognized(input).toBuilder().requiresConfirmation(true).build());

            JsonNode result = httpTurn(endpoint, input, sessionId, ROLE);

            assertThat(result.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        void lunaExplicitAskDoesNotResumeEvenWithTheSameTopIntent(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), anyList(), anyMap()))
                    .thenReturn(recognized(RESUME_TURN).toBuilder().requiresConfirmation(true)
                            .timingMs(Map.of("lunaAsk", 1L, "decisionClarify", 1L)).build());

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);
            assertThat(result.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
        }

        // ---------------------------------------------------------------- SUSPEND-RESUME-1212
        // prod 12-07 起每次: 第 3 轮「继续报工」决策模型 (B decision model, 带任务状态) 判「请选择」, 没有选中:
        // top=[CONTEXT_CONTINUE:0.25, WORK_PROCESS_TASK_COMPLETE:0.17, PROCESS_TASK_QUERY:0.04, PROCESS_TASK_SUMMARY:0.02,
        // WORK_PROCESS_TASK_START:0.01] none=0.31 gate=fail:special_winner final=CLARIFY_CANDIDATES。Java 只在「选中了
        // 挂起任务的意图」时恢复, 没选中就直接出 3 个选项, 挂起的报工没人管。下面的识别结果与线上同形。

        /** 与线上第 3 轮同形的决策模型澄清: 没有选中 (bestMatch 空、置信 0), 只给按模型分数排好的候选。 */
        private IntentMatchResult modelClarification(String input, IntentMatchResult.MatchMethod method,
                                                     String... codes) {
            List<IntentMatchResult.CandidateIntent> candidates = new java.util.ArrayList<>();
            double[] scores = {0.25, 0.17, 0.04, 0.02, 0.01};
            for (int i = 0; i < codes.length; i++) {
                candidates.add(IntentMatchResult.CandidateIntent.builder().intentCode(codes[i])
                        .intentName(codes[i]).confidence(scores[Math.min(i, scores.length - 1)]).build());
            }
            return IntentMatchResult.builder().userInput(input).bestMatch(null).confidence(0.0)
                    .matchMethod(method).requiresConfirmation(true)
                    .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                    .topCandidates(candidates)
                    .timingMs(Map.of("decisionLayer", 1L, "decisionNone", 1L, "purposeConfirmationOnly", 1L,
                            "decisionMultiChoiceOnly", 1L, "phraseDecisionRouting", 1L))
                    .build();
        }

        private void modelAnswersResumeTurnWith(IntentMatchResult clarification) {
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), any(), any(),
                    any(), any())).thenReturn(clarification);
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), any())).thenReturn(clarification);
            when(aiIntentService.recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), anyList(), anyMap())).thenReturn(clarification);
        }

        /** 「识别真的被问过这句话」(必然发生的读数, 不管走的是哪个重载)。 */
        private long recognitionCallsFor(String input) {
            return org.mockito.Mockito.mockingDetails(aiIntentService).getInvocations().stream()
                    .filter(i -> "recognizeIntentWithConfidence".equals(i.getMethod().getName())
                            && i.getArguments().length > 0 && input.equals(i.getArguments()[0]))
                    .count();
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("SUSPEND-RESUME-1212: 三轮 — 模型对「继续报工」只给「请选择」且「继续上一件事」排第一、紧跟挂起的报工 → 恢复, 仍要写确认")
        void modelClarificationLedByContinuationResumesTheSuspendedReport(String endpoint) throws Exception {
            assertClarificationResumes(endpoint, modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    "CONTEXT_CONTINUE", INTENT, "PROCESS_TASK_QUERY", "PROCESS_TASK_SUMMARY", "WORK_PROCESS_TASK_START"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("SUSPEND-RESUME-1212 阴性 (复审 N1): 模型「请选择」里挂起的报工直接排第一、没有「继续」类选项领先 → 没有接着刚才的依据, 照旧出选项")
        void clarificationLedBySuspendedIntentWithoutContinuationStaysAClarification(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            modelAnswersResumeTurnWith(modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    INTENT, "PROCESS_TASK_QUERY", "PROCESS_TASK_SUMMARY"));

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);

            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
            assertThat(recognitionCallsFor(RESUME_TURN)).as("模型被问过这句话 (阴性读数有效的前提)").isPositive();
        }

        // B687-RESUME-1212: 线上同一句「继续报工」模型给 [WPTC 0.23, CONTEXT_CONTINUE 0.15] 与 [CONTEXT_CONTINUE 0.21, WPTC 0.16]
        // 交替出现 (约 1/3 失败)。两种先后是同一个意思, 都要恢复; 别的事排在两者之前不恢复。

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("B687: 模型「请选择」里挂起的报工排第一、「继续上一件事」排第二 → 与反序同样恢复, 仍要写确认")
        void modelClarificationLedBySuspendedTaskFollowedByContinuationResumes(String endpoint) throws Exception {
            assertClarificationResumes(endpoint, modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    INTENT, "CONTEXT_CONTINUE", "PROCESS_TASK_QUERY", "PROCESS_TASK_SUMMARY", "WORK_PROCESS_TASK_START"));
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("B687 阴性: 别的事 (库存盘点) 排在挂起报工与「继续」之前 → 照旧出选项, 报工仍挂起")
        void unrelatedIntentRankedAboveSuspendedAndContinuationDoesNotResume(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            modelAnswersResumeTurnWith(modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    "REPORT_INVENTORY", INTENT, "CONTEXT_CONTINUE"));

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);

            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
            assertThat(recognitionCallsFor(RESUME_TURN)).as("模型被问过这句话 (阴性读数有效的前提)").isPositive();
            verify(dispatch, never()).executeWithTool(eq(completeTool), anyString(), any(), any(), any(), any(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("B687 阴性: 没有挂起的报工时 [报工, 继续] 先后照旧出选项, 不被改成报工")
        void suspendedFirstOrderWithoutSuspendedTaskStaysAClarification(String endpoint) throws Exception {
            setupResumeHttp();
            modelAnswersResumeTurnWith(modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    INTENT, "CONTEXT_CONTINUE", "PROCESS_TASK_QUERY"));

            JsonNode result = httpTurn(endpoint, RESUME_TURN, null, ROLE);

            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_CLARIFICATION");
            assertThat(result.path("metadata").path("taskResumed").asBoolean()).isFalse();
            assertThat(result.path("message").asText()).doesNotContain("回到刚才");
            assertThat(sessions.values().stream().filter(s -> INTENT.equals(s.getKnownIntentCode())
                    && s.getStatus() == SessionStatus.ACTIVE)).as("没有凭空开出报工收集").isEmpty();
            assertThat(recognitionCallsFor(RESUME_TURN)).as("模型被问过这句话 (阴性读数有效的前提)").isPositive();
        }

        private void assertClarificationResumes(String endpoint, IntentMatchResult clarification) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);          // 第 1、2 轮: 报工问到一半 → 查报表挂起
            modelAnswersResumeTurnWith(clarification);

            JsonNode resumed = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);   // 第 3 轮

            assertThat(resumed.path("status").asText()).as(resumed.toString()).isEqualTo("NEED_MORE_INFO");
            assertThat(resumed.path("intentCode").asText()).isEqualTo(INTENT);
            assertThat(resumed.path("sessionId").asText()).isEqualTo(sessionId);
            assertThat(resumed.path("metadata").path("taskResumed").asBoolean()).isTrue();
            assertThat(resumed.path("message").asText())
                    .contains("回到刚才的「完成工序」", "100")
                    .doesNotContain("可能匹配多个操作", "actualQuantity", "taskId");
            assertThat(sessions.get(sessionId).getStatus()).isEqualTo(SessionStatus.ACTIVE);
            assertThat(sessions.get(sessionId).getCollectedParameters()).containsEntry("actualQuantity", "100");
            assertThat(sessions.values().stream().filter(s -> INTENT.equals(s.getKnownIntentCode())))
                    .as("恢复的是原来那份, 没有另起一份同意图的收集").containsExactly(sessions.get(sessionId));
            verify(aiIntentService).recognizeIntentWithConfidence(eq(RESUME_TURN), eq(F), anyInt(), eq(USER), eq(ROLE),
                    eq(sessionId), any(), any(), anyList(), anyMap());
            verify(dispatch, never()).executeWithTool(eq(completeTool), anyString(), any(), any(), any(), any(), any());

            // 恢复只补缺的那一项; 补齐后照常出写确认, 不直接提交
            JsonNode confirm = httpTurn(endpoint, "1", sessionId, ROLE);
            assertThat(confirm.path("status").asText()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(confirm.path("metadata").path("previewParams").path("actualQuantity").asText()).isEqualTo("100");
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("SUSPEND-RESUME-1212 阴性: 没有挂起的报工时同一个模型澄清照旧出选项, 不被改成报工")
        void sameClarificationWithoutSuspendedTaskStaysAClarification(String endpoint) throws Exception {
            setupResumeHttp();
            modelAnswersResumeTurnWith(modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    "CONTEXT_CONTINUE", INTENT, "PROCESS_TASK_QUERY", "PROCESS_TASK_SUMMARY", "WORK_PROCESS_TASK_START"));

            JsonNode result = httpTurn(endpoint, RESUME_TURN, null, ROLE);

            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_CLARIFICATION");
            assertThat(result.path("intentCode").asText()).isNotEqualTo(INTENT);
            assertThat(result.path("metadata").path("taskResumed").asBoolean()).isFalse();
            assertThat(result.path("message").asText()).doesNotContain("回到刚才");
            assertThat(sessions.values().stream().filter(s -> INTENT.equals(s.getKnownIntentCode())
                    && s.getStatus() == SessionStatus.ACTIVE)).as("没有凭空开出报工收集").isEmpty();
            assertThat(recognitionCallsFor(RESUME_TURN)).as("模型被问过这句话 (阴性读数有效的前提)").isPositive();
            verify(dispatch, never()).executeWithTool(eq(completeTool), anyString(), any(), any(), any(), any(), any());
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("SUSPEND-RESUME-1212 阴性: 挂着报工, 但模型「继续」之后排第一的是别的事 → 照旧出选项, 报工仍挂起")
        void clarificationLedByAnotherTaskLeavesTheReportSuspended(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            modelAnswersResumeTurnWith(modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.LLM,
                    "CONTEXT_CONTINUE", "PROCESS_TASK_QUERY", INTENT, "PROCESS_TASK_SUMMARY"));

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);

            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
        }

        @ParameterizedTest
        @ValueSource(strings = {"/execute", "/execute/stream"})
        @DisplayName("SUSPEND-RESUME-1212 阴性: 候选不是决策模型给的 (短语表退路) → 不恢复, 句意只认模型")
        void nonModelCandidatesDoNotResume(String endpoint) throws Exception {
            setupResumeHttp();
            String sessionId = suspendReportThroughHttp(endpoint);
            modelAnswersResumeTurnWith(modelClarification(RESUME_TURN, IntentMatchResult.MatchMethod.PHRASE_MATCH,
                    INTENT, "PROCESS_TASK_QUERY", "PROCESS_TASK_SUMMARY"));

            JsonNode result = httpTurn(endpoint, RESUME_TURN, sessionId, ROLE);

            assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NEED_CLARIFICATION");
            assertStillSuspended(result, sessionId);
        }

        private void assertStillSuspended(JsonNode result, String sessionId) {
            assertThat(result.path("metadata").path("taskResumed").asBoolean()).isFalse();
            assertThat(result.path("message").asText()).doesNotContain("回到刚才");
            assertThat(sessions.get(sessionId).getStatus()).isEqualTo(SessionStatus.SUSPENDED);
        }

        private String suspendReportThroughHttp(String endpoint) throws Exception {
            JsonNode first = httpTurn(endpoint, TURN1, null, ROLE);
            assertThat(first.path("intentCode").asText()).isEqualTo(INTENT);
            assertThat(first.path("status").asText()).isEqualTo("NEED_MORE_INFO");
            String sessionId = first.path("sessionId").asText();
            assertThat(sessionId).isNotBlank();
            assertThat(sessions.get(sessionId).getCollectedParameters()).containsEntry("actualQuantity", "100");

            JsonNode interruption = httpTurn(endpoint, REPORT_TURN, sessionId, ROLE);
            assertThat(interruption.path("intentCode").asText()).isEqualTo("REPORT_PRODUCTION");
            assertThat(interruption.path("status").asText()).isEqualTo("SUCCESS");
            assertThat(interruption.path("sessionId").asText()).isEqualTo(sessionId);
            assertThat(sessions.get(sessionId).getStatus()).isEqualTo(SessionStatus.SUSPENDED);
            return sessionId;
        }

        private void setupResumeHttp() throws Exception {
            twoTasks();
            when(toolRegistry.isToolEnabledForFactory(F, completeTool.getToolName())).thenReturn(true);
            doCallRealMethod().when(dispatch)
                    .executeWithTool(eq(completeTool), eq(F), any(), eq(complete), eq(USER), eq(ROLE), any());
            complete.setRequiredPermission("production:read_write");
            IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
            when(permissionGate.check(eq(complete), eq(USER), eq(ROLE)))
                    .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
            when(permissionGate.check(eq(complete), eq(USER), eq("viewer")))
                    .thenReturn(IntentPermissionGate.PermissionCheck.denied("production:read_write"));
            ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);

            AIIntentConfig report = stubRead("REPORT_PRODUCTION", "生产报表");
            AIIntentConfig inventory = stubRead("REPORT_INVENTORY", "库存盘点");
            when(aiIntentService.recognizeIntentWithConfidence(anyString(), eq(F), anyInt(), any(), any(), any(),
                    any(), any(), anyList(), anyMap())).thenAnswer(call -> {
                        String input = call.getArgument(0);
                        return switch (input) {
                            case REPORT_TURN -> recognized(input).toBuilder().bestMatch(report).build();
                            case "继续盘点" -> recognized(input).toBuilder().bestMatch(inventory).build();
                            // Python fallback picks the write target and leaves write confirmation to Java.
                            case RESUME_TURN -> recognized(input).toBuilder().requiresConfirmation(true)
                                    .timingMs(Map.of("fallbackWriteHeld", 1L)).build();
                            default -> recognized(input);
                        };
                    });

            httpPipeline = OrdinaryEntryPipeline.pipeline(orchestrator);
            ConversationMemoryService memory = (ConversationMemoryService)
                    ReflectionTestUtils.getField(orchestrator, "conversationMemoryService");
            IntentExecutorServiceImpl executor = new IntentExecutorServiceImpl(orchestrator, httpPipeline, null, memory);
            ReflectionTestUtils.setField(executor, "streamTurnCollector",
                    new StreamTurnCollector(httpPipeline, orchestrator));
            JwtUtil jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken(anyString())).thenReturn(USER);
            when(jwt.getRoleFromToken(anyString())).thenAnswer(call -> call.getArgument(0));
            AIIntentConfigController controller = new AIIntentConfigController(
                    aiIntentService, executor, null, null, null, jwt, null);
            mvc = MockMvcBuilders.standaloneSetup(controller).build();
        }

        private AIIntentConfig stubRead(String code, String name) {
            AIIntentConfig intent = AIIntentConfig.builder().intentCode(code).intentName(name)
                    .intentCategory("QUERY").businessType("FACTORY").sensitivityLevel("LOW").isActive(true).build();
            when(aiIntentService.getIntentByCode(F, code)).thenReturn(Optional.of(intent));
            doAnswer(call -> IntentExecuteResponse.builder().status("SUCCESS").intentRecognized(true)
                    .intentCode(code).message(name).build()).when(dispatch)
                    .buildNoToolResponse(argThat(candidate -> candidate != null && code.equals(candidate.getIntentCode())));
            return intent;
        }

        private JsonNode httpTurn(String endpoint, String input, String sessionId, String role) throws Exception {
            return httpTurn(endpoint, input, sessionId,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, role));
        }

        private JsonNode httpTurn(String endpoint, String input, String sessionId, AuthenticatedActor actor)
                throws Exception {
            IntentExecuteRequest body = IntentExecuteRequest.builder().userInput(input).sessionId(sessionId).build();
            MvcResult result = mvc.perform(post("/api/mobile/{factoryId}/ai-intents" + endpoint, F)
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .header("Authorization", "Bearer " + actor.role()).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body)))
                    .andExpect(status().isOk()).andReturn();
            if (!endpoint.endsWith("/stream")) {
                return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
            }
            result.getAsyncResult(10_000);
            String stream = mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            List<String> lines = stream.lines().toList();
            int event = lines.indexOf("event:result");
            assertThat(event).as(stream).isGreaterThanOrEqualTo(0);
            return json.readTree(lines.get(event + 1).stripLeading().substring("data:".length()));
        }

        @Test
        @DisplayName("2 道可报 (短语快捷通道 → 显式意图): 第 1 轮列选项, 不出空确认卡; 回「1」选中 101 (不是 taskId=1), 产量 100 保留, 停在 W0 写确认")
        @SuppressWarnings("unchecked")
        void phraseShortcutListsOnTheFirstTurnAndReplyOnePicksTheFirstOption() {
            twoTasks();

            IntentExecuteResponse first = execute(TURN1, null);

            assertThat(first.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(first.getMessage())
                    .contains("产量 100 我先记着")
                    .contains("1. 红烧肉 · 批次 B-001 · 切块")
                    .contains("2. 卤鸭腿 · 批次 B-002 · 腌制")
                    .doesNotContain("是写入/修改操作").doesNotContain("编号");
            assertThat(first.getSessionId()).isNotBlank();
            verify(taskService).list(eq(F), eq(Status.IN_PROGRESS), eq(null), eq(USER), any(Pageable.class));

            IntentExecuteResponse second = execute("1", first.getSessionId());

            assertThat(second.getStatus()).as("写确认没被绕过").isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(second.getIntentCode()).isEqualTo(INTENT);
            Map<String, Object> previewParams = (Map<String, Object>) second.getMetadata().get("previewParams");
            assertThat(previewParams).containsEntry("taskId", "101").containsEntry("actualQuantity", "100");
            assertThat(sessions.get(first.getSessionId()).getCollectedParameters()).containsEntry("taskId", "101");
            // PR-3: 同一条流式管线 —— 到工具层一次, 停在 W0 写确认 (SITE B 桩); 真正的写 (complete) 一次都没发生
            verify(dispatch).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("只有 1 道可报: 第 1 轮直接带出, W0 确认卡带 previewParams (taskId=101 + 产量 100), 不执行")
        @SuppressWarnings("unchecked")
        void singleTaskIsCarriedIntoTheWriteConfirm() {
            oneTask();

            IntentExecuteResponse first = execute(TURN1, null);

            assertThat(first.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            Map<String, Object> previewParams = (Map<String, Object>) first.getMetadata().get("previewParams");
            assertThat(previewParams).containsEntry("taskId", "101").containsEntry("actualQuantity", "100");
            // PR-3: 同一条流式管线 —— 到工具层一次, 停在 W0 写确认 (SITE B 桩); 真正的写 (complete) 一次都没发生
            verify(dispatch).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        @Test
        @DisplayName("非短语说法 (走识别 → 3.6 Slot Filling 那条): 同样先列选项, 不问编号")
        void recognisedPathAlsoListsBeforeTheGenericQuestion() {
            twoTasks();
            String input = "帮我把今天这道活报一下，做了100";
            assertThat(knowledgeBase.matchPhrase(input)).as("前提: 不在短语表里, 走识别").isEmpty();

            IntentExecuteResponse first = execute(input, null);

            assertThat(first.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(first.getMessage()).contains("1. 红烧肉 · 批次 B-001 · 切块").doesNotContain("编号");
            verify(taskService).list(eq(F), eq(Status.IN_PROGRESS), eq(null), eq(USER), any(Pageable.class));
        }

        @Test
        @DisplayName("对照: 已确认的请求 / 话里自带 taskId 不列选项 (不多查)")
        void explicitTaskIdSkipsTheList() {
            twoTasks();
            IntentExecuteResponse r;
            try (AuthenticatedActor.ActorScope ignored = actor()) {
                r = orchestrator.executeWithExplicitIntent(F, IntentExecuteRequest.builder().intentCode(INTENT)
                        .userInput(TURN1).context(new HashMap<>(Map.of("taskId", 202, "actualQuantity", 100)))
                        .build(), USER, ROLE);
            }
            assertThat(r.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            verify(taskService, never()).list(anyString(), any(), any(), any(), any(Pageable.class));
        }

        @ParameterizedTest(name = "[{index}] {0} / model={1}")
        @CsvSource(delimiter = '|', value = {
                "我要报工，产量100|{\"taskId\":100}",
                "我要报工，产量100|{\"taskId\":100,\"actualQuantity\":100}",
                "完成303号工序，产量100|{\"taskId\":303,\"actualQuantity\":100}"})
        @DisplayName("B690 普通入口: 模型把数填进 taskId 但不是本人可报的一道 → 当没给, 第 1 轮照常列选项, 不出写确认")
        void modelTaskIdOutsideTheChoicesStillLists(String input, String modelArguments) {
            twoTasks();
            realExtractionReturns(modelArguments);

            IntentExecuteResponse first = execute(input, null);

            verify(llm, org.mockito.Mockito.atLeastOnce()).chatWithTools(anyString(), anyString(), anyList());
            assertThat(first.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(first.getMessage()).contains("1. 红烧肉 · 批次 B-001 · 切块").contains("2. 卤鸭腿 · 批次 B-002 · 腌制")
                    .doesNotContain("是写入/修改操作");
            if (modelArguments.contains("actualQuantity")) {
                assertThat(first.getMessage()).contains("产量 100 我先记着");
            }
            verify(dispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("B690 对照 普通入口: 模型给的 taskId 是本人可报的一道 (话里说了 202) → 照旧不列, 停在写确认")
        @SuppressWarnings("unchecked")
        void modelTaskIdThatIsAChoiceIsKept() {
            twoTasks();
            realExtractionReturns("{\"taskId\":202,\"actualQuantity\":100}");

            IntentExecuteResponse first = execute("完成202号工序，产量100", null);

            assertThat(first.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            Map<String, Object> previewParams = (Map<String, Object>) first.getMetadata().get("previewParams");
            assertThat(String.valueOf(previewParams.get("taskId"))).isEqualTo("202");
            assertThat(String.valueOf(previewParams.get("actualQuantity"))).isEqualTo("100");
            verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
        }

        private IntentExecuteResponse execute(String input, String sessionId) {
            try (AuthenticatedActor.ActorScope ignored = actor()) {
                return OrdinaryEntryPipeline.execute(orchestrator, F, IntentExecuteRequest.builder().userInput(input).sessionId(sessionId)
                        .build(), USER, ROLE);
            }
        }
    }

    // ================================================================== helpers

    private static AuthenticatedActor.ActorScope actor() {
        return AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE));
    }

    private IntentMatchResult recognized(String input) {
        return IntentMatchResult.builder().userInput(input).bestMatch(complete).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).isStrongSignal(true).requiresConfirmation(false)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
    }

    /**
     * B690: 这一组不桩整个抽参方法, 走真的 {@code extractParametersWithLLM} (含 LlmParameterGrounding 落地校验),
     * 只把模型这一跳换成固定返回 (形状同 prod 12-12 06:44: 模型把原话里唯一的数填进 taskId)。
     */
    private void realExtractionReturns(String argumentsJson) {
        doCallRealMethod().when(dispatch).extractParametersWithLLM(anyString(), any(), eq(completeTool), anyMap());
        com.cretas.aims.ai.dto.ChatCompletionResponse resp = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(resp);
        when(llm.hasToolCalls(resp)).thenReturn(true);
        when(llm.getFirstToolCall(resp)).thenReturn(
                com.cretas.aims.ai.dto.ToolCall.of("c1", "extract_parameters", argumentsJson));
    }

    private void twoTasks() {
        when(taskService.list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class)))
                .thenReturn(page(List.of(
                        task(101, "红烧肉", "B-001", "切块", "100", "20"),
                        task(202, "卤鸭腿", "B-002", "腌制", "50", null))));
    }

    private void oneTask() {
        when(taskService.list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class)))
                .thenReturn(page(List.of(task(101, "红烧肉", "B-001", "切块", "100", "20"))));
    }

    private static PageResponse<WorkProcessTaskDTO> page(List<WorkProcessTaskDTO> tasks) {
        return PageResponse.of(tasks, 1, 50, (long) tasks.size());
    }

    private static WorkProcessTaskDTO task(long id, String product, String batch, String process,
                                           String planned, String reported) {
        return WorkProcessTaskDTO.builder().id(id).factoryId(F).status(Status.IN_PROGRESS)
                .productTypeName(product).batchNumber(batch).processName(process)
                .plannedQuantity(new BigDecimal(planned)).plannedUnit("kg")
                .actualQuantity(reported == null ? null : new BigDecimal(reported)).build();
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
                .filter(s -> s.getStatus() == SessionStatus.SUSPENDED && s.getFactoryId().equals(inv.getArgument(0))
                        && s.getUserId().equals(inv.getArgument(1))).toList());
        return r;
    }
}
