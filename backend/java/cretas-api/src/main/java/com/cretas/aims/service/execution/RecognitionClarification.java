package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;

/** Never publish a raw candidate label or the model's unfiltered question. */
public final class RecognitionClarification {
    private RecognitionClarification() {}

    public static IntentExecuteResponse readOnly(ClarificationCandidateService candidates, IntentMatchResult result,
                                                  String factoryId, Long userId, String role, String sessionId) {
        var choice = candidates == null ? ClarificationCandidateService.rephraseOnlyClarification()
                : candidates.clarify(result, factoryId, userId, role, "READ", true, sessionId);
        return IntentExecuteResponse.builder().intentRecognized(false).sessionId(sessionId)
                .status(choice.status()).message(choice.message()).formattedText(choice.message())
                .suggestedActions(choice.actions()).executedAt(java.time.LocalDateTime.now()).build();
    }
}
