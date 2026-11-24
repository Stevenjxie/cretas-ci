"""Shanghai calendar windows for relative-time questions on native sources.

Week tokens and boundaries come from ``relative_period`` (shared with the
Blacklake path), the clock is the same Shanghai business day.  This module only
adds the day-level window the month-granular native sources lacked.
``resolve_period`` is deliberately left untouched: the Blacklake path calls it
with the raw question.
"""
from __future__ import annotations

import re
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from numbers import Number
from typing import Any, Iterable, Mapping, Optional

import pandas as pd

from common.smartbi_analysis_cache import fingerprint
from smartbi.services import external_production as snapshots
from .relative_period import (
    FOREIGN_PERIOD, FOREIGN_PERIOD_WORDS, FOREIGN_RECENT, LAST_WEEK, THIS_WEEK, rolling_day_bounds, week_bounds,
)

WINDOW_KEY = "dayWindow"
STOCK_KEY = "includeCurrentStock"
WINDOW_CACHE_VERSION = 2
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
CURRENT_STOCK_SOURCES = {"inventory", "finished-goods-inventory", "wip-inventory"}
CORE_STOCK_SOURCES = CURRENT_STOCK_SOURCES - {"wip-inventory"}
SNAPSHOT_SOURCES = CURRENT_STOCK_SOURCES | {"historical-inventory"}
STOCK_EVIDENCE_SOURCES = SNAPSHOT_SOURCES | {
    "purchase", "purchase-batch-lineage", "finished-goods-shipment", "wip-flow", "wip-plan-flow",
    "wip-ledger", "commerce-joint",
}
QUANTITY_CHART_PREFIXES = {
    "inventory": ("inventory.stock.materials@",),
    "finished-goods-inventory": ("finished-goods-inventory.finished_goods.inventory.current@",),
    "wip-inventory": (),
    "production": ("production.production.products@", "production.production.output@"),
}

_STOCK_TOPIC = re.compile(
    r"(?P<zh>库存|在库)|\b(?:(?P<en>stocks?|inventory)|(?P<it>inventario|giacenz[ae]|scorte)|(?P<warehouse>magazzino))\b", re.I
)
_STOCK_ELLIPSIS = re.compile(r"(?:今天|现在|目前|当前|昨天|上周|本月)?\s*还有多少")
_ZH_STOCK = r"(?:半成品|成品|物料|原料|在制品)?(?:库存|在库)"
_ZH_BALANCE = re.compile(
    rf"(?:请问\s*)?(?:今天|现在|目前|当前)?\s*(?:{_ZH_STOCK}(?:还有多少|有多少|多少|余量|余额)?"
    rf"|(?:还有多少|有多少){_ZH_STOCK}|还有多少|产量和{_ZH_STOCK}|{_ZH_STOCK}和产量)"
)
_EN_STOCK = r"(?:stock|inventory)"
_EN_TIME = r"(?:(?:today(?:'s)?|now|currently) )?"
_EN_BALANCE = re.compile(
    rf"(?:{_EN_TIME}(?:(?:available|current) {_EN_STOCK}|{_EN_STOCK} (?:available|on hand|in stock)"
    rf"|how much {_EN_STOCK}(?: do we have| is there| is available| (?:do we have |is )?(?:on hand|in stock))"
    rf"|(?:how much (?:is )?)?in stock|production and {_EN_STOCK}|{_EN_STOCK} and production)"
    rf"(?: today| now| currently)?|how much (?:available|current) {_EN_STOCK}(?: today| now)?)"
)
_IT_STOCK = r"(?:giacenz[ae]|scorte|inventario)"
_IT_BALANCE = re.compile(
    rf"(?:oggi )?(?:(?:quant[aeoi] )?{_IT_STOCK} (?:attual[ei]|(?:sono )?disponibil[ei]|ci sono|in magazzino)"
    rf"|produzione e {_IT_STOCK}|{_IT_STOCK} e produzione)(?: (?:di )?oggi| ora| adesso)?"
)
_IT_WAREHOUSE_BALANCE = re.compile(
    r"(?:oggi )?(?:quant[oa] (?:è (?:il )?magazzino|c'è (?:a|in) magazzino)"
    r"|(?:cos(?:a|e)|quant[oa]) abbiamo (?:a|in) magazzino)(?: (?:di )?oggi| ora| adesso)?"
)
_OTHER_STOCK_METRIC = re.compile(
    r"账龄|库龄|效期|周转|金额|估值|流水|流转|\b(?:aging|ageing|expiry|turnover|valuation|movements?|value)\b"
    r"|scadenz|rotazion|valore|moviment|anzianit[àa]", re.I)
