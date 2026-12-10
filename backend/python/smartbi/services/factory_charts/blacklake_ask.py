"""Answer explicit Blacklake report questions from the authorized chart points."""
import re
from dataclasses import dataclass
from datetime import date
from decimal import Decimal, ROUND_HALF_UP
from functools import partial

from common.ai_output_language import _GLOSSARY, DEFAULT_AI_LOCALE
from smartbi.services.external_production import FINISHED_PROCESS, SOURCE_KEY, UNAVAILABLE_MESSAGE, defect_rate

from .planner_catalog import _UNIT_SCOPE, _unit

UNIT_COST_LIMIT = "黑湖成本不含制造费用"

_CODE = re.compile(r"(?:产品(?:编码)?|SKU)\s*[:：]?\s*([A-Z]+(?: [A-Z]+)?\d{5,})(?![A-Z0-9])")
_RANGE_SEPARATOR = r"\s*(?:至|到|[-–—~～]|\b(?:to|through|al)\b)\s*"
_CHINESE_DAY_RANGE = (
    r"(?<!\d)(?:(?P<start_year>\d{4})\s*年\s*)?"
    r"(?P<start_month>\d{1,2})\s*月\s*(?P<start_day>\d{1,2})\s*{day_marker}(?:\s*起)?"
    rf"{_RANGE_SEPARATOR}(?:(?:(?P<end_year>\d{{4}})\s*年\s*)?"
    r"(?P<end_month>\d{1,2})\s*月\s*)?(?P<end_day>\d{1,2})\s*[日号](?:\s*期间)?"
)
CHINESE_EXACT_DAY_RANGE = re.compile(_CHINESE_DAY_RANGE.replace("{day_marker}", "[日号]"))
_CHINESE_PAIRED_DAY_RANGE = re.compile(_CHINESE_DAY_RANGE.replace("{day_marker}", "[日号]?"))


def paired_day_bounds(question, reference_year):
    """Return two written calendar ranges, allowing a shared 日 marker within each range."""
    matches = list(_CHINESE_PAIRED_DAY_RANGE.finditer(question))
    if len(matches) == 2:
        return [chinese_exact_day_bounds(match, reference_year) for match in matches]
    return []


def follow_up_questions(candidates, selected_ids, locale):
    """Offer explicit questions for supported operations on the current data."""
    options = {
        'blacklake-cost.work-order-total.product': ('按产品对比工单总成本', 'Compare work order cost by product',
                                                   'Confronta il costo degli ordini per prodotto'),
        'blacklake-cost.work-order-total.trend': ('查看每日工单总成本趋势', 'Show daily work order cost trends',
                                                 'Mostra la tendenza giornaliera del costo degli ordini'),
        'blacklake-production.finished.defect_rate': ('查看每日不良率趋势', 'Show finished goods defect rate trends',
                                                      'Mostra la tendenza del tasso di non conformità dei prodotti finiti'),
        'blacklake-production.finished.good_rate.ranking': ('按良品率对产品降序排序', 'Rank products by good rate',
                                                           'Ordina i prodotti per tasso di conformità'),
    }
    families = {candidate.get('analysis', {}).get('familyId') for candidate in candidates
                if candidate['id'] not in selected_ids and len(candidate.get('tableData') or []) >= 2}
    return [localized_text(locale, *labels) for family, labels in options.items() if family in families][:3]


def chinese_exact_day_bounds(match, reference_year):
    start_year = int(match["start_year"] or match["end_year"] or reference_year)
    end_year = int(match["end_year"] or start_year)
    start_month = int(match["start_month"])
    return (date(start_year, start_month, int(match["start_day"])),
            date(end_year, int(match["end_month"] or start_month), int(match["end_day"])))
