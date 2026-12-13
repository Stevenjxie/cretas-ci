"""Trust and response contracts for server-originated chart facts."""
import json
import os
from dataclasses import replace
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock
from uuid import uuid4

import pandas as pd
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient, MockTransport, Response

from auth_middleware import JWTAuthMiddleware
from common import llm_client, llm_router, smartbi_analysis_cache as storage
from smartbi.api import chart_insight, financial_dashboard
from smartbi.services.insights import chart_facts, chart_insight_service
from smartbi.services.insights.chart_source import ChartMeasure, match_upload_chart
from tests.analysis_cache_fixtures import MemoryCache, analysis_cache  # noqa: F401
from tests.test_chart_insight_answer_cache import FACTORY, PATH, SECRET, headers, payload


def context(values, labels, **options):
    return chart_insight_service.ChartInsightContext(
        "LINE", "time", "quantity", "sum", "factory", "", "finance_visible", FACTORY,
        values, labels, series_unit="kg", **options,
    )


def test_missing_provenance_is_never_operating():
    raw = context([78123, 20000], ["华南", "华东"], source_class="unknown")
    assert {f.relation for f in chart_facts.build_facts(raw)} == {"highest", "lowest"}
    assert all(f.unit == "" for f in chart_facts.build_facts(raw))
    assert not chart_facts.build_facts(replace(raw, permission_tier="finance_hidden"))
    assert chart_insight_service.CHART_PROMPT_VERSION == "chart-insight-v7-dimension"


def test_calendar_and_neutral_direction():
    chart = context([60, 20, 30], ["2026-03", "2026-01", "2026-02"])
    facts = {fact.relation: fact for fact in chart_facts.build_facts(chart)}
    assert facts["first_last_difference"].value == 40
    assert facts["adjacent_difference"].value == 30
    unknown = replace(chart, series_labels=["甲月", "乙月", "丙月"])
    assert not any(f.periods and len(f.periods) == 2 for f in chart_facts.build_facts(unknown))
    tiny = replace(chart, series_values=[10000, 10000.1], series_labels=["1月", "2月"])
    percentage = next(f for f in chart_facts.build_facts(tiny) if f.relation == "adjacent_percent")
    assert percentage.direction == "flat"
    assert "上升" not in chart_facts.render_fact(percentage, "zh-CN")


def test_program_prefix_once_and_no_subtotal_denominator():
    chart = context([30, 70, 100], ["华南", "华东", "合计"])
    facts = chart_facts.build_facts(replace(chart, x_dim="category"))
    prose = chart_facts.render_selection([(fact, "") for fact in facts], "zh-CN")
    assert prose.count("数量合计 · ") == 1 and "合计最高" not in prose
    assert not any(f.relation == "share" for f in facts)


def test_registry_must_reproduce_the_plot():
    frame = pd.DataFrame({"key": ["A", "A", "B"], "metric": [30, 41, 29]})
    field = {"original_name": "metric", "standard_name": "order_count", "agg_strategy": "sum"}
    dimensions = [{"original_name": "key", "is_time": False}]
    matched = match_upload_chart(frame, [], [field], dimensions, ["A", "B"], [71, 29])
    assert matched and matched.price_class == "operating" and matched.unit == "单"
    assert match_upload_chart(frame, [], [field], dimensions, ["A", "B"], [78123, 29]) is None
    assert match_upload_chart(frame, [], [field], dimensions, ["A", "B"], [35.5, 29]) is None


def test_stacked_total_requires_registered_breakdown_even_if_totals_match():
    frame = pd.DataFrame({"key": ["A", "A", "B", "B"], "group": ["G1", "G2", "G1", "G2"], "metric": [9, 5, 6, 17]})
    field = {"original_name": "metric", "standard_name": "order_count", "agg_strategy": "sum"}
    dim = {"original_name": "key", "is_time": False, "confirmed_standard": "store_name"}
    stack_field = {"original_name": "group", "standard_name": "department", "confirmed_standard": "department",
                   "is_dimension": True, "is_time": False}
    groups = [("G1", [9, 6]), ("G2", [5, 17])]
    assert match_upload_chart(frame, [stack_field], [field], [dim], ["A", "B"], [14, 23], groups).stack_field == "group"
    assert match_upload_chart(frame, [], [field], [dim], ["A", "B"], [14, 23], groups) is None
    fake = [("G1", [8, 6]), ("G2", [6, 17])]
    assert match_upload_chart(frame, [stack_field], [field], [dim], ["A", "B"], [14, 23], fake) is None


