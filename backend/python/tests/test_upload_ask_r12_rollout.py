"""R12 nonconfidential rollout boundary and reviewed regressions."""
import json
from dataclasses import replace
from decimal import Decimal

import httpx
import pandas as pd
import pytest

from common.process_secret_harness import PROCESS_SECRET_HARNESS

from smartbi.services.upload_ask import answer_upload
from smartbi.services.upload_ask.candidates import ProposalConfig
from smartbi.services.upload_ask.capability import Factory, Upload
from smartbi.services.upload_ask.entity_scan import scan
from smartbi.services.upload_ask.executor import execute
from smartbi.services.upload_ask.plan import Filter, Group, Measure, Plan, Rejected
from smartbi.services.upload_ask.plan_validate import PlanError
from smartbi.services.upload_ask.render import render


def upload(rows, metadata=()):
    return Upload("sheet", "F", "Report", "1", pd.DataFrame(rows), metadata)


def plan(col="Quantity", agg="sum", **kwargs):
    return Plan(measures=[Measure(id="m1", col=col, agg=agg)], **kwargs)


def proposal(first, second=None):
    return {"first": {"table": "sheet", "plan": first.model_dump(mode="json")},
            "second": {"table": "sheet", "plan": second.model_dump(mode="json")} if second else None}


def setup(first, second=None, *, p=.9, slots=None):
    sent = []

    async def propose(req):
        sent.append("proposal")
        assert req.config == ProposalConfig("configured-plan-model", "low")
        assert req.schema["required"] == ["first", "second"]
        assert "sheet" in req.context["tables"]
        return proposal(first, second)

    async def judge(req):
        sent.append(req.slot)
        if req.batch is not None:
            column = first.filters[0].col if first.filters else None
            return {name: {key: float(label.startswith(f"比较或筛选：Report / {column}［")
                                      if column else label == "不是条件")
                           for key, label in choices} for name, choices in req.batch.items()}
        ids = [key for key, _ in req.choices]
        if req.slot == "plan_pick":
            return {key: p if i == 0 else (1-p if i == 1 else 0) for i, key in enumerate(ids)}
        if slots is not None:
            slots.extend(req.choices)
        return {key: (len(ids)-i) / sum(range(1, len(ids)+1)) for i, key in enumerate(ids)}

    return Factory("F", False, proposal_config=ProposalConfig("configured-plan-model"),
                   proposal_transport=propose, decision_transport=judge), sent


class MissingPolicy:
    @property
    def confidential(self):
        raise RuntimeError("policy read failed")


@pytest.mark.parametrize("policy", [True, None, "false", MissingPolicy()])
async def test_confidential_policy_sends_no_http(policy):
    captured = []

    def record(request):
        captured.append(json.loads(request.content))
        return httpx.Response(200, json=proposal(plan()))

    async with httpx.AsyncClient(transport=httpx.MockTransport(record)) as http:
        async def propose(_):
            return (await http.post("https://offline.invalid/propose", json={"stage": "proposal"})).json()

        async def decide(req):
            await http.post("https://offline.invalid/decide", json={"stage": req.slot})
            return {key: float(i == 0) for i, (key, _) in enumerate(req.choices)}

        factory = Factory("F", policy, proposal_config=ProposalConfig("model"), proposal_transport=propose,
                          decision_transport=decide)
        if isinstance(policy, MissingPolicy):
            factory = policy

        def forbidden_sources():
            raise AssertionError("policy gate must precede source iteration")
            yield

        result = await answer_upload(factory, forbidden_sources(), "internal text", (), "zh-CN")
        assert result.status == "unsupported" and result.reason == "confidential_unsupported"
        assert captured == []
        # A nonconfidential factory can reach both HTTP transports.
        factory = Factory("F", False, proposal_config=ProposalConfig("model"), proposal_transport=propose,
                          decision_transport=decide)
        source = upload([{"Quantity": 8}])
        result = await answer_upload(factory, [source], "Total", (), "en-US")
        assert result.status == "result" and captured[0]["stage"] == "proposal"
        assert captured[-1]["stage"] == "plan_pick"


