"""Verify reported totals on the full upload, before applying question filters."""

from dataclasses import dataclass
import re
from unicodedata import normalize

import numpy as np
import pandas as pd


_TOTALS = {"合计", "总计", "小计", "total", "subtotal"}
# Labels that read like a total but are also real categories (发货情况 部分/全部), so they are never in _TOTALS.
# Only a whole label counts (总 inside 总装车间 does not). A first or last row carrying one, equal to the sum of
# the other rows, cannot be told from a detail row: it is kept and reported as ambiguous (降本40, 12-01).
_TOTAL_LIKE = {"全部", "所有", "总", "汇总", "all", "sum"}
_SUBTOTALS = {"小计", "subtotal"}
_AVERAGES = {"平均", "平均值", "均值", "日均", "小结", "average", "avg", "mean", "media"}
_NOT_DIMENSIONS = re.compile(
    r"备注|说明|评语|描述|手机|电话|^(?:年|年份|年度|月|月份|year|month)$"
    r"|\b(?:note|notes|remark|remarks|comment|comments|description|phone|mobile)\b", re.I,
)
_ROW_NUMBER = {"序号", "行号", "index", "no", "no."}


def _label(value):
    return "".join(normalize("NFKC", value).split()).casefold() if isinstance(value, str) else ""


def total_label(value):
    return _label(value) in _TOTALS


@dataclass(frozen=True)
class SummaryRows:
    positions: tuple[int, ...] = ()
    uncertain: bool = False
    # (position, label) of first / last rows that equal the sum of the other rows under a total-like label
    # that is not a total label: kept in the arithmetic; an answer adding them to other rows must refuse.
    ambiguous: tuple[tuple[int, str], ...] = ()

    def details(self, frame):
        if not self.positions:
            return frame
        keep = np.ones(len(frame), dtype=bool)
        keep[list(self.positions)] = False
        return frame.iloc[keep]


