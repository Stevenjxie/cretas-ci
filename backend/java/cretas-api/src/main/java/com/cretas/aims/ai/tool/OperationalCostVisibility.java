package com.cretas.aims.ai.tool;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceMaskResolver;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Tool arguments and conversation roles cannot establish cost access. */
public final class OperationalCostVisibility {
    private OperationalCostVisibility() {}

    public static boolean masked(PriceMaskResolver resolver) {
        try {
            if (RequestContextHolder.getRequestAttributes() == null) {
                return resolver == null || resolver.shouldMaskOperationalCost();
            }
            String authorization = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                    ? attrs.getRequest().getHeader("Authorization") : null;
            return resolver == null || resolver.shouldMaskOperationalCost(authorization);
        } catch (RuntimeException unavailable) {
            return true;
        }
    }

    /** Keep the upstream ledger projection intact, without forwarding plan costs or derived profits. */
    public static Map<String, Object> publicFinance(Map<String, Object> report) {
        var result = new LinkedHashMap<String, Object>();
        for (String key : List.of("totalRevenue", "planCount", "processSecretNote",
                "excludedProtectedProductCount", "arApAmountNotice", "accountsReceivable", "accountsPayable",
                "customerPrepayments", "arApLedgerEntryCount", "hasArApLedgerEntries", "arApScopeApplied", "arApNote")) {
            if (report.containsKey(key)) result.put(key, report.get(key));
        }
        return result;
    }

    public static Map<String, Object> publicKpi(Map<String, Object> kpi) {
        var visible = new LinkedHashMap<>(kpi);
        visible.remove("cost");
        return visible;
    }

    public static String notice() {
        String language = RequestLocaleContext.currentLanguage();
        return switch (language) {
            case "en-US" -> OutputMessages.render("ai-output", language, "statement.hidden", "", "Costs");
            case "it-IT" -> OutputMessages.render("ai-output", language, "statement.hidden", "", "Costi");
            default -> "当前权限下不显示成本金额";
        };
    }
}
