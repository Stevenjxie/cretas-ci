"""Structural and grounding gates. No question interpretation takes place here."""
from collections import Counter
from dataclasses import dataclass

from .normalization import canonical
from .numeric_literal import parse_literal, unit_key
from .plan import Plan


class PlanError(ValueError):
    def __init__(self, message, *, code="invalid_plan"):
        self.code = code
        super().__init__(message)


@dataclass(frozen=True)
class SpanUse:
    kind: str
    table: str | None = None
    column: str | None = None


def abandoned_ids(number_uses):
    return tuple(eid for eid, use in (number_uses or {}).items() if use.kind in {"ignore", "reference"})


def _numeric_conflict():
    raise PlanError("numeric span needs clarification", code="numeric_span")


def _require(condition, message):
    if not condition:
        raise PlanError(message)


def require_consumption(entities, consumed, abandoned=()):
    required = Counter({e.id: 1 for e in entities if e.kind in {"number", "date"}})
    actual = Counter((*consumed, *abandoned))
    if actual != required:
        missing = {e.kind for e in entities if e.id in required and actual[e.id] != 1}
        raise PlanError("numeric or calendar span was not consumed",
                        code="numeric_span" if "number" in missing else "date_span")


def date_field(plan, card):
    if plan.time:
        return plan.time.col
    names = [c.name for c in card.columns if c.role == "time"]
    _require(len(names) == 1, "select a date column")
    return names[0]


def filter_values(f, entities, locale="en-US"):
    args = [entities[e] for e in f.ent if entities[e].kind != "column"]
    if f.op in {"gt", "ge", "lt", "le"} or any(e.kind == "number" for e in args):
        _require(len(args) == 1 and args[0].kind == "number" and f.candidate is None,
                 "numeric filter requires one number")
        if f.op in {"is_null", "not_null"}:
            _numeric_conflict()
        return [selected_number(args[0], f.quote, locale)]
    if f.candidate is not None:
        _require(len(args) == 1 and (f.col, f.candidate) in args[0].candidates, "unknown value candidate")
        return [f.candidate]
    _require(not any(e.kind == "partial" for e in args), "partial name requires an enumerated choice")
    return [next((v for col, v in e.candidates if col == f.col and canonical(v) == canonical(e.value)), e.value)
            for e in args]


def selected_number(entity, quote, locale):
    value = parse_literal(entity.quote, locale)
    if value is None or (quote and quote != entity.quote):
        raise PlanError("numeric span needs clarification", code="numeric_span")
    return value