_RANGE_MONTH = (
    r"(?:jan(?:uary)?|feb(?:ruary|braio)?|mar(?:ch|zo)?|apr(?:il|ile)?|may|"
    r"jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember|embre)?|dec(?:ember)?|"
    r"gen(?:naio)?|mag(?:gio)?|giu(?:gno)?|lug(?:lio)?|ago(?:sto)?|set(?:tembre)?|ott(?:obre)?|dic(?:embre)?)\b\.?"
)
_RANGE_DAY = r"[0-9]{1,2}(?:st|nd|rd|th|°)?"
_DAY_RANGE = re.compile(
    rf"(?:\d{{1,2}}\s*月\s*\d{{1,2}}\s*(?:[日号]\s*(?:起)?)?{_RANGE_SEPARATOR}"
    r"(?:\d{4}\s*年\s*)?(?:\d{1,2}\s*月\s*)?\d{1,2}\s*[日号])"
    rf"|(?:\d{{4}}-\d{{2}}-\d{{2}}{_RANGE_SEPARATOR}\d{{4}}-\d{{2}}-\d{{2}})"
    rf"|(?<![\d/])\d{{1,2}}/\d{{1,2}}{_RANGE_SEPARATOR}\d{{1,2}}/\d{{1,2}}(?!\d)"
    rf"|\b{_RANGE_MONTH}\s+{_RANGE_DAY}{_RANGE_SEPARATOR}(?:{_RANGE_MONTH}\s+)?{_RANGE_DAY}\b"
    rf"|\b{_RANGE_DAY}(?:\s+{_RANGE_MONTH})?{_RANGE_SEPARATOR}{_RANGE_DAY}\s+{_RANGE_MONTH}",
    re.IGNORECASE,
)
METRIC_LABELS = {
    "good": ("良品量", "good quantity", "quantità conforme"),
    "defects": ("不良数量", "defective quantity", "quantità non conforme"),
    "defect_rate": ("不良率", "defect rate", "tasso di non conformità"),
}
STAGE_LABELS = {
    FINISHED_PROCESS: (FINISHED_PROCESS, "Finished goods receipt", "Carico dei prodotti finiti"),
    "出料": ("出料", "Material output", "Uscita del materiale"),
}
_COUNT_UNITS = {"件", "盒", "袋", "包", "箱", "瓶", "桶", "支", "个"}
# Display-only wording for generic Chinese count units: (en singular, en plural, it singular, it plural).
# Unit group keys, structured fields and numbers keep the source value.
_UNIT_WORDS = {
    "件": ("piece", "pieces", "pezzo", "pezzi"),
    "个": ("piece", "pieces", "pezzo", "pezzi"),
    "支": ("piece", "pieces", "pezzo", "pezzi"),
    "盒": ("box", "boxes", "scatola", "scatole"),
    "袋": ("bag", "bags", "sacchetto", "sacchetti"),
    "包": ("pack", "packs", "confezione", "confezioni"),
    "箱": ("case", "cases", "cartone", "cartoni"),
    "瓶": ("bottle", "bottles", "bottiglia", "bottiglie"),
    "桶": ("barrel", "barrels", "fusto", "fusti"),
}
# Only generic stage names are translated; customer-defined stage names stay verbatim.
_GENERIC_STAGES = frozenset({"包装", "切配"})


def unit_label(unit, locale, singular=False):
    words = _UNIT_WORDS.get(unit)
    if locale == DEFAULT_AI_LOCALE or words is None:
        return unit
    offset = 0 if locale == "en-US" else 2
    return words[offset + (0 if singular else 1)]


@dataclass(frozen=True)
class ReportQuestion:
    kind: str
    metric: str = ""
    unit: str = ""

    def select(self, catalog):
        family = f"{SOURCE_KEY}.{'process' if self.kind == 'compare' else self.kind}.{self.metric}"
        return [
            row["id"] for row in catalog
            if row["familyId"] == family and (not self.unit or _unit(_source_unit(row)) == self.unit)
        ]


