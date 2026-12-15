"""Generic business entry, real catalogue and rows, only the provider is scripted."""
import json
import logging

import pytest
from httpx import ASGITransport, AsyncClient
from common.middleware.correlation import CorrelationIdMiddleware
from common.ai_output_language import PROFILES
from smartbi.api import financial_dashboard as api
from .test_detail_api import app_for
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from common.smartbi_analysis_cache import AnalysisScope
from common import llm_router
from . import conversation
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401

OCT = {"start": "2026-10-01", "end": "2026-10-31", "label": "ottobre"}
QUESTION = "Quanti prodotti in ottobre?"


scope_planner = conversation.business_scope


@pytest.fixture
def decision(harness, monkeypatch):
    monkeypatch.setattr(conversation, "business_scope", scope_planner)
    harness["rows"] = [("2026-09-02", 200), ("2026-10-02", 20)]
    state = dict(periods=[OCT], periodKind="range", periodText="ottobre", requiredFilter="", subjectKind="none", subjectText="",
                 metrics=[dict(text=QUESTION, unit="", familyId="production.products")])
    calls = []

    async def provider(slot, payload, **kwargs):
        body = json.loads(payload["messages"][1]["content"])
        if isinstance(body, list):
            response = {"rankings": [{"id": i["id"], "reason_code": i["allowed_reason_codes"][0]} for i in body]}
        elif "periodContext" in body:
            calls.append(body)
            if state.get("fail"):
                raise RuntimeError("private")
            llm_router._note_served("stub", "chart")
            response = dict(state, selected_ids=[body["catalog"][0]["id"]])
        else:
            item = next((i for i in body["catalog"] if i["familyId"] == "production.products"),
                        body["catalog"][0])
            response = {"selected_ids": [item["id"]]}
        return {"choices": [{"message": {"content": json.dumps(response)}}]}

    monkeypatch.setattr(llm_router, "call_chain", provider)
    return state, calls


async def test_ottobre(decision):
    result = await ask(QUESTION, year=2026, periodType="all")
    assert result["status"] == "answered"
    assert result["period"]["startMonth"] == result["period"]["endMonth"] == 10
    assert decision[1] and "220" not in result["answer"]


@pytest.mark.parametrize("periods", [None, [], [OCT, OCT], [dict(OCT, end="2026-09-30")],
                                    [dict(OCT, start="1999-10-01")], [dict(OCT, end="2026-10-32")]])
async def test_unknown_period_never_broadens(decision, periods):
    decision[0]["periods"] = periods
    result = await ask(QUESTION)
    assert result["status"] == "clarification" and not result["facts"] and not result["selectedIds"]


async def test_calendar_conflict(decision):
    result = await ask(QUESTION, year=2026, periodType="month_range", startMonth=9, endMonth=9)
    assert result["status"] == "clarification" and not result["facts"]


async def test_group_then_unknown(decision):
    state, calls = decision
    state.update(subjectKind="group", periodText="十月", metrics=[dict(text="十月各产品每月产量", unit="", familyId="production.products")])
    first = await ask("十月各产品每月产量")
    assert calls and first["status"] == "answered" and first["analysisSubject"] is None
    state.update(subjectKind="named", subjectText="火星果", periods=[], periodKind="inherit", periodText="")
    state["metrics"][0]["text"] = "火星果产量"
    for params in [{}, {"contextId": first["contextId"]}]:
        result = await ask("火星果产量", **params)
        assert result["status"] == "clarification" and not result["facts"] and not result["selectedIds"]
    assert len(calls) == 3


@pytest.mark.parametrize("unit", ["公斤", "袋"])
async def test_metric_coverage(decision, unit):
    decision[0].update(periodText="10月", metrics=[dict(text="10月一共生产了多少批，", unit="批", familyId=None),
                                dict(text="总产量多少" + unit, unit=unit, familyId="production.products")])
    result = await ask("10月一共生产了多少批，总产量多少" + unit)
    assert "多少批" in result["answer"] and unit in result["answer"]
    batch, quantity = result["plannerMode"]["metrics"]
    assert batch["status"] == "unsupported" and not batch["factIds"]
    if unit == "公斤":
        assert quantity["status"] == "missing" and not quantity["factIds"]
    else:
        assert quantity["status"] == "supported" and quantity["factIds"]
        assert set(quantity["factIds"]) <= {i["id"] for i in result["facts"]}


