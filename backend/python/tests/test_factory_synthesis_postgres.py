"""Real PostgreSQL contracts for the synthesis and factory ask HTTP routes."""
import asyncio
from datetime import date, datetime, timedelta, timezone
import json
import multiprocessing
import os
import random
import re
from types import SimpleNamespace
from urllib.parse import urlparse
from uuid import uuid4
from unittest.mock import AsyncMock

import asyncpg
import jwt
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi import config
from smartbi.agent import synthesis_engine
from smartbi.agent import synthesis_production as production
from smartbi.api import chat, financial_dashboard, synthesis
from smartbi.services import external_production
from smartbi.services.factory_charts import (
    captured_sources, conversation, conversation_store, detail_store, finance_sources, operational_sources,
    settled_sources, sources, trusted_business_sources,
)
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401


FACTORY = "NATIVE-SYNTHESIS-FIXTURE"
OTHER = "OTHER-SYNTHESIS-FIXTURE"
RESTAURANT = "DINING-SYNTHESIS-FIXTURE"
BLACKLAKE = "EXTERNAL-SYNTHESIS-FIXTURE"
SECRET = "test-factory-synthesis-secret-not-a-credential"
OCTOBER = (date(2026, 10, 1), date(2026, 10, 31))
PATH = "/api/smartbi/synthesis/comprehensive"
CHAT = "/api/chat/general-analysis-stream"
ASK = "/api/smartbi/financial-dashboard/factory-analysis"
FACTORY_REDIRECT = {
    "zh-CN": "综合分析只给全厂产量汇总；指定产品或其它维度请在工厂问数里问。",
    "en-US": "Comprehensive analysis summarizes output for the whole factory. "
             "For specific products or other details, use Factory Q&A.",
    "it-IT": "L’analisi complessiva riepiloga la produzione dell’intera fabbrica. "
             "Per singoli prodotti o altri aspetti, usa le domande sui dati della fabbrica.",
}


def headers(factory=FACTORY, locale="zh-CN", role="viewer"):
    token = jwt.encode({"sub": "fixture", "userId": 48, "factoryId": factory, "role": role,
                        "exp": datetime.now(timezone.utc) + timedelta(minutes=5)}, SECRET, algorithm="HS256")
    return {"Authorization": f"Bearer {token}", "Accept-Language": locale}


def done(response):
    frames = [(frame.splitlines()[0][7:], json.loads(frame.splitlines()[1][6:]))
              for frame in response.text.strip().split("\n\n")]
    assert not [data for event, data in frames if event == "error"], frames
    result = dict(frames)["done"]
    assert result["answer"] == "".join(data for event, data in frames if event == "chunk")
    return result, frames


async def factory_answers(client, question, locale="zh-CN", factory=FACTORY):
    auth = headers(factory, locale=locale)
    for path, field in ((PATH, "question"), (PATH + "-stream", "question"), (CHAT, "query")):
        response = await client.post(path, headers=auth, json={field: question})
        assert response.status_code == 200, (path, response.text)
        data = response.json() if path == PATH else done(response)[0]
        assert data.get("success") is not False, (path, data)
        yield data["answer"]


@pytest.fixture
async def pg(monkeypatch, analysis_cache):
    dsn = os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        if os.getenv("CI"):
            pytest.fail("The Python Gate must provision its disposable PostgreSQL")
        pytest.skip("Run with scripts/ci/run-with-test-postgres.sh")
    assert urlparse(dsn).hostname in {"127.0.0.1", "::1", "localhost"}
    admin = await asyncpg.connect(dsn)
    name = "factory_syn_" + uuid4().hex
    role = name + "_reader"
    pool = None
    try:
        await admin.execute(f"""
            CREATE SCHEMA {name};
            CREATE ROLE {role} NOLOGIN NOBYPASSRLS;
            SET search_path TO {name};
            CREATE TABLE factories (id text PRIMARY KEY, type text NOT NULL);
            CREATE TABLE factory_external_integrations (factory_id text, external_system text, status text);
            CREATE TABLE external_source_snapshots (factory_id text, external_system text, dataset text);
            CREATE TABLE production_batches (
                factory_id text, status text, start_time timestamp, end_time timestamp,
                deleted_at timestamp, is_trial boolean
            );
            CREATE TABLE fact_production_batch (
                factory_id text, source_pk text, batch_number text, product_type_id text,
                product_name text, unit text, planned_qty numeric, actual_qty numeric, good_qty numeric,
                defect_qty numeric, updated_at timestamptz DEFAULT now(), stat_date date, status text,
                total_cost numeric DEFAULT 900007, PRIMARY KEY (factory_id, source_pk)
            );
            CREATE TABLE external_production_snapshot_state (
                factory_id text, source_system text, snapshot_id text, snapshot_collected_at timestamptz
            );
            CREATE TABLE fact_external_production_daily (
                factory_id text, source_system text, report_date date, product_code text,
                product_name text, process_name text, unit text, good_qty numeric,
                defect_qty numeric, report_count integer
            );
            GRANT USAGE ON SCHEMA {name} TO {role};
            GRANT SELECT ON ALL TABLES IN SCHEMA {name} TO {role};
            REVOKE SELECT ON fact_production_batch FROM {role};
            GRANT SELECT (factory_id, source_pk, batch_number, product_type_id, product_name, unit,
                          planned_qty, actual_qty, good_qty, defect_qty, updated_at, stat_date, status)
                ON fact_production_batch TO {role};
        """)
        for table in ("fact_production_batch", "fact_external_production_daily", "external_production_snapshot_state", "production_batches"):
            await admin.execute(f"""
                ALTER TABLE {table} ENABLE ROW LEVEL SECURITY;
                ALTER TABLE {table} FORCE ROW LEVEL SECURITY;
                CREATE POLICY tenant_read ON {table} FOR SELECT TO {role}
                USING (factory_id = current_setting('app.factory_id', true));
            """)
        await admin.executemany("INSERT INTO factories VALUES ($1, $2)", [
            (FACTORY, "FACTORY"), (OTHER, "FACTORY"), (BLACKLAKE, "FACTORY"), (RESTAURANT, "RESTAURANT"),
        ])
        await admin.executemany("""
            INSERT INTO fact_production_batch
            (factory_id, source_pk, batch_number, product_type_id, product_name, unit,
             planned_qty, actual_qty, good_qty, defect_qty, stat_date, status)
            VALUES ($1, $2, $2, $3, $4, $5, $6, $6, $7, $6::numeric - $7::numeric, $8, $9)
        """, [
            (FACTORY, "b1", "one", "Alpha", "kg", 1000, 900, date(2026, 10, 1), "COMPLETED"),
            (FACTORY, "b2", "two", "Beta", "kg", 300, 294, date(2026, 10, 31), "COMPLETED"),
            (FACTORY, "b3", "two", "Beta", "盒", 20, 18, date(2026, 10, 31), "COMPLETED"),
            (FACTORY, "future", "two", "Beta", "kg", 765432, 765432, date(2026, 11, 1), "COMPLETED"),
            (FACTORY, "draft", "two", "Beta", "kg", 654321, 654321, date(2026, 10, 31), "IN_PROGRESS"),
            (OTHER, "b1", "one", "Other private product", "kg", 919191, 919191, date(2026, 10, 31), "COMPLETED"),
            (BLACKLAKE, "b1", "one", "Native replica", "kg", 888888, 888888, date(2026, 10, 31), "COMPLETED"),
            (RESTAURANT, "b1", "one", "Restaurant old batch", "kg", 777777, 777777, date(2026, 10, 31), "COMPLETED"),
        ])
        await admin.execute("""
            INSERT INTO factory_external_integrations VALUES ($1, 'blacklake', 'ACTIVE');
        """, BLACKLAKE)
        await admin.execute("""
            INSERT INTO production_batches VALUES
                ($1, 'IN_PROGRESS', '2026-08-03', NULL, NULL, false),
                ($1, 'COMPLETED', '2026-07-03', '2026-07-04', NULL, false),
                ($2, 'COMPLETED', '2026-09-01', '2026-09-02', NULL, false);
        """, FACTORY, OTHER)
        await admin.execute("""
            INSERT INTO external_production_snapshot_state VALUES ($1, 'blacklake', 'snap-1', '2026-11-02 08:00+08')
        """, BLACKLAKE)
        await admin.execute("""
            INSERT INTO fact_external_production_daily VALUES
                ($1, 'blacklake', '2026-10-02', 'A', 'Alpha', '成品入库', 'kg', 120, 4, 2),
                ($1, 'blacklake', '2026-10-03', 'A', 'Alpha', '成品入库', 'kg', 180, 6, 3),
                ($1, 'blacklake', '2026-10-03', 'A', 'Alpha', '出料', 'kg', 333333, 2, 1),
                ($1, 'blacklake', '2026-08-03', 'A', 'Alpha', '出料', 'kg', 444444, 2, 1)
        """, BLACKLAKE)

        async def as_reader(conn):
            await conn.execute(f"SET ROLE {role}")

        pool = await asyncpg.create_pool(dsn, min_size=1, max_size=3, setup=as_reader,
                                         server_settings={"search_path": name})

        async def get_pool():
            return pool

        monkeypatch.setattr(config, "get_pg_pool", get_pool)
        monkeypatch.setattr(config, "get_cretas_pool", get_pool)
        monkeypatch.setattr(synthesis, "get_pg_pool", get_pool)
        monkeypatch.setattr(external_production, "business_today", lambda: date(2026, 11, 23))
        monkeypatch.setattr(synthesis, "business_today", external_production.business_today)
        monkeypatch.setattr(synthesis, "can_view_insight_prices", AsyncMock(return_value=False))
        monkeypatch.setattr(chat, "can_view_insight_prices", synthesis.can_view_insight_prices)
        monkeypatch.setattr(conversation_store, "_STORE", conversation_store.MemoryConversationStore())
        # Isolate unrelated ask datasets. The original production loader, date
        # resolution, candidate engine and answer renderer all run below.
        for module in (finance_sources, operational_sources, captured_sources, settled_sources, trusted_business_sources):
            monkeypatch.setattr(module, "load", AsyncMock(return_value=([], [], [])))
        async def register_details(candidates, *_args):
            return candidates

        monkeypatch.setattr(detail_store, "register_shared", register_details)
        app = FastAPI()
        app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
        app.include_router(synthesis.router, prefix="/api/smartbi")
        app.include_router(chat.router, prefix="/api/chat")
        app.include_router(financial_dashboard.router, prefix="/api/smartbi/financial-dashboard")
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            yield client, admin
    finally:
        if pool is not None:
            await pool.close()
        await admin.execute(f"DROP SCHEMA IF EXISTS {name} CASCADE; DROP ROLE IF EXISTS {role}")
        await admin.close()


