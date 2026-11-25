package com.cretas.aims.service.execution;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.security.ToolReadAccess;

import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Revalidates prices and ledger ownership before publishing a tool read. */
public record ToolReadPriceGuard(
        ToolReadAccess generatedWith,
        Supplier<ToolReadAccess> currentDecision,
        Function<ToolReadAccess, IntentExecuteResponse> replayRead) {

    public static final String CHANGED_MESSAGE = "金额查看权限在查询期间发生变化，按当前账号权限不显示金额。请重新查询。";

    static IntentExecuteResponse beforeSend(IntentExecuteResponse response,
                                             Consumer<IntentExecuteResponse> prepare) {
        ToolReadPriceGuard guard = response.getToolReadPriceGuard();
        if (guard == null) {
            prepare.accept(response);
            return response;
        }
        response.setToolReadPriceGuard(null);
        return verify(response, guard.generatedWith(), guard.currentDecision(), guard.replayRead(), prepare)
                .map(verified -> {
                    verified.setToolReadPriceVerified(true);
                    return verified;
                }).orElseGet(() -> IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(response.getIntentCode())
                .intentName(response.getIntentName())
                .intentCategory(response.getIntentCategory())
                .aiMode("READ")
                .executedAt(response.getExecutedAt())
                .status("NO_PERMISSION")
                .message(CHANGED_MESSAGE)
                .formattedText(CHANGED_MESSAGE)
                .build());
    }

    public static <T> Optional<T> verify(T result, ToolReadAccess generated, Supplier<ToolReadAccess> refresh,
                                          Function<ToolReadAccess, T> replay, Consumer<T> prepare) {
        ToolReadAccess current = refresh.get();
        if (current == null) return Optional.empty();
        if (sameScope(generated, current)) {
            if (prepare == null) return Optional.of(result);
            prepareWithAccess(result, current, prepare);
            ToolReadAccess afterPrepare = refresh.get();
            if (sameScope(current, afterPrepare)) return Optional.of(result);
            current = afterPrepare;
        }
        if (current == null) return Optional.empty();
        T retried = replay.apply(current);
        if (!sameScope(current, refresh.get())) return Optional.empty();
        if (prepare == null) return Optional.of(retried);
        prepareWithAccess(retried, current, prepare);
        return sameScope(current, refresh.get()) ? Optional.of(retried) : Optional.empty();
    }

    private static <T> void prepareWithAccess(T result, ToolReadAccess access, Consumer<T> prepare) {
        // Keep both scopes in force before formatting or handing data to the summarizer.
        try (var ignored = access.bind()) {
            prepare.accept(result);
        }
    }

    private static boolean sameScope(ToolReadAccess generated, ToolReadAccess current) {
        return current != null && generated.fingerprint().equals(current.fingerprint());
    }
}
