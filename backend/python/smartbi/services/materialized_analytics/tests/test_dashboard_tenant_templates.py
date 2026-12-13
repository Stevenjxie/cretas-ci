"""The same sales data must follow the persisted tenant type at write and read."""
import asyncio
from contextlib import asynccontextmanager
from datetime import date, datetime, timedelta
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock

import pytest
from starlette.requests import Request

from common.smartbi_analysis_cache import AnalysisScope
from smartbi.api import gold_reads, materialized_analytics
from smartbi.services.materialized_analytics import hooks, llm_materializer, materializer, persistence, tenant_profile
from smartbi.services.materialized_analytics.schema import Domain
from smartbi.services.materialized_analytics.templates.base import TemplateResult
from smartbi_compat.tenant import TenantType


@asynccontextmanager
async def _context(value=None):
    yield value


class UploadConnection:
    async def fetchrow(self, query, upload_id):
        assert "smart_bi_pg_excel_uploads" in query and upload_id == 5306
        return {"factory_id": "F006", "row_count": 4}

    async def fetch(self, query, upload_id):
        assert "smart_bi_pg_field_definitions" in query and upload_id == 5306
        return [
            {"original_name": "订单日期", "is_time": True},
            {"original_name": "产品名称", "is_dimension": True},
            {"original_name": "销售金额", "is_measure": True},
        ]

    def transaction(self):
        return _context()

    async def cursor(self, query, upload_id, *, prefetch):
        assert "smart_bi_dynamic_data" in query and upload_id == 5306
        for i, amount in enumerate((100, 1000, 900, 950)):
            yield {"row_data": {
                "订单日期": (date(2026, 8, 3) + timedelta(days=i)).isoformat(),
                "产品名称": "调味食品", "销售金额": amount,
            }}


@pytest.mark.asyncio
@pytest.mark.parametrize("tenant_type", [TenantType.FACTORY, TenantType.RESTAURANT, TenantType.BRANCH])
async def test_new_upload_uses_factory_prompt_only_for_verified_factory(monkeypatch, tenant_type):
    ctx = {}
    pool = SimpleNamespace(acquire=lambda: _context(UploadConnection()))
    results = await materializer.materialize_upload(pool, 5306, _out_ctx=ctx)
    assert ctx["schema"].domain is Domain.UNKNOWN
    trend = next(item for item in results if item.code == "monthly_trend")
    assert trend.applies and "提前接单" in trend.insight_text and "套餐" not in trend.insight_text

    monkeypatch.setattr("config.get_settings", lambda: SimpleNamespace(llm_api_key="test-key"))
    generation = AsyncMock(return_value="生成洞察")
    key = Mock(return_value=None)
    monkeypatch.setattr(llm_materializer, "_generate_materialized_insights", generation)
    monkeypatch.setattr(llm_materializer, "result_key", key)
    await llm_materializer.generate_llm_insights(results, "unknown")
    baseline = generation.call_args.args[-2:], key.call_args
    await llm_materializer.generate_llm_insights(results, "unknown", tenant_type=tenant_type)
    if tenant_type.is_restaurant_tenant:
        assert (generation.call_args.args[-2:], key.call_args) == baseline
        assert tenant_profile.template_schema_version(tenant_type) == 1
    else:
        assert "批发销售" in generation.call_args.args[-1]
        assert "证据不足时给出核查方向" in generation.call_args.args[-2]
        assert key.call_args.kwargs["prompt_version"] == "materialized-summary-v2"


def _stored_row(domain, version, insight, code="monthly_trend"):
    return {
        "upload_id": 5306,
        "template_code": code,
        "domain": domain,
        "schema_version": version,
        "analysis_type": f"materialized:{code}",
        "analysis_result": {"data": {"freq": "W"}},
        "chart_configs": [{"type": "line"}],
        "kpi_values": {"peak_value": 11166.96},
        "insights": [insight],
        "created_at": datetime(2026, 11, 5),
    }


