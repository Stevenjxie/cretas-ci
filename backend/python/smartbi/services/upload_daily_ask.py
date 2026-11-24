"""Deterministic answers for simple aggregate questions on a complete upload."""
from __future__ import annotations

import re
from calendar import monthrange
from datetime import date
from decimal import Decimal, InvalidOperation
from fractions import Fraction

import pandas as pd

from smartbi.services.answer_blocks import (
    AnswerBlocks, _display_label, cached_upload_answer, conclusion, missing_field_blocks,
)
from smartbi.services.general_analysis_grounding import _THRESHOLD_FIELD
from smartbi.services.insights.answer_language import ANSWER_TERMS
from smartbi.services.materialized_analytics.compute.polars_backend import _META_LABELS
from smartbi.services.question_chart import _QUERY_DIM_WORDS, dimension_column, is_rate_column
from smartbi.services.row_level_qa import (
    MAX_TIE_ROWS, PlanError, RowLevelOutcome, _apply_filter, _date_column, _has_date_role, _metric_base,
    all_field_names, hash_escaped_column, identifier_columns, strip_code_hash, validate_plan,
)


_WORDS = {
    "daily": r"哪[一几]?天|哪[一几]?日|日[均最汇合]|按[日天]|每[日天]|单日|当天|当日|\b(?:days?|dates?|daily|giorn\w+|date)\b",
    "high": r"最高|最大|最多|\b(?:highest|max(?:imum|imums)?|massim[oaie])\b",
    "low": r"最低|最小|最少|\b(?:lowest|min(?:imum|imums)?|minim[oaie])\b",
    "mean": r"日均|平均|\b(?:average|mean|medi[oaie])\b",
    "total": r"合计|总计|汇总|累计|总量|一共|加起来|总[产销]|\b(?:total\w*|sum\w*)\b|\bsomm\w+\b",
    "all_rows": r"所有行|全部行|全表|\ball (?:the )?rows\b|\btutte le righe\b",
    "anomaly": r"异常|正常|\b(?:anomal\w*|abnormal\w*|normal|anomal[oaie])\b",
    "share": r"占比|份额|\b(?:share|percentage|quota|percentuale)\b",
}
_WORDS = {key: re.compile(pattern, re.I) for key, pattern in _WORDS.items()}
_QUOTED = re.compile(r"「([^」]+)」|«([^»]+)»|“([^”]+)”|`([^`]+)`")
_COMPLEX_SCOPE = re.compile(
    r"仅|只(?:看|算|含)|剔除|排除|筛选|大于|小于|超过|低于|工作日|节假日|周[一二三四五六日末]|上周|本周|每周|上月|本月|近\d|同比|环比|"
    r"\b(?:only|except|exclud\w*|where|above|below|before|after|between|week\w*|last|past|versus|"
    r"solo|esclus\w*|dove|sopra|sotto|prima|dopo|tra|settimana|scors\w*|ultim\w*)\b|[<>=%]", re.I,
)
_TOTAL_LABEL = re.compile(r"合计|总计|总量|一共|总产|\btotal\w*\b", re.I)
_GROUP_FIELD = re.compile(
    r"(?:按|以|各|每)\s*@|@\s*分组|\b(?:by|per|(?:for )?each|ogni|ciascun[oa]?)\s+"
    r"(?:(?:code in|codice della colonna|(?:the )?column)\s+)?@", re.I,
)
_GROUP_BY_DAY = re.compile(r"(?:按|逐)(?:日期|[日天])|每日|每天|\b(?:by (?:date|day)|per (?:day|(?:ogni )?giorno|data))\b", re.I)
_PRODUCT_CODES = {"产品id", "产品编码", "product id", "sku", "codice prodotto"}
_PRODUCTION = re.compile(
    r"(?<![好不良次废])产量|\b(?:(?:daily(?: average)?|average daily|total) production|production quantity|quantity produced|"
    r"produzione (?:totale|(?:media )?giornaliera)|quantità prodotta)\b", re.I,
)
_PRODUCTION_HEADERS = {"产量", "总产量", "生产量", "production", "production quantity", "produzione", "quantità prodotta"}
_ADDITIVE = re.compile(
    r"产量|数量|销量|出货量|入库量|出库量|件数|批数|重量|金额|营业额|收入|支出|用量|工时|良品数|废品数|"
    r"\b(?:production|output|quantity|units|weight|count|volume|revenue|sales amount|consumption|"
    r"produzione|quantità|pezzi|peso|ricavi|consumo)\b", re.I,
)
_INTENSIVE = re.compile(
    r"单价|均价|平均|单位成本|单耗|温度|湿度|压力|库存|人数|价格|评分|指数|累计|余额|期末|"
    r"\b(?:unit (?:price|cost)|price|average|mean|temperature|humidity|pressure|stock|inventory|"
    r"headcount|rating|index|cumulative|running total|balance|prezzo|medi[oaie]|temperatura|umidità|"
    r"pressione|giacenza|cumulativ\w*|saldo)\b", re.I,
)
_UNIT_HEADER = re.compile(r"^(?:单位|计量单位|unit|uom|unità|unità di misura)$", re.I)
_UNIT_IN_FIELD = re.compile(r"(?<![A-Za-z])(?:kg|g|mg|lb|t|l|ml|kwh|usd|eur|cny)\b|公斤|千克|吨|元|卷|箱|件|批|升", re.I)
_USES_ROW_UNIT = re.compile(
    r"产量|数量|销量|出货量|入库量|出库量|用量|重量|\b(?:production|output|quantity|weight|volume|consumption|"
    r"produzione|quantità|peso|consumo)\b", re.I,
)
_GROUPED_NUMBER = re.compile(r"[+-]?\d{1,3}(?:,\d{3})+(?:\.\d+)?")
_REASON = re.compile(r"原因|归因|\b(?:cause|reason|causa|motivo)\b", re.I)
_SUMMARY_LABELS = {label.casefold() for label in _META_LABELS} | {"subtotal", "grand total", "totale", "subtotale"}

_MONTHS = dict(zip(
    "january february march april may june july august september october november december "
    "gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre".split(),
    list(range(1, 13)) * 2,
))
_MONTH_NAME = "|".join(_MONTHS)
_CALENDAR = re.compile(
    rf"(?<![\d-])(?P<iso_year>\d{{4}})-(?P<iso_month>\d{{1,2}})(?:-(?P<iso_day>\d{{1,2}}))?(?![\d-])"
    rf"|(?:(?P<zh_year>\d{{4}})年\s*)?(?<!\d)(?P<zh_month>\d{{1,2}})\s*月(?:\s*(?P<zh_day>\d{{1,2}})\s*[日号])?"
    rf"|\b(?:(?P<it_day>\d{{1,2}})\s+)?(?P<month_name>{_MONTH_NAME})"
    rf"(?:\s+(?P<en_day>\d{{1,2}})(?:st|nd|rd|th)?(?=\b))?(?:,?\s+(?P<year>\d{{4}}))?\b", re.I,
)