@pytest.mark.asyncio
async def test_native_ask_and_synthesis_share_completed_batch_rows(pg, monkeypatch):
    client, _ = pg
    observed = []
    read = sources.load_completed_batch_rows

    async def read_with_evidence(factory_id, start, end):
        result = await read(factory_id, start, end)
        observed.append(((factory_id, start, end), [dict(row) for row in result]))
        return result

    async def select_output(_question, catalog, *args, **kwargs):
        if kwargs.get("period_context"):
            return _october_scope(_question, catalog, "none")
        return [item["id"] for item in catalog
                if item["familyId"] == "production.output" and item["chartType"] == "line"], {"mode": "ai"}

    monkeypatch.setattr(sources, "load_completed_batch_rows", read_with_evidence)
    monkeypatch.setattr(conversation, "plan", select_output)
    original = await client.post(ASK, headers=headers(), json={"question": "上个月产量是多少"})
    assert original.status_code == 200, original.text
    result = original.json()["data"]
    assert result["status"] == "answered", result
    assert [(item["value"], item["unit"]) for item in result["facts"]] == [("1,300", "kg")]
    args, rows = observed[0]
    assert args == (FACTORY, *OCTOBER)
    assert all(reading == (args, rows) for reading in observed)
    reads_from_ask = len(observed)
    new = await client.post(PATH, headers=headers(), json={"question": "综合分析上个月生产"})
    assert new.status_code == 200, new.text
    answer = new.json()["answer"]
    assert observed[reads_from_ask:] == [(args, rows)]
    kg_rows = [row for row in rows if row["单位"] == "kg"]
    assert f'已完成批次数 {len(rows)}' in answer
    assert f'实际产量 {sum(row["产量"] for row in kg_rows):,f} kg' in answer
    assert f'良品量 {sum(row["良品数"] for row in kg_rows):,f} kg' in answer
    assert "不良量 106 kg" in answer and "批次出成率（良品÷实际产量） 91.8%" in answer
    assert "实际产量 20 盒" in answer and "批次出成率（良品÷实际产量） 90.0%" in answer
    assert "产品排名（前 5）" in answer and "Alpha · 1,000 kg" in answer
    assert "最高日 2026-10-01 · 1,000 kg\n- 最低日 2026-10-31 · 300 kg" in answer
    assert "2026-10-01 至 2026-10-31" in answer
    assert new.json()["fact_check"] == {"violations": [], "production_source": "native-production"}
    assert not any(word in answer for word in ("POS", "菜品", "门店", "客流", "翻台", "达标", "正常", "异常"))


@pytest.mark.asyncio
@pytest.mark.parametrize(("locale", "question", "empty", "value"), [
    ("zh-CN", "综合分析 2026-10", "该期间没有已完成的生产批次", "良品量 1,194 kg"),
    ("en-US", "Comprehensive analysis for October 2026", "no completed production batches", "Good output 1,194 kg"),
    ("it-IT", "Analisi complessiva per ottobre 2026", "Nessun lotto di produzione completato", "Quantità conforme 1.194 kg"),
])
async def test_synthesis_locales_empty_and_restricted_chat(pg, locale, question, empty, value):
    client, _ = pg
    auth = headers(locale=locale)
    result, frames = done(await client.post(CHAT, headers=auth, json={"query": question}))
    assert value in result["answer"]
    if locale == "it-IT":
        assert "91,8%" in result["answer"] and "scatole" in result["answer"]
    assert result["source"] == "comprehensive_synthesis" and result["fact_check"]["violations"] == []
    assert all("900007" not in str(frame) for frame in frames)
    empty_question = {
        "zh-CN": "综合分析", "en-US": "Comprehensive analysis", "it-IT": "Analisi complessiva",
    }[locale]
    response = await client.post(PATH + "-stream", headers=auth, json={
        "question": empty_question, "start_date": "2026-06-01", "end_date": "2026-06-30",
    })
    assert response.status_code == 200, response.text
    answer = done(response)[0]["answer"]
    assert empty in answer and all(day in answer for day in ("2026-06-01", "2026-06-30"))
    assert " 0 kg" not in answer and "POS" not in answer
    assert synthesis.can_view_insight_prices.await_count == 2


