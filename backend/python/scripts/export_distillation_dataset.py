"""Export the distillation training corpus as JSONL, bucketed by business_type.

Pulls (input → strong-teacher-output) pairs from ``smart_bi_distillation_samples``
(written by Fix2 materialization, see llm_materializer._persist_distillation_sample)
and writes one JSONL file per business_type in chat-messages SFT format, ready for
LoRA / distillation when volume thresholds are met (see memory
project_2026_05_31_vertical_model_strategy_verdict: ≥1000-2000 high-quality samples
per business_type, or monthly fallback >5M tokens).

Each JSONL line:
    {"messages": [
        {"role": "system",    "content": <system_prompt>},
        {"role": "user",      "content": <input_text>},
        {"role": "assistant", "content": <teacher_output>}
     ],
     "meta": {"source": ..., "business_type": ..., "factory_id": ...,
              "task_type": ..., "template_codes": ..., "teacher_model": ...,
              "created_at": ...}}

Run on the server (DB env from the app's .env):
    cd /www/wwwroot/cretas/code/backend/python && source venv38/bin/activate
    PYTHONPATH=.:smartbi python scripts/export_distillation_dataset.py --out /tmp/distill_export

Rows are already deduped at write time (UNIQUE input_hash, ON CONFLICT refresh),
so no dedup needed here. NO RLS on the table → reads all factories cross-business.

训练规则 (Steve 2026-10-24 / 2026-10-29 选 A, 见 smartbi/services/training_consent.py):
  - 真实行的 metadata.training_rule 必须是真实的规则版本 (RULE_VERSIONS; 只看键在不在不算,
    演练行写的是 "drill"); 之前采集的旧行一律排除, 等补检。餐饮 / 测试 / 备份租户
    (MOCK_REST、DEMO_REST、QATEST_*、F006BK, 以及 restaurant 桶) 与没有工厂的行一律排除。
    导出时按当前名单再查一次, 命中排除, 授权与否: 人员薪酬 / 本厂人员客户 (隐私, 不看任何开关);
    该厂「训练数据过滤」(d) 开着时再查工艺词 + 具体数值和本厂保密词 (按行所属工厂, 读不到按开着)。
  - SHARED 导出 (默认, 按 business_type 分桶):
      * 这份数据跨工厂: 真实行提到任何一家工厂的保密词、带工艺词 + 具体数值一律排除, 不看 d 也不看
        任何开关 (process_secret_names.row_holds_secrets_for_shared_content)。
      * 任何分支都先验签和复查工艺保密。合成行 (只认 SEED_R/SEED_F 哨兵工厂; metadata.source_kind / seeded 由调用方写入,
        不算合成) → 收入。
      * metadata.desensitized 行 (未授权工厂, 采集时已脱敏) → 收入。
      * shared_anon 工厂的原始行 → 经 desensitize_for_training 脱敏 (名称换通用标记、
        数字全部换占位符) 后收入。
      * private 工厂的原始行 → 不进共享导出 (只给它自己的专属模型)。
  - PRIVATE 导出 (--factory F001): 签名和保密检查通过，且该工厂 consent_scope='private' 时导出其**原始**行
    (不脱敏), 输出 dataset_private_{factory}.jsonl; 否则拒绝并给出清晰提示。
"""
from __future__ import annotations

import argparse
import asyncio
import json
import logging
import os
import sys
import secrets
from typing import Any, Dict, List, Mapping, Optional

# Path bootstrap — importing smartbi.services.corpus_anonymize triggers smartbi/services/__init__
# which uses bare `from services.X import ...`; mirror main.py so it resolves to smartbi/services/X.
_PYTHON_ROOT = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
for _p in (_PYTHON_ROOT, os.path.join(_PYTHON_ROOT, "smartbi")):
    if _p not in sys.path:
        sys.path.insert(0, _p)

from smartbi.services.process_secret_names import (  # noqa: E402
    all_factory_lists,
    lists_for_row,
    row_holds_secrets_for_shared_content,
    shared_content_lists,
)
from smartbi.services.teacher_provenance import (  # noqa: E402
    UNKNOWN as TEACHER_UNKNOWN,
    verified_teacher,
    verified_projection,
    teacher_provenance,
)
from smartbi.services.training_consent import (  # noqa: E402 (after path bootstrap)
    DESENSITIZED_KEY,
    NON_TRAINING_BUSINESS_TYPES,
    RECHECK_KEY,
    REJECTED_KEY,
    SYNTHETIC_FACTORY_IDS,
    WITHDRAWN,
    fetch_consent_map,
    has_real_rule_version,
    is_synthetic_factory,
    is_training_tenant,
    qa_has_blocked_content,
    scope_from_map,
)

