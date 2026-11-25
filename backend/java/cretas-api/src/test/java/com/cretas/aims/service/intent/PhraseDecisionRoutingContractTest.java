package com.cretas.aims.service.intent;

import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.dto.intent.PythonIntentMatchResponse;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.impl.AIIntentServiceImpl;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;

@SpringJUnitConfig(PhraseDecisionRoutingContractTest.Runtime.class)
@TestPropertySource(properties = "ai.use-python-matcher=true")
class PhraseDecisionRoutingContractTest {
    private static final String QUERY = "查一下最近的质检记录";
    private static final String HINT = "QUALITY_CHECK_QUERY";

    @Configuration(proxyBeanMethods = false)
    @Import(AIIntentServiceImpl.class)
    static class Runtime {
        @Bean
        LlmEgressGuard egressGuard() {
            return LlmEgressGuard.standalone();
        }

        @Bean
        IntentAccessModeFilter accessModeFilter(IntentConfigManagementService configService, ToolRegistry tools) {
            return new IntentAccessModeFilter(configService, new WriteGuardService(), tools);
        }
    }

    @MockBean
    private IntentRecognitionPipelineService pipeline;
    @MockBean
    private IntentConfigManagementService configs;
    @MockBean
    private IntentFeedbackLearningService feedback;
    @MockBean
    private PythonAiMatcherClient python;
    @MockBean
    private IntentResultCache cache;
    @MockBean
    private ToolRegistry tools;
    @Autowired
    private AIIntentServiceImpl service;

    @Test
    void phraseOnlySuppliesCandidateAndDecisionCanSelectAnotherIntent() {
        when(pipeline.phraseCandidateCodes(QUERY, "F006")).thenReturn(List.of(HINT));
        when(python.match(any())).thenReturn(matched("F006", "QUALITY_STATS", IntentMatchResult.MatchMethod.LLM, "LOW"));

        assertThat(recognize("F006").getBestMatch().getIntentCode()).isEqualTo("QUALITY_STATS");
        verify(python).match(argThat((PythonIntentMatchRequest request) ->
                QUERY.equals(request.getQuery()) && List.of(HINT).equals(request.getPhraseCandidateCodes())));
        verifyNoInteractions(cache);
    }

    @ParameterizedTest
    @ValueSource(strings = {"F006", "F007", "F008"})
    void unavailableDecisionOnlyOffersCandidatesConfiguredForTheCurrentTenant(String factory) {
        when(pipeline.phraseCandidateCodes(QUERY, factory)).thenReturn(List.of(HINT));
        when(configs.getIntentByCode(factory, HINT)).thenReturn(Optional.of(
                config(factory.equals("F008") ? "F006" : factory, HINT, "LOW")));
        when(python.match(any())).thenReturn(null);

        IntentMatchResult result = recognize(factory);

        verify(python).match(argThat(request -> factory.equals(request.getFactoryId())));
        assertThat(result.hasMatch()).isFalse();
        assertThat(result.getTimingMs()).containsEntry("purposeConfirmationOnly", 1L);
        assertThat(result.getTopCandidates()).hasSize(factory.equals("F008") ? 0 : 1);
    }

    @Test
    void exactReadFromTheReviewedRegistryIsStillAccepted() {
        when(python.match(any())).thenReturn(matched("F006", HINT, IntentMatchResult.MatchMethod.EXACT, "LOW"));
        assertThat(recognize("F006").getMatchMethod()).isEqualTo(IntentMatchResult.MatchMethod.EXACT);
        verify(python).match(any());
    }

    @Test
    void anOlderWorkerCannotReturnAnExecutableExactWrite() {
        when(pipeline.phraseCandidateCodes(QUERY, "F006")).thenReturn(List.of(HINT));
        when(python.match(any())).thenReturn(matched("F006", HINT, IntentMatchResult.MatchMethod.EXACT, "HIGH"));
        when(configs.getIntentByCode("F006", HINT)).thenReturn(Optional.of(config("F006", HINT, "HIGH")));

        assertThat(recognize("F006").hasMatch()).isFalse();
        verify(python, times(2)).match(any());
    }

