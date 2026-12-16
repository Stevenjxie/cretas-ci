"""按问题出图：用户问的是哪个维度、哪个指标、哪个月，就用整份数据现算那一张图。

问题 51 (LSM-COSTBI-F, 2026-11-18)：上传数据问答里，「各产品的销售额占比是多少？」
答案文字算对了 (藤椒掌中宝 43.97% …)，图却是「Top 5 省份」柱图 + 前 50 行的「销售单价占比」
饼图；「10月份哪个客户买得最多」配的也是「Top 5 省份」。图和问题对不上，图下的分析
(ChartInsight，按图里的数现算) 也就跟着答非所问。

本模块只做确定性的分组汇总 (pandas，全量行，不抽样)，不调 LLM：
  · 维度：问题里说「产品/客户/区域/省份/门店/分类」→ 数据里对应的名称列 (不选编码列)；
  · 指标：默认金额列 (销售金额/销售额/金额/营收…，不选单价)；问「数量/件数」用数量列，
    问「成本」用成本列；
  · 月份：「10月 / 10月份」→ 按日期列筛那个月 (多年时取有该月数据的最近一年)；
  · 图型：问「占比/份额/构成/比例/分布」→ 饼图；其余 (最多/最高/排名/哪个…) → 降序柱图。
认不出维度或指标就返回 None，调用方保持原来的图，不硬造。
"""
from __future__ import annotations

import logging
import math
import re
from decimal import Decimal, ROUND_HALF_UP
from typing import Any, Dict, Iterable, List, Optional, Tuple

from common.ai_output_language import DEFAULT_AI_LOCALE

# 问题里的说法 → 语义维度
_QUERY_DIM_WORDS: List[Tuple[str, Tuple[str, ...]]] = [
    ("product", ("产品", "商品", "菜品", "品项", "sku", "SKU", "单品")),
    ("customer", ("客户", "买家", "采购方", "经销商")),
    ("category", ("分类", "类别", "品类")),
    ("store", ("门店", "店铺", "分店")),
    ("province", ("省份", "城市", "地区")),
    ("region", ("区域", "大区", "片区")),
    ("supplier", ("供应商",)),
]

# 语义维度 → 数据列名里会出现的词
_COLUMN_DIM_WORDS: Dict[str, Tuple[str, ...]] = {
    "product": ("产品名称", "商品名称", "菜品名称", "品名", "产品", "商品", "菜品", "物料名称"),
    "customer": ("客户名称", "客户", "买家", "采购方", "经销商"),
    "category": ("分类", "类别", "品类"),
    "store": ("门店名称", "门店", "店铺", "分店"),
    "province": ("省份", "城市", "地区"),
    "region": ("区域", "大区", "片区"),
    "supplier": ("供应商名称", "供应商"),
}

DIM_LABELS: Dict[str, str] = {
    "product": "产品", "customer": "客户", "category": "分类", "store": "门店",
    "province": "省份", "region": "区域", "supplier": "供应商",
}

_CODE_COLUMN_WORDS = ("编码", "编号", "代码", "ID", "id", "单号")

_AMOUNT_COLUMN_WORDS = ("销售金额", "销售额", "实收金额", "营业额", "营收", "收入", "金额")
_QTY_COLUMN_WORDS = ("销售数量", "数量", "件数", "销量")
_COST_COLUMN_WORDS = ("销售成本", "成本")
_NOT_MEASURE_WORDS = ("单价", "价格", "单位", "币种", "率", "%")

_SHARE_WORDS = ("占比", "份额", "构成", "比例", "比重", "分布", "结构")
_REVENUE = re.compile(r"销售额|销售金额|销售收入|营收|营业额|营业收入|\b(?:sales|revenue|vendite|fatturato|ricavi)\b", re.I)
PRODUCT_SHARE_CACHE_VERSION = "share-v3"
_SHARE_MONTH_NAMES = {
    "en": "january february march april may june july august september october november december".split(),
    "it": "gennaio febbraio marzo aprile maggio giugno luglio agosto settembre ottobre novembre dicembre".split(),
}
_SHARE_MONTHS = {name: index for names in _SHARE_MONTH_NAMES.values() for index, name in enumerate(names, 1)}
_EN_MONTH = "|".join(_SHARE_MONTH_NAMES["en"])
_IT_MONTH = "|".join(_SHARE_MONTH_NAMES["it"])
_EN_SALES = r"(?:sales revenue|sales|revenue)"
_EN_SHARE = r"(?:share|percentage|breakdown|composition)"
_IT_SALES = r"(?:vendite|fatturato|ricavi)"
_PRODUCT_SHARE_QUESTIONS = (
    re.compile(
        r"(?:(?P<month>1[0-2]|0?[1-9])\s*月(?:份)?[，,：:\s]*)?"
        r"(?:各个?|每个|全部|所有)\s*产品\s*(?:的\s*)?(?:销售额|销售金额|销售收入|营收|营业额|营业收入)"
        r"\s*(?:的\s*)?(?:占比|构成|份额|比例)(?:\s*(?:是)?多少)?"
        r"(?:\s*[（(]\s*(?P<end_month>1[0-2]|0?[1-9])\s*月(?:份)?\s*[）)])?"
        r"(?:[？?，,。\s]*(?:请\s*)?(?:用图表展示|用图展示|画饼图|画环形图|用饼图展示))?[？?。.!！\s]*"
    ),
    re.compile(
        rf"(?:(?:in|for)\s+(?P<month>{_EN_MONTH})[,\s]+)?"
        rf"(?:(?:what (?:is|was) (?:the )?)?{_EN_SALES} {_EN_SHARE} (?:by product|(?:for|of) (?:each product|every product|all products))"
        rf"|(?:what (?:is|was) (?:the )?)?{_EN_SHARE} of {_EN_SALES} (?:by product|(?:for|of) (?:each product|every product|all products))"
        rf"|what {_EN_SHARE} of {_EN_SALES} does (?:each|every) product account for"
        rf"|(?:what (?:is|was) )?(?:each|every) product['’]s (?:{_EN_SHARE} of {_EN_SALES}|{_EN_SALES} {_EN_SHARE}))"
        rf"(?:\s+(?:in|for)\s+(?P<end_month>{_EN_MONTH}))?"
        r"(?:[,.?\s]+(?:please )?(?:show|draw|plot)(?: it| this)? (?:as |in |with )?(?:a |the )?(?:pie chart|doughnut chart|donut chart|chart))?[.?!\s]*",
        re.IGNORECASE,
    ),
    re.compile(
        rf"(?:(?:a|in|per)\s+(?P<month>{_IT_MONTH})[,\s]+)?"
        rf"(?:(?:qual (?:è|era) )?(?:la )?(?:quota|percentuale|ripartizione|composizione) "
        rf"(?:delle |del |dei |di )?{_IT_SALES} (?:per prodotto|(?:di|per) (?:ogni|ciascun) prodotto|di tutti i prodotti))"
        rf"(?:\s+(?:a|in|per)\s+(?P<end_month>{_IT_MONTH}))?"
        r"(?:[,.?\s]+(?:per favore[, ]+)?(?:mostra(?:lo|la)?|disegna|visualizza) (?:in |con )?un grafico(?: a torta| ad anello)?)?[.?!\s]*",
        re.IGNORECASE,
    ),
)


