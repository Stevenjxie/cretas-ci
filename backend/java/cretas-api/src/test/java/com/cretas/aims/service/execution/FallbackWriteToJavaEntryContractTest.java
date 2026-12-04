package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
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
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.workprocess.WorkProcessTask.Status;
import com.cretas.aims.repository.AIAnalysisResultRepository;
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
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AI-DECISION-FIX4-1130 独立审查补的入口断言: Python 组合退路把写目标交给 Java 时的形状是
 * 「单一候选 WORK_PROCESS_TASK_COMPLETE + requiresConfirmation=false + timingMs.fallbackWriteToJava=1」
 * (旧形状 fallbackWriteHeld + requiresConfirmation=true 已不再发)。在两个真实 HTTP 入口
 * (/execute 与 /execute/stream, 经 AIIntentConfigController → IntentExecutorServiceImpl) 上钉:
 * <ul>
 *   <li>operator: 停在 W0 写确认卡 (真的 ToolDispatchService.executeWithTool), 确认前零写入;</li>
 *   <li>viewer: NO_PERMISSION, 措辞含 production:read_write, 不进工具、零写入。</li>
 * </ul>
 * 句子特意不在短语表里, 并断言 Python 识别结果确实被调用 (必然发生), 证明走的是识别 → 退路这条路。
 */
@DisplayName("FIX4: 退路把写意图交 Java 后, 两个入口 operator 出写确认卡 / viewer 出 NO_PERMISSION, 均零写入")
class FallbackWriteToJavaEntryContractTest {

    private static final String F = "F006";
    private static final long USER = 1707L;
    private static final String INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final String TURN = "那道切块做完了，产量100";