@pytest.mark.asyncio
async def test_tenant_isolation_and_updated_facts_invalidate_cache(pg):
    client, admin = pg
    body = {"question": "综合分析 2026-10"}
    first = (await client.post(PATH, headers=headers(), json=body)).json()
    assert "良品量 1,194 kg" in first["answer"] and not first["cacheHit"]
    assert "Other private product" not in first["answer"] and "919,191" not in first["answer"]
    other = (await client.post(PATH, headers=headers(OTHER), json=body)).json()
    assert "919,191 kg" in other["answer"] and "Alpha" not in other["answer"]
    assert (await client.post(PATH, headers=headers(), json={**body, "factory_id": OTHER})).status_code == 403
    again = (await client.post(PATH, headers=headers(), json=body)).json()
    assert again["cacheHit"] and again["cacheToken"] == first["cacheToken"]
    await admin.execute("UPDATE fact_production_batch SET updated_at = now() WHERE source_pk = 'b1'")
    assert (await client.post(PATH, headers=headers(), json=body)).json()["cacheHit"]
    await admin.execute("UPDATE fact_production_batch SET good_qty = 920 WHERE factory_id = $1 AND source_pk = 'b1'", FACTORY)
    after = (await client.post(PATH, headers=headers(), json=body)).json()
    assert not after["cacheHit"] and after["cacheToken"] != first["cacheToken"]
    assert "良品量 1,214 kg" in after["answer"]


@pytest.mark.asyncio
async def test_external_ask_and_synthesis_use_only_configured_snapshot(pg, monkeypatch):
    client, admin = pg
    unexpected_native = AsyncMock(side_effect=AssertionError("Configured Blacklake cannot read native production"))
    monkeypatch.setattr(sources, "load_completed_batch_rows", unexpected_native)
    auth = headers(BLACKLAKE)
    ask = (await client.post(ASK, headers=auth, json={"question": "2026年10月良品量"})).json()["data"]
    assert ask["sourceLabel"] == "黑湖" and "300 kg" in ask["answer"]
    body = {"question": "综合分析2026年10月"}
    first = (await client.post(PATH, headers=auth, json=body)).json()
    assert "良品量 300 kg" in first["answer"] and "不良量 10 kg" in first["answer"]
    assert "2026-11-02 08:00" in first["answer"] and "2026-10-01 至 2026-10-31" in first["answer"]
    assert "黑湖数据没有投入量，无法计算转化率" in first["answer"]
    assert "Alpha · A" in first["answer"]
    assert not any(label in first["answer"] for label in ("Native replica", "888,888", "333,333", "已完成批次数"))
    assert first["fact_check"]["production_source"] == "blacklake-production"
    await admin.execute("UPDATE external_production_snapshot_state SET snapshot_collected_at = '2026-11-03 08:00+08'")
    after = (await client.post(PATH, headers=auth, json=body)).json()
    assert not after["cacheHit"] and "2026-11-03 08:00" in after["answer"]
    await admin.execute("UPDATE external_production_snapshot_state SET snapshot_collected_at = now() - interval '37 hours'")
    stale = (await client.post(PATH, headers=auth, json=body)).json()
    assert "快照数据未更新" in stale["answer"]
    empty = (await client.post(PATH, headers=auth, json={"question": "综合分析2026年9月"})).json()
    assert "该期间没有生产记录" in empty["answer"] and "黑湖" in empty["answer"]
    stages_only = (await client.post(PATH, headers=auth, json={"question": "综合分析2026年8月"})).json()
    assert "有工序报工，但没有成品入库记录" in stages_only["answer"] and "444,444" not in stages_only["answer"]
    await admin.execute("DELETE FROM external_production_snapshot_state")
    unsynced = (await client.post(PATH, headers=auth, json=body)).json()
    assert "尚未同步" in unsynced["answer"] and "没有生产记录" not in unsynced["answer"]
    unexpected_native.assert_not_awaited()


@pytest.mark.asyncio
async def test_real_pg_restaurant_classification_keeps_old_response(pg, monkeypatch):
    client, _ = pg
    monkeypatch.setattr(synthesis_engine.ComprehensiveSynthesisEngine, "_synthesize_production",
                        AsyncMock(side_effect=AssertionError("Restaurant must stay on the previous code path")))
    legacy_engine = synthesis.ComprehensiveSynthesisEngine
    monkeypatch.setattr(synthesis_engine.AgentBudgetTracker, "check_budget",
                        AsyncMock(return_value=SimpleNamespace(blocked=True, tokens_used=0, tokens_cap=10)))
    monkeypatch.setattr(legacy_engine, "_build_factbook",
                        AsyncMock(return_value=synthesis_engine.FactBook(finance={"bill_count": 73})))
    body = {"question": "综合分析经营", "start_date": "2026-10-01", "end_date": "2026-10-31"}
    response = await client.post(PATH, headers=headers(RESTAURANT), json=body)
    assert response.status_code == 200, response.text
    actual = response.json()
    original = await legacy_engine(None, can_view_prices=False).synthesize(
        RESTAURANT, body["question"], OCTOBER, allow_legacy_cache=False,
    )
    assert actual["answer"] == original.answer
    assert "订单数 73" in actual["answer"] and "777,777" not in actual["answer"]
    legacy_engine._synthesize_production.assert_not_awaited()


@pytest.mark.parametrize("factory", [FACTORY, BLACKLAKE])
@pytest.mark.parametrize("role", ["operator", "warehouse_worker", "quality_inspector", "hr_admin"])
async def test_factory_production_requires_analytics_role_before_all_routes(pg, factory, role):
    client, _ = pg
    for path in (PATH, PATH + "-stream", CHAT):
        for locale in ("zh-CN", "en-US", "it-IT"):
            response = await client.post(path, headers=headers(factory, locale, role),
                                         json={"question": "综合分析2026年10月", "query": "综合分析2026年10月"})
            assert response.status_code == 403, (path, response.text)
            assert "1,194" not in response.text and "300 kg" not in response.text
            if locale == "en-US":
                assert "business analytics" in response.json()["detail"]
            elif locale == "it-IT":
                assert "analisi aziendale" in response.json()["detail"]


@pytest.mark.parametrize(("question", "locale"), [
    ("上半年", "zh-CN"), ("2026/10", "zh-CN"),
    ("2026/10/01到2026/10/15", "zh-CN"), ("12月到1月", "zh-CN"), ("10月5号", "zh-CN"),
    ("last 7 days", "en-US"), ("October", "en-US"), ("last quarter", "en-US"),
    ("October 1, 2026 to October 15, 2026", "en-US"),
    ("ultimi 7 giorni", "it-IT"), ("dal 1 ottobre al 15 ottobre 2026", "it-IT"),
])
async def test_unsupported_periods_return_400(pg, question, locale):
    client, _ = pg
    result = await client.post(PATH, headers=headers(locale=locale), json={"question": "综合分析 " + question})
    assert result.status_code == 400, result.text
    assert "1,194" not in result.text


async def test_blacklake_daily_range_uses_same_ask_window(pg):
    client, _ = pg
    auth = headers(BLACKLAKE)
    for days in ("2026年10月1日至10月2日", "10月1日到10月2日"):
        old_answer = (await client.post(ASK, headers=auth, json={"question": days + "良品量"})).json()["data"]["answer"]
        new_answer = (await client.post(PATH, headers=auth, json={"question": "综合分析" + days + "良品量"})).json()["answer"]
        assert "120 kg" in old_answer and "120 kg" in new_answer
        assert "2026-10-01 至 2026-10-02" in new_answer and "300 kg" not in new_answer


