"""Execute a validated plan against all detail rows of the selected upload."""
from collections import defaultdict
from dataclasses import dataclass
from datetime import timedelta
from decimal import Decimal

import pandas as pd

from .plan import Plan
from .numeric_literal import noticeable_literal
from .plan_validate import PlanError, abandoned_ids, date_field, filter_values, require_consumption, validate
from .schema_card import dates, has_suspected_subtotal, numeric, present


@dataclass(frozen=True)
class Cell:
    value: object
    denominator: Decimal | None = None
    periods: tuple = ()


@dataclass(frozen=True)
class ResultRow:
    keys: tuple
    cells: tuple[Cell, ...]
    share: Cell | None = None


@dataclass(frozen=True)
class Result:
    plan: Plan
    units: tuple[str, ...]
    rows: tuple[ResultRow, ...]
    matched_rows: int
    scope: tuple[str, ...]
    overall_share: Cell | None
    overall: tuple[Cell, ...]
    excluded_subtotals: int = 0
    suspected_subtotals: bool = False
    consumed_entities: tuple[str, ...] = ()
    abandoned_entities: tuple[str, ...] = ()
    unfiltered_literals: tuple[str, ...] = ()


def _bucket(day, grain):
    if grain == "week":
        day -= timedelta(days=day.weekday())
    return day.isoformat()[:7] if grain == "month" else day.isoformat()


def _numeric(series):
    values = []
    for raw in series.dropna():
        if str(raw).strip():
            value = numeric(raw)
            if value is None:
                raise PlanError("invalid numeric cell")
            values.append(value)
    return values


def _ratio(frame, m):
    totals = {}
    for name in (*m.num, *m.den):
        values = _numeric(frame[name])
        if len(values) != len(frame) or not values or any(v < 0 for v in values):
            return Cell(None)
        totals[name] = sum(values)
    den = sum(totals[n] for n in m.den)
    return Cell(sum(totals[n] for n in m.num) / den if den else None, den)


def _aggregate(frame, m, days):
    if m.agg == "ratio":
        if m.per != "row":
            frame = frame.loc[days.loc[frame.index].notna()]
        return _ratio(frame, m)
    if m.per != "row":
        dated = days.loc[frame.index].dropna()
        buckets = {}
        for period, group in frame.loc[dated.index].groupby(dated.map(lambda day: _bucket(day, m.per))):
            if m.agg in {"count", "nunique"}:
                values = group.loc[present(group[m.col]), m.col]
                buckets[period] = len(values) if m.agg == "count" else values.nunique()
            else:
                vals = _numeric(group[m.col])
                if vals:
                    buckets[period] = sum(vals)
        values = list(buckets.values())
    elif m.agg in {"count", "nunique"}:
        values = frame.loc[present(frame[m.col]), m.col]
        return Cell(len(values) if m.agg == "count" else values.nunique())
    else:
        values = _numeric(frame[m.col])
    if not len(values):
        return Cell(None)
    if m.agg == "mean":
        return Cell(sum(values) / len(values), Decimal(len(values)))
    if m.agg in {"max", "min"}:
        value = (max if m.agg == "max" else min)(values)
        ties = tuple(k for k, v in buckets.items() if v == value) if m.per != "row" else ()
        return Cell(value, periods=ties)
    return Cell(sum(values))


def _select(frame, plan, fields, evidence, days, locale):
    selected = pd.Series(True, index=frame.index)
    consumed = []
    periods = [(plan.time, days)] if plan.time else []
    periods.extend((g, dates(frame[g.col]) if g.col else days) for g in plan.group_by
                   if any(evidence[eid].kind == "date" for eid in g.ent))
    for node, calendar_days in periods:
        for eid in node.ent:
            if evidence[eid].kind == "date":
                start, end = evidence[eid].value
                selected &= calendar_days.map(lambda d: pd.notna(d) and start <= d <= end)
                consumed.append(eid)
    for f in plan.filters:
        s = frame[f.col]
        args = filter_values(f, evidence, locale)
        number_ids = [eid for eid in f.ent if evidence[eid].kind == "number"]
        if number_ids:
            values = s.map(numeric)
            if f.op in {"in", "not_in"}:
                hit = values.isin(args)
                mask = ~hit if f.op == "not_in" else hit
            else:
                mask = getattr(values, f.op)(args[0])
            mask &= values.notna()
            consumed.extend(number_ids)
        elif f.op in {"is_null", "not_null"}:
            missing = ~present(s)
            mask = missing if f.op == "is_null" else ~missing
        elif f.op in {"eq", "ne", "in", "not_in"}:
            column = fields[f.col]
            hit = s.map(column.compare).isin([column.compare(v) for v in args])
            mask = present(s) & (~hit if f.op in {"ne", "not_in"} else hit)
        selected &= mask
    return frame.loc[selected], tuple(consumed)


def _rank(rows, index, order):
    ranked = sorted((r for r in rows if r.cells[index].value is not None),
                    key=lambda r: r.cells[index].value, reverse=order.dir == "desc")
    if len(ranked) <= order.limit:
        return ranked
    cutoff = ranked[order.limit-1].cells[index].value
    return ranked[:order.limit] + [r for r in ranked[order.limit:] if r.cells[index].value == cutoff]


