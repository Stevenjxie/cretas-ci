"""Read-time price projection for dashboard responses (the Python twin of Java DashboardPriceProjection).

The configured factory price check decides what a factory caller can see. This projection runs after a route's
authentication, tenant checks and existing role masks. It works on a copy of the serialized response so stored
payloads stay whole.

Two modes:
* ``dashboard``  deny by default: a number survives only when its name proves it is an operating count or rate.
* ``operations`` production / quality boards: everything except amounts survives.
"""
from __future__ import annotations

import json
import logging
import re
import unicodedata
from typing import Any, Awaitable, Callable, Optional, Sequence

from fastapi import Request, Response
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute

from smartbi.services import insight_price_visibility
from smartbi.services.insight_price_visibility import contains_amount, contains_amount_label
from smartbi_compat._rbac_strip import _is_money_key

logger = logging.getLogger(__name__)

HIDDEN_MARKER = "amountsHidden"

# discount / account only look like counts. These patterns have a Java twin (DashboardPriceProjection);
# dashboard-price-cases.json holds the samples both sides must agree on.
_OPERATING_NAME = re.compile(
    r"^.*(?:(?<!ac)(?<!dis)counts?|quantity|qty|(?:qty|quantity|units?)_?sold|total_?bills"
    r"|(?:^|_|total|active|new)(?:orders|customers)|recency(?:_?days)?|frequency"
    r"|(?:bill|order|customer)_?(?:count_?)?(?:pct|percent|percentage)"
    r"|(?:yield|pass|fpy|oee|defect|qualified|scrap|on_?time|utilization)(?:_?(?:rate|ratio|pct))?"
    r"|单数|数量|件数|人数|家数|户数|次数|天数|批数|单量|件量|门店数|账单数|客户数|网点数|产量|销量|重量|库存量"
    r"|良率|合格率|不良率|出成率|直通率|及时率|准时率|稼动率|利用率)(?:\s*[（(][^（()）]*[）)])?$",
    re.IGNORECASE,
)
_MONEY_NAME = re.compile(
    r"[¥￥$€£]|金额|价|总额|销售额|采购额|订单额|营业|费用|支出|租金|工资|薪|税|账款|欠款|回款|货款|产值|货值|价值|余额|额度"
    r"|奖金|补贴|社保|发票|报销|实际额|应收|应付|收入|成本|利润|营收|预算|毛利|净利|流水"
    r"|单均|人民币|万元|千元|亿元|元(?:[/／每]|$|[）)])"
    r"|price|amount|revenue|profit|sales|expense|cost|budget|labou?r|wage|payroll|salary|gmv|turnover|receivable|payable"
    r"|payment|income|monetary|margin|(?:^|_)roi(?:_|$)|bill_?value|(?:^|_)aov(?:_|$)|balance|spend|debt|rent(?:$|_)|bonus|tax"
    r"|(?:inventory|stock|order)_?value|currency|prezz|import[oi]|ricav|fatturat|\byuan\b|\b(?:cny|rmb|usd|eur)\b",
    re.IGNORECASE,
)
# Words that only contain a money word: sales order / quantity counters, "current", "parent", customer value tiers.
_NOT_MONEY = re.compile(
    r"sales_?(?=(?:order_?)?(?:count|qty|quantity))|(?:cur|pa|diffe)rent|价值(?=客户|会员|用户)", re.IGNORECASE)
_COUNT_UNITS = frozenset(
    "单 家 个 件 次 笔 人 天 条 箱 袋 包 瓶 盒 只 台 份 张 桌 位 批 kg g t 吨 千克 公斤 斤 克 升 ml l".split()
)
_CARD_NAMES = ("key", "title", "label", "name", "metric", "metricCode", "metricName")
_MEASURE_NAMES = ("yAxisField", "yaxisField", "yField", "yAxisLabel", "measure", "measureField", "valueField")
_LABEL_KEYS = frozenset({
    "name", "label", "title", "dimension", "nextDimension", "parentDimension", "parentValue", "filterValue",
    "drillPath", "unit", "category", "status", "key", "id", "customerName", "productName", "storeName",
})
# A calendar part or page number is recognised by its range as well: a bucket called "day" may hold an amount.
_CONTROL_NUMBERS = {"level": (0, 20), "code": (0, 999), "page": (0, 10000), "size": (0, 10000), "year": (1900, 2200),
                    "month": (1, 12), "week": (1, 53), "day": (1, 31), "hour": (0, 23)}