logging.basicConfig(level=logging.INFO, format="%(message)s")
logger = logging.getLogger("export_distill")


async def _fetch_rows(
    source: Optional[str],
    business_type: Optional[str],
    min_quality: Optional[int],
    pool=None,
    factory_id: Optional[str] = None,
) -> List[Dict[str, Any]]:
    if pool is None:
        from smartbi.config import get_pg_pool

        pool = await get_pg_pool()
    if pool is None:
        raise RuntimeError("postgres pool unavailable (check DB env)")

    where = [
        "teacher_output IS NOT NULL",
        "input_text IS NOT NULL",
        # P2 eval-freeze exclusion: rows marked eval_frozen=true are part of
        # the held-out eval slice (G3 spot-check asset).  They must NEVER leak
        # into the training set so the eval benchmark stays uncontaminated.
        # We exclude them via: NOT (metadata ? 'eval_frozen') covers the case
        # where the key is absent; the IS DISTINCT FROM 'true' arm covers rows
        # where the key exists but the value is not true (defensive).
        "(metadata IS NULL OR NOT (metadata ? 'eval_frozen')"
        " OR (metadata->>'eval_frozen') IS DISTINCT FROM 'true')",
    ]
    args: List[Any] = []
    if source:
        args.append(source)
        where.append(f"source = ${len(args)}")
    if business_type:
        args.append(business_type)
        where.append(f"business_type = ${len(args)}")
    if min_quality is not None:
        args.append(min_quality)
        # P0-1 fix: NULL rows are EXCLUDED — only rows with quality >= N are
        # exported.  The old "(quality IS NULL OR quality >= N)" let every
        # unscored row leak into the training set, making the quality gate a
        # no-op.  NULL means "not yet scored / polluted bare-query" and must
        # never reach training.
        where.append(f"quality >= ${len(args)}")
    if factory_id:
        args.append(factory_id)
        where.append(f"factory_id = ${len(args)}")

    sql = f"""
        SELECT id, source, business_type, factory_id, task_type, template_codes,
               system_prompt, input_text, teacher_model, teacher_output,
               created_at, metadata
        FROM smart_bi_distillation_samples
        WHERE {' AND '.join(where)}
        ORDER BY business_type, created_at
    """
    async with pool.acquire() as conn:
        rows = await conn.fetch(sql, *args)
    return [dict(r) for r in rows]


# Sentinel factory IDs marking synthetic seed corpus (see seed_chart_insight_corpus.py).
# Defined once in smartbi.services.training_consent (capture uses the same set).
_SENTINEL_FACTORIES = SYNTHETIC_FACTORY_IDS


def _is_synthetic(row: Dict[str, Any]) -> bool:
    """Verified synthetic-seed rows are usable for shared training — they
    belong to no real tenant. A row is synthetic ONLY by its sentinel factory id
    (SEED_R / SEED_F, the ids the seeder writes; same test as capture's
    is_synthetic_factory). metadata.source_kind / metadata.seeded is
    caller-supplied and never makes a row synthetic: a row with a real tenant
    stays that tenant's data, and a row with no factory is not exported
    (``passes_training_rule``)."""
    return is_synthetic_factory(row.get("factory_id"))


class ConsentUnreadable(RuntimeError):
    """training_consent could not be read: the export stops (2026-11-03 review N7a)."""


async def _load_consent(pool) -> Dict[str, str]:
    """Return {factory_id: consent_scope} from training_consent.

    Missing factory = no row = 'none'. An unreadable table (missing, permission,
    connection) ABORTS the export: an empty map would read every withdrawn factory
    as 'none' and export its desensitized rows (fail-open; review N7a).
    """
    try:
        async with pool.acquire() as conn:
            return await fetch_consent_map(conn)
    except Exception as e:
        logger.error("training_consent unreadable (%s) — export aborted, nothing written", e)
        raise ConsentUnreadable(f"training_consent unreadable: {type(e).__name__}: {e}") from e


def _consent_of(row: Dict[str, Any], consent: Dict[str, str]) -> str:
    """consent_scope for a row's tenant; absent factory → 'none' (default-deny)."""
    return scope_from_map(consent, row.get("factory_id"))


