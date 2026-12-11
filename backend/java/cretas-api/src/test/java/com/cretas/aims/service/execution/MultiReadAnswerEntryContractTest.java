package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.MultiIntentResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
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
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
 * WEIMEI-ASK-1212 (B471): 「10月一共生产了多少批，总产量多少公斤」两个数都要答。
 *
 * <p>Python 决策层判这句要两项只读数据时交来 {@code isMultiIntent + additionalIntents + timingMs.multiReadExecute=1}。
 * 在两个真实 HTTP 入口 (/execute 与 /execute/stream, 经 AIIntentConfigController → IntentExecutorServiceImpl →
 * 流式管线) 上钉:
 * <ul>
 *   <li>两项只读都执行, 回答里两个数都在 (修前: 只执行 bestMatch, 少一个数);</li>
 *   <li>每项仍过意图权限闸: 没权限的那项回 NO_PERMISSION 说明, 不因合并而放宽;</li>
 *   <li>组里有写 (按 Java 自己的工具登记) ⇒ 不合并、写工具一次都不进, 只按单项原流程答 bestMatch;</li>
 *   <li>澄清 / 拒答话术跟请求语言 (Accept-Language it-IT ⇒ 意大利语资源)。</li>
 * </ul>
 * 必然发生: 每条都断言 Python 识别结果确实被调用, 证明走的是识别这条路, 不是显式意图通道。
 */
@DisplayName("WEIMEI-ASK-1212: 一句话两项只读数据在两个入口都合成一条回答; 有写不合并; 话术跟语言")
class MultiReadAnswerEntryContractTest {

    private static final String F = "FOOD_0000_001";
    private static final long USER = 2207L;
    private static final String TURN = "10月一共生产了多少批，总产量多少公斤";
    private static final String REPORT = "REPORT_PRODUCTION";
    private static final String COUNT = "PRODUCTION_BATCH_COUNT_QUERY";
    private static final String DELETE = "PRODUCTION_BATCH_DELETE";
    private static final String REPORT_ANSWER = "10月总产量 317,273.44 公斤。";
    private static final String COUNT_ANSWER = "10月共生产 96 批。";

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private AIIntentService aiIntentService;
    private ToolDispatchService dispatch;
    private ToolExecutor reportTool;
    private ToolExecutor countTool;
    private ToolExecutor deleteTool;
    private AIIntentConfig report;
    private AIIntentConfig count;
    private AIIntentConfig delete;
    private SseStreamingService httpPipeline;
    private MockMvc mvc;
    private IntentMatchResult recognition;