# Match complete questions after replacing resolved fields and calendar literals.
# Every remaining word must belong to the requested operation, not a row filter.
_EN_TOTAL = r"(?:(?:what (?:is|was) (?:the )?)?total (?:for |of )?@|sum (?:of )?@)"
_IT_TOTAL = r"(?:(?:qual è (?:il )?|quanto fa (?:il )?)?totale (?:di |per )?@|somma (?:di )?@)"
_EN_GROUP = r"(?:by |for each )(?:column )?~"
_IT_GROUP = r"per (?:ogni |ciascun[oa]? )?(?:colonna )?~"
_EN_DAILY = r"(?:daily (?:average|mean|highest|lowest|maximum|minimum)|(?:average|mean|highest|lowest|maximum|minimum)(?: daily)?)"
_IT_DAILY = r"(?:media|massimo|minimo)(?: giornalier[aoie])?"
_EN_DAY_ROLLUP = r"sum @ by ~(?: and report (?:both |the )?dates and (?:quantities|values)(?: in kg)?)?"
_IT_DAY_ROLLUP = r"somma @ per ~(?: e indica (?:le due )?date e i valori(?: in kg)?)?"
_ZH_DAY_ROLLUP = r"按~(?:列出每天)?(?:汇总)?@(?:的合计)?"
# Only these complete forms may describe the calculation in a second clause.
# In particular, "prima" here orders the sums and does not restrict the dates.
_DAILY_MEAN_FORM = re.compile(
    r"(?:(?:当前选中表里?[ ,]*)?(?:@(?:的)?(?:日均值?|每[日天]平均(?:值)?)|(?:日均|每[日天]平均)@)(?:是?多少)?(?: kg)?)"
    r"|当前选中表先按~求每天的@合计,\s*再对有记录的~求平均,\s*日均@是多少(?: kg)?"
    r"|(?:what (?:is|was) (?:the )?)?(?:daily average|average daily) (?:for |of )?@(?: in kg)?(?: in the selected table)?"
    r"|what (?:is|was) (?:the )?daily average @ in kg\?\s*sum @ for each ~ first,\s*then average the daily totals across the selected table"
    r"|(?:qual è la )?(?:media giornaliera (?:di |per )?@|@ media giornaliera)(?: in kg)?(?: nella tabella selezionata)?"
    r"|qual è la @ media giornaliera in kg\?\s*somma prima la colonna @ per ciascuna ~ e calcola la media dei totali giornalieri della tabella selezionata",
    re.I,
)
_GROUP_INTENT = re.compile(
    r"按(?!日期|[日天])|分组|(?:各|每)(?:个?月|周|种?产品)|"
    r"\b(?:by|for each|per (?:ogni|ciascun[oa]?)|per (?:mese|settimana|prodotto|reparto|turno|linea)|"
    r"monthly|weekly|month by month|week by week)\b|"
    r"\bper ~,|\b(?:produzione media giornaliera|media giornaliera (?:di|per) .+) per "
    r"(?!(?:il|la|i|le|lo|gli)\b)(?:\w|~)", re.I,
)
_MONTH_GROUP = r"月份?|month(?:ly)?|mese"
_WEEK_GROUP = r"周|week(?:ly)?|settimana"
_PRODUCT_GROUP = r"产品|products?|prodott[oi]"
_BUCKET = r"(?:[\w]+?|~)"
_ZH_GROUP_MEAN = r"(?:日均|每[日天]平均(?:值)?)"
_EN_GROUP_MEAN = r"(?:average daily|daily average|mean daily|daily mean)"
_GROUPED_MEAN_FORMS = (
    rf"按(?P<group>{_BUCKET})(?:的|分组,?\s*|分别计算)?(?:{_ZH_GROUP_MEAN}@|@(?:的)?{_ZH_GROUP_MEAN})(?:是?多少)?(?: kg)?"
    r"(?::先按~汇总@,\s*再分别计算每个月有记录~的日均 kg)?",
    rf"(?:各|每)(?:个|种)?(?P<group>{_BUCKET})(?:的)?(?:{_ZH_GROUP_MEAN}@|@(?:的)?{_ZH_GROUP_MEAN})(?:是?多少)?(?: kg)?",
    rf"(?P<group>{_BUCKET})(?:分组)?的{_ZH_GROUP_MEAN}@(?:是?多少)?(?: kg)?",
    rf"for each (?P<group>{_BUCKET}),\s*(?:what is the )?{_EN_GROUP_MEAN} (?:for |of )?@(?: in kg)?"
    r"(?:\?\s*sum @ by ~,\s*then average recorded days separately within each month)?",
    rf"(?:what is the )?{_EN_GROUP_MEAN} (?:for |of )?@(?: in kg)? (?:by|per|for each) (?P<group>{_BUCKET})(?: in kg)?",
    rf"(?:what is the )?(?P<group>monthly|weekly) {_EN_GROUP_MEAN} (?:for |of )?@(?: in kg)?",
    rf"(?:what is the )?{_EN_GROUP_MEAN} (?:for |of )?@(?: in kg)? (?P<group>month|week) by (?P=group)",
    rf"per (?:ogni |ciascun[oa]? )?(?P<group>{_BUCKET}),\s*(?:qual è la )?"
    r"(?:@ media giornaliera|media giornaliera (?:di |per )?@)(?: in kg)?"
    r"(?:\?\s*somma @ per ~ e calcola la media dei giorni registrati separatamente per ciascun mese)?",
    rf"(?:qual è la )?(?:@ media giornaliera|media giornaliera (?:di |per )?@)(?: in kg)? "
    rf"per (?:ogni |ciascun[oa]? )?(?P<group>{_BUCKET})(?: in kg)?",
)
_GROUPED_MEAN_FORMS = tuple(re.compile(form, re.I) for form in _GROUPED_MEAN_FORMS)
_QUESTION_FORMS = {
    "total": (
        r"(?:当前选中表里,?\s*)?(?:总@|@(?:列)?(?:所有(?:明细)?行|全部行|全表)?(?:合计|总计|总量|加起来一共|一共|总共))(?:是?多少)?(?: kg)?",
        rf"{_EN_TOTAL}(?: across all (?:detail )?rows| in the selected table)?",
        r"what (?:is|was) the total @ in the @ column \(kg\), summed over all rows in the selected table",
        rf"{_IT_TOTAL}(?: per tutte le righe(?: di dettaglio)?| nella tabella selezionata)?",
        r"qual è la @ totale nella colonna @ \(kg\), sommando tutte le righe della tabella selezionata",
    ),
    "group": (
        rf"(?:{_ZH_DAY_ROLLUP}|按~分组,\s*各产品的@合计分别是多少(?: kg)?|按~汇总(?:全部明细的)?@)(?:,\s*并给出占比)?",
        rf"{_EN_TOTAL} {_EN_GROUP}(?: and report (?:each|the) share)?",
        r"how much was produced \(in kg\) for each code in ~[?.]\s*sum @ separately for each code",
        rf"{_IT_TOTAL} {_IT_GROUP}(?: e indica la percentuale)?",
        r"quanto è stato prodotto \(in kg\) per ciascun codice della colonna ~[?.]\s*somma @ separatamente per ogni codice",
    ),
    "daily": (
        r"(?:哪天的@(?:最高|最低)|@(?:的)?日(?:均值?|最高|最低|最大|最小)(?:和日(?:最高|最低|最大|最小)|、日最高和日最低)?(?:合格率)?(?:分别)?是?多少|@日最大是?多少)",
        r"#\s*(?:的)?(?:哪天的@(?:最高|最低)|@日均和日最高是多少)",
        r"按~汇总@,\s*最高和最低分别是哪一天、多少 kg",
        rf"what (?:is|was|were) (?:the )?{_EN_DAILY}(?:(?:, {_EN_DAILY},)? and {_EN_DAILY})? (?:for )?@(?: in #)?",
        r"which (?:day|date) had the (?:highest|lowest) @(?: in #)?",
        rf"which dates had the highest and lowest daily @\?\s*{_EN_DAY_ROLLUP}",
        rf"qual(?:i sono| è) la {_IT_DAILY}(?:(?:, il {_IT_DAILY})? e il {_IT_DAILY})? di @(?: a #)?",
        r"quali sono la media e il massimo giornalieri di @(?: a #)?",
        r"quale giorno ha avuto il (?:massimo|minimo) di @(?: a #)?",
        rf"in quali giorni sono stati registrati il massimo e il minimo della @ giornaliera\?\s*{_IT_DAY_ROLLUP}",
    ),
    "anomaly": (
        r"#\s*的总@是否异常[?]\s*表中能证实什么原因[?]\s*若缺少阈值或原因字段,\s*请说明",
        r"was total @ on # anomalous\?\s*which cause is established by the table columns\?\s*say if a threshold or cause data is missing",
        r"la @ totale dell['’]# è anomala\?\s*quale causa è dimostrata dalle colonne della tabella\?\s*indica se mancano una soglia o dati sulla causa",
    ),
}
_QUESTION_FORMS = {key: re.compile("|".join(f"(?:{pattern})" for pattern in forms), re.I)
                   for key, forms in _QUESTION_FORMS.items()}

