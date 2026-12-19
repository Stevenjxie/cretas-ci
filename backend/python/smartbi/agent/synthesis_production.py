"""Quantity-only facts for factory comprehensive synthesis."""
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import date, datetime, timedelta
from decimal import Decimal, InvalidOperation
import logging
import re
from unicodedata import category, name

from fastapi import HTTPException
from common.smartbi_analysis_cache import fingerprint
from smartbi import config
from smartbi.agent.synthesis_dates import strip_factory_periods
from smartbi.gold.factory_production_etl import batch_yield_rate
from smartbi.services import external_production
from smartbi.services.factory_charts import blacklake_ask, blacklake_gaps, sources
from smartbi.services.factory_charts.blacklake_ask import localized_text as localized
from smartbi.shared.retired_tenants import is_retired_tenant
from smartbi_compat.tenant import get_tenant_type
from smartbi_compat._rbac_role import ANALYTICS_READ_ROLES


NATIVE_SOURCE = "fact_production_batch"
BLACKLAKE_SOURCE = external_production.SOURCE_KEY
logger = logging.getLogger(__name__)
FACTORY_SUMMARY_WORDS = {
    "zh": (
        "综合分析", "整体分析", "全面分析", "综合诊断", "整体诊断", "全面诊断", "多维分析", "多维度分析",
        "综合评估", "整体情况", "综合看", "按产品", "各产品", "产品排名", "产品结构", "产品分布", "产品",
        "按", "各", "产量", "生产", "产出", "品种", "汇总", "总结", "情况", "怎么样", "多少", "是", "的",
        "排名", "结构", "分布", "全厂", "总量", "良品量", "不良量", "批次数", "已完成批次", "和", "与", "在",
        "至", "到", "期间",
    ),
    "en": (
        "comprehensive", "overall", "analysis", "production", "output", "product", "products", "sku", "skus",
        "ranking", "structure", "breakdown", "distribution", "performance", "variety", "summary", "total", "factory",
        "by", "for", "in", "of", "each", "all", "the", "during", "to", "from", "how", "much", "many", "is", "and",
    ),
    "it": (
        "analisi", "complessiva", "completa", "produzione", "prodotto", "prodotti", "classifica", "struttura",
        "distribuzione", "prestazioni", "varietà", "riepilogo", "totale", "fabbrica", "per", "ogni", "tutti", "tutte",
        "durante", "nel", "nella", "in", "di", "del", "della", "dei", "delle", "da", "dal", "a", "al", "e", "quanto", "quanta",
    ),
}
_SUMMARY_WORDS = frozenset(word for words in FACTORY_SUMMARY_WORDS.values() for word in words)
# Latin words are read whole. Unspaced Chinese is segmented from the current cursor only.
_SUMMARY_TOKEN = re.compile(
    r"[a-zà-öø-ÿ0-9_]+|" + "|".join(sorted(FACTORY_SUMMARY_WORDS["zh"], key=len, reverse=True)) + r"|\S"
)


_PRODUCT_MARKER = re.compile(r"产品(?:编码|编号)?|(?<![a-z0-9_])(?:sku|product|prodotto)(?![a-z0-9_])", re.I)
_PRODUCT_CODE = re.compile(
    r"(?:产品|(?<![a-z0-9_])sku)(?=[a-z0-9_-]*\d)[a-z0-9_-]+"
    r"|(?:产品|(?<![a-z0-9_])sku)[\s编码编号]{0,6}\d+(?:[-_‐‑–—－]\d+)+"
    r"|(?:产品|(?<![a-z0-9_])sku)[\s编码编号]{0,6}(?=[a-z0-9_-]*[a-z])(?=[a-z0-9_-]*\d)[a-z0-9_-]+",
    re.I,
)


def _is_quotation_mark(char: str) -> bool:
    kind = category(char)
    if kind in {"Pi", "Pf"}:
        return True
    return kind in {"Ps", "Pe", "Po"} and any(
        mark in name(char, "") for mark in ("QUOTATION MARK", "APOSTROPHE", "CORNER BRACKET")
    )


