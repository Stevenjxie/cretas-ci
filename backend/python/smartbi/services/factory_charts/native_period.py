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
_THIS_MONTH = ("本月", "这个月", "当月")
_MONTHS = {*_LAST_MONTH, *_THIS_MONTH}
_CURRENT_CALENDAR_WORD = r"(?:当前|目前)(?P<unit>[月年])(?:度)?|本年度"
_CURRENT_CALENDAR_ALIAS = re.compile(
    rf"(?:{_CURRENT_CALENDAR_WORD})(?=$|[\s，。？！、:：]|的|内|以来|起至今|上旬|中旬|下旬"
    r"|(?:产量|生产|销量|销售|库存|在库|采购|入库|出库|发货|成本|收入|良品率|产销存|统计|合计|共))"
)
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
# Calendar grammar shared with the legacy resolver. Keeping the match objects
# lets the exit guard distinguish a parsed month from an unread modifier.
YEAR = re.compile(r"(?<!\d)(20\d{2})(?:年度|年)")
MONTH = re.compile(r"(?<!\d)(1[0-2]|[1-9])\s*月")
LEGACY_RELATIVE = re.compile(r"今年|去年|(?<![目当以之])前年|本月|上月|上个月|(?:最近|近)[一二两三四五六七八九十\d]+个月")
_DAY_PART = r"\d{1,2}\s*[日号]"
_SHORT_DATE = r"(?:0?[1-9]|1[0-2])[./-](?:0?[1-9]|[12]\d|3[01])"
_DATE_JOIN = r"\s*(?:至|到|[-–—~～])\s*"
_SHORT_DATE_RANGE = re.compile(rf"(?<![\d.-]){_SHORT_DATE}{_DATE_JOIN}{_SHORT_DATE}(?![\d.-])")
_SPEC_SUFFIX = re.compile(r"\s*(?:(?:kg|mg|g)(?![A-Za-z])|公斤|千克|克|袋|盒|箱|包|件|瓶|规格|包装|装)", re.I)
_CN_PERIOD_COUNT = r"[一二两三四五六七八九十百\d]+"
_CALENDAR_DATE = re.compile(r"(?<![\w-])(20\d{2})-(\d{2})-(\d{2})(?![\w-])", re.ASCII)
_QUARTER = re.compile(r"(?<![A-Za-z0-9_])Q([1-4])(?![A-Za-z0-9_]|\s*产品)", re.I)
_PERIOD_PHRASE = re.compile(
    rf"{_DAY_PART}{_DATE_JOIN}(?:\d{{1,2}}月)?{_DAY_PART}"
    rf"|(?:{MONTH.pattern}|{_CURRENT_CALENDAR_WORD})\s*(?:{_DAY_PART}(?!\s*\d+\s*[件盒袋箱包瓶个])|(?:上|中|下)旬|(?:前|后|上|下)半月|以来|起至今)"
    r"|(?:(?:当前|目前|本)[月年](?:度)?均|年均|月均)"
    rf"|(?:过去|此前|未来|最近|近|(?<![目当以之])前(?=\s*{_CN_PERIOD_COUNT}))"
    rf"\s*(?:{_CN_PERIOD_COUNT}\s*)?个?(?:年|月|周(?!转|期)|星期|天)"
    r"|(?:上|下|前|后)半月|(?:月|年)(?:初|末|底)|[上下本这近]半年"
    r"|\b(?:year|month|quarter|week)\s+to\s+date\b"
    r"|\b(?:(?:quest|quell)['’]anno|(?:dell|l)['’]anno scorso|anno (?:corrente|attuale))\b"
    r"|\b(?:the\s+)?(?:season|week|month|quarter|year)\s+(?:before|after)\s+(?:the\s+)?"
    r"(?:(?:last|previous|next)\s+)?(?:holiday|season|week|month|quarter|year)\b"
    r"|\b(?:last|previous|past|current|this|next|recent)\s+(?:(?:\d+|one|two|three|four|five|six|seven|eight|nine|ten)"
    r"\s+)?(?:days?|weeks?|months?|years?|quarters?|fortnights?|holidays?)\b"
    r"|\b(?:settiman[ae]|mes[ei]|ann[io]|trimestr[ei])\s+(?:passat[oaie]|scors[oaie]|prossim[oaie])\b"
    r"|\b(?:ultim[oaie]|prossim[oaie]|passat[oaie])\s+(?:(?:\d+|un[ao]?|due|tre|quattro|cinque|sei|sette)\s+)?"
    r"(?:giorn[io]|settiman[ae]|mes[ei]|ann[io]|trimestr[ei])\b",
    re.I,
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
    "wip-inventory": ("wip-inventory.wip.inventory.current@",),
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
_INBOUND = re.compile(
    r"入库|收货|\b(?:inbound|incoming|receipts?|receiving|received|unloaded|"
    r"entrate|ricezion\w*|scaricat[oaie]|ricevut[oaie])\b", re.I)
_OUTBOUND = re.compile(
    r"出库|发货|领料|\b(?:outbound|outgoing|shipments?|shipping|goods issue|dispatched|shipped|"
    r"uscite|spedizion\w*|preliev\w*|spedit[oaie])\b", re.I)
_STOCK_FLOW = re.compile(
    rf"{_INBOUND.pattern}|{_OUTBOUND.pattern}|退料|盘点|"
    r"\b(?:returns?|stocktak(?:e|ing)|stock count|res[oi]|inventariazion\w*)\b", re.I)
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
    return bool(_HISTORY_STOCK.search(_period_words(question, "business"))
                or recent or any(token != "今天" for token in tokens))


def has_stock_evidence(selected: Iterable[Mapping[str, Any]], facts: Iterable[Mapping[str, Any]]) -> bool:
    from itertools import chain

    return any(str(item.get("source") or "").split(" · ", 1)[0] in STOCK_EVIDENCE_SOURCES
               for item in chain(selected, facts))


_OBJECT_SOURCES = {
    "inventory": STOCK_EVIDENCE_SOURCES,
    "purchase": {"purchase", "purchase-batch-lineage", "purchase-order"},
    "inbound": {"purchase", "purchase-batch-lineage", "finished-goods-inbound"},
    "outbound": {"finished-goods-shipment", "commerce-joint", "blacklake-material-issue"},
    "sales": {"sales", "customer-source-sales", "commerce-joint", "finished-goods-shipment"},
    "cost": {"financial", "finance", "blacklake-cost", "blacklake-yield", "external-cost"},
    "production": {"production"},
}
_OBJECT_FAMILIES = {"cost": ("cost.", "production.fused", "production.inspection_fused"),
                    "sales": ("sales.", "finance.margin"), "purchase": ("purchase.",),
                    # 成品入库 is the finished-goods receipt: a zh question saying "入库" must not be refused for a
                    # Blacklake finished-goods chart that the en/it wording of the same question accepts (B130-R2).
                    "inbound": ("blacklake-production.finished.",)}
_OBJECT_ALIASES = {
    "cost": re.compile(r"\bcost[oi]\b", re.I),
    "sales": re.compile(r"毛利|\b(?:gross margin|vendite|fatturato|margine lordo)\b", re.I),
    "purchase": re.compile(r"\bacquist[oi]\b", re.I),
}


def business_objects(question: str) -> set[str]:
    from .conversation import _joint_axes

    objects = _joint_axes(question) & (_OBJECT_SOURCES.keys() - {"production"})
    objects.update(name for name, pattern in _OBJECT_ALIASES.items() if pattern.search(question))
    if _INBOUND.search(question):
        objects.add("inbound")
    if _OUTBOUND.search(question):
        objects.add("outbound")
    if stock_topic(question) and not _STOCK_FLOW.search(question):
        objects.add("inventory")
    if objects == {"inventory"} and production_question(question):
        objects.add("production")
    return objects


def has_object_evidence(objects: set[str], items: Iterable[Mapping[str, Any]]) -> bool:
    sources = set().union(*(_OBJECT_SOURCES[obj] for obj in objects))
    families = tuple(prefix for obj in objects for prefix in _OBJECT_FAMILIES.get(obj, ()))
    for item in items:
        source = str(item.get("sourceKey") or item.get("source") or "").split(" · ", 1)[0]
        family = str(item.get("familyId") or (item.get("analysis") or {}).get("familyId") or "")
        if source in sources or family.startswith(families) or family.removeprefix(f"{source}.").startswith(families):
            return True
    return False


def rephrase_object(objects: set[str], locale: str, question: str) -> tuple[str, str | None]:
    examples = {
        "inbound": ("本月入库量", "Inbound receipts this month", "Entrate in magazzino questo mese"),
        "outbound": ("本月发货量", "Shipments this month", "Spedizioni di questo mese"),
        "purchase": ("本月采购金额", "Purchase totals this month", "Acquisti di questo mese"),
        "sales": ("本月销售额", "Sales this month", "Vendite di questo mese"),
        "cost": ("本月单位成本", "Unit cost this month", "Costo unitario di questo mese"),
        "inventory": ("现在库存多少", "How much stock is available now?", "Quanto c'è in magazzino?"),
    }
    index = {"en-US": 1, "it-IT": 2}.get(locale, 0)
    prompt = examples[next(key for key in examples if key in objects)][index]
    if question.strip().rstrip("?？。.!").strip().casefold() == prompt.casefold():
        messages = ("当前选出的图表缺少回答这个问题所需的数据。",
                    "The selected charts lack the data needed to answer this question.",
                    "Nei grafici selezionati mancano i dati necessari per rispondere alla domanda.")
        return messages[index], None
    messages = (f"所选图表无法回答这个问题，请换一种说法，例如「{prompt}」。",
                f"The selected charts do not answer this question. Please rephrase, for example “{prompt}”.",
                f"I grafici selezionati non rispondono alla domanda. Puoi riformularla, ad esempio «{prompt}»?")
    return messages[index], prompt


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


def focused_stock_ids(question: str, selected_ids: list[str]) -> list[str]:
    """Prefer authorized balance charts over incidental inventory evidence."""
    if (_OTHER_STOCK_METRIC.search(question) or _STOCK_FLOW.search(question)
            or _STOCK_CHANGE.search(question) or _STOCK_IN_TRANSIT.search(question)
            or historical_stock_question(question)):
        return selected_ids
    sources = stock_listing_sources(question) if stock_listing_mode(question) else stock_sources(question)
    prefixes = tuple(prefix for source in sources
                     for prefix in QUANTITY_CHART_PREFIXES[source])
    matching = [candidate_id for candidate_id in selected_ids if candidate_id.startswith(prefixes)]
    return matching or selected_ids


def stock_listing_mode(question: str) -> str | None:
    from .planner_catalog import stock_order

    if (business_objects(question) == {"inventory"} and not (
        _OTHER_STOCK_METRIC.search(question) or _STOCK_FLOW.search(question)
        or _STOCK_CHANGE.search(question) or _STOCK_IN_TRANSIT.search(question)
        or historical_stock_question(question) or production_question(question)
    )):
        return stock_order(question)
    return None


def stock_listing_sources(question: str) -> set[str]:
    sources = stock_sources(question)
    return {"inventory"} if sources == CURRENT_STOCK_SOURCES else sources


def material_stock_listing(question: str) -> bool:
    return bool(stock_listing_mode(question) and stock_listing_sources(question) == {"inventory"})


def requests_stock_snapshot(question: str) -> bool:
    return stock_question(question) or bool(stock_listing_mode(question))


def named_stock_balances(datasets: Iterable[Any], sources: set[str]) -> dict[str, list[tuple[str, float]]]:
    """Group complete authorized balances by name and original unit."""
    from .metrics import grouped

    columns = {
        "inventory": ("原料", "库存数量", "单位"),
        "finished-goods-inventory": ("产品（单位）", "数量", "数量单位"),
        "wip-inventory": ("产品", "可用量", "单位"),
    }
    balances = {}
    for dataset in datasets:
        source = _source_head(dataset)
        if source not in sources:
            continue
        name, value, unit = columns[source]
        frame = dataset.frame
        if not {name, value, unit} <= set(frame.columns):
            continue
        if source == "wip-inventory":
            frame = frame.loc[frame["状态"].eq("AVAILABLE")] if "状态" in frame else frame.iloc[:0]
        for actual_unit, rows in frame.groupby(unit):
            if str(actual_unit).strip():
                points = grouped(rows.dropna(subset=[name]), name, value) or []
                if source == "finished-goods-inventory":
                    points = [(label.removesuffix(f"（{actual_unit}）"), quantity) for label, quantity in points]
                balances.setdefault(str(actual_unit), []).extend(
                    (label, quantity) for label, quantity in points
                    if label.strip() and label != "未关联物料"
                    and not re.search(r"\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b", label, re.I)
                )
    return {unit: points for unit, points in balances.items() if points}


def stock_minimum_status(rows: Iterable[Mapping[str, Any]]) -> tuple[bool, bool, list, dict[str, list[str]]]:
    """Compare only one verified material and unit. An absent balance is zero only on a completed read."""
    from itertools import groupby

    configured = checked = False
    low = []
    unchecked: dict[str, list[str]] = {}
    for _, group in groupby(sorted(rows, key=lambda row: row["material_id"]), key=lambda row: row["material_id"]):
        material = list(group)
        first = material[0]
        name, unit, minimum = first["material_name"], first["minimum_unit"], first["minimum"]
        if minimum is None:
            unchecked.setdefault("unconfigured", []).append(name)
            continue
        configured = True
        if not unit or any(row["batch_count"] and row["stock_unit"] != unit for row in material):
            unchecked.setdefault("unit", []).append(name)
            continue
        if any(row["available"] is None for row in material):
            unchecked.setdefault("unavailable", []).append(name)
            continue
        checked = True
        available = sum(row["available"] for row in material)
        if available < minimum:
            low.append((name, available, minimum, unit))
    return configured, checked, low, unchecked


def _period_words(question: str, source: str) -> str:
    if source == "business":
        question = _CURRENT_CALENDAR_ALIAS.sub(
            lambda match: "本月" if match["unit"] == "月" else "今年", question
        )
        question = FOREIGN_PERIOD.sub(lambda match: FOREIGN_PERIOD_WORDS[match[0].lower()], question)
        question = FOREIGN_RECENT.sub(lambda match: f"近{match[1] or match[2]}天", question)
    return question


def calendar_spans(question: str) -> list[tuple[int, int]]:
    return [match.span() for pattern in (YEAR, MONTH, LEGACY_RELATIVE) for match in pattern.finditer(question)]


def relative_spans(question: str, source: str = "business") -> list[tuple[int, int]]:
    patterns = (_TOKEN, _RECENT, FOREIGN_PERIOD, FOREIGN_RECENT) if source == "business" else ()
    return [match.span() for pattern in patterns for match in pattern.finditer(question)]


def selected_quarter_spans(question: str, start_month: int, end_month: int) -> list[tuple[int, int]]:
    return [match.span() for match in _QUARTER.finditer(question)
            if (start_month, end_month) == (int(match[1]) * 3 - 2, int(match[1]) * 3)]


def unconsumed_period(question: str, consumed: Iterable[tuple[int, int]], *, bounded: bool) -> str | None:
    """Return the original unparsed slice of a period, using parser offsets."""
    spans = list(consumed) if bounded else []
    patterns = (_PERIOD_PHRASE, _SHORT_DATE_RANGE, _QUARTER, _UNSUPPORTED, _RECENT, FOREIGN_RECENT, FOREIGN_PERIOD, _TOKEN,
                YEAR, LEGACY_RELATIVE, _CALENDAR_DATE)
    candidates = sorted((match for pattern in patterns for match in pattern.finditer(question)),
                        key=lambda match: (match.start(), -len(match[0])))
    for match in candidates:
        if match.re is _SHORT_DATE_RANGE and _SPEC_SUFFIX.match(question, match.end()):
            continue
        if match.re is _CALENDAR_DATE:
            try:
                date(*map(int, match.groups()))
            except ValueError:
                continue  # Invalid calendar dates can be identifiers.
        remaining = [i for i in range(*match.span()) if not any(start <= i < end for start, end in spans)]
        if remaining:
            return question[remaining[0]:remaining[-1] + 1].strip()
    return None


def rephrase_period(phrase: str, locale: str) -> tuple[str, str]:
    if locale == "it-IT":
        return f"Indica un solo periodo più preciso per «{phrase}», ad esempio «questo mese».", "questo mese"
    if locale == "en-US":
        return f"Please rephrase the period “{phrase}”, for example “this month”.", "this month"
    return f"请换一种说法指定期间「{phrase}」，例如「本月」。", "本月"


def _unsupported_message(phrase: str) -> str:
    return f"暂不支持「{phrase}」这类说法，请改用上周、本周、昨天、近7天、上个月、本月，或明确年份、月份区间"


def window_of(scope: Mapping[str, Any] | None) -> Optional[tuple[date, date]]:
    value = (scope or {}).get(WINDOW_KEY)
    if not value:
        return None
    return date.fromisoformat(value[0]), date.fromisoformat(value[1])


def matches_explicit_calendar(question: str, requested: Mapping[str, Any], resolved: Mapping[str, Any]) -> bool:
    """Keep the existing month representation when a new alias binds to the same dates."""
    from types import SimpleNamespace

    from .sources import dates

    window = window_of(resolved)
    return bool(window and requested.get("period_type") in {"year", "month_range"}
                and not stock_topic(question) and has_foreign_period(question)
                and window == dates(SimpleNamespace(**requested)))


def exact_range_within_explicit(question: str, requested: Mapping[str, Any], resolved: Mapping[str, Any]) -> bool:
    from types import SimpleNamespace
    from .blacklake_ask import CHINESE_EXACT_DAY_RANGE
    from .sources import dates

    window = window_of(resolved)
    if not window or not CHINESE_EXACT_DAY_RANGE.search(question) or requested.get("period_type") not in {"year", "month_range"}:
        return False
    start, end = dates(SimpleNamespace(**requested))
    return start <= window[0] <= window[1] <= end


def label(start: date, end: date) -> str:
    return f"{start.isoformat()} 至 {end.isoformat()}"


def _ours(question: str, source: str) -> tuple[list[str], list[tuple[str, str]]]:
    """Tokens this module owns.  Uploads keep month words on the legacy month resolver."""
    question = _period_words(question, source)
    tokens = _TOKEN.findall(question)
    if source == "upload":
        tokens = [t for t in tokens if t not in _MONTHS]
    return tokens, _RECENT.findall(question)


def strip(question: str, source: str = "business", *, exact_ranges: bool = False) -> str:
    """Question without the tokens this module owns (for the legacy resolver)."""
    if source == "upload":
        return question
    if exact_ranges:
        from .blacklake_ask import CHINESE_EXACT_DAY_RANGE
        question = CHINESE_EXACT_DAY_RANGE.sub(" ", question)
    return _RECENT.sub(" ", _TOKEN.sub(" ", _period_words(question, source)))


def has_token(question: str, source: str = "business") -> bool:
    tokens, recent = _ours(question, source)
    return bool(tokens or recent)


def has_foreign_period(question: str) -> bool:
    return bool(FOREIGN_PERIOD.search(question) or FOREIGN_RECENT.search(question))


def resolve(question: str, scope: Mapping[str, Any], today: Optional[date] = None,
            source: str = "business", *, exact_ranges: bool = False) -> tuple[dict[str, Any], Optional[str]]:
    """Return ``scope`` plus the day window named in ``question``.

    No token: the scope is returned unchanged (a saved window carries over to
    bare follow-ups).  Several tokens, unsupported phrasings and day/week
    windows on uploaded reports fail closed with a message.
    """
    if source == "business" and not requests_stock_snapshot(question):
        scope = {key: value for key, value in scope.items() if key != STOCK_KEY}
    from .blacklake_ask import CHINESE_EXACT_DAY_RANGE, chinese_exact_day_bounds
    ranges = list(CHINESE_EXACT_DAY_RANGE.finditer(question)) if source == "business" and exact_ranges else []
    remaining = CHINESE_EXACT_DAY_RANGE.sub(" ", question) if ranges else question
    unsupported = _UNSUPPORTED.search(remaining)
    if unsupported:
        return dict(scope), _unsupported_message(unsupported.group(0))
    tokens, recent = _ours(remaining, source)
    if ranges:
        if len(ranges) != 1 or tokens or recent:
            return dict(scope), MULTIPLE
        try:
            start, end = chinese_exact_day_bounds(ranges[0], scope.get("year") or (today or snapshots.business_today()).year)
            if start > end:
                raise ValueError
        except ValueError:
            return dict(scope), "日期无效或开始日期晚于结束日期，请明确有效日期范围"
        result = dict(scope)
        result.pop(STOCK_KEY, None)
        result[WINDOW_KEY] = [start.isoformat(), end.isoformat()]
        if start.year == end.year:
            result.update(year=start.year, period_type="month_range", start_month=start.month, end_month=end.month)
        else:
            result.update(period_type="all", start_month=1, end_month=12)
        return result, None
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
    if tokens == ["今天"] and requests_stock_snapshot(question) and not historical_stock_question(question):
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


def display_finished_quantity(value: Decimal | float) -> str:
    from .metrics import display

    return display(value, places=4)


def _unit_totals(frame: pd.DataFrame, quantity: str, unit: str, *, finished: bool = False) -> list[dict[str, Any]]:
    from .metrics import display, number
    from .trusted_business_sources import _decimal

    if frame.empty or quantity not in frame or unit not in frame:
        return []
    values = frame[quantity].map(_decimal if finished else number)
    units = frame[unit]
    if values.isna().any() or units.isna().any() or units.astype(str).str.strip().eq("").any():
        return []
    format_quantity = display_finished_quantity if finished else display
    return [{"value": format_quantity(group.sum()), "unit": str(actual_unit)}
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
        readings = _unit_totals(frame, *columns[source], finished=source == "finished-goods-inventory")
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


def inbound_quantity_question(question: str, objects: set[str]) -> bool:
    from .planner_catalog import stock_order

    return ("inbound" in objects and objects <= {"inbound", "purchase"}
            and stock_sources(question) & CURRENT_STOCK_SOURCES != {"finished-goods-inventory"}
            and not production_question(question) and not _OTHER_STOCK_METRIC.search(question)
            and not stock_order(question)
            and not re.search(
                r"价格|单价|均价|趋势|按(?:供应商|物料|原料)|(?:多少|几)(?:次|笔)|次数|笔数|平均|每次|占比|对比|比较"
                r"|\b(?:prices?|trend|by|average|mean|per\s+(?:receipt|delivery)|number\s+of|how\s+often"
                r"|how\s+many\s+(?:receipts?|deliveries|times|shipments?)|frequency|share|proportion|percentage|compare|versus)\b"
                r"|prezz|andamento|per fornitore|\b(?:medi[aoei]|quant[ei]\s+volt[ae]|numero\s+di|frequenza"
                r"|percentual[ei]|quota|confront\w*|rispetto\s+a)\b",
                question, re.I,
            ))


def purchase_inbound_question(question: str) -> bool:
    return "purchase" in business_objects(question) or stock_sources(question) == {"inventory"}


def inbound_totals(datasets: Iterable[Any], question: str, start: date,
                   end: date) -> list[dict[str, Any]] | None:
    """Return None for unknown coverage and [] for a successful empty read."""
    from .metrics import number

    if not purchase_inbound_question(question):
        for dataset in datasets:
            if _source_head(dataset) == "finished-goods-inbound" and "日期" in dataset.frame:
                days = pd.to_datetime(dataset.frame["日期"], errors="coerce").dt.date
                if days.between(start, end).any():
                    return None
    inbound = [dataset for dataset in datasets if _source_head(dataset) == "purchase"]
    if len(inbound) != 1:
        return None
    dataset = inbound[0]
    frame = dataset.frame
    if frame.empty:
        return []
    if "日期" not in frame:
        return None
    days = pd.to_datetime(frame["日期"], errors="coerce").dt.date
    if days.isna().any():
        return None
    frame = frame.loc[days.between(start, end)]
    if frame.empty:
        return []
    if "入库数量" not in frame or not frame["入库数量"].map(number).ge(0).all():
        return None
    totals = _unit_totals(frame, "入库数量", "单位")
    return [{**row, "source": dataset.source} for row in totals] if totals else None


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
        # Quantity lines are the same facts on a wider order basis: they take the same window,
        # or a view built from them would report the whole month for a day-level period.
        lines = getattr(dataset, "quantity_lines", None)
        if lines is not None:
            line_days = (pd.to_datetime(lines["日期"], errors="coerce").dt.date
                         if "日期" in lines.columns else pd.Series(pd.NaT, index=lines.index))
            lines = lines.loc[line_days.notna() & (line_days >= start) & (line_days <= end)].copy()
        records += len(cut) if lines is None else max(len(cut), len(lines))
        kept.append(dataclasses.replace(dataset, frame=cut, quantity_lines=lines))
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


def finished_stock_notices(stock: Mapping[str, Any], locale: str) -> list[str]:
    notices = []
    if count := stock.get("negativeFinishedRows"):
        notices.append({
            "en-US": f"Finished goods batches with negative available stock: {count}. Their balances are included.",
            "it-IT": f"Lotti di prodotti finiti con disponibilità negativa: {count}. I loro saldi sono inclusi.",
        }.get(locale, f"{count} 个成品批次可用量为负，已按实计入。"))
    if count := stock.get("missingFinishedQuantityRows"):
        notices.append({
            "en-US": f"Finished goods batches with missing or invalid quantities: {count}. Totals include only verified batches.",
            "it-IT": f"Lotti di prodotti finiti con quantità mancanti o non valide: {count}. I totali includono solo i lotti verificabili.",
        }.get(locale, f"{count} 个成品批次数量缺失或无效，合计仅含可核验批次。"))
    return notices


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


def empty_answer(start: date, end: date, locale: str, *, purchase: bool = False) -> str:
    if purchase:
        prefix = opening(start, end, locale)
        return prefix + {
            "en-US": " No purchase receipts were recorded for this period.",
            "it-IT": " Nessuna registrazione per questo periodo per le ricezioni da acquisti.",
        }.get(locale, "该期间没有采购入库记录。")
    if locale == "en-US":
        return f"{opening(start, end, locale)} There are no records for this period."
    if locale == "it-IT":
        return f"{opening(start, end, locale)} Nessuna registrazione per questo periodo."
    return f"{opening(start, end, locale)}该期间没有记录。"


# ---------------------------------------------------------------------------
# Year-on-year (B064, 2026-12-11)
# ---------------------------------------------------------------------------
# Whether a question asks for year-on-year is the planner's decision (envelope
# ``"comparison": "year_over_year"``); nothing here reads the question text.  This
# module only fixes the two calendar spans and does the arithmetic on totals the
# engine already computed for each span.  A missing prior span is reported, never 0.
YEAR_OVER_YEAR = "year_over_year"
_YOY_PLACES = Decimal("0.01")


def _year_earlier(day: date) -> date:
    try:
        return day.replace(year=day.year - 1)
    except ValueError:  # 29 February -> 28 February
        return day.replace(year=day.year - 1, day=28)


def year_over_year_windows(scope: Mapping[str, Any], today: Optional[date] = None
                           ) -> Optional[tuple[tuple[date, date], tuple[date, date]]]:
    """(current, same span one year earlier), or None when no single period was named.

    A month scope that is not over yet is cut at today, and the prior span is cut at
    the same day, so a part month is never compared with a whole one.
    """
    today = today or snapshots.business_today()
    window = window_of(scope)
    if window:
        # B064-R2 (review P2-a): an explicit range ending after today (12月1日至12月31日)
        # is cut at today too, so part of this period never meets all of last year's.
        if window[0] > today:
            return None
        current = (window[0], min(window[1], today))
    elif scope.get("period_type", "all") == "all":
        return None
    else:
        year = int(scope["year"])
        start_month, end_month = int(scope.get("start_month", 1)), int(scope.get("end_month", 12))
        start = date(year, start_month, 1)
        end = (date(year + 1, 1, 1) if end_month == 12 else date(year, end_month + 1, 1)) - timedelta(days=1)
        if start > today:
            return None
        current = (start, min(end, today))
    return current, (_year_earlier(current[0]), _year_earlier(current[1]))


def window_scope(scope: Mapping[str, Any], start: date, end: date) -> dict[str, Any]:
    """``scope`` narrowed to an exact day window, in the same shape ``resolve`` builds."""
    result = dict(scope)
    result.pop(STOCK_KEY, None)
    result[WINDOW_KEY] = [start.isoformat(), end.isoformat()]
    if start.year == end.year:
        result.update(year=start.year, period_type="month_range", start_month=start.month, end_month=end.month)
    else:
        result.update(period_type="all", start_month=1, end_month=12)
    return result


def sum_total(candidate: Mapping[str, Any] | None) -> Optional[Decimal]:
    """The engine's ``合计`` KPI (sum aggregates only); ratios have no additive total."""
    for kpi in (candidate or {}).get("kpis") or []:
        if isinstance(kpi, Mapping) and kpi.get("label") == "合计":
            try:
                return Decimal(str(kpi.get("value")).replace(",", ""))
            except (ArithmeticError, ValueError):
                return None
    return None


def first_record_day(candidate: Mapping[str, Any] | None) -> Optional[date]:
    """Earliest day in a date-grouped candidate; None when it is not grouped by day."""
    days = []
    for row in (candidate or {}).get("tableData") or []:
        try:
            days.append(date.fromisoformat(str((row or {}).get("label", ""))[:10]))
        except ValueError:
            return None
    return min(days) if days else None


def prior_may_be_partial(candidate: Mapping[str, Any] | None, prior_window: tuple[date, date]) -> bool:
    """B064-R2 (review P2-e): the prior span's records may start because the factory's
    data starts, not because nothing happened.  True unless the first record is on
    the span's first day; the route then checks the year before the span."""
    first = first_record_day(candidate)
    return candidate is not None and (first is None or first > prior_window[0])


HISTORY_PROBE_DAYS = 90


def history_before(prior_window: tuple[date, date]) -> tuple[date, date]:
    """The 90 days just before the prior span: any record there shows data was already kept.

    B064-R3 (review P1-c): this was 366 days, but a daily chart over 100 points is
    dropped as a gap, so a factory with a full year of records read as "no history".
    90 days keeps the day axis under the chart limit.
    """
    return prior_window[0] - timedelta(days=HISTORY_PROBE_DAYS), prior_window[0] - timedelta(days=1)


# Gap texts written by the engine.  Both prove the span has records even though no
# chart (and so no 合计) was built: too many day points, or only one point.
_TOO_LARGE_GAP = "超过100个分组"
_ONE_POINT_GAP = "至少两个有效分组"


def _head(item_id: Any) -> str:
    return str(item_id).split("@", 1)[0].split(":", 1)[0]


def gap_heads(unavailable: Iterable[Mapping[str, Any]] | None, marker: str) -> set[str]:
    return {_head(gap.get("id")) for gap in unavailable or () if isinstance(gap, Mapping)
            and any(marker in str(text) for text in gap.get("missing") or ())}


def too_large_heads(unavailable: Iterable[Mapping[str, Any]] | None) -> set[str]:
    return gap_heads(unavailable, _TOO_LARGE_GAP)


def span_has_records(candidate_id: str, by_id: Mapping[str, Mapping[str, Any]],
                     unavailable: Iterable[Mapping[str, Any]] | None) -> bool:
    """Records exist for this metric in the span, whether or not a chart could be drawn."""
    if sum_total(by_id.get(candidate_id)) is not None:
        return True
    gaps = list(unavailable or ())
    head = _head(candidate_id)
    return head in gap_heads(gaps, _TOO_LARGE_GAP) or head in gap_heads(gaps, _ONE_POINT_GAP)


def _yoy_text(locale: str, zh: str, en: str, it: str) -> str:
    return en if locale == "en-US" else it if locale == "it-IT" else zh


def _number_text(value: Decimal) -> str:
    text = format(value.quantize(_YOY_PLACES), ",f")
    return text.rstrip("0").rstrip(".") if "." in text else text


def year_over_year_answer(selected_ids: Iterable[str], current: Mapping[str, Mapping[str, Any]],
                          prior: Mapping[str, Mapping[str, Any]],
                          current_window: tuple[date, date], prior_window: tuple[date, date],
                          locale: str, labels: Mapping[str, str] | None = None,
                          partial_prior: Iterable[str] = (),
                          too_large: tuple[Iterable[str], Iterable[str]] = ((), ())
                          ) -> tuple[str, list[dict[str, Any]], list[str]]:
    """Answer text, facts and limitations; no facts means nothing could be compared.

    ``labels`` maps a candidate id head (``sales.sales.trend``) to its server-owned
    metric name, so an income question is answered as income, not as the chart title.
    """
    now_label, before_label = label(*current_window), label(*prior_window)
    lines: list[str] = []
    facts: list[dict[str, Any]] = []
    limitations: list[str] = []
    for candidate_id in selected_ids:
        now_item = current.get(candidate_id)
        metric = (labels or {}).get(str(candidate_id).split("@", 1)[0]) or str(
            (now_item or prior.get(candidate_id) or {}).get("metric") or candidate_id)
        now_total, before_total = sum_total(now_item), sum_total(prior.get(candidate_id))
        if now_item is not None and now_total is None:
            limitations.append(_yoy_text(
                locale, f"{metric}不是可加总的合计口径，无法计算同比。",
                f"{metric} has no additive total, so year-on-year cannot be computed.",
                f"{metric} non ha un totale sommabile: impossibile il confronto anno su anno."))
            continue
        if now_total is None or before_total is None:
            missing = now_label if now_total is None else before_label
            oversized = set(too_large[0] if now_total is None else too_large[1])
            if _head(candidate_id) in oversized:
                # B064-R3: records exist; the day chart is over the 100-point limit.
                limitations.append(_yoy_text(
                    locale, f"{metric}在 {missing} 的逐日数据超过 100 个点，超出图表计算上限，无法计算同比；"
                            "这不是没有记录，请把期间缩小到 100 天以内再问。",
                    f"{metric} has more than 100 daily points for {missing}, over the chart limit, so "
                    "year-on-year cannot be computed; records do exist. Ask for 100 days or fewer.",
                    f"{metric} ha più di 100 punti giornalieri per {missing}, oltre il limite del grafico: "
                    "impossibile il confronto anno su anno, ma le registrazioni esistono. "
                    "Chiedi un periodo di al massimo 100 giorni."))
                continue
            limitations.append(_yoy_text(
                locale, f"{metric}在 {missing} 没有可核对的记录，无法计算同比；没有记录不按 0 计算。",
                f"{metric} has no verifiable records for {missing}; year-on-year cannot be computed "
                "and missing records are not treated as zero.",
                f"{metric} non ha registrazioni verificabili per {missing}; impossibile il confronto anno su anno "
                "e i dati mancanti non valgono zero."))
            continue
        unit = str(now_item.get("unit") or "")
        base = {"candidateId": candidate_id, "unit": unit, "source": str(now_item.get("source") or "")}
        now_text, before_text = _number_text(now_total), _number_text(before_total)
        facts.append({**base, "id": f"yoy-current-{candidate_id}", "label": f"{metric}（{now_label}）",
                      "value": now_text})
        facts.append({**base, "id": f"yoy-prior-{candidate_id}", "label": f"{metric}（{before_label}）",
                      "value": before_text})
        reading = _yoy_text(
            locale, f"{metric}：本期（{now_label}）{now_text} {unit}，去年同期（{before_label}）{before_text} {unit}",
            f"{metric}: {now_label} {now_text} {unit}; same period last year ({before_label}) {before_text} {unit}",
            f"{metric}: {now_label} {now_text} {unit}; stesso periodo dell'anno precedente ({before_label}) "
            f"{before_text} {unit}")
        if candidate_id in set(partial_prior):
            first = first_record_day(prior.get(candidate_id))
            since = first.isoformat() if first else before_label
            note = _yoy_text(
                locale, f"去年同期数据不完整：{metric}在 {since} 之前（含此前 90 天）没有记录，可能尚未开始记录，不给出同比增长率。",
                f"Last year's data is incomplete: {metric} has no records before {since} (nor in the 90 days before), "
                "so no growth rate is given.",
                f"I dati dell'anno precedente sono incompleti: {metric} non ha registrazioni prima del {since} "
                "(né nei 90 giorni precedenti), quindi nessun tasso di crescita.")
            limitations.append(note)
            lines.append(reading + _yoy_text(locale, "。", ".", "."))
            continue
        if before_total > 0:
            change = ((now_total - before_total) / before_total * 100).quantize(_YOY_PLACES)
            sign = "+" if change > 0 else ""
            facts.append({**base, "id": f"yoy-change-{candidate_id}", "unit": "%", "value": f"{sign}{change}",
                          "label": _yoy_text(locale, f"{metric}同比", f"{metric} year-on-year",
                                             f"{metric} anno su anno")})
            reading += _yoy_text(locale, f"，同比 {sign}{change}%。", f"; year-on-year {sign}{change}%.",
                                 f"; anno su anno {sign}{change}%.")
        else:
            reading += _yoy_text(locale, "；去年同期合计不大于 0，不给出同比增长率。",
                                 "; last year's total is not above zero, so no growth rate is given.",
                                 "; il totale dell'anno precedente non è positivo: nessun tasso di crescita.")
        lines.append(reading)
    return "\n".join([*lines, *limitations]), facts, limitations
