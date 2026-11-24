"""R12-D coverage of model-owned span use and exact execution reconciliation."""
import json
from dataclasses import replace
from decimal import Decimal

import httpx
import pytest

from smartbi.services.upload_ask import answer_upload
from smartbi.services.upload_ask.candidates import ProposalConfig
from smartbi.services.upload_ask.capability import Factory
from smartbi.services.upload_ask.entity_scan import scan
from smartbi.services.upload_ask.executor import execute
from smartbi.services.upload_ask.plan import Filter, Group, Measure, Order, Time
from smartbi.services.upload_ask.plan_validate import PlanError, SpanUse, require_consumption
from tests.test_upload_ask_r12_rollout import plan, proposal, setup, upload


def scripted(first, roles=(), *, confidence=.95, missing=False, failure=False):
    factory, trace = setup(first)
    standard = factory.decision_transport
    requests = []

    async def judge(req):
        requests.append(req)
        if req.batch is None:
            return await standard(req)
        trace.append(req.slot)
        if failure:
            raise RuntimeError("offline transport failure")
        assert len(req.batch) == len(roles)
        found = {}
        for (name, options), label in zip(req.batch.items(), roles):
            chosen = next(k for k, description in options if description.startswith(label))
            other = next(k for k, _ in options if k != chosen)
            found[name] = {k: confidence if k == chosen else (1-confidence if k == other else 0)
                           for k, _ in options}
        if missing:
            found.pop(next(reversed(found)))
        return found

    return replace(factory, decision_transport=judge), trace, requests


@pytest.mark.parametrize(("query", "rows", "literal", "want"), [
    ("麻烦把高于一个的记录求和", [0, 1, 2], "一个", 2),
    ("麻烦把高于十分的记录求和", [9, 10, 11], "十分", 11),
    ("高于万分之六", ["0.0005", "0.0007"], "万分之六", Decimal("0.0007")),
], ids=["one-item", "ten-points", "wan-fraction"])
async def test_review_numbers_are_conditions_when_model_selects_filter(query, rows, literal, want):
    source = upload([{"Quantity": Decimal(v)} for v in rows])
    e, = scan(query, source.schema(), locale="zh-CN")
    assert e.quote == literal and e.value is not None
    if literal == "万分之六":
        assert e.value == Decimal("0.0006")
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=[e.id], quote=literal)])
    factory, trace, _ = scripted(first, ["比较或筛选：Report / Quantity"])
    outcome = await answer_upload(factory, [source], query, (), "zh-CN")
    assert trace.count("span_uses") == 1
    assert outcome.status == "result" and outcome.result.matched_rows == 1
    assert outcome.result.rows[0].cells[0].value == want


async def test_one_batch_and_notice_for_each_significant_abandoned_number():
    source = upload([{"Quantity": 7}])
    factory, trace, requests = scripted(plan(), ["不是条件", "不是条件", "表名或列名引用"])
    outcome = await answer_upload(factory, [source], "汇总；备注含7、1.2万件和30", (), "zh-CN")
    assert outcome.status == "result" and outcome.result.rows[0].cells[0].value == 7
    assert outcome.result.abandoned_entities == ("E1", "E2", "E3")
    assert outcome.result.consumed_entities == ()
    assert outcome.response["answer"].splitlines().count("未按「1.2万件」筛选") == 1
    assert "未按「7」" not in outcome.response["answer"] and "未按「30」" not in outcome.response["answer"]
    [batch] = [r for r in requests if r.batch is not None]
    assert len(batch.batch) == 3 and trace.count("span_uses") == 1


@pytest.mark.parametrize("label", ["不是条件", "表名或列名引用"], ids=["ignore", "reference"])
async def test_low_margin_abandonment_never_executes(label):
    source = upload([{"Quantity": 7}])
    factory, trace, _ = scripted(plan(), [label], confidence=.59)
    outcome = await answer_upload(factory, [source], "高于10件", (), "zh-CN")
    assert outcome.status == "clarify" and outcome.reason == "numeric_span"
    assert outcome.result is None and trace == ["span_uses"]


async def test_wrong_high_confidence_abandonment_is_visible():
    source = upload([{"Quantity": n} for n in (9, 10, 11)])
    factory, _, _ = scripted(plan(), ["不是条件"], confidence=.60)
    outcome = await answer_upload(factory, [source], "高于十分的合计", (), "zh-CN")
    assert outcome.status == "result" and outcome.result.rows[0].cells[0].value == 30
    assert "未按「十分」筛选" in outcome.response["answer"].splitlines()