async def test_policy_gate_prevents_http_with_valid_source():
    captured = []

    async def sender(_):
        captured.append("attempt")
        return proposal(plan())

    factory = Factory("F", True, proposal_config=ProposalConfig("model"), proposal_transport=sender,
                      decision_transport=sender)
    result = await answer_upload(factory, [upload([{"Quantity": 8}])], "Total", (), "en-US")
    assert result.reason == "confidential_unsupported" and not captured


async def test_candidate_route_starts_with_proposer_and_offers_valid_variant():
    source = upload([{"Quantity": 6, "Date": "2026-10-01"}, {"Quantity": 8, "Date": "2026-10-02"}])
    factory, stages = setup(plan(), plan(agg="mean"))
    original = factory.decision_transport

    async def judge(req):
        if req.slot == "plan_pick":
            candidates = [json.loads(label)["plan"] for _, label in req.choices[:-1]]
            assert len(candidates) == 3 and candidates[2]["measures"][0]["per"] == "day"
            assert req.choices[-1][1] == "反问"
        return await original(req)

    result = await answer_upload(replace(factory, decision_transport=judge), [source], "Total", (), "en-US")
    assert stages == ["proposal", "per", "plan_pick"]
    assert result.status == "result" and result.result.rows[0].cells[0].value == 14
    assert (factory.gates.minimum, factory.gates.margin) == (0, .20)


async def test_proposer_response_with_split_segments():
    factory, stages = setup(plan())

    async def propose(req):
        wire = req.responses_payload()
        assert wire["model"] == "configured-plan-model" and wire["reasoning"] == {"effort": "low"}
        assert wire["input"][0]["content"].startswith(PROCESS_SECRET_HARNESS)
        schema = wire["text"]["format"]["schema"]["$defs"]["Plan"]
        assert set(schema["required"]) == set(schema["properties"])
        answer = json.dumps(proposal(plan()))
        segments = [{"type": "output_text", "text": text} for text in ("{\"unrelated\":1}", answer[:30], answer[30:])]
        return {"status": "completed", "output": [{"content": segments}]}

    result = await answer_upload(replace(factory, proposal_transport=propose), [upload([{"Quantity": 8}])],
                                 "Total", (), "en-US")
    assert result.status == "result" and stages[-1] == "plan_pick"


async def test_close_plan_scores_clarify():
    factory, stages = setup(plan(), plan(agg="mean"), p=.55)
    result = await answer_upload(factory, [upload([{"Quantity": 5}])], "Total", (), "en-US")
    assert stages[-1] == "plan_pick"
    assert result.status == "clarify" and result.result is None


async def test_exact_default_gap_passes():
    factory, _ = setup(plan(), plan(agg="mean"), p=.60)
    result = await answer_upload(factory, [upload([{"Quantity": 5}])], "Total", (), "en-US")
    assert result.status == "result"


async def test_transport_error_stays_structured():
    async def bad(_):
        raise RuntimeError("Sensitive developer text")

    factory = Factory("F", False, proposal_config=ProposalConfig("model"), proposal_transport=bad)
    result = await answer_upload(factory, [upload([{"Quantity": 1}])], "Total", (), "it-IT")
    assert result.reason == "decision_unavailable" and "Sensitive developer text" not in repr(result)


@pytest.mark.parametrize("key", ["Order ID", "Batch"])
def test_arithmetic_coincidence_never_removes_detail(key):
    source = upload([{"Product": "Flax", "Quantity": qty, key: code}
                     for code, qty in zip(("T811", "T812", "T813"), (17, 29, 46))])
    result = execute(source.frame, source.schema(), plan(group_by=[Group(col="Product")]))
    assert result.matched_rows == 3 and result.rows[0].cells[0].value == 92
    assert result.suspected_subtotals and result.excluded_subtotals == 0


