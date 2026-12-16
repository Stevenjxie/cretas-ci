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
    # (position, label, column) of first / last rows that equal the sum of the other rows under a total-like
    # label that is not a total label: kept in the arithmetic; an answer adding them to other rows must refuse.
    ambiguous: tuple[tuple[int, str, str], ...] = ()
    # Per ambiguous row, the (column, value) a filter can name to select that row alone, or None when no
    # dimension cell of the row is unique in its column (降本40 round 4, review3 F1: a hint must not loop).
    hints: tuple = ()

    # Keep the detector's unverified positions for column-level chart warnings.
    unverified: tuple[int, ...] = ()

    def retained_index(self, frame):
        """Carry source row identity through filters and grouping."""
        positions = self.unverified + tuple(row for row, _, _ in self.ambiguous)
        return frame.index.take(list(positions))

    def details(self, frame):
        if not self.positions:
            return frame
        keep = np.ones(len(frame), dtype=bool)
        keep[list(self.positions)] = False
        return frame.iloc[keep]


_COMMENT_PREFIXES = (
    "注：", "注:", "注 :", "说明：", "说明:", "备注：", "备注:", "note:", "note ：", "remark:",
)


def import_details(frame: pd.DataFrame) -> pd.DataFrame:
    """Remove comments before verifying totals. Preserve indices for the original JSON payload."""
    if frame.empty:
        return frame

    def is_comment(row):
        for value in row:
            if isinstance(value, str):
                if value.strip():
                    return value.strip().casefold().startswith(_COMMENT_PREFIXES)
                continue
            if pd.notna(value):
                return False
        return False

    comments = np.fromiter((is_comment(row) for row in frame.itertuples(index=False, name=None)),
                           dtype=bool, count=len(frame))
    if comments.any():
        frame = frame.iloc[~comments]
    return summary_rows(frame).details(frame)


