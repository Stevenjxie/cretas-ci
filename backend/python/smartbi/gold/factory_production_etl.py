"""Factory Production Gold ETL — cretas_db (Bronze) → smartbi_db (Silver + Gold).

Phase 1 of Factory BI (2026-06-11).

Pipeline:
    cretas_db.production_batches  →  smartbi_db.fact_production_batch  (Silver)
                                  →  smartbi_db.agg_factory_batch_daily (Gold)

Source filter: status = 'COMPLETED' AND (is_trial IS NOT TRUE) AND deleted_at IS NULL
Grain: batch level (production_batches.id)

Call `run_factory_etl_with_retry(cretas_pool, smartbi_pool, factory_id)` from
the admin HTTP endpoint or a nightly cron.

Design notes (mirrors restaurant_ops_etl.py):
- Upsert keyed on (factory_id, source_pk) where source_pk = production_batches.id.
  Every run is fully idempotent — safe to re-run at any time.
- Cross-pool: reads cretas_db via `cretas_pool`, writes smartbi_db via `smartbi_pool`.
  No dblink, no pg_fdw — Python bridges the two databases.
- RLS: every smartbi_db write sets `app.factory_id` GUC inside the transaction so
  FORCE ROW LEVEL SECURITY policies are satisfied.
- UNNEST bulk upsert: builds parallel arrays in Python, passes them as a single
  INSERT … FROM UNNEST(…) — same pattern as restaurant_ops_etl.
- Cost fields left NULL when the source is NULL (honest zero avoidance).
- Gold materialization runs in the same call after Silver sync completes.
- Retry wrapper: 3 attempts at 1m / 5m / 15m intervals; failures persisted to
  restaurant_etl_failures (re-uses existing table — same tenant isolation semantics).
"""
from __future__ import annotations

import asyncio
import logging
import sys
import time
import traceback
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

import asyncpg

# ── Path bootstrap (required when called as a standalone script) ──────────────
# Without this, `import smartbi.config` fails when the CWD is not the python
# service root.  Mirror pattern from chart_insight ETL bootstrapper.
import os as _os
_here = _os.path.dirname(_os.path.abspath(__file__))
_service_root = _os.path.dirname(_os.path.dirname(_here))  # .../backend/python
if _service_root not in sys.path:
    sys.path.insert(0, _service_root)

logger = logging.getLogger(__name__)

# ── Batch size for paginated reads from cretas_db ────────────────────────────
_BATCH_SIZE = 500

# ── Retry configuration ───────────────────────────────────────────────────────
_RETRY_BACKOFFS_SEC = [60, 300, 900]  # 1m, 5m, 15m
_MAX_ATTEMPTS = 3


@dataclass
class FactoryEtlStats:
    """Per-stage row counts for observability."""
    silver_upserted: int = 0
    silver_report_upserted: int = 0
    external_snapshots_synced: int = 0
    external_sync_error: Optional[str] = None
    # 源头已软删 / 已硬删批次对应的 Silver / Gold 行被清掉的数量（见 prune_soft_deleted_fact_batches）
    silver_pruned: int = 0
    silver_pruned_hard_deleted: int = 0  # silver_pruned 中源头已硬删（本厂源表无此 id）的部分
    gold_pruned: int = 0
    silver_pruned_trial: int = 0  # silver_pruned 中源头已改标试产（is_trial IS TRUE）的部分
    gold_product_rows: int = 0
    gold_daily_rollup_rows: int = 0
    errors: List[str] = field(default_factory=list)


# ── Helpers ───────────────────────────────────────────────────────────────────

async def _set_tenant(conn: asyncpg.Connection, factory_id: str) -> None:
    """Set the RLS tenant context for this connection's transaction."""
    await conn.execute("SELECT set_config('app.factory_id', $1, false)", factory_id)


def _to_float_or_none(v) -> Optional[float]:
    """Convert a Decimal/numeric DB value to float, preserving None (no zero-fill)."""
    if v is None:
        return None
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def batch_yield_rate(good_qty, actual_qty) -> Optional[float]:
    """批次出成率 (%) = 良品 ÷ 实际产出 × 100；任一缺失或实际产出 ≤ 0 → None (不知道 ≠ 0)。

    唯一实现: Silver ETL 与 /factory/* 读端点都调这里, 两处口径不会漂。
    """
    good = _to_float_or_none(good_qty)
    actual = _to_float_or_none(actual_qty)
    if good is None or actual is None or actual <= 0:
        return None
    return round(good / actual * 100, 4)


# ── Stage 1: Silver — sync_fact_production_batch ──────────────────────────────