def _product_share_match(query: str) -> Optional[re.Match]:
    for pattern in _PRODUCT_SHARE_QUESTIONS:
        match = pattern.fullmatch((query or "").strip())
        if match and not (match["month"] and match["end_month"]):
            return match
    return None


def is_product_revenue_share(query: str) -> bool:
    """Match only a complete, standalone request for revenue share across all products."""
    return _product_share_match(query) is not None


def product_revenue_share_month(query: str) -> Optional[int]:
    match = _product_share_match(query)
    if not match:
        return None
    month = match["month"] or match["end_month"]
    if month:
        return int(month) if month.isdecimal() else _SHARE_MONTHS[month.casefold()]
    return None


_MONTH_RE = re.compile(r"(?<![\d年-])(1[0-2]|0?[1-9])\s*月(?:份)?(?!\s*\d{1,2}\s*[日号])")
_DATE_COLUMN_WORDS = ("日期", "时间", "date", "Date", "月份")

PIE_MAX_SLICES = 12
BAR_MAX_BARS = 10

_UNIT_COLUMN = re.compile(
    r"(?:(?:计量|数量|库存|产量|金额|货币|价格|重量|体积|长度|基本|辅助|包装|产品|物料|采购|销售|报工)?单位"
    r"|币种|uom|udm|units?|unit[\s_-]*of[\s_-]*measure|unità(?: di misura)?|currency|valuta)"
    r"(?:\s*(?:\([^()]*\)|（[^（）]*）))?",
    re.I,
)


def is_unit_category(column: str) -> bool:
    return bool(_UNIT_COLUMN.fullmatch(column.strip()))


def meaningful_chart_category(column: str, values: Iterable[Any]) -> bool:
    if is_unit_category(column):
        return False
    labels = {str(value).strip() for value in values if value is not None and not (
        isinstance(value, float) and value != value
    )}
    labels.discard("")
    return len(labels) > 1


def pick_chart_category(data: list, columns: List[str]) -> Optional[str]:
    """Use the rows actually plotted to reject constant categories."""
    eligible = [col for col in columns if meaningful_chart_category(str(col), (row.get(col) for row in data))]
    for col in eligible:
        sample = [str(row[col]).strip() for row in data[:10] if row.get(col) is not None]
        if any(len(value) > 1 and not value.replace(".", "").replace("-", "").isdigit() for value in sample):
            return col
    return eligible[0] if eligible else None


def asked_dimension(query: str) -> Optional[str]:
    """问题里点名的语义维度 (第一个命中)。"""
    q = query or ""
    hits = []
    for sem, words in _QUERY_DIM_WORDS:
        for w in words:
            i = q.find(w)
            if i >= 0:
                hits.append((i, sem))
                break
    if not hits:
        return None
    hits.sort()
    return hits[0][1]


def _is_code_column(col: str) -> bool:
    return any(w in col for w in _CODE_COLUMN_WORDS)


def dimension_column(columns: List[str], semantic: str) -> Optional[str]:
    """数据列里对应语义维度的名称列；同一维度有多列时按词表顺序取，⛔ 不取编码列。"""
    for word in _COLUMN_DIM_WORDS.get(semantic, ()):
        for col in columns:
            name = str(col)
            if word in name and not _is_code_column(name) and not is_unit_category(name):
                return name
    return None


def _measure_column(df, query: str) -> Optional[str]:
    import pandas as pd

    numeric = [c for c in df.columns
               if pd.api.types.is_numeric_dtype(df[c]) and not any(w in str(c) for w in _NOT_MEASURE_WORDS)]
    q = query or ""
    if any(w in q for w in ("数量", "件数", "销量", "多少件", "多少箱")):
        order = _QTY_COLUMN_WORDS + _AMOUNT_COLUMN_WORDS
    elif "成本" in q:
        order = _COST_COLUMN_WORDS + _AMOUNT_COLUMN_WORDS
    else:
        order = _AMOUNT_COLUMN_WORDS
    for word in order:
        for col in numeric:
            if word in str(col) and df[col].notna().any():
                return str(col)
    return None


# 问题里的指标说法 -> 列名里会出现的词 (只匹配列的「基础名」, 括号里的公式不算)
_METRIC_SYNONYMS: List[Tuple[Tuple[str, ...], Tuple[str, ...]]] = [
    (("产量", "产出", "生产了", "出品", "良品"), ("良品", "产量", "产出")),
    (("出成率", "良率"), ("出成率", "良率")),
    (("废品",), ("废品",)),
    (("次品",), ("次品",)),
    (("人数", "多少人"), ("人数",)),
    (("出勤", "人均"), ("出勤",)),
    (("批次", "多少批"), ("批次",)),
    (("产能", "利用率"), ("产能",)),
    (("停机",), ("停机",)),
    (("成本", "毛利", "利润"), ("成本", "毛利", "利润")),
    (("醒发", "发酵"), ("醒发",)),
    (("温湿度", "温度"), ("温度",)),
    (("温湿度", "湿度"), ("湿度",)),
]


def _column_base_name(col: str) -> str:
    """去掉括号里的公式和结尾的英文单位: 出成率(良品/(良品+废品+次品)) -> 出成率, 良品kg -> 良品。"""
    base = re.split(r"[（(]", str(col), maxsplit=1)[0]
    return re.sub(r"[A-Za-z]+$", "", base).strip()


_OPPOSITE_METRICS = tuple(tuple(re.compile(pattern, re.I) for pattern in pair) for pair in (
    (r"停机|宕机|\b(?:downtime|fermo)\b", r"开机|运行时长|运行时间|\b(?:uptime|run time|tempo di funzionamento)\b"),
    (r"(?<!不)良品|合格品|\bgood (?:units|weight|output)\b|\bprodotti conformi\b",
     r"废品|报废|不良品|\b(?:scrap|rejects?|scarti)\b"),
    (r"计划量|计划产|计划数|计划\s*(?:与|和|对比|[（(])|^计划$|\b(?:plan|planned|pianificat[oaie])\b",
     r"实[际产](?:量|产|数|完成)|实际\s*(?:差|对比|多少|量|[（(]|$)|\b(?:actual|effettiv[oaie])\b"),
))
_RATE_COLUMN = re.compile(r"率|%|占比|比例|\b(?:rate|ratio|yield|percent(?:age)?|pct|margin|resa|quota|percentuale|tasso)\b", re.I)