_COUNT_FIELDS = ("value", "rawValue", "formattedValue", "change", "targetValue", "previousValue", "previous", "target")
_CARD_FIELDS = frozenset(_COUNT_FIELDS) | {"changeRate", "changePercent", "completionRate"}
_CARD_WORDS = ("key", "id", "unit", "formatPattern")
_ID_KEY = re.compile(r"(?:^id|_id|Id|_code|Code)$")
_NOTE_TEXTS = ("title", "message", "description", "suggestion", "metric", "impact")
_DATE = re.compile(r"\d{4}-(?:W\d{1,2}|\d{2}(?:-\d{2}(?:[T ][0-9:.+Z-]+)?)?)")
_LETTER = re.compile(r"[^\W\d_]")
_COUNT_VALUE = re.compile(r"[-+]?[0-9][0-9,.]*\s*[万千]?\s*(?:%|[^\W\d_]{1,4})?")
_NUMERIC_TEXT = re.compile(r"[-+]?[0-9][0-9,.]*\s*(?:%|[万亿千kmw])?", re.IGNORECASE)
# A name may carry digits (SKU, 3号店, 1.25L); a scaled, grouped or bare decimal figure is an amount.
_FIGURE = re.compile(
    r"(?<![A-Za-z0-9_.,-])(?:[0-9]{1,3}(?:,[0-9]{3})+(?:\.[0-9]+)?|[0-9]+(?:\.[0-9]+)?\s*(?:[万亿千]+|[kKmM](?![A-Za-z]))"
    r"|[0-9]+\.[0-9]+(?![0-9.]))(?!\s*(?:%|[A-Za-z]|[万亿千单家个件次笔人天条箱袋包瓶盒只台份张桌位批吨公斤克升米寸号倍]))"
)
_BARE_FIGURE = re.compile(
    r"(?<![A-Za-z0-9_#.,-])(?!(?:19|20)[0-9]{2}(?![0-9]))[0-9]{4,}(?![A-Za-z0-9_-]|\s*[单家个件次笔人天批])")
_DATED = re.compile(r"(?:19|20)[0-9]{2}[-/年][0-9]{1,2}(?:[-/月][0-9]{1,2}日?|月)?")
_COLOR = re.compile(r"#[0-9A-Fa-f]{3,8}")
_DATA_KEYS = frozenset({"data", "dataset", "datasets", "source", "series", "rows", "points", "values", "value"})
_OPTION_KEYS = ("config", "echartsOption", "option", "options", "chartOption", "chartConfig")
_TITLE_KEYS = frozenset({"title", "text", "subtext", "subtitle", "name", "label", "status", "description"})
_AXIS_KEYS = ("xAxis", "yAxis")
_STYLE_KEYS = frozenset({"xAxis", "yAxis", "grid", "legend", "tooltip", "title", "color", "colors", "textStyle", "toolbox",
                         "dataZoom", "itemStyle", "label", "style", "layout", "radar", "polar", "plugins", "scales"})
_LAYOUT_NUMBER = re.compile(
    r"height|width|order|index|position|priority|span|confidence|score|version|animation\w*|.*(?:Id|_id)|id|aspectRatio")


def names_money(text: Any) -> bool:
    if not isinstance(text, str):
        return False
    bare = _NOT_MONEY.sub("", text)
    return insight_price_visibility.is_price_label(bare) or _is_money_key(bare) or bool(_MONEY_NAME.search(bare))


def names_operating(text: Any) -> bool:
    return isinstance(text, str) and not names_money(text) and bool(_OPERATING_NAME.match(text.strip()))


def safe_text(text: str) -> bool:
    return not (contains_amount(text, include_unqualified=True) or contains_amount_label(text)
                or names_money(text))