_STOCK_FLOW = re.compile(
    r"入库|出库|收货|发货|领料|退料|盘点|\b(?:inbound|outbound|incoming|outgoing|receipts?|receiving|shipments?|shipping|"
    r"goods issue|returns?|stocktak(?:e|ing)|stock count|received|dispatched|shipped|unloaded)\b"
    r"|\b(?:entrate|uscite|ricezion\w*|spedizion\w*|preliev\w*|res[oi]|inventariazion\w*|spedit[oaie]|scaricat[oaie]|ricevut[oaie])\b", re.I)
_WAREHOUSE_LOCATION = re.compile(
    r"\b(?:dove|ubicazion\w*|indirizz\w*|organizzat\w*|orari|accesso|lavor\w*)\b", re.I
)
_STOCK_CHANGE = re.compile(
    r"变化|变动|波动|增减|增幅|减少|增加|差额|对比|比较|环比|同比|(?:比|较)(?:昨天|昨日|前天|上周|上月|上个月)"
    r"|\b(?:chang\w*|increas\w*|decreas\w*|compar\w*|against|versus|vs\.?|differences?)\b"
    r"|\b(?:variazion\w*|cambiament\w*|aument\w*|diminu\w*|rispetto|confront\w*|differenz[ae])\b", re.I)
_STOCK_IN_TRANSIT = re.compile(r"在途|\bin[ -]transit\b|\bon the way\b|\bin (?:transito|viaggio)\b", re.I)
_HISTORY_STOCK = re.compile(
    r"历史|关账|期末|按日|每日|每天|今年|去年|前年|\d{4}\s*年"
    r"|\b(?:historical|history|daily|per day|last year)\b|storic|giornalier", re.I)
_CURRENT_WORD = re.compile(r"现在|目前|当前|\b(?:now|currently|current|adesso|ora|attual[ei]|attualmente)\b", re.I)
_PRODUCTION_TOPIC = re.compile(r"产量|\b(?:production|output|produzione)\b", re.I)


def _stock_sentence(question: str) -> str:
    return " ".join(question.lower().replace("’", "'").strip().rstrip("？！?!.。").split())


def _stock_topic_match(question: str) -> re.Match[str] | None:
    for match in _STOCK_TOPIC.finditer(question):
        # Keep the existing source and period routing when magazzino is the
        # place of a movement or the warehouse building itself.
        if match.lastgroup != "warehouse" or not (_STOCK_FLOW.search(question) or _WAREHOUSE_LOCATION.search(question)):
            return match
    return None


def stock_topic(question: str) -> bool:
    return bool(_stock_topic_match(question) or _STOCK_ELLIPSIS.fullmatch(_stock_sentence(question)))


def stock_question(question: str) -> bool:
    # Full sentences are allowed. A matching noun or phrase cannot authorize
    # the snapshot if anything else in the sentence changes its meaning.
    sentence = _stock_sentence(question)
    return bool(any(pattern.fullmatch(sentence)
                    for pattern in (_ZH_BALANCE, _EN_BALANCE, _IT_BALANCE, _IT_WAREHOUSE_BALANCE))
                and not (_OTHER_STOCK_METRIC.search(sentence) or _STOCK_FLOW.search(sentence)
                         or _STOCK_CHANGE.search(sentence) or _STOCK_IN_TRANSIT.search(sentence)))


def stock_change_question(question: str) -> bool:
    return bool(_stock_topic_match(question) and _STOCK_CHANGE.search(question) and not _STOCK_FLOW.search(question))


def stock_in_transit_question(question: str) -> bool:
    return bool(_stock_topic_match(question) and _STOCK_IN_TRANSIT.search(question) and not _STOCK_FLOW.search(question))


def historical_stock_question(question: str) -> bool:
    if not stock_topic(question) or _STOCK_FLOW.search(question) or _OTHER_STOCK_METRIC.search(question):
        return False
    tokens, recent = _ours(question, "business")
    return bool(_HISTORY_STOCK.search(question) or recent or any(token != "今天" for token in tokens))


def has_stock_evidence(selected: Iterable[Mapping[str, Any]], facts: Iterable[Mapping[str, Any]]) -> bool:
    from itertools import chain

    return any(str(item.get("source") or "").split(" · ", 1)[0] in STOCK_EVIDENCE_SOURCES
               for item in chain(selected, facts))


