package com.cretas.aims.service.smartbi.impl;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.entity.smartbi.SmartBiSalesData;
import com.cretas.aims.repository.smartbi.SmartBiAnalysisCacheRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.service.smartbi.DepartmentAnalysisService;
import com.cretas.aims.service.smartbi.DynamicUploadRegionSales;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.smartbi.GoldDashboardBuilder;
import com.cretas.aims.service.smartbi.GoldDashboardRealShapeContractTest;
import com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest;
import com.cretas.aims.service.smartbi.MetricCalculatorService;
import com.cretas.aims.service.smartbi.RecommendationService;
import com.cretas.aims.service.smartbi.RegionAnalysisService;
import com.cretas.aims.service.smartbi.SalesAnalysisService;
import com.cretas.aims.service.smartbi.SmartBIIntentService;
import com.cretas.aims.service.smartbi.SmartBIPromptService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import com.cretas.aims.i18n.RequestLocaleContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest.END;
import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest.FACTORY;
import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LSMDEMO-SALES-TREND-1203: on the executive dashboard (executive/custom) a Gold-primary factory's region
 * ranking must come from the same Gold rows as its sales trend; before this change it summed the legacy
 * table and web uploads (2,375,678.96) next to a Gold trend, 17x apart. Factories not on Gold-primary keep
 * the legacy + upload ranking unchanged.
 */
class ExecutiveDashboardRegionSourceContractTest {

    private SmartBiSalesDataRepository legacyRows;
    private DynamicUploadRegionSales uploads;
    private RegionAnalysisService region;

    @BeforeEach
    void setUp() {
        legacyRows = mock(SmartBiSalesDataRepository.class);
        // Shape of LSMDEMO's legacy table: 3 regions, upload 5304, total 141,002.46 (read-only prod reading).
        when(legacyRows.findByFactoryIdAndOrderDateBetween(eq(FACTORY), any(), any())).thenReturn(List.of(
                legacy("华北", "49094.10"), legacy("华南", "47018.70"), legacy("华东", "44889.66")));
        uploads = mock(DynamicUploadRegionSales.class);
        Map<String, BigDecimal> upload = new LinkedHashMap<>();
        upload.put("上海市", new BigDecimal("1798260.60"));
        upload.put("济南市", new BigDecimal("125098.70"));
        upload.put("合肥市", new BigDecimal("109339.20"));
        upload.put("苏州市", new BigDecimal("101763.00"));
        upload.put("杭州市", new BigDecimal("100215.00"));
        when(uploads.sumByRegion(eq(FACTORY), any(), any(), eq(Set.of(5304L)))).thenReturn(upload);
        region = org.mockito.Mockito.spy(new RegionAnalysisServiceImpl(legacyRows, mock(MetricCalculatorService.class), uploads));
    }

    private static SmartBiSalesData legacy(String regionName, String amount) {
        return legacy(FACTORY, regionName, amount);
    }

    private static SmartBiSalesData legacy(String factoryId, String regionName, String amount) {
        SmartBiSalesData row = new SmartBiSalesData();
        row.setFactoryId(factoryId);
        row.setRegion(regionName);
        row.setAmount(new BigDecimal(amount));
        row.setUploadId(5304L);
        row.setOrderDate(LocalDate.of(2026, 9, 1));
        return row;
    }

    private SmartBIServiceImpl dashboard(SalesAnalysisService sales) {
        RecommendationService recommendations = mock(RecommendationService.class);
        when(recommendations.generateInsightSummary(any())).thenReturn(List.of());
        return new SmartBIServiceImpl(sales, mock(DepartmentAnalysisService.class), region,
                mock(FinanceAnalysisService.class), mock(SmartBIIntentService.class), mock(SmartBIPromptService.class),
                recommendations, mock(SmartBiAnalysisCacheRepository.class), mock(SmartBiUsageRecordRepository.class),
                mock(SmartBiBillingConfigRepository.class), mock(SmartBiQueryHistoryRepository.class), legacyRows,
                new ObjectMapper());
    }

    /** Real SalesAnalysisServiceImpl on the Gold-primary flag, backed by the Gold fixture. */
    private SalesAnalysisServiceImpl goldPrimarySales(GoldDashboardBuilder gold) {
        SalesAnalysisServiceImpl sales = new SalesAnalysisServiceImpl(legacyRows, mock(MetricCalculatorService.class), gold);
        ReflectionTestUtils.setField(sales, "goldReadPrimaryEnabled", true);
        return sales;
    }

