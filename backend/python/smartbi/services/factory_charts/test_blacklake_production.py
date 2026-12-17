"""Exercise Blacklake report quantities through the factory catalogue and ask routes."""
from datetime import date, datetime, timezone
from decimal import Decimal, ROUND_HALF_UP
import json
import os
import random
import re
from pathlib import Path
from unittest.mock import AsyncMock

import pandas as pd
import pytest
from fastapi import FastAPI, Request
from httpx import ASGITransport, AsyncClient
from pandas.api.types import is_numeric_dtype

from smartbi.api import financial_dashboard as api
from smartbi.services import external_production
from smartbi.services.external_production import ExternalProduction
from . import (
    blacklake_production, captured_sources, conversation, conversation_store,
    detail_store, finance_sources, operational_sources, sources, trusted_business_sources,
)
from .engine import Dataset
from .test_sources import FakePool


FACTORY = "LIUSHANMEN"
PREFIX = "/api/smartbi/financial-dashboard"
PERIOD = {"source": "business", "period_type": "month_range", "year": 2026,
          "start_month": 11, "end_month": 11}
REPORTS = [
    (18, "A", "甲", "成品入库", "KG", "10.25", "0.75"),
    (18, "A", "甲", "成品入库", "KG", "2.25", "0.25"),
    (19, "B", "乙", "成品入库", "KG", "3.50", "0.50"),
    (18, "A", "甲", "切配", "KG", "15.75", "0.25"),
    (18, "A", "甲", "包装", "盒", "4", "1"),
]


@pytest.fixture
def blacklake_app(monkeypatch):
    rows = [
        {"report_date": date(2026, 11, day), "product_code": code, "product_name": name,
         "process_name": process, "unit": unit, "good_qty": Decimal(good), "defect_qty": Decimal(defect)}
        for day, code, name, process, unit, good, defect in REPORTS
    ]
    source_calls = []
    cretas_pool = FakePool([
        ("external_snapshot_metadata", "external_source_snapshots", [{"factory_id": FACTORY, "status": "ACTIVE"}]),
        ("sales", "sales_orders so", []),
        ("purchase", "purchase_receive_records pr", []),
        ("quality", "quality_inspections qi", []),
    ], source_calls)
    pg_pool = FakePool([
        ("production", "fact_production_batch", [
            {"日期": date(2026, 11, day), "产品": "自有产品", "产品ID": "local-sku", "产量": qty, "单位": "KG"}
            for day, qty in [(18, 8), (19, 9)]
        ]),
        ("process", "fact_production_report", []),
    ], [])
    monkeypatch.setattr(sources.config, "get_cretas_pool", AsyncMock(return_value=cretas_pool))
    monkeypatch.setattr(sources.config, "get_pg_pool", AsyncMock(return_value=pg_pool))
    async def read_period(factory_id, start, end):
        assert factory_id == FACTORY
        return ExternalProduction(
            datetime(2026, 11, 20, tzinfo=timezone.utc),
            [row for row in rows if (start is None or start <= row["report_date"])
             and (end is None or row["report_date"] <= end)],
        )

    read = AsyncMock(side_effect=read_period)
    monkeypatch.setattr(blacklake_production, "load_external_production", read)
    for adapter in (finance_sources, captured_sources, operational_sources, trusted_business_sources, sources.settled_sources):
        monkeypatch.setattr(adapter, "load", AsyncMock(return_value=([], [], [])))

    async def register(candidates, *_args):
        return candidates

    monkeypatch.setattr(detail_store, "register_shared", register)
    monkeypatch.setattr(conversation_store, "_STORE", conversation_store.MemoryConversationStore())
    app = FastAPI()

    @app.middleware("http")
    async def identity(request: Request, call_next):
        request.state.factory_id = FACTORY
        request.state.user_id = 1309
        request.state.role = "viewer"
        return await call_next(request)

    app.include_router(api.router, prefix=PREFIX)
    return app, rows, read, source_calls


@pytest.mark.asyncio
@pytest.mark.parametrize(("question", "opening"), [
    ("11 月每天成品入库的良品量是多少？", "11 月成品入库每日良品量"),
    ("11 月出成率是多少？", "黑湖数据不含投入量，无法计算出成率。"),
    ("11 月成品入库单位成本是多少？", "11 月没有可按成品入库报工量核算的单位成本。"),
])
async def test_blacklake_rule_plan_reaches_factory_analysis_response(blacklake_app, monkeypatch,
                                                                   question, opening):
    """B130-R2: explicit report metrics ask the decision model first; with it unavailable the keyword route answers."""
    app, _, _, _ = blacklake_app
    conversation.clear_contexts()
    provider = AsyncMock(side_effect=TimeoutError("decision model unavailable"))
    monkeypatch.setattr("common.llm_router.call_chain", provider)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post(f"{PREFIX}/factory-analysis", json={**PERIOD, "question": question})

    assert response.status_code == 200, response.text
    data = response.json()["data"]
    # The legacy (non-configured) snapshot route has no period decision, so the model need not be awaited here;
    # the configured route asks it first (tests/test_blacklake_route_language_contract.py).
    assert data["status"] == "answered" and data["plannerMode"]["mode"] == "rule"
    assert "授权图表目录" not in data["answer"]
    assert data["answer"].startswith(opening)
    if "良品量" in opening:
        first, = data["recommendations"]
        assert first["id"] == data["selectedIds"][0]
        assert first["analysis"]["familyId"] == "blacklake-production.finished.good"
        assert data["facts"][0]["value"] == "16" and data["facts"][0]["unit"] == "KG"
        assert "2026-11-18 12.50 KG；2026-11-19 3.50 KG" in data["answer"]
    else:
        assert data["recommendations"] == data["facts"] == []
        if "单位成本" in opening:
            assert "黑湖成本不含制造费用" in data["answer"] and "工单单位成本" in data["answer"]


