package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.foodknowledge.FoodKnowledgeQueryTool;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * food-kb feedback 的三个 Java→Python 调用必须带 X-Factory-Id (P0, 2026-08-25).
 *
 * <p>Python 侧 {@code food_kb/api/feedback.py} 的四个端点已改成从
 * {@code request.state.factory_id} 取租户并 fail-closed 401。Java→Python 走
 * internal-secret 分支, 那条分支的租户**只来自 X-Factory-Id 头**
 * (auth_middleware.py: {@code scope["state"]["factory_id"] = internal_factory}).
 *
 * <p>此前这三个方法一个头都不带 —— 结果是 {@code /feedback/stats} 拿到的是
 * **全平台**统计 (含所有租户 rating&lt;=2 的用户原话与 AI 回答), 写进去的行
 * 也没有租户归属。
 *
 * <p>⚠️ 这条测试守的是「头发出去了」这个行为。它不能替代 Python 侧那套跨租户
 * 断言 ({@code tests/test_food_kb_feedback_tenant_isolation.py}) —— 两边各守
 * 一半, 缺任一半这条链就断。
 */
class PythonSmartBIClientFoodKBTenantHeaderTest {

    private static final String SECRET = "food-kb-internal-secret";
    private static final String FACTORY = "F_TENANT_A";

    private final List<MockWebServer> servers = new ArrayList<>();

    @AfterEach
    void tearDown() throws IOException {
        for (MockWebServer server : servers) {
            server.shutdown();
        }
    }

