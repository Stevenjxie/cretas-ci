"""Fresh-process SmartBI route fixture. Only model transport and data sources are stubbed."""
from __future__ import annotations

import asyncio
import json
import os
import socket
import traceback
from contextlib import asynccontextmanager
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path
from types import SimpleNamespace
import sys

def serve(channel, url, redis_keys, signing_key):
    # Spawn does not inherit the parent fixture's socket guard. Only Redis is local.
    connect = socket.socket.connect

    def offline(sock, address):
        if isinstance(address, tuple) and address[0] not in {"localhost", "::1", "127.0.0.1"}:
            raise AssertionError("analysis worker must use the fake provider")
        return connect(sock, address)

    socket.socket.connect = offline
    os.environ["LLM_ALIYUN_ENABLED"] = "1"
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "smartbi"))
    os.environ["SMARTBI_ANALYSIS_REDIS_URL"] = url
    os.environ.pop("CHART_INSIGHT_DETERMINISTIC_FIRST", None)
    asyncio.run(_serve(channel, redis_keys, signing_key))


async def _serve(channel, redis_keys, signing_key):
    import pandas as pd
    import httpx
    from fastapi import FastAPI
    from httpx import ASGITransport, AsyncClient

    from auth_middleware import JWTAuthMiddleware
    import config
    from common import llm_router
    from llm.api import endpoints as llm_endpoints
    from smartbi.agent import api as dashboard, orchestrator, synthesis_engine
    from smartbi.agent.factbook import FactBook
    from smartbi.api import chart_insight, chat, cross_sheet, excel, financial_dashboard, insight, materialized_analytics, synthesis
    from smartbi.services import analytics_warmup, cross_sheet_aggregator, external_production
    from common import smartbi_analysis_cache as analysis_result_cache
    from smartbi.services.factory_charts import (
        captured_sources, conversation_store, engine, finance_auth, finance_sources,
        operational_sources, sources, trusted_business_sources,
    )
    from smartbi.services.insights import chart_insight_service, llm_client
    from smartbi.services.materialized_analytics import llm_materializer
    from services.insights import llm_client as llm_alias
    from services.llm_structure_analyzer import LLMStructureAnalyzer
    from services.parallel_processor import ParallelProcessor, SheetResult, WorkbookResult
    from services.structure_detector import StructureDetectionResult, StructureDetector
    from services.unified_analyzer import Insight, UnifiedAnalysisResult, UnifiedAnalyzer
    from tests.test_chart_insight_answer_cache import PATH as CHART_PATH

    for name, value in redis_keys.items():
        setattr(analysis_result_cache, name, value)
    os.environ["INTERNAL_API_SECRET"] = signing_key
    state = SimpleNamespace(calls=0, data=100, generation="初次结论", path="", saved=None)
    upstream_modes = {
        "provider-timeout", "provider-error", "provider-eof", "provider-length", "provider-complete",
        "provider-missing", "provider-filter",
    }

    def finish_fields():
        reason = {
            "provider-length": "length",
            "provider-filter": "content_filter",
            "provider-missing": None,
            "review-r2-synthesis-length": "length",
            "review-r2-synthesis-filter": "content_filter",
            "review-r2-synthesis-missing": None,
        }.get(state.generation, "stop")
        return {"finish_reason": reason} if reason is not None else {}
    settings = config.get_settings().model_copy(update={
        "llm_api_key": "fixture", "llm_base_url": "http://fixture.invalid", "llm_insight_model": "fixture",
        "llm_model": "fixture", "use_llm_first": True,
    })
    config.get_settings = lambda: settings
    dashboard.get_settings = lambda: settings
    insight.insight_generator.settings = settings
    chat.InsightGenerator.__init__ = lambda self: self.__dict__.update(settings=settings, model_override=None)

    async def fixture_price_grant(request):
        return request.state.role == "finance_manager"

    chart_insight.can_view_insight_prices = fixture_price_grant
    financial_dashboard.can_view_insight_prices = fixture_price_grant
    chat.can_view_insight_prices = fixture_price_grant
    synthesis.can_view_insight_prices = fixture_price_grant
    insight.can_view_insight_prices = fixture_price_grant
    cross_sheet.can_view_insight_prices = fixture_price_grant

    def text():
        state.calls += 1
        return f"{state.generation}。应根据实际记录复核变化。"

    def narrative(prompt):
        state.calls += 1
        if "正文用文字描述，不写任何数字" in prompt:
            if "Italian (it-IT)" in prompt:
                return "Controlla gli ordini nei negozi."
            if "English (en-US)" in prompt:
                return "Check the order activity at each store."
        if state.generation.startswith("review-2064-r2-verbatim|"):
            return state.generation.partition("|")[2]
        if state.generation.startswith("review-postdeploy-date-"):
            statement = state.generation.split("|", 1)[1]
            if "Italian (it-IT)" in prompt:
                return f"Il fatturato è di {state.data} CNY. {statement}"
            if "English (en-US)" in prompt:
                return f"The revenue is {state.data} CNY. {statement}"
            return f"营业收入为{state.data}元。{statement}"
        if state.generation != "review-invalid-language":
            if "Italian (it-IT)" in prompt:
                return f"Il fatturato è di {state.data} CNY."
            if "English (en-US)" in prompt:
                return f"The revenue is {state.data} CNY."
        suffix = "后续说明" if state.generation == "review-r2-synthesis-length" else ""
        return f"营业收入为{state.data}元。{suffix}"

    async def chart_model(ctx):
        text()
        return {"selections": [{"id": "F2" if state.generation == "更新结论" else "F1"}]}

    async def route_model(_slot, payload, **kwargs):
        if state.path.split("?", 1)[0] == CHART_PATH:
            return await real_call_chain(_slot, payload, **kwargs)
        if kwargs.get("content_validator"):
            provider = json.loads(payload["messages"][1]["content"])
            if state.generation == "review-r2-blacklake" and "每日良品量" not in provider["question"]:
                # Only the daily good-quantity question reaches the decision model here; every other question in
                # this fixture runs with the model unavailable so the keyword FALLBACK route stays covered.
                raise TimeoutError("fixture: decision model unavailable")
            text()
            index = 0 if state.generation == "初次结论" or state.generation.startswith("review-") else -1
            decision = {"selected_ids": [provider["catalog"][index]["id"]]}
            if provider.get("periodContext", {}).get("task") == "businessScope":
                decision.update(periodKind="inherit", periodText="", requiredFilter="", periods=[], subjectKind="none", subjectText="",
                                metrics=[{"text": provider["question"], "unit": "", "familyId": "production.output"}])
            content = json.dumps(decision)
            assert kwargs["content_validator"](content) is None
        elif state.path.endswith("/factory-recommendations"):
            provider = json.loads(payload["messages"][1]["content"])
            text()
            index = 0 if state.generation == "初次结论" else -1
            content = json.dumps({"rankings": [
                {"id": candidate["id"], "reason_code": candidate["allowed_reason_codes"][index]}
                for candidate in provider
            ]})
        elif "/api/excel/export/" in state.path:
            prompt = payload["messages"][0]["content"]
            if "你是一个数据修复专家" in prompt:
                content = json.dumps({"fixes_applied": [{"type": "add_note", "content": text()}]}, ensure_ascii=False)
            else:
                needs_fix = state.path.endswith("/validate-fix")
                content = json.dumps({"overall_ok": not needs_fix, "overall_summary": text(),
                                      "issues": ["格式需要补充备注"] if needs_fix else []}, ensure_ascii=False)
        elif state.generation.startswith("review-"):
            content = narrative(payload["messages"][0]["content"])
        else:
            content = text()
        return {"choices": [{"message": {"content": content}, **finish_fields()}]}

    def insight_json():
        return json.dumps({"insights": [{"type": "summary", "text": text()}]}, ensure_ascii=False)

    class ProviderResponse:
        status_code = 200

        async def aiter_lines(self):
            content = insight_json() if state.path.startswith("/api/insight/") else text()
            yield "data: " + json.dumps({"choices": [{"delta": {"content": content}}]}, ensure_ascii=False)
            if state.generation == "provider-timeout":
                raise httpx.ReadTimeout("fixture upstream timed out after sending a chunk")
            if state.generation == "provider-error":
                yield 'data: {"error":{"code":"fixture","message":"fixture SSE error"}}'
            elif state.generation != "provider-eof":
                yield "data: " + json.dumps({"choices": [{"delta": {}, **finish_fields()}]})
                yield "data: [DONE]"

    class Provider:
        async def post(self, url, **_kwargs):
            if state.path == "/api/chat/general-analysis-stream":
                text()
                content = '{"intent":"none"}'
            elif state.path.startswith("/api/insight/") or state.structured:
                content = insight_json()
            elif state.path.split("?", 1)[0] == CHART_PATH:
                content = json.dumps(await chart_model(state.chart_context), ensure_ascii=False)
            else:
                content = text()
            if state.generation == "provider-timeout":
                raise httpx.ReadTimeout("fixture upstream timeout")
            return httpx.Response(200, request=httpx.Request("POST", url), json={
                "model": "fixture", "choices": [{"message": {"content": content}, **finish_fields()}],
                "usage": {"total_tokens": 15},
            })

        @asynccontextmanager
        async def stream(self, *_args, **_kwargs):
            yield ProviderResponse()

    provider = Provider()
    real_structured_stream = llm_client.call_llm_stream
    real_plain_stream = llm_client.call_llm_stream_text
    real_raw_model = llm_client.call_llm
    real_call_chain = llm_router.call_chain
    real_chart_model = chart_insight_service.ChartInsightService._call_llm
    real_dashboard_stream = orchestrator.AgentOrchestrator._call_llm_stream
    real_synthesis_model = synthesis_engine.ComprehensiveSynthesisEngine._call_llm

    async def raw_model(*args, **kwargs):
        if "/materialize/" in state.path:
            return json.dumps({"insights": {"fixture": text()}}, ensure_ascii=False)
        if (state.path.startswith("/api/insight/") or state.structured
                or state.path == "/api/chat/general-analysis-stream"):
            return await real_raw_model(*args, **kwargs)
        return insight_json()

    async def structured_stream(*args, **kwargs):
        if state.generation in upstream_modes:
            async for chunk in real_structured_stream(*args, **kwargs):
                yield chunk
            return
        yield insight_json()
        kwargs["completion"].completed = True

    async def plain_stream(*args, **kwargs):
        if state.generation in upstream_modes:
            async for chunk in real_plain_stream(*args, **kwargs):
                yield chunk
            return
        yield text()
        kwargs["completion"].completed = True

    async def excel_model(*args, **kwargs):
        return json.dumps({
            "structure": {"header_rows": [0], "data_start_row": 1, "columns": [
                {"col_letter": "A", "col_index": 0, "name": "产品", "role": "dimension"},
                {"col_letter": "B", "col_index": 1, "name": "产量", "role": "measure", "data_type": "number"},
            ]},
            "insights": [text()],
        }, ensure_ascii=False)

    async def workbook_data(*args, **kwargs):
        return WorkbookResult(success=True, total_sheets=1, processed_sheets=1, sheets=[
            SheetResult(0, text(), True, detection_method="llm_fast", row_count=2),
        ])

    async def export_structure(self, raw_rows, merged_cells, sheet_name, total_rows, total_cols):
        text()
        return StructureDetectionResult(
            confidence=0.99, method="llm_fast", sheet_name=sheet_name, total_rows=total_rows,
            total_cols=total_cols, header_row_count=1, data_start_row=1, merged_cells=merged_cells,
        )

    async def unified_sheet(self, file_bytes, sheet_index, question, options):
        assert not options.use_cache and not options.save_to_cache
        return UnifiedAnalysisResult(success=True, insights=[
            Insight("summary", "总结", text(), None, "neutral", 5, model_generated=True),
        ])

    async def empty_source(*args, **kwargs):
        return [], [], []

    async def no_finance(*args, **kwargs):
        return finance_auth.NO_FINANCE_ACCESS

    async def dashboard_stream(self, *args, **kwargs):
        if state.generation in upstream_modes:
            async for event in real_dashboard_stream(self, *args, **kwargs):
                yield event
            return
        output = narrative(self._output_prompt()) if state.generation.startswith("review-") else text()
        yield {"text": output, "tokens": 15}
        yield {"completed": True}

    async def chart_upstream(self, ctx):
        state.chart_context = ctx
        return await real_chart_model(self, ctx)

    async def synthesis_model(self, *args, **kwargs):
        if state.generation.startswith("review-"):
            return await real_synthesis_model(self, *args, **kwargs)
        return text(), 15

    async def dashboard_call(slot, payload, **kwargs):
        if state.generation.startswith("review-"):
            return await route_model(slot, payload, **kwargs)
        return await real_call_chain(slot, payload, **kwargs)

    async def noop(*args, **kwargs):
        return None

    async def budget(*args, **kwargs):
        return SimpleNamespace(blocked=False, tokens_used=15, tokens_cap=1000)

    class Connection:
        async def fetchrow(self, sql, *args):
            if "distillation_samples" in sql:
                return {"quality": 5, "metadata": {"permission_tier": "finance_visible"}}
            return {"factory_id": "CACHE-TEST-A", "row_count": 2}

        async def fetch(self, *args):
            return []

        async def execute(self, sql, *args):
            assert "factory_id" in sql

    @asynccontextmanager
    async def connection():
        yield Connection()

    async def pool():
        return SimpleNamespace(acquire=connection)

    async def current_dashboard_data(*args):
        return {"finance": {"total_revenue": state.data, "bill_count": 2, "store_count": 1},
                "top_products": [], "discount_breakdown": []}

    async def current_facts(self, _factory, _date_range, _plan, *, period, **_kwargs):
        return FactBook(finance={"total_revenue": state.data, "bill_count": 2}, period=period)

    async def sheet_data(self, upload_id, factory_id):
        assert factory_id == "CACHE-TEST-A"
        return [{"科目": "营业收入", "金额": state.data + upload_id}, {"科目": "营业成本", "金额": 40}]

    async def materialize(*args, _out_ctx=None):
        if _out_ctx is not None:
            _out_ctx["schema"] = SimpleNamespace(domain=SimpleNamespace(value="unknown"))
        return [SimpleNamespace(code="fixture", applies=True, error=None, llm_insight=None, value=state.data)]

    async def save_materialization(*args, schema_version):
        assert schema_version == 2
        rows = args[-1]
        assert rows[0].llm_insight
        state.saved = rows[0].llm_insight
        return 1

    async def configured_blacklake(factory_id):
        if state.generation == "review-r2-blacklake-source-unavailable":
            raise OSError("fixture: production source probe failed")
        return state.generation == "review-r2-blacklake" and factory_id == "CACHE-TEST-A"

    async def blacklake_snapshot(factory_id, start, end, *, configured_source):
        assert factory_id == "CACHE-TEST-A" and configured_source
        assert (start, end) == (date(2025, 1, 1), date(2025, 12, 31))
        return external_production.ExternalProduction(datetime(2025, 1, 2, tzinfo=timezone.utc), [{
            "report_date": start, "product_code": "FIXTURE-01", "product_name": "Fixture product",
            "process_name": external_production.FINISHED_PROCESS, "unit": "kg",
            "good_qty": Decimal(state.data), "defect_qty": Decimal(0),
        }])

    def build_charts(datasets, *_args):
        if state.generation == "review-r2-blacklake":
            # Preserve the review fixture's good-quantity-only chart catalogue.
            dataset, = datasets
            assert dataset.source.startswith(external_production.SOURCE_KEY + " · ")
            row = dataset.frame.iloc[0]
            return [{
                "id": "blacklake-good", "analysis": {"familyId": f"{external_production.SOURCE_KEY}.finished.good"},
                "title": "成品入库每日良品量", "domain": "生产", "metric": "良品量", "unit": row["单位"],
                "priority": "required", "source": dataset.source,
                "tableData": [{"label": row["日期"], "value": row["良品数"]}],
                "kpis": [{"label": "合计", "value": row["良品数"], "unit": row["单位"]}],
            }], []
        return [{
            "id": "fixture", "metric": "合计", "domain": "生产", "priority": "required",
            "chart": {"chartType": "bar"}, "kpis": [{"value": state.data}],
        }], []

    real_recommendations = financial_dashboard.factory_recommendations

    async def native_probe_source(*args, **kwargs):
        # A native/upload candidate that a configured Blacklake catalogue must never contain (build_charts asserts it).
        frame = pd.DataFrame({"日期": ["2025-01-01"], "良品数": [999]})
        return [engine.Dataset(frame, "本厂业务系统 · native-probe")], [], []

    async def recommendations(body, request):
        if state.generation.startswith("review-r2-blacklake"):
            # B130-R3: configured Blacklake must not fall back to native/upload data. The catalogue is the real
            # configured_source path (Blacklake datasets); a request that is not in configured-Blacklake mode still fails.
            assert getattr(request.state, "configured_blacklake_catalogue", False) is True,                 "Configured Blacklake must not fall back to a native request"
            assert body.source == "business"
            return await real_recommendations(body, request)
        data = {"factoryId": request.state.factory_id, "source": body.source,
                "period": {"label": "2025年", "year": body.year, "periodType": body.period_type,
                           "startMonth": body.start_month, "endMonth": body.end_month}, "subjects": []}
        candidates = []
        for name, family, metric, count in (
            ("trend", "production.output", "生产趋势", state.data),
            ("quality", "quality.pass", "质量表现", state.data + 1),
        ):
            candidates.append({
                "id": name, "analysis": {"familyId": family}, "title": metric, "domain": "生产",
                "metric": metric, "unit": "件", "priority": "required", "source": "fixture",
                "chart": {"chartType": "bar", "echartsOption": {"series": [{"data": [count]}]}},
                "kpis": [{"label": "合计", "value": count, "unit": "件"}],
                "detailSnapshotKey": f"fixture-version-{state.data}",
            })
        if state.generation == "review-r2-daily":
            trend = candidates[0]
            trend["tableData"] = [{"label": "2025-01-01", "value": state.data},
                                  {"label": "2025-01-02", "value": state.data - 10}]
            trend["kpis"][0]["value"] = sum(row["value"] for row in trend["tableData"])
        return {"success": True, "data": {**data, "recommendations": candidates}}

    llm_router.call_chain = route_model
    llm_router.get_llm_http_client = lambda: provider
    llm_router._client_for = lambda _account: provider
    llm_router._refuse_reason = lambda *_: None
    llm_router.CB_THRESHOLD = 10  # Repeated timeout probes must still reach the fixture transport.
    llm_router._provider_config = lambda _account: ("http://fixture.invalid", "fixture")
    llm_router.prefetch_names_for_request = noop
    llm_router.reset_prefetched_names = lambda _token: None
    for slot in (llm_router.SLOT.CHAT, llm_router.SLOT.INSIGHTS, llm_router.SLOT.CHART):
        llm_router.SLOT_MODELS[slot] = [("openai", "gpt-4.1-mini")]
    for client in (llm_client, llm_alias):
        client.call_llm = raw_model
        client.call_llm_stream = structured_stream
        client.call_llm_stream_text = plain_stream
    chart_insight_service.ChartInsightService._call_llm = chart_upstream
    chart_insight_service.ChartInsightService._read_corpus_cache = noop
    chart_insight_service.persist_distillation_sample = noop
    chart_insight._service = chart_insight_service.ChartInsightService(
        await pool(), SimpleNamespace(check_budget=budget, consume=noop),
    )
    dashboard.get_pg_pool = pool
    orchestrator.AgentBudgetTracker.check_budget = budget
    orchestrator.AgentBudgetTracker.consume = budget
    orchestrator.AgentOrchestrator._gather_data = current_dashboard_data
    orchestrator.AgentOrchestrator._call_llm_stream = dashboard_stream
    orchestrator.call_chain = dashboard_call
    orchestrator._capture_insight_distillation = noop
    synthesis.get_pg_pool = pool
    # These fixtures exercise the existing restaurant narrative/cache contract.
    from tests.synthesis_tenant_fixtures import restaurant_metadata_pool
    dashboard.get_cretas_pool = restaurant_metadata_pool
    synthesis_engine.call_chain = route_model
    synthesis_engine.ComprehensiveSynthesisEngine._build_factbook = current_facts
    synthesis_engine.ComprehensiveSynthesisEngine._call_llm = synthesis_model
    synthesis_engine.ComprehensiveSynthesisEngine._capture_distillation = noop
    # The API imports this service through the historical `services` alias.
    from services import cross_sheet_aggregator as cross_sheet_alias
    cross_sheet_aggregator.CrossSheetAggregator._fetch_sheet_data = sheet_data
    cross_sheet_alias.CrossSheetAggregator._fetch_sheet_data = sheet_data
    materialized_analytics.get_pg_pool = pool
    import smartbi.config
    smartbi.config.get_cretas_pool = restaurant_metadata_pool
    smartbi.config.get_pg_pool = pool
    async def materialization_tenant_type(factory_id):
        from smartbi_compat.tenant import TenantType
        from tests.test_chart_insight_answer_cache import FACTORY

        assert factory_id == FACTORY
        return TenantType.FACTORY

    materialized_analytics.materialization_tenant_type = materialization_tenant_type
    materialized_analytics.materialize_upload = materialize
    materialized_analytics.save_materialization_results = save_materialization
    orchestrator.NarrativeCacheService.invalidate_on_upload = noop
    analytics_warmup.warmup_factory_insights = noop
    llm_materializer._persist_distillation_sample = noop
    llm_materializer._summarize_result_for_prompt = lambda row: {"code": row.code, "value": row.value}
    chat._capture_qa_distillation = noop
    financial_dashboard.factory_recommendations = recommendations
    external_production.has_configured_blacklake = configured_blacklake
    external_production.load_external_production = blacklake_snapshot
    conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    for source in (sources, finance_sources, operational_sources, captured_sources, trusted_business_sources):
        source.load = empty_source
    async def native_or_empty(*args, **kwargs):
        if state.generation.startswith("review-r2-blacklake"):
            return await native_probe_source()
        return [], [], []

    sources.load = native_or_empty
    from smartbi.services.factory_charts import detail_store

    real_register_shared = detail_store.register_shared

    async def register_shared(candidates, *args):
        # The shared PG detail store is not part of this worker's property; every other generation keeps the real one.
        if state.generation.startswith("review-r2-blacklake"):
            return candidates
        return await real_register_shared(candidates, *args)

    detail_store.register_shared = register_shared
    finance_auth.factory_finance_access = no_finance
    engine.build = build_charts
    from services import llm_structure_analyzer
    llm_structure_analyzer.get_settings = lambda: settings
    LLMStructureAnalyzer._call_llm = excel_model
    ParallelProcessor.process_workbook = workbook_data
    StructureDetector._detect_with_llm_fast = export_structure
    UnifiedAnalyzer.__init__ = lambda self: None
    UnifiedAnalyzer.analyze = unified_sheet
    UnifiedAnalyzer.close = noop
    from smartbi.services import llm_fallback_logger
    llm_fallback_logger.log_fallback = noop

    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=signing_key)
    for router, prefix in (
        (chart_insight.router, "/api/smartbi"), (dashboard.router, "/api/smartbi"),
        (financial_dashboard.router, "/api/smartbi/financial-dashboard"), (insight.router, "/api/insight"),
        (cross_sheet.router, "/api/smartbi"), (materialized_analytics.router, "/api/smartbi"),
        (synthesis.router, "/api/smartbi"), (chat.router, "/api/chat"),
        (excel.router, "/api/excel"), (llm_endpoints.router, "/api/llm"),
    ):
        app.include_router(router, prefix=prefix)

    channel.send(os.getpid())
    synthesis_contract_version = synthesis_engine.SYNTHESIS_CONTRACT_VERSION
    legacy_versions = {"review-postdeploy-date-legacy-v1": "factory-dimensions-v1",
                       "review-postdeploy-date-legacy-v2": "factory-dimensions-v2"}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://fixture") as client:
        while (message := await asyncio.to_thread(channel.recv)) is not None:
            method, path, headers, body, data, generation = message
            state.path, state.data, state.generation = path, data, generation
            # Generate an old cache key without changing the request or the facts.
            synthesis_engine.SYNTHESIS_CONTRACT_VERSION = legacy_versions.get(
                generation.partition("|")[0], synthesis_contract_version,
            )
            state.structured = path == "/api/chat/general-analysis" and bool((body or {}).get("data"))
            state.saved = None
            before = state.calls
            if body is not None and "file_bytes" in body and path.startswith("/api/excel/"):
                kwargs = {"files": {"file": ("fixture.xlsx", body["file_bytes"])}, "data": body.get("form", {})}
            else:
                kwargs = {"json": body} if body is not None else {}
            try:
                response = await client.request(method, path, headers=headers, **kwargs)
                channel.send((response.status_code, response.text, state.calls - before, state.saved))
            except Exception:
                channel.send((500, traceback.format_exc(), state.calls - before, state.saved))
