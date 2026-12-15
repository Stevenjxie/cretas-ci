package com.cretas.aims.service.report;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceSensitiveContext;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Shipment report amounts only. Never exempt a whole finance map from the response advice. */
public final class SalesAmountProjection {
    private SalesAmountProjection() {}

    // ProductionReportServiceImpl finance/overview/forecast, sales order summary and shipment aliases.
    private static final Set<String> REVENUE = Set.of("totalRevenue", "revenue", "avgDailyRevenue",
            "expectedRevenue", "salesAmount", "averageOrderValue");
    public static final String NOTICE = "salesAmountNotice";

    public static String notice() {
        String language = RequestLocaleContext.currentLanguage();
        return switch (language) {
            case "en-US" -> OutputMessages.render("ai-output", language, "statement.hidden", "", "Sales");
            case "it-IT" -> OutputMessages.render("ai-output", language, "statement.hidden", "", "Vendite");
            default -> "当前权限下不显示销售金额";
        };
    }

    public static Map<String, Object> project(Map<String, Object> source, boolean visible) {
        var copy = new LinkedHashMap<>(source);
        projectChildren(copy, visible);
        return copy;
    }

    private static void projectChildren(Map<? super String, Object> copy, boolean visible) {
        copy.replaceAll((key, value) -> projectValue(value, visible));
        apply(copy, visible);
    }

    private static Object projectValue(Object value, boolean visible) {
        if (value instanceof Map<?, ?> map) {
            var copy = new LinkedHashMap<Object, Object>(map);
            projectChildren(copy, visible);
            return copy;
        }
        // Yearly monthlyTrend contains one finance map per month.
        if (value instanceof List<?> list) return list.stream().map(item -> projectValue(item, visible)).toList();
        return value;
    }

    private static boolean hasNotice(Object node) {
        if (node instanceof Map<?, ?> map) {
            return map.containsKey(NOTICE) || map.values().stream().anyMatch(SalesAmountProjection::hasNotice);
        }
        return node instanceof List<?> list && list.stream().anyMatch(SalesAmountProjection::hasNotice);
    }

    public static void appendNotice(Map<String, Object> result, Map<String, Object> report) {
        if (!hasNotice(report)) return;
        Object message = result.get("message");
        result.put("message", (message == null ? "" : message + "\n") + notice());
    }

    public static void apply(Map<? super String, Object> copy, boolean visible) {
        Set<String> allowed = new HashSet<>();
        boolean hidden = false;
        for (String key : REVENUE) {
            if (!copy.containsKey(key)) continue;
            if (!visible) {
                if ("averageOrderValue".equals(key)) copy.remove(key);
                else copy.put(key, null);
                hidden = true;
            } else if (copy.get(key) instanceof Number) {
                allowed.add(key);
            }
        }
        if (hidden) copy.put(NOTICE, notice());
        if (!allowed.isEmpty()) {
            PriceSensitiveContext.approveKeys(copy, allowed);
            PriceSensitiveContext.recordVisibleKeys(allowed);
        }
    }
}
