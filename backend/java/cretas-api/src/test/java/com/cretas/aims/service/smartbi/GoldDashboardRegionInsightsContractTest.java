package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * LSMDEMO-SALES-TREND-1203: Gold-sourced region ranking and revenue-only insights.
 *
 * <p>The fixture has the shape Gold returns for a food factory whose sales sheet maps 区域 → store_name
 * (LSMDEMO upload 5351: five regions, 2,234,676.50 in total). Gold carries no profit, cost or target, so every
 * insight here must be computed from revenue alone and every number must be derivable from this fixture.
 */
public class GoldDashboardRegionInsightsContractTest {

    public static final String FACTORY = "LSMDEMO";
    public static final LocalDate START = LocalDate.of(2026, 8, 1);
    public static final LocalDate END = LocalDate.of(2026, 11, 30);
    /** 122-day range → previous period is 2026-04-01..2026-07-31. */
    public static final LocalDate PREV_START = LocalDate.of(2026, 4, 1);
    public static final LocalDate PREV_END = LocalDate.of(2026, 7, 31);

    public static final BigDecimal TOTAL = new BigDecimal("2234676.50");

    /** Builder over a mocked Gold client that returns the five-region fixture. */
    public static GoldDashboardBuilder fixtureBuilder() throws Exception {
        return new GoldDashboardBuilder(fixtureClient(5));
    }

    public static GoldFinanceClient fixtureClient(int storeCount) throws Exception {
        GoldFinanceClient client = mock(GoldFinanceClient.class);
        when(client.fetchDataRange(FACTORY)).thenReturn(dataRange("2026-08-01", "2026-11-01", 4));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_revenue", 2234676.5);
        summary.put("bill_count", 707);
        summary.put("avg_bill_value", 3160.79);
        summary.put("store_count", storeCount);
        summary.put("day_count", 4);
        summary.put("top_stores", List.of(
                store("上海市", 1798260.6), store("济南市", 125098.7), store("合肥市", 109339.2),
                store("苏州市", 101763.0), store("杭州市", 100215.0)));
        when(client.fetchFinanceSummary(eq(FACTORY), eq(START), eq(END), anyInt())).thenReturn(summary);
        when(client.fetchFinanceSummary(eq(FACTORY), eq(PREV_START), eq(PREV_END), anyInt()))
                .thenReturn(Map.of("total_revenue", 1862230.42, "bill_count", 600, "store_count", 5));
        when(client.fetchDailyTrend(FACTORY, START, END)).thenReturn(Map.of("points", List.of(
                point("2026-08-01", 479692.4), point("2026-09-01", 700000.0),
                point("2026-10-01", 600000.0), point("2026-11-01", 454984.1))));
        when(client.fetchTopProducts(eq(FACTORY), eq(START), eq(END), anyInt())).thenReturn(Map.of("top_products", List.of(
                product("鸡排", 1200000.0), product("鸡块", 600000.0), product("鸡翅", 434676.5))));
        return client;
    }