@pytest.mark.asyncio
@pytest.mark.parametrize("mode", ["latest", "pinned", "by-upload"])
async def test_dashboard_rejects_old_narrative_and_reuses_refreshed_row(monkeypatch, mode):
    old_insight = "低谷期是客流空窗，建议特价套餐"
    refreshed = "先核对低谷周的客户订单与交付批次"
    retired = _stored_row("restaurant", 1, old_insight, code="time_slot_revenue")
    rows = [_stored_row("restaurant", 1, old_insight), retired]
    fetch = AsyncMock(side_effect=lambda query, *_: (
        [{"template_code": "monthly_trend"}] if "SELECT DISTINCT template_code" in query else rows
    ))
    pool = SimpleNamespace(acquire=lambda: _context(SimpleNamespace(fetch=fetch)))
    monkeypatch.setattr(gold_reads, "get_pg_pool", AsyncMock(return_value=pool))
    monkeypatch.setattr(gold_reads, "get_factory_id", lambda: "F006")
    app_fetch = AsyncMock(return_value={"type": "FACTORY"})
    app_pool = SimpleNamespace(acquire=lambda: _context(SimpleNamespace(fetchrow=app_fetch)))
    monkeypatch.setattr(tenant_profile, "get_cretas_pool", AsyncMock(return_value=app_pool))
    monkeypatch.setattr(gold_reads, "can_view_insight_prices", AsyncMock(return_value=True))
    schedule = Mock()
    monkeypatch.setattr(persistence, "schedule_stale_template_refresh", schedule)
    request = Request({"type": "http", "headers": [], "state": {"role": "factory_super_admin"}})
    params = {
        "upload_id": 5306 if mode != "latest" else None,
        "template_code": None,
        "template_codes": "monthly_trend" if mode != "by-upload" else None,
        "factory_id": "F006",
    }

    result = await gold_reads.get_analysis_results(request, **params)
    item, = result["items"]
    assert item["insights"] == []
    assert item["kpi_values"] == rows[0]["kpi_values"]
    assert item["chart_configs"] == rows[0]["chart_configs"]
    schedule.assert_called_once_with("F006", 5306)

    # Same data, refreshed under the factory prompt. Subsequent reads reuse it.
    rows[:] = [_stored_row("unknown", tenant_profile.TEMPLATE_SCHEMA_VERSION, refreshed), retired]
    for _ in range(2):
        result = await gold_reads.get_analysis_results(request, **params)
        assert result["items"][0]["insights"] == [refreshed]
    schedule.assert_called_once_with("F006", 5306)

    # Even a current cache cannot establish its tenant type during an outage.
    rows.pop()  # The outage contract retains non-narrative fields for every returned row.
    app_fetch.side_effect = ConnectionRefusedError
    projection = gold_reads.can_view_insight_prices
    projection.reset_mock()
    result = await gold_reads.get_analysis_results(request, **params)
    item, = result["items"]
    assert item["insights"] == []
    assert item["analysis_result"] == rows[0]["analysis_result"]
    assert item["kpi_values"] == rows[0]["kpi_values"]
    assert item["chart_configs"] == rows[0]["chart_configs"]
    projection.assert_awaited_once_with(request)
    schedule.assert_called_once_with("F006", 5306)

    # Identical v1 cached restaurant row remains valid for restaurant tenants.
    app_fetch.side_effect = None
    app_fetch.return_value = {"type": "RESTAURANT"}
    rows[:] = [_stored_row("restaurant", 1, old_insight)]
    result = await gold_reads.get_analysis_results(request, **params)
    assert result["items"][0]["insights"] == [old_insight]
    schedule.assert_called_once_with("F006", 5306)


