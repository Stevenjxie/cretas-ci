package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SseStreamingClarificationOptionsContractTest {

    @org.junit.jupiter.api.Test
    void demoDoesNotExecuteOrEchoAnUnverifiedChoice() {
        var intents = mock(AIIntentService.class);
        var executor = mock(com.cretas.aims.service.IntentExecutorService.class);
        var demo = new com.cretas.aims.controller.AIPublicDemoController(intents, executor,
                mock(com.cretas.aims.service.ResultFormatterService.class), mock(com.cretas.aims.service.LinUCBService.class));
        var http = mock(jakarta.servlet.http.HttpServletRequest.class);
        when(http.getRemoteAddr()).thenReturn("127.0.0.1");
        var request = new com.cretas.aims.controller.AIPublicDemoController.DemoExecuteRequest();
        request.setUserInput("inventory");
        when(intents.recognizeIntentWithConfidence(anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt(),
                any(), anyString(), anyString())).thenReturn(heldDecision());
        var response = demo.executeDemo(request, http).getBody().getData();
        verifyNoInteractions(executor);
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getIntentCode()).isNull();
        assertThat(response.getMessage()).doesNotContain("PRIVATE");
    }

    private IntentMatchResult heldDecision() {
        return IntentMatchResult.builder().bestMatch(config("MATERIAL_BATCH_QUERY", "PRIVATE", "inventory:read"))
                .confidence(0.95).requiresConfirmation(false).clarificationQuestion("PRIVATE?")
                .topCandidates(List.of(IntentMatchResult.CandidateIntent.builder()
                        .intentCode("MATERIAL_BATCH_QUERY").intentName("PRIVATE").confidence(0.95).build())).build();
    }

    @org.junit.jupiter.api.Test
    void skillStopsBeforeDynamicSelection() {
        var intents = mock(AIIntentService.class);
        var router = mock(com.cretas.aims.service.ToolRouterService.class);
        var skill = new com.cretas.aims.service.skill.impl.SkillRouterServiceImpl(
                mock(com.cretas.aims.service.skill.SkillRegistry.class),
                mock(com.cretas.aims.service.skill.SkillExecutor.class), intents, router);
        when(intents.recognizeIntentWithConfidence("inventory", 3)).thenReturn(heldDecision());
        var response = skill.processQuery("inventory", FACTORY, "7");
        verifyNoInteractions(router);
        assertThat(response).isInstanceOf(IntentExecuteResponse.class);
        assertThat(((IntentExecuteResponse) response).getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(((IntentExecuteResponse) response).getMessage()).doesNotContain("PRIVATE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"demo", "skill"})
    void readOnlyChoicesUseCanonicalVisibleOptions(String path) {
        boolean demo = path.equals("demo");
        String factory = demo ? "F_DEMO" : FACTORY;
        String role = demo ? "viewer" : "manager";
        var configs = mock(IntentConfigManagementService.class);
        var gate = mock(IntentPermissionGate.class);
        var modes = mock(IntentAccessModeFilter.class);
        var candidates = new ClarificationCandidateService(configs, gate, modes, new WriteGuardService());
        when(configs.resolveBusinessDomain(factory)).thenReturn("FACTORY");
        var options = new ArrayList<IntentMatchResult.CandidateIntent>();
        for (String code : List.of("MATERIAL_BATCH_QUERY", "DENIED_QUERY", "FOREIGN_QUERY",
                "INACTIVE_QUERY", "MATERIAL_BATCH_UPDATE", "PROCESSING_BATCH_LIST")) {
            var config = config(code, "canonical " + code, code.equals("DENIED_QUERY") ? "inventory:read" : null);
            when(configs.hasPermission(factory, code, role)).thenReturn(true);
            config.setFactoryId(code.equals("FOREIGN_QUERY") ? "F999" : factory);
            config.setIsActive(!code.equals("INACTIVE_QUERY"));
            when(configs.getIntentByCode(factory, code)).thenReturn(Optional.of(config));
            when(modes.isWriteIntent(same(config))).thenReturn(code.equals("MATERIAL_BATCH_UPDATE"));
            when(gate.check(same(config), org.mockito.ArgumentMatchers.anyLong(), eq(role)))
                    .thenReturn(code.equals("DENIED_QUERY") ? IntentPermissionGate.PermissionCheck.denied("inventory:read")
                            : IntentPermissionGate.PermissionCheck.allowed());
            options.add(IntentMatchResult.CandidateIntent.builder().intentCode(code)
                    .intentName("PRIVATE " + code).confidence(0.95 - options.size() * 0.05).build());
        }
        var decision = heldDecision().toBuilder().topCandidates(options).build();
        var intents = mock(AIIntentService.class);
        IntentExecuteResponse response;
        if (demo) {
            try (var ignored = DemoConversationScope.openTrusted(-7L, "bound")) {
                for (var unbound : List.of(
                        RecognitionClarification.readOnly(candidates, decision, factory, -7L, role, "other"),
                        RecognitionClarification.readOnly(candidates, decision, factory, -8L, role, "bound"),
                        RecognitionClarification.readOnly(candidates, decision, factory, -7L, "manager", "bound"),
                        RecognitionClarification.readOnly(candidates, decision, "F999", -7L, role, "bound"))) {
                    assertThat(unbound.getSuggestedActions()).extracting(IntentExecuteResponse.SuggestedAction::getActionCode)
                            .containsExactly("REPHRASE");
                }
                verifyNoInteractions(configs, gate);
            }
            var executor = mock(com.cretas.aims.service.IntentExecutorService.class);
            var controller = new com.cretas.aims.controller.AIPublicDemoController(intents, executor,
                    mock(com.cretas.aims.service.ResultFormatterService.class), mock(com.cretas.aims.service.LinUCBService.class));
            ReflectionTestUtils.setField(controller, "candidates", candidates);
            var http = mock(jakarta.servlet.http.HttpServletRequest.class);
            when(http.getRemoteAddr()).thenReturn("127.0.0.2");
            var request = new com.cretas.aims.controller.AIPublicDemoController.DemoExecuteRequest();
            request.setUserInput("inventory");
            when(intents.recognizeIntentWithConfidence(eq("inventory"), eq(factory), eq(1), any(), eq(role), anyString()))
                    .thenReturn(decision);
            response = controller.executeDemo(request, http).getBody().getData();
            verifyNoInteractions(executor);
        } else {
            var router = mock(com.cretas.aims.service.ToolRouterService.class);
            var skill = new com.cretas.aims.service.skill.impl.SkillRouterServiceImpl(
                    mock(com.cretas.aims.service.skill.SkillRegistry.class),
                    mock(com.cretas.aims.service.skill.SkillExecutor.class), intents, router);
            ReflectionTestUtils.setField(skill, "clarificationCandidates", candidates);
            when(intents.recognizeIntentWithConfidence("inventory", 3)).thenReturn(decision);
            try (var ignored = AuthenticatedActor.trustedAsyncScope(
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, factory, role))) {
                response = (IntentExecuteResponse) skill.processQuery("inventory", factory, "7");
            }
            verifyNoInteractions(router);
        }
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getSuggestedActions()).filteredOn(a -> "SELECT_INTENT".equals(a.getActionCode()))
                .extracting(a -> a.getParameters().get("intentCode"))
                .containsExactly("MATERIAL_BATCH_QUERY", "PROCESSING_BATCH_LIST");
        assertThat(response.getMessage()).contains("canonical MATERIAL_BATCH_QUERY", "canonical PROCESSING_BATCH_LIST")
                .doesNotContain("PRIVATE", "DENIED_QUERY", "FOREIGN_QUERY", "INACTIVE_QUERY", "MATERIAL_BATCH_UPDATE");
    }

    @Test
    void questionStopsEvenAllowlistedPackRead() throws Exception {
        SseStreamingServiceFactoryPackRouteContractTest.assertQuestionStopsAllowlistedPackRead();
    }

    @Test
    void toolRouterDoesNotSelectOrExecuteWhenQuestionIsPresent() {
        var router = new com.cretas.aims.service.impl.ToolRouterServiceImpl();
        var client = mock(com.cretas.aims.ai.client.RoutedLlmClient.class);
        var registry = mock(ToolRegistry.class);
        ReflectionTestUtils.setField(router, "enabled", true);
        ReflectionTestUtils.setField(router, "dynamicSelectionEnabled", true);
        ReflectionTestUtils.setField(router, "dashScopeClient", client);
        ReflectionTestUtils.setField(router, "toolRegistry", registry);
        var decision = heldDecision();
        var option = com.cretas.aims.service.ToolRouterService.ToolCandidate.builder().toolName("inventory").build();
        assertThat(router.requiresDynamicSelection(decision)).isFalse();
        var selection = router.selectTools("inventory", decision, List.of(option));
        assertThat(selection.getTools()).isEmpty();
        router.executeToolChain(selection, Map.of());
        verifyNoInteractions(client, registry);
    }

    @ParameterizedTest
    @ValueSource(strings = {"confirmed", "tap", "flagOnly", "stale", "upload", "multi"})
    void streamOnlyExecutesResolvedConfirmation(String scenario) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.STREAM);
        var request = IntentExecuteRequest.builder().userInput("inventory").mode("READ").build();
        var decision = heldDecision().toBuilder().bestMatch(h.readIntent)
                .matchMethod(IntentMatchResult.MatchMethod.LLM)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
        var upload = mock(UploadAnalysisEntryService.class);
        var multi = mock(MultiReadAnswerService.class);
        switch (scenario) {
            case "confirmed", "tap" -> request.setIntentCode(h.readIntent.getIntentCode());
            case "stale" -> request.setIntentCode("REMOVED_QUERY");
            case "upload" -> {
                request.setUploadId(42L);
                when(upload.applies(eq(FACTORY), any())).thenReturn(true);
                when(upload.verify(FACTORY, 42L)).thenReturn(new UploadAnalysisEntryService.Verification(42L, null));
                decision.setBestMatch(config(UploadAnalysisEntryService.CODE, "upload", null));
                assertThat(UploadAnalysisEntryService.choseUpload(decision)).isTrue();
            }
            case "multi" -> {
                decision.setTimingMs(Map.of(MultiReadAnswerService.MARKER, 1L));
                decision.setIsMultiIntent(true);
                decision.setAdditionalIntents(List.of(IntentMatchResult.IntentMatch.builder()
                        .intentCode("REPORT_INVENTORY").confidence(0.8).build()));
                assertThat(MultiReadAnswerService.requested(decision)).isTrue();
            }
        }
        request.setForceExecute(List.of("confirmed", "flagOnly", "stale").contains(scenario));
        h.recognizerAnswers(decision);
        h.build();
        ReflectionTestUtils.setField(h.sse, "uploadAnalysisEntry", upload);
        ReflectionTestUtils.setField(h.sse, "multiReadAnswerService", multi);
        var result = h.send(request);
        boolean selected = List.of("confirmed", "tap").contains(scenario);
        if (selected) {
            assertThat(h.executedIntents).containsExactly(h.readIntent.getIntentCode());
        } else {
            assertThat(h.executedIntents).isEmpty();
            assertThat(result.getStatus()).isEqualTo("NEED_CLARIFICATION");
            verifyNoInteractions(h.llm, h.dynamicTools);
        }
        if ("stale".equals(scenario) || selected) {
            verify(h.recognizer, never()).recognizeIntentWithConfidence(anyString(), anyString(),
                    org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(), any(), any(), any());
        }
        if ("upload".equals(scenario)) verify(upload).verify(FACTORY, 42L);
        verify(upload, never()).stream(any(), any(), any(), any(), any(), any());
        verifyNoInteractions(multi);
    }

    private static final String FACTORY = "F006";

    @ParameterizedTest
    @CsvSource({"false,false,false", "true,false,false", "true,true,false", "false,false,true"})
    void confirmationSseReturnsCanonicalChoicesWithoutToolCalls(boolean purposeHeldWrite, boolean ambiguous, boolean questionOnly) throws Exception {
        AIIntentService aiIntentService = mock(AIIntentService.class);
        SemanticCacheService semanticCache = mock(SemanticCacheService.class);
        IntentKnowledgeBase knowledgeBase = mock(IntentKnowledgeBase.class);
        AnalysisRouterService analysisRouter = mock(AnalysisRouterService.class);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        ToolDispatchService toolDispatch = mock(ToolDispatchService.class);
        DynamicToolSelectionService dynamic = mock(DynamicToolSelectionService.class);
        FactoryRepository factoryRepository = mock(FactoryRepository.class);
        IntentConfigManagementService configService = mock(IntentConfigManagementService.class);
        IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        IntentAccessModeFilter accessModeFilter = mock(IntentAccessModeFilter.class);

        Factory factory = new Factory();
        factory.setId(FACTORY);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factoryRepository.findById(FACTORY)).thenReturn(Optional.of(factory));
        FactoryCapabilityPackRoutingPolicy packPolicy = new FactoryCapabilityPackRoutingPolicy(
                factoryRepository, new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false);

        AIIntentConfig matched = config("MATERIAL_BATCH_QUERY", "当前库存", "inventory:read");
        AIIntentConfig second = config("PROCESSING_BATCH_LIST", "当前生产批次", null);
        AIIntentConfig denied = config("DENIED_QUERY", "DENIED_CANONICAL_SHOULD_NOT_SHOW", "inventory:read");
        AIIntentConfig inactive = config("INACTIVE_QUERY", "INACTIVE_CANONICAL_SHOULD_NOT_SHOW", null);
        inactive.setIsActive(false);
        AIIntentConfig foreign = config("FOREIGN_QUERY", "FOREIGN_CANONICAL_SHOULD_NOT_SHOW", null);
        foreign.setFactoryId("F999");
        AIIntentConfig write = config("MATERIAL_BATCH_UPDATE", "WRITE_CANONICAL_SHOULD_NOT_SHOW", null);
        AIIntentConfig heldWrite = config("PURCHASE_ORDER_APPROVE", "审批采购订单", "procurement:write");
        when(configService.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
        when(configService.getIntentByCode(FACTORY, matched.getIntentCode())).thenReturn(Optional.of(matched));
        when(configService.getIntentByCode(FACTORY, second.getIntentCode())).thenReturn(Optional.of(second));
        when(configService.getIntentByCode(FACTORY, denied.getIntentCode())).thenReturn(Optional.of(denied));
        when(configService.getIntentByCode(FACTORY, inactive.getIntentCode())).thenReturn(Optional.of(inactive));
        when(configService.getIntentByCode(FACTORY, foreign.getIntentCode())).thenReturn(Optional.of(foreign));
        when(configService.getIntentByCode(FACTORY, write.getIntentCode())).thenReturn(Optional.of(write));
        when(configService.getIntentByCode(FACTORY, heldWrite.getIntentCode())).thenReturn(Optional.of(heldWrite));
        when(permissionGate.check(same(matched), eq(7L), eq("manager")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(permissionGate.check(same(denied), eq(7L), eq("manager")))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("inventory:read"));
        when(permissionGate.check(same(heldWrite), eq(7L), eq("manager")))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        when(configService.hasPermission(FACTORY, second.getIntentCode(), "manager")).thenReturn(true);
        when(accessModeFilter.isWriteIntent(any(AIIntentConfig.class))).thenReturn(false);
        when(accessModeFilter.isWriteIntent(same(write))).thenReturn(true);
        when(accessModeFilter.isWriteIntent(same(heldWrite))).thenReturn(true);

        IntentMatchResult match = IntentMatchResult.builder()
                .bestMatch(matched)
                .topCandidates(List.of(
                        IntentMatchResult.CandidateIntent.builder()
                        .intentCode(matched.getIntentCode()).intentName("不可信名称").confidence(0.71).build(),
                        IntentMatchResult.CandidateIntent.builder()
                                .intentCode(second.getIntentCode()).intentName("另一个不可信名称").confidence(0.69).build(),
                        IntentMatchResult.CandidateIntent.builder()
                                .intentCode(denied.getIntentCode()).intentName("DENIED_RAW").confidence(0.68).build(),
                        IntentMatchResult.CandidateIntent.builder()
                                .intentCode(inactive.getIntentCode()).intentName("INACTIVE_RAW").confidence(0.67).build(),
                        IntentMatchResult.CandidateIntent.builder()
                                .intentCode(foreign.getIntentCode()).intentName("FOREIGN_RAW").confidence(0.66).build(),
                        IntentMatchResult.CandidateIntent.builder()
                                .intentCode(write.getIntentCode()).intentName("WRITE_RAW").confidence(0.65).build()))
                .confidence(0.71)
                .matchMethod(IntentMatchResult.MatchMethod.LLM)
                .requiresConfirmation(true)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                .clarificationQuestion("DENIED_RAW INACTIVE_RAW FOREIGN_RAW WRITE_RAW")
                .build();
        if (questionOnly) match.setRequiresConfirmation(false);
        String query = purposeHeldWrite ? "采购订单审批怎么操作" : "查看库存";
        String mode = purposeHeldWrite ? "OPERATE" : "READ";
        if (purposeHeldWrite) {
            var writeCandidate = IntentMatchResult.CandidateIntent.builder()
                    .intentCode(heldWrite.getIntentCode()).confidence(0.94).build();
            var deniedCandidate = IntentMatchResult.CandidateIntent.builder()
                    .intentCode(denied.getIntentCode()).confidence(0.03).build();
            match = IntentMatchResult.empty(query).toBuilder()
                    .matchMethod(IntentMatchResult.MatchMethod.LLM)
                    .requiresConfirmation(true)
                    .timingMs(Map.of("decisionNone", 1L, "purposeConfirmationOnly", 1L,
                            "decisionMultiChoiceOnly", ambiguous ? 1L : 0L))
                    .topCandidates(ambiguous ? List.of(writeCandidate, deniedCandidate) : List.of(writeCandidate))
                    .build();
        }
        when(semanticCache.queryCache(FACTORY, query)).thenReturn(
                com.cretas.aims.dto.cache.SemanticCacheHit.miss(0L));
        when(knowledgeBase.detectQuestionType(query))
                .thenReturn(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND);
        when(aiIntentService.recognizeIntentWithConfidence(
                eq(query), eq(FACTORY), eq(3), eq(7L), eq("manager"), any(), eq(mode), any(), any()))
                .thenReturn(match);

        DashScopeClient replyClient = mock(DashScopeClient.class);
        SseStreamingService service = spy(new SseStreamingService(
                aiIntentService, semanticCache, knowledgeBase, analysisRouter, new ObjectMapper(), toolRegistry,
                toolDispatch, dynamic, replyClient, mock(DashScopeConfig.class)));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ClarificationCandidateService candidateService = new ClarificationCandidateService(
                configService, permissionGate, accessModeFilter, new WriteGuardService());
        ReflectionTestUtils.setField(service, "factoryCapabilityPackRoutingPolicy", packPolicy);
        FactoryAnalysisTestMetadata.bindNamedFactories(service);
        ReflectionTestUtils.setField(service, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(service, "clarificationCandidateService", candidateService);

        List<Event> events = new ArrayList<>();
        doAnswer(invocation -> {
            events.add(new Event(invocation.getArgument(1), invocation.getArgument(2)));
            return null;
        }).when(service).sendSseEvent(any(), anyString(), any());

        IntentExecuteRequest request = IntentExecuteRequest.builder()
                .userInput(query).mode(mode).forceExecute(purposeHeldWrite).build();
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, FACTORY, "manager"))) {
            ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", mock(SseEmitter.class), FACTORY,
                    request, 7L, "manager", new F006BossQuestionClient.Cancellation());
        }

        IntentExecuteResponse result = events.stream()
                .filter(event -> "result".equals(event.name()))
                .map(event -> (IntentExecuteResponse) event.data())
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> complete = events.stream()
                .filter(event -> "complete".equals(event.name()))
                .map(event -> (Map<String, Object>) event.data())
                .findFirst().orElseThrow();

        assertThat(result.getStatus()).isEqualTo("NEED_CLARIFICATION");
        List<String> expectedChoices = ambiguous ? List.of()
                : purposeHeldWrite ? List.of("审批采购订单") : List.of("当前库存", "当前生产批次");
        assertThat(result.getSuggestedActions()).filteredOn(a -> "SELECT_INTENT".equals(a.getActionCode()))
                .extracting(IntentExecuteResponse.SuggestedAction::getActionName)
                .containsExactlyElementsOf(expectedChoices);
        assertThat(result.getSuggestedActions()).filteredOn(a -> "SELECT_INTENT".equals(a.getActionCode()))
                .allSatisfy(a -> assertThat(a.getParameters()).containsKey("intentCode"));
        assertThat(result.getMessage()).doesNotContain("DENIED_RAW", "INACTIVE_RAW", "FOREIGN_RAW", "WRITE_RAW");
        if (ambiguous) {
            assertThat(result.getSuggestedActions()).extracting(IntentExecuteResponse.SuggestedAction::getActionCode)
                    .containsExactly("REPHRASE");
            assertThat(result.getMessage()).doesNotContain("审批采购订单");
        } else {
            assertThat(result.getMessage()).contains(expectedChoices.toArray(String[]::new));
        }
        if (purposeHeldWrite) {
            assertThat(result.getIntentRecognized()).isFalse();
            assertThat(result.getIntentCode()).isNull();
        }
        assertThat(result.getFormattedText()).isEqualTo(result.getMessage());
        assertThat(result.getFormattedText()).doesNotContain("DENIED_CANONICAL_SHOULD_NOT_SHOW",
                "INACTIVE_CANONICAL_SHOULD_NOT_SHOW", "FOREIGN_CANONICAL_SHOULD_NOT_SHOW",
                "WRITE_CANONICAL_SHOULD_NOT_SHOW", "不可信名称", "另一个不可信名称");
        assertThat(complete).containsEntry("status", "NEED_CLARIFICATION");
        verify(toolDispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
        verify(dynamic, never()).trySkillRoute(anyString(), anyString(), any(), any());
        verify(dynamic, never()).tryExplicitSkillRouteForIntent(any(), anyString(), anyString(), any(), any());
        verifyNoInteractions(replyClient);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "lookup-error", "domain-error"})
    void unavailableCandidatesReturnOnlyRephraseWithoutRawQuestionBody(String failureMode) throws Exception {
        AIIntentService aiIntentService = mock(AIIntentService.class);
        SemanticCacheService semanticCache = mock(SemanticCacheService.class);
        IntentKnowledgeBase knowledgeBase = mock(IntentKnowledgeBase.class);
        ToolRegistry toolRegistry = mock(ToolRegistry.class);
        ToolDispatchService toolDispatch = mock(ToolDispatchService.class);
        DynamicToolSelectionService dynamic = mock(DynamicToolSelectionService.class);
        FactoryRepository factoryRepository = mock(FactoryRepository.class);
        IntentConfigManagementService configService = mock(IntentConfigManagementService.class);
        IntentPermissionGate permissionGate = mock(IntentPermissionGate.class);
        IntentAccessModeFilter accessModeFilter = mock(IntentAccessModeFilter.class);

        Factory factory = new Factory();
        factory.setId(FACTORY);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factoryRepository.findById(FACTORY)).thenReturn(Optional.of(factory));
        FactoryCapabilityPackRoutingPolicy packPolicy = new FactoryCapabilityPackRoutingPolicy(
                factoryRepository, new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false);
        when(configService.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
        if ("domain-error".equals(failureMode)) {
            when(configService.resolveBusinessDomain(FACTORY)).thenThrow(new IllegalStateException("domain unavailable"));
        } else if ("lookup-error".equals(failureMode)) {
            when(configService.getIntentByCode(FACTORY, "MISSING_QUERY"))
                    .thenThrow(new IllegalStateException("lookup unavailable"));
        }

        AIIntentConfig matched = config("MATERIAL_BATCH_QUERY", "当前库存", "inventory:read");
        when(aiIntentService.recognizeIntentWithConfidence(
                eq("查看库存"), eq(FACTORY), eq(3), eq(7L), eq("manager"), any(), eq("READ"), any(), any()))
                .thenReturn(IntentMatchResult.builder()
                        .bestMatch(matched)
                        .topCandidates(List.of(IntentMatchResult.CandidateIntent.builder()
                                .intentCode("MISSING_QUERY").intentName("OLD_FORGED_NAME").confidence(0.8).build()))
                        .confidence(0.8).matchMethod(IntentMatchResult.MatchMethod.LLM)
                        .requiresConfirmation(true)
                        .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                        .clarificationQuestion("OLD_FORGED_NAME")
                        .build());
        when(semanticCache.queryCache(FACTORY, "查看库存"))
                .thenReturn(com.cretas.aims.dto.cache.SemanticCacheHit.miss(0L));
        when(knowledgeBase.detectQuestionType("查看库存"))
                .thenReturn(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND);

        DashScopeClient replyClient = mock(DashScopeClient.class);
        SseStreamingService service = spy(new SseStreamingService(
                aiIntentService, semanticCache, knowledgeBase, mock(AnalysisRouterService.class),
                new ObjectMapper(), toolRegistry, toolDispatch, dynamic,
                replyClient, mock(DashScopeConfig.class)));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(service, "factoryCapabilityPackRoutingPolicy", packPolicy);
        FactoryAnalysisTestMetadata.bindNamedFactories(service);
        ReflectionTestUtils.setField(service, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(service, "clarificationCandidateService",
                new ClarificationCandidateService(configService, permissionGate, accessModeFilter,
                        new WriteGuardService()));

        List<Event> events = new ArrayList<>();
        doAnswer(invocation -> {
            events.add(new Event(invocation.getArgument(1), invocation.getArgument(2)));
            return null;
        }).when(service).sendSseEvent(any(), anyString(), any());
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, FACTORY, "manager"))) {
            ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", mock(SseEmitter.class), FACTORY,
                    IntentExecuteRequest.builder().userInput("查看库存").mode("READ").build(),
                    7L, "manager", new F006BossQuestionClient.Cancellation());
        }

        IntentExecuteResponse result = events.stream()
                .filter(event -> "result".equals(event.name()))
                .map(event -> (IntentExecuteResponse) event.data())
                .findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> complete = events.stream()
                .filter(event -> "complete".equals(event.name()))
                .map(event -> (Map<String, Object>) event.data())
                .findFirst().orElseThrow();
        assertThat(result.getMessage()).isEqualTo(ClarificationCandidateService.NO_CANDIDATE_MESSAGE);
        assertThat(result.getSuggestedActions()).extracting(IntentExecuteResponse.SuggestedAction::getActionCode)
                .containsExactly("REPHRASE");
        assertThat(result.getMessage()).doesNotContain("OLD_FORGED_NAME");
        assertThat(result.getFormattedText()).isEqualTo(result.getMessage()).doesNotContain("OLD_FORGED_NAME");
        assertThat(complete).containsEntry("status", "NEED_CLARIFICATION");
        verify(toolDispatch, never()).executeWithTool(any(), anyString(), any(), any(), any(), any(), any());
        verify(dynamic, never()).trySkillRoute(anyString(), anyString(), any(), any());
        verify(dynamic, never()).tryExplicitSkillRouteForIntent(any(), anyString(), anyString(), any(), any());
        verifyNoInteractions(replyClient);
    }

    private AIIntentConfig config(String code, String name, String permission) {
        AIIntentConfig config = AIIntentConfig.builder()
                .intentCode(code).intentName(name).intentCategory("QUERY")
                .businessType("FACTORY").requiredPermission(permission)
                .sensitivityLevel("LOW").build();
        config.setIsActive(true);
        return config;
    }

    private record Event(String name, Object data) { }
}
