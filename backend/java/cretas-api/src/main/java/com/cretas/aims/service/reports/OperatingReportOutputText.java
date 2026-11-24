package com.cretas.aims.service.reports;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.SupportedLocale;

import java.util.regex.Pattern;

import static com.cretas.aims.service.reports.OperatingReportSnapshot.Metric;

/** Presentation of the canonical report snapshot, with business names kept as values. */
public final class OperatingReportOutputText {
    static final String BUNDLE = "operating-report";
    private static final Pattern DATE_RANGE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}) (?:至) (\\d{4}-\\d{2}-\\d{2})");
    private static final Pattern SOURCE_RANGE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.\\.(\\d{4}-\\d{2}-\\d{2})( province| POSTED-only)?");
    private static final Pattern AGING = Pattern.compile("as of (\\d{4}-\\d{2}-\\d{2}); outstanding balance by due date");
    private static final Pattern DYNAMIC_LABEL = Pattern.compile(
            "^(.+) (上一期间含税销售额|去年同期含税销售额|含税销售额|订单数|环比|同比|毛利|毛利率|公司自有批次可用余量（扣预留）|同口径批次数|存货价值)$");
    private static final Pattern NAMED_METRIC = Pattern.compile(
            "(?:salesperson|province|marginHigh|marginLow|profitHigh|profitLow|inventory)\\..+\\.[^.]+");
    private static final String STOCK_BASIS = "current company-owned available remainder after reservations; Java repeatable-read";

    private OperatingReportOutputText() { }

    public static String message(String language, String key, Object... args) {
        return OutputMessages.render(BUNDLE, language, key, args);
    }

    public static String filename(String language, Long reportId) {
        return message(language, "filename") + "-" + reportId;
    }

    static String known(String language, String canonical) {
        if (canonical == null || SupportedLocale.DEFAULT.equals(language)) return canonical;
        String key = "snapshot." + canonical;
        return OutputMessages.has(BUNDLE, language, key) ? message(language, key) : canonical;
    }

    static String action(OperatingReportSnapshot.Action action, String language) {
        return message(language, "action." + action.name());
    }

    static String reason(OperatingReportSnapshot.InsightKind kind, String language) {
        return message(language, "reason." + kind.name());
    }

    static String unit(String unit, String language) {
        if (unit == null) return "";
        if (SupportedLocale.DEFAULT.equals(language)) return unit;
        String key = "unit." + unit;
        return OutputMessages.has(BUNDLE, language, key) ? message(language, key) : unit;
    }

    static String metricLabel(Metric metric, String language) {
        String label = metric.label();
        if (label == null || SupportedLocale.DEFAULT.equals(language)) return label;
        var dynamic = DYNAMIC_LABEL.matcher(label);
        return isNamed(metric) && dynamic.matches()
                ? displayName(language, dynamic.group(1)) + " " + known(language, dynamic.group(2))
                : known(language, label);
    }

    static String businessName(Metric metric) {
        if (!isNamed(metric) || metric.label() == null) return null;
        var dynamic = DYNAMIC_LABEL.matcher(metric.label());
        if (!dynamic.matches()) return null;
        String name = dynamic.group(1);
        return name.codePoints().anyMatch(Character::isLetter) ? name : null;
    }

    private static String displayName(String language, String name) {
        return switch (name) {
            case "产品名称缺失", "地区名称缺失", "物料名称缺失", "业务员姓名缺失" -> known(language, name);
            default -> name;
        };
    }

    private static boolean isNamed(Metric metric) {
        return metric.id() != null && NAMED_METRIC.matcher(metric.id()).matches();
    }

    static String sectionBasis(OperatingReportSnapshot.Section section, String language) {
        String basis = section.basis();
        if (basis == null || SupportedLocale.DEFAULT.equals(language)) return basis;
        if ("income".equals(section.id())) {
            var dates = DATE_RANGE.matcher(basis);
            if (dates.find()) return message(language, "basis.income", dates.group(1), dates.group(2));
        }
        return java.util.Arrays.stream(basis.split("；(?=仅覆盖已统计到的产品)"))
                .map(part -> known(language, part)).collect(java.util.stream.Collectors.joining(message(language, "separator")));
    }

    static String sourceBasis(String basis, String language) {
        if (basis == null) return "";
        var range = SOURCE_RANGE.matcher(basis);
        if (range.matches()) {
            String suffix = range.group(3);
            String detail = suffix == null ? "" : message(language, " province".equals(suffix) ? "source.province" : "source.posted");
            return message(language, "sourceRange", range.group(1), range.group(2), detail);
        }
        var aging = AGING.matcher(basis);
        if (aging.matches()) return message(language, "sourceAging", aging.group(1));
        if (STOCK_BASIS.equals(basis)) return message(language, "source.stock");
        return basis;
    }
}
