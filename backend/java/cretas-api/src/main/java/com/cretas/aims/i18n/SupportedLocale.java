package com.cretas.aims.i18n;

import com.cretas.aims.exception.BusinessException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

public final class SupportedLocale {
    private static final JsonNode MANIFEST = readJson("locales.json");
    private static final Map<String, JsonNode> LOCALES = locales();
    public static final String DEFAULT = MANIFEST.required("defaultLocale").asText();
    static final List<String> LANGUAGES = List.copyOf(LOCALES.keySet());
    private static final Pattern LANGUAGE_RANGE = Pattern.compile(
            "([a-z]{2,8}(?:-[a-z0-9]{1,8})*)(?:[ \\t]*;[ \\t]*q=(0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?))?");

    private SupportedLocale() {
    }

    static JsonNode readJson(String file) {
        try (InputStream source = SupportedLocale.class.getResourceAsStream("/i18n/" + file)) {
            if (source == null) throw new IllegalStateException("Missing i18n resource: " + file);
            return new ObjectMapper().readTree(source);
        } catch (IOException e) {
            throw new IllegalStateException("Invalid i18n resource: " + file, e);
        }
    }

    private static Map<String, JsonNode> locales() {
        Map<String, JsonNode> entries = new LinkedHashMap<>();
        for (JsonNode locale : MANIFEST.required("locales")) {
            entries.put(locale.required("code").asText(), locale);
        }
        return entries;
    }

    public static List<String> languages() {
        return LANGUAGES;
    }

    static String modelName(String language) {
        return LOCALES.get(factoryDefault(language)).required("modelName").asText();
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
            throw new BusinessException(400, ErrorMessages.text("locale.unsupported", "languages", String.join(ErrorMessages.text("locale.separator"), LANGUAGES)));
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
