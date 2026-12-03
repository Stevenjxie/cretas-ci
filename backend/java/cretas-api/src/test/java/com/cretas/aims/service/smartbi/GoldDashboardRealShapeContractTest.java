package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest.byCategory;
import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest.sum;
import static com.cretas.aims.service.smartbi.GoldDashboardRegionInsightsContractTest.trendTotal;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LSMDEMO-SALES-TREND-1203: Gold data in the shape LSMDEMO actually has after its backfill (read-only prod SQL
 * 2026-12-03, agg_daily): 3 stores, 90 days 2026-08-08..2026-11-05, 141,002.46 in total, month totals
 * Aug 24d 37,717.36 / Sep 30d 47,000.82 / Oct 31d 48,450.81 / Nov 5d 7,833.47, no profit / cost / target,
 * nothing in the previous period. Both the data range and the one-year range must show the trend, a region ranking
 * equal to the trend total, and more than 3 insights.
 */
public class GoldDashboardRealShapeContractTest {

    public static final String FACTORY = "LSMDEMO";
    public static final LocalDate DATA_START = LocalDate.of(2026, 8, 8);
    public static final LocalDate DATA_END = LocalDate.of(2026, 11, 5);
    public static final LocalDate YEAR_START = LocalDate.of(2025, 12, 3);
    public static final LocalDate YEAR_END = LocalDate.of(2026, 12, 3);
    public static final BigDecimal TOTAL = new BigDecimal("141002.46");

    /** Per-month (first day, day count, total in cents); each month spread evenly, remainder on its last day. */
    private static List<Map<String, Object>> dailyPoints() {
        Object[][] months = {
                {LocalDate.of(2026, 8, 8), 24, 3771736L},
                {LocalDate.of(2026, 9, 1), 30, 4700082L},
                {LocalDate.of(2026, 10, 1), 31, 4845081L},
                {LocalDate.of(2026, 11, 1), 5, 783347L}};
        List<Map<String, Object>> points = new ArrayList<>();
        for (Object[] m : months) {
            LocalDate first = (LocalDate) m[0];
            int n = (Integer) m[1];
            long cents = (Long) m[2];
            long base = cents / n;
            for (int i = 0; i < n; i++) {
                long c = i == n - 1 ? cents - base * (n - 1) : base;
                points.add(Map.of("date", first.plusDays(i).toString(), "revenue", c / 100.0, "bill_count", 9));
            }
        }
        return points;
    }

    public static GoldFinanceClient client(LocalDate start, LocalDate end) throws Exception {
        GoldFinanceClient client = mock(GoldFinanceClient.class);
        when(client.fetchDataRange(FACTORY)).thenReturn(
                GoldDashboardRegionInsightsContractTest.dataRange("2026-08-08", "2026-11-05", 90));
        // Any other range (the previous period) has no Gold revenue.
        when(client.fetchFinanceSummary(anyString(), any(), any(), anyInt()))
                .thenReturn(Map.of("total_revenue", 0.0, "bill_count", 0, "store_count", 0));
        Map<String, Object> summary = new HashMap<>();
        summary.put("total_revenue", 141002.46);
        summary.put("bill_count", 810);
        summary.put("avg_bill_value", 174.08);
        summary.put("store_count", 3);
        summary.put("day_count", 90);
        summary.put("gross_profit", null);
        summary.put("total_cost", null);
        summary.put("top_stores", List.of(
                store("DEMO工厂华北", 49094.10), store("DEMO工厂华南", 47018.70), store("DEMO工厂华东", 44889.66)));
        when(client.fetchFinanceSummary(eq(FACTORY), eq(start), eq(end), anyInt())).thenReturn(summary);
        when(client.fetchDailyTrend(FACTORY, start, end)).thenReturn(Map.of("points", dailyPoints()));
        when(client.fetchTopProducts(eq(FACTORY), eq(start), eq(end), anyInt())).thenReturn(Map.of("top_products", List.of(
                Map.of("product_name", "演示·藤椒掌中宝", "revenue", 62031.78),
                Map.of("product_name", "演示·香辣鸡丁", "revenue", 40108.68),
                Map.of("product_name", "演示·酱卤牛肉", "revenue", 38862.00))));
        return client;
    }