def _to_sft_line(
    row: Dict[str, Any],
    *,
    input_text: Optional[str] = None,
    teacher_output: Optional[str] = None,
    consent_class: str = "synthetic",
) -> Dict[str, Any]:
    """Build one SFT JSONL line.

    ``input_text`` / ``teacher_output`` override the row's raw values (used to
    inject anonymized text for shared_anon real rows). ``consent_class`` tags
    how the row qualified ('synthetic' | 'shared_anon' | 'private') for audit.
    """
    if not verified_teacher(row, text_export=True):
        raise ValueError("invalid export provenance")
    if consent_class == "shared_anon":
        from smartbi.services.corpus_anonymize import desensitize_for_training
        expected = desensitize_for_training(row["input_text"], row["teacher_output"])
        if (input_text, teacher_output) != expected:
            raise ValueError("unexpected anonymized export")
    elif input_text is not None or teacher_output is not None:
        raise ValueError("unexpected export override")
    in_txt = input_text if input_text is not None else row["input_text"]
    out_txt = teacher_output if teacher_output is not None else row["teacher_output"]
    messages = []
    if row.get("system_prompt"):
        messages.append({"role": "system", "content": row["system_prompt"]})
    messages.append({"role": "user", "content": in_txt})
    messages.append({"role": "assistant", "content": out_txt})
    return verified_projection(row, {
        "messages": messages,
        "meta": {
            "id": row.get("id"),
            "source": row.get("source"),
            "business_type": row.get("business_type"),
            "factory_id": row.get("factory_id"),
            "task_type": row.get("task_type"),
            "template_codes": row.get("template_codes"),
            "teacher_model": row.get("teacher_model"),
            "created_at": row["created_at"].isoformat() if row.get("created_at") else None,
            "consent_class": consent_class,
            "anonymized": consent_class in ("shared_anon", "desensitized"),
        },
    })


def _metadata(row: Dict[str, Any]) -> Dict[str, Any]:
    meta = row.get("metadata")
    if isinstance(meta, str):
        try:
            meta = json.loads(meta)
        except (ValueError, TypeError):
            meta = None
    return meta if isinstance(meta, dict) else {}


def passes_training_rule(row: Dict[str, Any],
                         factory_lists: Optional[Mapping[str, Any]] = None) -> bool:
    """A real row may be exported only if

    * it carries a REAL capture rule version (``training_rule`` in
      ``RULE_VERSIONS``; a drill row stamped ``"drill"`` does not count);
    * it belongs to a factory tenant (not a restaurant / test / backup tenant,
      not the restaurant bucket) — and to a factory at all: a row without one
      cannot be matched against any factory's lists, and the union of every
      factory's lists is no substitute;
    * it still has no blocked content under the CURRENT rule: no per-person pay and none of the
      factory's own people / customers, whatever any setting says; and, while the factory's item
      d is on, no process word with a value and none of its process-secret terms (privacy clause
      6; rows captured before the product was protected, or while d was off, are caught here).
      Re-checked here with the current lists and d, so a row held at capture
      (``secrecy_recheck``) is re-judged."""
    meta = _metadata(row)
    if not has_real_rule_version(meta):
        return False
    # held at capture (waiting for re-judgement) or rejected by it (kept for manual
    # review, Q5): never exported
    if RECHECK_KEY in meta or REJECTED_KEY in meta:
        return False
    factory_id = row.get("factory_id")
    if not is_training_tenant(factory_id) or (row.get("business_type") or "") in NON_TRAINING_BUSINESS_TYPES:
        return False
    lists = lists_for_row(factory_id, factory_lists)
    if qa_has_blocked_content(row.get("input_text"), row.get("teacher_output"), directory=lists.directory,
                              training_filter_on=lists.training_filter_on):
        return False
    return not lists.names_any(row.get("input_text"), row.get("teacher_output"))


def log_teacher_provenance(rows: List[Dict[str, Any]]) -> Dict[str, int]:
    """Count rows by teacher provider. Anthropic rows are dropped by the gates; unknown
    rows (only a router slot or nothing recorded) are reported, never silently counted
    as clean."""
    counts: Dict[str, int] = {}
    for r in rows:
        k = teacher_provenance(r)
        counts[k] = counts.get(k, 0) + 1
    logger.info("teacher provenance: %s, rejected by receipt gate: %d", counts,
                sum(not verified_teacher(r, text_export=True) for r in rows))
    if counts.get(TEACHER_UNKNOWN):
        logger.warning(
            "WARN %d row(s) have no provable teacher provider (router slot / missing "
            "teacher_model); record the real model at capture to tell them apart",
            counts[TEACHER_UNKNOWN],
        )
    return counts


def _has_export_secret(row, shared):
    return (row_holds_secrets_for_shared_content(row, shared)
            or row_holds_secrets_for_shared_content({"input_text": row.get("system_prompt")}, shared))


