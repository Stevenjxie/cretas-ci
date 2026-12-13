package com.cretas.aims.ai.tool;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceMaskResolver;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/** Tool arguments and conversation roles cannot establish cost access. */
public final class OperationalCostVisibility {
    private OperationalCostVisibility() {}

    public static boolean masked(PriceMaskResolver resolver) {
        try {
            String authorization = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                    ? attrs.getRequest().getHeader("Authorization") : null;
            return resolver == null || resolver.shouldMaskOperationalCost(authorization);
        } catch (RuntimeException unavailable) {
            return true;
        }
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
