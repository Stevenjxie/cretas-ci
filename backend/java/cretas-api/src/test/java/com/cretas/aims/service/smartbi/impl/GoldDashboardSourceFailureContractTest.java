package com.cretas.aims.service.smartbi.impl;

import com.cretas.aims.client.AgentInsightsClient;
import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.controller.SmartBIAnalysisController;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.dto.smartbi.DateRange;
import com.cretas.aims.dto.smartbi.IntentResult;
import com.cretas.aims.entity.smartbi.enums.RecordType;
import com.cretas.aims.entity.smartbi.enums.SmartBIIntent;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.smartbi.SmartBiAnalysisCacheRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiFinanceDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.smartbi.DepartmentAnalysisService;
import com.cretas.aims.service.smartbi.DynamicAnalysisService;
import com.cretas.aims.service.smartbi.GoldDashboardBuilder;
import com.cretas.aims.service.smartbi.InventoryHealthAnalysisService;
import com.cretas.aims.service.smartbi.MetricCalculatorService;
import com.cretas.aims.service.smartbi.RecommendationService;
import com.cretas.aims.service.smartbi.RegionAnalysisService;
import com.cretas.aims.service.smartbi.SmartBIIntentService;
import com.cretas.aims.service.smartbi.SmartBIPromptService;
import com.cretas.aims.service.smartbi.SmartBIService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GoldDashboardSourceFailureContractTest {
    private static final String DEMO = "LSMDEMO";
    private static final String LEGACY_FACTORY = "LIUSHANMEN";
    private static final LocalDate START = LocalDate.of(2026, 9, 1);
    private static final LocalDate END = LocalDate.of(2026, 9, 30);
    private static final String API = "/api/mobile/{factoryId}/smart-bi/dashboard";
    private static final String CHECK_ERROR = "数据源检查失败，请稍后重试";
    private static final String QUERY_ERROR = "数据查询失败，请稍后重试";

    private final GoldFinanceClient client = mock(GoldFinanceClient.class);
    private final SmartBiSalesDataRepository legacySales = mock(SmartBiSalesDataRepository.class);
    private final SmartBiFinanceDataRepository legacyFinance = mock(SmartBiFinanceDataRepository.class);
    private final RegionAnalysisService legacyRegion = mock(RegionAnalysisService.class);
    private final DepartmentAnalysisService departments = mock(DepartmentAnalysisService.class);
    private final RecommendationService recommendations = mock(RecommendationService.class);
    private final MetricCalculatorService metrics = mock(MetricCalculatorService.class);
    private final GoldDashboardBuilder gold = new GoldDashboardBuilder(client);
    private final FinanceAnalysisServiceImpl finance =
            new FinanceAnalysisServiceImpl(legacyFinance, legacySales, metrics, client, gold);
    private final SalesAnalysisServiceImpl sales = new SalesAnalysisServiceImpl(legacySales, metrics, gold);
    private final SmartBIServiceImpl dashboard = new SmartBIServiceImpl(sales, departments, legacyRegion, finance,
            mock(SmartBIIntentService.class), mock(SmartBIPromptService.class), recommendations,
            mock(SmartBiAnalysisCacheRepository.class), mock(SmartBiUsageRecordRepository.class),
            mock(SmartBiBillingConfigRepository.class), mock(SmartBiQueryHistoryRepository.class),
            legacySales, new ObjectMapper());

    GoldDashboardSourceFailureContractTest() {
        ReflectionTestUtils.setField(finance, "goldReadPrimaryEnabled", true);
        ReflectionTestUtils.setField(sales, "goldReadPrimaryEnabled", true);
    }

    @AfterEach
    void close() {
        dashboard.shutdownExecutor();
    }

    @Test
    void financeOverviewUsesEachFactorysSourceWithGoldEnabled() throws Exception {
        stubGoldPresence();
        when(client.fetchDataRange(LEGACY_FACTORY)).thenReturn(Map.of("day_count", 0));
        when(client.fetchFinanceSummary(eq(DEMO), eq(START), eq(END), anyInt())).thenReturn(goldSummary());
        when(client.fetchFinanceSummary(eq(LEGACY_FACTORY), eq(START), eq(END), anyInt())).thenReturn(goldSummary());

        assertFalse(finance.getFinanceOverview(DEMO, START, END).getKpiCards().isEmpty());
        verifyNoInteractions(legacyFinance, legacySales);
        assertFalse(finance.getFinanceOverview(LEGACY_FACTORY, START, END).getCharts().isEmpty());
        verify(legacyFinance, atLeastOnce()).findByFactoryIdAndRecordTypeAndRecordDateBetween(
                LEGACY_FACTORY, RecordType.REVENUE, START, END);
        verify(client).fetchDataRange(DEMO);
        verify(client).fetchDataRange(LEGACY_FACTORY);
        verify(client, never()).fetchFinanceSummary(eq(LEGACY_FACTORY), any(), any(), anyInt());
    }

    @Test
    void failedAvailabilityCheckReturnsErrorWithoutLegacyReadsAndCanBeRetried() throws Exception {
        when(client.fetchDataRange(DEMO)).thenThrow(new SocketTimeoutException("upstream details"))
                .thenReturn(Map.of("day_count", 0));

        expectUnavailable(mvc(dashboard).perform(get(API + "/executive", DEMO)), CHECK_ERROR);
        verifyNoInteractions(legacySales, legacyRegion, legacyFinance);
        verify(client, never()).fetchFinanceSummary(eq(DEMO), any(), any(), anyInt());
        assertFalse(sales.servesGoldPrimary(DEMO));
    }

    @Test
    void malformedAvailabilityResponseReturnsErrorWithoutLegacyReads() throws Exception {
        when(client.fetchDataRange(DEMO)).thenReturn(Map.of());

        expectUnavailable(customDashboard(mvc(dashboard)), CHECK_ERROR);
        verifyNoInteractions(legacySales, legacyRegion, legacyFinance);
    }

    @Test
    void financeAvailabilityFailureSurfacesThroughUnifiedDashboard() throws Exception {
        when(client.fetchDataRange(DEMO)).thenThrow(new IOException("upstream details"));

        expectUnavailable(mvc(mock(SmartBIService.class)).perform(get(API, DEMO)), CHECK_ERROR);
        verifyNoInteractions(legacySales, legacyFinance);
    }

    @Test
    void financeQueryFailureSurfacesThroughUnifiedDashboardWithoutLegacyReads() throws Exception {
        stubGoldPresence();
        when(client.fetchFinanceSummary(eq(DEMO), any(), any(), anyInt()))
                .thenThrow(new IOException("finance details"));

        expectUnavailable(mvc(mock(SmartBIService.class)).perform(get(API, DEMO)), QUERY_ERROR);
        verify(client).fetchDataRange(DEMO);
        verify(client).fetchFinanceSummary(eq(DEMO), any(), any(), anyInt());
        verifyNoInteractions(legacySales, legacyFinance);
    }

    @Test
    void goldFailureInNaturalLanguageQueryReturnsUnavailableWithoutCompletionText() throws Exception {
        stubGoldPresence();
        when(client.fetchFinanceSummary(eq(DEMO), eq(START), eq(END), anyInt()))
                .thenThrow(new IOException("sales summary details"));
        var intent = mock(SmartBIIntentService.class);
        String query = "Show the sales overview for September 2026";
        when(intent.recognizeIntent(query, null)).thenReturn(IntentResult.builder()
                .intent(SmartBIIntent.QUERY_SALES_OVERVIEW).build());
        when(intent.parseTimeRange(query)).thenReturn(DateRange.builder().startDate(START).endDate(END).build());
        var controller = new SmartBIAnalysisController(sales, departments, legacyRegion, finance, intent,
                null, null, null);
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        var result = mvc.perform(post("/api/mobile/{factoryId}/smart-bi/query", DEMO)
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper().writeValueAsString(Map.of("query", query))));
        verify(client).fetchFinanceSummary(eq(DEMO), eq(START), eq(END), anyInt());
        verifyNoInteractions(legacySales, legacyFinance);
        expectUnavailable(result, QUERY_ERROR);
        String body = result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains("查询完成"));
        assertFalse(body.contains("Query complete"));
    }

    @Test
    void trendQueryFailureReturnsSharedErrorWithoutLegacyReads() throws Exception {
        stubGoldPresence();
        when(client.fetchFinanceSummary(eq(DEMO), eq(START), eq(END), anyInt())).thenReturn(goldSummary());
        when(client.fetchDailyTrend(DEMO, START, END)).thenThrow(new IOException("trend details"));

        expectUnavailable(customDashboard(mvc(dashboard)), QUERY_ERROR);
        verify(client).fetchDailyTrend(DEMO, START, END);
        verifyNoInteractions(legacySales, legacyRegion);
    }

    @Test
    void rankingQueryFailureReturnsSharedErrorWithoutLegacyReads() throws Exception {
        String factory = "F_RANK_CONTRACT";
        when(client.fetchDataRange(factory)).thenReturn(Map.of("min_date", START.toString(), "day_count", 30));
        when(client.fetchFinanceSummary(factory, START, END, 10)).thenReturn(goldSummary());
        when(client.fetchFinanceSummary(factory, START, END, 100)).thenThrow(new IOException("ranking details"));

        expectUnavailable(mvc(dashboard).perform(get(API + "/executive/custom", factory)
                .param("startDate", START.toString()).param("endDate", END.toString())), QUERY_ERROR);
        verify(client).fetchFinanceSummary(factory, START, END, 100);
        verify(client, never()).fetchFinanceSummary(factory, START, END, 10);
        verify(client, never()).fetchDailyTrend(factory, START, END);
        verifyNoInteractions(legacySales, legacyRegion);
    }

    @Test
    void authenticatedPlatformRequestsRejectBlankFactoryBeforeGoldOrPython() throws Exception {
        String token = "synthetic-gold-platform-token";
        var jwt = mock(JwtUtil.class);
        when(jwt.validateToken(token)).thenReturn(true);
        when(jwt.getUserIdFromToken(token)).thenReturn(12L);
        when(jwt.getRoleFromToken(token)).thenReturn("super_admin");
        when(jwt.isExplicitPlatformToken(token)).thenReturn(true);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        var dynamics = mock(DynamicAnalysisService.class);
        var python = mock(AgentInsightsClient.class);
        var controller = new SmartBIDashboardController(sales, departments, legacyRegion, finance,
                mock(InventoryHealthAnalysisService.class), null, recommendations, dashboard, null, dynamics);
        ReflectionTestUtils.setField(controller, "agentInsightsClient", python);
        var http = MockMvcBuilders.standaloneSetup(controller).addInterceptors(auth)
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        when(client.fetchDataRange(" ")).thenThrow(new IOException("invalid selection reached Gold"));
        http.perform(get(URI.create("/api/mobile/%20/smart-bi/dashboard/executive"))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isBadRequest());
        verify(jwt).isExplicitPlatformToken(token);
        String dates = "?startDate=" + START + "&endDate=" + END;
        for (String path : java.util.List.of(
                "/dashboard",
                "/dashboard/executive/custom" + dates,
                "/dashboard/executive/insights",
                "/dashboard/executive/insights/custom" + dates,
                "/dashboard/executive/insights/custom/stream" + dates,
                "/analysis/dynamic?uploadId=77",
                "/analysis/dynamic/kpis?uploadId=77")) {
            http.perform(get(URI.create("/api/mobile/%20/smart-bi" + path))
                            .header("Authorization", "Bearer " + token)
                            .accept(path.contains("/stream") ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("工厂参数不能为空"));
        }
        verifyNoInteractions(client, legacySales, legacyRegion, legacyFinance, dynamics, python);

        String factory = "F_GOLD_BLANK_CONTROL";
        when(client.fetchDataRange(factory)).thenReturn(Map.of("day_count", 0));
        http.perform(get(API + "/executive", factory).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        verify(client).fetchDataRange(factory);
        verify(legacySales).findKpiSummary(eq(factory), any(), any());

        when(dynamics.getKPIsOnly(factory, 77L)).thenReturn(java.util.List.of());
        http.perform(get("/api/mobile/{factoryId}/smart-bi/analysis/dynamic/kpis", factory)
                        .header("Authorization", "Bearer " + token).param("uploadId", "77"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        verify(dynamics).getKPIsOnly(factory, 77L);
    }

    private void stubGoldPresence() throws IOException {
        when(client.fetchDataRange(DEMO)).thenReturn(Map.of("min_date", START.toString(), "day_count", 30));
    }

    private Map<String, Object> goldSummary() {
        return Map.of("total_revenue", 120, "bill_count", 2, "store_count", 1,
                "top_stores", java.util.List.of(Map.of("store_name", "Gold store", "revenue", 120)));
    }

    private MockMvc mvc(SmartBIService service) {
        var controller = new SmartBIDashboardController(sales, departments, legacyRegion, finance,
                mock(InventoryHealthAnalysisService.class), null, recommendations, service, null, null);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private ResultActions customDashboard(MockMvc mvc) throws Exception {
        return mvc.perform(get(API + "/executive/custom", DEMO)
                .param("startDate", START.toString()).param("endDate", END.toString()));
    }

    private void expectUnavailable(ResultActions result, String message) throws Exception {
        result.andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(message));
    }
}
