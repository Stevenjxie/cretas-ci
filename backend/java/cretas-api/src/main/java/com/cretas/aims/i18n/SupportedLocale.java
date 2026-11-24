package com.cretas.aims.i18n;

import com.cretas.aims.exception.BusinessException;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class SupportedLocale {
    public static final String DEFAULT = "zh-CN";
    static final List<String> LANGUAGES = List.of(DEFAULT, "en-US", "it-IT");
    private static final Pattern LANGUAGE_RANGE = Pattern.compile(
            "([a-z]{2,8}(?:-[a-z0-9]{1,8})*)(?:[ \\t]*;[ \\t]*q=(0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?))?");

    private SupportedLocale() {
    }

    /** Returns the highest-weight supported language range, or null when the header has none. */
    public static String fromHeader(String header) {
        if (header == null) return null;
        String selected = null;
        double bestWeight = 0;
        for (String range : header.toLowerCase(Locale.ROOT).split(",")) {
            var matcher = LANGUAGE_RANGE.matcher(range.strip());
            if (!matcher.matches()) continue;
            String language = canonical(matcher.group(1));
            double weight = matcher.group(2) == null ? 1 : Double.parseDouble(matcher.group(2));
            if (language != null && weight > bestWeight) {
                selected = language;
                bestWeight = weight;
            }
        }
        return selected;
    }

    public static String factoryDefault(String value) {
        String language = canonical(value);
        return language != null ? language : DEFAULT;
    }

    public static String requireSupported(String value) {
        String language = canonical(value);
        if (language == null) {
            throw new BusinessException(400, "语言仅支持 " + String.join("、", LANGUAGES));
        }
        return language;
    }

    static String canonical(String value) {
        if (value == null) return null;
        String normalized = value.toLowerCase(Locale.ROOT);
        for (String language : LANGUAGES) {
            if (language.toLowerCase(Locale.ROOT).equals(normalized)) return language;
        }
        return null;
    }
}
