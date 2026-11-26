package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B476: Java→Python 黑湖结构化指标调用走内部密钥 + 已认证身份, 只传结构化参数; 任何失败都抛错 (调用方不得回 0)。 */
class BlacklakeMetricClientContractTest {

    private MockWebServer server;
    private BlacklakeMetricClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.start();
        PythonSmartBIConfig config = new PythonSmartBIConfig();
        config.setUrl(server.url("").toString().replaceAll("/$", ""));
        client = new BlacklakeMetricClient(config, "secret-b476");
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1309L, "LIUSHANMEN", "factory_super_admin"));
        request.addHeader("Authorization", "Bearer user-token");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void tearDown() throws IOException {
        RequestContextHolder.resetRequestAttributes();
        server.shutdown();
    }

    private String call() throws IOException {
        return client.answer("LIUSHANMEN", "defects", LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 22), null);
    }

    @Test
    void sendsStructuredParametersWithInternalIdentity() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"success\":true,\"data\":{\"answer\":\"砍排修油 523.00 KG\"}}"));

        assertThat(call()).isEqualTo("砍排修油 523.00 KG");

        RecordedRequest sent = server.takeRequest();
        assertThat(sent.getPath()).isEqualTo(BlacklakeMetricClient.PATH);
        assertThat(sent.getHeader("X-Internal-Secret")).isEqualTo("secret-b476");
        assertThat(sent.getHeader("X-Factory-Id")).isEqualTo("LIUSHANMEN");
        assertThat(sent.getHeader("X-User-Id")).isEqualTo("1309");
        assertThat(sent.getHeader("X-User-Role")).isEqualTo("factory_super_admin");
        assertThat(sent.getHeader("Authorization")).isEqualTo("Bearer user-token");
        JsonNode body = new ObjectMapper().readTree(sent.getBody().readUtf8());
        List<String> fields = new java.util.ArrayList<>();
        body.fieldNames().forEachRemaining(fields::add);
        // 只有结构化参数, 没有用户原话
        assertThat(fields).containsExactly("factoryId", "metric", "startDate", "endDate");
        assertThat(body.get("metric").asText()).isEqualTo("defects");
        assertThat(body.get("startDate").asText()).isEqualTo("2026-11-16");
    }

    @Test
    void everyFailureShapeThrows() {
        server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"success\":false}"));
        assertThatThrownBy(this::call).isInstanceOf(IOException.class);
        server.enqueue(new MockResponse().setBody("{\"success\":false,\"message\":\"x\"}"));
        assertThatThrownBy(this::call).isInstanceOf(IOException.class);
        server.enqueue(new MockResponse().setBody("{\"success\":true,\"data\":{\"answer\":\" \"}}"));
        assertThatThrownBy(this::call).isInstanceOf(IOException.class);
    }

    @Test
    void missingSecretThrowsWithoutCallingPython() {
        PythonSmartBIConfig config = new PythonSmartBIConfig();
        config.setUrl(server.url("").toString());
        BlacklakeMetricClient unconfigured = new BlacklakeMetricClient(config, "");
        assertThatThrownBy(() -> unconfigured.answer("LIUSHANMEN", "good", LocalDate.of(2026, 11, 16),
                LocalDate.of(2026, 11, 22), null)).isInstanceOf(IOException.class);
        assertThat(server.getRequestCount()).isZero();
    }
}
