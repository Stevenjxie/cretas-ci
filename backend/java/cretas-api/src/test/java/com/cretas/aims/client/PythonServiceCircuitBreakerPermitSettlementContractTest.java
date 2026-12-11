package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B674: every breaker permit acquired by {@link PythonSmartBIClient} is settled exactly once on every exit.
 *
 * <p>Before the fix, an interrupted retry back-off or a RuntimeException escaping a call left the
 * HALF_OPEN probe slot taken. Two leaked probes (half-open-max-calls = 2) made the breaker reject
 * every later call for good, which blocked Python Food KB feedback writes.
 *
 * <p>The breaker here is a recording subclass of the production class: it keeps every permit the client
 * acquires and, per permit, which settlement actually flipped it to settled (SUCCESS / FAILURE / NEUTRAL).
 * "Settled exactly once" is asserted on that record, not inferred from the state alone.
 */
class PythonServiceCircuitBreakerPermitSettlementContractTest {

    private static final String SECRET = "b674-breaker-secret";
    private static final String FACTORY = "F_B674";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private MockWebServer server;
    private RecordingBreaker breaker;
    private ScriptedInterceptor script;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        breaker = new RecordingBreaker();
        setBreakerField("failureThreshold", 1);
        setBreakerField("openDurationMs", 60000L);
        setBreakerField("halfOpenMaxCalls", 2);
        setBreakerField("successThresholdInHalfOpen", 2);
        script = new ScriptedInterceptor();
    }

    @AfterEach
    void tearDown() throws IOException {
        Thread.interrupted(); // never leak an interrupt flag into other tests
        server.shutdown();
    }

    // ---------------------------------------------------------------- interruption

    @Test
    void halfOpenProbeInterruptedDuringBackOffIsNeutralKeepsInterruptFlagAndBreakerRecovers() throws Exception {
        PythonSmartBIClient client = newClient(1);
        openThenExpire();

        script.next(Step.INTERRUPT_THEN_IO);
        Throwable thrown = invokeExpectingFailure(client, "executeWithRetry",
                new Class<?>[]{Request.class, Class.class}, getRequest(), Map.class);

        assertThat(thrown).isInstanceOf(IOException.class).hasMessage("请求被中断");
        assertThat(Thread.interrupted()).as("interrupt flag must survive settlement").isTrue();
        assertThat(script.calls.get()).as("the interrupted call really ran once").isEqualTo(1);
        assertThat(breaker.acquired).hasSize(1);
        assertSettledExactlyOnce(breaker.acquired.get(0), "NEUTRAL");
        assertThat(halfOpenCallCount()).isZero();
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 1L);

        succeedTwiceAndClose(client);
    }

    @Test
    void typeReferenceOverloadInterruptedDuringBackOffIsNeutralAndKeepsInterruptFlag() throws Exception {
        PythonSmartBIClient client = newClient(1);
        openThenExpire();

        script.next(Step.INTERRUPT_THEN_IO);
        Throwable thrown = invokeExpectingFailure(client, "executeWithRetry",
                new Class<?>[]{Request.class, TypeReference.class}, getRequest(),
                new TypeReference<Map<String, Object>>() {});

        assertThat(thrown).isInstanceOf(IOException.class).hasMessage("请求被中断");
        assertThat(Thread.interrupted()).as("interrupt flag must survive settlement").isTrue();
        assertThat(breaker.acquired).hasSize(1);
        assertSettledExactlyOnce(breaker.acquired.get(0), "NEUTRAL");
        assertThat(halfOpenCallCount()).isZero();

        succeedTwiceAndClose(client);
    }

    // ---------------------------------------------------------------- escaping RuntimeException

    @Test
    void halfOpenFeedbackProbeThatThrowsRuntimeExceptionIsNeutralAndBreakerRecovers() throws Exception {
        PythonSmartBIClient client = newClient(0);
        openThenExpire();

        script.next(Step.RUNTIME);
        assertThatThrownBy(() -> client.submitFoodKBFeedback(FACTORY, Map.of("query", "q")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(script.calls.get()).isEqualTo(1);
        assertThat(breaker.acquired).hasSize(1);
        assertSettledExactlyOnce(breaker.acquired.get(0), "NEUTRAL");
        assertThat(halfOpenCallCount()).isZero();
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 1L);

        succeedTwiceAndClose(client);
    }

    @Test
    void factoryChartAndVisionProbesThatThrowRuntimeExceptionAreNeutral() throws Exception {
        PythonSmartBIClient client = newClient(0);
        openThenExpire();

        script.next(Step.RUNTIME);
        assertThat(invokeExpectingFailure(client, "executeFactoryChartAnalysisOnce",
                new Class<?>[]{Request.class}, postRequest()))
                .isInstanceOf(IllegalStateException.class);
        script.next(Step.RUNTIME);
        assertThat(invokeExpectingFailure(client, "executeVisionPreparation",
                new Class<?>[]{Request.class}, postRequest()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(script.calls.get()).isEqualTo(2);
        assertThat(breaker.acquired).hasSize(2);
        assertSettledExactlyOnce(breaker.acquired.get(0), "NEUTRAL");
        assertSettledExactlyOnce(breaker.acquired.get(1), "NEUTRAL");
        assertThat(halfOpenCallCount()).isZero();

        succeedTwiceAndClose(client);
    }

    // ---------------------------------------------------------------- original bug scenario

    @Test
    void bothLeakedProbesOfTheOriginalScenarioNoLongerBlockFeedbackWritesForever() throws Exception {
        PythonSmartBIClient client = newClient(1);
        openThenExpire();

        // probe 1: interrupted in the retry back-off
        script.next(Step.INTERRUPT_THEN_IO);
        invokeExpectingFailure(client, "executeWithRetry",
                new Class<?>[]{Request.class, Class.class}, getRequest(), Map.class);
        assertThat(Thread.interrupted()).isTrue();
        // probe 2: a RuntimeException escapes the feedback write
        script.next(Step.RUNTIME);
        assertThatThrownBy(() -> client.submitFoodKBFeedback(FACTORY, Map.of("query", "q")))
                .isInstanceOf(IllegalStateException.class);

        // Before B674 both half-open slots stayed taken here and every later call was rejected.
        assertThat(halfOpenCallCount()).isZero();
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);

        server.enqueue(json("{\"success\":true,\"data\":{}}"));
        assertThat(client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"))).containsEntry("success", true);
        server.enqueue(json("{\"success\":true,\"data\":{}}"));
        assertThat(client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"))).containsEntry("success", true);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);

        assertThat(breaker.acquired).hasSize(4);
        assertSettledExactlyOnce(breaker.acquired.get(0), "NEUTRAL");
        assertSettledExactlyOnce(breaker.acquired.get(1), "NEUTRAL");
        assertSettledExactlyOnce(breaker.acquired.get(2), "SUCCESS");
        assertSettledExactlyOnce(breaker.acquired.get(3), "SUCCESS");
        assertThat(server.getRequestCount()).as("leaked probes never reached Python").isEqualTo(2);
    }

    // ---------------------------------------------------------------- every outcome, exactly once

    @Test
    void everyOutcomeSettlesItsPermitExactlyOnceAndCountsOnce() throws Exception {
        PythonSmartBIClient client = newClient(1);
        setBreakerField("failureThreshold", 100);

        // success
        server.enqueue(json("{\"success\":true,\"data\":{}}"));
        client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
        // real failure (non-retryable POST, upstream 500)
        server.enqueue(json("{\"detail\":\"boom\"}").setResponseCode(500));
        client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
        // policy rejection
        server.enqueue(json("{\"detail\":{\"reason\":\"FOOD_KB_IDENTITY_DENIED\"}}").setResponseCode(403));
        client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
        // escaping RuntimeException
        script.next(Step.RUNTIME);
        assertThatThrownBy(() -> client.submitFoodKBFeedback(FACTORY, Map.of("query", "q")))
                .isInstanceOf(IllegalStateException.class);
        // interruption in back-off
        script.next(Step.INTERRUPT_THEN_IO);
        invokeExpectingFailure(client, "executeWithRetry",
                new Class<?>[]{Request.class, Class.class}, getRequest(), Map.class);
        assertThat(Thread.interrupted()).isTrue();

        assertThat(breaker.acquired).hasSize(5);
        assertSettledExactlyOnce(breaker.acquired.get(0), "SUCCESS");
        assertSettledExactlyOnce(breaker.acquired.get(1), "FAILURE");
        assertSettledExactlyOnce(breaker.acquired.get(2), "NEUTRAL");
        assertSettledExactlyOnce(breaker.acquired.get(3), "NEUTRAL");
        assertSettledExactlyOnce(breaker.acquired.get(4), "NEUTRAL");
        // the finally backstop runs after recordSuccess/recordFailure but must not count a second time
        assertThat(breaker.getMetrics())
                .containsEntry("totalRequests", 2L)
                .containsEntry("totalFailures", 1L);
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    // ================================================================ helpers

    private void succeedTwiceAndClose(PythonSmartBIClient client) throws Exception {
        int before = breaker.acquired.size();
        for (int i = 0; i < 2; i++) {
            server.enqueue(json("{\"success\":true,\"data\":{}}"));
            assertThat(client.submitFoodKBFeedback(FACTORY, Map.of("query", "q")))
                    .as("half-open probe %s must be allowed and succeed", i + 1)
                    .containsEntry("success", true);
        }
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);
        assertThat(breaker.acquired).hasSize(before + 2);
        assertSettledExactlyOnce(breaker.acquired.get(before), "SUCCESS");
        assertSettledExactlyOnce(breaker.acquired.get(before + 1), "SUCCESS");
    }

    private void openThenExpire() {
        breaker.recordFailure(); // failureThreshold = 1 -> OPEN
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        AtomicLong time = (AtomicLong) ReflectionTestUtils.getField(breaker, "lastStateChangeTime");
        time.set(System.currentTimeMillis() - 120000L);
    }

    private int halfOpenCallCount() {
        return ((AtomicInteger) ReflectionTestUtils.getField(breaker, "halfOpenCallCount")).get();
    }

    private void assertSettledExactlyOnce(PythonServiceCircuitBreaker.CallPermit permit, String outcome) {
        assertThat(isReleased(permit)).as("permit settled").isTrue();
        assertThat(breaker.effective.get(permit)).as("effective settlements of this permit").containsExactly(outcome);
    }

    private static boolean isReleased(PythonServiceCircuitBreaker.CallPermit permit) {
        try {
            Field released = PythonServiceCircuitBreaker.CallPermit.class.getDeclaredField("released");
            released.setAccessible(true);
            return released.getBoolean(permit);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Throwable invokeExpectingFailure(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method method = PythonSmartBIClient.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        try {
            method.invoke(target, args);
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
        throw new AssertionError(name + " was expected to fail");
    }

    private Request getRequest() {
        return new Request.Builder().url(server.url("/api/b674/read")).get().build();
    }

    private Request postRequest() {
        return new Request.Builder().url(server.url("/api/b674/write"))
                .post(RequestBody.create(JSON, "{}")).build();
    }

    private static MockResponse json(String body) {
        return new MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json").setBody(body);
    }

    private PythonSmartBIClient newClient(int maxRetries) {
        PythonSmartBIConfig config = new PythonSmartBIConfig();
        config.setEnabled(true);
        config.setUrl(server.url("/").toString());
        config.setConnectTimeout(1000);
        config.setTimeout(3000);
        config.setMaxRetries(maxRetries);
        config.setHealthCheckInterval(30000);
        OkHttpClient base = new OkHttpClient.Builder()
                .callTimeout(Duration.ofSeconds(5))
                .addInterceptor(script)
                .build();
        return new PythonSmartBIClient(config, base, new ObjectMapper(), breaker, SECRET);
    }

    private void setBreakerField(String name, Object value) throws Exception {
        Field field = PythonServiceCircuitBreaker.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(breaker, value);
    }

    private enum Step { INTERRUPT_THEN_IO, RUNTIME }

    /** Runs before the client's own interceptors; scripted steps never reach the server. */
    private static final class ScriptedInterceptor implements Interceptor {
        private final Deque<Step> steps = new ArrayDeque<>();
        private final AtomicInteger calls = new AtomicInteger();

        void next(Step step) {
            steps.add(step);
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Step step = steps.poll();
            if (step == null) return chain.proceed(chain.request());
            calls.incrementAndGet();
            if (step == Step.RUNTIME) throw new IllegalStateException("b674 escaping runtime failure");
            // The client's back-off Thread.sleep then throws InterruptedException at once.
            Thread.currentThread().interrupt();
            throw new IOException("b674 transient failure before back-off");
        }
    }

    /** The production breaker, recording which call actually settled each permit. */
    private static final class RecordingBreaker extends PythonServiceCircuitBreaker {
        final List<CallPermit> acquired = new ArrayList<>();
        final Map<CallPermit, List<String>> effective = new IdentityHashMap<>();

        @Override
        public synchronized CallPermit acquireCallPermit() {
            CallPermit permit = super.acquireCallPermit();
            if (permit != null) acquired.add(permit);
            return permit;
        }

        @Override
        public synchronized void recordSuccess(CallPermit permit) {
            boolean before = permit != null && isReleased(permit);
            super.recordSuccess(permit);
            note(permit, before, "SUCCESS");
        }

        @Override
        public synchronized void recordFailure(CallPermit permit) {
            boolean before = permit != null && isReleased(permit);
            super.recordFailure(permit);
            note(permit, before, "FAILURE");
        }

        @Override
        public synchronized void releaseNeutral(CallPermit permit) {
            boolean before = permit != null && isReleased(permit);
            super.releaseNeutral(permit);
            note(permit, before, "NEUTRAL");
        }

        private void note(CallPermit permit, boolean releasedBefore, String outcome) {
            if (permit != null && !releasedBefore && isReleased(permit)) {
                effective.computeIfAbsent(permit, p -> new ArrayList<>()).add(outcome);
            }
        }
    }
}
