package com.cretas.aims.service.reports;

import com.cretas.aims.i18n.RequestLocaleContext;
import static com.cretas.aims.service.reports.OperatingReportOutputText.choose;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Optional;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** All report surfaces use this projection; stored JSON is never an API report body. */
@Component
public class OperatingReportCodec {
    private final ObjectMapper mapper;
    public OperatingReportCodec(ObjectMapper mapper) { this.mapper = mapper; }

    public String encode(OperatingReportSnapshot snapshot) {
        try { return mapper.writeValueAsString(snapshot); }
        catch (Exception exception) { throw new IllegalStateException("Operating report encoding failed"); }
    }

    public Optional<OperatingReportSnapshot> decode(String stored) {
        if (stored == null || !stored.stripLeading().startsWith("{")) return Optional.empty();
        try {
            OperatingReportSnapshot snapshot = mapper.readValue(stored, OperatingReportSnapshot.class);
            if (!OperatingReportSnapshot.SCHEMA.equals(snapshot.schema()) || snapshot.status() == null
                    || snapshot.sections() == null || snapshot.sources() == null) throw new IllegalArgumentException();
            return Optional.of(snapshot);
        } catch (Exception exception) {
            return Optional.of(new OperatingReportSnapshot(OperatingReportSnapshot.SCHEMA,
                    OperatingReportSnapshot.Status.FAILED, null, null, null, null, List.of(), List.of(),
                    null, OperatingReportSnapshot.Failure.INVALID_SNAPSHOT));
        }
    }

    /** The model selects only validated enums and metric references; no free text or model numbers are rendered. */
    public List<OperatingReportSnapshot.Insight> parseInsights(String raw, OperatingReportSnapshot snapshot) {
        try {
            if (raw == null || raw.length() > 65536) throw new IllegalArgumentException();
            String json = raw.trim();
            json = extractJson(json);
            var root = mapper.readTree(json);
            if (!root.isObject() || root.size() != 1 || !root.path("insights").isArray() || root.path("insights").size() > 20) throw new IllegalArgumentException();
            Map<String, OperatingReportSnapshot.Metric> metrics = snapshot.sections().stream().flatMap(s -> s.metrics().stream())
                    .collect(Collectors.toMap(OperatingReportSnapshot.Metric::id, Function.identity(), (a,b) -> a));
            List<OperatingReportSnapshot.Insight> insights = new ArrayList<>();
            for (var item : root.path("insights")) {
                if (!item.isObject() || item.size() != 3 || !item.path("kind").isTextual() || !item.path("metricId").isTextual() || !item.path("action").isTextual()) throw new IllegalArgumentException();
                var kind = OperatingReportSnapshot.InsightKind.valueOf(item.path("kind").asText());
                var action = OperatingReportSnapshot.Action.valueOf(item.path("action").asText());
                String metricId = item.path("metricId").asText();
                var metric = metrics.get(metricId);
                if (metric == null) throw new IllegalArgumentException();
                if (kind == OperatingReportSnapshot.InsightKind.MISSING_VALUE && metric.value() != null) throw new IllegalArgumentException();
                if (kind == OperatingReportSnapshot.InsightKind.INCOMPLETE_COVERAGE && (metric.coverage() == null || metric.coverage().compareTo(java.math.BigDecimal.ONE) >= 0)) throw new IllegalArgumentException();
                if (kind == OperatingReportSnapshot.InsightKind.REVIEW_RECORDED_VALUE && metric.value() == null) throw new IllegalArgumentException();
                insights.add(new OperatingReportSnapshot.Insight(kind, metricId, action));
            }
            return List.copyOf(insights);
        } catch (Exception exception) { throw new IllegalArgumentException("Invalid operating report insight selection"); }
    }


    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\{\\{([^{}]+)\\}\\}");
    /** 开发口径: 指标 id / 字段名 / 接口名 (形如 sales.mom、indicator_code、gross-margin) 不许出现在给老板看的正文里。 */
    private static final java.util.regex.Pattern DEV_TOKEN = java.util.regex.Pattern.compile("[A-Za-z]+(?:[._-][A-Za-z0-9]+)+");
    private static final java.util.regex.Pattern DIGITS = java.util.regex.Pattern.compile("[0-9０-９]+");
    private static final java.util.regex.Pattern CN_QUANTITY = java.util.regex.Pattern.compile("[一二两三四五六七八九十百千万亿]+(?:[成倍元万%％]|个点)|百分之");

