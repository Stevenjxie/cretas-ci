"""B696: verify the key and enforce the internal-call exemption in main.app."""
from __future__ import annotations

import ast
import asyncio
import json
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient
from starlette.requests import Request
from uvicorn.middleware.proxy_headers import ProxyHeadersMiddleware

from common.rate_limit_key import INTERNAL_EXEMPT_KEY, rate_limit_key

PYTHON_ROOT = Path(__file__).resolve().parents[1]
REAL_SECRET = "s3cret-from-env-0123456789"


def _request(headers: dict[str, str], client_ip: str = "203.0.113.7") -> Request:
    raw = [(k.lower().encode("latin-1"), v.encode("latin-1")) for k, v in headers.items()]
    scope = {
        "type": "http",
        "method": "GET",
        "path": "/api/smartbi/anything",
        "headers": raw,
        "client": (client_ip, 51234),
        "query_string": b"",
    }
    return Request(scope)


@pytest.fixture(autouse=True)
def _secret(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("INTERNAL_API_SECRET", REAL_SECRET)


def test_real_secret_is_exempt() -> None:
    assert rate_limit_key(_request({"X-Internal-Secret": REAL_SECRET})) == INTERNAL_EXEMPT_KEY


@pytest.mark.parametrize(
    "forged", ["anything", "x", REAL_SECRET + "x", REAL_SECRET[:-1], " ", "é" + REAL_SECRET[1:]]
)
def test_forged_header_is_limited_per_ip(forged: str) -> None:
    assert rate_limit_key(_request({"X-Internal-Secret": forged})) == "203.0.113.7"


def test_no_header_is_limited_per_ip() -> None:
    assert rate_limit_key(_request({})) == "203.0.113.7"


def test_unset_secret_exempts_nobody(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("INTERNAL_API_SECRET", "")
    assert rate_limit_key(_request({"X-Internal-Secret": ""})) == "203.0.113.7"
    assert rate_limit_key(_request({"X-Internal-Secret": "anything"})) == "203.0.113.7"
    monkeypatch.delenv("INTERNAL_API_SECRET")
    assert rate_limit_key(_request({"X-Internal-Secret": "anything"})) == "203.0.113.7"


def test_main_limiter_uses_the_checked_key() -> None:
    """Wiring: main.py's Limiter must take its key from common.rate_limit_key,
    and main.py must not define its own header-presence key again."""
    tree = ast.parse((PYTHON_ROOT / "main.py").read_text(encoding="utf-8"))
    imported = {
        (node.module, alias.name, alias.asname)
        for node in ast.walk(tree)
        if isinstance(node, ast.ImportFrom)
        for alias in node.names
    }
    assert ("common.rate_limit_key", "rate_limit_key", "_rate_limit_key") in imported
    local_defs = {n.name for n in ast.walk(tree) if isinstance(n, ast.FunctionDef)}
    assert "_rate_limit_key" not in local_defs
    limiter_keys = [
        kw.value.id
        for node in ast.walk(tree)
        if isinstance(node, ast.Call) and getattr(node.func, "id", None) == "Limiter"
        for kw in node.keywords
        if kw.arg == "key_func" and isinstance(kw.value, ast.Name)
    ]
    assert limiter_keys == ["_rate_limit_key"]


@pytest.mark.parametrize("secret", [None, "wrong-secret", REAL_SECRET], ids=["missing", "wrong", "matching"])
def test_main_app_enforces_default_limit(secret: str | None) -> None:
    from main import app

    headers = {} if secret is None else {"X-Internal-Secret": secret}
    client = TestClient(app)
    app.state.limiter.reset()
    try:
        # GET / is a real, public route with no database or external service calls.
        # Use the same client and route for each of the 60 allowed requests and the 61st.
        statuses = [client.get("/", headers=headers).status_code for _ in range(61)]
        assert statuses == [200] * 60 + [200 if secret == REAL_SECRET else 429]
    finally:
        client.close()
        app.state.limiter.reset()


@pytest.mark.asyncio
async def test_main_app_uses_uvicorn_trusted_proxy_address() -> None:
    from main import app

    proxy = ProxyHeadersMiddleware(app, trusted_hosts="127.0.0.1")
    transport = httpx.ASGITransport(app=proxy, client=("127.0.0.1", 51234))
    app.state.limiter.reset()
    try:
        async with httpx.AsyncClient(transport=transport, base_url="http://localhost") as client:
            first = {"X-Forwarded-For": "203.0.113.7"}
            second = {"X-Forwarded-For": "203.0.113.8"}
            for _ in range(60):
                assert (await client.get("/", headers=first)).status_code == 200
            assert (await client.get("/", headers=first)).status_code == 429
            assert (await client.get("/", headers=second)).status_code == 200
            assert (await client.get("/")).status_code == 200  # Direct Java/localhost bucket.
            assert (await client.get("/", headers={**first, "X-Internal-Secret": REAL_SECRET})).status_code == 200

        untrusted = httpx.ASGITransport(app=proxy, client=("203.0.113.7", 51234))
        async with httpx.AsyncClient(transport=untrusted, base_url="http://localhost") as client:
            assert (await client.get("/", headers=second)).status_code == 429
    finally:
        app.state.limiter.reset()


@pytest.mark.asyncio
async def test_main_app_limiter_passes_sse_chunks_as_they_arrive(monkeypatch) -> None:
    from llm.api import endpoints
    from main import app

    first_chunk_delivered = asyncio.Event()

    # The existing model-name middleware preserves JSON completions verbatim.
    events = [{"type": "delta", "content": '{"ok":'}, {"type": "delta", "content": "true}"}]

    async def stream(*args, **kwargs):
        yield events[0]
        await first_chunk_delivered.wait()
        yield events[1]

    monkeypatch.setattr(endpoints, "call_chain_stream", stream)
    payload = json.dumps({"messages": [{"role": "user", "content": "test"}]}).encode()
    scope = {
        "type": "http",
        "asgi": {"version": "3.0", "spec_version": "2.4"},
        "http_version": "1.1",
        "method": "POST",
        "scheme": "http",
        "path": "/api/llm/chat-stream",
        "query_string": b"",
        "headers": [(b"content-type", b"application/json")],
        "client": ("203.0.113.7", 51234),
        "server": ("localhost", 80),
    }
    request_delivered = asyncio.Event()
    messages = []

    async def receive():
        if not request_delivered.is_set():
            request_delivered.set()
            return {"type": "http.request", "body": payload}
        await asyncio.Future()

    first, second = (f"data: {json.dumps(event)}\n\n".encode() for event in events)

    async def send(message):
        messages.append(message)
        if message.get("body") == first:
            assert message["more_body"] is True
            first_chunk_delivered.set()

    app.state.limiter.reset()
    try:
        await asyncio.wait_for(app(scope, receive, send), timeout=5)
        assert messages[0]["status"] == 200
        assert (b"content-type", b"text/event-stream; charset=utf-8") in messages[0]["headers"]
        chunks = [message["body"] for message in messages[1:] if message.get("body")]
        assert chunks == [first, second, b"data: [DONE]\n\n"]
    finally:
        app.state.limiter.reset()
