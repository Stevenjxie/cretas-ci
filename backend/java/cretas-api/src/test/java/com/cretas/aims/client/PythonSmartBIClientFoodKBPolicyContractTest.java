package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B549 (SEC-FOODKB-STATS r3 的 STATS-R2-2 / STATS-R3-1).
 *
 * <p>一、Food KB 策略拒绝只在响应满足完整契约时才不计入熔断。Python 生产应用 (main.py) 发出的是统一错误信封外加
 * {@code detail.reason}, 由 {@code backend/python/tests/test_food_kb_policy_rejection_contract.py} 钉住;
 * 这里钉 Java 接得住那个形状, 并且「只是含有 reason 文字」的异常响应照常记失败。
 *
 * <p>二、真实成功/失败按许可代次结算: 上一轮半开 (或熔断前) 发出的请求迟到的结果, 不能计入新一轮探测。
 */
class PythonSmartBIClientFoodKBPolicyContractTest {

    private static final String FACTORY = "F_TENANT_A";
    private static final String PAUSED = "FOOD_KB_WRITES_PAUSED";
    private static final String DENIED = "FOOD_KB_IDENTITY_DENIED";

    private final List<MockWebServer> servers = new ArrayList<>();

    @AfterEach
    void tearDown() throws IOException {
        for (MockWebServer server : servers) server.shutdown();
    }

    // ------------------------------------------------------------------ 策略响应契约

    /** 与 Python food_kb_policy_rejection_handler 的输出逐字段一致。 */
    private static String productionEnvelope(String reason) {
        return "{\"success\":false,\"data\":null,\"message\":\"知识库写入已暂停\",\"code\":\"" + reason
                + "\",\"detail\":{\"reason\":\"" + reason + "\"}}";
    }

    @Test
    void productionEnvelopeAndBareDetailAreNeutralPolicyRejections() throws Exception {
        MockWebServer server = startServer();
        PythonSmartBIClient client = newClient(server);
        PythonServiceCircuitBreaker breaker = breakerOf(client);
        // 先放一个刚通过的健康检查缓存: isAvailable() 在 healthCheckInterval 内只读缓存, 不发 /health。
        // 否则它会向没排队响应的 MockWebServer 发 GET /health, 读超时两次后恒为 false (与被测行为无关)。
        markHealthy(client);

        server.enqueue(body(503, "application/json", productionEnvelope(PAUSED)));
        assertThat(client.logFoodKBQuery(FACTORY, Map.of("query", "q")))
                .containsEntry("success", false).containsEntry("reason", PAUSED).containsEntry("status", 503);
        server.enqueue(body(403, "application/json; charset=utf-8", productionEnvelope(DENIED)));
        assertThat(client.submitFoodKBFeedback(FACTORY, Map.of("query", "q")))
                .containsEntry("reason", DENIED).containsEntry("status", 403);
        // 未挂统一处理器的应用 (FastAPI 缺省) 只发 detail。
        server.enqueue(body(503, "application/json", "{\"detail\":{\"reason\":\"" + PAUSED + "\"}} \n"));
        assertThat(client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"))).containsEntry("reason", PAUSED);

        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 0L).containsEntry("consecutiveFailures", 0);
        // 策略拒绝不能把客户端标成不可用 (真实失败路径会 serviceAvailable.set(false))。
        assertThat(client.isAvailable()).as("policy rejections must not mark Python unavailable").isTrue();
        // 3 次业务请求, 没有额外的 /health 探测: 上一行读的是缓存, 不是现场探测的结果。
        assertThat(server.getRequestCount()).isEqualTo(3);
    }

    private static void markHealthy(PythonSmartBIClient client) {
        ((java.util.concurrent.atomic.AtomicBoolean) ReflectionTestUtils.getField(client, "serviceAvailable")).set(true);
        ((AtomicLong) ReflectionTestUtils.getField(client, "lastHealthCheck")).set(System.currentTimeMillis());
    }