    @Test
    void goldPrimaryRankingTotalEqualsGoldTrendTotal() throws Exception {
        DashboardResponse resp = dashboard(goldPrimarySales(GoldDashboardRegionInsightsContractTest.fixtureBuilder()))
                .getExecutiveDashboardForRange(FACTORY, START, END);

        List<RankingItem> ranking = resp.getRankings().get("region");
        assertNotNull(ranking, "Gold-primary dashboard must show the Gold region ranking: " + resp.getRankings().keySet());
        BigDecimal trend = GoldDashboardRegionInsightsContractTest.trendTotal(resp);
        assertEquals(0, trend.compareTo(GoldDashboardRegionInsightsContractTest.sum(ranking)),
                "ranking " + GoldDashboardRegionInsightsContractTest.sum(ranking) + " must equal Gold trend " + trend);
        assertFalse(ranking.stream().anyMatch(r -> r.getName().startsWith("华")), "no legacy region may leak in: " + ranking);
        assertTrue(resp.getAiInsights().size() > 3, "insights: " + resp.getAiInsights());
        verify(region, never()).getRegionRanking(anyString(), any(), any());
    }

    @Test
    void lsmdemoShapeOneYearRangeRankingEqualsTrendEquals141002() throws Exception {
        LocalDate from = GoldDashboardRealShapeContractTest.YEAR_START;
        LocalDate to = GoldDashboardRealShapeContractTest.YEAR_END;
        DashboardResponse resp = dashboard(goldPrimarySales(
                new GoldDashboardBuilder(GoldDashboardRealShapeContractTest.client(from, to))))
                .getExecutiveDashboardForRange(FACTORY, from, to);

        BigDecimal trend = GoldDashboardRegionInsightsContractTest.trendTotal(resp);
        assertEquals(new BigDecimal("141002.46"), trend);
        assertEquals(0, trend.compareTo(GoldDashboardRegionInsightsContractTest.sum(resp.getRankings().get("region"))));
        assertTrue(resp.getAiInsights().size() > 3, "insights: " + resp.getAiInsights());
        verify(region, never()).getRegionRanking(anyString(), any(), any());
    }

    /** Has Gold rows (agg_daily 2026-08-08..11-05) but none in the requested range: honest empty, no fallback. */
    @ParameterizedTest
    @CsvSource({
            "zh-CN,销售数据,没有销售数据,调整日期范围",
            "en-US,Sales data,No sales data,Change the date range",
            "it-IT,Dati di vendita,Nessun dato di vendita,Modifica il periodo"
    })
    void goldFactoryWithNoRowsInRangeStaysEmptyAndNamesTheEmptySource(
            String language, String category, String empty, String action) throws Exception {
        LocalDate from = LocalDate.of(2025, 1, 1);
        LocalDate to = LocalDate.of(2025, 3, 31);
        GoldFinanceClient client = mock(GoldFinanceClient.class);
        when(client.fetchDataRange(FACTORY)).thenReturn(GoldDashboardRegionInsightsContractTest.dataRange("2026-08-08", "2026-11-05", 90));
        when(client.fetchFinanceSummary(eq(FACTORY), any(), any(), anyInt()))
                .thenReturn(Map.of("total_revenue", 0.0, "bill_count", 0, "store_count", 0));

        DashboardResponse resp;
        try (var ignored = RequestLocaleContext.bind(language)) {
            resp = dashboard(goldPrimarySales(new GoldDashboardBuilder(client)))
                    .getExecutiveDashboardForRange(FACTORY, from, to);
        }

        assertFalse(resp.getRankings().containsKey("region"), "no legacy/upload ranking under Gold-primary: " + resp.getRankings());
        assertTrue(resp.getCharts().isEmpty() || !resp.getCharts().containsKey("sales_trend"));
        assertTrue(resp.getKpiCards().isEmpty());
        AIInsight insight = resp.getAiInsights().get(0);
        assertEquals(category, insight.getCategory());
        assertTrue(insight.getMessage().contains(empty));
        assertTrue(insight.getMessage().contains(from.toString()) && insight.getMessage().contains(to.toString()));
        assertTrue(insight.getActionSuggestion().contains(action));
        assertEquals(List.of(insight.getActionSuggestion()), resp.getSuggestions());
        String visible = String.join(" ", insight.getCategory(), insight.getMessage(), insight.getActionSuggestion());
        assertFalse(visible.contains("Gold") || visible.contains("agg_daily"), visible);
        if (!language.equals("zh-CN")) assertFalse(visible.matches("(?s).*\\p{IsHan}.*"), visible);
        verify(region, never()).getRegionRanking(anyString(), any(), any());
        verify(legacyRows, never()).findKpiSummary(anyString(), any(), any());
        verify(legacyRows, never()).findDailySalesTrend(anyString(), any(), any());
    }

