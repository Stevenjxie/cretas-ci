"""第②层的候选补足: 例句相似度与描述相似度混合 (0 token)。

决策层的候选 = LLM 粗选 (最多 8 个) + 本检索器补足到 k 个。补足用的分数:

    score(intent) = max_sim(query, 该意图的例句) × (1 - blend) + sim(query, 意图描述) × blend

例句来自 `ai_intent_examples` (车间口语例句, 语料侧不加 BGE 前缀); 描述向量来自
`ai_intent_configs.embedding`。查询向量与 Stage 5 共用同一个请求级缓存 (带 BGE 检索前缀)。

2026-10-03 离线 (模拟 history 段未命中精确表的 1,645 次, 清理后目录 235 个, 同一 LLM 粗选):
    补足用描述向量 (旧): 召回 75.6% / 首选对 41.9% / 自动执行判错 9.1%
    补足用 blend 0.35:   召回 82.4% / 首选对 46.9% / 自动执行判错 5.4%
⚠️ 纯检索 (不要 LLM 粗选) 召回相同但首选对只有 35.3% —— 检索只用来**补足**, 不替代粗选。
   2026-10-04 补充: 加一层微调重排之后可以替代粗选 (向量 Top-50 → 重排, 召回 @20 79.1% vs 粗选 75.7%),
   见 ai/matcher/rerank.py; 那条路要取 50 个, 所以 match() 可以临时指定 top_k。

没有例句的意图 (或例句表还没建): 例句分 = 描述分, 退化成旧行为, 不报错。
没有描述向量的意图 (描述太短被向量回填跳过, 2026-10-03 prod 有 2 个: 电子秤校准 / 电子秤故障排查):
只用例句分 —— ⛔ 不能因为缺描述向量就整个排除出候选。
"""
from __future__ import annotations

import logging
from collections.abc import Collection
from typing import Dict, List, Optional

from ai.dto import CandidateIntentDto, MatchMethod
from ai.embedding import get_embedding_cached, vec_to_pgvector_text
from ai.factory_catalog import canonical_code, filter_runtime_rows

logger = logging.getLogger(__name__)

DESC_SQL = """
SELECT intent_code, intent_name, intent_category, tool_name, description, factory_id, business_type,
       CASE WHEN embedding IS NULL THEN NULL ELSE 1 - (embedding <=> $1::vector) END AS similarity
FROM ai_intent_configs
WHERE deleted_at IS NULL
  AND is_active = true
  AND (factory_id IS NULL OR factory_id = $2)
  AND (business_type = 'COMMON' OR business_type = $3)
"""

EXAMPLE_SQL = """
SELECT intent_code, MAX(1 - (embedding <=> $1::vector)) AS similarity
FROM ai_intent_examples
WHERE embedding IS NOT NULL
GROUP BY intent_code
"""

_missing_table_warned = False


def blend_scores(desc: Dict[str, Optional[float]], ex: Dict[str, float], blend: float) -> Dict[str, float]:
    """只给可见意图 (desc 的键) 打分。缺例句 → 例句分取描述分; 缺描述向量 → 只用例句分; 两样都缺 → 不打分。"""
    out: Dict[str, float] = {}
    for c, d in desc.items():
        e = ex.get(c)
        if d is None and e is None:
            continue
        if d is None:
            out[c] = e
        elif e is None:
            out[c] = d
        else:
            out[c] = e * (1 - blend) + d * blend
    return out


class BlendRetriever:
    """与 SemanticMatcher 同接口 (`match(query, factoryId, businessType)`), 可直接换进编排器。"""

    def __init__(self, pool, top_k: int = 20, blend: float = 0.35):
        self.pool = pool
        self.top_k = top_k
        self.blend = blend

    async def match(self, query: str, factoryId: str, businessType: str,
                    top_k: Optional[int] = None, *,
                    eligible_codes: Optional[Collection[str]] = None,
                    ranking_trace: Optional[dict] = None) -> List[CandidateIntentDto]:
        candidates, _ = await self._match(query, factoryId, businessType, top_k, eligible_codes, ranking_trace)
        return candidates

    async def match_read_rerank_pool(self, query: str, factoryId: str, businessType: str, *,
                                     top_k: int, rerank_top_k: int, eligible_codes: Collection[str],
                                     ranking_trace: Optional[dict] = None) -> tuple[List[CandidateIntentDto], int]:
        """Return the rerank pool and the size of its protected vector-window prefix."""
        return await self._match(query, factoryId, businessType, top_k, eligible_codes, ranking_trace,
                                 refill_to=rerank_top_k)

    async def _match(self, query: str, factoryId: str, businessType: str, top_k: Optional[int],
                     eligible_codes: Optional[Collection[str]], ranking_trace: Optional[dict], *,
                     refill_to: Optional[int] = None) -> tuple[List[CandidateIntentDto], int]:
        global _missing_table_warned
        if self.pool is None:
            return [], 0
        vec = await get_embedding_cached(query)
        if vec is None:
            logger.warning("BlendRetriever: embedding unavailable, no fill candidates")
            return [], 0
        vec_text = vec_to_pgvector_text(vec)
        async with self.pool.acquire() as conn:
            desc_rows = await conn.fetch(DESC_SQL, vec_text, factoryId, businessType)
            try:
                ex_rows = await conn.fetch(EXAMPLE_SQL, vec_text)
            except Exception as ex:  # noqa: BLE001
                if "does not exist" not in str(ex):
                    raise
                if not _missing_table_warned:
                    logger.warning("BlendRetriever: ai_intent_examples 不存在 (迁移未跑?), 只用描述向量")
                    _missing_table_warned = True
                ex_rows = []
        desc_rows = filter_runtime_rows(desc_rows)
        desc_by_code = {str(r["intent_code"]): r for r in desc_rows}
        ex_scores = {}
        for r in ex_rows:
            code = canonical_code(r.get("intent_code"))
            if code and not code in ex_scores:
                ex_scores[code] = float(r["similarity"])
        meta = desc_by_code
        scores = blend_scores({str(r["intent_code"]): (None if r["similarity"] is None else float(r["similarity"]))
                               for r in desc_rows}, ex_scores, self.blend)
        ranked = sorted(scores.items(), key=lambda kv: -kv[1])
        limit = top_k or self.top_k
        if ranking_trace is not None:
            ranking_trace["beforeEligibilityCodes"] = [code for code, _ in ranked]
        window_count = 0
        pool_limit = limit
        if eligible_codes is not None:
            if refill_to is not None:
                # The original window gets first claim on output slots. Fill only its shortfall.
                window_count = sum(code in eligible_codes for code, _ in ranked[:limit])
                pool_limit = min(limit, max(window_count, refill_to))
            ranked = [item for item in ranked if item[0] in eligible_codes]
        pool = ranked[:pool_limit]
        if ranking_trace is not None:
            ranking_trace.update({
                "eligibleCount": len(ranked),
                "limit": limit,
                "poolCodes": [code for code, _ in pool],
            })
        return [
            CandidateIntentDto(
                intentCode=c, intentName=meta[c]["intent_name"], intentCategory=meta[c].get("intent_category"),
                confidence=round(s, 4), matchMethod=MatchMethod.SEMANTIC, description=meta[c].get("description"),
            )
            for c, s in pool
        ], window_count


__all__ = ["BlendRetriever", "blend_scores"]