def recognize(question):
    unit_match = _UNIT_SCOPE.search(question)
    unit = _unit(unit_match[1]) if unit_match else ""
    finished = FINISHED_PROCESS in question
    stages = bool(re.search(r"各工序|每道工序|按工序", question))
    if re.search(r"应收|应付|利润|营收|收入|毛利|销售|库存|投入量.*出成率", question):
        return None
    if "单位成本" in question:
        return ReportQuestion("cost") if finished else None
    if "出成率" in question:
        return ReportQuestion("yield") if not stages else None
    if "成本" in question:
        return None
    metric = ("defect_rate" if "不良率" in question else "defects" if "不良" in question
              else "good" if re.search(r"良品|入库量", question) else "")
    if not metric:
        return None
    if re.search(r"出料.{0,16}比成品入库", question) and metric == "good":
        return ReportQuestion("compare", metric, unit)
    if stages and not finished:
        return ReportQuestion("process", metric, unit)
    if not finished or stages:
        return None
    if metric == "good" and re.search(r"最多的产品|产品排行|产品排名", question):
        return ReportQuestion("finished", "ranking", unit)
    if re.search(r"每日|每天|逐日|哪天|趋势", question) or (
        metric == "defect_rate" and re.search(r"累计|整月|总不良率", question)
    ):
        return ReportQuestion("finished", metric, unit)
    return None


def explicit_code(question):
    match = _CODE.search(question)
    return match[1] if match else None


def localized_text(locale, zh, en, it):
    if locale == "it-IT":
        return it
    return en if locale == "en-US" else zh


def has_day_range(question):
    return bool(_DAY_RANGE.search(question))


_WRITTEN_DATE = re.compile(
    rf"\b(?:\d{{4}}[-/.]\d{{1,2}}[-/.]\d{{1,2}}|\d{{1,2}}[/.]\d{{1,2}}(?:[/.]\d{{2,4}})?|"
    rf"{_RANGE_MONTH}\s+{_RANGE_DAY}|{_RANGE_DAY}\s+{_RANGE_MONTH}|(?:19|20)\d{{2}})\b",
    re.I,
)


def has_written_date(question):
    return bool(_WRITTEN_DATE.search(question)) or has_day_range(question)


def day_range_notice(question, locale):
    if not has_day_range(question):
        return None
    return localized_text(
        locale,
        "黑湖问数按整月统计。提问中的起止日未参与筛选，以下以报表期间为准。",
        "Blacklake totals cover whole months. The requested days were not used to filter the report period below.",
        "I totali di Blacklake si riferiscono a mesi interi. I giorni richiesti non sono stati usati "
        "per filtrare il periodo del report qui sotto.",
    )


def period_name(period, locale=DEFAULT_AI_LOCALE, *, exact_dates=False):
    if exact_dates and period.get("startDate") and period.get("endDate"):
        start, end = period["startDate"], period["endDate"]
        return localized_text(locale, f"{start} 至 {end}，", f"From {start} to {end}, ",
                              f"Dal {start} al {end}, ")
    start, end = period.get("startMonth"), period.get("endMonth")
    if locale == DEFAULT_AI_LOCALE:
        return f"{start} 月" if start and start == end else period.get("label") or "所选期间"
    if period.get("periodType") == "all":
        return localized_text(locale, "", "Across all available records, ", "Considerando tutte le registrazioni disponibili, ")
    year = period.get("year")
    if year and period.get("periodType") == "month_range" and start and end:
        span = f"{year}-{start:02d}"
        if start != end:
            span += f" – {year}-{end:02d}"
        return localized_text(locale, "", f"For {span}, ", f"Per il periodo {span}, ")
    if year:
        return localized_text(locale, "", f"In {year}, ", f"Nel {year}, ")
    return localized_text(locale, "", "For the selected period, ", "Per il periodo selezionato, ")