@pytest.mark.asyncio
@pytest.mark.parametrize("configured", (False, True), ids=("legacy", "configured"))
@pytest.mark.parametrize(("locale", "notice", "short_ranges"), [
    ("zh-CN", "黑湖问数按整月统计。提问中的起止日未参与筛选", ("11月1–15日", "11月1-15日", "11月1至15日", "11/1-11/15")),
    ("en-US", "Blacklake totals cover whole months. The requested days were not used",
     ("Nov. 1–15", "November 1 to 15", "1–15 Nov.", "11/1-11/15")),
    ("it-IT", "I totali di Blacklake si riferiscono a mesi interi. I giorni richiesti non sono stati usati",
     ("1–15 novembre", "1 al 15 nov.", "1/11-15/11")),
])
async def test_postdeploy_blacklake_day_range_scope(blacklake_app, monkeypatch, locale, notice, short_ranges, configured):
    app, rows, read, _ = blacklake_app
    rows[:] = [_report(f"2026-11-{day:02d}", "A", "甲", "成品入库", "KG", day, 0)
               for day in (1, 15, 16, 17)]
    probe = AsyncMock(return_value=configured)
    monkeypatch.setattr(external_production, "has_configured_blacklake", probe)

    async def read_configured(factory_id, start, end, *, configured_source):
        assert configured_source
        return await read(factory_id, start, end)

    monkeypatch.setattr(external_production, "load_external_production", read_configured)
    provider = AsyncMock(side_effect=TimeoutError("fixture period decision unavailable"))
    monkeypatch.setattr("common.llm_router.call_chain", provider)
    auth = {} if locale == "zh-CN" else {"Accept-Language": locale}
    exact_ranges = ("2026年11月1日至11月15日", "11月1日至11月15日", "2026-11-01 to 2026-11-15")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        for period in (*short_ranges, *exact_ranges, "2026年11月"):
            read.reset_mock()
            probe.reset_mock()
            provider.reset_mock()
            response = await client.post(f"{PREFIX}/factory-analysis", headers=auth, json={
                **PERIOD, "question": f"{period}，成品入库每日良品量是多少？",
            })
            assert response.status_code == 200, response.text
            result = response.json()["data"]
            probe.assert_awaited_once_with(FACTORY)
            if configured:
                provider.assert_awaited_once()
                payload = json.loads(provider.await_args.args[1]["messages"][-1]["content"])
                assert payload["periodContext"]["referenceYear"] == 2026
            else:
                provider.assert_not_awaited()
            if configured and period in short_ranges:
                assert result["status"] == "clarification", (period, result["answer"])
                assert "YYYY-MM-DD" in result["answer"] and notice not in result["answer"]
                assert all(not item.startswith(notice) for item in result["limitations"])
                assert result["facts"] == result["recommendations"] == []
                read.assert_not_awaited()
                continue

            assert result["status"] == "answered" and result["plannerMode"]["mode"] == "rule"
            exact = configured and period in exact_ranges
            if configured or period == "2026年11月":
                assert notice not in result["answer"]
                assert all(not item.startswith(notice) for item in result["limitations"])
            else:
                assert result["answer"].startswith(notice), (period, result["answer"])
                assert result["limitations"][0] == result["answer"].splitlines()[0]
            assert "2026-11-01" in result["answer"]
            assert ("2026-11-17" in result["answer"]) is not exact
            chart, = result["recommendations"]
            assert chart["tableData"] == [{"label": f"2026-11-{day:02d}", "value": day}
                                          for day in ((1, 15) if exact else (1, 15, 16, 17))]
            assert (result["facts"][0]["value"], result["facts"][0]["unit"]) == ("16" if exact else "49", "KG")
            read.assert_awaited_once_with(FACTORY, date(2026, 11, 1), date(2026, 11, 15 if exact else 30))
            if exact:
                assert (result["period"]["startDate"], result["period"]["endDate"]) == ("2026-11-01", "2026-11-15")


@pytest.mark.asyncio
@pytest.mark.parametrize("with_finished", [True, False], ids=["mixed-stages", "no-finished"])
async def test_blacklake_decimal_quantities_through_both_routes(blacklake_app, monkeypatch, with_finished):
    app, rows, read, source_calls = blacklake_app
    if not with_finished:
        rows[:] = [row for row in rows if row["process_name"] != "成品入库"]
    metric = "finished.good" if with_finished else "process.good"
    observed_dtypes = []
    original_build = blacklake_production.build

    def observe_build(dataset):
        # Other safeguards can still render Decimal rows. Pin the loader's
        # conversion at the real builder boundary as well as the HTTP output.
        observed_dtypes.append(tuple(dataset.frame[["良品数", "不良数"]].dtypes))
        return original_build(dataset)

    async def plan(_question, catalog, *_args, **_kwargs):
        return [item["id"] for item in catalog
                if item["familyId"] == f"blacklake-production.{metric}" and item["unit"] == "KG"], {"mode": "ai"}

    monkeypatch.setattr(blacklake_production, "build", observe_build)
    monkeypatch.setattr(conversation, "plan", plan)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        reco = await client.post(f"{PREFIX}/factory-recommendations",
                                 json={**PERIOD, "use_ai": False, "detail_candidate_ids": []})
        ask = await client.post(f"{PREFIX}/factory-analysis", json={**PERIOD, "question": "良品数量是多少？"})

    assert reco.status_code == 200, reco.text
    charts = reco.json()["data"]["recommendations"]
    external = [item for item in charts if item["id"].startswith("blacklake-production.")]
    assert {item["unit"] for item in external if ".process.good" in item["id"]} == {"KG", "盒"}
    assert {item["unit"] for item in external
            if item["analysis"]["familyId"] == "blacklake-production.finished.good"} == (
        {"KG"} if with_finished else set()
    )
    assert ask.status_code == 200, ask.text
    answer = ask.json()["data"]
    assert answer["status"] == "answered", answer
    assert any(item["sourceKey"] == "blacklake-production" for item in answer["catalog"])
    selected = answer["recommendations"]
    assert len(selected) == 1 and selected[0]["id"].startswith(f"blacklake-production.{metric}@")
    assert _points(selected[0]) == ([12.5, 3.5] if with_finished else [15.75])
    assert observed_dtypes and all(is_numeric_dtype(dtype) for pair in observed_dtypes for dtype in pair), observed_dtypes
    assert read.await_count >= 2
    assert all(call.args == (FACTORY, date(2026, 11, 1), date(2026, 11, 30)) for call in read.await_args_list)
    assert [call[3] for call in source_calls if call[:2] == ("fetchval", "external_snapshot_metadata")] == (
        [(FACTORY,)] * read.await_count
    )
    assert [call[3] for call in source_calls if call[:2] == ("fetchval", "external_cost_integration")] == [(FACTORY,)] * 2


