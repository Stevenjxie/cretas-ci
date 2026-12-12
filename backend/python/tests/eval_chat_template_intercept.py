"""Opt-in F006 synthetic Ask A/B, with real DashScope inference and no business database.

Run from backend/python: python -m tests.eval_chat_template_intercept <ref>
Set LLM_ALIYUN_A_API_KEY or LLM_ALIYUN_C_API_KEY in the local process.
"""
import asyncio
import json
import math
import os
import statistics
import subprocess
import sys
from pathlib import Path
from time import perf_counter

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from aliyun_switch import require_aliyun_script  # noqa: E402

if __name__ == "__main__":
    require_aliyun_script()

import httpx
import pytest
from fastapi import FastAPI

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "smartbi"))

from auth_middleware import JWTAuthMiddleware
from common import llm_router, llm_metrics
from smartbi.api import chat
from smartbi.services import row_level_qa
from smartbi.services.upload_aggregate_cache import get_cache
from tests.analysis_cache_fixtures import MemoryCache, configured_price_grant
from tests.test_chart_insight_answer_cache import SECRET, headers
from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r4 import FakeConn, _Pool, _parse_sse


MODEL = "deepseek-v4.1-flash-1017"
PRODUCTS = ("酱牛肉", "五香豆干", "盐焗鸡")
METRICS = ("销售额万元", "销量件", "毛利万元")
ROWS = [
    dict(zip(("日期", "产品", "规格", *METRICS), values))
    for values in [
        ("2026-08", PRODUCTS[0], "500g", 61.9, 120, 10),
        ("2026-09", PRODUCTS[0], "500g", 100, 180, 16),
        ("2026-08", PRODUCTS[1], "200g", 30, 412, 10),
        ("2026-09", PRODUCTS[1], "200g", 40, 588, 12),
        ("2026-08", PRODUCTS[2], "400g", 40, 180, 20),
        ("2026-09", PRODUCTS[2], "400g", 53.1, 220, 25),
    ]
]
CASES = [
    ("销售额最高的产品是什么？", "酱牛肉", "161.9"),
    ("销售额最低的产品及金额？", "五香豆干", "70"),
    ("销量最高的产品及销量？", "五香豆干", "1000"),
    ("销量最低的产品及销量？", "酱牛肉", "300"),
    ("毛利最高的产品及毛利？", "盐焗鸡", "45"),
    ("毛利最低的产品及毛利？", "五香豆干", "22"),
    ("按销售额给我前两名产品及各自金额。", "酱牛肉", "161.9", "盐焗鸡", "93.1"),
    ("按销量给我前两名产品及各自件数。", "五香豆干", "1000", "盐焗鸡", "400"),
    ("按毛利给我前两名产品及各自毛利。", "盐焗鸡", "45", "酱牛肉", "26"),
    ("销量前三的产品依次是谁？", "五香豆干", "盐焗鸡", "酱牛肉"),
    ("酱牛肉的销售额占全部产品销售额的百分之几？", "49.8"),
    ("五香豆干的销量占全部产品销量的百分之几？", "58.8"),
    ("盐焗鸡的毛利占全部产品毛利的百分之几？", "48.3"),
    ("销售额按月变化如何？列出两个月的金额。", "131.9", "193.1"),
    ("销量按月变化如何？列出两个月的件数。", "712", "988"),
    ("毛利按月变化如何？列出两个月的金额。", "40", "53"),
    ("所有产品合计销售额多少万元？", "325"),
    ("所有产品合计销量多少件？", "1700"),
    ("所有产品合计毛利多少万元？", "93"),
    ("盐焗鸡两个月的销售额合计多少万元？", "93.1"),
]
OLD = {
    "top_n_by_dim": {"primary_dim": "规格", "measure": "销量件"},
    "category_distribution": {"primary_dim": "规格", "measure": "销量件"},
    "monthly_trend": {"series": [{"period": "2026-08", "total": 712}, {"period": "2026-09", "total": 988}]},
}


