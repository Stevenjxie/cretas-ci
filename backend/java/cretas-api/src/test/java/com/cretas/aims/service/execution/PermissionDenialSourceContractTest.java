package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class PermissionDenialSourceContractTest {
    @ParameterizedTest
    @CsvSource({"__NONE__,0.05,false,PREFLIGHT", "__CLARIFY__,0.05,false,PREFLIGHT",
            "SMART_INDICATOR_QUERY,0.85,false,MODEL_CHOICE", "SMART_INDICATOR_QUERY,0.85,true,PREFLIGHT"})
    void readDenialPreservesModelWinner(String choice, double score, boolean mergedClarify, String source) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        h.role = "department_admin";
        h.wireAccessModeFilter = true;
        String code = "SMART_INDICATOR_QUERY";
        var indicator = h.intent(code, "智能指标分析", "indicator_query", ToolExecutor.AccessMode.READ);
        when(h.configService.resolveBusinessDomain("F006")).thenReturn("FACTORY");
        when(h.permissionGate.check(indicator, 1707L, h.role))
                .thenReturn(IntentPermissionGate.PermissionCheck.denied("analytics:read"));
        h.build();
        var guard = new WriteGuardService();
        ReflectionTestUtils.setField(h.sse, "clarificationCandidateService",
                new ClarificationCandidateService(h.configService, h.permissionGate,
                        new IntentAccessModeFilter(h.configService, guard, h.toolRegistry), guard));
        String input = "这周计划达成率多少";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).requiresConfirmation(true)
                .matchMethod(IntentMatchResult.MatchMethod.NONE).confidence(0.0)
                .timingMs(Map.of("purposeConfirmationOnly", 1L, "decisionMultiChoiceOnly", 1L,
                        "mergedClarify", mergedClarify ? 1L : 0L,
                        "kbClarificationNoneWinner", "__NONE__".equals(choice) ? 1L : 0L))
                .decisionTrace(Map.of("decisionAttempts", List.of(Map.of("choice", choice))))
                .topCandidates(List.of(IntentMatchResult.CandidateIntent.builder().intentCode(code).confidence(score).build()))
                .build());
        var response = h.sendThroughFacade(IntentExecuteRequest.builder().userInput(input).mode("READ").build());
        assertThat(response.getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(response.getPermissionDenialSource()).isEqualTo(source);
        assertThat(response.getSuggestedActions()).extracting(a -> a.getActionCode()).containsExactly("REPHRASE");
        assertThat(h.toolLayerCalls()).isZero();
    }
}
