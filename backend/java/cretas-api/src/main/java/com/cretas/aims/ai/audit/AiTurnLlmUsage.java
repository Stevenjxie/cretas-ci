package com.cretas.aims.ai.audit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Request-scoped model-call and stage-timing collector for {@code ai_audit_logs} (AI-LLM-TOOLS-P01-1130 L2).
 *
 * <p>Unknown stays unknown: a call recorded without a token count makes the turn total {@code null}
 * (a partial sum would under-report); no recorded call means model / tokens are {@code null}. Never 0.
 * Cleared together with {@link AiTurnToolTrace} by {@link AiTurnTraceCleanupFilter}.
 */
public final class AiTurnLlmUsage {

    public record Call(String provider, String model, Integer inputTokens, Integer outputTokens, Long latencyMs) { }

    /** Turn summary; every field nullable. {@code stages}: stage name to ms, value null when not measured. */
    public record Summary(String provider, String model, Integer inputTokens, Integer outputTokens,
                          Long llmLatencyMs, int calls, Map<String, Long> stages) { }

    static final class State {
        final AiDecisionTrace decision = new AiDecisionTrace();
        final List<Call> calls = new ArrayList<>();
        final Map<String, Long> stages = new LinkedHashMap<>();
    }

    private static final ThreadLocal<State> CURRENT = new ThreadLocal<>();

    private AiTurnLlmUsage() { }

    /**
     * Opens a turn on this thread (the HTTP filter does it per request). Without an open turn every
     * record call is a no-op, so threads that never write an audit row (scheduled reports, async jobs)
     * cannot accumulate data that a later request on the same pooled thread would pick up.
     */
    public static void beginTurn() {
        CURRENT.set(new State());
    }

    public static boolean active() {
        return CURRENT.get() != null;
    }

    public static void recordCall(String provider, String model, Integer inputTokens, Integer outputTokens,
                                  Long latencyMs) {
        State s = CURRENT.get();
        if (s == null) {
            return;
        }
        synchronized (s) {
            s.calls.add(new Call(blankToNull(provider), blankToNull(model), inputTokens, outputTokens, latencyMs));
        }
    }

    /**
     * Python {@code llmMeta} is already a per-request aggregate: {@code calls} model calls whose
     * tokens are summed (or null when any was unknown). {@code meta == null} means Python made no call.
     */
    public static void recordPythonMeta(String provider, String model, Integer inputTokens, Integer outputTokens,
                                        Long latencyMs, Integer calls) {
        if (calls == null || calls <= 0) {
            return;
        }
        recordCall(provider, model, inputTokens, outputTokens, latencyMs);
    }

    /** {@code ms == null} records that the stage ran but was not measured. */
    public static void recordStage(String stage, Long ms) {
        State s = CURRENT.get();
        if (s == null) {
            return;
        }
        synchronized (s) {
            Map<String, Long> stages = s.stages;
            if (!stages.containsKey(stage)) {
                stages.put(stage, ms);
            } else {
                Long prev = stages.get(stage);
                stages.put(stage, prev == null || ms == null ? null : prev + ms);
            }
        }
    }

    /** {@code null} when nothing at all was recorded on this thread. */
    public static Summary snapshot() {
        State s = CURRENT.get();
        if (s == null) {
            return null;
        }
        List<Call> calls;
        Map<String, Long> stages;
        synchronized (s) {
            if (s.calls.isEmpty() && s.stages.isEmpty()) {
                return null;
            }
            calls = List.copyOf(s.calls);
            stages = new LinkedHashMap<>(s.stages);
        }
        return new Summary(
                distinct(calls, Call::provider),
                distinct(calls, Call::model),
                calls.isEmpty() ? null : sumOrNull(calls, c -> c.inputTokens() == null ? null : c.inputTokens().longValue()),
                calls.isEmpty() ? null : sumOrNull(calls, c -> c.outputTokens() == null ? null : c.outputTokens().longValue()),
                calls.isEmpty() ? null : toLong(sumOrNull(calls, Call::latencyMs)),
                calls.size(),
                stages);
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** This thread's open turn (null when none), carried into stream workers by {@link AiTurnContext}. */
    static State currentTurn() {
        return CURRENT.get();
    }

    /** Installs {@code turn} on this thread (null = no turn) and returns the previous one for restoring. */
    static State install(State turn) {
        State previous = CURRENT.get();
        if (turn == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(turn);
        }
        return previous;
    }

    private static String distinct(List<Call> calls, Function<Call, String> f) {
        Set<String> seen = new LinkedHashSet<>();
        calls.stream().map(f).filter(Objects::nonNull).forEach(seen::add);
        return seen.isEmpty() ? null : String.join(",", seen);
    }

    private static Integer sumOrNull(List<Call> calls, Function<Call, Long> f) {
        long total = 0;
        for (Call c : calls) {
            Long v = f.apply(c);
            if (v == null) {
                return null;
            }
            total += v;
        }
        return Math.toIntExact(total);
    }

    private static Long toLong(Integer v) {
        return v == null ? null : v.longValue();
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }
}