def limited_answer(intent, period, stages, product, locale=DEFAULT_AI_LOCALE):
    """Report source limits and verified empty stages before choosing charts."""
    tr = partial(localized_text, locale)
    if intent.kind == "cost":
        return tr(
            f"{period}没有可按成品入库报工量核算的单位成本。{UNIT_COST_LIMIT}。"
            "有权限时可在生产成本页查看黑湖已提供的工单单位成本。",
            f"{period}no unit cost can be calculated from reported finished goods receipts. "
            "Blacklake costs exclude manufacturing overhead. Authorized users can see the available "
            "work order unit costs on the production costs page.",
            f"{period}non è possibile calcolare il costo unitario dalle quantità registrate al carico "
            "dei prodotti finiti. I costi Blacklake escludono le spese generali di produzione. "
            "Gli utenti autorizzati possono consultare i costi unitari disponibili degli ordini di produzione "
            "nella pagina dei costi di produzione.",
        )
    if intent.kind == "yield":
        return tr(
            UNAVAILABLE_MESSAGE + "出成率。",
            "Blacklake data does not include input quantities, so production yield cannot be calculated.",
            "I dati di Blacklake non includono le quantità in ingresso, quindi non è possibile calcolare la resa di produzione.",
        )
    if product and intent.kind in {"finished", "compare"} and not ({FINISHED_PROCESS, "出料"} & stages):
        return tr(
            f"{period}产品 {product} 在黑湖快照里没有成品入库/出料记录。",
            f"{period}the Blacklake snapshot contains no finished goods receipt or material output records for {product}.",
            f"{period}lo snapshot di Blacklake non contiene registrazioni di carico dei prodotti finiti "
            f"o di uscita del materiale per {product}.",
        )
    if intent.kind in {"finished", "compare"} and FINISHED_PROCESS not in stages:
        return tr(
            f"{period}在黑湖快照里没有{'该产品的' if product else ''}成品入库记录。",
            f"{period}the Blacklake snapshot contains no finished goods receipt records"
            f"{' for this product' if product else ''}.",
            f"{period}lo snapshot di Blacklake non contiene registrazioni di carico dei prodotti finiti"
            f"{' per questo prodotto' if product else ''}.",
        )
    if intent.kind == "compare" and "出料" not in stages:
        return tr(
            f"{period}在黑湖快照里没有该产品的出料记录，无法与成品入库比较。",
            f"{period}the Blacklake snapshot contains no material output records for this product, "
            "so a comparison with finished goods receipts is unavailable.",
            f"{period}lo snapshot di Blacklake non contiene registrazioni di uscita del materiale "
            "per questo prodotto, quindi non è possibile il confronto con il carico dei prodotti finiti.",
        )
    return None


def no_data_answer(period, locale=DEFAULT_AI_LOCALE):
    return localized_text(
        locale,
        f"{period}黑湖没有可用于回答本问题的报工数据。",
        f"{period}Blacklake has no production records that can answer this question.",
        f"{period}Blacklake non dispone di registrazioni di produzione per rispondere a questa domanda.",
    )


def _source_unit(candidate):
    return candidate.get("sourceQuantityUnit") or candidate["unit"]


def _rows_by_unit(candidates, family=None, scoped_unit=""):
    result = {}
    for item in candidates:
        metadata = item.get("analysis") or {}
        if family and metadata.get("familyId") != f"{SOURCE_KEY}.{family}":
            continue
        unit = metadata.get("sourceQuantityUnit") or item["unit"]
        if not scoped_unit or _unit(unit) == scoped_unit:
            result[unit] = item["tableData"]
    return result


def _value(value, unit, metric, locale):
    if value is None:
        return localized_text(locale, "无可计算的报工量", "no calculable quantity", "quantità non calcolabile")
    if metric == "defect_rate":
        number = f"{value:.3f}".rstrip("0").rstrip(".")
        return (number.replace(".", ",") if locale == "it-IT" else number) + "%"
    normalized_unit = _unit(unit)
    places = 0 if normalized_unit in _COUNT_UNITS else 2 if normalized_unit == "kg" else 3
    displayed = Decimal(str(value)).quantize(Decimal(1).scaleb(-places), rounding=ROUND_HALF_UP)
    number = f"{displayed:,.{places}f}"
    if locale == "it-IT":
        number = number.translate(str.maketrans(".,", ",."))
    return f"{number} {unit_label(unit, locale, singular=displayed == 1)}"


