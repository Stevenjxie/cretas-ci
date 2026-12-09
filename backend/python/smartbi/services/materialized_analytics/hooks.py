"""Fire-and-forget materialization trigger for upload completion.

Separate module so excel_async.py can import without circular deps.
"""
from __future__ import annotations

import asyncio
import logging
import os
import time
from typing import Optional

logger = logging.getLogger(__name__)


async def _trigger_materialization(
    upload_id: int, factory_id: Optional[str] = None, *, refresh_stale: bool = False,
) -> None:
    """Internal: run materialize + persist. Swallow all errors.

    Apr 28 2026 (post V20260502 RLS sweep): factory_id is now passed in by
    the caller. Without it, the asyncpg pool's setup callback applies the
    INTERNAL sentinel GUC, which RLS policies on smart_bi_pg_excel_uploads
    do NOT match — making this hook silently no-op since V20260502_03.
    The ContextVar is set explicitly here so all DB ops use the right tenant.
    """
    tenant_token = None
    try:
        from smartbi.config import get_pg_pool
        from smartbi.services.materialized_analytics.materializer import materialize_upload
        from smartbi.services.materialized_analytics.persistence import (
            save_materialization_results,
        )
        from smartbi.services.materialized_analytics.tenant_profile import (
            materialization_tenant_type, template_schema_version,
        )
        from smartbi.tenant_ctx import set_factory_id, reset_factory_id

        # Set ContextVar BEFORE any pool.acquire() so the setup callback
        # applies the correct GUC. None falls back to INTERNAL sentinel which
        # is the legacy pre-V20260502 behavior (works for owner tables before
        # FORCE RLS was applied, fails after — caller MUST pass factory_id).
        if factory_id:
            tenant_token = set_factory_id(factory_id)

        pool = await get_pg_pool()
        if pool is None:
            logger.warning(f"[hook] upload {upload_id}: no pool, skipping materialization")
            return

        t0 = time.time()
        # out_ctx captures the in-memory backend so we can piggyback the
        # aggregate compute on the same polars DataFrame (avoids a 30-70s
        # second pass of JSONB scans).
        materialize_ctx: dict = {}
        results = await materialize_upload(pool, upload_id, _out_ctx=materialize_ctx)

        schema = materialize_ctx.get("schema")
        if schema is None:
            return
        factory_id = schema.factory_id
        domain_value = schema.domain.value
        if tenant_token is None:
            tenant_token = set_factory_id(factory_id)
        field_meta = materialize_ctx["field_meta"]
        tenant_type = await materialization_tenant_type(factory_id)
        if refresh_stale and (tenant_type is None or not tenant_type.is_factory_tenant):
            return

        # LLM insight materialization (Fix2): generate rich, natural-language
        # insights for the applicable templates so cache hits serve LLM-quality
        # content at 0 query-token. Single aggregated LLM call, run here (upload
        # bg task, NOT user-facing) BEFORE persisting so the rich insights land
        # in the saved `insights` column. Wrapped: any failure leaves
        # result.llm_insight=None → persistence falls back to rule insight_text
        # (禁止降级处理: never store empty/fake).
        try:
            from smartbi.services.materialized_analytics.llm_materializer import (
                generate_llm_insights,
            )
            from common.smartbi_analysis_cache import AnalysisScope
            t_llm = time.time()
            exec_summary = await generate_llm_insights(
                results, domain_value, factory_id=factory_id, data_version=upload_id,
                cache_scope=AnalysisScope(factory_id, "system:materialization"),
                tenant_type=tenant_type,
            )
            logger.info(
                f"[hook] upload {upload_id}: LLM insight materialization done "
                f"in {time.time() - t_llm:.1f}s"
                f"{' (with executive summary)' if exec_summary else ''}"
            )
        except Exception as llm_err:
            # Defensive belt-and-suspenders — generate_llm_insights already
            # swallows internally, but never let the hook fail on insight gen.
            logger.warning(
                f"[hook] upload {upload_id}: LLM insight materialization "
                f"failed (non-blocking): {llm_err}"
            )

        saved = await save_materialization_results(
            pool, upload_id, factory_id, domain_value, results,
            schema_version=template_schema_version(tenant_type), refresh_stale=refresh_stale,
        )
        applied = sum(1 for r in results if r.applies)
        logger.info(
            f"[hook] upload {upload_id}: materialized "
            f"{applied}/{len(results)} templates, saved {saved}, "
            f"domain={domain_value}, wall={time.time() - t0:.1f}s, "
            f"source={'stale_read' if refresh_stale else 'upload'} pid={os.getpid()}"
        )

        if refresh_stale:
            return

        # Also pre-warm the L2 aggregate cache used by the LLM fallback path
        # in chat.py. We piggyback on the polars DataFrame that materialize
        # already built — polars in-memory aggregation runs in ~1s vs ~30-70s
        # for the SQL path. Falls back to the SQL compute if the backend
        # didn't make it into out_ctx for any reason.
        try:
            from smartbi.services.upload_aggregate_cache import (
                compute_aggregates_from_polars,
                compute_upload_aggregates,
                save_bundle_to_db,
                get_cache,
            )
            backend = materialize_ctx.get("backend")
            mat_field_meta = materialize_ctx.get("field_meta") or field_meta
            if backend is not None and mat_field_meta:
                bundle = compute_aggregates_from_polars(
                    backend, mat_field_meta, sample_size=0
                )
                get_cache().set(upload_id, bundle)
                await save_bundle_to_db(pool, upload_id, bundle, factory_id=factory_id)
                logger.info(
                    f"[hook] upload {upload_id}: L2 agg cache warmed via polars "
                    f"in {bundle.get('compute_time_s', 0):.2f}s"
                )
                # Explicit release: drop polars DataFrame now that we've
                # harvested the bundle. Without this the backend stays alive
                # via the materialize_ctx dict reference, and polars' internal
                # arena (~200-500 MB on 200K rows) stays in RSS even after
                # this function returns.
                backend._df = None  # noqa: SLF001 — intentional drop
                materialize_ctx.clear()
                backend = None
            elif field_meta:
                # Fallback: the polars backend wasn't exposed (older build or
                # materialize skipped). Pay the SQL cost.
                async with pool.acquire() as conn:
                    bundle = await compute_upload_aggregates(
                        conn, pool, upload_id, field_meta, sample_size=0
                    )
                get_cache().set(upload_id, bundle)
                await save_bundle_to_db(pool, upload_id, bundle, factory_id=factory_id)
                logger.info(
                    f"[hook] upload {upload_id}: L2 agg cache warmed via SQL "
                    f"in {bundle.get('compute_time_s', 0):.1f}s (polars fallback)"
                )
        except Exception as warm_err:
            logger.warning(
                f"[hook] upload {upload_id}: L2 aggregate warm failed: {warm_err}"
            )

        # Final heap release: after templates + warm completed (or failed),
        # force gc + malloc_trim so the 200K-row polars arena and Python
        # object freelists return to the OS. Prevents process RSS from
        # growing unbounded across multiple uploads.
        try:
            from smartbi.services.memory_cleanup import release_and_trim
            release_and_trim(label=f"hook_upload_{upload_id}")
        except Exception as trim_err:
            logger.debug(f"[hook] memory trim skipped: {trim_err}")
    except Exception as e:
        # Fire-and-forget: never re-raise
        logger.error(
            f"[hook] upload {upload_id}: materialization failed: {e}",
            exc_info=True
        )
    finally:
        if tenant_token is not None:
            try:
                from smartbi.tenant_ctx import reset_factory_id
                reset_factory_id(tenant_token)
            except Exception:
                pass


