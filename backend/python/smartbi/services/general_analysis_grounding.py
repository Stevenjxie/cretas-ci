"""Verify free-form general-analysis answers against the selected source."""
from __future__ import annotations

import math
import re
from decimal import Decimal
from fractions import Fraction

import pandas as pd

from smartbi.services.row_level_qa import ExecResult, _to_num, append_program_correction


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
_INLINE_DEADLINE = re.compile(
    rf"(?P<intro>实施\s*|为期\s*|在\s*|within\s+|for\s+|entro\s+|per\s+|截止\s*|截至\s*|by\s+)?"
    rf"(?P<bold>\*\*)?{_PERIOD}(?(bold)\*\*)", re.I,
)
_ADVICE = re.compile(r"建议|实施时长|试点|\b(?:recommend\w*|action plan|pilot|raccomand\w*|pilota)\b", re.I)
_ADVICE_SECTION = re.compile(r"建议|行动|改进|\b(?:advice|actions?|improvements?|recommendations?|raccomandazioni|azioni|miglioramenti)\b", re.I)
_BOLD_HEADING = re.compile(r"\s*\*\*([^*\n]+)\*\*\s*[:：]?\s*")
_ADVICE_START = re.compile(r"^[\s*#>\-•\d.、]*?(?:建议|请|应|consider\b|si consiglia\b)", re.I)
_SENTENCES = re.compile(r"[^\n。！？!?；;]+?(?:[。！？!?；;]|\.(?=\s|$)|(?=\n|$))|[\n。！？!?；;]")
_CLAUSES = re.compile(r"[，；;]|,(?!\d)|(?<!\d),")
_NUMBER = r"\d+(?:,\d{3})*(?:\.\d+)?"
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
_AGGREGATE = re.compile(r"(?:合计|总计|共计|一共|总共|小计|共|累计|\b(?:total(?:led|ed)?|subtotal|in tutto|totale)\b)", re.I)
_EXPLICIT_COUNT_TOTAL = re.compile(r"^\s*\**\s*(?:共有|共计|一共|总计|\btotal\s*[:=]|\bin tutto\b)\s*\**", re.I)
_ROLLUP = re.compile(rf"(?P<n>{_NUMBER})\s*\**\s*(?P<unit>kg|公斤|吨|分钟|小时|元|欧元|"
                     r"(?:minutes?|hours?|euros?|tonnes?|chilogrammi|minuti|ore)\b)", re.I)
_TEXT = {
    "zh-CN": ("源表没有该指标的阈值，以上只描述范围与极值。",
              "分组数量、占比或合计已按源表核对更正。",
              "源表缺少可绘制所问指标的数据，本次未出图。", "作业人数"),
    "en-US": ("The source has no threshold for this metric. The answer describes only its range and extremes.",
              "Group counts, shares, or totals were corrected using the source.",
              "The requested metric cannot be charted from the available source columns.", "staff count"),
    "it-IT": ("La fonte non indica soglie per questa metrica. La risposta descrive solo l'intervallo e gli estremi.",
              "I conteggi, le quote o i totali sono stati corretti in base alla fonte.",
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


def _correct_explicit_count_total(sentence: str, result: ExecResult | None, query: str) -> str:
    if result is None or not _EXPLICIT_COUNT_TOTAL.match(sentence):
        return sentence
    counts = [column for column, func in result.metric_functions.items() if func == "count"]
    if len(counts) != 1:
        return sentence
    column = counts[0]
    total = result.totals.get(column)
    if total is None and result.mode == "aggregate" and result.rows:
        total = result.rows[0][result.columns.index(column)]
    claim = _COUNT.search(sentence)
    if (total is None or claim is None or not _COUNTING_UNIT.fullmatch(claim["unit"])
            or not _unit_matches(claim["unit"], f"{column} {query}") or _matches(total, claim)):
        return sentence
    start, end = claim.span("n")
    return f"{sentence[:start]}{int(total)}{sentence[end:]}"


def _rewrite_deadlines(text: str, deadlines: set[str], day_deadlines: set[str], locale: str, *,
                       deadline_section: bool = False) -> str:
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

    text = _LABELLED_DEADLINE.sub(labelled, text)

    def inline(m: re.Match) -> str:
        period = m["period"].casefold()
        intro = (m["intro"] or "").strip().casefold()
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


def reconcile_free_answer(answer: str, frame: pd.DataFrame, locale: str, *,
                          query: str = "", result: ExecResult | None = None,
                          missing_chart: bool = False, full_source: bool = False) -> tuple[str, bool]:
    threshold_note, group_note, chart_note, staff = _TEXT[locale]
    factory = any(_FACTORY.search(str(name).replace("_", " ")) for name in frame)
    use_staff_term = factory and not any(_TRAFFIC.search(str(name)) for name in frame)
    deadline_values = list(_source_values(frame, _DEADLINE_FIELD))
    deadlines = {value for _, values in deadline_values for value in values.unique()}
    day_deadlines = {value.removesuffix(".0") for name, values in deadline_values
                     if re.search(r"天数|days|giorni", name, re.I) for value in values.unique()}
    judgment = _JudgmentAudit(frame, query) if _JUDGMENT.search(answer) else None
    audit = _GroupClaimAudit(frame, result, query, full_source) if group_claim_present(answer) else None
    parts = []
    needs_threshold_note = corrected_group = corrected_total = in_advice = deadline_section = advice_section = False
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
        if in_advice or _ADVICE.search(line) or re.search(_DEADLINE_LABEL, line, re.I):
            updated = _rewrite_deadlines(line, deadlines, day_deadlines, locale, deadline_section=deadline_section)
            removed_deadline_item |= deadline_section and bool(line.strip()) and not updated
            line = updated
        if use_staff_term:
            line = _TRAFFIC.sub(staff, line)
        if audit and not line.lstrip().startswith("|"):
            audit.table = None
        for sentence in _SENTENCES.findall(line):
            corrected = _correct_explicit_count_total(sentence, result, query)
            corrected_total |= corrected != sentence
            sentence = corrected
            if audit is not None:
                checked = audit.rewrite(sentence)
                corrected_group |= checked != sentence
                sentence = checked
            if judgment is not None:
                sentence, missing = judgment.rewrite(sentence, advice_section)
                needs_threshold_note |= missing
                retained_verdict |= missing and _JUDGMENT.search(sentence) is not None
            parts.append(sentence)
    cleaned = "".join(parts)
    if removed_deadline_item:
        cleaned = re.sub(rf"(?mi)^#{{1,6}}[ \t*]*(?:{_DEADLINE_LABEL})[ \t*]*\n(?:[ \t]*\n)*(?=^#{{1,6}}\s|\Z)",
                         "", cleaned)
    if retained_verdict:
        threshold_note = _UNCONFIRMED_VERDICT[locale]
    if needs_threshold_note and threshold_note not in cleaned:
        cleaned = f"{cleaned.rstrip()}\n\n{threshold_note}".lstrip()
    if corrected_group:
        cleaned = append_program_correction(cleaned, group_note, locale)
    elif corrected_total:
        notice = {"zh-CN": "合计已按源表重新计算。", "en-US": "The total was recalculated from the source.",
                  "it-IT": "Il totale è stato ricalcolato usando i dati della fonte."}[locale]
        cleaned = append_program_correction(cleaned, notice, locale)
    if missing_chart:
        cleaned = f"{cleaned.rstrip()}\n\n{chart_note}".lstrip()
    return cleaned, cleaned != answer
