"""启动自动回填 (ai/intent_embedding_backfill.py) 的闸 + 5 个短描述意图经例句进候选池的闸。"""
import asyncio
import importlib.util
import logging
import re
from pathlib import Path

import pytest

from ai import intent_embedding_backfill as bf
from ai.matcher import candidates as cand_mod
from ai.matcher.candidates import BlendRetriever
from tests.test_intent_migration_embedding_gate import MIGRATION_DIRS, parse_inserts

VEC = [0.1] * 768
OLD = "OLD-VECTOR"


class _Store:
    """极简内存库, 按 SQL 文本里是否带 `embedding IS NULL` 守卫来决定 UPDATE 是否生效。"""

    def __init__(self, configs, examples=(), lock_free=True):
        self.configs = {c["id"]: dict(c) for c in configs}
        self.examples = {e["id"]: dict(e) for e in examples}
        self.lock_free = lock_free
        self.unlocked = 0
        self.updates = []
        self.released = 0


class _Conn:
    def __init__(self, store):
        self.s = store

    async def fetchval(self, sql, *a):
        assert "pg_try_advisory_lock" in sql
        return self.s.lock_free

    async def fetch(self, sql, *a):
        if "FROM ai_intent_examples" in sql:
            return [dict(e) for e in self.s.examples.values() if e.get("embedding") is None]
        if "FROM ai_intent_configs" in sql:
            assert "deleted_at IS NULL" in sql and "is_active = true" in sql and "embedding IS NULL" in sql
            return [dict(c) for c in self.s.configs.values() if c.get("embedding") is None and c.get("is_active", True)]
        raise AssertionError(sql)

    async def execute(self, sql, *a):
        if "pg_advisory_unlock" in sql:
            self.s.unlocked += 1
            return
        vec, rid = a
        table = self.s.configs if "ai_intent_configs" in sql else self.s.examples
        self.s.updates.append(("configs" if table is self.s.configs else "examples", rid))
        row = table[rid]
        if "embedding IS NULL" in sql and row.get("embedding") is not None:
            return  # 守卫: 已有向量不覆盖
        row["embedding"] = vec


class _Pool:
    def __init__(self, store=None, conn=None):
        self.conn = conn if conn is not None else _Conn(store)

    def acquire(self):
        pool = self

        class _Ctx:
            async def __aenter__(self):
                return pool.conn

            async def __aexit__(self, *a):
                if hasattr(pool.conn, "s"):
                    pool.conn.s.released += 1
                return False
        return _Ctx()


def _cfg(i, code, name, desc="", **kw):
    return {"id": i, "intent_code": code, "intent_name": name, "description": desc,
            "example_queries": None, "embedding": None, "is_active": True, **kw}


LONG = "这是一段足够长的描述文字用来保证拼出来的源文本超过三十个字符"


def _run(store, embed):
    return asyncio.run(bf.run_backfill(_Pool(store), embed=embed, vec_to_text=lambda v: f"vec{len(v)}"))


def test_build_text_uses_only_name_description_and_examples():
    row = _cfg(1, "X", "名称", "一段足够长的描述文字用于构造意图向量文本",
               keywords=["不应包含的关键词"], intent_category="不应包含的分类",
               example_queries=["例句一", "例句二"])
    assert bf.build_text(row) == "名称 一段足够长的描述文字用于构造意图向量文本 例句一 例句二"
    assert "keywords" not in bf.SELECT_CONFIG_ROWS_NEED_EMBED
    assert "intent_category" not in bf.SELECT_CONFIG_ROWS_NEED_EMBED
    assert bf.build_text(_cfg(2, "SHORT", "短", "短", keywords=["很长的关键词" * 10])) is None


def test_fills_only_long_rows_and_logs_summary(caplog):
    store = _Store([_cfg(1, "LONG_ONE", "长", LONG), _cfg(2, "SHORT_ONE", "短", "短")])
    calls = []

    async def embed(t):
        calls.append(t)
        return VEC
    with caplog.at_level(logging.INFO, logger=bf.logger.name):
        r = _run(store, embed)
    assert r["configs"] == {"ok": 1, "skip": 1, "fail": 0}
    assert store.configs[1]["embedding"] == "vec768" and store.configs[2]["embedding"] is None
    assert len(calls) == 1, "short row must not call the embedding service"
    summaries = [m for m in caplog.messages if "summary" in m]
    assert len(summaries) == 1 and "ok=1 skip=1 fail=0" in summaries[0]
    assert store.unlocked == 1


