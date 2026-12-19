package com.cretas.aims.service.smartbi;

import com.cretas.aims.i18n.RequestLocaleContext;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.controller.SmartBIAnalysisController;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.Alert;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.dto.smartbi.MetricResult;
import com.cretas.aims.dto.smartbi.NLQueryResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.dto.smartbi.Recommendation;
import com.cretas.aims.dto.smartbi.chart.AdaptiveChartResponse;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.enums.PlatformRole;
import com.cretas.aims.entity.smartbi.SmartBiAnalysisCache;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgAnalysisResult;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.smartbi.SmartBiAnalysisCacheRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgAnalysisResultRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PlatformRoleBoundary;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.smartbi.chart.AdaptiveChartGenerator;
import com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Signed requests through the real interceptor, controllers, dashboard cache and configured price permission. */
class DashboardPriceProjectionContractTest {
    private static final String FACTORY = "CBI-DASH";
    private static final String BASE = "/api/mobile/" + FACTORY + "/smart-bi";
    /** Every amount the fixtures carry; none may appear anywhere in a restricted body. */
    private static final List<String> AMOUNTS = List.of("7833.47", "174.08", "2727.45", "2612.15", "14321", "3446.21",
            "1627.53", "6205.94", "98765", "55555", "43210", "66.6", "九万八千", "华北", "DEMO工厂");
    private static final String CUSTOM = "/dashboard/executive/custom?startDate=2026-11-01&endDate=2026-11-05";
    private static final String MONTH = "/dashboard/executive?period=month";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final FactoryModuleConfig config = new FactoryModuleConfig();
    private final Map<String, SmartBiAnalysisCache> rows = new HashMap<>();
    private final UserRepository users = mock(UserRepository.class);
    private final FactoryModuleConfigRepository configs = mock(FactoryModuleConfigRepository.class);
    private final SmartBiPgAnalysisResultRepository results = mock(SmartBiPgAnalysisResultRepository.class);
    private final DynamicAnalysisService dynamic = mock(DynamicAnalysisService.class);
    private final AdaptiveChartGenerator adaptive = mock(AdaptiveChartGenerator.class);
    private final AtomicInteger builds = new AtomicInteger();
    private SmartBIServiceImpl service;
    private SmartBIService answers;
    private com.cretas.aims.service.IntentExecutorService unified;
    private SalesAnalysisService sales;
    private JwtUtil jwt;
    private MockMvc mvc;
    private MockMvc analysisMvc;
    /** Role and id of the signed caller. */
    private String caller = "equipment_admin";
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);

    @BeforeEach
    void setUp() {
        when(configs.findByFactoryIdAndConfigVersion(anyString(), eq(1))).thenReturn(List.of(config));
        grant("-", "-");
        var permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", configs);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        var prices = new InsightPriceAccess(users, new PriceVisibility(permissions));

        sales = mock(SalesAnalysisService.class);
        when(sales.getSalesOverview(anyString(), any(), any())).thenAnswer(call -> {
            builds.incrementAndGet();
            return dashboard();
        });
        var region = mock(RegionAnalysisService.class);
        when(region.getRegionRanking(anyString(), any(), any())).thenReturn(List.of(rank("华北", "2727.45")));
        var department = mock(DepartmentAnalysisService.class);
        when(department.getDepartmentRanking(anyString(), any(), any())).thenReturn(List.of(rank("华北部", "14321")));
        when(department.getDepartmentTrendComparison(anyString(), any(), any(), anyString())).thenReturn(
                ChartConfig.builder().chartType("LINE").title("部门趋势").seriesField("department")
                        .xAxisField("period").yAxisField("amount")
                        .data(rowsOf(Map.of("period", "2026-W45", "华北部", 6205.94))).build());
        var finance = mock(FinanceAnalysisService.class);
        when(finance.getFinanceOverview(anyString(), any(), any())).thenReturn(dashboard());
        var inventory = mock(InventoryHealthAnalysisService.class);
        when(inventory.getInventoryHealth(anyString(), any(), any())).thenReturn(dashboard());
        var procurement = mock(ProcurementAnalysisService.class);
        when(procurement.getProcurementOverview(anyString(), any(), any())).thenReturn(dashboard());
        var recommendations = mock(RecommendationService.class);
        when(recommendations.generateInsightSummary(any())).thenReturn(List.of());
        when(recommendations.generateAllAlerts(anyString(), any())).thenReturn(dashboard().getAlerts());
        when(recommendations.generateRecommendations(anyString(), anyString())).thenReturn(dashboard().getRecommendations());
        var data = mock(SmartBiSalesDataRepository.class);
        when(data.countByFactoryIdAndDateRange(anyString(), any(), any())).thenReturn(1L);
        var cache = mock(SmartBiAnalysisCacheRepository.class);
        when(cache.findByFactoryIdAndCacheKey(anyString(), anyString()))
                .thenAnswer(call -> Optional.ofNullable(rows.get(call.<String>getArgument(1))));
        when(cache.findIncludingDeletedByFactoryIdAndCacheKey(anyString(), anyString()))
                .thenAnswer(call -> Optional.ofNullable(rows.get(call.<String>getArgument(1))));
        doAnswer(call -> {
            SmartBiAnalysisCache row = call.getArgument(0);
            rows.put(row.getCacheKey(), row);
            return row;
        }).when(cache).save(any());
        service = new SmartBIServiceImpl(sales, department, region, finance, mock(SmartBIIntentService.class),
                mock(SmartBIPromptService.class), recommendations, cache, mock(SmartBiUsageRecordRepository.class),
                mock(SmartBiBillingConfigRepository.class), mock(SmartBiQueryHistoryRepository.class), data, mapper);
        ReflectionTestUtils.setField(service, "insightPrices", prices);

        var controller = new SmartBIDashboardController(sales, department, region, finance, inventory, procurement,
                recommendations, service, adaptive, dynamic);
        var uploads = mock(SmartBiPgExcelUploadRepository.class);
        when(uploads.findById(9L)).thenReturn(Optional.of(SmartBiPgExcelUpload.builder().id(9L).factoryId(FACTORY).build()));
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        ReflectionTestUtils.setField(controller, "pgUploadRepository", uploads);
        ReflectionTestUtils.setField(controller, "analysisResultRepository", results);
        ReflectionTestUtils.setField(controller, "cacheObjectMapper", mapper);
        answers = mock(SmartBIService.class);
        when(answers.checkQuota(FACTORY)).thenReturn(true);
        var analysis = new SmartBIAnalysisController(sales, department, region, finance,
                mock(SmartBIIntentService.class), inventory, procurement, answers);
        var analysisPrices = org.mockito.Mockito.spy(prices);
        org.mockito.Mockito.doReturn(true).when(analysisPrices).currentPrice(FACTORY);
        ReflectionTestUtils.setField(analysis, "insightPrices", analysisPrices);
        unified = mock(com.cretas.aims.service.IntentExecutorService.class);
        ReflectionTestUtils.setField(analysis, "intentExecutorService", unified);
        ReflectionTestUtils.setField(analysis, "objectMapper", mapper);

        jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "synthetic-dashboard-price-signing-material");
        ReflectionTestUtils.setField(jwt, "expiration", 60_000L);
        var auth = new JwtAuthInterceptor();
        var factories = mock(FactoryRepository.class);
        var factory = new Factory();
        factory.setId(FACTORY);
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factories.findById(FACTORY)).thenReturn(Optional.of(factory));
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", factories);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        var converter = new MappingJackson2HttpMessageConverter(mapper);
        mvc = MockMvcBuilders.standaloneSetup(controller).setMessageConverters(converter).addInterceptors(auth).build();
        analysisMvc = MockMvcBuilders.standaloneSetup(analysis).setMessageConverters(converter).addInterceptors(auth).build();
    }

    @AfterEach
    void stop() {
        service.shutdownExecutor();
    }

    // ------------------------------------------------------------------ entries

    @ParameterizedTest
    @ValueSource(strings = {"/dashboard/executive?period=month", CUSTOM, "/dashboard?period=month"})
    void restrictedDashboardsCarryNoAmountAnywhereAndKeepCounts(String path) throws Exception {
        String body = body(mvc, get(BASE + path));
        assertNoAmounts(body);
        var data = mapper.readTree(body).path("data");
        var sales = data.has("sales") ? data.path("sales") : data;
        assertThat(data.path("amountsHidden").asBoolean()).isTrue();
        assertThat(sales.path("kpiCards").findValuesAsText("key")).containsExactly("bill_count", "store_count");
        assertThat(sales.path("kpiCards").findValuesAsText("value")).containsExactly("45", "3");
        assertThat(sales.path("rankings")).isEmpty();
        assertThat(sales.path("charts").fieldNames()).toIterable().containsExactly("订单走势");
        assertThat(sales.path("aiInsights").findValuesAsText("message")).containsExactly("本期账单数为 45 单。", "本期门店数为 3 家。");
        if (data.has("sales")) {
            assertThat(data.path("finance").path("amountsHidden").asBoolean()).isTrue();
            assertThat(data.path("departmentRanking")).isEmpty();
            assertThat(data.path("regionRanking")).isEmpty();
            assertThat(data.path("alerts").findValuesAsText("metric")).containsExactly("合格率");
        }
    }

    @Test
    void restrictedDashboardInsightsFollowTheRequestLanguageWithoutExposingAmounts() throws Exception {
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            String response = body(mvc, get(BASE + CUSTOM));
            assertNoAmounts(response);
            assertThat(mapper.readTree(response).path("data").path("aiInsights").findValuesAsText("message"))
                    .containsExactly("Bills in this period: 45.", "Outlets in this period: 3.");
        }
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            String response = body(mvc, get(BASE + CUSTOM));
            assertNoAmounts(response);
            assertThat(mapper.readTree(response).path("data").path("aiInsights").findValuesAsText("message"))
                    .containsExactly("Conti nel periodo: 45.", "Punti vendita nel periodo: 3.");
        }
    }

    @Test
    void pricedResponsesAreTheUnprojectedObjectsFieldForField() throws Exception {
        grant("r", "-");
        JsonNode custom = mapper.readTree(body(mvc, get(BASE + CUSTOM))).path("data");
        JsonNode executive = mapper.readTree(body(mvc, get(BASE + "/dashboard/executive?period=month"))).path("data");
        // Custom range is assembled like the period route (department/region rankings + department_trend chart).
        for (String field : List.of("kpiCards", "charts", "rankings", "aiInsights", "suggestions")) {
            assertThat(custom.path(field)).as(field).isEqualTo(executive.path(field));
        }
        assertThat(executive.path("kpiCards")).isEqualTo(custom.path("kpiCards"));
        assertThat(executive.path("rankings").path("region").get(0).path("value").decimalValue()).isEqualByComparingTo("2727.45");
        assertThat(executive.path("charts").path("department_trend").toString()).contains("6205.94");
        JsonNode unified = mapper.readTree(body(mvc, get(BASE + "/dashboard?period=month"))).path("data");
        assertThat(unified.path("finance")).isEqualTo(mapper.readTree(mapper.writeValueAsString(dashboard())));
        assertThat(unified.path("regionRanking").get(0).path("value").decimalValue()).isEqualByComparingTo("2727.45");
        assertThat(unified.path("alerts")).hasSize(2);
        assertThat(unified.path("procurement").path("amountsHidden").asBoolean()).isTrue();
        for (JsonNode node : List.of(custom, executive)) {
            assertThat(node.toString()).doesNotContain("amountsHidden");
        }
    }

    @Test
    void unifiedProcurementRequiresPurchasePermissionWithoutRestrictingSales() throws Exception {
        grant("r", "-");
        JsonNode restricted = mapper.readTree(body(mvc, get(BASE + "/dashboard?period=month"))).path("data");
        assertThat(restricted.path("sales").toString()).contains("7833.47");
        assertThat(restricted.path("procurement").toString()).doesNotContain("7833.47");
        assertThat(restricted.path("procurement").path("amountsHidden").asBoolean()).isTrue();
        caller = "factory_super_admin";
        JsonNode admin = mapper.readTree(body(mvc, get(BASE + "/dashboard?period=month"))).path("data");
        assertThat(admin.path("procurement").toString()).contains("7833.47");
    }

    @Test
    void customRangeCarriesRegionAndDepartmentRankingsLikeThePeriodRoute() throws Exception {
        grant("r", "-");
        JsonNode custom = mapper.readTree(body(mvc, get(BASE + CUSTOM))).path("data");
        JsonNode executive = mapper.readTree(body(mvc, get(BASE + MONTH))).path("data");
        assertThat(custom.path("rankings").path("region")).isNotEmpty();
        assertThat(custom.path("rankings").path("region")).isEqualTo(executive.path("rankings").path("region"));
        assertThat(custom.path("rankings").path("department")).isNotEmpty();
        assertThat(custom.path("charts").has("department_trend")).isTrue();
    }

    @Test
    void financeGrantAloneShowsAmounts() throws Exception {
        grant("-", "r");
        assertThat(body(mvc, get(BASE + CUSTOM))).contains("7833.47");
    }

    @Test
    void grantChangesApplyOnTheNextRequestWithoutRebuildingTheCache() throws Exception {
        var path = "/dashboard/executive?period=month";
        assertNoAmounts(body(mvc, get(BASE + path)));
        assertThat(builds).hasValue(1);
        grant("r", "-");
        assertThat(body(mvc, get(BASE + path))).contains("7833.47");
        assertThat(builds).as("the masked tier's row is not served to the priced tier").hasValue(2);
        assertThat(body(mvc, get(BASE + path))).contains("7833.47");
        grant("-", "-");
        assertNoAmounts(body(mvc, get(BASE + path)));
        assertThat(builds).as("both tiers reuse their own row").hasValue(2);
        // equipment_admin is not in Gold's role list, so its priced builds have a row of their own.
        assertThat(rows.keySet()).containsExactlyInAnyOrder("dashboard:month:gold-masked", "dashboard:month:price-hidden");
        assertThat(rows.get("dashboard:month:gold-masked").getKpiData()).contains("7833.47").doesNotContain("amountsHidden");
    }

    @Test
    void aRowBuiltFromMaskedFactsNeverReachesThePricedTier() throws Exception {
        when(sales.getSalesOverview(anyString(), any(), any())).thenReturn(DashboardResponse.builder()
                .kpiCards(List.of(KPICard.of("total_revenue", "总营收", BigDecimal.ZERO, "元"))).build());
        body(mvc, get(BASE + "/dashboard/executive?period=month"));
        when(sales.getSalesOverview(anyString(), any(), any())).thenReturn(dashboard());
        grant("r", "-");
        assertThat(body(mvc, get(BASE + "/dashboard/executive?period=month"))).contains("7833.47");
    }

    @ParameterizedTest
    @ValueSource(strings = {MONTH, CUSTOM, "/dashboard?period=month"})
    void signedPlatformActorSeesAmountsButStillGetsTheLegacySalesTextProjection(String path) throws Exception {
        String token = jwt.generatePlatformToken(24L, "platform-fixture", PlatformRole.super_admin.name());
        JsonNode data = mapper.readTree(authenticatedBody(mvc, get(BASE + path), token)).path("data");
        JsonNode sales = data.has("sales") ? data.path("sales") : data;
        assertThat(sales.at("/kpiCards/0/rawValue").decimalValue()).isEqualByComparingTo("7833.47");
        assertThat(sales.has("amountsHidden")).isFalse();
        assertThat(sales.path("aiInsights").findValuesAsText("message"))
                .containsExactly("本期账单数为 45 单。", "本期门店数为 3 家。");
        assertThat(sales.path("suggestions")).isEmpty();
        assertThat(sales.path("recommendations")).isEmpty();
        if (data.has("sales")) {
            assertThat(data.at("/finance/kpiCards/0/rawValue").decimalValue()).isEqualByComparingTo("7833.47");
        }
    }

    @Test
    void platformActorWithoutTheExistingFactoryBypassRemainsRestricted() throws Exception {
        String token = jwt.generatePlatformToken(24L, "platform-fixture", PlatformRole.auditor.name());
        String response = authenticatedBody(mvc, get(BASE + MONTH), token);
        assertNoAmounts(response);
        assertThat(mapper.readTree(response).at("/data/amountsHidden").asBoolean()).isTrue();
        assertThat(rows.keySet()).containsExactly("dashboard:month:price-hidden");
    }

    @Test
    void signedFactoryActorWithoutPriceAccessCannotSelectThePricedCache() throws Exception {
        caller = "dispatcher"; // On Gold's legacy amount allow-list, but denied by configured permissions.
        config.setRoleModuleOverride(Map.of("dispatcher", Map.of("analytics", "r", "sales", "-", "finance", "-")));
        readSalesFromGold();
        String response = body(mvc, get(BASE + MONTH));
        assertNoAmounts(response);
        assertThat(mapper.readTree(response).at("/data/amountsHidden").asBoolean()).isTrue();
        assertThat(mapper.readTree(response).at("/data/kpiCards/0/rawValue").asInt()).isEqualTo(45);
        assertThat(rows.keySet()).containsExactly("dashboard:month:price-hidden");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void platformAndFactoryReadersDoNotServeEachOthersCachedRows(boolean platformFirst) throws Exception {
        readSalesFromGold();
        String platformRole = FactoryUserRole.platform_admin.name();
        String platform = jwt.generatePlatformToken(24L, "platform-fixture", platformRole);
        if (!platformFirst) {
            caller = "equipment_admin";
            assertNoAmounts(body(mvc, get(BASE + MONTH)));
        }
        caller = "factory_super_admin";
        for (boolean platformRead : List.of(platformFirst, !platformFirst, platformFirst)) {
            String response = platformRead ? authenticatedBody(mvc, get(BASE + MONTH), platform)
                    : body(mvc, get(BASE + MONTH));
            assertThat(mapper.readTree(response).at("/data/kpiCards/0/rawValue").decimalValue())
                    .isEqualByComparingTo("7833.47");
        }

        caller = "equipment_admin";
        assertNoAmounts(body(mvc, get(BASE + MONTH)));
        assertThat(authenticatedBody(mvc, get(BASE + MONTH), platform)).contains("7833.47");
        assertNoAmounts(body(mvc, get(BASE + MONTH)));

        String otherPlatform = jwt.generatePlatformToken(24L, "platform-fixture", PlatformRole.super_admin.name());
        JsonNode otherPlatformRevenue = mapper.readTree(authenticatedBody(mvc, get(BASE + MONTH), otherPlatform))
                .at("/data/kpiCards/0/rawValue");
        assertThat(otherPlatformRevenue.isNull()).as("Gold's legacy role mask is still applied").isTrue();
        assertThat(authenticatedBody(mvc, get(BASE + MONTH), platform)).contains("7833.47");
        assertThat(builds).hasValue(4);
        assertThat(rows.keySet()).containsExactlyInAnyOrder("dashboard:month", "dashboard:month:price-hidden",
                "dashboard:month:platform:" + platformRole, "dashboard:month:platform:" + PlatformRole.super_admin.name());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void platformAndPricedFactoryBuildSeparateRowsEvenForEqualRevenue(boolean platformFirst) throws Exception {
        readSalesFromGold();
        caller = "factory_super_admin";
        String platform = jwt.generatePlatformToken(24L, "platform-fixture", "platform_admin");
        String factoryKey = "dashboard:month";
        String platformKey = factoryKey + ":platform:platform_admin";
        for (boolean platformRead : List.of(platformFirst, !platformFirst, platformFirst, !platformFirst)) {
            String response = platformRead ? authenticatedBody(mvc, get(BASE + MONTH), platform)
                    : body(mvc, get(BASE + MONTH));
            assertThat(mapper.readTree(response).at("/data/kpiCards/0/rawValue").decimalValue())
                    .isEqualByComparingTo("7833.47");
        }
        assertThat(builds).as("one build and one cache hit per identity").hasValue(2);
        assertThat(rows).containsOnlyKeys(factoryKey, platformKey);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void legacyFactoryPlatformRoleCannotSeedThePlatformCache(boolean platformFirst) throws Exception {
        readSalesFromGold();
        caller = "platform_admin";
        String platform = jwt.generatePlatformToken(24L, "platform-fixture", caller);
        for (boolean platformRead : List.of(platformFirst, !platformFirst, platformFirst, !platformFirst)) {
            if (platformRead) {
                String response = authenticatedBody(mvc, get(BASE + MONTH), platform);
                assertThat(mapper.readTree(response).at("/data/kpiCards/0/rawValue").decimalValue())
                        .isEqualByComparingTo("7833.47");
            } else {
                String response = body(mvc, get(BASE + MONTH));
                assertThat(mapper.readTree(response).at("/data/amountsHidden").asBoolean()).isTrue();
                assertNoAmounts(response);
            }
        }
        assertThat(rows).containsOnlyKeys("dashboard:month:price-hidden", "dashboard:month:platform:platform_admin");
        assertThat(builds).hasValue(2);
    }

    @Test
    void anInternalDashboardBuildWithoutARequestUsesTheRestrictedCache() throws Exception {
        readSalesFromGold();
        assertThat(GoldDashboardBuilder.amountsMaskedForCurrentRole()).isTrue();
        assertThat(service.getExecutiveDashboard(FACTORY, "month").getKpiCards().get(0).getRawValue()).isNull();
        assertThat(rows.keySet()).containsExactly("dashboard:month:price-hidden");
    }

    @Test
    void goldCacheRoleMustComeFromTheAuthenticatedActor() {
        var request = new MockHttpServletRequest();
        request.addHeader("X-User-Role", "factory_super_admin");
        request.addParameter("role", "factory_super_admin");
        request.setAttribute("role", "factory_super_admin");
        var previous = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            assertThat(GoldDashboardBuilder.amountsMaskedForCurrentRole()).isTrue();
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    /** Real builder over a Gold client that blanks amounts by the forwarded role, as Python does. */
    private void readSalesFromGold() throws Exception {
        var gold = mock(com.cretas.aims.client.GoldFinanceClient.class);
        var pythonPriceRoles = pythonGoldAmountRoles();
        when(gold.fetchFinanceSummary(anyString(), any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(call -> {
            var facts = new HashMap<String, Object>(Map.of("bill_count", 45, "store_count", 3));
            boolean shown = pythonGoldShowsAmounts(pythonPriceRoles);
            facts.put("total_revenue", shown ? 7833.47 : null);
            facts.put("avg_bill_value", shown ? 174.08 : null);
            var store = new HashMap<String, Object>(Map.of("store_name", "一店"));
            store.put("revenue", shown ? 2612.15 : null);
            facts.put("top_stores", List.of(store));
            return facts;
        });
        when(gold.fetchDailyTrend(anyString(), any(), any())).thenAnswer(call -> {
            var point = new HashMap<String, Object>(Map.of("date", "2026-11-01"));
            point.put("revenue", pythonGoldShowsAmounts(pythonPriceRoles) ? 1627.53 : null);
            return Map.of("points", List.of(point));
        });
        when(gold.fetchTopProducts(anyString(), any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenAnswer(call -> {
            var item = new HashMap<String, Object>(Map.of("product_name", "酱卤"));
            item.put("revenue", pythonGoldShowsAmounts(pythonPriceRoles) ? 3446.21 : null);
            return Map.of("top_products", List.of(item));
        });
        var builder = new GoldDashboardBuilder(gold);
        when(sales.getSalesOverview(anyString(), any(), any())).thenAnswer(call -> {
            builds.incrementAndGet();
            return builder.buildFromGoldWithCharts(FACTORY, call.getArgument(1), call.getArgument(2));
        });
        builds.set(0); // stubbing above ran the previous answer once
    }

    private static boolean pythonGoldShowsAmounts(Set<String> roles) {
        return AuthenticatedActor.fromCurrentRequest().map(AuthenticatedActor::role).filter(roles::contains).isPresent();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aViewerAndTheOwnerDoNotServeEachOthersRow(boolean viewerFirst) throws Exception {
        readSalesFromGold();
        config.setRoleModuleOverride(Map.of("viewer", Map.of("analytics", "r", "sales", "r", "finance", "r")));
        var path = "/dashboard/executive?period=month";
        for (boolean viewer : viewerFirst ? List.of(true, false, true) : List.of(false, true, false)) {
            caller = viewer ? "viewer" : "factory_super_admin";
            JsonNode data = mapper.readTree(body(mvc, get(BASE + path))).path("data");
            JsonNode revenue = data.path("kpiCards").get(0);
            assertThat(data.has("amountsHidden")).as("both may see amounts").isFalse();
            assertThat(data.path("kpiCards").get(1).path("rawValue").asInt()).isEqualTo(45);
            if (viewer) {
                // Gold gave this role no amounts: unknown, never a zero that reads as a real figure.
                assertThat(revenue.path("rawValue").isNull()).isTrue();
                assertThat(revenue.path("value").isNull()).isTrue();
                assertThat(data.path("rankings").path("top_stores").get(0).path("value").isNull()).isTrue();
                assertThat(data.path("charts").has("sales_trend")).isFalse();
                assertThat(data.path("charts").has("category_distribution")).isFalse();
            } else {
                assertThat(revenue.path("value").asText()).isEqualTo("7833.47");
                assertThat(data.path("rankings").path("top_stores").get(0).path("value").decimalValue()).isEqualByComparingTo("2612.15");
                assertThat(data.path("charts").path("sales_trend").toString()).contains("1627.53");
                assertThat(data.path("charts").path("category_distribution").toString()).contains("3446.21");
            }
        }
        assertThat(builds).as("the third read reuses its own row").hasValue(2);
        assertThat(rows.keySet()).containsExactlyInAnyOrder("dashboard:month", "dashboard:month:gold-masked");
    }

    @Test
    void goldMaskingRolesAreTheFactoryRolesPythonUses() throws Exception {
        var roles = pythonGoldAmountRoles();
        assertThat(roles).hasSize(9);
        var factoryRoles = roles.stream().filter(role -> !PlatformRoleBoundary.isPlatformTier(role)).toList();
        assertThat(factoryRoles).hasSize(8);
        assertThat(ReflectionTestUtils.getField(GoldDashboardBuilder.class, "GOLD_AMOUNT_ROLES"))
                .isEqualTo(Set.copyOf(factoryRoles));
    }

    private static Set<String> pythonGoldAmountRoles() throws Exception {
        String python = java.nio.file.Files.readString(java.nio.file.Path.of("../../python/smartbi_compat/_rbac_strip.py"));
        var block = java.util.regex.Pattern.compile("PRICE_VIEW_ROLES: frozenset\\[str\\] = frozenset\\(\\{(.*?)\\}\\)",
                java.util.regex.Pattern.DOTALL).matcher(python);
        assertThat(block.find()).isTrue();
        var roles = java.util.regex.Pattern.compile("\"([a-z_]+)\"").matcher(block.group(1)).results()
                .map(match -> match.group(1)).toList();
        return Set.copyOf(roles);
    }

    @Test
    void sharedSamplesAgreeWithPython() throws Exception {
        JsonNode cases;
        try (var source = getClass().getResourceAsStream("/dashboard-price-cases.json")) {
            cases = mapper.readTree(source);
        }
        cases.path("operating").forEach(name -> {
            assertThat(DashboardPriceProjection.namesOperating(name.asText())).as(name.asText()).isTrue();
            assertThat(DashboardPriceProjection.namesMoney(name.asText())).as(name.asText()).isFalse();
        });
        cases.path("money").forEach(name -> {
            assertThat(DashboardPriceProjection.namesMoney(name.asText())).as(name.asText()).isTrue();
            assertThat(DashboardPriceProjection.namesOperating(name.asText())).as(name.asText()).isFalse();
        });
        cases.path("neither").forEach(name -> {
            assertThat(DashboardPriceProjection.namesMoney(name.asText())).as(name.asText()).isFalse();
            assertThat(DashboardPriceProjection.namesOperating(name.asText())).as(name.asText()).isFalse();
        });
        cases.path("labels").forEach(label -> assertThat(DashboardPriceProjection.labelText(
                label.path("text").asText(), label.path("key").asText())).as(label.toString())
                .isEqualTo(label.path("shown").asBoolean()));
        assertThat(cases.path("trees")).hasSize(5);
        for (JsonNode tree : cases.path("trees")) {
            Map<?, ?> input = mapper.convertValue(tree.path("input"), Map.class);
            JsonNode view = mapper.readTree(mapper.writeValueAsString(DashboardPriceProjection.restrictTree(input)));
            assertThat(view).as(tree.path("name").asText()).isEqualTo(tree.path("expected"));
            assertThat(mapper.<JsonNode>valueToTree(input)).as("the input is left alone")
                    .isEqualTo(mapper.<JsonNode>valueToTree(mapper.convertValue(tree.path("input"), Map.class)));
        }
    }

    @Test
    void permissionFailureFallsBackToTheRestrictedBody() throws Exception {
        grant("r", "r");
        when(configs.findByFactoryIdAndConfigVersion(anyString(), eq(1))).thenThrow(new IllegalStateException("down"));
        var broken = mock(PermissionServiceImpl.class);
        when(broken.hasConfiguredPermission(any(), anyString(), any())).thenThrow(new IllegalStateException("down"));
        var prices = new InsightPriceAccess(users, new PriceVisibility(broken));
        ReflectionTestUtils.setField(service, "insightPrices", prices);
        var controller = org.springframework.test.util.AopTestUtils.<Object>getTargetObject(
                mvc.getDispatcherServlet().getWebApplicationContext().getBeansOfType(SmartBIDashboardController.class)
                        .values().iterator().next());
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        for (String path : List.of("/dashboard/executive?period=month", CUSTOM, "/dashboard?period=month")) {
            String body = body(mvc, get(BASE + path));
            assertNoAmounts(body);
            assertThat(body).contains("\"amountsHidden\":true").contains("bill_count");
        }
        ReflectionTestUtils.setField(controller, "insightPrices", null);
        assertNoAmounts(body(mvc, get(BASE + CUSTOM)));
    }

    @Test
    void staleRowsWithAmountTextAreProjectedOnRead() throws Exception {
        rows.put("dashboard:month:price-hidden", SmartBiAnalysisCache.builder().factoryId(FACTORY)
                .cacheKey("dashboard:month:price-hidden").kpiData(mapper.writeValueAsString(dashboard()))
                .expiresAt(LocalDateTime.now().plusHours(1)).build());
        assertNoAmounts(body(mvc, get(BASE + "/dashboard/executive?period=month")));
        assertThat(builds).hasValue(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void dynamicAnalysisIsProjectedFromCacheAndFromLiveReads(boolean cached) throws Exception {
        var live = dynamicDashboard();
        var row = SmartBiPgAnalysisResult.builder().uploadId(9L).factoryId(FACTORY).analysisType("dashboard_auto")
                .analysisResult(mapper.convertValue(live, Map.class)).createdAt(LocalDateTime.now()).build();
        var before = mapper.writeValueAsString(row.getAnalysisResult());
        when(results.findByFactoryIdAndUploadIdAndAnalysisType(FACTORY, 9L, "dashboard_auto"))
                .thenReturn(cached ? Optional.of(row) : Optional.empty());
        when(dynamic.analyzeDynamic(FACTORY, 9L, "auto")).thenReturn(live);
        var saved = new ArrayList<SmartBiPgAnalysisResult>();
        doAnswer(call -> {
            saved.add(call.getArgument(0));
            return call.getArgument(0);
        }).when(results).save(any());

        String body = body(mvc, get(BASE + "/analysis/dynamic?uploadId=9"));
        assertNoAmounts(body);
        var data = mapper.readTree(body).path("data");
        assertThat(data.path("amountsHidden").asBoolean()).isTrue();
        assertThat(data.path("kpiCards").findValuesAsText("title")).containsExactly("销售数量");
        assertThat(data.path("charts").findValuesAsText("yAxisLabel")).containsExactly("销售数量");
        assertThat(data.path("insights")).isEmpty();
        assertThat(mapper.writeValueAsString(row.getAnalysisResult())).isEqualTo(before);
        if (!cached) {
            assertThat(saved.get(0).getAnalysisResult().toString()).contains("98765").doesNotContain("amountsHidden");
        }
        grant("r", "-");
        JsonNode priced = mapper.readTree(body(mvc, get(BASE + "/analysis/dynamic?uploadId=9"))).path("data");
        assertThat(priced).isEqualTo(mapper.readTree(mapper.writeValueAsString(dynamicDashboard())));
    }

    @Test
    void dynamicKpisAndGeneratedChartsAreProjected() throws Exception {
        when(dynamic.getKPIsOnly(FACTORY, 9L)).thenReturn(dynamicDashboard().getKpiCards());
        when(adaptive.generateAdaptive(anyString(), any(), any())).thenAnswer(call -> AdaptiveChartResponse.builder().charts(List.of(
                AdaptiveChartResponse.GeneratedChart.builder().id("money").purpose("趋势")
                        .echartsOption(Map.of("yAxis", Map.of("name", "营业额"), "series", List.of(Map.of("name", "营业额", "data", List.of(98765))))).build(),
                AdaptiveChartResponse.GeneratedChart.builder().id("unknown").purpose("趋势")
                        .echartsOption(Map.of("series", List.of(Map.of("data", List.of(98765))))).build(),
                AdaptiveChartResponse.GeneratedChart.builder().id("count").purpose("趋势")
                        .echartsOption(Map.of("yAxis", Map.of("name", "订单数"), "series", List.of(Map.of("name", "订单数", "data", List.of(45))))).build()
        )).build());
        var kpis = get(BASE + "/analysis/dynamic/kpis?uploadId=9");
        var charts = post(BASE + "/generate-adaptive-charts").contentType(MediaType.APPLICATION_JSON).content("{\"uploadId\":9}");
        var single = post(BASE + "/generate-chart?uploadId=9&chartType=bar");
        assertNoAmounts(body(mvc, kpis));
        String generated = body(mvc, charts);
        assertNoAmounts(generated);
        assertThat(mapper.readTree(generated).path("data").path("charts").findValuesAsText("id")).containsExactly("count");
        String one = body(mvc, single);
        assertNoAmounts(one);
        assertThat(one).contains("订单数");
        grant("r", "-");
        assertThat(body(mvc, get(BASE + "/analysis/dynamic/kpis?uploadId=9"))).contains("98765");
        assertThat(body(mvc, post(BASE + "/generate-chart?uploadId=9&chartType=bar"))).contains("98765");
    }

    @Test
    void drillDownAndAnswersAreProjected() throws Exception {
        when(answers.processDrillDown(anyString(), any())).thenAnswer(call -> new HashMap<>(Map.of(
                "data", List.of(rank("华北", "2727.45")), "dimension", "region", "level", 1,
                "summary", dashboard(), "detail", Map.of("orderCount", 45, "discount", 66.6, "total", 43210))));
        when(unified.execute(anyString(), any(), any(), anyString())).thenReturn(
                com.cretas.aims.dto.ai.IntentExecuteResponse.builder().status("SUCCESS")
                        .intentCode("query_sales_overview").formattedText("本期营收约九万八千，账单 45 单。")
                        .resultData(dashboard()).build());
        var drill = post(BASE + "/drill-down").contentType(MediaType.APPLICATION_JSON).content("{\"dimension\":\"region\"}");
        var query = post(BASE + "/query").contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"本月营收\"}");
        String drilled = body(analysisMvc, drill);
        assertNoAmounts(drilled);
        var data = mapper.readTree(drilled).path("data");
        assertThat(data.path("amountsHidden").asBoolean()).isTrue();
        assertThat(data.path("data")).isEmpty();
        assertThat(data.path("dimension").asText()).isEqualTo("region");
        assertThat(data.path("detail").path("orderCount").asInt()).isEqualTo(45);
        assertThat(data.path("summary").path("kpiCards").findValuesAsText("key")).containsExactly("bill_count", "store_count");
        String answered = body(analysisMvc, query);
        assertNoAmounts(answered);
        assertThat(mapper.readTree(answered).path("data").path("responseText").asText()).isEqualTo("当前权限下不显示金额。");
        grant("r", "-");
        assertThat(body(analysisMvc, post(BASE + "/drill-down").contentType(MediaType.APPLICATION_JSON)
                .content("{\"dimension\":\"region\"}"))).contains("2727.45").doesNotContain("amountsHidden");
        assertThat(body(analysisMvc, post(BASE + "/query").contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"本月营收\"}"))).contains("九万八千").contains("3446.21");
    }

    @Test
    void namesThatOnlyLookLikeCountsStayHidden() {
        for (String name : List.of("discount", "discountCount_amount", "bank_account", "订单金额", "客单价", "数量金额", "单均金额",
                "目标完成率", "环比增长", "毛利率", "inventory_value", "TOTAL_SALES", "value", "合计", "AOV", "指标1")) {
            assertThat(DashboardPriceProjection.namesOperating(name)).as(name).isFalse();
        }
        for (String name : List.of("bill_count", "store_count", "ORDER_COUNT", "订单数", "销售数量（kg）", "产量", "合格率", "orderCount")) {
            assertThat(DashboardPriceProjection.namesOperating(name)).as(name).isTrue();
        }
    }

    // ------------------------------------------------------------------ fixtures

    private static RankingItem rank(String name, String value) {
        return RankingItem.builder().rank(1).name(name).value(new BigDecimal(value)).target(new BigDecimal("43210"))
                .completionRate(new BigDecimal("66.6")).alertLevel("RED").build();
    }

    private static List<Map<String, Object>> rowsOf(Map<String, Object> row) {
        return List.of(new HashMap<>(row));
    }

    private static ChartConfig chart(String title, String y, Map<String, Object> row) {
        return ChartConfig.builder().chartType("LINE").title(title).xAxisField("date").yAxisField(y).data(rowsOf(row)).build();
    }

    private static KPICard card(String key, String title, String value, String unit) {
        return KPICard.builder().key(key).title(title).value(value).rawValue(new BigDecimal(value)).unit(unit)
                .change("元".equals(unit) ? new BigDecimal("55555") : BigDecimal.ONE).changeRate(new BigDecimal("12"))
                .compareText("较上期营收 98765 元").targetValue("元".equals(unit) ? new BigDecimal("43210") : null)
                .status("green").build();
    }

    private static DashboardResponse dashboard() {
        var charts = new java.util.LinkedHashMap<String, ChartConfig>();
        charts.put("sales_trend", chart("销售趋势", "amount", Map.of("date", "2026-11-01", "amount", 1627.53)));
        charts.put("unlabelled", chart("走势", "value", Map.of("date", "2026-11-01", "value", 1627.53)));
        charts.put("mixed", chart("订单", "orderCount", Map.of("date", "2026-11-01", "orderCount", 5, "extra", 1627.53)));
        charts.put("订单走势", chart("订单走势", "orderCount", Map.of("date", "2026-11-01", "orderCount", 5)));
        return DashboardResponse.builder()
                .kpiCards(List.of(card("total_revenue", "总营收", "7833.47", "元"), card("bill_count", "账单数", "45", "单"),
                        card("avg_bill_value", "客单价", "174.08", "元"), card("store_count", "门店数", "3", "家"),
                        card("mystery", "指标1", "98765", "")))
                .metricCards(List.of(MetricResult.builder().metricCode("SALES_AMOUNT").metricName("总销售额")
                        .value(new BigDecimal("98765")).formattedValue("98765").changeValue(new BigDecimal("55555")).unit("元").build()))
                .rankings(Map.of("region", List.of(rank("华北", "2727.45")),
                        "top_stores", List.of(rank("DEMO工厂华南", "2612.15"))))
                .charts(charts)
                .chartList(List.of(chart("产品占比", "amount", Map.of("date", "酱卤", "amount", 3446.21))))
                .aiInsights(List.of(AIInsight.builder().message("本期营收九万八千元").build()))
                .alerts(List.of(Alert.builder().id("a").title("营收下滑").message("华北营收 98765 元").metric("销售额")
                                .value(new BigDecimal("98765")).threshold(new BigDecimal("43210"))
                                .createdAt(LocalDateTime.of(2026, 11, 1, 8, 0)).build(),
                        Alert.builder().id("b").title("合格率偏低").message("合格率低于目标").metric("合格率")
                                .value(new BigDecimal("91")).createdAt(LocalDateTime.of(2026, 11, 1, 8, 0)).build()))
                .recommendations(List.of(Recommendation.builder().id("r").title("提升营收").description("可增加 98765 元")
                        .impact("98765").createdAt(LocalDateTime.of(2026, 11, 1, 8, 0)).build()))
                .suggestions(List.of("把客单价提到 98765 元"))
                .lastUpdated(LocalDateTime.of(2026, 11, 5, 8, 0))
                .build();
    }

    private static DynamicAnalysisService.DashboardResponse dynamicDashboard() {
        var response = new DynamicAnalysisService.DashboardResponse();
        response.setUploadId(9L);
        response.setTableType("sales");
        response.setKpiCards(List.of(dynamicCard("营业额", "98765"), dynamicCard("指标1", "55555"), dynamicCard("销售数量", "45")));
        response.setCharts(List.of(dynamicChart("营业额", 98765), dynamicChart("指标1", 55555), dynamicChart("销售数量", 45)));
        response.setInsights(List.of("营业额最高 DEMO工厂 (98765.00)"));
        response.setFieldDefinitions(List.of());
        return response;
    }

    private static Map<String, Object> dynamicCard(String title, String value) {
        return Map.of("title", title, "value", value, "rawValue", Integer.parseInt(value));
    }

    private static Map<String, Object> dynamicChart(String measure, int value) {
        return Map.of("type", "bar", "title", measure + " by 门店", "xAxisLabel", "门店", "yAxisLabel", measure,
                "data", Map.of("labels", List.of("一店"), "datasets", List.of(Map.of("label", measure, "data", List.of(value)))));
    }

    private void grant(String salesLevel, String financeLevel) {
        when(thresholds.getString(FACTORY, ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                .thenReturn("r".equals(salesLevel) ? "equipment_admin" : "");
        config.setRoleModuleOverride(Map.of("equipment_admin",
                Map.of("analytics", "r", "sales", "r", "finance", financeLevel)));
    }

    private void assertNoAmounts(String response) {
        // the envelope clock and build times can spell any digits
        String body = response.replaceAll("\"(?:timestamp|generatedAt|dataVersion|lastUpdated)\":\"[^\"]*\"", "");
        for (String amount : AMOUNTS) {
            assertThat(body).as("restricted body must not carry " + amount).doesNotContain(amount);
        }
    }

    private String body(MockMvc target, MockHttpServletRequestBuilder request) throws Exception {
        var user = new User();
        user.setId(24L);
        user.setFactoryId(FACTORY);
        user.setRoleCode(caller);
        user.setIsActive(true);
        when(users.findById(24L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(24L, FACTORY)).thenReturn(Optional.of(user));
        return authenticatedBody(target, request, jwt.generateToken(24L, FACTORY, "fixture", caller));
    }

    private String authenticatedBody(MockMvc target, MockHttpServletRequestBuilder request, String token) throws Exception {
        var response = target.perform(request
                        .header("Authorization", "Bearer " + token)
                        .header("X-User-Role", FactoryUserRole.platform_admin.name()).header("X-User-Id", "999")
                        .param("role", FactoryUserRole.platform_admin.name()).param("actorType", "PLATFORM_ADMIN"))
                .andExpect(status().isOk()).andReturn().getResponse();
        String text = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(mapper.readTree(text).path("success").asBoolean()).as(text).isTrue();
        return text;
    }
}
