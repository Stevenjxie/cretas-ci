"""Run the main BlendRetriever for synthetic F006 questions on a verified read-only pool."""
import asyncio
import hashlib
import json
import os
import sys
from pathlib import Path

from ai.db import filter_intents_for_request, filter_rows_by_rw_mode
from ai.embedding import close_channel, get_embedding_cached
from ai.matcher import candidates
from student_scenarios import query_rows


class ReadOnlySnapshot:
    """The two queries used by BlendRetriever, executed using server-local psql."""

    def acquire(self):
        return self

    async def __aenter__(self):
        return self

    async def __aexit__(self, *_):
        return False

    async def fetch(self, sql, vector, *scope):
        if (sql, scope) not in ((candidates.DESC_SQL, ("F006", "FACTORY")), (candidates.EXAMPLE_SQL, ())):
            raise ValueError("Unexpected recall query or factory")
        values = json.loads(vector)
        if not values or any(type(value) not in {int, float} for value in values):
            raise ValueError("Invalid query embedding")
        if not all(-1 <= value <= 1 for value in values):
            raise ValueError("Query embedding values are out of range")
        literal = "'" + json.dumps(values, separators=(",", ":")) + "'"
        query = sql.replace("$1", literal).replace("$2", "'F006'").replace("$3", "'FACTORY'")
        return query_rows("cretas_prod_db", "SELECT row_to_json(r) FROM (" + query + ") r;")


async def recall(rows):
    if len(rows) > 8:
        raise ValueError("Bound F006 recall batches to eight synthetic questions")
    info = query_rows("cretas_prod_db", """
        SELECT row_to_json(c) FROM (
            SELECT factory_id,business_type,intent_code,sensitivity_level,required_permission,
                   is_active,deleted_at,config_version
            FROM public.ai_intent_configs WHERE factory_id IS NULL OR factory_id = 'F006'
        ) c;
    """)
    visible = filter_rows_by_rw_mode(filter_intents_for_request(info, "F006", "FACTORY"), "READ", [])
    allowed = {row["intent_code"] for row in visible}
    if not allowed:
        raise RuntimeError("F006 read-only catalog is empty")
    retriever = candidates.BlendRetriever(ReadOnlySnapshot())
    output = {}
    try:
        for row in rows:
            question = row["utterance"]
            if not await asyncio.wait_for(get_embedding_cached(question), timeout=10):
                raise RuntimeError("F006 query embedding is unavailable")
            match = await asyncio.wait_for(retriever.match(question, "F006", "FACTORY", top_k=20), timeout=35)
            output[row["id"]] = [option.intentCode for option in match if option.intentCode in allowed]
    finally:
        await close_channel()
    return {
        "factory": "F006", "catalog_size": len(allowed),
        "catalog": hashlib.sha256(json.dumps(sorted(allowed)).encode()).hexdigest(),
        "catalog_version": max((row["config_version"] or 0) for row in visible),
        "candidates": output,
        "retriever_sha256": hashlib.sha256(Path(candidates.__file__).read_bytes()).hexdigest(),
    }


if __name__ == "__main__":
    if os.environ.get("STUDENT_R2_SYNTHETIC_RECALL") != "F006":
        raise SystemExit("Set STUDENT_R2_SYNTHETIC_RECALL=F006 for this read-only offline job")
    print(json.dumps(asyncio.run(recall(json.load(sys.stdin)))))