@pytest.mark.parametrize("bad", [None, [0.0] * 767, [0.0] * 1024])
def test_bad_embedding_is_skipped_and_never_written(bad):
    store = _Store([_cfg(1, "X", "名", LONG)], [{"id": 9, "intent_code": "X", "example_text": "例", "embedding": None}])

    async def embed(t):
        return bad
    r = _run(store, embed)
    assert r["configs"]["fail"] == 1 and r["examples"]["fail"] == 1 and r["configs"]["ok"] == 0
    assert store.configs[1]["embedding"] is None and store.examples[9]["embedding"] is None


def test_embedding_exception_is_logged_not_raised():
    store = _Store([_cfg(1, "X", "名", LONG)])

    async def embed(t):
        raise RuntimeError("grpc down")
    assert _run(store, embed)["configs"]["fail"] == 1


def test_update_never_overwrites_existing_vector():
    """M1 守的行为: 取数与写入之间别的 worker 已写了向量, 本 worker 的 UPDATE 不能覆盖。"""
    store = _Store([_cfg(1, "RACE", "名", LONG)], [{"id": 5, "intent_code": "RACE", "example_text": "例", "embedding": None}])

    async def embed(t):
        store.configs[1]["embedding"] = OLD   # 并发 worker 抢先写入
        store.examples[5]["embedding"] = OLD
        return VEC
    _run(store, embed)
    assert store.configs[1]["embedding"] == OLD
    assert store.examples[5]["embedding"] == OLD


def test_guard_text_is_in_every_startup_update():
    for sql in (bf.UPDATE_CONFIG_IF_NULL, bf.UPDATE_EXAMPLE_IF_NULL):
        assert re.search(r"WHERE\s+id\s*=\s*\$2\s+AND\s+embedding\s+IS\s+NULL", sql)


def test_example_update_preserves_existing_and_concurrent_vectors():
    store = _Store([], [
        {"id": 1, "intent_code": "X", "example_text": "already", "embedding": OLD},
        {"id": 2, "intent_code": "X", "example_text": "race", "embedding": None},
        {"id": 3, "intent_code": "X", "example_text": "new", "embedding": None},
    ])

    async def embed(text):
        if text == "race":
            store.examples[2]["embedding"] = OLD  # another worker wins after SELECT
        return VEC

    _run(store, embed)
    assert store.examples[1]["embedding"] == OLD
    assert store.examples[2]["embedding"] == OLD
    assert store.examples[3]["embedding"] == "vec768"
    assert store.updates == [("examples", 2), ("examples", 3)]


def test_timeout_fails_without_writes_and_releases_resources(monkeypatch):
    monkeypatch.setenv("AI_INTENT_EMBED_BACKFILL_TIMEOUT_S", "0.01")
    store = _Store([_cfg(1, "X", "name", LONG)],
                   [{"id": 2, "intent_code": "X", "example_text": "example", "embedding": None}])

    async def embed(text):
        await asyncio.Event().wait()

    result = _run(store, embed)
    assert result["configs"]["fail"] == 1 and result["examples"]["fail"] == 1
    assert store.updates == []
    assert store.configs[1]["embedding"] is None and store.examples[2]["embedding"] is None
    assert store.unlocked == 1 and store.released == 1


def test_examples_are_embedded_so_candidate_sql_can_read_them():
    store = _Store([_cfg(1, "SCALE_X", "秤", "短")], [{"id": 7, "intent_code": "SCALE_X", "example_text": "秤不准", "embedding": None}])

    async def embed(t):
        return VEC
    r = _run(store, embed)
    assert r["examples"]["ok"] == 1 and store.examples[7]["embedding"] == "vec768"
    assert store.configs[1]["embedding"] is None  # 短描述意图本身仍是 NULL, 靠例句进候选


def test_second_worker_without_lock_does_nothing():
    store = _Store([_cfg(1, "X", "名", LONG)], lock_free=False)
    called = []

    async def embed(t):
        called.append(t)
        return VEC
    r = _run(store, embed)
    assert r["locked"] is False and called == [] and store.configs[1]["embedding"] is None


def test_env_switch():
    assert bf.backfill_enabled({}) is True
    assert bf.backfill_enabled({"AI_INTENT_EMBED_BACKFILL_ENABLED": "true"}) is True
    for off in ("false", "0", "OFF", "no"):
        assert bf.backfill_enabled({"AI_INTENT_EMBED_BACKFILL_ENABLED": off}) is False