@pytest.mark.parametrize(("missing", "failure", "status", "reason"), [
    (True, False, "clarify", "numeric_span"), (False, True, "refuse", "decision_unavailable"),
])
async def test_incomplete_batch_or_transport_failure_does_not_reach_proposer(missing, failure, status, reason):
    factory, trace, _ = scripted(plan(), ["不是条件", "不是条件"], missing=missing, failure=failure)
    outcome = await answer_upload(factory, [upload([{"Quantity": 7}])], "合计，备注12和24", (), "zh-CN")
    assert outcome.status == status and outcome.reason == reason
    assert outcome.result is None and trace == ["span_uses"]


async def test_plan_contradicts_abandonment():
    query = "高于12件"
    source = upload([{"Quantity": 15}])
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=["E1"], quote="12件")])
    factory, trace, _ = scripted(first, ["不是条件"])
    outcome = await answer_upload(factory, [source], query, (), "zh-CN")
    assert outcome.status == "clarify" and outcome.reason == "numeric_span"
    assert outcome.result is None and trace == ["span_uses", "proposal"]


def test_consumption_plus_abandonment_are_an_exact_partition():
    source = upload([{"Quantity": 15}])
    entities = scan("10和20", source.schema(), locale="zh-CN")
    require_consumption(entities, ["E1"], ("E2",))
    for used, abandoned in ((["E1"], ()), (["E1", "E2"], ("E2",))):
        with pytest.raises(PlanError, match="was not consumed"):
            require_consumption(entities, used, abandoned)


async def test_no_number_emits_no_batch_and_ask_single_slot_variant_can_win():
    source = upload([{"Quantity": 7}])
    first = plan()
    factory, trace = setup(first)
    fallback = factory.decision_transport

    async def judge(req):
        assert req.batch is None
        if req.slot == "plan_pick":
            trace.append(req.slot)
            label, payload = req.choices[-1][1].split("\n", 1)
            assert "仅将 ask 改为" in label
            assert json.loads(payload) == {"table": "sheet", "plan": first.model_dump(mode="json"), "ask": True}
            return {key: .9 if key == req.choices[-1][0] else .1 if key == req.choices[0][0] else 0
                    for key, _ in req.choices}
        return await fallback(req)

    outcome = await answer_upload(replace(factory, decision_transport=judge), [source], "请汇总", (), "zh-CN")
    assert outcome.status == "clarify" and trace == ["proposal", "per", "group", "measure", "agg", "plan_pick"]


@pytest.mark.parametrize(("literal", "unit", "threshold"), [
    ("三斤半", "斤", "3.5"), ("两箱半", "箱", "2.5"), ("一吨半", "吨", "1.5"),
    ("一百二斤半", "斤", None),
], ids=["jin", "box", "ton", "ambiguous"])
async def test_half_after_unit_is_one_threshold(literal, unit, threshold):
    boundary = Decimal(threshold or "3.5")
    rows = [boundary - Decimal(".25"), boundary + Decimal(".5")]
    source = upload([{"Quantity": n} for n in rows], ({"original_name": "Quantity", "unit": unit},))
    query = "高于" + literal
    entity, = scan(query, source.schema(), locale="zh-CN")
    assert (entity.quote, entity.start, entity.end, entity.value, entity.unit) == (
        literal, 2, len(query), Decimal(threshold) if threshold else None, unit)
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=[entity.id], quote=literal)])
    factory, _, _ = scripted(first, ["比较或筛选：Report / Quantity"])
    outcome = await answer_upload(factory, [source], query, (), "zh-CN")
    if threshold is None:
        assert outcome.status == "clarify" and outcome.reason == "numeric_span"
    else:
        assert outcome.status == "result" and outcome.result.matched_rows == 1
        assert outcome.result.rows[0].cells[0].value == rows[-1]