@pytest.fixture
async def chart_endpoint(monkeypatch, analysis_cache):
    policy = AsyncMock(return_value=True)
    monkeypatch.setattr(chart_insight, "can_view_insight_prices", policy)
    monkeypatch.setattr(financial_dashboard, "can_view_insight_prices", policy)
    budget = SimpleNamespace(check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)),
                             consume=AsyncMock())
    service = chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget)
    provider = AsyncMock(return_value={"selections": [{"id": "F1"}, {"id": "F2"}]})
    monkeypatch.setattr(service, "_call_llm", provider)
    monkeypatch.setattr(chart_insight, "_service", service)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    app.include_router(financial_dashboard.router, prefix="/api/smartbi/financial-dashboard")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, policy, provider, budget, service


@pytest.mark.parametrize("stream", [False, True])
async def test_paid_generation_revoked_before_transport(chart_endpoint, stream):
    client, policy, provider, budget, _ = chart_endpoint

    async def revoke(_):
        policy.return_value = False
        return {"selections": [{"id": "F1"}]}

    provider.side_effect = revoke
    request = payload(dataset_id=None, series_values=[78123, 20000], y_metric="quantity")
    first = await client.post(PATH, json=request, headers=headers(stream=stream))
    assert "PERMISSION_DENIED" in first.text and "78,123" not in first.text
    denied = await client.post(PATH, json=request, headers=headers())
    assert denied.json()["code"] == "PERMISSION_DENIED"
    policy.return_value = True
    allowed = await client.post(PATH, json=request, headers=headers())
    assert allowed.json()["data"]["cacheHit"] and "78,123.00" in allowed.text
    provider.assert_awaited_once()
    budget.consume.assert_awaited_once()


async def test_revocation_during_source_resolution_stops_json_before_provider(chart_endpoint, monkeypatch):
    client, policy, provider, budget, _ = chart_endpoint

    async def resolve(*_):
        policy.return_value = False
        return ChartMeasure("revenue", "元", "monetary", "sum", False)

    monkeypatch.setattr(chart_insight, "resolve_upload_chart", resolve)
    response = await client.post(PATH, json=payload(series_values=[78123, 20000]), headers=headers())
    assert response.json()["code"] == "PERMISSION_DENIED" and "78123" not in response.text
    provider.assert_not_awaited()
    budget.consume.assert_not_awaited()


@pytest.mark.parametrize("daily", [True, False])
async def test_blacklake_query_replays_source_for_actor_without_price(chart_endpoint, monkeypatch, daily):
    client, policy, provider, _, _ = chart_endpoint
    policy.return_value = False
    collected = datetime(2026, 11, 20, tzinfo=timezone.utc)
    source = SimpleNamespace(collected_at=collected, rows=[
        {"report_date": date(2026, 11, day), "process_name": "成品入库", "unit": "KG",
         "product_code": code, "product_name": name, "good_qty": Decimal(value)}
        for day, code, name, value in [(18, "P1", "样品一", 10), (19, "P2", "样品二", 15)]
    ])
    loader = AsyncMock(return_value=source)
    monkeypatch.setattr("smartbi.services.external_production.load_external_production", loader)
    filters = [collected.isoformat(), "2026-11-18/2026-11-20", "KG"]
    request = payload(dataset_id=None, rules_only=True, series_values=[10, 15], business_query_id="blacklake_good_rank",
                      series_labels=["样品一 · P1", "样品二 · P2"])
    if daily:
        filters += ["成品入库", None]
        request.update(business_query_id="blacklake_good_daily", series_labels=["2026-11-18", "2026-11-19"])
    request["data_version"] = json.dumps(filters)
    answer = await client.post(PATH, json=request, headers=headers(stream=True))
    assert "event: preview" in answer.text and "event: final" in answer.text and "15.00 KG" in answer.text
    loader.assert_awaited_once_with(FACTORY, date(2026, 11, 18), date(2026, 11, 20))
    forged = await client.post(PATH, json=dict(request, series_values=[78123, 15]), headers=headers(stream=True))
    assert "PERMISSION_DENIED" in forged.text and "preview" not in forged.text and "78123" not in forged.text
    provider.assert_not_awaited()


