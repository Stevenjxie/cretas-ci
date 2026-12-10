package com.cretas.aims.client;

import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Week 5 Agent layer HTTP client — calls Python
 * /api/smartbi/insights/custom (AgentOrchestrator).
 *
 * Mirrors GoldFinanceClient pattern: shared OkHttp + INTERNAL_API_SECRET
 * + X-Factory-Id headers. Longer read timeout (90s) because LLM calls
 * can take 10-30s on Aliyun DashScope.
 *
 * Python returns 503 when SMARTBI_AGENT_LAYER_ENABLED is off.
 *
 * @since 2026-04-23
 */
@Slf4j
@Component
public class AgentInsightsClient {

    private static final String PRICE_VIEW_HEADER = "X-SmartBI-Price-View";
    private final PythonSmartBIConfig config;
    private final UserRepository users;
    private final PriceVisibility priceVisibility;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OkHttpClient http;

    private final String internalSecret;

    public AgentInsightsClient(PythonSmartBIConfig config,
                               @Qualifier("pythonAiInternalSecret") String internalSecret,
                               UserRepository users, PriceVisibility priceVisibility) {
        this.config = config;
        this.internalSecret = internalSecret;
        this.users = users;
        this.priceVisibility = priceVisibility;
        this.http = new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor(RequestLocaleContext::forwardToPython)
                .connectTimeout(config.getConnectTimeout(), TimeUnit.MILLISECONDS)
                // LLM latency: budget 90s for upstream Aliyun/Zhipu cold calls.
                .readTimeout(90_000, TimeUnit.MILLISECONDS)
                .build();
    }

    @PostConstruct
    public void init() {
        log.info("AgentInsightsClient initialized; python_url={} has_secret={}",
                config.getUrl(), hasInternalSecret());
    }

    /**
     * Call Python AgentOrchestrator for a date range insight.
     *
     * @param factoryId tenant
     * @param startDate inclusive
     * @param endDate   inclusive
     * @param question  user question (nullable → Python uses default)
     * @return parsed response keyed by: answer, source, tokens,
     *         tokens_used_today, tokens_cap, elapsed_ms, chart_config
     * @throws IOException on network / non-2xx / parse failure. Caller
     *                     should log + return empty insights to UI.
     */
    public Map<String, Object> fetchInsightsCustom(
            String factoryId,
            LocalDate startDate,
            LocalDate endDate,
            String question
    ) throws IOException {
        if (factoryId == null || factoryId.isEmpty()) {
            throw new IllegalArgumentException("factoryId required");
        }
        if (startDate == null || endDate == null) {
            throw new IllegalArgumentException("startDate and endDate required");
        }
        if (startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("startDate > endDate");
        }

        HttpUrl.Builder urlBuilder = HttpUrl.parse(config.getUrl() + "/api/smartbi/insights/custom")
                .newBuilder()
                .addQueryParameter("start_date", startDate.toString())
                .addQueryParameter("end_date", endDate.toString());
        if (question != null && !question.isBlank()) {
            urlBuilder.addQueryParameter("question", question);
        }

        if (!hasInternalSecret()) {
            throw new IOException("Agent insights internal authentication is unavailable");
        }
        Request req = insightRequest(factoryId, urlBuilder.build()).build();

        long t0 = System.currentTimeMillis();
        try (Response resp = http.newCall(req).execute()) {
            long elapsed = System.currentTimeMillis() - t0;
            if (!resp.isSuccessful()) {
                throw new IOException("Agent insights HTTP " + resp.code() + " in " + elapsed + "ms");
            }
            requireScopedResponse(req, resp);
            String body = resp.body() != null ? resp.body().string() : "{}";
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = objectMapper.readValue(body, Map.class);
            log.info("Agent insights factory={} range={}..{} source={} tokens={} elapsed={}ms",
                    factoryId, startDate, endDate,
                    parsed.get("source"), parsed.get("tokens"), elapsed);
            return parsed;
        }
    }

    /**
     * Streaming variant — calls Python SSE endpoint /insights/custom/stream
     * and returns a Response whose body is the raw SSE stream. Caller is
     * responsible for closing the Response and reading line-by-line.
     *
     * Returns null if internalSecret missing (caller should fall through).
     */
    public Response streamInsightsCustom(
            String factoryId,
            LocalDate startDate,
            LocalDate endDate,
            String question
    ) throws IOException {
        if (factoryId == null || factoryId.isEmpty()) {
            throw new IllegalArgumentException("factoryId required");
        }
        if (startDate == null || endDate == null || startDate.isAfter(endDate)) {
            throw new IllegalArgumentException("invalid date range");
        }
        if (!hasInternalSecret()) {
            return null;  // Caller falls through to empty/degraded
        }

        HttpUrl.Builder urlBuilder = HttpUrl.parse(config.getUrl() + "/api/smartbi/insights/custom/stream")
                .newBuilder()
                .addQueryParameter("start_date", startDate.toString())
                .addQueryParameter("end_date", endDate.toString());
        if (question != null && !question.isBlank()) {
            urlBuilder.addQueryParameter("question", question);
        }
        Request req = insightRequest(factoryId, urlBuilder.build())
                .header("Accept", "text/event-stream")
                .build();
        // Do NOT use try-with-resources here — caller owns the Response
        Response resp = http.newCall(req).execute();
        if (!resp.isSuccessful()) {
            int code = resp.code();
            resp.close();
            throw new IOException("Agent insights stream HTTP " + code);
        }
        requireScopedResponse(req, resp);
        return resp;
    }

    private Request.Builder insightRequest(String factoryId, HttpUrl url) throws IOException {
        var identity = PythonAnalysisIdentity.forFactory(factoryId);
        boolean canViewPrice = false;
        if (identity.userId() != null) {
            try {
                canViewPrice = users.findByIdAndFactoryId(Long.valueOf(identity.userId()), factoryId)
                        .filter(user -> Boolean.TRUE.equals(user.getIsActive())
                                && identity.role().equalsIgnoreCase(user.getRoleCode()))
                        // Custom JSON is the browser's SSE fallback and must attest the same tier.
                        .map(user -> priceVisibility.canView(user, PriceSensitive.SALES_OR_FINANCE)
                                && priceVisibility.canView(user, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION))
                        .orElse(false);
            } catch (RuntimeException e) {
                log.warn("Unable to resolve Agent insight price permission for factory {}", factoryId, e);
            }
        }
        return identity.apply(new Request.Builder().url(url).get()
                .header("X-Internal-Secret", internalSecret)
                .header(PRICE_VIEW_HEADER, Boolean.toString(canViewPrice)), true);
    }

    private static void requireScopedResponse(Request request, Response response) throws IOException {
        // An older upstream ignores this decision. Never relay its restricted response.
        if ("false".equals(request.header(PRICE_VIEW_HEADER))
                && !"false".equals(response.header(PRICE_VIEW_HEADER))) {
            response.close();
            throw new IOException("Agent insights upstream did not confirm price masking");
        }
    }

    private boolean hasInternalSecret() {
        return internalSecret != null && !internalSecret.isBlank();
    }
}