async def test_blacklake_synthesis_distinguishes_missing_reports_from_reported_zero(pg, monkeypatch):
    client, admin = pg
    now = datetime.now(timezone(timedelta(hours=8)))
    today = now.date()
    start, missing, stage_only = (today - timedelta(days=offset) for offset in (3, 2, 1))
    monkeypatch.setattr(external_production, "business_today", lambda: today)
    await admin.execute("UPDATE external_production_snapshot_state SET snapshot_collected_at = $1", now)
    await admin.execute("DELETE FROM fact_external_production_daily WHERE factory_id = $1", BLACKLAKE)
    await admin.execute("""
        INSERT INTO fact_external_production_daily VALUES
            ($1, 'blacklake', $2, 'A', 'Alpha', '成品入库', 'kg', 0, 0, 1),
            ($1, 'blacklake', $3, 'A', 'Alpha', '出料', 'kg', 60, 0, 1)
    """, BLACKLAKE, start, stage_only)
    question = f"综合分析 {start} 至 {today}"
    answers = [answer async for answer in factory_answers(client, question, factory=BLACKLAKE)]
    assert len(answers) == 3
    for answer in answers:
        assert "良品量 0 kg" in answer
        assert f"没有报工：{missing}。" in answer
        assert f"尚待快照覆盖：{today}。" in answer
        assert "汇总仅含已报工数据" in answer
        assert f"没有报工：{start}" not in answer
        assert str(stage_only) not in answer

    await admin.execute("UPDATE external_production_snapshot_state SET snapshot_collected_at = $1", now - timedelta(hours=37))
    response = (await client.post(PATH, headers=headers(BLACKLAKE), json={"question": question})).json()
    assert "快照数据未更新" in response["answer"]
    assert "没有报工：" not in response["answer"]


async def test_no_period_uses_ask_all_history(pg, monkeypatch):
    client, admin = pg
    await admin.execute("""
        INSERT INTO fact_production_batch
        (factory_id, source_pk, batch_number, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
        VALUES ($1, 'old', 'old', 'one', 'Alpha', 'kg', 100, 90, 10, '1999-12-31', 'COMPLETED')
    """, FACTORY)
    read = AsyncMock(wraps=sources.load_completed_batch_rows)
    monkeypatch.setattr(sources, "load_completed_batch_rows", read)
    result = (await client.post(PATH, headers=headers(), json={"question": "综合分析"})).json()
    read.assert_awaited_once_with(FACTORY, None, None)
    first = result["answer"].splitlines()[0]
    assert "全部历史（1999-12-31 至 2026-11-01）" in first
    assert "766,832 kg" in first and "产量最高" in first


async def test_caller_owned_chat_data_and_restricted_restaurant_keep_old_route(pg, monkeypatch):
    client, _ = pg
    base_answer = "仅分析非金额经营数据，可用样本共 2 条。"
    # The stub has the production return type, so new response fields reach the SSE frame as in prod.
    restricted = AsyncMock(return_value=chat.GeneralAnalysisResponse(
        success=True, answer=base_answer, charts=[], processing_time_ms=0, cacheHit=False, cacheToken=None,
    ))
    monkeypatch.setattr(chat, "_restricted_general_analysis", restricted)
    # Keep the price-visible legacy fallback local if the restricted gate is
    # disabled during mutation testing.
    real_synthesize = synthesis_engine.ComprehensiveSynthesisEngine.synthesize

    async def synthesize(self, *args, **kwargs):
        if not kwargs.get("factory_production"):
            return synthesis_engine.SynthesisResponse("普通叙述分支。", "fixture", 0, 0, 0, 0)
        return await real_synthesize(self, *args, **kwargs)

    monkeypatch.setattr(synthesis_engine.ComprehensiveSynthesisEngine, "synthesize", synthesize)

    # A valid upload ID must still reach the base restricted route.
    async def owned(upload_id, _factory):
        return int(upload_id) if upload_id else None

    monkeypatch.setattr(chat, "_require_owned_upload_id", owned)
    cases = [
        (FACTORY, "zh-CN", {"query": "请根据经营数据分析。成本趋势如何", "data": [{"qty": 1}, {"qty": 2}], "allow_tenant_data_fallback": False}),
        (FACTORY, "zh-CN", {"query": "请根据经营数据分析。整体成本为什么高", "data": [{"qty": 1}, {"qty": 2}], "allow_tenant_data_fallback": False}),
        (FACTORY, "zh-CN", {"query": "综合分析这批数据", "data": [{"qty": 1}, {"qty": 2}]}),
        (FACTORY, "zh-CN", {"query": "各渠道利润趋势", "data": [{"qty": 1}, {"qty": 2}]}),
        (FACTORY, "en-US", {"query": "comprehensive analysis of this sheet", "data": [{"qty": 1}, {"qty": 2}]}),
        (FACTORY, "it-IT", {"query": "analisi complessiva", "allow_tenant_data_fallback": False}),
        (FACTORY, "zh-CN", {"query": "综合分析2026年10月", "sheet_id": "18"}),
        (RESTAURANT, "zh-CN", {"query": "综合分析经营"}),
    ]
    for factory, locale, body in cases:
        result = done(await client.post(CHAT, headers=headers(factory, locale), json=body))[0]
        assert result["answer"] == base_answer
    assert restricted.await_count == len(cases)
    assert any(call.args[3] == 18 for call in restricted.await_args_list)


async def test_unsupported_dimensions_and_product_scope(pg):
    client, _ = pg
    for question in ("综合分析客户应收", "综合分析销售和成本", "综合分析库存", "综合分析生产和工序转化率"):
        body = {"question": question + " 2026-10"}
        answer = (await client.post(PATH, headers=headers(), json=body)).json()["answer"]
        assert answer == FACTORY_REDIRECT["zh-CN"]
    for product in ("Alpha 产品", "SKU one"):
        answer = (await client.post(PATH, headers=headers(), json={"question": "综合分析2026-10 " + product})).json()["answer"]
        assert answer == FACTORY_REDIRECT["zh-CN"]
    answer = (await client.post(PATH, headers=headers(), json={"question": "综合分析2026-10 SKU:missing-42 与 Alpha"})).json()["answer"]
    assert answer == FACTORY_REDIRECT["zh-CN"]
    general = (await client.post(PATH, headers=headers(locale="en-US"),
                                 json={"question": "Comprehensive analysis of product ranking in October 2026"})).json()
    assert "Product ranking (top 5)" in general["answer"]
    general = (await client.post(PATH, headers=headers(locale="en-US"),
                                 json={"question": "Comprehensive analysis SKU: ranking in October 2026"})).json()
    assert general["answer"] == FACTORY_REDIRECT["en-US"]


async def test_distinct_native_empty_states_and_source_errors(pg, monkeypatch):
    client, _ = pg
    for month, phrase in [("07", "尚未同步"), ("08", "没有已完成的生产批次，有在制批次"), ("09", "没有已完成的生产批次，有在制批次")]:
        result = (await client.post(PATH, headers=headers(), json={"question": f"综合分析2026-{month}"})).json()
        assert phrase in result["answer"] and " 0 kg" not in result["answer"]
    monkeypatch.setattr(sources, "load_completed_batch_rows", AsyncMock(side_effect=RuntimeError("read unavailable")))
    body = {"question": "综合分析2026-10", "query": "综合分析2026-10"}
    for path in (PATH + "-stream", CHAT):
        result = done(await client.post(path, headers=headers(), json=body))[0]
        assert result["success"] is False
        assert "该期间没有生产记录" not in result["answer"] and "该期间没有已完成的生产批次" not in result["answer"]
    body["factory_id"] = OTHER
    assert (await client.post(PATH + "-stream", headers=headers(), json=body)).status_code == 403


