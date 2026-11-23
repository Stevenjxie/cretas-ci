package com.cretas.aims.ai.grounding;

import com.cretas.aims.ai.grounding.FactoryNumberProvenance.NumberToken;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Tracks dimension evidence only for exact values the answer labels as weight or money. */
final class NumberSourceUnits {
    enum Kind { WEIGHT, MONEY, OTHER, UNKNOWN }

    private static final String WEIGHT = "kg|千克|公斤|吨|t|kilograms?|chilogramm[oi]|tonnes?|tonnellat[ae]";
    private static final String MONEY = "元|人民币|[¥￥€]|yuan|rmb|cny|euros?|eur";
    private static final String GAP = "[\\p{Zs}\\t*\u0060]*";
    private static final int UNIT_FLAGS = Pattern.CASE_INSENSITIVE;
    private static final Pattern SUFFIX = Pattern.compile(
            GAP + "(?:(?<weight>" + WEIGHT + ")|(?<money>" + MONEY + "))(?!\\p{IsLatin})", UNIT_FLAGS);
    private static final Pattern PREFIX = Pattern.compile(
            "(?:(?<!\\p{IsLatin})(?:yuan|rmb|cny|euros?|eur)|人民币|[¥￥€])" + GAP + "$", UNIT_FLAGS);
    private static final Pattern COMPOUND = Pattern.compile(GAP + "(?:[/／]|每|(?:per|al|a)\\b)", UNIT_FLAGS);
    private static final Pattern WEIGHT_UNIT = Pattern.compile(WEIGHT, UNIT_FLAGS);
    private static final Pattern MONEY_UNIT = Pattern.compile(MONEY, UNIT_FLAGS);

    private final Map<BigDecimal, EnumSet<Kind>> exact = new TreeMap<>();

    static Kind answerKind(String answer, NumberToken token) {
        if (token.percent()) return Kind.OTHER;
        Matcher suffix = SUFFIX.matcher(answer).region(token.end(), answer.length());
        Kind kind = Kind.UNKNOWN;
        int unitEnd = token.end();
        if (suffix.lookingAt()) {
            kind = suffix.group("weight") != null ? Kind.WEIGHT : Kind.MONEY;
            unitEnd = suffix.end();
        }
        // Limit prefix matching to the area immediately around the number.
        int from = Math.max(0, token.start() - 24);
        Matcher prefix = PREFIX.matcher(answer).region(from, token.start()).useTransparentBounds(true);
        boolean hasCurrencyPrefix = prefix.find() && prefix.end() == token.start();
        if (kind == Kind.WEIGHT && hasCurrencyPrefix
                || COMPOUND.matcher(answer).region(unitEnd, answer.length()).lookingAt()) {
            return Kind.UNKNOWN;
        }
        return hasCurrencyPrefix ? Kind.MONEY : kind;
    }

    void expect(BigDecimal value, Kind kind) {
        if (kind == Kind.WEIGHT || kind == Kind.MONEY) {
            exact.computeIfAbsent(value, ignored -> EnumSet.noneOf(Kind.class));
        }
    }

    boolean hasExpectations() {
        return !exact.isEmpty();
    }

    void record(BigDecimal value, Object field, Map<?, ?> row) {
        EnumSet<Kind> kinds = exact.get(value);
        if (kinds != null) kinds.add(fieldKind(field, row));
    }

    void recordText(BigDecimal value, NumberToken token, String text, Object field, Map<?, ?> row) {
        EnumSet<Kind> kinds = exact.get(value);
        if (kinds == null) return;
        if (text.strip().equals(token.raw())) {
            kinds.add(fieldKind(field, row));
            return;
        }
        // A scalar such as "38 kg" can confirm its structured field's dimension.
        // Prose, or a display whose field disagrees with the text, stays ambiguous.
        Kind kind = Kind.UNKNOWN;
        if (!token.percent() && field instanceof String name && text.substring(0, token.start()).isBlank()) {
            if (name.endsWith("Display")) name = name.substring(0, name.length() - "Display".length());
            Kind named = fieldKind(name, row);
            if (named == Kind.WEIGHT || named == Kind.MONEY) {
                Matcher suffix = SUFFIX.matcher(text).region(token.end(), text.length());
                if (suffix.lookingAt() && text.substring(suffix.end()).isBlank()
                        && unitKind(suffix.group().strip()) == named) {
                    kind = named;
                }
            }
        }
        kinds.add(kind);
    }

