"""Database access for the platform-only telemetry GET endpoints."""
from __future__ import annotations

from contextlib import asynccontextmanager
from typing import AsyncContextManager, Callable

from asyncpg import Connection
from fastapi import Depends, HTTPException, Request
from typing_extensions import Annotated

from common.tenant_identity import require_platform_role
from smartbi.config import get_pg_pool
from smartbi.tenant_ctx import PLATFORM_SCOPE


@asynccontextmanager
async def _read_connection():
    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(500, "PG pool unavailable")
    async with pool.acquire() as conn, conn.transaction(readonly=True):
        # Limit the platform scope to this authorized read transaction.
        await conn.execute(
            "SELECT set_config('app.factory_id', $1, true), set_config('app.smartbi_platform_scope', 'on', true)",
            PLATFORM_SCOPE,
        )
        yield conn


def _authorized_reader(
    request: Request,
    _platform: Annotated[None, Depends(require_platform_role)],
) -> Callable[[], AsyncContextManager[Connection]]:
    if not getattr(request.state, "verified_platform_actor", False):
        raise HTTPException(403, "Verified platform administrator required")
    return _read_connection


PlatformTelemetryReader = Annotated[
    Callable[[], AsyncContextManager[Connection]], Depends(_authorized_reader)
]