@pytest.mark.asyncio
async def test_factory_recommendations_isolates_a_source_build_failure(blacklake_app, monkeypatch, caplog):
    app, _, _, _ = blacklake_app

    def fail_blacklake(_dataset):
        raise RuntimeError("fixture source build failure")

    monkeypatch.setattr(blacklake_production, "build", fail_blacklake)
    async with AsyncClient(transport=ASGITransport(app=app, raise_app_exceptions=False), base_url="http://test") as client:
        response = await client.post(f"{PREFIX}/factory-recommendations",
                                     json={**PERIOD, "use_ai": False, "detail_candidate_ids": []})

    assert response.status_code == 200, response.text
    data = response.json()["data"]
    assert any(item["id"].startswith("production.") for item in data["recommendations"])
    assert all(not item["id"].startswith("blacklake-production.") for item in data["recommendations"])
    gap, = [item for item in data["unavailable"] if item["id"].startswith("blacklake-production.dataset-build:")]
    assert gap["error"] is True and "图表生成失败" in gap["missing"][0]
    assert {"source": gap["title"], "message": gap["missing"][0]} in data["sourceErrors"]
    assert "fixture source build failure" not in response.text
    assert any(record.levelname == "ERROR" and "blacklake-production" in record.getMessage()
               and record.exc_info and str(record.exc_info[1]) == "fixture source build failure"
               for record in caplog.records)


def _points(candidate):
    return candidate["chart"]["echartsOption"]["series"][0]["data"]


def test_blacklake_float_daily_product_and_stage_totals_match_baseline():
    frame = pd.DataFrame(
        [(f"2026-11-{day}", code, name, process, unit, float(good), float(defect))
         for day, code, name, process, unit, good, defect in REPORTS],
        columns=["日期", "产品编码", "产品", "工序", "单位", "良品数", "不良数"],
    )
    candidates, _ = blacklake_production.build(Dataset(frame, "blacklake-production · fixture"))
    assert {item["id"]: _points(item) for item in candidates} == {
        "process.good@KG:bar_horizontal": [16.0, 15.75],
        "process.defects@KG:bar_horizontal": [1.5, 0.25],
        "process.defect_rate@KG:bar_horizontal": [8.571428571428571, 1.5625],
        "finished.good@KG:line": [12.5, 3.5],
        "finished.defects@KG:line": [1.0, 0.5],
        "finished.defect_rate@KG:line": [7.407407407407407, 12.5],
        "finished.defect_rate.total@KG:bar_horizontal": [8.571428571428571],
        "finished.ranking@KG:bar_horizontal": [12.5, 3.5],
        "finished.good_rate.ranking@KG:bar_horizontal": [92.5925925925926, 87.5],
        "process.good@盒:bar_horizontal": [4.0],
        "process.defects@盒:bar_horizontal": [1.0],
        "process.defect_rate@盒:bar_horizontal": [20.0],
    }


def test_blacklake_object_quantities_with_no_named_stage_produce_no_points():
    frame = pd.DataFrame([{"日期": "2026-11-18", "单位": "盒", "工序": "",
                           "良品数": Decimal("4"), "不良数": Decimal("1")}])
    candidates, gaps = blacklake_production.build(Dataset(frame, "blacklake-production · fixture"))
    assert candidates == []
    assert [gap["id"] for gap in gaps] == ["inputs"]


_QUESTIONS = [
    row.split("|")[1].strip() for row in
    (Path(__file__).resolve().parents[5] / "docs/smartbi/liushanmen-blacklake/questions.md").read_text(encoding="utf-8").splitlines()
    if row.startswith("| 11 月")
]
_METRICS = (
    "每日良品量", "良品量最多的产品", "没有成品入库/出料记录", "各工序良品量",
    "各工序不良数量", "各工序不良率", "每日不良率", "没有成品入库/出料记录",
    "成品入库不良数量有记录的全部为 0", "没有成品入库/出料记录", "出成率", "单位成本",
)
_FAMILIES = ("finished.good", "finished.ranking", "", "process.good", "process.defects",
             "process.defect_rate", "finished.defect_rate", "", "finished.defects", "", "", "")


async def _ask(client, question, **scope):
    response = await client.post(f"{PREFIX}/factory-analysis", json={
        "source": "business", "question": question, "year": 2026, "period_type": "all", **scope,
    })
    assert response.status_code == 200, response.text
    return response.json()["data"]


def _check_answer(data, n):
    answer = data["answer"]
    assert data["status"] == "answered", answer
    assert _METRICS[n - 1] in answer.splitlines()[0].split("。")[0], answer
    assert not any(term in answer for term in ("累计口径", "分子", "分母", "授权图表目录", "**", "核对批次、报工记录"))
    assert [chart["id"] for chart in data["recommendations"]] == data["selectedIds"]
    assert {chart["analysis"]["familyId"] for chart in data["recommendations"]} == (
        {f"blacklake-production.{_FAMILIES[n - 1]}"} if _FAMILIES[n - 1] else set()
    )
    if n in {3, 8, 10}:
        assert answer.startswith("11 月产品 C P2026100002 在黑湖快照里没有成品入库/出料记录。")
        assert not data["facts"] and "10 月" not in answer
        if data["analysisSubject"]:
            assert any(item["id"] == data["analysisSubject"] and item["label"] == "C P2026100002"
                       for item in data["subjects"])
    if n == 11:
        assert answer == "黑湖数据不含投入量，无法计算出成率。"
    if n == 12:
        assert "黑湖成本不含制造费用" in answer and "工单单位成本" in answer
        assert not data["facts"]


def _report(day, code, name, stage, unit, good, defect):
    return {"report_date": date.fromisoformat(day), "product_code": code, "product_name": name,
            "process_name": stage, "unit": unit, "good_qty": Decimal(str(good)),
            "defect_qty": Decimal(str(defect))}