def is_rate_column(name: str) -> bool:
    from unicodedata import normalize

    name = normalize("NFKC", name)
    base = name.split("(", 1)[0].replace("_", " ")
    words = re.sub(r"(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])", " ", base)
    return "%" in name or bool(_RATE_COLUMN.search(words))


def normalize_grouped_total_question(
    question: str, columns: Iterable[str], field_meta: Optional[List[Dict[str, Any]]] = None,
) -> str:
    """Route explicit grouping of a source column to the verified upload rollup."""
    matches = (
        r"按\s*(?P<group>.+?)\s*(?P<grouped>分组)\s*[,，]\s*各\s*(?P<detail>.+?)\s*(?:合计|总计|总和)"
        r"\s*(?:分别)?\s*是?多少\s*[？?]?",
        r"按\s*(?P<group>.+?)\s*统计\s*(?P<detail>.+?)\s*(?:合计|总计|总和)"
        r"(?:\s*(?:分别)?\s*是?多少)?\s*[？?]?",
    )
    match = next((found for pattern in matches if (found := re.fullmatch(pattern, question.strip()))), None)
    if match is None:
        return question
    fields = {str(column) for column in columns}
    group = match["group"].strip().removeprefix("「").removesuffix("」")
    if group not in fields or "「" in group or "」" in group:
        return question
    role = next((field for field in field_meta or [] if field.get("original_name") == group), {})
    if role.get("is_measure") and not role.get("is_dimension"):
        return question
    detail = match["detail"].strip()
    if match.groupdict().get("grouped"):
        base = re.sub(r"(?:名称|编号|编码|代码|ID)$", "", group, flags=re.I)
        prefixes = {group, base, f"「{group}」", f"「{base}」", "组", "分组"}
        metric = next((detail[len(prefix):].strip().removeprefix("的").strip()
                       for prefix in sorted(prefixes - {""}, key=len, reverse=True)
                       if detail.startswith(prefix)), "")
    else:
        metric = detail
    metric = metric.removeprefix("「").removesuffix("」")
    if metric not in fields or metric == group or "「" in metric or "」" in metric:
        return question
    return f"按「{group}」汇总「{metric}」"


def with_ask_chart_title_fit(chart: dict) -> dict:
    """Let long, localized axis-chart titles wrap inside narrow canvases."""
    option = chart.get("option")
    title = option.get("title") if isinstance(option, dict) else None
    if chart.get("type") not in {"bar", "line"} or not isinstance(title, dict) or not title.get("text"):
        return chart
    if option.get("media"):
        return chart
    desktop_style = title.get("textStyle") or {}
    media = [
        {"query": {"maxWidth": 360},
         "option": {"title": {"textStyle": {**desktop_style, "width": 218, "overflow": "break"}}}},
        {"query": {"maxWidth": 240},
         "option": {"title": {"textStyle": {**desktop_style, "width": 178, "overflow": "break"}}}},
        {"option": {"title": {"textStyle": {**desktop_style,
                                            "width": desktop_style.get("width"),
                                            "overflow": desktop_style.get("overflow", "none")}}}},
    ]
    return {**chart, "option": {**option, "media": media}}


def format_ask_chart_annotations(option: dict, locale: str) -> None:
    """Keep the primary mean and give its caption a row above the plot."""
    series = option.get("series") or []
    if not series or series[0].get("type") not in {"bar", "line"}:
        return
    for index, item in enumerate(series):
        mark_line = item.get("markLine", {})
        lines = mark_line.get("data", [])
        mean_line = next((line for line in lines if isinstance(line, dict) and line.get("type") == "average"), None)
        if mean_line is None:
            continue
        if index > 0:
            other_lines = [line for line in lines if not isinstance(line, dict) or line.get("type") != "average"]
            if other_lines:
                mark_line["data"] = other_lines
            else:
                del item["markLine"]
            continue
        values = [value for value in item["data"] if isinstance(value, (int, float)) and math.isfinite(value)]
        if not values:
            continue
        average = sum(values) / len(values)
        value = f"{average:.2f}".rstrip("0").rstrip(".")
        caption = {"zh-CN": "均值", "en-US": "Average", "it-IT": "Media"}.get(locale, "均值")
        if locale == "it-IT":
            value = value.replace(".", ",")
        metric = item.get("name") or ""
        suffix = "%" if is_rate_column(metric) else ""
        # Pin the line to the mean of the plotted series even when the zoom
        # slider changes the set of currently visible bars.
        mean_line.pop("type")
        mean_line.update(name=caption, yAxis=average, label={"show": False})
        mark_line["symbol"] = ["none", "none"]
        title = option.setdefault("title", {})
        title.update(subtext=f"{metric} · {caption} {value}{suffix}" if metric else f"{caption} {value}{suffix}",
                     subtextStyle={"fontSize": 12}, itemGap=4)
        option.setdefault("grid", {})["top"] = 66

    count = len((option.get("xAxis") or {}).get("data") or [])
    if count > 6:
        for item in series:
            item.pop("markPoint", None)
    if count * len(series) > 6 or any(item.get("markPoint") for item in series):
        for item in series:
            if item.get("type") == "bar":
                item.setdefault("label", {})["show"] = False
    if option.get("dataZoom"):
        option["grid"]["bottom"] = 62
        option["dataZoom"][0].update(bottom=30, height=16)


def build_general_axis_chart(builder, kind: str, data: list, frame, label: Optional[str],
                             columns: List[str], title: str) -> dict:
    """Build absolute and percentage series independently so scaling cannot cross units."""
    rates = [column for column in columns if is_rate_column(column)]
    if kind == "pie" or not rates:
        return builder.build(kind, data, x_field=label, y_fields=columns, title=title)

    import pandas as pd

    rate_data = [dict(row) for row in data]
    for column in rates:
        all_values = pd.to_numeric(frame[column], errors="coerce")
        factor = 100 if all_values.abs().max() <= 1.5 else 1
        sample = pd.to_numeric(pd.Series([row.get(column) for row in rate_data]), errors="coerce")
        for row, value in zip(rate_data, sample):
            row[column] = round(float(value) * factor, 2) if pd.notna(value) else None
    rate_kind = "line" if len(rates) != len(columns) else kind
    rate_chart = builder.build(rate_kind, rate_data, x_field=label, y_fields=rates, title=title)
    absolute = [column for column in columns if column not in rates]
    if not rate_chart.get("success"):
        return builder.build(kind, data, x_field=label, y_fields=absolute, title=title) if absolute else rate_chart
    rate_option = rate_chart["config"]
    rate_axis = {"type": "value", "name": "%", "axisLabel": {"formatter": "{value}%"}}
    for series in rate_option["series"]:
        series["label"] = {**series.get("label", {}), "formatter": "{c}%"}
    rate_option["yAxis"] = rate_axis
    _set_axis_tooltip(rate_option, ["%"] * len(rates))
    if not absolute:
        return rate_chart

    chart = builder.build(kind, data, x_field=label, y_fields=absolute, title=title)
    if not chart.get("success"):
        return rate_chart
    option = chart["config"]
    if option.get("xAxis", {}).get("data") != rate_option.get("xAxis", {}).get("data"):
        return chart  # Never align by position when the chart builder dropped different rows.
    axis = option["yAxis"]
    scale_name = axis.get("name") or ""
    scale = "亿" if "亿" in scale_name else "万" if "万" in scale_name else ""
    unit = "kg" if all(re.search(r"kg|公斤|千克", column, re.I) for column in absolute) else ""
    axis["axisLabel"] = {**axis.get("axisLabel", {}), "formatter": "{value}" + scale + unit}
    axis["name"] = scale + unit or "原单位"
    option["yAxis"] = [{**axis, "position": "left"}, {**rate_axis, "position": "right", "splitLine": {"show": False}}]
    if rate_option.get("possibleTotalRow"):
        option["possibleTotalRow"] = True
    option["series"].extend({**series, "yAxisIndex": 1} for series in rate_option["series"])
    option["legend"]["data"] = [series["name"] for series in option["series"]]
    _set_axis_tooltip(option, [scale + unit] * len(absolute) + ["%"] * len(rates))
    return chart


