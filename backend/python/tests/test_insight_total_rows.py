"""B842: upload 5414 retained a conflicting grand total in the source sheet."""
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from common import smartbi_analysis_cache as cache
from smartbi.services.insights import generator as gen


def sheet(total):
    rows = [
        {"日期": "2026-11-11", "项目": "甲合计", "量": 10},
        {"日期": "2026-11-11", "项目": "平均", "量": 2},
        {"日期": "2026-11-12", "项目": "乙", "量": 14},
        {"日期": "2026-11-12", "项目": "小结", "量": 4},
    ]
    if total is not None:
        rows.append({"日期": None, "项目": "总计", "量": total})
    return rows


def check_ranking(result):
    project, = [i for i in result["insights"] if i.get("dimension") == "项目"]
    assert project["topValue"] == "乙"
    assert project["value"] == 14
    assert project["ratio"] == pytest.approx(100 * 14 / 30)
    assert "项目=乙表现突出，量达到14.00，占总体的46.7%" in project["text"]


@pytest.mark.asyncio
@pytest.mark.parametrize("total", [None, 31, 30])
async def test_v2_cache_reuse_only_for_unchanged_conclusions(monkeypatch, total):
    rows = sheet(total)
    scope = cache.AnalysisScope("F006", "offline")
    # Freeze the pre-B842 key inputs independently of the generator's version.
    legacy = cache.result_key(
        scope, "business-insight",
        (rows, ["日期", "项目", "量"], None, None, 5, 5414, 0, None, "offline"),
        prompt_version="smartbi-insight-v2-direction", model_version="insights-routing-v1",
    )
    old_result = {"insights": [{"source": "llm", "text": "cached v2"}]}

    async def acquire(key):
        return cache.AnalysisEntry(key, value=old_result if key.field == legacy.field else None)

    storage = AsyncMock()
    storage.acquire.side_effect = acquire
    monkeypatch.setattr(cache, "get_cache", lambda: storage)
    service = gen.InsightGenerator()
    service.settings = SimpleNamespace(llm_api_key="", llm_insight_model="offline")
    result = await service.generate_insights(rows, upload_id=5414, sheet_index=0, cache_scope=scope)
    storage.acquire.assert_awaited_once()
    field = storage.acquire.await_args.args[0].field
    if total is None:
        assert field.encode() == legacy.field.encode()
        assert result["cacheHit"] and result["insights"] == old_result["insights"]
    else:
        assert field != legacy.field
        assert not result["cacheHit"]
        check_ranking(result)


@pytest.mark.asyncio
@pytest.mark.parametrize("total", [None, 31, 30, 1])
async def test_page_conclusion(total):
    service = gen.InsightGenerator()
    service.settings = SimpleNamespace(llm_api_key="", llm_insight_model="offline")
    result = await service.generate_insights(sheet(total))
    assert result["success"]
    check_ranking(result)


@pytest.mark.asyncio
async def test_preview_prompt_and_interrupted_stream(monkeypatch):
    prompts = []

    async def chunks(prompt, *args, **kwargs):
        prompts.append(prompt)
        yield ""

    async def empty(*args, **kwargs):
        return ""

    service = gen.InsightGenerator()
    service.settings = SimpleNamespace(llm_api_key="offline", llm_insight_model="offline")
    monkeypatch.setattr(service, "_result_key", lambda *args: None)
    monkeypatch.setattr(gen.llm, "call_llm_stream", chunks)
    monkeypatch.setattr(gen.sc, "get_food_kb_context_with_timeout", empty)
    events = [e async for e in service.generate_insights_stream(
        sheet(31), cache_scope=SimpleNamespace(locale=gen.DEFAULT_AI_LOCALE))]
    assert events[0]["event"] == "preview"
    assert events[-1]["event"] == "done"
    check_ranking(json.loads(events[0]["data"]))
    check_ranking(json.loads(events[-1]["data"]))
    # Overall totals are valid prompt text. Every fact must match the detail-only input.
    control = [e async for e in service.generate_insights_stream(sheet(None))]
    assert control[-1]["event"] == "done"
    assert len(prompts) == 2
    assert "乙" in prompts[0] and "总计=30.00" in prompts[0]
    assert prompts[0] == prompts[1]
