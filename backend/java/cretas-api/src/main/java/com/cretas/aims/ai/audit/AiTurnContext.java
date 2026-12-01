package com.cretas.aims.ai.audit;

/**
 * Carries the submitting thread's AI turn ({@link AiTurnToolTrace} + {@link AiTurnLlmUsage}) into a
 * stream worker task (AI-LLM-TOOLS-P01-1130 INT).
 *
 * <p>Why: the HTTP filter only opens a turn on the request thread; SSE work (intent-sse / enterprise-sse)
 * runs tools through ToolInvocationEntry on pooled worker threads, where without a turn every record is
 * silently dropped and the audit row written on the worker would list no tools.
 *
 * <p>Isolation on reused pool threads: the turn object is captured when the task is <em>submitted</em>
 * and installed only for the task's duration; {@code finally} puts back whatever the worker had before
 * (null for a pool thread), so the next task on the same thread starts from its own submitter's turn or
 * none. A submitter without a turn (scheduled job) hands over "no turn", so the worker records nothing.
 * The request thread's filter clearing its own ThreadLocal afterwards does not affect the worker, which
 * still holds the turn object; collectors lock internally because parallel sub-tasks may share one turn.
 */
public final class AiTurnContext {

    private AiTurnContext() { }

    public static Runnable propagate(Runnable work) {
        java.util.List<AiTurnToolTrace.Entry> tools = AiTurnToolTrace.currentTurn();
        AiTurnLlmUsage.State usage = AiTurnLlmUsage.currentTurn();
        return () -> {
            java.util.List<AiTurnToolTrace.Entry> previousTools = AiTurnToolTrace.install(tools);
            AiTurnLlmUsage.State previousUsage = AiTurnLlmUsage.install(usage);
            try {
                work.run();
            } finally {
                AiTurnToolTrace.install(previousTools);
                AiTurnLlmUsage.install(previousUsage);
            }
        };
    }
}