@pytest.mark.asyncio
@pytest.mark.parametrize("n", range(1, 13))
async def test_blacklake_question_answers_at_http_entry(blacklake_app, monkeypatch, n):
    app, rows, _, _ = blacklake_app
    rows.extend([
        _report("2026-10-24", "C P2026100002", "历史产品", "出料", "KG", 204.4, 0),
        _report("2026-10-24", "C P2026100002", "历史产品", "成品入库", "包", 389, 0),
        _report("2026-11-12", "other", "其他产品", "成品入库", "盒", 10, 0),
        _report("2026-11-13", "other", "其他产品", "成品入库", "盒", 13, 0),
        _report("2026-11-13", "other", "其他产品", "成品入库", "包", 5, 0),
        _report("2026-11-15", "other", "其他产品", "成品入库", "袋", 4, 0),
        _report("2026-11-15", "other", "其他产品", "出料", "箱", 3, 0),
        _report("2026-11-17", "A", "甲", "成品入库", "KG", 7150.387, 0),
        _report("2026-11-16", "other", "其他产品", "砍排修油", "KG", 81649.247, 1864.5),
        _report("2026-11-16", "other", "其他产品", "砍排修油", "盒", 14867.902, 604.5),
        _report("2026-11-16", "other", "其他产品", "贴盒签", "盒", 0, 0),
    ])
    model = AsyncMock(side_effect=AssertionError("clear report intent must bypass general planner"))
    monkeypatch.setattr("common.llm_router.call_chain", model)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _ask(client, _QUESTIONS[n - 1])
    model.assert_not_awaited()
    _check_answer(data, n)
    answer = data["answer"]
    checks = {
        1: ("按 4 种单位", "2026-11-17 7,150.39 KG；2026-11-18 12.50 KG", "2026-11-15 4 袋"),
        2: ("其他产品 · other 23 盒", "甲 · A 7,162.89 KG"),
        4: ("按 5 种单位", "砍排修油 81,649.25 KG", "出料 3 箱"),
        5: ("共 10 个分项，5 项有不良", "砍排修油 1,864.50 KG", "砍排修油 605 盒", "其余 5 项为 0。"),
        6: ("共 10 个分项，5 项有不良", "砍排修油 2.233%", "砍排修油 3.907%",
            "另有 1 项没有可用的报工数据，未计入「为 0」。", "其余 4 项为 0。"),
        7: ("2 项有不良", "2026-11-18 7.407%", "2026-11-19 12.5%", "其余 5 项为 0。"),
        9: ("按盒计", "共 2 天"),
    }
    for text in checks.get(n, ()):
        assert text in answer
    if n == 9:
        assert all(day not in answer for day in ("2026-11-12", "2026-11-13"))
    if n in {5, 6}:
        # Zero and no-data entries are counted, never listed by name.
        assert "贴盒签" not in answer
    if n == 7:
        assert "2026-11-17 0%" not in answer and "2026-11-12 0%" not in answer
    if n == 1:
        kg = next(chart for chart in data["recommendations"] if chart["unit"] == "KG")
        assert {"label": "2026-11-17", "value": 7150.387} in kg["tableData"]
    if n in {4, 5, 6}:
        assert len(data["recommendations"]) == 5  # More than the generic planner's four-chart cap.


@pytest.mark.asyncio
async def test_missing_records_requires_a_successful_source_read(blacklake_app, monkeypatch):
    app, rows, read, _ = blacklake_app
    rows.clear()
    planner = AsyncMock(return_value=([], {"mode": "unavailable", "reason": "读取失败"}))
    monkeypatch.setattr(conversation, "plan", planner)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        empty = await _ask(client, _QUESTIONS[2], **PERIOD)
        read.side_effect = RuntimeError("fixture source failure")
        failed = await _ask(client, _QUESTIONS[2], **PERIOD)
    _check_answer(empty, 3)
    assert failed["sourceErrors"]
    assert "黑湖快照里没有" not in failed["answer"]


@pytest.mark.asyncio
async def test_product_questions_use_current_rows_and_only_compare_matching_units(blacklake_app):
    app, rows, _, _ = blacklake_app
    rows.extend([
        _report("2026-11-12", "C P2026100002", "本月产品", "成品入库", "KG", 9, 1),
        _report("2026-11-13", "C P2026100002", "本月产品", "成品入库", "KG", 30, 0),
        _report("2026-11-14", "C P2026100002", "本月产品", "出料", "KG", 49, 0),
        _report("2026-11-14", "C P2026100002", "本月产品", "出料", "盒", 300, 0),
    ])
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        daily, comparison, rate = [await _ask(client, _QUESTIONS[n - 1]) for n in (3, 8, 10)]
    assert "2026-11-12 9.00 KG；2026-11-13 30.00 KG" in daily["answer"]
    assert comparison["answer"] == "按 KG 计，出料良品量比成品入库多报 10.00 KG。"
    assert rate["answer"] == "11 月成品入库总体不良率：按 KG 计为 2.5%。"


def _replay_snapshot(expected):
    """Reconstruct rows that preserve the two independently exported warehouse totals."""
    for item in expected["by_process_unit_nov"]:
        if item["process_name"] != "成品入库":
            yield _report("2026-11-17", "", "", item["process_name"], item["unit"], item["good"], item["defect"])
    remaining = [
        [item, Decimal(str(item["good"]))] for item in expected["warehouse_top_products_nov"]
    ]
    for day in expected["warehouse_daily_nov"]:
        qty = Decimal(str(day["good"]))
        assert day["defect"] == 0
        for entry in remaining:
            item, balance = entry
            if item["unit"] != day["unit"] or qty <= 0 or balance <= 0:
                continue
            portion = min(qty, balance)
            yield _report(day["report_date"], item["product_code"], item["product_name"],
                          "成品入库", day["unit"], portion, 0)
            entry[1] -= portion
            qty -= portion
        assert qty == 0
    assert all(balance == 0 for _, balance in remaining)
    assert expected["code_C_P2026100002_nov"] is None
    for row in expected["code_C_P2026100002_all"]:
        yield _report(row["report_date"], "C P2026100002", "历史产品", row["process_name"],
                      row["unit"], row["good_qty"], row["defect_qty"])


def _expected_quantity(value, unit):
    quantum = Decimal("0.01") if unit == "KG" else Decimal("1")
    rounded = Decimal(str(value)).quantize(quantum, rounding=ROUND_HALF_UP)
    return f"{rounded:,f} {unit}"


@pytest.mark.asyncio
@pytest.mark.skipif(not os.getenv("BLACKLAKE_ASK_EXPECTED"), reason="requires the local organizer snapshot export")
async def test_offline_dispatch_snapshot_replay(blacklake_app):
    expected = json.loads(Path(os.environ["BLACKLAKE_ASK_EXPECTED"]).read_text(encoding="utf-8-sig"))
    app, rows, _, _ = blacklake_app
    rows[:] = _replay_snapshot(expected)
    results = []
    preview = {}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        for n, question in enumerate(_QUESTIONS, 1):
            data = await _ask(client, question)
            _check_answer(data, n)
            answer = data["answer"]
            unit_lines = dict(line.split("：", 1) for line in answer.splitlines()[1:] if "：" in line)
            if n in {4, 5, 6}:
                partitions = expected["by_process_unit_nov"]
                assert f"共 {len(partitions)} 个分项" in answer
                for row in partitions:
                    value = row[{4: "good", 5: "defect", 6: "defect_rate"}[n]]
                    if n != 6:
                        reading = _expected_quantity(value, row["unit"])
                    elif value is None:
                        reading = "无可计算的报工量"
                    else:
                        reading = f"{value:.3f}".rstrip("0").rstrip(".") + "%"
                    assert f"{row['process_name']} {reading}" in unit_lines[row["unit"]]
            if n in {1, 7}:
                for row in expected["warehouse_daily_nov"]:
                    reading = _expected_quantity(row["good"], row["unit"]) if n == 1 else "0%"
                    assert f"{row['report_date']} {reading}" in unit_lines[row["unit"]]
            if n == 2:
                for row in expected["warehouse_top_products_nov"]:
                    reading = _expected_quantity(row["good"], row["unit"])
                    assert f"{row['product_name']} · {row['product_code']} {reading}" in unit_lines[row["unit"]]
            if n == 9:
                box_days = [row["report_date"] for row in expected["warehouse_daily_nov"]
                            if row["unit"] == "盒" and Decimal(str(row["good"])) > 0]
                assert f"按盒计的成品入库不良数量有记录的全部为 0（共 {len(box_days)} 天）" in answer
                assert all(day not in answer for day in box_days)
            results.append({"n": n, "after": answer, "pass": True})
            if n in {1, 2, 3, 4, 5, 6}:
                preview[n] = data
    if path := os.getenv("BLACKLAKE_ASK_REPLAY"):
        Path(path).write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
        Path(path).with_name("browser-fixtures.json").write_text(
            json.dumps(preview, ensure_ascii=False), encoding="utf-8")


