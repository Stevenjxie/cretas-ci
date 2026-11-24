package com.cretas.aims.ai.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Run with -Dcretas.vision.contract.python=python (requires the Python backend dependencies). */
@EnabledIfSystemProperty(named = "cretas.vision.contract.python", matches = ".+")
class PythonLLMClientFastApiVisionContractTest {
    @TempDir Path tempDir;

    @Test
    void visionUsesTheCallingFactoryInFastApiAndPrefetchAndFactorylessRequestsNeverLeaveJava() throws Exception {
        Path fixture = Path.of("../../python/tests/llm_vision_contract_server.py").toAbsolutePath().normalize();
        Path portFile = tempDir.resolve("port");
        Path logFile = tempDir.resolve("python.log");
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        String secret = HexFormat.of().formatHex(random);
        var processBuilder = new ProcessBuilder(System.getProperty("cretas.vision.contract.python"),
                fixture.toString(), portFile.toString())
                .directory(tempDir.toFile()).redirectErrorStream(true).redirectOutput(logFile.toFile());
        processBuilder.environment().put("INTERNAL_API_SECRET", secret);
        processBuilder.environment().put("PYTHON_DOTENV_DISABLED", "1");
        Process fixtureProcess = processBuilder.start();
        try {
            var mapper = new ObjectMapper();
            var http = new OkHttpClient.Builder().connectTimeout(300, TimeUnit.MILLISECONDS).build();
            String baseUrl = awaitServer(fixtureProcess, portFile, logFile, http, mapper);
            var client = new PythonLLMClient(baseUrl, http, mapper);
            ReflectionTestUtils.setField(client, "warehouseVisionInternalSecret", secret);

            byte[] photo = {1, 2};
            assertThat(client.visionChat("F006", photo, "image/png", "Read 机密测试产品"))
                    .isEqualTo("contract-ok");
            assertThat(client.visionChatWarehouse("FOOD_0000_001", photo, "image/png", "Read 机密测试产品"))
                    .isEqualTo("contract-ok");
            assertThatThrownBy(() -> client.visionChat(null, photo, "image/png", "no identity"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> client.visionChat("PLATFORM", photo, "image/png", "platform"))
                    .isInstanceOf(IllegalArgumentException.class);

            var observation = status(baseUrl, http, mapper);
            assertThat(observation.path("requests").asInt()).isEqualTo(2);
            assertThat(observation.path("provider_calls").asInt()).isEqualTo(2);
            assertThat(observation.path("middleware_factories").toString())
                    .isEqualTo("[\"F006\",\"FOOD_0000_001\"]");
            assertThat(observation.path("factories").toString()).isEqualTo("[\"F006\",\"FOOD_0000_001\"]");
        } finally {
            fixtureProcess.destroy();
            if (!fixtureProcess.waitFor(5, TimeUnit.SECONDS)) {
                fixtureProcess.destroyForcibly().waitFor();
            }
        }
    }

    private String awaitServer(Process process, Path port, Path log, OkHttpClient http, ObjectMapper mapper)
            throws Exception {
        for (int attempt = 0; attempt < 150 && process.isAlive(); attempt++) {
            if (Files.exists(port)) {
                String baseUrl = "http://127.0.0.1:" + Files.readString(port);
                try {
                    status(baseUrl, http, mapper);
                    return baseUrl;
                } catch (IOException notListeningYet) {
                    // Uvicorn may still be starting after binding the socket.
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Python vision fixture did not start:\n" + Files.readString(log));
    }

    private JsonNode status(String baseUrl, OkHttpClient http, ObjectMapper mapper) throws IOException {
        try (var response = http.newCall(new Request.Builder().url(baseUrl + "/health").build()).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("Python fixture health returned HTTP " + response.code());
            }
            return mapper.readTree(response.body().string());
        }
    }
}