    @Test
    void queryForwardsTenantAndInternalSecret() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"success\":true,\"data\":[]}"));
        PythonSmartBIClient client = newClient(server);
        assertThat(client.queryFoodKnowledge(FACTORY, "query", null, 5)).containsEntry("success", true);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getHeader("X-Factory-Id")).isEqualTo(FACTORY);
        assertThat(request.getHeader("X-Internal-Secret")).isEqualTo(SECRET);
    }

    @Test
    void toolUsesTrustedContextAndRejectsInvalidFactoryBeforeNetwork() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"success\":true,\"data\":[]}"));
        PythonSmartBIClient client = spy(newClient(server));
        doReturn(true).when(client).isAvailable();
        doReturn(Map.of()).when(client).extractFoodEntities(anyString());
        FoodKnowledgeQueryTool tool = new FoodKnowledgeQueryTool();
        ReflectionTestUtils.setField(tool, "pythonClient", client);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ToolCall call = new ToolCall();
        ToolCall.FunctionCall function = new ToolCall.FunctionCall();
        function.setName("food_knowledge_query");
        function.setArguments("{\"query\":\"q\",\"factoryId\":\"F_B\"}");
        call.setFunction(function);
        tool.execute(call, Map.of("factoryId", FACTORY, "userId", 1L));
        RecordedRequest request = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.getHeader("X-Factory-Id")).isEqualTo(FACTORY);
        assertThat(request.getHeader("X-Internal-Secret")).isEqualTo(SECRET);
        clearInvocations(client);
        tool.execute(call, Map.of("factoryId", "bad factory", "userId", 1L));
        assertThatThrownBy(() -> tool.execute(call, Map.of("userId", 1L)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("factoryId");
        verifyNoInteractions(client);
        assertThat(server.getRequestCount()).isEqualTo(1);
    }

    @Test
    void submitFeedbackForwardsTenantHeader() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"success\":true,\"id\":1}"));
        PythonSmartBIClient client = newClient(server);

        Map<String, Object> result = client.submitFoodKBFeedback(
                FACTORY, Map.of("query", "q", "rating", 5));

        assertThat(result).containsEntry("success", true);
        RecordedRequest recorded = server.takeRequest();
        assertThat(recorded.getHeader("X-Factory-Id")).isEqualTo(FACTORY);
        assertThat(recorded.getHeader("X-Internal-Secret")).isEqualTo(SECRET);
    }

    @Test
    void logQueryForwardsTenantHeader() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"success\":true}"));
        PythonSmartBIClient client = newClient(server);

        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));

        assertThat(server.takeRequest().getHeader("X-Factory-Id")).isEqualTo(FACTORY);
    }

    @Test
    void statsForwardsTenantHeader() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"success\":true,\"total\":0}"));
        PythonSmartBIClient client = newClient(server);

        Map<String, Object> result = client.getFoodKBFeedbackStats(FACTORY);

        assertThat(result).containsEntry("success", true);
        assertThat(server.takeRequest().getHeader("X-Factory-Id")).isEqualTo(FACTORY);
    }

    /**
     * fail-closed: 拿不到租户就**不发这个请求**。
     *
     * <p>⛔ 不许退化成「不带头照发」—— 那正是缺陷本身 (Python 那边会 401,
     * 但在改 Python 之前它返回的是全平台数据)。
     */
    @Test
    void missingTenantNeverReachesTheNetwork() throws Exception {
        MockWebServer server = startServer();
        PythonSmartBIClient client = newClient(server);

        assertThat(client.submitFoodKBFeedback(null, Map.of("query", "q")))
                .containsEntry("success", false);
        assertThat(client.logFoodKBQuery(null, Map.of("query", "q")))
                .containsEntry("success", false);
        assertThat(client.getFoodKBFeedbackStats(null))
                .containsEntry("success", false);

        assertThat(server.getRequestCount()).isZero();
    }

    @Test
    void policyRejectionsPreserveHealthAndAllowToolQuery() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"status\":\"healthy\"}"));
        for (int i = 0; i < 6; i++) {
            int status = i % 2 == 0 ? 503 : 403;
            String reason = status == 503 ? "FOOD_KB_WRITES_PAUSED" : "FOOD_KB_IDENTITY_DENIED";
            server.enqueue(json("{\"detail\":{\"reason\":\"" + reason + "\"}}").setResponseCode(status));
        }
        server.enqueue(json("{\"success\":true,\"data\":[]}"));
        PythonSmartBIClient client = spy(newClient(server));
        PythonServiceCircuitBreaker breaker = (PythonServiceCircuitBreaker) ReflectionTestUtils.getField(client, "circuitBreaker");
        setBreakerField(breaker, "failureThreshold", 5);
        assertThat(client.isAvailable()).isTrue();
        for (int i = 0; i < 6; i++) {
            Map<String, Object> result = i % 2 == 0 ? client.logFoodKBQuery(FACTORY, Map.of("query", "q"))
                    : client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
            assertThat(result).containsEntry("success", false).containsKey("reason");
        }
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 0L);
        assertThat(client.isAvailable()).isTrue();
        doReturn(Map.of()).when(client).extractFoodEntities(anyString());
        FoodKnowledgeQueryTool tool = new FoodKnowledgeQueryTool();
        ReflectionTestUtils.setField(tool, "pythonClient", client);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ToolCall call = new ToolCall();
        ToolCall.FunctionCall function = new ToolCall.FunctionCall();
        function.setName("food_knowledge_query");
        function.setArguments("{\"query\":\"q\"}");
        call.setFunction(function);
        assertThat(tool.execute(call, Map.of("factoryId", FACTORY, "userId", 1L)))
                .contains("documentCount").doesNotContain("fallback");
        assertThat(server.getRequestCount()).isEqualTo(8);
        for (int i = 0; i < 7; i++) server.takeRequest();
        assertThat(server.takeRequest().getPath()).contains("/query");
    }

    @Test
    void unmarked503AndUnreachableServerCountAsFailures() throws Exception {
        MockWebServer server = startServer();
        server.enqueue(json("{\"status\":\"healthy\"}"));
        server.enqueue(json("{\"detail\":\"server down\"}").setResponseCode(503));
        PythonSmartBIClient client = newClient(server);
        PythonServiceCircuitBreaker breaker = (PythonServiceCircuitBreaker) ReflectionTestUtils.getField(client, "circuitBreaker");
        assertThat(client.isAvailable()).isTrue();
        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 1L);
        assertThat(client.isAvailable()).isFalse();
        server.shutdown();
        servers.remove(server);
        client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 2L);
    }

    @Test
    void policyRejectionsKeepRealFailureCount() throws Exception {
        MockWebServer server = startServer();
        PythonSmartBIClient client = newClient(server);
        PythonServiceCircuitBreaker breaker = (PythonServiceCircuitBreaker) ReflectionTestUtils.getField(client, "circuitBreaker");
        setBreakerField(breaker, "failureThreshold", 3);
        for (int i = 0; i < 2; i++) {
            server.enqueue(json("{} ").setResponseCode(503));
            client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        }
        server.enqueue(policy(403));
        assertThat(client.submitFoodKBFeedback(FACTORY, Map.of("query", "q")))
                .containsEntry("reason", "FOOD_KB_IDENTITY_DENIED");
        assertThat(breaker.getMetrics()).containsEntry("consecutiveFailures", 2).containsEntry("totalFailures", 2L);
        server.enqueue(json("{}").setResponseCode(503));
        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
    }

    @Test
    void halfOpenPolicyIsNeutralAndReleasesSlotUntilRealSuccessOrFailure() throws Exception {
        MockWebServer server = startServer();
        PythonSmartBIClient client = newClient(server);
        PythonServiceCircuitBreaker breaker = (PythonServiceCircuitBreaker) ReflectionTestUtils.getField(client, "circuitBreaker");
        setBreakerField(breaker, "failureThreshold", 1);
        setBreakerField(breaker, "openDurationMs", 60000L);
        server.enqueue(json("{}").setResponseCode(503));
        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        expireOpen(breaker);
        for (int i = 0; i < 6; i++) {
            int status = i % 2 == 0 ? 503 : 403;
            server.enqueue(policy(status));
            Map<String, Object> result = i % 2 == 0 ? client.logFoodKBQuery(FACTORY, Map.of("query", "q"))
                    : client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
            assertThat(result).containsEntry("reason", status == 503 ? "FOOD_KB_WRITES_PAUSED" : "FOOD_KB_IDENTITY_DENIED");
            assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
            assertThat(breaker.getMetrics()).containsEntry("consecutiveFailures", 1).containsEntry("totalFailures", 1L);
        }
        server.enqueue(json("{\"success\":true,\"data\":[]}"));
        assertThat(client.queryFoodKnowledge(FACTORY, "q", null, 5)).containsEntry("success", true);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
        server.enqueue(policy(503));
        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
        server.enqueue(json("{\"success\":true,\"data\":[]}"));
        assertThat(client.queryFoodKnowledge(FACTORY, "q", null, 5)).containsEntry("success", true);
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);
        server.enqueue(json("{}").setResponseCode(503));
        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        expireOpen(breaker);
        server.enqueue(policy(403));
        client.submitFoodKBFeedback(FACTORY, Map.of("query", "q"));
        server.enqueue(json("{}").setResponseCode(503));
        client.logFoodKBQuery(FACTORY, Map.of("query", "q"));
        assertThat(breaker.getState()).isEqualTo(PythonServiceCircuitBreaker.CircuitState.OPEN);
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 3L);
        assertThat(server.getRequestCount()).isEqualTo(13);
    }

    @Test
    void staleOrRepeatedNeutralReleaseCannotFreeAnotherProbe() throws Exception {
        PythonServiceCircuitBreaker breaker = breaker();
        setBreakerField(breaker, "failureThreshold", 1);
        setBreakerField(breaker, "openDurationMs", 60000L);
        PythonServiceCircuitBreaker.CallPermit closedPermit = breaker.acquireCallPermit();
        breaker.recordFailure();
        expireOpen(breaker);
        PythonServiceCircuitBreaker.CallPermit oldPermit = breaker.acquireCallPermit();
        breaker.recordFailure();
        expireOpen(breaker);
        PythonServiceCircuitBreaker.CallPermit current1 = breaker.acquireCallPermit();
        PythonServiceCircuitBreaker.CallPermit current2 = breaker.acquireCallPermit();
        assertThat(breaker.acquireCallPermit()).isNull();
        breaker.releaseNeutral(closedPermit);
        breaker.releaseNeutral(oldPermit);
        assertThat(breaker.acquireCallPermit()).isNull();
        breaker.releaseNeutral(current1);
        PythonServiceCircuitBreaker.CallPermit replacement = breaker.acquireCallPermit();
        assertThat(replacement).isNotNull();
        breaker.releaseNeutral(current1);
        assertThat(breaker.acquireCallPermit()).isNull();
        breaker.releaseNeutral(current2);
        breaker.releaseNeutral(replacement);
    }

    private static MockResponse policy(int status) {
        String reason = status == 503 ? "FOOD_KB_WRITES_PAUSED" : "FOOD_KB_IDENTITY_DENIED";
        return json("{\"detail\":{\"reason\":\"" + reason + "\"}}").setResponseCode(status);
    }

    private static void expireOpen(PythonServiceCircuitBreaker breaker) {
        java.util.concurrent.atomic.AtomicLong time = (java.util.concurrent.atomic.AtomicLong)
                ReflectionTestUtils.getField(breaker, "lastStateChangeTime");
        time.set(System.currentTimeMillis() - 120000L);
    }

    // ---------------------------------------------------------------

    private MockWebServer startServer() throws IOException {
        MockWebServer server = new MockWebServer();
        server.start();
        servers.add(server);
        return server;
    }

    private static MockResponse json(String body) {
        return new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body);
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
                SECRET);
    }

    private static PythonServiceCircuitBreaker breaker() throws Exception {
        PythonServiceCircuitBreaker breaker = new PythonServiceCircuitBreaker();
        setBreakerField(breaker, "failureThreshold", 100);
        setBreakerField(breaker, "openDurationMs", 100L);
        setBreakerField(breaker, "halfOpenMaxCalls", 2);
        setBreakerField(breaker, "successThresholdInHalfOpen", 2);
        return breaker;
    }

    private static void setBreakerField(PythonServiceCircuitBreaker breaker,
                                        String name, Object value) throws Exception {
        Field field = PythonServiceCircuitBreaker.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(breaker, value);
    }
}
