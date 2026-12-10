package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.enums.PlatformRole;
import com.cretas.aims.entity.smartbi.SmartBiAnalysisCache;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.smartbi.SmartBiAnalysisCacheRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformCustomerDashboardGoldContractTest {
    private static final String FACTORY = "F006";
    private static final String TEST_SECRET = "synthetic-gold-test";
    private static final String YEAR = "/dashboard?period=year";
    private static final String CUSTOM = "/dashboard/executive/custom?startDate=2026-08-08&endDate=2026-11-05";
    private static final long USER_ID = 24L;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final Map<String, SmartBiAnalysisCache> cacheRows = new HashMap<>();
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final JwtUtil jwt = new JwtUtil();
    private HttpServer goldServer;
    private SmartBIServiceImpl dashboard;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        goldServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        goldServer.createContext("/api/smartbi/gold/", this::replyWithGoldFacts);
        goldServer.start();
        var config = new PythonSmartBIConfig();
        config.setUrl("http://127.0.0.1:" + goldServer.getAddress().getPort());
        var gold = new GoldFinanceClient(config);
        ReflectionTestUtils.setField(gold, "internalSecret", TEST_SECRET);

        var builder = new GoldDashboardBuilder(gold);
        var sales = mock(SalesAnalysisService.class);
        when(sales.servesGoldPrimary(FACTORY)).thenReturn(true);
        when(sales.getSalesOverview(eq(FACTORY), any(), any())).thenAnswer(call ->
                builder.buildFromGoldWithCharts(FACTORY, call.getArgument(1), call.getArgument(2)));
        var dept = mock(DepartmentAnalysisService.class);
        var region = mock(RegionAnalysisService.class);
        var finance = mock(FinanceAnalysisService.class);
        var recommendations = mock(RecommendationService.class);
        var prices = new InsightPriceAccess(users, new PriceVisibility(permissions));
        var cache = mock(SmartBiAnalysisCacheRepository.class);
        when(cache.findByFactoryIdAndCacheKey(eq(FACTORY), any())).thenAnswer(call ->
                Optional.ofNullable(cacheRows.get(call.getArgument(1))));
        when(cache.findIncludingDeletedByFactoryIdAndCacheKey(eq(FACTORY), any())).thenAnswer(call ->
                Optional.ofNullable(cacheRows.get(call.getArgument(1))));
        when(cache.save(any())).thenAnswer(call -> {
            SmartBiAnalysisCache row = call.getArgument(0);
            cacheRows.put(row.getCacheKey(), row);
            return row;
        });
        dashboard = new SmartBIServiceImpl(sales, dept, region, finance, mock(SmartBIIntentService.class),
                mock(SmartBIPromptService.class), recommendations, cache,
                mock(SmartBiUsageRecordRepository.class), mock(SmartBiBillingConfigRepository.class),
                mock(SmartBiQueryHistoryRepository.class), mock(SmartBiSalesDataRepository.class), mapper);
        ReflectionTestUtils.setField(dashboard, "insightPrices", prices);
        var controller = new SmartBIDashboardController(sales, dept, region, finance,
                mock(InventoryHealthAnalysisService.class), mock(ProcurementAnalysisService.class),
                recommendations, dashboard, null, null);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);

        var factory = new Factory();
        factory.setId(FACTORY);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        var factories = mock(FactoryRepository.class);
        when(factories.findById(FACTORY)).thenReturn(Optional.of(factory));
        ReflectionTestUtils.setField(jwt, "secret", "synthetic-platform-dashboard-signing-material");
        ReflectionTestUtils.setField(jwt, "expiration", 60_000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", factories);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(auth)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    @AfterEach
    void stop() {
        if (dashboard != null) dashboard.shutdownExecutor();
        if (goldServer != null) goldServer.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, CUSTOM})
    void verifiedPlatformViewGetsExactGoldRevenue(String path) throws Exception {
        var token = jwt.generatePlatformFactoryViewToken(USER_ID, "fixture", PlatformRole.super_admin.name(), FACTORY);
        assertAmounts(readDashboard(path, token), true);
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, CUSTOM})
    void factoryActorWithoutPriceGrantStillGetsMasked(String path) throws Exception {
        // Dispatcher may receive priced Gold facts. Java must still apply the factory permission.
        assertAmounts(readDashboard(path, factoryToken("dispatcher", false)), false);
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, CUSTOM})
    void factoryActorWithPriceGrantStillGetsExactGoldRevenue(String path) throws Exception {
        assertAmounts(readDashboard(path, factoryToken("factory_super_admin", true)), true);
    }

    @Test
    void compositeDoesNotReuseTheMaskedCacheOrExposeAmountsOnThePeriodExecutiveRoute() throws Exception {
        var token = jwt.generatePlatformFactoryViewToken(USER_ID, "fixture", PlatformRole.super_admin.name(), FACTORY);
        var periodExecutive = "/dashboard/executive?period=year";
        assertThat(card(readDashboard(periodExecutive, token), "total_revenue").path("rawValue").isNull()).isTrue();
        assertThat(cacheRows).containsKey("dashboard:year:platform:super_admin:gold-primary");
        assertAmounts(readDashboard(YEAR, token), true);
        assertThat(card(readDashboard(periodExecutive, token), "total_revenue").path("rawValue").isNull()).isTrue();
    }

    private String factoryToken(String role, boolean canViewPrices) {
        var user = new User();
        user.setId(USER_ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(USER_ID, FACTORY)).thenReturn(Optional.of(user));
        when(permissions.hasConfiguredPermission(user, PriceSensitive.SALES, Set.of())).thenReturn(canViewPrices);
        return jwt.generateToken(USER_ID, FACTORY, "fixture", role);
    }

    private JsonNode readDashboard(String path, String token) throws Exception {
        var response = mvc.perform(get("/api/mobile/" + FACTORY + "/smart-bi" + path)
                        .header("Authorization", "Bearer " + token)
                        .header("X-SmartBI-Platform-Dashboard", "true"))
                .andExpect(status().isOk()).andReturn().getResponse();
        JsonNode data = mapper.readTree(response.getContentAsByteArray()).path("data");
        return data.has("sales") ? data.path("sales") : data;
    }

    private static void assertAmounts(JsonNode data, boolean visible) {
        assertThat(card(data, "bill_count").path("rawValue").asInt()).isEqualTo(810);
        assertThat(card(data, "store_count").path("rawValue").asInt()).isEqualTo(3);
        JsonNode store = data.at("/rankings/top_stores/0/value");
        if (visible) {
            assertAmount(card(data, "total_revenue"), "7833.47");
            assertAmount(card(data, "avg_bill_value"), "9.67");
            assertThat(store.isNumber()).as("top_stores.value").isTrue();
            assertThat(store.decimalValue()).isEqualByComparingTo("2612.15");
        } else {
            assertThat(data.path("kpiCards").findValuesAsText("key"))
                    .doesNotContain("total_revenue", "avg_bill_value");
            assertThat(store.isMissingNode()).as("top_stores.value").isTrue();
            assertThat(data.path("amountsHidden").asBoolean()).isTrue();
        }
    }

    private static JsonNode card(JsonNode data, String key) {
        for (JsonNode card : data.path("kpiCards")) {
            if (key.equals(card.path("key").asText())) return card;
        }
        throw new AssertionError("Missing " + key + " in " + data);
    }

    private static void assertAmount(JsonNode card, String expected) {
        assertThat(card.path("value").asText(null)).as(card.path("key").asText()).isEqualTo(expected);
        assertThat(card.path("rawValue").decimalValue()).isEqualByComparingTo(expected);
    }

    /** An HTTP fixture for the Gold contract, including the legacy forwarded-role mask. */
    private void replyWithGoldFacts(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        var role = headers.getFirst("X-User-Role");
        boolean priced = "factory_super_admin".equals(role) || "dispatcher".equals(role)
                || (TEST_SECRET.equals(headers.getFirst("X-Internal-Secret"))
                && FACTORY.equals(headers.getFirst("X-Factory-Id"))
                && "true".equals(headers.getFirst("X-SmartBI-Platform-Dashboard")));
        String body = exchange.getRequestURI().getPath().endsWith("/finance-summary")
                ? """
                  {"total_revenue":%s,"avg_bill_value":%s,"bill_count":810,"store_count":3,
                   "top_stores":[{"store_name":"门店一","revenue":%s}]}
                  """.formatted(priced ? "7833.47" : "null", priced ? "9.67" : "null", priced ? "2612.15" : "null")
                : "{}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