@pytest.mark.parametrize("locale,metric,low,flat,missing", [
    ("zh-CN", "销售额（元）", "等 5 天并列最低", "各日持平", "指标名缺失"),
    ("en-US", "Sales（元）", "and others (5 days in total) tied for lowest", "All days were equal", "Metric name missing"),
    ("it-IT", "Vendite（元）", "e altri (5 giorni in totale) sono a pari merito con il valore più basso",
     "Valore invariato ogni giorno", "Nome della metrica mancante"),
], ids=["zh", "en", "it"])
@pytest.mark.parametrize("case", ["ties", "flat", "missing"])
async def test_b289_sales_trend_sentence(chart_endpoint, locale, metric, low, flat, missing, case):
    client, policy, provider, *_ = chart_endpoint
    values = [1422.46] * 5 + [1702.6] * 18 if case == "ties" else [1702.6] * 18
    labels = [f"2026-08-{i+1:02}" for i in range(len(values))]
    body = payload(dataset_id=None, rules_only=True, chart_type="LINE", x_dim="time", y_metric="other",
                   domain="restaurant", aggregation="unknown", data_pattern="source-required",
                   series_values=values, series_labels=labels, series_metric="" if case == "missing" else metric)
    body.pop("data_version")
    auth = {**headers(), "Accept-Language": locale}
    answer = await client.post(PATH, json=body, headers=auth)
    finding = answer.json()["data"]["finding"]
    assert finding.startswith((missing if case == "missing" else metric) + " · ")
    assert ("1.702,60" if locale == "it-IT" else "1,702.60") in finding
    if case == "ties":
        assert low in finding and "18" in finding
        assert [label for label in labels if label in finding] == labels[:3] + labels[5:8]
    else:
        assert flat in finding and "2026-" not in finding
    policy.return_value = False
    denied = await client.post(PATH, json=body, headers=auth)
    assert denied.json()["code"] == "PERMISSION_DENIED" and denied.json()["data"] is None
    provider.assert_not_awaited()


@pytest.mark.parametrize("locale,output,quality,cost", [
    ("it-IT", "Produzione giornaliera（kg）", "Tasso di conformità（%）", "Costo giornaliero（元）"),
    ("en-US", "Daily output（kg）", "Pass rate（%）", "Daily cost（元）"),
    ("zh-CN", "日产量（kg）", "合格率（%）", "日成本（元）"),
])
@pytest.mark.parametrize("kind", ["production", "quality", "cost"])
async def test_factory_trend_metric_label(chart_endpoint, locale, output, quality, cost, kind):
    # B712: captured Italian labels and extrema, reduced series in chartFactRequest shape.
    client, *_ = chart_endpoint
    metric, dates, values = {
        "production": (output, ["2026-10-01", "2026-10-03"], [17021.16, 2568]),
        "quality": (quality, ["2026-10-07", "2026-10-31"], [85.9, 99.6]),
        "cost": (cost, ["2026-10-01", "2026-10-02"], [120, 140]),
    }[kind]
    body = {
        "chart_type": "BAR" if kind == "cost" else "LINE",
        "x_dim": "category" if kind == "cost" else "time",
        "y_metric": "other", "aggregation": "unknown", "domain": "factory",
        "data_pattern": "source-required", "permission_tier": "finance_visible",
        "factory_id": FACTORY, "series_values": values, "series_labels": dates, "series_metric": metric,
    }
    answer = await client.post(PATH, json=body, headers={**headers(), "Accept-Language": locale})
    assert answer.status_code == 200
    finding = answer.json()["data"]["finding"]
    assert finding.startswith(metric + " · "), finding


