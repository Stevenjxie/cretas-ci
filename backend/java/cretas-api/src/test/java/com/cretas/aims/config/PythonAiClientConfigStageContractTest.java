package com.cretas.aims.config;

import java.net.URI;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.util.Timeout;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import static org.junit.jupiter.api.Assertions.*;

class PythonAiClientConfigStageContractTest {
    private static HttpClientContext context(RestTemplate template, String path) {
        return ReflectionTestUtils.invokeMethod(template.getRequestFactory(),
                "createHttpContext", HttpMethod.POST, URI.create("http://127.0.0.1:18083" + path));
    }

    @Test
    void onlyStageMatcherOverridesTheSharedClientTimeout() {
        var config = new PythonAiClientConfig();
        String match = "/api/ai/intent/match";
        assertNull(context(config.pythonAiRestTemplate(), match));
        ReflectionTestUtils.setField(config, "stageDecisionProvider", "aliyun_c_vl/glm-5.4");
        var stage = config.pythonAiRestTemplate();
        assertNull(context(stage, "/api/ai/intent/selection"));
        assertNull(context(config.labelQcRestTemplate(), match));
        var request = context(stage, match).getRequestConfig();
        assertEquals(Timeout.ofSeconds(65), request.getResponseTimeout());
        assertEquals(Timeout.ofSeconds(3), request.getConnectTimeout());
        assertEquals(Timeout.ofSeconds(2), request.getConnectionRequestTimeout());
    }
}
