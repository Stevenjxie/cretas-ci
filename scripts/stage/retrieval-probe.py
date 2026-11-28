"""Exercise the production retrieval protocols with synthetic text and safe output."""

import asyncio
import json
import logging
import math
import os
import sys


async def embedding_probe():
    try:
        import grpc
        from ai.embedding import BGE_QUERY_PREFIX
        from grpc_stubs.embedding import embedding_pb2, embedding_pb2_grpc
    except ImportError:
        return {"status": "unmeasured", "issue": "embedding_client_import"}
    try:
        async with grpc.aio.insecure_channel(os.environ["AI_EMBEDDING_GRPC_ENDPOINT"]) as channel:
            stub = embedding_pb2_grpc.EmbeddingServiceStub(channel)
            reply = await stub.Encode(
                embedding_pb2.EncodeRequest(text=BGE_QUERY_PREFIX + "库存查询"),
                timeout=5,
            )
        if reply.success and len(reply.embedding) == 768 and all(map(math.isfinite, reply.embedding)) and any(reply.embedding):
            return {"status": "ready", "dimensions": len(reply.embedding)}
        return {"status": "missing", "issue": "invalid_embedding_response"}
    except grpc.RpcError as error:
        return {"status": "missing", "issue": "embedding_" + error.code().name.lower()}


async def rerank_probe():
    missing = [name for name in ("AI_RERANK_URL", "AI_RERANK_KEY") if not os.environ.get(name)]
    if missing:
        return {"status": "missing", "issue": "rerank_environment", "missingEnvironment": missing}
    try:
        from ai.matcher.rerank import RerankClient
    except ImportError:
        return {"status": "unmeasured", "issue": "rerank_client_import"}
    client = RerankClient(os.environ["AI_RERANK_URL"], os.environ["AI_RERANK_KEY"],
                          float(os.environ["AI_RERANK_TIMEOUT_MS"]) / 1000)
    scores = await client.scores("库存查询", ["查询库存汇总", "查看考勤记录"])
    if scores is None or len(scores) != 2 or not all(map(math.isfinite, scores)):
        return {"status": "missing", "issue": "rerank_scoring_failed"}
    return {"status": "ready", "scoredDocuments": len(scores)}


async def probe():
    names = ("embedding", "rerank")
    results = await asyncio.gather(embedding_probe(), rerank_probe(), return_exceptions=True)
    return {
        name: {"status": "unmeasured", "issue": type(result).__name__}
        if isinstance(result, Exception) else result
        for name, result in zip(names, results)
    }


if __name__ == "__main__":
    sys.path.insert(0, os.getcwd())
    logging.disable(logging.CRITICAL)
    print(json.dumps(asyncio.run(probe())))