    @BeforeEach
    void setUp() {
        reportTool = tool("report_production", ToolExecutor.AccessMode.READ);
        countTool = tool("production_batch_count", ToolExecutor.AccessMode.READ);
        deleteTool = tool("production_batch_delete", ToolExecutor.AccessMode.WRITE);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (ToolExecutor t : List.of(reportTool, countTool, deleteTool)) {
            when(toolRegistry.getExecutor(t.getToolName())).thenReturn(Optional.of(t));
            when(toolRegistry.isToolEnabledForFactory(F, t.getToolName())).thenReturn(true);
        }
        report = intent(REPORT, "生产报表", "LOW", "production:read", reportTool);
        count = intent(COUNT, "统计生产批次数", "LOW", "production:read", countTool);
        delete = intent(DELETE, "删除生产批次", "HIGH", "production:read_write", deleteTool);

        aiIntentService = mock(AIIntentService.class);
        IntentConfigManagementService configs = mock(IntentConfigManagementService.class);
        for (AIIntentConfig c : List.of(report, count, delete)) {
            when(aiIntentService.getIntentByCode(F, c.getIntentCode())).thenReturn(Optional.of(c));
            when(configs.getIntentByCode(F, c.getIntentCode())).thenReturn(Optional.of(c));
        }
        when(aiIntentService.hasPermission(anyString(), anyString())).thenReturn(true);
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any())).thenAnswer(inv -> recognition);
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any(), anyList(), anyMap())).thenAnswer(inv -> recognition);

        IntentKnowledgeBase knowledgeBase = new IntentKnowledgeBase();
        knowledgeBase.initDefaults();
        assertThat(knowledgeBase.matchPhrase(TURN)).as("前提: 句子不在短语表里, 必须走识别").isEmpty();

        WriteConversationAdmission admission = mock(WriteConversationAdmission.class);
        ConversationSessionRepository repo = mock(ConversationSessionRepository.class);
        ConversationServiceImpl conversations = new ConversationServiceImpl(repo,
                mock(AIIntentConfigRepository.class), null, mock(DashScopeClient.class));
        ReflectionTestUtils.setField(conversations, "writeConversationAdmission", admission);
        dispatch = spy(new ToolDispatchService(
                toolRegistry, new ObjectMapper(), mock(DashScopeClient.class),
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class)));
        ReflectionTestUtils.setField(dispatch, "conversationService", (ConversationService) conversations);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
        doReturn(answer(report, REPORT_ANSWER)).when(dispatch)
                .executeWithTool(eq(reportTool), eq(F), any(), any(), any(), any(), any());
        doReturn(answer(count, COUNT_ANSWER)).when(dispatch)
                .executeWithTool(eq(countTool), eq(F), any(), any(), any(), any(), any());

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
        WriteGuardService writeGuard = new WriteGuardService();
        IntentAccessModeFilter accessMode = new IntentAccessModeFilter(configs, writeGuard, toolRegistry);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(orchestrator, "intentAccessModeFilter", accessMode);
        ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission", admission);
        BusinessTypeGate businessTypeGate = mock(BusinessTypeGate.class);
        when(businessTypeGate.check(any(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", businessTypeGate);
        OrchestratorPriceViewTestSupport.callerSeesAllAmounts(orchestrator);
        FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);

        IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        when(permissionGate.check(any(), eq(USER), eq("factory_super_admin")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(permissionGate.check(eq(report), eq(USER), eq("viewer")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(permissionGate.check(eq(count), eq(USER), eq("viewer")))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("production:read"));
        ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);

        MultiReadAnswerService multiRead = new MultiReadAnswerService(orchestrator, accessMode);
        httpPipeline = OrdinaryEntryPipeline.pipeline(orchestrator, multiRead);
        ConversationMemoryService memory = (ConversationMemoryService)
                ReflectionTestUtils.getField(orchestrator, "conversationMemoryService");
        IntentExecutorServiceImpl executor = new IntentExecutorServiceImpl(orchestrator, httpPipeline, null, memory);
        ReflectionTestUtils.setField(executor, "streamTurnCollector", new StreamTurnCollector(httpPipeline, orchestrator));
        JwtUtil jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken(anyString())).thenReturn(USER);
        when(jwt.getRoleFromToken(anyString())).thenAnswer(call -> call.getArgument(0));
        AIIntentConfigController controller = new AIIntentConfigController(
                aiIntentService, executor, null, null, null, jwt, null);
        FactoryLocaleResolver locales = mock(FactoryLocaleResolver.class);
        when(locales.resolve(any(), any(), any())).thenAnswer(inv -> {
            String header = inv.getArgument(0);
            return header != null && header.contains("it-IT") ? "it-IT" : "zh-CN";
        });
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new RequestLocaleInterceptor(locales)).build();
    }

    @AfterEach
    void closeHttpPipeline() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        AuthenticatedActor.trustedAsyncScope(null).close();
        if (httpPipeline != null) httpPipeline.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("两项只读: 两个数都在一条回答里, 两个工具各执行一次")
    void bothReadsAreAnsweredInOneReply(String endpoint) throws Exception {
        recognition = multiRead(report, count);
        JsonNode result = httpTurn(endpoint, "factory_super_admin", null);

        assertRecognitionWasAsked();
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("COMPLETED");
        assertThat(result.path("message").asText()).contains(REPORT_ANSWER).contains(COUNT_ANSWER);
        assertThat(result.path("multiIntentResult").asBoolean()).isTrue();
        assertThat(result.path("subResults")).hasSize(2);
        verify(dispatch).executeWithTool(eq(reportTool), eq(F), any(), any(), any(), any(), any());
        verify(dispatch).executeWithTool(eq(countTool), eq(F), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("每项仍过权限闸: 没有批次查询权限 ⇒ 那项回无权限说明, 不执行, 整条不标成功")
    void eachReadKeepsItsOwnPermissionGate(String endpoint) throws Exception {
        recognition = multiRead(report, count);
        JsonNode result = httpTurn(endpoint, "viewer", null);

        assertRecognitionWasAsked();
        assertThat(result.path("message").asText()).contains(REPORT_ANSWER).doesNotContain(COUNT_ANSWER);
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("NO_PERMISSION");
        verify(dispatch, never()).executeWithTool(eq(countTool), anyString(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("组里有写 (Java 工具登记判写) ⇒ 不合并, 写工具一次都不进, 只答 bestMatch 那一项")
    void aWriteInTheSetIsNeverExecutedAndNothingIsMerged(String endpoint) throws Exception {
        recognition = multiRead(report, delete);
        JsonNode result = httpTurn(endpoint, "factory_super_admin", null);

        assertRecognitionWasAsked();
        assertThat(result.path("multiIntentResult").asBoolean(false)).isFalse();
        assertThat(result.path("message").asText()).contains(REPORT_ANSWER);
        verify(dispatch, never()).executeWithTool(eq(deleteTool), anyString(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("阴性对照: 没有 multiReadExecute 标记 (老 Python / 普通单选) ⇒ 只执行 bestMatch")
    void withoutTheMarkerOnlyTheBestMatchRuns(String endpoint) throws Exception {
        IntentMatchResult unmarked = multiRead(report, count);
        unmarked.setTimingMs(Map.of("decisionLayer", 1L));
        recognition = unmarked;
        JsonNode result = httpTurn(endpoint, "factory_super_admin", null);

        assertRecognitionWasAsked();
        assertThat(result.path("message").asText()).contains(REPORT_ANSWER).doesNotContain(COUNT_ANSWER);
        verify(dispatch, never()).executeWithTool(eq(countTool), anyString(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("澄清话术跟请求语言: it-IT ⇒ 意大利语资源, 不是写死的中文")
    void clarificationTextFollowsTheRequestLanguage(String endpoint) throws Exception {
        recognition = IntentMatchResult.builder().userInput(TURN).confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                .topCandidates(List.of(
                        IntentMatchResult.CandidateIntent.fromConfig(report, 0.31, 0, List.of(),
                                IntentMatchResult.MatchMethod.LLM),
                        IntentMatchResult.CandidateIntent.fromConfig(count, 0.02, 0, List.of(),
                                IntentMatchResult.MatchMethod.LLM)))
                .timingMs(Map.of("purposeConfirmationOnly", 1L, "decisionLayer", 1L)).build();
        JsonNode italian = httpTurn(endpoint, "factory_super_admin", "it-IT");
        JsonNode chinese = httpTurn(endpoint, "factory_super_admin", "zh-CN");

        assertRecognitionWasAsked();
        // 管线里没装候选服务 ⇒ 只剩「重新描述」+ 没有候选的话术; 两样都按请求语言取
        String it = OutputMessages.render("chat-read", "it-IT", "clarify.noCandidate");
        String zh = OutputMessages.render("chat-read", "zh-CN", "clarify.noCandidate");
        assertThat(it).isNotEqualTo(zh).doesNotContainPattern("\\p{IsHan}");
        assertThat(italian.path("message").asText()).as(italian.toString()).isEqualTo(it);
        assertThat(italian.toString()).contains(OutputMessages.render("chat-read", "it-IT", "clarify.rephrase"));
        assertThat(chinese.path("message").asText()).isEqualTo(zh).isEqualTo(ClarificationCandidateService.NO_CANDIDATE_MESSAGE);
    }

    @Test
    @DisplayName("话术三种语言都有, 加语言只加资源文件; 中文逐字不变")
    void clarificationWordingComesFromResources() {
        List<IntentExecuteResponse.SuggestedAction> two = List.of(choice("生产报表"), choice("统计生产批次数"));
        List<IntentExecuteResponse.SuggestedAction> one = List.of(choice("生产报表"));
        try (var zh = RequestLocaleContext.bind("zh-CN")) {
            assertThat(ClarificationCandidateService.clarificationMessage(two))
                    .isEqualTo("您的请求可能匹配多个操作, 请选择您实际想做的:\n1. 生产报表\n2. 统计生产批次数\n");
            assertThat(ClarificationCandidateService.clarificationMessage(one))
                    .isEqualTo("您是要「生产报表」吗？点下面确认；不是的话请换个说法。");
            assertThat(ClarificationCandidateService.rephraseOnly().get(0).getActionName()).isEqualTo("重新描述");
            assertThat(SseStreamingService.selectNoMatchStreamMessage(IntentMatchResult.builder().build()))
                    .isEqualTo("我没有理解您的意图，请更详细地描述您的需求。");
        }
        try (var it = RequestLocaleContext.bind("it-IT")) {
            assertThat(ClarificationCandidateService.clarificationMessage(two))
                    .startsWith("La richiesta potrebbe corrispondere").endsWith("2. 统计生产批次数\n");
            assertThat(ClarificationCandidateService.clarificationMessage(one)).startsWith("Intendevi «生产报表»?");
            assertThat(ClarificationCandidateService.rephraseOnly().get(0).getActionName()).isEqualTo("Riformula");
            assertThat(SseStreamingService.selectNoMatchStreamMessage(IntentMatchResult.builder().build()))
                    .doesNotContainPattern("\\p{IsHan}");
        }
        for (String key : List.of("clarify.rephrase", "clarify.single", "clarify.multiple", "clarify.noCandidate",
                "clarify.notUnderstood", "clarify.kbCannotConfirm")) {
            for (String language : List.of("en-US", "it-IT")) {
                assertThat(OutputMessages.render("chat-read", language, key, "X"))
                        .as(language + " " + key).doesNotContainPattern("\\p{IsHan}");
            }
        }
    }

    private void assertRecognitionWasAsked() {
        long calls = org.mockito.Mockito.mockingDetails(aiIntentService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("recognizeIntentWithConfidence")
                        && TURN.equals(i.getArgument(0)))
                .count();
        assertThat(calls).as("Python 识别被调用次数").isGreaterThanOrEqualTo(1);
    }

    private IntentMatchResult multiRead(AIIntentConfig first, AIIntentConfig second) {
        return IntentMatchResult.builder().userInput(TURN).bestMatch(first).confidence(0.86)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(false)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                .isMultiIntent(true)
                .additionalIntents(List.of(IntentMatchResult.IntentMatch.builder()
                        .intentCode(second.getIntentCode()).intentName(second.getIntentName())
                        .confidence(0.86).executionOrder(2).build()))
                .executionStrategy(MultiIntentResult.ExecutionStrategy.PARALLEL)
                .timingMs(Map.of("multiReadExecute", 1L, "multiRead", 1L, "purposeReadOnly", 1L, "decisionLayer", 1L))
                .build();
    }

    private static IntentExecuteResponse.SuggestedAction choice(String name) {
        return IntentExecuteResponse.SuggestedAction.builder().actionCode("SELECT_INTENT").actionName(name).build();
    }

    private static ToolExecutor tool(String name, ToolExecutor.AccessMode mode) {
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn(name);
        when(tool.getAccessMode()).thenReturn(mode);
        return tool;
    }

    private static AIIntentConfig intent(String code, String name, String sensitivity, String permission,
                                         ToolExecutor tool) {
        return AIIntentConfig.builder().intentCode(code).intentName(name).intentCategory("PRODUCTION")
                .businessType("FACTORY").sensitivityLevel(sensitivity).isActive(true)
                .requiredPermission(permission).toolName(tool.getToolName()).build();
    }

    private static IntentExecuteResponse answer(AIIntentConfig intent, String text) {
        return IntentExecuteResponse.builder().intentRecognized(true).intentCode(intent.getIntentCode())
                .intentName(intent.getIntentName()).intentCategory(intent.getIntentCategory())
                .status("COMPLETED").message(text).formattedText(text).executedAt(LocalDateTime.now()).build();
    }

    private JsonNode httpTurn(String endpoint, String role, String language) throws Exception {
        AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, role);
        IntentExecuteRequest body = IntentExecuteRequest.builder().userInput(TURN).build();
        var request = post("/api/mobile/{factoryId}/ai-intents" + endpoint, F)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer " + role).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body));
        if (language != null) {
            request = request.header(HttpHeaders.ACCEPT_LANGUAGE, language);
        }
        MvcResult result = mvc.perform(request).andExpect(status().isOk()).andReturn();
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
}
