#!/usr/bin/env python3
"""Backfill ai_intent_configs.embedding for Phase 2B Stage 5 SEMANTIC matcher.

Computes embeddings via the cretas-embedding gRPC service (port 9090) using
intent_name + description as the source text, and writes vector(768) into the
new `embedding` column. Safe to re-run — only updates rows where embedding
IS NULL by default.

Usage (run on server 47.100.235.168, where the embedding service is reachable):
    cd /www/wwwroot/cretas/code/backend/python
    source venv38/bin/activate
    python /path/to/backfill-intent-embeddings.py --db cretas_prod_db
    python /path/to/backfill-intent-embeddings.py --db cretas_db  # also test
    python /path/to/backfill-intent-embeddings.py --db cretas_prod_db --refresh  # force re-embed all rows

Args:
    --db    target database (cretas_prod_db | cretas_db)
    --refresh   re-embed all rows (default: only rows with NULL embedding)
    --batch-size    rows per UPDATE batch (default 50)
"""
from __future__ import annotations

import argparse
import asyncio
import logging
import os
import sys
import time
from typing import List, Optional, Tuple

# Make ai.embedding importable when run from anywhere
sys.path.insert(0, "/www/wwwroot/cretas/code/backend/python")
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "backend", "python"))

import asyncpg  # noqa: E402

from ai.embedding import get_embedding, vec_to_pgvector_text  # noqa: E402
from ai.intent_embedding_backfill import (  # noqa: E402
    MIN_TEXT_LEN, SELECT_CONFIG_ROWS_NEED_EMBED as SELECT_ROWS_NEED_EMBED, UPDATE_CONFIG_FORCE,
    UPDATE_CONFIG_IF_NULL, build_text,
)

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
)
logger = logging.getLogger("backfill")


# build_text / MIN_TEXT_LEN / SQL 与服务启动自动回填共用一份: ai/intent_embedding_backfill.py


async def fetch_rows(pool: asyncpg.Pool, refresh: bool) -> List[asyncpg.Record]:
    where = "true" if refresh else "embedding IS NULL"
    sql = SELECT_ROWS_NEED_EMBED.format(where_embedding=where)
    async with pool.acquire() as conn:
        return await conn.fetch(sql)


async def backfill_one(pool: asyncpg.Pool, row, attempt_idx: int, total: int, refresh: bool = False) -> Tuple[bool, str]:
    """Returns (success, status) where status is 'ok' / 'skip_short' / 'fail_embed'."""
    text = build_text(row)
    if text is None:
        # Source text too short → leave NULL, will be skipped at Stage 5
        async with pool.acquire() as conn:
            await conn.execute(
                "UPDATE ai_intent_configs SET embedding = NULL WHERE id = $1", row["id"]
            )
        return True, "skip_short"
    vec = await get_embedding(text)
    if vec is None:
        logger.warning("[%d/%d] %s: embedding service returned None, skip",
                       attempt_idx, total, row["intent_code"])
        return False, "fail_embed"
    if len(vec) != 768:
        logger.error("[%d/%d] %s: unexpected dim=%d (want 768)",
                     attempt_idx, total, row["intent_code"], len(vec))
        return False, "fail_dim"
    vec_text = vec_to_pgvector_text(vec)
    async with pool.acquire() as conn:
        await conn.execute(UPDATE_CONFIG_FORCE if refresh else UPDATE_CONFIG_IF_NULL, vec_text, row["id"])
    return True, "ok"


async def main(args):
    db_name = args.db
    # 口令可能含 '@': 拼进 DSN 会被 asyncpg 当成 host:port 解析, 报错信息还会带出口令片段
    # (2026-10-03 prod 实测)。一律分参数传, 且不给默认口令。
    pool = await asyncpg.create_pool(
        user=os.environ.get("FOOD_KB_POSTGRES_USER", "cretas_user"),
        password=os.environ["FOOD_KB_POSTGRES_PASSWORD"],
        host=os.environ.get("FOOD_KB_POSTGRES_HOST", "localhost"),
        database=db_name, min_size=1, max_size=3)
    try:
        rows = await fetch_rows(pool, refresh=args.refresh)
        total = len(rows)
        if total == 0:
            logger.info("Nothing to backfill (db=%s refresh=%s).", db_name, args.refresh)
            return
        logger.info("Backfilling %d rows in db=%s (refresh=%s)", total, db_name, args.refresh)

        ok, skipped, fail = 0, 0, 0
        t0 = time.time()
        for i, row in enumerate(rows, 1):
            success, status = await backfill_one(pool, row, i, total, refresh=args.refresh)
            if status == "ok":
                ok += 1
            elif status == "skip_short":
                skipped += 1
            else:
                fail += 1
            if i % 50 == 0:
                elapsed = time.time() - t0
                rate = i / elapsed if elapsed > 0 else 0
                logger.info("Progress %d/%d (%.1f rows/s, ok=%d skip=%d fail=%d)",
                            i, total, rate, ok, skipped, fail)

        elapsed = time.time() - t0
        logger.info("Done. ok=%d skip=%d fail=%d total=%d elapsed=%.1fs",
                    ok, skipped, fail, total, elapsed)
    finally:
        await pool.close()


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--db", required=True, choices=["cretas_prod_db", "cretas_db"])
    p.add_argument("--refresh", action="store_true",
                   help="re-embed all rows (default: only rows with NULL embedding)")
    p.add_argument("--batch-size", type=int, default=50)
    args = p.parse_args()
    asyncio.run(main(args))
