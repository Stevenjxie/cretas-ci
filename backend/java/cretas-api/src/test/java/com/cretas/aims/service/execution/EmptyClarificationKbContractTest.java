package com.cretas.aims.service.execution;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class EmptyClarificationKbContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noneWinnerTriesKbThenOffersOnlyRephraseOnMiss(boolean stream) throws Exception {
        // The shared HTTP fixture also asserts zero tool calls and no general analysis.
        var turn = new KbNoBasisClarificationHttpContractTest().run(stream, true, "no_hits", true, true);
        assertThat(turn.kbCalls()).isEqualTo(1);
        assertThat(turn.response().path("status").asText()).isEqualTo("NEED_CLARIFICATION");
        var actions = turn.response().path("suggestedActions");
        assertThat(actions.isArray()).isTrue();
        assertThat(actions.size()).isEqualTo(1);
        assertThat(actions.get(0).path("actionCode").asText()).isEqualTo("REPHRASE");
    }
}
