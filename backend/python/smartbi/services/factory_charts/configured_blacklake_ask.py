"""Resolve factory production questions against the configured Blacklake feed."""
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from functools import partial
import logging
import re
from types import SimpleNamespace

from common.ai_output_language import request_ai_locale
from smartbi.services import external_production as snapshots
from . import blacklake_ask, blacklake_cost, blacklake_gaps, blacklake_production, blacklake_yield, configured_source, conversation, engine, native_period, relative_period
from .sources import dates


logger = logging.getLogger(__name__)
_LAST_WEEK = relative_period.LAST_WEEK
_THIS_WEEK = relative_period.THIS_WEEK
_DAYS = re.compile("|".join([*sorted(_LAST_WEEK | _THIS_WEEK), "今天", "昨天", "昨日", "前天"]))
_ISO_DATE = re.compile(r"\b\d{4}-\d{2}-\d{2}\b", re.ASCII)
_UNSUPPORTED_DATE = re.compile(r"\d+\s*日|上上周|下周|下星期|下个月|下月|\d+\s*周|周[一二三四五六日天]|(?:近|过去)\S*(?:天|周)")
_ROLLING_WEEK = re.compile(r"(?:最近|近|过去)\s*[7七]\s*天")
_FOREIGN_TOTAL_WORDS = (
    r"(?:(?:what was (?:the )?|show(?: me)? (?:the )?|qual è stata la |mostra la )?"
    r"(?:production|output|produzione)|how much (?:did we produce|was produced)"
    r"|quant[ao] (?:abbiamo prodotto|è stat[ao] prodott[ao]))"
)
_FOREIGN_TOTAL = re.compile(_FOREIGN_TOTAL_WORDS + r"(?:\s+(.+))?", re.I)
_FOREIGN_DATED_TOTAL = re.compile(r"(.+?)(?:\s*,\s*|\s+)" + _FOREIGN_TOTAL_WORDS, re.I)
_FOREIGN_TIME = re.compile(
    r"\b(?:days?|weeks?|months?|years?|quarters?|fortnights?|today|yesterday|ago|recently|"
    r"giorn[io]|settiman[ae]|mes[ei]|ann[io]|trimestr[ei]|oggi|ieri|fa|recentemente)\b", re.I,
)
_FOREIGN_TIME_START = re.compile(
    r"(?:\d|(?:for|in|over|during|from|between|the|last|past|previous|this|next|today|yesterday|recently|one|two|three|"
    r"di|del|la|il|le|dell[aeo]|dal|degli|negli|nei|nella|questa|questo|mese|settimana|scors[aoei]|prossim[aoei]|ultim[io]|oggi|ieri|"
    r"recentemente|due|tre)\b)", re.I,
)
_FOREIGN_PERIOD_PREFIX = re.compile(
    r"^(?:(?:for|in|over|during|from) )?(?:the |di |del |dal |degli |negli |nei |della |nella |la |il )?", re.I,
)
_FOREIGN_DATE_PREFIX = re.compile(r"^(?:on the date|as of|in data|on|al) ", re.I)
_FOREIGN_ISO_RANGE = re.compile(r"\d{4}-\d{2}-\d{2}(?:\s+(?:to|al)\s+\d{4}-\d{2}-\d{2})?")
_FOREIGN_MONTHS = {"本月", "上月"}
_PERIOD_ID = "blacklake.period"
_COMPARE_ID = "blacklake-production.finished.good.compare-periods"
_PERIOD_CATALOG = [
    {"id": _PERIOD_ID, "familyId": _PERIOD_ID, "metric": "黑湖普通问答的日期参数",
     "sourceKey": "blacklake-production", "domain": "生产"},
    {"id": _COMPARE_ID, "familyId": _COMPARE_ID, "metric": "按同单位对比多个期间的成品入库良品产量",
     "sourceKey": "blacklake-production", "domain": "生产"},
]
_PERIOD_WORDS = re.compile(
    r"(?:今天|昨天|昨日|明天|前天|后天|当日|当天|本日|上日|下日|当月|当年|本年|今年|去年|前年|明年|"
    r"(?:上|下|本|这)(?:个)?(?:周|星期|礼拜|月)|周[一二三四五六日天末]|日期|期间|月份|年度|季度|"
    r"[\d一二两三四五六七八九十百]+\s*(?:天|周|个?月|年|日|号))"
    r"|\b(?:today|yesterday|tomorrow|days?|weeks?|months?|years?|quarters?|dates?|periods?|fortnights?|"
    r"monday|tuesday|wednesday|thursday|friday|saturday|sunday|"
    r"oggi|ieri|domani|giorn[io]|settiman[ae]|mes[ei]|ann[io]|trimestr[ei]|dat[ae]|period[io]|"
    r"ultim[oaie]|scors[oaie]|prossim[oaie]|lunedì|martedì|mercoledì|giovedì|venerdì|sabato|domenica|q[1-4]|[ymqwhd]td|lately|recent(?:ly)?|so far|to date|all.?time|"
    r"annual(?:ly)?|monthly|weekly|daily|"
    r"fin qui|finora|inizio anno|recente(?:mente)?|annuale|mensile|settimanale|giornalier[oa])\b", re.I,
)
_MONTH_NAME = re.compile(
    r"(?<!\w)(?!may\b)" + blacklake_ask._RANGE_MONTH
    + r"|\b(?:in|for|during|from|since|before|after|through|this|last|next) may\b|\bmay(?=\s*[.,?!]|\s*$)", re.I,
)
_ITALIAN_QUESTION = re.compile(
    r"\b(?:produzione|quant[aoe]|mostra(?:mi|re)?|puoi|favore|nostr[oaie]|totale|vendite|fatturato|"
    r"entrate|uscite|magazzino|acquist[oi]|spedizioni|cost[oi]|giacenz[ae]|"
    r"oggi|ieri|domani|giorn[io]|settiman[ae]|mes[ei]|ann[io]|trimestr[ei]|ultim[oaie]|scors[oaie]|"
    r"resa|riepilogo|finora|gennaio|febbraio|marzo|aprile|maggio|giugno|luglio|agosto|settembre|ottobre|novembre|dicembre)\b", re.I,
)
_ENGLISH_QUESTION = re.compile(
    r"\b(?:what|how|show|please|production|output|sales|stocks?|inventory|inbound|outbound|purchases?|shipments?|"
    r"costs?|today|yesterday|tomorrow|days?|weeks?|months?|years?)\b", re.I,
)


def _has_period_reference(question: str) -> bool:
    return bool(_PERIOD_WORDS.search(question) or _MONTH_NAME.search(question)
                or blacklake_ask.has_written_date(question))


def _question_locale(question: str, fallback: str) -> str:
    if re.search(r"[\u3400-\u9fff]", question):
        return "zh-CN"
    if _ITALIAN_QUESTION.search(question):
        return "it-IT"
    if _ENGLISH_QUESTION.search(question):
        return "en-US"
    return fallback