    @Test
    void olderPythonWriteWithoutPhraseDecisionAttestationOnlyOffersConfirmation() throws Exception {
        String input = "帮我报工";
        IntentMatchResult legacy = recorded("legacy-work");
        String code = legacy.getBestMatch().getIntentCode();
        when(pipeline.phraseCandidateCodes(input, "F006")).thenReturn(List.of(code));
        when(configs.getIntentByCode("F006", code)).thenReturn(Optional.of(legacy.getBestMatch()));
        when(python.match(any())).thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                input, "F006", 3, 41L, "factory_super_admin", null);
        assertThat(legacy.getTimingMs()).doesNotContainKey("phraseDecisionRouting");
        assertThat(result.hasMatch()).isFalse();
        assertThat(result.getRequiresConfirmation()).isTrue();
        assertThat(result.getTimingMs()).containsEntry("purposeConfirmationOnly", 1L);
        verifyNoInteractions(cache);
    }

    @Test
    void legacyNoneIsStillTerminalAndDoesNotAcquireTheSocialVoice() throws Exception {
        IntentMatchResult legacy = recorded("legacy-none");
        when(python.match(any())).thenReturn(legacy);

        assertThat(legacy.getQuestionType()).isEqualTo(QuestionType.CONVERSATIONAL);
        IntentMatchResult result = recognize("F006");
        assertThat(result.hasMatch()).isFalse();
        assertThat(result.getQuestionType()).isNull();
        assertThat(result.getTimingMs()).containsEntry("decisionNone", 1L);
        verify(pipeline, org.mockito.Mockito.never()).recognizeIntentWithConfidence(
                any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pythonSelectionKeepsThisFactorysPermissionCode(boolean cachedAnswer) throws Exception {
        String input = "我要报工，产量100";
        IntentMatchResult reply = recorded("work");
        String code = reply.getBestMatch().getIntentCode();
        assertThat(reply.getBestMatch().getRequiredPermission()).as("recorded reply omits the permission code").isNull();
        AIIntentConfig configured = config("F006", code, "LOW");
        configured.setRequiredPermission("production:read_write");
        when(configs.getIntentByCode("F006", code)).thenReturn(Optional.of(configured));
        when(python.match(any())).thenReturn(reply);
        if (cachedAnswer) {
            when(cache.get(any(), any(), any(), any())).thenReturn(reply);
        } else {
            when(pipeline.phraseCandidateCodes(input, "F006")).thenReturn(List.of(code));
        }

        IntentMatchResult result = service.recognizeIntentWithConfidence(input, "F006", 3, 1707L, "viewer", null);

        assertThat(result.getBestMatch().getRequiredPermission()).isEqualTo("production:read_write");
        com.cretas.aims.service.execution.IntentPermissionGate gate = new com.cretas.aims.service.execution.IntentPermissionGate();
        org.springframework.test.util.ReflectionTestUtils.setField(gate, "rbacGuard",
                org.mockito.Mockito.mock(com.cretas.aims.ai.tool.ToolRbacGuard.class));
        assertThat(gate.check(result.getBestMatch(), 1707L, "viewer").isDenied()).isTrue();
    }

    private static IntentMatchResult recorded(String fixture) throws java.io.IOException {
        try (var source = PhraseDecisionRoutingContractTest.class
                .getResourceAsStream("/decision-replies/" + fixture + ".json")) {
            return new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .readValue(source, PythonIntentMatchResponse.class).getData();
        }
    }

    private IntentMatchResult recognize(String factory) {
        return service.recognizeIntentWithConfidence(QUERY, factory, 3, 41L, "factory_super_admin", null);
    }

    private static AIIntentConfig config(String factory, String code, String sensitivity) {
        return AIIntentConfig.builder().factoryId(factory).intentCode(code).intentName(code)
                .sensitivityLevel(sensitivity).isActive(true).build();
    }

    private static IntentMatchResult matched(String factory, String code, IntentMatchResult.MatchMethod method, String sensitivity) {
        return IntentMatchResult.builder().bestMatch(config(factory, code, sensitivity)).confidence(0.96)
                .matchMethod(method).timingMs(Map.of("phraseDecisionRouting", 1L)).build();
    }
}