_TEXT = {
    "zh-CN": dict(
        total="{metric}合计：{value}", grouped="按{group}汇总{metric}：", mean="有记录日的日均{metric}：{value}",
        weighted_mean="按分子、分母合计加权的{metric}：{value}",
        high="日最高{metric}：{value}（{days}）", low="日最低{metric}：{value}（{days}）", ties="共 {count} 天并列",
        observed="{day} 的{metric}合计：{value}",
        anomaly="源表缺少异常阈值和原因字段，无法判定是否异常或归因。",
        range="实际记录范围 {start} 至 {end}，共 {count} 天。", day_chart="每日{metric}",
        no_ratio="源表缺少可用的分子和分母，无法计算{metric}。",
        no_values="所问范围内没有可完整核算的{metric}数据。", mixed="源表的{metric}单位不一致或缺失，无法直接相加。",
    ),
    "en-US": dict(
        total="Total for {metric}: {value}", grouped="Totals for {metric} by {group}:", mean="Daily average for {metric} on recorded days: {value}",
        weighted_mean="Weighted average for {metric} from the summed numerator and denominator: {value}",
        high="Highest daily {metric}: {value} ({days})", low="Lowest daily {metric}: {value} ({days})", ties="{count} days tied",
        observed="Total for {metric} on {day}: {value}",
        anomaly="The source lacks an anomaly threshold and a cause field. It cannot establish whether the result was anomalous or explain its cause.",
        range="Recorded dates: {start} to {end} ({count} days).", day_chart="Daily {metric}",
        no_ratio="The source lacks a usable numerator and denominator for {metric}.",
        no_values="The requested period lacks complete data for {metric}.", mixed="Units for {metric} are missing or mixed, so the values cannot be added directly.",
    ),
    "it-IT": dict(
        total="Totale per {metric}: {value}", grouped="Totali per {metric} raggruppati per {group}:", mean="Media giornaliera per {metric} nei giorni registrati: {value}",
        weighted_mean="Media ponderata per {metric}, calcolata sui totali del numeratore e del denominatore: {value}",
        high="Massimo giornaliero per {metric}: {value} ({days})", low="Minimo giornaliero per {metric}: {value} ({days})", ties="{count} giorni a pari merito",
        observed="Totale per {metric} del {day}: {value}",
        anomaly="Nella fonte mancano una soglia di anomalia e un campo per la causa. Non è possibile stabilire se il valore sia anomalo né determinarne la causa.",
        range="Date registrate: dal {start} al {end} ({count} giorni).", day_chart="Valori giornalieri per {metric}",
        no_ratio="Nella fonte mancano un numeratore e un denominatore utilizzabili per {metric}.",
        no_values="Il periodo richiesto non contiene dati completi per {metric}.", mixed="Le unità per {metric} mancano o sono diverse. I valori non si possono sommare direttamente.",
    ),
}
_PRODUCTION_LABELS = {"zh-CN": "产量", "en-US": "Production", "it-IT": "Produzione"}
_DATE_LABELS = {"zh-CN": "日期", "en-US": "date", "it-IT": "data"}
_GROUP_MEAN_TEXT = {
    "zh-CN": ("按{group}的{metric}日均（仅有记录的日期）", "{count} 天", "月", "周（周一起始）", "产品",
              "无法按所问分组计算日均。请明确分组字段与筛选范围，并确认源表包含日期和指标。"),
    "en-US": ("Daily average for {metric} by {group} (recorded days only)", "{count} days", "month",
              "week (starting Monday)", "product",
              "The daily average cannot be calculated for the requested groups. Please specify the grouping field and filters, and check that the source contains dates and the metric."),
    "it-IT": ("Media giornaliera per {metric} per {group} (solo giorni registrati)", "{count} giorni", "mese",
              "settimana (da lunedì)", "prodotto",
              "Non è possibile calcolare la media giornaliera per i gruppi richiesti. Specificare il campo di raggruppamento e i filtri e verificare che la fonte contenga le date e l’indicatore."),
}
_DAILY_PERIOD = re.compile(
    r"日均|日平均|日(?:产量|最高|最低|最大|最小|总量|合计)|每(?:一)?[日天]|单日|逐[日天]|按[日天]|"
    r"(?:哪[一几]?|同一|一)[日天]|(?:具体|哪个?|什么)日期|日期(?:是什么|是哪天)|"
    r"\b(?:daily|day[- ]by[- ]day|(?:by|per|each|every|which|what|a|one|single|same|average|typical|peak)[ -]days?|"
    r"(?:which|what) (?:calendar |specific |recorded |actual )?dates?|on (?:which|what) days?|giornalier\w*|quotidian\w*|"
    r"(?:qual[ei]|ogni|ciascun[oa]?|al|un[oa]?|per) (?:giorn[oi]|giornat[ae])|(?:che|quale) data|giorno per giorno|al dì)\b", re.I,
)
_DAILY_STATS = {
    "mean": re.compile(r"日均|平均|均值|\b(?:averag\w*|avg\.?|mean|medi[oaie]|mediamente|in media)\b", re.I),
    "high": re.compile(r"最高|最大|最多|峰值|达峰|\b(?:highest|most|peak\w*|max(?:imums?)?|top|largest|biggest|massim[oaie]|più (?:alt\w*|elevat\w*|grande)|picco|di più|giorno migliore)\b", re.I),
    "low": re.compile(r"最低|最小|最少|谷值|\b(?:lowest|least|bottom|smallest|min(?:imums?)?|minim[oaie]|più (?:bass\w*|piccol\w*)|punto più basso|di meno|giorno peggiore|quello peggiore)\b", re.I),
    "total": _WORDS["total"],
}
_DAY_SERIES_REQUEST = re.compile(r"每(?:一)?[日天]|逐[日天]|\b(?:daily|each day|per day|giornalier\w*|ogni giorno)\b", re.I)
_ASK_FOR_VALUES = re.compile(r"多少|列出|给出|\b(?:give|list|show|how much|what (?:is|are|was)|quanto|quanta|mostra)\b", re.I)
_ASK_WHEN_EXTREME = re.compile(
    r"何时.*(?:达峰|最高|最低)|\b(?:when|quando)\b.*\b(?:peak\w*|picco)\b", re.I,
)
_DAY_SELECTION = re.compile(
    r"周[一二三四五六日末]|工作日|节假日|\b(?:weekends?|weekdays?|(?:mon|tues|wednes|thurs|fri|satur|sun)days?|"
    r"fine settimana|feriali|sabato|domenica|lunedì|martedì|mercoledì|giovedì|venerdì)\b", re.I,
)
_DAILY_REFUSAL = {
    "zh-CN": "无法按所问口径计算日级统计。请明确指标、分组及筛选范围，并确认源表包含日期和指标。",
    "en-US": "The requested daily statistics cannot be calculated. Please clarify the metric, grouping and filters, and check that the source contains dates and the metric.",
    "it-IT": "Non è possibile calcolare le statistiche giornaliere richieste. Specificare l’indicatore, il raggruppamento e i filtri e verificare che la fonte contenga le date e l’indicatore.",
}
_UNITS = {
    "公斤": ("kg", "kg"), "千克": ("kg", "kg"), "吨": ("t", "t"), "元": ("CNY", "CNY"),
    "件": ("pcs", "pz"), "箱": ("boxes", "scatole"),
}


def _daily_stats(question: str) -> set[str]:
    bare = _QUOTED.sub(" ", question)
    stats = {name for name, pattern in _DAILY_STATS.items() if name != "total" and pattern.search(bare)}
    # In "highest daily totals", "totals" describes the input to max.
    if stats:
        return stats
    if _WORDS["total"].search(bare) or (
        _DAY_SERIES_REQUEST.search(bare) and _ASK_FOR_VALUES.search(bare)
        and (_ADDITIVE.search(question) or _PRODUCTION_MENTION.search(bare))
    ):
        return {"total"}
    return set()


def _separate_daily_statistics(question: str, stats: set[str]) -> bool:
    if len(stats) == 1:
        return True
    bare = _QUOTED.sub(" ", question)
    mentions = sorted((match.start(), match.end(), stat)
                      for stat in stats for match in _DAILY_STATS[stat].finditer(bare))
    return all(left[2] == right[2] or re.search(
        r"[,，、.。;；?？]|和|与|及|\b(?:and|e)\b", bare[left[1]:right[0]], re.I,
    ) for left, right in zip(mentions, mentions[1:]))


def daily_request(question: str) -> bool:
    bare = _QUOTED.sub(" ", question)
    stats = _daily_stats(question)
    return bool(stats and (_DAILY_PERIOD.search(bare) or _ASK_WHEN_EXTREME.search(bare)
                           or re.search(r"giorno migliore", bare, re.I)
                           or ("mean" in stats and _DAY_SELECTION.search(bare))))


_DAY_LOOKUP = re.compile(r"哪[一几]?[日天]|\b(?:which|what) (?:day|date)\b|\bquale giorno\b", re.I)
_DAY_AGGREGATION = re.compile(
    r"每[日天]|按[日天]|单日|合计|汇总|\b(?:daily|totals?|aggregat\w*|giornalier\w*|total[ei])\b", re.I,
)


def single_row_day_lookup(question, frame, field_meta) -> bool:
    """Keep the existing row-location behavior when a day is already one row."""
    bare = _QUOTED.sub(" ", question)
    if not (_DAY_LOOKUP.search(bare) and not _DAY_AGGREGATION.search(bare) and _daily_stats(bare) <= {"high", "low"}):
        return False
    if not frame.columns.is_unique:
        return False
    _, dates = _date_column(frame, field_meta)
    return dates is not None and dates.is_unique


def daily_refusal(question: str, locale: str) -> RowLevelOutcome:
    return grouped_daily_refusal(locale) if grouped_daily_request(question) else RowLevelOutcome(
        "text_listing", _DAILY_REFUSAL[locale],
    )


_EXTREME_FOLLOWUP = re.compile(
    r"(?:(?:那|那么|再看|还有)?(?:最[低高小大少多]|[极峰谷]值)(?:呢|是多少)?|"
    r"(?:(?:and|what about) (?:the )?)?(?:highest|lowest|maximum|minimum)|"
    r"(?:(?:e|invece) (?:il )?)?(?:massimo|minimo))(?:[?？。.! ]*)", re.I,
)