def _generic_period_is_bounded(question: str, scope: dict) -> bool:
    """Check the period used by business asks that have no Blacklake metric rule."""
    if scope["period_type"] != "all":
        return True
    if native_period.has_foreign_period(question) and not native_period.business_objects(question):
        # Generic Blacklake questions do not have a verified metric/date
        # binding. Keep the configured-source clarification for these forms.
        return False
    window, error = native_period.resolve(question, scope, exact_ranges=True)
    if error:
        return False
    resolved, error = conversation.resolve_period(native_period.strip(question, exact_ranges=True), window)
    if error:
        return False
    resolved, error = native_period.finish(question, window, resolved)
    return not error and (resolved["period_type"] != "all" or native_period.window_of(resolved) is not None)


def _unconsumed_period(question, bounded):
    consumed = native_period.calendar_spans(question) + native_period.relative_spans(question)
    for pattern in (blacklake_ask.CHINESE_EXACT_DAY_RANGE, blacklake_ask.CHINESE_EXACT_DAY, _ISO_DATE):
        consumed.extend(match.span() for match in pattern.finditer(question))
    return native_period.unconsumed_period(question, consumed, bounded=bounded)


@dataclass
class Answer:
    scope: dict
    period: dict
    text: str
    status: str = "answered"
    subjects: list | None = None
    subject_label: str | None = None
    source_label: str = snapshots.SOURCE_LABEL
    charts: list = field(default_factory=list)
    catalog_charts: list = field(default_factory=list)
    planner_mode: dict | None = None
    period_error: str | None = None
    subject_pending: bool = False


def _foreign_production_period(question: str) -> str | None:
    sentence = " ".join(question.strip().rstrip("?! .").split())
    match = _FOREIGN_TOTAL.fullmatch(sentence)
    if match:
        suffix = match[1] or ""
        # Detect written dates before classifying the connector. An unknown
        # connector must reach clarification, or the generic planner can read all history.
        if not suffix or blacklake_ask.has_written_date(suffix) or (
            _FOREIGN_TIME_START.match(suffix) and _FOREIGN_TIME.search(suffix)
        ):
            return suffix
    match = _FOREIGN_DATED_TOTAL.fullmatch(sentence)
    if match and blacklake_ask.has_written_date(match[1]):
        return match[1]
    return None


def _metric(question: str) -> str | None:
    """Keyword route, the FALLBACK only (B130-R2): it never runs ahead of the decision model.

    ``answer()`` consults it only when the decision model gave no usable decision. With the model
    available, yield / cost / defects / by-process / daily-trend / ranking / work-order questions in
    every language reach the same catalogue chart through the model's pick.
    """
    if conversation.is_joint_intent(question):
        return "joint" if re.search(r"生产|产量|工单|出成率", question) else None
    if re.search(r"应收|应付|利润|营收|收入|毛利|销售|库存|采购", question):
        return None
    report = blacklake_ask.recognize(question)
    if report and report.kind != "cost":
        return "report"
    if "成本" in question:
        return "cost"
    if "工单" in question:
        return "orders"
    if "出成率" in question:
        return "yield"
    return _production_fallback(question)


def _production_fallback(question: str) -> str | None:
    if re.search(r"产量|产出|成品入库|良品量|不良数量", question) or _foreign_production_period(question) is not None:
        return "production"
    return None


def _period_metadata(scope: dict, label: str, start: date | None = None, end: date | None = None) -> dict:
    return {
        "label": label, "year": scope["year"], "periodType": scope["period_type"],
        "startMonth": scope["start_month"], "endMonth": scope["end_month"],
        "startDate": start.isoformat() if start else None, "endDate": end.isoformat() if end else None,
    }


@dataclass(frozen=True)
class PlannedPeriod:
    start: date
    end: date
    label: str

    def as_dict(self):
        return {"start": self.start.isoformat(), "end": self.end.isoformat(), "label": self.label}


def _validated_periods(raw) -> list[PlannedPeriod]:
    if not isinstance(raw, list):
        raise ValueError("periods must be an array")
    periods = []
    for item in raw:
        if not isinstance(item, dict) or set(item) != {"start", "end", "label"}:
            raise ValueError("invalid period shape")
        if not all(isinstance(value, str) for value in item.values()) or not item["label"].strip():
            raise ValueError("invalid period field")
        start, end = date.fromisoformat(item["start"]), date.fromisoformat(item["end"])
        if start.isoformat() != item["start"] or end.isoformat() != item["end"]:
            raise ValueError("dates must use YYYY-MM-DD")
        if not (2000 <= start.year <= end.year <= 2100 and 0 <= (end - start).days < 366):
            raise ValueError("invalid period bounds")
        periods.append(PlannedPeriod(start, end, item["label"].strip()))
    return periods


def _resolved_period(scope, window, periods, tr):
    if periods:
        start, end = periods[0].start, periods[0].end
    elif window:
        start, end = map(date.fromisoformat, window)
    else:
        start, end = dates(SimpleNamespace(**scope))
    scope = dict(scope)
    if periods:
        scope.update(year=start.year, period_type="all", start_month=1, end_month=12)
    scope.pop("blacklakeDates", None)
    scope.pop(native_period.WINDOW_KEY, None)
    if start and end:
        scope["blacklakeDates"] = [start.isoformat(), end.isoformat()]
        label = tr(f"{start} 至 {end}", f"{start} to {end}", f"Dal {start} al {end}")
    else:
        label = tr("全部历史", "All available records", "Tutte le registrazioni disponibili")
    period = _period_metadata(scope, label, start, end)
    if periods:
        period.update(periods=[periods[0].as_dict()], year=start.year,
                      periodType="month_range" if start.year == end.year else "date_range",
                      startMonth=start.month, endMonth=end.month)
    return scope, period, start, end


def _relative_window(question, scope, today):
    # A complete single relative period can supersede the all-history scope.
    remainder = native_period.strip(question)
    if (native_period.calendar_spans(remainder) or blacklake_ask.has_written_date(remainder)
            or _unconsumed_period(question, bounded=True)):
        return None
    resolved, error = native_period.resolve(question, native_period.clear(scope), today=today)
    return resolved if not error and native_period.window_of(resolved) else None


