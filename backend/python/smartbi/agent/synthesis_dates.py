"""Parse explicit calendar dates and validate current-report cutoff claims."""
from dataclasses import dataclass
from datetime import date, timedelta
import re
from types import SimpleNamespace


_FULL_MONTHS = {
    name: month
    for names in (
        "january february march april may june july august september october november december",
        "gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre",
    )
    for month, name in enumerate(names.split(), start=1)
}
_MONTH_ABBREVIATIONS = {name[:3]: month for name, month in _FULL_MONTHS.items() if len(name) > 3}
_MONTH_ABBREVIATIONS["sept"] = 9
_MONTHS = _FULL_MONTHS | _MONTH_ABBREVIATIONS
_TOKEN = re.compile(r"[0-9]+|[A-Za-z]+|[^\s]")
_MAX_DATE_TOKENS = 7  # e.g. 29th of Feb., 2024
_ORDINAL = {"st", "nd", "rd", "th", "°"}
_DAY_UNIT = {"日", "号"}
_ISO_DAY = re.compile(r"(?<![\w-])\d{4}-\d{2}-\d{2}(?![\d-])", re.ASCII)
_ISO_MONTH = re.compile(r"(?<![\d-])(20\d{2})-(\d{2})(?![\d-])")
_NAMED_MONTH = re.compile(rf"\b({'|'.join(_MONTHS)})\.?\s+(20\d{{2}})\b", re.I)
_YEAR_NAMED_MONTH = re.compile(rf"\b(20\d{{2}})\s+({'|'.join(_MONTHS)})\b", re.I)
_RELATIVE_ALIASES = {
    "last week": "上周", "this week": "本周", "last month": "上个月",
    "this month": "本月", "yesterday": "昨天", "today": "今天",
    "previous week": "上周", "previous month": "上个月", "previous day": "昨天", "last day": "昨天", "this day": "今天",
    "last year": "去年", "previous year": "去年", "this year": "今年",
    "settimana scorsa": "上周", "questa settimana": "本周", "mese scorso": "上个月",
    "questo mese": "本月", "ieri": "昨天", "oggi": "今天",
    "scorsa settimana": "上周", "scorso mese": "上个月", "anno scorso": "去年",
    "scorso anno": "去年", "quest'anno": "今年",
}
_LOCAL_PERIOD = re.compile(rf"\b({'|'.join(_RELATIVE_ALIASES)})\b", re.I)
_UNRESOLVED_PERIOD = re.compile(
    r"[上下本这近]半年|半年|这[两二三四五六七八九十\d]+个?月|本年|年初|年末|季度|"
    r"[一二三四五六七八九十]+月|\d{4}/\d{1,2}|月\s*\d{1,2}\s*[日号]|"
    r"\b(?:last|previous|past|next|this)\s+(?:\d|day|week|month|year|quarter)|"
    r"\b(?:ultim[ioea]|scors[oa]|mese|giorni|trimestre)\b|\bQ[1-4]\b|"
    r"\b\d{1,2}/\d{1,2}/\d{4}\b|(?<!\d)20\d{2}(?![\d年月])|"
    rf"\b(?:{'|'.join(_MONTHS)})\b", re.I
)
_CHINESE_MONTH = re.compile(r"(?<!\d)(1[0-2]|[1-9])\s*月")
_RANGE_JOIN = r"\s*(?:至|到|[-–—~～]|\b(?:to|through|al)\b)\s*"
_ISO_DAY_RANGE = re.compile(rf"{_ISO_DAY.pattern}{_RANGE_JOIN}{_ISO_DAY.pattern}", re.I | re.ASCII)
_MONTH_PART = r"(?:1[0-2]|[1-9])\s*月"
_FACTORY_YEAR_MONTH = re.compile(
    rf"(?<!\d)(?:20\d{{2}}(?:年度|年)(?:\s*{_MONTH_PART})?|{_MONTH_PART})"
    rf"(?:{_RANGE_JOIN}(?:20\d{{2}}年\s*)?{_MONTH_PART})?", re.I,
)


