package com.cretas.aims.service.execution;

import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchResponse;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Objects;

/** Wire responses recorded from the Python match endpoint. */
final class PythonDecisionResponses {
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private PythonDecisionResponses() {}

    static IntentMatchResult read(String fixture, String input) {
        try (var stream = Objects.requireNonNull(PythonDecisionResponses.class
                .getResourceAsStream("/decision-replies/" + fixture + ".json"), fixture)) {
            PythonIntentMatchResponse response = MAPPER.readValue(stream, PythonIntentMatchResponse.class);
            if (!response.isSuccess() || response.getData() == null) {
                throw new AssertionError("Unsuccessful Python fixture: " + fixture);
            }
            return response.getData().toBuilder().userInput(input).build();
        } catch (IOException e) {
            throw new AssertionError("Invalid Python fixture: " + fixture, e);
        }
    }
}
