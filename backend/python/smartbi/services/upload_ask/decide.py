"""Closed decision slots. Only WireRequest crosses the provider boundary."""
import json
from dataclasses import dataclass, field
from typing import Awaitable, Callable, get_args

from .normalization import canonical
from .plan import Agg, Denominator, Per, Plan
from .plan_validate import PlanError


class Unavailable(PlanError):
    def __init__(self, message="decision provider unavailable"):
        super().__init__(message, code="decision_unavailable")


class Ambiguous(PlanError):
    def __init__(self, slot, options):
        self.slot, self.options = slot, options
        super().__init__(f"clarify {slot}")


@dataclass(frozen=True)
class Gates:
    minimum: float
    margin: float
    ask: float
    complete: float

    def __post_init__(self):
        if not all(0 <= v <= 1 for v in (self.minimum, self.margin, self.ask, self.complete)):
            raise ValueError("invalid decision thresholds")


@dataclass(frozen=True)
class Option:
    value: tuple
    label: str


@dataclass(frozen=True)
class Pick:
    value: tuple | bool
    p: float | None


@dataclass(frozen=True)
class WireRequest:
    prompt: str
    choices: tuple[tuple[str, str], ...]
    predicate: bool
    slot: str
    pair: tuple[str, str] | None = None
    batch: dict[str, list[tuple[str, str]]] | None = None


@dataclass(frozen=True)
class TableOption:
    id: str
    name: str
    card: object


# A JSON transport returns one offered option ID or a boolean, never a generated column/value.
JsonTransport = Callable[[WireRequest], Awaitable[str | bool]]
DecisionTransport = Callable[[WireRequest], Awaitable[dict[str, float] | dict[str, dict[str, float]] | float]]


async def _configured_decision(req):
    from common.llm_router import call_decision_choice, call_decision_choice_batch, call_decision_predicate

    if req.pair is None or not all(req.pair):
        raise Unavailable("decision model is not configured")
    configured = {"pair": req.pair}
    messages = [{"role": "user", "content": req.prompt}]
    if req.batch is not None:
        return await call_decision_choice_batch(messages, req.batch, **configured)
    if req.predicate:
        return await call_decision_predicate("按给出的规则判断。", req.prompt, name="slot", **configured)
    return await call_decision_choice(messages, list(req.choices), name="slot", **configured)


async def _try_transport(transport, request):
    try:
        return await transport(request)
    except Exception:
        # A transport exception can encapsulate a request body. Do not attach it
        # to an error object exported by the capability.
        return None


RULES = {
    "table": "选择用户指的上传表。",
    "plan_pick": "选择完整符合用户口径的候选计划。不匹配或条件不全时选择反问。",
    "kind": "选择用户要的回答形状。",
    "measure": "选择主指标或明细列。不能唯一决定请指出。",
    "include": "用户也要求这个指标吗？",
    "agg": "选择统计量。用户说不要 X 要 Y 时选 Y。",
    "per": "选择观察单位；日均的观察单位为每天。",
    "group": "选择分组键。",
    "entity": "这段实体在问句中承担什么角色？",
    "fuzzy": "选择这段原话实际指的表内取值。",
    "share": "有占比要求时选择分母范围。",
    "share_base": "分母用同一指标还是另外一列合计？",
    "order": "选择极值排序方向。",
    "revised": "用户是否否定了一个原先的说法？",
    "ask": "当前信息不足、歧义或多子句无法唯一回答，需要反问吗？",
    "complete": "口径句是否覆盖用户全部肯定与否定条件且没有增加限制？",
}
KINDS = {"scalar": "算一个数", "grouped": "分组汇总", "ranking": "排名找极值", "detail": "列明细",
         "analysis": "要解读", "unrelated": "不是问这张表"}