def _october_scope(question, catalog, kind, name=""):
    assert catalog[0]["id"] == "business.scope"
    return ["business.scope"], {
        "mode": "ai", "periodKind": "range", "periodText": question, "requiredFilter": "",
        "periods": [{"start": OCTOBER[0].isoformat(), "end": OCTOBER[1].isoformat(), "label": "October"}],
        "subjectKind": kind, "subjectText": name,
        "metrics": [{"text": question, "unit": "", "familyId": "production.output"}],
    }


async def _select_native_output(_question, catalog, *args, **kwargs):
    if kwargs.get("period_context"):
        subject = {
            "综合分析2026年10月牛肉丸": ("unknown", ""),
            "综合分析2026年10月虾滑产量是多少": ("named", "虾滑"),
            "综合分析2026年10月牛肉和牛肉丸产量": ("unknown", ""),
        }.get(_question, ("group", ""))
        return _october_scope(_question, catalog, *subject)
    return [item["id"] for item in catalog
            if item["familyId"] == "production.output" and item["chartType"] == "line"], {"mode": "ai"}


@pytest.mark.parametrize(("locale", "question", "amount"), [
    ("zh-CN", "综合分析 2026年10月 产品排名", "1,300"),
    ("zh-CN", "综合分析2026年10月 产品产量排名", "1,300"),
    ("zh-CN", "综合分析 10月 产品结构", "1,300"),
    ("zh-CN", "综合分析2026年10月 SKU 排名", "1,300"),
    ("zh-CN", "综合分析 2026年10月 SKU 产量", "1,300"),
    ("zh-CN", "综合分析2026年10月 各 产品", "1,300"),
    ("en-US", "Comprehensive analysis by product for October 2026", "1,300"),
    ("en-US", "Comprehensive analysis of product performance in October 2026", "1,300"),
    ("en-US", "Comprehensive analysis of each product last month", "1,300"),
    ("it-IT", "Analisi complessiva per prodotto a ottobre 2026", "1.300"),
    ("it-IT", "Analisi completa per prodotto del mese scorso", "1.300"),
    ("zh-CN", "综合分析按 SKU 2026年10月产量排名", "1,300"),
    ("en-US", "Comprehensive analysis by SKU 2026 October", "1,300"),
])
async def test_generic_product_questions_keep_ask_quantity(pg, monkeypatch, locale, question, amount):
    client, _ = pg
    monkeypatch.setattr(conversation, "plan", _select_native_output)
    if "SKU 2026" not in question:
        ask = await client.post(ASK, headers=headers(locale=locale), json={
            "question": question, "year": 2026, "start_month": 10, "end_month": 10, "period_type": "month_range",
        })
        assert ask.status_code == 200, ask.text
        facts = ask.json()["data"]["facts"]
        assert any(fact["value"] == "1,300" and fact["unit"] == "kg" for fact in facts)
    async for answer in factory_answers(client, question, locale):
        assert f"{amount} kg" in answer.splitlines()[0]


@pytest.mark.parametrize(("question", "ask_status"), [
    ("综合分析2026年10月牛肉丸", "clarification"),
    ("综合分析2026年10月虾滑产量是多少", "unavailable"),
    ("综合分析2026年10月牛肉和牛肉丸产量", "clarification"),
])
async def test_historical_product_requests_redirect_without_numbers(pg, monkeypatch, question, ask_status):
    client, admin = pg
    monkeypatch.setattr(conversation, "plan", _select_native_output)
    await admin.execute("""
        INSERT INTO fact_production_batch
        (factory_id, source_pk, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
        VALUES ($1, 'old-balls', 'balls', '牛肉丸', 'kg', 101, 100, 1, '2026-07-05', 'COMPLETED'),
               ($1, 'old-shrimp', 'shrimp', '虾滑', 'kg', 102, 101, 1, '2026-07-05', 'COMPLETED'),
               ($1, 'current-beef', 'beef', '牛肉', 'kg', 200, 190, 10, '2026-10-15', 'COMPLETED')
    """, FACTORY)
    asked = await client.post(ASK, headers=headers(), json={"question": question})
    assert asked.status_code == 200, asked.text
    assert asked.json()["data"]["status"] == ask_status, asked.text
    assert not asked.json()["data"]["facts"]
    async for answer in factory_answers(client, question):
        assert answer == FACTORY_REDIRECT["zh-CN"]


@pytest.mark.parametrize(("locale", "question"), [
    pytest.param("zh-CN", "综合分析 SKU #2026-10 的产量", id="r6-hash-sku"),
    pytest.param("zh-CN", "综合分析 SKU（2026-10）的产量", id="r6-parenthesized-sku"),
    pytest.param("zh-CN", "综合分析2026年10月 产品﹁生产﹂的产量", id="r6-vertical-quote"),
    pytest.param("zh-CN", "综合分析 SKU: 2026-10 的产量", id="final-sku-date"),
    pytest.param("zh-CN", "综合分析 SKU 2026-10 的产量", id="final-sku-date-without-colon"),
    pytest.param("zh-CN", "综合分析2026年10月 产品「生产」的产量", id="final-quoted-chinese"),
    pytest.param("en-US", "Comprehensive analysis of product 'Output' for October 2026", id="final-quoted-english"),
    ("it-IT", "Analisi complessiva della produzione dal 2026-10-01 – prodotto produzione"),
    ("zh-CN", "综合分析2026年10月产品编号 A1 的产量"),
    ("zh-CN", "综合分析2026年10月 产品 火鸡排 产量"),
    ("zh-CN", "综合分析2026年10月 SKU: BB-22 与 SKU: BC-33 的产量"),
    ("zh-CN", "综合分析2026年10月 SKU: BB-22 牛肉丸 的产量"),
    ("zh-CN", "综合分析2026年10月 香辣鸡排 的产量"),
    ("en-US", "Comprehensive analysis of output for product Turkey Cutlet in October 2026"),
    ("it-IT", "Analisi complessiva a ottobre 2026 del prodotto Delta"),
    ("zh-CN", "综合分析2026年10月 产品编码: OUT-9 产量"),
    ("zh-CN", "综合分析 SKU2026-10 产量"),
    ("zh-CN", "综合分析 SKU2026年10月 产量"),
])
async def test_review_named_product_questions_redirect_without_numbers(pg, locale, question):
    client, admin = pg
    await admin.executemany("""
        INSERT INTO fact_production_batch
        (factory_id, source_pk, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
        VALUES ($1, $2, $3, $4, 'kg', $5, $5, 0, $6, 'COMPLETED')
    """, [
        (FACTORY, "balls", "BB-22", "牛肉丸", 211, date(2026, 10, 3)),
        (FACTORY, "fixture", "BC-33", "牛肉卷", 344, date(2026, 10, 3)),
        (FACTORY, "old-label", "RE-88", "香辣鸡排", 81, date(2026, 10, 5)),
        (FACTORY, "new-label", "RE-88", "原味鸡排", 93, date(2026, 11, 5)),
        (FACTORY, "delta", "DL-44", "Delta", 73, date(2026, 10, 5)),
        (FACTORY, "date-sku", "2026-10", "Dated item", 111, date(2026, 10, 5)),
        (FACTORY, "literal-zh", "FC-22", "生产", 111, date(2026, 10, 5)),
        (FACTORY, "literal-en", "FC-23", "Output", 112, date(2026, 10, 5)),
        (OTHER, "other-product", "OUT-9", "外厂产品", 616161, date(2026, 10, 5)),
    ])
    async for answer in factory_answers(client, question, locale):
        assert answer == FACTORY_REDIRECT[locale] and not re.search(r"\d", answer)


