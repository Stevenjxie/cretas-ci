"""意图向量自动回填 (启动后后台跑一次) + 与离线脚本共用的文本构造。

背景 (INTENT-EMBED-BACKFILL-1204): 候选召回 (ai/matcher/candidates.py) 每次请求查 pgvector。
一个在用意图若 ai_intent_configs.embedding 为 NULL 且 ai_intent_examples 没有带向量的例句,
就永远进不了候选, 客户问句到不了它。Flyway 迁移只插意图行, 向量过去靠手工跑
scripts/phase2b/backfill-intent-embeddings.py。现在服务启动后自己补。

两张表都补:
  1. ai_intent_configs.embedding  —— 文本 = build_text(); 短于 MIN_TEXT_LEN 的跳过 (留 NULL, 记日志)
  2. ai_intent_examples.embedding —— 迁移里用 SQL 插的例句没有向量, 不补就是死数据 (候选 SQL 只读 embedding IS NOT NULL)

约束:
  · 只补 embedding IS NULL; 每条 UPDATE 都带 `AND embedding IS NULL`, 永不覆盖已有向量
  · 维度 != 768 或 embedding 服务失败: 记日志、跳过、不写
  · 多 worker 同时启动: pg_try_advisory_lock 只让一个跑 (拿不到直接退出)
  · 开关: AI_INTENT_EMBED_BACKFILL_ENABLED (默认开, 设 false/0/off 关闭)
  · 每次 embedding 调用有超时: AI_INTENT_EMBED_BACKFILL_TIMEOUT_S (默认 10 秒); 超时记 fail、不写。
    embedding 服务挂住时不会无限占着连接与 advisory lock
  · 后台任务, 不阻塞启动与请求
"""
from __future__ import annotations

import asyncio
import math
import json
import logging
import os
from typing import Any, Awaitable, Callable, List, Optional

logger = logging.getLogger(__name__)

MIN_TEXT_LEN = 30  # 文本短于此值时 bge 向量塌缩, 留 NULL
EMBED_DIM = 768
ADVISORY_LOCK_KEY = 0x1D1E7B0F  # 固定常量; 只要所有 worker 一致即可

SELECT_CONFIG_ROWS_NEED_EMBED = """
SELECT id, intent_code, intent_name, intent_category, description,
       keywords, example_queries
FROM ai_intent_configs
WHERE deleted_at IS NULL
  AND is_active = true
  AND ({where_embedding})
ORDER BY priority DESC, intent_code ASC
"""

# 守卫: 永不覆盖已有向量
UPDATE_CONFIG_IF_NULL = """
UPDATE ai_intent_configs
SET embedding = $1::vector,
    updated_at = NOW()
WHERE id = $2 AND embedding IS NULL
"""

# 仅离线脚本 --refresh 用; 服务启动路径不得使用
UPDATE_CONFIG_FORCE = """
UPDATE ai_intent_configs
SET embedding = $1::vector,
    updated_at = NOW()
WHERE id = $2
"""

SELECT_EXAMPLES_NEED_EMBED = """
SELECT e.id, e.intent_code, e.example_text
FROM ai_intent_examples e
WHERE e.embedding IS NULL
  AND EXISTS (SELECT 1 FROM ai_intent_configs c
              WHERE c.intent_code = e.intent_code AND c.deleted_at IS NULL AND c.is_active = true)
ORDER BY e.id
"""

UPDATE_EXAMPLE_IF_NULL = """
UPDATE ai_intent_examples
SET embedding = $1::vector
WHERE id = $2 AND embedding IS NULL
"""


def _list_from_jsonb(v) -> List[str]:
    if v is None:
        return []
    if isinstance(v, list):
        return [str(x).strip() for x in v if str(x).strip()]
    if isinstance(v, str):
        try:
            parsed = json.loads(v)
            if isinstance(parsed, list):
                return [str(x).strip() for x in parsed if str(x).strip()]
        except json.JSONDecodeError:
            pass
    return []


def build_text(row) -> Optional[str]:
    """意图向量的源文本: name + category + description + keywords + example_queries。

    gte/bge-zh 对 4-8 字短中文塌缩 (不相干短语 cos≈0.9999), 拼接多字段可缓解。
    总长 < MIN_TEXT_LEN 返回 None: 调用方留 NULL, 该意图改靠 ai_intent_examples 例句进候选。
    row 可以是 asyncpg.Record 或 dict (CI 闸用 dict 静态模拟迁移行)。
    """
    name = (row["intent_name"] or "").strip()
    desc = (row["description"] or "").strip()
    category = (row["intent_category"] or "").strip()
    keywords = _list_from_jsonb(row.get("keywords"))
    examples = _list_from_jsonb(row.get("example_queries"))

    parts = []
    if name:
        parts.append(name)
    if category:
        parts.append(category)
    if desc and desc != name:  # desc==name 时不重复计
        parts.append(desc)
    parts.extend(keywords)
    parts.extend(examples)

    text = " ".join(parts)
    if len(text) < MIN_TEXT_LEN:
        return None
    return text


