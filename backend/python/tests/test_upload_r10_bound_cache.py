"""Round 10: the bound-result cache itself serves a repeated upload question (not the planner-result cache)."""
import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_upload_daily_ask import assert_complete, post, source_rows  # noqa: F401
from tests.test_weimei_retest_r4 import _clean_agg_cache  # noqa: F401

BOUND_SCHEMA = "upload-bound-result-v6"


async def test_bound_cache_serves_the_repeat_without_calling_the_planner(monkeypatch, source_rows):
    cache = MemoryCache()
    question = "Describe the source records."
    events, first, _, calls = await post(monkeypatch, question, source_rows, locale="en-US", cache=cache,
                                         plans=[{"intent": "overview"}])
    assert_complete(events, first)
    assert not first.get("cacheHit") and len(calls) == 1 and first.get("operation") == "overview"
    # Keep only the stored bound answer. Without it nothing else can answer the repeat: the
    # planner-result record (chat-row-grounded) is gone, so a planner call would show up in `calls`.
    stored = {field: item for field, item in cache.values.items() if item[1].get("schema") == BOUND_SCHEMA}
    assert len(stored) == 1 and len(cache.values) > 1, "bound record must exist next to the planner record"
    cache.values = stored
    events, second, prompts, calls = await post(monkeypatch, question, source_rows, locale="en-US", cache=cache,
                                                plans=[{"intent": "no_metric", "missing": "poison"}])
    assert_complete(events, second)
    assert second.get("cacheHit") is True and len(calls) == 0 and not prompts
    assert second["answer"] == first["answer"] and second.get("operation") == "overview"


async def test_without_the_bound_record_the_repeat_is_planned_again(monkeypatch, source_rows):
    """Negative control: the same cleanup minus the bound record leaves a cold ask (planner called, no hit)."""
    cache = MemoryCache()
    question = "Describe the source records."
    await post(monkeypatch, question, source_rows, locale="en-US", cache=cache, plans=[{"intent": "overview"}])
    cache.values = {}
    _, again, _, calls = await post(monkeypatch, question, source_rows, locale="en-US", cache=cache,
                                    plans=[{"intent": "overview"}])
    assert not again.get("cacheHit") and len(calls) == 1
