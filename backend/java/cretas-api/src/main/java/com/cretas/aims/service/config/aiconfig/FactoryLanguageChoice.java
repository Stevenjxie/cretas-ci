package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.i18n.SupportedLocale;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

enum FactoryLanguageChoice {
    ZH(SupportedLocale.DEFAULT, FactoryLanguageConfigText.CHINESE,
            "简体中文", "中文", "简中", "simplified chinese", "cinese semplificato"),
    EN("en-US", FactoryLanguageConfigText.ENGLISH, "英文", "英语", "english", "inglese"),
    IT("it-IT", FactoryLanguageConfigText.ITALIAN, "意大利文", "意大利语", "italian", "italiano");

    private final String code;
    private final FactoryLanguageConfigText label;
    private final Set<String> aliases;

    FactoryLanguageChoice(String code, FactoryLanguageConfigText label, String... aliases) {
        this.code = code;
        this.label = label;
        this.aliases = Set.of(aliases);
    }

    String code() {
        return code;
    }

    static Optional<FactoryLanguageChoice> fromCode(String value) {
        return Arrays.stream(values()).filter(choice -> choice.code.equals(value)).findFirst();
    }

    boolean matchesTarget(String value) {
        return code.equalsIgnoreCase(value) || aliases.contains(value.toLowerCase(Locale.ROOT));
    }

    static String label(String code) {
        return fromCode(code).orElseThrow().label.text();
    }

    static List<FactoryLanguageConfigService.Option> options() {
        return Arrays.stream(values())
                .map(choice -> new FactoryLanguageConfigService.Option(choice.code, choice.label.text())).toList();
    }
}
