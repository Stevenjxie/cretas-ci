"""Round 9: a question that needs judgement gets a plain notice plus verifiable data, chosen by the planner."""
from unittest.mock import AsyncMock

import pytest

from tests import test_weimei_retest_r4 as wire
from tests.analysis_cache_fixtures import MemoryCache

ROWS = [{"日期": f"2026-10-0{i}", "班组": "甲班" if i % 2 else "乙班", "产量kg": 5 + i} for i in (1, 2, 3)]
FIELDS = [("日期", False, False, True), ("班组", False, True, False), ("产量kg", True, False, False)]
NOTICE = {
    "zh-CN": "这个问题需要判断，表里的数据不能直接得出结论，下面是可核实的数据",
    "en-US": "This question calls for judgement",
    "it-IT": "Questa domanda richiede una valutazione",
}


async def ask(monkeypatch, question, plan, locale="zh-CN"):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    monkeypatch.setattr("tests.test_weimei_retest_r4.FACTORY", "F006")
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    _, done, prompts, _ = await wire.ask(monkeypatch, question, {71: (ROWS, FIELDS)}, sheet_id="71", post=True,
                                         plans=[plan], answer="MODEL-PROSE", locale=locale)
    assert not prompts and "MODEL-PROSE" not in done["answer"]
    return done


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
async def test_judgement_with_overview_says_so_then_gives_the_verified_overview(monkeypatch, locale):
    done = await ask(monkeypatch, "why is shift A higher / 为什么甲班产量高", {"intent": "overview", "judgement": True}, locale)
    answer = done["answer"]
    assert answer.startswith(NOTICE[locale]) and not done.get("incompleteReason")
    assert done["source"] == "upload_bound_facts"
    assert "21" in answer and "2026-10-01" in answer


async def test_judgement_with_a_calculation_gives_the_notice_and_that_calculation(monkeypatch):
    plan = {"intent": "compute", "publish": "exact", "judgement": True, "group_by": ["班组"],
            "metrics": [{"name": "合计", "func": "sum", "col": "产量kg"}], "sort_by": "合计", "descending": True}
    done = await ask(monkeypatch, "甲班产量为什么比乙班高", plan)
    assert done["answer"].startswith(NOTICE["zh-CN"])
    assert "班组=甲班 = 14.00 kg" in done["answer"] and "班组=乙班 = 7.00 kg" in done["answer"]


async def test_the_planner_decides_not_the_wording_of_the_question(monkeypatch):
    # Same "why" sentence, but the planner did not mark judgement: no notice.
    done = await ask(monkeypatch, "为什么甲班产量高", {"intent": "overview"})
    assert NOTICE["zh-CN"] not in done["answer"]
    # An ordinary description question marked by the planner does get it.
    marked = await ask(monkeypatch, "介绍一下这张表", {"intent": "overview", "judgement": True})
    assert marked["answer"].startswith(NOTICE["zh-CN"])


async def test_intent_none_is_still_refused(monkeypatch):
    done = await ask(monkeypatch, "给几条建议", {"intent": "none", "judgement": True})
    assert done.get("incompleteReason") == "no_usable_plan" and NOTICE["zh-CN"] not in done["answer"]