@pytest.mark.parametrize("invalid", ["a\nb", "<script>", "à" * 41, "a×b", "a÷b"])
def test_display_metric_rejects_invalid_labels(invalid):
    assert chart_insight._display_metric(invalid) == ""


async def test_b484_unverified_yield_trend_rules_path_leads_with_low_days(chart_endpoint):
    """B484: 良品率趋势 (来源未核实, 有「当天无报工」空点) 的图下文字: 指标名是「良品率」不是「指标」,
    先说最低日和明显偏低的日期, 不再只剩「10-31为 99.50」。"""
    client, *_ = chart_endpoint
    labels = ["10-01", "10-02", "10-03", "10-07", "10-08", "10-09", "10-30", "10-31"]
    values = [99.0, 99.5, None, 86.0, 99.2, 99.4, 90.0, 99.5]
    request = payload(dataset_id=None, rules_only=True, chart_type="LINE", x_dim="time", y_metric="other",
                      aggregation="unknown", data_pattern="source-required", series_values=values,
                      series_labels=labels, series_metric="良品率（%）")
    request.pop("data_version")
    answer = await client.post(PATH, json=request, headers=headers())
    finding = answer.json()["data"]["finding"]
    assert finding.startswith("良品率（%） · 10-07最低"), finding
    assert "10-30明显低于平均值" in finding and "指标" not in finding
    assert finding.index("最低") < finding.index("明显低于") < finding.index("最高")


@pytest.mark.parametrize("result", [None, {"selections": []}, chart_insight_service._IncompleteChartAnswer(), RuntimeError("78123")])
async def test_failed_model_is_temporarily_cached_without_exposing_token(chart_endpoint, monkeypatch, result):
    client, _, provider, budget, _ = chart_endpoint
    clock = SimpleNamespace(now=1_000.0)
    monkeypatch.setattr(chart_insight_service, "time", SimpleNamespace(time=lambda: clock.now))
    if isinstance(result, Exception):
        provider.side_effect = result
    else:
        provider.return_value = result
    request = payload(dataset_id=None)
    for _ in range(2):
        response = await client.post(PATH, json=request, headers=headers())
        assert response.json()["code"] == "RESULT_UNAVAILABLE"
        assert "cacheToken" not in response.text and "78123" not in response.text
    provider.assert_awaited_once()
    budget.consume.assert_awaited_once()
    clock.now += 31
    provider.side_effect = None
    provider.return_value = {"selections": [{"id": "F1"}]}
    assert (await client.post(PATH, json=request, headers=headers())).json()["data"]["finding"]
    assert provider.await_count == budget.consume.await_count == 2


async def test_chart_errors_and_manual_finance_do_not_echo_amounts(chart_endpoint, monkeypatch):
    client, policy, provider, _, service = chart_endpoint
    invalid = await client.post(PATH, json=payload(series_values=["78123 元", 2]), headers=headers())
    assert invalid.status_code == 422 and "78123" not in invalid.text
    assert invalid.json()["code"] == "INVALID_CHART_INPUT"
    monkeypatch.setattr(service, "get_insight", AsyncMock(side_effect=RuntimeError("78123")))
    crash = await client.post(PATH, json=payload(), headers=headers())
    assert crash.status_code == 500 and "78123" not in crash.text
    policy.return_value = False
    manual_model = AsyncMock()
    monkeypatch.setattr(financial_dashboard, "_analyze_chart", manual_model)
    denied = await client.post("/api/smartbi/financial-dashboard/analyze",
                               json={"chart_type": "line", "analysis_context": "78123 元"}, headers=headers())
    assert denied.status_code == 403 and json.loads(denied.content)["code"] == "PERMISSION_DENIED"
    manual_model.assert_not_awaited()
    provider.assert_not_awaited()


async def test_revocation_before_sse_preview_stops_generation(chart_endpoint, monkeypatch):
    client, policy, provider, _, _ = chart_endpoint
    policy.side_effect = [True, False]
    monkeypatch.setattr(chart_insight, "resolve_upload_chart", AsyncMock(
        return_value=ChartMeasure("quantity", "kg", "operating", "sum", True),
    ))
    response = await client.post(PATH, json=payload(chart_type="LINE", series_labels=["2026-01", "2026-02"]),
                                 headers=headers(stream=True))
    assert "event: preview" not in response.text
    assert "PERMISSION_DENIED" in response.text
    provider.assert_not_awaited()


