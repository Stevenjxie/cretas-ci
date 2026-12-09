"""Observe verified upload answers through the authenticated ASGI send boundary."""

import json
from time import perf_counter, sleep

import pytest

from tests.test_upload_ask_stream_delivery import BODY_EVENTS, match, post


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
@pytest.mark.parametrize("progressive", [True, False], ids=["progressive", "single_snapshot"])
async def test_verified_chart_delivery(monkeypatch, locale, progressive, record_property):
    from smartbi.api import chat
    from smartbi.services import upload_answer_binding

    sent, chart_work, decisions = [], [], []
    original_chart = upload_answer_binding._chart_selection
    rows = [
        {"Product": "A01", "Produced (kg)": 120, "Shipped (kg)": 90},
        {"Product": "C01", "Produced (kg)": 160, "Shipped (kg)": 110},
    ]
    plan = {"intent": "compute", "group_by": ["Product"], "metrics": [
        {"func": "sum", "col": "Produced (kg)"}, {"func": "sum", "col": "Shipped (kg)"},
    ]}

    async def choose(_generator, prompt, _system):
        candidates = json.loads(prompt)["candidates"]
        assert len(candidates) == 2
        assert not any(kind in BODY_EVENTS for _, kind, _ in sent)
        decisions.append(perf_counter())
        return match(candidates)

    def slow_chart(*args):
        started = perf_counter()
        sleep(0.05)
        result = original_chart(*args)
        chart_work.append((started, perf_counter()))
        return result

    monkeypatch.setattr(chat, "_select_upload_facts", choose)
    monkeypatch.setattr(upload_answer_binding, "_chart_selection", slow_chart)
    started = perf_counter()
    events, done, prompts, _ = await post(
        monkeypatch, "Compare produced and shipped kilograms by product.", "Unverified 999999", locale,
        rows=rows, plans=[plan], observe_event=lambda event: sent.append((perf_counter(), *event)),
        extra_headers={"X-SmartBI-Progressive-Charts": "1"} if progressive else {},
    )
    [verified] = decisions
    [first_work, second_work] = chart_work
    first_chunk = next(at for at, kind, _ in sent if kind == "chunk")
    chart_events = [(at, data) for at, kind, data in sent if kind == "charts"]
    record_property("first_chunk_ms", round((first_chunk - started) * 1000, 2))
    record_property("first_chart_ms", round((chart_events[0][0] - started) * 1000, 2))
    record_property("done_ms", round((sent[-1][0] - started) * 1000, 2))
    assert verified <= first_chunk < first_work[0]
    if progressive:
        [(first_chart, partial), (last_chart, complete)] = chart_events
        assert first_work[1] <= first_chart < second_work[0]
        assert partial == complete[:1]
    else:
        [(last_chart, complete)] = chart_events
    assert second_work[0] < second_work[1] <= last_chart <= sent[-1][0]
    assert len(complete) == 2 and complete == done["charts"]
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]
    assert not prompts and not done.get("incompleteReason") and "999999" not in str(events)
    assert [kind for kind, _ in events if kind in BODY_EVENTS] == [
        "chunk", *(["charts"] * (2 if progressive else 1)), "done",
    ]
