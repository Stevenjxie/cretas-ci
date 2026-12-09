package com.cretas.aims.ai.grounding;

import com.cretas.aims.ai.grounding.FactoryNumberProvenance.NumberToken;

import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Tracks dimension evidence only for exact values the answer labels as weight or money. */
final class NumberSourceUnits {
    enum Kind { WEIGHT, MONEY, PERCENT, COUNT, BOX, OTHER, UNKNOWN }

    private static final String WEIGHT = "kgs?|斤|千克|公斤|吨|t|kilograms?|chilogramm[oi]|tonnes?|tonnellat[ae]";
    private static final String MONEY = "元|块钱|人民币|[¥￥€]|yuan|rmb|cny|euros?|eur";
    private static final String GAP = "[\\p{Zs}\\t*\u0060]*";
    private static final int UNIT_FLAGS = Pattern.CASE_INSENSITIVE;
    private static final Pattern SUFFIX = Pattern.compile(
            GAP + "(?:(?<weight>" + WEIGHT + ")|(?<money>" + MONEY + ")|(?<count>个)|(?<box>箱))(?!\\p{IsLatin})", UNIT_FLAGS);
    private static final Pattern PREFIX = Pattern.compile(
            "(?:(?<!\\p{IsLatin})(?:yuan|rmb|cny|euros?|eur)|人民币|[¥￥€])" + GAP + "$", UNIT_FLAGS);
    private static final Pattern COMPOUND = Pattern.compile(GAP + "(?:[/／]|每|(?:per|al|a)\\b)", UNIT_FLAGS);
    private static final Pattern COUNT_TIME = Pattern.compile(GAP + "(?:月|小时|工作日|星期|季度)");
    private static final Pattern WEIGHT_UNIT = Pattern.compile(WEIGHT, UNIT_FLAGS);
    private static final Pattern MONEY_UNIT = Pattern.compile(MONEY, UNIT_FLAGS);

    private final Map<BigDecimal, EnumSet<Kind>> exact = new TreeMap<>();
    private final List<NumberToken> expected = new ArrayList<>();
    private final Map<NumberToken, EnumSet<Kind>> rounded = new java.util.HashMap<>();
    private final Map<NumberToken, Kind> expectedKinds = new java.util.HashMap<>();

    static Kind answerKind(String answer, NumberToken token) {
        if (token.percent()) return Kind.PERCENT;
        Matcher suffix = SUFFIX.matcher(answer).region(token.end(), answer.length());
        Kind kind = Kind.UNKNOWN;
        int unitEnd = token.end();
        if (suffix.lookingAt()) {
            kind = suffix.group("weight") != null ? Kind.WEIGHT : suffix.group("money") != null ? Kind.MONEY
                    : suffix.group("count") != null ? Kind.COUNT : Kind.BOX;
            unitEnd = suffix.end();
            if (kind == Kind.COUNT && COUNT_TIME.matcher(answer).region(unitEnd, answer.length()).lookingAt()) {
                kind = Kind.UNKNOWN;
            }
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

    void expect(NumberToken token, Kind kind) {
        if (kind != Kind.UNKNOWN && kind != Kind.OTHER) {
            exact.computeIfAbsent(token.value(), ignored -> EnumSet.noneOf(Kind.class));
            expected.add(token);
            rounded.put(token, EnumSet.noneOf(Kind.class));
            expectedKinds.put(token, kind);
        }
    }

    boolean hasExpectations() {
        return !exact.isEmpty();
    }

    void record(BigDecimal value, Object field, Map<?, ?> row) {
        add(value, fieldKind(field, row));
    }

    private void add(BigDecimal value, Kind kind) {
        EnumSet<Kind> kinds = exact.get(value);
        if (kinds != null) kinds.add(kind);
        for (NumberToken token : expected) {
            if (FactoryNumberProvenance.match(token, Set.of(value)) != null) rounded.get(token).add(kind);
        }
    }

    void recordText(BigDecimal value, NumberToken token, String text, Object field, Map<?, ?> row) {
        EnumSet<Kind> kinds = exact.get(value);
        if (kinds == null && expected.stream().noneMatch(t -> FactoryNumberProvenance.match(t, Set.of(value)) != null)) return;
        if (text.strip().equals(token.raw())) {
            add(value, fieldKind(field, row));
            return;
        }
        // A scalar such as "38 kg" can confirm its structured field's dimension.
        // Prose, or a display whose field disagrees with the text, stays ambiguous.
        Kind kind = Kind.UNKNOWN;
        if (field == null) kind = answerKind(text, token);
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
        add(value, kind);
    }

    void recordLength(BigDecimal length) {
        add(length, Kind.OTHER);
        for (NumberToken token : expected) {
            if (expectedKinds.get(token) == Kind.COUNT
                    && FactoryNumberProvenance.match(token, Set.of(length)) != null) {
                rounded.get(token).add(Kind.COUNT);
            }
        }
    }

    boolean hasExactMatch(BigDecimal value) {
        EnumSet<Kind> kinds = exact.get(value);
        return kinds != null && !kinds.isEmpty();
    }

    boolean conflicts(NumberToken token, Kind written) {
        EnumSet<Kind> kinds = rounded.get(token);
        if (kinds == null || kinds.contains(Kind.UNKNOWN) || kinds.contains(written)) return false;
        return kinds.stream().anyMatch(k -> k != Kind.OTHER && k != Kind.UNKNOWN);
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
        if (key.endsWith("count")) return Kind.COUNT;
        if (key.endsWith("percent") || key.endsWith("percentage")) return Kind.PERCENT;
        if (key.endsWith("ratio")) return Kind.UNKNOWN;
        return Kind.UNKNOWN;
    }

    private static Kind unitKind(Object unit) {
        if (!(unit instanceof String text)) return Kind.UNKNOWN;
        String value = text.strip();
        if (WEIGHT_UNIT.matcher(value).matches()) return Kind.WEIGHT;
        if (MONEY_UNIT.matcher(value).matches()) return Kind.MONEY;
        if (value.equals("个")) return Kind.COUNT;
        if (value.equals("箱")) return Kind.BOX;
        if (value.equals("%") || value.equals("％")) return Kind.PERCENT;
        return Kind.UNKNOWN;
    }
}
