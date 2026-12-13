package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class PermissionDenialSourceContractTest {
    private static final String CODE = "SMART_INDICATOR_QUERY";

    private static Arguments choice(String choice, double score, boolean mergedClarify, String source) {
        return Arguments.of(choice + " mergedClarify=" + mergedClarify, score, false,
                Map.of("decisionAttempts", List.of(Map.of("choice", choice))),
                Map.of("purposeConfirmationOnly", 1L, "decisionMultiChoiceOnly", 1L,
                        "mergedClarify", mergedClarify ? 1L : 0L,
                        "kbClarificationNoneWinner", "__NONE__".equals(choice) ? 1L : 0L), source);
    }

    static Stream<Arguments> denials() {
        // With no bestMatch the facade needs this routing flag to enter candidate preflight.
        // It carries no evidence about the winner.
        var confirmation = Map.of("purposeConfirmationOnly", 1L);
        return Stream.of(
                choice("__NONE__", 0.05, false, "PREFLIGHT"),
                choice("__CLARIFY__", 0.05, false, "PREFLIGHT"),
                choice(CODE, 0.85, false, "MODEL_CHOICE"),
                choice(CODE, 0.85, true, "PREFLIGHT"),
                Arguments.of("last selectedIntent", 0.85, false, Map.of("decisionAttempts",
                        List.of(Map.of("choice", "__NONE__"), Map.of("selectedIntent", CODE))), confirmation, "MODEL_CHOICE"),
                Arguments.of("bestMatch", 0.85, true, null, null, "MODEL_CHOICE"),
                Arguments.of("no winner evidence", 0.05, false, Map.of(), confirmation, null));
    }

    @ParameterizedTest(name = "{index} {0}")
    @MethodSource("denials")
    void readDenialPreservesModelWinner(String scenario, double score, boolean bestMatch,
            Map<String, Object> trace, Map<String, Long> timing, String source) throws Exception {
        var response = execute(score, bestMatch, trace, timing);
        assertThat(response.getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(response.getPermissionDenialSource()).as(scenario).isEqualTo(source);
        assertThat(response.getSuggestedActions()).extracting(a -> a.getActionCode()).containsExactly("REPHRASE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noTraceOrTimingLeavesSourceUnset(boolean empty) throws Exception {
        var response = execute(0.05, false, empty ? Map.of() : null, empty ? Map.of() : null);
        assertThat(response.getStatus()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getPermissionDenialSource()).isNull();
    }

    private com.cretas.aims.dto.ai.IntentExecuteResponse execute(double score, boolean bestMatch,
            Map<String, Object> trace, Map<String, Long> timing) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        h.role = "department_admin";
        h.wireAccessModeFilter = true;
        var indicator = h.intent(CODE, "智能指标分析", "indicator_query", ToolExecutor.AccessMode.READ);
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
                .matchMethod(IntentMatchResult.MatchMethod.NONE).confidence(bestMatch ? score : 0.0)
                .bestMatch(bestMatch ? indicator : null).timingMs(timing).decisionTrace(trace)
                .topCandidates(List.of(IntentMatchResult.CandidateIntent.builder().intentCode(CODE).confidence(score).build()))
                .build());
        var response = h.sendThroughFacade(IntentExecuteRequest.builder().userInput(input).mode("READ").build());
        assertThat(h.toolLayerCalls()).isZero();
        return response;
    }
}
