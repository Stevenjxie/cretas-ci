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
import com.cretas.aims.ai.client.DashScopeClient;
import org.junit.jupiter.params.provider.CsvSource;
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
import static org.mockito.Mockito.times;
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
@DisplayName("WEIMEI-ASK-1212: 一句话几项只读数据在两个入口都合成一条回答; 不合并就回到改动前的按钮; 话术跟语言")
class MultiReadAnswerEntryContractTest {

    /**
     * r3: 用测试元数据登记过业务类型的工厂 (FactoryAnalysisTestMetadata.bindNamedFactories)。原来写的味美真实 id
     * FOOD_0000_001 没登记, 流式入口在识别之前就按「无法确认租户业务类型」停下 (线上业务类型来自工厂表, 不受影响)。
     */
    private static final String F = "F001";
    private static final long USER = 2207L;
    /**
     * 味美线上的意大利语原句 (问题 2)。r2: 原来用的中文原句「10月一共生产了多少批，总产量多少公斤」在默认短语表里命中
     * 「生产了多少批」(PROCESSING_BATCH_LIST, IntentKnowledgeBase 短语表), 下面的前提断言如实变红 (mini 上 11 个红);
     * 线上同一张表也命中它, 但普通入口新一轮不按短语表截走 (只有食品知识短语 / 有在办任务的续轮才查表), 所以线上走到了
     * 决策模型。这里换成短语表里确实没有的原句, 前提断言保持不变。
     */
    private static final String TURN = "Quanti lotti sono stati prodotti in ottobre e quanti kg in totale?";
    private static final String REPORT = "REPORT_PRODUCTION";
    private static final String COUNT = "PRODUCTION_BATCH_COUNT_QUERY";
    private static final String DELETE = "PRODUCTION_BATCH_DELETE";
    private static final String REPORT_ANSWER = "10月总产量 317,273.44 公斤。";
    private static final String COUNT_ANSWER = "10月共生产 96 批。";
    private static final String DAILY = "PRODUCTION_DAILY_OUTPUT_QUERY";
    private static final String DAILY_ANSWER = "10月日均产量 10,234.63 公斤。";

    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private AIIntentService aiIntentService;
    private ToolDispatchService dispatch;
    private ToolExecutor reportTool;
    private ToolExecutor countTool;
    private ToolExecutor deleteTool;
    private ToolExecutor dailyTool;
    private AIIntentConfig daily;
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
        dailyTool = tool("production_daily_output", ToolExecutor.AccessMode.READ);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        for (ToolExecutor t : List.of(reportTool, countTool, deleteTool, dailyTool)) {
            when(toolRegistry.getExecutor(t.getToolName())).thenReturn(Optional.of(t));
            when(toolRegistry.isToolEnabledForFactory(F, t.getToolName())).thenReturn(true);
        }
        report = intent(REPORT, "生产报表", "LOW", "production:read", reportTool);
        count = intent(COUNT, "统计生产批次数", "LOW", "production:read", countTool);
        delete = intent(DELETE, "删除生产批次", "HIGH", "production:read_write", deleteTool);
        daily = intent(DAILY, "日产量", "LOW", "production:read", dailyTool);

