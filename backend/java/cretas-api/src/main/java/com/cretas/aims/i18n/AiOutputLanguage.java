package com.cretas.aims.i18n;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Output language for user-visible narrative. Structured fields stay in their original contract. */
public final class AiOutputLanguage {
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern MARKDOWN = Pattern.compile("\\*\\*|\\x60|(?m)^\\s*(?:#{1,6}|\\*)\\s");
    private static final Map<String, JsonNode> PROFILES = SupportedLocale.LANGUAGES.stream()
            .collect(Collectors.toUnmodifiableMap(language -> language,
                    language -> SupportedLocale.readJson("ai_output_" + language + ".json")));
    private static final Map<String, Pattern> LANGUAGE_WORDS = PROFILES.entrySet().stream()
            .filter(entry -> foreign(entry.getKey()))
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                    entry -> Pattern.compile(entry.getValue().required("javaWordPattern").asText())));
    static final Map<String, Set<String>> DISALLOWED_TERMS = disallowedTerms();
    private static final Map<String, Pattern> NONSTANDARD = DISALLOWED_TERMS.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> Pattern.compile(
                    "(?<![\\p{L}\\p{N}_])(?:" + entry.getValue().stream().map(Pattern::quote)
                            .collect(Collectors.joining("|")) + ")(?![\\p{L}\\p{N}_])")));
    private static final Pattern ITALIAN_DECIMAL = Pattern.compile(
            "(?<![\\p{L}\\d])(?:\\d{1,3}(?:\\.\\d{3})+|\\d+),\\d+(?![\\p{L}\\d])");

    private AiOutputLanguage() { }

    private static Map<String, Set<String>> disallowedTerms() {
        Map<String, Set<String>> terms = new HashMap<>();
        SupportedLocale.readJson("ai_output_glossary.json").forEach(term ->
                term.path("disallowed").fields().forEachRemaining(locale ->
                        locale.getValue().forEach(alias -> terms.computeIfAbsent(locale.getKey(), key -> new HashSet<>())
                                .add(alias.asText()))));
        return terms;
    }

    public static boolean foreign(String language) {
        return !SupportedLocale.DEFAULT.equals(SupportedLocale.factoryDefault(language));
    }

    public static String instructions(String language) {
        String name = SupportedLocale.modelName(language);
        String terms = foreign(language) ? message(language, "terms") : "";
        return "Write user-facing prose in " + name + " (" + language + "). This language rule overrides "
                + "conflicting language and prose formatting instructions. Preserve JSON keys, codes, placeholders, "
                + "names, verified values, and units. Lead with the conclusion and use plain sentences without Markdown. "
                + terms;
    }

    public static String prompt(String base, String language) {
        return foreign(language) ? base + "\n\n" + instructions(language) : base;
    }

    public static boolean valid(String text, String language) {
        if (!foreign(language)) return true;
        if (text == null || text.isBlank() || MARKDOWN.matcher(text).find()) return false;
        String prose = text.replaceAll("\\{\\{[^{}]+}}", "").toLowerCase(Locale.ROOT);
        long letters = prose.codePoints().filter(Character::isLetter).count();
        long han = HAN.matcher(prose).results().count();
        if (letters == 0 || han * 20 > letters) return false;
        String code = SupportedLocale.factoryDefault(language);
        long matches = LANGUAGE_WORDS.get(code).matcher(prose).results().count();
        boolean expectedLanguage = matches > 0 && LANGUAGE_WORDS.entrySet().stream()
                .filter(entry -> !code.equals(entry.getKey()))
                .noneMatch(entry -> entry.getValue().matcher(prose).results().count() >= matches);
        Pattern disallowed = NONSTANDARD.get(code);
        return expectedLanguage && (disallowed == null || !disallowed.matcher(prose).find());
    }

    public static String degradedNotice(String language) {
        return message(language, "degradedNotice");
    }

    public static String unavailable(String language) {
        return message(language, "unavailable");
    }

    public static String generating(String language, String defaultMessage) {
        return foreign(language) ? message(language, "generating") : defaultMessage;
    }

    public static String egressRefused(String language, String defaultMessage) {
        return foreign(language) ? message(language, "egressRefused") : defaultMessage;
    }

    private static String message(String language, String key) {
        return OutputMessages.renderInLanguage("ai-output", SupportedLocale.factoryDefault(language), key);
    }

    /** Supply locale-neutral decimals to the existing numeric provenance check. */
    public static String numbersForProvenance(String text, String language) {
        if (!",".equals(PROFILES.get(SupportedLocale.factoryDefault(language)).required("decimalSeparator").asText())) return text;
        return ITALIAN_DECIMAL.matcher(text).replaceAll(match -> match.group().replace(".", "").replace(',', '.'));
    }
}
