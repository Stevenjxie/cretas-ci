"""Compute chart facts and render only program-owned text."""
from __future__ import annotations

from dataclasses import asdict, dataclass
from datetime import date
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP, localcontext
import re
import unicodedata
from typing import TYPE_CHECKING, Protocol, TypeVar

if TYPE_CHECKING:
    from .chart_insight_service import ChartInsightContext


CONNECTORS = {"zh-CN": "另外，", "en-US": "Also, ", "it-IT": "Inoltre, "}
_SUMMARY_LABELS = {"合计", "小计", "总计", "总合计", "total", "subtotal", "grand total", "totale", "subtotale"}
_GROUPED_NUMBER = re.compile(r"[+-]?\d{1,3}(?:,\d{3})+(?:\.\d+)?\Z")
_WEEKDAYS = tuple(days.casefold().split() for days in (
    "周一 周二 周三 周四 周五 周六 周日", "Mon Tue Wed Thu Fri Sat Sun", "Lun Mar Mer Gio Ven Sab Dom",
))


def can_build_facts(ctx: ChartInsightContext) -> bool:
    return ctx.permission_tier == "finance_visible" or ctx.source_class == "operating"


_SUMMARY_PREFIXES = ("本页", "本月")
_SUMMARY_NOISE = re.compile(r"[\s:：]+")


def is_summary_label(label) -> bool:
    """A total/subtotal row label as people write it: "合计：", "总 计", "本页小计", "Grand Total"."""
    if not isinstance(label, str):
        return False
    key = _SUMMARY_NOISE.sub("", unicodedata.normalize("NFKC", label)).casefold()
    for prefix in _SUMMARY_PREFIXES:
        if key.startswith(prefix):
            key = key[len(prefix):]
            break
    # "grand total" is written with a space in the shared list; the normalised key has none.
    return key in {item.replace(" ", "") for item in _SUMMARY_LABELS}


def detail_label(label: str) -> bool:
    return label.strip().casefold() not in _SUMMARY_LABELS


def chart_number(raw) -> Decimal | None:
    value = str(raw).strip()
    if "," in value and _GROUPED_NUMBER.fullmatch(value):
        value = value.replace(",", "")
    try:
        number = Decimal(value)
    except InvalidOperation:
        return None
    return number if number.is_finite() and abs(number.adjusted()) <= 308 else None


def calendar_key(label: str):
    match = re.fullmatch(r"(\d{4})[-/年](\d{1,2})(?:[-/月](\d{1,2})日?)?月?", label)
    if match:
        try:
            return ("date" if match[3] else "year_month", date(int(match[1]), int(match[2]), int(match[3] or 1)).toordinal())
        except ValueError:
            return None
    match = re.fullmatch(r"(\d{1,2})月", label)
    if match and 1 <= int(match[1]) <= 12:
        return "month", int(match[1])
    names = ("一 二 三 四 五 六 七 八 九 十 十一 十二".split(),
             "jan feb mar apr may jun jul aug sep oct nov dec".split(),
             "january february march april may june july august september october november december".split(),
             "gen feb mar apr mag giu lug ago set ott nov dic".split(),
             "gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre".split())
    for month_names in names:
        key = label.casefold().removesuffix("月")
        if key in month_names:
            return "month", month_names.index(key) + 1
    for weekdays in _WEEKDAYS:
        if label.casefold() in weekdays:
            return "weekday", weekdays.index(label.casefold())
    return None

@dataclass(frozen=True)
class ChartFact:
    id: str
    relation: str
    metric: str
    aggregation: str
    entities: tuple[str, ...]
    periods: tuple[str, ...]
    value: Decimal
    unit: str
    precision: int
    denominator: Decimal | None
    direction: str

    def record(self) -> dict:
        data = asdict(self)
        data["value"] = str(self.value)
        data["denominator"] = None if self.denominator is None else str(self.denominator)
        return data


def _daily_labels(labels: tuple[str, ...]) -> bool:
    return all(re.fullmatch(r"(?:\d{4}[-/.])?\d{1,2}[-/.]\d{1,2}", name) for name in labels)


