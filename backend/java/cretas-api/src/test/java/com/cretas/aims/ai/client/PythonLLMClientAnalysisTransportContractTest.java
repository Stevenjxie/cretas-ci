package com.cretas.aims.ai.client;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.client.PythonAnalysisIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import okio.Okio;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class PythonLLMClientAnalysisTransportContractTest {
    private static final String REPLY = """
            {"choices":[{"message":{"content":"analysis result"},"finish_reason":"stop"}]}
            """;

    @Test
    void parameterExtractionKeepsChatWireCompatibilityAndItsOwnCaller() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(REPLY));
            var llm = client(server.url("/").toString().replaceFirst("/$", ""));

            assertThat(llm.chatForExtraction("Extract fields", "Task 314", 0.1))
                    .isEqualTo("analysis result");
            var sent = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(sent).isNotNull();
            assertThat(sent.getPath()).isEqualTo("/api/llm/chat");
            var body = new ObjectMapper().readTree(sent.getBody().readUtf8());
            assertThat(body.path("slot").asText()).isEqualTo("chat");
            assertThat(body.path("caller").asText()).isEqualTo("llm.parameter_extraction");
            assertThat(body.path("temperature").asDouble()).isEqualTo(0.1);
        }
    }

    @Test
    void textPartsKeepTheChatSlotAndErrorDetails() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{\"error\":{\"message\":\"text request rejected\"}}"));
            var request = new ChatCompletionRequest();
            request.setMessages(List.of(ChatMessage.builder().role("user")
                    .content(List.of(ChatMessage.ContentPart.text("Read this text"))).build()));
            var response = client(server.url("/").toString().replaceFirst("/$", "")).chatCompletion(request);
            var sent = server.takeRequest(1, TimeUnit.SECONDS);

            assertThat(sent).isNotNull();
            var body = new ObjectMapper().readTree(sent.getBody().readUtf8());
            assertThat(body.path("slot").asText()).isEqualTo("chat");
            assertThat(response.getErrorMessage()).contains("text request rejected");
        }
    }

    @Test
    void sopPagesUseTheRestrictedVisionCallerAndKeepTheirOrder() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(REPLY));
            var request = new ChatCompletionRequest();
            request.setMessages(List.of(ChatMessage.builder().role("user").content(List.of(
                    ChatMessage.ContentPart.image("cGFnZS0x"),
                    ChatMessage.ContentPart.image("cGFnZS0y"))).build()));
            var response = client(server.url("/").toString().replaceFirst("/$", ""))
                    .chatCompletionForSopVision("F006", request);
            var sent = server.takeRequest(1, TimeUnit.SECONDS);

            assertThat(sent).isNotNull();
            assertThat(sent.getPath()).isEqualTo("/api/llm/chat");
            assertThat(sent.getHeader("X-Factory-Id")).isEqualTo("F006");
            var body = new ObjectMapper().readTree(sent.getBody().readUtf8());
            assertThat(body.path("caller").asText()).isEqualTo("sop.vision");
            assertThat(body.path("slot").asText()).isEqualTo("vl");
            var images = body.at("/messages/0/content");
            assertThat(images.at("/0/image_url/url").asText()).endsWith(",cGFnZS0x");
            assertThat(images.at("/1/image_url/url").asText()).endsWith(",cGFnZS0y");
            assertThat(response.getContent()).isEqualTo("analysis result");
        }
    }

    @Test
    void visionGetsTheLinkButRequestAndErrorLogsDoNotContainItsQuery() throws Exception {
        String image = "https://oss.example/document.png?test-signature=temporary";
        var logger = (Logger) LoggerFactory.getLogger(PythonLLMClient.class);
        Level original = logger.getLevel();
        var capture = new ListAppender<ILoggingEvent>();
        capture.start();
        logger.addAppender(capture);
        logger.setLevel(Level.DEBUG);
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(500).setBody("Could not fetch " + image));
            server.enqueue(new MockResponse().setBody("{\"error\":{\"message\":\"Could not fetch " + image + "\"}}"));
            server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"" + image + "\"}}]}"));
            var request = new ChatCompletionRequest();
            request.setMessages(List.of(ChatMessage.userWithImageUrl("Read this attachment", image)));
            var localClient = client(server.url("/").toString().replaceFirst("/$", ""));
            var result = localClient.chatCompletionForVision("F006", request);

            var sent = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(sent).isNotNull();
            var body = new ObjectMapper().readTree(sent.getBody().readUtf8());
            assertThat(body.path("slot").asText()).isEqualTo("vl");
            assertThat(sent.getHeader("X-Factory-Id")).isEqualTo("F006");
            assertThat(sent.getHeader("X-Internal-Secret")).isEqualTo("test-only-secret");
            assertThat(body.path("messages").toString()).contains(image);
            assertThat(result.hasError()).isTrue();
            assertThat(result.getErrorMessage()).doesNotContain("test-signature");
            assertThat(localClient.chatCompletionForVision("F006", request).hasError()).isTrue();
            assertThat(localClient.chatCompletionForVision("F006", request).getContent()).isEqualTo(image);
            assertThat(capture.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(message -> message.contains("media HTTP error"))
                    .anyMatch(message -> message.contains("[LLM_USAGE]") && message.contains("status=error"))
                    .noneMatch(message -> message.contains("test-signature"));
            assertThat(capture.list).allMatch(event -> event.getThrowableProxy() == null);
        } finally {
            logger.setLevel(original);
            logger.detachAppender(capture);
            capture.stop();
        }
    }

    @Test
    void firstAnalysisAfterServerIdleTimeoutUsesFreshConnection() throws Exception {
        var idlePeriodEnded = new CompletableFuture<Boolean>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor();
             var server = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(7_000);
            var serverCalls = executor.submit(() -> {
                try (Socket first = server.accept()) {
                    respondToAnalysis(first, "first prompt");
                    // Match Uvicorn's 5-second keep-alive timeout.
                    long idleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    first.setSoTimeout(5_000);
                    try {
                        boolean closedByClient = first.getInputStream().read() == -1;
                        TimeUnit.NANOSECONDS.sleep(Math.max(0, idleDeadline - System.nanoTime()));
                        idlePeriodEnded.complete(closedByClient);
                    } catch (SocketTimeoutException idleExpired) {
                        // Send FIN without reading another POST or resetting the socket.
                        first.shutdownOutput();
                        idlePeriodEnded.complete(false);
                    }
                    try (Socket second = server.accept()) {
                        respondToAnalysis(second, "second prompt");
                    }
                }
                return null;
            });

            var client = client("http://127.0.0.1:" + server.getLocalPort());
            assertThat(analyze(client, "first prompt").getContent()).isEqualTo("analysis result");
            boolean clientClosedFirst = idlePeriodEnded.get(7, TimeUnit.SECONDS);
            // Under the old pool the peer has sent its idle FIN before this call.
            var result = analyze(client, "second prompt");
            assertThat(result.getContent()).as("second analysis error: %s", result.getErrorMessage())
                    .isEqualTo("analysis result");
            assertThat(clientClosedFirst).as("client expired its connection before the server").isTrue();
            serverCalls.get(7, TimeUnit.SECONDS);
        }
    }

    /**
     * B019: the #2058 post-deploy check only saw 「当前时间范围内暂无销售数据」, which SalesAnalysisServiceImpl
     * returns from buildEmptyDashboard() without calling the model. These cases cover a data-bearing analysis:
     * a multi-row sales prompt, a chunked CJK reply, reuse inside the pool window and a fresh socket after it.
     */
    @Test
    void dataBearingAnalysisReusesWarmConnectionThenOpensFreshOneAfterIdleWindow() throws Exception {
        String prompt = salesRowsPrompt(400);
        String content = "本期销售额前三产品合计占比 62.4%，其中 10 月与 11 月对比如下。".repeat(300);
        String reply = new ObjectMapper().writeValueAsString(java.util.Map.of("choices", List.of(java.util.Map.of(
                "message", java.util.Map.of("content", content), "finish_reason", "stop"))));
        try (var server = new MockWebServer()) {
            for (int i = 0; i < 3; i++) server.enqueue(new MockResponse().setChunkedBody(reply, 1024));
            var client = client(server.url("/").toString().replaceFirst("/$", ""));

            var first = analyze(client, prompt);
            var warm = analyze(client, prompt);
            TimeUnit.MILLISECONDS.sleep(4_600);
            var afterIdle = analyze(client, prompt);

            for (var result : List.of(first, warm, afterIdle)) {
                assertThat(result.getContent()).as("analysis error: %s", result.getErrorMessage()).isEqualTo(content);
            }
            var sent = List.of(server.takeRequest(1, TimeUnit.SECONDS), server.takeRequest(1, TimeUnit.SECONDS),
                    server.takeRequest(1, TimeUnit.SECONDS));
            for (var request : sent) {
                assertThat(request).isNotNull();
                assertThat(request.getBody().readUtf8()).contains("2026-11-30").contains("2026-10-01");
            }
            assertThat(sent).extracting(okhttp3.mockwebserver.RecordedRequest::getSequenceNumber)
                    .as("warm call reuses the socket; the call after the pool window opens a new one")
                    .containsExactly(0, 1, 0);
        }
    }

    private static String salesRowsPrompt(int rows) {
        var prompt = new StringBuilder("按月对比销售数据（跨 10 月与 11 月）：\n");
        for (int i = 0; i < rows; i++) {
            int day = i % 30 + 1;
            String date = i < rows / 2 ? String.format("2026-10-%02d", day) : String.format("2026-11-%02d", day);
            prompt.append(date).append(",产品").append(i % 17).append(",销售额 ").append(1000 + i * 7).append(" 元\n");
        }
        return prompt.toString();
    }

    @Test
    void doesNotReplayAPostWhenServerReadsItAndDisconnects() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody(REPLY));
            server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
            server.enqueue(new MockResponse().setBody(REPLY));
            var client = client(server.url("/").toString().replaceFirst("/$", ""));

            assertThat(analyze(client, "warm connection").getContent()).isEqualTo("analysis result");
            assertThat(analyze(client, "processed before disconnect").hasError()).isTrue();

            assertThat(server.getRequestCount()).isEqualTo(2);
            assertThat(server.takeRequest(1, TimeUnit.SECONDS)).isNotNull();
            var processed = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(processed).isNotNull();
            assertThat(processed.getSequenceNumber()).isEqualTo(1);
            assertThat(processed.getMethod()).isEqualTo("POST");
            assertThat(processed.getBody().readUtf8()).contains("processed before disconnect");
        }
    }

    @Test
    void analysisPostDoesNotFollowRedirect() throws Exception {
        try (var server = new MockWebServer(); var destination = new MockWebServer()) {
            destination.enqueue(new MockResponse().setBody(REPLY));
            server.enqueue(new MockResponse().setResponseCode(302)
                    .setHeader("Location", destination.url("/capture")));

            var result = analyze(client(server.url("/").toString().replaceFirst("/$", "")), "redirect");

            assertThat(result.getErrorMessage()).contains("HTTP 302");
            assertThat(server.getRequestCount()).isOne();
            assertThat(destination.getRequestCount()).isZero();
        }
    }

    @Test
    void doesNotReplayAPostOnImmediateRetryAfterResponse() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(503).setHeader("Retry-After", "0"));
            server.enqueue(new MockResponse().setBody(REPLY));
            var client = client(server.url("/").toString().replaceFirst("/$", ""));

            var result = analyze(client, "processed before HTTP error");

            assertThat(result.getErrorMessage()).contains("HTTP 503");
            assertThat(server.getRequestCount()).isOne();
            var processed = server.takeRequest(1, TimeUnit.SECONDS);
            assertThat(processed).isNotNull();
            assertThat(processed.getBody().readUtf8()).contains("processed before HTTP error");
        }
    }

    private static PythonLLMClient client(String url) {
        var transport = new OkHttpClient.Builder().readTimeout(7, TimeUnit.SECONDS).build();
        var client = new PythonLLMClient(url, transport, new ObjectMapper());
        ReflectionTestUtils.setField(client, "warehouseVisionInternalSecret", "test-only-secret");
        return client;
    }

    private static ChatCompletionResponse analyze(PythonLLMClient client, String prompt) throws IOException {
        var request = new ChatCompletionRequest();
        request.setMessages(List.of(ChatMessage.user(prompt)));
        return client.chatCompletionForAnalysis(request, PythonAnalysisIdentity.forJob("TEST_FACTORY"));
    }

    private static void respondToAnalysis(Socket socket, String prompt) throws IOException {
        socket.setSoTimeout(7_000);
        var input = Okio.buffer(Okio.source(socket));
        assertThat(input.readUtf8LineStrict()).isEqualTo("POST /api/llm/chat HTTP/1.1");
        int contentLength = 0;
        String header;
        while (!(header = input.readUtf8LineStrict()).isEmpty()) {
            if (header.regionMatches(true, 0, "Content-Length:", 0, "Content-Length:".length())) {
                contentLength = Integer.parseInt(header.substring("Content-Length:".length()).trim());
            }
        }
        assertThat(input.readUtf8(contentLength)).contains(prompt);

        byte[] body = REPLY.getBytes(StandardCharsets.UTF_8);
        var output = socket.getOutputStream();
        output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        output.write(body);
        output.flush();
    }
}