async def test_omitted_first_metric_requires_clarification(decision):
    decision[0].update(periodText="10月", metrics=[dict(text="总产量多少公斤", unit="公斤", familyId="production.products")])
    result = await ask("10月一共生产了多少批，总产量多少公斤")
    assert result["status"] == "clarification" and not result["facts"]


async def test_pending_dates_cannot_be_cleared_by_inheritance(decision):
    state, _ = decision
    first = await ask(QUESTION)
    state.update(periodKind="unknown", periods=None)
    bad = await ask(QUESTION, contextId=first["contextId"])
    assert bad["status"] == "clarification" and not bad["facts"]
    state.update(periodKind="inherit", periodText="", periods=[])
    state["metrics"][0]["text"] = "继续"
    follow = await ask("继续", contextId=bad["contextId"])
    assert follow["status"] == "clarification" and not follow["facts"]


async def test_subject_must_be_quoted_and_authorized(decision, harness):
    state, _ = decision
    state.update(subjectKind="named", subjectText="演示产品A")
    result = await ask(QUESTION)
    assert result["status"] == "clarification" and not result["facts"]
    harness["rows"].append(("2026-10-03", 12))
    state["periodText"] = "十月"
    state["metrics"][0]["text"] = "演示产品A十月产量"
    result = await ask("演示产品A十月产量")
    assert result["analysisSubject"] == next(i["id"] for i in result["subjects"] if i["label"].startswith("演示产品A")), result
    assert result["status"] == "answered", (result["answer"], result["catalog"])
    assert "演示产品B" not in result["answer"]


@pytest.mark.parametrize("quote", ["ottobre", "", "invented", None])
async def test_period_envelope(decision, quote):
    state, calls = decision
    first = await ask(QUESTION)
    assert first["facts"]
    question = "e a ottobre?" if quote != "" else "E la produzione?"
    state.update(periodKind="inherit", periodText=quote, periods=[])
    if quote is None:
        del state["periodText"]
    state["metrics"][0]["text"] = question
    result = await ask(question, contextId=first["contextId"])
    assert len(calls) == 2
    if quote == "":
        assert result["status"] == "answered" and result["facts"]
        assert result["period"]["startMonth"] == result["period"]["endMonth"] == 10
    else:
        assert result["status"] == "clarification" and not result["facts"]


async def test_range_quote_must_be_grounded(decision):
    decision[0]["periodText"] = "invented"
    result = await ask(QUESTION)
    assert result["status"] == "clarification" and not result["facts"]


async def test_filter_envelope(decision):
    question = "规格1.5-2.5kg的产品产量"
    state, calls = decision
    state.update(periodKind="inherit", periodText="", periods=[], requiredFilter="1.5-2.5kg")
    state["metrics"][0]["text"] = question
    result = await ask(question)
    assert calls and result["status"] == "unavailable"
    assert "1.5-2.5kg" in result["answer"] and not result["facts"]


