package com.cretas.aims.ai.client;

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