_CUSTOM_STAGE = "砍排修油"
_HAN = re.compile(r"[㐀-鿿]")
_ZH_ANSWERS = {
    4: ["11 月各工序良品量按 2 种单位列出，共 4 个分项。",
        "KG：切配 15.75 KG；成品入库 16.00 KG。", "盒：包装 4 盒；砍排修油 3 盒。"],
    5: ["11 月各工序不良数量：共 4 个分项，4 项有不良；按 KG 计，最高的是成品入库（1.50 KG）；按 盒 计，最高的是包装、砍排修油（1 盒）。",
        "KG：成品入库 1.50 KG；切配 0.25 KG。", "盒：包装 1 盒；砍排修油 1 盒。",
        "按 KG 计，成品入库的不良数量最高，可先核对11 月这道工序的黑湖不良报工单。",
        "按 盒 计，包装的不良数量最高，可先核对11 月这道工序的黑湖不良报工单。"],
    6: ["11 月各工序不良率：共 4 个分项，4 项有不良；按 KG 计，最高的是成品入库（8.571%）；按 盒 计，最高的是砍排修油（25%）。",
        "KG：成品入库 8.571%；切配 1.562%。", "盒：砍排修油 25%；包装 20%。",
        "按 KG 计，成品入库的不良率最高，可先核对11 月这道工序的黑湖不良报工单。",
        "按 盒 计，砍排修油的不良率最高，可先核对11 月这道工序的黑湖不良报工单。"],
    11: ["黑湖数据不含投入量，无法计算出成率。"],
}


def _numbers(lines):
    return [number.replace(",", ".") for number in re.findall(r"\d+(?:[.,]\d+)?", "\n".join(lines))]


@pytest.mark.parametrize(("locale", "question", "period_start", "period_end", "opening"), [
    pytest.param("zh-CN", "上周产量多少？", 16, 22, "2026-11-16 至 2026-11-22：成品入库良品量：26 KG。", id="zh-week"),
    pytest.param("zh-CN", "过去7天产量多少？", 18, 24, "2026-11-18 至 2026-11-24：成品入库良品量：116 KG。", id="zh-rolling"),
    ("en-US", "What was production last week?", 16, 22,
     "Finished goods received: 26 kg of good product from 2026-11-16 to 2026-11-22."),
    ("en-US", "Show output for the past 7 days.", 18, 24,
     "Finished goods received: 116 kg of good product from 2026-11-18 to 2026-11-24."),
    ("it-IT", "Qual è stata la produzione la settimana scorsa?", 16, 22,
     "Prodotti finiti conformi ricevuti: 26 kg dal 2026-11-16 al 2026-11-22."),
    ("it-IT", "Mostra la produzione degli ultimi 7 giorni.", 18, 24,
     "Prodotti finiti conformi ricevuti: 116 kg dal 2026-11-18 al 2026-11-24."),
])
async def test_configured_production_relative_period(blacklake_app, monkeypatch, locale, question,
                                                     period_start, period_end, opening):
    app, rows, read, _ = blacklake_app
    monkeypatch.setattr('smartbi.services.factory_charts.blacklake_gaps.coverage_notice',
                        AsyncMock(return_value=' 数据缺口：无法核实黑湖报工覆盖情况。' if locale == 'zh-CN' else ''))
    monkeypatch.setattr(ExternalProduction, "stale", property(lambda _: True))
    rows.extend(_report(f"2026-11-{day}", "A", "甲", "成品入库", "KG", good, 7)
                for day, good in [(15, 1000), (16, 10), (24, 100), (25, 2000)])
    monkeypatch.setattr(external_production, "business_today", lambda: date(2026, 11, 24))
    probe = AsyncMock(return_value=True)
    monkeypatch.setattr(external_production, "has_configured_blacklake", probe)

    async def read_configured(factory_id, start, end, *, configured_source):
        assert configured_source
        return await read(factory_id, start, end)

    monkeypatch.setattr(external_production, "load_external_production", read_configured)
    provider = AsyncMock(side_effect=TimeoutError("fixture period decision unavailable"))
    monkeypatch.setattr("common.llm_router.call_chain", provider)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post(f"{PREFIX}/factory-analysis", headers={"Accept-Language": locale}, json={
            "question": question, "source": "business", "year": 2026, "period_type": "all",
        })
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    period = data["period"]
    assert (period.get("startDate"), period.get("endDate")) == (
        f"2026-11-{period_start}", f"2026-11-{period_end}",
    ), (period, data["answer"], read.await_args_list)
    probe.assert_awaited_once_with(FACTORY)
    read.assert_awaited_once_with(FACTORY, date(2026, 11, period_start), date(2026, 11, period_end))
    provider.assert_awaited_once()
    payload = json.loads(provider.await_args.args[1]["messages"][-1]["content"])
    assert payload["periodContext"]["today"] == "2026-11-24"
    assert data["status"] == "answered"
    assert data["answer"].startswith(opening)
    assert data["recommendations"] == data["selectedIds"] == []
    if question == "上周产量多少？":
        assert data["answer"] == opening + " 来源：黑湖 · 数据未更新 · 采集于 2026-11-20 08:00 北京时间。 数据缺口：无法核实黑湖报工覆盖情况。"
        print(f"configured last week: {period}")
        assert period["periodType"] == "date_range"
    else:
        assert period["periodType"] == "month_range"