def render(question, intent, selected, catalog, period, locale=DEFAULT_AI_LOCALE, *, overall=None):
    """overall: whole-period finished defect rate; None = read from the question (legacy ask path)."""
    if overall is None:
        overall = bool(re.search(r"累计|整月|总不良率", question))
    tr = partial(localized_text, locale)
    value_text = partial(_value, locale=locale)
    shown = partial(unit_label, locale=locale)
    separator = tr("；", "; ", "; ")
    colon = tr("：", ": ", ": ")
    stop = tr("。", ".", ".")
    rows = _rows_by_unit(selected)
    metric = tr(*METRIC_LABELS[intent.metric]) if intent.metric != "ranking" else ""
    if intent.kind == "compare":
        differences = []
        for unit, points in rows.items():
            values = {row["label"]: row["value"] for row in points}
            if "出料" in values and FINISHED_PROCESS in values:
                delta = round(values["出料"] - values[FINISHED_PROCESS], 3)
                if delta:
                    amount = value_text(abs(delta), unit, intent.metric)
                    comparison = tr(
                        f"{'多' if delta > 0 else '少'}报 {amount}",
                        f"reported {amount} {'more' if delta > 0 else 'less'} than finished goods receipts",
                        f"ha registrato {amount} in {'più' if delta > 0 else 'meno'} rispetto al carico dei prodotti finiti",
                    )
                else:
                    comparison = tr("相同", "matched finished goods receipts",
                                    "è uguale a quella del carico dei prodotti finiti")
                differences.append(tr(f"按 {unit} 计，出料良品量比成品入库{comparison}",
                                       f"In {shown(unit)}, good quantity at material output {comparison}",
                                       f"In {shown(unit)}, la quantità conforme in uscita {comparison}"))
        if not rows:
            return None
        return separator.join(differences) + stop if differences else tr(
            f"{period}两道工序没有相同计量单位，无法比较良品量。",
            f"{period}the two stages have no common unit, so their good quantities cannot be compared.",
            f"{period}le due fasi non hanno un'unità comune, quindi le quantità conformi non sono confrontabili.",
        )
    if "哪天" in question and "最多" in question:
        readings = []
        for unit, points in rows.items():
            measured = [row for row in points if row["value"] is not None]
            if not measured:
                continue
            if all(row["value"] == 0 for row in measured):
                subject = tr(f"本期按{shown(unit)}计的成品入库{metric}",
                             f"{period}{metric} at finished goods receipt in {shown(unit)}",
                             f"{period}{metric} al carico dei prodotti finiti in {shown(unit)}")
                readings.append(_all_zero(subject, len(measured), tr, daily=True))
                continue
            value = max(row["value"] for row in measured)
            dates = tr("、", ", ", ", ").join(row["label"] for row in points if row["value"] == value)
            amount = value_text(value, unit, intent.metric)
            readings.append(tr(f"{period}按{shown(unit)}计，成品入库{metric}最多的日期是{dates}，为 {amount}",
                               f"{period}highest {metric} in {shown(unit)}: {dates} ({amount})",
                               f"in {shown(unit)}, {dates} ({amount})"))
        return separator.join(readings) + stop if readings else None
    if intent.metric == "defect_rate":
        # The chart excludes undefined rate points. The matching count chart
        # identifies the recorded groups for which there is no valid rate.
        counts = _rows_by_unit(catalog, f"{intent.kind}.good", intent.unit)
        if intent.kind == "finished" and overall:
            defects = _rows_by_unit(catalog, "finished.defects", intent.unit)
            readings = [
                tr(f"按 {unit} 计为 ", f"in {shown(unit)}, ", f"in {shown(unit)}, ")
                + value_text(defect_rate(sum(row["value"] for row in points),
                                     sum(row["value"] for row in defects[unit])), unit, intent.metric)
                for unit, points in counts.items() if unit in defects
            ]
            headline = tr(f"{period}成品入库总体不良率", f"{period}overall defect rate at finished goods receipt",
                          f"{period}tasso di non conformità complessivo al carico dei prodotti finiti")
            return headline + colon + separator.join(readings) + stop if readings else None
        rates = {unit: {row["label"]: row["value"] for row in points} for unit, points in rows.items()}
        rows = {unit: [{"label": row["label"], "value": rates.get(unit, {}).get(row["label"])}
                       for row in points] for unit, points in counts.items()}
    if not rows:
        return None

    def point_label(label):
        if intent.kind != "process":
            return label
        if label in STAGE_LABELS:
            return tr(*STAGE_LABELS[label])
        if label in _GENERIC_STAGES:
            return _GLOSSARY[label].get(locale, label)
        return label

    if intent.metric in {"defects", "defect_rate"} and intent.kind in {"process", "finished"}:
        return _defect_summary(intent, rows, period, locale, point_label)
    unit_count = f"{len(rows)} {'unit' if len(rows) == 1 else 'units'}"
    if intent.metric == "ranking":
        leaders = []
        zero_units = []
        for unit, points in rows.items():
            if all(row["value"] == 0 for row in points):
                subject = tr(f"{unit}组良品量", f"good quantities in {shown(unit)}", f"quantità conformi in {shown(unit)}")
                zero_units.append(_all_zero(subject, len(points), tr))
                continue
            top = points[0]["value"]
            names = tr("、", ", ", ", ").join(row["label"].split(" · ", 1)[0]
                                             for row in points if row["value"] == top)
            amount = value_text(top, unit, "good")
            leaders.append(tr(f"{unit}组是{names}（{amount}）", f"{shown(unit)} group: {names} ({amount})",
                              f"gruppo {shown(unit)}: {names} ({amount})"))
        headline = tr(f"{period}成品入库良品量最多的产品", f"{period}products with the highest good quantity at receipt",
                      f"{period}prodotti con la maggiore quantità conforme al carico")
        first = headline + colon + separator.join(leaders) + stop if leaders else ""
        if zero_units:
            first += separator.join(zero_units) + stop
        rows = {unit: points for unit, points in rows.items() if any(row["value"] != 0 for row in points)}
    elif intent.kind == "process":
        count = sum(map(len, rows.values()))
        entry_count = f"{count} {'entry' if count == 1 else 'entries'}"
        first = tr(f"{period}各工序{metric}按 {len(rows)} 种单位列出，共 {count} 个分项。",
                   f"{period}{metric} by stage is shown in {unit_count}, with {entry_count}.",
                   f"{period}il prospetto per fase ({metric}) comprende {len(rows)} unità e {count} voci.")
    else:
        first = tr(f"{period}成品入库每日{metric}按 {len(rows)} 种单位列出。",
                   f"{period}daily {metric} at finished goods receipt is shown in {unit_count}.",
                   f"{period}il prospetto giornaliero ({metric}) al carico dei prodotti finiti comprende {len(rows)} unità.")

    detail = [
        shown(unit) + colon + separator.join(
            f"{point_label(row['label'])} {value_text(row['value'], unit, intent.metric)}" for row in points
        ) + stop
        for unit, points in rows.items()
    ]
    return "\n".join([first, *detail])


