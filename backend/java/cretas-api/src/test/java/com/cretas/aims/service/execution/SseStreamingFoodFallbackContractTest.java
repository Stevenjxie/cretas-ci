package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.SemanticCacheService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SseStreamingFoodFallbackContractTest {
    private static final String QUESTION = "HACCP是什么？请用食品工厂能理解的语言解释。";
    private final AIIntentService intents = mock(AIIntentService.class);
    private final SemanticCacheService cache = mock(SemanticCacheService.class);
    private final IntentKnowledgeBase knowledge = mock(IntentKnowledgeBase.class);
    private final AnalysisRouterService analysis = mock(AnalysisRouterService.class);
    private final DashScopeClient llm = mock(DashScopeClient.class);
    private final DashScopeConfig config = mock(DashScopeConfig.class);
    private final SseStreamingService service = spy(new SseStreamingService(
            intents, cache, knowledge, analysis, new ObjectMapper(), mock(ToolRegistry.class),
            mock(ToolDispatchService.class), mock(DynamicToolSelectionService.class), llm, config));
    { org.springframework.test.util.ReflectionTestUtils.setField(service, "writeConversationAdmission", mock(WriteConversationAdmission.class)); }
    private final SseEmitter emitter = mock(SseEmitter.class);

    private void execute(Optional<AIIntentConfig> food, boolean isAnalysis) throws Exception {
        FactoryAnalysisTestMetadata.bindNamedFactories(service);
        // 生产接线: 早期通用问法的路由 (分析流 / 食品知识 / RAG) 只有编排器那一份, 管线每轮都调 (PR-3)
        IntentExecutionOrchestrator turnSteps = OrdinaryEntryPipeline.attachTurnSteps(service);
        // PR-3 复审 M2: 分析流准入要 analytics (调用者是有这项权限的角色); 门缺席时按拒绝 (fail closed)
        IntentPermissionGate analyticsGate = org.mockito.Mockito.mock(IntentPermissionGate.class);
        org.mockito.Mockito.when(analyticsGate.check(org.mockito.ArgumentMatchers.argThat(i -> i != null
                        && IntentExecutionOrchestrator.ANALYSIS_FLOW_PERMISSION.equals(i.getRequiredPermission())),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        ReflectionTestUtils.setField(turnSteps, "intentPermissionGate", analyticsGate);
        when(knowledge.matchPhrase(QUESTION)).thenReturn(Optional.of("FOOD_KNOWLEDGE_QUERY"));
        when(intents.getIntentByCode("F006", "FOOD_KNOWLEDGE_QUERY")).thenReturn(food);
        when(analysis.isAnalysisRequest(eq(QUESTION), any())).thenReturn(isAnalysis);
        when(config.getFastModel()).thenReturn("test-text-model");
        when(cache.queryCache("F006", QUESTION)).thenReturn(SemanticCacheHit.miss(0L));
        when(intents.recognizeIntentWithConfidence(eq(QUESTION), eq("F006"), eq(3), eq(77L),
                eq("factory_super_admin"), any(), any(), any(), eq(List.of()))).thenReturn(PythonDecisionResponses.read("food", QUESTION));
        doNothing().when(service).sendSseEvent(any(), any(), any());
        try (AuthenticatedActor.ActorScope ignored = trustedFactoryActor()) {
            ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", emitter, "F006",
                    IntentExecuteRequest.builder().userInput(QUESTION).build(), 77L, "factory_super_admin");
        }
    }

    private static AuthenticatedActor.ActorScope trustedFactoryActor() {
        return AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(
                AuthenticatedActorType.FACTORY_USER, 77L, "F006", "factory_super_admin"));
    }

    private void assertConversationalOnly() {
        ArgumentCaptor<ChatCompletionRequest> request = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(llm).chatCompletionStream(request.capture(), any(), any());
        assertThat(request.getValue().getMessages().get(1).getContent()).isEqualTo(QUESTION);
        verify(cache).queryCache("F006", QUESTION);
        verify(intents, never()).recognizeIntentWithConfidence(any(), any(), anyInt(), any(), any(), any(), any(), any());
        verify(intents).recognizeIntentWithConfidence(eq(QUESTION), eq("F006"), eq(3), eq(77L),
                eq("factory_super_admin"), any(), any(), any(), eq(List.of()));
    }

    @Test
    void missingFoodConfigAllowsConceptExplanationThroughExistingReadOnlyChat() throws Exception {
        execute(Optional.empty(), false);
        assertConversationalOnly();
    }

    @Test
    void explicitlyDisabledFoodConfigDoesNotReserveTheStaticPhrase() throws Exception {
        execute(Optional.of(AIIntentConfig.builder().intentCode("FOOD_KNOWLEDGE_QUERY").isActive(false).build()), false);
        assertConversationalOnly();
    }

    @Test
    void activeFoodConfigRoutesToTheFoodKnowledgeIntentNotChat() throws Exception {
        // PR-3: 两入口同一条早期路由 —— 本厂配了且在用的 FOOD_KNOWLEDGE_QUERY 直接按显式意图走 (原普通入口口径),
        // 不进闲聊, 也不再绕一圈识别
        execute(Optional.of(AIIntentConfig.builder().intentCode("FOOD_KNOWLEDGE_QUERY").isActive(true).build()), false);
        verify(llm, never()).chatCompletionStream(any(), any(), any());
        verify(intents).recognizeIntentWithConfidence(eq(QUESTION), eq("F006"), eq(3), eq(77L),
                eq("factory_super_admin"), any(), any(), any(), eq(List.of()));
        verify(intents, org.mockito.Mockito.atLeastOnce()).getIntentByCode("F006", "FOOD_KNOWLEDGE_QUERY");
        verify(service).sendSseEvent(eq(emitter), eq("result"), any());
    }

    @Test
    void analysisDetectionStillTakesPriorityOverGeneralChat() throws Exception {
        // PR-3: 分析请求进分析流 (复杂度路由), 不进闲聊流式回复, 不识别 —— 两入口同一条
        execute(Optional.of(AIIntentConfig.builder().intentCode("FOOD_KNOWLEDGE_QUERY").isActive(true).build()), true);
        verify(llm, never()).chatCompletionStream(any(), any(), any());
        verify(analysis).detectAnalysisTopic(QUESTION);
        verify(intents).recognizeIntentWithConfidence(eq(QUESTION), eq("F006"), eq(3), eq(77L),
                eq("factory_super_admin"), any(), any(), any(), eq(List.of()));
    }
}
