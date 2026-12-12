"""Rate-limit key for the Python service (B696).

Internal Java→Python calls are exempt from the per-IP limit, but only when the
X-Internal-Secret header carries the real INTERNAL_API_SECRET. Before B696 the
mere presence of the header exempted a request, so any outside client going
through the public gateway could send ``X-Internal-Secret: anything`` and skip
rate limiting. An empty or unset secret exempts nobody.
"""
from __future__ import annotations

import os
import secrets

from slowapi.util import get_remote_address
from starlette.requests import Request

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
    return get_remote_address(request)