def summary_rows(frame: pd.DataFrame, field_meta=()) -> SummaryRows:
    """A dated subtotal can cover its day's rows even when they are interleaved.

    Other subtotals close preceding detail blocks. A leading or trailing grand
    total covers the table after verified subtotals are removed. Unverified
    rows stay in the arithmetic.

    A leading or trailing row that equals the sum of the other rows under a
    total-like label (全部) is ambiguous, never removed (_ambiguous_edge_totals).
    Under any other label it is a detail row, as on base.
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

    # The Italian grand-total footer uses a long label that can also occur in
    # detail data. Only submit an undated, otherwise empty footer to the same
    # arithmetic verification used for ordinary totals.
    if size >= 3 and date_columns and not candidate[-1]:
        footer = [str(series.iloc[-1]).strip() for series in dimension_columns if pd.notna(series.iloc[-1])]
        filled_footer = [_label(value) for value in footer if value not in _EMPTY_CELLS]
        if filled_footer == ["totalecomplessivo"] and all(
            pd.isna(frame[name].iloc[-1]) or str(frame[name].iloc[-1]).strip() in _EMPTY_CELLS
            for name in date_columns
        ):
            candidate[-1] = True

    ambiguous, hints = _ambiguous_edge_totals(dimension_columns, numeric_columns, candidate | average)

    positions = np.flatnonzero(candidate)
    if not len(positions) or candidate.all():
        return SummaryRows(uncertain=bool(len(positions)), ambiguous=ambiguous, hints=hints,
                           unverified=tuple(positions.tolist()))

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
    block_sum = np.zeros(len(blocks), dtype=bool)
    block_veto = np.zeros(len(blocks), dtype=bool)
    for series, is_numeric, declared in numeric_columns:
        values, unreadable = _readings(series, is_numeric)
        valid = np.isfinite(values)
        if not (valid.any() or is_numeric or declared):
            continue
        header = str(series.name)
        additive = bool(ADDITIVE.search(header)) and not INTENSIVE.search(header)
        readings = np.where(valid, values, 0.0)
        lows = np.where(valid & ~candidate, values, np.inf)
        highs = np.where(valid & ~candidate, values, -np.inf)
        checked.append((values, readings, valid, unreadable, lows, highs, additive))
        if not len(blocks):
            continue
        sums = np.r_[0.0, np.cumsum(readings)]
        counts = np.r_[0, np.cumsum(valid)]
        errors = np.r_[0, np.cumsum(unreadable)]
        expected = sums[blocks] - sums[starts]
        covered = counts[blocks] - counts[starts]
        invalid = errors[blocks] - errors[starts]
        # [start, block) holds no candidate row; an empty block reads the candidate itself, which is infinite.
        spans = np.c_[starts, blocks].ravel()
        low = np.minimum.reduceat(lows, spans)[::2]
        high = np.maximum.reduceat(highs, spans)[::2]
        if day_codes is not None:
            expected = np.where(dated, np.bincount(day_codes, readings)[block_days] - readings[blocks], expected)
            covered = np.where(dated, np.bincount(day_codes, valid)[block_days] - valid[blocks], covered)
            invalid = np.where(dated, np.bincount(day_codes, unreadable)[block_days] - unreadable[blocks], invalid)
            day_low = np.full(day_codes.max() + 1, np.inf)
            day_high = np.full(day_codes.max() + 1, -np.inf)
            np.minimum.at(day_low, day_codes, lows)
            np.maximum.at(day_high, day_codes, highs)
            low = np.where(dated, day_low[block_days], low)
            high = np.where(dated, day_high[block_days], high)
        is_sum, veto = _reading_kind(values[blocks], expected, covered, invalid, low, high, additive)
        block_sum |= is_sum
        block_veto |= veto

    if not checked:
        return SummaryRows(uncertain=True, unverified=tuple(positions.tolist()))
    block_ok &= block_sum & ~block_veto
    verified = blocks[block_ok]
    # A grand total that is not the first or last row (a maker / note row follows it) closes no block of its
    # own: it is checked against the whole table like an edge total. 小计 only ever closes its block.
    retry = ~block_ok & ~local[blocks] & ~average[blocks]
    edges = np.sort(np.r_[edges, blocks[retry]]).astype(int)
    edge_ok = ~average[edges]
    edge_sum = np.zeros(len(edges), dtype=bool)
    edge_veto = np.zeros(len(edges), dtype=bool)
    others = np.ones(size, dtype=bool)
    others[verified] = False
    others[edges] = False
    for values, readings, valid, unreadable, lows, highs, additive in checked:
        expected = readings.sum() - readings[verified].sum() - readings[edges]
        covered = valid.sum() - valid[verified].sum() - valid[edges]
        invalid = unreadable.sum() - unreadable[verified].sum() - unreadable[edges]
        low = np.full(len(edges), lows[others].min(initial=np.inf))
        high = np.full(len(edges), highs[others].max(initial=-np.inf))
        is_sum, veto = _reading_kind(values[edges], expected, covered, invalid, low, high, additive)
        edge_sum |= is_sum
        edge_veto |= veto
    edge_ok &= edge_sum & ~edge_veto
    removed_mask = np.zeros(size, dtype=bool)
    removed_mask[verified] = True
    removed_mask[edges[edge_ok]] = True
    removed = tuple(np.flatnonzero(removed_mask).tolist())
    return SummaryRows(removed, len(removed) != len(positions), ambiguous, hints,
                       tuple(positions[~removed_mask[positions]].tolist()))


def blank_total_labels(frame, dimension, measure):
    """SQL charts only. Verify a single blank against all details, independent of GROUP BY order."""
    blank = frame[dimension].astype("string").str.strip().eq("").fillna(False)
    if blank.sum() != 1:
        return []
    # A group made up of several blank details is not a single source footer.
    readings, invalid = _readings(frame[measure], pd.api.types.is_numeric_dtype(frame[measure]))
    mask = blank.to_numpy(dtype=bool)
    others = readings[~mask]
    if invalid.any() or not np.isfinite(others).any():
        return []
    if _matches(readings[mask], np.array([np.nansum(others)]))[0]:
        return frame.loc[blank, dimension].tolist()
    return []


def has_total_group(groups):
    """A grouped result is only a read hint. Verify retained rows on the original upload."""
    frame = pd.DataFrame(groups, columns=["category", "amount"])
    result = summary_rows(frame)
    return bool(result.positions or result.uncertain or result.ambiguous
                or blank_total_labels(frame, "category", "amount"))


def affected_total_columns(frame, columns, *, retained=None):
    """Identify measures which actually include a number from a retained row."""
    if retained is None:
        retained = summary_rows(frame).retained_index(frame)
    if not len(retained):
        return set()
    kept = frame.loc[frame.index.isin(retained)]
    if kept.empty:
        return set()
    return {name for name in columns if name in kept and np.isfinite(
        _readings(kept[name], pd.api.types.is_numeric_dtype(kept[name]))[0]).any()}


def _reading_kind(actual, expected, covered, invalid, low, high, additive):
    """How one column of a labelled total row reads against the rows it covers: (is the sum, contradicts).

    A total row repeats the sum in its additive columns. In a column that cannot be added (pass rate, unit
    price, running total) it carries a ratio or an average, which always lies between the smallest and the
    largest covered reading, or it is left blank. Neither contradicts the row being a total; neither proves
    it. A column whose header names an additive quantity (产量 / 件数 / 金额) must be the sum or blank.
    Anything else contradicts: the row stays in the arithmetic (B474).
    """
    filled = np.isfinite(actual)
    is_sum = filled & (covered > 0) & (invalid == 0) & _matches(actual, expected)
    slack = 1e-9 * np.maximum(1.0, np.abs(np.where(filled, actual, 0.0)))
    within = (covered == 0) | ((actual >= low - slack) & (actual <= high + slack))
    neutral = ~filled | (within & (not additive))
    return is_sum, ~(is_sum | neutral)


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


def _ambiguous_edge_totals(dimension_columns, numeric_columns, labelled):
    """First / last rows under a total-like label whose every readable measure equals the sum of the other rows.

    The sum check: a table of at least 4 rows, at least 3 readable other rows (labelled summary rows left out),
    nothing unreadable, and a non-zero sum. A category cell whose whole label is total-like (_TOTAL_LIKE:
    全部 / 汇总 ...) makes such a row ambiguous: it may be the total or a real category, so it stays in the
    arithmetic and is returned to be refused by any answer that adds it to other rows (降本40: 判断不了就如实拒绝,
    不出数). A row under any other label (白 / 夜 / 张三 / 乙) is a detail row, whatever its
    sum and whichever cells are blank: nothing is removed by structure (降本40 rule 3, review2 B1).
    Returns ((position, label, column), ...) and, per row, the filter that selects it alone (_unique_cell).
    """
    labels = [(str(series.name), _cells(series)) for series in dimension_columns]
    size = len(labelled)
    if size < 4:
        return (), ()
    edges = []
    for row in sorted({0, size - 1}):
        if labelled[row]:
            continue
        total_like = [(cells[row], name) for name, cells in labels
                      if cells[row] is not None and _label(cells[row]) in _TOTAL_LIKE]
        if total_like:
            edges.append((row, *total_like[0]))
    if not edges:
        return (), ()
    measures = []
    for series, is_numeric, declared in numeric_columns:
        values, unreadable = _readings(series, is_numeric)
        if np.isfinite(values).any():
            measures.append((values, unreadable))
    if not measures:
        return (), ()
    ambiguous = []
    for row, label, column in edges:
        others = ~labelled
        others[row] = False
        for values, unreadable in measures:
            valid = np.isfinite(values)
            expected = np.where(valid, values, 0.0)[others].sum()
            if (not valid[row] or valid[others].sum() < 3 or unreadable[others].any() or expected == 0
                    or not _matches(values[row:row + 1], np.array([expected]))[0]):
                break
        else:
            ambiguous.append((row, label, column))
    hints = tuple(_unique_cell(labels, row, label, column) for row, label, column in ambiguous)
    return tuple(ambiguous), hints


def _unique_cell(labels, row, label, column):
    """(column, value) of a dimension cell of `row` that no other row repeats, the row's own label first.

    A filter on it matches this row alone; a value repeated in its column (全部 on D1 and D4) would match the
    row together with others and be refused again (review3 F1). None when no such cell exists.
    """
    ordered = sorted(labels, key=lambda item: item[0] != column)
    for name, cells in ordered:
        value = cells[row]
        if value is None:
            continue
        key = _label(value)
        if key and sum(cell is not None and _label(cell) == key for cell in cells) == 1:
            return name, value
    return None


def ambiguous_total_note(summary: "SummaryRows", locale: str = "zh-CN") -> str:
    """The refusal for an answer that would add an ambiguous total-like row to other rows: row, reason, and
    the filter on the row's own value that still answers (降本40 round 3)."""
    row, label, _ = summary.ambiguous[0]
    hint = summary.hints[0] if summary.hints else None
    lang = {"en-US": 1, "it-IT": 2}.get(locale, 0)
    note = (
        f"第{row + 1}行「{label}」的数值恰好等于其余各行之和，无法判断它是合计行还是明细。",
        f"Row {row + 1} («{label}») equals the sum of the other rows, so it cannot be told whether it is"
        " a total row or a detail row.",
        f"La riga {row + 1} («{label}») è uguale alla somma delle altre righe: non si può stabilire se sia"
        " una riga di totale o di dettaglio.",
    )[lang]
    if hint is None:
        # no cell selects this row alone: a filter hint would match it with other rows and loop (review3 F1)
        return note
    column, value = hint
    return note + (
        f"如果想看这一行本身，可以按「{column}={value}」筛选后再问。",
        f" To see that row itself, filter on «{column}={value}» and ask again.",
        f" Per vedere solo quella riga, filtrare «{column}={value}» e chiedere di nuovo.",
    )[lang]


def _matches(actual, expected):
    tolerance = np.maximum(0.01, 1e-6 * np.abs(expected))
    return np.isfinite(expected) & (np.abs(actual - expected) <= tolerance + np.abs(np.spacing(expected)))


def summary_warning(locale: str) -> str:
    return {
        "en-US": "The table may contain total rows that were left in.",
        "it-IT": "La tabella potrebbe contenere righe di totale che non sono state escluse.",
    }.get(locale, "表里可能有合计行，未剔除")
