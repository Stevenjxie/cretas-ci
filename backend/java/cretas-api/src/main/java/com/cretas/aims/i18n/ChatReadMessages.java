package com.cretas.aims.i18n;

import com.cretas.aims.dto.smartbi.MetricResult;

/** Fixed wording for read-only chat controls and result notices. */
public final class ChatReadMessages {
    private ChatReadMessages() {
    }

    public static String text(String key, Object... args) {
        return OutputMessages.render("chat-read", RequestLocaleContext.currentLanguage(), key, args);
    }

    public static String profitCoverageNotice(MetricResult grossProfit) {
        var costOnlyPeriods = grossProfit.getCostOnlyPeriods();
        if (costOnlyPeriods == null || costOnlyPeriods.isEmpty()) {
            return grossProfit.getValue() == null ? text("finance.profitUnavailable") : null;
        }
        String months = String.join(", ", costOnlyPeriods);
        return grossProfit.getValue() == null
                ? text("finance.profitUnavailable") + " " + text("finance.costOnlyPeriods", months)
                : text("finance.partialGrossProfit", grossProfit.getValue().toPlainString())
                        + " " + text("finance.costOnlyPeriods", months);
    }
}