def unconsumed_factory_period(question: str) -> str | None:
    from smartbi.services.factory_charts import blacklake_ask, native_period

    consumed = native_period.relative_spans(question)
    for pattern in (blacklake_ask.CHINESE_EXACT_DAY_RANGE, _ISO_DAY_RANGE, _ISO_DAY,
                    _FACTORY_YEAR_MONTH, _ISO_MONTH, _NAMED_MONTH, _YEAR_NAMED_MONTH, _LOCAL_PERIOD):
        consumed.extend(match.span() for match in pattern.finditer(question))
    # The window parser still validates multiple expressions and invalid dates.
    return native_period.unconsumed_period(question, consumed, bounded=bool(consumed))


# 成本 is an existing out-of-scope dimension; its 本 is not a period marker.
_PERIOD_RESIDUE = re.compile(r"\d|[年月日周季上下这]|(?<!成)本|星期|礼拜|最近|过去")

# Cutoff claims are clause openings followed immediately by an explicit date.
# zh: 报告/分析期间截至（截止/结束于）, 实际数据统计截至, 统计截至.
# en: reporting/report/analysis period ends (on), report/data cutoff, data as of/through.
# it: periodo di analisi/del report/di riferimento termina (il), dati aggiornati al.
# Modifiers such as "prior", "comparison" and "recommend" fall outside this list.
_CUTOFF = re.compile(
    r"(?:^|[。！？；;!?\n]|\.\s+)\s*(?:[-*]\s+)?(?:"
    r"(?:本次|当前)?(?:报告|分析)(?:期间|期)?\s*(?:截至|截止(?:日)?(?:为|是)?|结束(?:于|日为)?)"
    r"|(?:(?:实际)?数据(?:统计)?|统计)\s*(?:截至|截止(?:日)?(?:为|是)?)"
    r"|(?:the\s+)?(?:current\s+)?(?:reporting|report|analysis)\s+period\s+(?:ends?|ended)(?:\s+on)?"
    r"|(?:the\s+)?(?:report(?:ing)?|analysis|data)\s+cutoff(?:\s+(?:is|was))?"
    r"|(?:the\s+)?(?:actual\s+)?data\s+(?:are\s+)?(?:as\s+of|through)"
    r"|(?:il\s+)?periodo\s+(?:di\s+analisi|del\s+report|di\s+riferimento)\s+termina(?:\s+il)?"
    r"|(?:i\s+)?dati\s+aggiornati\s+al"
    r")\s*[:：]?\s*\Z",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class _DateMention:
    year: int | None
    month: int
    day: int
    token_count: int

    def resolve(self, window: tuple[date, date]) -> date | None:
        start, end = window
        years = (self.year,) if self.year is not None else range(end.year, start.year - 1, -1)
        resolved = None
        for year in years:
            try:
                candidate = date(year, self.month, self.day)
            except ValueError:
                continue
            if start <= candidate <= end:
                return candidate
            # A comparison or suggested deadline may lie outside the report.
            # With no explicit year it still has to exist in a window year.
            if resolved is None:
                resolved = candidate
        return resolved


def _is_day_or_month(token: str) -> bool:
    return token.isdecimal() and len(token) <= 2


def _is_year(token: str) -> bool:
    return token.isdecimal() and len(token) == 4


def _numeric_date(tokens: tuple[str, ...], locale: str) -> _DateMention | None:
    match tokens:
        case year, "-", month, "-", day, *_ if _is_year(year) and all(map(_is_day_or_month, (month, day))):
            return _DateMention(int(year), int(month), int(day), 5)
        case day, "/", month, "/", year, *_ if (
            locale == "it-IT" and _is_year(year) and all(map(_is_day_or_month, (month, day)))
        ):
            return _DateMention(int(year), int(month), int(day), 5)
        case year, "年", month, "月", day, unit, *_ if (
            unit in _DAY_UNIT and _is_year(year) and all(map(_is_day_or_month, (month, day)))
        ):
            return _DateMention(int(year), int(month), int(day), 6)
        case month, "月", day, unit, *_ if unit in _DAY_UNIT and all(map(_is_day_or_month, (month, day))):
            return _DateMention(None, int(month), int(day), 4)
    return None


def _named_date(tokens: tuple[str, ...]) -> _DateMention | None:
    if tokens[0] in _MONTHS:
        month = tokens[0]
        index = 2 if month in _MONTH_ABBREVIATIONS and tokens[1] == "." else 1
        day = tokens[index]
        if not _is_day_or_month(day):
            return None
        index += 1
        # "Mar. 40 CNY": abbreviation + period + a number above 31, with no ordinal and no
        # year after it, is an amount. Every other spelling keeps its calendar behaviour.
        if (month in _MONTH_ABBREVIATIONS and tokens[index - 2] == "." and int(day) > 31
                and tokens[index] not in _ORDINAL
                and not _is_year(tokens[index + (tokens[index] == ",")])):
            return None
        if tokens[index] in _ORDINAL:
            index += 1
    elif _is_day_or_month(tokens[0]):
        day = tokens[0]
        index = 2 if tokens[1] in _ORDINAL else 1
        if tokens[index] in {"of", "di"}:
            index += 1
        month = tokens[index]
        if month not in _MONTHS:
            return None
        index += 1
        if month in _MONTH_ABBREVIATIONS and tokens[index] == ".":
            index += 1
    else:
        return None

    year_index = index + (tokens[index] == ",")
    if _is_year(tokens[year_index]):
        return _DateMention(int(tokens[year_index]), _MONTHS[month], int(day), year_index + 1)
    return _DateMention(None, _MONTHS[month], int(day), index)


def narrative_date_error(text: str, window: tuple[date, date], locale: str) -> str | None:
    """Return a calendar or cutoff violation after parsing date tokens."""
    matches = list(_TOKEN.finditer(text))
    tokens = tuple(token[0].lower() for token in matches) + ("",) * _MAX_DATE_TOKENS
    index = 0
    while index < len(matches):
        start = matches[index].start()
        if index and matches[index - 1].end() == start:
            previous = tokens[index - 1]
            if previous.isascii() and (previous.isalnum() or previous in {"_", "-", "/"}):
                index += 1
                continue
        following = tokens[index:index + _MAX_DATE_TOKENS]
        mention = _numeric_date(following, locale) or _named_date(following)
        if mention is None:
            index += 1
            continue
        resolved = mention.resolve(window)
        if resolved is None:
            return "calendar"
        if resolved != window[1] and _CUTOFF.search(text[:start]):
            return "cutoff"
        index += mention.token_count
    return None


def _normalize_factory_periods(text: str) -> str:
    def normalize_month(match):
        month = date(int(match[1]), int(match[2]), 1)
        return f"{month.year}年{month.month}月"

    text = _ISO_MONTH.sub(normalize_month, text)
    text = _NAMED_MONTH.sub(lambda match: f"{match[2]}年{_MONTHS[match[1].lower()]}月", text)
    text = _YEAR_NAMED_MONTH.sub(lambda match: f"{match[1]}年{_MONTHS[match[2].lower()]}月", text)
    return _LOCAL_PERIOD.sub(lambda match: _RELATIVE_ALIASES[match[0].lower()], text).replace("这个月", "本月")


def _factory_period_remainder(question: str) -> tuple[str, int]:
    from smartbi.services.factory_charts import blacklake_ask, native_period

    text, chinese_ranges = blacklake_ask.CHINESE_EXACT_DAY_RANGE.subn(" ", question)
    text, iso_ranges = _ISO_DAY_RANGE.subn(" ", text)
    text, days = _ISO_DAY.subn(" ", text)
    text = _normalize_factory_periods(text)
    relative, recent = native_period._ours(text, "business")
    text, months = _FACTORY_YEAR_MONTH.subn(" ", native_period.strip(text))
    return text, chinese_ranges + iso_ranges + days + len(relative) + len(recent) + months


def _factory_period_count(question: str) -> int:
    remainder, periods = _factory_period_remainder(question)
    if periods > 1 or _PERIOD_RESIDUE.search(remainder) or _UNRESOLVED_PERIOD.search(remainder):
        raise ValueError("Unsupported or multiple factory periods")
    return periods


def strip_factory_periods(question: str) -> str:
    """Remove recognized factory period expressions while preserving other text."""
    # A date-like substring inside an alphanumeric identifier is not a period
    # token for the whitelist, even if it can supply a valid report window.
    if re.search(r"[a-zà-öø-ÿ_]\d|\d[a-zà-öø-ÿ_]", question, re.I):
        return question
    try:
        return _factory_period_remainder(question)[0]
    except ValueError:
        # Explicit date fields can take precedence over invalid text. Keep that text.
        return question


def factory_window(question: str, today: date, *, locale="zh-CN") -> tuple[date | None, date | None]:
    """Adapt date spelling to the factory ask resolver's Shanghai calendar."""
    from functools import partial
    from smartbi.services.factory_charts import blacklake_ask, configured_blacklake_ask, conversation, native_period, sources

    period_count = _factory_period_count(question)
    tr = partial(blacklake_ask.localized_text, locale)
    day_ranges = list(blacklake_ask.CHINESE_EXACT_DAY_RANGE.finditer(question))
    exact_days = _ISO_DAY.findall(question)
    text = blacklake_ask.CHINESE_EXACT_DAY_RANGE.sub(" ", question)
    text = _ISO_DAY.sub(" ", text)
    if blacklake_ask.has_day_range(text) or re.search(
        rf"\b(?:from|dal|da)\b.*\b(?:to|al|a)\b.*\b(?:{'|'.join(_MONTHS)})\b", text, re.I,
    ):
        raise ValueError(native_period._unsupported_message(
            tr("当前期间", "this date range", "questo intervallo"),
        ))

    text = _normalize_factory_periods(text)
    months = [int(match[1]) for match in _CHINESE_MONTH.finditer(text)]
    if len(months) > 1 and months != sorted(months):
        raise ValueError(native_period.MULTIPLE)
    if _UNRESOLVED_PERIOD.search(text):
        raise ValueError(native_period._unsupported_message("当前期间"))
    base = {"year": today.year, "period_type": "all", "start_month": 1, "end_month": 12}
    if day_ranges:
        # Both sources use the same validation for an explicit Chinese date range.
        _, _, start, end = configured_blacklake_ask._period(
            SimpleNamespace(period_type=None, year=None, start_month=None, end_month=None),
            base, None, question, tr, today=today,
        )
        return start, end
    day_scope, error = native_period.resolve(text, base, today=today)
    if error:
        raise ValueError(error)
    scope, error = conversation.resolve_period(native_period.strip(text), day_scope, today=today)
    if error:
        raise ValueError(error)
    scope, error = native_period.finish(text, day_scope, scope)
    if error or len(exact_days) > 2 or (exact_days and scope != base):
        raise ValueError(error or native_period.MULTIPLE)
    if exact_days:
        start, end = map(date.fromisoformat, (exact_days[0], exact_days[-1]))
        if start > end:
            raise ValueError("开始日期不能晚于结束日期")
        return start, end
    day_window = native_period.window_of(scope)
    if day_window:
        return day_window
    if scope["period_type"] != "all":
        start, end = sources.dates(SimpleNamespace(**scope))
        return start, end
    if period_count:
        raise ValueError("Factory period did not resolve to a window")
    return None, None
