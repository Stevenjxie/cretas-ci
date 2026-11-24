"""Single capability boundary for the shared assistant (no HTTP or DB entry)."""
from dataclasses import dataclass, field, replace

from .candidates import ProposalConfig, ProposalTransport, pick_plan
from .decide import (
    Ambiguous, Decisions, DecisionTransport, Gates, JsonTransport, KINDS, TableOption,
    _configured_decision,
)
from .entity_scan import scan
from .executor import Result, execute
from .plan import Plan
from .plan_validate import PlanError
from .render import render
from .resources import WORDS, outcome_message
from .schema_card import SchemaCache, build_card
from .span_roles import decide_number_uses


@dataclass(frozen=True)
class Factory:
    id: str
    confidential: bool | None = None
    gates: Gates = Gates(0, .20, .8, .8)
    json_slots: frozenset[str] = frozenset()
    json_transport: JsonTransport | None = field(default=None, repr=False)
    decision_transport: DecisionTransport = field(default=_configured_decision, repr=False)
    proposal_config: ProposalConfig | None = None
    proposal_transport: ProposalTransport | None = field(default=None, repr=False)
    decision_pair: tuple[str, str] | None = None


@dataclass(frozen=True)
class Upload:
    id: str
    factory_id: str
    name: str
    version: str
    frame: object = field(repr=False)
    field_meta: tuple = field(default=(), repr=False)
    cache: SchemaCache | None = field(default=None, repr=False)
    grain: str = "row"

    def schema(self):
        if self.cache is not None:
            return self.cache.get(self.factory_id, self.id, self.version, self.frame, self.field_meta, grain=self.grain)
        return build_card(self.frame, self.field_meta, version=self.version, grain=self.grain)


@dataclass(frozen=True)
class Outcome:
    status: str
    reason: str = ""
    choices: tuple = ()
    upload_id: str | None = None
    result: Result | None = None
    response: dict | None = None
    message: str = ""


async def answer_upload(factory, sources, question, history, locale, *, selected_table=None, question_type=None):
    """Use preselected slots when supplied. The caller owns global intent routing."""
    def stop(status, code):
        return Outcome(status, code, message=outcome_message(locale, status, code))

    try:
        policy = factory.confidential
    except Exception:
        policy = None
    if policy is not False:
        return stop("unsupported", "confidential_unsupported")

    sources = tuple(sources)
    uploads = {s.id: s for s in sources}
    if (not uploads or len(uploads) != len(sources) or not factory.id or
            any(s.factory_id != factory.id for s in sources)):
        return stop("refuse", "invalid_uploads")
    if (locale not in WORDS or (question_type is not None and question_type not in KINDS)
            or any(not s.id or s.id in {"none", "ask"} for s in sources)):
        return stop("refuse", "invalid_request")
    if selected_table is not None and selected_table not in uploads:
        return stop("refuse", "invalid_uploads")
    try:
        try:
            tables = tuple(TableOption(s.id, s.name, s.schema()) for s in sources
                           if selected_table is None or s.id == selected_table)
        except ValueError:
            return stop("refuse", "invalid_schema")
        prior = (history,) if isinstance(history, Plan) else tuple(history or ())
        cards = {
            t.id: (Decisions(t.card, question, scan(question, t.card, locale=locale), factory.gates,
                             tables, factory.json_slots, factory.json_transport, prior,
                             factory.decision_transport, locale, factory.decision_pair), t.name)
            for t in tables
        }
        initial, _ = next(iter(cards.values()))
        number_uses = await decide_number_uses(initial, cards)
        cards = {tid: (replace(d, number_uses=number_uses[tid]), name) for tid, (d, name) in cards.items()}
        initial, _ = next(iter(cards.values()))
        upload_id, plan = await pick_plan(initial, cards, factory.proposal_transport, factory.proposal_config, question_type)
        d, _ = cards[upload_id]
        result = execute(uploads[upload_id].frame, d.card, plan, d.entities, question=question, locale=locale,
                         number_uses=d.number_uses)
        if result.suspected_subtotals:
            return replace(stop("clarify", "suspected_subtotals"), upload_id=upload_id, result=result)
        return Outcome("result", upload_id=upload_id, result=result, response=render(result, locale))
    except Ambiguous as exc:
        return stop("clarify", exc.slot)
    except PlanError as exc:
        return stop("clarify" if exc.code in {"numeric_span", "date_span"} else "refuse", exc.code)