def schedule_materialization(
    upload_id: int, factory_id: Optional[str] = None
) -> Optional[asyncio.Task]:
    """Kick off materialization in the background. Returns Task for testing.

    Safe to call from sync or async context — uses running event loop if
    available, otherwise logs and no-ops.

    Apr 28 2026: factory_id should be passed by caller (excel_async stream
    worker has it as parameter) so that post-V20260502 RLS sweep doesn't
    silently no-op the hook under __internal__ GUC.
    """
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        logger.warning(
            f"[hook] upload {upload_id}: no running event loop, "
            "materialization skipped"
        )
        return None
    task = loop.create_task(_trigger_materialization(upload_id, factory_id))
    return task

# Bound read-triggered work independently of the upload ingestion queue.
_stale_refreshes: dict[tuple[str, int], asyncio.Task] = {}
_MAX_STALE_REFRESHES = 2


def _log_stale_refresh(event: str, upload_id: int) -> None:
    logger.info(
        "template_refresh source=stale_read event=%s upload_id=%s pid=%s inflight=%s",
        event, upload_id, os.getpid(), len(_stale_refreshes),
    )


def schedule_stale_template_refresh(factory_id: str, upload_id: int) -> None:
    key = (factory_id, upload_id)
    if key in _stale_refreshes:
        _log_stale_refresh("duplicate", upload_id)
        return
    if len(_stale_refreshes) >= _MAX_STALE_REFRESHES:
        _log_stale_refresh("at_capacity", upload_id)
        return
    task = asyncio.create_task(_trigger_materialization(upload_id, factory_id, refresh_stale=True))
    _stale_refreshes[key] = task
    _log_stale_refresh("scheduled", upload_id)

    def release_slot(_: asyncio.Task) -> None:
        _stale_refreshes.pop(key, None)
        _log_stale_refresh("finished", upload_id)

    task.add_done_callback(release_slot)