def _all_zero(subject, count, tr, *, daily=False):
    zh, en, it = ("天", "days with data", "giorni con dati") if daily else ("项", "entries", "voci")
    qualifier = "有记录的" if daily else ""
    return tr(f"{subject}{qualifier}全部为 0（共 {count} {zh}）",
              f"{subject} is 0 for all {count} {en}",
              f"{subject} è 0 per tutte le {count} {it}")


def _defect_summary(intent, rows, period, locale, label_of):
    """Conclusion first, then only non-zero entries per unit (descending), then the zero and no-data counts."""
    tr = partial(localized_text, locale)
    shown = partial(unit_label, locale=locale)
    metric = tr(*METRIC_LABELS[intent.metric])
    colon, stop, separator = tr("：", ": ", ": "), tr("。", ".", "."), tr("；", "; ", "; ")
    groups, zero, missing = {}, 0, 0
    for unit, points in rows.items():
        hits = []
        for row in points:
            if row["value"] is None:
                missing += 1
            elif row["value"] == 0:
                zero += 1
            else:
                hits.append(row)
        if hits:
            groups[unit] = sorted(hits, key=lambda row: -row["value"])  # Stable: ties keep source order.
    hit = sum(map(len, groups.values()))
    total = hit + zero + missing
    subject = (tr(f"{period}各工序{metric}", f"{period}{metric} by stage", f"{period}{metric} per fase")
               if intent.kind == "process" else
               tr(f"{period}成品入库每日{metric}", f"{period}daily {metric} at finished goods receipt",
                  f"{period}{metric} giornaliero al carico dei prodotti finiti"))
    leaders = []
    for unit, points in groups.items():
        top = points[0]["value"]
        names = tr("、", ", ", ", ").join(label_of(row["label"]) for row in points if row["value"] == top)
        amount = _value(top, unit, intent.metric, locale)
        leaders.append(tr(f"按 {unit} 计，最高的是{names}（{amount}）",
                          f"in {shown(unit)} the highest is {names} ({amount})",
                          f"in {shown(unit)} il valore più alto è {names} ({amount})"))
    if hit:
        first = tr(f"{subject}：共 {total} 个分项，{hit} 项有不良；" + separator.join(leaders) + stop,
                   f"{subject}: {hit} of {total} {'entry has' if total == 1 else 'entries have'} defects; "
                   + separator.join(leaders) + stop,
                   f"{subject}: {hit} {'voce' if hit == 1 else 'voci'} su {total} "
                   f"{'presenta' if hit == 1 else 'presentano'} non conformità; "
                   + separator.join(leaders) + stop)
    elif zero and missing:
        first = tr(f"{subject}：有数据的 {zero} 项全部为 0。",
                   f"{subject}: all {zero} entries with data are 0.",
                   f"{subject}: tutte le {zero} voci con dati sono 0.")
    elif zero:
        first = _all_zero(subject, zero, tr) + stop
    else:
        first = tr(f"{subject}：{missing} 项均没有可用的报工数据，无法计算。",
                   f"{subject}: none of the {missing} entries has usable records, so it cannot be calculated.",
                   f"{subject}: nessuna delle {missing} voci ha registrazioni utilizzabili, quindi non è calcolabile.")
    lines = [first]
    for unit, points in groups.items():
        lines.append(shown(unit) + colon + separator.join(
            f"{label_of(row['label'])} {_value(row['value'], unit, intent.metric, locale)}" for row in points
        ) + stop)
    if intent.kind == "process":
        for unit, points in groups.items():
            stage = label_of(points[0]["label"])
            lines.append(tr(
                f"按 {unit} 计，{stage}的{metric}最高，可先核对{period}这道工序的黑湖不良报工单。",
                f"{period}the highest {metric} in {shown(unit)} was at {stage}. Review that stage's Blacklake defect records first.",
                f"{period}il valore più alto per {metric} in {shown(unit)} è stato registrato nella fase {stage}. "
                "Verificare prima le registrazioni di non conformità di Blacklake per questa fase.",
            ))
    if missing and (hit or zero):
        lines.append(tr(f"另有 {missing} 项没有可用的报工数据，未计入「为 0」。",
                        f"{missing} {'entry has' if missing == 1 else 'entries have'} no usable records "
                        f"and {'is' if missing == 1 else 'are'} not counted as 0.",
                        f"{missing} {'voce non ha' if missing == 1 else 'voci non hanno'} registrazioni utilizzabili "
                        f"e {'non è conteggiata' if missing == 1 else 'non sono conteggiate'} come 0."))
    if hit and zero:
        lines.append(tr(f"其余 {zero} 项为 0。", f"The other {zero} {'entry is' if zero == 1 else 'entries are'} 0.",
                        ("L'altra voce è 0." if zero == 1 else f"Le altre {zero} voci sono 0.")))
    return "\n".join(lines)
