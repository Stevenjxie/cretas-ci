"""Transaction-local scope for the B657 paths outside the SmartBI pool."""
import logging
from contextlib import contextmanager
from contextvars import ContextVar

from sqlalchemy import text

from smartbi import tenant_ctx as ctx

_maintenance = ContextVar("tracking_sync_maintenance", default=False)
_logger = logging.getLogger(__name__)


@contextmanager
def tracking_sync_maintenance():
    """Trusted offline caller only. Never infer maintenance from an empty header."""
    if ctx.get_factory_id() is not None:
        raise ctx.TenantContextMissingError("Maintenance cannot override a request")
    _logger.info("Enter offline data_sync and efficiency tracking maintenance")
    token = _maintenance.set(True)
    try:
        yield
    finally:
        _maintenance.reset(token)


def require_factory(factory_id):
    current = ctx.get_factory_id()
    platform = current == ctx.PLATFORM_FACTORY and ctx.get_cross_tenant_reason()
    if not ctx.is_real_factory(factory_id) or (
        current is not None and current != factory_id and not platform
    ):
        raise ctx.TenantContextMissingError("A matching factory is required")
    return factory_id


def require_sync_target(factory_id):
    # A batch can iterate factories, but each replacement remains single-tenant.
    require_factory(factory_id)
    if ctx.get_factory_id() is None and not _maintenance.get():
        raise ctx.TenantContextMissingError("Sync requires a caller or maintenance scope")


def bind_factory(executor, factory_id):
    executor.execute(text(
        "SELECT set_config('app.factory_id', :scope, true), "
        "set_config('app.smartbi_platform_scope', :platform, true)"
    ), {"scope": require_factory(factory_id), "platform": "off"})


def tracking_factory():
    """Only the explicit offline maintenance scope can see all factories."""
    if ctx.get_factory_id() is None and _maintenance.get():
        return None
    return require_factory(ctx.get_factory_id())


def bind_tracking(executor):
    factory = tracking_factory()
    if factory is None:
        executor.execute(text(
            "SELECT set_config('app.factory_id', :scope, true), "
            "set_config('app.smartbi_platform_scope', :platform, true)"
        ), {"scope": ctx.PLATFORM_SCOPE, "platform": "on"})
    else:
        bind_factory(executor, factory)


def report_connection():
    from smartbi.database.connection import cretas_engine
    if cretas_engine is None:
        return None
    try:
        return cretas_engine.raw_connection()
    except Exception as exc:
        _logger.warning("Report pool unavailable (%s)", type(exc).__name__)
        return None


def bind_report(cursor, factory_id):
    cursor.execute(
        "SELECT set_config('app.factory_id', %s, true), "
        "set_config('app.smartbi_platform_scope', 'off', true)",
        (require_factory(factory_id),),
    )