    private static Map<String, Object> store(String name, double revenue) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("store_id", name);
        s.put("store_name", name);
        s.put("revenue", revenue);
        s.put("bill_count", 270);
        return s;
    }

    private static String pct(String part) {
        return new BigDecimal(part).multiply(BigDecimal.valueOf(100)).divide(TOTAL, 1, RoundingMode.HALF_UP).toPlainString();
    }

    private static DashboardResponse build(LocalDate start, LocalDate end) throws Exception {
        DashboardResponse resp = new GoldDashboardBuilder(client(start, end)).buildFromGoldWithCharts(FACTORY, start, end);
        assertNotNull(resp, "Gold has data for this range, the dashboard must not be empty");
        return resp;
    }

    private static void assertTrendAndRanking(DashboardResponse resp) {
        assertNotNull(resp.getCharts().get("sales_trend"), "sales_trend must be present: " + resp.getCharts().keySet());
        List<Map<String, Object>> trend = resp.getCharts().get("sales_trend").getData();
        assertEquals(90, trend.size(), "only the 90 dates that have sales, no padding");
        assertTrue(trend.stream().allMatch(r -> ((BigDecimal) r.get("amount")).signum() > 0), "no fake zero points");
        assertEquals(0, TOTAL.compareTo(trendTotal(resp)), "trend total");
        List<RankingItem> region = resp.getRankings().get("region");
        assertNotNull(region);
        assertEquals(List.of("DEMO工厂华北", "DEMO工厂华南", "DEMO工厂华东"), region.stream().map(RankingItem::getName).toList());
        assertEquals(0, trendTotal(resp).compareTo(sum(region)), "region ranking total must equal the trend total");
    }

    private static void assertCommonInsights(Map<String, String> by) {
        assertTrue(by.get("销售波动").contains("共 90 个有销售的日期"), by.get("销售波动"));
        assertTrue(by.get("月度对比").contains("2026-10 销售额最高（48,450.81 元，31 天有销售）")
                && by.get("月度对比").contains("2026-11 最低（7,833.47 元，5 天有销售）"), by.get("月度对比"));
        assertTrue(by.get("区域集中度").contains("DEMO工厂华北（49,094.10 元），占总销售额 " + pct("49094.10") + "%"),
                by.get("区域集中度"));
        assertTrue(by.get("产品结构").contains("演示·藤椒掌中宝 最高（62,031.78 元），占这 3 个产品合计的 "
                + pct("62031.78") + "%"), by.get("产品结构"));
        assertFalse(by.containsKey("环比变化"), "previous period is empty: no period-over-period insight");
    }

    @Test
    void dataRangeShowsTrendRankingAndMoreThanThreeInsights() throws Exception {
        DashboardResponse resp = build(DATA_START, DATA_END);
        assertTrendAndRanking(resp);
        List<AIInsight> insights = resp.getAiInsights();
        assertEquals(List.of("销售波动", "月度对比", "区域集中度", "产品结构"),
                insights.stream().map(AIInsight::getCategory).toList());
        assertCommonInsights(byCategory(insights));
    }

    @Test
    void oneYearRangeShowsTheDatesWithDataAndSaysTheRestIsEmpty() throws Exception {
        DashboardResponse resp = build(YEAR_START, YEAR_END);
        assertTrendAndRanking(resp);
        List<AIInsight> insights = resp.getAiInsights();
        assertEquals(List.of("销售波动", "月度对比", "数据覆盖", "区域集中度", "产品结构"),
                insights.stream().map(AIInsight::getCategory).toList());
        Map<String, String> by = byCategory(insights);
        assertCommonInsights(by);
        assertTrue(by.get("数据覆盖").contains("所选 366 天中有 90 天有销售（2026-08-08 至 2026-11-05）"), by.get("数据覆盖"));
    }
}