    /**
     * 自由业务结论: 模型输出 {"conclusions":[{"text":"...","refs":["指标id"]}]}。
     * 数字只能写成 {{指标id}} 占位 (读取时按真实指标值替换); 正文里任何裸数字 / 中文数量词一律拒收 (整份输出作废, 不静默删句)。
     * 产品名等词语来自指标标签, 里面带的数字 (如「3号」) 允许原样出现。
     */
    public List<OperatingReportSnapshot.Insight> parseConclusions(String raw, OperatingReportSnapshot snapshot) {
        try {
            if (raw == null || raw.length() > 65536) throw new IllegalArgumentException();
            String json = raw.trim();
            json = extractJson(json);
            var root = mapper.readTree(json);
            if (!root.isObject() || root.size() != 1 || !root.path("conclusions").isArray() || root.path("conclusions").size() > 8) throw new IllegalArgumentException();
            Map<String, OperatingReportSnapshot.Metric> metrics = metricsById(snapshot);
            Set<String> labelDigits = new java.util.HashSet<>();
            for (var metric : metrics.values()) { var m = DIGITS.matcher(metric.label() == null ? "" : metric.label()); while (m.find()) labelDigits.add(m.group()); }
            List<OperatingReportSnapshot.Insight> result = new ArrayList<>();
            for (var item : root.path("conclusions")) {
                if (!item.isObject() || item.size() != 2 || !item.path("text").isTextual() || !item.path("refs").isArray()) throw new IllegalArgumentException();
                String text = item.path("text").asText().strip();
                if (text.isEmpty() || text.length() > 400) throw new IllegalArgumentException();
                List<String> refs = new ArrayList<>();
                for (var ref : item.path("refs")) { if (!ref.isTextual() || !metrics.containsKey(ref.asText())) throw new IllegalArgumentException(); refs.add(ref.asText()); }
                var placeholders = PLACEHOLDER.matcher(text);
                while (placeholders.find()) {
                    String id = placeholders.group(1).trim();
                    var metric = metrics.get(id);
                    if (metric == null || metric.value() == null || !refs.contains(id)) throw new IllegalArgumentException();
                }
                String bare = PLACEHOLDER.matcher(text).replaceAll(" ");
                var digits = DIGITS.matcher(bare);
                while (digits.find()) if (!labelDigits.contains(digits.group())) throw new IllegalArgumentException();
                if (CN_QUANTITY.matcher(bare).find()) throw new IllegalArgumentException();
                var dev = DEV_TOKEN.matcher(bare);
                while (dev.find()) if (metrics.values().stream().noneMatch(m -> m.label() != null && m.label().contains(dev.group()))) throw new IllegalArgumentException();
                result.add(new OperatingReportSnapshot.Insight(OperatingReportSnapshot.InsightKind.NARRATIVE, null, null, text, List.copyOf(refs)));
            }
            return List.copyOf(result);
        } catch (Exception exception) { throw new IllegalArgumentException("Invalid operating report conclusions"); }
    }

