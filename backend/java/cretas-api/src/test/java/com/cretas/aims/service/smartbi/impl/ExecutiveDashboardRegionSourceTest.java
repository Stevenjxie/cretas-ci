package com.cretas.aims.service.smartbi.impl;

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
import com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsTest;
import com.cretas.aims.service.smartbi.MetricCalculatorService;
import com.cretas.aims.service.smartbi.RecommendationService;
import com.cretas.aims.service.smartbi.RegionAnalysisService;
import com.cretas.aims.service.smartbi.SalesAnalysisService;
import com.cretas.aims.service.smartbi.SmartBIIntentService;
import com.cretas.aims.service.smartbi.SmartBIPromptService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsTest.END;
import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsTest.FACTORY;
import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsTest.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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
class ExecutiveDashboardRegionSourceTest {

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
        SmartBiSalesData row = new SmartBiSalesData();
        row.setFactoryId(FACTORY);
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
        DashboardResponse resp = dashboard(goldPrimarySales(GoldDashboardRegionInsightsTest.fixtureBuilder()))
                .getExecutiveDashboardForRange(FACTORY, START, END);

        List<RankingItem> ranking = resp.getRankings().get("region");
        assertNotNull(ranking, "Gold-primary dashboard must show the Gold region ranking: " + resp.getRankings().keySet());
        BigDecimal trend = GoldDashboardRegionInsightsTest.trendTotal(resp);
        assertEquals(0, trend.compareTo(GoldDashboardRegionInsightsTest.sum(ranking)),
                "ranking " + GoldDashboardRegionInsightsTest.sum(ranking) + " must equal Gold trend " + trend);
        assertFalse(ranking.stream().anyMatch(r -> r.getName().startsWith("华")), "no legacy region may leak in: " + ranking);
        assertTrue(resp.getAiInsights().size() > 3, "insights: " + resp.getAiInsights());
        verify(region, never()).getRegionRanking(anyString(), any(), any());
    }

    @Test
    void goldPrimaryWithEmptyGoldStaysEmptyAndNamesTheEmptySource() throws Exception {
        GoldDashboardBuilder gold = mock(GoldDashboardBuilder.class);
        when(gold.buildFromGoldWithCharts(eq(FACTORY), any(), any())).thenReturn(null);

        DashboardResponse resp = dashboard(goldPrimarySales(gold)).getExecutiveDashboardForRange(FACTORY, START, END);

        assertFalse(resp.getRankings().containsKey("region"), "no legacy/upload ranking under Gold-primary: " + resp.getRankings());
        assertTrue(resp.getCharts().isEmpty() || !resp.getCharts().containsKey("sales_trend"));
        assertTrue(resp.getKpiCards().isEmpty());
        List<String> messages = resp.getAiInsights().stream().map(AIInsight::getMessage).toList();
        assertTrue(messages.stream().anyMatch(m -> m.contains("Gold 日汇总（agg_daily）无本厂 " + START + " 至 " + END)),
                "empty state must name the empty source: " + messages);
        verify(region, never()).getRegionRanking(anyString(), any(), any());
        verify(legacyRows, never()).findKpiSummary(anyString(), any(), any());
        verify(legacyRows, never()).findDailySalesTrend(anyString(), any(), any());
    }

    @Test
    void nonGoldPrimaryKeepsLegacyPlusUploadRanking() {
        SalesAnalysisService sales = mock(SalesAnalysisService.class); // servesGoldPrimary() → false
        when(sales.getSalesOverview(anyString(), any(), any())).thenReturn(DashboardResponse.builder()
                .kpiCards(List.of()).charts(new LinkedHashMap<>()).rankings(new LinkedHashMap<>())
                .aiInsights(List.of()).build());

        DashboardResponse resp = dashboard(sales).getExecutiveDashboardForRange(FACTORY, START, END);

        List<RankingItem> ranking = resp.getRankings().get("region");
        assertEquals(8, ranking.size(), "3 legacy regions + 5 upload regions: " + ranking);
        // 141,002.46 (legacy) + 2,234,676.50 (upload 5351) = 2,375,678.96, the figure the UI showed.
        assertEquals(new BigDecimal("2375678.96"), GoldDashboardRegionInsightsTest.sum(ranking));
        verify(region).getRegionRanking(FACTORY, START, END);
    }
}
