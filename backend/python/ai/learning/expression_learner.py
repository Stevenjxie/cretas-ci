"""Async expression template learner (β C6).

Reads: intent_match_records (high-confidence rows from Java's match pipeline)
Writes: ai_learned_expressions (full template with embedding_vec)

Different from KeywordLearner: keeps full query as expression template,
preserves linguistic context. Future intent matching can reuse these as
exemplars in stage 5 SEMANTIC or stage 8 LLM RAG context.

Cron schedule: 5min interval (background task in main.py / W6).
DB error → returns 0 gracefully.

Post-W0 fix-pass F1: rewritten with REAL Java schema:
- intent_match_records.user_input → query (SQL alias)
- intent_match_records.matched_intent_code → intent_code (SQL alias)
- intent_match_records.confidence_score (was: confidence)
- ai_learned_expressions.embedding_vec (new pgvector col, V20260501_15)
- expression_hash (SHA256, NOT NULL, ON CONFLICT key) — added per real schema
- source_type = 'SEMANTIC_HIGH' (NOT NULL, matches Java enum LearnedExpression.SourceType)
- id auto-generated via gen_random_uuid()
"""
from __future__ import annotations

import hashlib
import logging

from ai.embedding import get_embedding, vec_to_pgvector_text

logger = logging.getLogger(__name__)


# Reads recent high-confidence matches. SQL aliases preserve original loop body.
READ_SQL = """
SELECT user_input AS query, matched_intent_code AS intent_code, factory_id
FROM intent_match_records
WHERE confidence_score >= $1
  AND created_at > NOW() - INTERVAL '1 hour'
  AND deleted_at IS NULL
  AND matched_intent_code IS NOT NULL
"""

# REAL ai_learned_expressions has required NOT NULL columns:
# id (uuid → gen_random_uuid()::text), expression_hash (SHA256 hex), source_type.
# embedding_vec is the new pgvector column added by V20260501_15. Java's BLOB
# column embedding_vector is left untouched by Python writes.
INSERT_SQL = """
INSERT INTO ai_learned_expressions(
    id, intent_code, expression, expression_hash, source_type,
    embedding_vec, factory_id, is_active, is_verified, created_at, updated_at
)
VALUES(gen_random_uuid()::text, $1, $2, $3, $6,
       $4::vector, $5, false, false, NOW(), NOW())
ON CONFLICT (expression_hash, factory_id) DO NOTHING
"""

FILL_VECTOR_SQL = """
UPDATE ai_learned_expressions
SET embedding_vec = $1::vector, updated_at = NOW()
WHERE expression_hash = $2 AND factory_id = $3 AND embedding_vec IS NULL
"""


def normalize_expression(expression: str) -> str:
    """与 Java 一致: 存小写、去首尾空白的原话 (Java learnExpression 的 normalized)。"""
    return expression.lower().strip()


def _compute_expression_hash(expression: str) -> str:
    """SHA256 hex digest of the normalized expression —— 与 Java ``LearnedExpression.computeHash`` 相同
    (先 toLowerCase().trim() 再算), 两边写同一句说法时去重键一致 (复审 L6, 2026-10-29)。"""
    return hashlib.sha256(normalize_expression(expression).encode("utf-8")).hexdigest()


async def stage_expression(conn, *, query: str, intent_code: str, factory_id: str,
                           source: str, vector: str | None = None) -> bool:
    expression_hash = _compute_expression_hash(query)
    inserted = await conn.execute(
        INSERT_SQL, intent_code, normalize_expression(query),
        expression_hash, vector, factory_id, source,
    ) == "INSERT 0 1"
    if not inserted and vector is not None:
        await conn.execute(FILL_VECTOR_SQL, vector, expression_hash, factory_id)
    return inserted


class ExpressionLearner:
    """工艺保密 (Steve 2026-10-29): 只学进原话所属工厂自己; 没有工厂的记录不学 (不写全局 —— 以前
    factory_id 为 NULL 的记录会写成 NULL 工厂的 SEMANTIC_HIGH 行, 被每家工厂检索到); 训练授权撤回 /
    查不到、客户 / 人名 / 工资考勤数值的原话不学, 该厂 d 开着时提到本厂工艺保密产品、配方参数带数值的也不学
    (``learning_rules.judge``)。"""

    def __init__(self, pool, *, consent_scope=None, factory_lists=None):
        from ai.learning import learning_rules

        self.pool = pool
        self._consent_scope = consent_scope or learning_rules.default_consent_scope
        self._factory_lists = factory_lists or learning_rules.default_factory_lists
        # 判断不了 (授权 / 名单查询出错) 的行下一轮续读 (待办第 2 条「学习任务续读」)
        self.retry = learning_rules.RetryQueue()

    async def run_once(self, min_confidence: float = 0.95) -> int:
        """Returns number of new expressions inserted (best-effort, ON CONFLICT skips dup).
        0 on error or empty.
        """
        from ai.learning.learning_rules import Verdict, judge

        count = 0
        try:
            async with self.pool.acquire() as conn:
                fetched = [dict(r) for r in await conn.fetch(READ_SQL, min_confidence)]
                rows = list({(r["factory_id"], r["intent_code"], r["query"]): r
                             for r in self.retry.drain() + fetched}.values())
                for row in rows:
                    verdict = await judge(row["factory_id"], row["query"],
                                          consent_scope=self._consent_scope,
                                          factory_lists=self._factory_lists)
                    if verdict is Verdict.RETRY:
                        self.retry.add((row["factory_id"], row["intent_code"], row["query"]), row)
                        continue
                    if verdict is not Verdict.LEARN:
                        continue
                    vec = await get_embedding(row["query"])
                    if vec is None:
                        logger.warning("ExpressionLearner: embedding failed for %r, skipping",
                                       row["query"][:50])
                        continue
                    if await stage_expression(
                        conn, query=row["query"], intent_code=row["intent_code"],
                        factory_id=row["factory_id"], source="SEMANTIC_HIGH",
                        vector=vec_to_pgvector_text(vec),
                    ):
                        count += 1
        except Exception:
            logger.exception("ExpressionLearner failed")
        if count:
            logger.info("ExpressionLearner: inserted %d pending expressions", count)
        return count
