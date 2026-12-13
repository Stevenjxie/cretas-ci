"""Read-time price projection for stored template analyses.

Stored rows stay untouched. Callers without price access get a copy that keeps
only values known not to be amounts; anything that cannot be classified is
replaced as a whole by an explicit notice.
"""
from __future__ import annotations

import math
import re
from typing import Any, Dict, List, NamedTuple, Optional

from common.ai_output_language import request_ai_locale
from smartbi.services.dashboard_price_projection import HIDDEN_MARKER
from smartbi.services.insight_price_visibility import (
    OPERATING_MEASURE, contains_amount, contains_amount_label, is_price_label,
)
from smartbi_compat._rbac_strip import PRICE_VIEW_ROLES, _is_money_key

from .templates.registry import get_registry, load_all_templates

ITEM_HIDDEN = {
    "zh-CN": "当前权限下不显示金额类分析；本项无法确认不含金额，已整项隐藏。",
    "en-US": "Your current access does not show monetary analysis. "
             "This item could not be confirmed as free of amounts, so it is hidden.",
    "it-IT": "Con le autorizzazioni attuali le analisi con importi non vengono mostrate. "
             "Non è stato possibile confermare che questa voce sia priva di importi, quindi è nascosta.",
}
AMOUNTS_HIDDEN = {
    "zh-CN": "当前权限下不显示金额类分析；本项仅保留不含金额的数据。",
    "en-US": "Your current access does not show monetary analysis. Only non-monetary data remains in this item.",
    "it-IT": "Con le autorizzazioni attuali le analisi con importi non vengono mostrate. "
             "In questa voce restano solo dati non monetari.",
}

# Per template: KPI → kind. "measure" carries the analysed column's own value and
# survives only when that column is a known operating quantity.
_KPIS: Dict[str, Dict[str, str]] = {
    "monthly_trend": {
        "peak_period": "date", "trough_period": "date", "period_count": "count", "aggregation": "agg",
        "total_revenue": "measure", "avg_value": "measure", "peak_value": "measure", "trough_value": "measure",
    },
    "top_n_by_dim": {"top_label": "label", "top_share_pct": "percent", "dim_count": "count", "top_value": "measure"},
    "category_distribution": {"top_label": "label", "top_share_pct": "percent", "category_count": "count"},
    "pareto_analysis": {"labels_for_80pct": "count", "labels_for_80pct_share": "percent", "total_labels": "count"},
    "defect_rate_top_n": {
        "top_dim": "label", "top_defect_rate_pct": "percent", "top_defect_count": "count",
        "dim_count": "count", "avg_defect_rate_pct": "percent",
    },
}
_DATE = re.compile(r"\d{4}-\d{2}-\d{2}")
_UNIT_SUFFIX = re.compile(r"\s*[（(](?:kg|g|t|千克|公斤|克|吨|件|箱|个|袋|包|盒|瓶|单|笔)[）)]$", re.IGNORECASE)
_PACK_OR_CODE = re.compile(
    r"\d+(?:\.\d+)?\s*(?:kg|g|ml|l|千克|公斤|克|斤|毫升|升|片|只|袋|包|盒|瓶|寸)(?![a-z])|[a-z][a-z0-9_-]*",
    re.IGNORECASE,
)
_SPELLED_NUMBER = re.compile(r"[0-9一二两三四五六七八九十][百千万亿]")


class TemplateView(NamedTuple):
    title: str
    data: Any
    chart: Optional[dict]
    kpis: Dict[str, Any]
    texts: List[str]
    amounts_hidden: bool = False


def template_prices_visible(request, configured: bool) -> bool:
    # Gold applies both checks. A sales/finance read alone cannot release generic
    # ECharts points, totals or narratives that the role's key-based strip misses.
    return configured and getattr(request.state, "role", None) in PRICE_VIEW_ROLES


def _names_money(text: str) -> bool:
    return is_price_label(text) or _is_money_key(text) or contains_amount_label(text)


def _safe_label(value: Any) -> bool:
    if not isinstance(value, str) or not re.search(r"[^\W\d_]", value) or contains_amount_label(value):
        return False
    bare = _PACK_OR_CODE.sub("", value)
    return not (contains_amount(bare, include_unqualified=True) or _SPELLED_NUMBER.search(bare))


def _number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def _keep_kpi(kind: str, value: Any, operating: bool) -> bool:
    if kind == "date":
        return isinstance(value, str) and bool(_DATE.fullmatch(value))
    if kind == "count":
        return type(value) is int
    if kind == "percent":
        return _number(value) and 0 <= value <= 100
    if kind == "label":
        return _safe_label(value)
    if kind == "agg":
        return value in ("sum", "avg")
    return operating and _number(value)


def _measure(code: str, data: dict, chart: dict) -> Optional[str]:
    """The analysed column, or None when the stored row does not name exactly one."""
    if code != "monthly_trend":
        name = data.get("measure")
        return name.strip() if isinstance(name, str) else None
    axis, series = chart.get("yAxis"), chart.get("series")
    names = [axis.get("name")] if isinstance(axis, dict) else []
    names += [row.get("name") for row in series if isinstance(row, dict)] if isinstance(series, list) else []
    if not names or not isinstance(names[0], str) or any(name != names[0] for name in names):
        return None
    return names[0].strip()


