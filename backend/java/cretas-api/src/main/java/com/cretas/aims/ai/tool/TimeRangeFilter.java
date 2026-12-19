package com.cretas.aims.ai.tool;

import com.cretas.aims.util.DateRangeUtils;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.SupportedLocale;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Month;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.format.TextStyle;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 用户在对话里说的时间 (「上个月」「昨天」) 有没有真的用在查询上 —— 用了要说按什么时间查的, 没用要说出来。
 *
 * <p>S6 验收 2026-11-03: 「查询上个月的销售订单」返回全部 538 条, 「查询昨天的质检记录」返回全部 6 条 ——
 * 预处理把时间归一成 startDate/endDate 放进了参数, 可 order_list / quality_check_query 根本不读日期,
 * shipment_query 读的是 dateFrom/dateTo。时间被静默丢掉, 回复看起来像按时间查过。
 *
 * <p>机制 (与 {@link StatusFilter} 同一处调用):
 * <ul>
 *   <li>{@code ToolDispatchService} 把句子里的时间放进 startDate/endDate 时, 同时打上 {@link #SAID} 标记;</li>
 *   <li>工具在 schema 里声明 startDate/endDate 属性 = 它按这两个参数过滤 (声明了就必须真的过滤);</li>
 *   <li>执行后: 声明了 → 结果记 {@link #APPLIED}; 没声明 → 结果记 {@link #NOT_APPLIED},
 *       回复开头明说「不能按时间筛选, 以下是全部时间的结果」, ⛔ 不静默。</li>
 *   <li>单日工具必须回报实际筛过的日期，且与用户所说的日期一致，才视为已应用。</li>
 * </ul>
 */
public final class TimeRangeFilter {

    /** 参数标记: 用户原话所指的日期范围 (值为 "from~to"，单日的起止相同)。 */
    public static final String SAID = "timeRangeFromSentence";
    /** 结果标记: 按这个时间范围查的 {from, to}。 */
    public static final String APPLIED = "appliedTimeRange";
    /** 结果标记: 用户说了时间, 但这个工具不能按时间筛 {from, to}。 */
    public static final String NOT_APPLIED = "timeRangeNotApplied";
    /**
     * schema 顶层: {@code "none"} = 声明了 startDate/endDate 但并不按它们过滤 (如库存报表是当前时点快照)。
     * 快照移除句子日期并说明限制，月度报表按声明粒度投影日期并核对实际返回的期间。
     */
    public static final String MODE = "x-time-range";
    /** 整月区间，工具用 startYear/startMonth/endYear/endMonth 接收并返回实际期间。 */
    public static final String MONTH_RANGE = "month-range";
    /** 月末快照，工具用 year/month 接收并返回实际报表月。 */
    public static final String MONTH_END = "month-end";
    /** MODE 值: 工具使用独立的单日参数，执行后显式回报实际应用的日期。 */
    public static final String SINGLE_DAY = "single-day";
    /** schema 顶层: 不能按时间查时的说明 (替换通用措辞), 如「库存报表是当前时点的库存, 不能按过去的时间查」。 */
    public static final String NOTICE = "x-time-range-notice";
    /**
     * schema 顶层: 对话里没说时间时默认查最近 N 天 (Steve 2026-11-12 口径 1: 「看看待发货的订单」= 最近 7 天,
     * 回复写明)。只给列表型、真按 startDate/endDate 过滤的工具声明; 由 ToolDispatchService 的只读参数合并补上。
     */
    public static final String DEFAULT_RECENT_DAYS = "x-default-recent-days";

    /** 参数标记: startDate/endDate 是对话默认补的「最近 N 天」, 不是用户说的; 工具 0 条时可放宽。 */
    public static final String DEFAULT_WINDOW = "defaultTimeWindow";

    private TimeRangeFilter() {
    }

    /** 原话里有没有时间说法 (故意宽: 宁可保留提示也不吞掉用户真说了的时间)。 */
    private static final java.util.regex.Pattern TIME_WORDS = java.util.regex.Pattern.compile(
            "[0-9０-９]|[今昨明周月年季天日号刚]|最近|近期|早上|上午|下午|晚上|前天|后天|当月|本月");

    private static final String YEAR_PREFIX = "(?:\\d{4}\\h*年|今年|本年|去年|明年)\\h*";
    private static final String CHINESE_DAY_SUFFIX = "(?:\\h*[日号]|(?=\\h*(?:的|[，,。？?；;]|$)))";
    private static final String CALENDAR_DAY = "(?:\\d{4}-\\d{1,2}-\\d{1,2}|\\d{4}/\\d{1,2}/\\d{1,2}|"
            + "(?:" + YEAR_PREFIX + ")?\\d{1,2}\\h*月\\h*\\d{1,2}" + CHINESE_DAY_SUFFIX + ")";
    private static final String JOIN = "(?:至(?!今)|到|[~—–-])";
    private static final Pattern CALENDAR_RANGE = Pattern.compile(
            "(?<![\\d/-])(" + CALENDAR_DAY + ")\\h*" + JOIN + "\\h*("
                    + CALENDAR_DAY + "|\\d{1,2}\\h*[日号])(?![\\d/-])");
    private static final Pattern SINGLE_CALENDAR_DAY = Pattern.compile("(?<![\\d/-])" + CALENDAR_DAY + "(?![\\d/-])");
    private static final Pattern CALENDAR_MONTH = Pattern.compile(
            "(?<![\\d/-])(\\d{4})(?:\\h*年\\h*(\\d{1,2})\\h*月(?:份)?+|[-/](\\d{1,2}))"
                    + "(?![\\d/-]|\\h*(?:\\d|[一二两三四五六七八九十廿]+\\h*[日号]))");
    private static final Pattern CALENDAR_MONTH_RANGE = Pattern.compile(
            CALENDAR_MONTH.pattern() + "\\h*" + JOIN + "\\h*(?:" + CALENDAR_MONTH.pattern()
                    + "|(\\d{1,2})\\h*月(?:份)?+(?![\\d/-]|\\h*(?:\\d|[一二两三四五六七八九十廿]+\\h*[日号])))");
    private static final Pattern RANGE_AFTER = Pattern.compile("^\\h*(?:" + JOIN + "|以来|至今|之前|以前|以后|之后|起|[、和与]\\h*\\d)");
    private static final Pattern RANGE_BEFORE = Pattern.compile("(?:" + JOIN + ")\\h*$");
    private static final Pattern CHINESE_DAY = Pattern.compile(
            "(?:(\\d{4})年|(今年|本年|去年|明年))?(\\d{1,2})月(\\d{1,2})[日号]?");
    private static final Pattern MONTH_WITH_UNPARSED_DAY = Pattern.compile("\\d{1,2}\\h*月\\h*\\d");
    private static final Pattern ORDER_TIME_HINT = Pattern.compile(
            "[0-9一二两三四五六七八九十廿]+\\h*(?:年|月|日|号|天|周|季|个工作日)|(?<![A-Za-z0-9/_-])\\d{4}[-/]"
                    + "|(?:上|本|这|下|前|后)(?:一|个)?(?:季|星期|礼拜|周|年度)|今年|去年|前年|明年|本年|跨年"
                    + "|最近|近期|过去|未来|改天|上半年|下半年|年初|年底|月初|月底|月中|期间|某天|日期为|至今"
                    + "|节日期间|春节|国庆节|元旦|清明节|劳动节|端午节|中秋节");
    private static final Pattern NORMALIZED_TIME_SPAN = Pattern.compile(
            "\\[\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2} 至 \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}\\](?:\\h*期间)?");
    private static final TimeNormalizationRules RELATIVE_TIME = new TimeNormalizationRules();
    private static final Map<RelativePeriod, Pattern> SALES_ORDER_PERIODS = salesOrderPeriods();

    private static final Map<String, Month> ITALIAN_MONTHS = Arrays.stream(Month.values())
            .collect(Collectors.toUnmodifiableMap(m -> m.getDisplayName(TextStyle.FULL, Locale.ITALIAN), m -> m));
    private static final Pattern ITALIAN_MONTH = Pattern.compile(
            "(?iu)\\b(in\\h+)?(" + String.join("|", ITALIAN_MONTHS.keySet()) + ")\\b");
    // 年份限定和相对日期可以出现在月名之前或之后，与月名相隔多个词。
    private static final Pattern ITALIAN_RELATIVE_DAY = Pattern.compile(
            "(?iu)\\b(?:oggi|ieri|domani|altroieri|avantieri|dopodomani)\\b");
    private static final Pattern ITALIAN_YEAR = Pattern.compile("(?iu)\\bann[oi]\\b");
    private static final String RELATIVE_MONTH_MODIFIER =
            "(?:scors[oi]|passat[oi]|prossim[oi]|quest[oi]|ultim[oi]|precedent[ei]|corrent[ei]|successiv[oi])";
    private static final Pattern ITALIAN_RELATIVE_MONTH = Pattern.compile(
            "(?iu)\\b(?:mes[ei]\\s+(?:" + RELATIVE_MONTH_MODIFIER + "|fa)"
                    + "|" + RELATIVE_MONTH_MODIFIER + "\\s+mes[ei])\\b");
    private static final Pattern MONTH_MODIFIER = Pattern.compile(
            "(?iu)\\h*(?:scorso|passato|prossimo|di|del|dello|dell['’]anno)\\b");

    // 仅取单独的无年份月份实体。裸月名可能是名称，并列月份不能只取其中一个。
    private static Month italianCalendarMonth(String text) {
        var match = ITALIAN_MONTH.matcher(text);
        if (!match.find() || match.group(1) == null || TIME_WORDS.matcher(text).find()
                || ITALIAN_YEAR.matcher(text).find()
                || ITALIAN_RELATIVE_DAY.matcher(text).find()
                || ITALIAN_RELATIVE_MONTH.matcher(text).find()
                || MONTH_MODIFIER.matcher(text).region(match.end(), text.length()).lookingAt()) {
            return null;
        }
        Month month = ITALIAN_MONTHS.get(match.group(2).toLowerCase(Locale.ITALIAN));
        return match.find() ? null : month;
    }

    /** 用户写明的公历日期。识别到无效日期或不完整区间时，请调用方要求更正。 */
    public static DateRangeUtils.DateRange explicitCalendarRange(String input, LocalDate today) {
        if (input == null) return null;
        String text = Normalizer.normalize(input, Normalizer.Form.NFKC);
        var range = CALENDAR_RANGE.matcher(text);
        try {
            if (range.find()) {
                requireSingleCalendarExpression(text, range.start(), range.end());
                LocalDate from = calendarDay(range.group(1), today.getYear(), today.getYear());
                String end = range.group(2);
                if (end.matches("\\d{1,2}\\h*[日号]")) end = from.getMonthValue() + "月" + end;
                int endYear = from.getYear();
                var endDay = CHINESE_DAY.matcher(end.replaceAll("\\h+", ""));
                if (endDay.matches() && endDay.group(1) == null && endDay.group(2) == null
                        && Integer.parseInt(endDay.group(3)) < from.getMonthValue()) {
                    endYear++;
                }
                return DateRangeUtils.range(from, calendarDay(end, today.getYear(), endYear));
            }
            var day = SINGLE_CALENDAR_DAY.matcher(text);
            if (day.find()) {
                requireSingleCalendarExpression(text, day.start(), day.end());
                LocalDate date = calendarDay(day.group(), today.getYear(), today.getYear());
                return DateRangeUtils.range(date, date);
            }
            var month = CALENDAR_MONTH.matcher(text);
            if (month.find()) {
                requireSingleCalendarExpression(text, month.start(), month.end());
                String rawMonth = month.group(2) == null ? month.group(3) : month.group(2);
                YearMonth period = YearMonth.of(Integer.parseInt(month.group(1)), Integer.parseInt(rawMonth));
                return DateRangeUtils.range(period.atDay(1), period.atEndOfMonth());
            }
            Month named = italianCalendarMonth(text);
            if (named != null) {
                // 和中文无年份月份一致，取工厂当地最近一次该月。
                YearMonth period = YearMonth.of(today.getYear(), named);
                if (period.isAfter(YearMonth.from(today))) period = period.minusYears(1);
                return DateRangeUtils.range(period.atDay(1), period.atEndOfMonth());
            }
            return null;
        } catch (DateTimeException invalid) {
            throw new DateTimeParseException("无效或不完整的日期", text, 0, invalid);
        }
    }

    private static void requireSingleCalendarExpression(String text, int start, int end) {
        String before = text.substring(0, start);
        String after = text.substring(end);
        if (RANGE_BEFORE.matcher(before).find() || RANGE_AFTER.matcher(after).find()
                || SINGLE_CALENDAR_DAY.matcher(before + " " + after).find()
                || CALENDAR_MONTH.matcher(before + " " + after).find()) {
            throw new DateTimeException("不支持不完整或并列的日期区间");
        }
    }

    private static LocalDate calendarDay(String raw, int currentYear, int inheritedYear) {
        if (raw.indexOf('-') >= 0 || raw.indexOf('/') >= 0) {
            String[] parts = raw.split("[-/]");
            return LocalDate.of(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), Integer.parseInt(parts[2]));
        }
        var date = CHINESE_DAY.matcher(raw.replaceAll("\\h+", ""));
        if (!date.matches()) throw new DateTimeException("无效日期");
        int year = inheritedYear;
        if (date.group(1) != null) year = Integer.parseInt(date.group(1));
        if (date.group(2) != null) {
            year = currentYear + switch (date.group(2)) {
                case "去年" -> -1;
                case "明年" -> 1;
                default -> 0;
            };
        }
        return LocalDate.of(year, Integer.parseInt(date.group(3)), Integer.parseInt(date.group(4)));
    }

    public static boolean mentionsOrderTime(String input) {
        if (input == null) return false;
        String text = Normalizer.normalize(input, Normalizer.Form.NFKC);
        return ORDER_TIME_HINT.matcher(text).find() || RELATIVE_TIME.containsTimeExpression(text);
    }

    /** Resolves a date entity after the decision model has selected the sales-order list. */
    public static DateRangeUtils.DateRange salesOrderCalendarRange(String input, LocalDate today) {
        var calendar = explicitCalendarRange(input, today);
        if (input == null) return calendar;
        String text = Normalizer.normalize(input, Normalizer.Form.NFKC);
        for (var period : SALES_ORDER_PERIODS.entrySet()) {
            var matches = period.getValue().matcher(text);
            if (!matches.find()) continue;
            if (calendar != null) throw new DateTimeParseException("Ambiguous order dates", text, matches.start());
            calendar = period.getKey().range(today);
        }
        return calendar;
    }

    private static Map<RelativePeriod, Pattern> salesOrderPeriods() {
        Map<RelativePeriod, Pattern> patterns = new EnumMap<>(RelativePeriod.class);
        for (RelativePeriod period : RelativePeriod.values()) {
            String alternatives = SupportedLocale.languages().stream()
                    .map(language -> OutputMessages.template("order-periods", language, period.name()))
                    .filter(terms -> terms != null && !terms.isBlank())
                    .flatMap(terms -> Arrays.stream(terms.split("\\|")))
                    .distinct().map(Pattern::quote).collect(Collectors.joining("|"));
            if (!alternatives.isEmpty()) {
                patterns.put(period, Pattern.compile("(?<!\\p{L})(?:" + alternatives + ")(?!\\p{L})",
                        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE));
            }
        }
        return patterns;
    }

    private enum RelativePeriod {
        THIS_MONTH, LAST_MONTH, THIS_WEEK, LAST_WEEK;

        DateRangeUtils.DateRange range(LocalDate today) {
            return switch (this) {
                case THIS_MONTH -> DateRangeUtils.range(DateRangeUtils.getMonthStart(today), DateRangeUtils.getMonthEnd(today));
                case LAST_MONTH -> THIS_MONTH.range(today.minusMonths(1));
                case THIS_WEEK -> DateRangeUtils.range(DateRangeUtils.getWeekStart(today), DateRangeUtils.getWeekEnd(today));
                case LAST_WEEK -> THIS_WEEK.range(today.minusWeeks(1));
            };
        }
    }

    /** The order list must resolve a time phrase from the original text or ask for a valid date. */
    public static DateRangeUtils.DateRange orderRangeFromSentence(String input, LocalDate today) {
        if (!mentionsOrderTime(input)) return null;
        var explicit = explicitCalendarRange(input, today);
        if (explicit != null) return explicit;
        String text = Normalizer.normalize(input, Normalizer.Form.NFKC);
        if (MONTH_WITH_UNPARSED_DAY.matcher(text).find()) {
            throw new DateTimeParseException("无法解析订单日期", text, 0);
        }
        var relative = RELATIVE_TIME.extractAndReplace(text, today.atTime(LocalTime.NOON));
        String remainder = NORMALIZED_TIME_SPAN.matcher(relative.getProcessedText()).replaceAll("");
        if (relative.getExtractedRanges().size() != 1 || mentionsOrderTime(remainder)) {
            throw new DateTimeParseException("无法解析订单日期", text, 0);
        }
        var period = relative.getExtractedRanges().getFirst();
        return DateRangeUtils.range(period.getStart().toLocalDate(), period.getEnd().toLocalDate());
    }

    /** 用户原话里是否说了时间; 没说时预处理补出的日期不能算「你说的」。 */
    public static boolean mentionsTime(String userInput) {
        return userInput != null && (TIME_WORDS.matcher(userInput).find()
                || italianCalendarMonth(Normalizer.normalize(userInput, Normalizer.Form.NFKC)) != null);
    }

    /** 放宽后的结果说明 (进结果 windowNotice, 格式化时放在答案前)。 */
    public static String widenedNotice(int days, java.time.LocalDate latest, java.time.LocalDate from, java.time.LocalDate to) {
        return "最近 " + days + " 天内没有记录；最近一次有记录是 " + latest + "，下面是 " + from + " 至 " + to + " 这段时间的结果。";
    }

    /** 工具声明的默认最近天数; 没声明、或工具不按时间过滤时为 null。 */
    public static Integer defaultRecentDays(Map<String, Object> parametersSchema) {
        if (!supported(parametersSchema) || !(parametersSchema.get(DEFAULT_RECENT_DAYS) instanceof Number n)
                || n.intValue() < 1) {
            return null;
        }
        return n.intValue();
    }

    /** schema 里的 startDate / endDate 属性 (yyyy-MM-dd, 含当天)。声明它们 = 工具真的按它们过滤。 */
    public static Map<String, Object> dateProperty(String description) {
        return Map.of("type", "string", "format", "date", "description", description);
    }

    /**
     * 解析日期参数; 空 → null。⛔ 认不出不静默当「不限时间」(那会把按时间问的问题答成全部): 400。
     */
    public static java.time.LocalDate parseDate(Object raw, String name) {
        if (raw == null || String.valueOf(raw).isBlank()) {
            return null;
        }
        String s = String.valueOf(raw).trim();
        try {
            return java.time.LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
        } catch (java.time.format.DateTimeParseException e) {
            throw new com.cretas.aims.exception.BusinessException(400, "无法识别的日期 " + name + ": " + s)
                    .withHint("日期请用 YYYY-MM-DD, 例如 2026-11-03");
        }
    }

    /** 工具 schema 里同时声明了 startDate 与 endDate 属性 = 它支持按时间过滤。 */
    public static boolean supported(Map<String, Object> parametersSchema) {
        if (parametersSchema == null || "none".equals(parametersSchema.get(MODE))) {
            return false;
        }
        return parametersSchema.get("properties") instanceof Map<?, ?> props
                && props.containsKey("startDate") && props.containsKey("endDate");
    }

    /**
     * 执行前调用: 句子里的时间遇到不按时间过滤的工具, 把这对时间参数拿掉 (只拿掉来自句子的那一对,
     * 显式传入的不动), 免得工具把它当成别的意思用 (库存报表会把 endDate 当「报表日期」标在当前快照上)。
     */
    public static void prepare(Map<String, Object> parametersSchema, Map<String, Object> params) {
        if (params == null || !(params.get(SAID) instanceof String said) || supported(parametersSchema)) {
            return;
        }
        String[] range = said.split("~", 2);
        declaredPeriodParameters(parametersSchema, said).forEach(params::putIfAbsent);
        if (range.length == 2 && range[0].equals(String.valueOf(params.get("startDate")))
                && range[1].equals(String.valueOf(params.get("endDate")))) {
            params.remove("startDate");
            params.remove("endDate");
        }
    }

    /** 执行后调用: 句子里说了时间时, 在结果上记下用没用上。返回带标记的副本。 */
    public static Map<String, Object> annotate(Map<String, Object> parametersSchema, Map<String, Object> params,
                                               Map<String, Object> result) {
        if (params == null || result == null || !(params.get(SAID) instanceof String said) || !said.contains("~")) {
            return result;
        }
        String[] range = said.split("~", 2);
        // A clarification did not query a period. Comparisons report two distinct months, not a continuous range.
        if (Boolean.TRUE.equals(result.get("needMoreInfo"))
                || (result.get("data") instanceof Map<?, ?> body &&
                (body.containsKey("comparisonMonths") || Boolean.TRUE.equals(body.get("comparisonNeedsMonths"))))) {
            return result;
        }
        Map<String, String> requested = Map.of("from", range[0], "to", range[1]);
        String mode = periodMode(parametersSchema);
        if (mode != null) return annotateMonthPeriod(mode, requested, result);
        if (parametersSchema != null && SINGLE_DAY.equals(parametersSchema.get(MODE))
                && range[0].equals(range[1]) && requested.equals(result.get(APPLIED))) {
            return result;
        }
        Map<String, Object> out = new LinkedHashMap<>(result);
        if (supported(parametersSchema)) {
            // 工具可能收敛或放宽了窗口。以工具回报的实际起止为准。
            out.putIfAbsent(APPLIED, requested);
        } else {
            Map<String, Object> notApplied = new LinkedHashMap<>(requested);
            if (parametersSchema != null && parametersSchema.get(NOTICE) instanceof String custom) {
                notApplied.put("notice", custom);
            }
            out.put(NOT_APPLIED, notApplied);
        }
        return out;
    }

    private static String periodMode(Map<String, Object> schema) {
        if (schema != null && schema.get(MODE) instanceof String mode
                && (MONTH_END.equals(mode) || MONTH_RANGE.equals(mode))) return mode;
        return null;
    }

    /** Parse absolute periods for tools with a month or month-end contract. Relative dates use the shared preprocessor. */
    public static DateRangeUtils.DateRange explicitDeclaredPeriod(Map<String, Object> schema, String input, LocalDate today) {
        if (periodMode(schema) == null || input == null) return null;
        String text = Normalizer.normalize(input, Normalizer.Form.NFKC);
        var months = CALENDAR_MONTH_RANGE.matcher(text);
        try {
            DateRangeUtils.DateRange period;
            if (months.find()) {
                requireSingleCalendarExpression(text, months.start(), months.end());
                YearMonth from = calendarMonth(months, 1);
                YearMonth to;
                if (months.group(7) != null) {
                    int endMonth = Integer.parseInt(months.group(7));
                    int endYear = from.getYear() + (endMonth < from.getMonthValue() ? 1 : 0);
                    to = YearMonth.of(endYear, endMonth);
                } else {
                    to = calendarMonth(months, 4);
                }
                period = DateRangeUtils.range(from.atDay(1), to.atEndOfMonth());
            } else {
                period = explicitCalendarRange(input, today);
            }
            if (period != null && period.getStartDate().isAfter(period.getEndDate())) {
                throw new DateTimeException("开始日期晚于结束日期");
            }
            return period;
        } catch (DateTimeException invalid) {
            throw new DateTimeParseException("无效的报表期间", text, 0, invalid);
        }
    }

    private static YearMonth calendarMonth(java.util.regex.Matcher match, int yearGroup) {
        String month = match.group(yearGroup + 1);
        if (month == null) month = match.group(yearGroup + 2);
        return YearMonth.of(Integer.parseInt(match.group(yearGroup)), Integer.parseInt(month));
    }

    /** Translate a normalized current-turn date range into the tool's native period parameters as a unit. */
    public static Map<String, Object> declaredPeriodParameters(Map<String, Object> schema, String said) {
        String mode = periodMode(schema);
        if (mode == null || said == null) return Map.of();
        String[] range = said.split("~", 2);
        if (range.length != 2) return Map.of();
        YearMonth from = YearMonth.from(parseDate(range[0], "startDate"));
        YearMonth to = YearMonth.from(parseDate(range[1], "endDate"));
        if (MONTH_END.equals(mode)) return Map.of("year", to.getYear(), "month", to.getMonthValue());
        return Map.of("startYear", from.getYear(), "startMonth", from.getMonthValue(),
                "endYear", to.getYear(), "endMonth", to.getMonthValue());
    }

    private static YearMonth readMonth(Map<?, ?> result, String year, String month) {
        if (result.get(year) instanceof Integer y && result.get(month) instanceof Integer m) {
            return YearMonth.of(y, m);
        }
        return null;
    }

    private static Map<String, Object> annotateMonthPeriod(String mode, Map<String, String> requested,
                                                           Map<String, Object> result) {
        boolean monthEnd = MONTH_END.equals(mode);
        Map<?, ?> data = result.get("data") instanceof Map<?, ?> nested ? nested : result;
        var to = monthEnd ? readMonth(data, "year", "month") : readMonth(data, "endYear", "endMonth");
        var from = monthEnd ? to : readMonth(data, "startYear", "startMonth");
        var out = new LinkedHashMap<>(result);
        if (from == null || to == null) {
            out.put(NOT_APPLIED, Map.of("from", requested.get("from"), "to", requested.get("to"),
                    "notice", ChatReadMessages.text("period.missing")));
            return out;
        }
        String actualTo = to.atEndOfMonth().toString();
        String actualFrom = monthEnd ? actualTo : from.atDay(1).toString();
        out.put(APPLIED, Map.of("from", actualFrom, "to", actualTo));
        if (!actualTo.equals(requested.get("to")) || (!monthEnd && !actualFrom.equals(requested.get("from")))) {
            String actual = monthEnd ? ChatReadMessages.text("period.monthEnd", actualTo)
                    : ChatReadMessages.text("period.monthRange", actualFrom, actualTo);
            out.put(NOT_APPLIED, Map.of("from", requested.get("from"), "to", requested.get("to"),
                    "notice", actual));
        }
        return out;
    }

    /**
     * 工具结果本身: 走 Skill 的意图把单个工具的结果包成 {toolName: result, _toolCount: 1, ...},
     * 标记在里面一层 —— 取出那一层, 别的形状原样返回。
     */
    public static Object toolResultOf(Object resultData) {
        if (resultData instanceof Map<?, ?> data && data.get("_toolCount") instanceof Number n && n.intValue() == 1) {
            for (Map.Entry<?, ?> e : data.entrySet()) {
                if (!String.valueOf(e.getKey()).startsWith("_") && e.getValue() instanceof Map<?, ?> inner) {
                    return inner;
                }
            }
        }
        return resultData;
    }

    /** 回复前缀: 说了时间但没用上时必须说出来; 其余情况为 null。 */
    public static String notAppliedNotice(Object resultData) {
        resultData = toolResultOf(resultData);
        if (resultData instanceof Map<?, ?> data && data.get(NOT_APPLIED) instanceof Map<?, ?> r) {
            if (r.get("notice") instanceof String custom) {
                return ChatReadMessages.text("period.notice", custom, r.get("from"), r.get("to"));
            }
            return ChatReadMessages.text("period.unsupported", r.get("from"), r.get("to"));
        }
        return null;
    }

    /** 按时间筛过时的条件描述, 供「0 条」回复点名; 没筛时为 null。 */
    public static String appliedLabel(Object resultData) {
        resultData = toolResultOf(resultData);
        if (resultData instanceof Map<?, ?> data && data.get(APPLIED) instanceof Map<?, ?> r) {
            return r.get("from") + " 至 " + r.get("to");
        }
        return null;
    }
}