        aiIntentService = mock(AIIntentService.class);
        IntentConfigManagementService configs = mock(IntentConfigManagementService.class);
        for (AIIntentConfig c : List.of(report, count, delete, daily)) {
            when(aiIntentService.getIntentByCode(F, c.getIntentCode())).thenReturn(Optional.of(c));
            when(configs.getIntentByCode(F, c.getIntentCode())).thenReturn(Optional.of(c));
        }
        // 别名 / 退役码在本厂配置里登记成只读 (绑到只读工具): 拦住它们的只能是「只认规范、未退役码」那一步,
        // 不是「认不出按写处理」(否则去掉规范化检查的变异照样绿)
        for (String code : List.of("EFFICIENCY_COMPARE_ALIAS", "RESTAURANT_WASTAGE_RATE")) {
            AIIntentConfig readAlias = intent(code, code, "LOW", "production:read", dailyTool);
            when(aiIntentService.getIntentByCode(F, code)).thenReturn(Optional.of(readAlias));
            when(configs.getIntentByCode(F, code)).thenReturn(Optional.of(readAlias));
        }
        when(aiIntentService.hasPermission(anyString(), anyString())).thenReturn(true);
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any())).thenAnswer(inv -> recognize());
        when(aiIntentService.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(),
                any(), any(), any(), anyList(), anyMap())).thenAnswer(inv -> recognize());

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
        doReturn(answer(daily, DAILY_ANSWER)).when(dispatch)
                .executeWithTool(eq(dailyTool), eq(F), any(), any(), any(), any(), any());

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
        var summarizer = new WorkdeskOutputSummarizer(mock(DashScopeClient.class), json);
        ReflectionTestUtils.setField(summarizer, "enabled", true);
        ReflectionTestUtils.setField(summarizer, "maxChars", 800);
        ReflectionTestUtils.setField(orchestrator, "workdeskOutputSummarizer", summarizer);
        FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);

        IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        when(permissionGate.check(any(), eq(USER), eq("factory_super_admin")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        // 按意图码匹配: 执行路径拿到的是配置副本 (AIIntentConfig 没有 equals, eq(report) 只认同一个对象)
        when(permissionGate.check(org.mockito.ArgumentMatchers.argThat(c -> c != null && REPORT.equals(c.getIntentCode())),
                eq(USER), eq("viewer")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(permissionGate.check(org.mockito.ArgumentMatchers.argThat(c -> c != null && COUNT.equals(c.getIntentCode())),
                eq(USER), eq("viewer")))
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
            return header == null ? "zh-CN" : header;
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
    @CsvSource({"/execute,zh-CN", "/execute,en-US", "/execute,it-IT",
            "/execute/stream,zh-CN", "/execute/stream,en-US", "/execute/stream,it-IT"})
    @DisplayName("两项只读: 两个数都在一条回答里, 两个工具各执行一次")
    void bothReadsAreAnsweredInOneReply(String endpoint, String language) throws Exception {
        recognition = multiRead(report, count);
        JsonNode result = httpTurn(endpoint, "factory_super_admin", language);

        assertRecognitionWasAsked();
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("COMPLETED");
        assertThat(result.path("message").asText()).contains(REPORT_ANSWER).contains(COUNT_ANSWER);
        assertThat(result.path("formattedText").asText()).contains(REPORT_ANSWER).contains(COUNT_ANSWER);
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
    @DisplayName("三项只读: 三个数都在一条回答里")
    void threeReadsAreAnsweredInOneReply(String endpoint) throws Exception {
        recognition = multiRead(report, COUNT, DAILY);
        JsonNode result = httpTurn(endpoint, "factory_super_admin", null);

        assertRecognitionWasAsked();
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("COMPLETED");
        assertThat(result.path("message").asText()).contains(REPORT_ANSWER).contains(COUNT_ANSWER).contains(DAILY_ANSWER);
        assertThat(result.path("subResults")).hasSize(3);
    }

    /**
     * r2 (独立审查 F2): 不合并 ⇒ 与改动前完全相同的澄清 (同一份候选按钮), ⛔ 不单独执行 bestMatch。
     * 判定在执行前做完 (全有或全无): 写 / 认不出 / 别名 / 退役 ⇒ 一个工具都不执行。
     */
    @ParameterizedTest
    @ValueSource(strings = {DELETE, "UNKNOWN_READ_X", "EFFICIENCY_COMPARE_ALIAS", "RESTAURANT_WASTAGE_RATE"})
    @DisplayName("组里有写 / 认不出 / 别名 / 退役码 ⇒ 回到改动前的澄清按钮, 一个工具都不执行 (两个入口)")
    void aDeclinedSetFallsBackToThePreChangeButtonsWithoutRunningAnything(String extra) throws Exception {
        for (String endpoint : List.of("/execute", "/execute/stream")) {
            recognition = preChangeClarification();
            JsonNode before = httpTurn(endpoint, "factory_super_admin", null);
            recognition = multiRead(report, extra);
            JsonNode declined = httpTurn(endpoint, "factory_super_admin", null);

            assertRecognitionWasAsked();
            assertThat(declined.path("status").asText()).as(declined.toString()).isEqualTo(before.path("status").asText());
            assertThat(declined.path("message").asText()).isEqualTo(before.path("message").asText())
                    .doesNotContain(REPORT_ANSWER);
            assertThat(declined.path("multiIntentResult").asBoolean(false)).isFalse();
        }
        verify(dispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("一项执行后才知道没答成 (非终态) ⇒ 改出澄清按钮, 已执行的只读不再执行第二次, 不出半个回答")
    void aPartThatDidNotAnswerFallsBackToButtonsAndNothingRunsTwice(String endpoint) throws Exception {
        doReturn(IntentExecuteResponse.builder().intentRecognized(true).intentCode(COUNT).intentName("统计生产批次数")
                .status("FAILED").message("批次统计暂时不可用。").executedAt(LocalDateTime.now()).build())
                .when(dispatch).executeWithTool(eq(countTool), eq(F), any(), any(), any(), any(), any());
        recognition = preChangeClarification();
        JsonNode before = httpTurn(endpoint, "factory_super_admin", null);
        recognition = multiRead(report, count);
        JsonNode result = httpTurn(endpoint, "factory_super_admin", null);

        assertRecognitionWasAsked();
        assertThat(result.path("message").asText()).as(result.toString())
                .isEqualTo(before.path("message").asText())
                .doesNotContain(REPORT_ANSWER).doesNotContain("批次统计暂时不可用");
        assertThat(result.path("status").asText()).isEqualTo(before.path("status").asText());
        assertThat(result.path("multiIntentResult").asBoolean(false)).isFalse();
        verify(dispatch, times(1)).executeWithTool(eq(reportTool), eq(F), any(), any(), any(), any(), any());
        verify(dispatch, times(1)).executeWithTool(eq(countTool), eq(F), any(), any(), any(), any(), any());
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
        recognition = preChangeClarification();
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
                "clarify.notUnderstood")) {
            for (String language : List.of("en-US", "it-IT")) {
                assertThat(OutputMessages.render("chat-read", language, key, "X"))
                        .as(language + " " + key).doesNotContainPattern("\\p{IsHan}");
            }
        }
    }

    /** 识别桩: 记下识别时流式管线有没有打开多项只读作用域 (r2 F1, 生产上 AIIntentServiceImpl 据此声明能力)。 */
    private final List<Boolean> scopeAtRecognition = new java.util.ArrayList<>();

    private IntentMatchResult recognize() {
        scopeAtRecognition.add(MultiReadRecognitionScope.active());
        return recognition;
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute", "/execute/stream"})
    @DisplayName("r2 F1: 两个入口的识别都在多项只读作用域里; 识别结束作用域就关")
    void bothEntriesRecognizeInsideTheMultiReadScope(String endpoint) throws Exception {
        recognition = multiRead(report, count);
        httpTurn(endpoint, "factory_super_admin", null);
        assertThat(scopeAtRecognition).as("本轮输出: %s", lastTurn).isNotEmpty().containsOnly(true);
        assertThat(MultiReadRecognitionScope.active()).isFalse();
    }

    /** 最近一轮的原始输出, 只用于断言失败时说明这一轮停在了哪一步。 */
    private String lastTurn = "";

    private void assertRecognitionWasAsked() {
        long calls = org.mockito.Mockito.mockingDetails(aiIntentService).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("recognizeIntentWithConfidence")
                        && TURN.equals(i.getArgument(0)))
                .count();
        assertThat(calls).as("Python 识别被调用次数; 本轮输出: %s", lastTurn).isGreaterThanOrEqualTo(1);
    }

    private IntentMatchResult multiRead(AIIntentConfig first, AIIntentConfig second) {
        return multiRead(first, second.getIntentCode());
    }

    /** Python 交来的多项只读结果; topCandidates = 改动前那次澄清的候选 (Python r2 原样带上)。 */
    private IntentMatchResult multiRead(AIIntentConfig first, String... extraCodes) {
        List<IntentMatchResult.IntentMatch> extras = new java.util.ArrayList<>();
        for (int i = 0; i < extraCodes.length; i++) {
            extras.add(IntentMatchResult.IntentMatch.builder().intentCode(extraCodes[i]).intentName(extraCodes[i])
                    .confidence(0.86).executionOrder(i + 2).build());
        }
        return IntentMatchResult.builder().userInput(TURN).bestMatch(first).confidence(0.86)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(false)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                .isMultiIntent(true)
                .additionalIntents(extras)
                .executionStrategy(MultiIntentResult.ExecutionStrategy.PARALLEL)
                .topCandidates(preChangeClarification().getTopCandidates())
                .timingMs(Map.of("multiReadExecute", 1L, "multiRead", 1L, "purposeReadOnly", 1L, "decisionLayer", 1L))
                .build();
    }

    /** 改动前 Python 对这句话给的结果: 没有 bestMatch, 两个候选按钮 (线上 corr 6d2baafe 的形状)。 */
    private IntentMatchResult preChangeClarification() {
        return IntentMatchResult.builder().userInput(TURN).confidence(0.0)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                .topCandidates(List.of(
                        IntentMatchResult.CandidateIntent.fromConfig(report, 0.31, 0, List.of(),
                                IntentMatchResult.MatchMethod.LLM),
                        IntentMatchResult.CandidateIntent.fromConfig(count, 0.02, 0, List.of(),
                                IntentMatchResult.MatchMethod.LLM)))
                .timingMs(Map.of("purposeConfirmationOnly", 1L, "decisionLayer", 1L)).build();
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
            lastTurn = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            return json.readTree(result.getResponse().getContentAsByteArray()).path("data");
        }
        result.getAsyncResult(10_000);
        String stream = mvc.perform(asyncDispatch(result)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        lastTurn = stream;
        List<String> lines = stream.lines().toList();
        int event = lines.indexOf("event:result");
        assertThat(event).as(stream).isGreaterThanOrEqualTo(0);
        return json.readTree(lines.get(event + 1).stripLeading().substring("data:".length()));
    }
}