def _period(
    request, scope: dict, pending_period: str | None, question: str, tr, *,
    production: bool = False, today: date | None = None,
) -> tuple[dict, dict, date | None, date | None]:
    choose_period = tr("请明确一个日期范围", "Please specify one date range", "Indica un solo intervallo di date")
    foreign = _foreign_production_period(question) if production else None
    if production and foreign is None and pending_period and (
        _FOREIGN_TIME.search(question) or (question.isascii() and blacklake_ask.has_written_date(question))
    ):
        foreign = " ".join(question.strip().rstrip("?! .").split())
    recent_days = []
    foreign_month = False
    if foreign:
        phrase = _FOREIGN_DATE_PREFIX.sub("", foreign) if blacklake_ask.has_written_date(foreign) else foreign
        phrase = _FOREIGN_PERIOD_PREFIX.sub("", phrase)
        token = relative_period.FOREIGN_PERIOD_WORDS.get(phrase.lower())
        recent = relative_period.FOREIGN_RECENT.fullmatch(phrase)
        foreign_month = token in _FOREIGN_MONTHS
        if token and (_DAYS.fullmatch(token) or foreign_month):
            question = token
        elif recent:
            recent_days = [int(recent[1] or recent[2])]
            question = ""
        elif _FOREIGN_ISO_RANGE.fullmatch(phrase.lower()):
            question = phrase
        else:
            raise ValueError(tr(
                "请改用上周、本周、过去7天或 YYYY-MM-DD 日期范围提问",
                "Please use last week, this week, the past 7 days or a YYYY-MM-DD date range",
                "Usa la settimana scorsa, questa settimana, gli ultimi 7 giorni o un intervallo di date YYYY-MM-DD",
            ))
    chinese_ranges = list(blacklake_ask.CHINESE_EXACT_DAY_RANGE.finditer(question))
    remaining = blacklake_ask.CHINESE_EXACT_DAY_RANGE.sub(" ", question)
    chinese_days = blacklake_ask.CHINESE_EXACT_DAY.findall(remaining)
    remaining = blacklake_ask.CHINESE_EXACT_DAY.sub(" ", remaining)
    if production:
        recent_days.extend(7 for _ in _ROLLING_WEEK.finditer(remaining))
        remaining = _ROLLING_WEEK.sub(" ", remaining)
    if _UNSUPPORTED_DATE.search(remaining) or blacklake_ask.has_day_range(_ISO_DATE.sub(" ", remaining)):
        raise ValueError(tr("请用上周、本周或 YYYY-MM-DD 日期范围提问",
                            "Ask about last week, this week or a YYYY-MM-DD date range",
                            "Indica la settimana scorsa, questa settimana o un intervallo di date YYYY-MM-DD"))
    requested_today = today
    today = today or snapshots.business_today()
    short = _DAYS.findall(remaining)
    iso = _ISO_DATE.findall(remaining)
    natural_scope, error = conversation.resolve_period(remaining, scope, today=requested_today)
    if error:
        raise ValueError(tr(error, choose_period, choose_period))
    day_periods = len(short) + len(chinese_ranges) + len(chinese_days) + bool(iso) + len(recent_days)
    native_window = None
    if not day_periods and natural_scope == scope and not foreign_month:
        native_scope, native_error = native_period.resolve(remaining, scope, today=today)
        if not native_error and native_period.has_token(remaining):
            native_window = native_period.window_of(native_scope)
    if day_periods > 1 or len(iso) > 2 or (day_periods and natural_scope != scope):
        raise ValueError(tr("问题包含多个期间，请明确一个日期范围",
                            f"The question includes multiple periods. {choose_period}",
                            f"La domanda include più periodi. {choose_period}"))
    explicit = request.period_type is not None or any(
        value is not None for value in (request.year, request.start_month, request.end_month)
    )
    if pending_period and not (day_periods or native_window or explicit or foreign_month or natural_scope != scope):
        raise ValueError(choose_period)
    if iso or chinese_ranges or chinese_days:
        try:
            if chinese_ranges:
                start, end = blacklake_ask.chinese_exact_day_bounds(chinese_ranges[0], scope["year"])
            elif chinese_days:
                start = end = date(*map(int, chinese_days[0]))
                if not 2000 <= start.year <= 2100:
                    raise ValueError("day outside supported years")
            else:
                start, end = date.fromisoformat(iso[0]), date.fromisoformat(iso[-1])
        except ValueError as exc:
            raise ValueError(tr("日期无效，请输入实际存在的 YYYY-MM-DD 日期",
                                "The date is invalid. Enter a valid date in YYYY-MM-DD format",
                                "La data non è valida. Inserisci una data valida nel formato YYYY-MM-DD")) from exc
    elif recent_days:
        try:
            start, end = relative_period.rolling_day_bounds(recent_days[0], today)
        except ValueError as exc:
            raise ValueError(tr("近期范围需在 1 至 366 天之间", "Use a range of 1 to 366 days",
                                "Indica un intervallo da 1 a 366 giorni")) from exc
    elif short:
        token = short[0]
        if token in _LAST_WEEK or token in _THIS_WEEK:
            start, end = relative_period.week_bounds(token, today)
        else:
            start = end = today - timedelta(days={"今天": 0, "昨天": 1, "昨日": 1, "前天": 2}[token])
    elif native_window:
        start, end = native_window
    elif scope.get("blacklakeDates") and natural_scope == scope and not explicit and not foreign_month:
        start, end = (date.fromisoformat(value) for value in scope["blacklakeDates"])
    else:
        start, end = dates(SimpleNamespace(**natural_scope))

    if explicit and request.period_type != "all":
        explicit_start, explicit_end = dates(SimpleNamespace(**scope))
        if (start, end) != (explicit_start, explicit_end) and (
            explicit_start is None or start is None or end is None or not explicit_start <= start <= end <= explicit_end
        ):
            raise ValueError(tr("问题中的日期与所选期间不一致，请只指定一个期间",
                                f"The dates in the question differ from the selected period. {choose_period}",
                                f"Le date della domanda non coincidono con il periodo selezionato. {choose_period}"))
    if start and end and start > end:
        raise ValueError(tr("开始日期不能晚于结束日期", "The start date must be on or before the end date",
                            "La data di inizio deve precedere o coincidere con la data di fine"))
    resolved = dict(natural_scope)
    resolved.pop("blacklakeDates", None)
    if start and end:
        resolved["blacklakeDates"] = [start.isoformat(), end.isoformat()]
        label = tr(f"{start} 至 {end}", f"{start} to {end}", f"Dal {start} al {end}")
    else:
        label = tr("全部历史", "All available records", "Tutte le registrazioni disponibili")
    period = _period_metadata(resolved, label, start, end)
    if (foreign is not None or recent_days or native_window) and start and end:
        if start.year == end.year:
            period.update(year=start.year, periodType="month_range", startMonth=start.month, endMonth=end.month)
        elif foreign is not None:
            period.update(year=start.year, periodType="date_range", startMonth=start.month, endMonth=end.month)
    return resolved, period, start, end


def _provenance(collected, stale: bool, tr) -> str:
    if not collected:
        return tr(" 来源：黑湖，快照尚未同步。", " Source: Blacklake. The snapshot has not synced yet.",
                  " Fonte: Blacklake. Lo snapshot non è ancora stato sincronizzato.")
    freshness = tr("数据未更新 · ", "Data is out of date · ", "Dati non aggiornati · ") if stale else ""
    timestamp = snapshots.collected_label(collected, timezone_label=tr("北京时间", "Beijing time", "ora di Pechino"))
    return tr(f" 来源：黑湖 · {freshness}采集于 {timestamp}。",
              f" Source: Blacklake · {freshness}Collected at {timestamp}.",
              f" Fonte: Blacklake · {freshness}Rilevazione del {timestamp}.")


