package com.cretas.aims.service.smartbi;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.client.AgentInsightsClient;
import com.cretas.aims.client.PythonServiceCircuitBreaker;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.dto.python.PythonGeneralAnalysisRequest;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.config.AIReportPromptConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.smartbi.SmartBiAnalysisCacheRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.service.AIAnalysisService;
import com.cretas.aims.service.AIEnterpriseService;
import com.cretas.aims.service.AIReportScheduler;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.reports.OperatingReportAssembler;
import com.cretas.aims.service.reports.OperatingReportCodec;
import com.cretas.aims.service.reports.OperatingReportCollector;
import com.cretas.aims.service.reports.OperatingReportGenerator;
import com.cretas.aims.service.reports.OperatingReportSnapshot;
import com.cretas.aims.service.reports.OperatingReportStore;
import com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Signed servlet requests and the cron entry exercise the real outbound HTTP clients. */
class SmartBiAnalysisVersionContractTest {
    private static final String FACTORY = "CBI-TEST";
    private static final String OTHER_FACTORY = "CBI-OTHER";
    private static final String INTERNAL = "synthetic-cbi-test-key";
    private static final String PRICE_VIEW = "X-SmartBI-Price-View";
    private static final String ROOT = "/api/mobile/" + FACTORY + "/smart-bi/dashboard/executive/insights";
    private static final String INSIGHTS = "[{\"level\":\"INFO\",\"message\":\"核对订单\",\"category\":\"经营\"}]";
    /** The model answers with the short ids it was shown; m1 is the first figure of the report. */
    private static final String REPORT = "{\"conclusions\":[{\"text\":\"Controlla gli ordini di vendita\",\"refs\":[\"m1\"]}]}";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final AtomicInteger orders = new AtomicInteger(3);
    private final FactoryRepository factories = mock(FactoryRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final FactoryModuleConfig roleConfig = new FactoryModuleConfig();
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final Map<String, CacheEntry> store = new HashMap<>();
    private Instant cacheTime = Instant.parse("2026-11-10T12:00:00Z");
    private VersionedAiResultCache cache;
    private MockWebServer python;
    private PythonLLMClient model;
    private PythonSmartBIClient smartBiClient;
    private SmartBIServiceImpl dashboardService;
    private MockMvc mvc;
    private JwtUtil jwt;
    private final java.util.concurrent.atomic.AtomicBoolean dashboardPriceGrant = new java.util.concurrent.atomic.AtomicBoolean();

    @BeforeEach
    void setUp() throws Exception {
        python = new MockWebServer();
        python.start();
        var config = new PythonSmartBIConfig();
        config.setEnabled(true);
        config.setUrl(python.url("/").toString().replaceFirst("/$", ""));
        config.setConnectTimeout(1000);
        config.setTimeout(2000);
        var http = new OkHttpClient.Builder().callTimeout(Duration.ofSeconds(3)).build();
        var permissions = new PermissionServiceImpl();
        var factoryConfigs = mock(FactoryModuleConfigRepository.class);
        when(factoryConfigs.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(roleConfig));
        roleConfig.setRoleModuleOverride(Map.of(
                "viewer", Map.of("sales", "-", "finance", "-"),
                "finance_manager", Map.of("sales", "-", "finance", "r")));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryConfigs);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var agent = new AgentInsightsClient(config, INTERNAL, users, new PriceVisibility(permissions));
        smartBiClient = new PythonSmartBIClient(config, http, mapper, new PythonServiceCircuitBreaker(), INTERNAL);
        model = new PythonLLMClient(config.getUrl(), http, mapper);
        ReflectionTestUtils.setField(model, "warehouseVisionInternalSecret", INTERNAL);
        cache = cache();

        var sales = mock(SalesAnalysisService.class);
        when(sales.getSalesOverview(anyString(), any(), any())).thenAnswer(call -> DashboardResponse.builder()
                .kpiCards(List.of(KPICard.of("ORDER_COUNT", "订单数", BigDecimal.valueOf(orders.get()), "单"),
                        KPICard.of("SALES_AMOUNT", "销售额", new BigDecimal("78123"), "元")))
                .rankings(Map.of("department", List.of(com.cretas.aims.dto.smartbi.RankingItem.builder()
                        .name("测试部门").value(new BigDecimal("14321")).build())))
                .aiInsights(List.of(com.cretas.aims.dto.smartbi.AIInsight.builder().message("本期销售额 78123 元").build()))
                .build());
        var department = mock(DepartmentAnalysisService.class);
        var region = mock(RegionAnalysisService.class);
        var finance = mock(FinanceAnalysisService.class);
        var recommendations = mock(RecommendationService.class);
        var data = mock(SmartBiSalesDataRepository.class);
        when(data.countByFactoryIdAndDateRange(anyString(), any(), any())).thenReturn(1L);
        dashboardService = newDashboardService(sales, department, region, finance, recommendations, data);
        ReflectionTestUtils.setField(dashboardService, "agentInsightsClient", agent);
        ReflectionTestUtils.setField(dashboardService, "pythonLLMClient", model);
        ReflectionTestUtils.setField(dashboardService, "versionedAiResultCache", cache);
        ReflectionTestUtils.setField(dashboardService, "llmInsightEnabled", true);
        var controller = new SmartBIDashboardController(sales, department, region, finance,
                mock(InventoryHealthAnalysisService.class), mock(ProcurementAnalysisService.class),
                recommendations, dashboardService, null, null);
        ReflectionTestUtils.setField(controller, "agentInsightsClient", agent);
        var configured = new com.cretas.aims.service.impl.PermissionServiceImpl();
        var configs = mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class);
        var factoryConfig = new com.cretas.aims.entity.config.FactoryModuleConfig();
        factoryConfig.setRoleModuleOverride(Map.of("viewer", Map.of("sales", "-", "finance", "-")));
        when(configs.findByFactoryIdAndConfigVersion(anyString(), eq(1))).thenReturn(List.of(factoryConfig));
        var dashboardThresholds = mock(ThresholdResolverService.class);
        when(dashboardThresholds.getString(FACTORY, ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                .thenAnswer(call -> dashboardPriceGrant.get() ? "viewer" : "");
        ReflectionTestUtils.setField(configured, "thresholdResolver", dashboardThresholds);
        ReflectionTestUtils.setField(configured, "factoryConfigRepo", configs);
        ReflectionTestUtils.setField(configured, "platformRepo", mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class));
        var insightPrices = new com.cretas.aims.security.InsightPriceAccess(users,
                new com.cretas.aims.security.PriceVisibility(configured));
        ReflectionTestUtils.setField(controller, "insightPrices", insightPrices);
        ReflectionTestUtils.setField(dashboardService, "insightPrices", insightPrices);

        jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "synthetic-cbi-jwt-signing-material");
        ReflectionTestUtils.setField(jwt, "expiration", 60_000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", factories);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        when(factories.findById(FACTORY)).thenReturn(Optional.of(factory(FACTORY)));
        when(factories.findById(OTHER_FACTORY)).thenReturn(Optional.of(factory(OTHER_FACTORY)));
        var locale = new RequestLocaleInterceptor(new FactoryLocaleResolver(users, mock(FactorySettingsRepository.class)));
        mvc = MockMvcBuilders.standaloneSetup(controller, new GeneralAnalysisEntry(smartBiClient))
                .addInterceptors(auth, locale).build();
    }