def has_explicit_factory_product(question: str) -> bool:
    if _PRODUCT_CODE.search(question) or any(_is_quotation_mark(char) for char in question):
        return True
    for marker in _PRODUCT_MARKER.finditer(question):
        suffix = question[marker.end():].lstrip()
        if suffix and (category(suffix[0]).startswith("P") or category(suffix[0]) == "So"):
            return True
        prefix = question[:marker.start()].rstrip()
        if prefix and (category(prefix[-1]) == "Pd" or name(prefix[-1], "") in {
            "COLON", "FULLWIDTH COLON", "MINUS SIGN",
        }):
            return True
    return False


def is_factory_output_summary(question: str) -> bool:
    if has_explicit_factory_product(question):
        return False
    text = strip_factory_periods(question).casefold()
    return all(token in _SUMMARY_WORDS or category(token[0]).startswith("P") and len(token) == 1
               for token in _SUMMARY_TOKEN.findall(text))


async def is_factory_synthesis(factory_id: str) -> bool:
    """Use the same persisted tenant discriminator as the analysis endpoints."""
    if is_retired_tenant(factory_id):
        return False
    try:
        pool = await config.get_cretas_pool()
        if pool is None:
            return False
        async with pool.acquire() as conn, conn.transaction(readonly=True):
            await conn.execute("SELECT set_config('app.factory_id', $1, true)", factory_id)
            tenant_type = await get_tenant_type(factory_id, conn)
    except ValueError:
        return False
    except Exception:
        logger.warning("Synthesis tenant classification unavailable", exc_info=True)
        return False
    return tenant_type.is_factory_tenant


def require_factory_analytics(request, locale):
    if getattr(request.state, "role", None) not in ANALYTICS_READ_ROLES:
        raise HTTPException(403, localized(
            locale, "当前身份没有经营分析查看权限",
            "Your role does not have access to business analytics.",
            "Il tuo ruolo non ha accesso all’analisi aziendale.",
        ))


async def production_source(factory_id):
    return BLACKLAKE_SOURCE if await external_production.has_configured_blacklake(factory_id) else NATIVE_SOURCE


@dataclass(frozen=True)
class ProductionRow:
    day: date
    key: str
    product_id: str | None
    product: str
    unit: str | None
    actual: Decimal | None
    good: Decimal | None
    defect: Decimal | None
    reports: int | None = None


@dataclass(frozen=True)
class ProductionSnapshot:
    source: str
    rows: tuple[ProductionRow, ...]
    collected_at: datetime | None = None
    version: str = ""
    has_stage_reports: bool = False
    empty_state: str = ""
    daily_report_counts: dict[date, int] = field(default_factory=dict)

    @property
    def blacklake(self):
        return self.source == BLACKLAKE_SOURCE

    def is_stale(self, now: datetime) -> bool:
        return bool(self.collected_at and now - self.collected_at > timedelta(hours=36))


def _quantity(value):
    try:
        number = Decimal(str(value))
    except InvalidOperation:
        return None
    return number if number.is_finite() and number >= 0 else None


