package com.cretas.aims.i18n;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fixed error/hint text catalogs, with matching UTF-8 properties for each supported language.
 * Placeholders are {@code {name}}, filled by name (never positional, never machine-translated).
 *
 * <p>Language comes from {@link RequestLocaleContext}; with nothing bound (async/scheduled work,
 * early filters) the result is zh-CN, i.e. the text the system always produced.
 */
public final class ErrorMessages {
    private static final Logger log = LoggerFactory.getLogger(ErrorMessages.class);
    private static final Map<String, Properties> CATALOGS = new ConcurrentHashMap<>();
    private static final List<String> CATALOG_NAMES = List.of("errors", "workflow_bom");

    private ErrorMessages() {
    }

    /** Text in the language of the current request, falling back to zh-CN when none is bound. */
    public static String text(String key, String... params) {
        return textIn(RequestLocaleContext.currentLanguage(), key, params);
    }

    /** Unrecognized roles must never expose an internal identifier in a denial. */
    public static String roleLabel(String role) {
        String language = RequestLocaleContext.currentLanguage();
        String key = "guard.roleLabel." + role.trim().toLowerCase(Locale.ROOT);
        String label = template(language, key);
        return label == null || label.isBlank() ? textIn(language, "guard.roleLabel.unknown") : label;
    }

    /** Choose one language for a rejection before writing its header, message and optional hints. */
    public static String rejectionLanguage(String requested, String... keys) {
        String language = SupportedLocale.factoryDefault(requested);
        if (SupportedLocale.DEFAULT.equals(language)) return language;
        try {
            for (String key : keys) {
                String translation = template(language, key);
                if (translation == null || translation.isBlank()) {
                    log.warn("Missing rejection text {} for {}; using {}", key, language, SupportedLocale.DEFAULT);
                    return SupportedLocale.DEFAULT;
                }
            }
            return language;
        } catch (RuntimeException unavailable) {
            log.warn("Rejection catalog {} unavailable ({}); using {}",
                    language, unavailable.getClass().getSimpleName(), SupportedLocale.DEFAULT);
            return SupportedLocale.DEFAULT;
        }
    }

    /** {@code params} are name/value pairs: {@code text("k", "name", "x", "count", "3")}. */
    public static String textIn(String language, String key, String... params) {
        if (params.length % 2 != 0) {
            throw new IllegalArgumentException("params must be name/value pairs: " + key);
        }
        String template = catalog(SupportedLocale.factoryDefault(language)).getProperty(key);
        if (template == null) {
            // A key missing from a non-default catalog must not leak a raw key to the user;
            // the contract test makes this unreachable in a green build.
            template = catalog(SupportedLocale.DEFAULT).getProperty(key);
        }
        if (template == null) {
            throw new IllegalArgumentException("Unknown error message key: " + key);
        }
        StringBuilder out = new StringBuilder(template);
        for (int i = 0; i < params.length; i += 2) {
            String placeholder = "{" + params[i] + "}";
            String value = params[i + 1] == null ? "" : params[i + 1];
            int at = out.indexOf(placeholder);
            while (at >= 0) {
                out.replace(at, at + placeholder.length(), value);
                at = out.indexOf(placeholder, at + value.length());
            }
        }
        return out.toString();
    }

    static Set<String> keys(String language) {
        return new TreeSet<>(catalog(language).stringPropertyNames());
    }

    static String template(String language, String key) {
        return catalog(language).getProperty(key);
    }

    private static Properties catalog(String language) {
        return CATALOGS.computeIfAbsent(language, ErrorMessages::load);
    }

    private static Properties load(String language) {
        Properties catalog = new Properties();
        for (String name : CATALOG_NAMES) {
            String path = "i18n/errors/" + name + "_" + language + ".properties";
            for (var entry : readCatalog(path).entrySet()) {
                if (catalog.putIfAbsent(entry.getKey(), entry.getValue()) != null) {
                    throw new IllegalStateException("Duplicate error message key in " + path + ": " + entry.getKey());
                }
            }
        }
        return catalog;
    }

    private static Properties readCatalog(String path) {
        try (InputStream in = ErrorMessages.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("Missing error message catalog: " + path);
            Properties properties = new Properties();
            properties.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            return properties;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