def _products(rows) -> list[dict]:
    products = {}
    for row in rows:
        code = row["product_code"]
        if code and code not in products:
            name = row["product_name"] or code
            products[code] = {
                "id": engine._subject_id("id", f"blacklake:{code}"),
                "label": f"{name} · {code}" if name != code else code, "sku": code,
            }
    return list(products.values())


def _production_answer(rows, question: str, tr, *, localized_period=None, locale="zh-CN") -> str | None:
    by_product = bool(re.search(r"各产品|每种|每个产品|按产品|产品.*(?:产量|产出)|产品排行|产品排名", question))
    unit_match = blacklake_ask._UNIT_SCOPE.search(question)
    unit_scope = blacklake_ask._unit(unit_match[1]) if unit_match else ""
    metric = "defect_rate" if "不良率" in question else "defects" if "不良" in question else "good"
    stages = (metric == "defects" or bool(re.search(r"工序|各道|每道", question))) and snapshots.FINISHED_PROCESS not in question
    return production_totals(rows, tr, stages=stages, by_product=by_product, unit_scope=unit_scope, metric=metric,
                             localized_period=localized_period, locale=locale)


def production_totals(rows, tr, *, stages: bool, by_product: bool = False, unit_scope: str = "", metric: str = "good",
                      localized_period=None, locale="zh-CN") -> str | None:
    """Totals per (stage, product, unit). Structured entry for callers that already know the metric (B476)."""
    totals = defaultdict(lambda: [Decimal(0), Decimal(0)])
    for row in rows:
        if not stages and row["process_name"] != snapshots.FINISHED_PROCESS:
            continue
        unit = row["unit"]
        if not unit or (unit_scope and blacklake_ask._unit(unit) != unit_scope):
            continue
        product = row["product_name"] or row["product_code"]
        if product and row["product_code"] and row["product_code"] != product:
            product = f"{product} · {row['product_code']}"
        label = ((row["process_name"] or "") if stages else "", (product or "") if by_product else "")
        total = totals[label, unit]
        total[0] += row["good_qty"]
        total[1] += row["defect_qty"]
    if not totals:
        return None
    if len(totals) > 100:
        raise ValueError("产品和单位分组超过100项，请缩小日期或指定产品")
    values = []
    nonzero_stages = {stage for ((stage, _), _), (_, defects) in totals.items() if defects != 0}
    zero_stages = set()
    for ((stage, product), unit), (good, defects) in sorted(totals.items()):
        if metric == "defects" and stages and not by_product and defects == 0:
            if stage not in nonzero_stages:
                zero_stages.add(stage)
            continue
        if stage in blacklake_ask.STAGE_LABELS:
            stage = tr(*blacklake_ask.STAGE_LABELS[stage])
        label = " / ".join(filter(None, (stage, product)))
        if metric == "defect_rate":
            rate = snapshots.defect_rate(good, defects)
            value = f"{rate:.2f}%" if rate is not None else tr("无记录", "no records", "nessuna registrazione")
            label = tr(f"{label}（{unit}）", f"{label} ({unit})", f"{label} ({unit})")
        else:
            amount = defects if metric == "defects" else good
            display_unit = unit
            if localized_period and locale != "zh-CN":
                display_unit = "kg" if unit.casefold() == "kg" else blacklake_ask.unit_label(unit, locale, amount == 1)
            number = f"{amount.normalize():f}"
            if localized_period and locale == "it-IT":
                number = number.replace(".", ",")
            value = f"{number} {display_unit}"
        values.append(f"{label} {value}".strip())
    if localized_period and locale != "zh-CN":
        start, end = localized_period["startDate"], localized_period["endDate"]
        quantities = ", ".join(values)
        period_en, period_it = ("across all available records", "in tutte le registrazioni disponibili")
        if start and start == end:
            period_en, period_it = f"on {start}", f"il {start}"
        elif start and end:
            period_en, period_it = f"from {start} to {end}", f"dal {start} al {end}"
        return tr("", f"Finished goods received: {quantities} of good product {period_en}.",
                  f"Prodotti finiti conformi ricevuti: {quantities} {period_it}.")
    metric_label = tr(*blacklake_ask.METRIC_LABELS[metric])
    heading = tr(f"按工序分别统计{metric_label}", f"{metric_label.capitalize()} by production stage",
                 f"{metric_label.capitalize()} per fase di produzione") if stages else tr(
        f"成品入库{metric_label}", f"{metric_label.capitalize()} at finished goods receipt",
        f"{metric_label.capitalize()} al carico dei prodotti finiti")
    if zero_stages:
        count = len(zero_stages)
        if not values:
            return tr(f"有报工记录的 {count} 道工序均未记录到不良。",
                      f"No defects were recorded in any of the {count} reported stages.",
                      f"Nessuna non conformità registrata nelle {count} fasi con dati.")
        values.append(tr(f"其余 {count} 道工序为 0", f"{count} other stages are zero", f"altre {count} fasi sono a zero"))
    return heading + tr("：", ": ", ": ") + tr("；", "; ", "; ").join(values) + tr("。", ".", ".")


def _cost_answer(rows, question: str, tr) -> str | None:
    if not rows:
        return None
    currency = tr("元", "CNY", "CNY")
    if "单位成本" in question:
        groups = defaultdict(list)
        if any(not row["output_unit"] or row["output_qty"] is None or row["total_cost"] is None for row in rows):
            return tr("工单缺少产出单位、产出量或总成本，无法完整计算单位成本。",
                      "Work orders have missing output units, quantities or total costs; unit cost cannot be calculated completely.",
                      "Dati di produzione o costo totale mancanti: impossibile calcolare il costo unitario completo.")
        for row in rows:
            groups[row["output_unit"]].append((row["output_qty"], row["total_cost"]))
        if not groups:
            return None
        if any(sum(qty for qty, _ in entries) <= 0 for entries in groups.values()):
            return tr("工单产出总量不大于零，无法计算单位成本。", "Total output is not positive; unit cost cannot be calculated.",
                      "La produzione totale non è positiva: impossibile calcolare il costo unitario.")
        values = [f"{sum(cost for _, cost in entries) / sum(qty for qty, _ in entries):.4f} {currency}/{unit}"
                  for unit, entries in sorted(groups.items())]
        amounts = tr("；", "; ", "; ").join(values)
        reversals = sum(1 for row in rows if row["material_cost"] is not None and row["material_cost"] < 0)
        return tr(f"工单单位成本：{amounts}。按全部工单总成本除以产出量，不含制费。含 {reversals} 张黑湖冲销工单（负材料成本）。",
                  f"Work order unit cost: {amounts}. Total cost divided by output, excluding overhead; includes {reversals} Blacklake reversal orders with negative material cost.",
                  f"Costo unitario: {amounts}. Costo totale diviso produzione, escluse spese generali; include {reversals} ordini di storno con costo materiali negativo.")
    column = "material_cost" if re.search(r"材料成本|原料成本", question) else (
        "labor_cost" if "人工成本" in question else "total_cost"
    )
    values = [row[column] for row in rows if row[column] is not None]
    if not values:
        return None
    label = tr(*{
        "material_cost": ("材料成本", "Material cost", "Costo dei materiali"),
        "labor_cost": ("人工成本", "Labor cost", "Costo della manodopera"),
        "total_cost": ("工单总成本", "Total work order cost", "Costo totale degli ordini di produzione"),
    }[column])
    total = f"{label} {sum(values):.2f} {currency}"
    return tr(f"{total}（按有记录的工单计算净额，计入负金额，不含制费）。",
              f"{total} (net of recorded negative amounts, excluding manufacturing overhead).",
              f"{total} (al netto degli importi negativi registrati, spese generali di produzione escluse).")


