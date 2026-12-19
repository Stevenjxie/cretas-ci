"""Verify free-form general-analysis answers against the selected source."""
from __future__ import annotations

import calendar
import math
import operator
import re
from decimal import Decimal
from fractions import Fraction

import pandas as pd

from smartbi.services.llm_guard import _MONEY_CLAIM
from smartbi.services.row_level_qa import (
    MONTH_SCOPE_COL, ExecResult, _date_column, _fmt, _to_num, append_program_correction,
)


ANSWER_RULES = (
    "\n无阈值、标准或目标数据时，只陈述观测范围和极值并说明缺少判定依据。"
    "分组数量、合计和占比必须来自同一数据范围的计算，不能从样本或无关统计推断。"
    "源表没有实施期限时不指定天数或截止日期。工厂作业人数称为作业人数。\n"
)

_THRESHOLD_FIELD = re.compile(
    r"阈值|标准(?!差|名称|编码)|目标(?!客户|产品|日期)|限值|上限|下限|规格限|\b(?:threshold|standard|target|specification limit|"
    r"upper limit|lower limit|soglia|standard|obiettivo|limite)\b", re.I,
)
_MEASUREMENT_FAMILIES = (
    re.compile(r"温湿度|温度|肉温|\btemperatur\w*\b", re.I),
    re.compile(r"温湿度|湿度|\b(?:humidity|umidità)\b", re.I),
    re.compile(r"时长|时间|分钟|\b(?:duration|time|durata|tempo)\b", re.I),
)
_JUDGMENT = re.compile(
    r"(?:(?:处于|保持在|均在|在|未超出|超出)(?:合理|正常|标准|可接受)范围(?:内|外)?|没有问题|"
    r"未见明显异常波动|未见明显异常|不?符合(?:工艺)?标准|"
    r"(?:均|都)?(?:无异常|正常|异常值|异常|未达标|达标|未超标|超标|不?合格)(?!率|品|件数|批次|人数|记录)|"
    r"\b(?:within|outside|in) (?:the )?(?:(?:normal|acceptable|specified|expected) )?(?:range|limits?)\b|"
    r"\b(?:no (?:significant )?(?:anomal(?:y|ies)|abnormalities)|abnormal|normal|anomalous|"
    r"(?:meets?|misses?|exceeds?|below|above) (?:the )?(?:target|standard|limit)|"
    r"(?:within|out of) spec(?:ification)?|no issues|acceptable|compliant|noncompliant)\b|"
    r"\b(?:rientr\w+ nella norma|fuori norma|nei limiti|fuori (?:dai )?limiti|"
    r"(?:nessun[ae]? )?anomal(?:o|a|i|e|ia|ie)|normal[ei]|regolar[ei]|(?:non )?conform[ei]|nella norma|fuori specifica|"
    r"non presenta problemi|accettabil[ei]|(?:supera|raggiunge) (?:la soglia|il limite|l'obiettivo))\b)", re.I,
)
_NO_BASIS = re.compile(
    r"无法(?:判断|判定|评估)|不能判断|不足以(?:判断|判定)|(?:缺少|未提供|未给出).{0,10}(?:阈值|标准|目标)|"
    r"cannot (?:determine|assess)|no (?:threshold|standard)|"
    r"impossibile|non (?:è possibile|si può)|manca (?:una|la) soglia", re.I,
)
_FACTORY = re.compile(r"车间|产线|生产|实产|机台|良品|工序|作业人数|\b(?:factory|production|workshop|reparto|produzione)\b", re.I)
_TRAFFIC = re.compile(r"客流量?|\b(?:foot traffic|customer traffic|affluenza (?:di clienti|dei clienti))\b", re.I)
_DEADLINE_FIELD = re.compile(r"期限|截止|计划日期|实施时长|试点天数|\b(?:deadline|due date|pilot duration|scadenza|durata)\b", re.I)
_PERIOD = (r"(?P<period>\d+\s*[-–]?\s*(?:个?工作日|天|周|个?月|days?|weeks?|months?|giorni|settimane|mesi)"
           r"(?:\s*(?:内|试点|pilot|pilota))?|\d{4}-\d{2}-\d{2}|(?:本|下)(?:周|月|季度)内?|"
           r"(?:next|this) (?:week|month|quarter)|la prossima settimana|il prossimo mese|立即|immediately|subito)")
_DEADLINE_LABEL = r"实施时间|实施时长|实施期限|试点时长|期限|时间窗口|duration|deadline|durata|scadenza"
_LABELLED_DEADLINE = re.compile(
    rf"(?:[，,；;]\s*)?\s*(?P<label_bold>\*\*)?(?:{_DEADLINE_LABEL})\s*(?:[:：为]\s*)?"
    rf"(?P<period_bold>\*\*)?{_PERIOD}(?(period_bold)\*\*)(?(label_bold)\*\*)", re.I,
)
_LABELLED_BEFORE_DATE = re.compile(
    rf"^[ \t]*(?:[-•][ \t]+)*(?:\*\*)?(?:{_DEADLINE_LABEL})(?:\*\*)?\s*[:：]\s*"
    r"(?:需要?|须|应)?\s*在\s*(?P<period>\d{4}-\d{2}-\d{2})\s*(?:之前|前)\s*", re.I,
)
_INLINE_DEADLINE = re.compile(
    rf"(?P<intro>实施\s*|为期\s*|在\s*|within\s+|for\s+|entro\s+|per\s+|截止\s*|截至\s*|by\s+)?"
    rf"(?P<bold>\*\*)?{_PERIOD}(?(bold)\*\*)", re.I,
)
_ADVICE = re.compile(r"建议|实施时长|试点|\b(?:recommend\w*|action plan|pilot|raccomand\w*|pilota)\b", re.I)
_ADVICE_SECTION = re.compile(r"建议|行动|改进|\b(?:advice|actions?|improvements?|recommendations?|raccomandazioni|azioni|miglioramenti)\b", re.I)
_BOLD_HEADING = re.compile(r"\s*\*\*([^*\n]+)\*\*\s*[:：]?\s*")
_ADVICE_START = re.compile(r"^[\s*#>\-•\d.、]*?(?:建议|请|应|consider\b|si consiglia\b)", re.I)
_CONDITION_START = re.compile(
    r"^[\s*>\-•\d.、]*(?:建议\s*)?(?:如果|假如|若|当(?!日|天|时|月|年|周|班)|\b(?:if|when|se|qualora)\b)", re.I,
)
_SENTENCES = re.compile(r"[^\n。！？!?；;]+?(?:[。！？!?；;]|\.(?=\s|$)|(?=\n|$))|[\n。！？!?；;]")
_CLAUSES = re.compile(r"[，；;]|,(?!\d)|(?<!\d),")
_NUMBER = r"\d+(?:,\d{3})*(?:\.\d+)?"
_DAILY_AVERAGE = re.compile(
    r"日均|(?:每天|每日)平均|\b(?:daily (?:averages?|means?)|(?:average|mean) daily|media giornalier[ae])\b", re.I,
)
_IT_DAILY_NUMBER = r"\d+(?:\.\d{3})*(?:,\d+)?"
_DAILY_VALUE = re.compile(rf"(?<![\w.,-])[+-]?(?:{_IT_DAILY_NUMBER}|{_NUMBER})(?![\d-]|[.,]\d)")
_COUNT_AFTER_VALUE = re.compile(r"\s*\**\s*(?:天|日(?!均)|行|条|\b(?:days?|rows?|records?|giorni|righe)\b)", re.I)
_DAILY_CORRECTION = {
    "zh-CN": "无法核实该日均值。日均应按有记录的日期数计算。",
    "en-US": "That daily average could not be verified. Use the number of recorded dates to calculate it.",
    "it-IT": "Non è stato possibile verificare la media giornaliera. Il calcolo richiede il numero di date registrate.",
}
_ROW_UNIT = r"趟|次|批|条|笔|记录|起|(?:rows?|records?|volte|registrazioni)\b"
_COUNT = re.compile(rf"(?P<n>{_NUMBER})\s*\**\s*(?P<unit>{_ROW_UNIT}|项|箱|件|卷|个|人|行|"
                    r"(?:trips?|items?|units?|cases?|lotti|righe|viaggi)\b)", re.I)
