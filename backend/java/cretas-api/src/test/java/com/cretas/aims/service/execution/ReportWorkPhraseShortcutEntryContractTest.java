package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.repository.AIAnalysisResultRepository;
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
import com.cretas.aims.service.QueryPreprocessorService;
import com.cretas.aims.service.ResultValidatorService;
import com.cretas.aims.service.RuleEngineService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.impl.ConversationServiceImpl;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** 两个产品入口都将原话交给同一识别链。 */
@DisplayName("短语命中与决策结果的入口一致性")
class ReportWorkPhraseShortcutEntryContractTest {

    enum Entry { ORDINARY, SSE }

    private static final String FACTORY = "F006";
    private static final long USER = 1707L;
    private static final String ROLE = "viewer";
    private static final String PHRASE_INTENT = "WORK_PROCESS_TASK_COMPLETE";
    private static final String DECISION_INTENT = "REPORT_PRODUCTION";

    @ParameterizedTest(name = "{0}: 「{1}」")
    @CsvSource({
            "ORDINARY,我要报工，产量100", "SSE,我要报工，产量100",
            "ORDINARY,我要报工", "SSE,我要报工",
            "ORDINARY,我想报工，做了100斤", "SSE,我想报工，做了100斤",
            "ORDINARY,报工，产量100", "SSE,报工，产量100"})
    @DisplayName("短语命中后，两入口都以决策结果为准")
    void reportWorkPhraseReachesRecognitionOnBothEntries(Entry entry, String input) throws Exception {
        Harness h = new Harness(entry);
        String code = h.knowledgeBase.matchPhrase(input, "FACTORY").orElseThrow();
        assertThat(code).as("前提: 这句话在短语表里 (读数来源: 真实 IntentKnowledgeBase)").isEqualTo(PHRASE_INTENT);

        h.send(input);

        assertThat(h.executedIntents).as("阳性对照: 工具分发真的被调用了").hasSize(1);
        assertThat(h.executedIntents).containsExactly(DECISION_INTENT);
        assertThat(h.recognitionCalls()).containsExactly(input);
    }

    @ParameterizedTest(name = "{0}: 否定/改口的报工句「{1}」不被新短语抢走")
    @CsvSource({
            "SSE,我要报工，不对，不要报了", "SSE,我不想报工产量100了", "SSE,我要报工吗", "SSE,我要报工，别提交",
            "ORDINARY,我要报工，不对，不要报了", "ORDINARY,我不想报工产量100了", "ORDINARY,我要报工吗"})
    @DisplayName("阴性对照: 含新短语的否定 / 疑问句, 真实否决闸 + 整句收窄后都不走快捷通道, 交给识别管线")
    void negatedReportWorkIsLeftToRecognition(Entry entry, String input) throws Exception {
        Harness h = new Harness(entry, true);
        // 前提 (读数来源: 真实知识库): 若不收窄整句, 这句话会命中新短语 —— 守的是「含新短语」的句子
        assertThat(h.knowledgeBase.matchPhrase(input, "FACTORY").orElse("(无)")).isNotEqualTo(PHRASE_INTENT);

        h.send(input);

        assertThat(h.executedIntents).as("没被短语抢成直接执行").doesNotContain(PHRASE_INTENT);
        if (entry == Entry.SSE) {
            assertThat(h.recognitionCalls()).as("没被短语抢 → 交给识别 (阳性对照)").containsExactly(input);
        } else {
            assertThat(h.ordinaryResponse == null || !"WRITE_CONFIRM_REQUIRED".equals(h.ordinaryResponse.getStatus()))
                    .as("普通入口没有把否定句当成报工确认").isTrue();
        }
    }

    @ParameterizedTest(name = "查询类说法「{0}」仍不是报工")
    @CsvSource({"报产量100", "报工情况", "报工查询", "查看报工记录", "报工详情", "报工产量统计", "查看报工产量",
            "上周报工产量", "我要报工记录", "我想报工的明细", "我要报工情况", "报工产量多少"})
    @DisplayName("阴性对照: 报产量 (产量查询) / 报工情况 / 报工记录 这些查询说法不被新短语抢成「完成工序」")
    void queryPhrasesAreNotStolenByReportWork(String input) {
        IntentKnowledgeBase kb = new IntentKnowledgeBase();
        kb.initDefaults();
        assertThat(kb.matchPhrase(input, "FACTORY").orElse("(无)")).isNotEqualTo(PHRASE_INTENT);
    }