@pytest.mark.parametrize(("locale", "question", "correction", "prompt"), [
    ("en-US", "What was production the week before last?", "last week", "Please use last week"),
    ("en-US", "Show output for the past seven days.", "the past 7 days", "Please use last week"),
    ("it-IT", "Mostra la produzione delle ultime due settimane.", "la settimana scorsa", "Usa la settimana scorsa"),
    ("it-IT", "Qual è stata la produzione la settimana scorsa e questa settimana?", "la settimana scorsa",
     "Usa la settimana scorsa"),
])
async def test_configured_production_unknown_period_asks_for_rephrasing(blacklake_app, monkeypatch, locale, question,
                                                                        correction, prompt):
    app, _, read, _ = blacklake_app
    monkeypatch.setattr(external_production, "business_today", lambda: date(2026, 11, 24))
    monkeypatch.setattr(external_production, "has_configured_blacklake", AsyncMock(return_value=True))

    async def read_configured(factory_id, start, end, *, configured_source):
        assert configured_source
        return await read(factory_id, start, end)

    monkeypatch.setattr(external_production, "load_external_production", read_configured)
    headers = {"Accept-Language": locale}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post(f"{PREFIX}/factory-analysis", json={"question": question}, headers=headers)
        assert response.status_code == 200, response.text
        result = response.json()["data"]
        assert result["status"] == "clarification" and prompt in result["answer"]
        assert not result["period"]["startDate"] and not result["recommendations"]
        read.assert_not_awaited()

        response = await client.post(f"{PREFIX}/factory-analysis", headers=headers, json={
            "question": correction, "contextId": result["contextId"],
        })
        assert response.status_code == 200, response.text
        recovered = response.json()["data"]
        assert recovered["status"] == "answered" and recovered["period"]["startDate"]
        assert recovered["period"]["endDate"]
        assert read.await_count == 1


@pytest.fixture
def configured_totals(blacklake_app, monkeypatch):
    app, rows, read, _ = blacklake_app
    rows.extend([
        _report("2026-10-02", "A", "甲", "成品入库", "KG", 85, 99),
        _report("2026-11-30", "A", "甲", "成品入库", "KG", 10, 99),
    ])
    today = date(2026, 11, 24)

    class Clock(date):
        @classmethod
        def today(cls):
            return today

    monkeypatch.setattr(external_production, "business_today", lambda: today)
    monkeypatch.setattr(conversation, "date", Clock)
    monkeypatch.setattr(external_production, "has_configured_blacklake", AsyncMock(return_value=True))

    async def read_configured(factory_id, start, end, *, configured_source):
        assert configured_source
        return await read(factory_id, start, end)

    monkeypatch.setattr(external_production, "load_external_production", read_configured)
    monkeypatch.setattr("common.llm_router.call_chain", AsyncMock(return_value=None))
    return app, read


async def _localized_ask(client, question, locale):
    response = await client.post(f"{PREFIX}/factory-analysis", json={
        "question": question, "periodType": "all", "year": 2026,
    }, headers={"Accept-Language": locale})
    assert response.status_code == 200, response.text
    return response.json()["data"]


@pytest.mark.parametrize(("locale", "template", "supported", "unsupported"), [
    ("en-US", "Show production {}{}.", ("", "on", "as of", "on the date"), ("around", "near", "circa")),
    ("it-IT", "Mostra la produzione {}{}.", ("", "del", "il", "al", "in data"), ("verso", "prima del", "circa")),
])
async def test_configured_production_date_never_becomes_all_history(configured_totals, locale, template,
                                                                    supported, unsupported):
    app, read = configured_totals
    rng = random.Random(2111)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        cases = [(prefix, "2026-11-18") for prefix in supported + unsupported]
        cases += [(rng.choice(supported + unsupported), f"2026-11-{rng.choice((17, 18, 19, 25)):02}")
                  for _ in range(20)]
        cases += [(rng.choice(unsupported) + " " + rng.choice(("a", "di", "the")), "2026-11-18") for _ in range(5)]
        for prefix, day in cases:
            period_phrase = f"{prefix} {day}".strip()
            for question in (template.format("", period_phrase), f"{period_phrase}, {template.format('', '').strip(' .')}."):
                read.reset_mock()
                actual = await _localized_ask(client, question, locale)
                assert actual["period"]["periodType"] != "all", (question, actual["period"], actual["answer"])
                assert actual["recommendations"] == actual["selectedIds"] == []
                if prefix not in supported:
                    assert actual["status"] == "clarification"
                    assert actual["period"]["periodType"] is None
                    read.assert_not_awaited()
                    continue
                assert actual["period"]["startDate"] == actual["period"]["endDate"] == day
                read.assert_awaited_once_with(FACTORY, date.fromisoformat(day), date.fromisoformat(day))
                baseline = await _localized_ask(client, template.format("", day), locale)
                assert actual["answer"] == baseline["answer"]


@pytest.mark.parametrize(("locale", "question", "chinese", "start", "end", "amount"), [
    ("en-US", "Show production this month.", "本月产量多少？", "2026-11-01", "2026-11-30", 26),
    ("en-US", "Show production last month.", "上月产量多少？", "2026-10-01", "2026-10-31", 85),
    ("it-IT", "Mostra la produzione di questo mese.", "本月产量多少？", "2026-11-01", "2026-11-30", 26),
    ("it-IT", "Mostra la produzione del mese scorso.", "上月产量多少？", "2026-10-01", "2026-10-31", 85),
    ("en-US", "Show production.", "产量多少？", None, None, 111),
    ("it-IT", "Mostra la produzione.", "产量多少？", None, None, 111),
])
async def test_configured_production_month_and_no_period_match_chinese(configured_totals, locale, question,
                                                                     chinese, start, end, amount):
    app, read = configured_totals
    dates = tuple(date.fromisoformat(day) if day else None for day in (start, end))
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        baseline = await _localized_ask(client, chinese, "zh-CN")
        read.assert_awaited_once_with(FACTORY, *dates)
        read.reset_mock()
        actual = await _localized_ask(client, question, locale)
    assert actual["status"] == baseline["status"] == "answered"
    read.assert_awaited_once_with(FACTORY, *dates)
    assert actual["period"]["startDate"] == baseline["period"]["startDate"] == start
    assert actual["period"]["endDate"] == baseline["period"]["endDate"] == end
    assert actual["recommendations"] == actual["selectedIds"] == []
    heading = "Finished goods received" if locale == "en-US" else "Prodotti finiti conformi ricevuti"
    assert actual["answer"].startswith(f"{heading}: {amount} kg")
    assert f"{amount} KG" in baseline["answer"]


