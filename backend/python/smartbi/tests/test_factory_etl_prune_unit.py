"""prune_soft_deleted_fact_batches 的调用层单测（无需数据库，CI 里会跑）。

SQL 语义本身（活批次不删 / 他厂不动 / agg 只删失去全部事实行的键）由
test_factory_etl_prune_pg.py 在真 PG 上证明；这里守的是「谁调它、带什么参数」：
  - 只对源头 deleted_at IS NOT NULL（软删）或本厂源表已无此 id（硬删）的批次动手，参数里带 factory_id；
  - 源头一条都没报回 =「不知道」，不当硬删、记错误；LSMDEMO 不做硬删清理；
  - 删除只用源头报回的 id，不会把没报回的活批次 id 也塞进去；
  - 没有 fact 行 / 没有已软删批次时不发任何删除；
  - 编排器里清理失败只记错误，不挡后面的 Gold 重算。
"""
from __future__ import annotations

import asyncio
import os
import sys
from typing import Any, List, Tuple

_root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
if _root not in sys.path:
    sys.path.insert(0, _root)

from smartbi.gold import factory_production_etl as etl  # noqa: E402


class _Conn:
    """按 SQL 关键字返回预设结果，并记录每次调用 (sql, args)。"""

    def __init__(self, script):
        self.script = script  # list[(substring, result)]
        self.calls: List[Tuple[str, tuple]] = []

    def _match(self, sql):
        for key, res in self.script:
            if key in sql:
                return res
        return []

    async def fetch(self, sql, *args):
        self.calls.append((sql, args))
        return self._match(sql)

    async def execute(self, sql, *args):
        self.calls.append((sql, args))
        return "DELETE 0"

    def transaction(self):
        conn = self

        class _Tx:
            async def __aenter__(self_inner):
                return conn

            async def __aexit__(self_inner, *a):
                return False

        return _Tx()


class _Pool:
    def __init__(self, conn):
        self.conn = conn

    def acquire(self):
        conn = self.conn

        class _Ctx:
            async def __aenter__(self_inner):
                return conn

            async def __aexit__(self_inner, *a):
                return False

        return _Ctx()


def _run(coro):
    return asyncio.new_event_loop().run_until_complete(coro)


def _fact(*pks):
    return [{"source_pk": p} for p in pks]


def test_no_fact_rows_means_no_source_query_and_no_delete():
    smartbi = _Conn([("SELECT source_pk", [])])
    cretas = _Conn([])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out == {"fact": 0, "agg": 0, "fact_hard_deleted": 0, "fact_trial": 0, "errors": []}
    assert cretas.calls == []
    assert not any("DELETE FROM fact_production_batch" in s for s, _ in smartbi.calls)


def _src(**ids):
    """源头报回的行: _src(**{"1": False}) → id 1 存在且未软删。"""
    return [{"id": k, "soft_deleted": v, "is_trial": False} for k, v in ids.items()]