def summary_rows(frame: pd.DataFrame, field_meta=(), _edge_totals=True) -> SummaryRows:
    """A dated subtotal can cover its day's rows even when they are interleaved.

    Other subtotals close preceding detail blocks. A leading or trailing grand
    total covers the table after verified subtotals are removed. Unverified
    rows stay in the arithmetic.

    A leading or trailing row that equals the sum of the other rows is
    looked at by _unlabelled_edge_totals: under a total-like label (全部) it is
    ambiguous, never removed; see there for the one structural shape removed.
    """
    if "upload_summary_rows" in frame.attrs:
        return frame.attrs["upload_summary_rows"]
    if frame.empty or not frame.columns.is_unique:
        return SummaryRows()

    from smartbi.services.row_level_qa import _date_column, _has_date_role, is_code_column
    from smartbi.services.upload_ask.schema_card import ADDITIVE, INTENSIVE

    roles = {f.get("original_name"): f for f in field_meta or ()}
    size = len(frame)
    candidate = np.zeros(size, dtype=bool)
    local = np.zeros(size, dtype=bool)
    average = np.zeros(size, dtype=bool)
    numeric_columns = []
    date_columns = []
    dimension_columns = []
    for name, series in frame.items():
        role = roles.get(name, {})
        name = str(name)
        if _has_date_role(series, role):
            date_columns.append(series.name)
            continue
        if pd.api.types.is_bool_dtype(series.dtype):
            continue
        excluded = bool(_NOT_DIMENSIONS.search(name))
        identifier = is_code_column(name) or name.casefold() in _ROW_NUMBER
        declared = role.get("is_measure") or (not role.get("is_dimension") and (
            ADDITIVE.search(name) or INTENSIVE.search(name)
        ))
        is_numeric = pd.api.types.is_numeric_dtype(series.dtype)
        if not is_numeric:
            labels = series.map(_label)
            average |= labels.isin(_AVERAGES).to_numpy()
            if not declared and not excluded:
                candidate |= labels.isin(_TOTALS).to_numpy()
                local |= labels.isin(_SUBTOTALS).to_numpy()
                dimension_columns.append(series)
        if not excluded and not identifier and (declared or not role.get("is_dimension")):
            numeric_columns.append((series, is_numeric, declared))

    ambiguous = ()
    if _edge_totals:
        found, ambiguous = _unlabelled_edge_totals(
            frame, dimension_columns, date_columns, numeric_columns, candidate | average)
        if found:
            keep = np.ones(size, dtype=bool)
            keep[found] = False
            kept = np.flatnonzero(keep)
            inner = summary_rows(frame.iloc[keep], field_meta, _edge_totals=False)
            removed = sorted(found + kept[list(inner.positions)].tolist())
            return SummaryRows(tuple(removed), inner.uncertain, ambiguous)

    positions = np.flatnonzero(candidate)
    if not len(positions) or candidate.all():
        return SummaryRows(uncertain=bool(len(positions)), ambiguous=ambiguous)

    closes_block = local[positions] | ((positions > 0) & (positions < size - 1))
    blocks = positions[closes_block]
    starts = np.r_[0, positions[:-1] + 1][closes_block]
    block_ok = ~average[blocks]
    edges = positions[~closes_block]
    edge_ok = ~average[edges]
    day_codes = None
    if len(blocks) and date_columns:
        _, days = _date_column(frame[date_columns], field_meta, allow_missing=True)
        if days is not None:
            # The code for an undated record is zero. A date with several reported
            # subtotals has ambiguous day coverage, so use the block boundaries.
            day_codes = pd.factorize(days)[0] + 1
            block_days = day_codes[blocks]
            dated = (block_days > 0) & (np.bincount(day_codes[positions])[block_days] == 1)

    checked = []
    for series, is_numeric, declared in numeric_columns:
        values, unreadable = _readings(series, is_numeric)
        valid = np.isfinite(values)
        if not (valid.any() or is_numeric or declared):
            continue
        readings = np.where(valid, values, 0.0)
        sums = np.r_[0.0, np.cumsum(readings)]
        counts = np.r_[0, np.cumsum(valid)]
        errors = np.r_[0, np.cumsum(unreadable)]
        expected = sums[blocks] - sums[starts]
        covered = counts[blocks] - counts[starts]
        invalid = errors[blocks] - errors[starts]
        if day_codes is not None:
            expected = np.where(dated, np.bincount(day_codes, readings)[block_days] - readings[blocks], expected)
            covered = np.where(dated, np.bincount(day_codes, valid)[block_days] - valid[blocks], covered)
            invalid = np.where(dated, np.bincount(day_codes, unreadable)[block_days] - unreadable[blocks], invalid)
        block_ok &= (covered > 0) & (invalid == 0) & _matches(values[blocks], expected)
        checked.append((values, readings, valid, unreadable))

    if not checked:
        return SummaryRows(uncertain=True)
    verified = blocks[block_ok]
    for values, readings, valid, unreadable in checked:
        expected = readings.sum() - readings[verified].sum() - readings[edges]
        edge_ok &= (valid.sum() - valid[verified].sum() - valid[edges] > 0)
        edge_ok &= (unreadable.sum() - unreadable[verified].sum() - unreadable[edges] == 0)
        edge_ok &= _matches(values[edges], expected)
    removed_mask = np.zeros(size, dtype=bool)
    removed_mask[verified] = True
    removed_mask[edges[edge_ok]] = True
    removed = tuple(np.flatnonzero(removed_mask).tolist())
    return SummaryRows(removed, len(removed) != len(positions), ambiguous)


_EMPTY_CELLS = ["", "无", "-", "—", "/", "空"]


def _readings(series, is_numeric):
    """The numbers of a measure column, and which filled cells are not numbers."""
    if is_numeric:
        values = series.to_numpy(dtype=float, na_value=np.nan)
        return values, series.notna().to_numpy() & ~np.isfinite(values)
    raw = series.astype("string").str.strip()
    cleaned = raw.str.replace(r"^([+-]?\d{1,3}(?:,\d{3})+)(\.\d+)?(%?)$",
                              lambda m: m[0].replace(",", ""), regex=True)
    values = pd.to_numeric(cleaned.str.rstrip("%"), errors="coerce").to_numpy(dtype=float, na_value=np.nan)
    return values, (raw.notna() & ~raw.isin(_EMPTY_CELLS)).to_numpy() & ~np.isfinite(values)


