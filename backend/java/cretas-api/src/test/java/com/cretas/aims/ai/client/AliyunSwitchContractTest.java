package com.cretas.aims.ai.client;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AliyunSwitchContractTest {
    private ApplicationContextRunner context(MockWebServer server) {
        return new ApplicationContextRunner()
                .withBean("aiServiceHttpClient", OkHttpClient.class, () -> new OkHttpClient())
                .withBean(ObjectMapper.class, () -> new ObjectMapper())
                .withUserConfiguration(PythonLLMClient.class, DashScopeClient.class, DashScopeVisionClient.class)
                .withPropertyValues("python-smartbi.url=" + server.url("/").toString().replaceFirst("/$", ""));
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
                        assertThrows(BusinessException.class, () -> vision.analyzeImage("F006", server.url("/image").toString(), "x"));
                        assertThrows(BusinessException.class, () -> vision.analyzeImage("F006", new byte[0], "image/png", "x"));
                        assertThat(text.isAvailable()).isFalse();
                        assertThat(vision.isAvailable()).isFalse();
                        assertThat(server.getRequestCount()).isZero();
                        var response = new GlobalExceptionHandler().handleBusinessException(denied);
                        assertThat(response.getStatusCode().value()).isEqualTo(503);
                        assertThat(response.getBody().getSuccess()).isFalse();
                        assertThat(response.getBody().getErrorCode()).isEqualTo("ALIYUN_DISABLED");
                        assertThat(response.getBody().getMessage()).contains("阿里云模型已关闭", "暂无本地替代");
                        var routed = ctx.getBean(RoutedLlmClient.class);
                        assertThat(routed).isSameAs(ctx.getBean(PythonLLMClient.class));
                        assertThat(routed.chat("s", "x")).isEqualTo("local");
                        assertThat(server.getRequestCount()).isOne();
                        assertThat(server.takeRequest().getPath()).isEqualTo("/api/llm/chat");
                    });
        }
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

    private MockResponse reply() {
        return new MockResponse().setBody("""
                {"choices":[{"message":{"role":"assistant","content":"local"}}]}
                """);
    }
}