    @Test
    void responsesOutsideTheFullContractAreCountedAsRealFailures() throws Exception {
        String bare = "{\"detail\":{\"reason\":\"" + PAUSED + "\"}}";
        Map<String, MockResponse> rejected = new LinkedHashMap<>();
        rejected.put("html media type", body(503, "text/html", bare));
        rejected.put("text media type", body(503, "text/plain", bare));
        rejected.put("vendor json media type", body(503, "application/problem+json", bare));
        rejected.put("missing media type", new MockResponse().setResponseCode(503).setBody(bare));
        rejected.put("trailing document", body(503, "application/json", bare + "{}"));
        rejected.put("trailing garbage", body(503, "application/json", bare + "<html>"));
        rejected.put("truncated", body(503, "application/json", bare.substring(0, bare.length() - 1)));
        rejected.put("duplicate detail", body(503, "application/json",
                "{\"detail\":{\"reason\":\"OTHER\"},\"detail\":{\"reason\":\"" + PAUSED + "\"}}"));
        rejected.put("duplicate reason", body(503, "application/json",
                "{\"detail\":{\"reason\":\"" + PAUSED + "\",\"reason\":\"" + PAUSED + "\"}}"));
        rejected.put("extra top-level field", body(503, "application/json",
                "{\"detail\":{\"reason\":\"" + PAUSED + "\"},\"trace\":\"x\"}"));
        rejected.put("extra detail field", body(503, "application/json",
                "{\"detail\":{\"reason\":\"" + PAUSED + "\",\"hint\":\"x\"}}"));
        rejected.put("reason not text", body(503, "application/json", "{\"detail\":{\"reason\":[\"" + PAUSED + "\"]}}"));
        rejected.put("detail not object", body(503, "application/json", "{\"detail\":\"" + PAUSED + "\"}"));
        rejected.put("array root", body(503, "application/json", "[" + bare + "]"));
        rejected.put("unknown reason", body(503, "application/json", "{\"detail\":{\"reason\":\"FOOD_KB_SOMETHING\"}}"));
        rejected.put("503 with the 403 reason", body(503, "application/json", "{\"detail\":{\"reason\":\"" + DENIED + "\"}}"));
        rejected.put("403 with the 503 reason", body(403, "application/json", bare));
        rejected.put("500 with a policy reason", body(500, "application/json", bare));
        rejected.put("success true", body(503, "application/json",
                "{\"success\":true,\"detail\":{\"reason\":\"" + PAUSED + "\"}}"));
        rejected.put("data present", body(503, "application/json",
                "{\"data\":{\"rows\":1},\"detail\":{\"reason\":\"" + PAUSED + "\"}}"));
        rejected.put("message not text", body(503, "application/json",
                "{\"message\":{\"reason\":\"x\"},\"detail\":{\"reason\":\"" + PAUSED + "\"}}"));
        rejected.put("oversized", body(503, "application/json",
                "{\"message\":\"" + "x".repeat(8192) + "\",\"detail\":{\"reason\":\"" + PAUSED + "\"}}"));
        // main.py 通用 HTTPException 处理器把 detail 压成 message 后的旧形状: 没有 detail, 不是策略响应。
        rejected.put("flattened generic envelope", body(503, "application/json",
                "{\"success\":false,\"data\":null,\"message\":\"{'reason': '" + PAUSED + "'}\",\"code\":\"INTERNAL_ERROR\"}"));

        List<String> wronglyNeutral = new ArrayList<>();
        for (Map.Entry<String, MockResponse> entry : rejected.entrySet()) {
            MockWebServer server = startServer();
            PythonSmartBIClient client = newClient(server);
            PythonServiceCircuitBreaker breaker = breakerOf(client);
            server.enqueue(entry.getValue());
            Map<String, Object> result = client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
            boolean countedAsFailure = Long.valueOf(1L).equals(breaker.getMetrics().get("totalFailures"))
                    && Integer.valueOf(1).equals(breaker.getMetrics().get("consecutiveFailures"));
            if (!countedAsFailure || result.containsKey("reason") || !Boolean.FALSE.equals(result.get("success"))) {
                wronglyNeutral.add(entry.getKey());
            }
        }
        assertThat(rejected).hasSize(23);
        assertThat(wronglyNeutral).as("responses wrongly treated as a policy rejection").isEmpty();
    }

