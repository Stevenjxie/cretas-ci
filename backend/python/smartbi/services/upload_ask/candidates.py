"""S0B d route: propose two plans, test a one-slot alternative, then decide."""
import json
from dataclasses import dataclass
from decimal import Decimal
from typing import Awaitable, Callable

from common.process_secret_harness import with_process_secret_harness

from .assemble import assemble
from .decide import Ambiguous, Option, Unavailable, _try_transport, options
from .plan import Group, Plan
from .plan_validate import PlanError, validate


@dataclass(frozen=True)
class ProposalConfig:
    model: str
    effort: str = "low"


@dataclass(frozen=True)
class ProposalRequest:
    config: ProposalConfig
    instructions: str
    context: dict
    schema: dict

    def responses_payload(self):
        """Request shape used by S0B's configured proposal adapter."""
        return {
            "model": self.config.model,
            "reasoning": {"effort": self.config.effort},
            "store": False,
            "input": [{"role": "system", "content": with_process_secret_harness(self.instructions)},
                      {"role": "user", "content": json.dumps(self.context, ensure_ascii=False)}],
            "text": {"format": {"type": "json_schema", "name": "upload_plans",
                                "strict": True, "schema": self.schema}},
        }


ProposalTransport = Callable[[ProposalRequest], Awaitable[str | dict]]

INSTRUCTIONS = (
    "Return JSON with first and second: the strongest plan and a distinct plausible alternative. "
    "Use only one of the provided tables, their columns, and that table's entity IDs. For a numeric "
    "condition use a complete number entity and its entire literal quote. Never generate business values. "
    "Copy the selected candidate value only from the entity's column/value candidates. Return null for "
    "an unsupported or underspecified plan. Fill unused arrays with [] and nullable fields with null. "
    "Use v=1, per=row unless required otherwise, and an empty quote for an unused quote. "
    "Follow number_uses for every listed numeric entity: use it only in the selected slot and column. "
    "Do not bind ignore/reference entities to a calculation. Respect any supplied kind."
)


def _proposal_schema(table_ids):
    entry = {
        "anyOf": [{"type": "null"}, {"type": "object", "properties": {
            "table": {"type": "string", "enum": list(table_ids)}, "plan": {"$ref": "#/$defs/Plan"},
        }, "required": ["table", "plan"], "additionalProperties": False}],
    }
    def strict(value):
        if isinstance(value, list):
            return [strict(item) for item in value]
        if isinstance(value, dict):
            result = {k: strict(v) for k, v in value.items() if k != "default"}
            if "properties" in result:
                result["required"] = list(result["properties"])
                result["additionalProperties"] = False
            return result
        return value

    plan_schema = strict(Plan.model_json_schema())
    definitions = plan_schema.pop("$defs", {})
    return {"type": "object", "properties": {"first": entry, "second": entry}, "required": ["first", "second"],
            "additionalProperties": False, "$defs": {**definitions, "Plan": plan_schema}}


def _object(value):
    if isinstance(value, dict) and "output" in value:
        if value.get("status") != "completed" or not isinstance(value["output"], list):
            return None
        decoder = json.JSONDecoder()
        pending = ""
        for item in value["output"]:
            if not isinstance(item, dict) or not isinstance(item.get("content"), list):
                continue
            for segment in item["content"]:
                if (not isinstance(segment, dict) or segment.get("type") != "output_text"
                        or not isinstance(segment.get("text"), str)):
                    continue
                pending += segment["text"]
                while pending.strip():
                    text = pending.lstrip().removeprefix("```json").lstrip()
                    try:
                        candidate, end = decoder.raw_decode(text)
                    except ValueError:
                        break
                    if isinstance(candidate, dict) and candidate.keys() == {"first", "second"}:
                        return candidate
                    pending = text[end:].lstrip().removeprefix("```")
        return None
    if isinstance(value, str):
        text = value.strip().removeprefix("```json").removesuffix("```").strip()
        try:
            value = json.loads(text)
        except ValueError:
            return None
    return value if isinstance(value, dict) and value.keys() == {"first", "second"} else None