@pytest.mark.parametrize(("locale", "bad_question", "correction"), [
    ("en-US", "Show production on 2026-02-30.", "from 2025-12-30 to 2026-01-02"),
    ("it-IT", "Mostra la produzione il 18 novembre.", "dal 2025-12-30 al 2026-01-02"),
])
async def test_configured_production_unresolved_date_can_be_corrected(configured_totals, locale, bad_question, correction):
    app, read = configured_totals
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        result = await _localized_ask(client, bad_question, locale)
        assert result["status"] == "clarification" and result["period"]["periodType"] is None
        assert result["period"]["startDate"] is None
        read.assert_not_awaited()

        response = await client.post(f"{PREFIX}/factory-analysis", json={
            "question": correction, "contextId": result["contextId"],
        }, headers={"Accept-Language": locale})
        assert response.status_code == 200, response.text
        period = response.json()["data"]["period"]
        assert (period["periodType"], period["startDate"], period["endDate"]) == (
            "date_range", "2025-12-30", "2026-01-02",
        )
        read.assert_awaited_once_with(FACTORY, date(2025, 12, 30), date(2026, 1, 2))


_DATE_PARAPHRASES = {
    "en-US": (
        "What was our production on {}?", "Show me our production on {}.",
        "What was the production total on {}?", "Please show production on {}.",
        "How much production did we have on {}?", "Show production on {}, please.",
    ),
    "it-IT": (
        "Qual è stata la nostra produzione del {}?", "Puoi mostrare la produzione del {}?",
        "Quanta produzione abbiamo avuto il {}?", "Mostra la produzione del {}, per favore.",
        "Mostrami la produzione del {}.", "Per favore mostra la produzione il {}.",
    ),
}


def _assert_period_guard(data, read, locale):
    assert data["status"] == "clarification"
    assert data["period"]["periodType"] is None
    assert not data["facts"] and not data["recommendations"] and not data["selectedIds"]
    assert "YYYY-MM-DD" in data["answer"]
    assert not re.search(r"\d", data["answer"].replace("7 days", "days").replace("7 giorni", "giorni"))
    if locale == "zh-CN":
        assert "请" in data["answer"]
    else:
        assert not _HAN.search(data["answer"])
        expected = "Please" if locale == "en-US" else "Usa"
        assert expected in data["answer"]
    read.assert_not_awaited()


@pytest.mark.parametrize(("locale", "question", "day"), [
    (locale, template.format(day), day)
    for locale, templates in _DATE_PARAPHRASES.items()
    for template in templates
    for day in ("2026-11-18", "2026-11-24")
])
async def test_configured_period_guard_paraphrases(configured_totals, locale, question, day):
    app, read = configured_totals
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _localized_ask(client, question, locale)
    assert data["period"]["periodType"] != "all", (question, data["answer"])
    if data["status"] == "clarification":
        _assert_period_guard(data, read, locale)
    else:
        assert data["status"] == "answered"
        assert data["period"]["startDate"] == data["period"]["endDate"] == day
        read.assert_awaited_once_with(FACTORY, date.fromisoformat(day), date.fromisoformat(day))


@pytest.mark.parametrize(("question", "language"), [
    ("Please show me our production in November.", "en-US"),
    ("What was our production last May?", "en-US"),
    ("How much did we make last week?", "en-US"),
    ("Please show production YTD.", "en-US"),
    ("Show production so far.", "en-US"),
    ("Mi dai un riepilogo della resa di novembre?", "it-IT"),
    ("Mostra la produzione da inizio anno.", "it-IT"),
    ("How much did we make in 2026?", "en-US"),
    ("Quanta produzione abbiamo avuto nel mese scorso?", "it-IT"),
    ("Puoi mostrare il totale degli ultimi giorni?", "it-IT"),
    ("请给我过去四季度的销售概况。", "zh-CN"),
    ("明天产量多少？", "zh-CN"),
])
async def test_configured_period_guard_uses_question_language(configured_totals, question, language):
    app, read = configured_totals
    other = "en-US" if language != "en-US" else "it-IT"
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _localized_ask(client, question, other)
    _assert_period_guard(data, read, language)


@pytest.mark.parametrize(("locale", "question", "phrase"), [
    ("zh-CN", "10月上旬产量", "上旬"),
    ("zh-CN", "10月前半月产量", "前半月"),
    ("zh-CN", "8月以来产量", "以来"),
    ("zh-CN", "过去三个月产量", "过去三个月"),
    ("zh-CN", "前三个月产量", "前三个月"),
    ("zh-CN", "过去一年产量", "过去一年"),
    ("zh-CN", "10-01到10-15产量", "10-01到10-15"),
    ("zh-CN", "10.1-10.15产量", "10.1-10.15"),
    ("zh-CN", "1号到15号产量", "1号到15号"),
    ("zh-CN", "上半月产量", "上半月"),
    ("zh-CN", "月初产量", "月初"),
    ("zh-CN", "综合分析Q3", "Q3"),
    ("en-US", "Show production in the season before the last holiday.", "the season before the last holiday"),
    ("en-US", "Show production in the last two weeks.", "last two weeks"),
    ("en-US", "Show production year to date.", "year to date"),
    ("it-IT", "Mostra la produzione della settimana passata.", "settimana passata"),
    ("it-IT", "Mostra la produzione di quest’anno.", "quest’anno"),
])
async def test_configured_exit_guard_quotes_unconsumed_period(configured_totals, locale, question, phrase):
    app, read = configured_totals
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _localized_ask(client, question, locale)
    assert data["status"] == "clarification" and phrase in data["answer"], data
    assert not data["selectedIds"] and not data["facts"]
    read.assert_not_awaited()


@pytest.mark.parametrize(("locale", "question", "first_day"), [
    ("zh-CN", "这个月产量", "2026-11-01"),
    ("zh-CN", "当月产量", "2026-11-01"),
    ("zh-CN", "最近两个星期产量", "2026-11-11"),
    ("en-US", "Show production in the current month.", "2026-11-01"),
])
async def test_configured_exit_guard_keeps_recognized_window(configured_totals, locale, question, first_day):
    app, read = configured_totals
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _localized_ask(client, question, locale)
    assert data["status"] != "clarification", data
    assert data["period"]["startDate"] == first_day
    read.assert_awaited_once()


