"""Exercise shortcut selection through the authenticated Ask SSE endpoint."""

import pytest
from tests.analysis_cache_fixtures import MemoryCache

from tests.test_general_analysis_answer_grounding import fields
from tests.upload_plan_fixtures import sum_by
from tests.test_weimei_retest_r4 import FACTORY, FakeConn, _clean_agg_cache, ask  # noqa: F401


ROWS = [
    {"产品": "酱牛肉", "规格": "500g", "销售额": 161.90, "销量": 210},
    {"产品": "五香豆干", "规格": "200g", "销售额": 41.0, "销量": 350},
]
QUESTION = "销售额最高的产品是什么？"
SCOPE = {"dimension": "规格", "measure": "销量"}
MATERIALIZED = {
    "code": "top_n_by_dim",
    "data": {"primary_dim": "规格", "measure": "销量"},
    "insight_text": "200g 排在首位，销量 99999。",
    "rule_insight": "200g 排在首位，销量 350。",
    "chart_config": {
        "title": {"text": "排名"},
        "series": [{"type": "bar", "name": "销量", "data": [350, 210]}],
        "xAxis": {"data": ["200g", "500g"]},
    },
}


@pytest.mark.parametrize("code", [None, "top_n_by_dim", "missing"], ids=["typed", "shortcut", "unknown"])
@pytest.mark.parametrize("has_rule", [True, False], ids=["verified", "legacy"])
async def test_only_explicit_shortcut_reads_old_materialization(monkeypatch, code, has_rule):
    from smartbi.api import chat
    from smartbi.services.materialized_analytics import persistence, query_router

    reads = []
    matches = []

    original_fetch = FakeConn.fetch

    async def fetch(conn, sql, *args):
        if "SELECT upload_id, template_code, analysis_result" not in sql:
            return await original_fetch(conn, sql, *args)
        reads.append(args)
        return [{
            "template_code": MATERIALIZED["code"], "domain": "factory", "schema_version": 1, "created_at": None,
            "analysis_result": {
                "data": MATERIALIZED["data"], "rule_insight": MATERIALIZED["rule_insight"] if has_rule else None,
            },
            "chart_configs": [MATERIALIZED["chart_config"]], "kpi_values": {},
            "insights": [MATERIALIZED["insight_text"]],
        }]

    async def readable(rows, _factory):
        return rows

    async def match(*_args):
        matches.append(True)
        return "top_n_by_dim"

    async def log(*_args):
        return 123

    monkeypatch.setattr(FakeConn, "fetch", fetch)
    monkeypatch.setattr(persistence, "readable_template_rows", readable)
    monkeypatch.setattr(query_router, "match_template_hybrid", match)
    monkeypatch.setattr(chat, "_log_template_hit_safe", log)
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    plan = {**sum_by("产品", "销售额", limit=1), "publish": "exact"}
    events, done, prompts, calls = await ask(
        monkeypatch, QUESTION, {71: (ROWS, fields(ROWS))}, sheet_id="71", post=True,
        request_options={"template_code": code} if code else {},
        answer="酱牛肉的销售额最高，为161.90。", plans=[plan],
    )
    assert done["success"] and not matches
    assert "99999" not in done["answer"] and all("99999" not in str(event) for event in events)
    if code == "top_n_by_dim" and has_rule:
        assert reads == [(71, FACTORY)]
        assert not calls and not prompts
        assert done["source"] == "materialized_cache" and done["log_id"] == 123
        assert "规格" in done["answer"] and "销量" in done["answer"] and "350" in done["answer"]
        [chart] = done["charts"]
        assert chart["template_scope"] == SCOPE
        assert chart["title"] == chart["option"]["title"]["text"]
        assert all(field in chart["title"] for field in SCOPE.values())
        assert ("charts", [chart]) in events
    else:
        assert reads == ([(71, FACTORY)] if code else [])
        # planner is the only model call; the answer is rendered from the rows by the server
        assert len(calls) == 1 and not prompts
        assert "酱牛肉" in done["answer"] and "161.90" in done["answer"] and "五香豆干" not in done["answer"]
        assert done.get("source") != "materialized_cache"