    /** 新合同 conclusions 与旧合同 insights 都认 (旧合同仅为兼容既有调用与测试)。 */
    public List<OperatingReportSnapshot.Insight> parseModelOutput(String raw, OperatingReportSnapshot snapshot) {
        try {
            String json = raw == null ? "" : raw.trim();
            json = extractJson(json);
            if (mapper.readTree(json).has("conclusions")) return parseConclusions(raw, snapshot);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { }
        return parseInsights(raw, snapshot);
    }

    private static Map<String, OperatingReportSnapshot.Metric> metricsById(OperatingReportSnapshot snapshot) {
        return snapshot.sections().stream().flatMap(s -> s.metrics().stream())
                .collect(Collectors.toMap(OperatingReportSnapshot.Metric::id, Function.identity(), (a,b) -> a));
    }

    static String formatValue(OperatingReportSnapshot.Metric metric) {
        String unit = metric.unit() == null ? "" : metric.unit();
        return display(metric.value(), unit) + unit;
    }

    /** 数字展示口径 (BP 47/08b): 百分比取整, 其余 (金额等) 两位小数去尾零。结构化段落与叙述占位同走这一处。 */
    static String display(java.math.BigDecimal value, String unit) {
        int scale = "%".equals(unit) ? 0 : 2;
        return value.setScale(scale, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static final java.util.regex.Pattern DUP_PERCENT = java.util.regex.Pattern.compile("([%％])(?:[ \\u00a0]*[%％])+");
    private static final java.util.regex.Pattern DUP_YUAN = java.util.regex.Pattern.compile("元(?:[ \\u00a0]*元)+");

    /** 通用重复单位: 仅当紧跟数字时才去重 (避免误伤「天天」「万万」这类正常词)。 */
    private static final java.util.regex.Pattern DUP_UNIT = java.util.regex.Pattern.compile(
            "(?<=[0-9])(万元|万|元|个|天|次|kg|件|单|批|份)(?:[ \\u00a0]*\\1)+");

    /** 模型常在 {{占位}} 后再写一遍单位 (占位值已带单位) —— 兜底去掉重复的 % 与常见计量单位 (元/万元/万/个/天/次/kg/件/单/批/份)。 */
    static String collapseDuplicateUnits(String text) {
        String t = DUP_YUAN.matcher(DUP_PERCENT.matcher(text).replaceAll("$1")).replaceAll("元");
        return DUP_UNIT.matcher(t).replaceAll("$1");
    }

    /** 占位符换成真实指标值; 引用的指标已被遮 / 无值 → 返回 empty (整条不显示)。 */
    static Optional<String> fillNarrative(String text, Map<String, OperatingReportSnapshot.Metric> metrics) {
        var m = PLACEHOLDER.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            var metric = metrics.get(m.group(1).trim());
            if (metric == null || metric.value() == null) return Optional.empty();
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(formatValue(metric)));
        }
        m.appendTail(out);
        return Optional.of(collapseDuplicateUnits(out.toString()));
    }

    /** 工艺保密遮挡标记 (与其他页面「已保密」一致): 值为 null 且缺失原因是它, 正文显示「已保密」而不是「数据缺失」。 */
    public static final String PROCESS_SECRET_MASK = "已保密";
    /** 与保密产品同计划联产的普通产品: 成本与保密产品分摊, 单独给会泄露 —— 中性措辞, 不打「保密」标签。 */
    public static final String CO_PRODUCT_MASK = "不可单独计算";

    public String render(OperatingReportSnapshot snapshot, boolean canViewPrices) {
        String language = RequestLocaleContext.currentLanguage();
        if (snapshot.status() == OperatingReportSnapshot.Status.FAILED) {
            return "生成失败：" + failure(snapshot).reason();
        }
        StringBuilder text = new StringBuilder("# 经营分析报告\n\n报告期间：")
                .append(snapshot.periodStart()).append(" 至 ").append(snapshot.periodEnd())
                .append("\n取数时间：").append(snapshot.fetchedAt()).append("\n\n");
        if (noOrders(snapshot)) text.append("> ").append(choose(language, NO_DATA_NOTICE,
                "There were no sales orders in this period. Choose a period with orders to analyze sales.",
                "In questo periodo non ci sono ordini di vendita. Per analizzare le vendite, scegli un periodo con ordini."))
                .append("\n\n");
        for (OperatingReportSnapshot.Section section : snapshot.sections()) {
            if (section.priceSensitive() && !canViewPrices) continue;
            text.append("## ").append(label(section.title())).append("\n")
                    .append(label(section.basis())).append("\n\n");
            for (OperatingReportSnapshot.Metric metric : section.metrics()) {
                text.append("- ").append(label(metric.label())).append("：");
                if (metric.value() == null && PROCESS_SECRET_MASK.equals(metric.missingReason())) text.append(PROCESS_SECRET_MASK);
                else if (metric.value() == null && CO_PRODUCT_MASK.equals(metric.missingReason())) text.append(CO_PRODUCT_MASK);
                else if (metric.value() == null) text.append("数据缺失（").append(label(metric.missingReason())).append("）");
                else text.append(plain(metric)).append(label(metric.unit()));
                if (metric.coverage() != null) text.append("；覆盖率 ")
                        .append(metric.coverage().multiply(java.math.BigDecimal.valueOf(100)).setScale(1, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()).append('%');
                else if (metric.missingReason() != null && metric.value() != null)
                    text.append("；").append(label(metric.missingReason()));
                text.append('\n');
            }
            if (section.metrics().isEmpty()) text.append("- 无查询记录；覆盖率不可计算\n");
            text.append('\n');
        }
        text.append("## 数据来源与统计口径\n");
        for (OperatingReportSnapshot.SourceReceipt source : snapshot.sources()) {
            text.append("- ").append(label(sourceName(source.endpoint()))).append("；")
                    .append(label(sourceBasis(source.basis()))).append("；取数时间 ").append(label(source.fetchedAt())).append('\n');
        }
        text.append('\n');
        if (canViewPrices) {
            text.append(switch (language) {
                case "en-US" -> "## Findings and next steps\n";
                case "it-IT" -> "## Conclusioni e prossimi passi\n";
                default -> "## 经营解读与建议\n";
            });
            Map<String, OperatingReportSnapshot.Metric> metrics = metricsById(snapshot);
            boolean any = false;
            if (snapshot.insights() != null) for (var insight : snapshot.insights()) {
                if (insight.kind() == OperatingReportSnapshot.InsightKind.NARRATIVE) {
                    var filled = fillNarrative(insight.text() == null ? "" : insight.text(), metrics);
                    if (filled.isPresent()) { text.append("- ").append(label(filled.get())).append('\n'); any = true; }
                    continue;
                }
                var metric = metrics.get(insight.metricId());
                if (metric == null) continue;
                any = true;
                text.append("- ").append(label(OperatingReportOutputText.metricLabel(metric, language)))
                        .append(choose(language, "：", ": ", ": "));
                text.append(OperatingReportOutputText.reason(insight.kind(), language));
                if (!"zh-CN".equals(language)) text.append(' ');
                text.append(OperatingReportOutputText.action(insight.action(), language)).append('\n');
            }
            var orders = metrics.get("sales.orders");
            if (orders != null && orders.value() != null && orders.value().signum() == 0) {
                String notice = switch (language) {
                    case "en-US" -> "- There were no sales orders from %s to %s. Use the monthly finance figures and the current stock and receivables balances separately.\n";
                    case "it-IT" -> "- Dal %s al %s non ci sono stati ordini di vendita. Consulta a parte i dati finanziari del mese e i saldi di scorte e crediti verso clienti alla data di estrazione.\n";
                    default -> "- 本期（%s 至 %s）没有销售订单：销售额、环比同比、毛利与业务员、地区排行均无可分析的发生额；这是业务本身为零，不是数据丢失。财务段为所在自然月口径，库存与应收为取数时点余额，可单独参考。\n";
                };
                text.append(notice.formatted(snapshot.periodStart(), snapshot.periodEnd()));
                any = true;
            }
            if (!any) text.append(switch (language) {
                case "en-US" -> "There are no verified findings for this period. See the figures above.\n";
                case "it-IT" -> "Per questo periodo non ci sono conclusioni verificate. Consulta i valori qui sopra.\n";
                default -> "本期未生成可展示的业务结论；数字见上方各项数据。\n";
            });
            appendFollowUp(text, snapshot, metrics);
        } else text.append(choose(language, "财务段落与 AI 财务解读已按价格权限裁剪。\n",
                "Financial figures and analysis are hidden because you lack price access.\n",
                "I dati e l'analisi finanziaria sono nascosti perché non hai accesso ai prezzi.\n"));
        return text.toString();
    }

    /** 模型常把 JSON 包在 ``` 围栏 (带不带 json 标记都有) 或前后加一句说明: 取第一个 { 到最后一个 } 之间; 内容仍须通过全部结构与指标校验。 */
    static String extractJson(String raw) {
        String s = raw == null ? "" : raw.trim();
        int a = s.indexOf('{'), b = s.lastIndexOf('}');
        return a >= 0 && b > a ? s.substring(a, b + 1) : s;
    }

    static final String NO_DATA_NOTICE = "所选期间内没有销售订单，下面各项销售数字为 0 属于业务本身为零，并非数据丢失。建议换一个有订单的日期或月份重新生成。";

    static boolean noOrders(OperatingReportSnapshot snapshot) {
        var orders = metricsById(snapshot).get("sales.orders");
        return orders != null && orders.value() != null && orders.value().signum() == 0;
    }

    /** 列表预览用的一句话摘要: 全 0 期间给明确提示, 否则取首条可显示的业务结论; 没有返回 null 由调用方回退。 */
    public String previewLine(OperatingReportSnapshot snapshot) {
        if (snapshot.status() != OperatingReportSnapshot.Status.SUCCESS || snapshot.sections() == null) return null;
        if (noOrders(snapshot)) return switch (RequestLocaleContext.currentLanguage()) {
            case "en-US" -> "There were no sales orders in this period. Choose a period with orders to analyze sales.";
            case "it-IT" -> "In questo periodo non ci sono ordini di vendita. Per analizzare le vendite, scegli un periodo con ordini.";
            default -> "该期间没有销售订单，各项销售数据为 0，建议换一个有订单的期间。";
        };
        var metrics = metricsById(snapshot);
        if (snapshot.insights() != null) for (var insight : snapshot.insights())
            if (insight.kind() == OperatingReportSnapshot.InsightKind.NARRATIVE) {
                var filled = fillNarrative(insight.text() == null ? "" : insight.text(), metrics);
                if (filled.isPresent()) return filled.get();
            }
        return null;
    }

    /** 跟进分析: 由已校验的解读动作汇总, 每条说清跟进什么; 没有可跟进项就如实写明。 */
    private void appendFollowUp(StringBuilder text, OperatingReportSnapshot snapshot, Map<String, OperatingReportSnapshot.Metric> metrics) {
        String language = RequestLocaleContext.currentLanguage();
        java.util.LinkedHashSet<String> items = new java.util.LinkedHashSet<>();
        if (snapshot.insights() != null) for (var insight : snapshot.insights()) {
            if (insight.kind() == OperatingReportSnapshot.InsightKind.NARRATIVE || insight.action() == null) continue;
            var metric = metrics.get(insight.metricId());
            items.add((metric == null ? "" : label(OperatingReportOutputText.metricLabel(metric, language))
                    + choose(language, "：", ": ", ": ")) + actionText(insight.action()));
        }
        items.addAll(signalGaps(metrics));
        text.append(switch (language) {
            case "en-US" -> "\n## Follow-up checks\n";
            case "it-IT" -> "\n## Controlli da seguire\n";
            default -> "\n## 跟进分析\n";
        });
        if (items.isEmpty()) text.append(switch (language) {
            case "en-US" -> "- This period's figures show no gaps that need a separate follow-up. Continue the usual checks on sales, payments and stock.\n";
            case "it-IT" -> "- I dati del periodo non mostrano lacune da verificare a parte. Continua i controlli abituali su vendite, pagamenti e scorte.\n";
            default -> "- 本期数据没有需要专门跟进的缺口，可按日常节奏复核销售、回款与库存。\n";
        });
        else for (String item : items) text.append("- ").append(item).append('\n');
    }

    private static java.math.BigDecimal val(Map<String, OperatingReportSnapshot.Metric> metrics, String id) {
        var m = metrics.get(id);
        return m == null ? null : m.value();
    }

    private static java.math.BigDecimal positive(Map<String, OperatingReportSnapshot.Metric> metrics, String id) {
        var v = val(metrics, id);
        return v != null && v.signum() > 0 ? v : null;
    }

    /** 跟进分析的缺口信号: 只读报告已算出的指标 (逾期应收 / 成本缺失 / 业务员与地址缺口 / 负毛利产品), 不新造数字; 没有信号返回空。 */
    static java.util.List<String> signalGaps(Map<String, OperatingReportSnapshot.Metric> metrics) {
        String language = RequestLocaleContext.currentLanguage();
        java.util.List<String> out = new java.util.ArrayList<>();
        java.math.BigDecimal overdue = null;
        for (String b : new String[]{"days1_30", "days31_60", "days61_90", "days91_120", "days120plus"}) {
            var v = val(metrics, "aging." + b);
            if (v != null) overdue = overdue == null ? v : overdue.add(v);
        }
        if (overdue != null && overdue.signum() > 0) {
            var over90 = positive(metrics, "aging.over90");
            String total = choose(language, "逾期应收：共 %s 元", "Overdue accounts receivable total %s CNY",
                    "I crediti scaduti verso clienti ammontano a %s CNY").formatted(display(overdue, "元"));
            String older = over90 == null ? "" : choose(language, "，其中 90 天以上 %s 元",
                    ", including %s CNY overdue by more than 90 days",
                    ", di cui %s CNY scaduti da oltre 90 giorni").formatted(display(over90, "元"));
            out.add(total + older + choose(language, "，", ". ", ". ") + actionText(OperatingReportSnapshot.Action.FOLLOW_UP_COLLECTION));
        }
        var cost = metrics.get("margin.cost");
        if (cost != null && cost.value() == null && !PROCESS_SECRET_MASK.equals(cost.missingReason()) && !CO_PRODUCT_MASK.equals(cost.missingReason())) {
            out.add(choose(language, "产品成本整体缺失，毛利无法确认：",
                    "Product costs are missing, so the gross margin cannot be confirmed. ",
                    "Mancano i costi dei prodotti, quindi non è possibile confermare il margine lordo. ")
                    + actionText(OperatingReportSnapshot.Action.VERIFY_COST));
        } else if (cost != null && cost.coverage() != null && cost.coverage().compareTo(java.math.BigDecimal.ONE) < 0) {
            String coverage = cost.coverage().movePointRight(2).setScale(1, java.math.RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString();
            out.add(choose(language, "成本覆盖率仅 %s%%，未覆盖部分的毛利不可确认：",
                    "Cost records cover only %s%%. The rest of the gross margin cannot be confirmed. ",
                    "I dati sui costi coprono solo il %s%%. Il margine lordo per le voci rimanenti non è verificabile. ")
                    .formatted(coverage) + actionText(OperatingReportSnapshot.Action.VERIFY_COST));
        }
        var unassigned = positive(metrics, "salesperson.unassigned");
        var unassignedOrders = positive(metrics, "sales.unassigned");
        if (unassigned != null || unassignedOrders != null) {
            String orders = unassignedOrders == null ? "" : choose(language, "未填业务员订单 %s 单",
                    "%s orders without a salesperson", "%s ordini senza addetto alle vendite")
                    .formatted(display(unassignedOrders, "单"));
            String sales = unassigned == null ? "" : (orders.isEmpty() ? "" : choose(language, "，", ", ", ", "))
                    + choose(language, "销售额 %s 元", "%s CNY in sales", "%s CNY di vendite")
                    .formatted(display(unassigned, "元"));
            out.add(choose(language, "业务员归属缺口：", "Missing salesperson assignments: ", "Addetti alle vendite mancanti: ")
                    + orders + sales + choose(language, "，", ". ", ". ") + actionText(OperatingReportSnapshot.Action.VERIFY_SALESPERSON));
        }
        var noAddress = positive(metrics, "province.noAddress");
        var unrecognized = positive(metrics, "province.unrecognized");
        if (noAddress != null || unrecognized != null) {
            String missing = noAddress == null ? "" : choose(language, "地址未填销售额 %s 元",
                    "%s CNY in sales without an address", "%s CNY di vendite senza indirizzo")
                    .formatted(display(noAddress, "元"));
            String unknown = unrecognized == null ? "" : (missing.isEmpty() ? "" : choose(language, "，", ", ", ", "))
                    + choose(language, "无法识别地区销售额 %s 元", "%s CNY in sales for an unknown region",
                    "%s CNY di vendite in una zona non riconosciuta").formatted(display(unrecognized, "元"));
            out.add(choose(language, "地区归属缺口：", "Missing sales regions: ", "Zone di vendita mancanti: ")
                    + missing + unknown + choose(language, "，", ". ", ". ") + actionText(OperatingReportSnapshot.Action.VERIFY_ADDRESS));
        }
        java.util.LinkedHashSet<String> negative = new java.util.LinkedHashSet<>();
        for (var m : metrics.values()) {
            if (m.id() != null && (m.id().startsWith("marginLow.") || m.id().startsWith("marginHigh.")) && m.id().endsWith(".rate")
                    && m.value() != null && m.value().signum() < 0)
                negative.add(OperatingReportOutputText.metricLabel(m, language) + " " + display(m.value(), "%") + "%");
        }
        if (!negative.isEmpty()) out.add(choose(language, "产品毛利率为负：", "Products with a negative gross margin: ",
                "Prodotti con margine lordo negativo: ") + String.join(choose(language, "、", ", ", ", "), negative)
                + choose(language, "，", ". ", ". ") + actionText(OperatingReportSnapshot.Action.REVIEW_PROFIT));
        return out;
    }

    private static String actionText(OperatingReportSnapshot.Action action) {
        return OperatingReportOutputText.action(action, RequestLocaleContext.currentLanguage());
    }

    /** 数字展示: 百分比取整, 金额等两位小数 (与叙述占位同口径)。 */
    private static String plain(OperatingReportSnapshot.Metric metric) {
        return display(metric.value(), metric.unit());
    }

    /** 取数来源的业务名称 (原为接口路径等开发口径)。 */
    static String sourceName(String endpoint) {
        String e = endpoint == null ? "" : endpoint;
        if (e.contains("regional-comparison")) return "地区销售对比";
        if (e.contains("salesperson-performance")) return "业务员销售业绩";
        if (e.contains("gross-margin")) return "产品毛利分析";
        if (e.contains("ar-ap/aging")) return "应收账龄";
        if (e.contains("income-statement")) return "利润表";
        if (e.contains("stock-summary")) return "库存汇总";
        return "经营数据";
    }

    static String sourceBasis(String basis) {
        if (basis == null) return "";
        return basis.replace("as of ", "截至 ").replace("; outstanding balance by due date", "，按到期日统计未收余额")
                .replace(" POSTED-only", "（仅含已过账凭证）").replace(" province", "（按省份）")
                .replace("current company-owned available remainder after reservations; Java repeatable-read", "取数时点公司自有批次可用余量（已扣除预留）")
                .replace("..", " 至 ");
    }

    public OperatingReportSnapshot.Failure failure(OperatingReportSnapshot snapshot) {
        return snapshot.failure() == null ? OperatingReportSnapshot.Failure.GENERATION_FAILED : snapshot.failure();
    }

    private String label(String text) {
        return text == null ? "覆盖率不可计算" : text.replaceAll("[\\r\\n\\t]", " ")
                .replace("<", "&lt;").replace(">", "&gt;").replace("#", "\\#");
    }
}
