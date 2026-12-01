package com.cretas.aims.ai.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI-LLM-TOOLS-P01-1130 INT review: {@link AiTurnContext#propagate} must restore the thread's state from
 * <em>before</em> the task, not blindly clear it. If a wrapped task ever runs on the submitting thread
 * itself (CallerRunsPolicy, direct executor, nested run), clearing would wipe the request's own turn and
 * every later tool / model call of that request would be dropped from its audit row. Also pins that the
 * model-usage collector (not just the tool list) is carried to the worker and taken off afterwards.
 */
class AiTurnContextTest {

    private ExecutorService worker;

    @BeforeEach
    void setUp() {
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
        worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "ai-turn-context-test"));
    }

    @AfterEach
    void tearDown() throws Exception {
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
        worker.shutdownNow();
        worker.awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    void runningOnTheSubmittingThreadKeepsThatThreadsOwnTurn() {
        AiTurnToolTrace.beginTurn();
        AiTurnLlmUsage.beginTurn();
        AiTurnToolTrace.record("before", 1L, AiTurnToolTrace.STATUS_OK);

        // caller-runs: the wrapped task executes right here on the request thread
        AiTurnContext.propagate(() -> {
            AiTurnToolTrace.record("inside", 2L, AiTurnToolTrace.STATUS_OK);
            AiTurnLlmUsage.recordCall("p", "m-inside", 1, 1, 5L);
        }).run();

        assertThat(AiTurnToolTrace.active()).as("request thread still has its turn").isTrue();
        assertThat(AiTurnLlmUsage.active()).as("request thread still has its usage turn").isTrue();
        AiTurnToolTrace.record("after", 3L, AiTurnToolTrace.STATUS_OK);
        AiTurnLlmUsage.recordCall("p", "m-after", 1, 1, 5L);

        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::toolName)
                .containsExactly("before", "inside", "after");
        AiTurnLlmUsage.Summary usage = AiTurnLlmUsage.snapshot();
        assertThat(usage).isNotNull();
        assertThat(usage.calls()).isEqualTo(2);
    }

    @Test
    void workerRecordsModelUsageIntoSubmittersTurnAndIsTakenOffAfterwards() throws Exception {
        AiTurnToolTrace.beginTurn();
        AiTurnLlmUsage.beginTurn();
        Runnable task = AiTurnContext.propagate(() -> {
            AiTurnLlmUsage.recordCall("dashscope", "m-worker", 10, 20, 30L);
            AiTurnToolTrace.record("worker_tool", 4L, AiTurnToolTrace.STATUS_OK);
        });
        worker.submit(task).get(5, TimeUnit.SECONDS);

        AiTurnLlmUsage.Summary usage = AiTurnLlmUsage.snapshot();
        assertThat(usage).as("worker's model call landed in the request turn").isNotNull();
        assertThat(usage.model()).isEqualTo("m-worker");
        assertThat(usage.inputTokens()).isEqualTo(10);
        assertThat(AiTurnToolTrace.snapshot()).extracting(AiTurnToolTrace.Entry::toolName)
                .containsExactly("worker_tool");

        AtomicReference<Boolean> usageActive = new AtomicReference<>();
        AtomicReference<Boolean> toolsActive = new AtomicReference<>();
        worker.submit(() -> {
            usageActive.set(AiTurnLlmUsage.active());
            toolsActive.set(AiTurnToolTrace.active());
        }).get(5, TimeUnit.SECONDS);
        assertThat(usageActive.get()).as("worker usage turn removed after the task").isFalse();
        assertThat(toolsActive.get()).as("worker tool turn removed after the task").isFalse();
    }
}
