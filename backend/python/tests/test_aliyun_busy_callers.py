"""Offline 27B exhaustion must survive callers' ordinary failure handling."""
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest

from common import llm_router as r

BUSY = "AI 正忙，请稍后再试"
pytestmark = pytest.mark.asyncio


@pytest.fixture
def exhausted(monkeypatch):
    # Load the app before patching. Modules such as label_qc.services.analyzer
    # bind call_chain at import time and would retain the fake after teardown.
    import main  # noqa: F401

    calls = []

    async def fail(slot, *args, **kwargs):
        calls.append(slot)
        raise r.LocalModelBusy(slot.value, ["timeout"])

    async def fail_stream(*args, **kwargs):
        await fail(*args, **kwargs)
        yield  # async generator protocol

    monkeypatch.setattr(r, "call_chain", fail)
    monkeypatch.setattr(r, "call_chain_stream", fail_stream)
    return calls


@pytest.mark.parametrize("path,body", [
    ("/api/food-kb/manual-chat", {"question": "test"}),
    ("/api/food-kb/manual-chat/stream", {"question": "test"}),
    ("/api/food-kb/manual-chat/related", {"question": "test", "answer": "test"}),
    ("/api/ai/rule/parse", {"rule_text": "test"}),
    ("/api/ai/state-machine/parse", {"description": "test"}),
    ("/api/ai/intent/classify", {"text": "test"}),
    ("/api/ai/intent/parse-data-operation", {"text": "test"}),
    ("/api/ai/form/generate-schema", {"description": "test"}),
    ("/api/ai/factory/batch-initialize", {"factory_description": "test"}),
    ("/api/llm/kb-answer", {"question": "test"}),
])
async def test_busy_entry(monkeypatch, exhausted, path, body):
    import main
    from food_kb.api import manual_chat as manual
    from llm.kb_answer import service

    monkeypatch.setenv("INTERNAL_API_SECRET", "offline-test")
    monkeypatch.setattr(manual, "_prepare_question_and_cache", AsyncMock(return_value=("key", True, None)))
    monkeypatch.setattr(manual, "get_knowledge_retriever", lambda: SimpleNamespace(is_ready=lambda: True))
    prep = SimpleNamespace(guard_answer=None, messages=[], max_tokens=128, sources=[], context_parts=["snippet"])
    monkeypatch.setattr(manual, "_prepare_generation", AsyncMock(return_value=prep))
    monkeypatch.setattr(manual, "_cache_put", lambda *args: pytest.fail("cached busy result"))

    async def answer(question, retrieve, chat):
        return await r.call_chain(r.SLOT.CHAT, {})

    monkeypatch.setattr(service, "answer_question", answer)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=main.app), base_url="http://test",
                                 headers={"X-Internal-Secret": "offline-test", "X-Factory-Id": "F006"}) as api:
        response = await api.post(path, json=body)
    assert exhausted == [r.SLOT.CHAT], response.text
    if path.endswith("/stream"):
        assert f'event: error\ndata: "{BUSY}"' in response.text
        assert "event: done" not in response.text and "event: chunk" not in response.text
    else:
        assert response.status_code == 503, response.text
        assert response.json()["success"] is False
        assert response.json()["message"] == BUSY


async def test_manual_rewrite(exhausted):
    from food_kb.api.manual_chat import _rewrite_followup
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await _rewrite_followup("test", [])
    assert exhausted == [r.SLOT.CHAT]


@pytest.mark.parametrize("method,args", [
    ("start_module_chat", ("session", "test", {}, [], {})),
    ("chat", ("session", "test", "test", [], {}, [], {})),
    ("assess_all_fields", ({}, [], {})),
])
async def test_consultant_no_preset_response(exhausted, method, args):
    from client_requirement.ai_consultant import AIConsultant
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await getattr(AIConsultant(), method)(*args)
    assert exhausted == [r.SLOT.CHAT]


async def test_cleaner(monkeypatch, exhausted):
    from smartbi.services import data_cleaner as module
    cleaner = module.DataCleaner()
    cleaner.settings = SimpleNamespace(llm_api_key="offline")
    monkeypatch.setattr(module._issue_cache, "get", lambda *args: None)
    monkeypatch.setattr(cleaner, "_extract_cache_params", lambda *args: ([], [], 1))
    monkeypatch.setattr(cleaner.raw_exporter, "to_markdown", lambda *args, **kwargs: "test")
    monkeypatch.setattr(cleaner, "_build_issue_detection_prompt", lambda *args: "test")
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await cleaner._llm_identify_issues(SimpleNamespace(rows=[]), {})
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await cleaner._generate_and_register_rule("test", "test", "test", [])
    assert exhausted == [r.SLOT.INSIGHTS] * 2


async def test_scenario_no_cached_substitute(exhausted):
    from smartbi.services.scenario_detector import LLMScenarioDetector
    detector = LLMScenarioDetector()
    detector._settings = SimpleNamespace(llm_api_key="offline")
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await detector.detect(["test"], [{"test": 1}])
    assert exhausted == [r.SLOT.INSIGHTS]
    assert detector._cache.get(["test"], [{"test": 1}]) is None


async def test_structure_no_empty_result(monkeypatch, exhausted):
    from common import llm_cache
    from smartbi.services.structure_detector import StructureDetector
    monkeypatch.setattr(llm_cache, "cache_get", lambda *args: None)
    for model in ("fast", "default"):
        with pytest.raises(r.LocalModelBusy, match=BUSY):
            await StructureDetector()._call_llm("test", model)
    assert exhausted == [r.SLOT.INSIGHTS, r.SLOT.CHAT]


async def test_unified_no_empty_insights():
    from smartbi.services.unified_analyzer import UnifiedAnalyzer
    generator = SimpleNamespace(generate_insights=AsyncMock(return_value={"success": False, "reason": "local_busy"}))
    analyzer = SimpleNamespace(insight_generator=generator, _prepare_data_summary=lambda *args: "data",
                               _call_llm=AsyncMock(side_effect=r.LocalModelBusy("insights", ["timeout"])))
    frame = SimpleNamespace(to_dict=lambda *args: [{}])
    scenario = SimpleNamespace(scenario_name="test", confidence=1, dimensions=[], measures=[])
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await UnifiedAnalyzer._generate_insights(analyzer, frame, scenario, "test", None, SimpleNamespace(max_insights=5))
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await UnifiedAnalyzer._enhance_with_llm(analyzer, frame, "test", scenario, [], [], None)
    analyzer._call_llm.assert_awaited_once()


async def test_localized_insights_stream():
    from smartbi.services.insights.generator import InsightGenerator
    result = {"success": False, "reason": "local_busy", "message": BUSY}
    generator = SimpleNamespace(generate_insights=AsyncMock(return_value=result))
    events = [event async for event in InsightGenerator.generate_insights_stream(
        generator, [{}], cache_scope=SimpleNamespace(locale="en-US"))]
    assert [event["event"] for event in events] == ["error"]
    assert BUSY in events[0]["data"]


async def test_financial_chart(exhausted):
    from smartbi.api.financial_dashboard import AnalyzeRequest, _analyze_chart
    with pytest.raises(r.LocalModelBusy, match=BUSY):
        await _analyze_chart(AnalyzeRequest(chart_type="bar", analysis_context="test"), "zh-CN")
    assert exhausted == [r.SLOT.INSIGHTS]
