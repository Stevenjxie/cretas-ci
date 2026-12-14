package com.cretas.aims.service.report;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceSensitiveContext;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Shipment report amounts only. Never exempt a whole finance map from the response advice. */
public final class SalesAmountProjection {
    private SalesAmountProjection() {}

    private static final Set<String> REVENUE = Set.of("totalRevenue");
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
        apply(copy, visible);
        return copy;
    }

    public static void appendNotice(Map<String, Object> result, Map<String, Object> report) {
        if (!report.containsKey(NOTICE)) return;
        Object message = result.get("message");
        result.put("message", (message == null ? "" : message + "\n") + report.get(NOTICE));
    }

    public static void apply(Map<? super String, Object> copy, boolean visible) {
        if (!copy.containsKey("totalRevenue") && !copy.containsKey("averageOrderValue")) return;
        if (!visible) {
            if (copy.containsKey("totalRevenue")) copy.put("totalRevenue", null);
            copy.remove("averageOrderValue");
            copy.put(NOTICE, notice());
        } else if (copy.get("totalRevenue") instanceof Number) {
            PriceSensitiveContext.approveKeys(copy, REVENUE);
            PriceSensitiveContext.recordVisibleKeys(REVENUE);
        }
    }
}