    private SmartBIServiceImpl newDashboardService(
            SalesAnalysisService sales, DepartmentAnalysisService department, RegionAnalysisService region,
            FinanceAnalysisService finance, RecommendationService recommendations, SmartBiSalesDataRepository data) {
        return new SmartBIServiceImpl(sales, department, region, finance, mock(SmartBIIntentService.class),
                mock(SmartBIPromptService.class), recommendations, mock(SmartBiAnalysisCacheRepository.class),
                mock(SmartBiUsageRecordRepository.class), mock(SmartBiBillingConfigRepository.class),
                mock(SmartBiQueryHistoryRepository.class), data, mapper);
    }

    @AfterEach
    void stopServer() throws Exception {
        if (dashboardService != null) dashboardService.shutdownExecutor();
        if (python != null) python.shutdown();
    }

    @Test
    void signedJwtIdentityReachesAgentJsonAndSse() throws Exception {
        python.enqueue(json("{\"source\":\"llm\",\"answer\":\"已分析\"}").setHeader(PRICE_VIEW, "false"));
        mvc.perform(signed(get(ROOT + "/custom").param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02"), FACTORY, 20, "viewer"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].message").value("已分析"));
        var request = outgoing();
        assertThat(request.getRequestUrl().encodedPath()).isEqualTo("/api/smartbi/insights/custom");
        assertIdentity(request, FACTORY, "viewer", "20");
        assertThat(request.getHeader(PRICE_VIEW)).isEqualTo("false");

        python.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody("data: {\"type\":\"done\"}\n\n"));
        var stream = mvc.perform(signed(get(ROOT + "/custom/stream").param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02"), FACTORY, 21, "finance_manager"))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("\"type\":\"done\"")));
        var streamRequest = outgoing();
        assertThat(streamRequest.getRequestUrl().encodedPath()).isEqualTo("/api/smartbi/insights/custom/stream");
        assertIdentity(streamRequest, FACTORY, "finance_manager", "21");
        assertThat(streamRequest.getHeader(PRICE_VIEW)).isEqualTo("true");
    }

    @Test
    void configuredPricePermissionChangesForTheSameSignedActorOnBothRoutes() throws Exception {
        when(thresholds.getString(FACTORY, ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW, null))
                .thenReturn("viewer");
        for (var priceVisible : List.of(false, true, false)) {
            when(thresholds.getString(FACTORY, ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                    .thenReturn(priceVisible ? "viewer" : "");
            String expected = Boolean.toString(priceVisible);
            String answer = priceVisible ? "营业额 4321 元" : "建议复核订单";
            python.enqueue(json(mapper.writeValueAsString(Map.of("answer", answer))).setHeader(PRICE_VIEW, expected));
            mvc.perform(signed(get(ROOT + "/custom").param("startDate", "2026-11-01")
                            .param("endDate", "2026-11-02"), FACTORY, 27, "viewer")
                            .header(PRICE_VIEW, Boolean.toString(!priceVisible)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].message").value(answer));
            var jsonRequest = outgoing();
            assertIdentity(jsonRequest, FACTORY, "viewer", "27");
            assertThat(jsonRequest.getHeader(PRICE_VIEW)).isEqualTo(expected);

            python.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setHeader(PRICE_VIEW, expected).setBody("data: "
                            + mapper.writeValueAsString(Map.of("type", "delta", "text", answer)) + "\n\n"));
            var stream = mvc.perform(signed(get(ROOT + "/custom/stream").param("startDate", "2026-11-01")
                            .param("endDate", "2026-11-02"), FACTORY, 27, "viewer")
                            .header(PRICE_VIEW, Boolean.toString(!priceVisible)))
                    .andExpect(request().asyncStarted()).andReturn();
            var sseResponse = mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            var frame = sseResponse.lines().filter(line -> line.startsWith("data:")).findFirst().orElseThrow();
            var event = mapper.readTree(frame.substring("data:".length()).strip());
            assertThat(event.path("type").asText()).isEqualTo("delta");
            assertThat(event.path("text").asText()).isEqualTo(answer);
            var streamRequest = outgoing();
            assertIdentity(streamRequest, FACTORY, "viewer", "27");
            assertThat(streamRequest.getHeader(PRICE_VIEW)).isEqualTo(expected);
        }
        System.out.println("PASS configuredPricePermissionChangesForTheSameSignedActorOnBothRoutes");
    }

    @Test
    void customInsightCannotPromoteSalesReadToPriceAccess() throws Exception {
        roleConfig.setRoleModuleOverride(Map.of("viewer", Map.of("sales", "r", "finance", "-")));
        String amount = "Il fatturato è di 4.321 euro.";
        python.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                boolean visible = "true".equals(request.getHeader(PRICE_VIEW));
                String answer = visible ? amount : "Verifica gli ordini del periodo.";
                return new MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setHeader(PRICE_VIEW, Boolean.toString(visible))
                        .setBody("data: {\"type\":\"delta\",\"text\":\"" + answer + "\"}\n\n"
                                + "data: {\"type\":\"done\"}\n\n");
            }
        });
        var stream = mvc.perform(signed(get(ROOT + "/custom/stream").param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02"), FACTORY, 29, "viewer")
                        .header(PRICE_VIEW, "true").header("Accept-Language", "it-IT"))
                .andExpect(request().asyncStarted()).andReturn();
        String response = mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        var request = outgoing();
        assertIdentity(request, FACTORY, "viewer", "29");
        assertThat(request.getHeader(PRICE_VIEW)).isEqualTo("false");
        assertThat(request.getHeader("Accept-Language")).isEqualTo("it-IT");
        assertThat(response).contains("Verifica gli ordini", "\"type\":\"done\"").doesNotContain(amount);
    }

    @Test
    void olderUpstreamCannotRelayUnmaskedRestrictedInsight() throws Exception {
        String sensitive = "营业额 4321 元";
        python.enqueue(json("{\"source\":\"llm\",\"answer\":\"" + sensitive + "\"}"));
        mvc.perform(signed(get(ROOT + "/custom").param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02"), FACTORY, 27, "viewer"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(result -> assertUnavailableWithoutUpstreamBody(result.getResponse(), sensitive));
        assertThat(outgoing().getHeader(PRICE_VIEW)).isEqualTo("false");
        System.out.println("PASS olderUpstreamCannotRelayUnmaskedRestrictedInsight");
    }

    @Test
    void restrictedAgentErrorsNeverRelayUnverifiedUpstreamBodies() throws Exception {
        String sensitive = "The revenue reached 4321 EUR.";
        for (String suffix : List.of("", "/stream")) {
            python.enqueue(json(sensitive).setResponseCode(500).setHeader(PRICE_VIEW, "false"));
            var request = signed(get(ROOT + "/custom" + suffix).param("startDate", "2026-11-01")
                    .param("endDate", "2026-11-02"), FACTORY, 27, "viewer");
            if (suffix.isEmpty()) {
                mvc.perform(request).andExpect(status().isServiceUnavailable())
                        .andExpect(result -> assertUnavailableWithoutUpstreamBody(result.getResponse(), sensitive));
            } else {
                var result = mvc.perform(request).andExpect(status().isOk()).andReturn();
                var response = mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(response).contains("\"type\":\"error\"").doesNotContain("4321", sensitive);
            }
            assertThat(outgoing().getHeader(PRICE_VIEW)).isEqualTo("false");
        }
        System.out.println("PASS restrictedAgentErrorsNeverRelayUnverifiedUpstreamBodies");
    }

    private void assertUnavailableWithoutUpstreamBody(
            MockHttpServletResponse response, String upstreamBody) throws Exception {
        var json = mapper.readTree(response.getContentAsByteArray());
        assertThat(json.path("success").asBoolean(true)).isFalse();
        assertThat(json.path("code").asInt()).isEqualTo(503);
        assertThat(json.hasNonNull("data")).isFalse();
        assertThat(json.path("message").asText()).doesNotContain("4321");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).doesNotContain(upstreamBody);
    }

    @Test
    void twoSignedRolesAreForwardedIndividuallyEvenWhenFrontendHeadersDisagree() throws Exception {
        String path = "/api/mobile/" + FACTORY + "/test-general";
        for (var role : List.of("viewer", "finance_manager")) {
            python.enqueue(json("{\"success\":true,\"answer\":\"analysis complete\"}"));
            mvc.perform(signed(get(path), FACTORY, 25, role))
                    .andExpect(status().isOk()).andExpect(content().string("analysis complete"));
            var request = outgoing();
            assertThat(request.getPath()).isEqualTo("/api/chat/general-analysis");
            assertIdentity(request, FACTORY, role, "25");
            var body = mapper.readTree(request.getBody().readUtf8());
            assertThat(body.has("user_id") || body.has("user_role") || body.has("factory_id")).isFalse();
        }
    }

    @Test
    void adjacentFieldChartAndInsightCallsUseTheSameAuthenticatedHeaders() throws Exception {
        var paths = List.of("/api/field/map-with-llm", "/api/chart/recommend", "/api/insight/generate");
        for (String path : paths) python.enqueue(json("{\"success\":true}"));
        mvc.perform(signed(get("/api/mobile/" + FACTORY + "/test-adjuncts"), FACTORY, 26, "viewer"))
                .andExpect(status().isOk());
        for (String path : paths) {
            var request = outgoing();
            assertThat(request.getPath()).isEqualTo(path);
            assertIdentity(request, FACTORY, "viewer", "26");
        }
        assertThat(python.getRequestCount()).isEqualTo(3);
    }

    @Test
    void platformNoCaptureCarriesItsRoleWithoutAFactoryUserId() throws Exception {
        python.enqueue(json("{\"success\":true,\"answer\":\"analysis complete\"}"));
        mvc.perform(get("/api/mobile/" + FACTORY + "/test-no-capture")
                .header("Authorization", "Bearer " + jwt.generatePlatformToken(28L, "fixture-platform", "platform_admin"))
                .header("X-User-Id", "999"))
                .andExpect(status().isOk()).andExpect(content().string("analysis complete"));
        var request = outgoing();
        assertIdentity(request, FACTORY, "platform_admin", null);
        assertThat(request.getHeader("X-No-Training-Capture")).isEqualTo("1");
    }

    @Test
    void crossTenantRequestCannotReachPython() throws Exception {
        mvc.perform(signed(get(ROOT + "/custom").param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02"), OTHER_FACTORY, 23, "finance_manager"))
                .andExpect(status().isForbidden());
        assertThat(python.getRequestCount()).isZero();
    }

    @Test
    void missingActorCannotTurnAUserRequestIntoAJob() throws Exception {
        mvc.perform(get(ROOT + "/custom").param("startDate", "2026-11-01")
                        .param("endDate", "2026-11-02").header("X-User-Role", "factory_super_admin"))
                .andExpect(status().isUnauthorized());
        assertThatThrownBy(() -> smartBiClient.analyzeGeneral(FACTORY, "25",
                PythonGeneralAnalysisRequest.builder().message("analysis request").build()))
                .isInstanceOf(IOException.class).hasMessageContaining("actor required");
        assertThat(python.getRequestCount()).isZero();
    }

    @Test
    void sameDataUsesOneModelCallBeyondOldTtlAndChangedDataUsesTwo() throws Exception {
        enqueueModel(INSIGHTS, "stop");
        enqueueModel(INSIGHTS, "stop");
        dashboard(FACTORY, "viewer", "核对订单");
        assertIdentity(outgoing(), FACTORY, "viewer", "24");
        dashboard(FACTORY, "viewer", "核对订单");
        cacheTime = cacheTime.plus(Duration.ofHours(5));
        dashboard(FACTORY, "viewer", "核对订单");
        assertThat(python.getRequestCount()).as("same data after the old TTL").isEqualTo(1);

        orders.incrementAndGet();
        dashboard(FACTORY, "viewer", "核对订单");
        assertThat(python.getRequestCount()).as("changed data invokes the model").isEqualTo(2);
        var changed = mapper.readTree(outgoing().getBody().readUtf8());
        assertThat(changed.path("messages").get(1).path("content").asText()).contains("\"订单数\":4");
    }

    @Test
    void sameDataDoesNotShareResultsAcrossRoleOrTenant() throws Exception {
        for (int call = 0; call < 3; call++) enqueueModel(INSIGHTS, "stop");
        dashboard(FACTORY, "viewer", "核对订单");
        dashboard(FACTORY, "finance_manager", "核对订单");
        dashboard(OTHER_FACTORY, "viewer", "核对订单");
        assertThat(python.getRequestCount()).isEqualTo(3);
        assertThat(store).hasSize(3);
    }

    @Test
    void closingAnotherDashboardServiceKeepsThisInstancesInsightsAvailable() throws Exception {
        var closedService = newDashboardService(null, null, null, null, null, null);
        closedService.shutdownExecutor();

        enqueueModel(INSIGHTS, "stop");
        dashboard(FACTORY, "viewer", "核对订单");
        assertThat(python.getRequestCount()).isEqualTo(1);
    }

    @Test
    void dashboardRetriesTruncatedMissingFinishAndMalformedOutput() throws Exception {
        enqueueModel(INSIGHTS, "length");
        enqueueModel(INSIGHTS, null);
        enqueueModel("[{\"message\":\"partial\"},{}]", "stop");
        enqueueModel(INSIGHTS, "end_turn");
        for (int call = 1; call <= 3; call++) {
            mvc.perform(signed(get(ROOT), FACTORY, 24, "viewer")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].message").value("本期订单数为 3 单。"));
            assertThat(store).isEmpty();
            assertThat(python.getRequestCount()).isEqualTo(call);
        }
        dashboard(FACTORY, "viewer", "核对订单");
        dashboard(FACTORY, "viewer", "核对订单");
        assertThat(python.getRequestCount()).isEqualTo(4);
    }

    @Test
    void defaultDashboardUsesLiveFactoryPriceGrantAndIsolatesBothCacheTiers() throws Exception {
        enqueueModel(INSIGHTS, "stop");
        dashboard(FACTORY, "viewer", "核对订单");
        String restrictedPrompt = mapper.readTree(outgoing().getBody().readUtf8())
                .path("messages").get(1).path("content").asText();
        assertThat(restrictedPrompt).contains("订单数").doesNotContain("78123", "14321", "SALES_AMOUNT");

        dashboardPriceGrant.set(true);
        String amount = "本期销售额为 78123 元";
        enqueueModel("[{\"message\":\"" + amount + "\"}]", "stop");
        dashboard(FACTORY, "viewer", amount);
        String full = mapper.readTree(outgoing().getBody().readUtf8())
                .path("messages").get(1).path("content").asText();
        assertThat(full).contains("78123", "14321", "SALES_AMOUNT");
        dashboard(FACTORY, "viewer", amount);

        dashboardPriceGrant.set(false);
        dashboard(FACTORY, "viewer", "核对订单");
        assertThat(python.getRequestCount()).isEqualTo(2);
        assertThat(store).hasSize(2);
        System.out.println("PASS defaultDashboardUsesLiveFactoryPriceGrantAndIsolatesBothCacheTiers");
    }

    @Test
    void dashboardCachesEachLanguageAndPriceTierAtTheSignedHttpEntry() throws Exception {
        var cases = List.of(
                new DashboardAnswer("zh-CN", false, "核对订单记录。"),
                new DashboardAnswer("en-US", false, "Check the order records."),
                new DashboardAnswer("zh-CN", true, "本期销售额为 78123 元。"),
                new DashboardAnswer("en-US", true, "The revenue was 78,123 CNY."));
        for (var sample : cases) {
            enqueueModel(mapper.writeValueAsString(List.of(Map.of("message", sample.message()))), "stop");
        }
        for (var sample : cases) {
            dashboard(sample);
            var request = outgoing();
            assertIdentity(request, FACTORY, "viewer", "24");
            assertThat(request.getHeader("Accept-Language")).isEqualTo(sample.language());
            var messages = mapper.readTree(request.getBody().readUtf8()).path("messages");
            var system = messages.get(0).path("content").asText();
            if ("en-US".equals(sample.language())) {
                assertThat(system).contains("Write user-facing prose in English (en-US)");
            } else {
                assertThat(system).contains("你是一位专业的BI分析师").doesNotContain("English (en-US)");
            }
            var user = messages.get(1).path("content").asText();
            if (sample.priceVisible()) {
                assertThat(user).contains("78123", "SALES_AMOUNT");
            } else {
                assertThat(user).contains("订单数").doesNotContain("78123", "SALES_AMOUNT");
            }
        }
        for (var sample : cases.reversed()) {
            dashboard(sample);
        }
        assertThat(python.getRequestCount()).isEqualTo(4);
        assertThat(store).hasSize(4);
        System.out.println("PASS dashboardCachesEachLanguageAndPriceTierAtTheSignedHttpEntry");
    }

    @Test
    void dashboardPriceTierSeparatesCacheEntriesEvenWithIdenticalPromptData() throws Exception {
        var keyMapper = spy(mapper);
        doAnswer(call -> {
            List<?> key = call.getArgument(0);
            List<?> version = (List<?>) key.get(2);
            // Hold both data prompts equal. Tenant, role, dates and locale stay fixed.
            return mapper.writeValueAsBytes(List.of(key.get(0), key.get(1),
                    version.subList(0, version.size() - 2)));
        }).when(keyMapper).writeValueAsBytes(anyList());
        ReflectionTestUtils.setField(dashboardService, "versionedAiResultCache", cache(keyMapper));

        var hidden = new DashboardAnswer("en-US", false, "Check the order records.");
        var visible = new DashboardAnswer("en-US", true, "The revenue was 78,123 CNY.");
        for (var sample : List.of(visible, hidden)) {
            enqueueModel(mapper.writeValueAsString(List.of(Map.of("message", sample.message()))), "stop");
        }
        for (var sample : List.of(visible, hidden, hidden, visible)) {
            dashboard(sample);
        }
        assertThat(python.getRequestCount()).isEqualTo(2);
        assertThat(store).hasSize(2);
        System.out.println("PASS dashboardPriceTierSeparatesCacheEntriesEvenWithIdenticalPromptData");
    }

    private record DashboardAnswer(String language, boolean priceVisible, String message) {}

    private void dashboard(DashboardAnswer answer) throws Exception {
        dashboardPriceGrant.set(answer.priceVisible());
        mvc.perform(signed(get(ROOT).header("Accept-Language", answer.language()), FACTORY, 24, "viewer"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Language", answer.language()))
                .andExpect(jsonPath("$.data[0].message").value(answer.message()));
    }

    @Test
    void restrictedDashboardRejectsModelAmountsAndRemovesFirstScreenLegacyText() throws Exception {
        for (String output : List.of("本期销售额为 78123.", "营业额为九万八千元。")) {
            enqueueModel("[{\"message\":\"" + output + "\"}]", "stop");
            dashboard(FACTORY, "viewer", "本期订单数为 3 单。");
            assertThat(store).isEmpty();
        }
        for (String suffix : List.of("", "/custom")) {
            var request = get(ROOT.replace("/insights", "") + suffix);
            if (!suffix.isEmpty()) request.param("startDate", "2026-11-01").param("endDate", "2026-11-02");
            mvc.perform(signed(request, FACTORY, 24, "viewer")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.aiInsights[0].message").value("本期订单数为 3 单。"));
        }
        dashboardPriceGrant.set(true);
        mvc.perform(signed(get(ROOT.replace("/insights", "")), FACTORY, 24, "viewer")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.aiInsights[0].message").value("本期销售额 78123 元"));
        System.out.println("PASS restrictedDashboardRejectsModelAmountsAndRemovesFirstScreenLegacyText");
    }

    @Test
    void realDailySchedulerUsesLowestRoleAndReusesVersionedModelOutput() throws Exception {
        var factory = factory(FACTORY);
        when(factories.findByIsActiveTrue()).thenReturn(List.of(factory));
        var collector = mock(OperatingReportCollector.class);
        var reportStore = mock(OperatingReportStore.class);
        var codec = new OperatingReportCodec(mapper);
        var fetches = new AtomicInteger();
        when(collector.collect(any(), eq("daily"), any(), any())).thenAnswer(call -> {
            LocalDate date = call.getArgument(2);
            String fetchedAt = cacheTime.plusSeconds(fetches.incrementAndGet()).toString();
            return new OperatingReportAssembler.Input("daily", date, date, fetchedAt,
                    List.of(new OperatingReportSnapshot.SourceReceipt("sales", fetchedAt, "业务口径")),
                    Map.of("summary", Map.of("orderCount", orders.get())), Map.of(), Map.of(),
                    Map.of(), Map.of(), Map.of(), List.of(), Map.of(), List.of(), Map.of());
        });
        when(reportStore.save(eq(FACTORY), any(), eq(true))).thenAnswer(call -> {
            var report = new AIAnalysisResult();
            report.setAnalysisText(codec.encode(call.getArgument(1)));
            return report;
        });
        var generator = new OperatingReportGenerator(factories, mock(PermissionService.class), collector,
                new OperatingReportAssembler(), codec, reportStore, model, mock(AIReportPromptConfigRepository.class));
        ReflectionTestUtils.setField(generator, "resultCache", cache);
        var enterprise = new AIEnterpriseService();
        ReflectionTestUtils.setField(enterprise, "operatingReports", generator);
        var scheduler = scheduler(enterprise);

        enqueueModel(REPORT, "stop_sequence");
        enqueueModel(REPORT, "stop");
        scheduler.generateDailyReportsForAllFactories();
        var request = outgoing();
        assertThat(request.getPath()).isEqualTo("/api/llm/chat");
        assertIdentity(request, FACTORY, "system", null);
        assertThat(request.getHeader("Accept-Language")).isEqualTo("it-IT");
        assertThat(request.getBody().readUtf8()).contains("Italian (it-IT)");
        scheduler.generateDailyReportsForAllFactories();
        assertThat(python.getRequestCount()).isEqualTo(1);
        orders.incrementAndGet();
        scheduler.generateDailyReportsForAllFactories();
        assertThat(python.getRequestCount()).isEqualTo(2);
        verify(reportStore, times(3)).save(eq(FACTORY), any(), eq(true));
    }

    /**
     * The scheduled report goes through the result cache. With the application's own JSON settings, the second run
     * must be answered from the stored text alone: a result that cannot be read back would ask the model again.
     */
    @Test
    void scheduledReportIsReadBackFromTheCacheWithTheProductionJsonSettings() throws Exception {
        var settings = new java.util.Properties();
        try (var file = getClass().getResourceAsStream("/application-pg-prod.properties")) {
            settings.load(file);
        }
        String[] jackson = settings.stringPropertyNames().stream().filter(name -> name.startsWith("spring.jackson."))
                .map(name -> name + "=" + settings.getProperty(name)).toArray(String[]::new);
        assertThat(jackson).hasSizeGreaterThan(3);
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration.class))
                .withUserConfiguration(com.cretas.aims.config.EnumCoercionJacksonConfig.class,
                        com.cretas.aims.config.PriceSensitiveJacksonConfig.class)
                .withPropertyValues(jackson).run(context -> {
            var appMapper = context.getBean(ObjectMapper.class);
            var factory = factory(FACTORY);
            when(factories.findById(FACTORY)).thenReturn(Optional.of(factory));
            var collector = mock(OperatingReportCollector.class);
            when(collector.collect(any(), eq("daily"), any(), any())).thenAnswer(call -> new OperatingReportAssembler.Input(
                    "daily", call.getArgument(2), call.getArgument(2), cacheTime.toString(), List.of(),
                    Map.of("summary", Map.of("orderCount", 3)), Map.of(), Map.of(),
                    Map.of(), Map.of(), Map.of(), List.of(), Map.of(), List.of(), Map.of()));
            var codec = new OperatingReportCodec(appMapper);
            List<OperatingReportSnapshot> saved = new java.util.ArrayList<>();
            var reportStore = mock(OperatingReportStore.class);
            when(reportStore.save(eq(FACTORY), any(), eq(true))).thenAnswer(call -> {
                saved.add(call.getArgument(1));
                var report = new AIAnalysisResult();
                report.setAnalysisText(codec.encode(call.getArgument(1)));
                return report;
            });
            var generator = new OperatingReportGenerator(factories, mock(PermissionService.class), collector,
                    new OperatingReportAssembler(), codec, reportStore, model, mock(AIReportPromptConfigRepository.class));
            ReflectionTestUtils.setField(generator, "resultCache", cache(appMapper));

            String good = "{\"text\":\"先核对销售订单\",\"refs\":[\"m1\"]}", bad = "{\"text\":\"成本涨了三成\",\"refs\":[\"m1\"]}";
            enqueueModel("{\"conclusions\":[" + String.join(",", good, bad, good, bad, good) + "]}", "stop");
            var day = java.time.LocalDate.of(2026, 12, 18);
            generator.scheduled(FACTORY, "daily", day, day);
            assertThat(store).hasSize(1);
            generator.scheduled(FACTORY, "daily", day, day);

            assertThat(python.getRequestCount()).as("the second report comes from the cache").isEqualTo(1);
            assertThat(saved).hasSize(2).allSatisfy(report -> {
                assertThat(report.insights()).hasSize(3);
                assertThat(report.omittedConclusions()).isEqualTo(2);
            });
            assertThat(saved.getLast().insights()).isEqualTo(saved.getFirst().insights());
        });
    }

    @Test
    void legacyDailySchedulerForwardsSystemAndDoesNotSaveIncompletePythonResults() throws Exception {
        var factory = factory(FACTORY);
        factory.setType(FactoryType.RESTAURANT);
        when(factories.findByIsActiveTrue()).thenReturn(List.of(factory));
        var enterprise = new AIEnterpriseService();
        var cost = new AIAnalysisService();
        var reports = mock(AIAnalysisResultRepository.class);
        var processing = mock(ProcessingService.class);
        when(processing.getWeeklyBatchesCost(eq(FACTORY), any(), any())).thenReturn(List.of());
        ReflectionTestUtils.setField(cost, "pythonSmartBIClient", smartBiClient);
        ReflectionTestUtils.setField(enterprise, "operatingReports", mock(OperatingReportGenerator.class));
        ReflectionTestUtils.setField(enterprise, "basicAIService", cost);
        ReflectionTestUtils.setField(enterprise, "analysisResultRepository", reports);
        ReflectionTestUtils.setField(enterprise, "promptConfigRepository", mock(AIReportPromptConfigRepository.class));
        ReflectionTestUtils.setField(enterprise, "processingService", processing);
        var scheduler = scheduler(enterprise);

        python.enqueue(json("{\"success\":true,\"answer\":\"未完成的结果\",\"warning\":\"结果不完整\"}"));
        scheduler.generateDailyReportsForAllFactories();
        var partialRequest = outgoing();
        assertThat(partialRequest.getPath()).isEqualTo("/api/chat/general-analysis");
        assertIdentity(partialRequest, FACTORY, "system", null);
        assertThat(partialRequest.getHeader("Accept-Language")).isEqualTo("it-IT");
        verifyNoInteractions(reports);

        python.enqueue(json("{\"success\":true,\"answer\":\"Controlla le registrazioni della produzione\",\"cacheToken\":\"completed-fixture\"}"));
        scheduler.generateDailyReportsForAllFactories();
        assertIdentity(outgoing(), FACTORY, "system", null);
        verify(reports).save(argThat(report -> "Controlla le registrazioni della produzione".equals(report.getAnalysisText())
                && "it-IT".equals(report.getOutputLocale())));
    }

    private AIReportScheduler scheduler(AIEnterpriseService enterprise) {
        var scheduler = new AIReportScheduler();
        ReflectionTestUtils.setField(scheduler, "aiEnterpriseService", enterprise);
        ReflectionTestUtils.setField(scheduler, "factoryRepository", factories);
        var localeResolver = mock(FactoryLocaleResolver.class);
        when(localeResolver.factoryLanguage(FACTORY)).thenReturn("it-IT");
        ReflectionTestUtils.setField(scheduler, "localeResolver", localeResolver);
        return scheduler;
    }

    private void dashboard(String factory, String role, String expected) throws Exception {
        mvc.perform(signed(get("/api/mobile/" + factory + "/smart-bi/dashboard/executive/insights"),
                        factory, 24, role))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].message").value(expected));
    }

    private MockHttpServletRequestBuilder signed(MockHttpServletRequestBuilder request, String factory,
                                                  long id, String role) {
        var user = new User();
        user.setId(id);
        user.setFactoryId(factory);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        user.setRoleCode(role);
        when(users.findByIdAndFactoryId(id, factory)).thenReturn(Optional.of(user));
        return request.header("Authorization", "Bearer " + jwt.generateToken(id, factory, "fixture", role))
                .header("X-Factory-Id", "FRONTEND-FACTORY").header("X-User-Role", "factory_super_admin")
                .header("X-User-Id", "999");
    }

    private Factory factory(String id) {
        var factory = new Factory();
        factory.setId(id);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        return factory;
    }

    private static void assertIdentity(RecordedRequest request, String factory, String role, String id) {
        assertThat(request.getHeader("X-Internal-Secret")).isEqualTo(INTERNAL);
        assertThat(request.getHeader("X-Factory-Id")).isEqualTo(factory);
        assertThat(request.getHeader("X-User-Role")).isEqualTo(role);
        assertThat(request.getHeader("X-User-Id")).isEqualTo(id);
    }

    private RecordedRequest outgoing() throws Exception {
        var request = python.takeRequest(2, TimeUnit.SECONDS);
        assertThat(request).as("actual Python HTTP request").isNotNull();
        return request;
    }

    private void enqueueModel(String content, String finishReason) {
        Map<String, Object> choice = new HashMap<>();
        choice.put("message", Map.of("content", content));
        if (finishReason != null) choice.put("finish_reason", finishReason);
        python.enqueue(json(mapper.valueToTree(Map.of("choices", List.of(choice))).toString()));
    }

    private static MockResponse json(String body) {
        return new MockResponse().setHeader("Content-Type", "application/json").setBody(body);
    }

    private record CacheEntry(String value, Instant expiresAt) {
    }

    private VersionedAiResultCache cache() {
        return cache(mapper);
    }

    @SuppressWarnings("unchecked")
    private VersionedAiResultCache cache(ObjectMapper cacheMapper) {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> {
            var entry = store.get(call.getArgument(0));
            return entry != null && (entry.expiresAt() == null || cacheTime.isBefore(entry.expiresAt()))
                    ? entry.value() : null;
        });
        doAnswer(call -> {
            store.put(call.getArgument(0), new CacheEntry(call.getArgument(1), null));
            return null;
        }).when(values).set(anyString(), anyString());
        doAnswer(call -> {
            Duration ttl = call.getArgument(2);
            store.put(call.getArgument(0), new CacheEntry(call.getArgument(1), cacheTime.plus(ttl)));
            return null;
        }).when(values).set(anyString(), anyString(), any(Duration.class));
        var beans = new StaticListableBeanFactory(Map.of("redis", redis));
        return new VersionedAiResultCache(beans.getBeanProvider(StringRedisTemplate.class), cacheMapper);
    }

    @RestController
    static class GeneralAnalysisEntry {
        private final PythonSmartBIClient client;

        GeneralAnalysisEntry(PythonSmartBIClient client) {
            this.client = client;
        }

        @GetMapping("/api/mobile/{factoryId}/test-general")
        String analyze(@PathVariable String factoryId) throws Exception {
            return client.analyzeGeneral(factoryId, "999",
                    PythonGeneralAnalysisRequest.builder().message("分析测试数据").build()).getEffectiveAnalysis();
        }

        @GetMapping("/api/mobile/{factoryId}/test-no-capture")
        String analyzeWithoutCapture(@PathVariable String factoryId) throws Exception {
            return client.analyzeGeneralWithoutCapture(factoryId,
                    PythonGeneralAnalysisRequest.builder().message("分析测试数据").build()).getEffectiveAnalysis();
        }

        @GetMapping("/api/mobile/{factoryId}/test-adjuncts")
        void callAdjacentExits() {
            client.mapFields(List.of("orders"), "sales");
            client.getChartConfig(List.of(), "sales");
            client.generateInsight(Map.of("orders", 3), "sales");
        }
    }
}