    /** Gold /data-range answer; null dates and 0 days mean the factory has no agg_daily rows. */
    public static Map<String, Object> dataRange(String min, String max, int days) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("min_date", min);
        r.put("max_date", max);
        r.put("day_count", days);
        return r;
    }

    private static Map<String, Object> store(String name, double revenue) {
        return Map.of("store_id", name, "store_name", name, "revenue", revenue, "bill_count", 1);
    }

    private static Map<String, Object> point(String date, double revenue) {
        return Map.of("date", date, "revenue", revenue, "bill_count", 1);
    }

    private static Map<String, Object> product(String name, double revenue) {
        return Map.of("product_name", name, "revenue", revenue);
    }

    public static BigDecimal sum(List<RankingItem> items) {
        return items.stream().map(RankingItem::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public static BigDecimal trendTotal(DashboardResponse resp) {
        return resp.getCharts().get("sales_trend").getData().stream()
                .map(row -> (BigDecimal) row.get("amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static String pct(String part, BigDecimal whole) {
        return new BigDecimal(part).multiply(BigDecimal.valueOf(100)).divide(whole, 1, RoundingMode.HALF_UP).toPlainString();
    }

    @Test
    void regionRankingTotalEqualsTrendTotalAndInsightsComeFromRevenueOnly() throws Exception {
        DashboardResponse resp = fixtureBuilder().buildFromGoldWithCharts(FACTORY, START, END);

        List<RankingItem> region = resp.getRankings().get("region");
        assertNotNull(region, "Gold response must carry a region ranking: " + resp.getRankings().keySet());
        assertEquals(5, region.size());
        assertEquals("上海市", region.get(0).getName());
        assertEquals(0, TOTAL.compareTo(trendTotal(resp)), "fixture trend total");
        assertEquals(0, trendTotal(resp).compareTo(sum(region)), "region ranking total must equal the trend total");

        List<AIInsight> insights = resp.getAiInsights();
        Map<String, String> by = byCategory(insights);
        assertTrue(insights.size() > 3, "expected more than 3 insights without profit/cost/target: " + by);
        assertEquals(List.of("环比变化", "销售波动", "月度对比", "数据覆盖", "区域集中度", "产品结构"),
                insights.stream().map(AIInsight::getCategory).toList());

        // Every number below is recomputed from the fixture, not copied from the implementation.
        String change = by.get("环比变化");
        assertTrue(change.contains("2,234,676.50") && change.contains("1,862,230.42")
                && change.contains("2026-04-01 至 2026-07-31") && change.contains("环比增长 20.0%"), change);
        String swing = by.get("销售波动");
        assertTrue(swing.contains("2026-09-01（700,000.00 元）") && swing.contains("2026-11-01（454,984.10 元）")
                && swing.contains("共 4 个"), swing);
        assertTrue(by.get("数据覆盖").contains("所选 122 天中有 4 天有销售（2026-08-01 至 2026-11-01）"), by.get("数据覆盖"));
        String regionMsg = by.get("区域集中度");
        assertTrue(regionMsg.contains("上海市（1,798,260.60 元）")
                && regionMsg.contains("占总销售额 " + pct("1798260.60", TOTAL) + "%")
                && regionMsg.contains("前 3 名合计占 " + pct("2032698.50", TOTAL) + "%"), regionMsg);
        String products = by.get("产品结构");
        assertTrue(products.contains("销售额前 3 的产品中，鸡排 最高（1,200,000.00 元）")
                && products.contains(pct("1200000.00", TOTAL) + "%"), products);
    }

    public static Map<String, String> byCategory(List<AIInsight> insights) {
        Map<String, String> out = new LinkedHashMap<>();
        insights.forEach(i -> out.put(i.getCategory(), i.getMessage()));
        return out;
    }

    @Test
    void storesBeyondTheApiLimitAreFoldedSoTheTotalStillMatches() throws Exception {
        // Gold reports 7 stores but the list carries 5; total_revenue covers the 2 unlisted ones.
        GoldFinanceClient client = fixtureClient(7);
        Map<String, Object> bigger = new LinkedHashMap<>(client.fetchFinanceSummary(FACTORY, START, END, 100));
        bigger.put("total_revenue", 2300000.0);
        when(client.fetchFinanceSummary(eq(FACTORY), eq(START), eq(END), anyInt())).thenReturn(bigger);
        List<RankingItem> folded = new GoldDashboardBuilder(client).buildFromGoldWithCharts(FACTORY, START, END)
                .getRankings().get("region");
        assertEquals("其他（2 个）", folded.get(5).getName());
        assertEquals(new BigDecimal("65323.50"), folded.get(5).getValue());
        assertEquals(0, new BigDecimal("2300000.00").compareTo(sum(folded)));
    }

    @Test
    void thinDataProducesNoFillerInsights() throws Exception {
        GoldFinanceClient client = mock(GoldFinanceClient.class);
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_revenue", 500.0);
        summary.put("bill_count", 2);
        summary.put("store_count", 1);
        summary.put("top_stores", List.of(store("上海市", 500.0)));
        when(client.fetchFinanceSummary(eq(FACTORY), eq(START), eq(END), anyInt())).thenReturn(summary);
        when(client.fetchFinanceSummary(eq(FACTORY), eq(PREV_START), eq(PREV_END), anyInt()))
                .thenReturn(Map.of("total_revenue", 0, "bill_count", 0));
        when(client.fetchDailyTrend(FACTORY, START, END)).thenReturn(Map.of("points", List.of(point("2026-08-01", 500.0))));
        when(client.fetchTopProducts(eq(FACTORY), eq(START), eq(END), anyInt()))
                .thenReturn(Map.of("top_products", List.of(product("鸡排", 500.0))));

        DashboardResponse resp = new GoldDashboardBuilder(client).buildFromGoldWithCharts(FACTORY, START, END);

        assertTrue(resp.getAiInsights().isEmpty(),
                "one store, one day, one product and no previous period support no insight: " + resp.getAiInsights());
        assertEquals(1, resp.getRankings().get("region").size());
    }

    @Test
    void goldPresenceCacheSwitchesABackfilledFactoryWithinOneMinute() throws Exception {
        GoldFinanceClient client = mock(GoldFinanceClient.class);
        when(client.fetchDataRange("LIUSHANMEN"))
                .thenReturn(dataRange(null, null, 0))
                .thenReturn(dataRange("2026-08-08", "2026-11-05", 90))
                .thenReturn(dataRange(null, null, 0));
        GoldDashboardBuilder builder = new GoldDashboardBuilder(client);
        long[] now = {0L};
        builder.clock = () -> now[0];

        assertEquals(false, builder.hasGoldData("LIUSHANMEN"));
        now[0] = GoldDashboardBuilder.NO_GOLD_TTL_MS - 1;
        assertEquals(false, builder.hasGoldData("LIUSHANMEN"), "'no Gold' is cached for under a minute");
        now[0] = GoldDashboardBuilder.NO_GOLD_TTL_MS;
        assertEquals(true, builder.hasGoldData("LIUSHANMEN"), "backfilled factory switches once the short TTL ends");
        now[0] += GoldDashboardBuilder.HAS_GOLD_TTL_MS - 1;
        assertEquals(true, builder.hasGoldData("LIUSHANMEN"), "'has Gold' is cached for the long TTL");
        org.mockito.Mockito.verify(client, org.mockito.Mockito.times(2)).fetchDataRange("LIUSHANMEN");
        assertTrue(GoldDashboardBuilder.NO_GOLD_TTL_MS <= 5 * 60_000L);
    }
}
