"""Tenant isolation context — propagates factory_id into asyncpg sessions.

The request or a trusted job supplies a factory via ContextVar. Pool checkout
sets the session GUC for each borrower. An explicit cross_tenant_scope can
select platform scope, and a real factory always takes precedence.
"""
from __future__ import annotations

import contextvars
import logging
from contextlib import contextmanager
from typing import Optional

logger = logging.getLogger(__name__)

# Ambient per-task context — set by middleware, read by pool setup callback.
current_factory_id: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar(
    "smartbi_current_factory_id", default=None
)

INTERNAL_SENTINEL = "__internal__"


def set_factory_id(factory_id: Optional[str]):
    """Set factory_id for the current async task.

    Returns a Token that callers can pass to reset_factory_id() on unwind.
    Non-None, non-empty strings are accepted. None / empty → INTERNAL_SENTINEL.
    """
    if factory_id is None or (isinstance(factory_id, str) and not factory_id.strip()):
        return current_factory_id.set(INTERNAL_SENTINEL)
    return current_factory_id.set(factory_id)


def get_factory_id() -> Optional[str]:
    """Returns the factory_id for this task, or None if not set."""
    return current_factory_id.get()


def reset_factory_id(token):
    """Reset factory_id to its previous value (for middleware unwind)."""
    current_factory_id.reset(token)


PLATFORM_FACTORY = "PLATFORM"
PLATFORM_SCOPE = "__platform__"

_cross_tenant_reason: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar(
    "smartbi_cross_tenant_reason", default=None
)


class TenantContextMissingError(RuntimeError):
    """A SmartBI DB connection was requested without a factory context."""


def is_real_factory(factory_id: Optional[str]) -> bool:
    """True only for an actual tenant id (not None/empty/__internal__/PLATFORM)."""
    if not isinstance(factory_id, str):
        return False
    value = factory_id.strip()
    return bool(value) and value.lower() not in (INTERNAL_SENTINEL, PLATFORM_SCOPE, PLATFORM_FACTORY.lower())


@contextmanager
def cross_tenant_scope(reason: str):
    """Explicitly allow DB work without a factory context (app.factory_id = '__platform__').

    Use only for work that is legitimately not tied to one factory (platform
    admin requests, health checks, DDL). ``reason`` is mandatory and logged.
    """
    text = (reason or "").strip()
    if not text:
        raise ValueError("cross_tenant_scope requires a non-empty reason")
    token = _cross_tenant_reason.set(text)
    logger.info("cross_tenant_scope enter: %s", text)
    try:
        yield
    finally:
        _cross_tenant_reason.reset(token)


def get_cross_tenant_reason() -> Optional[str]:
    return _cross_tenant_reason.get()


def resolve_sqlalchemy_tenant() -> str:
    """Value for app.factory_id on a SQLAlchemy checkout, or raise."""
    fid = get_factory_id()
    if is_real_factory(fid):
        return fid  # same value the asyncpg pool applies
    reason = get_cross_tenant_reason()
    if reason:
        return PLATFORM_SCOPE
    raise TenantContextMissingError(
        f"SmartBI DB connection requested without a factory context (context={fid!r}); "
        "run legitimate cross-factory work inside smartbi.tenant_ctx.cross_tenant_scope(reason)"
    )


async def set_pg_connection_tenant(conn):
    """Apply current_factory_id to a freshly-borrowed asyncpg connection.

    Registered as asyncpg.create_pool(setup=...). Called every time a
    connection is checked out. If no factory is set in the task, INTERNAL
    sentinel is applied (queries will return 0 rows on RLS-protected tables,
    which is the safe default).
    """
    fid = get_factory_id()
    if not is_real_factory(fid):
        fid = PLATFORM_SCOPE if get_cross_tenant_reason() else INTERNAL_SENTINEL
    # SET LOCAL requires a transaction; pool.setup runs outside transaction,
    # so use session-scoped SET here. Connection returns to pool uses setup
    # again next time, overwriting this value — so no cross-tenant leak.
    await conn.execute(
        "SELECT set_config('app.factory_id', $1, false), set_config('app.smartbi_platform_scope', $2, false)",
        fid, "on" if fid == PLATFORM_SCOPE else "off",
    )
