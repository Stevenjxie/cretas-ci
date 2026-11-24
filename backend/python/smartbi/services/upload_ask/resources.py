"""User-facing copy for deterministic projections, keyed by plan vocabulary."""
MONTHS = {
    "en-US": "january february march april may june july august september october november december".split(),
    "it-IT": "gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre".split(),
    "zh-CN": (),
}
DATE_JOINERS = ("至", "到", "–", "—", "-", "to", "through", "until", "al", "a", "and")
ELIDED_DATE_JOINERS = ("al", "to", "–", "—", "至", "到")
NUMBER_SEPARATORS = {"zh-CN": (",", "."), "en-US": (",", "."), "it-IT": (".", ",")}

OUTCOMES = {
    "zh-CN": {
        "confidential_unsupported": "当前版本暂不支持保密工厂的上传表问数。",
        "numeric_span": "请用无歧义的格式重写完整数字，并明确它用于哪个条件。",
        "date_span": "请明确日期范围要用于哪个筛选条件或分组期间。",
        "suspected_subtotals": "数据中疑似含小计。请确认这些行是否应计入。",
        "refuse": "无法按当前口径计算，请确认上传表和筛选条件。", "clarify": "请补充需要的指标、分组或筛选条件。",
        "decision_unavailable": "暂时无法完成问数，请稍后重试。", "no_rows": "筛选范围内没有明细。",
        "mixed_units": "参与计算的数据含混用单位，请按单位分组后重试。",
        "value_absent": "所选列里没有这个值。", "unknown_column": "上传表里没有这个字段。",
        "table": "请指定要查询的上传表。", "group": "请确认用哪个字段分组。", "fuzzy": "请确认要查的完整名称。",
        "unknown_group": "未填写",
    },
    "en-US": {
        "confidential_unsupported": "This version does not support uploaded-table queries for confidential factories.",
        "numeric_span": "Please restate the full number in an unambiguous format and specify how it should be used.",
        "date_span": "Please specify which filter or grouping period uses the date range.",
        "suspected_subtotals": "The data may include subtotals. Should those rows count?",
        "refuse": "The calculation could not be verified. Check the upload and filters.",
        "clarify": "Please specify the measure, grouping, or filters.",
        "decision_unavailable": "The question could not be processed. Please try again.",
        "no_rows": "No detail rows match these filters.", "mixed_units": "The calculation combines different units. Specify a unit.",
        "value_absent": "The selected column does not contain that value.", "unknown_column": "The upload does not contain that column.",
        "table": "Which upload should be queried?", "group": "Which column should be used for grouping?",
        "fuzzy": "Please confirm the full name.", "unknown_group": "Unspecified",
    },
    "it-IT": {
        "confidential_unsupported": "Questa versione non supporta le domande sui file delle fabbriche riservate.",
        "numeric_span": "Riscrivi il numero completo in un formato non ambiguo e indica come usarlo.",
        "date_span": "Indica il filtro o il periodo di raggruppamento a cui si applica la data.",
        "suspected_subtotals": "I dati potrebbero contenere subtotali. Queste righe vanno incluse?",
        "refuse": "Impossibile verificare il calcolo. Controlla il file e i filtri.",
        "clarify": "Specifica l’indicatore, il raggruppamento o i filtri.",
        "decision_unavailable": "Impossibile elaborare la domanda. Riprova più tardi.",
        "no_rows": "Nessuna riga corrisponde ai filtri.", "mixed_units": "Le unità sono diverse. Specifica un’unità.",
        "value_absent": "Il valore non è presente nella colonna selezionata.", "unknown_column": "La colonna non è presente nel file.",
        "table": "Quale file vuoi interrogare?", "group": "Quale colonna vuoi usare per il raggruppamento?",
        "fuzzy": "Conferma il nome completo.", "unknown_group": "Non specificato",
    },
}


def outcome_message(locale, status, code):
    words = OUTCOMES.get(locale, OUTCOMES["en-US"])
    return words.get(code, words.get(status, words["refuse"]))
WORDS = {
    "en-US": {
        "excluded_subtotals": "Excluded {n} registered subtotal rows", "suspected_subtotals": "Possible subtotals",
        "unfiltered": "No filter applied for “{value}”",
        "sum": "Total", "mean": "Average", "max": "Maximum", "min": "Minimum", "count": "Count",
        "nunique": "Distinct count", "ratio": "Ratio", "day": "day", "week": "week", "month": "month",
        "row": "row", "share": "Share", "den": "Denominator", "how": "Calculation",
        "scope": "{n} detail rows", "none": "No value", "whole": "All matching detail rows",
        "per": "{agg} per {grain}", "no_threshold": "The table provides no threshold for this judgment.",
        "all_rows": "all detail rows", "same_filters": "same filters", "parent_group": "parent group",
    },
    "zh-CN": {
        "excluded_subtotals": "已排除 {n} 条已登记的小计行", "suspected_subtotals": "疑似含小计",
        "unfiltered": "未按「{value}」筛选",
        "sum": "合计", "mean": "平均", "max": "最高", "min": "最低", "count": "计数", "nunique": "去重计数",
        "ratio": "比率", "day": "日", "week": "周", "month": "月", "row": "行", "share": "占比",
        "den": "分母", "how": "计算口径", "scope": "纳入 {n} 条明细", "none": "无有效值", "whole": "全部匹配明细",
        "per": "按{grain}{agg}", "no_threshold": "表内没有阈值，无法判断是否异常。",
        "all_rows": "全表明细", "same_filters": "同筛选范围", "parent_group": "上级分组",
    },
    "it-IT": {
        "excluded_subtotals": "Escluse {n} righe di subtotale registrate", "suspected_subtotals": "Possibili subtotali",
        "unfiltered": "Nessun filtro applicato per «{value}»",
        "sum": "Totale", "mean": "Media", "max": "Massimo", "min": "Minimo", "count": "Conteggio",
        "nunique": "Conteggio distinto", "ratio": "Rapporto", "day": "giorno", "week": "settimana",
        "month": "mese", "row": "riga", "share": "Quota", "den": "Denominatore", "how": "Calcolo",
        "scope": "{n} righe di dettaglio", "none": "Nessun valore", "whole": "Tutte le righe corrispondenti",
        "per": "{agg} per {grain}", "no_threshold": "La tabella non fornisce una soglia per questo giudizio.",
        "all_rows": "tutte le righe", "same_filters": "stessi filtri", "parent_group": "gruppo superiore",
    },
}