@pytest.mark.parametrize("code,change", [
    ("SUBJECT_UNKNOWN", dict(subjectKind="unknown")),
    ("SUBJECT_KIND", dict(subjectKind=["private"])),
    ("GROUP_TEXT", dict(subjectKind="group", subjectText="private")),
    ("NONE_TEXT", dict(subjectText=None)),
    ("NAME_EMPTY", dict(subjectKind="named")),
    ("NAME_UNGROUNDED", dict(subjectKind="named", subjectText="private")),
    ("CATALOG_MISS", dict(subjectKind="named", subjectText="Quanti")),
    ("MULTIPLE", dict(subjectKind="named", subjectText="prodotti")),
    ("SELECTION_CONFLICT", dict(subjectKind="named", subjectText="prodotti")),
    ("SELECTION_MISSING", {}),
    ("PERIOD_TEXT", dict(periodText="private")),
    ("FILTER_TEXT", dict(requiredFilter="private")),
    ("PERIOD_KIND", dict(periodText="")),
    ("PERIOD_INVALID", dict(periods=[dict(OCT, end=None)])),
    ("SCOPE_PERIOD", dict(periods=[])),
    ("EXPLICIT_CONFLICT", {}),
    ("CALENDAR_CONFLICT", dict(periodText="10月", periods=[dict(OCT,start="2026-09-01",end="2026-09-30")])),
    ("NATURAL_PERIOD", dict(periodText="上周和本周")),
    ("METRIC", dict(metrics=[])),
    ("MODEL_ERROR", dict(fail=True)),
    ("NON_AI", dict(mode="rule")),
])
async def test_scope_failure(decision, monkeypatch, caplog, code, change):
    state, calls = decision
    state.update(change)
    params = {}
    question = QUESTION
    if code.startswith("SELECTION"):
        params["analysisSubject"] = "P2" if code == "SELECTION_CONFLICT" else "outside"
    if code == "EXPLICIT_CONFLICT":
        params.update(year=2026, periodType="month_range", startMonth=9, endMonth=9)
    if code in ("NATURAL_PERIOD", "CALENDAR_CONFLICT"):
        question = state["periodText"] + "产量"
    if code == "NON_AI":
        async def offline(*args, **kwargs):
            return state
        monkeypatch.setattr(conversation, "business_scope", offline)
    original = api.factory_recommendations
    reads = []

    async def catalogue(*args, **kwargs):
        reads.append(1)
        result = api._recommendation_body(await original(*args, **kwargs))
        result["data"]["subjects"] = [
            {"id":"P1", "label":"prodotti · A"},
            {"id":"P2", "label":"prodotti · B" if code == "MULTIPLE" else "other"},
            {"id":"P3", "label":"unrelated"},
        ]
        return result

    monkeypatch.setattr(api, "factory_recommendations", catalogue)
    app = app_for()
    app.add_middleware(CorrelationIdMiddleware)
    caplog.set_level(logging.INFO)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question":question, **params},
                                     headers={"X-Correlation-ID":"fa-test-1"})
    data = response.json()["data"]
    assert data["status"] == "clarification" and not data["facts"] and not data["selectedIds"]
    assert data["reasonCode"] == "FA_" + code
    expected = PROFILES["zh-CN"]["analysisSuggestions"]["FA_" + code]
    assert data["limitations"] == [expected] and data["answer"].startswith(expected)
    if code == "MULTIPLE":
        assert "prodotti · A" in data["answer"] and "prodotti · B" in data["answer"]
        assert "unrelated" not in data["answer"]
    if code in ("SUBJECT_UNKNOWN","GROUP_TEXT","MULTIPLE","CATALOG_MISS"):
        assert data["period"]["startDate"] == OCT["start"] and len(reads) == 1
    logs = [r.getMessage() for r in caplog.records if r.getMessage().startswith("factory_scope ")]
    assert len(logs) == 1
    assert not any(value in logs[0] for value in ("private","Quanti","prodotti","ottobre","1309"))
    audit = json.loads(logs[0].split(" ", 1)[1])
    assert audit["traceId"] == "fa-test-1" and audit["factoryId"] == "F006"
    assert audit["reasonCode"] == data["reasonCode"]
    if code == "MULTIPLE":
        assert audit["matchCount"] == 2 and audit["subjectTextLength"] == 8
        assert audit["subjectTextState"] == "nonempty"
        assert audit["periods"] == [{"start":True,"end":True}]
        assert audit["metricCount"] == audit["periodCount"] == 1
        assert audit["model"] == "stub/chart" and audit["scopeCacheHit"] is False
    if code == "NONE_TEXT":
        assert audit["subjectTextState"] == "null"


@pytest.mark.parametrize("locale", ["en-US","it-IT","zh-CN"])
async def test_failure_followup(decision, locale):
    first = await ask(QUESTION, locale=locale)
    decision[0].update(subjectKind="unknown")
    follow = await ask(QUESTION, contextId=first["contextId"], locale=locale)
    assert follow["reasonCode"] == "FA_SUBJECT_UNKNOWN" and not follow["facts"]
    assert follow["answer"].startswith(PROFILES[locale]["analysisSuggestions"]["FA_SUBJECT_UNKNOWN"])
    assert follow["period"]["startMonth"] == 10


async def test_success_scope_cache_log(decision, monkeypatch, analysis_cache, caplog):
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "admin"))
    caplog.set_level(logging.INFO)
    for _ in range(2):
        assert (await ask(QUESTION))["status"] == "answered"
    events = [json.loads(line.split(" ", 1)[1]) for line in caplog.messages if line.startswith("factory_scope ")]
    assert [event["scopeCacheHit"] for event in events] == [False, True]
    assert all(event["reasonCode"] == "FA_OK" and event["model"] == "stub/chart" for event in events)