def gate_shared_rows(
    rows: List[Dict[str, Any]],
    consent: Dict[str, str],
    factory_lists: Optional[Mapping[str, Any]] = None,
) -> List[Dict[str, Any]]:
    """Gate rows for the SHARED (cross-tenant) export.

    Synthetic -> raw. Real rows must pass the training rule and, because this set crosses
    factories, hold neither any factory's process-secret terms nor a process value whatever any
    setting says (``row_holds_secrets_for_shared_content``); then desensitized rows -> as stored, shared_anon
    raw rows -> anonymized, private raw rows -> excluded (own model only).

    Returned items: {"row", "input_text", "teacher_output", "consent_class"}.
    """
    from smartbi.services.corpus_anonymize import desensitize_for_training

    shared = shared_content_lists(factory_lists)
    out: List[Dict[str, Any]] = []
    for r in rows:
        # Claude outputs never become training data, synthetic seed rows included
        if not verified_teacher(r, text_export=True):
            continue
        if _consent_of(r, consent) == WITHDRAWN or _has_export_secret(r, shared):
            continue
        if _is_synthetic(r):
            out.append({"row": r, "input_text": None, "teacher_output": None,
                        "consent_class": "synthetic"})
            continue
        if not passes_training_rule(r, factory_lists):
            continue
        if _metadata(r).get(DESENSITIZED_KEY):
            out.append({"row": r, "input_text": None, "teacher_output": None,
                        "consent_class": "desensitized"})
            continue
        scope = _consent_of(r, consent)
        if scope == "shared_anon":
            anon_in, anon_out = desensitize_for_training(
                r.get("input_text") or "",
                r.get("teacher_output") or "",
            )
            out.append({"row": r, "input_text": anon_in, "teacher_output": anon_out,
                        "consent_class": "shared_anon"})
        # private raw rows stay out of the shared export
    return out


async def _export_private(args, pool) -> None:
    """PRIVATE single-tenant export: raw rows for one factory, ONLY if it has
    consent_scope='private'. Else refuse with a clear message."""
    consent = await _load_consent(pool)
    scope = scope_from_map(consent, args.factory)
    if scope != "private":
        logger.error(
            "REFUSED: factory %s has consent_scope=%r — private raw export "
            "requires 'private'. Authorize first:\n"
            "  python -m scripts.set_training_consent --factory %s --scope private --by <name>",
            args.factory, scope, args.factory,
        )
        return

    rows = await _fetch_rows(args.source, args.business_type, args.min_quality,
                             pool=pool, factory_id=args.factory)
    # Signed training exports exclude process secrets even when capture allowed retention.
    lists = await all_factory_lists()   # failure aborts the export
    log_teacher_provenance(rows)
    shared = shared_content_lists(lists)
    rows = [r for r in rows if verified_teacher(r, factory=args.factory, text_export=True)
            and r.get("source") != "student_pair_v1" and not _has_export_secret(r, shared)
            and passes_training_rule(r, lists)]
    if not rows:
        logger.info("No samples for factory %s — nothing to export.", args.factory)
        return

    os.makedirs(args.out, exist_ok=True)
    path = os.path.join(args.out, f"dataset_private_{args.factory}.jsonl")
    _write_jsonl(path, (_to_sft_line(r, consent_class="private") for r in rows))
    logger.info(
        "PRIVATE export: %d RAW samples (factory %s, consent=private) -> %s",
        len(rows), args.factory, path,
    )


def _write_jsonl(path, rows):
    lines = [json.dumps(row, ensure_ascii=False) + "\n" for row in rows]
    # Exclusive creation uses ordinary file permissions subject to the caller's umask.
    staging = os.path.join(os.path.dirname(path), f".distill-{secrets.token_hex(16)}.tmp")
    temp = open(staging, "x", encoding="utf-8")
    try:
        with temp:
            temp.writelines(lines)
        os.replace(staging, path)
    except BaseException:
        os.unlink(staging)
        raise


def nightly_exit_code(*, controls_ok, eligible, exported, reconciled, violation=False,
                      dependencies_ok=True):
    """Counts exclude controls and synthetic fixtures. Only rc=0 permits publication."""
    if violation or reconciled is False:
        return 1
    if type(eligible) is not int or type(exported) is not int:
        return 2
    if exported > eligible or min(eligible, exported) < 0:
        return 1
    if dependencies_ok is not True or controls_ok is not True or reconciled is not True or not eligible or not exported:
        return 2
    return 0