def _set_axis_tooltip(option: dict, units: list[str]) -> None:
    tooltip = option.setdefault("tooltip", {})
    tooltip.pop("valueFormatter", None)
    values = [f"{{a{i}}}: {{c{i}}}{unit}" for i, unit in enumerate(units)]
    tooltip.update(renderMode="richText", formatter="\n".join(["{b0}", *values]))


def requested_metric_patterns(query: str) -> list[re.Pattern]:
    query = (query or "").replace("_", " ")
    return [pattern for pair in _OPPOSITE_METRICS for pattern in pair if pattern.search(query)]


def metric_matches(pattern: re.Pattern, column: str) -> bool:
    base = re.split(r"[（(]", column.replace("_", " "), maxsplit=1)[0].strip()
    return bool(pattern.search(base))


def explicitly_requested_metrics(query: str, columns) -> set[str]:
    requested = requested_metric_patterns(query)
    return {column for column in columns if any(metric_matches(metric, column) for metric in requested)}


def _opposing_patterns(requested: list[re.Pattern]) -> list[re.Pattern]:
    return [other for pair in _OPPOSITE_METRICS for side, other in (pair, pair[::-1])
            if side in requested and other not in requested]


def guard_requested_chart_metrics(query: str, charts: List[Dict[str, Any]]) -> tuple:
    """Keep charts for an explicit metric only when their series cover it."""
    requested = requested_metric_patterns(query)
    if not requested:
        return charts, False
    opposed = _opposing_patterns(requested)
    matching = []
    covered = set()
    for chart in charts:
        option = chart.get("option") or {}
        names = [str(series.get("name", "")) for series in option.get("series", [])]
        if not names or any(metric_matches(metric, name) for name in names for metric in opposed):
            continue
        hits = {metric for metric in requested if any(metric_matches(metric, name) for name in names)}
        if hits:
            matching.append(chart)
            covered.update(hits)
    return (matching, False) if len(covered) == len(requested) else ([], True)


def relevant_measure_columns(query: str, numeric_cols: List[str], *, upload_grounding: bool = True) -> List[str]:
    """问题点名的指标对应哪几列 (保持列原顺序); 一列都对不上返回 [] (调用方保持原来的默认选列)。

    问「哪天产量最高」就该是 良品kg, 而不是永远取表里前 3 个数值列 (人数/出勤率/批次数)。
    """
    q = query or ""
    requested = requested_metric_patterns(q) if upload_grounding else []
    opposed = _opposing_patterns(requested)
    picked: List[str] = []
    for col in numeric_cols:
        if any(metric_matches(metric, col) for metric in opposed):
            continue
        base = _column_base_name(col)
        hit = (len(base) >= 2 and base in q) or any(metric_matches(metric, col) for metric in requested)
        if not hit:
            for triggers, col_words in _METRIC_SYNONYMS:
                if any(t in q for t in triggers) and any(w in base for w in col_words):
                    hit = True
                    break
        if hit:
            picked.append(col)
    return picked


def measure_columns_only(cols: List[str], field_meta: Optional[List[Dict[str, Any]]]) -> List[str]:
    """页脚「数据驱动」只对指标列聚合: 字段定义说不是 is_measure 的列 (批号/编号等维度) 不进图。

    味美 11-19 复测: 批号在库里是 TEXT 维度, 但图按 pandas 数值类型选列, 批号被当指标画进
    「数据概览」, 页脚就写出「刀切最高, 18870.95万」(刀切行批号相加)。字段定义里没有这一列时
    (没有角色信息) 按列名挡编码类, 其余保留。
    """
    from smartbi.services.row_level_qa import is_code_column
    roles = {str(f.get("original_name")): f for f in (field_meta or []) if f.get("original_name")}
    out: List[str] = []
    for c in cols:
        f = roles.get(str(c))
        if f is not None and not f.get("is_measure"):
            continue
        if is_code_column(str(c)):
            continue
        out.append(c)
    return out


_OVERVIEW_WORDS = ("概况", "概览", "整体", "总体", "总结", "怎么样", "如何", "报告", "洞察", "分析一下", "看一下", "看看")
_RANKING_WORDS = ("最高", "最多", "最大", "最低", "最少", "最小", "排名", "排行", "哪个", "哪些", "哪条", "哪台",
                  "哪天", "哪家", "哪种", "哪类", "top", "Top", "TOP")
_MONEY_DEFAULT_WORDS = ("销售金额", "销售额", "营业额", "营业收入", "实收", "主营业务收入", "金额")


def is_unrelated_to_measures(query: str, matched_measures: bool, measure_count: Optional[int] = None) -> bool:
    """问题没点出任何指标列 -> 兜底「数据概览」图 (前 3 个数值列) 与问题无关, 不该出。

    区分两种「没匹配上」: 问题明确问的是别的指标 (matched_measures=True 且没选它, 由调用方处理),
    和我们识别不出问的是哪一列。后者只在问题确实与指标无关时才不出图:
    只有一个指标列 (问什么都是它)、排名类问法 (哪条产线损耗最高)、概览类问法 (概况/整体) 都保留。
    """
    q = (query or "").strip()
    if matched_measures or not q:
        return False
    if measure_count is not None and measure_count <= 1:
        return False
    if any(w in q for w in _RANKING_WORDS):
        return False
    return not any(w in q for w in _OVERVIEW_WORDS)