def stock_rephrase(question: str, locale: str) -> tuple[str, str]:
    topic = _stock_topic_match(question)
    language = {"zh": "zh-CN", "en": "en-US", "it": "it-IT", "warehouse": "it-IT"}.get(
        topic.lastgroup if topic else None, locale)
    if language == "it-IT":
        prompt = "Quanto c'è in magazzino?"
        return f"Puoi riformulare la domanda sulle giacenze? Per esempio, «{prompt}»", prompt
    if language == "en-US":
        prompt = "How much stock is available now?"
        return f"Please rephrase your stock question. For example, “{prompt}”", prompt
    prompt = "现在库存多少"
    return f"请换一种说法询问库存，例如「{prompt}」。", prompt


def production_question(question: str) -> bool:
    return bool(_PRODUCTION_TOPIC.search(question))


def stock_sources(question: str) -> set[str]:
    specific = set()
    if re.search(r"原料|物料|\b(?:raw materials?|materials?)\b|material[ei]", question, re.I):
        specific.add("inventory")
    if re.search(r"(?<!半)成品|\bfinished goods\b|prodotti finiti", question, re.I):
        specific.add("finished-goods-inventory")
    if re.search(r"半成品|在制|\b(?:wip|work.in.progress)\b|semilavorat", question, re.I):
        specific.add("wip-inventory")
    return specific or CURRENT_STOCK_SOURCES


def _period_words(question: str, source: str) -> str:
    if source == "business" and _stock_topic_match(question):
        question = FOREIGN_PERIOD.sub(lambda match: FOREIGN_PERIOD_WORDS[match[0].lower()], question)
        question = FOREIGN_RECENT.sub(lambda match: f"近{match[1] or match[2]}天", question)
    return question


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
    question = _period_words(question, source)
    tokens = _TOKEN.findall(question)
    if source == "upload":
        tokens = [t for t in tokens if t not in _MONTHS]
    return tokens, _RECENT.findall(question)


def strip(question: str, source: str = "business") -> str:
    """Question without the tokens this module owns (for the legacy resolver)."""
    if source == "upload":
        return question
    return _RECENT.sub(" ", _TOKEN.sub(" ", _period_words(question, source)))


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
    if source == "business" and not stock_question(question):
        scope = {key: value for key, value in scope.items() if key != STOCK_KEY}
    unsupported = _UNSUPPORTED.search(question)
    if unsupported:
        return dict(scope), _unsupported_message(unsupported.group(0))
    tokens, recent = _ours(question, source)
    if not tokens and not recent:
        if source == "business" and stock_question(question) and not historical_stock_question(question):
            if _CURRENT_WORD.search(question) or _IT_WAREHOUSE_BALANCE.fullmatch(_stock_sentence(question)):
                return {**clear(scope), "period_type": "all", "start_month": 1, "end_month": 12, STOCK_KEY: True}, None
            if scope.get("period_type") == "all" and not window_of(scope):
                return {**scope, STOCK_KEY: True}, None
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
        try:
            start, end = rolling_day_bounds(days, today)
        except ValueError:
            return dict(scope), "近期范围需在 1 至 366 天之间"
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
    result.pop(STOCK_KEY, None)
    result[WINDOW_KEY] = [start.isoformat(), end.isoformat()]
    if tokens == ["今天"] and stock_question(question) and not historical_stock_question(question):
        result[STOCK_KEY] = True
    if start.year == end.year:
        result.update(year=start.year, period_type="month_range", start_month=start.month, end_month=end.month)
    else:
        result.update(period_type="all", start_month=1, end_month=12)
    return result, None


def clear(scope: Mapping[str, Any]) -> dict[str, Any]:
    result = dict(scope)
    result.pop(WINDOW_KEY, None)
    result.pop(STOCK_KEY, None)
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


def is_today(start: date | None, end: date | None) -> bool:
    return start == end == snapshots.business_today()


def current_stock_datasets(datasets: Iterable[Any]) -> list[Any]:
    return [dataset for dataset in datasets if _source_head(dataset) in CURRENT_STOCK_SOURCES]


def stock_source_keys(datasets: Iterable[Any]) -> set[str]:
    return {_source_head(dataset) for dataset in datasets}


def stock_fingerprint(datasets: Iterable[Any]) -> str:
    columns = {
        "原料", "原料ID", "物料", "物料ID", "产品", "产品ID", "SKU", "物料编码", "产品编码",
        "单位", "数量单位", "库存数量", "数量", "可用数量", "可用量", "已生产数量", "已发货数量",
        "已预留数量", "累计产出量", "累计领用量", "仓", "仓库", "仓库ID", "仓库编号", "库位",
        "批次", "批次ID", "批次号", "物料批次ID", "成品批次ID", "WIP库存ID", "工序批次号", "状态",
    }
    def normalized(value):
        if pd.isna(value):
            return None
        if isinstance(value, Number) and not isinstance(value, bool):
            return str(Decimal(str(value)).normalize())
        return str(value)

    rows = [(_source_head(dataset), fingerprint({
                str(column): normalized(value) for column, value in row.items() if column in columns
            }))
            for dataset in datasets for row in dataset.frame.to_dict("records")]
    return fingerprint(sorted(rows))


