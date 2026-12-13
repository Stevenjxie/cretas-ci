package com.cretas.aims.i18n;

/** Read-only interface labels for the current request. Never persist localized text. */
public final class InterfaceMessages {
    private InterfaceMessages() {}

    public static String text(String key, Object... args) {
        return OutputMessages.render("interface", RequestLocaleContext.currentLanguage(), key, args);
    }

    // Historical notes store generated lines and free text together. Only consume the
    // initial plan line and the cancellation delimiter; the entire reason is opaque.
    public static String batchNotes(String notes, boolean linkedPlan, boolean cancelled) {
        if (notes == null || SupportedLocale.DEFAULT.equals(RequestLocaleContext.currentLanguage())) return notes;
        String marker = "取消原因: ";
        String suffix = "";
        if (cancelled) {
            int delimiter = notes.indexOf("\n" + marker);
            if (notes.startsWith(marker) || delimiter >= 0) {
                int offset = notes.startsWith(marker) ? 0 : delimiter + 1;
                suffix = text("batch.reason", notes.substring(offset + marker.length()));
                notes = notes.substring(0, offset);
            }
        }
        int newline = notes.indexOf('\n');
        String first = newline < 0 ? notes : notes.substring(0, newline);
        String prefix = "从计划 ";
        String end = " 创建";
        if (linkedPlan && first.startsWith(prefix) && first.endsWith(end)
                && first.length() > prefix.length() + end.length()) {
            String number = first.substring(prefix.length(), first.length() - end.length());
            notes = text("batch.plan", number) + notes.substring(first.length());
        }
        return notes + suffix;
    }
}