def daily_followup(question: str, parent_query: str) -> str | None:
    """Resolve only the short extrema follow-ups bound to a daily parent."""
    if not _EXTREME_FOLLOWUP.fullmatch(question.strip()) or not daily_request(parent_query):
        return None
    stats = _daily_stats(question)
    if len(stats) != 1:
        return None
    # Preserve the source metric, grouping and filters. Change only the statistic.
    bare = _QUOTED.sub(" ", parent_query)
    if re.search(r"[,，;；:：]|[?？。][^?？。]+", bare.strip()):
        return ""  # A compound parent cannot be safely rewritten.
    target = "最高" if stats == {"high"} else "最低"
    if re.search(r"\b(?:daily|day|days)\b", bare, re.I):
        target = "highest" if stats == {"high"} else "lowest"
    elif re.search(r"\b(?:giorn\w+|quotidian\w*)\b", bare, re.I):
        target = "massimo" if stats == {"high"} else "minimo"
    cleaned = re.sub(r"日均|日平均", "每日", parent_query)
    cleaned = re.sub(r"日(?=最高|最低|最大|最小)", "每日", cleaned)
    for stat in ("mean", "high", "low"):
        pattern = _DAILY_STATS[stat]
        # A column label may itself contain a statistic, e.g. «最高温度».
        cleaned = re.sub(
            rf"{_QUOTED.pattern}|{pattern.pattern}",
            lambda match: match[0] if any(match.groups()) else " ", cleaned, flags=re.I,
        )
    return f"{target} {cleaned}"


def grouped_daily_request(question: str) -> bool:
    # Look at the request before a secondary clause explaining the calculation.
    masked = _QUOTED.sub(lambda match: "日期" if "日期" in match.groups() else "~", question)
    primary = re.split(r"[?？:：。]", masked, maxsplit=1)[0]
    return bool(_WORDS["daily"].search(primary) and _WORDS["mean"].search(primary)
                and (_GROUP_INTENT.search(primary) or re.search(r"\bper (?:each )?(?:month|week|products?)\b", primary, re.I)))


def grouped_daily_refusal(locale: str) -> RowLevelOutcome:
    return RowLevelOutcome("text_listing", _GROUP_MEAN_TEXT[locale][-1])


def _mentions(question: str, column: str) -> bool:
    name = re.escape(column)
    if column.isascii():
        name = rf"(?<!\w){name}(?!\w)"
    return bool(re.search(name, question, re.I))


def _group_requested(question: str, column: str) -> bool:
    field = re.escape(column)
    if column.isascii():
        field = rf"(?<!\w){field}(?!\w)"
    marker = re.sub(field, "@", question, flags=re.I)
    marker = _QUOTED.sub(lambda match: "@" if "@" in match.groups() else " ", marker)
    return bool(_GROUP_FIELD.search(marker))


def _question_form(question, metric, group, date_col, production, has_calendar):
    markers = {name.casefold(): marker for name, marker in ((metric, "@"), (group, "~"), (date_col, "~")) if name}
    # One substitution preserves long columns, including punctuation inside the name.
    bare_names = [re.escape(name) if not name.isascii() else rf"(?<!\w){re.escape(name)}(?!\w)"
                  for name in sorted(markers, key=len, reverse=True)]
    if production:
        bare_names.append(r"\b(?:production quantity|production|produzione|quantità prodotta)\b")
    parts = re.compile(f"{_QUOTED.pattern}|{_CALENDAR.pattern}|" + "|".join(bare_names), re.I)

    def replace(match):
        quoted_name = next((name for name in match.groups()[:4] if name is not None), None)
        if quoted_name is not None:
            return markers.get(quoted_name.casefold(), match[0])
        if has_calendar and _CALENDAR.fullmatch(match[0]):
            return "#"
        return markers.get(match[0].casefold(), "@")

    form = parts.sub(replace, question)
    form = re.sub(r"(按|逐)(?:日期|日|天)|\b(by) (?:date|day)\b|\b(per) (?:day|(?:ogni )?giorno|data)\b",
                  lambda m: (m[1] or f"{m[2] or m[3]} ") + "~", form, flags=re.I)
    form = re.sub(r"\s+", " ", form.translate(str.maketrans("？，。：", "?,.:")))
    return form.strip().rstrip("?.")


def _calendar_parts(match):
    if match is None:
        return None, None, None
    year = match["iso_year"] or match["zh_year"] or match["year"]
    day = match["iso_day"] or match["zh_day"] or match["it_day"] or match["en_day"]
    month = match["iso_month"] or match["zh_month"] or _MONTHS.get((match["month_name"] or "").lower())
    return int(year) if year else None, int(month), int(day) if day else None


def _numeric_values(source: pd.Series) -> pd.Series:
    # Keep decimal precision through aggregation, including ties assembled from
    # different row values. The import stores numbers in canonical decimal form.
    def decimal_value(value):
        raw = str(value).strip()
        if _GROUPED_NUMBER.fullmatch(raw):
            raw = raw.replace(",", "")
        try:
            number = Decimal(raw)
        except InvalidOperation:
            return None
        return number if number.is_finite() else None

    return source.map(decimal_value)


def _detail_rows(frame: pd.DataFrame, metric: str) -> pd.Series:
    columns = [name for name in frame.select_dtypes(exclude="number") if name != metric]
    return ~frame[columns].apply(lambda s: s.astype(str).str.strip().str.casefold().isin(_SUMMARY_LABELS)).any(axis=1)


def _mean_of_days(totals):
    return sum(totals) / len(totals)


_DAY_AGGREGATORS = {"mean": _mean_of_days, "high": max, "low": min, "total": sum}


def _semantic_columns(columns, semantic):
    aliases = {"product", "product name", "prodotto", "nome prodotto"}
    candidates = [name for name in columns if dimension_column([name], semantic)
                  or (semantic == "product" and name.casefold() in aliases)]
    if not candidates and semantic == "product":
        candidates = [name for name in columns if name.casefold() in _PRODUCT_CODES]
    return candidates


def _grouped_day_keys(bucket, source, group, roles, dates, locale):
    _, _, month, week, product, _ = _GROUP_MEAN_TEXT[locale]
    if re.fullmatch(_MONTH_GROUP, bucket):
        return dates.dt.strftime("%Y-%m"), month, None
    if re.fullmatch(_WEEK_GROUP, bucket):
        return dates.dt.to_period("W-SUN").dt.start_time.dt.strftime("%Y-%m-%d"), week, None
    semantic = "product" if re.fullmatch(_PRODUCT_GROUP, bucket) else next(
        (name for name, aliases in _QUERY_DIM_WORDS if bucket in aliases), None,
    )
    if bucket != "~" and semantic is None:
        return None, None, None
    if semantic:
        candidates = _semantic_columns(source.columns, semantic)
        group = candidates[0] if len(candidates) == 1 else None
    if group is None:
        return None, None, None
    codes = source[group].astype("string").str.strip()
    if codes.isna().any() or codes.eq("").any():
        return None, None, None
    if hash_escaped_column(codes, roles.get(group)):
        codes = codes.map(strip_code_hash)
    label = product if semantic == "product" else _column_label(group, locale)
    if locale != "zh-CN" and re.search(r"[\u3400-\u9fff]", label):
        label = {"en-US": "the selected field", "it-IT": "il campo selezionato"}[locale]
    return codes, label, group


def _ratio_formula(metric, columns):
    header = re.search(r"[（(](.+)[）)]\s*$", metric)
    if not header:
        return None
    names = {column for column in columns if column and column != metric}
    if not names:
        return None
    names_pattern = "|".join(re.escape(name) for name in sorted(names, key=len, reverse=True))
    term = re.compile(rf"({names_pattern})\s*(?:\+\s*(?=\S)|\Z)")

    def operands(expression):
        expression = expression.strip()
        if expression not in names and (expression[:1], expression[-1:]) in {("(", ")"), ("（", "）")}:
            expression = expression[1:-1].strip()
        columns = []
        end = 0
        for match in term.finditer(expression):
            if match.start() != end:
                return None
            columns.append(match[1])
            end = match.end()
        return columns if end == len(expression) else None

    body = header[1]
    matches = []
    for slash in re.finditer("/", body):
        num, den = operands(body[:slash.start()]), operands(body[slash.end():])
        if num and den:
            matches.append((num, den))
    return matches[0] if len(matches) == 1 else None


def _ratio_values(frame, formula, groups):
    num, den = formula
    values = frame[list(dict.fromkeys(num + den))].apply(_numeric_values)
    if not (values.notna().all(axis=1) & values.ge(0).all(axis=1)).all():
        return None
    totals = values.groupby(groups).sum()
    numerators = totals[num].sum(axis=1)
    denominators = totals[den].sum(axis=1)
    return {key: Fraction(numerators[key]) / Fraction(denominator)
            for key, denominator in denominators.items() if denominator > 0}


def _column_label(column: str, locale: str) -> str:
    if locale == "zh-CN":
        return column
    translated = ANSWER_TERMS.get(column) or ANSWER_TERMS.get(_metric_base(column))
    return translated[locale == "it-IT"] if translated else column


def _localize_header_units(column, locale):
    if locale == "zh-CN":
        return column
    return re.sub(r"([（(])\s*(公斤|千克|吨|元|件|箱)\s*([）)])",
                  lambda match: match[1] + _UNITS[match[2]][locale == "it-IT"] + match[3], column)


def _chart(kind, title, metric, unit, values):
    option = {
        "title": {"text": title}, "tooltip": {"trigger": "axis"},
        "xAxis": {"type": "category", "data": list(values)}, "yAxis": {"type": "value", "name": unit},
        "series": [{"type": kind, "name": metric, "data": [float(value) for value in values.values()]}],
    }
    return {"type": kind, "title": title, "option": option}