    /**
     * Global flag on, but the factory has no agg_daily rows (prod: every factory except MOCK_REST / F006 / LSMDEMO,
     * e.g. LIUSHANMEN). Trend, KPI and ranking must be exactly what the legacy path (flag off) gives:
     * legacy sales table + uploads, and no Gold empty-state message.
     */
    @Test
    void factoryWithoutGoldRowsGetsExactlyTheLegacyDashboard() throws Exception {
        String noGold = "LIUSHANMEN";
        when(legacyRows.findKpiSummary(noGold, START, END)).thenReturn(new Object[]{
                new BigDecimal("141002.46"), new BigDecimal("3200"), null, null, null, 810L});
        when(legacyRows.findDailySalesTrend(eq(noGold), any(), any())).thenReturn(List.of(
                new Object[]{LocalDate.of(2026, 9, 1), new BigDecimal("90000.00"), new BigDecimal("2000")},
                new Object[]{LocalDate.of(2026, 10, 1), new BigDecimal("51002.46"), new BigDecimal("1200")}));
        when(legacyRows.findSalesByProductCategory(eq(noGold), any(), any())).thenReturn(List.<Object[]>of(
                new Object[]{"鸡排", new BigDecimal("100000.00")}, new Object[]{"鸡块", new BigDecimal("41002.46")}));
        when(legacyRows.findByFactoryIdAndOrderDateBetween(eq(noGold), any(), any())).thenReturn(List.of(
                legacy(noGold, "华北", "49094.10"), legacy(noGold, "华南", "47018.70"), legacy(noGold, "华东", "44889.66")));
        Map<String, BigDecimal> upload = new LinkedHashMap<>();
        upload.put("上海市", new BigDecimal("1798260.60"));
        upload.put("济南市", new BigDecimal("125098.70"));
        when(uploads.sumByRegion(eq(noGold), any(), any(), eq(Set.of(5304L)))).thenReturn(upload);

        GoldFinanceClient client = mock(GoldFinanceClient.class);
        when(client.fetchDataRange(noGold)).thenReturn(GoldDashboardRegionInsightsContractTest.dataRange(null, null, 0));
        SalesAnalysisServiceImpl onFlag = goldPrimarySales(new GoldDashboardBuilder(client));
        SalesAnalysisServiceImpl offFlag = new SalesAnalysisServiceImpl(legacyRows, mock(MetricCalculatorService.class),
                new GoldDashboardBuilder(mock(GoldFinanceClient.class)));

        DashboardResponse expected = dashboard(offFlag).getExecutiveDashboardForRange(noGold, START, END);
        DashboardResponse resp = dashboard(onFlag).getExecutiveDashboardForRange(noGold, START, END);

        assertFalse(expected.getCharts().isEmpty(), "legacy baseline must have charts: " + expected.getCharts().keySet());
        assertEquals(expected.getKpiCards(), resp.getKpiCards());
        assertEquals(expected.getCharts(), resp.getCharts());
        assertEquals(expected.getRankings(), resp.getRankings());
        List<RankingItem> ranking = resp.getRankings().get("region");
        assertEquals(5, ranking.size(), "3 legacy regions + 2 upload regions: " + ranking);
        assertEquals(new BigDecimal("2064361.76"), GoldDashboardRegionInsightsContractTest.sum(ranking));
        assertFalse(resp.getAiInsights().stream().anyMatch(i -> "销售数据".equals(i.getCategory())
                && String.valueOf(i.getMessage()).contains("没有销售数据")),
                "no Gold empty-state message for a factory that is not on Gold: " + resp.getAiInsights());
        verify(client, never()).fetchFinanceSummary(anyString(), any(), any(), anyInt());
    }

    @Test
    void nonGoldPrimaryKeepsLegacyPlusUploadRanking() {
        SalesAnalysisService sales = mock(SalesAnalysisService.class); // servesGoldPrimary(id) → false
        when(sales.getSalesOverview(anyString(), any(), any())).thenReturn(DashboardResponse.builder()
                .kpiCards(List.of()).charts(new LinkedHashMap<>()).rankings(new LinkedHashMap<>())
                .aiInsights(List.of()).build());

        DashboardResponse resp = dashboard(sales).getExecutiveDashboardForRange(FACTORY, START, END);

        List<RankingItem> ranking = resp.getRankings().get("region");
        assertEquals(8, ranking.size(), "3 legacy regions + 5 upload regions: " + ranking);
        // 141,002.46 (legacy) + 2,234,676.50 (upload 5351) = 2,375,678.96, the figure the UI showed.
        assertEquals(new BigDecimal("2375678.96"), GoldDashboardRegionInsightsContractTest.sum(ranking));
        verify(region).getRegionRanking(FACTORY, START, END);
    }
}