def test_nothing_deleted_at_source_means_no_delete():
    smartbi = _Conn([("SELECT source_pk", _fact("1", "2"))])
    cretas = _Conn([("FROM production_batches", _src(**{"1": False, "2": False}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out == {"fact": 0, "agg": 0, "fact_hard_deleted": 0, "fact_trial": 0, "errors": []}
    assert not any("DELETE FROM fact_production_batch" in s for s, _ in smartbi.calls)


def test_source_reports_nothing_is_unknown_not_hard_deleted():
    """三态「不知道」：源头一条都没报回 → 不删、记错误（不能把查不到当已删除）。"""
    smartbi = _Conn([("SELECT source_pk", _fact("1", "2"))])
    cretas = _Conn([("FROM production_batches", [])])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out["fact"] == 0 and out["fact_hard_deleted"] == 0
    assert len(out["errors"]) == 1 and "hard-delete check skipped" in out["errors"][0]
    assert not any("DELETE FROM fact_production_batch" in s for s, _ in smartbi.calls)


def test_hard_deleted_ids_join_the_same_delete_as_soft_deleted():
    smartbi = _Conn([
        ("SELECT source_pk", _fact("1", "2", "3", "4")),
        ("DELETE FROM fact_production_batch", [
            {"source_pk": "2", "stat_date": None, "product_type_id": None},
            {"source_pk": "4", "stat_date": None, "product_type_id": None},
        ]),
    ])
    # 1 活 / 2 软删 / 3 活 / 4 源头不存在（硬删）
    cretas = _Conn([("FROM production_batches", _src(**{"1": False, "2": True, "3": False}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    del_sql, del_args = next((s, a) for s, a in smartbi.calls if "DELETE FROM fact_production_batch" in s)
    assert del_args[0] == "F006" and sorted(del_args[1]) == ["2", "4"]
    assert out["fact"] == 2 and out["fact_hard_deleted"] == 1 and out["errors"] == []


def test_lsmdemo_is_excluded_from_hard_delete_only():
    smartbi = _Conn([
        ("SELECT source_pk", _fact("1", "2", "4")),
        ("DELETE FROM fact_production_batch", [{"source_pk": "2", "stat_date": None, "product_type_id": None}]),
    ])
    cretas = _Conn([("FROM production_batches", _src(**{"1": False, "2": True}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "LSMDEMO"))
    _, del_args = next((s, a) for s, a in smartbi.calls if "DELETE FROM fact_production_batch" in s)
    assert del_args[1] == ["2"], "LSMDEMO 只做软删清理，源头不存在的 4 不动"
    assert out["fact_hard_deleted"] == 0


def test_source_query_is_factory_scoped_and_reports_soft_deleted_flag():
    smartbi = _Conn([("SELECT source_pk", _fact("1", "2", "3"))])
    cretas = _Conn([("FROM production_batches", [])])
    _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    sql, args = cretas.calls[0]
    assert "factory_id = $1" in sql and "(deleted_at IS NOT NULL) AS soft_deleted" in sql
    assert args[0] == "F006" and sorted(args[1]) == ["1", "2", "3"]


def test_delete_uses_only_ids_reported_gone_and_the_same_factory():
    smartbi = _Conn([
        ("SELECT source_pk", _fact("1", "2", "3")),
        ("DELETE FROM fact_production_batch", [{"source_pk": "2", "stat_date": None, "product_type_id": None}]),
    ])
    # 只有 2 已软删，1/3 是活的
    cretas = _Conn([("FROM production_batches", _src(**{"1": False, "2": True, "3": False}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out["fact"] == 1
    del_sql, del_args = next((s, a) for s, a in smartbi.calls if "DELETE FROM fact_production_batch" in s)
    assert del_args[0] == "F006" and del_args[1] == ["2"], "活批次 1/3 不能进删除列表"
    assert any("set_config" in sql and args == ("F006",) for sql, args in smartbi.calls), "删之前要设租户"


def test_orchestrator_prune_failure_is_reported_but_gold_still_runs(monkeypatch):
    gold_called: List[Any] = []

    async def _silver(*a, **k):
        return 1

    async def _boom(*a, **k):
        raise RuntimeError("source down")

    async def _report(*a, **k):
        return 0

    async def _gold(*a, **k):
        gold_called.append(1)
        return {"product_daily": 1, "all_daily": 1}

    monkeypatch.setattr(etl, "sync_fact_production_batch", _silver)
    monkeypatch.setattr(etl, "prune_soft_deleted_fact_batches", _boom)
    monkeypatch.setattr(etl, "sync_fact_production_report", _report)
    monkeypatch.setattr(etl, "materialize_factory_gold", _gold)
    stats = _run(etl.run_factory_etl(None, None, "F006"))
    assert any(e.startswith("prune:") for e in stats.errors)
    assert gold_called, "清理失败不应挡住 Gold 重算"


def test_orchestrator_prune_runs_before_gold_and_counts_reported(monkeypatch):
    order: List[str] = []

    async def _silver(*a, **k):
        order.append("silver")
        return 1

    async def _prune(*a, **k):
        order.append("prune")
        return {"fact": 3, "agg": 2}

    async def _report(*a, **k):
        return 0

    async def _gold(*a, **k):
        order.append("gold")
        return {"product_daily": 1, "all_daily": 1}

    monkeypatch.setattr(etl, "sync_fact_production_batch", _silver)
    monkeypatch.setattr(etl, "prune_soft_deleted_fact_batches", _prune)
    monkeypatch.setattr(etl, "sync_fact_production_report", _report)
    monkeypatch.setattr(etl, "materialize_factory_gold", _gold)
    stats = _run(etl.run_factory_etl(None, None, "F006"))
    assert order == ["silver", "prune", "gold"]
    assert (stats.silver_pruned, stats.gold_pruned) == (3, 2)


def test_orchestrator_reports_skipped_hard_delete_check_and_gold_still_runs(monkeypatch):
    gold_called: List[Any] = []

    async def _silver(*a, **k):
        return 1

    async def _prune(*a, **k):
        return {"fact": 0, "agg": 0, "fact_hard_deleted": 0, "errors": ["hard-delete check skipped: x"]}

    async def _report(*a, **k):
        return 0

    async def _gold(*a, **k):
        gold_called.append(1)
        return {"product_daily": 1, "all_daily": 1}

    monkeypatch.setattr(etl, "sync_fact_production_batch", _silver)
    monkeypatch.setattr(etl, "prune_soft_deleted_fact_batches", _prune)
    monkeypatch.setattr(etl, "sync_fact_production_report", _report)
    monkeypatch.setattr(etl, "materialize_factory_gold", _gold)
    stats = _run(etl.run_factory_etl(None, None, "F006"))
    assert stats.errors == ["prune: hard-delete check skipped: x"]
    assert gold_called


def test_orphan_rollup_sweep_is_factory_scoped_and_sets_tenant_first():
    """孤儿日汇总扫描：语句里必须按 factory_id 限定（RLS 之外的第二道保险，真库测试里 RLS 会掩盖这个漏洞），且先设租户。"""
    smartbi = _Conn([])
    n = _run(etl._sweep_orphan_rollups(_Pool(smartbi), "F006"))
    assert n == 0
    assert smartbi.calls[0][1] == ("F006",) and "set_config" in smartbi.calls[0][0]
    sql, args = smartbi.calls[1]
    assert "a.factory_id = $1::varchar" in sql and args == ("F006",)
    assert "product_type_id IS NULL" in sql


# ── 源头改标试产（is_trial IS TRUE）：与软删同样处理（ETL-TRIAL-PRUNE-1125）──────────

def _src_trial(trial=(), **ids):
    """_src 的试产版: trial 里列出的 id 带 is_trial=True。"""
    return [{"id": k, "soft_deleted": v, "is_trial": k in trial} for k, v in ids.items()]


def test_trial_batch_joins_the_same_delete_and_is_counted():
    smartbi = _Conn([
        ("SELECT source_pk", _fact("1", "2", "3")),
        ("DELETE FROM fact_production_batch", [{"source_pk": "2", "stat_date": None, "product_type_id": None}]),
    ])
    cretas = _Conn([("FROM production_batches", _src_trial(trial=("2",), **{"1": False, "2": False, "3": False}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    _, del_args = next((s, a) for s, a in smartbi.calls if "DELETE FROM fact_production_batch" in s)
    assert del_args[0] == "F006" and del_args[1] == ["2"], "只删源头明确标试产的 2，正式批次 1/3 不能进删除列表"
    assert out["fact"] == 1 and out["fact_trial"] == 1 and out["fact_hard_deleted"] == 0 and out["errors"] == []


def test_source_query_reports_is_trial_as_true_only():
    smartbi = _Conn([("SELECT source_pk", _fact("1"))])
    cretas = _Conn([("FROM production_batches", [])])
    _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    sql, _ = cretas.calls[0]
    assert "(is_trial IS TRUE) AS is_trial" in sql, "NULL 必须折成 false（NULL 不当试产）"


def test_null_or_false_is_trial_is_not_deleted():
    smartbi = _Conn([("SELECT source_pk", _fact("1", "2"))])
    cretas = _Conn([("FROM production_batches", _src_trial(**{"1": False, "2": False}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out == {"fact": 0, "agg": 0, "fact_hard_deleted": 0, "fact_trial": 0, "errors": []}
    assert not any("DELETE FROM fact_production_batch" in s for s, _ in smartbi.calls)


def test_soft_deleted_trial_batch_counts_as_soft_not_trial():
    smartbi = _Conn([
        ("SELECT source_pk", _fact("1")),
        ("DELETE FROM fact_production_batch", [{"source_pk": "1", "stat_date": None, "product_type_id": None}]),
    ])
    cretas = _Conn([("FROM production_batches", _src_trial(trial=("1",), **{"1": True}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out["fact"] == 1 and out["fact_trial"] == 0


def test_lsmdemo_trial_batch_is_pruned_like_soft_delete_but_hard_residue_kept():
    smartbi = _Conn([
        ("SELECT source_pk", _fact("1", "2", "4")),
        ("DELETE FROM fact_production_batch", [{"source_pk": "2", "stat_date": None, "product_type_id": None}]),
    ])
    cretas = _Conn([("FROM production_batches", _src_trial(trial=("2",), **{"1": False, "2": False}))])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "LSMDEMO"))
    _, del_args = next((s, a) for s, a in smartbi.calls if "DELETE FROM fact_production_batch" in s)
    assert del_args[1] == ["2"], "LSMDEMO 试产照软删处理；源头不存在的 4 仍不动"
    assert out["fact_trial"] == 1 and out["fact_hard_deleted"] == 0


def test_trial_without_any_source_row_reported_is_still_unknown():
    """一条都没报回来 = 不知道：不删、记错误（试产判定没有源头陈述就不存在）。"""
    smartbi = _Conn([("SELECT source_pk", _fact("1"))])
    cretas = _Conn([("FROM production_batches", [])])
    out = _run(etl.prune_soft_deleted_fact_batches(_Pool(cretas), _Pool(smartbi), "F006"))
    assert out["fact"] == 0 and out["fact_trial"] == 0 and len(out["errors"]) == 1


def test_orchestrator_reports_trial_prune_count(monkeypatch):
    async def _silver(*a, **k):
        return 1

    async def _prune(*a, **k):
        return {"fact": 2, "agg": 1, "fact_hard_deleted": 0, "fact_trial": 2, "errors": []}

    async def _report(*a, **k):
        return 0

    async def _gold(*a, **k):
        return {"product_daily": 1, "all_daily": 1}

    monkeypatch.setattr(etl, "sync_fact_production_batch", _silver)
    monkeypatch.setattr(etl, "prune_soft_deleted_fact_batches", _prune)
    monkeypatch.setattr(etl, "sync_fact_production_report", _report)
    monkeypatch.setattr(etl, "materialize_factory_gold", _gold)
    stats = _run(etl.run_factory_etl(None, None, "F006"))
    assert stats.silver_pruned_trial == 2
