package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.DashboardResponse;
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
import com.cretas.aims.security.PriceFieldResponseAdvice;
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
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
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
    private static final String PERIOD_EXECUTIVE = "/dashboard/executive?period=year";
    private static final String PERIOD_INSIGHTS = "/dashboard/executive/insights?period=month";
    private static final String CUSTOM = "/dashboard/executive/custom?startDate=2026-08-08&endDate=2026-11-05";
    private static final long USER_ID = 24L;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final Map<String, SmartBiAnalysisCache> cacheRows = new HashMap<>();
    private final List<JsonNode> goldFinanceSummaries = new CopyOnWriteArrayList<>();
    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final DepartmentAnalysisService departments = mock(DepartmentAnalysisService.class);
    private final ProcurementAnalysisService procurement = mock(ProcurementAnalysisService.class);
    private final JwtUtil jwt = new JwtUtil();
    private HttpServer goldServer;
    private volatile boolean pricedGoldChartsWithoutDashboardMarker;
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
        dashboard = new SmartBIServiceImpl(sales, departments, region, finance, mock(SmartBIIntentService.class),
                mock(SmartBIPromptService.class), recommendations, cache,
                mock(SmartBiUsageRecordRepository.class), mock(SmartBiBillingConfigRepository.class),
                mock(SmartBiQueryHistoryRepository.class), mock(SmartBiSalesDataRepository.class), mapper);
        ReflectionTestUtils.setField(dashboard, "insightPrices", prices);
        var controller = new SmartBIDashboardController(sales, departments, region, finance,
                mock(InventoryHealthAnalysisService.class), procurement,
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
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);
        mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(auth)
                .setControllerAdvice(priceAdvice).addFilters(new PriceSensitiveContextFilter())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
    }

    @AfterEach
    void stop() {
        if (dashboard != null) dashboard.shutdownExecutor();
        if (goldServer != null) goldServer.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, CUSTOM, "/dashboard/executive?period=month"})
    void signedPlatformActorGetsExactGoldRevenue(String path) throws Exception {
        var token = jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
        JsonNode data = readDashboard(path, token);
        assertAmounts(data, true);
        assertChartAmounts(data, "sales_trend", "16.25", "27.50");
        assertChartAmounts(data, "category_distribution", "12.75", "9.50");
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, CUSTOM, PERIOD_EXECUTIVE})
    void factoryActorWithoutPriceGrantStillGetsMasked(String path) throws Exception {
        // Dispatcher may receive priced Gold facts. Java must still apply the factory permission.
        JsonNode data = readDashboard(path, factoryToken("dispatcher", false));
        assertAmounts(data, false);
        assertThat(data.path("charts").has("sales_trend")).isFalse();
        assertThat(data.path("charts").has("category_distribution")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, CUSTOM})
    void factoryActorWithPriceGrantStillGetsExactGoldRevenue(String path) throws Exception {
        JsonNode data = readDashboard(path, factoryToken("factory_super_admin", true));
        assertAmounts(data, true);
        assertChartAmounts(data, "sales_trend", "16.25", "27.50");
        assertChartAmounts(data, "category_distribution", "12.75", "9.50");
    }

    @Test
    void platformExecutiveAndCompositeShareGoldAmountsWithoutReusingTheMaskedFactoryCache() throws Exception {
        var token = jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
        var unpricedFactory = factoryToken("dispatcher", false);
        assertAmounts(readDashboard(PERIOD_EXECUTIVE, unpricedFactory), false);
        assertThat(cacheRows).containsOnlyKeys("dashboard:year:price-hidden:gold-primary");
        assertAmounts(readDashboard(PERIOD_EXECUTIVE, token), true);
        assertThat(cacheRows).containsOnlyKeys(
                "dashboard:year:platform:super_admin:gold-amounts:gold-primary",
                "dashboard:year:price-hidden:gold-primary");
        var cached = cacheRows.get("dashboard:year:platform:super_admin:gold-amounts:gold-primary");
        JsonNode beforeMask = mapper.readTree(cached.getKpiData());
        assertChartAmounts(beforeMask, "sales_trend", "16.25", "27.50");
        assertChartAmounts(beforeMask, "category_distribution", "12.75", "9.50");
        JsonNode platform = readDashboard(YEAR, token);
        assertAmounts(platform, true);
        assertChartAmounts(platform, "sales_trend", "16.25", "27.50");
        assertThat(readDashboard(YEAR, unpricedFactory).at("/charts/sales_trend").isMissingNode()).isTrue();
        assertThat(readDashboard(YEAR, token).path("charts")).isEqualTo(platform.path("charts"));
        assertAmounts(readDashboard(PERIOD_EXECUTIVE, token), true);
    }

    @Test
    void periodExecutiveReturnsExactGoldKpisRankingsAndBothSalesCharts() throws Exception {
        // Supply chart amounts even without the Gold marker to exercise Java's field approval independently.
        pricedGoldChartsWithoutDashboardMarker = true;
        var token = jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
        JsonNode response = readDashboard(PERIOD_EXECUTIVE, token);

        assertAll(
                () -> assertAmounts(response, true),
                () -> assertChartAmounts(response, "sales_trend", "16.25", "27.50"),
                () -> assertChartAmounts(response, "category_distribution", "12.75", "9.50"));
    }

    @Test
    void platformInsightsKeepsGoldFinanceSummaryMasked() throws Exception {
        var token = jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
        JsonNode insights = readDashboardData(PERIOD_INSIGHTS, token);

        assertThat(insights.isArray()).isTrue();
        assertThat(goldFinanceSummaries).as("Gold finance-summary responses for insights").isNotEmpty();
        for (JsonNode summary : goldFinanceSummaries) {
            assertThat(summary.path("bill_count").asInt()).isEqualTo(810);
            assertMaskedAmount(summary.path("total_revenue"), "insights Gold total_revenue");
            assertMaskedAmount(summary.path("avg_bill_value"), "insights Gold avg_bill_value");
            assertMaskedAmount(summary.at("/top_stores/0/revenue"), "insights Gold top_stores[0].revenue");
        }
    }

    /**
     * DEPT-MASK-1211: department_trend carries its amounts under department names
     * ({@code {period, 华北部: 6411.01}}), which masking by key name cannot recognize. The second
     * department is named like a count on purpose: a row key is business data, not a field name.
     */
    @ParameterizedTest
    @ValueSource(strings = {YEAR, PERIOD_EXECUTIVE, CUSTOM})
    void platformActorGetsNoDepartmentAmountsKeyedByDepartmentName(String path) throws Exception {
        stubDepartmentTrendKeyedByDepartmentName();
        var token = jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
        JsonNode response = readDashboardData(path, token);
        JsonNode sales = response.has("sales") ? response.path("sales") : response;

        // The platform exception stays: KPI, store ranking and the two approved sales charts.
        assertAmounts(sales, true);
        assertChartAmounts(sales, "sales_trend", "16.25", "27.50");
        assertChartAmounts(sales, "category_distribution", "12.75", "9.50");

        JsonNode chart = sales.at("/charts/department_trend");
        assertThat(chart.path("yaxisField").asText()).isEqualTo("amount");
        assertThat(chart.path("data").size()).as("the builder ran and the chart reached the response").isEqualTo(2);
        for (int i = 0; i < 2; i++) {
            JsonNode row = chart.path("data").get(i);
            assertThat(row.path("period").asText()).isEqualTo(i == 0 ? "2026-W40" : "2026-W41");
            for (String department : DEPARTMENTS) {
                assertThat(row.has(department)).as("row %s keeps the series key %s", i, department).isTrue();
                assertMaskedAmount(row.path(department), "department_trend[" + i + "]." + department);
            }
        }
        assertThat(mapper.convertValue(chart.at("/options/series"), List.class)).containsExactlyElementsOf(DEPARTMENTS);
        assertThat(chart.at("/options/amountsHidden").asBoolean()).isTrue();
        assertThat(response.toString()).doesNotContain("6411.01", "10705.92", "333.33", "444.44");
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, PERIOD_EXECUTIVE, CUSTOM})
    void factoryActorWithoutPriceGrantGetsNoDepartmentTrend(String path) throws Exception {
        stubDepartmentTrendKeyedByDepartmentName();
        JsonNode response = readDashboardData(path, factoryToken("dispatcher", false));
        JsonNode sales = response.has("sales") ? response.path("sales") : response;
        assertAmounts(sales, false);
        assertThat(sales.path("charts").has("department_trend")).isFalse();
        assertThat(response.toString()).doesNotContain("6411.01", "10705.92", "333.33", "444.44");
    }

    @ParameterizedTest
    @ValueSource(strings = {YEAR, PERIOD_EXECUTIVE, CUSTOM})
    void factoryActorWithPriceGrantStillGetsDepartmentAmounts(String path) throws Exception {
        stubDepartmentTrendKeyedByDepartmentName();
        JsonNode sales = readDashboard(path, factoryToken("factory_super_admin", true));
        assertAmounts(sales, true);
        JsonNode rows = sales.at("/charts/department_trend/data");
        assertThat(rows.size()).isEqualTo(2);
        assertThat(rows.get(0).path("华北部").decimalValue()).isEqualByComparingTo("6411.01");
        assertThat(rows.get(1).path("华北部").decimalValue()).isEqualByComparingTo("10705.92");
        assertThat(rows.get(0).path("订单数量").decimalValue()).isEqualByComparingTo("333.33");
        assertThat(sales.at("/charts/department_trend/options/amountsHidden").isMissingNode()).isTrue();
    }

    private static final List<String> DEPARTMENTS = List.of("华北部", "订单数量");

    /** Same shape as DepartmentAnalysisServiceImpl#getDepartmentTrendComparison. */
    private void stubDepartmentTrendKeyedByDepartmentName() {
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("period", "2026-W40");
        first.put("华北部", new BigDecimal("6411.01"));
        first.put("订单数量", new BigDecimal("333.33"));
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("period", "2026-W41");
        second.put("华北部", new BigDecimal("10705.92"));
        second.put("订单数量", new BigDecimal("444.44"));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("series", new java.util.ArrayList<>(DEPARTMENTS));
        options.put("period", "WEEK");
        when(departments.getDepartmentTrendComparison(eq(FACTORY), any(), any(), eq("WEEK")))
                .thenReturn(ChartConfig.builder().chartType("LINE").title("部门销售趋势对比")
                        .xAxisField("period").yAxisField("amount").seriesField("department")
                        .data(List.of(first, second)).options(options).build());
    }

    @Test
    void unifiedDashboardMasksDepartmentAndProcurementAmounts() throws Exception {
        // A department chart with a plain amount column is masked as well (not the production shape, see above).
        when(departments.getDepartmentTrendComparison(eq(FACTORY), any(), any(), eq("WEEK")))
                .thenReturn(amountChart("period", "2026-W32", "31.25"));
        when(procurement.getProcurementOverview(eq(FACTORY), any(), any())).thenReturn(
                DashboardResponse.builder().charts(Map.of("采购趋势", amountChart("date", "2026-08-08", "75.50"))).build());
        var token = jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
        JsonNode response = readDashboardData(YEAR, token);
        JsonNode sales = response.path("sales");
        assertChartAmounts(sales, "sales_trend", "16.25", "27.50");
        assertChartAmounts(sales, "category_distribution", "12.75", "9.50");

        JsonNode departmentRow = sales.at("/charts/department_trend/data/0");
        assertThat(departmentRow.path("period").asText()).isEqualTo("2026-W32");
        assertMaskedAmount(departmentRow.path("amount"), "sales.charts.department_trend[0].amount");
        JsonNode procurementRow = response.at("/procurement/charts/采购趋势/data/0");
        assertThat(procurementRow.path("date").asText()).isEqualTo("2026-08-08");
        assertMaskedAmount(procurementRow.path("amount"), "procurement.charts.采购趋势[0].amount");
    }

    private static ChartConfig amountChart(String xAxis, String label, String amount) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(xAxis, label);
        row.put("amount", new BigDecimal(amount));
        return ChartConfig.builder().chartType("LINE").xAxisField(xAxis).yAxisField("amount")
                .data(List.of(row)).build();
    }

    private static void assertMaskedAmount(JsonNode amount, String field) {
        assertThat(amount.isNull()).as("%s expected null, got %s", field, amount).isTrue();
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
        when(permissions.hasPermission(user, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).thenReturn(canViewPrices);
        when(permissions.hasPermission(user, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION)).thenReturn(canViewPrices);
        return jwt.generateToken(USER_ID, FACTORY, "fixture", role);
    }

    private JsonNode readDashboard(String path, String token) throws Exception {
        JsonNode data = readDashboardData(path, token);
        return data.has("sales") ? data.path("sales") : data;
    }

    private JsonNode readDashboardData(String path, String token) throws Exception {
        var response = mvc.perform(get("/api/mobile/" + FACTORY + "/smart-bi" + path)
                        .header("Authorization", "Bearer " + token)
                        .header("X-SmartBI-Platform-Dashboard", "true"))
                .andExpect(status().isOk()).andReturn().getResponse();
        return mapper.readTree(response.getContentAsByteArray()).path("data");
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

    private static void assertChartAmounts(JsonNode dashboard, String chart, String... expected) {
        JsonNode rows = dashboard.at("/charts/" + chart + "/data");
        assertThat(rows.size()).as(chart + " row count").isEqualTo(expected.length);
        for (int i = 0; i < expected.length; i++) {
            JsonNode amount = rows.get(i).path("amount");
            assertThat(amount.isNumber()).as("%s[%s].amount expected %s, got %s", chart, i, expected[i], amount).isTrue();
            assertThat(amount.decimalValue()).isEqualByComparingTo(expected[i]);
        }
    }

    /** An HTTP fixture for the Gold contract, including the legacy forwarded-role mask. */
    private void replyWithGoldFacts(HttpExchange exchange) throws IOException {
        var headers = exchange.getRequestHeaders();
        var role = headers.getFirst("X-User-Role");
        boolean priced = "factory_super_admin".equals(role) || "dispatcher".equals(role)
                || (TEST_SECRET.equals(headers.getFirst("X-Internal-Secret"))
                && FACTORY.equals(headers.getFirst("X-Factory-Id"))
                && "true".equals(headers.getFirst("X-SmartBI-Platform-Dashboard")));
        boolean pricedCharts = priced || pricedGoldChartsWithoutDashboardMarker;
        String path = exchange.getRequestURI().getPath();
        String body = switch (path) {
            case "/api/smartbi/gold/finance-summary" -> """
                  {"total_revenue":%s,"avg_bill_value":%s,"bill_count":810,"store_count":3,
                   "top_stores":[{"store_name":"门店一","revenue":%s}]}
                  """.formatted(priced ? "7833.47" : "null", priced ? "9.67" : "null", priced ? "2612.15" : "null");
            case "/api/smartbi/gold/daily-trend" -> """
                  {"points":[{"date":"2026-08-08","revenue":%s},{"date":"2026-08-09","revenue":%s}]}
                  """.formatted(pricedCharts ? "16.25" : "null", pricedCharts ? "27.50" : "null");
            case "/api/smartbi/gold/top-products" -> """
                  {"top_products":[{"product_name":"Fixture A","revenue":%s},{"product_name":"Fixture B","revenue":%s}]}
                  """.formatted(pricedCharts ? "12.75" : "null", pricedCharts ? "9.50" : "null");
            default -> throw new IllegalArgumentException(path);
        };
        if ("/api/smartbi/gold/finance-summary".equals(path)) {
            goldFinanceSummaries.add(mapper.readTree(body));
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
