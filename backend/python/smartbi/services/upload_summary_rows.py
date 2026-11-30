"""Verify reported totals on the full upload, before applying question filters."""

from dataclasses import dataclass
import re
from unicodedata import normalize

import numpy as np
import pandas as pd


_TOTALS = {"合计", "总计", "小计", "total", "subtotal"}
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

    A leading or trailing total whose label is in no list (a 「全部」 row) is
    found by structure only; see _unlabelled_edge_totals.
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

    unsure = False
    if _edge_totals:
        found, unsure = _unlabelled_edge_totals(
            frame, dimension_columns, date_columns, numeric_columns, candidate | average)
        if found:
            keep = np.ones(size, dtype=bool)
            keep[found] = False
            kept = np.flatnonzero(keep)
            inner = summary_rows(frame.iloc[keep], field_meta, _edge_totals=False)
            removed = sorted(found + kept[list(inner.positions)].tolist())
            return SummaryRows(tuple(removed), inner.uncertain or unsure)

    positions = np.flatnonzero(candidate)
    if not len(positions) or candidate.all():
        return SummaryRows(uncertain=bool(len(positions)) or unsure)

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
    return SummaryRows(removed, len(removed) != len(positions) or unsure)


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
    """A first or last row that totals the table although its label is in no list (「全部」).

    By structure only, in a table of at least 4 rows, for a row that is not a labelled summary row:
    1. every readable measure equals the sum of the other rows (labelled summary rows left out), with at
       least 3 readable other rows and nothing unreadable;
    2. one of its category cells holds a value no other row has, in a column whose other rows repeat their
       values (发货情况 部分/部分/部分, then 全部): the odd label of a real category column;
    3. none of its category cells repeats a value of another row, and its date cells are blank. An odd value
       in a column of unique values (订单 D1..D4) says nothing either way.
    Such a row is removed. A row meeting 1 that has an odd value but fails 2 or 3 (its 全部 sits beside a
    detail row's 车间 or a date, or its only odd value is in a column of unique values) cannot be told from a
    detail row that happens to equal the sum: it stays in the arithmetic and the result is flagged uncertain,
    never silently counted twice. A row with no odd value at all is a detail row.
    Returns (rows to remove, uncertain).
    """
    size = len(frame)
    if size < 4 or not dimension_columns:
        return [], False
    measures = []
    for series, is_numeric, declared in numeric_columns:
        values, unreadable = _readings(series, is_numeric)
        if np.isfinite(values).any():
            measures.append((values, unreadable))
    if not measures:
        return [], False
    dimensions = [_cells(series) for series in dimension_columns]
    dates = [_cells(frame[name]) for name in date_columns]
    found, unsure = [], False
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
        odd_label = like_detail = odd_unique = False
        for cells in dimensions:
            cell = cells[row]
            if cell is None:
                continue
            rest = [c for c in cells[others] if c is not None]
            if cell in rest:
                like_detail = True
            elif len(set(rest)) < len(rest):
                odd_label = True
            else:
                odd_unique = True
        like_detail |= any(cells[row] is not None for cells in dates)
        if odd_label and not like_detail:
            found.append(row)
        elif odd_label or odd_unique:
            unsure = True
    return found, unsure


def _matches(actual, expected):
    tolerance = np.maximum(0.01, 1e-6 * np.abs(expected))
    return np.isfinite(expected) & (np.abs(actual - expected) <= tolerance + np.abs(np.spacing(expected)))


def summary_warning(locale: str) -> str:
    return {
        "en-US": "The table may contain total rows that were left in.",
        "it-IT": "La tabella potrebbe contenere righe di totale che non sono state escluse.",
    }.get(locale, "表里可能有合计行，未剔除")