def build_facts(ctx: ChartInsightContext) -> list[ChartFact]:
    if not can_build_facts(ctx) or len(ctx.series_values) != len(ctx.series_labels):
        return []
    detail = [(label.strip(), chart_number(v)) for label, v in zip(ctx.series_labels, ctx.series_values)
              if detail_label(label)]
    labels = [label for label, _ in detail]
    if len(set(labels)) != len(labels) or not all(labels):
        return []

    points = [point for _, point in detail]
    present = [(label, value) for label, value in zip(labels, points) if value is not None]
    if not present:
        return []

    known = ctx.source_class != "unknown"
    unit = (ctx.series_unit or {"pct": "%", "rate": "%"}.get(ctx.y_metric, "")) if known else ""
    time = known and ctx.x_dim == "time"
    # B484: 来源未核实的图 (known=False): 数值单位仍不采信 (test_chart_source_contract), 但客户端给的指标
    # 显示名 (api 层已按白名单清洗, 单位写在名字里如「日产量（kg）」) 只作显示, 不再一律叫「指标」;
    # 聚合口径仍是 unknown, 不据此推断合计/平均。
    metric = (ctx.series_metric or ctx.y_metric) if known else (ctx.series_metric or "other")
    # Dashboard series have display metadata only. Do not infer a trusted measure or aggregation.
    trend = not known and ctx.chart_type == "LINE"
    if trend and not ctx.series_metric:
        metric = "missing_metric"
    aggregation = ctx.aggregation if known else "unknown"
    facts: list[ChartFact] = []

    def add(relation, names, value, display_unit=unit, precision=2, denominator=None, direction="neutral"):
        facts.append(ChartFact(
            f"F{len(facts) + 1}", relation, metric, aggregation,
            () if time else tuple(names), tuple(names) if time else (),
            value, display_unit, precision, denominator, direction,
        ))

    def change(relation, a, b):
        left, base = a
        right, current = b
        if base is None or current is None:
            return
        delta = current - base
        direction = "up" if delta > 0 else "down" if delta < 0 else "flat"
        add(relation + "_difference", (left, right), delta, "pp" if unit == "%" else unit,
            direction=direction)
        if base > 0 and unit != "%":
            percent = delta / base * 100
            pct_direction = direction if abs(percent) >= Decimal("0.05") else "flat"
            add(relation + "_percent", (left, right), percent, "%", 1, base, pct_direction)

    high = max(value for _, value in present)
    low = min(value for _, value in present)
    leaders = tuple(label for label, value in present if value == high)
    low_name = next(label for label, value in present if value == low)
    complete = len(present) == len(points)
    # B484: 来源未核实的图 (如良品率趋势) 中间常有「当天无报工」的空点; 原来有空点就只报一个「X为 99.50」,
    # 看不出低点。空点不是数据, 只比图里有数的点: 最高/最低照说, 并点出明显低于平均的日子 (预警)。
    comparable = complete or (not known and len(present) > 1)
    if trend and complete and len(present) > 1 and high == low:
        add("flat_days" if _daily_labels(leaders) else "flat_series", leaders, high)
        return facts
    if len(present) > 1 and comparable:
        add("tie" if len(leaders) > 1 else "highest", leaders, high)
    else:
        add("point", (leaders[0],), high)

    if not known:
        if comparable and high != low:
            lows = tuple(label for label, value in present if value == low) if trend else (low_name,)
            add("lowest", lows, low)
            reported_lows = set(lows)
            mean = sum(value for _, value in present) / len(present)
            gap = abs(mean) * Decimal("0.05")
            below = tuple(label for label, value in sorted(present, key=lambda item: item[1])
                          if label not in reported_lows and gap > 0 and mean - value >= gap)[:3]
            if below:
                add("below_average", below, mean, precision=2)
        return facts

    if time:
        keys = [calendar_key(label) for label in labels]
        for weekdays in _WEEKDAYS:
            if all(label.casefold() in weekdays for label in labels):
                keys = [("weekday", weekdays.index(label.casefold())) for label in labels]
                break
        if all(key is not None for key in keys) and len({key[0] for key in keys}) == 1 and len(set(keys)) == len(keys):
            ordered = [point for _, point in sorted(zip(keys, detail))]
            if len(ordered) > 2:
                change("first_last", ordered[0], ordered[-1])
            if len(ordered) > 1:
                change("adjacent", ordered[-2], ordered[-1])
    elif complete and high > low:
        names = (leaders[0], low_name)
        if unit == "%":
            add("percentage_points", names, high - low, "pp", direction="up")
        elif low > 0:
            add("is_multiple", names, high / low, "multiple", 1, low, "up")
            add("more_multiple", names, (high - low) / low, "multiple", 1, low, "up")

    if len(detail) == len(ctx.series_values) and complete and low >= 0 and unit != "%" and aggregation in {"sum", "count", "avg", "daily_avg"}:
        total = sum(value for _, value in present)
        if total > 0 and len(present) > 1:
            relation = "average_point_share" if ctx.aggregation in {"avg", "daily_avg"} else "share"
            add(relation, (leaders[0],), high / total * 100, "%", 1, total)
    return facts


