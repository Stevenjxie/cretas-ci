"""Database access for the platform-only telemetry GET endpoints."""
from __future__ import annotations

from contextlib import asynccontextmanager
from typing import AsyncContextManager, Callable

from asyncpg import Connection
from fastapi import Depends, HTTPException
from typing_extensions import Annotated

from common.tenant_identity import require_platform_role
from smartbi.config import get_pg_pool


@asynccontextmanager
async def _read_connection():
    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(500, "PG pool unavailable")
    async with pool.acquire() as conn, conn.transaction(readonly=True):
        # The telemetry SELECT policies allow platform-wide reads in an empty
        # scope. Keep the setting local to this authorized read transaction.
        await conn.execute("SELECT set_config('app.factory_id', '', true)")
        yield conn


def _authorized_reader(
    _platform: Annotated[None, Depends(require_platform_role)],
) -> Callable[[], AsyncContextManager[Connection]]:
    return _read_connection


PlatformTelemetryReader = Annotated[
    Callable[[], AsyncContextManager[Connection]], Depends(_authorized_reader)
]
