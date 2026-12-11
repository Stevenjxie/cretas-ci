package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;

import java.util.Locale;
import java.util.ResourceBundle;

/** Server-owned copy for this contract, selected by the already-resolved request language. */
public enum FactoryLanguageConfigText {
    CHINESE,
    ENGLISH,
    ITALIAN,
    CHOOSE,
    PREVIEW,
    IMPACT,
    CONFIRM,
    CANCEL,
    CANCELLED,
    CANNOT_CANCEL,
    SAVED,
    RESTORED,
    SAME,
    MISSING,
    INVALID_CURRENT,
    CONFLICT,
    UNDO_UNAVAILABLE,
    REPREVIEW,
    CHECK_RECEIPT,
    UNVERIFIED,
    CONFIRMATION_INVALID_MESSAGE,
    RECEIPT_MISSING,
    FORBIDDEN,
    UNSUPPORTED,
    BAD_FIELDS,
    BAD_UTTERANCE,
    EGRESS_REFUSED,
    MODEL_UNAVAILABLE;

    private static final String BUNDLE = "i18n.factory_language";
    private static final ResourceBundle.Control CONFIGURED_LANGUAGE_ONLY =
            ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES);

    public String text(Object... arguments) {
        Locale locale = Locale.forLanguageTag(RequestLocaleContext.currentLanguage());
        return ResourceBundle.getBundle(BUNDLE, locale, CONFIGURED_LANGUAGE_ONLY)
                .getString(name()).formatted(arguments);
    }

    public BusinessException error(int status, String code) {
        return new BusinessException(status, text()).withCode(code);
    }
}