_METRICS = {
    "quantity": ("数量", "Quantity", "Quantità"), "count": ("数量", "Items", "Elementi"),
    "revenue": ("营收", "Revenue", "Ricavi"), "cost": ("成本", "Cost", "Costi"),
    "profit": ("利润", "Profit", "Utile"), "margin": ("毛利", "Margin", "Margine"),
    "pct": ("比率", "Rate", "Tasso"), "rate": ("比率", "Rate", "Tasso"),
    "weight": ("重量", "Weight", "Peso"), "duration": ("时长", "Duration", "Durata"),
    "other": ("指标", "Measure", "Misura"),
    "missing_metric": ("指标名缺失", "Metric name missing", "Nome della metrica mancante"),
}
_AGGREGATIONS = {"sum": ("合计", "total", "totale"), "avg": ("平均", "average", "media"),
                 "daily_avg": ("日均", "daily average", "media giornaliera"),
                 "max": ("最高值", "maximum", "massimo"), "count": ("计数", "count", "conteggio")}
_SENTENCES = {
    "point": ("{a}为 {v}", "{a} recorded {v}", "{a} ha registrato {v}"),
    "highest": ("{a}最高，为 {v}", "{a} was highest at {v}", "{a} ha il valore più alto, {v}"),
    "lowest": ("{a}最低，为 {v}", "{a} was lowest at {v}", "{a} ha il valore più basso, {v}"),
    "tie_low": ("{a}并列最低，均为 {v}", "{a} tied for lowest at {v}", "{a} sono a pari merito con il valore più basso, {v}"),
    "flat_days": ("各日持平，均为 {v}", "All days were equal at {v}", "Valore invariato ogni giorno a {v}"),
    "flat_series": ("各点持平，均为 {v}", "All values were equal at {v}", "Valore costante a {v}"),
    "tie": ("{a}并列最高，均为 {v}", "{a} tied for highest at {v}", "{a} sono a pari merito con il valore più alto, {v}"),
    "is_multiple": ("{a}是{b}的 {v} 倍", "{a} was {v} times as high as {b}", "{a} è pari a {v} volte {b}"),
    "more_multiple": ("{a}比{b}多 {v} 倍", "{a} exceeded {b} by {v} times the value of {b}", "{a} supera {b} di {v} volte il valore di {b}"),
    "share": ("{a}占图内合计的 {v}", "{a} accounted for {v} of the chart total", "{a} rappresenta il {v} del totale del grafico"),
    "average_point_share": ("{a}占图中各平均值之和的 {v}", "{a} accounted for {v} of the sum of the displayed averages", "{a} rappresenta il {v} della somma delle medie mostrate"),
    "below_average": ("{a}明显低于平均值 {v}", "{a} were clearly below the average of {v}", "{a} sono nettamente sotto la media di {v}"),
    "percentage_points": ("{a}比{b}高 {v}", "{a} was {v} above {b}", "{a} supera {b} di {v}"),
    "first_last": ("从首期{a}到末期{b}，{direction}", "From first period {a} to last period {b}, {direction}", "Dal primo periodo {a} all’ultimo {b}, {direction}"),
    "adjacent": ("{b}较图中上一期{a}，{direction}", "In {b} compared with the previous plotted period {a}, {direction}", "Nel periodo {b} rispetto al precedente nel grafico {a}, {direction}"),
}
_DIRECTIONS = {"up": ("上升 {v}", "up {v}", "in aumento di {v}"),
               "down": ("下降 {v}", "down {v}", "in calo di {v}"),
               "flat": ("持平", "unchanged", "invariato")}


_MAX_LISTED_TIES = 3