_COUNTING_UNIT = re.compile(_ROW_UNIT, re.I)
_COUNT_QUESTION = re.compile(rf"(?:多少|几)\s*(?:{_ROW_UNIT})|\b(?:how many|quante)\s+(?:{_ROW_UNIT})", re.I)
_SHARE = re.compile(r"(?:占(?!用)|占比|\bshare\b|\bof the total\b|\bdel totale\b|\bquota\b)", re.I)
_PERCENT = re.compile(r"(?P<n>\d+(?:[.,]\d+)?)\s*[%％]")
_GROUP_NAMES = r"车间|产线|班组|门店|区域|品类|客户|供应商|机台|工段|workshop|plant|group|store|region|reparto"
_GROUP_COLUMN = re.compile(_GROUP_NAMES, re.I)
_GROUP_MENTION = re.compile(
    rf"^\s*(?:在|其中)?\s*\**\s*(?P<label>[\w.-]{{1,40}}?)\s*\**\s*(?P<kind>{_GROUP_NAMES})", re.I,
)
_LIST_GROUP = re.compile(rf"^\s*[-•]\s*\**\s*(?P<label>[\w.-]+)\s*\**\s*[:：]\s*\**\s*(?P<n>{_NUMBER})")
_SHARE_NUMBER = re.compile(r"(?P<n>\d+(?:[.,]\d+)?(?:\s*/\s*\d+)?\s*[%％]?)")
_QUOTED = re.compile(r"[「『“‘\"`][^」』”’\"`\n]+[」』”’\"`]|(?<!\w)'[^'\n]+'(?!\w)")
_USER_RANGE = re.compile(
    r"\d+(?:[.,]\d+)?\s*(?:℃|°[CF]|摄氏度|度|%)?\s*(?:到|至|~|～|[-–—]|\bto\b|\ba\b)\s*"
    r"\d+(?:[.,]\d+)?\s*(?:℃|°[CF]|摄氏度|度|%|分钟|小时|minutes|ore|minuti)", re.I,
)
_VAGUE_SHARE = re.compile(r"大约一半|差不多一半|接近一半|将近一半|(?:不|未)?超过一半|一半以上|近一半|约一半|"
                          r"近五成|近半(?![年月日天周])|(?:未)?过半|\b(?:nearly|almost|about|(?:not )?more than) half\b|"
                          r"\b(?:quasi|circa|oltre|non oltre) la metà\b", re.I)
_VAGUE_SHARE_MARKER = re.compile(
    r"占比|占(?!用)|\b(?:accounts? for|represents?|share|rappresenta|costituisce|quota)\b", re.I,
)
_WHOLE_SHARE_CN = r"(?:全[月表量部](?:总?用量|总量)?|总用量|总量|总计)"
_SHARE_DENOMINATOR_CN = re.compile(
    rf"{_WHOLE_SHARE_CN}\s*(?:(?:合计|共计)\s*)?"
    rf"(?:(?P<total>{_NUMBER})\s*(?P<unit>卷|公斤|千克|kg|吨|件|箱|批|次|分钟|小时|元|欧元)\s*)?"
    r"(?:中的?|的)?\s*(?:比例)?", re.I,
)
_SHARE_DENOMINATOR_FOREIGN = re.compile(r"(?:of the total(?: volume| usage)?|del totale)", re.I)
_NEGATED_HALF = re.compile(
    r"(?:没有|并未|并没有)\s*(?:超过一半|过半)|\b(?:not exceeding|no more than) half\b", re.I,
)
_AGGREGATE = re.compile(r"(?:合计|总计|共计|一共|总共|小计|共|累计|\b(?:total(?:led|ed)?|subtotal|in tutto|totale)\b)", re.I)
_EXPLICIT_COUNT_TOTAL = re.compile(
    r"^\s*\**\s*(?:(?:共有|共计|一共|总计|\bin tutto\b)(?:\s*[:：])?|\btotal\s*[:=])\s*\**", re.I
)
_ROLLUP = re.compile(rf"(?P<n>{_NUMBER})\s*\**\s*(?P<unit>kg|公斤|吨|分钟|小时|元|欧元|"
                     r"(?:minutes?|hours?|euros?|tonnes?|chilogrammi|minuti|ore)\b)", re.I)
_TEXT = {
    "zh-CN": ("源表没有该指标的阈值，以上只描述范围与极值。",
              "源表缺少可绘制所问指标的数据，本次未出图。", "作业人数"),
    "en-US": ("The source has no threshold for this metric. The answer describes only its range and extremes.",
              "The requested metric cannot be charted from the available source columns.", "staff count"),
    "it-IT": ("La fonte non indica soglie per questa metrica. La risposta descrive solo l'intervallo e gli estremi.",
              "Le colonne disponibili non consentono di tracciare la metrica richiesta.", "numero di addetti"),
}
_UNCONFIRMED_VERDICT = {
    "zh-CN": "源表没有该指标的阈值，无法确认相关判定。",
    "en-US": "The source has no threshold for this metric. The assessment cannot be confirmed.",
    "it-IT": "La fonte non indica soglie per questa metrica. La valutazione non può essere confermata.",
}


_MISSING_VALUES = {"", "-", "—", "n/a", "nan", "none", "null", "tbd", "无", "未知", "未设置", "未提供",
                   "未设定", "无数据", "不适用", "unknown", "ignoto"}
_THRESHOLD_NUMBER = r"[+\-−]?\d+(?:[.,]\d+)?"
_BOUND_UNIT = r"(?:℃|°[CF]|摄氏度|度|[%％]|分钟|小时|秒|kg|g|ppm|min|ms|ore|minuti)?"
_VALID_BOUND = re.compile(rf"\s*(?:<=|>=|[<>=≤≥]|不超过|至少|至多)?\s*{_THRESHOLD_NUMBER}\s*{_BOUND_UNIT}"
                          rf"(?:\s*(?:到|至|~|～|[-–—]|\bto\b|\ba\b)\s*{_THRESHOLD_NUMBER}\s*{_BOUND_UNIT})?\s*", re.I)
_MEASURE_UNIT = re.compile(r"(?:\s*[（(](?:℃|°[CF]|%|％|kg|g|分钟|小时|秒)[）)]|\s*(?:℃|°[CF]|%|％|kg|分钟|小时|秒))$", re.I)
_CATEGORY_NAME = re.compile(r"类别|分类|状态|编码|编号|班组|车间|产线|\b(?:category|status|code|identifier)\b", re.I)

