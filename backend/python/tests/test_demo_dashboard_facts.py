"""Read-path regression for stored dashboard cards and configured production."""
import json
import os
from urllib.parse import urlsplit
from uuid import uuid4

import asyncpg
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient
import pytest

from smartbi.api import factory_production_gold, gold_reads


@pytest.mark.parametrize("configured", [True, False])
async def test_explicit_external_production_still_checks_tenant_configuration(monkeypatch, configured):
    from unittest.mock import AsyncMock

    monkeypatch.setattr(factory_production_gold, "require_same_factory", lambda *_: "FIXTURE-FACTORY")
    monkeypatch.setattr(factory_production_gold, "_get_role", lambda *_: "factory_super_admin")
    monkeypatch.setattr(factory_production_gold, "has_configured_blacklake", AsyncMock(return_value=configured))
    read = AsyncMock(return_value=None)
    monkeypatch.setattr(factory_production_gold, "load_external_production", read)
    app = FastAPI()
    app.include_router(factory_production_gold.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://fixture") as client:
        route = "/api/smartbi/factory/external-production"
        response = await client.get(route, params={"configuredSource": "true"})
        assert response.status_code == 200 and response.json()["success"]
        if configured:
            read.assert_awaited_once_with("FIXTURE-FACTORY", None, None, summary_only=False, configured_source=True)
        else:
            read.assert_not_awaited()
        read.reset_mock()
        assert (await client.get(route)).status_code == 200
        read.assert_awaited_once_with("FIXTURE-FACTORY", None, None, summary_only=False)


async def test_dashboard_rank_replaces_cached_top_only_share_with_all_upload_rows(monkeypatch):
    local_dsn = os.getenv("CBI_PG_TEST_DSN")
    dsn = local_dsn or os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        pytest.skip("requires disposable loopback PostgreSQL")
    address = urlsplit(dsn)
    assert address.hostname in {"127.0.0.1", "localhost", "::1"}
    if not local_dsn:
        assert address.username == "cretas_ci" and address.path == "/cretas_workflow_verify_test"
    schema = "demo_dashboard_" + uuid4().hex
    admin = await asyncpg.connect(dsn)
    await admin.execute(f'CREATE SCHEMA "{schema}"')
    try:
        async with asyncpg.create_pool(dsn, min_size=1, max_size=2, server_settings={"search_path": schema}) as pool:
            async with pool.acquire() as conn:
                await conn.execute("""
                    CREATE TABLE smart_bi_pg_excel_uploads (id integer PRIMARY KEY, factory_id text);
                    CREATE TABLE smart_bi_dynamic_data (upload_id integer, row_data jsonb);
                    INSERT INTO smart_bi_pg_excel_uploads VALUES (1, 'FIXTURE-A'), (2, 'FIXTURE-B');
                """)
                quantities = [52, 12, 12, 10, 7, 7, 7, 6, 6, 4, 2, 2, 2, 2, 2]
                rows = [(1, {"规格": f"FIL-{i}", "用量(卷)": qty}) for i, qty in enumerate(quantities)]
                rows += [(1, {"规格": "合计", "用量(卷)": 133}), (1, {"用量(卷)": 900}),
                         (1, {"规格": "备注", "用量(卷)": "无"}), (2, {"规格": "别厂", "用量(卷)": 999})]
                await conn.executemany("INSERT INTO smart_bi_dynamic_data VALUES ($1, $2)",
                                       [(upload, json.dumps(row)) for upload, row in rows])

            async def cached_results(_pool, factory, _codes, _upload):
                assert factory == "FIXTURE-A"
                return {"items": [{
                    "template_code": "top_n_by_dim", "upload_id": 1,
                    "analysis_result": {"data": {"primary_dim": "规格", "measure": "用量(卷)"}},
                    "kpi_values": {"top_value": 52, "top_share_pct": 42.28},
                }]}

            async def authorized_projection(result, _request):
                return result

            async def get_pool():
                return pool

            monkeypatch.setattr(gold_reads, "get_pg_pool", get_pool)
            monkeypatch.setattr(gold_reads, "_resolve_tenant", lambda _: "FIXTURE-A")
            monkeypatch.setattr(gold_reads, "_query_analysis_results_batch", cached_results)
            monkeypatch.setattr(gold_reads, "_project_template_items", authorized_projection)
            app = FastAPI()
            app.include_router(gold_reads.router)
            async with AsyncClient(transport=ASGITransport(app=app), base_url="http://fixture") as client:
                url = "/gold/analysis-results?template_codes=top_n_by_dim"
                original = await client.get(url)
                assert original.status_code == 200
                assert original.json()["items"][0]["kpi_values"]["top_share_pct"] == 42.28
                dashboard = await client.get(url + "&dashboard_facts=true")
                assert dashboard.status_code == 200
                assert dashboard.json()["items"][0]["kpi_values"] == {"top_value": 52, "top_share_pct": 39.10}
                assert dashboard.json()["items"][0]["analysis_result"]["data"]["full_total"] == 133
    finally:
        await admin.execute(f'DROP SCHEMA "{schema}" CASCADE')
        await admin.close()
