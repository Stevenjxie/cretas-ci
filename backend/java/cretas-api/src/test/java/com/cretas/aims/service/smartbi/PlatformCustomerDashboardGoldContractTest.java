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
import com.cretas.aims.i18n.RequestLocaleContext;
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
        String lang = RequestLocaleContext.currentLanguage();
        String maskedKey = "dashboard:year:price-hidden:gold-primary:" + lang;
        String platformKey = "dashboard:year:platform:super_admin:gold-amounts:gold-primary:" + lang;
        assertThat(cacheRows).containsOnlyKeys(maskedKey);
        assertAmounts(readDashboard(PERIOD_EXECUTIVE, token), true);
        assertThat(cacheRows).containsOnlyKeys(platformKey, maskedKey);
        assertThat(platformKey).isNotEqualTo(maskedKey);
        var cached = cacheRows.get(platformKey);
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
    void dashboardCacheKeysAreSeparatedPerLanguageWithoutChangingThePriceSegment() throws Exception {
        var unpricedFactory = factoryToken("dispatcher", false);
        try (var ignored = RequestLocaleContext.bind("zh-CN")) {
            assertAmounts(readDashboard(PERIOD_EXECUTIVE, unpricedFactory), false);
        }
        var zhKeys = new java.util.TreeSet<>(cacheRows.keySet());
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            assertAmounts(readDashboard(PERIOD_EXECUTIVE, unpricedFactory), false);
        }
        assertThat(zhKeys).containsExactly("dashboard:year:price-hidden:gold-primary:zh-CN");
        // Same data, other language: a separate row, so Italian never reads Chinese insight text from cache.
        assertThat(cacheRows).containsOnlyKeys(
                "dashboard:year:price-hidden:gold-primary:zh-CN",
                "dashboard:year:price-hidden:gold-primary:it-IT");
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
                // Production row shape: department names are the keys. Both names carry a money word, so the
                // response mask nulls them by name unless the chart was approved.
                () -> assertNumber(sales.at("/charts/department_trend/data/0/华北营收部"), "6411.01"),
                () -> assertNumber(sales.at("/charts/department_trend/data/0/成本核算部"), "4333.29"),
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
                () -> assertNumber(data.at("/charts/department_trend/data/0/华北营收部"), "6411.01"),
                () -> assertNumber(data.at("/charts/department_trend/data/0/成本核算部"), "4333.29"),
                () -> assertNumber(data.at("/rankings/department/0/value"), "14321.07"),
                () -> assertThat(data.path("procurement").isMissingNode() || data.path("procurement").isNull())
                        .as("no procurement summary for a platform reader: %s", data.path("procurement")).isTrue(),
                () -> assertThat(data.toString()).doesNotContain("975311.53"));
    }

    @Test
    void platformNeverGetsPurchaseAmounts() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, platformToken());
        // The response was built and approved: without these readings the absences below prove nothing.
        assertNumber(data.at("/sales/charts/department_trend/data/0/华北营收部"), "6411.01");
        assertNumber(data.at("/finance/charts/成本结构分析/data/0/value"), "4101.11");
        assertNumber(data.at("/finance/charts/金额走势壬/data/0/amount"), "5521.37");

        JsonNode purchases = data.path("procurement");
        JsonNode financeCharts = data.at("/finance/charts");
        JsonNode costRow = data.at("/finance/charts/成本结构分析/data/1");
        JsonNode profit = data.at("/finance/charts/利润趋势分析");
        assertAll(
                // Typed KPI / ranking amounts are not reached by the response mask; the section is projected.
                () -> assertThat(purchases.path("amountsHidden").asBoolean()).as("procurement.amountsHidden").isTrue(),
                () -> assertThat(purchases.path("kpiCards")).as("procurement.kpiCards").isEmpty(),
                () -> assertThat(purchases.path("rankings")).as("procurement.rankings").isEmpty(),
                () -> assertThat(purchases.path("charts").has("采购趋势")).as("procurement chart").isFalse(),
                // A purchase chart inside an approved section is removed, whichever single place names purchase.
                () -> assertThat(financeCharts.has("金额趋势甲")).as("purchase in the title only").isFalse(),
                () -> assertThat(financeCharts.has("走势乙")).as("purchase in the y axis only").isFalse(),
                () -> assertThat(financeCharts.has("走势丙")).as("supplier in the series field only").isFalse(),
                () -> assertThat(financeCharts.has("采购走势")).as("purchase in the chart key only").isFalse(),
                () -> assertThat(financeCharts.has("走势戊")).as("supplier in the x axis only").isFalse(),
                () -> assertThat(financeCharts.has("走势己")).as("purchase in the options subtitle only").isFalse(),
                () -> assertThat(financeCharts.has("走势庚")).as("traditional characters with spaces").isFalse(),
                () -> assertThat(financeCharts.has("走势辛")).as("Italian wording").isFalse(),
                () -> assertThat(data.at("/finance/chartList").findValuesAsText("title"))
                        .as("chartList").containsExactly("应收账款账龄分布"),
                () -> assertNumber(data.at("/finance/chartList/0/data/0/amount"), "6612.48"),
                // Inside a chart that stays: the purchase row, the purchase key, the supplier key and the
                // purchase series nested in the options are null in the platform copy.
                () -> assertThat(costRow.path("name").asText()).isEqualTo("原料采购"),
                () -> assertMaskedAmount(costRow.path("value"), "finance.成本结构分析[原料采购].value"),
                () -> assertNumber(profit.at("/data/0/利润"), "512.34"),
                () -> assertMaskedAmount(profit.at("/data/0/采购单价"), "finance.利润趋势分析[0].采购单价"),
                () -> assertMaskedAmount(profit.at("/data/0/供应商甲"), "finance.利润趋势分析[0].供应商甲"),
                () -> assertThat(profit.at("/options/series/0/name").asText()).isEqualTo("采购额"),
                () -> assertMaskedAmount(profit.at("/options/series/0/data/0/value"), "finance.利润趋势分析 options 采购额 series"),
                () -> assertNumber(profit.at("/options/average/value"), "498.76"),
                () -> assertThat(data.toString()).doesNotContain("975311.53", "742533.81", "742544.82",
                        "633644.77", "633655.78", "861422.61", "861433.62", "861444.63", "861455.64", "861466.65",
                        "861477.66", "861488.67", "861499.68", "861511.69"));
    }

    @Test
    void platformInventoryRankingsCarryTheAmountWithoutTheQuantity() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, platformToken());
        JsonNode batch = data.at("/inventory/rankings/expiring/0");
        JsonNode quantity = batch.path("completionRate");
        assertAll(
                () -> assertThat(batch.path("name").asText()).isEqualTo("B-001"),
                () -> assertNumber(batch.path("value"), "1500.25"),
                () -> assertNumber(batch.path("target"), "5"),
                // Amount and quantity of one batch together give its purchase unit price.
                () -> assertThat(quantity.isMissingNode() || quantity.isNull())
                        .as("inventory.rankings.expiring[0].completionRate, got %s", quantity).isTrue(),
                () -> assertThat(data.path("inventory").toString()).doesNotContain("30.01"));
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
                        "4101.11", "512.34", "498.76", "903.25", "1500.25", "975311.53", "861422.61", "742533.81", "633644.77"));
    }

    @Test
    void factoryReaderWithPriceGrantKeepsEveryChartAmount() throws Exception {
        stubEveryDashboardSection();
        JsonNode data = readDashboardData(YEAR, factoryToken("factory_super_admin", true));
        JsonNode sales = data.path("sales");
        assertAll(
                () -> assertAmounts(sales, true),
                () -> assertNumber(sales.at("/charts/department_trend/data/0/华北营收部"), "6411.01"),
                () -> assertNumber(sales.at("/charts/department_trend/data/0/成本核算部"), "4333.29"),
                () -> assertNumber(sales.at("/rankings/department/0/value"), "14321.07"),
                () -> assertNumber(data.at("/regionRanking/0/value"), "2727.45"),
                () -> assertNumber(data.at("/finance/charts/成本结构分析/data/0/value"), "4101.11"),
                // Not a platform projection: the factory reader keeps the chart and its rows as built.
                () -> assertThat(data.at("/finance/charts").has("金额趋势甲")).isTrue(),
                () -> assertNumber(data.at("/inventory/charts/库龄分布/data/0/value"), "903.25"),
                () -> assertNumber(data.at("/inventory/rankings/expiring/0/value"), "1500.25"),
                () -> assertNumber(data.at("/inventory/rankings/expiring/0/completionRate"), "30.01"),
                () -> assertNumber(data.at("/finance/charts/利润趋势分析/data/0/供应商甲"), "633655.78"));
    }

    /** Every section of the unified dashboard, in the row shapes the services produce. */
    private void stubEveryDashboardSection() {
        Map<String, Object> trend = new LinkedHashMap<>();
        trend.put("period", "2026-W32");
        trend.put("华北营收部", new BigDecimal("6411.01"));
        trend.put("成本核算部", new BigDecimal("4333.29"));
        when(departments.getDepartmentTrendComparison(eq(FACTORY), any(), any(), eq("WEEK")))
                .thenReturn(ChartConfig.builder().chartType("LINE").title("部门销售趋势对比").xAxisField("period")
                        .yAxisField("amount").seriesField("department").data(List.of(trend)).build());
        when(departments.getDepartmentRanking(eq(FACTORY), any(), any()))
                .thenReturn(List.of(rank("华北部", "14321.07")));
        when(region.getRegionRanking(eq(FACTORY), any(), any())).thenReturn(List.of(rank("华北", "2727.45")));

        Map<String, ChartConfig> financeCharts = new LinkedHashMap<>();
        financeCharts.put("成本结构分析", ChartConfig.builder().chartType("PIE").title("成本结构分析")
                .xAxisField("name").yAxisField("value")
                .data(List.of(row("name", "原材料", "value", "4101.11"), row("name", "原料采购", "value", "742533.81")))
                .build());
        // One ordinary chart carrying a purchase key, a supplier key and a purchase series nested in its options.
        Map<String, Object> profit = row("month", "2026-08", "利润", "512.34");
        profit.put("采购单价", new BigDecimal("633644.77"));
        profit.put("供应商甲", new BigDecimal("633655.78"));
        Map<String, Object> average = new LinkedHashMap<>();
        average.put("value", new BigDecimal("498.76"));
        Map<String, Object> purchaseSeries = new LinkedHashMap<>();
        purchaseSeries.put("name", "采购额");
        purchaseSeries.put("data", List.of(row("month", "2026-08", "value", "742544.82")));
        Map<String, Object> options = new LinkedHashMap<>();
        options.put("average", average);
        options.put("series", List.of(purchaseSeries));
        financeCharts.put("利润趋势分析", ChartConfig.builder().chartType("LINE").title("利润趋势分析")
                .xAxisField("month").yAxisField("利润").data(List.of(profit)).options(options).build());
        // Purchase charts, each naming purchase in exactly one place.
        financeCharts.put("金额趋势甲", line("采购金额趋势", "date", "amount", null, null, "amount", "861422.61"));
        financeCharts.put("走势乙", line("金额走势乙", "date", "采购额", null, null, "采购额", "861433.62"));
        financeCharts.put("走势丙", line("金额走势丙", "date", "amount", "供应商", null, "甲", "861444.63"));
        financeCharts.put("采购走势", line("金额走势丁", "date", "amount", null, null, "amount", "861455.64"));
        financeCharts.put("走势戊", line("金额走势戊", "supplier", "amount", null, null, "amount", "861466.65"));
        Map<String, Object> subtitle = new LinkedHashMap<>();
        subtitle.put("subtext", "来料成本说明");
        Map<String, Object> described = new LinkedHashMap<>();
        described.put("title", subtitle);
        financeCharts.put("走势己", line("金额走势己", "date", "amount", null, described, "amount", "861477.66"));
        financeCharts.put("走势庚", line("採 購 額", "date", "amount", null, null, "amount", "861488.67"));
        financeCharts.put("走势辛", line("Costi di approvvigionamento", "date", "amount", null, null, "amount", "861499.68"));
        // And one that names no purchase at all: it must stay, with its amount.
        financeCharts.put("金额走势壬", line("金额走势壬", "date", "amount", null, null, "amount", "5521.37"));
        when(finance.getFinanceOverview(eq(FACTORY), any(), any())).thenReturn(DashboardResponse.builder()
                .charts(financeCharts)
                .chartList(List.of(
                        line("进料金额", "date", "amount", null, null, "amount", "861511.69"),
                        line("应收账款账龄分布", "date", "amount", null, null, "amount", "6612.48")))
                .build());

        Map<String, ChartConfig> inventoryCharts = new LinkedHashMap<>();
        inventoryCharts.put("库龄分布", ChartConfig.builder().chartType("BAR").title("库龄分布")
                .xAxisField("category").yAxisField("value")
                .data(List.of(row("category", "0-30天", "value", "903.25"))).build());
        // Batch ranking as InventoryHealthAnalysisServiceImpl builds it: value = quantity x unit price,
        // completionRate = quantity, target = days. 1500.25 / 30.01 would be the purchase unit price.
        Map<String, List<RankingItem>> batches = new LinkedHashMap<>();
        batches.put("expiring", List.of(RankingItem.builder().rank(1).name("B-001").value(new BigDecimal("1500.25"))
                .target(new BigDecimal("5")).completionRate(new BigDecimal("30.01")).alertLevel("RED").build()));
        when(inventory.getInventoryHealth(eq(FACTORY), any(), any()))
                .thenReturn(DashboardResponse.builder().charts(inventoryCharts).rankings(batches).build());

        Map<String, ChartConfig> purchaseCharts = new LinkedHashMap<>();
        purchaseCharts.put("采购趋势", line("采购趋势", "date", "amount", null, null, "amount", "975311.53"));
        Map<String, List<RankingItem>> suppliers = new LinkedHashMap<>();
        suppliers.put("supplier", List.of(rank("供应商甲", "975311.53")));
        when(procurement.getProcurementOverview(eq(FACTORY), any(), any())).thenReturn(DashboardResponse.builder()
                .kpiCards(List.of(KPICard.of("procurement_total", "采购总额", new BigDecimal("975311.53"), "元")))
                .rankings(suppliers).charts(purchaseCharts).build());
    }

    /** A one-row line chart; the x cell is a plain label, the number sits under {@code valueKey}. */
    private static ChartConfig line(String title, String xField, String yField, String seriesField,
                                    Map<String, Object> options, String valueKey, String value) {
        return ChartConfig.builder().chartType("LINE").title(title).xAxisField(xField).yAxisField(yField)
                .seriesField(seriesField).options(options).data(List.of(row(xField, "2026-08-08", valueKey, value))).build();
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