    @ParameterizedTest
    @CsvSource({"ORDINARY", "SSE"})
    void negatedWriteCannotReachDispatchEvenWhenTheModelSelectsIt(Entry entry) throws Exception {
        Harness h = new Harness(entry, true);
        AIIntentConfig write = h.recognizer.getIntentByCode(FACTORY, PHRASE_INTENT).orElseThrow();
        write.setSensitivityLevel("HIGH");
        String input = "别开始生产了";
        assertThat(h.preprocessor.detectNegationVeto(input, h.knowledgeBase))
                .isEqualTo(QueryPreprocessorService.NegationKind.VETO_WRITE);
        IntentMatchResult selectedWrite = IntentMatchResult.builder().bestMatch(write).confidence(0.98)
                .requiresConfirmation(false).matchMethod(IntentMatchResult.MatchMethod.LLM).build();
        when(h.recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                any(), any())).thenReturn(selectedWrite);
        when(h.recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                any(), any(), any())).thenReturn(selectedWrite);
        when(h.recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                any(), any(), any(), any())).thenReturn(selectedWrite);

        h.send(input);

        assertThat(h.recognitionCalls()).containsExactly(input);
        assertThat(h.executedIntents).isEmpty();
        if (entry == Entry.ORDINARY) {
            assertThat(h.ordinaryResponse.getStatus()).isEqualTo("NEED_CLARIFICATION");
        } else {
            assertThat(h.streamResponse.getStatus()).isEqualTo("NEED_CLARIFICATION");
        }
    }

    // ------------------------------------------------------------------ harness

    private static final class Harness {
        final Entry entry;
        final AIIntentService recognizer = mock(AIIntentService.class);
        final IntentConfigManagementService configService = mock(IntentConfigManagementService.class);
        final IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        final SemanticCacheService semanticCache = mock(SemanticCacheService.class);
        final IntentKnowledgeBase knowledgeBase = new IntentKnowledgeBase();
        final QueryPreprocessorService preprocessor;
        final ToolDispatchService toolDispatch = mock(ToolDispatchService.class);
        final ToolRegistry toolRegistry = mock(ToolRegistry.class);
        final ConversationServiceImpl conversations;
        final List<String> executedIntents = new ArrayList<>();
        IntentExecuteResponse ordinaryResponse;
        IntentExecuteResponse streamResponse;

        Harness(Entry entry) {
            this(entry, false);
        }

        /** realVeto=true: 用真实的否定否决闸 (QueryPreprocessorServiceImpl), 不是桩 —— 删掉闸要红。 */
        Harness(Entry entry, boolean realVeto) {
            this.entry = entry;
            this.preprocessor = realVeto
                    ? new com.cretas.aims.service.impl.QueryPreprocessorServiceImpl(
                            new com.cretas.aims.config.TimeNormalizationRules(),
                            new com.cretas.aims.config.ColloquialMappings(), null, null, new ObjectMapper(), null, null)
                    : mock(QueryPreprocessorService.class);
            knowledgeBase.initDefaults();
            conversations = new ConversationServiceImpl(mock(ConversationSessionRepository.class),
                    mock(AIIntentConfigRepository.class), null, mock(DashScopeClient.class));
            org.springframework.test.util.ReflectionTestUtils.setField(conversations, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
            ReflectionTestUtils.setField(conversations, "maxRounds", 5);
            ReflectionTestUtils.setField(conversations, "timeoutMinutes", 10);
            ReflectionTestUtils.setField(conversations, "confidenceThreshold", 0.7);
            when(configService.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
            if (!realVeto) {
                when(preprocessor.detectNegationVeto(anyString(), any()))
                        .thenReturn(QueryPreprocessorService.NegationKind.NONE);
            }
            AIIntentConfig phrase = null;
            AIIntentConfig decision = null;
            for (String[] c : new String[][]{{PHRASE_INTENT, "完成工序", "work_process_task_complete"},
                    {DECISION_INTENT, "生产报表", "report_production"}}) {
                AIIntentConfig config = AIIntentConfig.builder().intentCode(c[0]).intentName(c[1])
                        .intentCategory("QUERY").businessType("COMMON").sensitivityLevel("LOW")
                        .requiredPermission("any:read").toolName(c[2]).build();
                config.setIsActive(true);
                when(configService.getIntentByCode(FACTORY, c[0])).thenReturn(Optional.of(config));
                when(recognizer.getIntentByCode(FACTORY, c[0])).thenReturn(Optional.of(config));
                when(recognizer.getIntentByCode(c[0])).thenReturn(Optional.of(config));
                when(recognizer.hasPermission(c[0], ROLE)).thenReturn(true);
                when(permissionGate.check(org.mockito.ArgumentMatchers.argThat(
                        i -> i != null && c[0].equals(i.getIntentCode())), org.mockito.ArgumentMatchers.eq(USER),
                        org.mockito.ArgumentMatchers.eq(ROLE)))
                        .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
                ToolExecutor tool = mock(ToolExecutor.class);
                when(tool.getToolName()).thenReturn(c[2]);
                when(toolRegistry.getExecutor(c[2])).thenReturn(Optional.of(tool));
                if (DECISION_INTENT.equals(c[0])) decision = config;
            }
            when(toolDispatch.executeWithTool(any(), anyString(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                AIIntentConfig seen = inv.getArgument(3);
                executedIntents.add(seen.getIntentCode());
                return IntentExecuteResponse.builder().intentRecognized(true).intentCode(seen.getIntentCode())
                        .status("SUCCESS").build();
            });
            when(semanticCache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));
            // 决策层 (Python/Luna) 对「库存」类话的分歧答案: 原料批次查询
            IntentMatchResult decisionAnswer = IntentMatchResult.builder().bestMatch(decision)
                    .confidence(0.8).matchMethod(IntentMatchResult.MatchMethod.LLM)
                    .requiresConfirmation(false)
                    .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any())).thenReturn(decisionAnswer);
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any(), any())).thenReturn(decisionAnswer);
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any(), any(), any())).thenReturn(decisionAnswer);
        }

        List<String> recognitionCalls() {
            return org.mockito.Mockito.mockingDetails(recognizer).getInvocations().stream()
                    .filter(i -> "recognizeIntentWithConfidence".equals(i.getMethod().getName()))
                    .map(i -> String.valueOf((Object) i.getArgument(0)))
                    .toList();
        }

        void send(String input) throws Exception {
            IntentExecuteRequest request = IntentExecuteRequest.builder().userInput(input).build();
            try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE))) {
                if (entry == Entry.ORDINARY) {
                    ordinaryResponse = OrdinaryEntryPipeline.execute(ordinary(), FACTORY, request, USER, ROLE);
                    return;
                }
                ReflectionTestUtils.invokeMethod(sse(), "executeStreamAsync", mock(SseEmitter.class), FACTORY,
                        request, USER, ROLE, new F006BossQuestionClient.Cancellation());
            }
        }

        private IntentExecutionOrchestrator ordinary() {
            IntentExecutionOrchestrator orchestrator = new IntentExecutionOrchestrator(
                    recognizer, mock(IntentSemanticsParser.class), semanticCache,
                    mock(RuleEngineService.class), conversations, mock(ConversationMemoryService.class),
                    new ObjectMapper(), mock(DashScopeClient.class), mock(DashScopeConfig.class),
                    knowledgeBase, mock(AIAnalysisResultRepository.class), toolRegistry,
                    mock(AnalysisRouterService.class), mock(ComplexityRouter.class), mock(AgentOrchestrator.class),
                    mock(AgenticRAGRouterService.class), mock(ResultValidatorService.class), toolDispatch,
                    mock(DynamicToolSelectionService.class), preprocessor);
            ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", permissionGate);
            ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());
            ReflectionTestUtils.setField(orchestrator, "configService", configService);
            BusinessTypeGate businessTypeGate = mock(BusinessTypeGate.class);
            when(businessTypeGate.check(anyString(), any())).thenReturn(Optional.empty());
            ReflectionTestUtils.setField(orchestrator, "businessTypeGate", businessTypeGate);
            OrchestratorPriceViewTestSupport.callerSeesAllAmounts(orchestrator);
            FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);
            return orchestrator;
        }

        private SseStreamingService sse() throws Exception {
            FactoryRepository factories = mock(FactoryRepository.class);
            Factory factory = new Factory();
            factory.setId(FACTORY);
            factory.setType(FactoryType.FACTORY);
            factory.setIsActive(true);
            when(factories.findById(anyString())).thenReturn(Optional.of(factory));
            SseStreamingService sse = spy(new SseStreamingService(
                    recognizer, semanticCache, knowledgeBase, mock(AnalysisRouterService.class), new ObjectMapper(),
                    toolRegistry, toolDispatch, mock(DynamicToolSelectionService.class),
                    mock(DashScopeClient.class), mock(DashScopeConfig.class)));
            org.springframework.test.util.ReflectionTestUtils.setField(sse, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
            ReflectionTestUtils.setField(sse, "factoryCapabilityPackRoutingPolicy", new FactoryCapabilityPackRoutingPolicy(
                    factories, new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false));
            FactoryAnalysisTestMetadata.bindNamedFactories(sse);
            ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
            ReflectionTestUtils.setField(sse, "conversationService", conversations);
            ReflectionTestUtils.setField(sse, "intentPermissionGate", permissionGate);
            ReflectionTestUtils.setField(sse, "queryPreprocessorService", preprocessor);
            doAnswer(invocation -> {
                if ("result".equals(invocation.getArgument(1))
                        && invocation.getArgument(2) instanceof IntentExecuteResponse response) {
                    streamResponse = response;
                }
                return null;
            }).when(sse).sendSseEvent(any(), anyString(), any());
            return sse;
        }
    }
}