    @Test
    void aContractShapedBodyOnAnotherFoodKBPathIsStillAFailure() throws Exception {
        MockWebServer server = startServer();
        PythonSmartBIClient client = newClient(server);
        PythonServiceCircuitBreaker breaker = breakerOf(client);
        server.enqueue(body(503, "application/json", productionEnvelope(PAUSED)));
        assertThat(client.queryFoodKnowledge(FACTORY, "q", null, 5)).doesNotContainKey("reason");
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 1L);
    }

    // ------------------------------------------------------------------ 许可代次

    @Test
    void lateSuccessFromThePreviousHalfOpenRoundDoesNotCountTowardTheNewRound() throws Exception {
        PythonServiceCircuitBreaker breaker = openedBreaker();
        expireOpen(breaker);
        PythonServiceCircuitBreaker.CallPermit oldA = breaker.acquireCallPermit();
        PythonServiceCircuitBreaker.CallPermit oldB = breaker.acquireCallPermit();
        breaker.recordFailure(oldA);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);

        expireOpen(breaker);
        PythonServiceCircuitBreaker.CallPermit current1 = breaker.acquireCallPermit();
        breaker.recordSuccess(oldB);
        breaker.recordSuccess(current1);
        // 成功阈值 2: 旧代的 B 若被计入, 此刻已经 CLOSED。
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
        assertThat(breaker.getMetrics()).containsEntry("staleResultsIgnored", 1L);

        PythonServiceCircuitBreaker.CallPermit current2 = breaker.acquireCallPermit();
        assertThat(current2).isNotNull();
        breaker.recordSuccess(current2);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);
    }

    @Test
    void lateFailureFromBeforeTheOutageOrAnOlderRoundDoesNotReopenTheNewRound() throws Exception {
        PythonServiceCircuitBreaker breaker = breaker();
        setBreakerField(breaker, "failureThreshold", 1);
        setBreakerField(breaker, "openDurationMs", 60000L);
        PythonServiceCircuitBreaker.CallPermit closedEarly = breaker.acquireCallPermit();
        PythonServiceCircuitBreaker.CallPermit closedLate = breaker.acquireCallPermit();
        breaker.recordFailure(closedEarly);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        expireOpen(breaker);
        PythonServiceCircuitBreaker.CallPermit oldProbe = breaker.acquireCallPermit();
        breaker.recordFailure(oldProbe);
        expireOpen(breaker);

        PythonServiceCircuitBreaker.CallPermit probe1 = breaker.acquireCallPermit();
        long brokenBefore = (Long) breaker.getMetrics().get("totalCircuitBroken");
        breaker.recordFailure(closedLate);
        breaker.recordFailure(oldProbe);
        breaker.recordSuccess(oldProbe);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
        assertThat(breaker.getMetrics()).containsEntry("totalCircuitBroken", brokenBefore)
                .containsEntry("staleResultsIgnored", 1L);

        // 阳性对照: 本轮探测的真实失败照样重新熔断, 且同一许可只结算一次。
        breaker.recordFailure(probe1);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        assertThat(breaker.getMetrics()).containsEntry("totalCircuitBroken", brokenBefore + 1);
        long failures = (Long) breaker.getMetrics().get("totalFailures");
        breaker.recordFailure(probe1);
        breaker.recordFailure((PythonServiceCircuitBreaker.CallPermit) null);
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", failures);
    }

    @Test
    void currentRoundResultsStillDriveTheClosedStateMachine() throws Exception {
        PythonServiceCircuitBreaker breaker = breaker();
        setBreakerField(breaker, "failureThreshold", 2);
        breaker.recordFailure(breaker.acquireCallPermit());
        breaker.recordSuccess(breaker.acquireCallPermit());
        breaker.recordFailure(breaker.acquireCallPermit());
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);
        breaker.recordFailure(breaker.acquireCallPermit());
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        assertThat(breaker.getMetrics()).containsEntry("staleResultsIgnored", 0L).containsEntry("totalFailures", 3L);
    }

    @Test
    void theClientSettlesEveryCallThroughItsOwnPermit() throws Exception {
        Path source = Path.of("src/main/java/com/cretas/aims/client/PythonSmartBIClient.java");
        String code = Files.readString(source, StandardCharsets.UTF_8)
                .replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
        assertThat(code).doesNotContain("circuitBreaker.recordSuccess()")
                .doesNotContain("circuitBreaker.recordFailure()")
                .doesNotContain("circuitBreaker.isCallPermitted()");
        assertThat(count(code, "circuitBreaker.acquireCallPermit()")).isEqualTo(5);
        assertThat(count(code, "circuitBreaker.recordSuccess(permit)")
                + count(code, "circuitBreaker.recordFailure(permit)")).isEqualTo(13);
    }

    // ------------------------------------------------------------------ helpers

    private static int count(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + needle.length())) count++;
        return count;
    }

    private static PythonServiceCircuitBreaker openedBreaker() throws Exception {
        PythonServiceCircuitBreaker breaker = breaker();
        setBreakerField(breaker, "failureThreshold", 1);
        setBreakerField(breaker, "openDurationMs", 60000L);
        breaker.recordFailure(breaker.acquireCallPermit());
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        return breaker;
    }

    private static void expireOpen(PythonServiceCircuitBreaker breaker) {
        AtomicLong time = (AtomicLong) ReflectionTestUtils.getField(breaker, "lastStateChangeTime");
        time.set(System.currentTimeMillis() - 120000L);
    }

    private static PythonServiceCircuitBreaker breakerOf(PythonSmartBIClient client) {
        return (PythonServiceCircuitBreaker) ReflectionTestUtils.getField(client, "circuitBreaker");
    }

    private MockWebServer startServer() throws IOException {
        MockWebServer server = new MockWebServer();
        server.start();
        servers.add(server);
        return server;
    }

    private static MockResponse body(int status, String contentType, String body) {
        return new MockResponse().setResponseCode(status).setHeader("Content-Type", contentType).setBody(body);
    }

    private PythonSmartBIClient newClient(MockWebServer server) throws Exception {
        PythonSmartBIConfig config = new PythonSmartBIConfig();
        config.setEnabled(true);
        config.setUrl(server.url("/").toString());
        config.setConnectTimeout(1000);
        config.setTimeout(3000);
        config.setMaxRetries(0);
        config.setHealthCheckInterval(30000);
        return new PythonSmartBIClient(
                config,
                new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(5)).build(),
                new ObjectMapper(),
                breaker(),
                "food-kb-internal-secret");
    }

    private static PythonServiceCircuitBreaker breaker() throws Exception {
        PythonServiceCircuitBreaker breaker = new PythonServiceCircuitBreaker();
        setBreakerField(breaker, "failureThreshold", 100);
        setBreakerField(breaker, "openDurationMs", 100L);
        setBreakerField(breaker, "halfOpenMaxCalls", 2);
        setBreakerField(breaker, "successThresholdInHalfOpen", 2);
        return breaker;
    }

    private static void setBreakerField(PythonServiceCircuitBreaker breaker, String name, Object value) throws Exception {
        Field field = PythonServiceCircuitBreaker.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(breaker, value);
    }
}
