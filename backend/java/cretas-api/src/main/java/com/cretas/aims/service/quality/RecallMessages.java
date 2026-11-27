package com.cretas.aims.service.quality;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;

final class RecallMessages {
    private RecallMessages() {
    }

    static String text(String key, Object... args) {
        return OutputMessages.render("recall", RequestLocaleContext.currentLanguage(), key, args);
    }
}
