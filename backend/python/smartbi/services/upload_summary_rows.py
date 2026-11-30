"""Verify reported totals on the full upload, before applying question filters."""

from dataclasses import dataclass
import re
from unicodedata import normalize

import numpy as np
import pandas as pd


_TOTALS = {"合计", "总计", "小计", "全部", "total", "subtotal"}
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


def summary_rows(frame: pd.DataFrame, field_meta=()) -> SummaryRows:
    """A dated subtotal can cover its day's rows even when they are interleaved.

    Other subtotals close preceding detail blocks. A leading or trailing grand
    total covers the table after verified subtotals are removed. Unverified
    rows stay in the arithmetic.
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
        if not excluded and not identifier and (declared or not role.get("is_dimension")):
            numeric_columns.append((series, is_numeric, declared))

    positions = np.flatnonzero(candidate)
    if not len(positions) or candidate.all():
        return SummaryRows(uncertain=bool(len(positions)))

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
        if is_numeric:
            values = series.to_numpy(dtype=float, na_value=np.nan)
            unreadable = series.notna().to_numpy() & ~np.isfinite(values)
        else:
            raw = series.astype("string").str.strip()
            cleaned = raw.str.replace(r"^([+-]?\d{1,3}(?:,\d{3})+)(\.\d+)?(%?)$",
                                      lambda m: m[0].replace(",", ""), regex=True)
            values = pd.to_numeric(cleaned.str.rstrip("%"), errors="coerce").to_numpy(dtype=float, na_value=np.nan)
            unreadable = (raw.notna() & ~raw.isin(["", "无", "-", "—", "/", "空"])).to_numpy() & ~np.isfinite(values)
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
    return SummaryRows(removed, len(removed) != len(positions))


def _matches(actual, expected):
    tolerance = np.maximum(0.01, 1e-6 * np.abs(expected))
    return np.isfinite(expected) & (np.abs(actual - expected) <= tolerance + np.abs(np.spacing(expected)))


def summary_warning(locale: str) -> str:
    return {
        "en-US": "The table may contain total rows that were left in.",
        "it-IT": "La tabella potrebbe contenere righe di totale che non sono state escluse.",
    }.get(locale, "表里可能有合计行，未剔除")