def _share_denominator(frame, measure, days):
    if measure.agg == "sum" and not present(frame[measure.col]).all():
        return None
    return _aggregate(frame, measure, days).value


def execute(frame, card, plan, entities=(), *, question=None, locale="en-US", number_uses=None):
    validate(plan, card, entities, question=question, locale=locale, number_uses=number_uses)
    if tuple(frame.columns) != tuple(card.fields) or len(frame) != card.row_count:
        raise PlanError("schema and source columns differ")
    fields = card.fields
    evidence = {e.id: e for e in entities}
    needs_date = plan.time or any(m.per != "row" for m in plan.measures) or any(g.grain for g in plan.group_by)
    additive = tuple(dict.fromkeys(m.col for m in plan.measures if fields[m.col].additive))
    data = frame.reset_index(drop=True).drop(index=list(card.subtotal_positions))
    days = dates(data[date_field(plan, card)]) if needs_date else None
    matched, consumed = _select(data, plan, fields, evidence, days, locale)
    applied = list(consumed)
    if matched.empty:
        raise PlanError("no matching detail rows", code="no_rows")
    suspected = has_suspected_subtotal(matched, additive)
    key_columns = []
    overall_share = None
    for g in plan.group_by:
        if g.grain:
            keys = days.loc[matched.index].map(lambda day: _bucket(day, g.grain) if pd.notna(day) else None)
            key_columns.append(keys)
            if keys.notna().any():
                applied.extend(eid for eid in g.ent if evidence[eid].kind == "number")
        else:
            key_columns.append(matched[g.col].where(present(matched[g.col])).map(
                lambda v: fields[g.col].literal(v) if pd.notna(v) else None))

    if plan.kind == "detail":
        rows = [ResultRow((), tuple(Cell(v if pd.notna(v) and str(v).strip() else None) for v in record))
                for record in matched[[m.col for m in plan.measures]].itertuples(index=False, name=None)]
    else:
        groups = defaultdict(list)
        for i in matched.index:
            key = tuple(col.at[i] for col in key_columns)
            groups[key].append(i)
        # The overall total and each final group are distinct rendered scopes.
        suspected |= any(has_suspected_subtotal(matched.loc[i], additive) for i in groups.values())
        rows = []
        measures = {m.id: m for m in plan.measures}
        den_cache = {}
        if plan.share:
            numerator = measures[plan.share.of]
            base = numerator.model_copy(update={"col": plan.share.base_col, "agg": "sum"}) if plan.share.base_col else numerator
            pool = data if plan.share.denominator == "all_rows" else matched
            total_den = _share_denominator(pool, base, days)
            total_num = _aggregate(matched, numerator, days).value
            overall_share = Cell(total_num / Decimal(total_den) if total_den and total_num is not None else None, total_den)
        for key, indices in sorted(groups.items(), key=lambda entry: tuple((x is None, x or "") for x in entry[0])):
            group = matched.loc[indices]
            cells = tuple(_aggregate(group, m, days) for m in plan.measures)
            share = None
            if plan.share:
                m = measures[plan.share.of]
                parent = key[:-1] if plan.share.denominator == "parent_group" else ()
                group_base = plan.share.base_col and plan.share.denominator == "same_filters"
                if group_base:
                    parent = key
                if parent not in den_cache:
                    if plan.share.denominator == "parent_group":
                        pool = matched.loc[[i for k, idx in groups.items() if k[:-1] == parent for i in idx]]
                    elif group_base:
                        pool = group
                    else:
                        pool = data if plan.share.denominator == "all_rows" else matched
                    den_cache[parent] = _share_denominator(pool, base, days)
                den = den_cache[parent]
                val = cells[list(measures).index(m.id)].value
                share = Cell(val / Decimal(den) if den and val is not None else None, den)
            rows.append(ResultRow(key, cells, share))
        if plan.order:
            rows = _rank(rows, list(measures).index(plan.order.by), plan.order)
            applied.extend(plan.order.ent)
    abandoned = abandoned_ids(number_uses)
    require_consumption(entities, applied, abandoned)
    if not rows:
        raise PlanError("no eligible result rows", code="no_rows")
    units = tuple("" if m.agg in {"count", "nunique"} and plan.kind != "detail" else fields[m.col].unit
                  for m in plan.measures)
    scope = tuple(e.quote for e in entities if any(e.id in n.ent for n in (*plan.filters, *((plan.time,) if plan.time else ()))))
    scope += tuple(e.quote for e in entities if e.kind == "date" and any(e.id in g.ent for g in plan.group_by))
    scope += tuple(f.quote for f in plan.filters if not f.ent and f.quote)
    overall = tuple(_aggregate(matched, m, days) for m in plan.measures) if plan.group_by else ()
    unfiltered = tuple(evidence[eid].quote for eid in abandoned
                       if number_uses[eid].kind == "ignore" and noticeable_literal(evidence[eid].quote))
    return Result(plan, units, tuple(rows), len(matched), scope, overall_share, overall,
                  len(card.subtotal_positions), suspected, tuple(applied), abandoned, unfiltered)
