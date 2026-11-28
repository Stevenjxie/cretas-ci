"""ai_intent_configs DB loader.

Read-only. Java owns writes via web-admin admin endpoints. Python loads
snapshot every 5min (or via /api/ai/intent/cache/invalidate POST). Filters
honor factory_id + business_type + soft-delete + is_active per Java entity
@Where(deleted_at IS NULL) + AIIntentConfig.factoryId Javadoc.

Visibility rules (mirrors Java JPA query in IntentRepository):
    factory_id == NULL  → platform-level (all factories see)
    factory_id == X     → only factory X sees

    business_type COMMON      → all business types see
    business_type FACTORY     → only FACTORY callers see
    business_type RESTAURANT  → only RESTAURANT callers see

The SQL load already filters out soft-deleted + inactive rows. The in-memory
filter is therefore primarily about scope (factory + business). It also
defensively re-checks deleted_at + is_active so callers passing a row list
from any source still get correct visibility.
"""
from __future__ import annotations

import asyncio
import logging
import time
from dataclasses import dataclass, field
from typing import Any, Dict, List

from ai.config import default_config
from ai.dto import AIIntentConfigDto
from ai.factory_catalog import filter_runtime_rows, project_reclassified_row

logger = logging.getLogger(__name__)


@dataclass
class IntentSnapshot:
    """In-memory snapshot of ai_intent_configs.

    Held as a module-level singleton; replaced atomically on each refresh.
    Callers must treat `rows` as immutable.
    """

    rows: List[Dict[str, Any]] = field(default_factory=list)
    loaded_at_unix: float = 0.0
    max_config_version: int = 0


# Module-level state (singleton snapshot)
_current_snapshot: IntentSnapshot = IntentSnapshot()
_snapshot_lock = asyncio.Lock()
_blocked_factory_codes: Dict[str, set[str]] = {}


SELECT_SQL = """
SELECT
    id, factory_id, business_type, intent_code, intent_name,
    intent_category, sensitivity_level, required_roles, required_permission,
    quota_cost,
    cache_ttl_minutes, requires_approval, approval_chain_id,
    keywords, negative_keywords, negative_keyword_penalty,
    regex_pattern, description, example_queries, negative_examples,
    handler_class, tool_name, max_tokens, response_template,
    is_active, priority, metadata,
    chart_type, required_entities, confidence_boost,
    config_version, previous_snapshot,
    semantic_domain, semantic_action, semantic_object, semantic_path,
    deleted_at
FROM ai_intent_configs
WHERE deleted_at IS NULL
  AND is_active = true
ORDER BY priority DESC, intent_code ASC
"""

# Entity @Where hides inactive/deleted tenant rows from the normal query, but
# those rows are still policy-bearing tombstones: they must shadow a platform
# default for that one factory.  Keep this projection separate from the
# executable snapshot so learning/keyword consumers never see tombstones.
BLOCKED_CODES_SQL = """
SELECT factory_id, intent_code
FROM ai_intent_configs
WHERE factory_id IS NOT NULL
  AND (deleted_at IS NOT NULL OR is_active IS DISTINCT FROM TRUE)
"""


async def load_snapshot(pool) -> IntentSnapshot:
    """Load all visible intents into snapshot. Called on startup + every
    AI_CONFIG_REFRESH_S seconds + on /api/ai/intent/cache/invalidate.

    Returns the new snapshot. Replaces global singleton atomically.
    """
    global _current_snapshot, _blocked_factory_codes

    async with pool.acquire() as conn:
        try:
            rows_raw = await conn.fetch(SELECT_SQL)
        except Exception as exc:
            # P1 读写分块部署顺序防御 (2026-07-23): required_permission 列由
            # Java Flyway 迁移添加; Python 先于 Java 部署时列不存在 →
            # UndefinedColumnError。回落旧列集, snapshot 照常可用 (行内无
            # required_permission 键 → 读写过滤按无权限码处理), 迁移跑完后
            # 下个刷新周期自动用上新列。
            if "required_permission" not in str(exc):
                raise
            logger.warning(
                "[ai.db] required_permission 列不存在 (Java 迁移未跑?), 回落旧列集: %s", exc
            )
            rows_raw = await conn.fetch(
                SELECT_SQL.replace(" required_roles, required_permission,",
                                   " required_roles,")
            )
        blocked_raw = await conn.fetch(BLOCKED_CODES_SQL)

    blocked_codes: Dict[str, set[str]] = {}
    for row in blocked_raw:
        factory_id = row.get("factory_id")
        intent_code = row.get("intent_code")
        if factory_id is not None and intent_code:
            blocked_codes.setdefault(str(factory_id), set()).add(str(intent_code))

    rows = [dict(r) for r in rows_raw]
    snap = IntentSnapshot(
        rows=rows,
        loaded_at_unix=time.time(),
        max_config_version=max(
            (r["config_version"] for r in rows if r["config_version"] is not None),
            default=0,
        ),
    )

    async with _snapshot_lock:
        _current_snapshot = snap
        _blocked_factory_codes = blocked_codes

    logger.info(
        "Loaded ai_intent_configs snapshot: %d rows, max_config_version=%d",
        len(rows), snap.max_config_version,
    )
    return snap