async def cached_upload_aggregate(question, frame, field_meta, locale, scope, upload_id, data_version):
    record, cache_fields = await cached_upload_answer(
        scope, question, upload_id, data_version, field_meta,
        lambda: answer_upload_aggregate(question, frame, field_meta, locale),
    )
    return RowLevelOutcome(**record) if record is not None else None, cache_fields


def upload_missing_field_blocks(missing, question, frame, field_meta, locale):
    if missing is None:
        return None
    names = all_field_names(field_meta, frame)
    date_col, _ = _date_column(frame, field_meta, allow_missing=True)
    # Suggest questions that this exact source can answer deterministically.
    candidates = [name for name in frame if _metric_base(name).casefold() in _PRODUCTION_HEADERS]
    metric = candidates[0] if len(candidates) == 1 else None
    return missing_field_blocks(missing, question, names, locale, metric=metric, has_date=bool(date_col))



_PRODUCTION_MENTION = re.compile(
    r"(?<![好不良次废])产量|生产(?:了|出)?|产[得了]|\b(?:production quantity|production(?: output)?|outputs?|"
    r"(?:quantity )?produced|produce|(?:we )?make|produzione|quantità prodotta|(?:si )?producono|"
    r"(?:si (?:è )?|abbiamo |hanno |è stato )prodotto)\b", re.I,
)
_GROUP_SCOPES = {
    "month": r"按月(?:份)?|(?:每|各)月|\b(?:monthly|month by month|(?:by|per|for each|each) month|per (?:ogni )?mese|mese per mese)\b",
    "week": r"按周|(?:每|各)周|\b(?:weekly|week by week|(?:by|per|for each|each) week|per (?:ogni )?settimana|settimana per settimana)\b",
    "product": (
        r"(?:按|各|每)(?:个|种|一)?产品|逐产品|分产品(?:看)?|\b(?:product by product|(?:by|per|for each|each|for every) products?|"
        r"per (?:ogni |ciascun )?prodott[oi]|(?:ogni|ciascun) prodotto|prodotto per prodotto)\b"
    ),
}
_CHINESE_MONTHS = dict(zip("一 二 三 四 五 六 七 八 九 十 十一 十二".split(), range(1, 13)))
_CHINESE_MONTH = re.compile(r"(十二|十一|十|[一二三四五六七八九])月份?")
_SEPARATE_MONTHS = re.compile(
    r"这[两几]个月.*各|\b(?:each of (?:the )?(?:two )?months|(?:i )?due mesi separatament[eo])\b", re.I,
)
# After consuming the metric and scope, unexplained words can change the
# selection. Only grammatical and presentation words may remain.
_DAILY_FILLER = re.compile(
    r"请问|请|麻烦|给我|帮我|看看|告诉我|算一下|算出|计算|查看|列出|分别|各自|一共|整体|总体|总的|全表|"
    r"当前(?:选中)?(?:的)?表(?:格)?(?:中|里)?|所选(?:的)?表(?:格)?(?:中|里)?|这张表(?:中|里)?|"
    r"(?:有|实际)记录的(?:日期|日子|天)?|所有产品|所有|全体|多少|什么|哪些|哪一个|是多少|是|值|的|和|与|及|为|呢|达到|出现|落在|"
    r"找出|统计|日子|日期|一天|每日|每天|高点|低点|给出|显示|报一下|合起来|加起来|相加|"
    r"先把|把|平均下来|下来|之后|后|能|做了|又|产品合计|总共|那天|具体|何时|"
    r"\b(?:what|which|how|much|was|were|is|are|the|an|and|both|of|for|on|in|across|per|"
    r"all|overall|whole|combined|entire|together|at|with|had|has|have|did|does|it|we|"
    r"get|got|show|give|calculate|compute|tell|me|please|report|find|want|see|out|"
    r"do|could|can|you|our|many|when|within|separately|list|to see|average day|typical day|calendar|specific|"
    r"recorded|observed|values?|figures?|numbers?|totals?|level|amount|dates?|days?|came|reached|"
    r"selected|current|uploaded|table|sheet|data|dataset|records|then|respectively|listed|kg|"
    r"qual|quale|quali|che|quanto|quanta|quante|quant[oi]|è|era|sono|stato|stata|stati|state|ha|hanno|"
    r"avuto|raggiunto|registrat[oaie]|risultat[oi]|risulta|il|lo|la|gli|le|un[oa]?|e|di|dei|delle|"
    r"del|della|dell|al|alla|per|tra|su|in|nel|nella|nei|con|"
    r"complessiv[oaie]|global[ei]|totali?|insieme|tutt[oaie]|giorn[oi]|date|data|valor[ei]|"
    r"indica|dammi|dimmi|mostra|calcola|calcolare|vorrei|sapere|vedere|tabella|selezionat[oaie]|quando|"
    r"periodo|registrazioni|rispettivamente|vale|abbiamo|prodotto|prodott[ei]|qualche|separatamente)\b", re.I,
)


def _remove_daily_scope(question, filters, frame, roles):
    """Consume only explicit equality restrictions with a verifiable field and value."""
    if not isinstance(filters, list) or len(filters) > 1:
        raise PlanError("Unverified daily filters")
    if not filters:
        return question, frame, []
    f = filters[0]
    if (not isinstance(f, dict) or set(f) != {"col", "op", "value"} or f["op"] != "=="
            or not isinstance(f["col"], str) or f["col"] not in frame
            or not isinstance(f["value"], str) or not f["value"].strip()):
        raise PlanError("Unverified daily filter")
    col, value = f["col"], f["value"]
    name = re.escape(col)
    product_cols = {*_semantic_columns(frame.columns, "product"),
                    *(name for name in frame if name.casefold() in _PRODUCT_CODES)}
    if col in product_cols:
        with_value = [name for name in product_cols if frame[name].astype("string").str.strip().isin([value, f"#{value}"]).any()]
        if with_value == [col]:
            name = rf"(?<!\w){name}(?![A-Za-z])|{_PRODUCT_GROUP}"
    if col.isascii() and "|" not in name:
        name = rf"(?<!\w){name}(?![A-Za-z])"
    literal = re.escape(value)
    value_pattern = literal + r"(?![A-Za-z0-9_])"
    scopes = [
        rf"(?:(?:looking at|se considero)\s+)?(?:(?:only|solo)\s+)?(?:for\s+|per\s+|仅(?:限|看|算)?|只(?:限|看|算)?|限)?"
        rf"(?:(?:the|il)\s+)?(?:{name})\s*(?:=\s*|为\s*)?(?P<value>{value_pattern})(?:\s+alone\b)?",
    ]
    if col in product_cols and '|' in name:
        scopes.append(rf"(?:仅|只)(?:限|看|算)?\s*(?P<value>{value_pattern})\s*产品")
    matches = [match for expression in scopes for match in re.finditer(expression, question, flags=re.I)]
    if len(matches) != 1:
        raise PlanError("Daily filter not stated in the question")
    tail = question[matches[0].start("value"):].casefold()
    # Preserve complete source literals, including punctuation and Unicode.
    source_values = frame[col].astype("string").str.strip().dropna().unique()
    if any(len(candidate) > len(value) and candidate.casefold().startswith(value.casefold())
           and tail.startswith(candidate.casefold()) for candidate in source_values):
        raise PlanError("The daily filter is only a prefix of a source value")
    f = validate_plan({"filters": filters}, frame)["filters"][0]
    role = roles.get(col)
    matched = _apply_filter(frame, f, strict_values=True, role=role,
                            hash_escaped=hash_escaped_column(frame[col], role))
    start, end = matches[0].span()
    return f"{question[:start]} {question[end:]}", frame.loc[matched], [f"{col} = {value}"]


def _daily_calendar_scope(bare, question, bucket):
    def normalize(text):
        return _CHINESE_MONTH.sub(lambda match: f"{_CHINESE_MONTHS[match[1]]}月", text)

    normalized = normalize(bare)
    calendars = list(_CALENDAR.finditer(normalized))
    periods = []
    for i, calendar in enumerate(calendars):
        year, month, day = _calendar_parts(calendar)
        if calendar["month_name"] and not (year or day):
            prefix = normalized[:calendar.start()]
            suffix = normalized[calendar.end():]
            preceding_month = i > 0 and re.fullmatch(r"\s*(?:and|e)\s*", normalized[calendars[i-1].end():calendar.start()], re.I)
            if not preceding_month and not re.search(r"\b(?:in|within|during|for|of|a|ad|di|nel|per)\s*$", prefix, re.I) and not (
                not prefix.strip() and re.match(r"\s*[,.:]", suffix)
            ):
                raise PlanError("Ambiguous named month")
        try:
            date(year or 2000, month, day or 1)
        except ValueError as error:
            raise PlanError("Invalid daily calendar range") from error
        periods.append((year, month, day))
    separate = _SEPARATE_MONTHS.search(question)
    if len(periods) > 1 and (
        bucket != "month" or not (separate or re.search(_GROUP_SCOPES["month"], question, re.I))
        or any(day is not None for _, _, day in periods)
        or len(set(periods)) != len(periods)
    ):
        raise PlanError("Ambiguous daily calendar range")
    if calendars:
        # Keep the calendar preposition tied to its literal, so isolated A/I
        # tokens cannot disappear as articles when they might be product codes.
        question = re.sub(rf"\b(?:a|ad)\s+(?=(?:{_MONTH_NAME})\b)", "", question, flags=re.I)
        question = _CALENDAR.sub(" ", normalize(question))
    if separate:
        question = re.sub(r"这[两几]个月|(?<=天)各|\b(?:prendendo )?(?:i )?due mesi separatament[eo]\b",
                          " ", question, flags=re.I)
    return question, calendars, periods, bool(separate)


