import hashlib
from pathlib import Path
from uuid import uuid4

import pytest

from common import smartbi_analysis_cache as shared
from smartbi.services.llm_answer_cache import compute_cache_key
from smartbi.services.query_normalizer import normalize_for_match
from tests.analysis_cache_fixtures import MemoryCache
from tests import test_weimei_retest_r4 as stream


@pytest.mark.parametrize("module", ["row_level_qa.py", "upload_auto_select.py", "upload_ask/executor.py"])
def test_upload_cache_version_tracks_deployed_source(monkeypatch, module):
    root = Path(shared.__file__).resolve().parents[1]
    read_text = Path.read_text
    changed = root / "smartbi/services" / module

    def updated_source(path, *args, **kwargs):
        source = read_text(path, *args, **kwargs)
        return source + "\n# Simulated source change\n" if path == changed else source

    assert shared._upload_calculation_source_version(root) == shared.UPLOAD_CALCULATION_SCHEMA_VERSION
    monkeypatch.setattr(Path, "read_text", updated_source)
    assert shared._upload_calculation_source_version(root) != shared.UPLOAD_CALCULATION_SCHEMA_VERSION


@pytest.mark.asyncio
@pytest.mark.parametrize(("surface", "prompt_version"), [
    ("chat-row-grounded", "row-grounded-v1"),
    ("chat-row-grounded", "row-grounded-daily-v2"),
    ("chat-general-sse", "chat-general-sse-v4"),
    ("chat-upload-bound-result", "upload-bound-result-v7"),
    ("chat-upload-direct", "blocks-1-full-table"),
])
async def test_shared_upload_prompt_never_hits_the_pre_schema_record(surface, prompt_version, monkeypatch):
    store = MemoryCache()
    scope = shared.AnalysisScope("F006", "factory_admin")
    parts = ("same upload rows and prompt", 81)
    model = "insights-routing-v1"
    question = "同一问题"
    old = shared.AnalysisKey(scope, shared.fingerprint((surface, prompt_version, model, question, parts)))
    store.values[old.field] = (uuid4().hex, {"answer": "旧提示命中"})
    monkeypatch.setattr(shared, "get_cache", lambda: store)
    key = shared.result_key(scope, surface, parts, prompt_version=prompt_version, model_version=model, question=question)
    async with shared.analysis_result(key) as fresh:
        assert not fresh.entry.hit
        await fresh.store({"answer": "当前版本"})
    async with shared.analysis_result(key) as current:
        assert current.entry.value["answer"] == "当前版本"
    assert old.field in store.values


@pytest.mark.asyncio
@pytest.mark.parametrize("seed_current", [False, True])
async def test_silent_sse_fallback_reads_only_current_persistent_answer(monkeypatch, seed_current):
    question = "帮我比较此表的观测数量情况"
    query = normalize_for_match(question)
    # FakeConn also supplies upload ID 1 for the route's default cache context.
    old_key = hashlib.sha256(f"{stream.FACTORY}|{query.strip().lower()}|1".encode()).hexdigest()
    current_key = compute_cache_key(stream.FACTORY, query, 1, upload_grounding=False)
    cache = {old_key: "过期答案不应出流"}
    if seed_current:
        cache[current_key] = "当前版本的已核验答复"
    looked_up = []
    conn = stream.FakeConn

    class CacheConn(conn):
        def transaction(self):
            return stream._Acquire(self)

        async def fetchrow(self, sql, *args):
            if "smart_bi_llm_answer_cache" in sql:
                looked_up.append(args[0])
                if args[0] in cache:
                    return {"answer_text": cache[args[0]], "charts_json": [], "warning": None, "hit_count": 0}
                return None
            return await super().fetchrow(sql, *args)

    monkeypatch.setattr(stream, "FakeConn", CacheConn)
    plan = {"intent": "compute", "metrics": [{"func": "sum", "col": "观测数量"}]}
    events, done, prompts, calls = await stream.ask(
        monkeypatch, question, {}, request_options={"data": [{"观测数量": 4}, {"观测数量": 8}]},
        plans=[plan], answer="",
    )
    assert prompts and calls  # No eager cached answer, actual stream exhausted without a chunk.
    assert looked_up == [current_key] and current_key != old_key
    assert "过期答案不应出流" not in str(events)
    assert ("当前版本的已核验答复" in done["answer"]) is seed_current