@pytest.mark.parametrize(("locale", "question", "hint"), [
    pytest.param("zh-CN", "综合分析2026年10月和12月的产量", "请换一种说法", id="final-separated-months"),
    ("zh-CN", "综合分析2026年10月和最近1个月产量", "请换一种说法"),
    ("en-US", "Comprehensive analysis of output on 2026-10-01 and 2026-10-03", "Please rephrase"),
    ("it-IT", "Analisi complessiva della produzione ottobre 2026 e dicembre 2026", "Indica un solo periodo"),
    ("zh-CN", "综合分析2026年10月上旬生产", "请换一种说法"),
    pytest.param("zh-CN", "综合分析2026年10月产量 123", "请换一种说法", id="final-residual-digits"),
])
async def test_final_period_refusals(pg, monkeypatch, locale, question, hint):
    client, _ = pg
    reader = AsyncMock(wraps=production.read_production)
    monkeypatch.setattr(production, "read_production", reader)
    for factory in (FACTORY, BLACKLAKE):
        for path, field in ((PATH, "question"), (PATH + "-stream", "question"), (CHAT, "query")):
            response = await client.post(path, headers=headers(factory, locale), json={field: question})
            assert response.status_code == 400, response.text
            assert hint in response.json()["detail"]
        selected = {"question": question, "start_date": "2026-10-01", "end_date": "2026-10-31"}
        assert (await client.post(PATH, headers=headers(factory, locale), json=selected)).status_code == 400
    reader.assert_not_called()


@pytest.mark.parametrize(("locale", "question", "phrase"), [
    ("zh-CN", "综合分析10月上旬产量", "上旬"),
    ("zh-CN", "综合分析10月前半月产量", "前半月"),
    ("zh-CN", "综合分析8月以来产量", "以来"),
    ("zh-CN", "综合分析过去三个月产量", "过去三个月"),
    ("zh-CN", "综合分析前三个月产量", "前三个月"),
    ("zh-CN", "综合分析过去一年产量", "过去一年"),
    ("zh-CN", "综合分析10-01到10-15产量", "10-01到10-15"),
    ("zh-CN", "综合分析10.1-10.15产量", "10.1-10.15"),
    ("zh-CN", "综合分析1号到15号产量", "1号到15号"),
    ("zh-CN", "综合分析上半月产量", "上半月"),
    ("zh-CN", "综合分析月初产量", "月初"),
    ("zh-CN", "综合分析Q3", "Q3"),
    ("en-US", "Comprehensive analysis of output in the season before the last holiday", "the season before the last holiday"),
    ("en-US", "Comprehensive analysis of output over the last two weeks", "last two weeks"),
    ("en-US", "Comprehensive analysis of output year to date", "year to date"),
    ("it-IT", "Analisi complessiva della produzione settimana passata", "settimana passata"),
    ("it-IT", "Analisi complessiva della produzione quest’anno", "quest’anno"),
])
async def test_synthesis_exit_guard_quotes_unconsumed_period(pg, locale, question, phrase):
    client, _ = pg
    for factory in (FACTORY, BLACKLAKE):
        for path, field in ((PATH, "question"), (PATH + "-stream", "question"), (CHAT, "query")):
            response = await client.post(path, headers=headers(factory, locale), json={field: question})
            assert response.status_code == 400, response.text
            assert phrase in response.json()["detail"], response.text


@pytest.mark.parametrize(("locale", "question", "first_line"), [
    ("zh-CN", "综合分析当月产量", "2026-11-01 至 2026-11-23"),
    ("en-US", "Comprehensive analysis of output in the current month", "2026-11-01 to 2026-11-23"),
])
async def test_synthesis_exit_guard_preserves_supported_window(pg, locale, question, first_line):
    client, _ = pg
    for factory in (FACTORY, BLACKLAKE):
        async for answer in factory_answers(client, question, locale=locale, factory=factory):
            assert first_line in answer.splitlines()[0], answer


@pytest.mark.parametrize(("factory", "question", "conflict", "match", "amount"), [
    pytest.param(FACTORY, "综合分析2026年10月产品产量", ("2026-11-01", "2026-11-30"),
                 ("2026-10-01", "2026-10-31"), "1,300 kg", id="r6-native-window-conflict"),
    pytest.param(BLACKLAKE, "综合分析这个月的产量", ("2026-10-01", "2026-10-31"),
                 ("2026-11-01", "2026-11-23"), "67 kg", id="r6-blacklake-window-conflict"),
])
async def test_factory_date_fields_cannot_override_question_period(pg, monkeypatch, factory, question, conflict, match, amount):
    client, admin = pg
    if factory == BLACKLAKE:
        await admin.execute("""
            INSERT INTO fact_external_production_daily VALUES
            ($1, 'blacklake', '2026-11-02', 'A', 'Alpha', '成品入库', 'kg', 67, 0, 1)
        """, BLACKLAKE)
    read = AsyncMock(wraps=production.read_production)
    monkeypatch.setattr(production, "read_production", read)
    auth = headers(factory)
    for path in (PATH, PATH + "-stream"):
        response = await client.post(path, headers=auth, json={
            "question": question, "start_date": conflict[0], "end_date": conflict[1],
        })
        assert response.status_code == 400 and "请换一种说法" in response.json()["detail"], response.text
    read.assert_not_called()

    chat_result = await client.post(CHAT, headers=auth, json={"query": question})
    assert chat_result.status_code == 200, chat_result.text
    assert amount in done(chat_result)[0]["answer"].splitlines()[0]
    for path in (PATH, PATH + "-stream"):
        for text in (question, "综合分析产量"):
            response = await client.post(path, headers=auth, json={
                "question": text, "start_date": match[0], "end_date": match[1],
            })
            assert response.status_code == 200, response.text
            result = response.json() if path == PATH else done(response)[0]
            assert amount in result["answer"].splitlines()[0]


@pytest.mark.parametrize(("question", "span", "amount"), [
    ("综合分析这个月", "2026-11-01 至 2026-11-23", "67 kg"),
    ("综合分析本月", "2026-11-01 至 2026-11-23", "67 kg"),
    ("综合分析最近两个星期", "2026-11-10 至 2026-11-23", None),
    ("综合分析最近7天", "2026-11-17 至 2026-11-23", None),
    ("综合分析2026年10月1日至10月2日良品量", "2026-10-01 至 2026-10-02", "120 kg"),
])
async def test_final_blacklake_periods_use_exact_window(pg, question, span, amount):
    client, admin = pg
    await admin.execute("""
        INSERT INTO fact_external_production_daily VALUES
        ($1, 'blacklake', '2026-07-02', 'OLD', 'Past', '成品入库', 'kg', 177, 0, 1),
        ($1, 'blacklake', '2026-11-02', 'A', 'Alpha', '成品入库', 'kg', 67, 0, 1)
    """, BLACKLAKE)
    async for answer in factory_answers(client, question, factory=BLACKLAKE):
        assert span in answer
        assert "全部历史" not in answer and "544 kg" not in answer and "177 kg" not in answer
        if amount:
            assert amount in answer.splitlines()[0]
        else:
            assert "该期间没有生产记录" in answer


