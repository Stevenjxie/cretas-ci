package com.cretas.aims.service.quality;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;

final class RecallMessages {
    private RecallMessages() {
    }

    record Notice(String code, String message) { }

    static Notice notice(String code, Object... args) {
        return new Notice(code, text(code, args));
    }

    static String text(String key, Object... args) {
        return OutputMessages.render("recall", RequestLocaleContext.currentLanguage(), key, args);
    }
}
