package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.dto.python.PythonGeneralAnalysisRequest;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.web.context.request.RequestContextHolder;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PythonSmartBIClientTransportSecurityTest {

    private final List<MockWebServer> servers = new ArrayList<>();
    private AuthenticatedActor.ActorScope actorScope;

    @BeforeEach
    void establishActor() {
        // This fixture models a worker with no servlet request bound.
        RequestContextHolder.resetRequestAttributes();
        actorScope = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "REST-1", "restaurant_manager"));
    }

    @AfterEach
    void tearDown() throws IOException {
        actorScope.close();
        MDC.clear();
        for (MockWebServer server : servers) {
            server.shutdown();
        }
    }

    @Test
    void redirectsAreNeverFollowedAndNeverLeakInternalSecret() throws Exception {
        for (int status : List.of(301, 302, 307, 308)) {
            MockWebServer origin = startServer();
            MockWebServer destination = startServer();
            origin.enqueue(new MockResponse()
                    .setResponseCode(status)
                    .setHeader("Location", destination.url("/capture")));

            PythonSmartBIClient client = newClient(origin, 3, "redirect-secret");

            assertThatThrownBy(() -> client.forecastWithData(
                    List.of(1.0, 2.0, 3.0), 1, "auto"))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("HTTP " + status)
                    .hasMessageNotContaining("redirect-secret");
            assertThat(origin.getRequestCount()).isEqualTo(1);
            assertThat(destination.getRequestCount()).isZero();
        }
    }

    @Test
    void healthProbeRetriesOnceAfterStaleConnection() throws Exception {
        // 2026-10-13 F006: a uvicorn worker restart left a dead keep-alive conn in
        // the pool; the probe failed once and the cached "unavailable" failed all
        // three sheets. One retry on a fresh connection must recover.
        MockWebServer server = startServer();
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        server.enqueue(json(200, "{\"status\":\"healthy\"}"));
        PythonSmartBIClient client = newClient(server, 0, "health-secret");

        assertThat(client.isAvailable()).isTrue();
        assertThat(server.getRequestCount()).isEqualTo(2);
    }

    @Test
    void idleConnectionsAreDroppedBeforeUvicornClosesThem() throws Exception {
        // uvicorn closes idle keep-alive connections after 5s. If the pool keeps them
        // longer, the next GET /health reuses a dead socket ("unexpected end of stream";
        // 2026-10-13 22:14, right after a Python restart, every sheet was rejected).
        assertThat(PythonSmartBIClient.PYTHON_IDLE_KEEP_ALIVE_SECONDS).isLessThan(5);

        MockWebServer server = startServer();
        server.enqueue(json(200, "{\"status\":\"healthy\"}"));
        PythonSmartBIClient client = newClient(server, 0, "pool-secret");
        Field clientField = PythonSmartBIClient.class.getDeclaredField("httpClient");
        clientField.setAccessible(true);
        ConnectionPool pool = ((OkHttpClient) clientField.get(client)).connectionPool();

        assertThat(client.isAvailable()).isTrue();
        assertThat(pool.idleConnectionCount()).isEqualTo(1);   // kept for reuse right after

        long deadline = System.nanoTime() + Duration.ofMillis(4800).toNanos();
        while (pool.idleConnectionCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(pool.idleConnectionCount())
                .as("idle connection must be evicted before uvicorn's 5s keep-alive")
                .isZero();
    }

    @Test
    void healthProbeGivesUpAfterSecondConnectionFailureAndNeverRetriesHttpErrors() throws Exception {
        MockWebServer twiceDown = startServer();
        twiceDown.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        twiceDown.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START));
        twiceDown.enqueue(json(200, "{\"status\":\"healthy\"}"));
        assertThat(newClient(twiceDown, 0, "s").isAvailable()).isFalse();
        assertThat(twiceDown.getRequestCount()).isEqualTo(2);

        MockWebServer unhealthy = startServer();
        unhealthy.enqueue(new MockResponse().setResponseCode(503));
        unhealthy.enqueue(json(200, "{\"status\":\"healthy\"}"));
        assertThat(newClient(unhealthy, 0, "s").isAvailable()).isFalse();
        assertThat(unhealthy.getRequestCount()).isEqualTo(1);
    }

    @Test
    void parseExcelHandsJavaRowsKeyedByTheOriginalHeaders() throws Exception {
        // Real /auto-parse body shape (F006 区域销售, 2026-10-13): rows keyed by the
        // standard names, mappings still carrying the original headers.
        MockWebServer server = startServer();
        server.enqueue(json(200, "{\"success\":true,"
                + "\"headers\":[\"区域\",\"sales_amount\",\"sales_amount_2\"],"
                + "\"fieldMappings\":[{\"originalColumn\":\"区域\",\"standardField\":\"区域\"},"
                + "{\"originalColumn\":\"Q1(万元)\",\"standardField\":\"sales_amount\"},"
                + "{\"originalColumn\":\"Q2(万元)\",\"standardField\":\"sales_amount_2\"}],"
                + "\"previewData\":[{\"区域\":\"上海\",\"sales_amount\":141.9,\"sales_amount_2\":151.1}]}"));
        PythonSmartBIClient client = newClient(server, 0, "parse-secret");

        com.cretas.aims.dto.smartbi.ExcelParseResponse parsed = client.parseExcel(
                new org.springframework.mock.web.MockMultipartFile(
                        "file", "sample.xlsx", "application/octet-stream", new byte[]{1, 2, 3}),
                "F006", null, 2, 0, null, null);

        assertThat(parsed.getHeaders()).containsExactly("区域", "Q1(万元)", "Q2(万元)");
        assertThat(parsed.getPreviewData().get(0)).containsOnlyKeys("区域", "Q1(万元)", "Q2(万元)");
    }

    @Test
    void crossAuthorityAndBlankSecretFailBeforeNetwork() throws Exception {
        MockWebServer origin = startServer();
        MockWebServer other = startServer();
        PythonSmartBIClient client = newClient(origin, 0, "same-origin-secret");

        Field clientField = PythonSmartBIClient.class.getDeclaredField("httpClient");
        clientField.setAccessible(true);
        OkHttpClient securedClient = (OkHttpClient) clientField.get(client);
        Request crossAuthority = new Request.Builder().url(other.url("/capture")).get().build();

        assertThatThrownBy(() -> securedClient.newCall(crossAuthority).execute())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("destination is not permitted");
        assertThat(other.getRequestCount()).isZero();

        PythonSmartBIClient blankSecret = newClient(origin, 0, "   ");
        assertThat(blankSecret.callFinancialDashboard(
                "/generate", Map.of("factory_id", "REST-1"), "REST-1"))
                .isNull();
        assertThat(origin.getRequestCount()).isZero();
    }

    @Test
    void sameAuthorityReceivesExactSecretCorrelationAcceptAndTenant() throws Exception {
        MockWebServer origin = startServer();
        origin.enqueue(json(200, "{\"success\":true}"));
        MDC.put("correlationId", "corr-transport-1");
        PythonSmartBIClient client = newClient(origin, 0, "same-origin-secret");

        Map<String, Object> result = client.callFinancialDashboard(
                "/generate", Map.of("factory_id", "REST-1"), "REST-1");

        assertThat(result).containsEntry("success", true);
        RecordedRequest request = origin.takeRequest();
        assertThat(request.getPath()).isEqualTo("/api/smartbi/financial-dashboard/generate");
        assertThat(request.getHeader("X-Internal-Secret")).isEqualTo("same-origin-secret");
        assertThat(request.getHeader("X-Correlation-ID")).isEqualTo("corr-transport-1");
        assertThat(request.getHeader("X-Factory-Id")).isEqualTo("REST-1");
        assertThat(request.getHeader("Accept")).isEqualTo("application/json");
    }

    @Test
    void nonIdempotentPostIsAttemptedOnceButGetCanUseConfiguredRetry() throws Exception {
        MockWebServer postServer = startServer();
        postServer.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        PythonSmartBIClient postClient = newClient(postServer, 2, "post-secret");

        assertThatThrownBy(() -> postClient.forecastWithData(
                List.of(1.0, 2.0, 3.0), 1, "auto"))
                .isInstanceOf(IOException.class);
        assertThat(postServer.getRequestCount()).isEqualTo(1);

        MockWebServer getServer = startServer();
        getServer.enqueue(new MockResponse().setResponseCode(503));
        getServer.enqueue(json(200, "{\"success\":true,\"report\":{}}"));
        PythonSmartBIClient getClient = newClient(getServer, 1, "get-secret");

        assertThatThrownBy(() -> getClient.forecastWithData(List.of(1.0, 2.0, 3.0), 1, "auto"))
                .isInstanceOf(IOException.class);
        assertThat(getServer.getRequestCount()).isEqualTo(1);
    }

    @Test
    void responseProtocolIsBoundedTypedAndSanitized() throws Exception {
        MockWebServer nonJsonServer = startServer();
        nonJsonServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html")
                .setBody("<html>not json</html>"));
        PythonSmartBIClient nonJsonClient = newClient(nonJsonServer, 0, "type-secret");
        assertThatThrownBy(() -> nonJsonClient.forecastWithData(
                List.of(1.0, 2.0, 3.0), 1, "auto"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("unsupported response");

        MockWebServer oversizedServer = startServer();
        oversizedServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{}")
                .setHeader("Content-Length", 256L * 1024L * 1024L + 1L));
        PythonSmartBIClient oversizedClient = newClient(oversizedServer, 0, "size-secret");
        assertThatThrownBy(() -> oversizedClient.forecastWithData(
                List.of(1.0, 2.0, 3.0), 1, "auto"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("configured limit");

        MockWebServer errorServer = startServer();
        errorServer.enqueue(new MockResponse()
                .setResponseCode(500)
                .setChunkedBody("TOP-SECRET-UPSTREAM-BODY".repeat(1024), 257));
        PythonSmartBIClient errorClient = newClient(errorServer, 0, "transport-secret");
        assertThatThrownBy(() -> errorClient.forecastWithData(
                List.of(1.0, 2.0, 3.0), 1, "auto"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HTTP 500")
                .hasMessageNotContaining("TOP-SECRET")
                .hasMessageNotContaining("transport-secret");

        PythonSmartBIClient.BoundedInputStream chunkedBoundary =
                new PythonSmartBIClient.BoundedInputStream(
                        new ByteArrayInputStream(new byte[9]), 8L);
        try {
            assertThatThrownBy(chunkedBoundary::readAllBytes)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("configured limit");
        } finally {
            chunkedBoundary.closeDelegate();
        }
    }

    @Test
    void generalAnalysisStreamIsSingleAttemptBoundedTypedAndSanitized() throws Exception {
        MockWebServer errorServer = startServer();
        errorServer.enqueue(new MockResponse()
                .setResponseCode(503)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("PRIVATE-DOWNSTREAM-DETAIL"));
        PythonSmartBIClient errorClient = newClient(errorServer, 3, "stream-secret");

        assertThatThrownBy(() -> errorClient.streamGeneralAnalysis(
                "REST-1", "7", "restaurant_manager", streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable")
                .hasMessageNotContaining("PRIVATE-DOWNSTREAM-DETAIL")
                .hasMessageNotContaining("stream-secret");
        assertThat(errorServer.getRequestCount()).isEqualTo(1);

        MockWebServer wrongTypeServer = startServer();
        wrongTypeServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"success\":true}"));
        assertThatThrownBy(() -> newClient(wrongTypeServer, 0, "type-secret")
                .streamGeneralAnalysis(
                        "REST-1", null, null, streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable");

        MockWebServer incompleteServer = startServer();
        incompleteServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: chunk\ndata: \"partial only\"\n\n"));
        assertThatThrownBy(() -> newClient(incompleteServer, 0, "done-secret")
                .streamGeneralAnalysis(
                        "REST-1", null, null, streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable");

        MockWebServer oversizedServer = startServer();
        oversizedServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: done\ndata: {\"success\":true,\"answer\":\"ok\"}\n\n")
                .setHeader("Content-Length", 16L * 1024L * 1024L + 1L));
        assertThatThrownBy(() -> newClient(oversizedServer, 0, "size-secret")
                .streamGeneralAnalysis(
                        "REST-1", null, null, streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable");
    }

    @Test
    void generalAnalysisStreamNeverFollowsRedirectOrAcceptsUnknownAndErrorEvents()
            throws Exception {
        MockWebServer redirectOrigin = startServer();
        MockWebServer redirectDestination = startServer();
        redirectOrigin.enqueue(new MockResponse()
                .setResponseCode(307)
                .setHeader("Location", redirectDestination.url("/capture")));
        assertThatThrownBy(() -> newClient(redirectOrigin, 3, "redirect-stream-secret")
                .streamGeneralAnalysis(
                        "REST-1", null, null, streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable")
                .hasMessageNotContaining("redirect-stream-secret");
        assertThat(redirectOrigin.getRequestCount()).isEqualTo(1);
        assertThat(redirectDestination.getRequestCount()).isZero();

        MockWebServer unknownEventServer = startServer();
        unknownEventServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: private-debug\ndata: \"TOP-SECRET\"\n\n"));
        assertThatThrownBy(() -> newClient(unknownEventServer, 0, "unknown-secret")
                .streamGeneralAnalysis(
                        "REST-1", null, null, streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable")
                .hasMessageNotContaining("TOP-SECRET");

        MockWebServer errorEventServer = startServer();
        errorEventServer.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: error\ndata: \"PRIVATE-PYTHON-ERROR\"\n\n"));
        assertThatThrownBy(() -> newClient(errorEventServer, 0, "event-secret")
                .streamGeneralAnalysis(
                        "REST-1", null, null, streamRequest(), event -> { }))
                .isInstanceOf(IOException.class)
                .hasMessage("Python SmartBI general analysis stream is unavailable")
                .hasMessageNotContaining("PRIVATE-PYTHON-ERROR")
                .hasMessageNotContaining("event-secret");
    }

    @Test
    void downstreamConsumerDisconnectDoesNotPoisonPythonCircuitBreaker() throws Exception {
        MockWebServer origin = startServer();
        origin.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("event: chunk\ndata: \"answer\"\n\n"
                        + "event: done\ndata: {\"success\":true,\"answer\":\"answer\"}\n\n"));
        PythonSmartBIClient client = newClient(origin, 0, "consumer-secret");

        assertThatThrownBy(() -> client.streamGeneralAnalysis(
                "REST-1", null, null, streamRequest(),
                event -> { throw new IOException("browser disconnected"); }))
                .isInstanceOf(IOException.class)
                .hasMessage("General analysis stream delivery was interrupted")
                .hasMessageNotContaining("browser disconnected");

        Field breakerField = PythonSmartBIClient.class.getDeclaredField("circuitBreaker");
        breakerField.setAccessible(true);
        PythonServiceCircuitBreaker breaker =
                (PythonServiceCircuitBreaker) breakerField.get(client);
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 0L);
    }

    @Test
    void downstreamConsumerRuntimeFailureDoesNotPoisonPythonAvailabilityOrCircuitBreaker()
            throws Exception {
        MockWebServer origin = startServer();
        String healthyStream = "event: chunk\ndata: \"answer\"\n\n"
                + "event: done\ndata: {\"success\":true,\"answer\":\"answer\"}\n\n";
        origin.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(healthyStream));
        origin.enqueue(new MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(healthyStream));
        PythonSmartBIClient client = newClient(origin, 0, "runtime-consumer-secret");
        Field availabilityField = PythonSmartBIClient.class.getDeclaredField("serviceAvailable");
        availabilityField.setAccessible(true);
        java.util.concurrent.atomic.AtomicBoolean availability =
                (java.util.concurrent.atomic.AtomicBoolean) availabilityField.get(client);
        availability.set(true);
        Field breakerField = PythonSmartBIClient.class.getDeclaredField("circuitBreaker");
        breakerField.setAccessible(true);
        PythonServiceCircuitBreaker breaker =
                (PythonServiceCircuitBreaker) breakerField.get(client);
        Field stateField = PythonServiceCircuitBreaker.class.getDeclaredField("state");
        stateField.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.concurrent.atomic.AtomicReference<PythonServiceCircuitBreaker.CircuitState> state =
                (java.util.concurrent.atomic.AtomicReference<PythonServiceCircuitBreaker.CircuitState>)
                        stateField.get(breaker);
        state.set(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);

        assertThatThrownBy(() -> client.streamGeneralAnalysis(
                "REST-1", null, null, streamRequest(),
                event -> { throw new IllegalStateException("emitter already complete"); }))
                .isInstanceOf(IOException.class)
                .hasMessage("General analysis stream delivery was interrupted")
                .hasMessageNotContaining("emitter already complete");

        assertThat(breaker.getState())
                .isEqualTo(PythonServiceCircuitBreaker.CircuitState.HALF_OPEN);
        assertThat(breaker.getMetrics())
                .containsEntry("totalRequests", 1L)
                .containsEntry("totalFailures", 0L);
        assertThat(availability).isTrue();

        client.streamGeneralAnalysis(
                "REST-1", null, null, streamRequest(), event -> { });

        assertThat(breaker.getState())
                .isEqualTo(PythonServiceCircuitBreaker.CircuitState.CLOSED);
        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 0L);
        assertThat(breaker.getMetrics()).containsEntry("totalRequests", 2L);
        assertThat(availability).isTrue();
        assertThat(breaker.isCallPermitted()).isTrue();
    }

    @Test
    void dynamicEndpointAllowlistsRejectBeforeNetwork() throws Exception {
        MockWebServer origin = startServer();
        PythonSmartBIClient client = newClient(origin, 0, "allowlist-secret");

        assertThat(client.callFinancialDashboard(
                "/../health", Map.of(), "REST-1")).isNull();
        assertThat(client.callRevenueReport(
                "/api/smartbi/REST-1/revenue-report/generate",
                Map.of(), "REST-1", "restaurant_manager")).isNull();
        assertThat(client.callRevenueReport(
                "/api/smartbi/REST-1/revenue-report/prepare",
                Map.of(), "../REST-1", "restaurant_manager")).isNull();
        assertThat(origin.getRequestCount()).isZero();
    }

    @Test
    void scopedJsonAndSseRetainAuthenticatedIdentityWithoutRetainingAnalysis() throws Exception {
        MockWebServer origin = startServer();
        origin.enqueue(json(200, "{\"success\":true,\"answer\":\"fixture\"}"));
        origin.enqueue(new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                .setBody("event: chunk\ndata: \"fixture\"\n\nevent: done\ndata: {\"success\":true,\"answer\":\"fixture\"}\n\n"));
        PythonSmartBIClient client = newClient(origin, 0, "fixture-secret");

        client.analyzeGeneralForScopedRead("REST-1", PythonGeneralAnalysisRequest.builder()
                .message("授权范围成本").allowTenantDataFallback(false).build());
        var query = new PythonSmartBIClient.GeneralAnalysisCall(
                "授权范围成本", List.of(Map.of("batchId", 89)), "time_range_cost", null, false, 20, false);
        client.streamGeneralAnalysisForScopedRead("REST-1", query, event -> {});

        for (String path : List.of("/api/chat/general-analysis", "/api/chat/general-analysis-stream")) {
            RecordedRequest outgoing = origin.takeRequest();
            assertThat(outgoing.getPath()).isEqualTo(path);
            assertThat(outgoing.getHeader(PythonSmartBIClient.NO_CAPTURE_HEADER)).isEqualTo("1");
            assertThat(outgoing.getHeader("X-Factory-Id")).isEqualTo("REST-1");
            assertThat(outgoing.getHeader("X-User-Id")).isEqualTo("7");
            var body = new ObjectMapper().readTree(outgoing.getBody().readUtf8());
            assertThat(body.path("session_id").asText("")).isEmpty();
            assertThat(body.path("allow_tenant_data_fallback").asBoolean(true)).isFalse();
        }
    }

    @Test
    void invalidConfiguredBaseIsRejectedAtConstruction() throws Exception {
        MockWebServer origin = startServer();
        for (String invalid : List.of(
                "ftp://localhost:8083",
                "http://user:password@localhost:8083",
                origin.url("/nested").toString(),
                origin.url("/?query=yes").toString(),
                origin.url("/#fragment").toString())) {
            PythonSmartBIConfig config = config(invalid, 0);
            assertThatThrownBy(() -> new PythonSmartBIClient(
                    config, new OkHttpClient(), new ObjectMapper(), breaker(), "secret"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(origin.getRequestCount()).isZero();
    }

    private PythonSmartBIClient newClient(MockWebServer server, int maxRetries, String secret)
            throws Exception {
        // 127.0.0.1, not "localhost": MockWebServer listens on IPv4 only, and where localhost also
        // resolves to ::1 (GitHub-hosted runners, prod 47) the health-probe retry is sent to the
        // next route, ::1, and is refused. Prod's python-smartbi.url uses 127.0.0.1 for the same reason.
        return new PythonSmartBIClient(
                config(server.url("/").newBuilder().host("127.0.0.1").build().toString(), maxRetries),
                new OkHttpClient.Builder()
                        .callTimeout(Duration.ofSeconds(5))
                        .build(),
                new ObjectMapper(),
                breaker(),
                secret);
    }

    private static PythonSmartBIClient.GeneralAnalysisCall streamRequest() {
        return new PythonSmartBIClient.GeneralAnalysisCall(
                "analyze", null, "time_range_cost", null, false, 0, false);
    }

    private static PythonSmartBIConfig config(String baseUrl, int maxRetries) {
        PythonSmartBIConfig config = new PythonSmartBIConfig();
        config.setEnabled(true);
        config.setUrl(baseUrl);
        config.setConnectTimeout(1000);
        config.setTimeout(3000);
        config.setMaxRetries(maxRetries);
        return config;
    }

    private static PythonServiceCircuitBreaker breaker() throws Exception {
        PythonServiceCircuitBreaker breaker = new PythonServiceCircuitBreaker();
        setBreakerField(breaker, "failureThreshold", 100);
        setBreakerField(breaker, "openDurationMs", 100L);
        setBreakerField(breaker, "halfOpenMaxCalls", 2);
        setBreakerField(breaker, "successThresholdInHalfOpen", 2);
        return breaker;
    }

    private static void setBreakerField(
            PythonServiceCircuitBreaker breaker, String name, Object value) throws Exception {
        Field field = PythonServiceCircuitBreaker.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(breaker, value);
    }

    private MockWebServer startServer() throws IOException {
        MockWebServer server = new MockWebServer();
        server.start();
        servers.add(server);
        return server;
    }

    private static MockResponse json(int status, String body) {
        return new MockResponse()
                .setResponseCode(status)
                .setHeader("Content-Type", "application/json")
                .setBody(body);
    }
}
