package com.cretas.aims.i18n;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Output language for user-visible narrative. Structured fields stay in their original contract. */
public final class AiOutputLanguage {
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern MARKDOWN = Pattern.compile("\\*\\*|\\x60|(?m)^\\s*(?:#{1,6}|\\*)\\s");
    private static final Pattern ENGLISH = Pattern.compile(
            "\\b(?:the|and|by|for|from|is|was|of|with|check|batch|cost|increased|decreased|input"
                    + "|output|packaging|production|quantity|revenue|yield)\\b");
    private static final Pattern ITALIAN = Pattern.compile(
            "\\b(?:il|lo|la|le|gli|di|del|della|per|con|sono|dei|dal|controlla|costo|lotto"
                    + "|confezionamento|produzione|resa|fatturato|quantità|aumento|calo)\\b|(?<!\\p{L})è(?!\\p{L})");
    static final Map<String, Set<String>> DISALLOWED_TERMS = Map.of(
            "en-US", Set.of("job order", "ordine di lavoro"),
            "it-IT", Set.of("production step", "passo di produzione", "work order", "ordine di lavoro",
                    "production yield", "tasso di rendimento", "revenue", "gross margin",
                    "accounts receivable", "conti da ricevere"));
    private static final Map<String, Pattern> NONSTANDARD = DISALLOWED_TERMS.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, entry -> Pattern.compile(
                    "(?<![\\p{L}\\p{N}_])(?:" + entry.getValue().stream().map(Pattern::quote)
                            .collect(Collectors.joining("|")) + ")(?![\\p{L}\\p{N}_])")));
    private static final Pattern ITALIAN_DECIMAL = Pattern.compile(
            "(?<![\\p{L}\\d])(?:\\d{1,3}(?:\\.\\d{3})+|\\d+),\\d+(?![\\p{L}\\d])");

    private AiOutputLanguage() { }

    public static boolean foreign(String language) {
        return "en-US".equals(language) || "it-IT".equals(language);
    }

    public static String choose(String language, String chinese, String english, String italian) {
        return switch (language) {
            case "en-US" -> english;
            case "it-IT" -> italian;
            default -> chinese;
        };
    }

    public static String instructions(String language) {
        String name = "it-IT".equals(language) ? "Italian" : "English";
        String terms = "it-IT".equals(language)
                ? "Use fase di produzione for 工序, ordine di produzione for 工单, "
                    + "resa di produzione for 出成率, fatturato for 营业额 and crediti verso clienti for 应收账款."
                : "Use production step for 工序, work order for 工单, production yield for 出成率, "
                    + "revenue for 营业额 and accounts receivable for 应收账款.";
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
        long english = ENGLISH.matcher(prose).results().count();
        long italian = ITALIAN.matcher(prose).results().count();
        boolean expectedLanguage = "it-IT".equals(language) ? italian > english : english > italian;
        return expectedLanguage && !NONSTANDARD.get(language).matcher(prose).find();
    }

    public static String unavailable(String language) {
        return switch (language) {
            case "en-US" -> "A verified answer in English is unavailable. Please try again.";
            case "it-IT" -> "Non è disponibile una risposta verificata in italiano. Riprova.";
            default -> "AI 回答暂不可用，请稍后重试。";
        };
    }

    public static String generating(String language, String defaultMessage) {
        return switch (language) {
            case "en-US" -> "Preparing the answer…";
            case "it-IT" -> "Preparazione della risposta…";
            default -> defaultMessage;
        };
    }

    public static String egressRefused(String language, String defaultMessage) {
        return switch (language) {
            case "en-US" -> "This request contains information that could not be anonymized. Try rephrasing it or use the search screen.";
            case "it-IT" -> "La richiesta contiene informazioni che non è stato possibile anonimizzare. Riformulala o usa la ricerca.";
            default -> defaultMessage;
        };
    }

    /** Supply locale-neutral decimals to the existing numeric provenance check. */
    public static String numbersForProvenance(String text, String language) {
        if (!"it-IT".equals(language)) return text;
        return ITALIAN_DECIMAL.matcher(text).replaceAll(match -> match.group().replace(".", "").replace(',', '.'));
    }
}