async def sync_fact_production_batch(
    cretas_pool: asyncpg.Pool,
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> int:
    """Upsert completed production_batches rows into fact_production_batch (Silver).

    Fetches in one query (no pagination needed for Phase 1 — batch counts are in
    the thousands, not millions).  Returns number of rows upserted.

    Source filter:
        status = 'COMPLETED'
        AND (is_trial IS NOT TRUE)
        AND deleted_at IS NULL
    """
    async with cretas_pool.acquire() as src:
        rows = await src.fetch(
            """
            SELECT
                id,
                batch_number,
                product_type_id,
                product_name,
                planned_quantity,
                actual_quantity,
                good_quantity,
                defect_quantity,
                unit,
                status,
                start_time,
                end_time,
                worker_count,
                work_duration_minutes,
                material_cost,
                labor_cost,
                equipment_cost,
                other_cost,
                total_cost,
                unit_cost,
                yield_rate
            FROM production_batches
            WHERE factory_id   = $1::varchar
              AND status       = 'COMPLETED'
              AND (is_trial    IS NOT TRUE)
              AND deleted_at   IS NULL
            ORDER BY id
            """,
            factory_id,
        )

    if not rows:
        logger.info("[factory-etl] no completed batches for factory=%s", factory_id)
        return 0

    # Build parallel arrays for UNNEST bulk upsert
    source_pks = [str(r["id"]) for r in rows]
    batch_numbers = [r["batch_number"] for r in rows]
    product_ids = [r["product_type_id"] for r in rows]
    product_names = [r["product_name"] for r in rows]
    planned_qtys = [_to_float_or_none(r["planned_quantity"]) for r in rows]
    actual_qtys = [_to_float_or_none(r["actual_quantity"]) for r in rows]
    good_qtys = [_to_float_or_none(r["good_quantity"]) for r in rows]
    defect_qtys = [_to_float_or_none(r["defect_quantity"]) for r in rows]
    units = [r["unit"] for r in rows]
    statuses = [r["status"] for r in rows]
    start_times = [r["start_time"] for r in rows]
    end_times = [r["end_time"] for r in rows]
    # stat_date = DATE(end_time) preferred; fall back to DATE(start_time); else NULL
    stat_dates = [
        r["end_time"].date() if r["end_time"] is not None
        else (r["start_time"].date() if r["start_time"] is not None else None)
        for r in rows
    ]
    worker_counts = [r["worker_count"] for r in rows]
    work_minutes = [r["work_duration_minutes"] for r in rows]
    # Cost fields: honest null preservation — do NOT coerce None to 0
    material_costs = [_to_float_or_none(r["material_cost"]) for r in rows]
    labor_costs = [_to_float_or_none(r["labor_cost"]) for r in rows]
    equipment_costs = [_to_float_or_none(r["equipment_cost"]) for r in rows]
    other_costs = [_to_float_or_none(r["other_cost"]) for r in rows]
    total_costs = [_to_float_or_none(r["total_cost"]) for r in rows]
    unit_costs = [_to_float_or_none(r["unit_cost"]) for r in rows]
    # 出成率口径 = 良品 ÷ 实际产出 × 100, 与 Java ProductionBatch.calculateMetrics 及 AI 问答
    # (ReportBatchYieldRankTool) 同一定义。⛔ 不照抄 production_batches.yield_rate 存量列:
    # 它是派生列, 数量被改后会冻结旧值 (2026-11-18 prod 实测 LSMDEMO/F006: 列均值 80.00,
    # 按定义 良品÷实际 = 100.00), 页面 80% 与 AI 100% 两个数就是这么来的。
    yield_rates = [batch_yield_rate(g, a) for g, a in zip(good_qtys, actual_qtys)]

    async with smartbi_pool.acquire() as dst:
        async with dst.transaction():
            await _set_tenant(dst, factory_id)
            result = await dst.fetch(
                """
                INSERT INTO fact_production_batch (
                    factory_id, source_pk,
                    batch_number, product_type_id, product_name,
                    planned_qty, actual_qty, good_qty, defect_qty, unit,
                    status, start_time, end_time, stat_date,
                    worker_count, work_minutes,
                    material_cost, labor_cost, equipment_cost, other_cost,
                    total_cost, unit_cost, yield_rate
                )
                SELECT
                    $1,   -- factory_id
                    spk, bn, pid, pnm,
                    plq, aq, gq, dq, u,
                    st, stm, etm, sd,
                    wc, wm,
                    mc, lc, ec, oc, tc, uc, yr
                FROM UNNEST(
                    $2::text[],       -- source_pk
                    $3::text[],       -- batch_number
                    $4::text[],       -- product_type_id
                    $5::text[],       -- product_name
                    $6::numeric[],    -- planned_qty
                    $7::numeric[],    -- actual_qty
                    $8::numeric[],    -- good_qty
                    $9::numeric[],    -- defect_qty
                    $10::text[],      -- unit
                    $11::text[],      -- status
                    $12::timestamp[], -- start_time
                    $13::timestamp[], -- end_time
                    $14::date[],      -- stat_date
                    $15::int[],       -- worker_count
                    $16::int[],       -- work_minutes
                    $17::numeric[],   -- material_cost
                    $18::numeric[],   -- labor_cost
                    $19::numeric[],   -- equipment_cost
                    $20::numeric[],   -- other_cost
                    $21::numeric[],   -- total_cost
                    $22::numeric[],   -- unit_cost
                    $23::numeric[]    -- yield_rate
                ) AS t(
                    spk, bn, pid, pnm,
                    plq, aq, gq, dq, u,
                    st, stm, etm, sd,
                    wc, wm,
                    mc, lc, ec, oc, tc, uc, yr
                )
                ON CONFLICT (factory_id, source_pk) DO UPDATE SET
                    batch_number     = EXCLUDED.batch_number,
                    product_type_id  = EXCLUDED.product_type_id,
                    product_name     = EXCLUDED.product_name,
                    planned_qty      = EXCLUDED.planned_qty,
                    actual_qty       = EXCLUDED.actual_qty,
                    good_qty         = EXCLUDED.good_qty,
                    defect_qty       = EXCLUDED.defect_qty,
                    unit             = EXCLUDED.unit,
                    status           = EXCLUDED.status,
                    start_time       = EXCLUDED.start_time,
                    end_time         = EXCLUDED.end_time,
                    stat_date        = EXCLUDED.stat_date,
                    worker_count     = EXCLUDED.worker_count,
                    work_minutes     = EXCLUDED.work_minutes,
                    material_cost    = EXCLUDED.material_cost,
                    labor_cost       = EXCLUDED.labor_cost,
                    equipment_cost   = EXCLUDED.equipment_cost,
                    other_cost       = EXCLUDED.other_cost,
                    total_cost       = EXCLUDED.total_cost,
                    unit_cost        = EXCLUDED.unit_cost,
                    yield_rate       = EXCLUDED.yield_rate,
                    updated_at       = NOW()
                RETURNING id
                """,
                factory_id,
                source_pks, batch_numbers, product_ids, product_names,
                planned_qtys, actual_qtys, good_qtys, defect_qtys, units,
                statuses, start_times, end_times, stat_dates,
                worker_counts, work_minutes,
                material_costs, labor_costs, equipment_costs, other_costs,
                total_costs, unit_costs, yield_rates,
            )

    count = len(result)
    logger.info("[factory-etl] Silver: upserted %d rows for factory=%s", count, factory_id)
    return count


# ── Stage 1a: Silver/Gold 清理 — 源头已软删 / 已硬删批次 ──────────────────────

# 不做「源头硬删」清理的工厂：LSMDEMO 是由 F006 整套复制出来的演示厂（2026-11-17），
# 其 fact 残留另议，演示期间不许被 ETL 顺手清掉。软删清理（#1902）对它照旧。
_HARD_DELETE_PRUNE_EXCLUDED_FACTORIES = frozenset({"LSMDEMO"})


async def _prune_facts_and_product_agg(
    cretas_pool: asyncpg.Pool,
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> Dict[str, int]:
    """删掉「源头批次已软删 / 已硬删」对应的 fact_production_batch 行，及因此失去全部事实行的 agg 行。

    背景 (2026-11-18 q49): 上面的 upsert 只增不删。源头 production_batches 被软删
    (deleted_at 非空) 后，fact / agg 里的旧行一直留着：成本页把它们算进去，产品又已软删
    取不到名字，显示成「未命名产品」。2026-11-19 (LSM-F006-HARDDEL-RESIDUE) 补上源头
    **硬删**（物理删除，本厂源表里已没有这个 id）的同类残留：F006 prod 有 30 行。

    每个 fact 行的源头批次判为三态之一（宁可少删，不误删）：
    - 存在：本厂源表里有这个 id 且 deleted_at 为空 → 不动（状态变了但没删的批次也不动）；
      例外：源头明确陈述 is_trial IS TRUE（批次后来被标成试产，抽取口径 is_trial IS NOT TRUE
      已排除它，实时口径 synthesis_production 同样排除）→ 与软删同样处理，stats["fact_trial"] 计数，
      LSMDEMO 同样适用；is_trial 为 NULL / false 不动；改回正式后下一轮 upsert 会把它带回来；
    - 确认已删：本厂源表里有这个 id 且 deleted_at 非空（软删），或本厂源表里没有这个 id（硬删）；
    - 不知道：源头查询失败（异常上抛，由编排器记入 errors，0 删除），或源头对本厂 fact 的
      全部 id 一条都没报回来（库连错 / 源表被清空 / 权限看不到 都长这样）→ 硬删一律跳过并记
      stats["errors"]；「查不到」绝不当「已删除」。
    - 全程带 factory_id：fact 读写按 factory_id + RLS 租户；源头查询按 factory_id，
      别的工厂有同 id 的批次既不能让本厂的硬删残留「复活」，也不会被本厂的清理命中。
    - _HARD_DELETE_PRUNE_EXCLUDED_FACTORIES（LSMDEMO 演示厂）不做硬删清理，软删清理照旧。
    - 产品行 agg 只删「本次被清掉的 fact 行所在的 (日期, 产品)」且已没有任何 fact 行的那些行；
      全产品日汇总行由 _sweep_orphan_rollups 处理。其余 agg 行（含 seed 脚本直接写入的演示数据）
      不碰。仍有活 fact 行的 (日期, 产品) / 日期交给随后的 materialize_factory_gold 重算。
      软删与硬删走同一条删除 + 同一套重算，不另写一份。
    """
    stats: Dict[str, Any] = {"fact": 0, "agg": 0, "fact_hard_deleted": 0, "fact_trial": 0, "errors": []}

    async with smartbi_pool.acquire() as dst:
        async with dst.transaction():
            await _set_tenant(dst, factory_id)
            fact_rows = await dst.fetch(
                "SELECT source_pk FROM fact_production_batch WHERE factory_id = $1::varchar",
                factory_id,
            )
    source_pks = [r["source_pk"] for r in fact_rows]
    if not source_pks:
        return stats

    # 源头查询失败直接上抛（不捕获）：编排器记 errors，本轮 0 删除。
    async with cretas_pool.acquire() as src:
        present_rows = await src.fetch(
            """
            SELECT id::text AS id, (deleted_at IS NOT NULL) AS soft_deleted,
                   (is_trial IS TRUE) AS is_trial
            FROM production_batches
            WHERE factory_id = $1::varchar
              AND id::text = ANY($2::text[])
            """,
            factory_id, source_pks,
        )
    present = {r["id"]: bool(r["soft_deleted"]) for r in present_rows}
    soft_pks = [pk for pk, soft in present.items() if soft]
    # 试产：源头明确陈述 is_trial IS TRUE 且未删。NULL / false 不算（is_trial IS TRUE 已把 NULL 折成 false）。
    # LSMDEMO 也照软删处理（不走硬删排除）。已软删的批次不重复计入试产。
    trial_pks = [str(r["id"]) for r in present_rows if r["is_trial"] and not r["soft_deleted"]]

    hard_pks: List[str] = []
    missing = [pk for pk in source_pks if pk not in present]
    if missing:
        if not present:
            # 不知道：一条都没报回来，不能判定为「已硬删」
            msg = (f"hard-delete check skipped: source returned none of {len(source_pks)} "
                   f"fact batch ids for factory={factory_id} (cannot tell deleted from unreadable)")
            stats["errors"].append(msg)
            logger.warning("[factory-etl] prune: %s", msg)
        elif factory_id in _HARD_DELETE_PRUNE_EXCLUDED_FACTORIES:
            logger.info(
                "[factory-etl] prune: factory=%s excluded from hard-delete prune; %d fact rows kept",
                factory_id, len(missing),
            )
        else:
            hard_pks = missing

    gone_pks = soft_pks + trial_pks + hard_pks
    if not gone_pks:
        return stats

    async with smartbi_pool.acquire() as dst:
        async with dst.transaction():
            await _set_tenant(dst, factory_id)
            deleted = await dst.fetch(
                """
                DELETE FROM fact_production_batch
                WHERE factory_id = $1::varchar
                  AND source_pk = ANY($2::text[])
                RETURNING source_pk, stat_date, product_type_id
                """,
                factory_id, gone_pks,
            )
            stats["fact"] = len(deleted)
            hard_set = set(hard_pks)
            stats["fact_hard_deleted"] = sum(1 for r in deleted if r["source_pk"] in hard_set)
            trial_set = set(trial_pks)
            stats["fact_trial"] = sum(1 for r in deleted if r["source_pk"] in trial_set)

            dated = [(r["stat_date"], r["product_type_id"]) for r in deleted if r["stat_date"] is not None]
            pair_dates = [d for d, p in dated if p is not None]
            pair_products = [p for d, p in dated if p is not None]

            if pair_dates:
                r1 = await dst.execute(
                    """
                    DELETE FROM agg_factory_batch_daily a
                    WHERE a.factory_id = $1::varchar
                      AND a.product_type_id IS NOT NULL
                      AND (a.stat_date, a.product_type_id) IN (
                            SELECT * FROM UNNEST($2::date[], $3::text[]))
                      AND NOT EXISTS (
                            SELECT 1 FROM fact_production_batch f
                            WHERE f.factory_id = a.factory_id
                              AND f.stat_date = a.stat_date
                              AND f.product_type_id = a.product_type_id)
                    """,
                    factory_id, pair_dates, pair_products,
                )
                stats["agg"] += int(r1.split()[-1]) if r1 else 0

    logger.info(
        "[factory-etl] prune: removed fact=%d (hard-deleted at source=%d) agg=%d for factory=%s",
        stats["fact"], stats["fact_hard_deleted"], stats["agg"], factory_id,
    )
    return stats


async def _sweep_orphan_rollups(smartbi_pool: asyncpg.Pool, factory_id: str) -> int:
    """删掉「全产品日汇总」孤儿行：这一天没有任何 fact 行，且这一天也没有任何分产品 agg 行。

    为什么要单独扫 (2026-11-18 q49 补充): 全产品汇总行 (product_type_id IS NULL) 只有该日期上
    还有 fact 行时才会被 materialize_factory_gold 重算；一旦某天的 fact 行被删光（不管是
    本模块清的还是人工删的），这行旧汇总就永远留着 —— 成本页「有出成率批次」因此显示 12/21
    （21 = 13 个现存批次 + 8 个已删批次），正确是 12/13。

    保守条件：这一天还有任何分产品 agg 行就不动（seed 脚本直写的演示 agg 是成套的产品行 + 汇总行，
    不会因为没有 fact 行被误删）。仍有 fact 行的日期交给 materialize_factory_gold 用实际 fact 行数重算。
    """
    async with smartbi_pool.acquire() as dst:
        async with dst.transaction():
            await _set_tenant(dst, factory_id)
            res = await dst.execute(
                """
                DELETE FROM agg_factory_batch_daily a
                WHERE a.factory_id = $1::varchar
                  AND a.product_type_id IS NULL
                  AND NOT EXISTS (
                        SELECT 1 FROM fact_production_batch f
                        WHERE f.factory_id = a.factory_id AND f.stat_date = a.stat_date)
                  AND NOT EXISTS (
                        SELECT 1 FROM agg_factory_batch_daily p
                        WHERE p.factory_id = a.factory_id AND p.stat_date = a.stat_date
                          AND p.product_type_id IS NOT NULL)
                """,
                factory_id,
            )
    return int(res.split()[-1]) if res else 0


async def prune_soft_deleted_fact_batches(
    cretas_pool: asyncpg.Pool,
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> Dict[str, int]:
    """清理源头已软删 / 已硬删批次留在 Silver / Gold 里的行（见 _prune_facts_and_product_agg 与 _sweep_orphan_rollups）。

    函数名沿用 #1902（调用方与测试都按这个名字导入）；硬删判定见 _prune_facts_and_product_agg 的三态。
    返回 {"fact": 删掉的 fact 行数, "fact_hard_deleted": 其中源头已硬删的行数,
          "agg": 删掉的 agg 行数（分产品 + 全产品日汇总）, "errors": 硬删判定被跳过等不挡流程的问题}。
    """
    stats = await _prune_facts_and_product_agg(cretas_pool, smartbi_pool, factory_id)
    stats["agg"] += await _sweep_orphan_rollups(smartbi_pool, factory_id)
    return stats


# ── Stage 1b: Silver — sync_fact_production_report ───────────────────────────

# Pinned to ProductionReportRepository.findForLaborReview (CostLaborReport).
_COST_REPORT_STATUSES = frozenset({"SUBMITTED", "APPROVED"})


async def sync_fact_production_report(
    cretas_pool: asyncpg.Pool,
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> int:
    """Mirror cost-eligible YIELD reports into Silver, read directly by Gold process-cost.

    Full snapshot before status filtering:
        report_type = 'YIELD'
        AND deleted_at IS NULL

    Cost honesty rules (critical — ~90% of prod rows have NULL costs):
        - labor_cost / material_cost stay NULL when source is NULL.  Never coerce to 0.
        - cost_source = 'reported' when EITHER labor_cost OR material_cost is non-null;
          NULL otherwise.  Downstream aggregations MUST use SUM (NULL-safe) and MAY
          filter cost_source = 'reported' when requiring cost-complete rows.

    yield_rate is computed here as output_quantity / input_quantity * 100 (nullable
    when either operand is NULL or input_quantity = 0).

    Returns number of rows upserted.
    """
    if factory_id is None:
        raise ValueError("sync_fact_production_report: factory_id is required")

    async with cretas_pool.acquire() as src:
        rows = await src.fetch(
            """
            SELECT
                id,
                batch_id,
                process_order,
                process_category,
                status,
                report_date,
                report_kind,
                input_quantity,
                output_quantity,
                good_quantity,
                total_work_minutes,
                total_workers,
                labor_cost,
                material_cost
            FROM production_reports
            WHERE factory_id  = $1::varchar
              AND report_type = 'YIELD'
              AND deleted_at  IS NULL
            ORDER BY id
            """,
            factory_id,
        )

    # One unbounded fetch supplies both keys and payload. An empty source is
    # inconclusive, whereas a nonempty snapshot can prove no reports qualify.
    if not rows:
        logger.warning(
            "[factory-etl] empty YIELD snapshot for factory=%s, keeping report facts", factory_id
        )
        return 0

    rows = [r for r in rows if r["status"] in _COST_REPORT_STATUSES]
    # Build parallel arrays for UNNEST bulk upsert
    source_pks = [str(r["id"]) for r in rows]
    batch_ids = [str(r["batch_id"]) if r["batch_id"] is not None else None for r in rows]
    process_orders = [r["process_order"] for r in rows]
    process_categories = [r["process_category"] for r in rows]
    report_dates = [r["report_date"] for r in rows]
    report_kinds = [r["report_kind"] for r in rows]

    input_qtys = [_to_float_or_none(r["input_quantity"]) for r in rows]
    output_qtys = [_to_float_or_none(r["output_quantity"]) for r in rows]
    good_qtys = [_to_float_or_none(r["good_quantity"]) for r in rows]

    # Compute yield_rate = output / input * 100 (null-safe)
    yield_rates: List[Optional[float]] = []
    for r in rows:
        inp = _to_float_or_none(r["input_quantity"])
        out = _to_float_or_none(r["output_quantity"])
        if inp is not None and out is not None and inp > 0:
            yield_rates.append(round(out / inp * 100, 4))
        else:
            yield_rates.append(None)

    total_work_minutes = [r["total_work_minutes"] for r in rows]
    total_workers = [r["total_workers"] for r in rows]

    # Cost fields: honest null preservation — do NOT coerce None to 0
    labor_costs = [_to_float_or_none(r["labor_cost"]) for r in rows]
    material_costs = [_to_float_or_none(r["material_cost"]) for r in rows]

    # cost_source: 'reported' if EITHER cost non-null; else NULL
    cost_sources: List[Optional[str]] = [
        "reported" if (lc is not None or mc is not None) else None
        for lc, mc in zip(labor_costs, material_costs)
    ]

    async with smartbi_pool.acquire() as dst:
        async with dst.transaction():
            await _set_tenant(dst, factory_id)
            result = await dst.fetch(
                """
                INSERT INTO fact_production_report (
                    factory_id, source_pk,
                    batch_id, process_order, process_category,
                    report_date, report_kind,
                    input_qty, output_qty, good_qty, yield_rate,
                    total_work_minutes, total_workers,
                    labor_cost, material_cost, cost_source
                )
                SELECT
                    $1,   -- factory_id
                    spk, bid, po, pc,
                    rd, rk,
                    iq, oq, gq, yr,
                    twm, tw,
                    lc, mc, cs
                FROM UNNEST(
                    $2::text[],       -- source_pk
                    $3::text[],       -- batch_id  (nullable)
                    $4::int[],        -- process_order
                    $5::text[],       -- process_category
                    $6::date[],       -- report_date
                    $7::text[],       -- report_kind
                    $8::numeric[],    -- input_qty
                    $9::numeric[],    -- output_qty
                    $10::numeric[],   -- good_qty
                    $11::numeric[],   -- yield_rate
                    $12::int[],       -- total_work_minutes
                    $13::int[],       -- total_workers
                    $14::numeric[],   -- labor_cost
                    $15::numeric[],   -- material_cost
                    $16::text[]       -- cost_source
                ) AS t(
                    spk, bid, po, pc,
                    rd, rk,
                    iq, oq, gq, yr,
                    twm, tw,
                    lc, mc, cs
                )
                ON CONFLICT (factory_id, source_pk) DO UPDATE SET
                    batch_id           = EXCLUDED.batch_id,
                    process_order      = EXCLUDED.process_order,
                    process_category   = EXCLUDED.process_category,
                    report_date        = EXCLUDED.report_date,
                    report_kind        = EXCLUDED.report_kind,
                    input_qty          = EXCLUDED.input_qty,
                    output_qty         = EXCLUDED.output_qty,
                    good_qty           = EXCLUDED.good_qty,
                    yield_rate         = EXCLUDED.yield_rate,
                    total_work_minutes = EXCLUDED.total_work_minutes,
                    total_workers      = EXCLUDED.total_workers,
                    labor_cost         = EXCLUDED.labor_cost,
                    material_cost      = EXCLUDED.material_cost,
                    cost_source        = EXCLUDED.cost_source,
                    updated_at         = NOW()
                RETURNING id
                """,
                factory_id,
                source_pks, batch_ids, process_orders, process_categories,
                report_dates, report_kinds,
                input_qtys, output_qtys, good_qtys, yield_rates,
                total_work_minutes, total_workers,
                labor_costs, material_costs, cost_sources,
            )
            # Same tenant and transaction as the upsert. A failed write rolls
            # back both operations. Report Gold has no separate rollup table.
            await dst.execute(
                """
                DELETE FROM fact_production_report AS fact
                WHERE fact.factory_id = $1
                  AND NOT EXISTS (
                      SELECT 1 FROM unnest($2::text[]) AS approved(pk)
                      WHERE approved.pk = fact.source_pk
                  )
                """,
                factory_id, source_pks,
            )

    count = len(result)
    logger.info(
        "[factory-etl] Silver report: upserted %d rows for factory=%s", count, factory_id
    )
    return count


# ── Stage 2: Gold materialization — agg_factory_batch_daily ──────────────────

# Per-product per-day aggregation (product_type_id IS NOT NULL)
_AGG_PRODUCT_DAILY_SQL = """
INSERT INTO agg_factory_batch_daily (
    factory_id, stat_date, product_type_id,
    batch_count,
    total_planned_qty, total_actual_qty, total_good_qty,
    avg_yield_rate,
    total_material_cost, total_labor_cost, total_equipment_cost,
    total_other_cost, total_cost,
    version, updated_at
)
SELECT
    factory_id,
    stat_date,
    product_type_id,
    COUNT(*)::int                             AS batch_count,
    SUM(planned_qty)::NUMERIC(18,2)           AS total_planned_qty,
    SUM(actual_qty)::NUMERIC(18,2)            AS total_actual_qty,
    SUM(good_qty)::NUMERIC(18,2)              AS total_good_qty,
    AVG(yield_rate)::NUMERIC(5,2)             AS avg_yield_rate,
    -- Cost: SUM NULL-safe; if every row is NULL stays NULL (honest)
    SUM(material_cost)::NUMERIC(18,2)         AS total_material_cost,
    SUM(labor_cost)::NUMERIC(18,2)            AS total_labor_cost,
    SUM(equipment_cost)::NUMERIC(18,2)        AS total_equipment_cost,
    SUM(other_cost)::NUMERIC(18,2)            AS total_other_cost,
    SUM(total_cost)::NUMERIC(18,2)            AS total_cost,
    1,
    NOW()
FROM fact_production_batch
WHERE factory_id     = $1::varchar
  AND stat_date      IS NOT NULL
  AND product_type_id IS NOT NULL
GROUP BY factory_id, stat_date, product_type_id
ON CONFLICT (factory_id, stat_date, COALESCE(product_type_id, '__ALL__')) DO UPDATE SET
    batch_count          = EXCLUDED.batch_count,
    total_planned_qty    = EXCLUDED.total_planned_qty,
    total_actual_qty     = EXCLUDED.total_actual_qty,
    total_good_qty       = EXCLUDED.total_good_qty,
    avg_yield_rate       = EXCLUDED.avg_yield_rate,
    total_material_cost  = EXCLUDED.total_material_cost,
    total_labor_cost     = EXCLUDED.total_labor_cost,
    total_equipment_cost = EXCLUDED.total_equipment_cost,
    total_other_cost     = EXCLUDED.total_other_cost,
    total_cost           = EXCLUDED.total_cost,
    version              = agg_factory_batch_daily.version + 1,
    updated_at           = NOW()
"""

# All-product daily rollup (product_type_id = NULL → COALESCE 索引里映射成 __ALL__)
_AGG_ALL_DAILY_SQL = """
INSERT INTO agg_factory_batch_daily (
    factory_id, stat_date, product_type_id,
    batch_count,
    total_planned_qty, total_actual_qty, total_good_qty,
    avg_yield_rate,
    total_material_cost, total_labor_cost, total_equipment_cost,
    total_other_cost, total_cost,
    version, updated_at
)
SELECT
    factory_id,
    stat_date,
    NULL AS product_type_id,
    COUNT(*)::int                             AS batch_count,
    SUM(planned_qty)::NUMERIC(18,2)           AS total_planned_qty,
    SUM(actual_qty)::NUMERIC(18,2)            AS total_actual_qty,
    SUM(good_qty)::NUMERIC(18,2)              AS total_good_qty,
    AVG(yield_rate)::NUMERIC(5,2)             AS avg_yield_rate,
    SUM(material_cost)::NUMERIC(18,2)         AS total_material_cost,
    SUM(labor_cost)::NUMERIC(18,2)            AS total_labor_cost,
    SUM(equipment_cost)::NUMERIC(18,2)        AS total_equipment_cost,
    SUM(other_cost)::NUMERIC(18,2)            AS total_other_cost,
    SUM(total_cost)::NUMERIC(18,2)            AS total_cost,
    1,
    NOW()
FROM fact_production_batch
WHERE factory_id = $1::varchar
  AND stat_date  IS NOT NULL
GROUP BY factory_id, stat_date
ON CONFLICT (factory_id, stat_date, COALESCE(product_type_id, '__ALL__')) DO UPDATE SET
    batch_count          = EXCLUDED.batch_count,
    total_planned_qty    = EXCLUDED.total_planned_qty,
    total_actual_qty     = EXCLUDED.total_actual_qty,
    total_good_qty       = EXCLUDED.total_good_qty,
    avg_yield_rate       = EXCLUDED.avg_yield_rate,
    total_material_cost  = EXCLUDED.total_material_cost,
    total_labor_cost     = EXCLUDED.total_labor_cost,
    total_equipment_cost = EXCLUDED.total_equipment_cost,
    total_other_cost     = EXCLUDED.total_other_cost,
    total_cost           = EXCLUDED.total_cost,
    version              = agg_factory_batch_daily.version + 1,
    updated_at           = NOW()
"""


async def materialize_factory_gold(
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> Dict[str, int]:
    """Re-compute Gold agg tables from current Silver state.

    Runs both per-product and all-product daily rollups in a single transaction.
    Returns dict of {stage: rows_affected}.
    """
    stats: Dict[str, int] = {}
    async with smartbi_pool.acquire() as conn:
        async with conn.transaction():
            await _set_tenant(conn, factory_id)
            r1 = await conn.execute(_AGG_PRODUCT_DAILY_SQL, factory_id)
            r2 = await conn.execute(_AGG_ALL_DAILY_SQL, factory_id)
            # asyncpg returns "INSERT 0 N" or "UPDATE N" — parse last token
            stats["product_daily"] = int(r1.split()[-1]) if r1 else 0
            stats["all_daily"] = int(r2.split()[-1]) if r2 else 0

    logger.info("[factory-etl] Gold materialized for %s: %s", factory_id, stats)
    return stats


# ── Orchestrator ──────────────────────────────────────────────────────────────

async def run_factory_etl(
    cretas_pool: asyncpg.Pool,
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> FactoryEtlStats:
    """Run Silver + Gold sync for one factory.

    Stage isolation: each stage is individually try/excepted so a failure in
    Gold materialization does not rollback successfully synced Silver rows.
    """
    stats = FactoryEtlStats()

    try:
        stats.silver_upserted = await sync_fact_production_batch(
            cretas_pool, smartbi_pool, factory_id
        )
    except Exception as exc:
        stats.errors.append(f"silver: {exc}")
        logger.exception("[factory-etl] Silver sync failed for %s", factory_id)
        # If batch Silver fails, skip Gold (nothing new to materialize)
        return stats

    # Stage 1a: 清掉源头已软删批次留下的 fact / agg 行（失败不挡后面的 Gold 重算，但要记下来）
    try:
        pruned = await prune_soft_deleted_fact_batches(cretas_pool, smartbi_pool, factory_id)
        stats.silver_pruned = pruned["fact"]
        stats.silver_pruned_hard_deleted = pruned.get("fact_hard_deleted", 0)
        stats.gold_pruned = pruned["agg"]
        stats.silver_pruned_trial = pruned.get("fact_trial", 0)
        # 三态里的「不知道」：硬删判定被跳过，要报出来（不挡 Gold）
        stats.errors.extend(f"prune: {e}" for e in pruned.get("errors", []))
    except Exception as exc:
        stats.errors.append(f"prune: {exc}")
        logger.exception("[factory-etl] prune of soft-deleted batches failed for %s", factory_id)

    # Stage 1b: sync process-level reports (independent — failure doesn't block Gold)
    try:
        stats.silver_report_upserted = await sync_fact_production_report(
            cretas_pool, smartbi_pool, factory_id
        )
    except Exception as exc:
        stats.errors.append(f"silver_report: {exc}")
        logger.exception("[factory-etl] Silver report sync failed for %s", factory_id)

    try:
        gold = await materialize_factory_gold(smartbi_pool, factory_id)
        stats.gold_product_rows = gold.get("product_daily", 0)
        stats.gold_daily_rollup_rows = gold.get("all_daily", 0)
    except Exception as exc:
        stats.errors.append(f"gold: {exc}")
        logger.exception("[factory-etl] Gold materialize failed for %s", factory_id)

    return stats


# ── Retry wrapper ─────────────────────────────────────────────────────────────

async def run_factory_etl_with_retry(
    cretas_pool: asyncpg.Pool,
    smartbi_pool: asyncpg.Pool,
    factory_id: str,
) -> FactoryEtlStats:
    """run_factory_etl with 3 retries + failure persistence.

    Mirrors run_full_etl_with_retry in restaurant_ops_etl.py.
    Failure logs written to restaurant_etl_failures (shared table — compatible
    schema, factory_id scopes rows correctly).

    Retry intervals: 1m / 5m / 15m. All-attempts-failed → re-raises last exception.
    """
    last_exc: Optional[Exception] = None

    for attempt in range(1, _MAX_ATTEMPTS + 1):
        start = time.monotonic()
        try:
            result = await run_factory_etl(cretas_pool, smartbi_pool, factory_id)
            # The external source has independent facts and freshness. Its
            # failure leaves the native ETL result intact and visible.
            from smartbi.gold.external_production_etl import sync_external_production

            try:
                result.external_snapshots_synced = await sync_external_production(
                    cretas_pool, smartbi_pool, factory_id,
                )
            except Exception:
                result.external_sync_error = "黑湖生产快照同步失败"
                result.errors.append(f"silver_external: {result.external_sync_error}")
                logger.exception("[factory-etl] External production sync failed for %s", factory_id)
            if attempt > 1:
                logger.info(
                    "[factory-etl] succeeded on attempt %d for %s", attempt, factory_id
                )
            return result
        except Exception as exc:
            last_exc = exc
            duration_ms = int((time.monotonic() - start) * 1000)
            is_final = attempt == _MAX_ATTEMPTS
            status = "failed_final" if is_final else "retrying"

            # Persist failure (best-effort; do not mask original exception)
            try:
                async with smartbi_pool.acquire() as conn:
                    await conn.execute(
                        """
                        INSERT INTO restaurant_etl_failures
                          (factory_id, run_at, status, attempt, error_msg,
                           error_class, duration_ms, trace)
                        VALUES ($1, NOW(), $2, $3, $4, $5, $6, $7)
                        """,
                        factory_id, status, attempt,
                        str(exc)[:1000],
                        exc.__class__.__name__,
                        duration_ms,
                        traceback.format_exc()[:4096],
                    )
            except Exception as log_exc:
                logger.warning("[factory-etl] failed to write failure log: %s", log_exc)

            if not is_final:
                backoff = _RETRY_BACKOFFS_SEC[attempt - 1]
                logger.warning(
                    "[factory-etl] attempt %d failed for %s, retrying in %ds: %s",
                    attempt, factory_id, backoff, exc,
                )
                await asyncio.sleep(backoff)
            else:
                logger.error(
                    "[factory-etl] attempt %d failed for %s (final): %s",
                    attempt, factory_id, exc,
                )
                raise

    # Defensive: unreachable (final attempt re-raises above)
    raise last_exc  # type: ignore[misc]