_SCREENING_UNIT = r"(?:℃|°[CF]|摄氏度|%|％|度|分钟|小时|minutes?|minuti|hours?|ore)"
_BOUND_PREFIXES = {
    "<=": ("<=", "≤", "不超过", "不高于", "不得超过", "不得高于", "不能高于", "未超过", "未高于", "没有超过", "不大于", "上限", "至多",
           "at most", "no more than", "not exceed", "upper limit", "non oltre", "al massimo", "limite massimo"),
    ">=": (">=", "≥", "不低于", "不得低于", "未低于", "不小于", "下限", "至少", "at least", "no less than", "lower limit", "almeno", "limite minimo"),
    "<": ("<", "低于", "小于", "below", "less than", "sotto", "inferiore a"),
    ">": (">", "高于", "大于", "超过", "above", "greater than", "exceed", "exceeds", "oltre", "sopra", "superiore a", "maggiore di"),
    "=": ("控制在", "保持在", "应在", "应保持在", "must be", "should be", "deve essere"),
}
_BOUND_OP = {word: op for op, words in _BOUND_PREFIXES.items() for word in words}
_BOUND_SUFFIXES = {"以上": ">=", "以下": "<=", "以内": "<=", "左右": "approx", "为上限": "<=", "为下限": ">="}
_PREFIX_PATTERN = "|".join(re.escape(word) for word in sorted(_BOUND_OP, key=len, reverse=True))
_SUFFIX_PATTERN = "|".join(_BOUND_SUFFIXES)
_POINT_PATTERN = "|".join(_BOUND_PREFIXES["="])
_SCREENING_BOUND = re.compile(
    rf"(?:(?:{_POINT_PATTERN})\s*)?(?P<lower>{_THRESHOLD_NUMBER})\s*(?P<lower_unit>{_SCREENING_UNIT})?"
    rf"\s*(?:[-–—~～至到]|\b(?:to|and|e)\b)\s*"
    rf"(?P<upper>{_THRESHOLD_NUMBER})\s*(?P<upper_unit>{_SCREENING_UNIT})|"
    rf"(?:(?P<prefix>{_PREFIX_PATTERN})\s*(?:[:：为是]\s*)?)?"
    rf"(?P<value>{_THRESHOLD_NUMBER})\s*(?P<unit>{_SCREENING_UNIT})\s*"
    rf"(?(prefix)|(?={_SUFFIX_PATTERN}))(?P<suffix>{_SUFFIX_PATTERN})?", re.I,
)
_OBSERVED_COUNT = re.compile(
    rf"(?:的(?:共)?有|共(?:计)?|共有)\s*{_THRESHOLD_NUMBER}\s*(?:天|次|批|趟|条)"
    rf"|\b(?:on|for|in|per)\s+{_THRESHOLD_NUMBER}\s+(?:days?|times?|batches|giorn[oi]|volte|lotti)\b", re.I,
)
_DAY_COUNT = re.compile(r"(?:的\s*(?:共\s*)?有|共(?:计|有)?)\s*(?P<zh>\d+)\s*天"
                        r"|\b(?:on|for|in|per)\s+(?P<foreign>\d+)\s+(?:days?|giorn[oi])\b", re.I)
_COMPARISONS = {"<": operator.lt, "<=": operator.le, ">": operator.gt, ">=": operator.ge}
_COUNT_QUALIFIER = re.compile(
    r"且|或|以及|其中|连续|累计|各|每|约|平均|最高|最低|峰值|\b(?:and|or|consecutive|per|average|"
    r"maximum|minimum|approx\w*|e|o|consecutiv\w*)\b", re.I,
)
_CALENDAR_WINDOW = re.compile(
    r"(?<!\d)(?:(?P<iso_year>\d{4})-(?P<iso_month>0[1-9]|1[0-2])(?:-(?P<iso_day>0[1-9]|[12]\d|3[01]))?(?![\d-])"
    r"|(?:(?P<year>\d{4})\s*年\s*)?(?P<month>0?[1-9]|1[0-2])\s*月(?:\s*(?P<day>0?[1-9]|[12]\d|3[01])\s*[日号])?)",
)
_OTHER_DATE_WINDOW = re.compile(
    r"(?:最近|过去|未来|[上下本当近前后今去同])\s*[一二两三四五六七八九十半\d]*\s*(?:周|个?月|季度|年|天)|"
    r"\d{4}\s*年|\d{4}[-/]\d|\d+\s*[日号]|[上中下]旬|[前后]半(?:段|月)|季度|星期|周[一二三四五六日末]|(?:当|同|今|昨|明)天|"
    r"(?:之前|之后|以来|起至|截至|截止|按周|每周|哪周)|\b(?:last|this|next|past)\s+(?:\d+\s+)?(?:days?|weeks?|months?|years?)\b|"
    r"\b(?:january|february|march|april|may|june|july|august|september|october|november|december|"
    r"gennaio|febbraio|marzo|aprile|maggio|giugno|luglio|agosto|settembre|ottobre|novembre|dicembre|"
    r"today|yesterday|tomorrow|weekly|ieri|oggi|domani)\b", re.I,
)


def _source_values(frame: pd.DataFrame, pattern: re.Pattern):
    for name, series in frame.items():
        if pattern.search(str(name).replace("_", " ")):
            values = series.dropna().astype(str).str.strip().str.casefold()
            yield str(name), values[~values.isin(_MISSING_VALUES)]


def _numeric_measure(series: pd.Series) -> bool:
    if pd.api.types.is_bool_dtype(series) or pd.api.types.is_datetime64_any_dtype(series):
        return False
    values = series.dropna()
    return not values.empty and _to_num(values).notna().all()


def _strip_judgment(sentence: str) -> str:
    """Remove only trailing, separable verdict clauses after a measured observation."""
    if re.search(r"[（(][^（）()]*[）)]", sentence):
        return sentence  # The parenthesis may also contain an action or another measurement.
    terminal = re.search(r"[。.!！?？；;]$", sentence)
    end = terminal.start() if terminal else len(sentence)
    text = sentence[:end]
    cuts = [match.end() for match in _CLAUSES.finditer(text)]
    for start in reversed(cuts):
        clause = text[start:].strip()
        verdict = _JUDGMENT.search(clause)
        if not verdict or verdict.end() != len(clause) or re.search(r"\d", clause) or _ADVICE_START.match(clause):
            break
        previous = text[:start - 1].rstrip()
        if not re.search(r"\d", previous):
            break
        text = previous
    return text + (terminal[0] if terminal else "") if text != sentence[:end] else sentence


