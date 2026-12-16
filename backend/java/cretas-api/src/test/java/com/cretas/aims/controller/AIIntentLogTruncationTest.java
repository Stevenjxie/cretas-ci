package com.cretas.aims.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.cretas.aims.utils.IntentLogPrivacy.intentInputSummary;
import static org.assertj.core.api.Assertions.assertThat;

class AIIntentLogTruncationTest {
    @Test
    void missingInputIsSafeAndDistinctFromEmpty() {
        assertThat(intentInputSummary(null)).isEqualTo("inputHash=null, inputLength=0");
        assertThat(intentInputSummary("")).matches("inputHash=[0-9a-f]{64}, inputLength=0");
    }

    @ParameterizedTest
    @ValueSource(ints = {6, 30, 40})
    void neverReturnsEvenTheOldThirtyCharacterPrefix(int length) {
        String question = "营".repeat(length);
        assertThat(intentInputSummary(question)).doesNotContain("营")
                .matches("inputHash=[0-9a-f]{64}, inputLength=" + length);
    }
}
