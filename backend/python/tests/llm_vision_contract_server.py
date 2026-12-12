"""Loopback fixture for PythonLLMClientFastApiVisionContractTest."""
import json
import os
import socket
import sys
from pathlib import Path

import httpx
import uvicorn
from fastapi import FastAPI, Request

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from auth_middleware import JWTAuthMiddleware
from common import llm_client, llm_router
from common.process_secret_sql import PROTECTED_NAMES_SQL
from llm.api.endpoints import router
from smartbi import config

seen = {"requests": 0, "middleware_factories": [], "factories": [], "provider_calls": 0}


class ProtectedNamesConnection:
    async def __aenter__(self):
        return self

    async def __aexit__(self, *_exc):
        pass

    async def fetch(self, sql, *args):
        assert sql == PROTECTED_NAMES_SQL and len(args) == 1
        seen["factories"].append(args[0])
        return [{"name": "机密测试产品"}]


class ProtectedNamesPool:
    def acquire(self):
        return ProtectedNamesConnection()


async def pool():
    return ProtectedNamesPool()


async def enabled(_factory_id):
    return True


def model(request):
    assert "机密测试产品" not in request.content.decode()
    assert "image_url" in json.loads(request.content)["messages"][0]["content"][0]["type"]
    seen["provider_calls"] += 1
    return httpx.Response(200, json={"choices": [{"message": {"content": "contract-ok"}}]})


config.get_cretas_pool = pool
llm_client._process_secret_clause_needed = enabled
llm_client._egress_redaction_on = enabled
llm_router._provider_config = lambda _account: ("https://vision.invalid/v1", "offline-stub")
llm_router._refuse_reason = lambda *_args: None
provider = llm_client._RedactingLLMClient(httpx.AsyncClient(transport=httpx.MockTransport(model)))
llm_router._client_for = lambda _account: provider
os.environ["LLM_ALIYUN_ENABLED"] = "1"  # isolated subprocess with MockTransport
for slot in (llm_router.SLOT.VL, llm_router.SLOT.WAREHOUSE_VL):
    llm_router.SLOT_MODELS[slot] = [("aliyun_a", "offline-vision-model")]

app = FastAPI()


@app.middleware("http")
async def count_vision(request: Request, call_next):
    if request.url.path == "/api/llm/vision":
        seen["requests"] += 1
        seen["middleware_factories"].append(getattr(request.state, "factory_id", None))
    return await call_next(request)


@app.get("/health")
async def status():
    return seen


app.add_middleware(JWTAuthMiddleware, jwt_secret="", enabled=True)
app.include_router(router, prefix="/api/llm")

if __name__ == "__main__":
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        Path(sys.argv[1]).write_text(str(listener.getsockname()[1]), encoding="ascii")
        uvicorn.Server(uvicorn.Config(app, log_level="warning")).run(sockets=[listener])
