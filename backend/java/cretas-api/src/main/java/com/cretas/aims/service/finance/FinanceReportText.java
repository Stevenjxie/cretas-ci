package com.cretas.aims.service.finance;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;

/** Fixed finance-report wording in the request language; business values stay arguments. */
public final class FinanceReportText {
    public static final String BUNDLE = "finance-report";

    private FinanceReportText() { }

    public static String pendingShipmentCost(int lines) {
        return say("shipped.unavailable.costPending", lines);
    }

    public static String incompleteBatchCost(String detail) {
        return say("shipped.unavailable.costIncomplete", detail).strip();
    }

    public static String say(String key, Object... args) {
        return OutputMessages.render(BUNDLE, RequestLocaleContext.currentLanguage(), key, args);
    }
}
