"""Verification contracts through authenticated SmartBI product routes."""

import json
import re
from datetime import date
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.agent import synthesis_engine as engine
from smartbi.agent.factbook import FactBook
from smartbi.api import synthesis
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_chart_insight_answer_cache import SECRET, PATH, entry, headers, payload  # noqa: F401
from tests.test_upload_ask_stream_delivery import assert_transport, post


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "确认所问全表有效重量。"),
    ("en-US", "Report the verified weight for this sheet."),
    ("it-IT", "Indica il peso verificato per questo foglio."),
])
async def test_upload_checks_model_selected_fact_ids(monkeypatch, locale, question):
    from smartbi.api import chat

    async def select(_generator, prompt, _system):
        candidate, = json.loads(prompt)["candidates"]
        return json.dumps({"decision": "match", "selections": [{"id": candidate["id"] + "-wrong"}]})

    monkeypatch.setattr(chat, "_select_upload_facts", select)
    events, done, narrative, planning = await post(
        monkeypatch, question, "99999 kg", locale, rows=[{"Weight (kg)": 25}, {"Weight (kg)": 35}],
        plans=[{"intent": "compute", "metrics": [{"func": "sum", "col": "Weight (kg)"}]}],
    )
    assert_transport(events, done)
    assert planning and not narrative
    assert done["incompleteReason"] == "no_usable_plan" and "99999" not in done["answer"]
    if locale != "zh-CN":
        assert not re.search(r"[\u4e00-\u9fff]", done["answer"])


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
async def test_chart_rejects_unsupported_model_numbers(entry, monkeypatch, locale):
    client, model, _, _ = entry
    model.side_effect = None
    model.return_value = {"selections": [{"id": "F1", "connector": "99999"}]}
    request_headers = {**headers(), "Accept-Language": locale}
    response = await client.post(PATH, json=payload(series_labels=["SKU-A", "SKU-B"]), headers=request_headers)
    assert response.status_code == 200
    assert response.json()["code"] == "RESULT_UNAVAILABLE" and response.json()["data"] is None
    assert "99999" not in response.text
    model.assert_awaited_once()
    monkeypatch.setenv("CHART_INSIGHT_DETERMINISTIC_FIRST", "1")
    verified = await client.post(PATH, json=payload(series_labels=["SKU-C", "SKU-D"]), headers=request_headers)
    data = verified.json()["data"]
    assert data["source"] == "rules" and "SKU-C" in data["finding"]
    assert "99999" not in data["finding"]
    if locale != "zh-CN":
        assert not re.search(r"[\u4e00-\u9fff]", data["finding"])
    model.assert_awaited_once()


@pytest.mark.parametrize("locale,narrative,correct", [
    ("zh-CN", "总营业额为 130 元。", "实际 100"),
    ("en-US", "Total revenue was 130 CNY. Review the sales records.", "Total revenue was 100 CNY."),
    ("it-IT", "Il fatturato totale è stato di 130,00 CNY. Controlla i dati.", "Il fatturato totale è stato di 100,00 CNY."),
])
@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("verification", ["ready", "unavailable"])
async def test_synthesis_reconciles_revenue_before_delivery(
    monkeypatch, analysis_cache, locale, narrative, correct, stream, verification,
):
    pool = object()
    monkeypatch.setattr(synthesis, "get_pg_pool", AsyncMock(return_value=pool))
    monkeypatch.setattr(synthesis, "is_factory_synthesis", AsyncMock(return_value=False))
    monkeypatch.setattr(synthesis, "can_view_insight_prices", AsyncMock(return_value=True))
    monkeypatch.setattr(synthesis, "_resolve_window", AsyncMock(return_value=(date(2026, 11, 1), date(2026, 11, 3))))
    monkeypatch.setattr(engine, "_is_retired_restaurant_tenant", lambda _: False)
    factbook = FactBook(finance={"total_revenue": 100})
    if verification == "unavailable":
        def broken_index(_book):
            raise RuntimeError("test: cannot read the verification index")
        monkeypatch.setattr(FactBook, "to_facts_index", broken_index)
    monkeypatch.setattr(engine.ComprehensiveSynthesisEngine, "_build_factbook", AsyncMock(return_value=factbook))
    model = AsyncMock(return_value=(narrative, 10))
    monkeypatch.setattr(engine.ComprehensiveSynthesisEngine, "_call_llm", model)
    monkeypatch.setattr(engine.ComprehensiveSynthesisEngine, "_capture_distillation", AsyncMock())
    budget = SimpleNamespace(tokens_used=10, tokens_cap=100, blocked=False)
    monkeypatch.setattr(engine.AgentBudgetTracker, "check_budget", AsyncMock(return_value=budget))
    monkeypatch.setattr(engine.AgentBudgetTracker, "consume", AsyncMock(return_value=budget))
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(synthesis.router, prefix="/api/smartbi")
    path = "/api/smartbi/synthesis/comprehensive" + ("-stream" if stream else "")
    body = {"question": "分析整体经营数据", "start_date": "2026-11-01", "end_date": "2026-11-03"}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://fixture") as client:
        for cached in (False, True):
            response = await client.post(path, json=body, headers={**headers(stream=stream), "Accept-Language": locale})
            assert response.status_code == 200
            if stream:
                events = {kind: [json.loads(lines[1][6:]) for lines in (
                    frame.splitlines() for frame in response.text.strip().split("\n\n")
                ) if lines[0] == f"event: {kind}"] for kind in ("done", "chunk")}
                [result] = events["done"]
                assert result["answer"] == "".join(events["chunk"])
            else:
                result = response.json()
            if verification == "ready":
                assert correct in result["answer"], result["answer"]
                assert result["fact_check"]["reconciled"] and result["cacheHit"] is cached
            else:
                assert "130" not in result["answer"]
                assert result["fact_check"]["violations"] == ["verification_unavailable"]
                assert not result["cacheHit"]
            if locale != "zh-CN":
                assert "130" not in result["answer"] and not re.search(r"[\u4e00-\u9fff]", result["answer"])
    assert model.await_count == (1 if verification == "ready" else 2)