def run_nightly(stage, publish):
    """Unscheduled entry. Stage privately and supply measured counts, never fixture totals.

    The caller owns the staging directory and atomic publish operation. No staged
    output becomes visible on a failed control, empty batch or known violation.
    """
    try:
        measured = stage()
        rc = nightly_exit_code(**measured)
    except Exception:
        logger.error("nightly measurement unavailable")
        return 2
    if rc:
        return rc
    try:
        publish()
        return 0
    except (OSError, ConsentUnreadable):
        logger.error("nightly export dependency unavailable")
        return 2
    except Exception:
        logger.error("nightly export failed")
        return 1


async def main() -> None:
    ap = argparse.ArgumentParser(description="Export distillation corpus as JSONL by business_type")
    ap.add_argument("--out", default="./distill_export", help="output directory")
    ap.add_argument("--source", default=None, help="filter by source (materialization|fallback|manual)")
    ap.add_argument("--business-type", default=None, help="filter by business_type")
    ap.add_argument("--min-quality", type=int, default=4,
                    help="keep rows with quality >= N (default 4; NULL/below excluded). "
                         "Pass --min-quality 1 to include lower-quality rows explicitly.")
    ap.add_argument("--factory", default=None,
                    help="PRIVATE mode: export ONLY this factory's RAW rows, "
                         "requires its consent_scope='private'")
    args = ap.parse_args()

    from smartbi.config import get_pg_pool
    pool = await get_pg_pool()
    if pool is None:
        raise RuntimeError("postgres pool unavailable (check DB env)")

    # PRIVATE single-tenant path.
    if args.factory:
        await _export_private(args, pool)
        return

    # SHARED (default) path: consent-gated, by business_type.
    consent = await _load_consent(pool)
    rows = await _fetch_rows(args.source, args.business_type, args.min_quality, pool=pool)
    if not rows:
        logger.info("No samples matched — nothing to export.")
        return

    lists = await all_factory_lists()   # failure aborts the export
    log_teacher_provenance(rows)
    gated = gate_shared_rows(rows, consent, lists)
    excluded = len(rows) - len(gated)
    if not gated:
        logger.info(
            "No rows passed consent-gate (default-deny). %d real rows excluded "
            "(no 'shared_anon' consent); no synthetic rows present.", excluded,
        )
        return

    os.makedirs(args.out, exist_ok=True)
    # Bucket by business_type → one JSONL file each.
    buckets: Dict[str, List[Dict[str, Any]]] = {}
    for item in gated:
        bt = item["row"].get("business_type") or "unknown"
        buckets.setdefault(bt, []).append(item)

    total = 0
    n_synth = sum(1 for i in gated if i["consent_class"] == "synthetic")
    n_anon = sum(1 for i in gated if i["consent_class"] == "shared_anon")
    for bt, items in sorted(buckets.items()):
        path = os.path.join(args.out, f"dataset_{bt}.jsonl")
        _write_jsonl(path, (
            _to_sft_line(it["row"], input_text=it["input_text"], teacher_output=it["teacher_output"],
                         consent_class=it["consent_class"])
            for it in items
        ))
        logger.info(f"  {bt:14s}: {len(items):6d} samples -> {path}")
        total += len(items)

    logger.info(
        "SHARED export: %d samples across %d bucket(s) (%d synthetic + %d "
        "shared_anon; %d real rows excluded by default-deny) to %s",
        total, len(buckets), n_synth, n_anon, excluded, args.out,
    )
    # Readiness hint vs the distillation threshold.
    # GREEN criteria (mirrors corpus_census): ≥1000 quality≥4 rows AND synthetic ≤ 50%.
    # If min_quality < 4, rows below 4 will be counted but they don't contribute to
    # census-GREEN; report honestly.
    for bt, items in sorted(buckets.items()):
        total_bt = len(items)
        n_synthetic = sum(1 for it in items if it["consent_class"] == "synthetic")
        synthetic_pct = (n_synthetic / total_bt * 100) if total_bt else 0.0
        if total_bt < 1000:
            ready = f"NOT ready: need {1000 - total_bt} more rows for 1k threshold"
        elif synthetic_pct > 50.0:
            ready = (
                f"NOT ready: synthetic {synthetic_pct:.0f}% > 50% cap — "
                f"needs {n_synthetic - total_bt // 2} fewer synthetic or more organic"
            )
        else:
            ready = "READY for LoRA"
        logger.info(
            f"  threshold check [{bt}]: {total_bt}/1000  synthetic={synthetic_pct:.0f}%  — {ready}"
        )


if __name__ == "__main__":
    asyncio.run(main())