def validate_daily_plan(plan, question, frame, field_meta):
    """Bind the proposed daily operation and its entire scope to the question."""
    if frame.empty or not frame.columns.is_unique:
        raise PlanError("Empty or ambiguous daily source")
    daily = plan.get("daily")
    if (not isinstance(daily, dict) or set(daily) - {"metric", "stat", "bucket", "group_col", "filters"}
            or set(plan) - {"intent", "daily", "note"}):
        raise PlanError("A daily request needs a standalone daily plan")
    metric, stats = daily.get("metric"), daily.get("stat")
    bucket, group = daily.get("bucket", "none"), daily.get("group_col")
    if not isinstance(metric, str) or metric not in frame or not isinstance(stats, list) or not all(
        isinstance(stat, str) and stat in {"mean", "max", "min", "total"} for stat in stats
    ):
        raise PlanError("Unknown daily metric or statistic")
    signals = {{"max": "high", "min": "low"}.get(stat, stat) for stat in stats}
    if not signals or len(signals) != len(stats) or signals != _daily_stats(question):
        raise PlanError("Daily statistics do not match the question")
    if not _separate_daily_statistics(question, signals):
        raise PlanError("Nested daily statistics are ambiguous")
    if bucket not in ("none", "field", "month", "week") or (bucket != "field" and group not in (None, "")):
        raise PlanError("Invalid daily bucket")
    if bucket != "field":
        group = None

    roles = {f.get("original_name"): f for f in field_meta or []}
    for col in frame:
        if re.fullmatch(r"(?:date|data)(?: (?:di )?produzione)?", col, flags=re.I) and not roles.get(col, {}).get("is_measure"):
            roles[col] = {**roles.get(col, {}), "original_name": col, "is_time": True}
    dates = {col for col in frame if _has_date_role(frame[col], roles.get(col))}
    identifiers = identifier_columns(frame.columns, field_meta, frame)
    measures = {col for col in frame if col not in dates and col not in identifiers and (
        is_rate_column(col) or (_ADDITIVE.search(col) and not _INTENSIVE.search(col))
    ) and (not roles.get(col, {}).get("is_dimension") or roles[col].get("is_measure"))}
    if metric not in measures:
        raise PlanError("Daily metric is not additive or a source-defined ratio")
    raw_filters = daily.get("filters")
    remainder, scoped, filters = _remove_daily_scope(question, [] if raw_filters is None else raw_filters, frame, roles)
    quoted = {next(v for v in match.groups() if v is not None) for match in _QUOTED.finditer(remainder)}
    if quoted - set(frame):
        raise PlanError("Unknown quoted daily field")
    bare = _QUOTED.sub(" ", remainder)
    if _DAY_SELECTION.search(bare):
        raise PlanError("Weekday or holiday selection is not resolved")
    production = _metric_base(metric).casefold() in _PRODUCTION_HEADERS
    mentions = {col for col in measures if col in quoted or (
        _metric_base(col) and _mentions(bare, _metric_base(col))
    )}
    production_verb = _PRODUCTION_MENTION.search(bare) or (
        re.search(r"\byield\b", bare, re.I) and re.search(r"\b(?:kg|kilograms?)\b", bare, re.I)
    )
    if production and not mentions and production_verb:
        mentions = {col for col in measures if _metric_base(col).casefold() in _PRODUCTION_HEADERS}
    if mentions != {metric}:
        raise PlanError("Daily metric is absent or ambiguous in the question")

    remainder, calendars, periods, separate = _daily_calendar_scope(bare, remainder, bucket)
    calendar = calendars[0] if len(calendars) == 1 else None
    year, month, day = periods[0] if len(periods) == 1 else (None, None, None)
    explicit_dates = {col for col in dates if col in quoted or _mentions(bare, col)}
    date_col, _ = _date_column(frame[sorted(explicit_dates or dates)], list(roles.values()), allow_missing=True)
    if date_col is None:
        raise PlanError("No unique daily date field")

    named = {name for name, pattern in _GROUP_SCOPES.items() if re.search(pattern, remainder, re.I)}
    if separate:
        named.add("month")
    explicit_groups = {col for col in frame if col not in dates | measures and _group_requested(remainder, col)}
    group_scope = None
    resolved_bucket = None
    if bucket == "field":
        if not isinstance(group, str) or group not in frame or group in dates | measures or roles.get(group, {}).get("is_measure"):
            raise PlanError("Daily grouping must use a source dimension")
        if group not in identifiers and not roles.get(group, {}).get("is_dimension"):
            if pd.api.types.is_numeric_dtype(frame[group]) or _numeric_values(frame[group].dropna()).notna().all():
                raise PlanError("Daily grouping cannot use a numeric measure")
        if (named == {"product"} and explicit_groups <= {group}
                and _semantic_columns(frame.columns, "product") == [group]):
            group_scope, resolved_bucket = _GROUP_SCOPES["product"], "product"
        elif not named and explicit_groups == {group}:
            resolved_bucket = "~"
        else:
            raise PlanError("Daily group does not match the question")
    elif named != ({bucket} if bucket != "none" else set()) or explicit_groups:
        raise PlanError("Daily bucket does not match the question")
    elif bucket != "none":
        group_scope, resolved_bucket = _GROUP_SCOPES[bucket], bucket
    if group_scope:
        if resolved_bucket == "product":
            names = frame[group].astype("string").str.strip().dropna().str.casefold().unique()
            for match in re.finditer(group_scope, remainder, flags=re.I):
                tail = remainder[match.end():].lstrip().casefold()
                if any(name and re.match(rf"{re.escape(name)}(?!\w)", tail) for name in names):
                    raise PlanError("A product value is not a grouping instruction")
        remainder = re.sub(group_scope, " ", remainder, flags=re.I)
    remainder = re.sub(r"(?<=多少)(?:公斤|千克)|\b(?:kilograms?|chili|chilogrammi)\b", " kg", remainder, flags=re.I)

    form = re.sub(r"\b(?:after (?:adding|summing) all the rows for each date|"
                  r"una volta sommate le voci della stessa data)\b", " ", remainder, flags=re.I)
    form = _question_form(form, metric, group, date_col, production, False)
    if resolved_bucket == "~":
        form = _GROUP_FIELD.sub(" ", form.replace("~", "@"))
    form = re.sub(r"\b(?:from|dalla) (?:the |questa )?(?:uploaded |selected )?(?:table|sheet|tabella)\b",
                  " ", form, flags=re.I)
    if production:
        form = _PRODUCTION_MENTION.sub(" ", form)
        if production_verb:
            form = re.sub(r"\byield\b", " ", form, flags=re.I)
    form = re.sub(r"\ba\s+(?=(?:typical|recorded|average|single) day\b)|"
                  r"\bi\s+(?=(?:want|need|would like|valori|dati|giorni|risultati)\b)", " ", form, flags=re.I)
    form = re.sub(r"\b(?:across everything|considerando tutti i prodotti(?: insieme)?)\b", " ", form, flags=re.I)
    form = _DAILY_PERIOD.sub(" ", form)
    for stat in ("high", "low", "total"):
        form = _DAILY_STATS[stat].sub(" ", form)
    form = re.sub(r"日(?=@)", " ", form)
    form = _DAILY_STATS["mean"].sub(" ", form)
    form = _DAILY_FILLER.sub(" ", form)
    if filters:
        form = re.sub(r"它|\b(?:its|sua)\b", " ", form, flags=re.I)
    if re.search(r"[^\s@~,.!?，。！？、:：’']", form):
        raise PlanError("Unverified restriction or additional operation")
    if is_rate_column(metric) and (resolved_bucket or "total" in signals):
        raise PlanError("Unsupported grouped or summed daily ratio")
    return dict(frame=scoped, roles=roles, metric=metric, group=group, date_col=date_col,
                signals=signals, bucket=resolved_bucket, calendar=calendar, year=year, month=month, day=day,
                months=periods if len(periods) > 1 else (),
                filter_labels=[*([match[0] for match in calendars] if len(calendars) > 1 else []), *filters], form=remainder)


