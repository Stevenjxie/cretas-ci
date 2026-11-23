"""Verified tenant policy for factory template narratives."""
import logging

from smartbi.config import get_cretas_pool
from smartbi_compat.tenant import TenantType, get_tenant_type

from .schema import Domain

logger = logging.getLogger(__name__)
TEMPLATE_SCHEMA_VERSION = 2


async def materialization_tenant_type(factory_id: str) -> TenantType | None:
    try:
        pool = await get_cretas_pool()
        if pool is None:
            return None
        async with pool.acquire() as conn:
            return await get_tenant_type(factory_id, conn)
    except Exception as exc:
        logger.warning("Template tenant type unavailable for %s: %s", factory_id, type(exc).__name__)
        return None


def template_schema_version(tenant_type: TenantType | None) -> int:
    return TEMPLATE_SCHEMA_VERSION if tenant_type and tenant_type.is_factory_tenant else 1


def is_current_factory_narrative(domain: str | None, schema_version: int | None) -> bool:
    return domain == Domain.UNKNOWN.value and (schema_version or 0) >= TEMPLATE_SCHEMA_VERSION