AGGS = dict(zip(get_args(Agg), ("合计", "平均", "最低", "最高", "计数", "去重计数", "比率")))
GRAINS = {"row": "每行", "day": "每日", "week": "每周", "month": "每月"}
DENOMS = {"none": "不求占比", **dict(zip(get_args(Denominator), ("全表", "同筛选范围", "上级分组")))}


def _enum(mapping):
    return tuple(Option((key,), label) for key, label in mapping.items())


def named(value, *parts, template="{}"):
    return Option(value, template.format(*parts))


def options(slot, card, *, entity=None, tables=(), detail=False):
    dims = [c.name for c in card.columns if c.role == "dimension"]
    measures = [c.name for c in card.columns if c.role in {"measure", "rate"}]
    if slot == "ask":
        return _enum({"no": "可以回答", "yes": "需要反问"})
    if slot == "table":
        return tuple(named((t.id,), t.name, *t.card.fields,
                           template="{} (" + ", ".join("{}" for _ in t.card.fields) + ")")
                     for t in tables) + _enum({"none": "都不是", "ask": "需要问"})
    if slot == "kind":
        return _enum(KINDS)
    if slot == "measure":
        return tuple(named(("col", n), n) for n in (card.fields if detail else measures)) + _enum({"missing": "表里没有", "ambiguous": "两个都说得通"})
    if slot == "agg":
        return _enum(AGGS)
    if slot == "per":
        return _enum({g: GRAINS[g] for g in get_args(Per)})
    if slot == "group":
        return (_enum({"none": "不分组"}) + tuple(named(("col", n), n) for n in dims) +
                tuple(Option(("grain", g), GRAINS[g]) for g in ("day", "week", "month")))
    if slot == "share":
        return _enum(DENOMS)
    if slot == "order":
        return _enum({"asc": "最低", "desc": "最高"})
    if slot == "fuzzy":
        def preference(v):
            if canonical(entity.value) == canonical(v):
                return 0, "档案完全一致"
            if canonical(v).startswith(canonical(entity.value)):
                return 1, "可能的简称"
            return 2, "部分重叠"

        ordered = sorted(entity.candidates, key=lambda pair: preference(pair[1])[0])
        return tuple(named(("value", c, v), c, v, template="{} = {} (" + preference(v)[1] + ")") for c, v in ordered) + _enum(
            {"none": "都不是", "absent": "档案或表里没有这个名字"})
    if slot != "entity" or entity is None:
        raise ValueError("invalid slot")
    result = list(_enum({"negated_alternative": "被否定的说法", "table_reference": "只是指代这张表"}))
    if entity.candidates or entity.kind in {"code", "literal", "value", "partial"}:
        result.extend(_enum({"not_candidate": "都不是，这段不是独立条件", "absent": "档案或表里没有这个名字"}))
    if entity.kind == "column":
        result.append(named(("field", entity.value), entity.value, template="指代计划中的列 {}"))
    if entity.kind == "date":
        result.extend(named(("time", c.name), c.name, template="{} 时间范围") for c in card.columns if c.role == "time")
    elif entity.kind == "number":
        for n in measures:
            for op, label in {"gt": ">", "ge": "≥", "lt": "<", "le": "≤", "claim": "判断阈值"}.items():
                result.append(named((op, n), n, template="{} " + label))
    elif entity.kind != "column" or entity.candidates:
        columns = list(dict.fromkeys(c for c, _ in entity.candidates)) or dims
        for n in columns:
            result.extend((named(("eq", n), n, template="{} 筛选等于"), named(("ne", n), n, template="{} 筛选排除")))
    return tuple(result)


