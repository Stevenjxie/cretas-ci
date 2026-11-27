package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ReadReplyNotices;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;

import java.util.List;
import java.util.Map;

/** Displays verified period-list results after the caller price view has been applied. */
final class SalesOrderPeriodReply {
    private static final int PREVIEW_LIMIT = 5;

    private SalesOrderPeriodReply() { }

    static boolean apply(IntentExecuteResponse response) {
        String language = RequestLocaleContext.currentLanguage();
        if (!AiOutputLanguage.foreign(language) || !"ORDER_LIST".equals(response.getIntentCode())
                || !"SUCCESS".equals(response.getStatus())) return false;
        if (!(TimeRangeFilter.toolResultOf(response.getResultData()) instanceof Map<?, ?> data)
                || !"sales_orders".equals(data.get("source")) || data.containsKey("groupBy")
                || data.containsKey(TimeRangeFilter.NOT_APPLIED) || data.containsKey("windowNotice")
                || !(data.get(TimeRangeFilter.APPLIED) instanceof Map<?, ?> period)
                || !(period.get("from") instanceof String from) || !(period.get("to") instanceof String to)
                || !(data.get("total") instanceof Number total) || !(data.get("orders") instanceof List<?> orders)) {
            return false;
        }

        String summary = OutputMessages.render("ai-output", language, "orders.period", from, to, total.longValue());
        StringBuilder message = new StringBuilder(summary);
        StringBuilder body = new StringBuilder(summary);
        for (Object item : orders.subList(0, Math.min(PREVIEW_LIMIT, orders.size()))) {
            if (!(item instanceof Map<?, ?> row) || !(row.get("orderNumber") instanceof String number)) continue;
            // The chat uses message first. Keep names and amounts in the caller-only formatted reply.
            message.append("\n").append(number);
            body.append("\n").append(number);
            if (row.get("customerName") instanceof String name) body.append(" | ").append(name);
            if (row.get("totalAmount") instanceof Number amount) body.append(" | ¥").append(amount);
            if (row.get("status") instanceof String status && OutputMessages.has("ai-output", language, "orders.status." + status)) {
                body.append(" | ").append(OutputMessages.render("ai-output", language, "orders.status." + status));
            }
        }
        if (orders.size() > PREVIEW_LIMIT) {
            String limit = OutputMessages.render("ai-output", language, "orders.previewLimit", PREVIEW_LIMIT);
            message.append("\n").append(limit);
            body.append("\n").append(limit);
        }
        List<String> notices = ReadReplyNotices.texts(response.getMetadata());
        response.setMessage(ReadReplyNotices.prefix(message.toString(), notices));
        response.setFormattedText(ReadReplyNotices.prefix(body.toString(), notices));
        return true;
    }
}