def answer_daily_plan(plan, question, frame, field_meta, locale):
    parsed = validate_daily_plan(plan, question, frame, field_meta)
    if parsed["signals"] == {"total"} and parsed["bucket"] is None:
        parsed["group"] = parsed["date_col"]
    return _answer_parsed_aggregate(locale=locale, kind="daily", daily_mean="mean" in parsed["signals"],
                                    bare=question, quoted=set(), planned=True, **parsed)


def answer_upload_aggregate(question, frame, field_meta, locale) -> RowLevelOutcome | None:
    if frame.empty or not frame.columns.is_unique or locale not in _TEXT:
        return None
    quoted = {next(value for value in match.groups() if value is not None) for match in _QUOTED.finditer(question)}
    names = set(frame.columns)
    if quoted - names:
        return None  # Existing missing-field checks own refusals for absent columns.
    bare = _QUOTED.sub(" ", question)
    calendar = list(_CALENDAR.finditer(bare))
    if len(calendar) > 1 or re.search(r"[\d@#~]", _CALENDAR.sub(" ", bare)):
        return None
    year, month, day = _calendar_parts(calendar[0] if calendar else None)
    if month is not None and not 1 <= month <= 12:
        return None
    signals = {key for key, pattern in _WORDS.items() if pattern.search(bare)}
    anomaly = "anomaly" in signals
    extrema = signals & {"high", "low"}
    daily = ("mean" in signals or bool(extrema)) and "daily" in signals
    grouped_mean = grouped_daily_request(question)
    total = "total" in signals
    if not (daily or total or (anomaly and day)) or (anomaly and (not day or not year)):
        return None
    if daily and day is not None and not extrema:
        return None  # Mean-only questions support a month, not a specific date.

    roles = {field.get("original_name"): field for field in field_meta or []}
    date_fields = {name for name in names if _has_date_role(frame[name], roles.get(name))}
    mentioned = quoted | {name for name in names if _mentions(bare, name) or
                          (_metric_base(name) and _mentions(bare, _metric_base(name)))}
    explicit_dates = date_fields & (quoted if date_fields & quoted else mentioned)
    date_col, dates = _date_column(frame[sorted(explicit_dates or date_fields)], field_meta, allow_missing=True)
    if (daily or month) and date_col is None:
        return None

    ids = identifier_columns(frame.columns, field_meta, frame)
    measured = {name for name in names - date_fields - ids
                if not roles.get(name, {}).get("is_dimension") or roles[name].get("is_measure")}
    candidates = measured & (quoted if quoted & measured else mentioned)
    if not candidates and _PRODUCTION.search(bare):
        candidates = {name for name in measured if _metric_base(name).casefold() in _PRODUCTION_HEADERS}
    if len(candidates) != 1:
        return None
    metric = candidates.pop()
    other_fields = mentioned - {metric} - date_fields
    if len(other_fields) > 1:
        return None
    group = next(iter(other_fields), None)
    if group and not grouped_mean and (not total or daily or anomaly or not _group_requested(question, group)):
        return None
    if not group and total and not (daily or anomaly) and date_col:
        if _GROUP_BY_DAY.search(bare) or _group_requested(question, date_col):
            group = date_col
    if not (daily or anomaly) and calendar:
        return None
    production = _metric_base(metric).casefold() in _PRODUCTION_HEADERS
    form = _question_form(question, metric, group, date_col, production, bool(calendar))
    kind = "anomaly" if anomaly else "daily" if daily else "group" if group else "total"
    bucket = None
    if grouped_mean:
        grouped = next((match for pattern in _GROUPED_MEAN_FORMS if (match := pattern.fullmatch(form))), None)
        if grouped is None or calendar or extrema or anomaly:
            return None
        bucket = grouped["group"].casefold()
        if bucket == "~" and (group is None or group in measured):
            return None
        if bucket not in {"月", "month", "mese"} and ("separately within each month" in form.casefold()
                or "separatamente per ciascun mese" in form.casefold() or "每个月有记录" in form):
            return None
    daily_mean = bucket is not None or (kind == "daily" and month is None and bool(_DAILY_MEAN_FORM.fullmatch(form)))
    if not daily_mean and (_COMPLEX_SCOPE.search(bare) or not _QUESTION_FORMS[kind].fullmatch(form)):
        return None
    rate = is_rate_column(metric)
    if rate and (not daily or anomaly or grouped_mean):
        return None
    if not rate and (_INTENSIVE.search(metric) or not _ADDITIVE.search(metric)):
        return None
    if anomaly and ("total" not in signals or any(_THRESHOLD_FIELD.search(name) or _REASON.search(name) for name in names)):
        return None

    return _answer_parsed_aggregate(
        frame, locale, roles=roles, metric=metric, group=group, date_col=date_col,
        signals=signals, kind=kind, bucket=bucket, calendar=calendar[0] if calendar else None,
        year=year, month=month, day=day, daily_mean=daily_mean, bare=bare, quoted=quoted, form=form,
    )