def validate(plan: Plan, card, entities, *, question=None, locale="en-US", number_uses=None):
    if any(e.kind == "date" and e.value is None for e in entities):
        raise PlanError("unresolved calendar interval", code="date_span")
    fields = card.fields
    found = {e.id: e for e in entities}
    used = Counter()
    abandoned = set(abandoned_ids(number_uses))
    if number_uses is not None and set(number_uses) != {e.id for e in entities if e.kind == "number"}:
        _numeric_conflict()

    def number_binding(e, purpose, column=None):
        if e.id in abandoned:
            _numeric_conflict()
        if number_uses is not None:
            role = number_uses[e.id]
            if (role.kind, role.column) != (purpose, column):
                _numeric_conflict()

    def field(name):
        if name not in fields:
            raise PlanError("unknown column", code="unknown_column")
        return fields[name]

    def evidence(node, kinds, columns=()):
        result = []
        for eid in node.ent:
            _require(eid in found, "unknown entity")
            e = found[eid]
            _require(e.kind in kinds and (e.kind != "column" or e.value in columns), "invalid entity binding")
            used[eid] += 1
            result.append(e)
        return result

    ids = {m.id for m in plan.measures}
    _require(len(ids) == len(plan.measures) and all(ids), "duplicate or empty measure ID")
    for m in plan.measures:
        c = field(m.col)
        evidence(m, {"column"}, [c.name])
        if c.mixed_units:
            raise PlanError("incompatible units", code="mixed_units")
        if plan.kind == "detail":
            _require(m.per == "row" and not m.num and not m.den, "detail only supports row values")
            continue
        _require(c.role == "rate" if m.agg == "ratio" else c.role != "rate", "rate needs a ratio")
        if m.agg == "ratio":
            _require(c.num and c.den and (m.num, m.den) == (c.num, c.den), "invalid ratio operands")
            _require(all(field(n).role == "measure" for n in (*m.num, *m.den)), "invalid ratio column")
            if any(field(n).mixed_units for n in (*m.num, *m.den)):
                raise PlanError("incompatible ratio units", code="mixed_units")
        else:
            _require(not m.num and not m.den, "unexpected ratio operands")
            _require(c.role == "measure" or m.agg in {"count", "nunique"}, "not a measure")
            if m.agg == "sum" or (m.per != "row" and m.agg not in {"count", "nunique"}):
                _require(c.additive, "not additive")
        if m.per != "row":
            date_field(plan, card)

    if plan.kind == "detail":
        _require(not (plan.group_by or plan.order or plan.share), "incompatible detail plan")
    if plan.kind == "ranking":
        _require(plan.order and plan.group_by, "ranking requires order and groups")
    if plan.kind == "grouped":
        _require(plan.group_by, "grouped question needs a group")
    if plan.time:
        _require(field(plan.time.col).role == "time", "not a date column")
        parts = evidence(plan.time, {"column", "date"}, [plan.time.col])
        _require(all(e.value for e in parts), "unresolved calendar interval")
        _require(parts, "time selection has no entity")
    keys = set()
    for g in plan.group_by:
        _require(bool(g.grain) != bool(g.col), "specify one grouping key")
        name = g.col or date_field(plan, card)
        _require(field(name).role in {"time", "dimension"}, "not a grouping column")
        kinds = {"column", "date"} if field(name).role == "time" else {"column"}
        if g.grain:
            kinds.add("number")
        periods = evidence(g, kinds, [name])
        for e in periods:
            if e.kind == "number":
                number_binding(e, "period", name)
                amount = selected_number(e, "", locale)
                width = {("天", 1): "day", ("天", 7): "week", ("周", 1): "week", ("个月", 1): "month"}
                if width.get((e.unit, amount)) != g.grain:
                    _numeric_conflict()
            else:
                _require(e.value is not None, "unresolved grouping period")
        _require((name, g.grain) not in keys, "repeated grouping key")
        keys.add((name, g.grain))
    for f in plan.filters:
        c = field(f.col)
        parts = evidence(f, {"column", "value", "code", "literal", "partial", "number"}, [f.col])
        args = [e for e in parts if e.kind != "column"]
        numbers = [e for e in args if e.kind == "number"]
        for e in numbers:
            number_binding(e, "filter", f.col)
        values = filter_values(f, found, locale)
        if numbers:
            _require(c.role in {"dimension", "rate", "measure"}, "numeric filter requires a numeric source")
            _require(not numbers[0].unit or not c.unit or unit_key(numbers[0].unit) == unit_key(c.unit),
                     "threshold unit mismatch")
        if f.op in {"eq", "ne", "in", "not_in"}:
            if not numbers and (c.role != "dimension" or not values or not all(v in c.values for v in values)):
                raise PlanError("value absent", code="value_absent")
            _require(f.op in {"in", "not_in"} or len(values) == 1, "expected one value")
        elif f.op in {"gt", "ge", "lt", "le"}:
            _require(c.role in {"rate", "measure", "dimension"} and len(args) == 1 and args[0].kind == "number",
                     "numeric filter requires threshold")
            _require(not args[0].unit or not c.unit or unit_key(args[0].unit) == unit_key(c.unit), "threshold unit mismatch")
        else:
            _require(not args and f.quote and question is not None and f.quote in question, "ungrounded null filter")
        if f.quote:
            _require(question is not None and f.quote in question, "unverified filter quote")

    if plan.share:
        source = next((m for m in plan.measures if m.id == plan.share.of), None)
        _require(source and source.agg in {"sum", "count"} and source.per == "row", "invalid share measure")
        if plan.share.base_col:
            base = field(plan.share.base_col)
            _require(base.additive and not base.mixed_units and base.unit == fields[source.col].unit,
                     "incompatible share denominator")
        evidence(plan.share, {"column"}, [plan.share.base_col] if plan.share.base_col else [])
        _require(plan.share.denominator != "parent_group" or len(keys) >= 2, "parent group missing")
    if plan.order:
        _require(plan.order.by in ids, "unknown order measure")
        limits = evidence(plan.order, {"number"})
        if limits:
            _require(len(limits) == 1, "top-N requires one count")
            number_binding(limits[0], "top_n")
            if selected_number(limits[0], "", locale) != plan.order.limit:
                _numeric_conflict()
    for r in plan.rejected:
        _require(r.quote and question is not None and r.quote in question, "unverified rejected phrase")
        for eid in r.ent:
            _require(eid in found and found[eid].quote == r.quote, "rejected quote mismatch")
            if found[eid].kind == "number" and eid in abandoned:
                continue
            if found[eid].kind in {"number", "date"}:
                raise PlanError("numeric or calendar span needs clarification",
                                code="numeric_span" if found[eid].kind == "number" else "date_span")
            if r.why == "not_candidate":
                _require(found[eid].kind in {"column", "partial", "literal", "code", "value"},
                         "not an optional name candidate")
            used[eid] += 1
    for claim in plan.claims:
        _require(field(claim.col).role in {"measure", "rate"} and any(m.col == claim.col for m in plan.measures),
                 "claim is not about a planned measure")
        # Analysis claims are descriptive. They cannot stand in for a
        # comparison or range operated on by the current executor.
        parts = [found[eid] for eid in claim.ent if eid in found]
        _require(parts, "claim lacks evidence")
        _require(len(parts) == len(claim.ent) and all(
            e.kind == ("number" if claim.kind == "threshold" else "date") for e in parts), "invalid claim evidence")
        if claim.kind == "threshold":
            for part in parts:
                if part.id in abandoned:
                    _numeric_conflict()
                selected_number(part, "", locale)
        else:
            _require(all(e.value is not None for e in parts), "claim lacks evidence")
        _require(all(not e.unit or unit_key(e.unit) == unit_key(fields[claim.col].unit) for e in parts),
                 "claim unit mismatch")
    for e in entities:
        if e.id in abandoned:
            if used[e.id]:
                _numeric_conflict()
            continue
        if e.kind in {"number", "date"} and used[e.id] != 1:
            raise PlanError("numeric or calendar span needs clarification",
                            code="numeric_span" if e.kind == "number" else "date_span")
        _require(used[e.id] == 1, "entity must be bound exactly once")
    return plan
