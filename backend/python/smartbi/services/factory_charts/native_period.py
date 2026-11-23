"""Shanghai calendar windows for relative-time questions on native sources.

Week tokens and boundaries come from ``relative_period`` (shared with the
Blacklake path), the clock is the same Shanghai business day.  This module only
adds the day-level window the month-granular native sources lacked.
``resolve_period`` is deliberately left untouched: the Blacklake path calls it
with the raw question.
"""
from __future__ import annotations

import re
from datetime import date, timedelta
from typing import Any, Iterable, Mapping, Optional

import pandas as pd

from smartbi.services import external_production as snapshots
from .relative_period import LAST_WEEK, THIS_WEEK, week_bounds

WINDOW_KEY = "dayWindow"
_LAST_MONTH = ("上个月", "上月")
_THIS_MONTH = ("本月", "这个月")
_MONTHS = {*_LAST_MONTH, *_THIS_MONTH}
_DAY_WORDS = {"今天": 0, "昨天": 1, "昨日": 1, "前天": 2}
_CN_DIGITS = {"一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}
_RECENT = re.compile(r"(?:最近|近|过去)\s*(\d{1,3}|[一二两三四五六七八九十])\s*(天|周|个星期)")
_TOKEN = re.compile("|".join(
    re.escape(t) for t in sorted({*LAST_WEEK, *THIS_WEEK, *_MONTHS, *_DAY_WORDS}, key=len, reverse=True)
))
# Same stance as Blacklake's _UNSUPPORTED_DATE: a phrase we cannot compute exactly is
# refused, never rounded to a neighbouring token (上上周 must not become 上周).
_UNSUPPORTED = re.compile(
    r"上上(?:个)?(?:周|星期|礼拜|月)|下(?:个)?(?:周|星期|礼拜|月)"
    r"|(?:上|本|这)(?:个)?(?:周|星期|礼拜)(?:[一二三四五六日天]|末)"
    r"|周[一二三四五六日天末]|星期[一二三四五六日天]|礼拜[一二三四五六日天]"
)
MULTIPLE = "问题包含多个不明确期间，请明确一个期间"
# Current/period-end snapshots are not daily records, so a day window cannot count them.
SNAPSHOT_SOURCES = {"inventory", "finished-goods-inventory", "wip-inventory", "historical-inventory"}


def _unsupported_message(phrase: str) -> str:
    return f"暂不支持「{phrase}」这类说法，请改用上周、本周、昨天、近7天、上个月、本月，或明确年份、月份区间"


def window_of(scope: Mapping[str, Any] | None) -> Optional[tuple[date, date]]:
    value = (scope or {}).get(WINDOW_KEY)
    if not value:
        return None
    return date.fromisoformat(value[0]), date.fromisoformat(value[1])


def label(start: date, end: date) -> str:
    return f"{start.isoformat()} 至 {end.isoformat()}"


def _ours(question: str, source: str) -> tuple[list[str], list[tuple[str, str]]]:
    """Tokens this module owns.  Uploads keep month words on the legacy month resolver."""
    tokens = _TOKEN.findall(question)
    if source == "upload":
        tokens = [t for t in tokens if t not in _MONTHS]
    return tokens, _RECENT.findall(question)


def strip(question: str, source: str = "business") -> str:
    """Question without the tokens this module owns (for the legacy resolver)."""
    if source == "upload":
        return question
    return _RECENT.sub(" ", _TOKEN.sub(" ", question))


def has_token(question: str, source: str = "business") -> bool:
    tokens, recent = _ours(question, source)
    return bool(tokens or recent)


def resolve(question: str, scope: Mapping[str, Any], today: Optional[date] = None,
            source: str = "business") -> tuple[dict[str, Any], Optional[str]]:
    """Return ``scope`` plus the day window named in ``question``.

    No token: the scope is returned unchanged (a saved window carries over to
    bare follow-ups).  Several tokens, unsupported phrasings and day/week
    windows on uploaded reports fail closed with a message.
    """
    unsupported = _UNSUPPORTED.search(question)
    if unsupported:
        return dict(scope), _unsupported_message(unsupported.group(0))
    tokens, recent = _ours(question, source)
    if not tokens and not recent:
        return dict(scope), None
    if source == "upload":
        return dict(scope), "上传报表只能按年份或月份区间分析，暂不支持按周或日期窗口"
    if len(tokens) + len(recent) > 1:
        return dict(scope), MULTIPLE
    today = today or snapshots.business_today()
    if recent:
        raw, unit = recent[0]
        count = int(raw) if raw.isdigit() else _CN_DIGITS[raw]
        days = count * (1 if unit == "天" else 7)
        if not 1 <= days <= 366:
            return dict(scope), "近期范围需在 1 至 366 天之间"
        start, end = today - timedelta(days=days - 1), today
    else:
        token = tokens[0]
        if token in LAST_WEEK or token in THIS_WEEK:
            start, end = week_bounds(token, today)
        elif token in _DAY_WORDS:
            start = end = today - timedelta(days=_DAY_WORDS[token])
        elif token in _THIS_MONTH:
            start, end = today.replace(day=1), today
        else:
            last_day_prev = today.replace(day=1) - timedelta(days=1)
            start, end = last_day_prev.replace(day=1), last_day_prev
    result = dict(scope)
    result[WINDOW_KEY] = [start.isoformat(), end.isoformat()]
    if start.year == end.year:
        result.update(year=start.year, period_type="month_range", start_month=start.month, end_month=end.month)
    else:
        result.update(period_type="all", start_month=1, end_month=12)
    return result, None


def clear(scope: Mapping[str, Any]) -> dict[str, Any]:
    result = dict(scope)
    result.pop(WINDOW_KEY, None)
    return result


def finish(question: str, window_scope: Mapping[str, Any], natural_scope: Mapping[str, Any],
           source: str = "business") -> tuple[dict[str, Any], Optional[str]]:
    """Reconcile the legacy resolver's output with the window just resolved."""
    if natural_scope == window_scope:
        return dict(natural_scope), None
    if has_token(question, source):
        return dict(natural_scope), MULTIPLE
    # A new year/month phrase replaces a window saved by an earlier turn.
    return clear(natural_scope), None


def _source_head(dataset: Any) -> str:
    return str(getattr(dataset, "source", "")).split(" · ", 1)[0]


def apply_to_datasets(datasets: Iterable[Any], start: date, end: date) -> tuple[list[Any], list[str], int]:
    """Keep only datasets with real per-day rows, cut to the window.

    Returns (kept, titles of excluded datasets, number of in-window rows).  A
    dataset without a 日期 column, or a snapshot, is excluded rather than mixed
    into an answer that claims a period.
    """
    import dataclasses

    kept, excluded, records = [], [], 0
    for dataset in datasets:
        frame = dataset.frame
        if "日期" not in frame.columns or _source_head(dataset) in SNAPSHOT_SOURCES:
            excluded.append(str(dataset.source))
            continue
        days = pd.to_datetime(frame["日期"], errors="coerce").dt.date
        cut = frame.loc[days.notna() & (days >= start) & (days <= end)].copy()
        records += len(cut)
        kept.append(dataclasses.replace(dataset, frame=cut))
    return kept, excluded, records


# Source code -> (zh, en, it) business name, and the question words that make the
# exclusion relevant.  Internal codes are never shown; an exclusion the question
# does not touch is not mentioned at all.
_SOURCE_NAMES = {
    "inventory": ("物料库存", "material stock", "giacenza materiali"),
    "finished-goods-inventory": ("成品库存", "finished goods stock", "giacenza prodotti finiti"),
    "wip-inventory": ("半成品库存", "work-in-progress stock", "giacenza semilavorati"),
    "historical-inventory": ("历史库存", "historical stock", "giacenza storica"),
    "wip-flow": ("在制品流转", "work-in-progress flow", "flusso semilavorati"),
}
_SOURCE_TOPICS = {
    "inventory": r"库存|原料|物料|stock|inventor|giacenz|material",
    "finished-goods-inventory": r"成品库存|库存|stock|inventor|giacenz|finished|finit",
    "wip-inventory": r"半成品|在制|库存|wip|work-in-progress|semilavorat|stock|giacenz",
    "historical-inventory": r"库存|历史|stock|inventor|giacenz|histor|storic",
    "wip-flow": r"半成品|在制|流转|wip|work-in-progress|semilavorat|flow|flusso",
}


def excluded_notice(excluded: list[str], question: str, locale: str) -> str:
    """Notice for excluded datasets the question actually concerns ('' when none)."""
    heads = [h for h in dict.fromkeys(name.split(" · ", 1)[0] for name in excluded)
             if h in _SOURCE_NAMES and re.search(_SOURCE_TOPICS[h], question, re.I)]
    if not heads:
        return ""
    index = {"en-US": 1, "it-IT": 2}.get(locale, 0)
    names = ("、" if index == 0 else ", ").join(_SOURCE_NAMES[h][index] for h in heads)
    if locale == "en-US":
        return f"Not counted because they have no daily records: {names}."
    if locale == "it-IT":
        return f"Non conteggiati perché privi di registrazioni giornaliere: {names}."
    return f"该数据没有按日记录，未计入：{names}。"


def opening(start: date, end: date, locale: str) -> str:
    if locale == "en-US":
        return f"Period: {start.isoformat()} to {end.isoformat()} (Shanghai time)."
    if locale == "it-IT":
        return f"Periodo: dal {start.isoformat()} al {end.isoformat()} (ora di Shanghai)."
    return f"统计期间：{label(start, end)}（上海时区）。"


def empty_answer(start: date, end: date, locale: str) -> str:
    if locale == "en-US":
        return f"{opening(start, end, locale)} There are no records for this period."
    if locale == "it-IT":
        return f"{opening(start, end, locale)} Nessuna registrazione per questo periodo."
    return f"{opening(start, end, locale)}该期间没有记录。"