class _JudgmentAudit:
    def __init__(self, frame: pd.DataFrame, query: str):
        self.labels = {}
        self.category_names = set()
        self.category_columns = []
        self.category_values = None
        for name, series in frame.items():
            name = str(name)
            if _THRESHOLD_FIELD.search(name):
                continue
            if not _CATEGORY_NAME.search(name) and _numeric_measure(series):
                self.labels[name] = _MEASURE_UNIT.sub("", name).strip()
            else:
                self.category_names.add(name)
                self.category_columns.append(series)
        self.thresholds = set()
        for name, values in _source_values(frame, _THRESHOLD_FIELD):
            if values.str.fullmatch(_VALID_BOUND).any():
                explicit = self.mentioned(name)
                generic = not _THRESHOLD_FIELD.sub("", name).strip(" _-:：")
                self.thresholds.update(explicit or (set(self.labels) if generic and len(self.labels) == 1 else set()))
        assessment = _QUOTED.sub("", query)
        self.asked = self.mentioned(assessment)
        self.supplied = set()
        for part in _CLAUSES.split(assessment):
            if _USER_RANGE.search(part):
                self.supplied.update(self.mentioned(part) or (self.asked if len(self.asked) == 1 else set()))

    def mentioned(self, text: str) -> set[str]:
        named = {name for name, label in self.labels.items() if _names_column(text, name) or _names_column(text, label)}
        for family in _MEASUREMENT_FAMILIES:
            if family.search(text):
                related = {name for name in self.labels if family.search(name)}
                if len(related) == 1:
                    named.update(related)
        return named

    def protected(self, text: str, advice_section: bool) -> bool:
        if (advice_section or _ADVICE_START.match(text) or text.lstrip().startswith("#")
                or any(_JUDGMENT.search(quote[0]) for quote in _QUOTED.finditer(text))
                or any(_names_column(text, name) for name in self.category_names)):
            return True
        if self.category_values is None:
            self.category_values = {str(value).strip() for series in self.category_columns for value in series.dropna().unique()
                                    if str(value).strip()}
        return any(_names_column(text, value) for value in self.category_values if len(value) <= len(text))

    def rewrite(self, sentence: str, advice_section: bool) -> tuple[str, bool]:
        if not _JUDGMENT.search(sentence) or _NO_BASIS.search(sentence):
            return sentence, False
        metrics = self.mentioned(_QUOTED.sub("", sentence)) or self.asked
        missing = metrics - self.thresholds - self.supplied
        if not missing or self.protected(sentence, advice_section):
            return sentence, False
        return (_strip_judgment(sentence) if missing == metrics else sentence), True


def _bound_unit(unit: str) -> str:
    aliases = {"°c": "℃", "摄氏度": "℃", "％": "%", "minutes": "分钟", "minute": "分钟", "minuti": "分钟",
               "hour": "小时", "hours": "小时", "ore": "小时"}
    unit = unit.casefold()
    return aliases.get(unit, unit)


def _bound_number(value: str) -> Decimal:
    return Decimal(value.replace(",", ".").replace("−", "-"))


def _bound_specs(text: str) -> list[tuple]:
    specs = []
    for match in _SCREENING_BOUND.finditer(text):
        if match["lower"] is not None:
            upper_unit = _bound_unit(match["upper_unit"])
            specs.append(("range", _bound_number(match["lower"]), _bound_unit(match["lower_unit"] or upper_unit),
                          _bound_number(match["upper"]), upper_unit))
        else:
            prefix = _BOUND_OP.get((match["prefix"] or "").casefold())
            suffix = _BOUND_SUFFIXES.get(match["suffix"])
            op = suffix if prefix in {None, "="} and suffix else prefix if suffix in {None, prefix} else "ambiguous"
            specs.append((op, _bound_number(match["value"]), _bound_unit(match["unit"])))
    return specs


def _calendar_window(text: str) -> tuple | None:
    windows = {tuple(int(part) if part else None for part in (
        match["iso_year"] or match["year"], match["iso_month"] or match["month"], match["iso_day"] or match["day"],
    )) for match in _CALENDAR_WINDOW.finditer(text)}
    if (len(windows) > 1 or re.search(r"月(?:初|末|底|内前|内后)", text)
            or _OTHER_DATE_WINDOW.search(_CALENDAR_WINDOW.sub("", text))):
        return None
    return next(iter(windows), ())


def _rows_in_window(dates: pd.Series, window: tuple) -> pd.Series | None:
    if not window:
        return dates.notna()
    year, month, day = window
    mask = dates.dt.month.eq(month)
    if year is None and dates[mask].dt.year.nunique() != 1:
        return None
    if year is not None:
        mask &= dates.dt.year.eq(year)
    if day is not None:
        mask &= dates.dt.day.eq(day)
    return mask


def _verified_query_window(frame, field_meta, query, result, full_source) -> tuple | None:
    if not full_source or result is None or result.total_rows != len(frame):
        return None
    window = _calendar_window(query)
    if window is None:
        return None
    date_column, dates = _date_column(frame, field_meta)
    if not window:
        if result.filters_desc or result.matched_rows != len(frame):
            return None
        if dates is not None and dates.dt.to_period("M").nunique() == 1:
            first = dates.iloc[0]
            return (first.year, first.month, None)
        return ()
    if dates is None or (mask := _rows_in_window(dates, window)) is None or not mask.any():
        return None
    if int(mask.sum()) != result.matched_rows:
        return None
    year = dates[mask].iloc[0].year
    _, month, day = window
    if not result.filters_desc:
        return (year, month, day) if mask.all() else None

    # Match only predicates that select exactly the requested calendar window.
    month_label = f"{year:04d}-{month:02d}"
    if day is not None:
        allowed = [[f"{date_column} == '{month_label}-{day:02d}'"]]
    else:
        last = calendar.monthrange(year, month)[1]
        allowed = [[f"{date_column} == '{month_label}'"],
                   [f"{date_column} >= '{month_label}-01'", f"{date_column} <= '{month_label}-{last}'"]]
        if dates.dt.year.nunique() == 1:
            allowed.append([f"{MONTH_SCOPE_COL} == {month}"])
    return (year, month, day) if sorted(result.filters_desc) in [sorted(filters) for filters in allowed] else None


class _ScreeningDayCount:
    def __init__(self, frame: pd.DataFrame, query: str, field_meta, audit: _JudgmentAudit):
        self.frame = frame
        self.window = _calendar_window(_QUOTED.sub("", query))
        self.field_meta = field_meta
        self.audit = audit

    def protected(self, text: str) -> bool:
        if (text.lstrip().startswith("#")
                or any(_SCREENING_BOUND.search(quote[0]) or _JUDGMENT.search(quote[0])
                       for quote in _QUOTED.finditer(text))
                or any(_names_column(text, name) for name in self.audit.category_names)):
            return True
        if self.audit.category_values is None:
            self.audit.category_values = {str(value).strip() for series in self.audit.category_columns
                                          for value in series.dropna().unique() if str(value).strip()}
        return any(_names_column(text, value) for value in self.audit.category_values if len(value) <= len(text))

    def correct_day_count(self, clause: str, metrics: set[str], bounds: list[tuple]) -> str:
        if len(metrics) != 1 or len(bounds) != 1 or self.window is None:
            return clause
        claim = _DAY_COUNT.search(clause)
        if claim is None or _COUNT_QUALIFIER.search(clause) or self.protected(clause):
            return clause
        op, limit, unit = bounds[0][:3]
        metric = next(iter(metrics))
        measure_unit = re.search(rf"({_SCREENING_UNIT})\s*[)）]?\s*$", metric, re.I)
        if op not in _COMPARISONS or measure_unit is None or _bound_unit(measure_unit[1]) != unit:
            return clause
        window = _calendar_window(clause)
        if window is None or (window and self.window and window != self.window):
            return clause
        _, dates = _date_column(self.frame, self.field_meta)
        if dates is None or (mask := _rows_in_window(dates, window or self.window)) is None or not mask.any():
            return clause
        values = _to_num(self.frame.loc[mask, metric])
        if not values.abs().lt(float("inf")).all():
            return clause
        count = dates[mask][_COMPARISONS[op](values, float(limit))].nunique()
        start, end = claim.span(claim.lastgroup)
        return clause if count == int(claim[claim.lastgroup]) else f"{clause[:start]}{count}{clause[end:]}"

    def rewrite(self, sentence: str) -> str:
        if not _DAY_COUNT.search(sentence) or _CONDITION_START.match(sentence):
            return sentence
        previous = set()

        def correct_clause(clause):
            nonlocal previous
            named = self.audit.mentioned(_QUOTED.sub("", clause))
            metrics = named or previous or self.audit.asked
            previous = named or previous
            if _OBSERVED_COUNT.search(clause):
                return self.correct_day_count(clause, metrics, _bound_specs(clause))
            return clause

        return _rewrite_clauses(sentence, correct_clause)


