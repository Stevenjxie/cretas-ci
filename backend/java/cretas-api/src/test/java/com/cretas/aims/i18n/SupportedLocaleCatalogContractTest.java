package com.cretas.aims.i18n;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;

class SupportedLocaleCatalogContractTest {
    @Test
    void readsTheSameManifestAsPythonAndLoadsEveryLocaleThroughTheRequestBoundary() throws Exception {
        var manifest = new ObjectMapper().readTree(Path.of("../../python/common/locales.json").toFile());
        assertThat(SupportedLocale.readJson("locales.json")).isEqualTo(manifest);
        assertThat(SupportedLocale.DEFAULT).isEqualTo(manifest.required("defaultLocale").asText());
        var entries = manifest.required("locales");
        assertThat(SupportedLocale.LANGUAGES).containsExactlyElementsOf(StreamSupport.stream(entries.spliterator(), false)
                .map(entry -> entry.required("code").asText()).toList());
        for (var entry : entries) {
            String code = entry.required("code").asText();
            try (var scope = RequestLocaleContext.bind(SupportedLocale.fromHeader("xx-XX, " + code + ";q=0.9"))) {
                assertThat(RequestLocaleContext.currentLanguage()).isEqualTo(code);
                assertThat(AiOutputLanguage.unavailable(code)).isNotBlank();
                assertThat(ErrorMessages.keys(code)).containsExactlyInAnyOrderElementsOf(ErrorMessages.keys(SupportedLocale.DEFAULT));
                for (String bundle : List.of("ai-output", "production-demand", "order-periods")) {
                    assertThat(OutputMessages.keys(bundle, code)).isNotEmpty()
                            .containsExactlyInAnyOrderElementsOf(OutputMessages.keys(bundle, SupportedLocale.DEFAULT));
                }
                if (!code.equals(SupportedLocale.DEFAULT)) {
                    assertThat(AiOutputLanguage.prompt("Prompt", code)).contains(entry.required("modelName").asText() + " (" + code + ")");
                    assertThat(OutputMessages.keys("ai-output", code)).containsAll(List.of("terms", "unavailable", "generating", "egressRefused"));
                }
            }
        }
    }
}