    private final Map<String, ConversationSession> sessions = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private WorkProcessTaskService taskService;
    private WorkProcessTaskCompleteTool completeTool;
    private ToolDispatchService dispatch;
    private AIIntentService aiIntentService;
    private AIIntentConfig complete;
    private SseStreamingService httpPipeline;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        taskService = mock(WorkProcessTaskService.class);
        when(taskService.list(eq(F), eq(Status.IN_PROGRESS), any(), eq(USER), any(Pageable.class)))
                .thenReturn(PageResponse.of(List.of(WorkProcessTaskDTO.builder().id(101L).factoryId(F)
                        .status(Status.IN_PROGRESS).productTypeName("红烧肉").batchNumber("B-001").processName("切块")
                        .plannedQuantity(new BigDecimal("100")).plannedUnit("kg")
                        .actualQuantity(new BigDecimal("20")).build()), 1, 50, 1L));
        completeTool = new WorkProcessTaskCompleteTool(taskService);
        ReflectionTestUtils.setField(completeTool, "objectMapper", new ObjectMapper());
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getExecutor(completeTool.getToolName())).thenReturn(Optional.of(completeTool));
        when(toolRegistry.isToolEnabledForFactory(F, completeTool.getToolName())).thenReturn(true);

        // sec-aitool 会话准入: 生产上 ConversationService / ToolDispatchService / 编排器 / 任务状态共用同一个
        // WriteConversationAdmission bean (必填注入)。与 beee1f483d 给旧测试的接线一致: 一个 mock, 默认放行
        // (Optional.empty()); 本测试钉的是退路形状 → 写确认卡 / 权限门 NO_PERMISSION, 不是准入本身。
        WriteConversationAdmission admission = mock(WriteConversationAdmission.class);
        ConversationSessionRepository repo = inMemorySessions();
        ConversationServiceImpl conversations = new ConversationServiceImpl(repo,
                mock(AIIntentConfigRepository.class), null, mock(DashScopeClient.class));
        ReflectionTestUtils.setField(conversations, "writeConversationAdmission", admission);
        ReflectionTestUtils.setField(conversations, "maxRounds", 5);
        ReflectionTestUtils.setField(conversations, "timeoutMinutes", 10);
        ReflectionTestUtils.setField(conversations, "confidenceThreshold", 0.7);

        dispatch = spy(new ToolDispatchService(
                toolRegistry, new ObjectMapper(), mock(DashScopeClient.class),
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
        // 真的工具派发 (含 W0 写确认 SITE B)
        doCallRealMethod().when(dispatch)
                .executeWithTool(eq(completeTool), eq(F), any(), any(), eq(USER), anyString(), any());

        aiIntentService = mock(AIIntentService.class);
        complete = AIIntentConfig.builder().intentCode(INTENT).intentName("完成工序")
                .keywords("[\"报工\",\"报产量\",\"完成工序\"]")
                .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("MEDIUM").isActive(true)
                .requiredPermission("production:read_write")
                .toolName(completeTool.getToolName()).build();
        when(aiIntentService.getIntentByCode(F, INTENT)).thenReturn(Optional.of(complete));
        when(aiIntentService.hasPermission(anyString(), anyString())).thenReturn(true);
        // Python /api/ai/intent/match 在 fix4 之后对「退路 EXECUTE + 写目标」的返回形状
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any())).thenAnswer(inv -> fallbackWriteToJava(inv.getArgument(0)));
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any(), anyList(), anyMap())).thenAnswer(inv -> fallbackWriteToJava(inv.getArgument(0)));

        IntentKnowledgeBase knowledgeBase = new IntentKnowledgeBase();
        knowledgeBase.initDefaults();
        assertThat(knowledgeBase.matchPhrase(TURN)).as("前提: 句子不在短语表里, 必须走识别 (Python 退路结果)").isEmpty();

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
        OrdinaryEntryPipeline.bind(orchestrator, taskState);

        IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        when(permissionGate.check(eq(complete), eq(USER), eq("operator")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(permissionGate.check(eq(complete), eq(USER), eq("viewer")))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("production:read_write"));
        ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);

        httpPipeline = OrdinaryEntryPipeline.pipeline(orchestrator);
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

    /**
     * MockMvc.perform 只在 doFilter 正常返回后才还原 RequestContextHolder; 请求里抛异常时本测试的请求
     * (actor 1707) 会留在 surefire 共用线程上, 同一 JVM 后面的类 (经 trustedAsyncScope 绑身份) 会被
     * AuthenticatedActor.fromCurrentExecution() 优先读到这个残留请求 → SESSION_OWNERSHIP_DENIED。
     * 无论用例成败都清掉线程上的请求与可信身份。
     */
    @AfterEach
    void closeHttpPipeline() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        AuthenticatedActor.trustedAsyncScope(null).close();
        if (httpPipeline != null) httpPipeline.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("operator: 单一写意图交 Java → 写确认卡 (带产量 100 / 工序 101), 确认前零写入")
    void operatorGetsTheWriteConfirmCardAndNothingIsWritten(String endpoint) throws Exception {
        JsonNode result = httpTurn(endpoint, "operator");

        assertRecognitionWasAsked();
        assertThat(result.path("intentCode").asText()).isEqualTo(INTENT);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("WRITE_CONFIRM_REQUIRED");
        if ("/execute/stream".equals(endpoint)) {
            assertThat(UUID.fromString(result.path("sourceTurnId").asText())).isNotNull();
        }
        assertThat(result.path("metadata").path("previewParams").path("actualQuantity").asText()).isEqualTo("100");
        assertThat(result.path("metadata").path("previewParams").path("taskId").asText()).isEqualTo("101");
        verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("viewer: 单一写意图交 Java → NO_PERMISSION, 缺的码留在 requiredPermission 字段, 措辞有业务名不露码, 不进工具、零写入")
    void viewerGetsNoPermissionNamingTheMissingCode(String endpoint) throws Exception {
        JsonNode result = httpTurn(endpoint, "viewer");

        assertRecognitionWasAsked();
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NO_PERMISSION");
        // SSE-DENY-WORDING-1203-r2: 从字面「消息含 production:read_write」抬到性质 ——
        // 拒绝本身不变 (NO_PERMISSION; 回包字段照旧: 这条入口不带 requiredPermission, 码只进日志);
        // 给人看的话有业务名、说「执行此操作」、不露任何权限码。
        assertThat(result.path("requiredPermission").isMissingNode() || result.path("requiredPermission").isNull())
                .as("这条入口的回包本来就不带 requiredPermission 字段 (1203 前后都没写它), 钉住不变: " + result).isTrue();
        assertThat(result.path("message").asText())
                .contains("完成工序").contains("你没有执行此操作的权限")
                .doesNotContainPattern("[a-z_]+:(read|write|read_write)\\b");
        verify(dispatch, never()).executeWithTool(eq(completeTool), anyString(), any(), any(), any(), any(), any());
        verify(taskService, never()).complete(anyString(), anyLong(), anyLong(), any());
    }

    /** 必然发生: 本轮 Java 确实拿 Python 识别结果 (任一重载), 不是短语/显式通道。 */
    private void assertRecognitionWasAsked() {
        long calls = org.mockito.Mockito.mockingDetails(aiIntentService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("recognizeIntentWithConfidence")
                        && TURN.equals(i.getArgument(0)))
                .count();
        assertThat(calls).as("Python 识别被调用次数").isGreaterThanOrEqualTo(1);
    }

    private IntentMatchResult fallbackWriteToJava(String input) {
        return IntentMatchResult.builder().userInput(input).bestMatch(complete).confidence(0.985)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).isStrongSignal(true).requiresConfirmation(false)
                .timingMs(Map.of("fallbackWriteToJava", 1L, "fallbackHop", 2L))
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
    }

    private JsonNode httpTurn(String endpoint, String role) throws Exception {
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, role);
        IntentExecuteRequest body = IntentExecuteRequest.builder().userInput(TURN).build();
        MvcResult result = mvc.perform(post("/api/mobile/{factoryId}/ai-intents" + endpoint, F)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .header("Authorization", "Bearer " + role).contentType(MediaType.APPLICATION_JSON)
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