def get_current_snapshot() -> IntentSnapshot:
    """Return current snapshot (no lock needed for read in CPython, but
    callers must not mutate)."""
    return _current_snapshot


def filter_intents_for_request(
    rows: List[Dict[str, Any]],
    factoryId: str,
    businessType: str,
) -> List[Dict[str, Any]]:
    """Filter snapshot rows by factory_id + business_type per AIIntentConfig
    Javadoc:
        factory_id == null  → platform-level (all factories see)
        factory_id == X     → only X sees

        business_type COMMON  → all business types see
        business_type FACTORY → only FACTORY callers see
        business_type RESTAURANT → only RESTAURANT callers see

    Defensive: also strips soft-deleted + inactive even though SQL already
    does — fixture-driven tests may pass rows that include them.
    """
    visible = []
    # Tests and callers may pass a complete row list (including tombstones),
    # while production snapshots receive the native blocked-code projection
    # above.  Merge both sources so a tenant tombstone always wins over a
    # platform row without affecting another tenant's fallback.
    blocked_codes = set(_blocked_factory_codes.get(str(factoryId), set()))
    for row in rows:
        row_factory = row.get("factory_id")
        intent_code = row.get("intent_code")
        is_tombstone = (
            row_factory == factoryId
            and intent_code
            and (
                row.get("deleted_at") is not None
                or ("is_active" in row and row.get("is_active") is not True)
            )
        )
        if is_tombstone:
            blocked_codes.add(str(intent_code))
    # Apply the reviewed 29-row RESTAURANT→FACTORY projection before the
    # business-type gate. Tenant, active/deleted, permission and approval
    # fields remain those of the DB row and are never taken from the catalog.
    projected_rows = [project_reclassified_row(r) for r in rows]
    for r in projected_rows:
        # soft-delete defense (SQL also strips, but tests pass full set)
        if r.get("deleted_at") is not None:
            continue
        # is_active defense
        if r.get("is_active") is False:
            continue
        # factory scope
        row_factory = r.get("factory_id")
        if row_factory is not None and row_factory != factoryId:
            continue
        if row_factory is None and str(r.get("intent_code") or "") in blocked_codes:
            continue
        # business type scope
        bt = r.get("business_type")
        if bt != "COMMON" and bt != businessType:
            continue
        visible.append(r)
    # The reviewed catalog is a retirement/alias policy, not a platform
    # allow-list: unknown factory-owned non-restaurant rows remain eligible.
    return filter_runtime_rows(visible)


_WRITE_SENSITIVITY = frozenset({"HIGH", "CRITICAL"})
_WRITE_PERMISSION_ACTIONS = frozenset({"write", "read_write"})


def _perm_codes(r: Dict[str, Any]) -> List[str]:
    """required_permission 逗号分隔 = any-of (P1-M, 与 Java 门/ToolRbacEnforcer
    对齐)。返回去空格的码列表; 空/None → []。"""
    raw = str(r.get("required_permission") or "")
    return [c.strip() for c in raw.split(",") if c.strip()]


def _is_write_row(r: Dict[str, Any]) -> bool:
    """Use the Java READ classification throughout the matcher; preserve other modes."""
    if r.get("_java_verified_read") is True:
        return False
    if str(r.get("sensitivity_level") or "").upper() in _WRITE_SENSITIVITY:
        return True
    for perm in _perm_codes(r):
        if ":" in perm and perm.split(":", 1)[1] in _WRITE_PERMISSION_ACTIONS:
            return True
    return False


def partition_read_candidates(
    rows: List[Dict[str, Any]], modes: Dict[str, str],
) -> tuple[List[Dict[str, Any]], Dict[str, str]]:
    """Use Java's per-request catalog before any retrieval or decision."""
    reads = []
    write_options = {}
    for row in rows:
        config_id = row.get("id")
        if not config_id:
            continue
        code = row["intent_code"]
        version = row.get("config_version")
        binding = row.get("tool_name") or ""
        key = f"{config_id}:{version if version is not None else ''}:{code}:{binding}"
        mode = modes.get(key)
        if mode == "READ":
            reads.append({**row, "_java_verified_read": True})
        elif mode == "WRITE":
            write_options[code] = row.get("intent_name") or code
        # Unresolved, stale and denied rows have no catalog entry.
    return reads, write_options