def _alternative(plan, slot, selected, card):
    if slot == "group":
        if any(g.ent for g in plan.group_by):
            return plan
        group = () if selected == ("none",) else (Group(**{selected[0]: selected[1]}),)
        return plan.model_copy(update={"group_by": group})
    if slot == "share":
        if plan.share is None or selected == ("none",):
            return plan
        return plan.model_copy(update={"share": plan.share.model_copy(update={"denominator": selected[0]})})
    measure = plan.measures[0]
    if slot == "measure" and (selected[0] != "col" or measure.ent):
        return plan
    update = {{"measure": "col"}.get(slot, slot): selected[-1]}
    column = card.fields.get(update.get("col", measure.col))
    if column is None:
        return plan
    is_ratio = update.get("agg", measure.agg) == "ratio"
    update.update(num=column.num if is_ratio else (), den=column.den if is_ratio else ())
    return plan.model_copy(update={"measures": (measure.model_copy(update=update), *plan.measures[1:])})


async def pick_plan(decisions, cards, producer, config, kind):
    if producer is None or config is None or not config.model:
        raise Unavailable("proposal model is not configured")
    tables = {tid: {**json.loads(d.request("plan_pick", (), "").prompt.split("\n", 1)[1]), "table": title}
              for tid, (d, title) in cards.items()}
    request = ProposalRequest(config, INSTRUCTIONS, {"tables": tables, "required_kind": kind}, _proposal_schema(cards))
    proposals = _object(await _try_transport(producer, request))
    if proposals is None:
        raise Unavailable("invalid proposal response")
    candidates = []
    first = None
    invalid_codes = set()

    def append(tid, plan):
        d, _ = cards[tid]
        if kind is not None and plan.kind != kind:
            return False
        try:
            if any(use.table not in {None, tid} for use in d.number_uses.values()):
                raise PlanError("numeric decision requires another table", code="numeric_span")
            validate(plan, d.card, d.entities, question=d.question, locale=d.locale, number_uses=d.number_uses)
        except PlanError as exc:
            invalid_codes.add(exc.code)
            return False
        if (tid, plan) in candidates:
            return False
        candidates.append((tid, plan))
        return True

    for key, item in proposals.items():
        if not isinstance(item, dict) or item.keys() != {"table", "plan"} or not isinstance(item["table"], str):
            continue
        tid = item["table"]
        if tid not in cards:
            continue
        plan = assemble(item["plan"])
        if plan is None:
            continue
        if key == "first":
            first = (tid, plan)
        append(tid, plan)

    grounded_errors = {"numeric_span", "date_span"}
    ask_alternative = None
    if first and (candidates or not grounded_errors & invalid_codes):
        tid, plan = first
        d, _ = cards[tid]
        for slot in ("per", "group", "measure", "ask", "share", "agg"):
            if slot == "ask":
                # The final plan ranking already decides whether to clarify.
                ask_alternative = "反问（候选计划仅将 ask 改为需要反问）\n" + json.dumps(
                    {"table": tid, "plan": plan.model_dump(mode="json"), "ask": True}, ensure_ascii=False)
                continue
            if slot == "share" and plan.share is None:
                continue
            offered = options(slot, d.card, detail=plan.kind == "detail")
            if len(offered) < 2:
                continue
            ranked = await d.rank(slot, offered, context=plan)
            if append(tid, _alternative(plan, slot, ranked[1].value, d.card)):
                break

    if not candidates:
        if "numeric_span" in invalid_codes:
            raise Ambiguous("numeric_span", ())
        if "date_span" in invalid_codes:
            raise Ambiguous("date_span", ())
        # Preserve the safe structural reason when every grounded proposal failed alike.
        if len(invalid_codes) == 1 and next(iter(invalid_codes)) in {"mixed_units", "unknown_column", "value_absent"}:
            raise PlanError("no valid proposal", code=next(iter(invalid_codes)))
        raise Ambiguous("plan_pick", ())
    offered = tuple(Option((str(i),), json.dumps({"table": tid, "plan": plan.model_dump(mode="json")},
                                                 ensure_ascii=False))
                    for i, (tid, plan) in enumerate(candidates)) + (Option(("ask",), ask_alternative or "反问"),)
    first, second, *_ = await decisions.rank("plan_pick", offered, context={"tables": tables})
    gap = Decimal(str(first.p)) - Decimal(str(second.p))
    if (first.value == ("ask",) or first.p == second.p or first.p < decisions.gates.minimum
            or gap < Decimal(str(decisions.gates.margin))):
        raise Ambiguous("plan_pick", ())
    return candidates[int(first.value[0])]
