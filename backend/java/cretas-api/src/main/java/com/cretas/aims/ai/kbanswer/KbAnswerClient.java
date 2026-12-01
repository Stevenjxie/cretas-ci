package com.cretas.aims.ai.kbanswer;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** 调 Python 内部路由 /api/llm/kb-answer (大模型 + 知识库检索)。身份由 Java 头给, 不进提示词。 */
@Component
public class KbAnswerClient {
    private static final String ROUTE = "/api/llm/kb-answer";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Result(String answer, boolean hit, boolean grounded, List<Map<String, Object>> citations,
                         String reason, String provider, String model, Integer inputTokens,
                         Integer outputTokens, Integer retrievalMs, Integer llmMs, Integer totalMs) { }

    private final String baseUrl;
    private final String secret;
    private final OkHttpClient http;
    private final ObjectMapper mapper;

    @Autowired
    public KbAnswerClient(@Qualifier("pythonAiBaseUrl") String baseUrl,
                          @Qualifier("pythonAiInternalSecret") String secret,
                          @Qualifier("aiServiceHttpClient") OkHttpClient http, ObjectMapper mapper) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.secret = secret;
        OkHttpClient.Builder transport = http.newBuilder();
        transport.interceptors().clear();
        transport.networkInterceptors().clear();
        this.http = transport.connectTimeout(3, TimeUnit.SECONDS).readTimeout(65, TimeUnit.SECONDS)
                .callTimeout(70, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build();
        this.mapper = mapper;
    }

    /** 影子请求没跑成 (Python 侧抢不到本地模型 = skipped_busy, 或被真实请求取消 = preempted)。 */
    public static final class ShadowNotRun extends IOException {
        private final String outcome;

        public ShadowNotRun(String outcome) {
            super("shadow " + outcome);
            this.outcome = outcome;
        }

        public String outcome() {
            return outcome;
        }
    }

    /** on 模式主路径。失败 (含超时 / 非 2xx / 内容不合格式) 一律抛 IOException, 调用方回旧路径。 */
    public Result ask(String factoryId, Long userId, String role, String question) throws IOException {
        return call(factoryId, userId, role, question, false);
    }

    /** shadow 模式: 抢不到本地模型就跳过, 随时给真实请求让路 (抛 {@link ShadowNotRun})。 */
    public Result askShadow(String factoryId, Long userId, String role, String question) throws IOException {
        return call(factoryId, userId, role, question, true);
    }

    private Result call(String factoryId, Long userId, String role, String question, boolean shadow)
            throws IOException {
        if (secret == null || secret.isBlank()) throw new IOException("kb answer auth not configured");
        Request request = new Request.Builder().url(baseUrl + ROUTE)
                .header("X-Internal-Secret", secret)
                .header("X-Factory-Id", factoryId)
                .header("X-User-Id", String.valueOf(userId))
                .header("X-User-Role", role == null ? "" : role)
                .post(RequestBody.create(mapper.writeValueAsString(Map.of("question", question, "shadow", shadow)),
                        MediaType.get("application/json; charset=utf-8")))
                .build();
        try (Response response = http.newCall(request).execute()) {
            String outcome = response.header("X-Kb-Outcome");
            if (shadow && response.code() == 409 && outcome != null) throw new ShadowNotRun(outcome);
            if (!response.isSuccessful() || response.body() == null) {
                throw new IOException("kb answer unavailable: " + response.code());
            }
            Result result = mapper.readValue(response.body().byteStream(), Result.class);
            if (result.answer() == null || result.answer().isBlank()) throw new IOException("kb answer empty");
            return result;
        }
    }
}