def filter_operate_candidates(
    rows: List[Dict[str, Any]],
    user_permissions: Any,
) -> List[Dict[str, Any]]:
    """Keep the OPERATE tab's any-of permission prefilter."""
    if user_permissions is None:
        return rows
    try:
        allowed = {str(p) for p in user_permissions}
        out = []
        for r in rows:
            if _is_write_row(r):
                codes = _perm_codes(r)
                if codes and not any(c in allowed for c in codes):
                    continue
            out.append(r)
        return out
    except Exception:
        logger.warning("[ai.db] rw-mode 过滤异常, fail-open 返回未过滤目录", exc_info=True)
        return rows


def max_config_version(rows: List[Dict[str, Any]]) -> int:
    """Used for cache invalidation: Java sends its highest known
    config_version, Python compares to its snapshot max."""
    if not rows:
        return 0
    return max(r["config_version"] for r in rows)


def row_to_dto(row: Dict[str, Any]) -> AIIntentConfigDto:
    """Convert raw asyncpg row to Pydantic DTO. snake_case → camelCase.

    confidence_boost: PG numeric type returns Decimal in asyncpg; we coerce
    to float for byte-shape parity with Java BigDecimal-as-JSON-number. See
    ai.dto.AIIntentConfigDto.confidenceBoost docstring for rationale.
    """
    cb = row.get("confidence_boost", 0.0)
    if cb is None:
        cb = 0.0
    cb = float(cb)
    is_active_raw = row.get("is_active")
    return AIIntentConfigDto(
        id=row["id"],
        factoryId=row.get("factory_id"),
        businessType=row.get("business_type") or "COMMON",
        intentCode=row["intent_code"],
        intentName=row["intent_name"],
        intentCategory=row.get("intent_category"),
        sensitivityLevel=row.get("sensitivity_level") or "LOW",
        requiredRoles=row.get("required_roles"),
        requiredPermission=row.get("required_permission"),
        quotaCost=row.get("quota_cost") or 1,
        cacheTtlMinutes=row.get("cache_ttl_minutes") or 0,
        requiresApproval=row.get("requires_approval") or False,
        approvalChainId=row.get("approval_chain_id"),
        keywords=row.get("keywords"),
        negativeKeywords=row.get("negative_keywords"),
        negativeKeywordPenalty=row.get("negative_keyword_penalty") or 15,
        regexPattern=row.get("regex_pattern"),
        description=row.get("description"),
        exampleQueries=row.get("example_queries"),
        negativeExamples=row.get("negative_examples"),
        handlerClass=row.get("handler_class"),
        toolName=row.get("tool_name"),
        maxTokens=row.get("max_tokens") or 2000,
        responseTemplate=row.get("response_template"),
        isActive=is_active_raw if is_active_raw is not None else True,
        priority=row.get("priority") or 0,
        metadata=row.get("metadata"),
        chartType=row.get("chart_type"),
        requiredEntities=row.get("required_entities"),
        confidenceBoost=cb,
        configVersion=row.get("config_version") or 1,
        previousSnapshot=row.get("previous_snapshot"),
        semanticDomain=row.get("semantic_domain"),
        semanticAction=row.get("semantic_action"),
        semanticObject=row.get("semantic_object"),
        semanticPath=row.get("semantic_path"),
    )


async def start_periodic_refresh(pool, stop_event: asyncio.Event) -> None:
    """Background task that reloads snapshot every config_refresh_s seconds.

    Cancellation-safe: stop_event.set() exits the loop cleanly without
    cancelling the in-flight load. Errors during load are logged but do not
    crash the refresher — the previous snapshot remains in effect until the
    next successful load.
    """
    while not stop_event.is_set():
        try:
            await load_snapshot(pool)
        except Exception:
            logger.exception("Failed to refresh ai_intent_configs snapshot")
        try:
            await asyncio.wait_for(
                stop_event.wait(),
                timeout=default_config.config_refresh_s,
            )
        except asyncio.TimeoutError:
            pass  # Normal: timeout means do another refresh


__all__ = [
    "IntentSnapshot",
    "load_snapshot",
    "get_current_snapshot",
    "filter_intents_for_request",
    "max_config_version",
    "row_to_dto",
    "start_periodic_refresh",
    "SELECT_SQL",
    "BLOCKED_CODES_SQL",
]
