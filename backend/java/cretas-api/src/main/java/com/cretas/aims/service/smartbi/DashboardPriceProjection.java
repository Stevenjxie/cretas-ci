package com.cretas.aims.service.smartbi;

import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.Alert;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.CostStructureSummary;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.dto.smartbi.KPICard;
import com.cretas.aims.dto.smartbi.MetricResult;
import com.cretas.aims.dto.smartbi.NLQueryResponse;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.dto.smartbi.UnifiedDashboardResponse;
import com.cretas.aims.dto.smartbi.chart.AdaptiveChartResponse;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 经营驾驶舱读接口的价格裁剪 (读出时按副本裁, 不改缓存里的原对象)。
 *
 * <p>默认拒绝: 只有能认出是经营计数 / 经营比率的数留下, 认不出的一律去掉 —— 金额、目标、环比额、按金额的排名、
 * 可与总额组合的占比都不给。判不判受限由 {@code InsightPriceAccess} 决定, 本类只管裁什么。
 */
public final class DashboardPriceProjection {
    /**
     * 名字能证明它是数量: 以计数词结尾 (discount / account 不算), 允许跟一个单位括号。
     * 这些规则与 Python dashboard_price_projection.py 是同一套, 两边都跑 dashboard-price-cases.json 里的同一组样例。
     */
    private static final Pattern OPERATING_NAME = Pattern.compile(
            "(?i)^.*(?:(?<!ac)(?<!dis)counts?|quantity|qty|(?:qty|quantity|units?)_?sold|total_?bills"
                    + "|(?:^|_|total|active|new)(?:orders|customers)|recency(?:_?days)?|frequency"
                    + "|(?:bill|order|customer)_?(?:count_?)?(?:pct|percent|percentage)"
                    + "|(?:yield|pass|fpy|oee|defect|qualified|scrap|on_?time|utilization)(?:_?(?:rate|ratio|pct))?"
                    + "|单数|数量|件数|人数|家数|户数|次数|天数|批数|单量|件量|门店数|账单数|客户数|网点数|产量|销量|重量|库存量"
                    + "|良率|合格率|不良率|出成率|直通率|及时率|准时率|稼动率|利用率)(?:\\s*[（(][^（()）]*[）)])?$");
    /** 在 {@link PriceFieldResponseAdvice#looksLikeMoneyKey} 之外再认的金额名称 (英 / 意列名与简称)。 */
    private static final Pattern MONEY_NAME = Pattern.compile(
            "(?i)(?:[¥￥$€£]|金额|价|总额|销售额|采购额|订单额|营业|费用|支出|租金|工资|薪|税|账款|欠款|回款|货款|产值|货值|价值|余额|额度"
                    + "|奖金|补贴|社保|发票|报销|实际额|应收|应付|收入|成本|利润|营收|预算|毛利|净利|流水"
                    + "|单均|人民币|万元|千元|亿元|元(?:[/／每]|$|[）)])"
                    + "|price|amount|revenue|profit|sales|expense|cost|budget|labou?r|wage|payroll|salary|gmv|turnover|receivable|payable"
                    + "|payment|income|monetary|margin|(?:^|_)roi(?:_|$)|bill_?value|(?:^|_)aov(?:_|$)|balance|spend|debt|rent(?:$|_)|bonus|tax"
                    + "|(?:inventory|stock|order)_?value|currency|prezz|import[oi]|ricav|fatturat|\\byuan\\b|\\b(?:cny|rmb|usd|eur)\\b)");
    /** 只是含有金额词的词: 销售单数 / 销售数量, current / parent, 客户价值分层。 */
    private static final Pattern NOT_MONEY = Pattern.compile(
            "(?i)sales_?(?=(?:order_?)?(?:count|qty|quantity))|(?:cur|pa|diffe)rent|价值(?=客户|会员|用户)");
    private static final Set<String> COUNT_UNITS = Set.of(
            "单", "家", "个", "件", "次", "笔", "人", "天", "条", "箱", "袋", "包", "瓶", "盒", "只", "台", "份", "张", "桌", "位",
            "批", "kg", "g", "t", "吨", "千克", "公斤", "斤", "克", "升", "ml", "l");
    private static final List<String> CARD_NAMES =
            List.of("key", "title", "label", "name", "metric", "metricCode", "metricName");
    private static final List<String> MEASURE_NAMES =
            List.of("yAxisField", "yaxisField", "yField", "yAxisLabel", "measure", "measureField", "valueField");
    private static final Set<String> LABEL_KEYS = Set.of(
            "name", "label", "title", "dimension", "nextDimension", "parentDimension", "parentValue", "filterValue",
            "drillPath", "unit", "category", "status", "key", "id", "customerName", "productName", "storeName");
    /** 日历位置 / 页码还要看取值范围: 名叫 day 的桶里可能放的是金额。 */
    private static final Map<String, int[]> CONTROL_NUMBERS = Map.of(
            "level", new int[]{0, 20}, "code", new int[]{0, 999}, "page", new int[]{0, 10000}, "size", new int[]{0, 10000},
            "year", new int[]{1900, 2200}, "month", new int[]{1, 12}, "week", new int[]{1, 53}, "day", new int[]{1, 31},
            "hour", new int[]{0, 23});
    private static final Set<String> COUNT_FIELDS = Set.of(
            "value", "rawValue", "formattedValue", "change", "targetValue", "previousValue", "previous", "target");
    private static final Set<String> RATE_FIELDS = Set.of("changeRate", "changePercent", "completionRate");
    private static final Set<String> CARD_WORDS = Set.of("key", "id", "unit", "formatPattern");
    private static final List<String> NOTE_TEXTS = List.of("title", "message", "description", "suggestion", "metric", "impact");
    private static final Pattern ID_KEY = Pattern.compile("(?:^id|_id|Id|_code|Code)$");
    private static final Pattern DATE = Pattern.compile(
            "\\d{4}-(?:W\\d{1,2}|\\d{2}(?:-\\d{2}(?:[T ][0-9:.+Z-]+)?)?)");
    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}");
    private static final Pattern COUNT_VALUE = Pattern.compile("[-+]?[0-9][0-9,.]*\\s*[万千]?\\s*(?:%|\\p{L}{1,4})?");
    private static final Pattern NUMERIC_TEXT = Pattern.compile("(?i)[-+]?[0-9][0-9,.]*\\s*(?:%|[万亿千kmw])?");
    /** 名称里可以有数字 (SKU、3号店、1.25L); 带量级、千分位或裸小数的是金额。 */
    private static final Pattern FIGURE = Pattern.compile(
            "(?<![A-Za-z0-9_.,-])(?:[0-9]{1,3}(?:,[0-9]{3})+(?:\\.[0-9]+)?|[0-9]+(?:\\.[0-9]+)?\\s*(?:[万亿千]+|[kKmM](?![A-Za-z]))"
                    + "|[0-9]+\\.[0-9]+(?![0-9.]))(?!\\s*(?:%|[A-Za-z]|[万亿千单家个件次笔人天条箱袋包瓶盒只台份张桌位批吨公斤克升米寸号倍]))");
    private static final Pattern BARE_FIGURE = Pattern.compile(
            "(?<![A-Za-z0-9_#.,-])(?!(?:19|20)[0-9]{2}(?![0-9]))[0-9]{4,}(?![A-Za-z0-9_-]|\\s*[单家个件次笔人天批])");
    private static final Pattern DATED = Pattern.compile("(?:19|20)[0-9]{2}[-/年][0-9]{1,2}(?:[-/月][0-9]{1,2}日?|月)?");
    private static final Pattern COLOR = Pattern.compile("#[0-9A-Fa-f]{3,8}");
    private static final Set<String> DATA_KEYS = Set.of(
            "data", "dataset", "datasets", "source", "series", "rows", "points", "values", "value");
    private static final List<String> OPTION_KEYS =
            List.of("config", "echartsOption", "option", "options", "chartOption", "chartConfig");
    private static final Set<String> TITLE_KEYS =
            Set.of("title", "text", "subtext", "subtitle", "name", "label", "status", "description");
    private static final Set<String> STYLE_KEYS = Set.of(
            "xAxis", "yAxis", "grid", "legend", "tooltip", "title", "color", "colors", "textStyle", "toolbox",
            "dataZoom", "itemStyle", "label", "style", "layout", "radar", "polar", "plugins", "scales");
    private static final Pattern LAYOUT_NUMBER = Pattern.compile(
            "height|width|order|index|position|priority|span|confidence|score|version|animation\\w*|.*(?:Id|_id)|id|aspectRatio");

    private DashboardPriceProjection() {}

    static boolean namesMoney(String text) {
        if (text == null) return false;
        String bare = NOT_MONEY.matcher(text).replaceAll("");
        return PriceFieldResponseAdvice.looksLikeMoneyKey(bare) || MONEY_NAME.matcher(bare).find();
    }

    static boolean namesOperating(String text) {
        return text != null && !namesMoney(text) && OPERATING_NAME.matcher(text.trim()).matches();
    }

    private static boolean countUnit(Object unit) {
        return unit instanceof String text && COUNT_UNITS.contains(text.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean operating(String unit, List<String> names) {
        if (namesMoney(unit) || names.stream().anyMatch(DashboardPriceProjection::namesMoney)) return false;
        return names.stream().anyMatch(DashboardPriceProjection::namesOperating) || countUnit(unit);
    }

    /** 名称可以给, 除非它是金额名称或带着一个数额; 标题和状态看得更严。 */
    static boolean labelText(String text, String key) {
        if (!HAS_LETTER.matcher(text).find() || namesMoney(text) || DashboardInsightProjection.hasMoney(text)) return false;
        String plain = DATED.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("");
        return !FIGURE.matcher(plain).find()
                && !(("title".equals(key) || "status".equals(key)) && BARE_FIGURE.matcher(plain).find());
    }

    private static boolean countText(String text) {
        return COUNT_VALUE.matcher(text.trim()).matches() && !DashboardInsightProjection.hasMoney(text);
    }

    private static String countTextOrNull(String text) {
        return text != null && countText(text) ? text : null;
    }

    /** 说明文字里带金额名称、金额或认不出单位的数 ⇒ 不给。 */
    private static boolean safeText(String text) {
        return text == null || !(namesMoney(text) || DashboardInsightProjection.hasUnverifiedAmount(text));
    }

    /** 整段回答因金额被收起时给的一句话 (按请求语言)。 */
    public static String hiddenNotice() {
        return switch (RequestLocaleContext.currentLanguage()) {
            case "en-US" -> "Amounts are not shown with your current permissions.";
            case "it-IT" -> "Gli importi non sono visibili con le autorizzazioni attuali.";
            default -> "当前权限下不显示金额。";
        };
    }

    // ---------------------------------------------------------------- 类型化响应

    public static DashboardResponse restrict(DashboardResponse dashboard) {
        if (dashboard == null) return null;
        return dashboard.toBuilder()
                .kpiCards(kpiCards(dashboard.getKpiCards()))
                .metricCards(metricCards(dashboard.getMetricCards()))
                // 榜单没有单位字段, 现有榜单都按金额排序, 名次本身也能推出金额高低
                .rankings(dashboard.getRankings() == null ? null : Map.of())
                .charts(charts(dashboard.getCharts()))
                .chartList(chartList(dashboard.getChartList()))
                .alerts(alerts(dashboard.getAlerts()))
                // Shared dashboard caches may still contain legacy free-form text.
                .aiInsights(DashboardInsightProjection.rules(dashboard))
                .suggestions(List.of())
                .recommendations(List.of())
                .amountsHidden(true)
                .build();
    }

    public static UnifiedDashboardResponse restrict(UnifiedDashboardResponse unified) {
        if (unified == null) return null;
        CostStructureSummary cost = unified.getCostStructure();
        return restrict(unified, restrict(unified.getProcurement()),
                cost == null ? null : cost.hideAmounts(hiddenNotice()));
    }

    /**
     * Procurement and the cost structure have their own permission decisions (controller projectUnified /
     * projectCostStructure) before the other amounts are removed; both are carried as already decided.
     */
    public static UnifiedDashboardResponse restrictNonProcurement(UnifiedDashboardResponse unified) {
        return restrict(unified, unified.getProcurement(), unified.getCostStructure());
    }

    private static UnifiedDashboardResponse restrict(UnifiedDashboardResponse unified, DashboardResponse procurement,
                                                     CostStructureSummary costStructure) {
        return UnifiedDashboardResponse.builder()
                .period(unified.getPeriod()).startDate(unified.getStartDate()).endDate(unified.getEndDate())
                .sales(restrict(unified.getSales())).finance(restrict(unified.getFinance()))
                .inventory(restrict(unified.getInventory())).production(restrict(unified.getProduction()))
                .quality(restrict(unified.getQuality())).procurement(procurement)
                .costStructure(costStructure)
                .departmentRanking(unified.getDepartmentRanking() == null ? null : List.of())
                .regionRanking(unified.getRegionRanking() == null ? null : List.of())
                .alerts(alerts(unified.getAlerts()))
                .recommendations(unified.getRecommendations() == null ? null : List.of())
                .aiInsights(insights(unified.getAiInsights()))
                .generatedAt(unified.getGeneratedAt()).fromCache(unified.isFromCache())
                .cacheExpireAt(unified.getCacheExpireAt()).dataVersion(unified.getDataVersion())
                .amountsHidden(true)
                .build();
    }

    public static DynamicAnalysisService.DashboardResponse restrict(DynamicAnalysisService.DashboardResponse source) {
        if (source == null) return null;
        var view = new DynamicAnalysisService.DashboardResponse();
        view.setUploadId(source.getUploadId());
        view.setTableType(source.getTableType());
        view.setKpiCards(cardMaps(source.getKpiCards()));
        view.setCharts(source.getCharts() == null ? null
                : source.getCharts().stream().filter(DashboardPriceProjection::operatingChart).toList());
        // 洞察是自由文字 (「最高 / 合计」后跟列值), 不逐句猜, 整段不给
        view.setInsights(source.getInsights() == null ? null : List.of());
        view.setFieldDefinitions(source.getFieldDefinitions());
        view.setAmountsHidden(true);
        return view;
    }

    /** evaluation / dataFeatures 是按列算的统计和说明文字, 认不出口径, 不给。 */
    public static AdaptiveChartResponse restrict(AdaptiveChartResponse source) {
        if (source == null) return null;
        return AdaptiveChartResponse.builder()
                .charts(source.getCharts() == null ? null : source.getCharts().stream()
                        .filter(chart -> chart != null && safeText(chart.getPurpose())
                                && operatingChart(chart.getEchartsOption()))
                        .toList())
                .build();
    }

    public static NLQueryResponse restrict(NLQueryResponse source) {
        if (source == null) return null;
        String hiddenNotice = hiddenNotice();
        String responseText = source.getResponseText();
        boolean shippedProfitDenied = ChatReadMessages.text("shippedProfit.hidden").equals(responseText);
        return NLQueryResponse.builder()
                .intent(source.getIntent()).intentCode(source.getIntentCode()).confidence(source.getConfidence())
                .toolName(source.getToolName()).skillName(source.getSkillName())
                .responseText(shippedProfitDenied || safeText(responseText) ? responseText : hiddenNotice)
                .parameters(source.getParameters())
                .chartConfig(operatingChart(source.getChartConfig()) ? source.getChartConfig() : null)
                .charts(chartList(source.getCharts()))
                .suggestions(source.getSuggestions()).followUpQuestions(source.getFollowUpQuestions())
                .followUpChips(source.getFollowUpChips())
                .needsClarification(source.isNeedsClarification())
                .clarificationQuestion(safeText(source.getClarificationQuestion()) ? source.getClarificationQuestion() : hiddenNotice)
                .message(safeText(source.getMessage()) ? source.getMessage() : hiddenNotice)
                .build();
    }

    private static List<KPICard> kpiCards(List<KPICard> cards) {
        if (cards == null) return null;
        return cards.stream()
                .filter(card -> card != null && operating(card.getUnit(), names(card.getKey(), card.getTitle()))
                        && names(card.getTitle(), card.getStatus(), card.getTrend()).stream()
                        .noneMatch(text -> HAS_LETTER.matcher(text).find() && !labelText(text, "title")))
                .map(card -> KPICard.builder()
                        .key(card.getKey()).title(card.getTitle()).value(countTextOrNull(card.getValue())).rawValue(card.getRawValue())
                        .unit(card.getUnit()).change(card.getChange()).changeRate(card.getChangeRate())
                        .trend(card.getTrend()).status(card.getStatus())
                        .compareText(safeText(card.getCompareText()) ? card.getCompareText() : null)
                        .description(safeText(card.getDescription()) ? card.getDescription() : null)
                        .targetValue(card.getTargetValue()).completionRate(card.getCompletionRate())
                        .build())
                .toList();
    }

    private static List<MetricResult> metricCards(List<MetricResult> cards) {
        if (cards == null) return null;
        return cards.stream()
                .filter(card -> card != null && safeText(card.getDescription())
                        && (card.getFormattedValue() == null || countText(card.getFormattedValue()))
                        && operating(card.getUnit(), names(card.getMetricCode(), card.getMetricName())))
                .toList();
    }

    private static List<String> names(String... names) {
        return java.util.Arrays.stream(names).filter(java.util.Objects::nonNull).toList();
    }

    private static Map<String, ChartConfig> charts(Map<String, ChartConfig> charts) {
        if (charts == null) return null;
        var kept = new LinkedHashMap<String, ChartConfig>();
        charts.forEach((key, chart) -> {
            if (!namesMoney(key) && operatingChart(chart)) kept.put(key, chart);
        });
        return kept;
    }

    private static List<ChartConfig> chartList(List<ChartConfig> charts) {
        return charts == null ? null : charts.stream().filter(DashboardPriceProjection::operatingChart).toList();
    }

    /** 明确画的是计数、没有按列名展开的系列、且标题 / 行键 / 选项都没有金额名称的图才留。 */
    private static boolean operatingChart(ChartConfig chart) {
        return chart != null && chart.getSeriesField() == null && namesOperating(chart.getYAxisField())
                && onlyAxes(chart) && operatingChart(chartMap(chart));
    }

    private static Map<String, Object> chartMap(ChartConfig chart) {
        var map = new LinkedHashMap<String, Object>();
        map.put("title", chart.getTitle());
        map.put("yAxisField", chart.getYAxisField());
        map.put("data", chart.getData());
        if (chart.getOptions() != null) map.put("options", chart.getOptions());
        return map;
    }

    private static boolean onlyAxes(ChartConfig chart) {
        return chart.getData() == null || chart.getData().stream().allMatch(row -> row.entrySet().stream()
                .allMatch(cell -> cell.getKey().equals(chart.getYAxisField()) || !figure(cell.getValue())));
    }

    private static List<Alert> alerts(List<Alert> alerts) {
        if (alerts == null) return null;
        return alerts.stream()
                .filter(alert -> alert != null && namesOperating(alert.getMetric()) && safeText(alert.getTitle())
                        && safeText(alert.getMessage()) && safeText(alert.getSuggestion()))
                .toList();
    }

    private static List<AIInsight> insights(List<AIInsight> insights) {
        return insights == null ? null : insights.stream()
                .filter(insight -> insight != null && safeText(insight.getMessage()) && safeText(insight.getCategory())
                        && safeText(insight.getActionSuggestion()) && safeText(insight.getRelatedEntity()))
                .toList();
    }

    // ---------------------------------------------------------------- Map / List 响应 (动态分析、下钻)

    public static List<Map<String, Object>> cardMaps(List<Map<String, Object>> cards) {
        return cards == null ? null : cards.stream().filter(DashboardPriceProjection::operatingCard)
                .map(DashboardPriceProjection::cardView).toList();
    }

    /** 留下的计数卡只给它自己的数、名称和计数, 其它数一律去掉。 */
    private static Map<String, Object> cardView(Map<?, ?> card) {
        // 旁边另有一个计数时, 没有计数单位的 value 是别的东西
        boolean ambiguous = !countUnit(card.get("unit")) && card.entrySet().stream()
                .anyMatch(cell -> cell.getValue() instanceof Number && namesOperating(String.valueOf(cell.getKey())));
        var view = new LinkedHashMap<String, Object>();
        card.forEach((name, value) -> {
            String key = String.valueOf(name);
            if (COUNT_FIELDS.contains(key) || RATE_FIELDS.contains(key)) {
                boolean shown = value instanceof String text ? countText(text)
                        : !(value instanceof Map<?, ?> || value instanceof Collection<?>);
                view.put(key, shown && !(ambiguous && COUNT_FIELDS.contains(key)) ? value : null);
            } else if (!(value instanceof String text)) {
                view.put(key, deny(key, value, false));
            } else if (CARD_WORDS.contains(key)) {
                view.put(key, FIGURE.matcher(text).find() || NUMERIC_TEXT.matcher(text.trim()).matches() ? null : text);
            } else if (LABEL_KEYS.contains(key) || CARD_NAMES.contains(key) || "trend".equals(key)
                    ? labelText(text, key) : safeText(text)) {
                view.put(key, text);
            }
        });
        return view;
    }

    private static boolean operatingCard(Map<?, ?> card) {
        return card != null && operating(text(card.get("unit")), texts(card, CARD_NAMES))
                && !namesMoney(text(card.get("formatPattern"))) && !namesMoney(text(card.get("type")));
    }

    // ---------------------------------------------------------------- 图

    private static boolean figure(Object value) {
        return value instanceof Number || (value instanceof String text && NUMERIC_TEXT.matcher(text.trim()).matches());
    }

    private static boolean whole(Object value) {
        return value instanceof Number number && Double.isFinite(number.doubleValue())
                && number.doubleValue() == Math.rint(number.doubleValue());
    }

    private static boolean control(String key, Object value) {
        int[] bounds = CONTROL_NUMBERS.get(key);
        return bounds != null && whole(value) && ((Number) value).doubleValue() >= bounds[0]
                && ((Number) value).doubleValue() <= bounds[1];
    }

    /** 每个数都属于一个点了名的计数指标, 或者是日历位置。 */
    private static boolean rowsOk(Object node, Collection<String> measures, String key) {
        if (node instanceof Map<?, ?> map) {
            return map.entrySet().stream().allMatch(cell -> rowsOk(cell.getValue(), measures, String.valueOf(cell.getKey())));
        }
        if (node instanceof Collection<?> list) return list.stream().allMatch(cell -> rowsOk(cell, measures, key));
        return !figure(node) || measures.contains(key) || namesOperating(key) || control(key, node);
    }

    /** 一条点了名的计数系列的点: 数、[时间, 数] 或 {name, value}。 */
    private static boolean plainPoints(Object points) {
        if (!(points instanceof Collection<?> list)) return points == null || figure(points);
        for (Object point : list) {
            if (point instanceof Map<?, ?> map) {
                if (!map.entrySet().stream().allMatch(cell -> "value".equals(cell.getKey())
                        || rowsOk(cell.getValue(), List.of(), String.valueOf(cell.getKey())))) return false;
            } else if (point instanceof Collection<?> pair) {
                Object first = pair.isEmpty() ? null : pair.iterator().next();
                if (pair.size() != 2 || (figure(first) && !(first instanceof Number time && time.doubleValue() > 1e11))) return false;
            }
        }
        return true;
    }

    private static boolean namedSeries(Object item, List<String> measures) {
        if (!(item instanceof Map<?, ?> map)) return false;
        String name = map.get("name") instanceof String named ? named : text(map.get("label"));
        if (!namesOperating(name)) return false;
        measures.add(name);
        return map.entrySet().stream().allMatch(cell -> {
            String key = String.valueOf(cell.getKey());
            return Set.of("data", "value", "values").contains(key) ? plainPoints(cell.getValue()) : !DATA_KEYS.contains(key);
        });
    }

    private static boolean seriesOk(Object series, List<String> measures) {
        if (series instanceof Map<?, ?> map) {
            if (map.containsKey("data") || map.containsKey("name") || map.containsKey("label")) return namedSeries(map, measures);
            map.keySet().forEach(key -> measures.add(String.valueOf(key)));
            return map.entrySet().stream().allMatch(cell ->
                    namesOperating(String.valueOf(cell.getKey())) && plainPoints(cell.getValue()));
        }
        return series == null || (series instanceof Collection<?> list && list.stream().allMatch(item -> namedSeries(item, measures)));
    }

    private static boolean dataOk(Object data, List<String> measures) {
        if (data instanceof Map<?, ?> map) {
            return seriesOk(map.get("datasets"), measures) && seriesOk(map.get("series"), measures)
                    && dataOk(map.get("source"), measures)
                    && map.entrySet().stream().filter(cell -> !Set.of("datasets", "series", "source", "labels").contains(cell.getKey()))
                    .allMatch(cell -> {
                        String key = String.valueOf(cell.getKey());
                        return namesOperating(key) ? plainPoints(cell.getValue()) : rowsOk(cell.getValue(), measures, key);
                    });
        }
        if (data instanceof Collection<?> rows && !rows.isEmpty()
                && rows.stream().allMatch(row -> row instanceof Collection<?> cells && !cells.isEmpty())) {
            // 首行是表头: 类目之后每一列都得是计数
            Collection<?> header = (Collection<?>) rows.iterator().next();
            return header.size() > 1
                    && header.stream().skip(1).allMatch(name -> name instanceof String text && namesOperating(text))
                    && rows.stream().noneMatch(row -> figure(((Collection<?>) row).iterator().next()));
        }
        return rowsOk(data, measures, "");
    }

    private static boolean axisOk(Object axis) {
        if (axis instanceof Collection<?> axes) return axes.stream().allMatch(DashboardPriceProjection::axisOk);
        return !(axis instanceof Map<?, ?> map && map.get("data") instanceof Collection<?> points) || points.stream()
                .noneMatch(point -> point instanceof Number number && (number.doubleValue() < 0 || number.doubleValue() > 2200));
    }

    /** 点了名的指标全是计数、每个数都归得上、且没有金额名称的图才留。 */
    private static boolean operatingChart(Map<?, ?> chart) {
        if (chart == null || !freeOfMoney(chart, "")) return false;
        var options = new ArrayList<Map<?, ?>>();
        options.add(chart);
        for (String key : OPTION_KEYS) if (chart.get(key) instanceof Map<?, ?> option) options.add(option);
        var measures = new ArrayList<String>();
        for (Map<?, ?> option : options) {
            measures.addAll(texts(option, MEASURE_NAMES));
            Object yAxis = option.get("yAxis");
            for (Object axis : yAxis instanceof Collection<?> axes ? axes : java.util.Collections.singletonList(yAxis)) {
                if (axis instanceof Map<?, ?> map) measures.addAll(texts(map, List.of("name")));
            }
            if (!axisOk(option.get("xAxis")) || !axisOk(yAxis)
                    || !seriesOk(option.get("series"), measures) || !seriesOk(option.get("datasets"), measures)) return false;
        }
        for (Map<?, ?> option : options) {
            for (String key : List.of("data", "dataset", "source", "rows", "points", "values")) {
                if (option.containsKey(key) && !dataOk(option.get(key), measures)) return false;
            }
        }
        return !measures.isEmpty() && measures.stream().allMatch(DashboardPriceProjection::namesOperating)
                && chart.entrySet().stream().allMatch(cell -> {
            String key = String.valueOf(cell.getKey());
            return STYLE_KEYS.contains(key) || DATA_KEYS.contains(key) || OPTION_KEYS.contains(key)
                    || (cell.getValue() instanceof Number && LAYOUT_NUMBER.matcher(key).matches())
                    || rowsOk(cell.getValue(), measures, key);
        });
    }

    private static String text(Object value) {
        return value instanceof String text ? text : null;
    }

    private static List<String> texts(Map<?, ?> map, List<String> keys) {
        return keys.stream().map(map::get).filter(String.class::isInstance).map(String.class::cast).toList();
    }

    private static boolean freeOfMoney(Object node, String key) {
        if (node instanceof Map<?, ?> map) {
            return map.entrySet().stream().allMatch(entry -> !namesMoney(String.valueOf(entry.getKey()))
                    && freeOfMoney(entry.getValue(), String.valueOf(entry.getKey())));
        }
        if (node instanceof Collection<?> list) return list.stream().allMatch(item -> freeOfMoney(item, key));
        return !(node instanceof String text) || !(namesMoney(text) || DashboardInsightProjection.hasMoney(text)
                || (TITLE_KEYS.contains(key) && FIGURE.matcher(DATED.matcher(text).replaceAll("")).find()));
    }

    // ---------------------------------------------------------------- 任意 JSON 形状

    private static boolean isCard(Map<?, ?> node) {
        return node.containsKey("rawValue") || node.containsKey("metricCode") || node.containsKey("formattedValue")
                || (node.containsKey("value") && (node.containsKey("unit") || node.containsKey("key")));
    }

    private static boolean isChart(Map<?, ?> node) {
        return List.of("chartType", "echartsOption", "yAxisField", "yaxisField", "datasets").stream().anyMatch(node::containsKey)
                || (node.containsKey("series") && List.of("xAxis", "yAxis", "title").stream().anyMatch(node::containsKey));
    }

    private static boolean ordered(String key) {
        String name = key.toLowerCase(Locale.ROOT);
        return name.contains("rank") || name.startsWith("top");
    }

    /** 占比旁边就是它的计数, 且同一行没有可以归给它的金额。 */
    private static boolean shareOfCount(Map<?, ?> node) {
        return node.get("count") instanceof Number && node.get("percentage") instanceof Number
                && node.entrySet().stream().noneMatch(cell -> {
            String key = String.valueOf(cell.getKey());
            return cell.getValue() instanceof Number && ("value".equals(key) || "total".equals(key)
                    || (namesMoney(key) && !"avgMonetary".equals(key)));
        });
    }

    /** 任意 JSON 形状 (先转成 Map / List): 数字只留名字能证明是计数的, 榜单清空, 图与计数卡按上面的规则, 文字带金额就去掉。 */
    public static Map<String, Object> restrictTree(Map<?, ?> source) {
        var view = new LinkedHashMap<String, Object>();
        if (deny("", source, false) instanceof Map<?, ?> kept) kept.forEach((key, value) -> view.put(String.valueOf(key), value));
        return view;
    }

    private static Object deny(String key, Object node, boolean underMoney) {
        boolean money = underMoney || namesMoney(key);
        if (node instanceof Map<?, ?> map) {
            if (ordered(key)) return Map.of();
            if (isChart(map)) return operatingChart(map) ? map : Map.of();
            var view = new LinkedHashMap<String, Object>();
            map.forEach((name, value) -> view.put(String.valueOf(name), deny(String.valueOf(name), value, money)));
            if (shareOfCount(map)) view.put("percentage", map.get("percentage"));
            return view;
        }
        if (node instanceof Collection<?> list) return denyList(key, list, money);
        if (node instanceof Number) {
            boolean named = control(key, node) || (ID_KEY.matcher(key).find() && whole(node));
            return namesOperating(key) || (named && !money) ? node : null;
        }
        if (node instanceof String text) {
            boolean keep = text.isEmpty() || DATE.matcher(text).matches() || ("color".equals(key) && COLOR.matcher(text).matches())
                    || (namesOperating(key) && countText(text))
                    || (LABEL_KEYS.contains(key) || ID_KEY.matcher(key).find() ? labelText(text, key) : safeText(text));
            return keep ? text : null;
        }
        return node;
    }

    private static List<Object> denyList(String key, Collection<?> list, boolean money) {
        var kept = new ArrayList<>();
        // 带名次的行按金额排序, 只清数值会留下高低顺序
        if (ordered(key) || list.stream().anyMatch(item -> item instanceof Map<?, ?> map && map.containsKey("rank"))) return kept;
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && isChart(map)) {
                if (operatingChart(map)) kept.add(map);
            } else if (item instanceof Map<?, ?> map && isCard(map)) {
                if (operatingCard(map)) kept.add(cardView(map));
            } else if (item instanceof Map<?, ?> map && (map.containsKey("message") || map.containsKey("description"))
                    && !texts(map, NOTE_TEXTS).stream().allMatch(DashboardPriceProjection::safeText)) {
                continue; // 讲钱的预警 / 建议整条不给, 只清文字会留下空行
            } else {
                Object view = deny(key, item, money);
                if (!blank(view) || blank(item)) kept.add(view);
            }
        }
        return kept;
    }

    // ---------------------------------------------------------------- 平台看客户驾驶舱: 按图放行

    /**
     * 采购口径的名称 (采购额 / 进价 / 来料 / 供应商维度; 简繁、英、意)。平台看客户驾驶舱时这些不给 (Steve 2026-12-11)。
     * 比对前先做 NFKC、去掉空白、转小写 ({@link #namesPurchase})。
     */
    private static final Pattern PURCHASE_NAME = Pattern.compile(
            "采购|采买|採購|採買|进价|進價|进货|進貨|进料|進料|来料|來料|入库价|入庫價|到货价|到貨價|成本价|成本價|供应商|供應商"
                    + "|purchas|procure|supplier|vendor|sourcing|acquist|approvvigion|fornitor");
    private static final Pattern BLANKS = Pattern.compile("[\\s\\p{Z}]+");
    /** 图的说明文字所在的键 (ChartConfig 没有说明字段, 说明和副标题在 options 里)。 */
    private static final Set<String> CHART_TEXT_KEYS = Set.of("title", "text", "subtext", "subtitle", "description");

    static boolean namesPurchase(String text) {
        if (text == null) return false;
        String folded = BLANKS.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("");
        return PURCHASE_NAME.matcher(folded.toLowerCase(Locale.ROOT)).find();
    }

    /** options 里的标题 / 副标题 / 说明 (任意深度) 写的是采购。 */
    private static boolean describesPurchase(Object node, String key) {
        if (node instanceof Map<?, ?> map) {
            return map.entrySet().stream().anyMatch(cell -> describesPurchase(cell.getValue(), String.valueOf(cell.getKey())));
        }
        if (node instanceof Collection<?> list) return list.stream().anyMatch(item -> describesPurchase(item, key));
        return node instanceof String text && CHART_TEXT_KEYS.contains(key) && namesPurchase(text);
    }

    private static boolean purchaseChart(String key, ChartConfig chart) {
        return namesPurchase(key) || namesPurchase(chart.getTitle()) || namesPurchase(chart.getXAxisField())
                || namesPurchase(chart.getYAxisField()) || namesPurchase(chart.getSeriesField())
                || describesPurchase(chart.getOptions(), "");
    }

    /**
     * 平台账号看客户驾驶舱的一节 (经营 / 财务 / 生产 / 质量, 由调用方点名; 库存走
     * {@link #platformInventorySection}, 采购那一节不走这里)。
     *
     * <p>这一节每张图里的数全部放行: 依据是「它是这一节的图」, 不看行键叫什么 —— 部门趋势的行键是部门名,
     * 成本结构 / 库存图的键是 value, 响应层按键名既会漏也会多遮。采购口径不给, 而且不靠响应层:
     * 图的键 / 标题 / 轴名 / 系列名 / options 说明是采购的, 整张从副本里去掉; 留下的图里, 有采购名称的那一行
     * (连同它里面的各层) 和采购名的键, 数在副本里直接清成 null。
     * 图和行都是副本, 不改缓存里的原对象。
     */
    public static DashboardResponse platformSection(DashboardResponse section) {
        if (section == null) return null;
        Map<String, ChartConfig> charts = null;
        if (section.getCharts() != null) {
            charts = new LinkedHashMap<>();
            for (var entry : section.getCharts().entrySet()) {
                if (entry.getValue() != null && !purchaseChart(entry.getKey(), entry.getValue())) {
                    charts.put(entry.getKey(), platformChart(entry.getValue()));
                }
            }
        }
        List<ChartConfig> chartList = null;
        if (section.getChartList() != null) {
            chartList = new ArrayList<>();
            for (ChartConfig chart : section.getChartList()) {
                if (chart != null && !purchaseChart(null, chart)) chartList.add(platformChart(chart));
            }
        }
        return section.toBuilder().charts(charts).chartList(chartList).build();
    }

    /**
     * 库存一节。批次榜单 (临期 / 库龄) 每行的金额是「数量 × 采购单价」, 同一行再给数量就能除出这一批的采购单价。
     * 平台的裁定是金额可见、采购价不可见, 所以平台副本留金额, 去掉同一行的数量 (completionRate); 天数 (target) 不涉及价格, 保留。
     * 工厂账号不走这里。
     */
    public static DashboardResponse platformInventorySection(DashboardResponse section) {
        DashboardResponse view = platformSection(section);
        if (view == null || view.getRankings() == null) return view;
        var rankings = new LinkedHashMap<String, List<RankingItem>>();
        view.getRankings().forEach((key, rows) -> {
            if (rows == null) {
                rankings.put(key, null);
                return;
            }
            var kept = new ArrayList<RankingItem>();
            for (RankingItem row : rows) {
                kept.add(row == null ? null : RankingItem.builder().rank(row.getRank()).name(row.getName())
                        .value(row.getValue()).target(row.getTarget()).alertLevel(row.getAlertLevel()).build());
            }
            rankings.put(key, kept);
        });
        return view.toBuilder().rankings(rankings).build();
    }

    @SuppressWarnings("unchecked")
    private static ChartConfig platformChart(ChartConfig chart) {
        List<Map<String, Object>> data = null;
        if (chart.getData() != null) {
            data = new ArrayList<>();
            for (Map<String, Object> row : chart.getData()) {
                data.add(row == null ? null : (Map<String, Object>) platformCopy(row, false));
            }
        }
        Map<String, Object> options = chart.getOptions() == null ? null
                : (Map<String, Object>) platformCopy(chart.getOptions(), false);
        return ChartConfig.builder().chartType(chart.getChartType()).title(chart.getTitle())
                .xAxisField(chart.getXAxisField()).yAxisField(chart.getYAxisField()).seriesField(chart.getSeriesField())
                .data(data).options(options).build();
    }

    /**
     * 一份副本: 采购行 (行里有采购名称) 和采购名的键下面, 数一律清成 null, 并带到里面各层;
     * 副本每一层的键都登记放行, 响应层不再按键名遮这张图 (清掉的已经是 null)。
     */
    private static Object platformCopy(Object node, boolean purchase) {
        if (node instanceof Map<?, ?> map) {
            boolean purchaseRow = purchase
                    || map.values().stream().anyMatch(cell -> cell instanceof String text && namesPurchase(text));
            var copy = new LinkedHashMap<String, Object>();
            map.forEach((name, value) -> {
                String key = String.valueOf(name);
                copy.put(key, platformCopy(value, purchaseRow || namesPurchase(key)));
            });
            if (!copy.isEmpty()) PriceSensitiveContext.approveKeys(copy, new java.util.HashSet<>(copy.keySet()));
            return copy;
        }
        if (node instanceof Collection<?> list) {
            var copy = new ArrayList<Object>();
            for (Object item : list) copy.add(platformCopy(item, purchase));
            return copy;
        }
        return purchase && figure(node) ? null : node;
    }

    private static boolean blank(Object node) {
        return node == null || (node instanceof Map<?, ?> map && map.isEmpty());
    }
}