@pytest.mark.asyncio
async def test_configured_cost_denial_is_not_partial_coverage(configured_totals, monkeypatch):
    from . import cost_authorization
    from smartbi.api import factory_production_gold
    app, _ = configured_totals
    cost_read = AsyncMock()
    access = AsyncMock(side_effect=cost_authorization.CostPermissionDenied())
    monkeypatch.setattr(factory_production_gold, "_can_view_cost", lambda _: True)
    monkeypatch.setattr(cost_authorization, "authorize_batches", access)
    monkeypatch.setattr(external_production, "load_external_cost", cost_read)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _localized_ask(client, "明天生产总成本", "zh-CN")
    access.assert_awaited_once()
    assert data["status"] == "unavailable"
    assert "没有黑湖工单成本查看权限" in data["answer"]
    assert "未覆盖全部" not in data["answer"]
    cost_read.assert_not_awaited()


@pytest.mark.asyncio
@pytest.mark.parametrize("can_view_cost", [False, True])
async def test_configured_period_guard_respects_cost_access(configured_totals, monkeypatch, can_view_cost):
    from smartbi.api import factory_production_gold
    from .cost_scope import FULL, CostScope

    app, _ = configured_totals
    cost_read = AsyncMock()
    access = AsyncMock(return_value=CostScope(FULL))
    monkeypatch.setattr(factory_production_gold, "_can_view_cost", lambda _: can_view_cost)
    monkeypatch.setattr(factory_production_gold.process_secret, "resolve_cost_scope", access)
    monkeypatch.setattr(external_production, "load_external_cost", cost_read)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _localized_ask(client, "明天生产总成本", "zh-CN")
    if can_view_cost:
        access.assert_awaited_once()
        _assert_period_guard(data, cost_read, "zh-CN")
    else:
        access.assert_not_awaited()
        assert data["status"] == "unavailable"
        assert "没有黑湖工单成本查看权限" in data["answer"]
        cost_read.assert_not_awaited()


@pytest.mark.asyncio
@pytest.mark.parametrize("locale", ("zh-CN", "en-US", "it-IT"))
@pytest.mark.parametrize("n", (4, 5, 6, 11))
async def test_blacklake_foreign_answers_translate_generic_units_and_stages(blacklake_app, monkeypatch, n, locale):
    app, rows, _, _ = blacklake_app
    rows.append(_report("2026-11-16", "other", "其他产品", _CUSTOM_STAGE, "盒", 3, 1))
    model = AsyncMock(side_effect=AssertionError("clear report intent must bypass general planner"))
    monkeypatch.setattr("common.llm_router.call_chain", model)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post(f"{PREFIX}/factory-analysis", headers={"Accept-Language": locale}, json={
            "source": "business", "question": _QUESTIONS[n - 1], "year": 2026, "period_type": "all"})
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    model.assert_not_awaited()
    lines = data["answer"].splitlines()
    if locale == "zh-CN":
        assert lines == _ZH_ANSWERS[n]  # Chinese answers stay verbatim.
        return
    assert data["status"] == "answered" and len(lines) == len(_ZH_ANSWERS[n])
    # The generic stages are localized. The customer-defined name stays verbatim.
    assert not _HAN.search(data["answer"].replace(_CUSTOM_STAGE, "")), data["answer"]
    # Numbers are the same as in the Chinese answer (decimal comma aside).
    if n != 11:
        assert _numbers(lines[1:3]) == _numbers(_ZH_ANSWERS[n][1:3])
        assert _CUSTOM_STAGE in lines[2]
        units, packaging, cutting = {
            "en-US": ("boxes", "packaging", "cutting and preparation"),
            "it-IT": ("scatole", "confezionamento", "taglio e preparazione"),
        }[locale]
        assert units in lines[2] and packaging in lines[2]
        assert cutting in lines[1]
        assert "1 box" in lines[2] if (n, locale) == (5, "en-US") else True
        assert "1 scatola;" in lines[2] if (n, locale) == (5, "it-IT") else True


_LANGUAGE_NEUTRAL_QUESTIONS = [
    ("zh-CN", "2026年11月切配工序的良品量是多少？请标单位。"),
    ("en-US", "How much good output did the 切配 process record in Nov 2026? Please show the unit."),
    ("it-IT", "Quanta produzione conforme ha registrato la fase 切配 a nov. 2026? Indica l’unità di misura."),
]


@pytest.mark.asyncio
async def test_blacklake_good_by_process_route_is_language_neutral(blacklake_app, monkeypatch):
    """B130: language may only change the wording; the decision model picks the same tool and parameters."""
    app, _, read, _ = blacklake_app
    today = date(2026, 11, 24)
    monkeypatch.setattr(external_production, "business_today", lambda: today)
    monkeypatch.setattr(external_production, "has_configured_blacklake", AsyncMock(return_value=True))

    async def read_configured(factory_id, start, end, *, configured_source):
        assert configured_source
        return await read(factory_id, start, end)

    monkeypatch.setattr(external_production, "load_external_production", read_configured)
    decisions = []

    async def stub_model(_slot, request, **_kwargs):
        payload = json.loads(request["messages"][-1]["content"])
        catalog = payload["catalog"]
        if "periodContext" in payload:
            # Period step: any non-comparison candidate, plus the November window.
            chosen = next(item for item in catalog if not item["id"].endswith("compare-periods"))
            body = {"selected_ids": [chosen["id"]], "periods": [
                {"start": "2026-11-01", "end": "2026-11-30", "label": "2026-11"}]}
        else:
            chosen = next(item for item in catalog
                          if item["familyId"] == "blacklake-production.process.good" and item["unit"] == "KG")
            decisions.append((chosen["familyId"], chosen["unit"]))
            body = {"selected_ids": [chosen["id"]]}
        return {"choices": [{"message": {"content": json.dumps(body)}}]}

    monkeypatch.setattr("common.llm_router.call_chain", stub_model)
    answers = {}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        for locale, question in _LANGUAGE_NEUTRAL_QUESTIONS:
            conversation.clear_contexts()
            response = await client.post(f"{PREFIX}/factory-analysis", headers={"Accept-Language": locale}, json={
                "question": question, "source": "business", "year": 2026, "period_type": "all"})
            assert response.status_code == 200, response.text
            data = response.json()["data"]
            answers[locale] = data
            assert data["status"] == "answered", (locale, data["answer"])
            assert data["plannerMode"]["mode"] == "ai", (locale, data["plannerMode"])
            assert "15.75" in data["answer"].replace(",", "."), (locale, data["answer"])

    # The model was asked for the same family and unit once per language, over the same period.
    assert decisions == [("blacklake-production.process.good", "KG")] * 3
    selected = {tuple(item["id"].split("@")[0] for item in data["recommendations"]) for data in answers.values()}
    assert selected == {("blacklake-production.process.good",)}, selected
    assert {(data["period"]["startDate"], data["period"]["endDate"]) for data in answers.values()} == {
        ("2026-11-01", "2026-11-30")}