async def run(ref):
    require_aliyun_script()
    if ref != "WORKTREE":
        source = subprocess.check_output(["git", "show", f"{ref}:backend/python/smartbi/api/chat.py"])
        exec(compile(source, f"{ref}:chat.py", "exec"), chat.__dict__)
    account = next((f"aliyun_{letter}_vl" for letter in ("a", "c")
                    if os.getenv(f"LLM_ALIYUN_{letter.upper()}_API_KEY")), None)
    if account is None:
        raise SystemExit("No local Qwen evaluation credential")
    observations = []

    def record(input_tokens, output_tokens):
        observations.append((input_tokens, output_tokens))

    def usage(_slot, _account, _model, body):
        tokens = body.get("usage") or {}
        record(tokens.get("prompt_tokens", 0), tokens.get("completion_tokens", 0))

    async def pool():
        return _Pool(Conn({71: (ROWS, fields(ROWS))}, []))

    async def materialized(_pool, upload, factory_id):
        assert (upload, factory_id) == (71, "F006")
        return [
            {"code": code, "data": data, "insight_text": insight}
            for (code, data), insight in zip(OLD.items(), (
                "五香豆干销量最多。", "销量分布以规格统计。", "8月销量712件，9月销量988件。"
            ))
        ]

    async def nothing(*_args, **_kwargs):
        return None

    async def no_vectors(*_args, **_kwargs):
        return []

    async def synthetic_settings(factory):
        assert factory == "F006"
        return {}

    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chat.router, prefix="/api/chat")
    results = []
    started = 0.0
    first_chunk_ms = None

    async def observe_app(scope, receive, send):
        async def observe_send(message):
            nonlocal first_chunk_ms
            if first_chunk_ms is None and message["type"] == "http.response.body":
                events = _parse_sse(message.get("body", b"").decode())
                if any(kind == "chunk" and isinstance(value, str) and value.strip() for kind, value in events):
                    first_chunk_ms = round((perf_counter() - started) * 1000)
            await send(message)

        await app(scope, receive, observe_send)

    with pytest.MonkeyPatch.context() as patch:
        patch.setattr(llm_router, "_build_chain", lambda _slot: [(account, MODEL)])
        patch.setattr("common.factory_secrecy._read", synthetic_settings)
        patch.setattr("common.llm_client._protected_names_for_egress", no_vectors)
        patch.setattr(llm_router, "_log_cache_and_record_budget", usage)
        patch.setattr(llm_metrics, "record_stream_usage",
                      lambda _account, _model, inp, out, _total: record(inp, out))
        patch.setattr(chat, "can_view_insight_prices", configured_price_grant)
        patch.setattr(chat, "_capture_qa_distillation", nothing)
        patch.setattr(chat, "_log_template_hit_safe", nothing)
        patch.setattr("smartbi.config.get_pg_pool", pool)
        patch.setattr("smartbi.services.llm_fallback_logger.log_fallback", nothing)
        patch.setattr("smartbi.services.template_rag.cosine_topk", no_vectors)
        patch.setattr("smartbi.services.materialized_analytics.persistence.load_materialization_results", materialized)
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=observe_app), base_url="http://test") as client:
            for question, *expected in CASES:
                row_level_qa._PLAN_CACHE.clear()
                get_cache().clear()
                cache = MemoryCache()
                patch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
                first_chunk_ms = None
                started, before = perf_counter(), len(observations)
                response = await client.post("/api/chat/general-analysis-stream",
                                             json={"query": question, "sheet_id": "71"},
                                             headers=headers("F006", stream=True))
                events = _parse_sse(response.text)
                done = next((d for k, d in events if k == "done"), {})
                answer = done.get("answer", "")
                normalized = answer.replace(",", "")
                positions = [normalized.find(value) for value in expected]
                score = (done.get("success") and not done.get("incomplete")
                         and min(positions) >= 0 and positions == sorted(positions))
                result = dict(question=question, expected=expected, screen_pass=bool(score), answer=answer,
                              reason=done.get("incompleteReason"), source=done.get("source"), events=[k for k, _ in events],
                              first_chunk_ms=first_chunk_ms,
                              ms=round((perf_counter() - started) * 1000), usage=observations[before:])
                results.append(result)
                print(json.dumps(result, ensure_ascii=False), flush=True)
                # Leave room for the next request, including one answer and two planner calls.
                if sum(i * 0.8 + o * 2.7 for i, o in observations) > 250_000:
                    raise SystemExit("Stopped at the per-arm evaluation cost cap")
    delays = sorted(row["ms"] for row in results)
    first_delays = sorted(row["first_chunk_ms"] for row in results if row["first_chunk_ms"] is not None)
    print(json.dumps(dict(ref=ref, model=MODEL, n=len(results), screened=sum(row["screen_pass"] for row in results),
                          p50_ms=statistics.median(delays), p95_ms=delays[math.ceil(0.95 * len(delays)) - 1],
                          first_chunk_n=len(first_delays),
                          first_chunk_p50_ms=statistics.median(first_delays) if first_delays else None,
                          first_chunk_p95_ms=first_delays[math.ceil(0.95 * len(first_delays)) - 1] if first_delays else None,
                          tokens_in=sum(i for i, _ in observations), tokens_out=sum(o for _, o in observations),
                          list_price_cny=sum(i * 0.8 + o * 2.7 for i, o in observations) / 1_000_000)))
    if not observations or not any(i for i, _ in observations):
        raise SystemExit("No Qwen token usage was recorded")


class Conn(FakeConn):
    async def fetchrow(self, sql, *args):
        if "payload" in sql:
            return None
        if "COUNT(*) AS total" in sql:
            return {"total": len(ROWS)}
        return await super().fetchrow(sql, *args)


if __name__ == "__main__":
    asyncio.run(run(sys.argv[1]))