def _report_answer(question, scope, period, snapshot, rows, product, locale, *, intent=None, overall=None):
    """intent/overall given = structured call (B476): the metric comes from the caller, not from reading the question."""
    intent = intent or blacklake_ask.recognize(question)
    label = blacklake_ask.period_name(period, locale, exact_dates=True)
    stages = {row["process_name"] for row in rows}
    limited = blacklake_ask.limited_answer(intent, label, stages, product, locale)
    if limited or not rows:
        return limited, [], []
    dataset = blacklake_production.dataset_for(snapshot, rows)
    candidates, _ = engine.build([dataset], SimpleNamespace(**scope), False)
    selected_ids = set(intent.select(conversation.semantic_catalog(candidates)))
    selected = [row for row in candidates if row["id"] in selected_ids]
    result = blacklake_ask.render(question, intent, selected, candidates, label, locale, overall=overall)
    charts = selected if intent.metric in {"good", "defects"} and intent.kind != "compare" else []
    return result, charts, candidates


def _point_period(scope, day):
    scope = {**scope, "year": day.year, "period_type": "month_range", "start_month": day.month,
             "end_month": day.month, native_period.WINDOW_KEY: [day.isoformat(), day.isoformat()]}
    period = _period_metadata(scope, day.isoformat(), day, day)
    period["periodType"] = "date_range"
    return scope, period


async def _answer_point(factory_id, scope, period, point, tr, respond):
    day = point.date
    start, end = point.comparison_start or day, point.comparison_end or day
    data = await snapshots.load_external_production(factory_id, start, end, configured_source=True)
    totals = defaultdict(lambda: (Decimal(0), Decimal(0)))
    for row in data.rows if data else ():
        if row["process_name"] == point.process and row["unit"] == point.unit and start <= row["report_date"] <= end:
            good, defect = totals[row["report_date"]]
            totals[row["report_date"]] = good + row["good_qty"], defect + row["defect_qty"]

    is_rate = point.metric == "defect_rate"
    readings = {when: snapshots.defect_rate(good, defect) if is_rate else good
                for when, (good, defect) in totals.items()}
    value = readings.pop(day, None)
    provenance = _provenance(data.collected_at if data else None, bool(data and data.stale), tr)
    if value is None:
        missing = tr("没有与所选图表点匹配的黑湖记录。", "No Blacklake records match the selected point.",
                     "Nessun record Blacklake corrisponde al punto selezionato.")
        return respond(scope, period, f"{day} · {point.process} · {point.unit}. {missing}{provenance}", "unavailable")

    def number(amount):
        return f"{amount:,.2f}".rstrip("0").rstrip(".")

    unit = "%" if is_rate else f" {point.unit}"
    shown = f"{number(value)}{unit}"
    good, defect = totals[day]
    if is_rate:
        basis = f"{number(defect)} / ({number(good)} + {number(defect)}) × 100%"
        explanation = tr(f"报工不良率 {shown}（不良数 ÷ 合格与不良合计，即 {basis}）。",
                         f"Reported defect rate {shown} (defects divided by all reported units, {basis}).",
                         f"Tasso di difettosità dichiarato {shown} (scarti divisi per il totale, {basis}).")
    else:
        explanation = tr(f"良品量 {shown}（合计当天报工记录的合格数）。",
                         f"Good quantity {shown} (sum of good quantities reported that day).",
                         f"Quantità conforme {shown} (somma delle quantità conformi registrate nel giorno).")
    if abs(value - point.value) >= Decimal("0.005"):
        chart_value = f"{number(point.value)}{unit}"
        explanation += tr(f" 图表点显示 {chart_value}，与当前快照不同，请刷新图表核对。",
                          f" The chart shows {chart_value}, which differs from the current snapshot. Refresh the chart to check.",
                          f" Il grafico mostra {chart_value}, diverso dai dati correnti. Aggiorna il grafico per verificare.")

    others = {when: reading for when, reading in readings.items() if reading is not None}
    if others:
        low_day = min(others, key=others.__getitem__)
        high_day = max(others, key=others.__getitem__)
        low = f"{number(others[low_day])}{unit} ({low_day})"
        high = f"{number(others[high_day])}{unit} ({high_day})"
        comparison = tr(f" 同一图表期间的其他 {len(others)} 天，最低 {low}，最高 {high}。",
                        f" Across {len(others)} other days in the chart period, the low was {low} and the high was {high}.",
                        f" Negli altri {len(others)} giorni del periodo, il minimo era {low} e il massimo {high}.")
    else:
        comparison = tr(" 没有可比日期。", " No comparable dates are available.", " Non ci sono date confrontabili.")
    limits = tr(" 报工记录无法确认是否异常，也无法确认异常原因。",
                " Production reports alone cannot establish an anomaly or its cause.",
                " I soli rapporti di produzione non permettono di stabilire se vi sia un'anomalia o quale ne sia la causa.")
    return respond(scope, period, f"{day} · {point.process} · {point.unit}：{explanation}{comparison}{limits}{provenance}")


def cost_denied_message(tr) -> str:
    """The permission wording shared by the keyword fallback and the model-routed (generic) path."""
    return tr("来源：黑湖。当前身份没有黑湖工单成本查看权限。",
              "Source: Blacklake. Your role does not have access to work order costs.",
              "Fonte: Blacklake. Il tuo ruolo non consente di consultare i costi degli ordini di produzione.")