async def test_native_explicit_date_range_uses_the_shared_window(pg):
    client, _ = pg
    async for answer in factory_answers(client, "综合分析2026年10月1日至10月2日"):
        assert "2026-10-01 至 2026-10-02" in answer.splitlines()[0]
        assert "1,000 kg" in answer.splitlines()[0] and "1,300 kg" not in answer


@pytest.mark.parametrize("factory", [FACTORY, BLACKLAKE])
async def test_named_product_redirect_reaches_both_streams(pg, factory):
    client, _ = pg
    question = "综合分析2026年10月 Alpha 的产量"
    async for answer in factory_answers(client, question, factory=factory):
        assert answer == FACTORY_REDIRECT["zh-CN"]


async def test_residual_text_redirects_before_production_read_or_cache(pg, monkeypatch):
    client, _ = pg
    body = {"question": "综合分析2026年10月 产量是多少"}
    first = (await client.post(PATH, headers=headers(), json=body)).json()
    assert "1,300 kg" in first["answer"] and not first["cacheHit"]
    cached = (await client.post(PATH, headers=headers(), json=body)).json()
    assert cached["cacheHit"] and cached["cacheToken"] == first["cacheToken"]
    read = AsyncMock(side_effect=AssertionError("Residual text must stop production reads"))
    cache = AsyncMock(side_effect=AssertionError("Residual text must stop result cache lookups"))
    monkeypatch.setattr(production, "read_production", read)
    monkeypatch.setattr(synthesis_engine, "analysis_result", cache)
    result = (await client.post(PATH, headers=headers(), json={"question": body["question"] + " 虾滑"})).json()
    assert not result["cacheHit"]
    assert result["answer"] == FACTORY_REDIRECT["zh-CN"]
    read.assert_not_called()
    cache.assert_not_called()


@pytest.mark.parametrize(("case", "locale", "question", "amount", "factory"), [
    ("V1", "zh-CN", "综合分析2026年10月 产品分布", "1,300 kg", FACTORY),
    ("V2", "en-US", "Comprehensive analysis of product breakdown in October 2026", "1,300 kg", FACTORY),
    ("V3", "it-IT", "Analisi complessiva per prodotto durante ottobre 2026", "1.300 kg", FACTORY),
    ("V4", "zh-CN", "综合分析2026年10月 北海虾糕产量是多少", None, BLACKLAKE),
    ("V5", "zh-CN", "综合分析2026年10月 产品：高山鸡排 的产量", None, FACTORY),
    ("V6", "en-US", "Comprehensive analysis for product Alpha in October 2026", None, FACTORY),
    ("V7", "zh-CN", "综合分析2026年10月按产品排名", "1,300 kg", FACTORY),
    ("V8", "it-IT", "Analisi complessiva di ottobre 2026 per prodotto", "300 kg", BLACKLAKE),
], ids=[f"V{number}" for number in range(1, 9)])
async def test_round4_original_variants(pg, monkeypatch, case, locale, question, amount, factory):
    client, admin = pg
    if case == "V4":
        await admin.execute("""
            INSERT INTO fact_external_production_daily VALUES
            ($1, 'blacklake', '2026-07-02', 'OLD-77', '北海虾糕', '成品入库', 'kg', 177, 0, 1)
        """, BLACKLAKE)
    if case == "V7":
        await admin.execute("""
            INSERT INTO fact_production_batch
            (factory_id, source_pk, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
            SELECT $1, 'old-' || n, 'old', 'Past product', 'kg', 1, 1, 0, DATE '2025-01-01', 'COMPLETED'
            FROM generate_series(1, 10000) AS n
        """, FACTORY)
    read = AsyncMock(wraps=production.read_production)
    monkeypatch.setattr(production, "read_production", read)
    async for answer in factory_answers(client, question, locale, factory):
        if amount:
            assert amount in answer.splitlines()[0]
        else:
            assert answer == FACTORY_REDIRECT[locale] and not re.search(r"\d", answer)
    if not amount:
        read.assert_not_called()
    elif case == "V7":
        assert [call.args for call in read.await_args_list] == [(FACTORY, OCTOBER, production.NATIVE_SOURCE)] * 3


@pytest.mark.parametrize(("locale", "question", "word_with_allowed_substring", "amount"), [
    ("zh-CN", "综合分析2026年10月产品分布", "产量鸡排", "1,300 kg"),
    ("en-US", "Comprehensive analysis of product breakdown in October 2026", "preproduction", "1,300 kg"),
    ("it-IT", "Analisi complessiva per prodotto durante ottobre 2026", "prodottoextra", "1.300 kg"),
])
async def test_nonempty_residual_never_returns_quantity(pg, locale, question, word_with_allowed_substring, amount):
    client, _ = pg
    async for answer in factory_answers(client, question, locale):
        assert amount in answer.splitlines()[0]
    rng = random.Random(2076)
    out_of_list = [word_with_allowed_substring] + ["xq" + "".join(rng.choices("xzqv", k=8)) for _ in range(5)]
    for index, word in enumerate(out_of_list):
        mixed = f"{question}，{word}？" if index % 2 == 0 else f"{word}！ {question}"
        async for answer in factory_answers(client, mixed, locale):
            assert answer == FACTORY_REDIRECT[locale] and not re.search(r"\d", answer)


@pytest.mark.parametrize(("status", "started", "ended"), [
    ("PAUSED", "2026-06-03", "2026-06-04"),
    ("IN_PROGRESS", "2026-05-25", None),
])
async def test_open_or_paused_batches_overlap_the_requested_period(pg, status, started, ended):
    client, admin = pg
    await admin.execute("""
        INSERT INTO production_batches VALUES
            ($1, $2, $3::text::timestamp, $4::text::timestamp, NULL, false)
    """, FACTORY, status, started, ended)
    result = await client.post(PATH, headers=headers(), json={"question": "综合分析2026年6月"})
    assert result.status_code == 200, result.text
    answer = result.json()["answer"]
    assert "该期间没有已完成的生产批次，有在制批次" in answer
    assert "0 kg" not in answer and "没有生产记录" not in answer


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
@pytest.mark.parametrize("name", ["（停用）牛肉丸", "促销打折礼盒", "VIP优先出餐套餐", "驱动轮", "2026-02-30批", "November 31 mix"])
async def test_opaque_labels_do_not_trigger_grounding_or_date_errors(pg, locale, name):
    client, admin = pg
    await admin.execute("""
        INSERT INTO fact_production_batch
          (factory_id, source_pk, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
        VALUES ($1, 'opaque-product', 'opaque-product', $2, 'kg', 1200, 1000, 200, '2026-10-20', 'COMPLETED')
    """, FACTORY, name)
    result = (await client.post(PATH, headers=headers(locale=locale),
                                json={"question": "综合分析", "start_date": "2026-10-01", "end_date": "2026-10-31"})).json()
    assert name in result["answer"] and result["fact_check"]["violations"] == [], result


@pytest.mark.parametrize(("tamper", "guard"), [("ranking", "quantities"), ("day", "quantities"), ("claims", "未经验证或确认"),
                                              ("date", "calendar"), ("language", "language")])