def _cells(series):
    raw = series.astype("string").str.strip()
    cells = raw.astype(object).to_numpy()
    cells[~(raw.notna() & ~raw.isin(_EMPTY_CELLS)).to_numpy()] = None
    return cells


def _unlabelled_edge_totals(frame, dimension_columns, date_columns, numeric_columns, labelled):
    """First / last rows, not labelled summary rows, whose every readable measure equals the sum of the other rows.

    The sum check: a table of at least 4 rows, at least 3 readable other rows (labelled summary rows left out),
    nothing unreadable, and a non-zero sum. Among such rows:
    1. a category cell whose whole label is total-like (_TOTAL_LIKE: 全部 / 汇总 ...) makes the row ambiguous:
       it may be the total or a real category, so it stays in the arithmetic and is returned to be refused by
       any answer that adds it to other rows (降本40: 判断不了就如实拒绝, 不出数);
    2. otherwise, the shape the upload checker already treats as a summary row: its only filled category cell
       is the label, the other category columns are blank on it but filled in most other rows, and its date
       cells are blank (Totale complessivo with Reparto / Turno / Data empty). Such a row is removed;
    3. any other row (白 / 夜 / 张三 / 乙 with the other columns filled) is a detail row, whatever its sum.
    Returns (positions to remove, ((position, label), ...) ambiguous).
    """
    size = len(frame)
    if size < 4 or not dimension_columns:
        return [], ()
    measures = []
    for series, is_numeric, declared in numeric_columns:
        values, unreadable = _readings(series, is_numeric)
        if np.isfinite(values).any():
            measures.append((values, unreadable))
    if not measures:
        return [], ()
    dimensions = [_cells(series) for series in dimension_columns]
    dates = [_cells(frame[name]) for name in date_columns]
    found, ambiguous = [], []
    for row in sorted({0, size - 1}):
        if labelled[row]:
            continue
        others = ~labelled
        others[row] = False
        sums_match = True
        for values, unreadable in measures:
            valid = np.isfinite(values)
            expected = np.where(valid, values, 0.0)[others].sum()
            if not valid[row] or valid[others].sum() < 3 or unreadable[others].any() or expected == 0:
                sums_match = False
                break
            sums_match = bool(_matches(values[row:row + 1], np.array([expected]))[0])
            if not sums_match:
                break
        if not sums_match:
            continue
        filled = [cells[row] for cells in dimensions if cells[row] is not None]
        total_like = [cell for cell in filled if _label(cell) in _TOTAL_LIKE]
        if total_like:
            ambiguous.append((row, total_like[0]))
            continue
        blank_elsewhere_filled = [
            cells for cells in dimensions
            if cells[row] is None and np.mean([c is not None for c in cells[others]]) >= 0.5]
        if (len(filled) == 1 and blank_elsewhere_filled
                and not any(cells[row] is not None for cells in dates)):
            found.append(row)
    return found, tuple(ambiguous)


def ambiguous_total_note(summary: "SummaryRows", locale: str = "zh-CN") -> str:
    """The refusal for an answer that would add an ambiguous total-like row to other rows: row and reason."""
    row, label = summary.ambiguous[0]
    return {
        "en-US": (f"Row {row + 1} («{label}») equals the sum of the other rows, so it cannot be told whether it is"
                  " a total row or a detail row. Please confirm and ask again."),
        "it-IT": (f"La riga {row + 1} («{label}») è uguale alla somma delle altre righe: non si può stabilire se sia"
                  " una riga di totale o di dettaglio. Confermare e chiedere di nuovo."),
    }.get(locale, f"第{row + 1}行「{label}」的数值恰好等于其余各行之和，无法判断它是合计行还是明细，请确认后再问。")


def _matches(actual, expected):
    tolerance = np.maximum(0.01, 1e-6 * np.abs(expected))
    return np.isfinite(expected) & (np.abs(actual - expected) <= tolerance + np.abs(np.spacing(expected)))


def summary_warning(locale: str) -> str:
    return {
        "en-US": "The table may contain total rows that were left in.",
        "it-IT": "La tabella potrebbe contenere righe di totale che non sono state escluse.",
    }.get(locale, "表里可能有合计行，未剔除")