async def answer(
    request, http_request, factory_id: str, scope: dict, source: str, *, require_subject: bool = False,
    pending_period: str | None = None, scope_error: str | None = None, history=(),
) -> Answer | None:
    if source != "business":
        return None
    point = getattr(request, "point_focus", None)
    metric_question = request.question
    metric = None  # B130-R2: no keyword route before the decision model; see _metric()
    was_blacklake = scope.get("configuredExternalSource") == "blacklake"
    source_pending = scope.get("configuredExternalSource") == "unverified"
    retry = request.question.strip() in {"重试", "重新查询"}
    reuse_question = require_subject or pending_period or source_pending or (was_blacklake and retry)
    if not point and not metric and reuse_question and not conversation.is_cancel(request.question):
        # A pending turn re-runs the question an earlier keyword-fallback answer left open; its route
        # was already fixed then, so it is read back from that stored question, not from the new sentence.
        metric_question = scope.get("blacklakePendingQuestion", "")
        metric = _metric(metric_question)
    from fastapi import HTTPException
    from smartbi_compat._rbac_role import ANALYTICS_READ_ROLES

    locale = request_ai_locale(http_request)
    tr = partial(blacklake_ask.localized_text, locale)
    respond = partial(Answer, source_label=tr(snapshots.SOURCE_LABEL, "Blacklake", "Blacklake"))
    stop = tr("。", ".", ".")
    period = _period_metadata(scope, tr("日期待确认", "Dates to confirm", "Date da confermare"))
    if point:
        scope, period = _point_period(scope, point.date)
    try:
        configured = await configured_source.is_blacklake(http_request, factory_id)
    except Exception:
        # The decision model has not run yet, so the keyword route is used here only to judge whether this is a
        # Blacklake question at all (never to choose a tool); otherwise a probe failure would hand a Blacklake
        # question to the generic source (B130-R3).
        if not (point or metric or _metric(request.question) or was_blacklake or source_pending
                or _has_period_reference(request.question)):
            return None
        logger.warning("Could not verify production source for %s", factory_id, exc_info=True)
        detail = tr("暂时无法核实本厂生产数据来源，请重试。", "Could not verify this factory's production source. Please try again.",
                    "Al momento non è possibile verificare la fonte dei dati di produzione della fabbrica. Riprova.")
        retry_scope = {**scope, "blacklakePendingQuestion": metric_question}
        if not was_blacklake:
            retry_scope["configuredExternalSource"] = "unverified"
        return respond(retry_scope, period, detail, "unavailable",
                       source_label=tr("生产来源待核实", "Production source unverified", "Fonte di produzione da verificare"),
                       period_error=pending_period, subject_pending=require_subject)
    if not configured:
        if point or was_blacklake or source_pending:
            message = tr("本厂当前未启用黑湖生产来源。请新开分析查询当前业务数据。",
                         "This factory does not currently use Blacklake as a production source. Start a new analysis to see current business data.",
                         "Questa fabbrica attualmente non usa Blacklake come fonte di produzione. Avvia una nuova analisi per vedere i dati aziendali correnti.")
            return respond(scope, period, message, "unavailable")
        return None
    if getattr(http_request.state, "role", None) not in ANALYTICS_READ_ROLES:
        raise HTTPException(403, tr("当前身份没有经营分析查看权限", "Your role does not have access to business analytics",
                                    "Il tuo ruolo non consente l'accesso all'analisi aziendale"))

    def ask_for_period(result_scope, phrase=None, *, invalid=False):
        wording_locale = _question_locale(request.question, locale)
        localize = partial(blacklake_ask.localized_text, wording_locale)
        prompt = localize(
            "请换一种日期说法，例如上周、本月，或用 YYYY-MM-DD 写一个日期或日期范围",
            "Please rephrase the period using last week, this month, or a date or range in YYYY-MM-DD format",
            "Usa un periodo più preciso, ad esempio la settimana scorsa, questo mese o una data nel formato YYYY-MM-DD",
        )
        if phrase:
            prompt += localize(f"。未识别的期间「{phrase}」", f'. Unrecognized period “{phrase}”',
                               f". Periodo non riconosciuto «{phrase}»")
        if invalid:
            prompt = localize(
                "日期无效。请按起止顺序填写 2000 至 2100 年内的日期，每段最多 366 天。 ",
                "Invalid dates. Use chronological dates from 2000 through 2100, up to 366 days per period. ",
                "Date non valide. Usa date in ordine cronologico dal 2000 al 2100, fino a 366 giorni per periodo. ",
            ) + prompt
        unresolved = _period_metadata(result_scope, localize("日期待确认", "Dates to confirm", "Date da confermare"))
        unresolved["periodType"] = None
        result_scope["blacklakePendingQuestion"] = metric_question or request.question
        return respond(result_scope, unresolved, prompt + localize("。", ".", "."), "clarification",
                       source_label=localize(snapshots.SOURCE_LABEL, "Blacklake", "Blacklake"),
                       period_error=prompt, subject_pending=require_subject)

    try:
        scope = {**scope, "configuredExternalSource": "blacklake"}
        if point:
            return await _answer_point(factory_id, scope, period, point, tr, respond)
        if not was_blacklake and scope.pop("analysis_subject", None):
            require_subject = True
        if scope_error:
            return ask_for_period(scope)
        period_question = metric_question if source_pending and retry else request.question
        explicit_period = any(value is not None for value in (
            request.period_type, request.year, request.start_month, request.end_month))
        current_window = None if explicit_period else scope.get("blacklakeDates") or scope.get(native_period.WINDOW_KEY)
        # A report selector can use the chart's supplied bounds directly. Keep
        # date questions and unresolved turns in the period decision path.
        use_chart_report = (
            metric == "report" and explicit_period and scope["period_type"] != "all"
            and not (pending_period or source_pending or _has_period_reference(period_question))
        )
        today = snapshots.business_today()
        selected_ids, period_mode = [], {}
        if not use_chart_report:
            selected_ids, period_mode = await conversation.plan(
                period_question, _PERIOD_CATALOG, history, factory_id=factory_id, allow_cache=False,
                period_context={"today": today.isoformat(), "referenceYear": scope["year"],
                                "currentPeriod": current_window,
                                "currentChart": {key: scope[key] for key in ("year", "period_type", "start_month", "end_month")}},
            )
        display_mode = {key: value for key, value in period_mode.items() if key != "periods"}
        if unsupported := period_mode.get("unsupported"):
            text = conversation.unsupported_scope_message(unsupported, locale, period_mode.get("unsupportedFilter", ""))
            return respond(scope, period, text, "unavailable", planner_mode=display_mode)
        decided = period_mode.get("mode") == "ai" and "periods" in period_mode
        if decided and period_mode["periods"] in ([], None) and blacklake_ask.CHINESE_EXACT_DAY.search(period_question):
            # An empty or unresolved plan cannot widen a written date to the chart's whole period.
            decided = False
        if not decided and not metric and not use_chart_report:
            # The decision model gave no usable decision: only now may the keyword route answer.
            metric = _metric(metric_question)
        relative_scope = None
        # Gate on how many periods the model gave, not on which family it picked: a
        # compare family with a single period is still a single relative window.
        if decided and scope["period_type"] == "all" and len(period_mode["periods"] or []) <= 1:
            relative_scope = _relative_window(period_question, scope, today)
        logger.info(
            "blacklake period decision: selected_ids=%s period_type=%s model_periods=%s window=%s",
            selected_ids, scope["period_type"], len(period_mode.get("periods") or []),
            (relative_scope or {}).get(native_period.WINDOW_KEY) if relative_scope else None,
        )
        if decided and period_mode["periods"] is None and relative_scope is None:
            return ask_for_period(scope)
        try:
            periods = _validated_periods(period_mode["periods"]) if decided and relative_scope is None else []
        except ValueError:
            return ask_for_period(scope, invalid=True)
        if relative_scope is not None:
            scope = relative_scope
            current_window = scope[native_period.WINDOW_KEY]
        if len(periods) > 1:
            if _COMPARE_ID not in selected_ids or metric in {"cost", "orders", "yield", "joint"}:
                text = tr("当前跨期间比较仅支持成品入库良品产量。其他指标请选择一个日期范围。",
                          "Period comparison supports finished-goods receipt quantities. Choose one date range for other metrics.",
                          "Il confronto tra periodi supporta le quantità conformi al carico. Scegli un periodo per le altre metriche.")
                return respond(scope, period, text, "clarification", period_error=text)
            readings = [
                await snapshots.load_external_production(factory_id, item.start, item.end, configured_source=True)
                for item in periods
            ]
            products = _products(row for reading in readings if reading for row in reading.rows)
            subject, error = conversation.resolve_subject(
                request.question, products, request.analysis_subject or scope.get('analysis_subject'))
            if require_subject and not subject and not error:
                error = "请先明确上一轮所需的产品"
            if error:
                scope["blacklakePendingQuestion"] = metric_question or request.question
                return respond(scope, period, error + stop, 'clarification', products, subject_pending=True)
            sku = None
            if subject:
                scope['analysis_subject'] = subject
                sku = next(item['sku'] for item in products if item['id'] == subject)
            try:
                overview = await snapshots.load_external_production_overview(factory_id)
            except Exception:
                logger.warning('Could not verify Blacklake collection coverage for %s', factory_id, exc_info=True)
                overview = None
            result, answered = blacklake_gaps.compare_output(periods, readings, overview, sku, tr)
            period = {**period, 'label': ' / '.join(f'{item.start} – {item.end}' for item in periods),
                      'periods': [item.as_dict() for item in periods]}
            scope.pop("blacklakePendingQuestion", None)
            return respond(scope, period, result, 'answered' if answered else 'unavailable', products,
                            planner_mode=display_mode)
        dated = not decided and (_has_period_reference(request.question) or blacklake_ask.has_day_range(request.question))
        unread_period = None if decided else _unconsumed_period(request.question, bounded=True)
        guard_fallback = not decided and (
            unread_period or dated and not _generic_period_is_bounded(request.question, scope)
        )
        if not metric:
            if guard_fallback:
                return ask_for_period(scope, unread_period)
            if not pending_period and not require_subject and not source_pending and not scope.get("analysis_subject"):
                # The shared planner understands open questions and follow-ups
                # from the current authorized Blacklake catalogue.  It cannot
                # carry a Blacklake product subject (the generic path would drop it
                # and report the product as unresolved), so subject-scoped turns
                # keep the scoped-conversation reply below.
                if decided:
                    resolved, _, start, end = _resolved_period(scope, current_window, periods, tr)
                    resolved.pop("blacklakeDates", None)
                    if start and end:
                        resolved[native_period.WINDOW_KEY] = [start.isoformat(), end.isoformat()]
                    http_request.state.configured_blacklake_planned_scope = resolved
                else:
                    http_request.state.configured_blacklake_date_ranges = True
                return None
            message = tr("本次对话沿用黑湖生产范围，可查询产量、工单或成本。查看其他业务数据请新开分析。",
                         "This conversation covers Blacklake production quantities, work orders and costs. Start a new analysis for other business data.",
                         "Questa conversazione riguarda quantità prodotte, ordini di produzione e costi di Blacklake. Avvia una nuova analisi per gli altri dati aziendali.")
            return respond(scope, period, message, "clarification", period_error=pending_period,
                           subject_pending=require_subject)
        try:
            if decided:
                if pending_period and not periods and not explicit_period and relative_scope is None:
                    return ask_for_period(scope)
                scope, period, start, end = _resolved_period(scope, current_window, periods, tr)
            else:
                if metric == "production" and _foreign_production_period(metric_question) is not None and (
                    blacklake_ask.has_written_date(metric_question) or blacklake_ask.has_written_date(request.question)
                ):
                    period["periodType"] = None
                scope, period, start, end = _period(request, scope, pending_period, period_question, tr,
                                                    production=metric == "production")
        except ValueError as exc:
            scope["blacklakePendingQuestion"] = metric_question
            text = f"{exc}{stop}"
            if unread_period:
                text += " " + native_period.rephrase_period(
                    unread_period, _question_locale(request.question, locale))[0]
            return respond(scope, period, text, "clarification", period_error=str(exc),
                           subject_pending=require_subject)
        if metric == "joint":
            message = tr("当前黑湖快照无法核实该联合关系。请分别查询黑湖产量、工单或成本。",
                         "The Blacklake snapshot cannot verify this relationship. Query production quantities, work orders or costs separately.",
                         "Lo snapshot di Blacklake non consente di verificare questa relazione. Consulta separatamente quantità prodotte, ordini di produzione o costi.")
            return respond(scope, period, message, "unavailable", subject_pending=require_subject)
        if metric in {"cost", "orders"}:
            from smartbi.api.factory_production_gold import _can_view_cost, process_secret
            if not _can_view_cost(getattr(http_request.state, "role", None)):
                return respond(scope, period, cost_denied_message(tr), "unavailable")
            access = await process_secret.resolve_cost_scope(http_request, factory_id, [])
            if not access.is_full:
                if access.reason == process_secret.REASON_DENIED:
                    return respond(scope, period, cost_denied_message(tr), "unavailable")
                message = tr("来源：黑湖。当前成本授权未覆盖全部黑湖工单。",
                             "Source: Blacklake. Your cost access does not cover all work orders.",
                             "Fonte: Blacklake. L'accesso ai costi non copre tutti gli ordini di produzione.")
                return respond(scope, period, message, "unavailable")

        # The parser and access checks have already handled their own outcomes.
        # Intercept only a read that would otherwise use the entire history.
        phrase = None if decided else _unconsumed_period(period_question, bounded=bool(start and end))
        if phrase or dated and period["periodType"] == "all" and start is None and end is None:
            return ask_for_period(scope, phrase)
        if metric in {"production", "report", "yield"}:
            data = await snapshots.load_external_production(factory_id, start, end, configured_source=True)
            rows = data.rows if data else []
            collected = data.collected_at if data else None
            stale = bool(data and data.stale)
        else:
            data = await snapshots.load_external_cost(factory_id, start, end, configured_source=True)
            rows = data.work_orders if data else []
            collected = data.snapshots.get("project_cost") if data else None
            stale = bool(collected and datetime.now(timezone.utc) - collected > timedelta(hours=36))

        products = _products(rows)
        explicit = request.analysis_subject
        subject, error = conversation.resolve_subject(request.question, products, explicit,
                                                       defer_bare=metric in {"cost", "orders"})
        if not subject and not error and scope.get("analysis_subject"):
            explicit = scope["analysis_subject"]
            subject, error = conversation.resolve_subject(request.question, products, explicit)
        if require_subject and not subject and not error:
            error = "请先明确上一轮所需的产品"
        explicit_code = blacklake_ask.explicit_code(request.question)
        absent_code = bool(error == "问题中的产品不在当前工厂授权数据目录中" and not explicit and explicit_code)
        if error and (rows or require_subject) and not absent_code and not explicit:
            scope["blacklakePendingQuestion"] = metric_question
            if error == "问题中的产品不在当前工厂授权数据目录中":
                message = tr("所选期间的黑湖快照中无法核实该产品，请确认产品名称或 SKU。",
                             "The Blacklake snapshot for this period could not verify the product. Confirm its name or SKU.",
                             "Lo snapshot di Blacklake per questo periodo non consente di verificare il prodotto. Conferma il nome o lo SKU.")
            else:
                message = tr(error + stop, "Select one authorized product by name or SKU.",
                             "Seleziona un solo prodotto autorizzato per nome o SKU.")
            return respond(scope, period, message + _provenance(collected, stale, tr), "clarification", products,
                           subject_pending=True)
        scope.pop("blacklakePendingQuestion", None)
        selected = next((item for item in products if item["id"] == subject), None)
        if selected:
            rows = [row for row in rows if row["product_code"] == selected["sku"]]
            scope["analysis_subject"] = subject
        elif error:
            rows = []
            if explicit:
                scope["analysis_subject"] = explicit

        charts, catalog = [], []
        localized_period = None
        result = unanswered = None
        if metric == "production":
            if locale != "zh-CN" and _foreign_production_period(metric_question) is not None:
                localized_period = period
            result = _production_answer(rows, metric_question, tr, localized_period=localized_period, locale=locale)
        elif metric == "report":
            product_code = selected["sku"] if selected else explicit_code
            intent = blacklake_ask.recognize(metric_question)
            # Same reading and permission as the cost page; None = no Blacklake cost source.
            reading = (await blacklake_yield.read(http_request, factory_id, start, end, configured_source=True)
                       if intent and intent.kind == "yield" else None)
            if isinstance(reading, blacklake_yield.Denied):
                unanswered = blacklake_yield.denied_text(reading, locale)
            elif reading is not None:
                collected, stale = blacklake_yield.collected_at(reading), reading["stale"]
                if (selected or not error and not explicit_code) and blacklake_yield.names_another_product(
                        reading, request.question, selected):
                    scope["blacklakePendingQuestion"] = metric_question
                    return respond(scope, period, blacklake_yield.name_product_text(locale)
                                   + _provenance(collected, stale, tr), "clarification", products, subject_pending=True)
                if not selected and (error or explicit_code):
                    unanswered = blacklake_yield.no_product_text(
                        blacklake_ask.period_name(period, locale, exact_dates=True), locale)
                else:
                    text, answered = blacklake_yield.answer(
                        reading, blacklake_ask.period_name(period, locale, exact_dates=True), selected, locale)
                    result, unanswered = (text, None) if answered else (None, text)
            else:
                result, charts, catalog = _report_answer(metric_question, scope, period, data, rows,
                                                         product_code, locale)
        elif metric in {"cost", "orders"}:
            if rows:
                dataset = blacklake_cost.dataset_for(rows, collected)
                catalog, _ = engine.build([dataset], SimpleNamespace(**scope), True)
                semantic = conversation.semantic_catalog(catalog)
                product_scope = 'selected product' if selected else 'all products'
                planning_catalog = [{**item, 'productScope': product_scope} for item in semantic]
                ids, mode = await conversation.plan(
                    request.question, planning_catalog, history, factory_id=factory_id,
                    authorized_subjects=products, authorized_recommendations=catalog, allow_cache=False,
                )
                # B064: year-on-year is computed only on the native route; this
                # catalogue answers one period, so it must not pass a plain total off as one,
                # and must not claim "no records" either (B064-R2, review P2-b).
                if mode.get('comparison'):
                    return respond(scope, period, tr(
                        "黑湖目录暂不支持同比，本问题未计算同比；可分别查询本期和去年同期。",
                        "Year-on-year is not supported for the Blacklake catalogue; ask for each period separately.",
                        "Il confronto anno su anno non è supportato per il catalogo Blacklake; "
                        "chiedi i due periodi separatamente."), 'unavailable', products,
                        selected['label'] if selected else None, planner_mode=mode)
                if mode.get('mode') == 'ai' and ids:
                    by_id = conversation._catalog_by_id(catalog)
                    # One analysis exists once per unit; answer with every unit, not the one the planner named.
                    ids, omitted_units = conversation.unit_partitions(ids, catalog)
                    charts = [by_id[item] for item in ids]
                    facts = conversation.facts_for(charts)
                    limits = [*omitted_units, *conversation.limitations_for(charts, semantic, request.question)]
                    text = conversation.render_answer(request.question, charts, facts, limits, locale=locale)
                    total_family = 'blacklake-cost.work-order-total.total'
                    families = {item['analysis']['familyId'] for item in catalog}
                    if (len(charts) == 1 and charts[0]['analysis']['familyId'] == total_family
                            and not (families & {'blacklake-cost.work-order-total.product', 'blacklake-cost.work-order-total.trend'})):
                        text = tr('只能给合计：', 'Only a total is available: ', 'È disponibile solo il totale: ') + text
                    text = period['label'] + tr('：', ': ', ': ') + text
                    text += _provenance(collected, stale, tr)
                    return respond(scope, period, text, 'answered', products, selected['label'] if selected else None,
                                   charts=charts, catalog_charts=catalog, planner_mode=mode)
        elif metric == "yield":
            # Per-stage yield or "input quantity" wording: only whole work orders have a yield.
            result = blacklake_yield.by_stage_text(locale)
        label = selected["label"] if selected else None
        prefix = f"{period['label']}{f' · {label}' if label else ''}" + tr("：", ": ", ": ")
        if localized_period and result:
            prefix = f"{label} · " if label else ""
        missing = tr("期间没有可用于回答本问题的黑湖记录。",
                     "Blacklake has no records that can answer this question for the selected period.",
                     "Blacklake non dispone di registrazioni per rispondere a questa domanda nel periodo selezionato.")
        if metric == "report":
            prefix = ""
            missing = unanswered or blacklake_ask.no_data_answer(
                blacklake_ask.period_name(period, locale, exact_dates=True), locale)
        coverage = await blacklake_gaps.coverage_notice(factory_id, start, end, tr) if start and end else ''
        if not result and not rows and metric in {"production", "report"}:
            warning = blacklake_gaps.missing_is_not_zero(tr)
            if warning not in coverage:
                missing += " " + warning
        return respond(scope, period, prefix + (result or missing) + _provenance(collected, stale, tr) + coverage,
                       "answered" if result else "unavailable", products, label, charts=charts, catalog_charts=catalog)
    except ValueError as exc:
        message = tr(f"{exc}。", "Choose a shorter date range or specify a single product.",
                     "Scegli un intervallo di date più breve o specifica un solo prodotto.")
        return respond(scope, period, message, "clarification")
    except Exception:
        logger.warning("Configured external production question unavailable for %s", factory_id, exc_info=True)
        detail = tr("黑湖快照读取失败，请重试。", "Could not read the Blacklake snapshot. Please try again.",
                    "Impossibile leggere lo snapshot di Blacklake. Riprova.")
        scope["blacklakePendingQuestion"] = metric_question
        return respond(scope, period, detail, "unavailable", period_error=pending_period,
                       subject_pending=require_subject)