async def test_grounding_rejects_tampered_displayed_facts(pg, monkeypatch, tamper, guard):
    from dataclasses import replace

    client, _ = pg
    real = production.production_answer

    def altered(*args):
        original = real(*args)
        lines = original.template.splitlines()
        if tamper == "ranking":
            target = next(index for index, line in enumerate(lines) if line.startswith("  - "))
            lines[target] = lines[target].replace("1,000", "1,009")
        elif tamper == "day":
            target = next(index for index, line in enumerate(lines) if "Highest day" in line)
            lines[target] = lines[target].replace("1,000", "1,009")
        elif tamper == "date":
            lines.append("Calendar day 2026-02-30.")
        elif tamper == "claims":
            lines.append("建议立即下架相关产品。")
        else:
            lines.append("这是大段中文，工厂生产数量汇总中的日期、数量和产品均须经核验。")
        return replace(original, template="\n".join(lines))

    monkeypatch.setattr(production, "production_answer", altered)
    result = (await client.post(PATH, headers=headers(locale="en-US"),
                                json={"question": "Comprehensive analysis 2026-10"})).json()
    assert result["source"] == "degraded" and any(guard in value for value in result["fact_check"]["violations"])


async def test_invalid_quantities_units_row_limit_and_compact_daily_output(pg, monkeypatch):
    client, admin = pg
    await admin.execute("""
        INSERT INTO fact_production_batch
        (factory_id, source_pk, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
        VALUES ($1, 'n', 'null', 'Null marker', 'g', NULL, 40000, NULL, '2026-10-20', 'COMPLETED'),
               ($1, 'neg', 'negative', 'Negative marker', 'case', -777, -777, -777, '2026-10-20', 'COMPLETED'),
               ($1, 'nu', 'no-unit', 'No unit marker', NULL, 17000, 16000, 1000, '2026-10-20', 'COMPLETED')
    """, FACTORY)
    body = {"question": "综合分析2026-10"}
    answer = (await client.post(PATH, headers=headers(), json=body)).json()["answer"]
    for phrase in ("记录不完整", "缺少计量单位", "产品排名（前 5）", "可在工厂问数查看完整明细"):
        assert phrase in answer
    assert not any(value in answer for value in ("-777", "17,000", "实际产量 0 case", "实际产量 0 g"))
    await admin.execute("""
        INSERT INTO fact_production_batch
        (factory_id, source_pk, product_type_id, product_name, unit, actual_qty, good_qty, defect_qty, stat_date, status)
        SELECT $1, 'dense-' || g, 'two', 'Beta', 'kg', g, g, 0, DATE '2024-01-01' + (g % 365), 'COMPLETED'
        FROM generate_series(1, 365) g
    """, FACTORY)
    answer = (await client.post(PATH, headers=headers(), json={"question": "综合分析"})).json()["answer"]
    assert len(answer) <= 1500 and answer.count("最高日") <= 3 and answer.count("最低日") <= 3
    read = sources.load_completed_batch_rows

    async def oversized(*args):
        return (await read(*args)) * 30

    monkeypatch.setattr(sources, "load_completed_batch_rows", oversized)
    result = (await client.post(PATH, headers=headers(), json={"question": "综合分析"})).json()
    assert result["source"] == "degraded" and not result["cacheHit"]


async def test_production_cache_namespaces_window_source_and_permission(pg, monkeypatch):
    from dataclasses import replace

    client, _ = pg
    first_body = {"question": "综合分析", "start_date": "2026-10-01", "end_date": "2026-10-31"}
    second_body = {**first_body, "start_date": "2026-09-30"}
    first = (await client.post(PATH, headers=headers(), json=first_body)).json()
    second = (await client.post(PATH, headers=headers(), json=second_body)).json()
    assert first["cacheToken"] != second["cacheToken"] and not second["cacheHit"]
    synthesis.can_view_insight_prices.return_value = True
    repermissioned = (await client.post(PATH, headers=headers(), json=first_body)).json()
    assert repermissioned["cacheToken"] != first["cacheToken"] and not repermissioned["cacheHit"]
    snapshot = await production.read_production(FACTORY, OCTOBER, production.NATIVE_SOURCE)
    monkeypatch.setattr(production, "read_production", AsyncMock(return_value=replace(snapshot, source="another-source")))
    changed = (await client.post(PATH, headers=headers(), json=first_body)).json()
    assert changed["cacheToken"] != repermissioned["cacheToken"] and not changed["cacheHit"]


async def test_unknown_type_and_pool_failure_preserve_restricted_restaurant(pg, monkeypatch):
    client, admin = pg
    await admin.execute("UPDATE factories SET type = 'UNKNOWN' WHERE id = $1", OTHER)
    restricted = AsyncMock(return_value=chat.GeneralAnalysisResponse(
        success=True, answer="原受限档答复。", charts=[], processing_time_ms=0, cacheHit=False, cacheToken=None,
    ))
    monkeypatch.setattr(chat, "_restricted_general_analysis", restricted)
    body = {"query": "综合分析2026-10"}
    assert done(await client.post(CHAT, headers=headers(OTHER), json=body))[0]["answer"] == "原受限档答复。"
    monkeypatch.setattr(config, "get_cretas_pool", AsyncMock(side_effect=OSError("fixture pool unavailable")))
    assert done(await client.post(CHAT, headers=headers(RESTAURANT), json=body))[0]["answer"] == "原受限档答复。"


def _production_cache_worker(reply, dsn, schema, redis_keys):
    from common import smartbi_analysis_cache as storage

    async def run():
        for name, value in redis_keys.items():
            setattr(storage, name, value)

        async def reader(conn):
            await conn.execute(f"SET ROLE {schema}_reader")

        async with asyncpg.create_pool(dsn, min_size=1, max_size=2, setup=reader,
                                       server_settings={"search_path": schema}) as pool:
            async def get_pool():
                return pool

            config.get_pg_pool = config.get_cretas_pool = synthesis.get_pg_pool = get_pool
            synthesis.can_view_insight_prices = AsyncMock(return_value=False)
            app = FastAPI()
            app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
            app.include_router(synthesis.router, prefix="/api/smartbi")
            async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
                response = await client.post(PATH, headers=headers(), json={"question": "综合分析2026-10"})
                return os.getpid(), response.status_code, response.json()

    try:
        reply.send(asyncio.run(run()))
    finally:
        reply.close()


@pytest.mark.timeout(130)
async def test_factory_cache_reused_across_processes_with_postgres_and_redis(pg):
    from common import smartbi_analysis_cache as storage

    if not os.getenv("SMARTBI_TEST_ANALYSIS_REDIS_URL"):
        if os.getenv("CI"):
            pytest.fail("Python Gate must supply real Redis")
        pytest.skip("Set SMARTBI_TEST_ANALYSIS_REDIS_URL to an isolated Redis")
    _, admin = pg
    schema = await admin.fetchval("SELECT current_schema()")
    keys = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    context = multiprocessing.get_context("spawn")

    async def request():
        reader, writer = context.Pipe(duplex=False)
        process = context.Process(target=_production_cache_worker,
                                  args=(writer, os.environ["SMARTBI_PG_DSN"], schema, keys))
        process.start()
        writer.close()
        try:
            assert await asyncio.to_thread(reader.poll, 45)
            result = reader.recv()
            await asyncio.to_thread(process.join, 5)
            assert process.exitcode == 0
            return result
        finally:
            reader.close()
            if process.is_alive():
                process.terminate()
                await asyncio.to_thread(process.join, 5)

    first_pid, first_status, first = await request()
    second_pid, second_status, second = await request()
    assert first_pid != second_pid and first_status == second_status == 200
    assert first["fact_check"]["production_source"] == "native-production"
    assert "良品量 1,194 kg" in first["answer"] and not first["cacheHit"]
    assert second["cacheHit"] and second["cacheToken"] == first["cacheToken"]
    assert second["answer"] == first["answer"]