async def read_production(factory_id: str, window, source: str) -> ProductionSnapshot:
    start, end = window
    # Same configured-source selection as the Blacklake question path, even
    # when its current period is empty or the first snapshot has not synced.
    if source == BLACKLAKE_SOURCE:
        data = await external_production.load_external_production(
            factory_id, start, end, configured_source=True,
        )
        if data is None:
            return ProductionSnapshot(BLACKLAKE_SOURCE, ())
        daily_report_counts = defaultdict(int)
        for row in data.rows:
            daily_report_counts[row["report_date"]] += row["report_count"] or 0
        rows = tuple(
            ProductionRow(
                row["report_date"], "", row["product_code"],
                row["product_name"] or row["product_code"] or "", row["unit"],
                None, _quantity(row["good_qty"]), _quantity(row["defect_qty"]),
                row["report_count"],
            )
            for row in data.rows if row["process_name"] == external_production.FINISHED_PROCESS
        )
        return ProductionSnapshot(
            BLACKLAKE_SOURCE, rows, data.collected_at,
            fingerprint([dict(row) for row in data.rows]), has_stage_reports=bool(data.rows),
            daily_report_counts=dict(daily_report_counts),
        )

    raw = await sources.load_completed_batch_rows(factory_id, start, end)
    if len(raw) > 10_000:
        raise ValueError("Completed-batch row limit exceeded")
    rows = tuple(
        ProductionRow(
            row["日期"], row["来源主键"], row["产品ID"], row["产品"], row["单位"],
            _quantity(row["产量"]), _quantity(row["良品数"]), _quantity(row["不良数"]),
        )
        for row in raw
    )
    empty_state = "" if rows else await _native_empty_state(factory_id, start, end)
    return ProductionSnapshot(NATIVE_SOURCE, rows, version=fingerprint((rows, empty_state)), empty_state=empty_state)


async def _native_empty_state(factory_id, start, end):
    """Classify absence with quantity-free, independently tenant-scoped probes."""
    bronze = await sources._tenant_rows(config.get_cretas_pool, factory_id, """
        SELECT EXISTS (
          SELECT 1 FROM production_batches
          WHERE factory_id = $1 AND deleted_at IS NULL AND is_trial IS NOT TRUE AND status = 'COMPLETED'
            AND (COALESCE(end_time, start_time)::date >= $2 OR $2::date IS NULL)
            AND (COALESCE(end_time, start_time)::date <= $3 OR $3::date IS NULL)
        ) AS completed, EXISTS (
          SELECT 1 FROM production_batches
          WHERE factory_id = $1 AND deleted_at IS NULL AND is_trial IS NOT TRUE
            AND status IN ('IN_PROGRESS', 'PRODUCING', 'PAUSED')
            AND start_time IS NOT NULL
            AND ($3::date IS NULL OR start_time < $3::date + INTERVAL '1 day')
            AND ($2::date IS NULL OR end_time IS NULL OR end_time >= $2::date)
        ) AS in_progress
    """, (factory_id, start, end))
    if bronze[0]["completed"]:
        return "unsynced"
    if bronze[0]["in_progress"]:
        return "in_progress"
    return "no_records"


def _sum(rows, field):
    values = [getattr(row, field) for row in rows]
    return None if None in values else sum(values)


def _display(value, locale):
    number = Decimal(str(value)).normalize()
    shown = format(number, ",f")
    return shown.translate(str.maketrans(".,", ",.")) if locale == "it-IT" else shown


def _grouped(rows, key):
    groups = defaultdict(list)
    for row in rows:
        groups[key(row)].append(row)
    return groups


def _name(value, *, product=False):
    value = value.translate(str.maketrans({"|": "¦", "*": "∗", "`": "´", "<": "‹", ">": "›",
                                          "\ue000": "", "\ue001": ""}))
    words = " ".join(value.split())
    return words if product or len(words) <= 36 else words[:35] + "…"


_LABEL = re.compile(r"\ue000\d+\ue001")
_DISPLAY_DATE = re.compile(r"\d{4}-\d{2}-\d{2}(?: \d{2}:\d{2})?")
_NUMERIC = re.compile(r"(?<!\d)[-−]?\d+(?:[.,]\d+)*")


@dataclass(frozen=True)
class ProductionNarrative:
    template: str
    labels: dict[str, str]
    expected: tuple[Decimal, ...]
    date_window: tuple[date, date]

    @property
    def answer(self):
        return _LABEL.sub(lambda match: self.labels[match[0]], self.template)

    @property
    def prose(self):
        return _LABEL.sub("", self.template)


def grounded_quantities(prose, expected, locale):
    """Check every displayed quantity against the underlying, unformatted facts."""
    numbers = _NUMERIC.findall(_DISPLAY_DATE.sub("", prose))
    normalize = str.maketrans(",−", ".-", ".") if locale == "it-IT" else str.maketrans("−", "-", ",")
    try:
        parsed = tuple(Decimal(number.translate(normalize)) for number in numbers)
    except InvalidOperation:
        return False
    return parsed == expected


