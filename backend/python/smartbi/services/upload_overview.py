"""Server-side overview of a bound upload.

Used when the planner positively decided that the question needs no specific
calculation (a general description of the table). Everything below is computed
from the frame of this turn; no model prose is involved. The frame handed in is
already the approved one: restricted callers receive the projection without
amount columns, so a restricted column can never reach this text.
"""

from __future__ import annotations

import math
import re
from decimal import Decimal

import pandas as pd

from smartbi.services.answer_blocks import _display_label
from smartbi.services.insights.chart_facts import is_summary_label
from smartbi.services.row_level_qa import _format_fact_number, _is_blank_mark, _measure_values
from smartbi.services.upload_ask.schema_card import build_card, present

_MAX_METRICS = 5
_MAX_MISSING = 5
_LANG = {"zh-CN": 0, "en-US": 1, "it-IT": 2}
# A column holding a calendar year/month or a running number is neither a quantity nor a date.
_CALENDAR_PART = re.compile(r"^\s*(?:年|年份|年度|月|月份|序号|行号|year|month|no\.?|index|anno|mese)\s*$", re.I)


def _decimal(value) -> Decimal:
    return Decimal(repr(float(value))) if not isinstance(value, (int, Decimal)) else Decimal(value)


def _precision(values: pd.Series) -> int:
    """Whole numbers stay whole; otherwise at least 2 and at most 4 places, as many as the data carries."""
    places = 0
    for value in values.dropna():
        if float(value) % 1 != 0:
            places = max(places, min(4, -Decimal(repr(float(value))).as_tuple().exponent))
    return 0 if not places else max(2, places)


def summary_rows(frame: pd.DataFrame, card) -> pd.Series:
    """Rows registered as subtotals, or labelled as a total/subtotal in any text cell: never part of a total.

    Run on the original table. The restricted projection removes label columns, so it keeps the
    positions found here in ``frame.attrs["summary_positions"]``.
    """
    marked = pd.Series(False, index=frame.index)
    if card:
        marked.iloc[list(card.subtotal_positions)] = True
    for col in frame.columns:
        marked |= frame[col].map(is_summary_label).astype(bool)
    return marked


def _summary_rows(frame: pd.DataFrame, card) -> pd.Series:
    marked = summary_rows(frame, card)
    kept = list(frame.attrs.get("summary_positions") or ())
    if kept:
        marked.iloc[kept] = True
    return marked


