package com.cretas.aims.client;

import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * B476: 黑湖来源工厂的结构化生产指标 (Python {@code POST /api/internal/smartbi/blacklake-metric/query})。
 *
 * <p>参数全部来自决策模型给 Tool 的结构化参数 (指标/起止日期/范围), 不传用户原话。
 * 鉴权沿用 Java→Python 内部契约: {@code X-Internal-Secret} + {@link PythonAnalysisIdentity}
 * (X-Factory-Id / X-User-Role / X-User-Id); 出成率要走成本页同一权限判定, 再转发调用者的 Bearer。
 *
 * <p>任何失败 (未配置密钥、网络、非 2xx、success=false、没有 answer) 一律抛 {@link IOException},
 * 调用方必须如实报错, ⛔ 不得退回本系统空表或 0。
 */
@Slf4j
@Component
public class BlacklakeMetricClient {

    static final String PATH = "/api/internal/smartbi/blacklake-metric/query";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final PythonSmartBIConfig config;
    private final OkHttpClient http;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String internalSecret;

    @Autowired
    public BlacklakeMetricClient(PythonSmartBIConfig config) {
        this(config, System.getenv("INTERNAL_API_SECRET"));
    }

    BlacklakeMetricClient(PythonSmartBIConfig config, String internalSecret) {
        this.config = config;
        this.internalSecret = internalSecret == null ? "" : internalSecret;
        this.http = new OkHttpClient.Builder()
                .addInterceptor(com.cretas.aims.i18n.RequestLocaleContext::forwardToPython)
                .connectTimeout(config.getConnectTimeout(), TimeUnit.MILLISECONDS)
                .readTimeout(config.getTimeout(), TimeUnit.MILLISECONDS)
                .writeTimeout(config.getTimeout(), TimeUnit.MILLISECONDS)
                .build();
    }

    /** 结构化查询, 返回 Python 生成的完整回答 (含期间与「来源：黑湖」)。scope 为 null 时按指标默认口径。 */
    public String answer(String factoryId, String metric, LocalDate from, LocalDate to, String scope) throws IOException {
        if (internalSecret.isEmpty()) {
            throw new IOException("INTERNAL_API_SECRET not configured");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("factoryId", factoryId);
        body.put("metric", metric);
        body.put("startDate", from.toString());
        body.put("endDate", to.toString());
        if (scope != null) body.put("scope", scope);

        Request.Builder builder = new Request.Builder()
                .url(config.getUrl() + PATH)
                .post(RequestBody.create(objectMapper.writeValueAsString(body), JSON))
                .header("X-Internal-Secret", internalSecret);
        PythonAnalysisIdentity.forFactory(factoryId).apply(builder, true);
        String bearer = currentBearer();
        if (bearer != null) builder.header("Authorization", bearer);

        try (Response resp = http.newCall(builder.build()).execute()) {
            String text = resp.body() != null ? resp.body().string() : "";
            if (!resp.isSuccessful()) {
                throw new IOException("blacklake-metric HTTP " + resp.code());
            }
            Map<?, ?> parsed = objectMapper.readValue(text, Map.class);
            if (!Boolean.TRUE.equals(parsed.get("success")) || !(parsed.get("data") instanceof Map<?, ?> data)
                    || !(data.get("answer") instanceof String answer) || answer.isBlank()) {
                throw new IOException("blacklake-metric returned no answer");
            }
            return answer;
        }
    }

    private static String currentBearer() {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return null;
        HttpServletRequest request = attributes.getRequest();
        String raw = request.getHeader("Authorization");
        if (raw == null || !raw.startsWith("Bearer ") || raw.length() > 8192
                || raw.indexOf('\r') >= 0 || raw.indexOf('\n') >= 0) {
            return null;
        }
        return raw;
    }
}
