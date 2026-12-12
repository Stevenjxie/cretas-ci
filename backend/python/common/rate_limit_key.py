"""Rate-limit key for the Python service (B696).

Internal Java→Python calls are exempt from the per-IP limit, but only when the
X-Internal-Secret header carries the real INTERNAL_API_SECRET. Before B696 the
mere presence of the header picked the exempt key, so any outside client going
through the public gateway could send ``X-Internal-Secret: anything`` and get it.
An empty or unset secret exempts nobody.
"""
from __future__ import annotations

import os
import secrets

from slowapi.middleware import SlowAPIMiddleware
from slowapi.util import get_remote_address
from starlette.middleware.base import RequestResponseEndpoint
from starlette.requests import Request
from starlette.responses import Response

INTERNAL_EXEMPT_KEY = "internal-exempt"


def is_real_internal_call(request: Request) -> bool:
    expected = os.environ.get("INTERNAL_API_SECRET") or ""
    presented = request.headers.get("X-Internal-Secret") or ""
    if not expected or not presented:
        return False
    return secrets.compare_digest(presented.encode("utf-8"), expected.encode("utf-8"))


def rate_limit_key(request: Request) -> str:
    if is_real_internal_call(request):
        return INTERNAL_EXEMPT_KEY
    # Uvicorn resolves the client address only for trusted proxy peers. The
    # edge replaces XFF with the peer IP and direct loopback retains its own IP.
    # Reading XFF (or X-Real-IP) here would bypass Uvicorn’s peer trust policy.
    return get_remote_address(request)


class InternalAwareRateLimitMiddleware(SlowAPIMiddleware):
    async def dispatch(self, request: Request, call_next: RequestResponseEndpoint) -> Response:
        if is_real_internal_call(request):
            return await call_next(request)
        return await super().dispatch(request, call_next)
