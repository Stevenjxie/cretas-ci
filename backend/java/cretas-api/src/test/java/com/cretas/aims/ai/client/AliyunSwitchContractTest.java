package com.cretas.aims.ai.client;

import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.controller.LabelRecognitionController;
import com.cretas.aims.entity.isapi.LabelRecognitionRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.isapi.AutoLabelRecognitionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AliyunSwitchContractTest {
    @ParameterizedTest
    @CsvSource({"zh-CN,请联系管理员", "en-US,contact your administrator", "it-IT,Contatta l’amministratore"})
    void unavailableIsLocalizedForJsonStreamAndStreamHandshake(String locale, String guidance) throws Exception {
        try (var server = new MockWebServer();
             var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(locale)) {
            String failure = """
                    {"success":false,"data":{"reason":"local_unavailable"},"message":"private payload"}
                    """;
            server.enqueue(new MockResponse().setResponseCode(503).setBody(failure));
            server.enqueue(new MockResponse().setBody("""
                    data: {"type":"error","reason":"local_unavailable","message":"private payload"}

                    """));
            server.enqueue(new MockResponse().setResponseCode(503).setBody(failure));
            context(server).run(ctx -> {
                var client = ctx.getBean(PythonLLMClient.class);
                for (int i = 0; i < 3; i++) {
                    boolean stream = i > 0;
                    var error = assertThrows(BusinessException.class, () -> {
                        if (stream) {
                            client.chatCompletionStream(ChatCompletionRequest.simple("chat", "system", "report"),
                                    token -> org.junit.jupiter.api.Assertions.fail(),
                                    result -> org.junit.jupiter.api.Assertions.fail());
                        } else {
                            client.chat("system", "report");
                        }
                    });
                    var response = new GlobalExceptionHandler().handleBusinessException(error);
                    assertThat(response.getStatusCode().value()).isEqualTo(503);
                    assertThat(response.getBody().getErrorCode()).isEqualTo("LOCAL_MODEL_UNAVAILABLE");
                    assertThat(response.getBody().getMessage()).contains(guidance).doesNotContain("private");
                }
                assertThat(server.getRequestCount()).isEqualTo(3);
            });
        }
    }

    private ApplicationContextRunner context(MockWebServer server) {
        return new ApplicationContextRunner()
                .withBean("aiServiceHttpClient", OkHttpClient.class, () -> new OkHttpClient())
                .withBean(ObjectMapper.class, () -> new ObjectMapper())
                .withUserConfiguration(PythonLLMClient.class, DashScopeClient.class, DashScopeVisionClient.class)
                .withPropertyValues("python-smartbi.url=" + server.url("/").toString().replaceFirst("/$", ""));
    }

    @Test
    void scheduledCostReportMarksItsReasoningRequest() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(reply());
            context(server).withPropertyValues("cretas.python.internal-secret=offline").run(ctx -> {
                var client = ctx.getBean(PythonLLMClient.class);
                client.chatForAnalysis(com.cretas.aims.client.PythonAnalysisIdentity.forJob("F006"), "sys", "report", 50);
                var body = new ObjectMapper().readTree(server.takeRequest().getBody().readUtf8());
                assertThat(body.path("caller").asText()).isEqualTo("llm.report");
                assertThat(body.path("slot").asText()).isEqualTo("reasoning");
            });
        }
    }

    @ParameterizedTest
    @CsvSource({"zh-CN,AI 正忙，请稍后再试", "en-US,AI is busy. Please try again later.",
            "it-IT,L’AI è occupata. Riprova più tardi."})
    void reportChatPreservesLocalBusyWithoutReturningProviderDetails(String locale, String expected) throws Exception {
        try (var server = new MockWebServer();
             var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(locale)) {
            server.enqueue(new MockResponse().setResponseCode(503).setBody("""
                    {"success":false,"data":{"reason":"local_busy"},"message":"private upstream payload"}
                    """));
            context(server).run(ctx -> {
                var client = ctx.getBean(PythonLLMClient.class);
                var error = assertThrows(BusinessException.class, () -> client.chat("system", "report"));
                var response = new GlobalExceptionHandler().handleBusinessException(error);
                assertThat(response.getBody().getMessage()).isEqualTo(expected);
                assertThat(response.getBody().getSuccess()).isFalse();
                assertThat(error.getErrorCode()).isEqualTo("LOCAL_MODEL_BUSY");
                var request = server.takeRequest();
                assertThat(request.getHeader("Accept-Language")).isEqualTo(locale);
                assertThat(request.getBody().readUtf8()).contains("\"slot\":\"chat\"");
            });
        }
    }

    @Test
    void offBlocksBothShimsBeforeHttpAndKeepsPythonTextRouting() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(reply());
            context(server).withPropertyValues("cretas.ai.aliyun.enabled=false", "LLM_ALIYUN_ENABLED=1")
                    .run(ctx -> {
                        var text = ctx.getBean(DashScopeClient.class);
                        var vision = ctx.getBean(DashScopeVisionClient.class);
                        BusinessException denied = assertThrows(BusinessException.class, () -> text.chat("s", "x"));
                        assertThrows(BusinessException.class, () -> text.chatCompletionStream(null, null, null));
                        assertThrows(BusinessException.class, () -> text.chatWithTools("s", "x", null));
                        assertThrows(BusinessException.class, () -> text.chatCompletionForVision("F006", null));
                        var imageDenied = assertThrows(BusinessException.class,
                                () -> vision.analyzeImage("F006", server.url("/image").toString(), "x"));
                        assertThat(imageDenied.getMessage()).contains("图片识别暂不可用", "本地没有可用的视觉模型");
                        assertThrows(BusinessException.class, () -> vision.analyzeImage("F006", new byte[0], "image/png", "x"));
                        assertThat(text.isAvailable()).isFalse();
                        assertThat(vision.isAvailable()).isFalse();
                        assertThat(server.getRequestCount()).isZero();
                        var response = new GlobalExceptionHandler().handleBusinessException(denied);
                        assertThat(response.getStatusCode().value()).isEqualTo(503);
                        assertThat(response.getBody().getSuccess()).isFalse();
                        assertThat(response.getBody().getErrorCode()).isEqualTo("ALIYUN_DISABLED");
                        assertThat(response.getBody().getMessage()).isEqualTo("此功能暂不可用，云端模型已关闭，暂无本地替代。");
                        var routed = ctx.getBean(RoutedLlmClient.class);
                        assertThat(routed).isSameAs(ctx.getBean(PythonLLMClient.class));
                        assertThat(routed.chat("s", "x")).isEqualTo("local");
                        assertThat(server.getRequestCount()).isOne();
                        assertThat(server.takeRequest().getPath()).isEqualTo("/api/llm/chat");
                    });
        }
    }

    @Test
    void visionDenialSurvivesPythonProxyAndNeverReturnsAnEmptySop() throws Exception {
        try (var server = new MockWebServer()) {
            for (int i = 0; i < 3; i++) {
                server.enqueue(new MockResponse().setResponseCode(503).setBody("""
                        {"success":false,"data":{"reason":"provider_disabled"},"message":"private upstream payload"}
                        """));
            }
            context(server).withPropertyValues("cretas.python.internal-secret=offline").run(ctx -> {
                var client = ctx.getBean(PythonLLMClient.class);
                var photo = new byte[]{1};
                var sop = ChatCompletionRequest.vision("vision", "read photo", "AA==");
                for (var error : java.util.List.of(
                        assertThrows(BusinessException.class, () -> client.visionChat("F006", photo, "image/png", "x")),
                        assertThrows(BusinessException.class, () -> client.visionChatWarehouse("F006", photo, "image/png", "x")),
                        assertThrows(BusinessException.class, () -> client.chatCompletionForSopVision("F006", sop)))) {
                    var response = new GlobalExceptionHandler().handleBusinessException(error);
                    assertThat(response.getStatusCode().value()).isEqualTo(503);
                    assertThat(response.getBody().getSuccess()).isFalse();
                    assertThat(response.getBody().getMessage()).contains("图片识别暂不可用").doesNotContain("private");
                }
                assertThat(server.getRequestCount()).isEqualTo(3);
            });
        }
    }

    @Test
    void failedRecognitionRecordCannotBecomeASuccessfulTrigger() {
        var labels = mock(AutoLabelRecognitionService.class);
        when(labels.manualRecognize("F006", 5L)).thenReturn(LabelRecognitionRecord.builder()
                .status(LabelRecognitionRecord.RecognitionStatus.FAILED)
                .errorMessage(AliyunModelAccess.VISION_DISABLED).build());
        var result = new LabelRecognitionController(labels).triggerRecognition("F006", 5L);
        assertThat(result.getBody()).containsEntry("success", false)
                .containsEntry("message", AliyunModelAccess.VISION_DISABLED);
    }

    @Test
    void sharedOptInRequiresExactOne() throws Exception {
        try (var server = new MockWebServer()) {
            server.enqueue(reply());
            context(server).withPropertyValues("LLM_ALIYUN_ENABLED=true").run(ctx ->
                    assertThrows(BusinessException.class, () -> ctx.getBean(DashScopeClient.class).chat("s", "x")));
            assertThat(server.getRequestCount()).isZero();
            context(server).withPropertyValues("LLM_ALIYUN_ENABLED=1").run(ctx ->
                    assertThat(ctx.getBean(DashScopeClient.class).chat("s", "x")).isEqualTo("local"));
            assertThat(server.getRequestCount()).isOne();
        }
    }

    @Test
    void onlyScheduledOperatingReportExtendsReadTimeout() throws Exception {
        try (var server = new MockWebServer()) {
            var reads = new java.util.ArrayList<Integer>();
            var http = new OkHttpClient.Builder().readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .addInterceptor(chain -> {
                        reads.add(chain.readTimeoutMillis());
                        return chain.proceed(chain.request());
                    }).build();
            var mapper = new ObjectMapper();
            var client = new PythonLLMClient(server.url("/").toString().replaceFirst("/$", ""), http, mapper);
            org.springframework.test.util.ReflectionTestUtils.setField(client, "warehouseVisionInternalSecret", "offline");
            var job = com.cretas.aims.client.PythonAnalysisIdentity.forJob("F006");
            server.enqueue(reply());
            server.enqueue(reply());
            server.enqueue(reply());
            client.chatForAutomaticReport(job, "sys", "scheduled");
            client.chat("sys", "manual");
            client.chatForAnalysis(job, "sys", "other", null);

            assertThat(reads).hasSize(3);
            assertThat(reads.get(0)).isGreaterThanOrEqualTo(115_000);
            assertThat(reads.subList(1, 3)).containsExactly(30_000, 30_000);
            var scheduled = mapper.readTree(server.takeRequest().getBody().readUtf8());
            assertThat(scheduled.path("caller").asText()).isEqualTo("llm.report");
            assertThat(scheduled.path("slot").asText()).isEqualTo("chat");
            assertThat(scheduled.path("automatic_report").asBoolean()).isTrue();
            assertThat(mapper.readTree(server.takeRequest().getBody().readUtf8()).has("automatic_report")).isFalse();
            assertThat(mapper.readTree(server.takeRequest().getBody().readUtf8()).has("automatic_report")).isFalse();
        }
    }

    private MockResponse reply() {
        return new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","content":"local"}}]}
                """);
    }
}