def _number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def _texts(node: dict, keys: Sequence[str]) -> list[str]:
    return [node[key] for key in keys if isinstance(node.get(key), str)]


def label_text(text: str, key: str = "name") -> bool:
    """A name may be shown unless it is a money name or carries a figure; a status or title is read more strictly."""
    if not _LETTER.search(text) or names_money(text) or contains_amount(text):
        return False
    plain = _DATED.sub("", unicodedata.normalize("NFKC", text))
    return not (_FIGURE.search(plain) or (key in ("title", "status") and _BARE_FIGURE.search(plain)))


def _count_unit(unit: Any) -> bool:
    return isinstance(unit, str) and unit.strip().lower() in _COUNT_UNITS


def operating_card(card: dict) -> bool:
    unit, names = card.get("unit"), _texts(card, _CARD_NAMES)
    if names_money(unit) or any(map(names_money, names)) or names_money(card.get("formatPattern")):
        return False
    return any(map(names_operating, names)) or _count_unit(unit)


def _count_text(text: str) -> bool:
    return bool(_COUNT_VALUE.fullmatch(text.strip())) and not contains_amount(text)


def card_view(card: dict) -> dict:
    """What a kept counter card shows: its own figure, its names and nothing else numeric."""
    # With a separate counter next to it, a "value" without a counting unit is something else.
    ambiguous = not _count_unit(card.get("unit")) and any(names_operating(k) and _number(v) for k, v in card.items())
    view = {}
    for key, value in card.items():
        if key in _CARD_FIELDS:
            shown = _count_text(value) if isinstance(value, str) else not isinstance(value, (dict, list))
            view[key] = value if shown and not (ambiguous and key in _COUNT_FIELDS) else None
        elif not isinstance(value, str):
            view[key] = _deny(key, value)
        elif key in _CARD_WORDS:
            view[key] = None if _FIGURE.search(value) or _NUMERIC_TEXT.fullmatch(value.strip()) else value
        elif label_text(value, key) if key in _LABEL_KEYS or key in _CARD_NAMES or key == "trend" else safe_text(value):
            view[key] = value
    return view


def _free_of_money(node: Any, key: str = "", blocked=()) -> bool:
    if isinstance(node, dict):
        return all(name not in blocked and not names_money(name) and _free_of_money(value, name, blocked)
                   for name, value in node.items())
    if isinstance(node, list):
        return all(_free_of_money(item, key, blocked) for item in node)
    if isinstance(node, str):
        return not (node.strip() in blocked or names_money(node) or contains_amount(node)
                    or (key in _TITLE_KEYS and _FIGURE.search(_DATED.sub("", node))))
    return True


def _figure(value: Any) -> bool:
    return _number(value) or (isinstance(value, str) and bool(_NUMERIC_TEXT.fullmatch(value.strip())))


def _control(key: str, value: Any) -> bool:
    bounds = _CONTROL_NUMBERS.get(key)
    return bool(bounds) and _number(value) and float(value).is_integer() and bounds[0] <= value <= bounds[1]


def _rows_ok(node: Any, measures: Sequence[str], key: str = "") -> bool:
    """Every figure belongs to a named operating measure or is a calendar position."""
    if isinstance(node, dict):
        return all(_rows_ok(cell, measures, name) for name, cell in node.items())
    if isinstance(node, list):
        return all(_rows_ok(cell, measures, key) for cell in node)
    return not _figure(node) or key in measures or names_operating(key) or _control(key, node)


def _plain_points(points: Any) -> bool:
    """The points of one named operating series: figures, [time, y] pairs, or {name, value} rows."""
    if not isinstance(points, list):
        return points is None or _figure(points)
    for point in points:
        if isinstance(point, dict):
            if not _rows_ok({k: v for k, v in point.items() if k != "value"}, ()):
                return False
        elif isinstance(point, list) and (
            len(point) != 2 or (_figure(point[0]) and not (_number(point[0]) and point[0] > 1e11))
        ):
            return False
    return True


