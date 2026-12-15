package com.cretas.aims.service.smartbi;

import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public final class DashboardInsightProjection {
    private record OperatingMetric(String promptLabel, String messageKey) {}

    private static final Map<String, OperatingMetric> OPERATING_METRICS = Map.of(
            "ORDER_COUNT", new OperatingMetric("订单数", "orders"),
            "bill_count", new OperatingMetric("账单数", "bills"),
            "store_count", new OperatingMetric("门店数", "stores"));
    private static final String NUMBER = "[0-9][0-9,.]*|[" + com.cretas.aims.util.ChineseNumerals.CHARACTERS + "]+";
    private static final String CURRENCY = "元|人民币|美元|港元|日元|欧元|CNY|RMB|USD|EUR|HKD|JPY|GBP|dollars?";
    private static final Pattern MONEY = Pattern.compile(
            "(?:[¥$€£]|" + CURRENCY + ")\\s*[-+]?\\s*(?:" + NUMBER + ")"
                    + "|(?:" + NUMBER + ")\\s*(?:万亿|万|亿|千)?\\s*(?:" + CURRENCY + ")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern UNQUALIFIED_NUMBER = Pattern.compile(
            "[0-9]+(?:[,.][0-9]+)*(?![0-9]|[,.][0-9])(?!\\s*(?:%|笔|单|家))");

    private DashboardInsightProjection() {}

    public static Map<String, BigDecimal> operatingCounts(DashboardResponse dashboard) {
        return counts(dashboard, OperatingMetric::promptLabel);
    }

    private static Map<String, BigDecimal> counts(DashboardResponse dashboard,
            java.util.function.Function<OperatingMetric, String> key) {
        var counts = new LinkedHashMap<String, BigDecimal>();
        if (dashboard.getKpiCards() != null) {
            for (KPICard card : dashboard.getKpiCards()) {
                if (card != null && card.getKey() != null && card.getRawValue() != null
                        && OPERATING_METRICS.containsKey(card.getKey())) {
                    counts.put(key.apply(OPERATING_METRICS.get(card.getKey())), card.getRawValue());
                }
            }
        }
        return counts;
    }

    public static List<AIInsight> rules(DashboardResponse dashboard) {
        String language = RequestLocaleContext.currentLanguage();
        String category = OutputMessages.render("dashboard-insights", language, "category");
        return counts(dashboard, OperatingMetric::messageKey).entrySet().stream()
                .map(entry -> AIInsight.builder().level("INFO").category(category)
                        .message(OutputMessages.render("dashboard-insights", language, entry.getKey(),
                                entry.getValue().stripTrailingZeros().toPlainString()))
                        .build())
                .toList();
    }

    public static DashboardResponse restrict(DashboardResponse dashboard) {
        return dashboard == null ? null : dashboard.toBuilder()
                .aiInsights(rules(dashboard)).suggestions(List.of()).recommendations(List.of())
                .build();
    }

    /** 明确的金额 (数与货币连写)。 */
    static boolean hasMoney(String text) {
        return text != null && MONEY.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).find();
    }

    static boolean hasUnverifiedAmount(String text) {
        if (text == null) return false;
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return MONEY.matcher(normalized).find() || UNQUALIFIED_NUMBER.matcher(normalized).find();
    }

    public static boolean hasUnverifiedAmount(AIInsight insight) {
        return hasUnverifiedAmount(insight.getLevel()) || hasUnverifiedAmount(insight.getMessage())
                || hasUnverifiedAmount(insight.getCategory()) || hasUnverifiedAmount(insight.getActionSuggestion())
                || hasUnverifiedAmount(insight.getRelatedEntity());
    }
}
