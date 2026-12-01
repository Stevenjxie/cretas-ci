package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.crm.CustomerPurchaseHistoryTool;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AgentOrchestrator;
import com.cretas.aims.service.AgenticRAGRouterService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.ComplexityRouter;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.IntentSemanticsParser;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.QueryPreprocessorService;
import com.cretas.aims.service.ResultValidatorService;
import com.cretas.aims.service.RuleEngineService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.ConversationServiceImpl;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.inventory.CounterpartyLedgerSummaryService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.cretas.aims.exception.EntityNotFoundException;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 澄清之后用户回「1」「完成工序」: 两个产品真实入口 (普通 {@link IntentExecutionOrchestrator#execute} 与
 * SSE {@code executeStreamAsync}) 都要把它当成「点了那个选项」。
 *
 * <p>prod 2026-11-13 (F006): 首轮「我要报工，产量100」→ NEED_CLARIFICATION (1. 完成工序 2. 库存报表),
 * 但这一轮没建会话也没回 sessionId; 回「1」时 Java 日志 {@code 会话不存在}, 「1」被当新话走了闲聊。
 *
 * <p>真的: 编排器 / SSE 服务、ClarificationCandidateService、ConversationServiceImpl (会话表为内存桩)、W0 写确认门。
 * 桩: 识别结果 (模型)、配置与权限查询。
 */
@DisplayName("澄清后回「1」/ 选项名: 两个入口都能选中 (首轮回 sessionId; 选中 = 点了按钮, 写操作照走 W0 确认)")
public class ClarificationChoiceReplyEntryContractTest {

    @Test
    void deniedSseChoiceLeavesStoredConversationUnchanged() throws Exception {
        Harness h = new Harness(Entry.SSE);
        var first = h.send(QUESTION, null);
        var session = h.sessions.get(first.getSessionId());
        String messages = session.getMessagesJson();
        clearInvocations(h.repo);
        when(h.admission.byIntent(FACTORY, USER, WRITE)).thenReturn(Optional.of("没有权限"));
        assertThat(h.send("1", first.getSessionId()).getStatus()).isEqualTo("NO_PERMISSION");
        assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
        assertThat(session.getMessagesJson()).isEqualTo(messages);
        verify(h.repo, org.mockito.Mockito.never()).save(any());
    }

    @Test
    void skillTextChoiceUsesSkillPreflightBeforeChangingSession() throws Exception {
        for (boolean allowed : List.of(true, false)) {
            Harness h = new Harness(Entry.SSE);
            String code = "DAILY_CUSTOMER_FOLLOWUP";
            AIIntentConfig skillIntent = AIIntentConfig.builder().intentCode(code).intentName("今日客户跟进")
                    .intentCategory("QUERY").businessType("COMMON").build();
            skillIntent.setIsActive(true);
            when(h.admission.resolveForChoice(FACTORY, code)).thenReturn(Optional.of(skillIntent));
            when(h.admission.byIntent(FACTORY, USER, code)).thenReturn(Optional.of("没有权限"));
            when(h.recognizer.getIntentByCode(FACTORY, code)).thenReturn(Optional.of(skillIntent));
            when(h.recognizer.hasPermission(code, ROLE)).thenReturn(true);
            when(h.dynamic.tryExplicitSkillRouteForIntent(eq(skillIntent), anyString(), eq(FACTORY), eq(USER), eq(ROLE)))
                    .thenReturn(IntentExecuteResponse.builder().status("SUCCESS").message("跟进结果").build());
            when(h.configService.hasPermission(FACTORY, code, ROLE)).thenReturn(true);
            var skills = mock(com.cretas.aims.service.skill.SkillRegistry.class);
            var skill = mock(com.cretas.aims.dto.skill.SkillDefinition.class);
            var executor = mock(com.cretas.aims.service.skill.SkillExecutor.class);
            when(skills.getSkillForFactory(FACTORY, "daily-customer-followup")).thenReturn(skill);
            when(skill.isEnabled()).thenReturn(true);
            when(executor.permissionRefusal(eq(skill), any())).thenReturn(allowed ? Optional.empty() : Optional.of("没有权限"));
            ReflectionTestUtils.setField(h.candidates, "skillRegistry", skills);
            ReflectionTestUtils.setField(h.candidates, "skillExecutor", executor);
            String id = h.conversations.startClarificationChoice(FACTORY, USER, "客户跟进",
                    List.of(com.cretas.aims.service.ConversationService.CandidateInfo.builder()
                            .intentCode(code).intentName("今日客户跟进").confidence(0.8).build()), "请选择");
            var session = h.sessions.get(id);
            String before = session.getMessagesJson();
            clearInvocations(h.repo);
            var result = h.send("1", id);
            verify(executor).permissionRefusal(eq(skill), any());
            if (allowed) {
                assertThat(result.getStatus()).isNotEqualTo("NO_PERMISSION");
                verify(h.repo, org.mockito.Mockito.atLeastOnce()).save(any());
            } else {
                assertThat(result.getStatus()).isEqualTo("NO_PERMISSION");
                assertThat(session.getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
                assertThat(session.getMessagesJson()).isEqualTo(before);
                verify(h.repo, org.mockito.Mockito.never()).save(any());
            }
        }
    }

    enum Entry { ORDINARY, SSE }

    private static final String FACTORY = "F006";
    private static final long USER = 1707L;
    private static final String ROLE = "dispatcher";
    private static final String QUESTION = "我要报工，产量100";
    private static final String WRITE = "WORK_PROCESS_TASK_COMPLETE";
    private static final String READ = "INVENTORY_REPORT";
    private static final String HISTORY = "CUSTOMER_PURCHASE_HISTORY";
    private static final String CUSTOMER_QUESTION = "这个客户的量给我弄一下";
    private static final String CUSTOMER_ID = "test-customer-42";
    private static final String CUSTOMER_NAME = "回归客户食品店";

    public record PurposeHeldSse(String factoryId, long userId, String query,
                                 IntentMatchResult recognition, IntentExecuteResponse response) {}

    public static PurposeHeldSse runPurposeHeldSse(IntentFlywheelRecorder recorder) throws Exception {
        Harness harness = new Harness(Entry.SSE);
        AIIntentConfig write = harness.configService.getIntentByCode(FACTORY, WRITE).orElseThrow();
        write.setSensitivityLevel("HIGH");
        IntentMatchResult held = IntentMatchResult.empty(QUESTION).toBuilder()
                .matchMethod(IntentMatchResult.MatchMethod.LLM)
                .requiresConfirmation(true)
                .timingMs(Map.of("decisionNone", 1L, "purposeConfirmationOnly", 1L))
                .topCandidates(List.of(IntentMatchResult.CandidateIntent.builder()
                        .intentCode(WRITE).confidence(0.94).build()))
                .decisionTrace(Map.of("decisionAttempts", List.of(Map.of(
                        "choice", WRITE, "selectedIntent", WRITE, "candidateCodes", List.of(WRITE),
                        "probabilities", Map.of(WRITE, 0.94, "__NONE__", 0.04, "__CLARIFY__", 0.02),
                        "decisionMs", 120, "purpose", "INFORMATION_ONLY", "purposeMs", 18))))
                .build();
        when(harness.recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
                    IntentFlywheelTurnContext.noteStage("PYTHON_DECISION_NONE");
                    IntentFlywheelTurnContext.noteRecognition(held);
                    return held;
                });
        SseStreamingService sse = harness.sse(true);
        ReflectionTestUtils.setField(sse, "flywheelRecorder", recorder);
        var servlet = new MockHttpServletRequest();
        servlet.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE));
        var previous = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(servlet));
        try {
            sse.executeStream(FACTORY, IntentExecuteRequest.builder().userInput(QUESTION).forceExecute(true).build(),
                    USER, ROLE);
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
            sse.getSseExecutor().shutdown();
            assertThat(sse.getSseExecutor().awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        IntentExecuteResponse shown = harness.events.stream().filter(e -> "result".equals(e[0]))
                .map(e -> (IntentExecuteResponse) e[1]).reduce((a, b) -> b).orElseThrow();
        assertThat(shown.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(shown.getSuggestedActions()).filteredOn(a -> "SELECT_INTENT".equals(a.getActionCode()))
                .singleElement().satisfies(a -> assertThat(a.getParameters()).containsEntry("intentCode", WRITE));
        verifyNoInteractions(harness.toolDispatch);
        return new PurposeHeldSse(FACTORY, USER, QUESTION, held, shown);
    }

    @ParameterizedTest(name = "{0}: 回复「{1}」")
    @CsvSource({
            "ORDINARY,1", "ORDINARY,完成工序", "ORDINARY,我选完成工序", "ORDINARY,第一个",
            "SSE,1", "SSE,完成工序", "SSE,我选完成工序", "SSE,第一个"})
    @DisplayName("首轮澄清回 sessionId; 回复序号/选项名 = 选中「完成工序」, 不再识别、直接走显式意图 (写操作停在 W0 确认)")
    void replyPicksTheOptionAndGoesToTheExplicitIntentPath(Entry entry, String reply) throws Exception {
        Harness h = new Harness(entry);
        IntentExecuteResponse clarification = h.send(QUESTION, null);

        assertThat(clarification.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(clarification.getSessionId()).as("首轮澄清必须回 sessionId, 否则下一句无从对号").isNotBlank();
        assertThat(clarification.getMetadata()).containsEntry("sessionId", clarification.getSessionId());
        ConversationSession stored = h.sessions.get(clarification.getSessionId());
        assertThat(stored).as("会话真的落了库 (必然发生的读数)").isNotNull();
        assertThat(stored.getCandidates()).extracting(ConversationSession.CandidateIntent::getIntentCode)
                .containsExactly(WRITE, READ);
        clearInvocations(h.recognizer);

        IntentExecuteResponse picked = h.send(reply, clarification.getSessionId());

        assertThat(picked.getIntentCode()).isEqualTo(WRITE);
        assertThat(picked.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
        assertThat(recognitionCalls(h)).as("选中不再重新识别").isEmpty();
        assertThat(h.sessions.get(clarification.getSessionId()).getStatus())
                .isEqualTo(ConversationSession.SessionStatus.COMPLETED);
        assertThat(h.lastExecutedInput).as("选中后用原话继续 (「产量100」不丢), 不是那个「1」").isEqualTo(QUESTION);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("阴性对照: 回的是一句新话 (含选项名但不是在选) → 不当选择, 照常识别; 旧选项作废")
    void aNewSentenceIsNotAChoice(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        IntentExecuteResponse clarification = h.send(QUESTION, null);
        clearInvocations(h.recognizer);

        h.send("完成工序任务1830怎么还没出结果", clarification.getSessionId());

        assertThat(recognitionCalls(h)).as("新话照常识别 (阳性对照: 识别真的被调用了)")
                .containsExactly("完成工序任务1830怎么还没出结果");
        assertThat(h.sessions.get(clarification.getSessionId()).getStatus())
                .isEqualTo(ConversationSession.SessionStatus.CANCELLED);
    }

    @Test
    @DisplayName("别人的会话 id 选不中 (按工厂 + 本人查会话)")
    void anotherUsersSessionCannotBePicked() throws Exception {
        Harness h = new Harness(Entry.ORDINARY);
        IntentExecuteResponse clarification = h.send(QUESTION, null);

        var picked = h.conversations.resolveClarificationChoice(FACTORY, USER + 1, clarification.getSessionId(), "1");

        assertThat(picked).isEmpty();
        assertThat(h.sessions.get(clarification.getSessionId()).getStatus())
                .isEqualTo(ConversationSession.SessionStatus.ACTIVE);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    void capturedNoneWinnerStillOpensASessionAndReceivesTheNumberedReply(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        String first = "ORDER_LIST";
        for (String[] option : new String[][]{{first, "订单列表"}, {HISTORY, "客户购买历史"}}) {
            var config = AIIntentConfig.builder().intentCode(option[0]).intentName(option[1])
                    .intentCategory("QUERY").businessType("COMMON").sensitivityLevel("LOW")
                    .toolName(first.equals(option[0]) ? "order_list" : null)
                    .requiredPermission("any:read").build();
            config.setIsActive(true);
            when(h.configService.getIntentByCode(FACTORY, option[0])).thenReturn(Optional.of(config));
            when(h.recognizer.getIntentByCode(FACTORY, option[0])).thenReturn(Optional.of(config));
            when(h.admission.resolveForChoice(FACTORY, option[0])).thenReturn(Optional.of(config));
            when(h.recognizer.hasPermission(option[0], ROLE)).thenReturn(true);
            when(h.permissionGate.check(org.mockito.ArgumentMatchers.argThat(
                    c -> c != null && option[0].equals(c.getIntentCode())), eq(USER), eq(ROLE)))
                    .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        }
        var orderList = mock(ToolExecutor.class);
        when(orderList.getToolName()).thenReturn("order_list");
        when(orderList.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor("order_list")).thenReturn(Optional.of(orderList));
        when(h.toolDispatch.executeWithTool(eq(orderList), eq(FACTORY), any(), any(), eq(USER), eq(ROLE), any()))
                .thenReturn(IntentExecuteResponse.builder().intentRecognized(true).intentCode(first).status("SUCCESS").build());

        var rest = new RestTemplate();
        var python = new PythonAiMatcherClient(rest, "http://python.fixture", "fixture-secret");
        var stub = MockRestServiceServer.bindTo(rest).build();
        stub.expect(org.springframework.test.web.client.match.MockRestRequestMatchers
                        .requestTo("http://python.fixture/api/ai/intent/match"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess("""
                        {"success":true,"data":{"userInput":"这个客户的量给我弄一下","matchMethod":"LLM",
                        "requiresConfirmation":true,"confidence":0.0,"topCandidates":[
                          {"intentCode":"ORDER_LIST","intentName":"订单列表","confidence":0.12},
                          {"intentCode":"CUSTOMER_PURCHASE_HISTORY","intentName":"客户购买历史","confidence":0.07},
                          {"intentCode":"CUSTOMER_LIST","intentName":"客户列表","confidence":0.03}],
                        "timingMs":{"decisionNone":1,"decisionClarify":1,"fallbackHop":1,"fallbackClarifyP":961,
                          "purposeConfirmationOnly":1,"decisionMultiChoiceOnly":1,
                          "requestPurposeUnresolved":1,"purposeUnresolvedButtons":1},
                        "decisionTrace":{"decisionAttempts":[{"choice":"__NONE__","selectedIntent":null}]}}}
                        """, MediaType.APPLICATION_JSON));
        // OrdinaryEntryPipeline delegates a request with no previous turns to the 8-argument fixture.
        when(h.recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                any(), any())).thenAnswer(call -> python.match(
                        PythonIntentMatchRequest.builder().factoryId(FACTORY).query(call.getArgument(0)).build()));

        var orchestrator = h.ordinary();
        var pipeline = OrdinaryEntryPipeline.pipeline(orchestrator);
        try {
            var facade = new IntentExecutorServiceImpl(orchestrator, pipeline, null, null);
            ReflectionTestUtils.setField(facade, "streamTurnCollector", new StreamTurnCollector(pipeline, orchestrator));
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-token")).thenReturn(USER);
            when(jwt.getRoleFromToken("test-token")).thenReturn(ROLE);
            var mvc = MockMvcBuilders.standaloneSetup(
                    new AIIntentConfigController(h.recognizer, facade, null, null, null, jwt, h.configService))
                    .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                            new MappingJackson2HttpMessageConverter(HTTP_JSON)).build();

            JsonNode clarification = sendHttp(mvc, entry, CUSTOMER_QUESTION, null);
            assertThat(clarification.path("status").asText()).as(clarification.toString())
                    .isEqualTo("NEED_CLARIFICATION");
            List<String> buttons = new ArrayList<>();
            clarification.path("suggestedActions").forEach(action -> {
                if ("SELECT_INTENT".equals(action.path("actionCode").asText())) {
                    buttons.add(action.path("parameters").path("intentCode").asText());
                }
            });
            assertThat(buttons).containsExactly(first, HISTORY);
            String session = clarification.path("sessionId").asText();
            assertThat(session).isNotBlank();
            assertThat(h.sessions.get(session).getCandidates()).extracting(ConversationSession.CandidateIntent::getIntentCode)
                    .containsExactly(first, HISTORY);
            clearInvocations(h.recognizer);

            JsonNode picked = sendHttp(mvc, entry, "1", session);
            assertThat(picked.path("intentCode").asText()).as(picked.toString()).isEqualTo(first);
            assertThat(picked.path("status").asText()).as(picked.toString()).isEqualTo("SUCCESS");
            assertThat(h.sessions.get(session).getStatus()).isEqualTo(ConversationSession.SessionStatus.COMPLETED);
            assertThat(recognitionCalls(h)).isEmpty();
            stub.verify();
        } finally {
            pipeline.destroy();
        }
    }

    // 两条 HTTP 路径共用真实澄清、分发、工具和客户服务，模型和存储边界用固定测试数据。
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource({
            "ORDINARY,这个客户", "SSE,这个客户",
            "ORDINARY,回归客户食品店", "SSE,回归客户食品店",
            "ORDINARY,test-customer-42", "SSE,test-customer-42",
            "ORDINARY,''", "SSE,''",
            "ORDINARY,同名客户", "ORDINARY,foreign-customer", "SSE,回归客户"
    })
    void customerHistoryChoiceUsesBothHttpEntries(Entry entry, String reference) throws Exception {
        var fixture = new CustomerHistoryFixture();
        boolean resolved = CUSTOMER_ID.equals(reference) || CUSTOMER_NAME.equals(reference);
        String question = resolved ? "查" + reference + "的购买历史" : CUSTOMER_QUESTION;
        Harness h = new Harness(entry, fixture.tool, question, reference);
        IntentExecutionOrchestrator orchestrator = h.ordinary();
        SseStreamingService pipeline = OrdinaryEntryPipeline.pipeline(orchestrator);
        try {
            IntentExecutorServiceImpl facade = new IntentExecutorServiceImpl(orchestrator, pipeline, null, null);
            ReflectionTestUtils.setField(facade, "streamTurnCollector", new StreamTurnCollector(pipeline, orchestrator));
            JwtUtil jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-token")).thenReturn(USER);
            when(jwt.getRoleFromToken("test-token")).thenReturn(ROLE);
            MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new AIIntentConfigController(h.recognizer, facade, null, null, null, jwt, h.configService))
                    .setMessageConverters(new StringHttpMessageConverter(StandardCharsets.UTF_8),
                            new MappingJackson2HttpMessageConverter(HTTP_JSON))
                    .build();
            JsonNode clarification = sendHttp(mvc, entry, question, null);
            assertThat(clarification.path("status").asText()).as(clarification.toString()).isEqualTo("NEED_CLARIFICATION");
            String session = clarification.path("sessionId").asText();
            assertThat(session).isNotBlank();
            assertThat(h.sessions.get(session).getCandidates())
                    .extracting(ConversationSession.CandidateIntent::getIntentCode).containsExactly(HISTORY, READ);

            JsonNode picked = sendHttp(mvc, entry, "1", session);
            assertThat(picked.path("intentCode").asText()).as(picked.toString()).isEqualTo(HISTORY);
            assertThat(picked.toString()).doesNotContain("执行过程中出现异常");
            if (resolved) {
                assertThat(picked.path("status").asText()).as(picked.toString()).isEqualTo("SUCCESS");
                JsonNode data = picked.path("resultData");
                assertThat(data.path("customerId").asText()).isEqualTo(CUSTOMER_ID);
                assertThat(data.path("purchaseHistory").path(0).path("orderNumber").asText()).isEqualTo("SO-HISTORY-42");
                assertThat(data.path("purchaseHistory").path(0).path("quantity").asInt()).isEqualTo(17);
                verify(fixture.ledger).customerPurchaseHistory(FACTORY, CUSTOMER_ID);
            } else {
                assertThat(picked.path("status").asText()).as(picked.toString()).isEqualTo("NEED_MORE_INFO");
                assertThat(picked.path("message").asText()).contains("要查哪个客户？")
                        .doesNotContain("foreign-customer", "不可见客户");
                if ("同名客户".equals(reference)) {
                    assertThat(picked.path("message").asText()).contains("duplicate-1", "duplicate-2");
                } else {
                    assertThat(picked.path("message").asText()).contains(CUSTOMER_NAME);
                }
                assertThat(picked.path("resultData").has("purchaseHistory")).isFalse();
                verifyNoInteractions(fixture.ledger);
            }
        } finally {
            pipeline.destroy();
        }
    }

    @Test
    void serviceStillReportsAnUnknownCustomer() {
        var fixture = new CustomerHistoryFixture();
        assertThatThrownBy(() -> fixture.customers.getCustomerPurchaseHistory(FACTORY, "foreign-customer"))
                .isInstanceOf(EntityNotFoundException.class)
                .hasMessageContaining("Customer not found with id: foreign-customer");
        verifyNoInteractions(fixture.ledger);
    }

    private static final ObjectMapper HTTP_JSON = new ObjectMapper().findAndRegisterModules();

    private static JsonNode sendHttp(MockMvc mvc, Entry entry, String text, String session) throws Exception {
        String url = "/api/mobile/" + FACTORY + "/ai-intents/execute";
        var body = HTTP_JSON.createObjectNode().put("userInput", text).put("mode", "READ");
        if (session != null) body.put("sessionId", session);
        var requestBuilder = post(entry == Entry.SSE ? url + "/stream" : url)
                .header("Authorization", "Bearer test-token")
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE))
                .contentType(MediaType.APPLICATION_JSON).content(body.toString());
        var initial = mvc.perform(requestBuilder).andExpect(status().isOk());
        if (entry == Entry.ORDINARY) {
            return HTTP_JSON.readTree(initial.andReturn().getResponse()
                    .getContentAsString(StandardCharsets.UTF_8)).path("data");
        }
        var pending = initial.andExpect(request().asyncStarted()).andReturn();
        pending.getAsyncResult(5000);
        String events = mvc.perform(asyncDispatch(pending)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var result = java.util.regex.Pattern.compile("(?m)^event:result\\Rdata:(.+)$").matcher(events);
        assertThat(result.find()).as(events).isTrue();
        return HTTP_JSON.readTree(result.group(1));
    }

    private static final class CustomerHistoryFixture {
        final CustomerServiceImpl customers;
        final CounterpartyLedgerSummaryService ledger = mock(CounterpartyLedgerSummaryService.class);
        final CustomerPurchaseHistoryTool tool = new CustomerPurchaseHistoryTool();

        CustomerHistoryFixture() {
            CustomerRepository repository = mock(CustomerRepository.class);
            Customer sample = customer(CUSTOMER_ID, CUSTOMER_NAME);
            List<Customer> local = List.of(sample, customer("duplicate-1", "同名客户"),
                    customer("duplicate-2", "同名客户"));
            for (Customer customer : local) {
                when(repository.findByIdAndFactoryId(customer.getId(), FACTORY)).thenReturn(Optional.of(customer));
            }
            when(repository.findByIdAndFactoryId("foreign-customer", "F-OTHER"))
                    .thenReturn(Optional.of(customer("foreign-customer", "不可见客户")));
            when(repository.searchByFiltersPaged(eq(FACTORY), eq(null), eq(null), eq(null), eq(null), any()))
                    .thenReturn(new PageImpl<>(local));
            customers = new CustomerServiceImpl(repository, new CustomerMapper(), null);
            var customerScopes = mock(com.cretas.aims.security.DataScopeResolver.class);
            when(customerScopes.resolve(USER)).thenReturn(com.cretas.aims.security.DataScopeContext.builder()
                    .factoryId(FACTORY).userId(USER).roleCode(ROLE).scope(com.cretas.aims.entity.enums.DataScope.ALL).build());
            ReflectionTestUtils.setField(customers, "dataScopeResolver", customerScopes);
            ReflectionTestUtils.setField(customers, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(customerScopes, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
            ReflectionTestUtils.setField(customers, "ledgerSummaryService", ledger);
            when(ledger.customerPurchaseHistory(FACTORY, CUSTOMER_ID)).thenReturn(List.of(
                    Map.of("orderNumber", "SO-HISTORY-42", "productName", "回归样品", "quantity", 17, "unit", "kg")));
            FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
            when(directory.findCustomerRows(FACTORY)).thenReturn(local.stream()
                    .map(c -> new Object[]{c.getId(), c.getName(), null, null, null, null, true}).toList());
            ReflectionTestUtils.setField(tool, "objectMapper", HTTP_JSON);
            ReflectionTestUtils.setField(tool, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(
                    customerScopes, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
            ReflectionTestUtils.setField(tool, "customerService", customers);
            ReflectionTestUtils.setField(tool, "entityResolver", new FactoryEntityResolver(directory, null));
        }

        private static Customer customer(String id, String name) {
            Customer customer = new Customer();
            customer.setId(id);
            customer.setName(name);
            return customer;
        }
    }

    /** 识别被调用的原话 (不论哪个重载)。 */
    private static List<String> recognitionCalls(Harness h) {
        return org.mockito.Mockito.mockingDetails(h.recognizer).getInvocations().stream()
                .filter(i -> "recognizeIntentWithConfidence".equals(i.getMethod().getName()))
                .map(i -> String.valueOf((Object) i.getArgument(0)))
                .toList();
    }

    // ------------------------------------------------------------------ harness

    private static final class Harness {
        final Entry entry;
        final Map<String, ConversationSession> sessions = new LinkedHashMap<>();
        final AIIntentService recognizer = mock(AIIntentService.class);
        final IntentConfigManagementService configService = mock(IntentConfigManagementService.class);
        final IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        final WriteConversationAdmission admission = mock(WriteConversationAdmission.class);
        final SemanticCacheService semanticCache = mock(SemanticCacheService.class);
        final IntentKnowledgeBase knowledgeBase = mock(IntentKnowledgeBase.class);
        final ToolDispatchService toolDispatch;
        final ToolRegistry toolRegistry = mock(ToolRegistry.class);
        final DynamicToolSelectionService dynamic = mock(DynamicToolSelectionService.class);
        final ConversationServiceImpl conversations;
        final ConversationSessionRepository repo;
        final ClarificationCandidateService candidates;
        final List<Object[]> events = new ArrayList<>();
        String lastExecutedInput;

        Harness(Entry entry) {
            this(entry, null, QUESTION, null);
        }

        Harness(Entry entry, CustomerPurchaseHistoryTool historyTool, String question, String reference) {
            this.entry = entry;
            String firstIntent = historyTool == null ? WRITE : HISTORY;
            String firstName = historyTool == null ? "完成工序" : "客户购买历史";
            String firstCategory = historyTool == null ? "PRODUCTION" : "QUERY";
            String firstToolName = historyTool == null ? "work_process_task_complete" : historyTool.getToolName();
            toolDispatch = historyTool == null ? mock(ToolDispatchService.class) : historyDispatch(question, reference);
            repo = inMemory();
            conversations = new ConversationServiceImpl(repo, mock(AIIntentConfigRepository.class), null,
                    mock(DashScopeClient.class));
            ReflectionTestUtils.setField(conversations, "writeConversationAdmission", admission);
            ReflectionTestUtils.setField(conversations, "maxRounds", 5);
            ReflectionTestUtils.setField(conversations, "timeoutMinutes", 10);
            ReflectionTestUtils.setField(conversations, "confidenceThreshold", 0.7);
            IntentAccessModeFilter accessModeFilter = mock(IntentAccessModeFilter.class);
            when(accessModeFilter.isWriteIntent(any(AIIntentConfig.class))).thenReturn(false);
            FrontlineAiWriteGrantService grants = mock(FrontlineAiWriteGrantService.class);
            when(grants.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
            // 候选与执行用同一个工具注册表 (原来给候选的是一个空注册表: 写意图的工具「没注册」,
            // #1747 L2 之后这种按钮不再出)。本测试不测权限: 工具判定链一律放行, 工具开关开着。
            ToolPermissionChain allowAll = mock(ToolPermissionChain.class);
            when(allowAll.denyReason(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
            when(toolRegistry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
            candidates = new ClarificationCandidateService(configService, permissionGate, accessModeFilter,
                    new WriteGuardService(), grants, toolRegistry, allowAll);
            when(configService.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
            for (String[] c : new String[][]{{firstIntent, firstName, firstCategory}, {READ, "库存报表", "QUERY"}}) {
                AIIntentConfig config = AIIntentConfig.builder().intentCode(c[0]).intentName(c[1]).intentCategory(c[2])
                        .businessType("COMMON").sensitivityLevel("LOW").requiredPermission("any:read")
                        .toolName(firstIntent.equals(c[0]) ? firstToolName : null).build();
                config.setIsActive(true);
                when(configService.getIntentByCode(FACTORY, c[0])).thenReturn(Optional.of(config));
                when(recognizer.getIntentByCode(FACTORY, c[0])).thenReturn(Optional.of(config));
                when(admission.resolveForChoice(FACTORY, c[0])).thenReturn(Optional.of(config));
                when(recognizer.hasPermission(c[0], ROLE)).thenReturn(true);
                when(permissionGate.check(org.mockito.ArgumentMatchers.argThat(
                        i -> i != null && c[0].equals(i.getIntentCode())), eq(USER), eq(ROLE)))
                        .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
            }
            // SSE 选中后走到工具分发: W0 写确认在分发里 (普通入口在编排器里), 这里只记下它收到的请求
            if (historyTool != null) {
                when(toolRegistry.getExecutor(firstToolName)).thenReturn(Optional.of(historyTool));
            } else {
                ToolExecutor tool = mock(ToolExecutor.class);
                when(tool.getToolName()).thenReturn(firstToolName);
                when(toolRegistry.getExecutor(firstToolName)).thenReturn(Optional.of(tool));
                when(toolDispatch.executeWithTool(any(), anyString(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                    IntentExecuteRequest seen = inv.getArgument(2);
                    lastExecutedInput = seen.getUserInput();
                    return IntentExecuteResponse.builder().intentRecognized(true).intentCode(WRITE)
                            .status("WRITE_CONFIRM_REQUIRED").build();
                });
            }
            when(semanticCache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));
            when(knowledgeBase.detectQuestionType(anyString()))
                    .thenReturn(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND);
            // 识别 (Luna 决策) 判歧义: 两个候选、需要确认
            IntentMatchResult ambiguous = IntentMatchResult.builder()
                    .bestMatch(configService.getIntentByCode(FACTORY, firstIntent).orElseThrow())
                    .topCandidates(List.of(
                            IntentMatchResult.CandidateIntent.builder().intentCode(firstIntent).intentName(firstName)
                                    .confidence(0.5).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode(READ).intentName("库存报表")
                                    .confidence(0.4).build()))
                    .confidence(0.5).matchMethod(IntentMatchResult.MatchMethod.LLM)
                    .requiresConfirmation(true)
                    .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                    .userInput(question).build();
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any())).thenReturn(ambiguous);
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any(), any())).thenReturn(ambiguous);
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any(), any(), any())).thenReturn(ambiguous);
        }

        private ToolDispatchService historyDispatch(String question, String reference) {
            ParameterExtractionLearningService extraction = mock(ParameterExtractionLearningService.class);
            when(extraction.extractWithLearnedRules(eq(FACTORY), eq(HISTORY), eq(question), eq(List.of("customerId"))))
                    .thenReturn(reference.isBlank() ? Map.of() : Map.of("customerId", reference));
            var dispatch = new ToolDispatchService(toolRegistry, HTTP_JSON, mock(DashScopeClient.class),
                    mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                    mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                    mock(ToolResultValidatorService.class), extraction);
            ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", admission);
            ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
            when(rbac.check(any(), any())).thenReturn(ToolRbacEnforcer.Decision.allow());
            ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
            ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
            return dispatch;
        }

        IntentExecuteResponse send(String input, String sessionId) throws Exception {
            IntentExecuteRequest request = IntentExecuteRequest.builder().userInput(input).sessionId(sessionId).build();
            try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE))) {
                if (entry == Entry.ORDINARY) {
                    IntentExecuteResponse response = OrdinaryEntryPipeline.execute(ordinary(), FACTORY, request, USER, ROLE);
                    lastExecutedInput = request.getUserInput();
                    return response;
                }
                events.clear();
                SseStreamingService sse = sse();
                ReflectionTestUtils.invokeMethod(sse, "executeStreamAsync", mock(SseEmitter.class), FACTORY,
                        request, USER, ROLE, new F006BossQuestionClient.Cancellation());
            }
            return events.stream().filter(e -> "result".equals(e[0]))
                    .map(e -> (IntentExecuteResponse) e[1]).reduce((a, b) -> b)
                    .orElseThrow(() -> new AssertionError("no SSE result; events="
                            + events.stream().map(e -> e[0] + "=" + e[1]).toList()));
        }

        private IntentExecutionOrchestrator ordinary() {
            IntentExecutionOrchestrator orchestrator = new IntentExecutionOrchestrator(
                    recognizer, mock(IntentSemanticsParser.class), semanticCache,
                    mock(RuleEngineService.class), conversations, mock(ConversationMemoryService.class),
                    new ObjectMapper(), mock(DashScopeClient.class), mock(DashScopeConfig.class),
                    knowledgeBase, mock(AIAnalysisResultRepository.class), toolRegistry,
                    mock(AnalysisRouterService.class), mock(ComplexityRouter.class), mock(AgentOrchestrator.class),
                    mock(AgenticRAGRouterService.class), mock(ResultValidatorService.class), toolDispatch,
                    mock(DynamicToolSelectionService.class), mock(QueryPreprocessorService.class));
            ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);
            ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission", admission);
            ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());
            ReflectionTestUtils.setField(orchestrator, "configService", configService);
            ReflectionTestUtils.setField(orchestrator, "clarificationCandidateService", candidates);
            BusinessTypeGate businessTypeGate = mock(BusinessTypeGate.class);
            when(businessTypeGate.check(anyString(), any())).thenReturn(Optional.empty());
            ReflectionTestUtils.setField(orchestrator, "businessTypeGate", businessTypeGate);
            OrchestratorPriceViewTestSupport.callerSeesAllAmounts(orchestrator);
            FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);
            return orchestrator;
        }

        private SseStreamingService sse() throws Exception {
            return sse(false);
        }

        private SseStreamingService sse(boolean sendEvents) throws Exception {
            FactoryRepository factories = mock(FactoryRepository.class);
            Factory factory = new Factory();
            factory.setId(FACTORY);
            factory.setType(FactoryType.FACTORY);
            factory.setIsActive(true);
            when(factories.findById(anyString())).thenReturn(Optional.of(factory));
            SseStreamingService sse = spy(new SseStreamingService(
                    recognizer, semanticCache, knowledgeBase, mock(AnalysisRouterService.class), HTTP_JSON,
                    toolRegistry, toolDispatch, dynamic,
                    mock(DashScopeClient.class), mock(DashScopeConfig.class)));
            ReflectionTestUtils.setField(sse, "factoryCapabilityPackRoutingPolicy", new FactoryCapabilityPackRoutingPolicy(
                    factories, new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false));
            FactoryAnalysisTestMetadata.bindNamedFactories(sse);
            ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
            ReflectionTestUtils.setField(sse, "clarificationCandidateService", candidates);
            ReflectionTestUtils.setField(sse, "conversationService", conversations);
            ReflectionTestUtils.setField(sse, "writeConversationAdmission", admission);
            doAnswer(invocation -> {
                if (sendEvents) {
                    invocation.callRealMethod();
                }
                events.add(new Object[]{invocation.getArgument(1), invocation.getArgument(2)});
                return null;
            }).when(sse).sendSseEvent(any(), anyString(), any());
            return sse;
        }

        private ConversationSessionRepository inMemory() {
            ConversationSessionRepository repo = mock(ConversationSessionRepository.class);
            when(repo.save(any(ConversationSession.class))).thenAnswer(inv -> {
                ConversationSession s = inv.getArgument(0);
                if (s.getSessionId() == null) s.setSessionId(UUID.randomUUID().toString());
                if (s.getLastActiveAt() == null) s.setLastActiveAt(LocalDateTime.now());
                sessions.put(s.getSessionId(), s);
                return s;
            });
            when(repo.findBySessionIdAndFactoryIdAndUserId(anyString(), anyString(), anyLong()))
                    .thenAnswer(inv -> Optional.ofNullable(sessions.get((String) inv.getArgument(0)))
                            .filter(s -> s.getFactoryId().equals(inv.getArgument(1))
                                    && s.getUserId().equals(inv.getArgument(2))));
            return repo;
        }
    }
}