@pytest.mark.asyncio
async def test_panel_and_chat_share_read_policy_and_never_requeue_retired_template(monkeypatch, caplog):
    caplog.set_level("INFO", logger=hooks.__name__)
    stale = "低峰期建议特价套餐"
    fresh = "核对低谷周的客户订单"
    retired = _stored_row("restaurant", 1, stale, code="time_slot_revenue")
    rows = [_stored_row("restaurant", 1, stale), retired]

    conn = SimpleNamespace(
        fetch=AsyncMock(side_effect=lambda *_: rows),
        fetchrow=AsyncMock(return_value={"factory_id": "F006"}),
    )
    pool = SimpleNamespace(acquire=lambda: _context(conn))
    monkeypatch.setattr(materialized_analytics, "get_pg_pool", AsyncMock(return_value=pool))
    monkeypatch.setattr(materialized_analytics, "can_view_insight_prices", AsyncMock(return_value=True))
    tenant = AsyncMock(return_value=TenantType.FACTORY)
    monkeypatch.setattr(persistence, "materialization_tenant_type", tenant)

    finished = asyncio.Event()

    async def repair(*args, **kwargs):
        await finished.wait()
        rows[0] = _stored_row("unknown", tenant_profile.TEMPLATE_SCHEMA_VERSION, fresh)

    refresh = AsyncMock(side_effect=repair)
    monkeypatch.setattr(hooks, "_trigger_materialization", refresh)
    # A price reader: the configured grant (patched above) plus a price-view role, as gold requires.
    request = Request({"type": "http", "headers": [], "state": {"factory_id": "F006", "role": "factory_super_admin"}})
    panel = await materialized_analytics.get_cached_analytics(5306, request)
    assert [r["code"] for r in panel["results"]] == ["monthly_trend"]
    assert panel["results"][0]["insight_text"] is None
    assert panel["results"][0]["kpis"] == rows[0]["kpi_values"]
    task = hooks._stale_refreshes[("F006", 5306)]
    try:
        in_flight = await persistence.load_materialization_results(pool, 5306, factory_id="F006")
        assert [(r["code"], r["insight_text"]) for r in in_flight] == [("monthly_trend", None)]
        assert hooks._stale_refreshes[("F006", 5306)] is task
    finally:
        finished.set()
        await task

    # A completed refresh leaves the retired row on disk without requeuing it.
    for _ in range(2):
        chat_rows = await persistence.load_materialization_results(pool, 5306, factory_id="F006")
        panel = await materialized_analytics.get_cached_analytics(5306, request)
        assert panel["results"] == chat_rows
        assert [(r["code"], r["insight_text"]) for r in chat_rows] == [("monthly_trend", fresh)]
    refresh.assert_awaited_once_with(5306, "F006", refresh_stale=True)

    events = [record.getMessage() for record in caplog.records if record.name == hooks.__name__]
    assert len(events) == 3
    assert "source=stale_read event=scheduled upload_id=5306" in events[0]
    assert "inflight=1" in events[0]
    assert "source=stale_read event=duplicate upload_id=5306" in events[1]
    assert "inflight=1" in events[1]
    assert "source=stale_read event=finished upload_id=5306" in events[2]
    assert "inflight=0" in events[2]
    assert ("F006", 5306) not in hooks._stale_refreshes

    for restaurant_type in (TenantType.RESTAURANT, TenantType.BRANCH):
        tenant.return_value = restaurant_type
        chat_rows = await persistence.load_materialization_results(pool, 5306, factory_id="F006")
        assert [(r["code"], r["insight_text"]) for r in chat_rows] == [
            ("monthly_trend", fresh), ("time_slot_revenue", stale),
        ]
    refresh.assert_awaited_once_with(5306, "F006", refresh_stale=True)


@pytest.mark.asyncio
async def test_llm_cache_reuses_same_data_and_separates_tenant_type_and_version(monkeypatch):
    settings = SimpleNamespace(llm_api_key="test-key")
    monkeypatch.setattr("config.get_settings", lambda: settings)
    store = {}

    @asynccontextmanager
    async def cache(key):
        async def save(payload):
            store[key] = payload

        yield SimpleNamespace(
            entry=SimpleNamespace(hit=key in store, value=store.get(key)),
            store=save,
        )

    generate = AsyncMock(return_value="已核对客户订单")
    monkeypatch.setattr(llm_materializer, "analysis_result", cache)
    monkeypatch.setattr(llm_materializer, "_generate_materialized_insights", generate)
    scope = AnalysisScope("F006", "system:materialization")

    async def run(tenant_type):
        return await llm_materializer.generate_llm_insights(
            [TemplateResult(code="monthly_trend", title="时间趋势", data={})],
            "unknown", factory_id="F006", cache_scope=scope, data_version=5306,
            tenant_type=TenantType(tenant_type),
        )

    assert await run("FACTORY") == await run("FACTORY") == "已核对客户订单"
    assert generate.await_count == 1
    await run("CENTRAL_KITCHEN")
    assert generate.await_count == 2
    monkeypatch.setattr(llm_materializer, "TEMPLATE_SCHEMA_VERSION", tenant_profile.TEMPLATE_SCHEMA_VERSION + 1)
    await run("FACTORY")
    assert generate.await_count == 3