@dataclass(frozen=True)
class UnitSummary:
    unit: str
    totals: dict
    rate: Decimal | None
    ranked: tuple
    extremes: tuple


def _summarize(rows, blacklake):
    summaries = []
    amount_field = "good" if blacklake else "actual"
    fields = ("good", "defect", "reports") if blacklake else ("actual", "good", "defect")
    for unit, items in sorted(_grouped(rows, lambda row: row.unit or "").items()):
        if not unit.strip():
            continue
        totals = {field: _sum(items, field) for field in fields}
        rate = None if blacklake else batch_yield_rate(totals["good"], totals["actual"])
        if rate is not None:
            rate = Decimal(str(rate)).quantize(Decimal("0.1"))
        products = _grouped((row for row in items if row.product_id and row.product), lambda row: row.product_id)
        ranked = []
        for product, records in products.items():
            quantity = _sum(records, amount_field)
            if quantity is not None:
                name = records[0].product
                ranked.append((name, product, quantity))
        ranked.sort(key=lambda item: (-item[2], item[1]))
        days = [(day, _sum(records, amount_field)) for day, records in
                _grouped((row for row in items if row.day), lambda row: row.day).items()]
        days = sorted(((day, total) for day, total in days if total is not None),
                      key=lambda point: (point[1], point[0]))
        extremes = (days[-1], days[0]) if len(days) > 1 else tuple(days)
        summaries.append(UnitSummary(unit, totals, rate, tuple(ranked[:5]), extremes))
    return summaries