def _rewrite_clauses(sentence: str, rewrite) -> str:
    quotes = [match.span() for match in _QUOTED.finditer(sentence)]
    quotes.extend(match.span() for match in re.finditer(r"[（(][^()（）]*[）)]", sentence))
    parts = []
    start = 0
    for cut in _CLAUSES.finditer(sentence):
        if any(left <= cut.start() < right for left, right in quotes):
            continue
        parts.append(sentence[start:cut.start()])
        start = cut.end()
    parts.append(sentence[start:])
    clauses = [rewrite(clause) for clause in parts]
    if clauses == parts:
        return sentence
    separator = "，" if re.search(r"[\u3400-\u9fff]", sentence) else ","
    cleaned = separator.join(clause for clause in clauses if clause.strip()).strip()
    cleaned = re.sub(r"([（(])\s*[,，]\s*", r"\1", cleaned)
    cleaned = re.sub(r"\s*[（(]\s*[）)]", "", cleaned)
    if cleaned and sentence[-1] in "。.!！?？" and cleaned[-1] not in "。.!！?？":
        cleaned += sentence[-1]
    return cleaned


def _number(match: re.Match) -> Decimal:
    return Decimal(match["n"].replace(",", "." if match.re is _PERCENT else ""))


def _matches(value, claim: re.Match) -> bool:
    if value is None or not math.isfinite(float(value)):
        return False
    number = _number(claim)
    precision = Decimal(1).scaleb(number.as_tuple().exponent)
    return abs(Decimal(str(value)) - number) <= precision / 2


def _unit_matches(unit: str, measure: str) -> bool:
    for aliases in (("kg", "公斤", "千克", "chilogrammi"), ("分钟", "minuti", "min", "minutes"),
                    ("小时", "hours", "ore"), ("趟", "trips", "viaggi"), ("件", "units", "items")):
        if unit.casefold() in aliases:
            return any(alias in measure.casefold() for alias in aliases)
    return unit.casefold() in measure.casefold()


def group_claim_present(answer: str) -> bool:
    return any(_LIST_GROUP.match(line) or (line.lstrip().startswith("|") and re.search(r"\|\s*\**\d", line))
               or (_GROUP_COLUMN.search(line) and (_COUNT.search(line) or _SHARE.search(line) or _ROLLUP.search(line)))
               for line in answer.splitlines())


def _row_counts(series: pd.Series) -> dict:
    return series.dropna().astype(str).str.strip().value_counts().to_dict()


def _names_column(text: str, name: str) -> bool:
    return bool(name and re.search(rf"(?<![A-Za-z0-9_]){re.escape(name)}(?![A-Za-z0-9_])", text, re.I))


def _numeric_rendering(value, literal: str, *, share: bool) -> str | None:
    """Return a replacement only when the displayed precision disagrees with the source."""
    raw = literal.strip()
    suffix = raw[-1:] if raw.endswith(("%", "％")) else ""
    if "/" in raw:
        if not share or suffix:
            return None
        try:
            actual = Fraction(raw.replace(" ", ""))
        except (ValueError, ZeroDivisionError):
            return None
        expected = Fraction(value).limit_denominator()
        return f"{expected.numerator}/{expected.denominator}" if expected != actual else None
    number = raw.removesuffix(suffix) if suffix else raw
    decimal_comma = share and "," in number and "." not in number
    parsed = Decimal(number.replace(",", "." if decimal_comma else ""))
    expected = Decimal(str(value)) * (100 if suffix else 1)
    precision = max(0, -parsed.as_tuple().exponent)
    if share and not suffix and precision == 0:
        precision = 2
    if abs(expected - parsed) <= Decimal(1).scaleb(-precision) / 2:
        return None
    spec = "," if not share and "," in number else ""
    formatted = format(expected, f"{spec}.{precision}f")
    return (formatted.replace(".", ",") if decimal_comma else formatted) + suffix