def _unit_totals(frame: pd.DataFrame, quantity: str, unit: str) -> list[dict[str, Any]]:
    from .metrics import display, number

    if frame.empty or quantity not in frame or unit not in frame:
        return []
    values = frame[quantity].map(number)
    units = frame[unit]
    if values.isna().any() or units.isna().any() or units.astype(str).str.strip().eq("").any():
        return []
    return [{"value": display(group.sum()), "unit": str(actual_unit)}
            for actual_unit, group in values.groupby(units)]


def stock_totals(datasets: Iterable[Any]) -> tuple[list[dict[str, Any]], set[str]]:
    columns = {
        "inventory": ("库存数量", "单位"),
        "finished-goods-inventory": ("数量", "数量单位"),
        "wip-inventory": ("可用量", "单位"),
    }
    balances, invalid_sources = [], set()
    for dataset in datasets:
        source = _source_head(dataset)
        frame = dataset.frame
        if frame.empty:
            continue
        if source == "wip-inventory":
            if "状态" not in frame or not frame["状态"].isin({"AVAILABLE", "DEPLETED", "RETURNED"}).all():
                invalid_sources.add(source)
                continue
            # Terminal RETURNED rows can retain a positive ledger balance and
            # are not available for consumption.
            frame = frame.loc[frame["状态"].eq("AVAILABLE")]
        readings = _unit_totals(frame, *columns[source])
        if not readings and not frame.empty:
            invalid_sources.add(source)
        balances.extend({"source": source, **reading} for reading in readings)
    return balances, invalid_sources


def production_totals(datasets: Iterable[Any]) -> list[dict[str, Any]]:
    from .engine import columns
    from .metrics import number

    totals = []
    for dataset in datasets:
        if _source_head(dataset) != "production":
            continue
        frame = dataset.frame
        names = columns(frame)
        if names["output"] and names["unit"]:
            frame = frame.loc[frame[names["output"]].map(number).ge(0)]
            totals.extend(_unit_totals(frame, names["output"], names["unit"]))
    return totals


def read_at() -> str:
    return snapshots.collected_label(datetime.now(timezone.utc), timezone_label="").strip()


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


def history_notice(locale: str) -> tuple[str, str]:
    if locale == "en-US":
        prompt = "How much stock is available now?"
        return f'The system does not save daily stock balances. Only current stock is available. Try asking “{prompt}”', prompt
    if locale == "it-IT":
        prompt = "Qual è la giacenza attuale?"
        return f'Il sistema non salva le giacenze giornaliere. È disponibile solo la giacenza attuale. Prova a chiedere «{prompt}»', prompt
    prompt = "现在库存多少"
    return f"系统没有保存按日库存，只能看当前库存。可以改问「{prompt}」。", prompt


def transit_notice(locale: str) -> str:
    return {
        "en-US": "No source is available for in-transit stock.",
        "it-IT": "Non è disponibile una fonte per le giacenze in transito.",
    }.get(locale, "当前没有可用的在途库存数据来源。")


def stock_label(source: str, locale: str) -> str:
    return _SOURCE_NAMES[source][{"en-US": 1, "it-IT": 2}.get(locale, 0)]


def stock_opening(timestamp: str, locale: str) -> str:
    if locale == "en-US":
        return f"Current stock (read at {timestamp}, Shanghai time)"
    if locale == "it-IT":
        return f"Giacenza attuale (rilevata alle {timestamp}, ora di Shanghai)"
    return f"当前库存（读取于 {timestamp}，上海时间）"


def stock_partial_notice(sources: set[str], locale: str) -> str:
    names = ("、" if locale == "zh-CN" else ", ").join(stock_label(source, locale) for source in sorted(sources))
    if locale == "en-US":
        return f"Some quantities are unavailable or could not be verified: {names}."
    if locale == "it-IT":
        return f"Alcune quantità non sono disponibili o non sono verificabili: {names}."
    return f"部分库存数量暂不可用或无法核验：{names}。"


def stock_empty_notice(sources: set[str], locale: str) -> str:
    names = ("、" if locale == "zh-CN" else ", ").join(
        stock_label(source, locale) for source in sorted(sources, key=lambda source: (source != "inventory", source))
    )
    if locale == "en-US":
        return f"As of the read time, there are no on-hand quantity records for {names}."
    if locale == "it-IT":
        return f"Al momento della lettura non risultano quantità in giacenza per {names}."
    return f"截至读取时间，{names}没有在库数量记录。"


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
