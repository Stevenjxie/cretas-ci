package com.cretas.aims.i18n;

/** Fixed wording for read-only chat controls and result notices. */
public final class ChatReadMessages {
    private ChatReadMessages() {
    }

    public static String text(String key, Object... args) {
        return OutputMessages.render("chat-read", RequestLocaleContext.currentLanguage(), key, args);
    }
}