def _named_series(item: Any, measures: list) -> bool:
    if not isinstance(item, dict):
        return False
    name = item.get("name") if isinstance(item.get("name"), str) else item.get("label")
    if not isinstance(name, str) or not names_operating(name):
        return False
    measures.append(name)
    return all(_plain_points(value) if key in ("data", "value", "values") else key not in _DATA_KEYS
               for key, value in item.items())


def _series_ok(series: Any, measures: list) -> bool:
    if isinstance(series, dict):
        if any(key in series for key in ("data", "name", "label")):
            return _named_series(series, measures)
        measures.extend(series)
        return all(names_operating(key) and _plain_points(value) for key, value in series.items())
    return series is None or (isinstance(series, list) and all(_named_series(item, measures) for item in series))


def _data_ok(data: Any, measures: list) -> bool:
    if isinstance(data, dict):
        return (_series_ok(data.get("datasets"), measures) and _series_ok(data.get("series"), measures)
                and _data_ok(data.get("source"), measures)
                and all(_plain_points(value) if names_operating(key) else _rows_ok(value, measures, key)
                        for key, value in data.items() if key not in ("datasets", "series", "source", "labels")))
    if isinstance(data, list) and data and all(isinstance(row, list) and row for row in data):
        # Header row first: every column after the category must be an operating one.
        return (len(data[0]) > 1 and all(isinstance(name, str) and names_operating(name) for name in data[0][1:])
                and not any(_figure(row[0]) for row in data))
    return _rows_ok(data, measures)


def _axis_ok(axis: Any) -> bool:
    if isinstance(axis, list):
        return all(map(_axis_ok, axis))
    points = axis.get("data") if isinstance(axis, dict) else None
    return not isinstance(points, list) or not any(_number(p) and not 0 <= p <= 2200 for p in points)


def operating_chart(chart: Any, *, blocked=()) -> bool:
    """A chart survives only when every measure it names is an operating one and nothing in it names money."""
    if not isinstance(chart, dict) or not _free_of_money(chart, blocked=blocked):
        return False
    options = [chart] + [chart[key] for key in _OPTION_KEYS if isinstance(chart.get(key), dict)]
    measures: list = []
    for option in options:
        measures += _texts(option, _MEASURE_NAMES)
        axes = option.get("yAxis")
        for axis in axes if isinstance(axes, list) else [axes]:
            if isinstance(axis, dict):
                measures += _texts(axis, ("name",))
        if not all(_axis_ok(option.get(key)) for key in _AXIS_KEYS) or not all(
            _series_ok(option.get(key), measures) for key in ("series", "datasets")
        ):
            return False
    if not all(_data_ok(option[key], measures) for option in options
               for key in ("data", "dataset", "source", "rows", "points", "values") if key in option):
        return False
    other = {key: value for key, value in chart.items()
             if key not in _STYLE_KEYS and key not in _DATA_KEYS and key not in _OPTION_KEYS
             and not (_number(value) and _LAYOUT_NUMBER.fullmatch(key))}
    return bool(measures) and all(map(names_operating, measures)) and _rows_ok(other, measures)


def _is_card(node: dict) -> bool:
    return any(key in node for key in ("rawValue", "metricCode", "formattedValue")) or (
        "value" in node and ("unit" in node or "key" in node)
    )


def _is_chart(node: dict) -> bool:
    return any(key in node for key in ("chartType", "echartsOption", "yAxisField", "yaxisField", "datasets")) or (
        "series" in node and any(key in node for key in ("xAxis", "yAxis", "title"))
    )


def _ordered(key: str) -> bool:
    name = key.lower()
    return "rank" in name or name.startswith("top")


def _share_of_count(node: dict) -> bool:
    """A share next to its own counter, with no amount in the same row it could belong to."""
    return _number(node.get("count")) and _number(node.get("percentage")) and not any(
        _number(value) and (key in ("value", "total") or (names_money(key) and key != "avgMonetary"))
        for key, value in node.items())


