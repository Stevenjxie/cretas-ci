package com.cretas.aims.ai.client;

import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PythonLLMClientInternalSecretContractTest {
    private static final String SECRET = "unit-only-internal-secret";
    private static final String REPLY = """
            {"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}
            """;

    @ParameterizedTest
    @CsvSource({
            "chat, POST, /api/llm/chat",
            "stream, POST, /api/llm/chat-stream",
            "tools, POST, /api/llm/tool-call",
            "health, GET, /health"
    })
    void attachesServiceCredential(String operation, String method, String path) throws Exception {
        try (var server = new MockWebServer()) {
            var client = client(server);
            var prompt = ChatCompletionRequest.simple("test", "system", "test message");
            switch (operation) {
                case "chat" -> {
                    server.enqueue(new MockResponse().setBody(REPLY));
                    assertThat(client.chatCompletion(prompt).getContent()).isEqualTo("ok");
                }
                case "stream" -> {
                    server.enqueue(new MockResponse()
                            .setHeader("Content-Type", "text/event-stream").setBody("data: [DONE]\n\n"));
                    client.chatCompletionStream(prompt, ignored -> {}, ignored -> {});
                }
                case "tools" -> {
                    server.enqueue(new MockResponse().setBody(REPLY));
                    assertThat(client.chatCompletionWithTools(prompt.getMessages(), List.of(), "auto").getContent())
                            .isEqualTo("ok");
                }
                case "health" -> {
                    server.enqueue(new MockResponse().setBody("{\"llmProvidersReady\":true}"));
                    assertThat(client.isAvailable()).isTrue();
                }
                default -> throw new IllegalArgumentException(operation);
            }

            var request = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getMethod()).isEqualTo(method);
            assertThat(request.getPath()).isEqualTo(path);
            assertThat(request.getHeaders().values("X-Internal-Secret")).containsExactly(SECRET);
        }
    }

    @Test
    void healthRedirectDoesNotForwardTheCredential() throws Exception {
        try (var server = new MockWebServer(); var otherService = new MockWebServer()) {
            var client = client(server);
            otherService.enqueue(new MockResponse().setBody("{\"llmProvidersReady\":true}"));
            server.enqueue(new MockResponse().setResponseCode(302)
                    .setHeader("Location", otherService.url("/health")));

            assertThat(client.isAvailable()).isFalse();
            var request = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getHeader("X-Internal-Secret")).isEqualTo(SECRET);
            assertThat(otherService.getRequestCount()).isZero();
        }
    }

    private PythonLLMClient client(MockWebServer server) {
        var client = new PythonLLMClient(server.url("/").toString().replaceFirst("/$", ""),
                new OkHttpClient(), new ObjectMapper());
        ReflectionTestUtils.setField(client, "warehouseVisionInternalSecret", SECRET);
        return client;
    }
}