class _GroupClaimAudit:
    """Use an executed plan, or a provable whole-table row count for a named dimension."""

    def __init__(self, frame, result, query, full_source):
        self.result = result
        self.frame = frame if full_source and result is None and not re.search(
            r"\d+\s*月|\d{4}-\d|上周|本周|本月|上月|昨天|今天|缺失|未登记|未写|没写|未填", query,
        ) else None
        self.metric = None
        if result and result.verification_scope is not None:
            self.frame, self.metric = result.verification_scope
        self.group_totals = {}
        self.query_counts_rows = bool(_COUNT_QUESTION.search(query))
        self.named_measure = any(
            (_names_column(query, str(name)) or _names_column(query, _MEASURE_UNIT.sub("", str(name)).strip()))
            and not _CATEGORY_NAME.search(str(name)) and not _THRESHOLD_FIELD.search(str(name))
            and _numeric_measure(series) for name, series in frame.items()
        )
        self.planned = {}
        self.table = None
        if result and result.mode == "grouped" and len(result.group_by) == 1:
            for row in result.rows:
                self.planned[str(row[0]).strip()] = row[1:]

    def facts(self, label: str, kind: str | None):
        label = label.strip()
        result = self.result
        facts = []
        if label in self.planned:
            if kind and kind.casefold() not in result.group_by[0].casefold():
                return []
            facts = [(result.metric_functions.get(col), result.total_columns.get(col, col) or col, value,
                      result.totals.get(col)) for col, value in zip(result.columns[1:], self.planned[label])
                     if value is not None and math.isfinite(float(value))]
        if self.frame is None:
            return facts
        columns = [i for i, name in enumerate(self.frame.columns) if _GROUP_COLUMN.search(str(name))
                   and (not kind or kind.casefold() in str(name).casefold())]
        if len(columns) != 1:
            return facts
        index = columns[0]
        if index not in self.group_totals:
            grouping = self.frame.iloc[:, index]
            # Preserve every plausible source-backed count or sum. Use column
            # positions so duplicate labels cannot select a different measure.
            numerics = {i: _to_num(series) for i, (_, series) in enumerate(self.frame.items())
                        if i != index and not pd.api.types.is_datetime64_any_dtype(series)}
            numeric = pd.DataFrame(numerics, index=self.frame.index).dropna(axis=1, how="all")
            keys = grouping.dropna().astype(str).str.strip()
            self.group_totals[index] = (_row_counts(grouping), numeric.groupby(keys).sum(min_count=1), numeric.sum(min_count=1))
        counts, sums, denominators = self.group_totals[index]
        if label not in counts:
            return facts
        # Only validated row-count scope is eligible for replacement; a sum
        # plan supplies preservation evidence without authorizing a row count.
        mode = "rows" if self.metric is None or (self.metric["func"] == "count" and self.metric["col"] is None) else "count"
        facts.append((mode, "", counts[label], len(self.frame)))
        if label in sums.index:
            facts.extend(("sum", str(self.frame.columns[i]), value, denominators[i])
                         for i, value in sums.loc[label].items() if math.isfinite(float(value)))
        return facts

    def _replace_claim(self, text, span, facts, *, share=False, unit=""):
        values = set()
        row_value = None
        for function, _measure, value, total in facts:
            if function == "ratio" and share:
                values.add(float(value))
            elif function in {"rows", "count", "sum"}:
                if not share:
                    values.add(float(value))
                elif total and 0 <= value <= total:
                    values.add(float(value / total))
                if function == "rows" and (not share or total):
                    row_value = float(value / total) if share else float(value)
        eligible_unit = _COUNTING_UNIT.fullmatch(unit) if unit else self.query_counts_rows
        if row_value is None or self.named_measure or not eligible_unit:
            return None
        literal = text[slice(*span)]
        if any(_numeric_rendering(value, literal, share=share) is None for value in values):
            return None
        return _numeric_rendering(row_value, literal, share=share)

    def rewrite(self, sentence: str) -> str:
        # Ignore markup without shifting offsets used to replace the number.
        plain = sentence.replace("*", " ")
        edits = []

        def check(span, facts, **kwargs):
            replacement = self._replace_claim(sentence, span, facts, **kwargs)
            if replacement is not None:
                edits.append((span, replacement))
            return replacement is not None

        if plain.lstrip().startswith("|"):
            cells = list(re.finditer(r"(?<=\|)[^|]+(?=\|)", plain))
            if cells and (kind := _GROUP_COLUMN.fullmatch(cells[0][0].strip())):
                roles = {i: bool(_SHARE.search(cell[0])) for i, cell in enumerate(cells[1:], 1)
                         if _SHARE.search(cell[0]) or re.search(r"数量|计数|趟次|记录数|count", cell[0], re.I)}
                # An explicit physical unit in a count header also governs its share column.
                units = [re.search(r"[（(]\s*([^()（）]+)\s*[）)]", cells[i][0]) for i, share in roles.items() if not share]
                self.table = (kind[0], roles, next((m[1].strip() for m in units if m), ""))
            elif cells:
                kind, roles, unit = self.table or (None, {1: False, 2: True}
                                                   if len(cells) == 3 and re.search(r"[%％/]", cells[2][0]) else {}, "")
                facts = self.facts(cells[0][0], kind) if roles and not re.fullmatch(r"\s*[:-]+\s*", cells[0][0]) else []
                for i, share in roles.items():
                    if i >= len(cells) or not facts:
                        continue
                    cell = cells[i]
                    claim = cell[0].strip()
                    pattern = _SHARE_NUMBER if share else re.compile(_NUMBER)
                    if pattern.fullmatch(claim):
                        start = cell.start() + len(cell[0]) - len(cell[0].lstrip())
                        check((start, start + len(claim)), facts, share=share, unit=unit)
        elif item := _LIST_GROUP.match(sentence):
            facts = self.facts(item["label"], None)
            following = plain[item.end():].lstrip()
            if following.startswith(("%", "％", "/")):
                if claim := _SHARE_NUMBER.match(plain, item.start("n")):
                    check((claim.start(), claim.start() + len(claim[0].rstrip())), facts, share=True)
            else:
                explicit = _COUNT.match(plain, item.start("n"))
                if explicit or not following or following[0] in "，,。.!！？?；;":
                    unit = explicit["unit"] if explicit else ""
                    check(item.span("n"), facts, unit=unit)
                    for claim in _PERCENT.finditer(plain, item.end()):
                        check(claim.span(), facts, share=True, unit=unit)
        elif _GROUP_COLUMN.search(plain):
            # Reset at every named group. Bare share clauses inherit only the
            # immediately preceding named group within this sentence.
            offset = 0
            facts = []
            count_unit = ""
            for clause in re.split(r"([，；;]|,(?!\d)|(?<!\d),)", plain):
                if group := _GROUP_MENTION.match(clause):
                    facts = self.facts(group["label"], group["kind"])
                    count_unit = ""
                    if self.result and self.result.breakdown_values:
                        column, total, details = self.result.breakdown_values
                        values = [value for label, value, _ in details if value is not None and str(label) in clause]
                        if values and (len(values) == 1 or _AGGREGATE.search(clause)):
                            facts = [(self.result.metric_functions[column], self.result.total_columns.get(column, column),
                                      sum(values), total)]
                elif re.match(r"\s*(?:全月|全表|整月|全部|总计|overall\b|in totale\b)", clause, re.I):
                    facts = []
                if facts:
                    markers = list(_SHARE.finditer(clause))
                    count_part = clause[:markers[0].start()] if markers else clause
                    count_changed = False
                    for pattern in (_COUNT, _ROLLUP):
                        for claim in pattern.finditer(count_part):
                            count_unit = claim["unit"]
                            span = (offset + claim.start("n"), offset + claim.end("n"))
                            count_changed |= check(span, facts, unit=claim["unit"])
                    if count_changed and (increment := re.search(r"另有(?=\s*\d)", count_part)):
                        edits.append(((offset + increment.start(), offset + increment.end()), "共"))
                    for i, marker in enumerate(markers):
                        limit = markers[i + 1].start() if i + 1 < len(markers) else len(clause)
                        tail = clause[marker.end():limit]
                        percentage = list(_PERCENT.finditer(tail)) or list(_SHARE_NUMBER.finditer(tail))[-1:]
                        for claim in percentage:
                            end = claim.start() + len(claim[0].rstrip())
                            check((offset + marker.end() + claim.start("n"), offset + marker.end() + end), facts,
                                  share=True, unit=count_unit)
                offset += len(clause)
        for (start, end), value in sorted(edits, reverse=True):
            sentence = sentence[:start] + value + sentence[end:]
        return sentence


def _is_complete_count_breakdown(suffix: str, result: ExecResult, column: str, unit: str) -> bool:
    """A bare list must account for every group, including any hidden by a limit."""
    if (not suffix.startswith(("，", ",")) or result.mode != "grouped" or len(result.group_by) != 1
            or not result.rows or result.group_count != len(result.rows)):
        return False
    details = [part.strip() for part in re.split(r"[、，,]", suffix[1:])]
    if len(details) != len(result.rows):
        return False
    index = result.columns.index(column)
    if sum(row[index] for row in result.rows) != result.totals[column]:
        return False
    expected = {f"{str(row[0]).strip()}{_fmt(row[index])}{unit}" for row in result.rows}
    return len(expected) == len(details) and expected == set(details)


def _correct_explicit_count_total(sentence: str, result: ExecResult | None, query: str) -> tuple[str, str | None]:
    if result is None or not (prefix := _EXPLICIT_COUNT_TOTAL.match(sentence)):
        return sentence, None
    counts = [column for column, func in result.metric_functions.items() if func == "count"]
    if len(counts) != 1:
        return sentence, None
    column = counts[0]
    total = result.totals.get(column)
    if total is None and result.mode == "aggregate" and result.rows:
        total = result.rows[0][result.columns.index(column)]
    claim = _COUNT.search(sentence)
    if (total is None or claim is None or not _COUNTING_UNIT.fullmatch(claim["unit"])
            or not _unit_matches(claim["unit"], f"{column} {query}")):
        return sentence, None
    # A qualifier on either side of the count may describe only a subset.
    # Filtered aggregates already carry the scope used for their count.
    if result.mode != "aggregate" or not result.filters_desc:
        # A comma followed by 其中 introduces a breakdown of the preceding total.
        suffix = sentence[claim.end():].strip(" \t*。.!！；;")
        if (sentence[prefix.end():claim.start()].strip()
                or (suffix and not re.match(r"[，,]\s*其中", suffix)
                    and not _is_complete_count_breakdown(suffix, result, column, claim["unit"]))):
            return sentence, None
    if _matches(total, claim):
        return sentence, column
    start, end = claim.span("n")
    return f"{sentence[:start]}{int(total)}{sentence[end:]}", column