def _answer_parsed_aggregate(frame, locale, *, roles, metric, group, date_col, signals, kind, bucket,
                             calendar, year, month, day, daily_mean, bare, quoted, form,
                             filter_labels=(), months=(), planned=False):
    daily = kind == "daily"
    rate = is_rate_column(metric)
    total = "total" in signals
    anomaly = kind == "anomaly"
    _, dates = _date_column(frame[[date_col]], list(roles.values()), allow_missing=True) if date_col else (None, None)
    if (daily or anomaly or month is not None) and dates is None:
        return None
    production = _metric_base(metric).casefold() in _PRODUCTION_HEADERS
    label = _PRODUCTION_LABELS[locale] if production else _column_label(_localize_header_units(metric, locale), locale)
    if daily_mean and locale != "zh-CN" and re.search(r"[\u3400-\u9fff]", label):
        label = {"en-US": "the selected metric", "it-IT": "l’indicatore selezionato"}[locale]
    text = _TEXT[locale]

    def message(key, **values):
        return text[key].format(metric=_display_label(label), **values)

    formula = _ratio_formula(metric, frame.columns) if rate else None
    if rate and not formula:
        # A declared formula that cannot be resolved belongs to the existing planner.
        return None if "/" in metric else RowLevelOutcome("text_listing", message("no_ratio"))
    input_fields = [metric, *(field for fields in (formula or ()) for field in fields)]
    input_fields += [field for field in (group, date_col) if field is not None]

    detail = _detail_rows(frame, metric)
    by_date = daily or anomaly or (group is not None and group == date_col)
    nonblank = (frame[metric].notna() & frame[metric].astype(str).str.strip().ne("")) if daily_mean and not rate else None
    if dates is not None and by_date:
        detail &= dates.notna()
        if months:
            matched = pd.Series(False, index=frame.index)
            for selected_year, selected_month, _ in months:
                selected = detail & dates.dt.month.eq(selected_month)
                if nonblank is not None:
                    selected &= nonblank
                if selected_year is not None:
                    selected &= dates.dt.year.eq(selected_year)
                if not selected.any() or dates[selected].dt.year.nunique() != 1:
                    return None
                matched |= selected
            detail &= matched
        if month is not None:
            detail &= dates.dt.month.eq(month)
            if year is None and dates[detail].dt.year.nunique() > 1:
                return None
        if year is not None:
            detail &= dates.dt.year.eq(year)
        if day is not None:
            detail &= dates.dt.day.eq(day)
    if nonblank is not None:
        # Blank measurements contribute neither a value nor a recorded day.
        detail &= nonblank
    source = frame.loc[detail]
    if source.empty:
        return RowLevelOutcome("text_listing", message("no_values"))
    if daily and not daily_mean and not planned and not dates[detail].duplicated().any():
        return None  # The existing daily path already handles one observation per day.

    header_units = list(_UNIT_IN_FIELD.finditer(metric))
    unit = "%" if rate else header_units[-1][0] if header_units else ""
    unit_columns = [name for name in frame.columns if _UNIT_HEADER.fullmatch(name)]
    if not unit and unit_columns and _USES_ROW_UNIT.search(metric):
        units = source[unit_columns[0]].astype("string").str.strip()
        equivalent = units.str.casefold().replace({"千克": "kg", "公斤": "kg"})
        if len(unit_columns) != 1 or units.isna().any() or units.eq("").any() or equivalent.nunique() != 1:
            return RowLevelOutcome("text_listing", message("mixed"))
        unit = units.iloc[0]
    if re.search(r"(?<!\w)kg\b", form, re.I) and unit.casefold() not in {"kg", "公斤", "千克"}:
        return None  # The direct path cannot convert an explicitly requested unit.
    if locale != "zh-CN" and unit in _UNITS:
        unit = _UNITS[unit][locale == "it-IT"]

    def formatted(value, value_unit=unit):
        if isinstance(value, Fraction):
            value = Decimal(value.numerator) / Decimal(value.denominator)
        if value_unit == "%":
            value *= 100
        rendered = f"{value:,.2f}"
        if locale == "it-IT":
            rendered = rendered.translate(str.maketrans(",.", ".,"))
        return rendered + ("%" if value_unit == "%" else f" {value_unit}" if value_unit else "")

    blocks = AnswerBlocks(locale, formatted, unit)

    def answered(lines, charts, heading, items, operation, days=None, *, kind="computed"):
        date_range = (min(days), max(days)) if days is not None and len(days) else None
        if date_range:
            distinct = len(set(days))
            items.append({"type": "note", "text": message("range", start=date_range[0], end=date_range[1], count=distinct)})
        selected_calendar = ", ".join([*([calendar[0]] if calendar else []), *filter_labels])
        if selected_calendar and planned:
            prefix = {"zh-CN": "筛选范围", "en-US": "Filters", "it-IT": "Filtri"}[locale]
            scope_note = f"{prefix}: {_display_label(selected_calendar)}"
            lines.append(scope_note)
            items.append({"type": "note", "text": scope_note})
        items.append(blocks.calculation([_localize_header_units(field, locale) for field in input_fields],
                                        operation, len(source), date_range,
                                        dated=by_date, calendar_filter=selected_calendar))
        body = "\n".join(lines)
        payload = blocks.payload(heading, items)
        if kind == "text_listing":
            return RowLevelOutcome(kind, text=body, charts=charts, blocks=payload)
        return RowLevelOutcome(kind, answer=body, charts=charts, blocks=payload)

    # A daily chart on a whole-table total must account for every included row.
    groups = dates[detail].dt.strftime("%Y-%m-%d") if dates is not None and dates[detail].notna().all() else None
    amounts = _numeric_values(source[metric]) if not rate else None
    if amounts is not None and not amounts.notna().all():
        return RowLevelOutcome("text_listing", message("no_values"))
    if bucket is not None:
        keys, group_label, resolved_group = _grouped_day_keys(bucket, source, group, roles, dates[detail], locale)
        if keys is None:
            return None
        if resolved_group:
            input_fields.append(resolved_group)
        daily_totals = amounts.groupby([keys, groups]).sum()
        monthly = bool(re.fullmatch(_MONTH_GROUP, bucket))
        weekly = bool(re.fullmatch(_WEEK_GROUP, bucket))
        temporal = monthly or weekly
        if planned and signals != {"mean"}:
            lines, charts, items, summaries = [], [], [], []
            for stat, aggregator in _DAY_AGGREGATORS.items():
                if stat not in signals:
                    continue
                grouped = daily_totals.groupby(level=0)
                values = {key: aggregator(series) for key, series in grouped}
                if stat == "mean":
                    title = _GROUP_MEAN_TEXT[locale][0].format(group=group_label, metric=label)
                else:
                    title = text[stat].format(metric=label, value="", days="").split(":")[0].split("：")[0]
                    title += f" · {group_label}"
                lines.append(_display_label(title))
                _, table = blocks.grouped(title, group_label, values, time_series=temporal)
                summaries.append(title)
                items.append(table)
                charts.append(_chart("bar", title, label, unit, values))
                dates_by_group = []
                for key, series in grouped:
                    suffix = ""
                    if stat in {"high", "low"}:
                        winners = series[series.eq(values[key])].index.get_level_values(1).tolist()
                        suffix = f" ({blocks.date_context(winners)})"
                        dates_by_group.append({"label": key, "values": winners})
                    lines.append(f"{_display_label(key)}: {formatted(values[key])}{suffix}")
                if dates_by_group:
                    items.append({"type": "details", "kind": "dates", "title": title, "items": dates_by_group})
            heading = conclusion(" · ".join(summaries))
            return answered(lines, charts, heading, items, "group_daily", groups)
        headings, day_count, *_ = _GROUP_MEAN_TEXT[locale]
        title = headings.format(group=group_label, metric=label)
        lines = [_display_label(title)]
        averages = {}
        counts = {}
        for key, values in daily_totals.groupby(level=0):
            averages[key] = _mean_of_days(values)
            counts[key] = len(values)
            lines.append(f"{_display_label(key)}: {formatted(averages[key])} ({day_count.format(count=counts[key])})")
        heading, table = blocks.grouped(label, group_label, averages, time_series=temporal, counts=counts)
        items = [table]
        if temporal and any(count < (monthrange(*map(int, key.split("-")))[1] if monthly else 7)
                            for key, count in counts.items()):
            items.append({"type": "note", "text": blocks.words["partial"]})
        return answered(lines, [_chart("bar", title, label, unit, averages)], heading, items, "group_mean", groups)
    if group is not None:
        codes = groups if group == date_col else source[group]
        if codes.isna().any() or codes.astype(str).str.strip().eq("").any():
            return RowLevelOutcome("text_listing", message("no_values"))
        strip_hash = hash_escaped_column(codes, roles.get(group))
        totals = {strip_code_hash(code) if strip_hash else code: value
                  for code, value in amounts.groupby(codes.astype(str)).sum().items()}
        grand_total = amounts.sum()
        generic_date = group == date_col and (planned or (group not in quoted and _GROUP_BY_DAY.search(bare)))
        group_label = _DATE_LABELS[locale] if generic_date else _column_label(group, locale)
        lines = [message("grouped", group=_display_label(group_label))]
        shares = {}
        for code, value in totals.items():
            if "share" in signals and grand_total:
                shares[code] = value / grand_total
            share = f" ({formatted(shares[code], '%')})" if code in shares else ""
            lines.append(f"{_display_label(code)}: {formatted(value)}{share}")
        title = text["grouped"].format(group=group_label, metric=label).rstrip(":：")
        chart = _chart("line" if group == date_col else "bar", title, label, unit, totals)
        if groups is not None and (month or group == date_col):
            lines.append(message("range", start=groups.min(), end=groups.max(), count=groups.nunique()))
        heading, table = blocks.grouped(label, group_label, totals, time_series=group == date_col, shares=shares)
        operation = "group_share" if shares else "group"
        return answered(lines, [chart], heading, [table], operation, groups)
    if anomaly:
        try:
            observed_date = date(year, month, day)
        except ValueError:
            return None
        total_value = amounts.sum()
        observed = message("observed", day=observed_date.isoformat(), value=formatted(total_value))
        return answered([observed, text["anomaly"]], [], conclusion(observed, formatted(total_value)),
                        [{"type": "note", "text": text["anomaly"]}], "total", groups, kind="text_listing")

    by_day = {}
    if rate:
        by_day = _ratio_values(source, formula, groups)
    elif groups is not None:
        by_day = amounts.groupby(groups).sum().to_dict()
    if rate and not by_day:
        return RowLevelOutcome("text_listing", message("no_ratio"))

    lines = []
    metrics = []
    ties = []
    summaries = []

    def add_metric(key, value, *, dates=None, full_dates=""):
        value_text = formatted(value)
        if dates:
            lines.append(message(key, value=value_text, days=full_dates))
            summaries.append(text[key].format(metric=label, value=value_text, days="").removesuffix(
                "（）" if locale == "zh-CN" else " ()"
            ))
            metric_label = blocks.words["max" if key == "high" else "min"]
        else:
            lines.append(message(key, value=value_text))
            summary = text[key].format(metric=label, value=value_text)
            summaries.append(summary)
            metric_label = summary.removesuffix(value_text).rstrip(" ：:")
        metrics.append(blocks.metric(metric_label, value, blocks.date_context(dates) if dates else None))

    if total and not rate and (planned or not daily or "all_rows" in signals or _TOTAL_LABEL.search(bare)):
        add_metric("total", amounts.sum())
    if daily and "mean" in signals:
        # For rates the period result uses the original denominator weights.
        period = _ratio_values(source, formula, pd.Series(0, index=source.index)) if rate else None
        average = period[0] if rate else _mean_of_days(by_day.values())
        add_metric("weighted_mean" if rate else "mean", average)
    for key, pick in (("high", max), ("low", min)):
        if not daily or key not in signals:
            continue
        target = pick(by_day.values())
        winners = [day for day, value in by_day.items() if value == target]
        days = ", ".join(winners) if len(winners) <= MAX_TIE_ROWS else ""
        if len(winners) > 1:
            tied = message("ties", count=len(winners))
            days = f"{days} · {tied}" if days else tied
        add_metric(key, target, dates=winners, full_dates=days)
        if len(winners) > 3:
            ties.append({"label": metrics[-1]["label"], "values": winners})

    charts = []
    if by_day:
        lines.append(message("range", start=min(by_day), end=max(by_day), count=len(by_day)))
    if by_day:
        chart_values = {day: value * 100 for day, value in by_day.items()} if rate else by_day
        charts.append(_chart("line", message("day_chart"), label, unit, chart_values))
    if not metrics:
        return RowLevelOutcome("computed", answer="\n".join(lines), charts=charts)
    items = [{"type": "metrics", "items": metrics}]
    if ties:
        items.append({"type": "details", "kind": "dates", "title": blocks.words["dates"], "items": ties})
    separator = "，" if locale == "zh-CN" else ", "
    heading = conclusion(separator.join(summaries) + ("。" if locale == "zh-CN" else "."),
                         *(metric["display"] for metric in metrics))
    return answered(lines, charts, heading, items, "ratio" if rate else "daily" if daily else "total", by_day)