def top5_chart_relevant(query: str, measures: List[str], primary_measure: Optional[str], *,
                        upload_grounding: bool = True) -> bool:
    """库里聚合的「Top 5 维度 (按 primary_measure)」图该不该配给这个问题。

    1. 问题明确点名了指标: 有 primary_measure 才出, 点名的是别的指标就不出 (金额类默认口径不再抢占);
    2. 识别不到问的是哪一列: 只有一个指标 / 金额类默认口径 / 排名类问法 / 概览类问法才保留;
       与指标无关的问题 (如问「当日说明有什么特殊情况」) 不出, 否则页脚固定讲第一个指标 (味美日汇总的「各周人数」)。
    """
    if not primary_measure:
        return False
    if upload_grounding and is_rate_column(primary_measure):
        return False  # Top-N is based on sums, which do not represent rates.
    if upload_grounding and (requested := requested_metric_patterns(query)):
        return any(metric_matches(metric, primary_measure) for metric in requested)
    asked = relevant_measure_columns(query or "", list(measures or []), upload_grounding=upload_grounding)
    if asked:
        return primary_measure in asked
    if len(measures or []) <= 1 or any(w in primary_measure for w in _MONEY_DEFAULT_WORDS):
        return True
    return not is_unrelated_to_measures(query or "", False, len(measures or []))


def asked_month(query: str) -> Optional[int]:
    m = _MONTH_RE.search(query or "")
    return int(m.group(1)) if m else None


