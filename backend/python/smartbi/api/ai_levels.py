"""Platform catalog and authenticated factory-level settings API."""
import re

from fastapi import APIRouter, HTTPException, Request

from common.tenant_identity import is_platform_caller, require_platform_role, require_same_factory
from smartbi.config import get_cretas_pool, get_pg_pool
from smartbi.services.ai_levels import Catalog, FactoryDefault, FactoryPolicy, validate_policy

router = APIRouter(prefix="/api/smartbi/ai-levels", tags=["AI Levels"])


async def _pool():
    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(503, "AI level settings unavailable")
    return pool


@router.get("/catalog")
async def get_catalog(request: Request):
    require_platform_role(request)
    pool = await _pool()
    raw = await pool.fetchval("SELECT config FROM smart_bi_ai_level_catalog WHERE singleton")
    return {"success": True, "data": Catalog.model_validate_json(raw)}


@router.put("/catalog")
async def put_catalog(request: Request, catalog: Catalog):
    require_platform_role(request)
    pool = await _pool()
    async with pool.acquire() as connection, connection.transaction():
        raw = await connection.fetchval(
            "SELECT config FROM smart_bi_ai_level_catalog WHERE singleton FOR UPDATE")
        previous = Catalog.model_validate_json(raw)
        incoming = {level.id: level for level in catalog.levels}
        established = any(level.status != "draft" for level in previous.levels)
        for old in previous.levels:
            new = incoming.get(old.id)
            if new is None or (established and new.order != old.order):
                raise HTTPException(409, "Existing level IDs and published level order are stable")
            if old.status != "draft" and new.status == "draft":
                raise HTTPException(409, "Use shadow to suspend a level that may be a factory default")
        await connection.execute("UPDATE smart_bi_ai_level_catalog SET config = $1::jsonb WHERE singleton",
                                 catalog.model_dump_json())
    return {"success": True, "data": catalog}


def _factory_target(request: Request, factory_id: str, *, allow_factory_admin: bool) -> bool:
    if getattr(request.state, "auth_method", None) != "jwt" or not getattr(request.state, "user_id", None):
        raise HTTPException(403, "Authenticated administrator required")
    platform = is_platform_caller(request)
    if not platform:
        require_same_factory(request, factory_id)
        if not allow_factory_admin or getattr(request.state, "role", None) != "factory_super_admin":
            raise HTTPException(403, "Administrator role required")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_-]{0,49}", factory_id) or factory_id.upper() == "PLATFORM":
        raise HTTPException(400, "Invalid factory")
    return platform


async def _write_factory_policy(factory_id: str, settings: FactoryPolicy | FactoryDefault):
    main_pool = await get_cretas_pool()
    if main_pool is None:
        raise HTTPException(503, "Factory directory unavailable")
    if not await main_pool.fetchval("SELECT EXISTS(SELECT 1 FROM factories WHERE id = $1)", factory_id):
        raise HTTPException(404, "Factory not found")
    pool = await _pool()
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory_id)
        raw = await connection.fetchval(
            "SELECT config FROM smart_bi_ai_level_catalog WHERE singleton FOR SHARE")
        if isinstance(settings, FactoryDefault):
            ceiling = await connection.fetchval(
                "SELECT max_level FROM smart_bi_ai_level_factory WHERE factory_id = $1 FOR UPDATE", factory_id)
            if ceiling is None:
                raise HTTPException(409, "Platform must configure the factory ceiling first")
            policy = FactoryPolicy(max_level=ceiling, default_level=settings.default_level)
        else:
            policy = settings
        try:
            validate_policy(Catalog.model_validate_json(raw), policy)
        except ValueError as error:
            raise HTTPException(422, "Invalid factory level or ceiling") from error
        await connection.execute(
            """INSERT INTO smart_bi_ai_level_factory (factory_id, max_level, default_level)
               VALUES ($1, $2, $3)
               ON CONFLICT (factory_id) DO UPDATE
               SET max_level = EXCLUDED.max_level, default_level = EXCLUDED.default_level""",
            factory_id, policy.max_level, policy.default_level,
        )
    return {"success": True, "data": policy}


@router.put("/factories/{factory_id}")
async def put_factory_policy(request: Request, factory_id: str, settings: FactoryPolicy):
    _factory_target(request, factory_id, allow_factory_admin=False)
    return await _write_factory_policy(factory_id, settings)


@router.put("/factories/{factory_id}/default")
async def put_factory_default(request: Request, factory_id: str, settings: FactoryDefault):
    _factory_target(request, factory_id, allow_factory_admin=True)
    return await _write_factory_policy(factory_id, settings)


@router.delete("/factories/{factory_id}")
async def clear_factory_policy(request: Request, factory_id: str):
    _factory_target(request, factory_id, allow_factory_admin=False)
    pool = await _pool()
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory_id)
        await connection.execute("DELETE FROM smart_bi_ai_level_factory WHERE factory_id = $1", factory_id)
    return {"success": True}