def production_answer(snapshot, window, locale, now):
    """Generate compact prose and verify every numeric field before inserting source labels."""
    def tr(zh, en, it):
        return localized(locale, zh, en, it)

    labels = {}
    lines = []

    def label(value, *, product=False):
        token = f"\ue000{len(labels)}\ue001"
        labels[token] = _name(value, product=product)
        return token

    def output(text):
        return _LABEL.sub(lambda match: labels[match[0]], text)

    def number(value):
        return _display(value, locale)

    def add(text, *values):
        lines.append((text, values))

    def product_label(name, product):
        return label(f"{name} · {product}" if snapshot.blacklake and name != product else name, product=True)

    observed = [row.day for row in snapshot.rows if row.day]
    fallback = external_production.business_today()
    guard_window = (window[0] or min(observed, default=fallback), window[1] or max(observed, default=fallback))
    start, end = guard_window
    span = tr(f"{start} 至 {end}", f"{start} to {end}", f"dal {start} al {end}")
    if window == (None, None):
        span = tr(f"全部历史（{span}）", f"All available records ({span})", f"Tutte le registrazioni disponibili ({span})") if observed else tr(
            "全部历史", "All available records", "Tutte le registrazioni disponibili",
        )
    rows = snapshot.rows
    summaries = _summarize(rows, snapshot.blacklake)
    amount = "good" if snapshot.blacklake else "actual"
    measure = tr("成品入库良品量", "Good output received", "Quantità conforme in ingresso") if snapshot.blacklake else tr(
        "实际产量", "Actual production", "Produzione effettiva",
    )
    headings, headline_facts = [], []
    measured = [summary for summary in summaries if summary.totals[amount] is not None]
    for summary in measured[:2]:
        shown_unit = label(blacklake_ask.unit_label(summary.unit, locale))
        qty = summary.totals[amount]
        heading = f"{number(qty)} {shown_unit}"
        headline_facts.append(qty)
        # Keep long names and per-unit leaders in the length-budgeted rankings.
        if len(measured) == 1 and summary.ranked:
            name, sku, top = summary.ranked[0]
            item = product_label(name, sku)
            if len(labels[item]) <= 36:
                heading += tr(f"，产量最高 {item} {number(top)} {shown_unit}",
                              f", top product {item} {number(top)} {shown_unit}",
                              f", primo prodotto {item} {number(top)} {shown_unit}")
                headline_facts.append(top)
        headings.append(heading)
    if headings:
        headline = f"{span} · {measure} " + " / ".join(headings)
        if omitted := len(measured) - len(headings):
            headline += tr(f"；另有 {omitted} 种计量单位",
                           f"; other units of measure: {omitted}",
                           f"; altre unità di misura: {omitted}")
            headline_facts.append(omitted)
        if len(measured) > 1 and any(summary.ranked for summary in measured):
            headline += tr("；产量最高的产品按单位分别排名", "; top products are ranked by unit",
                           "; i prodotti principali sono classificati per unità di misura")
        add(headline + ".", *headline_facts)
    else:
        add(f"{span} · " + tr("生产汇总。", "Production summary.", "Riepilogo di produzione."))

    add(tr("本次仅汇总生产记录。", "This summary covers production records only.",
           "Il riepilogo comprende solo le registrazioni di produzione."))

    if snapshot.blacklake and snapshot.collected_at:
        timestamp = external_production.collected_label(
            snapshot.collected_at, timezone_label=tr("北京时间", "Beijing time", "ora di Pechino"),
        )
        add(tr(f"黑湖成品入库快照采集于 {timestamp}。", f"Blacklake finished goods snapshot collected on {timestamp}.",
               f"Snapshot del carico Blacklake rilevato il {timestamp}."))
        if snapshot.is_stale(now):
            add(tr("快照数据未更新。", "The snapshot is out of date.", "Lo snapshot non è aggiornato."))
        else:
            counts = snapshot.daily_report_counts
            coverage = blacklake_gaps.classify(start, end, counts, snapshot.collected_at, now, max(counts, default=None))
            for state, heading in (
                ("empty", tr("没有报工", "No reports", "Nessuna registrazione")),
                ("pending", tr("尚待快照覆盖", "Awaiting snapshot coverage", "In attesa di copertura dello snapshot")),
            ):
                days = coverage.get(state, [])
                if days:
                    shown = ", ".join(day.isoformat() for day in days[-5:])
                    dates = f"… {shown}" if len(days) > 5 else shown
                    add(tr(f"{heading}：{dates}。", f"{heading}: {dates}.", f"{heading}: {dates}."))
            if coverage.get("empty"):
                add(tr("汇总仅含已报工数据。", "Totals use recorded reports only.",
                       "I totali includono solo le registrazioni disponibili."))
    if snapshot.blacklake and not snapshot.collected_at:
        add(tr("黑湖生产快照尚未同步。", "The Blacklake production snapshot has not synced.",
               "Lo snapshot di produzione Blacklake non è ancora sincronizzato."))
    elif not snapshot.rows and snapshot.has_stage_reports:
        add(tr("该期间有工序报工，但没有成品入库记录。", "This period has stage reports but no finished goods receipts.",
               "Nel periodo risultano registrazioni di fase, ma nessun carico di prodotti finiti."))
    elif not rows:
        messages = {
            "in_progress": tr("该期间没有已完成的生产批次，有在制批次。", "This period has batches in progress and no completed batches.",
                              "Nel periodo ci sono lotti in corso e nessun lotto completato."),
            "unsynced": tr("该期间有已完成批次，生产数据尚未同步到分析库。", "Completed batches exist in this period. Production data has not synced.",
                           "Nel periodo risultano lotti completati. I dati di produzione non sono ancora sincronizzati."),
        }
        fallback_message = (tr("该期间没有生产记录。", "There are no production records for this period.",
                               "Nessuna registrazione di produzione per questo periodo.") if snapshot.blacklake else
                            tr("该期间没有已完成的生产批次。", "There are no completed production batches for this period.",
                               "Nessun lotto di produzione completato per questo periodo."))
        add(messages.get(snapshot.empty_state, fallback_message))
    elif not snapshot.blacklake:
        count = len({row.key for row in rows})
        add(f"{tr('已完成批次数', 'Completed batches', 'Lotti completati')} {count}.", count)

    if snapshot.blacklake:
        add(tr("黑湖数据没有投入量，无法计算转化率。", "Blacklake has no input quantities, so the conversion rate cannot be calculated.",
               "Blacklake non riporta le quantità in ingresso, quindi il tasso di conversione non è calcolabile."))
    if any(not (row.unit or "").strip() for row in rows):
        add(tr("部分记录缺少计量单位，其数量未汇总。", "Some records lack a unit and their quantities are excluded.",
               "Le quantità prive di unità di misura sono escluse."))

    unit_sections = []

    def add_unit_line(text, *values):
        unit_sections[-1].append((text, values))

    for summary in summaries:
        unit_sections.append([])
        unit = label(blacklake_ask.unit_label(summary.unit, locale))
        add_unit_line(tr(f"计量单位 {unit}", f"Unit of measure {unit}", f"Unità di misura {unit}"))
        fields = {
            "actual": tr("实际产量", "Actual production", "Produzione effettiva"),
            "good": tr("良品量", "Good output", "Quantità conforme"),
            "defect": tr("不良量", "Rejected output", "Quantità non conforme"),
            "reports": tr("报工条数", "Production reports", "Registrazioni di produzione"),
        }
        for field, value in summary.totals.items():
            name = fields[field]
            if value is None:
                add_unit_line(f"- {name} · {tr('记录不完整', 'incomplete records', 'registrazioni incomplete')}")
            else:
                suffix = "" if field == "reports" else f" {unit}"
                add_unit_line(f"- {name} {number(value)}{suffix}", value)
        if summary.rate is not None:
            name = tr("批次出成率（良品÷实际产量）", "Batch yield (good output ÷ actual production)",
                      "Resa dei lotti (quantità conforme ÷ produzione effettiva)")
            rate_text = f"{summary.rate:.1f}"
            if locale == "it-IT":
                rate_text = rate_text.replace(".", ",")
            add_unit_line(f"- {name} {rate_text}%", summary.rate)
            if summary.totals["good"] > summary.totals["actual"]:
                add_unit_line(tr("  良品量超过实际产量，请核对生产报工。",
                                 "  Good output exceeds actual production. Check the production records.",
                                 "  La quantità conforme supera la produzione effettiva. Verifica le registrazioni."))
        if summary.ranked:
            add_unit_line(tr("- 产品排名（前 5）", "- Product ranking (top 5)", "- Classifica prodotti (primi 5)"), 5)
            for name, sku, qty in summary.ranked:
                add_unit_line(f"  - {product_label(name, sku)} · {number(qty)} {unit}", qty)
        for index, (day, qty) in enumerate(summary.extremes):
            name = (tr("最高日", "Highest day", "Giorno con quantità massima") if index == 0
                    else tr("最低日", "Lowest day", "Giorno con quantità minima"))
            add_unit_line(f"- {name} {day} · {number(qty)} {unit}", qty)

    detail = tr("可在工厂问数查看完整明细。", "See factory Q&A for the full details.", "Consulta la pagina delle domande per i dettagli.")

    def display_length(section):
        return sum(len(output(text)) + 1 for text, _ in section)

    def omitted_details(count):
        return tr(f"正文未列出另外 {count} 种单位的明细。",
                  f"Units omitted from these details: {count}.",
                  f"Unità omesse da questi dettagli: {count}.")

    room = 1501 - display_length(lines) - (len(detail) + 1 if rows else 0)
    section_lengths = [display_length(section) for section in unit_sections]
    if sum(section_lengths) > room:
        room -= len(omitted_details(len(unit_sections))) + 1
    retained = lines
    for index, (section, size) in enumerate(zip(unit_sections, section_lengths)):
        if size > room:
            omitted = len(unit_sections) - index
            retained.append((omitted_details(omitted), (omitted,)))
            break
        retained.extend(section)
        room -= size
    if rows:
        retained.append((detail, ()))
    prose = "\n".join(text for text, _ in retained)
    expected = tuple(Decimal(value) for _, values in retained for value in values)
    return ProductionNarrative(prose, labels, expected, guard_window)