def _deduplicate_count_note(answer: str, result: ExecResult, column: str, locale: str) -> str:
    """Remove only the verified count from the trailing row-level totals note."""
    if not result.asks_total or column not in result.totals:
        return answer
    heading = append_program_correction("", "", locale)
    body, marker, note = answer.rpartition("\n\n" + heading)
    if not marker:
        return answer
    total = result.totals[column]
    line = {
        "zh-CN": f"全表 {column} = {_fmt(total)}。",
        "en-US": f"Source total ({column}) = {total:.15g}.",
        "it-IT": f"Totale della fonte ({column}) = {total:.15g}.",
    }[locale]
    lines = note.split("\n")
    if line not in lines:
        return answer
    lines.remove(line)
    return body + marker + "\n".join(lines) if lines else body


def _rewrite_vague_share(sentence: str, result: ExecResult | None, locale: str, window: tuple | None) -> str:
    if (not result or result.mode != "grouped" or len(result.group_by) != 1
            or len(result.columns) != 2 or window is None or not _VAGUE_SHARE.search(sentence)):
        return sentence
    stated = _calendar_window(sentence)
    if stated is None or (stated and (not window or stated[1:] != window[1:] or stated[0] not in {None, window[0]})):
        return sentence
    if "全月" in sentence and (not window or window[2] is not None):
        return sentence
    field = result.columns[1]
    total = result.totals.get(field)
    if result.metric_functions.get(field) != "sum" or not total or total <= 0:
        return sentence
    source_field = result.total_columns.get(field) or field
    clauses = re.split(r"([，；;]|,(?!\d)|(?<!\d),)", sentence)
    previous = []
    for index, clause in enumerate(clauses[::2]):
        shares = list(_VAGUE_SHARE.finditer(clause))
        prefix = clause[:shares[0].start()] if shares else clause
        named = [(str(label), value) for label, value in result.rows if _names_column(prefix, str(label))]
        matched = named or (previous if _VAGUE_SHARE_MARKER.match(prefix.lstrip()) else [])
        previous = named
        marker = _VAGUE_SHARE_MARKER.search(prefix)
        if len(shares) != 1 or not marker or len(matched) != 1 or _NEGATED_HALF.search(clause):
            continue
        label, value = matched[0]
        if value is None or not 0 <= value <= total:
            continue
        claim = shares[0]
        between = prefix[marker.end():].strip()
        trailing = clause[claim.end():]
        scope = trailing.strip().rstrip("。.!?？！").rstrip()
        share = f"{value / total:.1%}"
        if locale == "it-IT":
            share = share.replace(".", ",")

        denominator = _SHARE_DENOMINATOR_CN.fullmatch(re.sub(r"\*\*([^*\n]+)\*\*", r"\1", between))
        if denominator and not scope:
            if denominator["total"] and (
                    Decimal(denominator["total"].replace(",", "")) != Decimal(str(total))
                    or not _unit_matches(denominator["unit"], source_field)):
                continue
        elif not between and _SHARE_DENOMINATOR_FOREIGN.fullmatch(scope):
            pass
        elif not between and re.fullmatch(_WHOLE_SHARE_CN, scope):
            clauses[index * 2] = f"{prefix.rstrip()}{scope}的{share}{trailing.lstrip()[len(scope):]}"
            continue
        elif not between and not scope and re.fullmatch(
                rf"\s*{_WHOLE_SHARE_CN}(?:之)?中\s*{re.escape(label)}\s*(?:用量)?\s*",
                prefix[:marker.start()], re.I):
            pass
        else:
            continue
        clauses[index * 2] = f"{prefix}{share}{trailing}"
    return "".join(clauses)


def _rewrite_deadlines(text: str, deadlines: set[str], day_deadlines: set[str], locale: str, *,
                       deadline_section: bool = False, preserve_observation_dates: bool = False) -> str:
    original = text
    def supported(period: str) -> bool:
        period = period.casefold().strip()
        day_count = re.fullmatch(r"(\d+)\s*(?:天(?:内|试点)?|days?(?: pilot)?|giorni(?: pilota)?)", period)
        return period in deadlines or bool(day_count and day_count[1] in day_deadlines)

    labelled_spans = []

    def labelled(m: re.Match) -> str:
        if supported(m["period"]):
            labelled_spans.append(m[0])
            return m[0]
        return ""

    text = _LABELLED_BEFORE_DATE.sub(labelled, text)
    text = _LABELLED_DEADLINE.sub(labelled, text)

    def inline(m: re.Match) -> str:
        period = m["period"].casefold()
        intro = (m["intro"] or "").strip().casefold()
        if (preserve_observation_dates and intro in {"", "在", "for", "per"}
                and re.fullmatch(r"\d{4}-\d{2}-\d{2}", period)):
            return m[0]
        timing = (deadline_section or intro not in {"", "在"} or period.endswith(("内", "试点", "pilot", "pilota"))
                  or re.fullmatch(r"下(?:周|月|季度)|立即|immediately|subito", period))
        if not timing or supported(period):
            return m[0]
        if locale == "zh-CN":
            if period.endswith("试点") and intro == "实施":
                return "试点由工厂按实际安排"
            return "按实际安排"
        return {"en-US": "as scheduled by the factory", "it-IT": "secondo il programma dello stabilimento"}[locale]

    if labelled_spans:
        # Keep explicit source-backed deadline labels intact during the inline pass.
        for index, span in enumerate(labelled_spans):
            text = text.replace(span, chr(0xF000 + index), 1)
    text = _INLINE_DEADLINE.sub(inline, text)
    for index, span in enumerate(labelled_spans):
        text = text.replace(chr(0xF000 + index), span)
    if text != original and re.fullmatch(r"\s*[-•]?\s*[：:。.!；;，,]?\s*", text):
        return ""
    return text


def upload_sentence_needs_context(sentence: str) -> bool:
    # A date of observation is already a complete fact. Hold actual timing
    # instructions and amounts whose interpretation may depend on the advice line.
    return bool(_MONEY_CLAIM.search(sentence) or re.search(_DEADLINE_LABEL, sentence, re.I) or any(
        (match["intro"] or "").strip().casefold() not in {"", "在", "for", "per"}
        or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", match["period"])
        for match in _INLINE_DEADLINE.finditer(sentence)
    ))


def upload_line_needs_context(line: str) -> bool:
    """A dated advice line needs the rest of the line to classify its timing."""
    return bool(re.search(r"\d{4}-\d{2}-\d{2}", line) and (
        _ADVICE.search(line) or re.search(_DEADLINE_LABEL, line, re.I)
        or any(_ADVICE_START.match(sentence) for sentence in _SENTENCES.findall(line))
        or not line.rstrip().endswith(tuple("。！？!?.”」"))
    ))


def daily_average_claim_present(answer: str) -> bool:
    return bool(_DAILY_AVERAGE.search(answer))