def test_background_wrapper_swallows_errors():
    class Boom:
        def acquire(self):
            raise RuntimeError("db down")
    assert asyncio.run(bf.backfill_in_background(Boom(), delay_s=0)) is None


def test_main_py_wires_the_hook_behind_the_switch():
    src = (Path(__file__).resolve().parents[1] / "main.py").read_text(encoding="utf-8")
    assert "backfill_in_background(ai_pg_pool)" in src and "backfill_enabled()" in src


def test_offline_script_uses_the_shared_module_not_a_copy():
    src = (Path(__file__).resolve().parents[3] / "scripts" / "phase2b" / "backfill-intent-embeddings.py").read_text(encoding="utf-8")
    assert "from ai.intent_embedding_backfill import" in src
    assert "def build_text" not in src and "MIN_TEXT_LEN = " not in src


def test_offline_refresh_short_text_preserves_existing_vector(monkeypatch):
    path = Path(__file__).resolve().parents[3] / "scripts" / "phase2b" / "backfill-intent-embeddings.py"
    spec = importlib.util.spec_from_file_location("offline_backfill", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    row = _cfg(1, "SHORT", "短", "短")
    row["embedding"] = OLD
    store = _Store([row])

    async def unexpected_embed(text):
        pytest.fail("short text must not call embedding")

    monkeypatch.setattr(module, "get_embedding", unexpected_embed)
    assert asyncio.run(module.backfill_one(_Pool(store), row, 1, 1, refresh=True)) == (True, "skip_short")
    assert store.configs[1]["embedding"] == OLD
    assert store.updates == []


# ------------------------------------------------ 5 个短描述意图: 例句 → 候选池

FIVE = {
    "CAMERA_SUBSCRIBE": "camera_subscribe",
    "CAMERA_UNSUBSCRIBE": "camera_unsubscribe",
    "SCALE_CALIBRATE": "scale_calibrate",
    "SCALE_TROUBLESHOOT": "scale_troubleshoot",
    "TRACE_CODE_FORMAT": "trace_code_format",
}


def _migration_examples():
    p = next(d for d in MIGRATION_DIRS if d.is_dir()) / "V20261204_41__intent_examples_short_description_intents.sql"
    rows, unparsed = parse_inserts(p.read_text(encoding="utf-8"), "ai_intent_examples")
    assert unparsed == 0
    out = {}
    for r in rows:
        out.setdefault(r["intent_code"], []).append(r["example_text"])
    return out


def test_migration_has_at_least_three_examples_for_each_of_the_five():
    ex = _migration_examples()
    for code in FIVE:
        assert len(ex.get(code, [])) >= 3, code
        assert all(1 <= len(t) <= 300 for t in ex[code])
    assert set(ex) == set(FIVE)


class _RConn:
    def __init__(self, desc_rows, ex_rows):
        self.desc_rows, self.ex_rows = desc_rows, ex_rows

    async def fetch(self, sql, *a):
        return self.ex_rows if "ai_intent_examples" in sql else self.desc_rows


def _desc_rows():
    # 描述向量为 NULL (描述太短被回填跳过), 与线上这 5 个意图的状态一致
    return [{"intent_code": c, "intent_name": c.lower(), "intent_category": "X", "tool_name": t, "description": "短",
             "factory_id": None, "business_type": "FACTORY", "similarity": None} for c, t in FIVE.items()]


@pytest.fixture
def _fake_query_embedding(monkeypatch):
    async def fake(q):
        return [0.0] * 768
    monkeypatch.setattr(cand_mod, "get_embedding_cached", fake)
    monkeypatch.setattr(cand_mod, "_missing_table_warned", False)


def test_five_intents_reach_candidates_through_examples(_fake_query_embedding):
    ex = _migration_examples()
    # 例句回填向量之后, EXAMPLE_SQL 按意图返回最大相似度; 这里用迁移里真实出现过的意图代码
    ex_rows = [{"intent_code": c, "similarity": 0.8} for c in ex]
    out = asyncio.run(BlendRetriever(_Pool(conn=_RConn(_desc_rows(), ex_rows)), top_k=20).match("q", "F006", "FACTORY"))
    assert {c.intentCode for c in out} == set(FIVE)


def test_without_examples_the_five_are_unreachable(_fake_query_embedding):
    """阴性对照: 没有带向量的例句 (描述向量也是 NULL), 这 5 个一个都进不了候选 —— 例句才是它们的入口。"""
    out = asyncio.run(BlendRetriever(_Pool(conn=_RConn(_desc_rows(), [])), top_k=20).match("q", "F006", "FACTORY"))
    assert out == []