def _date_column(df) -> Optional[str]:
    import pandas as pd

    for col in df.columns:
        if any(w in str(col) for w in _DATE_COLUMN_WORDS):
            parsed = pd.to_datetime(df[col], errors="coerce")
            if parsed.notna().sum() >= max(1, len(df) // 2):
                return str(col)
    return None


def _filter_month(df, month: int):
    """返回 (筛后的 df, 年份)；没有日期列或该月没数据返回 (None, None)。"""
    import pandas as pd

    col = _date_column(df)
    if not col:
        return None, None
    dates = pd.to_datetime(df[col], errors="coerce")
    in_month = dates.dt.month == month
    if not in_month.any():
        return None, None
    year = int(dates[in_month].dt.year.max())
    mask = in_month & (dates.dt.year == year)
    return df[mask], year


def _fmt_num(v: float) -> str:
    if abs(v - round(v)) < 1e-9:
        return f"{int(round(v)):,}"
    return f"{v:,.2f}"


def plan_question_chart(query: str, sample_df) -> Optional[Dict[str, Any]]:
    """从问题 + 样本 (只看列名和类型) 定口径；认不出维度/指标返回 None。

    样本只用来认列，⛔ 不用来算数 (流式路径的样本只有前 200 行)。
    """
    if sample_df is None or getattr(sample_df, "empty", True) or not query:
        return None
    product_share = is_product_revenue_share(query)
    semantic = "product" if product_share else asked_dimension(query)
    if not semantic:
        return None
    dim_col = dimension_column([str(c) for c in sample_df.columns], semantic)
    if not dim_col:
        return None
    measure = _measure_column(sample_df, query)
    if not measure or (product_share and not _REVENUE.search(measure)):
        return None
    month = product_revenue_share_month(query) if product_share else asked_month(query)
    date_col = _date_column(sample_df) if month is not None else None
    if month is not None and not date_col:
        return None
    return {
        "semantic": semantic,
        "dimension": dim_col,
        "measure": measure,
        "month": month,
        "date_column": date_col,
        "wants_share": product_share or any(w in query for w in _SHARE_WORDS),
        **({"product_share": True} if product_share else {}),
    }


def _share_number(value: Decimal, digits: int, locale: str, *, group: bool = False) -> str:
    text = format(value, f"{',' if group else ''}.{digits}f")
    return text.translate(str.maketrans(",.", ".,")) if locale == "it-IT" else text


def _product_share_chart(plan: dict, groups: list, year: Optional[int], rows: int, locale: str) -> Optional[dict]:
    pairs = sorted(((str(label), Decimal(str(value))) for label, value in groups
                    if label is not None and str(label).strip() and math.isfinite(value)),
                   key=lambda pair: pair[1], reverse=True)
    if not pairs or is_unit_category(plan["dimension"]):
        return None
    measure = plan["measure"]
    total = sum(value for _, value in pairs)
    has_share = total > 0 and all(value >= 0 for _, value in pairs)
    unit_match = re.search(r"[（(]\s*(万元|元|CNY)\s*[）)]\s*$|(?<![亿千百十万])(万元)$", measure, re.I)
    unit = next((unit for unit in unit_match.groups() if unit), "") if unit_match else ""
    scale = 10_000 if unit == "万元" and locale != DEFAULT_AI_LOCALE else 1
    if unit and locale != DEFAULT_AI_LOCALE:
        unit = "CNY"
    digits = 0 if scale > 1 and all(value * scale == (value * scale).to_integral_value()
                                  for _, value in pairs) else 2

    def percentage(value: Decimal) -> Decimal:
        return (value / total * 100).quantize(Decimal("0.1"), rounding=ROUND_HALF_UP)

    points = []
    for name, value in pairs:
        pct = percentage(value) if has_share else None
        amount = _share_number(value * scale, digits, locale, group=True)
        points.append({"name": name, "value": float(value),
                       "shareText": f"{_share_number(pct, 1, locale)}%" if pct is not None else "",
                       "amountText": f"{amount} {unit}" if unit else amount})
    title, no_share, rounding, rest = {
        "zh-CN": (f"各产品{measure}占比", "销售额含负值或合计为零，未计算占比。",
                  "各项占比四舍五入后，合计可能偏离 100.0%。", "其余 {count} 项合计占 {share}"),
        "en-US": ("Sales share by product", "Shares are unavailable when sales include negative values or total zero.",
                  "Rounding can make the shares add up to a value other than 100.0%.",
                  "The remaining {count} products account for {share}"),
        "it-IT": ("Quota delle vendite per prodotto", "Le quote non sono calcolabili con valori negativi o con un totale pari a zero.",
                  "Per effetto dell’arrotondamento, la somma delle quote può differire dal 100,0%.",
                  "Gli altri {count} prodotti rappresentano il {share}"),
    }[locale]
    if not has_share:
        title = {"zh-CN": "各产品销售额", "en-US": "Sales by product", "it-IT": "Vendite per prodotto"}[locale]
    if year and plan.get("month"):
        title = f"{year}-{plan['month']:02d} · {title}"
    separator, end = ("；", "。") if locale == DEFAULT_AI_LOCALE else ("; ", ".")

    def detail(point: dict) -> str:
        share = point["shareText"]
        amount = point["amountText"]
        name = point["name"]
        if not share:
            return f"{name} · {amount}"
        if locale == DEFAULT_AI_LOCALE:
            return f"{name}占 {share}（{amount}）"
        return f"{name} · {share} ({amount})"

    parts = [detail(point) for point in points[:2]]
    if has_share and len(points) > 2:
        rest_pct = _share_number(percentage(sum(value for _, value in pairs[2:])), 1, locale)
        parts.append(rest.format(count=len(points) - 2, share=f"{rest_pct}%"))
    prefix = f"按{measure}看，" if locale == DEFAULT_AI_LOCALE else f"{title} · "
    if year and plan.get("month") and locale == DEFAULT_AI_LOCALE:
        prefix = f"{year}年{plan['month']}月{prefix}"
    answer = prefix + separator.join(parts) + end
    displayed = [value for _, value in pairs[:2]]
    if len(pairs) > 2:
        displayed.append(sum(value for _, value in pairs[2:]))
    note = no_share if not has_share else (
        rounding if sum(percentage(value) for _, value in pairs) != 100
        or sum(percentage(value) for value in displayed) != 100 else ""
    )
    if note:
        answer += f"\n\n{note}"
    points[0]["questionShareFinding"] = detail(points[0]) + end + (f" {note}" if note else "")
    pie = has_share and len(points) <= PIE_MAX_SLICES
    chart_type = "pie" if pie else "bar"
    series = {"name": measure, "type": chart_type, "data": points if pie else points[:BAR_MAX_BARS],
              "label": {"show": True, "formatter": "__FMT__question_share_label"}}
    option = {"title": {"text": title, "left": "center"}, "series": [series],
              "tooltip": {"trigger": "item", "renderMode": "richText", "formatter": "__FMT__question_share_tooltip"}}
    if pie:
        series.update(radius=["38%", "66%"], center=["50%", "48%"], stillShowZeroSum=False)
        option["legend"] = {"type": "scroll", "bottom": 0}
    else:
        series["label"]["position"] = "top"
        option.update(xAxis={"type": "category", "data": [point["name"] for point in series["data"]]},
                      yAxis={"type": "value", "name": measure},
                      grid={"left": "3%", "right": "4%", "bottom": "3%", "containLabel": True})
    return {"type": chart_type, "title": title, "option": option, "question_chart": {
        "dimension": plan["dimension"], "measure": measure, "month": plan.get("month"), "year": year,
        "rows": rows, "groups": len(pairs), "total": float(total), "display_answer": answer,
        "shares": [{"label": label, "value": float(value), "pct": float(value / total * 100) if has_share else None}
                   for label, value in pairs],
    }}


def chart_from_groups(plan: Dict[str, Any], groups: List[Tuple[str, float]],
                      year: Optional[int], rows: int, *, locale: str = DEFAULT_AI_LOCALE) -> Optional[Dict[str, Any]]:
    """按口径和分组合计出图；少于 2 组 (画不出对比) 返回 None。"""
    if plan.get("product_share"):
        return _product_share_chart(plan, groups, year, rows, locale)
    pairs = [(str(k), round(float(v), 2)) for k, v in groups if k is not None and v]
    pairs.sort(key=lambda p: p[1], reverse=True)
    if not meaningful_chart_category(plan["dimension"], (label for label, _ in pairs)):
        return None
    labels = [p[0] for p in pairs]
    values = [p[1] for p in pairs]
    labels_all, values_all = list(labels), list(values)
    measure = plan["measure"]
    dim_label = DIM_LABELS.get(plan["semantic"], plan["dimension"])
    period_label = f"{year}年{plan['month']}月 " if plan.get("month") and year else ""

    if plan.get("wants_share") and len(labels) <= PIE_MAX_SLICES:
        title = f"{period_label}各{dim_label}{measure}占比"
        option = {
            "title": {"text": title, "left": "center"},
            "tooltip": {"trigger": "item", "formatter": "{b}: {c} ({d}%)"},
            "legend": {"type": "scroll", "bottom": 0},
            "series": [{
                "name": measure,
                "type": "pie",
                "radius": ["38%", "66%"],
                "center": ["50%", "48%"],
                "label": {"formatter": "{b}\n{d}%"},
                "data": [{"name": n, "value": v} for n, v in zip(labels, values)],
            }],
        }
        chart_type = "pie"
    else:
        labels, values = labels[:BAR_MAX_BARS], values[:BAR_MAX_BARS]
        title = f"{period_label}各{dim_label}{measure}排名"
        option = {
            "title": {"text": title, "left": "center"},
            "tooltip": {"trigger": "axis", "axisPointer": {"type": "shadow"}},
            "grid": {"left": "3%", "right": "4%", "bottom": "3%", "containLabel": True},
            "xAxis": {"type": "category", "data": labels,
                      "axisLabel": {"interval": 0, "rotate": 20 if len(labels) > 5 else 0}},
            "yAxis": {"type": "value", "name": measure},
            "series": [{
                "name": measure,
                "type": "bar",
                "data": values,
                "label": {"show": True, "position": "top"},
            }],
        }
        chart_type = "bar"

    # 占比一律按「全部分组合计」这一个口径算 (图上的 {d}% 也是这个口径)；
    # 有负数 (退货冲减) 时合计不是「整体」，不给占比，如实只给金额。
    total = round(sum(values_all), 2)
    shares_ok = total > 0 and all(v > 0 for v in values_all)
    shares = [
        {"label": n, "value": v, "pct": round(v / total * 100, 2) if shares_ok else None}
        for n, v in zip(labels_all, values_all)
    ]
    return {
        "type": chart_type,
        "title": title,
        "option": option,
        "question_chart": {
            "dimension": plan["dimension"],
            "measure": measure,
            "month": plan.get("month"),
            "year": year,
            "rows": int(rows),
            "groups": len(pairs),
            "total": total,
            "shares": shares,
            "period_label": period_label.strip(),
            "chart_type": chart_type,
        },
    }


def build_question_chart(query: str, df, *, locale: str = DEFAULT_AI_LOCALE) -> Optional[Dict[str, Any]]:
    """df 就是全量数据时用 (非流式接口 / 前端直接传了数据)：pandas 现算。"""
    plan = plan_question_chart(query, df)
    if not plan:
        return None
    scope, year = df, None
    if plan["month"] is not None:
        scope, year = _filter_month(df, plan["month"])
        if scope is None or scope.empty:
            return None
    grouped = (scope.dropna(subset=[plan["dimension"]])
               .groupby(plan["dimension"], sort=False)[plan["measure"]].sum(min_count=1)
               .dropna())
    chart = chart_from_groups(plan, list(grouped.items()), year, len(scope), locale=locale)
    if chart:
        from smartbi.services.upload_summary_rows import affected_total_columns, summary_rows

        source = scope.dropna(subset=[plan["dimension"]])
        retained = summary_rows(source).retained_index(source)
        if affected_total_columns(source, [plan["measure"]], retained=retained):
            chart["option"]["possibleTotalRow"] = True
            chart["option"]["possibleTotalLabels"] = source.loc[retained, plan["dimension"]].astype(str).tolist()
    return chart


_NUMERIC_TEXT_RE = r"^\s*-?[0-9]+(\.[0-9]+)?\s*$"
_ISO_MONTH_PREFIX_RE = re.compile(r"^\d{4}-\d{2}")


async def build_question_chart_for_upload(conn, upload_id: int, factory_id: str,
                                          query: str, sample_df, *, locale: str = DEFAULT_AI_LOCALE) -> Optional[Dict[str, Any]]:
    """上传数据在库里：口径看样本，数在 SQL 里对整份上传汇总 (只读，带 factory_id)。"""
    plan = plan_question_chart(query, sample_df)
    if not plan:
        return None
    dim, measure, date_col = plan["dimension"], plan["measure"], plan["date_column"]
    params: List[Any] = [upload_id, factory_id, dim, measure]
    where = "d.upload_id = $1 AND u.factory_id = $2"
    year: Optional[int] = None
    if plan["month"] is not None:
        sample_dates = sample_df[date_col].dropna().astype(str).head(20)
        if sample_dates.empty or not all(_ISO_MONTH_PREFIX_RE.match(v) for v in sample_dates):
            return None  # 不是 YYYY-MM 开头的日期, 不在 SQL 里猜格式
        mm = f"{plan['month']:02d}"
        year_row = await conn.fetchrow(
            """
            SELECT MAX(substr(d.row_data ->> $3, 1, 4)) AS y
            FROM smart_bi_dynamic_data d
            JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
            WHERE d.upload_id = $1 AND u.factory_id = $2
              AND substr(d.row_data ->> $3, 6, 2) = $4
            """,
            upload_id, factory_id, date_col, mm,
        )
        if not year_row or not year_row["y"]:
            return None
        year = int(year_row["y"])
        params += [date_col, f"{year}-{mm}"]
        where += " AND substr(d.row_data ->> $5, 1, 7) = $6"
    rows = await conn.fetch(
        f"""
        SELECT d.row_data ->> $3 AS label,
               SUM(CASE WHEN (d.row_data ->> $4) ~ '{_NUMERIC_TEXT_RE}'
                        THEN (d.row_data ->> $4)::numeric END) AS total,
               COUNT(*) AS n
        FROM smart_bi_dynamic_data d
        JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
        WHERE {where} AND d.row_data ->> $3 IS NOT NULL
        GROUP BY 1
        """,
        *params,
    )
    groups = [(r["label"], r["total"] if plan.get("product_share") else float(r["total"]))
              for r in rows if r["total"] is not None]
    chart = chart_from_groups(plan, groups, year, sum(int(r["n"]) for r in rows), locale=locale)
    # GROUP BY cannot reveal a total label in another column. Only candidates
    # warrant a bounded source read, scoped to the same tenant and period.
    from smartbi.services.row_level_qa import load_upload_frame
    from smartbi.services.upload_summary_rows import (
        affected_total_columns, blank_total_labels, has_total_group, summary_rows,
    )

    if not chart or not has_total_group(groups):
        return chart
    try:
        scope = await load_upload_frame(conn, upload_id, factory_id)
        if year is not None:
            scope = scope[scope[date_col].astype(str).str.startswith(f"{year}-{mm}")]
        source = scope.dropna(subset=[dim])
        retained = summary_rows(source).retained_index(source)
        labels = blank_total_labels(source, dim, measure)
        if affected_total_columns(source, [measure], retained=retained):
            labels.extend(source.loc[retained, dim].astype(str))
        if labels:
            chart["option"]["possibleTotalRow"] = True
            chart["option"]["possibleTotalLabels"] = labels
    except Exception as exc:
        logging.getLogger(__name__).warning("Upload total check unavailable (%s)", type(exc).__name__)
    return chart


def _chart_type_from_option(option: Any) -> Optional[str]:
    if not isinstance(option, dict):
        return None
    series = option.get("series")
    if isinstance(series, list) and series and isinstance(series[0], dict):
        t = series[0].get("type")
        if t in ("pie", "bar", "line"):
            return t
    return None


def normalize_cached_charts(charts: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    """缓存模板的图 type 是 "echarts"、title 是 ECharts 的 title 对象 ——
    前端一图一分析 (ChartInsight) 只认 bar/line/pie，于是缓存图下面没有分析。
    按 option.series[0].type 改成真实图型，title 取文字。"""
    out = []
    for c in charts or []:
        if not isinstance(c, dict):
            continue
        item = dict(c)
        real = _chart_type_from_option(item.get("option"))
        if real and item.get("type") not in ("pie", "bar", "line"):
            item["type"] = real
        title = item.get("title")
        if isinstance(title, dict):
            item["title"] = str(title.get("text") or "")
        out.append(item)
    return out


def adapt_category_distribution(payload: Dict[str, Any], query: str) -> Dict[str, Any]:
    """「分类占比」类缓存答案按问题里点名的维度改写。

    缓存的 category_distribution 只按一个主维度 (本例「客户名称」) 算了份额，但
    data.all_dims 里每个维度的份额都算好了。问题点名的维度：
      · 在 all_dims 里且不是主维度 → 用那一维的份额重画饼图、重写一句结论；
      · 数据里根本没有 (如问「分类」，表里没有分类列) → 答案前如实说明按哪一维看的。
    """
    if not isinstance(payload, dict) or payload.get("template_code") != "category_distribution":
        return payload
    raw_data = payload.get("data")
    data: Dict[str, Any] = raw_data if isinstance(raw_data, dict) else {}
    raw_dims = data.get("all_dims")
    all_dims: Dict[str, Any] = raw_dims if isinstance(raw_dims, dict) else {}
    semantic = asked_dimension(query)
    if not semantic or not all_dims:
        return payload
    measure = str(data.get("measure") or "金额")
    target = dimension_column(list(all_dims.keys()), semantic)
    raw_shares = data.get("shares")
    shares: List[Any] = raw_shares if isinstance(raw_shares, list) else []
    primary = _primary_dim_of(data, all_dims, shares)
    asked_label = DIM_LABELS.get(semantic, semantic)

    if (target and is_product_revenue_share(query) and _REVENUE.search(measure)
            and product_revenue_share_month(query) is None):
        groups = [(row.get("label"), row["total"]) for row in all_dims.get(target, [])
                  if isinstance(row, dict) and row.get("total") is not None]
        chart = chart_from_groups({"dimension": target, "measure": measure, "product_share": True}, groups, None, 0)
        if chart:
            return {**payload, "answer": chart["question_chart"]["display_answer"], "charts": [chart],
                    "data": {**data, "primary_dim": target}}

    if not target:
        if primary:
            note = f"这份数据里没有「{asked_label}」这一列，下面按{primary}看{measure}占比。"
            return {**payload, "answer": f"{note}\n{payload.get('answer') or ''}".strip()}
        return payload
    if target == primary:
        return payload

    rows = [r for r in all_dims.get(target) or [] if isinstance(r, dict) and r.get("label") is not None]
    rows = sorted(rows, key=lambda r: float(r.get("total") or 0), reverse=True)
    if len(rows) < 2:
        return payload
    total = sum(float(r.get("total") or 0) for r in rows)
    if total <= 0:
        return payload
    labels = [str(r["label"]) for r in rows][:PIE_MAX_SLICES]
    values = [round(float(r.get("total") or 0), 2) for r in rows][:PIE_MAX_SLICES]
    pct = [v / total * 100 for v in values]
    title = f"各{asked_label}{measure}占比"
    option = {
        "title": {"text": title, "left": "center"},
        "tooltip": {"trigger": "item", "formatter": "{b}: {c} ({d}%)"},
        "legend": {"type": "scroll", "bottom": 0},
        "series": [{
            "name": measure, "type": "pie", "radius": ["38%", "66%"], "center": ["50%", "48%"],
            "label": {"formatter": "{b}\n{d}%"},
            "data": [{"name": n, "value": v} for n, v in zip(labels, values)],
        }],
    }
    answer = (f"按{measure}看，{labels[0]}占 {pct[0]:.1f}%（{_fmt_num(values[0])}），排第一；"
              f"{labels[1]}占 {pct[1]:.1f}%（{_fmt_num(values[1])}）")
    if len(labels) > 2:
        answer += f"；其余 {len(labels) - 2} 个{asked_label}合计占 {sum(pct[2:]):.1f}%"
    answer += "。"
    return {
        **payload,
        "answer": answer,
        "charts": [{"type": "pie", "title": title, "option": option}],
        "data": {**data, "primary_dim": target},
    }


def _primary_dim_of(data: Dict[str, Any], all_dims: Dict[str, Any], shares: List[Any]) -> Optional[str]:
    explicit = data.get("primary_dim") or data.get("dim")
    if isinstance(explicit, str) and explicit in all_dims:
        return explicit
    share_labels = [s.get("label") for s in shares if isinstance(s, dict)]
    for dim, rows in all_dims.items():
        labels = [r.get("label") for r in rows or [] if isinstance(r, dict)]
        if share_labels and labels[:len(share_labels)] == share_labels:
            return dim
    return None


# ---------------------------------------------------------------------------
# 文字结论与图同源 (问题 51 返工, LSM-COSTBI-F3)
# LLM 在流式路径里先于图出文字，且只看到样本/它自己的汇总，于是文字说「产品A 65.0%」
# 图却是「DEMO产品C 43.99%」。图是全量现算的 (本模块)，所以结论以图为准：
#   · chart_conclusion：由图数据 (question_chart.shares) 用代码写一句结论；
#   · answer_matches_chart：LLM 文字里的每个百分数都必须能在图数据里找到出处；
#   · reconcile_answer_with_chart：对不上就用代码结论替换，⛔ 不展示对不上的那句。
# ---------------------------------------------------------------------------
_PCT_IN_TEXT_RE = re.compile(r"(-?\d+(?:\.\d+)?)\s*[%％]")
_PCT_TOLERANCE = 0.15  # 个百分点；LLM 常把 43.97 写成 44.0


def _allowed_percents(shares: List[Dict[str, Any]]) -> List[float]:
    """文字里允许出现的百分数：各项占比，以及前 k 项合计 / 其余合计 (k < 项数)。

    ⛔ 不放行 100% (问题 51 余项, LSM-COSTBI-Q51-SHARE-TEXT)：改前「全部合计 = 100」和一条
    无条件的 100.0 都在白名单里，LLM 拿每个产品自己当分母写出「各产品占比均为 100%」也算
    「对得上」，被原样展示在 43.99% / 28.45% / 27.56% 的图上面。合计 100% 本身不是信息，
    文字里出现 100% 就交给代码结论。
    """
    pcts = [float(s["pct"]) for s in shares if s.get("pct") is not None]
    allowed = list(pcts)
    run = 0.0
    for p in pcts[:-1]:  # 前 k 项合计、其余合计 (LLM 常这么写)；k = 全部时就是 100/0，不算
        run += p
        allowed.append(run)
        allowed.append(100.0 - run)
    return allowed


# 「均为 / 都是 X%」：一句话给所有项同一个占比，只有各项占比真的都 ≈ X 才对得上
_UNIFORM_PCT_RE = re.compile(r"(?:均为|均是|都是|都为|皆为|均占|都占)\s*约?\s*(-?\d+(?:\.\d+)?)\s*[%％]")


def chart_conclusion(qc: Dict[str, Any]) -> Optional[str]:
    """由 question_chart 元数据 (和图同一份数) 写一句结论；数据不足返回 None。"""
    if display := qc.get("display_answer"):
        return display
    shares = qc.get("shares") or []
    if len(shares) < 2:
        return None
    measure = qc.get("measure") or "金额"
    period = qc.get("period_label") or ""
    prefix = f"{period}按{measure}看，" if period else f"按{measure}看，"
    top, second = shares[0], shares[1]
    if top.get("pct") is None:  # 有负数：不给占比
        return (f"{prefix}{top['label']}最高，{_fmt_num(top['value'])}；"
                f"其次是{second['label']}，{_fmt_num(second['value'])}。（数据含负值，未计算占比）")
    text = (f"{prefix}{top['label']}占 {top['pct']:.2f}%（{_fmt_num(top['value'])}），排第一；"
            f"{second['label']}占 {second['pct']:.2f}%（{_fmt_num(second['value'])}）")
    rest = shares[2:]
    if rest:
        text += f"；其余 {len(rest)} 项合计占 {sum(s['pct'] for s in rest):.2f}%"
    return text + "。"


def answer_matches_chart(answer: str, qc: Dict[str, Any]) -> bool:
    """文字里写的每个百分数都要是图数据里的占比 (或其前 k 项合计/其余合计)。"""
    shares = qc.get("shares") or []
    pcts_in_text = [float(m) for m in _PCT_IN_TEXT_RE.findall(answer or "")]
    if not pcts_in_text:
        return True
    if not any(s.get("pct") is not None for s in shares):
        return False  # 图没有占比口径 (含负数)，文字却报了占比
    pcts = [float(s["pct"]) for s in shares if s.get("pct") is not None]
    for m in _UNIFORM_PCT_RE.findall(answer or ""):
        if not all(abs(float(m) - p) <= _PCT_TOLERANCE for p in pcts):
            return False
    allowed = _allowed_percents(shares)
    return all(any(abs(p - a) <= _PCT_TOLERANCE for a in allowed) for p in pcts_in_text)


def reconcile_answer_with_chart(answer: str, chart: Optional[Dict[str, Any]]) -> Tuple[str, bool]:
    """返回 (最终文字, 是否被代码结论替换)。图不是按问题现算的/对得上就原样返回。"""
    if not chart or not isinstance(chart, dict):
        return answer, False
    qc = chart.get("question_chart")
    if isinstance(qc, dict) and (display := qc.get("display_answer")):
        return display, display != answer
    if not isinstance(qc, dict) or answer_matches_chart(answer, qc):
        return answer, False
    conclusion = chart_conclusion(qc)
    if not conclusion:
        return answer, False
    return conclusion, True