    void recordLength(BigDecimal length) {
        EnumSet<Kind> kinds = exact.get(length);
        if (kinds != null) kinds.add(Kind.OTHER);
    }

    boolean hasExactMatch(BigDecimal value) {
        EnumSet<Kind> kinds = exact.get(value);
        return kinds != null && !kinds.isEmpty();
    }

    boolean conflicts(BigDecimal value, Kind written) {
        EnumSet<Kind> kinds = exact.get(value);
        if (kinds == null || kinds.contains(Kind.UNKNOWN) || kinds.contains(written)) return false;
        return written == Kind.WEIGHT && kinds.contains(Kind.MONEY)
                || written == Kind.MONEY && kinds.contains(Kind.WEIGHT);
    }

    private static Kind fieldKind(Object field, Map<?, ?> row) {
        if (!(field instanceof String name)) return Kind.UNKNOWN;
        String key = name.toLowerCase(Locale.ROOT).replace("_", "");
        if (key.endsWith("margin") || key.endsWith("rate") && !key.endsWith("hourlyrate")) return Kind.UNKNOWN;
        Kind named = kindByName(key);
        Object fieldUnit = row.get(name + "Unit");
        if (!hasUnit(fieldUnit)) fieldUnit = row.get(name + "_unit");
        boolean amount = key.endsWith("amount");
        if (amount && !hasUnit(fieldUnit)) {
            String stem = name.substring(0, name.length() - "amount".length());
            fieldUnit = stem.endsWith("_") ? row.get(stem + "unit") : row.get(stem + "Unit");
            if (!hasUnit(fieldUnit) && key.equals("excessamount") && row.containsKey("usageAmount")) {
                fieldUnit = row.get("usageUnit");
            }
        }
        if (hasUnit(fieldUnit)) {
            Kind explicit = unitKind(fieldUnit);
            return named == Kind.UNKNOWN || named == Kind.OTHER || named == explicit ? explicit : Kind.UNKNOWN;
        }
        if (key.endsWith("quantity") || key.endsWith("qty")) {
            Object quantityUnit = row.get("quantityUnit");
            return unitKind(hasUnit(quantityUnit) ? quantityUnit : row.get("unit"));
        }
        Object rowUnit = row.get("unit");
        if (amount && hasUnit(rowUnit) && !(key.equals("totalamount") && row.containsKey("quantity"))) {
            // Shipment rows use 'unit' for quantity and have a separate monetary totalAmount.
            Kind unit = unitKind(rowUnit);
            if (unit != Kind.MONEY) return Kind.UNKNOWN;
        }
        if (key.equals("value") || key.equals("measurement") || key.equals("reading")) {
            return unitKind(rowUnit);
        }
        return named;
    }

    private static boolean hasUnit(Object unit) {
        return unit instanceof String value && !value.isBlank();
    }

    private static Kind kindByName(String key) {
        if (key.endsWith("weight") || key.endsWith("weightkg") || key.endsWith("weightton")
                || key.endsWith("weighttons")) return Kind.WEIGHT;
        if (key.endsWith("price") || key.endsWith("hourlyrate")) return Kind.MONEY;
        if (key.endsWith("amount") || key.endsWith("amountyuan") || key.endsWith("amountrmb")
                || key.endsWith("revenue") || key.endsWith("profit") || key.endsWith("cost")) return Kind.MONEY;
        if (key.endsWith("count") || key.endsWith("ratio") || key.endsWith("percent")
                || key.endsWith("percentage")) return Kind.OTHER;
        return Kind.UNKNOWN;
    }

    private static Kind unitKind(Object unit) {
        if (!(unit instanceof String text)) return Kind.UNKNOWN;
        String value = text.strip();
        if (WEIGHT_UNIT.matcher(value).matches()) return Kind.WEIGHT;
        if (MONEY_UNIT.matcher(value).matches()) return Kind.MONEY;
        return Kind.UNKNOWN;
    }
}