class _DailyAverageAudit:
    def __init__(self, frame, field_meta, query, result):
        from smartbi.services.question_chart import is_rate_column
        from smartbi.services.upload_daily_ask import _INTENSIVE, _detail_rows, _numeric_values

        if result and result.filters_desc:
            if result.verification_scope is None:
                frame = frame.iloc[:0]
            else:
                frame, _ = result.verification_scope
        _, dates = _date_column(frame, field_meta, allow_missing=True)
        self.averages = {}
        self.metrics = _JudgmentAudit(frame, query)
        self.query = query
        if dates is None:
            return
        window = _calendar_window(_QUOTED.sub("", query))
        scope = _rows_in_window(dates, window) if window else pd.Series(True, index=frame.index)
        if scope is None:
            return
        for metric in self.metrics.labels:
            if _INTENSIVE.search(metric) or is_rate_column(metric):
                continue
            detail = scope & _detail_rows(frame, metric)
            values = _numeric_values(frame.loc[detail, metric]).dropna()
            measured_dates = dates.loc[values.index]
            days = measured_dates.nunique()
            rows = int(detail.sum())
            if days and rows != days:
                dated_values = values[measured_dates.notna()]
                self.averages[metric] = (values.sum() / rows, dated_values.sum() / days)

    def wrong(self, sentence: str, locale: str) -> bool:
        from smartbi.services.upload_daily_ask import _PRODUCTION_HEADERS, _PRODUCTION
        from smartbi.services.row_level_qa import _metric_base

        marker = _DAILY_AVERAGE.search(sentence)
        if marker is None or not self.averages:
            return False
        metrics = self.metrics.mentioned(sentence) or self.metrics.mentioned(self.query)
        if not metrics and _PRODUCTION.search(sentence):
            metrics = {name for name in self.averages if _metric_base(name).casefold() in _PRODUCTION_HEADERS}
        bases = [self.averages[name] for name in (metrics or self.averages.keys()) if name in self.averages]
        for match in _DAILY_VALUE.finditer(sentence, marker.end()):
            if _COUNT_AFTER_VALUE.match(sentence, match.end()):
                continue
            literal = match[0]
            italian = locale == "it-IT" and re.fullmatch(rf"[+-]?{_IT_DAILY_NUMBER}", literal)
            number = Decimal(literal.replace(".", "").replace(",", ".") if italian else literal.replace(",", ""))
            tolerance = Decimal(1).scaleb(number.as_tuple().exponent) / 2
            return any(abs(row_mean - number) <= tolerance < abs(day_mean - number) for row_mean, day_mean in bases)
        return False


def reconcile_free_answer(answer: str, frame: pd.DataFrame, locale: str, *,
                          query: str = "", result: ExecResult | None = None,
                          missing_chart: bool = False, full_source: bool = False,
                          include_notes: bool = True, field_meta=None) -> tuple[str, bool]:
    threshold_note, chart_note, staff = _TEXT[locale]
    verified_count = None
    factory = any(_FACTORY.search(str(name).replace("_", " ")) for name in frame)
    use_staff_term = factory and not any(_TRAFFIC.search(str(name)) for name in frame)
    deadline_values = list(_source_values(frame, _DEADLINE_FIELD))
    deadlines = {value for _, values in deadline_values for value in values.unique()}
    day_deadlines = {value.removesuffix(".0") for name, values in deadline_values
                     if re.search(r"天数|days|giorni", name, re.I) for value in values.unique()}
    judgment = _JudgmentAudit(frame, query) if _JUDGMENT.search(answer) else None
    screening = None
    daily_audit = _DailyAverageAudit(frame, field_meta, query, result) if full_source and daily_average_claim_present(answer) else None
    if full_source and not (result and result.filters_desc) and _DAY_COUNT.search(answer):
        screening = _ScreeningDayCount(frame, query, field_meta, judgment or _JudgmentAudit(frame, query))
    audit = _GroupClaimAudit(frame, result, query, full_source) if group_claim_present(answer) else None
    share_window = (_verified_query_window(frame, field_meta, query, result, full_source)
                    if _VAGUE_SHARE.search(answer) else None)
    parts = []
    needs_threshold_note = in_advice = deadline_section = advice_section = False
    retained_verdict = removed_deadline_item = False
    for line in answer.splitlines(keepends=True):
        if line.lstrip().startswith("#"):
            deadline_section = bool(re.search(_DEADLINE_LABEL, line, re.I))
            in_advice = deadline_section or bool(_ADVICE.search(line))
            advice_section = bool(_ADVICE_SECTION.search(line))
        elif _BOLD_HEADING.fullmatch(line) or (
                line.rstrip().endswith((":", "：")) and _ADVICE_SECTION.fullmatch(line.strip()[:-1].strip())):
            advice_section = bool(_ADVICE_SECTION.search(line))
            in_advice = advice_section
            deadline_section = False
        if in_advice:
            updated = _rewrite_deadlines(line, deadlines, day_deadlines, locale, deadline_section=deadline_section)
            removed_deadline_item |= deadline_section and bool(line.strip()) and not updated
            line = updated
        elif _ADVICE.search(line) or re.search(_DEADLINE_LABEL, line, re.I):
            # A recommendation later in the same line cannot turn an earlier
            # completed factual sentence into a deadline.
            line = "".join(
                _rewrite_deadlines(sentence, deadlines, day_deadlines, locale, preserve_observation_dates=not (
                    _ADVICE.search(sentence) or re.search(_DEADLINE_LABEL, sentence, re.I)
                ))
                for sentence in _SENTENCES.findall(line)
            )
        if use_staff_term:
            line = _TRAFFIC.sub(staff, line)
        if audit and not line.lstrip().startswith("|"):
            audit.table = None
        for sentence in _SENTENCES.findall(line):
            if daily_audit and daily_audit.wrong(sentence, locale):
                parts.append(_DAILY_CORRECTION[locale] + (" " if sentence.endswith(" ") else ""))
                continue
            sentence = _rewrite_vague_share(sentence, result, locale, share_window)
            # Verified values replace the claims in place, including in the final response.
            sentence, count_column = _correct_explicit_count_total(sentence, result, query)
            count_sentence = sentence
            if audit is not None:
                sentence = audit.rewrite(sentence)
            if screening is not None:
                sentence = screening.rewrite(sentence)
            if judgment is not None:
                sentence, missing = judgment.rewrite(sentence, advice_section)
                needs_threshold_note |= missing
                retained_verdict |= missing and _JUDGMENT.search(sentence) is not None
            if count_column and sentence == count_sentence:
                verified_count = count_column
            parts.append(sentence)
    cleaned = "".join(parts)
    if verified_count and result is not None:
        cleaned = _deduplicate_count_note(cleaned, result, verified_count, locale)
    if removed_deadline_item:
        cleaned = re.sub(rf"(?mi)^#{{1,6}}[ \t*]*(?:{_DEADLINE_LABEL})[ \t*]*\n(?:[ \t]*\n)*(?=^#{{1,6}}\s|\Z)",
                         "", cleaned)
    if not include_notes:
        return cleaned, cleaned != answer
    if retained_verdict:
        threshold_note = _UNCONFIRMED_VERDICT[locale]
    if needs_threshold_note and threshold_note not in cleaned:
        cleaned = f"{cleaned.rstrip()}\n\n{threshold_note}".lstrip()
    if missing_chart:
        cleaned = f"{cleaned.rstrip()}\n\n{chart_note}".lstrip()
    return cleaned, cleaned != answer
