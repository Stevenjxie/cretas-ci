package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.SupportedLocale;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class FactoryLanguageCatalogContractTest {
    @Test
    void configuredLanguagesCoverEveryTemplateAndUseTheBoundCatalog() {
        var keys = Arrays.stream(FactoryLanguageConfigText.values()).map(Enum::name).toList();
        var control = ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES);
        var defaults = ResourceBundle.getBundle("i18n.factory_language",
                Locale.forLanguageTag(SupportedLocale.DEFAULT), control);
        var placeholder = Pattern.compile("%s");
        for (String language : SupportedLocale.languages()) {
            var locale = Locale.forLanguageTag(language);
            var catalog = ResourceBundle.getBundle("i18n.factory_language", locale, control);
            assertThat(catalog.getLocale()).isEqualTo(locale);
            assertThat(catalog.keySet()).containsExactlyInAnyOrderElementsOf(keys);
            try (var ignored = RequestLocaleContext.bind(language)) {
                for (var message : FactoryLanguageConfigText.values()) {
                    assertThat(placeholder.matcher(catalog.getString(message.name())).results().count())
                            .as("%s placeholders for %s", language, message)
                            .isEqualTo(placeholder.matcher(defaults.getString(message.name())).results().count());
                    assertThat(message.text("it-IT", "en-US"))
                            .isNotBlank()
                            .isEqualTo(catalog.getString(message.name()).formatted("it-IT", "en-US"));
                }
            }
        }
    }

    @Test
    void previewPreservesLanguageNamesAndLegacyPunctuation() {
        try (var ignored = RequestLocaleContext.bind("zh-CN")) {
            assertThat(FactoryLanguageConfigText.PREVIEW.text("意大利文", "英文"))
                    .isEqualTo("将本厂默认语言从意大利文改为英文。");
        }
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            assertThat(FactoryLanguageConfigText.CANNOT_CANCEL.text())
                    .isEqualTo("Impossibile annullare la modifica. Controlla l'esito dell'operazione.");
        }
    }
}