def format_fact_number(value: Decimal, precision: int, locale: str) -> str:
    with localcontext() as context:
        context.prec = max(28, abs(value.adjusted()) + precision + 3)
        rounded = value.quantize(Decimal(1).scaleb(-precision), rounding=ROUND_HALF_UP)
    number = format(rounded, ",f")
    return number.translate(str.maketrans(",.", ".,")) if locale == "it-IT" else number


def render_fact(fact: ChartFact, locale: str, *, prefix: bool = True) -> str:
    lang = {"zh-CN": 0, "en-US": 1, "it-IT": 2}.get(locale, 0)
    directional = fact.relation.startswith(("first_last_", "adjacent_"))
    value = abs(fact.value) if directional else fact.value
    display_unit = fact.unit
    precision = 0 if lang and display_unit == "万元" else fact.precision
    if lang and display_unit in {"亿元", "万元", "元", "¥", "￥"}:
        value *= {"亿元": 100000000, "万元": 10000}.get(display_unit, 1)
        display_unit = "CNY"
    number = format_fact_number(value, precision, locale)
    unit = ((" 个百分点", " percentage points", " punti percentuali")[lang]
            if display_unit == "pp" else "" if display_unit in {"", "multiple"}
            else "%" if display_unit == "%" else f" {display_unit}")
    names = fact.entities or fact.periods
    relation = fact.relation.removesuffix("_difference").removesuffix("_percent")
    if relation == "lowest" and len(names) > 1:
        relation = "tie_low"
    tied = relation in {"tie", "tie_low"}
    a = ("、" if lang == 0 else ", ").join(names[:_MAX_LISTED_TIES]) if tied or relation == "below_average" else names[0]
    if tied and len(names) > _MAX_LISTED_TIES:
        # B289: 并列太多时 (实测 18 天) 整串列出读不下去: 只点前 3 个, 其余给总数。
        total = len(names)
        is_date = _daily_labels(names)
        a += (f"等 {total} {'天' if is_date else '个'}",
              f" and others ({total} {'days' if is_date else 'items'} in total)",
              f" e altri ({total} {'giorni' if is_date else 'elementi'} in totale)")[lang]
    b = names[1] if len(names) > 1 else ""
    direction = _DIRECTIONS.get(fact.direction, ("", "", ""))[lang].format(v=number + unit)
    sentence = _SENTENCES[relation][lang].format(a=a, b=b, v=number + unit, direction=direction)
    metric = _METRICS[fact.metric][lang] if fact.metric in _METRICS else fact.metric
    aggregation = _AGGREGATIONS.get(fact.aggregation, ("", "", ""))[lang]
    label = f"{metric}{aggregation}" if lang == 0 else " ".join(filter(None, (metric, aggregation)))
    return f"{f'{label} · ' if prefix else ''}{sentence}{'。' if lang == 0 else '.'}"


class SelectableFact(Protocol):
    @property
    def id(self) -> str: ...

    @property
    def direction(self) -> str: ...


Fact = TypeVar("Fact", bound=SelectableFact)


def select_facts(facts: list[Fact], answer: dict | None) -> list[tuple[Fact, str]]:
    """Each row is independent. No model-supplied prose is ever sent to the renderer."""
    rows = answer.get("selections") if answer else None
    if not isinstance(rows, list):
        return []
    by_id = {fact.id: fact for fact in facts}
    selected = []
    for row in rows:
        if not isinstance(row, dict) or set(row) - {"id", "direction", "connector"}:
            continue
        fact_id = row.get("id")
        fact = by_id.get(fact_id) if isinstance(fact_id, str) else None
        connector = row.get("connector", "")
        if fact is None or row.get("direction", fact.direction) != fact.direction or connector not in ("", "also"):
            continue
        selected.append((by_id.pop(fact_id), connector))
        if len(selected) == 3:
            break
    return selected


@dataclass(frozen=True)
class ChartOption:
    id: str
    description: str
    direction: str = "neutral"


def render_selection(selected: list[tuple[ChartFact, str]] | list[tuple[ChartOption, str]], locale: str) -> str:
    return " ".join(
        (CONNECTORS.get(locale, "") if index and connector == "also" else "")
        + (fact.description if isinstance(fact, ChartOption) else render_fact(fact, locale, prefix=index == 0))
        for index, (fact, connector) in enumerate(selected)
    )
