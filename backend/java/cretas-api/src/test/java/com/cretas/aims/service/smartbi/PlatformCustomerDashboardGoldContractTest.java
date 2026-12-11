package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.dto.smartbi.RankingItem;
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
    private final FinanceAnalysisService finance = mock(FinanceAnalysisService.class);
    private final InventoryHealthAnalysisService inventory = mock(InventoryHealthAnalysisService.class);
    private final RegionAnalysisService region = mock(RegionAnalysisService.class);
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
                inventory, procurement,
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

    // ------------------------------------------------------------------ every chart amount (Steve 2026-12-11)

    @Test
    void platformSeesEveryChartAmountOnTheUnifiedDashboard() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, platformToken());
        JsonNode sales = data.path("sales");
        assertAll(
                () -> assertAmounts(sales, true),
                () -> assertChartAmounts(sales, "sales_trend", "16.25", "27.50"),
                () -> assertChartAmounts(sales, "category_distribution", "12.75", "9.50"),
                // Production row shape: department names are the keys, one of them reads like a count.
                () -> assertNumber(sales.at("/charts/department_trend/data/0/华北部"), "6411.01"),
                () -> assertNumber(sales.at("/charts/department_trend/data/0/订单数量"), "4333.29"),
                () -> assertNumber(sales.at("/rankings/department/0/value"), "14321.07"),
                () -> assertNumber(data.at("/departmentRanking/0/value"), "14321.07"),
                () -> assertNumber(data.at("/regionRanking/0/value"), "2727.45"),
                // Generic keys the response mask strips by name under charts.
                () -> assertNumber(data.at("/finance/charts/成本结构分析/data/0/value"), "4101.11"),
                () -> assertNumber(data.at("/finance/charts/利润趋势分析/data/0/利润"), "512.34"),
                () -> assertNumber(data.at("/finance/charts/利润趋势分析/options/average/value"), "498.76"),
                () -> assertNumber(data.at("/inventory/charts/库龄分布/data/0/value"), "903.25"),
                // Insight text keeps the count-only projection.
                () -> assertThat(sales.path("aiInsights").findValuesAsText("message"))
                        .containsExactly("本期账单数为 810 单。", "本期门店数为 3 家。"),
                () -> assertThat(sales.path("suggestions")).isEmpty(),
                () -> assertThat(sales.has("amountsHidden")).isFalse());
    }

    @ParameterizedTest
    @ValueSource(strings = {PERIOD_EXECUTIVE, CUSTOM})
    void platformSeesDepartmentAmountsOnTheExecutiveRoutes(String path) throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(path, platformToken());
        assertAll(
                () -> assertAmounts(data, true),
                () -> assertNumber(data.at("/charts/department_trend/data/0/华北部"), "6411.01"),
                () -> assertNumber(data.at("/charts/department_trend/data/0/订单数量"), "4333.29"),
                () -> assertNumber(data.at("/rankings/department/0/value"), "14321.07"),
                () -> assertThat(data.path("procurement").isMissingNode() || data.path("procurement").isNull())
                        .as("no procurement summary for a platform reader: %s", data.path("procurement")).isTrue(),
                () -> assertThat(data.toString()).doesNotContain("975311.53"));
    }

    @Test
    void platformNeverGetsPurchaseAmounts() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, platformToken());
        // The response was built and approved: without this reading the absences below prove nothing.
        assertNumber(data.at("/sales/charts/department_trend/data/0/华北部"), "6411.01");
        assertNumber(data.at("/finance/charts/成本结构分析/data/0/value"), "4101.11");

        JsonNode purchases = data.path("procurement");
        JsonNode costRow = data.at("/finance/charts/成本结构分析/data/1");
        JsonNode profitRow = data.at("/finance/charts/利润趋势分析/data/0");
        assertAll(
                // Typed KPI / ranking amounts are not reached by the response mask; the section is projected.
                () -> assertThat(purchases.path("amountsHidden").asBoolean()).as("procurement.amountsHidden").isTrue(),
                () -> assertThat(purchases.path("kpiCards")).as("procurement.kpiCards").isEmpty(),
                () -> assertThat(purchases.path("rankings")).as("procurement.rankings").isEmpty(),
                () -> assertThat(purchases.path("charts").has("采购趋势")).as("procurement chart").isFalse(),
                () -> assertThat(purchases.toString()).doesNotContain("975311.53"),
                // A purchase chart inside an approved section is removed, not approved.
                () -> assertThat(data.at("/finance/charts").has("采购金额趋势")).as("finance purchase chart").isFalse(),
                // A purchase row and a purchase key inside an approved chart stay under the response mask.
                () -> assertThat(costRow.path("name").asText()).isEqualTo("原料采购"),
                () -> assertMaskedAmount(costRow.path("value"), "finance.成本结构分析[原料采购].value"),
                () -> assertNumber(profitRow.path("利润"), "512.34"),
                () -> assertMaskedAmount(profitRow.path("采购单价"), "finance.利润趋势分析[0].采购单价"),
                () -> assertThat(data.toString())
                        .doesNotContain("975311.53", "861422.61", "742533.81", "633644.77"));
    }

    @Test
    void factoryReaderWithoutPriceGrantGetsNoChartAmountAnywhere() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, factoryToken("dispatcher", false));
        JsonNode sales = data.path("sales");
        assertAll(
                () -> assertAmounts(sales, false),
                () -> assertThat(sales.path("charts").has("department_trend")).as("department_trend").isFalse(),
                () -> assertThat(sales.path("rankings")).isEmpty(),
                () -> assertThat(data.path("departmentRanking")).isEmpty(),
                () -> assertThat(data.path("regionRanking")).isEmpty(),
                () -> assertThat(data.at("/finance/amountsHidden").asBoolean()).isTrue(),
                () -> assertThat(data.at("/finance/charts")).isEmpty(),
                () -> assertThat(data.at("/inventory/charts")).isEmpty(),
                () -> assertThat(data.toString()).doesNotContain("6411.01", "4333.29", "14321.07", "2727.45",
                        "4101.11", "512.34", "498.76", "903.25", "975311.53", "861422.61", "742533.81", "633644.77"));
    }

    @Test
    void factoryReaderWithPriceGrantKeepsEveryChartAmount() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, factoryToken("factory_super_admin", true));
        JsonNode sales = data.path("sales");
        assertAll(
                () -> assertAmounts(sales, true),
                () -> assertNumber(sales.at("/charts/department_trend/data/0/华北部"), "6411.01"),
                () -> assertNumber(sales.at("/charts/department_trend/data/0/订单数量"), "4333.29"),
                () -> assertNumber(sales.at("/rankings/department/0/value"), "14321.07"),
                () -> assertNumber(data.at("/regionRanking/0/value"), "2727.45"),
                () -> assertNumber(data.at("/finance/charts/成本结构分析/data/0/value"), "4101.11"),
                // Not a platform projection: the factory reader keeps the chart and its rows as built.
                () -> assertThat(data.at("/finance/charts").has("采购金额趋势")).isTrue(),
                () -> assertNumber(data.at("/inventory/charts/库龄分布/data/0/value"), "903.25"));
    }

    /** Every section of the unified dashboard, in the row shapes the services produce. */
    private void stubEveryDashboardSection() {
        Map<String, Object> trend = new LinkedHashMap<>();
        trend.put("period", "2026-W32");
        trend.put("华北部", new BigDecimal("6411.01"));
        trend.put("订单数量", new BigDecimal("4333.29"));
        when(departments.getDepartmentTrendComparison(eq(FACTORY), any(), any(), eq("WEEK")))
                .thenReturn(ChartConfig.builder().chartType("LINE").title("部门销售趋势对比").xAxisField("period")
                        .yAxisField("amount").seriesField("department").data(List.of(trend)).build());
        when(departments.getDepartmentRanking(eq(FACTORY), any(), any()))
                .thenReturn(List.of(rank("华北部", "14321.07")));
        when(region.getRegionRanking(eq(FACTORY), any(), any())).thenReturn(List.of(rank("华北", "2727.45")));

        Map<String, Object> average = new LinkedHashMap<>();
        average.put("value", new BigDecimal("498.76"));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("average", average);
        Map<String, ChartConfig> financeCharts = new LinkedHashMap<>();
        financeCharts.put("成本结构分析", ChartConfig.builder().chartType("PIE").title("成本结构分析")
                .xAxisField("name").yAxisField("value")
                .data(List.of(row("name", "原材料", "value", "4101.11"), row("name", "原料采购", "value", "742533.81")))
                .build());
        Map<String, Object> profit = row("month", "2026-08", "利润", "512.34");
        profit.put("采购单价", new BigDecimal("633644.77"));
        financeCharts.put("利润趋势分析", ChartConfig.builder().chartType("LINE").title("利润趋势分析")
                .xAxisField("month").yAxisField("利润").data(List.of(profit)).options(options).build());
        financeCharts.put("采购金额趋势", ChartConfig.builder().chartType("LINE").title("采购金额趋势")
                .xAxisField("date").yAxisField("amount").data(List.of(row("date", "2026-08-08", "amount", "861422.61")))
                .build());
        when(finance.getFinanceOverview(eq(FACTORY), any(), any()))
                .thenReturn(DashboardResponse.builder().charts(financeCharts).build());

        Map<String, ChartConfig> inventoryCharts = new LinkedHashMap<>();
        inventoryCharts.put("库龄分布", ChartConfig.builder().chartType("BAR").title("库龄分布")
                .xAxisField("category").yAxisField("value")
                .data(List.of(row("category", "0-30天", "value", "903.25"))).build());
        when(inventory.getInventoryHealth(eq(FACTORY), any(), any()))
                .thenReturn(DashboardResponse.builder().charts(inventoryCharts).build());

        Map<String, ChartConfig> purchaseCharts = new LinkedHashMap<>();
        purchaseCharts.put("采购趋势", ChartConfig.builder().chartType("LINE").title("采购趋势")
                .xAxisField("date").yAxisField("amount").data(List.of(row("date", "2026-08-08", "amount", "975311.53")))
                .build());
        Map<String, List<RankingItem>> suppliers = new LinkedHashMap<>();
        suppliers.put("supplier", List.of(rank("供应商甲", "975311.53")));
        when(procurement.getProcurementOverview(eq(FACTORY), any(), any())).thenReturn(DashboardResponse.builder()
                .kpiCards(List.of(KPICard.of("procurement_total", "采购总额", new BigDecimal("975311.53"), "元")))
                .rankings(suppliers).charts(purchaseCharts).build());
    }

    private static Map<String, Object> row(String labelKey, String label, String valueKey, String value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put(labelKey, label);
        row.put(valueKey, new BigDecimal(value));
        return row;
    }

    private static RankingItem rank(String name, String value) {
        return RankingItem.builder().rank(1).name(name).value(new BigDecimal(value)).build();
    }

    private String platformToken() {
        return jwt.generatePlatformToken(USER_ID, "fixture", PlatformRole.super_admin.name());
    }

    private static void assertNumber(JsonNode node, String expected) {
        assertThat(node.isNumber()).as("expected %s, got %s", expected, node).isTrue();
        assertThat(node.decimalValue()).isEqualByComparingTo(expected);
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
