"""B842: upload 5414 retained a conflicting grand total in the source sheet."""
import json
from types import SimpleNamespace

import pytest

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
