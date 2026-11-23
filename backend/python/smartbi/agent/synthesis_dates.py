"""Parse explicit calendar dates and validate current-report cutoff claims."""
from dataclasses import dataclass
from datetime import date
import re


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