def _deny(key: str, node: Any, money: bool = False) -> Any:
    money = money or names_money(key)
    if isinstance(node, dict):
        if _ordered(key):
            return {}
        if _is_chart(node):
            return node if operating_chart(node) else {}
        view = {name: _deny(str(name), value, money) for name, value in node.items()}
        if _share_of_count(node):
            view["percentage"] = node["percentage"]
        return view
    if isinstance(node, list):
        # Rows carrying a rank are sorted by amount: nulling the value alone would leave the order behind.
        if _ordered(key) or any(isinstance(item, dict) and "rank" in item for item in node):
            return []
        kept = []
        for item in node:
            if isinstance(item, dict) and _is_chart(item):
                if operating_chart(item):
                    kept.append(item)
            elif isinstance(item, dict) and _is_card(item):
                if operating_card(item):
                    kept.append(card_view(item))
            elif isinstance(item, dict) and ("message" in item or "description" in item) and not all(
                map(safe_text, _texts(item, _NOTE_TEXTS))
            ):
                continue  # an alert or advice about money: blanking its text would leave an empty row
            else:
                view = _deny(key, item, money)
                if view not in (None, {}) or item in (None, {}):
                    kept.append(view)
        return kept
    if _number(node):
        named = _control(key, node) or (_ID_KEY.search(key) and float(node).is_integer())
        return node if names_operating(key) or (named and not money) else None
    if isinstance(node, str):
        if not node or _DATE.fullmatch(node) or (key == "color" and _COLOR.fullmatch(node)):
            return node
        if names_operating(key) and _count_text(node):
            return node
        if key in _LABEL_KEYS or _ID_KEY.search(key):
            return node if label_text(node, key) else None
        return node if safe_text(node) else None
    return node


def _drop_money(key: str, node: Any) -> Any:
    if isinstance(node, dict):
        if (_is_card(node) and any(map(names_money, _texts(node, _CARD_NAMES) + [node.get("unit")]))) or (
            _is_chart(node) and not _free_of_money(node)
        ):
            return {}
        return {name: _drop_money(str(name), value) for name, value in node.items()
                if not (names_money(str(name)) and isinstance(value, (dict, list)))} | {
            name: None for name, value in node.items() if names_money(str(name)) and not isinstance(value, (dict, list))
        }
    if isinstance(node, list):
        views = [(item, _drop_money(key, item)) for item in node]
        return [view for item, view in views if view != {} or item == {}]
    if isinstance(node, str):
        return None if contains_amount(node) else node
    return node


def restrict(data: Any, mode: str = "dashboard") -> Any:
    view = _drop_money("", data) if mode == "operations" else _deny("", data)
    if isinstance(view, dict):
        view = {**view, HIDDEN_MARKER: True}
    return view


def monetary_fields(definitions) -> set[str]:
    """Field definitions can veto a quantity alias, never grant visibility to an unknown field."""
    from smartbi.api.chat import _UPLOAD_CURRENCY_CODE_FIELDS, _OPERATING_DIMENSIONS

    def veto(name, hints):
        # A currency identifier is not a monetary format. Never exempt the format pattern.
        for index, hint in enumerate(hints):
            if (index < 3 and name.lower() in _UPLOAD_CURRENCY_CODE_FIELDS and isinstance(hint, str)
                    and hint.strip().lower() in _UPLOAD_CURRENCY_CODE_FIELDS):
                continue
            if (index in (1, 2) and name.lower() in _OPERATING_DIMENSIONS
                    and isinstance(hint, str) and hint.strip().lower() == "measure"):
                return True
            if names_money(hint):
                return True
        return False

    return {name.strip() for name, *hints in definitions
            if isinstance(name, str) and veto(name.strip(), hints)}


