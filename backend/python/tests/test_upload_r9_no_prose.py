"""Round 9 (M5): no path hands an uploaded table to model prose, not even after the synthesis engine fails."""
from unittest.mock import AsyncMock

import pytest

from tests import test_weimei_retest_r4 as wire
from tests.analysis_cache_fixtures import MemoryCache

ROWS = [{"日期": f"2026-10-0{i}", "产品": "甲", "产量kg": 5 + i} for i in (1, 2, 3)]      # true total 21
FIELDS = [("日期", False, False, True), ("产品", False, True, False), ("产量kg", True, False, False)]


async def ask(monkeypatch, plan, *, selected, query="综合分析一下这份表", rows=ROWS):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    monkeypatch.setattr("tests.test_weimei_retest_r4.FACTORY", "F006")
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    # The comprehensive-synthesis router matches this question and its engine fails.
    monkeypatch.setattr("smartbi.agent.synthesis_router.match_comprehensive_synthesis", lambda _q: True)
    from smartbi.agent import synthesis_engine

    async def broken(*_args, **_kwargs):
        raise RuntimeError("synthesis engine unavailable")

    monkeypatch.setattr(synthesis_engine.ComprehensiveSynthesisEngine, "synthesize", broken)
    _, done, prompts, _ = await wire.ask(
        monkeypatch, query, {71: (rows, FIELDS)}, sheet_id="71", post=True, plans=[plan],
        answer="总产量为 88888 kg。", request_options={"upload_explicitly_selected": selected},
    )
    return done, prompts


@pytest.mark.parametrize("selected", [False, True])
async def test_failed_synthesis_falls_to_the_server_overview_not_model_prose(monkeypatch, selected):
    done, prompts = await ask(monkeypatch, {"intent": "overview"}, selected=selected)
    assert not prompts, "no model prose call may be made for an uploaded table"
    assert "88888" not in done["answer"] and "产量kg：合计 21" in done["answer"]
    assert done["source"] == "upload_bound_facts"


@pytest.mark.parametrize("selected", [False, True])
async def test_failed_synthesis_without_facts_is_refused_not_answered_from_context(monkeypatch, selected):
    done, prompts = await ask(monkeypatch, {"intent": "none"}, selected=selected)
    assert not prompts and "88888" not in done["answer"]
    assert done.get("incompleteReason") == "no_usable_plan"


async def test_failed_synthesis_on_an_empty_upload_is_refused_not_answered_from_context(monkeypatch):
    done, prompts = await ask(monkeypatch, {"intent": "overview"}, selected=False, rows=[])
    assert not prompts and "88888" not in done["answer"]
    assert done.get("incompleteReason") == "no_source"
