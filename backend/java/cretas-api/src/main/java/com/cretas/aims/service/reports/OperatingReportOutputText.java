package com.cretas.aims.service.reports;

import com.cretas.aims.i18n.AiOutputLanguage;

import java.util.Map;

final class OperatingReportOutputText {
    private record Text(String chinese, String english, String italian) {
        String forLanguage(String language) {
            return switch (language) {
                case "en-US" -> english;
                case "it-IT" -> italian;
                default -> chinese;
            };
        }
    }

    private static final Map<OperatingReportSnapshot.Action, Text> ACTIONS = Map.of(
            OperatingReportSnapshot.Action.VERIFY_COST,
            new Text("核查并补齐成本记录。", "Check and complete the cost records.", "Controlla e completa i dati sui costi."),
            OperatingReportSnapshot.Action.VERIFY_ADDRESS,
            new Text("核查订单与客户地址。", "Check orders and customer addresses.", "Controlla gli ordini e gli indirizzi dei clienti."),
            OperatingReportSnapshot.Action.VERIFY_SALESPERSON,
            new Text("补齐订单业务员归属。", "Assign a salesperson to each order.", "Assegna un addetto alle vendite a ogni ordine."),
            OperatingReportSnapshot.Action.FOLLOW_UP_COLLECTION,
            new Text("跟进客户回款与逾期应收。", "Follow up on payments and overdue accounts receivable.",
                    "Verifica i pagamenti e i crediti scaduti verso clienti."),
            OperatingReportSnapshot.Action.REVIEW_PROFIT,
            new Text("复核已过账凭证与盈利情况。", "Review posted entries and profit.",
                    "Ricontrolla le scritture contabilizzate e l'utile."),
            OperatingReportSnapshot.Action.REVIEW_INVENTORY,
            new Text("核查库存余量与预留安排。", "Check available and reserved stock.",
                    "Controlla le scorte disponibili e quelle riservate."),
            OperatingReportSnapshot.Action.REVIEW_SALES,
            new Text("复核销售结构与比较期间。", "Check the sales mix and the comparison period.",
                    "Controlla la composizione delle vendite e il periodo di confronto.")
    );
    private static final Map<OperatingReportSnapshot.InsightKind, Text> REASONS = Map.of(
            OperatingReportSnapshot.InsightKind.MISSING_VALUE,
            new Text("数据缺失，不能据此作经营结论。", "The data needed for a conclusion is missing.",
                    "Mancano i dati necessari per trarre una conclusione."),
            OperatingReportSnapshot.InsightKind.INCOMPLETE_COVERAGE,
            new Text("数据覆盖不完整，需补齐后复核。", "Some records are missing. Complete them before reviewing the result.",
                    "Alcune registrazioni mancano. Completale prima di ricontrollare il risultato."),
            OperatingReportSnapshot.InsightKind.REVIEW_RECORDED_VALUE,
            new Text("请结合以上查询值复核。", "Check the records behind the figures shown above.",
                    "Controlla le registrazioni alla base dei valori mostrati sopra.")
    );
    private static final Map<String, Text> METRIC_LABELS = Map.of(
            "毛利率", new Text("毛利率", "gross margin percentage", "margine lordo percentuale"),
            "订单数", new Text("订单数", "order count", "numero di ordini"),
            "应收账款", new Text("应收账款", "accounts receivable", "crediti verso clienti"),
            "销售额", new Text("销售额", "sales", "vendite"),
            "产品成本", new Text("产品成本", "product costs", "costi dei prodotti")
    );

    private OperatingReportOutputText() { }

    static String choose(String language, String chinese, String english, String italian) {
        return AiOutputLanguage.choose(language, chinese, english, italian);
    }

    static String action(OperatingReportSnapshot.Action action, String language) {
        return ACTIONS.get(action).forLanguage(language);
    }

    static String reason(OperatingReportSnapshot.InsightKind kind, String language) {
        return REASONS.get(kind).forLanguage(language);
    }

    static String metricLabel(OperatingReportSnapshot.Metric metric, String language) {
        String label = metric.label();
        if (!AiOutputLanguage.foreign(language) || label == null) return label;
        String fixed = switch (metric.id()) {
            case "sales.mom" -> choose(language, label, "Sales compared with the previous period",
                    "Vendite rispetto al periodo precedente");
            case "sales.yoy" -> choose(language, label, "Sales compared with the same period last year",
                    "Vendite rispetto allo stesso periodo dell'anno precedente");
            case "aging.over90" -> choose(language, label, "Receivables overdue by more than 90 days",
                    "Crediti verso clienti scaduti da oltre 90 giorni");
            case "margin.profit" -> choose(language, label, "Gross profit covered by cost records",
                    "Utile lordo coperto dai dati sui costi");
            default -> null;
        };
        if (fixed != null) return fixed;
        for (var term : METRIC_LABELS.entrySet()) {
            if (label.endsWith(term.getKey())) {
                return label.substring(0, label.length() - term.getKey().length()) + term.getValue().forLanguage(language);
            }
        }
        return choose(language, label, "Recorded indicator", "Indicatore registrato");
    }
}