@pytest.mark.parametrize("registered", [True, False])
async def test_registered_subtotal_excluded_otherwise_clarify(registered):
    meta = ({"original_name": "Row type", "is_group_key": True, "subtotal_labels": ["Subtotal"]},) if registered else ()
    source = upload([{"Product": "Flax", "Row type": role, "Quantity": qty} for role, qty in
                     (("Detail A", 4), ("Detail B", 7), ("Subtotal", 11))], meta)
    factory, _ = setup(plan(group_by=[Group(col="Product")]))
    result = await answer_upload(factory, [source], "Totals", (), "en-US")
    if registered:
        assert result.status == "result" and result.result.excluded_subtotals == 1
        assert result.result.rows[0].cells[0].value == 11
        assert "Excluded 1 registered subtotal" in result.response["answer"]
    else:
        assert result.status == "clarify" and result.reason == "suspected_subtotals"
        assert result.result.matched_rows == 3 and result.result.rows[0].cells[0].value == 22
        assert result.response is None
        assert "Possible subtotals" in render(result.result, "en-US")["answer"]


@pytest.mark.parametrize(("locale", "question", "literal"), [
    ("en-US", "over 1,234.75 kg", "1,234.75 kg"), ("it-IT", "oltre 1.234,75 kg", "1.234,75 kg"),
])
async def test_full_grouped_threshold_selects_one_row(locale, question, literal):
    source = upload([{"Quantity (kg)": 1234.50}, {"Quantity (kg)": 1234.90}])
    e, = scan(question, source.schema(), locale=locale)
    assert (e.quote, e.value, e.unit) == (literal, Decimal("1234.75"), "kg")
    first = plan("Quantity (kg)", filters=[Filter(col="Quantity (kg)", op="gt", ent=[e.id], quote=literal)])
    factory, _ = setup(first)
    result = await answer_upload(factory, [source], question, (), locale)
    assert result.status == "result" and result.result.matched_rows == 1
    assert result.result.rows[0].cells[0].value == Decimal("1234.90")


@pytest.mark.parametrize(("locale", "literal", "quote"), [
    ("en-US", "1,234", "1,234"), ("en-US", "1.234", "1.234"),
    ("it-IT", "1,234", "1,234"), ("it-IT", "1.234", "1.234"),
    ("en-US", "1,234.75", "1,234"), ("it-IT", "1.234,75", "1.234"),
    ("en-US", ".75", "75"), ("en-US", "-+75", "75"),
])
async def test_ambiguous_or_partial_threshold_clarifies(locale, literal, quote):
    source = upload([{"Quantity": 1235}])
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=["E1"], quote=quote)])
    factory, stages = setup(first)
    result = await answer_upload(factory, [source], "Threshold " + literal, (), locale)
    assert result.status == "clarify" and result.reason == "numeric_span"
    assert result.result is None and stages == ["span_uses", "proposal"]


@pytest.mark.parametrize("discarded", [False, True])
def test_unbound_or_discarded_numeric_span_is_rejected(discarded):
    source = upload([{"Quantity": 1235}])
    question = "over 1234.75 and 75"
    entities = scan(question, source.schema())
    rejected = [Rejected(ent=["E2"], quote="75", why="table_reference")] if discarded else []
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=["E1"], quote="1234.75")], rejected=rejected)
    with pytest.raises(PlanError) as error:
        execute(source.frame, source.schema(), first, entities, question=question)
    assert error.value.code == "numeric_span"


def test_selected_number_must_use_full_literal():
    source = upload([{"Quantity": 1235}])
    query = "over 1,234.75"
    entities = scan(query, source.schema())
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=["E1"], quote="1,234")])
    with pytest.raises(PlanError) as error:
        execute(source.frame, source.schema(), first, entities, question=query)
    assert error.value.code == "numeric_span"


@pytest.mark.parametrize(("locale", "prefix"), [("en-US", "For "), ("it-IT", "Per ")])
@pytest.mark.parametrize(("suffix", "kind"), [("2026-01-07", "date"), ("ZX912", "value"), ("rm561", "code")])
def test_overlapping_name_with_date_or_encoding(locale, prefix, suffix, kind):
    source = upload([{"Client": "Maple", "SKU": "ZX912", "Date": "2026-01-07"}])
    entities = scan(prefix + "Maple" + suffix + "?", source.schema(), locale=locale)
    assert any(e.quote == "Maple" and ("Client", "Maple") in e.candidates for e in entities)
    assert any(e.quote == suffix and e.kind == kind for e in entities)