def restrict_summary(summary: Any, monetary_names=()) -> Any:
    """Upload quick summary: per-column statistics stay only for columns that are operating quantities."""
    if not isinstance(summary, dict):
        return None
    view = {key: _deny(key, value) for key, value in summary.items() if key not in ("columns", "maskedColumns")}
    _STATS = ("sum", "mean", "min", "max", "median", "std", "topValues", "ratio", "sparkline", "trendPercent", "value", "statistics")
    masked_names: list = []
    if isinstance(summary.get("columns"), list):
        columns = []
        for column in summary["columns"]:
            if not isinstance(column, dict):
                continue
            name = column.get("name")
            operating = isinstance(name, str) and insight_price_visibility.OPERATING_MEASURE.fullmatch(name.strip())
            monetary = (isinstance(name, str) and name.strip() in monetary_names) or any(names_money(column.get(key)) for key in (
                "name", "unit", "semanticType", "standardName", "fieldType", "formatPattern", "type",
            ))
            if not monetary and (operating or not any(column.get(stat) is not None for stat in _STATS)):
                columns.append(column)
            else:
                # B150 选 A (review F6): a cache hit keeps the 按权限不显示 card the live reply had —
                # name only, every statistic null, never the stored value.
                columns.append(_masked_summary_column(name))
                masked_names.append(name)
        view["columns"] = columns
    if masked_names:
        view["maskedColumns"] = masked_names
    return view


def _masked_summary_column(name: Any) -> dict:
    return {"name": name, "type": "masked", "masked": True, "nullCount": None, "uniqueCount": None,
            "min": None, "max": None, "mean": None, "sum": None, "semanticType": None,
            "aggStrategy": None, "trend": None, "trendPercent": None}


async def amounts_visible(request: Request) -> bool:
    try:
        return await insight_price_visibility.can_view_insight_prices(request)
    except Exception as exc:  # any fault in the check means restricted
        logger.warning("Dashboard price check failed (%s); using restricted data", type(exc).__name__)
        return False


def platform_reader(request: Request) -> bool:
    """An explicit platform actor established by JWT middleware, after the route authorizes its scope."""
    state = request.state
    return getattr(state, "auth_method", None) == "jwt" and getattr(state, "verified_platform_actor", False) is True


def _project_body(body: Any, mode: str) -> Any:
    if isinstance(body, dict) and "success" in body and "data" in body:
        return {**body, "data": restrict(body["data"], mode)}
    return restrict(body, mode)


def service_principal(request: Request) -> bool:
    """A verified internal call made for no user (a scheduled job, a report build).

    Any user identity on the call, including one the middleware could not parse, means the user is judged instead.
    """
    state = request.state
    return (
        getattr(state, "auth_method", None) == "internal"
        and getattr(state, "user_id", None) is None
        and "x-user-id" not in request.headers
        and "authorization" not in request.headers
    )


def price_projected_route(
    mode: str = "dashboard", *, service_reads: Sequence[str] = (), skip: Sequence[str] = (),
    visibility: Optional[Callable[[Request], Awaitable[bool]]] = None,
    restricted_data: Optional[Callable[[Any], Any]] = None,
) -> type[APIRoute]:
    """Route class whose successful JSON responses lose amounts for callers without price access.

    ``service_reads`` lists the path suffixes a ``service_principal`` reads in full, because the Java reader cuts
    what it shows per reader; ``skip`` lists path suffixes that carry their own projection.
    A router may supply its own reader check and projection for a fixed data schema.
    """

    class PriceProjectedRoute(APIRoute):
        def get_route_handler(self) -> Callable:
            handle = super().get_route_handler()
            if any(self.path.endswith(suffix) for suffix in skip):
                return handle

            service_readable = any(self.path.endswith(suffix) for suffix in service_reads)

            async def projected(request: Request) -> Response:
                response = await handle(request)
                trusted = service_readable and service_principal(request)
                if trusted or response.status_code >= 300 or not isinstance(response, JSONResponse):
                    return response
                if platform_reader(request) or await (visibility or amounts_visible)(request):
                    return response
                body = json.loads(response.body)
                if restricted_data and isinstance(body, dict) and "success" in body and "data" in body:
                    body["data"] = restricted_data(body["data"])
                else:
                    body = _project_body(body, mode)
                headers = {k: v for k, v in response.headers.items()
                           if k.lower() not in {"content-length", "content-type", "etag"}}
                return JSONResponse(body, status_code=response.status_code, headers=headers,
                                    background=response.background)

            return projected

    return PriceProjectedRoute


def first_chart_config(charts: Any) -> Optional[Any]:
    return charts[0].get("config") if isinstance(charts, list) and charts and isinstance(charts[0], dict) else None
