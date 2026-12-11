package com.cretas.aims.service.smartbi;

import com.cretas.aims.exception.BusinessException;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.security.AuthenticatedActor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared helper that converts Python Gold `/api/smartbi/gold/finance-summary`
 * output into the legacy DashboardResponse shape.
 *
 * Both FinanceAnalysisServiceImpl.getFinanceOverview and
 * SalesAnalysisServiceImpl.getSalesOverview inject this bean, gate on the
 * same `smartbi.gold.read-primary.enabled` flag and per-factory Gold presence.
 *
 * Coverage today:
 *   - KPI cards: 总营收 / 账单数 / 客单价 / 门店数 (from finance_summary)
 *   - Rankings: top_stores (from finance_summary.top_stores); with charts also
 *     region (every store, same agg_daily rows as the sales trend)
 *   - With charts: rule insights computed from these Gold responses only
 *     (period change / peak-trough day / store concentration / product share)
 *   - Suggestions: empty
 *
 * Null-return contract: returns null when Gold reports zero bills AND
 * zero revenue in the requested range. Gold-primary callers keep the empty result.
 *
 * @since 2026-04-22
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoldDashboardBuilder {

    private static final int DISPLAY_SCALE = 2;
    private static final RoundingMode ROUNDING_MODE = RoundingMode.HALF_UP;

    /**
     * Factory roles for which Python Gold returns amounts, from {@code PRICE_VIEW_ROLES} in
     * backend/python/smartbi_compat/_rbac_strip.py. The dashboard's price gate handles platform
     * actors before checking which Gold cache tier to use.
     */
    private static final Set<String> GOLD_AMOUNT_ROLES = Set.of(
            "factory_super_admin", "procurement_manager", "finance_manager", "sales_manager",
            "dispatcher", "production_manager", "permission_admin", "department_admin");

    private final GoldFinanceClient goldFinanceClient;

    /**
     * LSMDEMO-SALES-TREND-1203: Gold-primary is per factory. The global flag is on in prod, but agg_daily only has
     * rows for a few factories; the others must keep the legacy dashboard instead of an empty Gold one.
     *
     * <p>Reuses the existing Gold {@code /data-range} read (Python {@code queries.data_range}: MIN/MAX/COUNT over
     * agg_daily WHERE factory_id = $1). In prod that is an index-only scan on
     * {@code idx_agg_daily_factory_date (factory_id, date)}, about 0.07 ms for a 270-row factory.
     *
     * <p>Cache: "has Gold" for {@value #HAS_GOLD_TTL_MS} ms (a factory does not lose its Gold rows);
     * "no Gold" for only {@value #NO_GOLD_TTL_MS} ms, so a factory that was just backfilled switches to Gold within
     * one minute. A failed check throws and is not cached.
     */
    static final long HAS_GOLD_TTL_MS = 10 * 60_000L;
    static final long NO_GOLD_TTL_MS = 60_000L;

    private record GoldPresence(boolean present, long expiresAt) { }

    private final Map<String, GoldPresence> goldPresence = new java.util.concurrent.ConcurrentHashMap<>();
    /** Test seam for the cache clock. */
    java.util.function.LongSupplier clock = System::currentTimeMillis;

    public static boolean servesGoldPrimary(boolean enabled, GoldDashboardBuilder builder, String factoryId) {
        return enabled && builder != null && builder.hasGoldData(factoryId);
    }

    /** Whether agg_daily has any row for this factory (see the cache notes above). */
    public boolean hasGoldData(String factoryId) {
        long now = clock.getAsLong();
        GoldPresence cached = factoryId == null ? null : goldPresence.get(factoryId);
        if (cached != null && cached.expiresAt() > now) return cached.present();
        try {
            Map<String, Object> range = goldFinanceClient.fetchDataRange(factoryId);
            Object days = range == null ? null : range.get("day_count");
            if (!(days instanceof Number count) || count.longValue() < 0
                    || (count.longValue() > 0 && range.get("min_date") == null)) {
                throw new IOException("Invalid Gold data-range response");
            }
            boolean present = count.longValue() > 0;
            goldPresence.put(factoryId, new GoldPresence(present, now + (present ? HAS_GOLD_TTL_MS : NO_GOLD_TTL_MS)));
            return present;
        } catch (Exception e) {
            log.warn("[gold-builder] data-range check failed factory={}", factoryId, e);
            throw new GoldReadException("数据源检查失败，请稍后重试", e);
        }
    }

    /** Read the requested period and the factory-wide span from the same daily aggregate. */
    public String emptyPeriodNotice(String factoryId, LocalDate start, LocalDate end) {
        try {
            Map<String, Object> trend = goldFinanceClient.fetchDailyTrend(factoryId, start, end);
            if (trend == null || !(trend.get("points") instanceof List<?> points)) {
                throw new IOException("Invalid Gold daily-trend response");
            }
            if (!points.isEmpty()) {
                return null;
            }
            Map<String, Object> coverage = goldFinanceClient.fetchDataRange(factoryId);
            if (coverage == null || !(coverage.get("day_count") instanceof Number days) || days.longValue() < 0) {
                throw new IOException("Invalid Gold data-range response");
            }
            if (days.longValue() == 0 && coverage.get("min_date") == null && coverage.get("max_date") == null) {
                return ChatReadMessages.text("gold.noCoverage", start, end);
            }
            if (days.longValue() > 0 && coverage.get("min_date") instanceof String minDate
                    && coverage.get("max_date") instanceof String maxDate) {
                LocalDate min = LocalDate.parse(minDate);
                LocalDate max = LocalDate.parse(maxDate);
                if (!max.isBefore(min)) {
                    return ChatReadMessages.text("gold.emptyPeriod", min, max, start, end);
                }
            }
            throw new IOException("Invalid Gold data-range bounds");
        } catch (IOException | java.time.DateTimeException e) {
            log.warn("[gold-builder] period coverage read failed factory={} range={}..{}", factoryId, start, end, e);
            throw GoldReadException.queryFailed(e);
        }
    }

    public static final class GoldReadException extends BusinessException {
        private GoldReadException(String message, Throwable cause) {
            super(503, message, cause);
        }

        public static GoldReadException queryFailed(Throwable cause) {
            return new GoldReadException("数据查询失败，请稍后重试", cause);
        }
    }

    /** Whether a price-authorized factory caller needs a cache row for Gold facts with blank amounts. */
    public static boolean amountsMaskedForCurrentRole() {
        return AuthenticatedActor.fromCurrentRequest()
                .filter(actor -> !actor.isPlatformAdmin())
                .map(AuthenticatedActor::role)
                .map(role -> !GOLD_AMOUNT_ROLES.contains(role))
                .orElse(true);
    }

    /**
     * Call Python Gold finance-summary and convert to DashboardResponse.
     * Returns null when the Gold response has no meaningful data (revenue=0
     * AND bills=0) for the requested range.
     */
    public DashboardResponse buildFromFinanceSummary(
            String factoryId, LocalDate startDate, LocalDate endDate) throws IOException {
        return fromSummary(factoryId, startDate, endDate,
                goldFinanceClient.fetchFinanceSummary(factoryId, startDate, endDate, TOP_STORES));
    }

    /** top_stores card keeps its historical length; the region ranking asks Gold for up to the API maximum. */
    private static final int TOP_STORES = 10;
    static final int REGION_STORE_LIMIT = 100;

    private DashboardResponse fromSummary(String factoryId, LocalDate startDate, LocalDate endDate,
                                          Map<String, Object> gold) {
        BigDecimal revenue = amountOrNull(gold.get("total_revenue"));
        BigDecimal bills = toBigDecimal(gold.get("bill_count"));
        BigDecimal avgBill = amountOrNull(gold.get("avg_bill_value"));
        BigDecimal stores = toBigDecimal(gold.get("store_count"));

        if ((revenue == null || revenue.signum() == 0) && bills.signum() == 0) {
            log.info("[gold-builder] factory={} range={}..{} empty Gold → null (legacy fallback)",
                    factoryId, startDate, endDate);
            return null;
        }

        List<KPICard> kpiCards = new ArrayList<>();
        kpiCards.add(KPICard.builder()
                .key("total_revenue").title("总营收")
                .value(formatKpiValue(revenue, "元")).rawValue(revenue).unit("元")
                .status("green").build());
        kpiCards.add(KPICard.builder()
                .key("bill_count").title("账单数")
                .value(formatKpiValue(bills, "单")).rawValue(bills).unit("单")
                .status("green").build());
        kpiCards.add(KPICard.builder()
                .key("avg_bill_value").title("客单价")
                .value(formatKpiValue(avgBill, "元")).rawValue(avgBill).unit("元")
                .status("green").build());
        kpiCards.add(KPICard.builder()
                .key("store_count").title("门店数")
                .value(formatKpiValue(stores, "家")).rawValue(stores).unit("家")
                .status("green").build());

        List<RankingItem> topStores = new ArrayList<>();
        Object topStoresRaw = gold.get("top_stores");
        if (topStoresRaw instanceof List) {
            int rank = 1;
            for (Object item : (List<?>) topStoresRaw) {
                if (rank > TOP_STORES) break;
                if (!(item instanceof Map)) continue;
                Map<?, ?> store = (Map<?, ?>) item;
                topStores.add(RankingItem.builder()
                        .rank(rank++)
                        .name(String.valueOf(store.get("store_name")))
                        .value(amountOrNull(store.get("revenue")))
                        .build());
            }
        }
        Map<String, List<RankingItem>> rankings = new LinkedHashMap<>();
        rankings.put("top_stores", topStores);

        return DashboardResponse.builder()
                .kpiCards(kpiCards)
                .charts(new LinkedHashMap<>())
                .rankings(rankings)
                .aiInsights(new ArrayList<>())
                .suggestions(new ArrayList<>())
                .lastUpdated(LocalDateTime.now())
                .build();
    }

    /**
     * Same as {@link #buildFromFinanceSummary} but also populates the
     * `charts` map with sales_trend (daily revenue line) and
     * category_distribution (top products pie) — both pulled from Python
     * Gold endpoints.
     *
     * Apr 25 2026 (Phase B4): Apr 22 Gold cutover only included KPI
     * cards; Dashboard 经营驾驶舱 has been rendering empty chart cards
     * for restaurant tenants ever since. Phase 8 hid those cards
     * visually; this method makes them show real data.
     *
     * Trend and ranking reads must both succeed. The optional category chart
     * may be omitted. Returns null for an empty finance summary.
     */
    public DashboardResponse buildFromGoldWithCharts(
            String factoryId, LocalDate startDate, LocalDate endDate) throws IOException {
        Map<String, Object> gold = goldFinanceClient.fetchFinanceSummary(
                factoryId, startDate, endDate, REGION_STORE_LIMIT);
        DashboardResponse base = fromSummary(factoryId, startDate, endDate, gold);
        if (base == null) {
            return null;
        }

        Map<String, ChartConfig> charts = new LinkedHashMap<>();

        ChartConfig trend = fetchTrendChart(factoryId, startDate, endDate);
        if (trend != null) {
            charts.put("sales_trend", trend);
        }

        ChartConfig pie = fetchCategoryChart(factoryId, startDate, endDate);
        if (pie != null) {
            charts.put("category_distribution", pie);
        }

        if (!charts.isEmpty()) {
            base.setCharts(charts);
        }

        // LSMDEMO-SALES-TREND-1203: region ranking from the same agg_daily rows as the trend, so the two totals agree.
        List<RankingItem> region = regionRanking(gold);
        if (!region.isEmpty()) {
            base.getRankings().put("region", region);
        }
        base.setAiInsights(insights(factoryId, startDate, endDate, gold, trend, pie, region));
        return base;
    }

    /**
     * Gold stores ranked by revenue (agg_daily SUM(net_amount) per store, the same rows the daily trend sums).
     * Stores beyond the API limit are folded into one 「其他」 row so the ranking total equals total_revenue.
     */
    static List<RankingItem> regionRanking(Map<String, Object> gold) {
        List<RankingItem> items = new ArrayList<>();
        Object raw = gold.get("top_stores");
        if (!(raw instanceof List<?> stores)) return items;
        BigDecimal listed = BigDecimal.ZERO;
        int rank = 1;
        for (Object item : stores) {
            if (!(item instanceof Map<?, ?> store)) continue;
            BigDecimal value = amountOrNull(store.get("revenue"));
            if (value == null) return List.of(); // amounts blanked for this caller: no ranking rather than a fake one
            listed = listed.add(value);
            items.add(RankingItem.builder().rank(rank++).name(String.valueOf(store.get("store_name")))
                    .value(value.setScale(DISPLAY_SCALE, ROUNDING_MODE)).build());
        }
        BigDecimal total = amountOrNull(gold.get("total_revenue"));
        int storeCount = toBigDecimal(gold.get("store_count")).intValue();
        if (total != null && storeCount > items.size()) {
            BigDecimal rest = total.subtract(listed);
            if (rest.signum() > 0) {
                items.add(RankingItem.builder().rank(rank).name("其他（" + (storeCount - items.size()) + " 个）")
                        .value(rest.setScale(DISPLAY_SCALE, ROUNDING_MODE)).build());
            }
        }
        return items;
    }

    /**
     * Rule insights that need only Gold revenue (no profit / cost / target). Each one is emitted only when the
     * data supports it; every number in a message comes from the Gold responses passed in.
     */
    List<AIInsight> insights(String factoryId, LocalDate startDate, LocalDate endDate, Map<String, Object> gold,
                             ChartConfig trend, ChartConfig pie, List<RankingItem> region) {
        List<AIInsight> out = new ArrayList<>();
        BigDecimal total = amountOrNull(gold.get("total_revenue"));
        if (total == null || total.signum() <= 0) return out;

        periodChange(factoryId, startDate, endDate, total).ifPresent(out::add);

        List<Map<String, Object>> days = trend == null ? List.of() : trend.getData().stream()
                .filter(row -> row.get("amount") instanceof BigDecimal).toList();
        if (days.size() >= 2) {
            Map<String, Object> peak = days.stream().max(Comparator.comparing(r -> (BigDecimal) r.get("amount"))).get();
            Map<String, Object> low = days.stream().min(Comparator.comparing(r -> (BigDecimal) r.get("amount"))).get();
            if (((BigDecimal) peak.get("amount")).compareTo((BigDecimal) low.get("amount")) > 0) {
                out.add(insight("variation", message("variation.body",
                        peak.get("date"), money((BigDecimal) peak.get("amount")),
                        low.get("date"), money((BigDecimal) low.get("amount")), days.size())));
            }

            Map<String, BigDecimal> monthTotal = new java.util.TreeMap<>();
            Map<String, Integer> monthDays = new java.util.TreeMap<>();
            for (Map<String, Object> row : days) {
                String month = String.valueOf(row.get("date")).substring(0, 7);
                monthTotal.merge(month, (BigDecimal) row.get("amount"), BigDecimal::add);
                monthDays.merge(month, 1, Integer::sum);
            }
            if (monthTotal.size() >= 2) {
                String best = monthTotal.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
                String worst = monthTotal.entrySet().stream().min(Map.Entry.comparingByValue()).get().getKey();
                out.add(insight("monthly", message("monthly.body",
                        best, money(monthTotal.get(best)), monthDays.get(best),
                        worst, money(monthTotal.get(worst)), monthDays.get(worst))));
            }

            long rangeDays = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate) + 1;
            if (days.size() < rangeDays) {
                out.add(insight("coverage", message("coverage.body",
                        rangeDays, days.size(), days.get(0).get("date"), days.get(days.size() - 1).get("date"))));
            }
        }

        List<RankingItem> named = region.stream().filter(r -> !r.getName().startsWith("其他（")).toList();
        if (named.size() >= 2) {
            RankingItem top = named.get(0);
            String share = pct(top.getValue(), total);
            StringBuilder msg = new StringBuilder(message("region.body",
                    top.getName(), money(top.getValue()), share));
            if (named.size() >= 4) {
                BigDecimal top3 = named.stream().limit(3).map(RankingItem::getValue).reduce(BigDecimal.ZERO, BigDecimal::add);
                msg.append(message("region.topThree", pct(top3, total)));
            }
            out.add(insight("region", msg.toString()));
        }

        List<Map<String, Object>> products = pie == null ? List.of() : pie.getData().stream()
                .filter(row -> row.get("amount") instanceof BigDecimal b && b.signum() > 0).toList();
        if (products.size() >= 2) {
            BigDecimal sum = products.stream().map(r -> (BigDecimal) r.get("amount")).reduce(BigDecimal.ZERO, BigDecimal::add);
            Map<String, Object> top = products.stream().max(Comparator.comparing(r -> (BigDecimal) r.get("amount"))).get();
            out.add(insight("products", message("products.body",
                    products.size(), top.get("category"), money((BigDecimal) top.get("amount")),
                    products.size(), pct((BigDecimal) top.get("amount"), sum))));
        }
        return out;
    }

    /** Same-length previous period from Gold; skipped when that period has no Gold revenue or the call fails. */
    private java.util.Optional<AIInsight> periodChange(String factoryId, LocalDate startDate, LocalDate endDate,
                                                       BigDecimal total) {
        long days = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate) + 1;
        LocalDate prevEnd = startDate.minusDays(1);
        LocalDate prevStart = prevEnd.minusDays(days - 1);
        try {
            BigDecimal prev = amountOrNull(goldFinanceClient
                    .fetchFinanceSummary(factoryId, prevStart, prevEnd, 1).get("total_revenue"));
            if (prev == null || prev.signum() <= 0) return java.util.Optional.empty();
            BigDecimal change = total.subtract(prev).multiply(BigDecimal.valueOf(100)).divide(prev, 1, ROUNDING_MODE);
            return java.util.Optional.of(insight("change", message("change.body",
                    money(total), prevStart, prevEnd, money(prev), message(change.signum() >= 0 ? "change.up" : "change.down"),
                    decimal(change.abs(), 1))));
        } catch (Exception e) {
            log.warn("[gold-builder] previous-period fetch failed factory={} range={}..{}: {}",
                    factoryId, prevStart, prevEnd, e.getMessage());
            return java.util.Optional.empty();
        }
    }

    private static AIInsight insight(String key, String text) {
        return AIInsight.builder().level("INFO").category(message(key + ".title")).message(text).build();
    }

    private static String message(String key, Object... args) {
        return OutputMessages.render("gold-dashboard", RequestLocaleContext.currentLanguage(), key, args);
    }

    private static String decimal(BigDecimal value, int digits) {
        return String.format(java.util.Locale.forLanguageTag(RequestLocaleContext.currentLanguage()),
                "%." + digits + "f", value);
    }

    private static String money(BigDecimal v) {
        return String.format(java.util.Locale.forLanguageTag(RequestLocaleContext.currentLanguage()),
                "%,.2f", v.setScale(DISPLAY_SCALE, ROUNDING_MODE));
    }

    private static String pct(BigDecimal part, BigDecimal whole) {
        return decimal(part.multiply(BigDecimal.valueOf(100)).divide(whole, 1, ROUNDING_MODE), 1);
    }

    private ChartConfig fetchTrendChart(String factoryId, LocalDate startDate, LocalDate endDate) throws IOException {
        Map<String, Object> trendResp = goldFinanceClient.fetchDailyTrend(factoryId, startDate, endDate);
        if (!(trendResp.get("points") instanceof List<?> points) || points.isEmpty()) return null;

        List<Map<String, Object>> data = new ArrayList<>();
        for (Object p : points) {
            if (!(p instanceof Map<?, ?> point)) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", String.valueOf(point.get("date")));
            row.put("amount", scaled(point.get("revenue")));
            data.add(row);
        }
        if (data.stream().allMatch(row -> row.get("amount") == null)) return null;
        return ChartConfig.builder()
                .chartType("LINE")
                .title("销售趋势")
                .xAxisField("date")
                .yAxisField("amount")
                .data(data)
                .build();
    }

    private ChartConfig fetchCategoryChart(String factoryId, LocalDate startDate, LocalDate endDate) {
        try {
            Map<String, Object> productsResp = goldFinanceClient.fetchTopProducts(
                    factoryId, startDate, endDate, 8);
            Object itemsRaw = productsResp.get("top_products");
            if (!(itemsRaw instanceof List)) return null;
            List<?> items = (List<?>) itemsRaw;
            if (items.isEmpty()) return null;

            List<Map<String, Object>> data = new ArrayList<>();
            for (Object it : items) {
                if (!(it instanceof Map)) continue;
                Map<?, ?> product = (Map<?, ?>) it;
                Object name = product.get("product_name");
                if (name == null) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("category", String.valueOf(name));
                row.put("amount", scaled(product.get("revenue")));
                data.add(row);
            }
            if (data.stream().allMatch(row -> row.get("amount") == null)) return null;
            return ChartConfig.builder()
                    .chartType("PIE")
                    .title("产品类别占比")
                    .xAxisField("category")
                    .yAxisField("amount")
                    .data(data)
                    .build();
        } catch (Exception e) {
            log.warn("[gold-builder] category fetch failed factory={} range={}..{}: {}",
                    factoryId, startDate, endDate, e.getMessage());
            return null;
        }
    }

    /** A blanked amount is unknown, not zero: zero would be shown (and cached) as a real figure. */
    private static BigDecimal amountOrNull(Object v) {
        return v == null ? null : toBigDecimal(v);
    }

    private static BigDecimal scaled(Object v) {
        return v == null ? null : toBigDecimal(v).setScale(DISPLAY_SCALE, ROUNDING_MODE);
    }

    /** Tolerant Number → BigDecimal. */
    static BigDecimal toBigDecimal(Object v) {
        if (v == null) return BigDecimal.ZERO;
        if (v instanceof BigDecimal) return (BigDecimal) v;
        if (v instanceof Number) return new BigDecimal(v.toString());
        try {
            return new BigDecimal(String.valueOf(v));
        } catch (NumberFormatException nfe) {
            return BigDecimal.ZERO;
        }
    }

    static String formatKpiValue(BigDecimal v, String unit) {
        if (v == null) return null;
        if ("元".equals(unit)) {
            return v.setScale(DISPLAY_SCALE, ROUNDING_MODE).toPlainString();
        }
        return v.setScale(0, ROUNDING_MODE).toPlainString();
    }
}