@dataclass
class Decisions:
    card: object = field(repr=False)
    question: str = field(repr=False)
    entities: tuple = field(repr=False)
    gates: Gates
    tables: tuple[TableOption, ...] = field(default=(), repr=False)
    json_slots: frozenset[str] = frozenset()
    json_transport: JsonTransport | None = field(default=None, repr=False)
    history: tuple[str | Plan, ...] = field(default=(), repr=False)
    decision_transport: DecisionTransport = field(default=_configured_decision, repr=False)
    locale: str = "en-US"
    pair: tuple[str, str] | None = None
    number_uses: dict = field(default_factory=dict, repr=False)

    def request(self, slot, choices, context):
        payload = {
            "question": self.question,
            "locale": self.locale,
            "history": [h.model_dump(mode="json") if isinstance(h, Plan) else h for h in self.history],
            "columns": [[c.name, c.role, c.unit, c.additive, c.num, c.den, c.mixed_units] for c in self.card.columns],
            "entities": [[e.id, e.kind, e.start, e.end, e.quote, e.candidates] for e in self.entities],
            "number_uses": {eid: {"kind": use.kind, "table": use.table, "column": use.column}
                            for eid, use in self.number_uses.items()},
            "context": context.model_dump(mode="json") if isinstance(context, Plan) else context,
        }
        prompt = RULES[slot] + "\n" + json.dumps(payload, ensure_ascii=False)
        return WireRequest(prompt, tuple((f"o{i}", option.label) for i, option in enumerate(choices)),
                           not choices, slot, self.pair)

    async def rank(self, slot, choices, *, context=""):
        req = self.request(slot, choices, context)
        probabilities = await _try_transport(self.decision_transport, req)
        if (not isinstance(probabilities, dict) or set(probabilities) != {k for k, _ in req.choices}
                or any(type(p) not in {int, float} or not 0 <= p <= 1 for p in probabilities.values())):
            raise Unavailable("invalid decision distribution")
        ranked = [Pick(option.value, probabilities[key]) for (key, _), option in zip(req.choices, choices)]
        return sorted(ranked, key=lambda pick: pick.p, reverse=True)

    async def select(self, slot, choices=None, *, context=""):
        predicate = slot in {"include", "ask", "revised", "complete"}
        if choices is None:
            choices = () if predicate else options(slot, self.card, tables=self.tables)
        if not predicate and not choices:
            raise Unavailable("no enumerated choices")
        req = self.request(slot, choices, context)
        ids = {k: o for (k, _), o in zip(req.choices, choices)}
        if slot not in self.json_slots:
            try:
                answer = await _try_transport(self.decision_transport, req)
                if predicate:
                    p = answer
                    if type(p) not in {int, float} or not 0 <= p <= 1:
                        raise Unavailable("invalid predicate probability")
                    threshold = {"ask": self.gates.ask, "complete": self.gates.complete}.get(slot, self.gates.minimum)
                    if slot in {"include", "revised"} and max(p, 1-p) < threshold:
                        raise Ambiguous(slot, (True, False))
                    return Pick(p >= (0.5 if slot in {"include", "revised"} else threshold), p)
                probs = answer
                if not isinstance(probs, dict) or set(probs) != set(ids) or any(
                    type(p) not in {int, float} or not 0 <= p <= 1 for p in probs.values()
                ):
                    raise Unavailable("incomplete distribution")
                ranked = sorted(ids, key=probs.__getitem__, reverse=True)
                first = ranked[0]
                second = probs[ranked[1]] if len(ranked) > 1 else 0
                close_name_choices = slot in {"entity", "fuzzy"} and probs[first] - second < self.gates.margin
                if len(ranked) > 1 and (probs[first] == second or close_name_choices or
                        (probs[first] < self.gates.minimum and probs[first]-second < self.gates.margin)):
                    raise Ambiguous(slot, tuple(ids[k].value for k in ranked[:2]))
                return Pick(ids[first].value, probs[first])
            except Ambiguous:
                raise
            except Unavailable:
                pass
        if self.json_transport is None:
            raise Unavailable("JSON provider unavailable")
        value = await _try_transport(self.json_transport, req)
        if predicate and type(value) is bool:
            return Pick(value, None)
        if not predicate and isinstance(value, str) and value in ids:
            return Pick(ids[value].value, None)
        raise Unavailable("invalid JSON decision")