DEFAULT_EMBED_TIMEOUT_S = 10.0


def embed_timeout_s(env=None) -> float:
    raw = (env if env is not None else os.environ).get("AI_INTENT_EMBED_BACKFILL_TIMEOUT_S", "")
    try:
        v = float(str(raw).strip())
    except ValueError:
        return DEFAULT_EMBED_TIMEOUT_S
    return v if math.isfinite(v) and v > 0 else DEFAULT_EMBED_TIMEOUT_S


def backfill_enabled(env=None) -> bool:
    raw = (env if env is not None else os.environ).get("AI_INTENT_EMBED_BACKFILL_ENABLED", "true")
    return str(raw).strip().lower() not in ("0", "false", "off", "no")


EmbedFn = Callable[[str], Awaitable[Optional[List[float]]]]


async def _valid_vector(embed: EmbedFn, text: str, label: str, timeout_s: float) -> Optional[List[float]]:
    try:
        vec = await asyncio.wait_for(embed(text), timeout=timeout_s)
    except asyncio.TimeoutError:
        logger.warning("[embed-backfill] %s: embedding timed out after %.1fs, skip", label, timeout_s)
        return None
    except Exception as ex:  # noqa: BLE001
        logger.warning("[embed-backfill] %s: embedding raised %r, skip", label, ex)
        return None
    if vec is None:
        logger.warning("[embed-backfill] %s: embedding service returned None, skip", label)
        return None
    if len(vec) != EMBED_DIM:
        logger.error("[embed-backfill] %s: unexpected dim=%d (want %d), skip", label, len(vec), EMBED_DIM)
        return None
    return vec


async def run_backfill(pool, embed: Optional[EmbedFn] = None, vec_to_text: Optional[Callable[[Any], str]] = None,
                       timeout_s: Optional[float] = None) -> dict:
    """补一遍。返回 {'configs': {ok,skip,fail}, 'examples': {ok,fail}, 'locked': bool}。"""
    if timeout_s is None:
        timeout_s = embed_timeout_s()
    if embed is None or vec_to_text is None:
        from ai.embedding import get_embedding, vec_to_pgvector_text
        embed = embed or get_embedding
        vec_to_text = vec_to_text or vec_to_pgvector_text

    result = {"configs": {"ok": 0, "skip": 0, "fail": 0}, "examples": {"ok": 0, "fail": 0}, "locked": True}
    async with pool.acquire() as conn:
        got = await conn.fetchval("SELECT pg_try_advisory_lock($1)", ADVISORY_LOCK_KEY)
        if not got:
            result["locked"] = False
            logger.info("[embed-backfill] another worker holds the advisory lock, skip")
            return result
        try:
            rows = await conn.fetch(SELECT_CONFIG_ROWS_NEED_EMBED.format(where_embedding="embedding IS NULL"))
            for row in rows:
                code = row["intent_code"]
                text = build_text(row)
                if text is None:
                    result["configs"]["skip"] += 1
                    logger.info("[embed-backfill] %s: text shorter than %d chars, left NULL "
                                "(needs ai_intent_examples to be reachable)", code, MIN_TEXT_LEN)
                    continue
                vec = await _valid_vector(embed, text, code, timeout_s)
                if vec is None:
                    result["configs"]["fail"] += 1
                    continue
                await conn.execute(UPDATE_CONFIG_IF_NULL, vec_to_text(vec), row["id"])
                result["configs"]["ok"] += 1

            ex_rows = await conn.fetch(SELECT_EXAMPLES_NEED_EMBED)
            for row in ex_rows:
                vec = await _valid_vector(embed, row["example_text"], f"example#{row['id']}/{row['intent_code']}", timeout_s)
                if vec is None:
                    result["examples"]["fail"] += 1
                    continue
                await conn.execute(UPDATE_EXAMPLE_IF_NULL, vec_to_text(vec), row["id"])
                result["examples"]["ok"] += 1
        finally:
            try:
                await conn.execute("SELECT pg_advisory_unlock($1)", ADVISORY_LOCK_KEY)
            except Exception as ex:  # noqa: BLE001
                logger.warning("[embed-backfill] advisory unlock failed: %r", ex)

    c, e = result["configs"], result["examples"]
    logger.info("[embed-backfill] summary: configs ok=%d skip=%d fail=%d | examples ok=%d fail=%d",
                c["ok"], c["skip"], c["fail"], e["ok"], e["fail"])
    return result


async def backfill_in_background(pool, delay_s: Optional[float] = None) -> Optional[dict]:
    """启动钩子调用: 延迟后跑一次, 任何异常只记日志, 绝不抛出。"""
    try:
        if delay_s is None:
            delay_s = float(os.environ.get("AI_INTENT_EMBED_BACKFILL_DELAY_S", "20"))
        await asyncio.sleep(delay_s)
        return await run_backfill(pool)
    except asyncio.CancelledError:
        raise
    except Exception as ex:  # noqa: BLE001
        logger.warning("[embed-backfill] aborted: %r", ex)
        return None
