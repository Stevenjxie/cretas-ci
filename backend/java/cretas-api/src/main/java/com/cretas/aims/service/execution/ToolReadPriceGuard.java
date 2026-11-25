package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.security.PriceFieldResponseAdvice.ToolPriceDecision;

import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Carries the generation scope to the common ordinary/SSE publication check. */
public record ToolReadPriceGuard(
        ToolPriceDecision generatedWith,
        Supplier<ToolPriceDecision> currentDecision,
        Function<ToolPriceDecision, IntentExecuteResponse> replayRead) {

    static IntentExecuteResponse beforeSend(IntentExecuteResponse response,
                                             Consumer<IntentExecuteResponse> prepare) {
        ToolReadPriceGuard guard = response.getToolReadPriceGuard();
        if (guard == null) return response;
        response.setToolReadPriceGuard(null);
        ToolPriceDecision current = guard.currentDecision().get();
        if (sameScope(guard.generatedWith(), current)) {
            response.setToolReadPriceVerified(true);
            return response;
        }

        IntentExecuteResponse retried = guard.replayRead().apply(current);
        // Keep the ordinary pre-format mask in force for any summarizer input.
        prepare.accept(retried);
        if (sameScope(current, guard.currentDecision().get())) {
            retried.setToolReadPriceVerified(true);
            return retried;
        }

        String message = "金额查看权限在查询期间发生变化，按当前账号权限不显示金额。请重新查询。";
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(response.getIntentCode())
                .intentName(response.getIntentName())
                .intentCategory(response.getIntentCategory())
                .aiMode(response.getAiMode())
                .executedAt(response.getExecutedAt())
                .status("NO_PERMISSION")
                .message(message)
                .formattedText(message)
                .build();
    }

    private static boolean sameScope(ToolPriceDecision generated, ToolPriceDecision current) {
        return generated.cacheFingerprint().equals(current.cacheFingerprint());
    }
}