def _free_of_money(node: Any) -> bool:
    if isinstance(node, dict):
        return all(
            not _names_money(str(key)) and _free_of_money(value)
            # ECharts also uses "label" for a style object; only row labels are text.
            and (key not in ("label", "dim_value") or isinstance(value, dict) or _safe_label(value))
            for key, value in node.items()
        )
    if isinstance(node, list):
        return all(_free_of_money(value) for value in node)
    return not (isinstance(node, str) and _names_money(node))


def _share_pie(data: dict) -> Optional[dict]:
    """Rebuild the distribution chart from shares, leaving the underlying totals out."""
    rows, dim = data.get("shares"), data.get("primary_dim")
    if not (isinstance(rows, list) and rows and isinstance(dim, str) and not _names_money(dim)):
        return None
    slices = []
    for row in rows:
        if not (isinstance(row, dict) and _safe_label(row.get("label")) and _number(row.get("share"))
                and 0 <= row["share"] <= 100):
            return None
        slices.append({"name": row["label"], "value": row["share"]})
    return {
        "type": "pie",
        "title": {"text": f"{dim} 占比", "left": "center"},
        "tooltip": {"trigger": "item", "formatter": "{b}: {d}%"},
        "series": [{"type": "pie", "radius": "60%", "data": slices, "label": {"formatter": "{b}: {d}%"}}],
    }


def restrict_template(code: str, data: Any, chart: Any, kpis: Any, texts: Any, locale: str) -> TemplateView:
    load_all_templates()
    try:
        title = get_registry().by_code(code).title
    except KeyError:
        title = code
    hidden = TemplateView(title, {}, None, {}, [ITEM_HIDDEN[locale]], True)
    spec = _KPIS.get(code)
    if spec is None or not isinstance(data, dict) or not isinstance(kpis, dict):
        return hidden
    chart = chart if isinstance(chart, dict) else {}
    measure = _measure(code, data, chart)
    # The defect template reads fixed piece-count columns and never the primary measure.
    defect = code == "defect_rate_top_n"
    operating = defect or bool(measure and OPERATING_MEASURE.fullmatch(_UNIT_SUFFIX.sub("", measure)))
    if not operating and not (measure and _names_money(measure)):
        return hidden

    operating = operating and _free_of_money(data) and _free_of_money(chart)
    kept = {key: kpis[key] for key, kind in spec.items() if key in kpis and _keep_kpi(kind, kpis[key], operating)}
    if not operating:
        safe_chart = _share_pie(data) if code == "category_distribution" else None
        safe_data = {}
        # Rebuild only the null slots. Stored markPoint coordinates, alternate
        # series, dimension totals and full_total may all contain the same price.
        field = {"monthly_trend": "series", "top_n_by_dim": "top_rows"}.get(code)
        if field and isinstance(data.get(field), list):
            safe_data[field] = [{"total": None} for _ in data[field]]
            series = chart.get("series")
            if isinstance(series, list) and series and isinstance(series[0], dict):
                points = series[0].get("data")
                if isinstance(points, list):
                    safe_chart = {"series": [{"data": [None] * len(points)}]}
        kept.update({key: None for key, kind in spec.items() if kind == "measure" and key in kpis})
        return TemplateView(title, safe_data, safe_chart, kept, [AMOUNTS_HIDDEN[locale]], True)
    # One model call narrates all templates of an upload, so the defect narrative may
    # quote the upload's (possibly monetary) primary measure.
    readable = not defect and isinstance(texts, list) and all(
        isinstance(text, str) and not contains_amount_label(text) for text in texts
    )
    return TemplateView(title, data, chart or None, kept, list(texts) if readable else [AMOUNTS_HIDDEN[locale]])


def restrict_stored_item(item: Dict[str, Any], request) -> Dict[str, Any]:
    """Project one /gold/analysis-results item."""
    result, charts = item["analysis_result"], item["chart_configs"]
    view = restrict_template(
        item["template_code"], result.get("data") if isinstance(result, dict) else None,
        charts[0] if isinstance(charts, list) and len(charts) == 1 else None,
        item["kpi_values"], item["insights"], request_ai_locale(request),
    )
    label = item["upload_label"]
    return {
        **item,
        **({HIDDEN_MARKER: True} if view.amounts_hidden else {}),
        "analysis_result": {"title": view.title, "data": view.data},
        "chart_configs": [view.chart] if view.chart else [],
        "kpi_values": view.kpis,
        "insights": view.texts,
        "upload_label": None if label and contains_amount_label(label) else label,
    }


def restrict_cached_result(result: Dict[str, Any], request) -> Dict[str, Any]:
    """Project one /analytics/cached result."""
    text = result["insight_text"]
    view = restrict_template(
        result["code"], result["data"], result["chart_config"], result["kpis"],
        [text] if text else [], request_ai_locale(request),
    )
    # rule_insight is the template's own narrative over the money columns (loaded for the chat
    # template path); the hidden tier must never carry it, whatever the projection kept.
    projected = {key: value for key, value in result.items() if key != "rule_insight"}
    return {
        **projected, "title": view.title, "data": view.data, "chart_config": view.chart,
        **({HIDDEN_MARKER: True} if view.amounts_hidden else {}),
        "kpis": view.kpis, "insight_text": view.texts[0] if view.texts else None,
    }
