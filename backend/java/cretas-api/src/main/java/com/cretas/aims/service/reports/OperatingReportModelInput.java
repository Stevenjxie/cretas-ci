package com.cretas.aims.service.reports;

import com.cretas.aims.service.reports.OperatingReportSnapshot.Metric;
import com.cretas.aims.service.reports.OperatingReportSnapshot.Section;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the model reads: the same figures as the saved report, bounded in size (B770).
 * A factory with 60 materials produced a 26k-token prompt; the local 27B has a 16k window and
 * reads about 110 tokens a second, so the report could never finish. Per-item rows are cut to the
 * leading ones and the cut is stated ({@code rowsNotShown}); factory totals are always kept.
 * Metrics carry short ids (m1, m2, ...) because stored ids reach 62 characters and one miscopied
 * character voids a conclusion; {@code ids} maps them back. The saved and displayed report is not touched.
 */
record OperatingReportModelInput(OperatingReportSnapshot snapshot, String json, boolean partial, Map<String, String> ids) {
    static final int MAX_CHARS = 10_000;
    private static final int[] ROWS = {8, 5, 3, 2, 1};
    private static final int MISSING_COST_ROWS = 2;

    static OperatingReportModelInput of(OperatingReportSnapshot full, ObjectMapper mapper) {
        OperatingReportModelInput result = null;
        for (int rows : ROWS) {
            result = limited(full, rows, mapper);
            if (result.json().length() <= MAX_CHARS) return result;
        }
        return result;
    }

    private static OperatingReportModelInput limited(OperatingReportSnapshot full, int rows, ObjectMapper mapper) {
        Set<String> materials = leadingMaterials(full, rows);
        List<Section> sections = new ArrayList<>();
        List<Map<String, Object>> out = new ArrayList<>();
        boolean partial = false;
        Map<String, String> shortIds = new LinkedHashMap<>();
        for (Section section : full.sections()) {
            Set<String> all = new LinkedHashSet<>();
            section.metrics().forEach(metric -> { if (row(metric) != null) all.add(row(metric)); });
            Set<String> kept = section.id().startsWith("inventory") ? materials
                    : new HashSet<>(all.stream().limit(rows).toList());
            List<Metric> metrics = section.metrics().stream()
                    .filter(metric -> row(metric) == null || kept.contains(row(metric)))
                    .map(metric -> metric.withDetail(null)).toList();
            long hidden = all.stream().filter(key -> !kept.contains(key)).count();
            sections.add(new Section(section.id(), section.title(), section.priceSensitive(), section.basis(), metrics));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("title", section.title());
            item.put("basis", section.basis());
            if (hidden > 0) {
                partial = true;
                item.put("rowsNotShown", hidden);
            }
            item.put("metrics", metrics.stream().map(metric -> compact(metric,
                    shortIds.computeIfAbsent(metric.id(), id -> "m" + (shortIds.size() + 1)))).toList());
            out.add(item);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("reportType", full.reportType());
        root.put("periodStart", full.periodStart());
        root.put("periodEnd", full.periodEnd());
        root.put("sections", out);
        try {
            return new OperatingReportModelInput(full.withSections(sections), mapper.writeValueAsString(root), partial,
                    shortIds.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getValue, Map.Entry::getKey)));
        } catch (Exception failure) {
            throw new IllegalStateException("Operating report encoding failed");
        }
    }

    /** Both inventory sections show the same materials: a few with no confirmed value, then the most valuable. */
    private static Set<String> leadingMaterials(OperatingReportSnapshot full, int rows) {
        List<Metric> values = full.sections().stream().filter(section -> "inventoryValue".equals(section.id()))
                .flatMap(section -> section.metrics().stream()).filter(metric -> row(metric) != null).toList();
        Set<String> result = new LinkedHashSet<>();
        values.stream().filter(metric -> metric.value() == null).limit(Math.min(MISSING_COST_ROWS, rows - 1))
                .forEach(metric -> result.add(row(metric)));
        values.stream().sorted(Comparator.comparing(Metric::value, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(OperatingReportModelInput::row).filter(key -> !result.contains(key))
                .limit(rows - result.size()).toList().forEach(result::add);
        if (values.isEmpty()) { // Quantities without a value section: keep their own order.
            full.sections().stream().filter(section -> "inventory".equals(section.id()))
                    .flatMap(section -> section.metrics().stream()).map(OperatingReportModelInput::row)
                    .filter(java.util.Objects::nonNull).distinct().limit(rows).forEach(result::add);
        }
        return result;
    }

    /** {@code inventory.<material>.value} belongs to row {@code inventory.<material>}; {@code sales.taxed} is a total (null). */
    private static String row(Metric metric) {
        int dot = metric.id().lastIndexOf('.');
        return dot > 0 && metric.id().indexOf('.') < dot ? metric.id().substring(0, dot) : null;
    }

    /** Figures are copied unrounded: redaction of protected costs compares exact values. */
    private static Map<String, Object> compact(Metric metric, String shortId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", shortId);
        result.put("label", metric.label());
        result.put("value", metric.value()); // Null stays visible: the prompt forbids null placeholders.
        result.put("unit", metric.unit());
        if (metric.previousValue() != null) result.put("previousValue", metric.previousValue());
        if (metric.missingReason() != null) result.put("missingReason", metric.missingReason());
        if (metric.coverage() != null) result.put("coverage", metric.coverage());
        return result;
    }
}