async def test_registered_dimensions_and_revocation_at_http_boundaries(chart_endpoint, analysis_cache, monkeypatch):
    dsn = os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        if os.getenv("CI"):
            pytest.fail("SMARTBI_PG_DSN is required on CI")
        pytest.skip("no isolated PostgreSQL configured")
    asyncpg = pytest.importorskip("asyncpg")
    client, policy, _, budget, _ = chart_endpoint
    conn = await asyncpg.connect(dsn)
    schema = "chart_dim_" + uuid4().hex
    # The migration grants to the application role, which a bare CI database does not have.
    await conn.execute("""DO $$ BEGIN
        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'smartbi_user') THEN
            CREATE ROLE smartbi_user NOLOGIN;
        END IF;
    END $$""")
    await conn.execute(f"CREATE SCHEMA {schema}")
    try:
        async with asyncpg.create_pool(dsn, min_size=1, max_size=2, server_settings={"search_path": schema}) as pg:
            ddl = Path(__file__).resolve().parents[1] / "smartbi/database/migrations/V20260531_01__smart_bi_distillation_samples.sql"
            await pg.execute(ddl.read_text(encoding="utf-8"))
            await pg.execute("""
                CREATE TABLE smart_bi_pg_excel_uploads (id int PRIMARY KEY, factory_id text);
                CREATE TABLE smart_bi_pg_field_definitions (upload_id int, original_name text, standard_name text,
                    is_measure bool, is_dimension bool, is_time bool, agg_strategy text);
                CREATE TABLE smart_bi_mapping_review_queue (upload_id int, factory_id text, column_name text,
                    review_status text, user_confirmed_standard text, chart_source_attested bool);
                CREATE TABLE smart_bi_dynamic_data (id serial, upload_id int, row_data jsonb, row_index int);
            """)
            factory = "SEED_F"
            prompts = []
            wire = []
            revoke_on_wire = False
            revoke_before_wire = False

            def receive_outbound(request):
                assert request.url.host == "provider.invalid"
                wire.append(json.loads(request.content))
                if revoke_on_wire:
                    policy.return_value = False
                return Response(200, json={"choices": [{"finish_reason": "stop", "message": {"content": '{"selections":[{"id":"F1"}]}'}}]})

            async def outbound(_slot, body):
                prompts.append(body["messages"][1]["content"])
                if revoke_before_wire:
                    policy.return_value = False
                async with AsyncClient(transport=MockTransport(receive_outbound)) as transport:
                    guarded = llm_client._RedactingLLMClient(transport)
                    return (await guarded.post("https://provider.invalid/v1/chat/completions", json=body)).json()

            monkeypatch.setattr("smartbi.config.get_pg_pool", AsyncMock(return_value=pg))
            monkeypatch.setattr(chart_insight_service, "_may_capture_factory_chart", AsyncMock(return_value=True))
            monkeypatch.setattr(chart_insight, "_service", chart_insight_service.ChartInsightService(pg, budget))
            monkeypatch.setattr(llm_router, "call_chain", outbound)
            monkeypatch.setenv("SMARTBI_DISTILL_CAPTURE", "1")
            monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)
            monkeypatch.setattr(llm_client, "_egress_factory", lambda: factory)
            monkeypatch.setattr(llm_client, "_process_secret_clause_needed", AsyncMock(return_value=True))
            monkeypatch.setattr(llm_client, "_egress_redaction_on", AsyncMock(return_value=True))
            monkeypatch.setattr(llm_client, "_names_for_this_request", AsyncMock(return_value=[]))

            async def counts():
                cache = len(analysis_cache.values) if isinstance(analysis_cache, MemoryCache) else await analysis_cache.hlen(storage._VALUES)
                return len(prompts), len(wire), cache, await pg.fetchval("SELECT COUNT(*) FROM smart_bi_distillation_samples")

            async def seed(dataset, role, labels, *, mode="sum", confirm=True):
                is_time = role == "order_date"
                await pg.execute("INSERT INTO smart_bi_pg_excel_uploads VALUES ($1,$2)", dataset, factory)
                await pg.executemany("INSERT INTO smart_bi_pg_field_definitions VALUES ($1,$2,$3,$4,$5,$6,$7)", [
                    (dataset, "axis", role, role == "serial_number", not is_time and role != "serial_number", is_time, None),
                    (dataset, "measure", "order_count", True, False, False, mode),
                ])
                await pg.executemany("INSERT INTO smart_bi_mapping_review_queue VALUES ($1,$2,$3,$4,$5,true)", [
                    (dataset, factory, "axis", "CONFIRMED" if confirm else "PENDING", role),
                    (dataset, factory, "measure", "CONFIRMED", "order_count"),
                ])
                await pg.executemany("INSERT INTO smart_bi_dynamic_data (upload_id,row_data,row_index) VALUES ($1,$2,$3)", [
                    (dataset, json.dumps({"axis": label, "measure": value}), index)
                    for index, (label, value) in enumerate(zip(labels, [97, 23]))
                ])
                return payload(factory_id=factory, dataset_id=dataset, series_labels=labels, series_values=[97, 23])

            async def send(body, stream=True):
                return await client.post(PATH, json=body, headers=headers(factory=factory, stream=stream))

            policy.return_value = False
            for dataset, role, labels, mode in [
                (510, "store_name", ["门店甲", "门店乙"], "sum"),
                (511, "serial_number", ["12345", "20261120"], "sum"),
                (525, "order_date", ["2026-11-06", "2026-11-02"], "sum"),
                (526, "department", ["甲班组", "乙班组"], "avg"),
            ]:
                body = await seed(dataset, role, labels, mode=mode)
                reply = await send(body)
                assert "event: preview" in reply.text and "event: final" in reply.text
                assert labels[0] in reply.text and "97.00 单" in reply.text
                if mode == "avg":
                    assert "数量平均" in reply.text
            assert await counts() == (4, 4, 4, 4)

            denied_cases = [
                (522, "category", ["(92,537.45)", "乙"], True),
                (523, "category", ["92,537.45 CR", "乙"], True),
                (527, "category", ["看似正常甲店", "乙店"], True),
                (528, "unlisted_role", ["甲", "乙"], True),
                (529, "store_name", ["甲", "乙"], False),
            ]
            for dataset, role, labels, confirm in denied_cases:
                body = await seed(dataset, role, labels, confirm=confirm)
                reply = await send(body)
                assert "event: preview" not in reply.text and "PERMISSION_DENIED" in reply.text
                assert (await send(body, False)).json()["code"] == "PERMISSION_DENIED"
                assert await counts() == (4, 4, 4, 4)

            visible = await seed(530, "store_name", ["授权前甲店", "乙店"])
            original_resolve = chart_insight.resolve_upload_chart

            async def resolve_then_revoke(*args):
                resolved = await original_resolve(*args)
                assert resolved is not None
                policy.return_value = False
                return resolved

            policy.return_value = True
            with monkeypatch.context() as inject:
                inject.setattr(chart_insight, "resolve_upload_chart", resolve_then_revoke)
                reply = await send(visible)
            assert "event: preview" not in reply.text and "PERMISSION_DENIED" in reply.text
            assert await counts() == (4, 4, 4, 4)

            policy.return_value = True
            revoke_before_wire = True
            reply = await send(visible)
            assert "event: preview" in reply.text and "PERMISSION_DENIED" in reply.text
            assert await counts() == (5, 4, 4, 4)

            policy.return_value = True
            revoke_before_wire = False
            revoke_on_wire = True
            reply = await send(visible)
            assert "event: preview" in reply.text and "PERMISSION_DENIED" in reply.text
            assert "授权前甲店" not in reply.text.split("event: final")[1]
            assert await counts() == (6, 5, 5, 4)
            revoke_on_wire = False
            policy.return_value = True
            assert (await send(visible, False)).json()["data"]["cacheHit"]
            assert await counts() == (6, 5, 5, 4)
    finally:
        await conn.execute(f"DROP SCHEMA {schema} CASCADE")
        await conn.close()