def overview_upload_text(frame: pd.DataFrame, field_meta, locale: str) -> str | None:
    """Return the overview text, or None when the frame has no usable facts."""
    if frame is None or frame.empty or not len(frame.columns):
        return None
    lang = _LANG.get(locale, 0)
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    restricted = dict(frame.attrs.get("restricted_cells") or {})
    rows, cols = len(frame), len(frame.columns)
    number = lambda value, unit="", precision=0: _format_fact_number(value, unit, precision, locale)  # noqa: E731
    lines = [(
        f"数据表共 {number(rows)} 行、{number(cols)} 列。",
        f"The table has {number(rows)} rows and {number(cols)} columns.",
        f"La tabella ha {number(rows)} righe e {number(cols)} colonne.",
    )[lang]]
    try:
        # The same column classification the question answering uses (dimension / identifier /
        # time / rate / non-additive), not a second one.
        card = build_card(frame, field_meta or (), version="overview")
    except ValueError:
        card = None
    kinds = {c.name: c for c in card.columns} if card else {}

    for col, kind in kinds.items():
        if kind.role == "time" and kind.date_range:
            start, end = kind.date_range
            label = _display_label(col)
            lines.append((
                f"日期范围（{label}）：{start} 至 {end}。",
                f"Date range ({label}): {start} to {end}.",
                f"Intervallo di date ({label}): da {start} a {end}.",
            )[lang])

    summary = _summary_rows(frame, card) if card else pd.Series(False, index=frame.index)
    body = frame.loc[~summary]
    if summary.any():
        n = int(summary.sum())
        lines.append((
            f"其中 {number(n)} 行是合计/小计行，不计入下列数值。",
            f"{number(n)} rows are total/subtotal rows and are left out of the figures below.",
            f"{number(n)} righe sono righe di totale/subtotale e non rientrano nei valori seguenti.",
        )[lang])

    entries = []
    for col, kind in kinds.items():
        if kind.role not in {"measure", "rate"} or _CALENDAR_PART.fullmatch(str(col)):
            continue
        if not pd.api.types.is_numeric_dtype(body[col].dtype) and not roles.get(col, {}).get("is_measure"):
            continue
        if pd.api.types.is_bool_dtype(body[col].dtype):
            continue
        label = _display_label(col)
        sep = "，" if lang == 0 else ", "
        if col in restricted:
            entries.append((False, f"- {label}{'：' if lang == 0 else ': '}" + (
                f"{restricted[col]} 格因权限未计入，不给合计",
                f"{restricted[col]} cells are excluded because of access rights; no total is given",
                f"{restricted[col]} celle escluse per i permessi; nessun totale",
            )[lang]))
            continue
        measure = _measure_values(body, col, roles, legacy=True)
        if measure.issue == "mixed_notation":
            entries.append((False, f"- {label}{'：' if lang == 0 else ': '}" + (
                f"{measure.cells} 格表示不一致，不显示最大值和合计",
                f"{measure.cells} cells have an inconsistent notation; no maximum or total",
                f"{measure.cells} celle con notazione incoerente; nessun massimo né totale")[lang]))
            continue
        if measure.issue == "mixed_units":
            entries.append((False, f"- {label}{'：' if lang == 0 else ': '}" + (
                "各行单位不一致，未汇总", "row units differ; not summed", "unità diverse tra le righe; non sommato")[lang]))
            continue
        values = measure.values.dropna()
        values = values[values.map(lambda v: math.isfinite(float(v)))]
        if values.empty:
            continue
        unit, precision = measure.unit, _precision(values)
        low, high = _decimal(values.min()), _decimal(values.max())
        additive = kind.role == "measure" and kind.additive and unit != "%"
        parts = []
        if additive:
            parts.append((
                f"合计 {number(_decimal(values.sum()), unit, precision)}",
                f"total {number(_decimal(values.sum()), unit, precision)}",
                f"totale {number(_decimal(values.sum()), unit, precision)}",
            )[lang])
        parts.append((
            f"最小 {number(low, unit, precision)}，最大 {number(high, unit, precision)}",
            f"min {number(low, unit, precision)}, max {number(high, unit, precision)}",
            f"minimo {number(low, unit, precision)}, massimo {number(high, unit, precision)}",
        )[lang])
        unreadable = int((present(body[col]) & measure.values.isna()).sum())
        if unreadable:
            parts.append((f"{number(unreadable)} 格不可读未计入", f"{number(unreadable)} cells unreadable, not counted",
                          f"{number(unreadable)} celle illeggibili, non conteggiate")[lang])
        entries.append((additive, f"- {label}：{sep.join(parts)}" if lang == 0 else f"- {label}: {sep.join(parts)}"))
    # Additive business quantities take the slots first.
    entries.sort(key=lambda item: not item[0])
    totals = [text for _, text in entries[:_MAX_METRICS]]
    if totals:
        lines.append(("主要数值列：", "Main numeric columns:", "Colonne numeriche principali:")[lang])
        lines.extend(totals)

    missing = []
    for col in frame.columns:
        # An empty cell and a blank mark (无, -, —, /, 空) are both missing, in any column.
        count = int((~present(frame[col]) | frame[col].map(_is_blank_mark).astype(bool)).sum()) - restricted.get(col, 0)
        if count > 0:
            missing.append((col, count))
    if missing:
        shown = "、" if lang == 0 else "; "
        text = shown.join(
            f"{_display_label(col)} {number(count)}" for col, count in missing[:_MAX_MISSING])
        extra = len(missing) - _MAX_MISSING
        more = ((f"，另有 {extra} 列", f"; {extra} more columns", f"; altre {extra} colonne") if extra > 0
                else ("", "", ""))[lang]
        lines.append((
            f"缺失行数：{text}{more}。",
            f"Rows with missing values: {text}{more}.",
            f"Righe con valori mancanti: {text}{more}.",
        )[lang])
    else:
        lines.append(("各列均无缺失值。", "No column has missing values.", "Nessuna colonna ha valori mancanti.")[lang])
    if restricted:
        n = sum(restricted.values())
        names = ("、" if lang == 0 else ", ").join(_display_label(c) for c in restricted)
        lines.append((
            f"另有 {number(n)} 格因权限未计入（{names}）。",
            f"{number(n)} further cells are excluded because of access rights ({names}).",
            f"Altre {number(n)} celle sono escluse per i permessi ({names}).",
        )[lang])
    return "\n".join(lines)