@pytest.mark.parametrize(("literal", "unit", "value"), [
    ("2 盒", "盒", 2), ("４　袋", "袋", 4), ("5\u00a0吨", "吨", 5),
], ids=["space", "ideographic-space", "nbsp"])
async def test_spaced_unit_is_validated_and_disclosed(literal, unit, value):
    source = upload([{"Quantity": n} for n in (1, 8)], ({"original_name": "Quantity", "unit": "公斤"},))
    query = "高于" + literal
    entity, = scan(query, source.schema(), locale="zh-CN")
    assert (entity.quote, entity.start, entity.end, entity.value, entity.unit) == (
        literal, 2, len(query), value, unit)
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=[entity.id], quote=literal)])
    factory, _, _ = scripted(first, ["比较或筛选：Report / Quantity"])
    outcome = await answer_upload(factory, [source], query, (), "zh-CN")
    assert outcome.status != "result" and outcome.response is None

    factory, _, _ = scripted(plan(), ["不是条件"])
    outcome = await answer_upload(factory, [source], "备注" + literal, (), "zh-CN")
    assert outcome.status == "result"
    assert f"未按「{literal}」筛选" in outcome.response["answer"].splitlines()


@pytest.mark.parametrize(("literal", "locale", "matched"), [
    ("2026-00", "zh-CN", None), ("2026-13-01", "zh-CN", None),
    ("2026-08-00", "zh-CN", None), ("2026年八月三十二日", "zh-CN", None),
    ("2026-02-29", "zh-CN", None), ("29/02/2026", "it-IT", None),
    ("00/08/2026", "en-US", None), ("2026-08", "zh-CN", 2),
    ("2024-02-29", "zh-CN", 1),
], ids=["month-zero", "month-thirteen", "day-zero", "day-thirty-two",
        "non-leap", "local-non-leap", "local-zero", "month-only", "leap"])
async def test_invalid_calendar_literal_cannot_expand_to_valid_period(literal, locale, matched):
    source = upload([{"Date": d, "Quantity": n} for d, n in [
        ("2024-02-29", 5), ("2026-08-01", 3), ("2026-08-15", 7),
    ]])
    query = "汇总" + literal
    entity, = scan(query, source.schema(), locale=locale)
    assert entity.kind == "date" and entity.quote == literal
    factory, _ = setup(plan(time=Time(col="Date", ent=[entity.id])))
    outcome = await answer_upload(factory, [source], query, (), locale)
    if matched is None:
        assert entity.value is None
        assert outcome.status == "clarify" and outcome.reason == "date_span" and outcome.response is None
    else:
        assert outcome.status == "result" and outcome.result.matched_rows == matched


@pytest.mark.parametrize(("query", "p", "expected"), [
    ("麻烦汇总", .9, "result"), ("查总量", .61, "result"), ("告诉我合计", .51, "clarify"),
], ids=["clear-winner", "narrow-winner", "low-margin"])
async def test_no_span_uses_only_existing_plan_rankings(query, p, expected):
    source = upload([{"Quantity": 7}])
    factory, trace = setup(plan())
    fallback = factory.decision_transport

    async def judge(req):
        assert req.batch is None and req.slot != "ask"
        if req.slot == "plan_pick":
            trace.append(req.slot)
            return {key: p if i == 0 else 1-p if i == len(req.choices)-1 else 0
                    for i, (key, _) in enumerate(req.choices)}
        return await fallback(req)

    outcome = await answer_upload(replace(factory, decision_transport=judge), [source], query, (), "zh-CN")
    assert outcome.status == expected
    assert trace == ["proposal", "per", "group", "measure", "agg", "plan_pick"]


@pytest.mark.parametrize(("query", "role", "kind"), [
    ("选前2条", "限制排名", "top_n"), ("每七天汇总", "分组期间：Report / Date", "period"),
])
async def test_top_n_and_period_report_real_consumption(query, role, kind):
    rows = [{"Product": n, "Date": d, "Quantity": v} for n, d, v in [
        ("A", "2026-10-05", 3), ("B", "2026-10-07", 7), ("C", "2026-10-12", 13),
    ]]
    source = upload(rows)
    if kind == "top_n":
        first = plan(group_by=[Group(col="Product")], order=Order(by="m1", dir="desc", limit=2, ent=["E1"]))
        expected = [13, 7]
    else:
        first = plan(group_by=[Group(grain="week", ent=["E1"])])
        expected = [10, 13]
    factory, _, _ = scripted(first, [role])
    outcome = await answer_upload(factory, [source], query, (), "zh-CN")
    assert outcome.status == "result" and outcome.result.consumed_entities == ("E1",)
    assert [row.cells[0].value for row in outcome.result.rows] == expected


@pytest.mark.parametrize("valid_col", ["Quantity", "金额"])
async def test_monthly_partial_null_isolated_by_measure(valid_col):
    missing_col = "金额" if valid_col == "Quantity" else "Quantity"
    rows = [
        {"Date": "2026-08-01", valid_col: 12, missing_col: 6},
        {"Date": "2026-08-02", valid_col: 25, missing_col: 9},
        {"Date": "2026-08-03", valid_col: 37, missing_col: None},
        {"Date": "2026-09-01", valid_col: 101, missing_col: 123},
    ]
    source = upload(rows)
    first = plan(group_by=[Group(grain="month")]).model_copy(update={
        "measures": (Measure(id="m1", col=valid_col, agg="sum"),
                     Measure(id="m2", col=missing_col, agg="sum"))})
    factory, _ = setup(first)
    outcome = await answer_upload(factory, [source], "按月同时汇总", (), "zh-CN")
    assert outcome.status == "clarify" and outcome.reason == "suspected_subtotals" and outcome.response is None
    assert outcome.result.suspected_subtotals and outcome.result.matched_rows == 4
    assert [cell.value for cell in outcome.result.rows[0].cells] == [74, 15]


def test_wrong_column_for_span_decision_is_rejected():
    source = upload([{"Quantity": 15, "金额": 20}])
    query = "高于12件"
    entities = scan(query, source.schema(), locale="zh-CN")
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=["E1"], quote="12件")])
    with pytest.raises(PlanError, match="needs clarification"):
        execute(source.frame, source.schema(), first, entities, question=query, locale="zh-CN",
                number_uses={"E1": SpanUse("filter", "sheet", "金额")})


@pytest.mark.parametrize(("proposal_model", "decision_model", "effort"), [
    ("proposer-a", "judge-a", "low"), ("proposer-b", "judge-b", "medium"),
])
async def test_two_configurations_reach_wire_and_native_batch_is_one_post(monkeypatch, proposal_model,
                                                                   decision_model, effort):
    from common import llm_router
    from common.llm_decision_guard import DecisionsGuard

    sent = []
    proposals = []
    expected = ("test-provider", decision_model)

    class LocalClient:
        async def redact_chat_payload(self, body):
            return body, {}

        async def post(self, url, *, json, **_):
            sent.append(json)
            answers = []
            for item in json["questions"]:
                opts = item["choices"]
                winner = next((o for o in opts if o["description"] == "不是条件"), opts[0])
                answers.append({"name": item["name"], "type": "choice",
                                "probabilities": [{"value": o["value"], "probability": float(o == winner)}
                                                  for o in opts]})
            return httpx.Response(200, json={"answers": answers})

    async def prefetch():
        return None

    monkeypatch.setattr(llm_router, "_paid_provider_enabled", lambda account: account == expected[0])
    monkeypatch.setattr(llm_router, "egress_proxy_url", lambda: "http://local.invalid")
    monkeypatch.setattr(llm_router, "_refuse_reason", lambda account, model: None if (account, model) == expected else "unexpected")
    monkeypatch.setattr(llm_router, "_quota_should_skip", lambda _: False)
    monkeypatch.setattr(llm_router, "_quota_record_success", lambda _: None)
    monkeypatch.setattr(llm_router, "_provider_config", lambda _: ("http://local.invalid", "test-token"))
    monkeypatch.setattr(llm_router, "get_decision_http_client", lambda *args: LocalClient())
    monkeypatch.setattr(llm_router, "prefetch_names_for_request", prefetch)
    monkeypatch.setattr(llm_router, "reset_prefetched_names", lambda _: None)
    monkeypatch.setattr(llm_router, "_decisions_guard", DecisionsGuard())
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *args: None)

    async def propose(req):
        proposals.append(req.responses_payload())
        return proposal(plan())

    factory = Factory("F", False, decision_pair=expected,
                      proposal_config=ProposalConfig(proposal_model, effort), proposal_transport=propose)
    outcome = await answer_upload(factory, [upload([{"Quantity": 15}])], "查一查总量备注20件", (), "zh-CN")
    assert outcome.status == "result"
    assert [(p["model"], p["reasoning"]["effort"]) for p in proposals] == [(proposal_model, effort)]
    assert {p["model"] for p in sent} == {decision_model}
    batch = [p for p in sent if p["questions"][0]["name"].startswith("span")]
    assert len(batch) == 1 and len(batch[0]["questions"]) == 2
    assert sent[0] == batch[0]
