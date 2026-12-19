"""Native (non-Blacklake) question path: relative periods use Shanghai calendar windows.

Real FastAPI route + real recommendation/engine/planner-rule code.  Only the
data source (``sources.load`` rows) and the LLM chain are replaced.
"""
import json
from contextlib import asynccontextmanager
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal

import pandas as pd
import pytest
from httpx import ASGITransport, AsyncClient

from common.smartbi_analysis_cache import AnalysisScope, fingerprint
from smartbi import config
from smartbi.api import financial_dashboard as api
from smartbi.services import external_production as snapshots
from smartbi.services.factory_charts import conversation, conversation_store, detail_store, native_period, ranking, sources
from smartbi.services.factory_charts import finance_auth, finance_sources, operational_sources, captured_sources, trusted_business_sources
from smartbi.services.factory_charts.engine import Dataset
from .test_detail_api import app_for, clean_details  # noqa: F401  (autouse deterministic detail store)
from .test_currency_details import SOURCE as SKU_SALES_SOURCE
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

TODAY = date(2026, 11, 23)  # Monday; last week = 2026-11-16 .. 2026-11-22
ROWS = [  # (day, quantity): before / inside last week / this week
    ("2026-11-10", 100), ("2026-11-16", 10), ("2026-11-18", 20), ("2026-11-22", 30), ("2026-11-23", 1000),
]
STOCK_LOADERS = {module: module.load for module in (sources, operational_sources, trusted_business_sources)}


def pin_today(monkeypatch, today):
    """Pin both clocks the route reads: the Shanghai business day (native windows) and the month resolver's
    date.today() in conversation.resolve_period (近N个月 / 今年 / 上月), so no answer depends on the run date."""
    class FrozenDate(date):
        @classmethod
        def today(cls):
            return today

    monkeypatch.setattr(snapshots, "business_today", lambda: today)
    monkeypatch.setattr(conversation, "date", FrozenDate)


async def scope_fixture(question, factory_id, scope, subjects, recommendations, history, *, cache_scope=None):
    """Script the added decision separately from chart/ranking mocks in the existing fixtures."""
    from .planner_catalog import _UNIT_SCOPE
    names = ("P1", "蓝莓果酱", "不存在", "酱牛肉", "牛肉", "鸡胸", "未知原料", "演示产品A", "演示产品B",
             "演示·藤椒掌中宝200g", "演示·香辣鸡丁300g")
    name = next((name for name in names if name in question), "")
    if question == "产品P的生产、质量和成本放一起看":
        name = "P"
    unit_match = _UNIT_SCOPE.search(question)
    unit = unit_match[1] if unit_match else ""
    return dict(mode="ai", subjectKind="named" if name else "group" if question == "成品库存按产品分布" else "none", subjectText=name,
                periods=[], periodKind="inherit", periodText="", requiredFilter="", metrics=[dict(text=question, unit=unit,
                familyId="production.product-share" if unit else "production.products")])


@pytest.fixture(autouse=True)
def harness(monkeypatch):
    monkeypatch.setattr(conversation, "business_scope", scope_fixture)
    async def native_factory(_factory_id):
        return False

    monkeypatch.setattr("smartbi.services.external_production.has_configured_blacklake", native_factory)
    pin_today(monkeypatch, TODAY)
    old = conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    state = {"rows": list(ROWS), "plan_versions": [], "rank_versions": [], "model_calls": 0,
             "loads": 0, "wip_quantity": 52, "reverse_stock": False}

    async def load(_factory, request, _can_price, auth_request=None):
        state["loads"] += 1
        frame = pd.DataFrame([{"日期": d, "来源主键": f"b{i}-{p}", "批次": f"B{i}-{p}", "产品ID": p, "产品": f"演示产品{p}",
                               "单位": "袋", "产量": q // 2} for i, (d, q) in enumerate(state["rows"]) for p in "AB"])
        datasets = [Dataset(frame, "production · 已完成生产批次")]
        # No 日期 column (wip-flow shape) and a current snapshot dated today: neither is a daily record.
        datasets.append(Dataset(pd.DataFrame([{"产品": "演示产品A", "产量": 777, "单位": "袋"},
                                              {"产品": "演示产品B", "产量": 555, "单位": "袋"}]), "wip-flow · 已记录守恒流转"))
        if request.period_type == "all" or request.include_current_stock:
            datasets.append(Dataset(pd.DataFrame([{"日期": "2026-11-23", "原料": "盐", "库存数量": 9000, "单位": "kg"},
                                                  {"日期": "2026-11-23", "原料": "糖", "库存数量": 8000, "单位": "kg"}]),
                                    "inventory · 物料批次可用库存快照"))
            finished, _ = trusted_business_sources.qualify_finished_goods_rows([
                {"日期": "2026-11-23", "工厂ID": _factory, "成品批次ID": unit, "产品ID": "A", "产品": "演示产品A",
                 "单位": unit, "已生产数量": qty + 3, "已发货数量": 2, "抽样消耗数量": 0, "已预留数量": 1,
                 "可用数量": qty, "状态": "AVAILABLE"}
                for unit, qty in [("袋", 123), ("盒", 456)]
            ], _factory)
            datasets.extend([
                Dataset(pd.DataFrame(finished), "finished-goods-inventory · 独立成品库存当前快照"),
                Dataset(pd.DataFrame([
                    {"产品ID": "A", "单位": "kg", "可用量": state["wip_quantity"], "状态": "AVAILABLE"},
                    {"产品ID": "A", "单位": "kg", "可用量": 321, "状态": "RETURNED"},
                    {"产品ID": "A", "单位": "kg", "可用量": 0, "状态": "DEPLETED"},
                ]), "wip-inventory · 半成品当前快照"),
            ])
        datasets.append(Dataset(pd.DataFrame([{"日期": "2026-11-23", "原料": "盐", "库存数量": 99888, "单位": "kg"}]),
                                "historical-inventory · 已关账期间库存快照"))
        if state["reverse_stock"]:
            for dataset in native_period.current_stock_datasets(datasets):
                dataset.frame = dataset.frame.iloc[::-1].reset_index(drop=True)
        return datasets, [], []

    async def empty(*_a, **_k):
        return [], [], []

    async def allowed(*_a):
        return finance_auth.FinanceAccess(True, True)

    async def empty_stock_minimums(_factory):
        return []

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr(sources, "load_stock_minimums", empty_stock_minimums)
    for adapter in (finance_sources, operational_sources, captured_sources, trusted_business_sources):
        monkeypatch.setattr(adapter, "load", empty)
    monkeypatch.setattr(finance_auth, "factory_finance_access", allowed)

    async def provider(_slot, payload, **kwargs):
        state["model_calls"] += 1
        body = json.loads(payload["messages"][1]["content"])
        if isinstance(body, list):
            content = json.dumps({"rankings": [{"id": item["id"], "reason_code": item["allowed_reason_codes"][0]}
                                              for item in body]})
            return {"choices": [{"message": {"content": content}}]}
        candidates = body["catalog"]
        candidate = next((item for item in candidates if item["familyId"] == "production.products"),
                         candidates[0])
        content = json.dumps({"selected_ids": [candidate["id"]]})
        return {"choices": [{"message": {"content": content}}]}

    monkeypatch.setattr("common.llm_router.call_chain", provider)
    real_plan, real_rank = conversation.plan, ranking.rank

    async def spy_plan(*args, **kwargs):
        state["plan_versions"].append(kwargs.get("data_version"))
        return await real_plan(*args, **kwargs)

    async def spy_rank(*args, **kwargs):
        state["rank_versions"].append(kwargs.get("data_version"))
        return await real_rank(*args, **kwargs)

    monkeypatch.setattr(conversation, "plan", spy_plan)
    monkeypatch.setattr(ranking, "rank", spy_rank)
    yield state
    conversation_store.set_store_for_tests(old)


async def ask(question, *, locale="zh-CN", role="factory_super_admin", **extra):
    async with AsyncClient(transport=ASGITransport(app=app_for(role=role)), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": question, **extra},
                                     headers={"Accept-Language": locale})
    assert response.status_code == 200, response.text
    return response.json()["data"]


@pytest.mark.parametrize(("question", "families", "reason"), [
    ("当前月饼库存多少", ["finished-goods-inventory.finished_goods.inventory.current"], "filter"),
    ("规格1.5-2.5kg的产品产量", ["production.products"], "filter"),
    ("最低库存是多少", ["finished-goods-inventory.finished_goods.inventory.current", "inventory.stock.materials"], None),
    ("本月发货量", ["sales-sku.sales.sku"], "metric"),
    ("本月销售金额", ["sales-sku.sales.sku"], None),
])
async def test_r2_live_question(harness, monkeypatch, question, families, reason):
    from common import llm_router

    original_provider = llm_router.call_chain
    original_load = sources.load
    pin_today(monkeypatch, date(2026, 12, 10))
    harness["rows"].extend([("2026-12-01", 30), ("2026-12-10", 40)])
    seen = []

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        datasets.append(Dataset(pd.DataFrame([
            {"日期": "2026-12-01", "产品ID": "A", "产品": "甲", "单位": "袋", "数量": 1,
             "订单行ID": "L1", "订单ID": "O1", "订单行小计": 18000, "订单总额": 18000},
            {"日期": "2026-12-02", "产品ID": "B", "产品": "乙", "单位": "袋", "数量": 1,
             "订单行ID": "L2", "订单ID": "O2", "订单行小计": 1048, "订单总额": 1048},
        ]), SKU_SALES_SOURCE, currency="CNY"))
        return datasets, errors, gaps

    async def provider(slot, payload, *, content_validator=None, **kwargs):
        prompt, request = payload["messages"][:2]
        body = json.loads(request["content"])
        if isinstance(body, list):
            return await original_provider(slot, payload, **kwargs)
        assert body["question"] == question
        chosen = [next(item["id"] for item in body["catalog"] if item["familyId"] == family
                       or item["familyId"].endswith("." + family)) for family in families]
        seen.append(families)
        decision = {"selected_ids": chosen}
        if reason == "filter" and '"unsupportedFilter"' in prompt["content"]:
            condition = "月饼" if question.startswith("当前") else "1.5-2.5kg"
            # A refusal must win even if the model also leaves an unfiltered chart selected.
            decision.update(unsupported="filter", unsupportedFilter=condition)
        elif question == "最低库存是多少" and '"aggregation":"minimum"' in prompt["content"]:
            decision["aggregation"] = "minimum"
        content = json.dumps(decision, ensure_ascii=False)
        assert content_validator(content) is None
        return {"choices": [{"message": {"content": content}}]}

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr(llm_router, "call_chain", provider)
    result = await ask(question)
    assert seen == [families], result
    if reason:
        assert result["status"] == "unavailable", result["answer"]
        assert result["facts"] == result["selectedIds"] == result["recommendations"] == []
        assert "19,048" not in result["answer"]
        expected = {"当前月饼库存多少": "月饼", "规格1.5-2.5kg的产品产量": "1.5-2.5kg", "本月发货量": "发货量"}
        assert expected[question] in result["answer"]
    elif question == "最低库存是多少":
        assert result["status"] == "answered", result
        assert result["answer"].startswith("最低库存") and "合计" not in result["answer"]
        assert {fact["value"] for fact in result["facts"]} >= {"8,000", "123", "456"}
    else:
        assert result["status"] == "answered" and "19,048元" in result["answer"]


@pytest.mark.parametrize(("question", "expected"), [
    ("Classifica delle giacenze", "9.000 kg"),
    ("Quali materiali hanno scorte insufficienti?", "soglia"),
])
async def test_r2_italian_stock_prose_with_chinese_ui(harness, monkeypatch, question, expected):
    async def minimums(_factory):
        return [{"material_id": "salt", "material_name": "盐", "minimum": 10000, "minimum_unit": "kg",
                 "available": 9000, "batch_count": 1, "stock_unit": "kg"}]

    monkeypatch.setattr(sources, "load_stock_minimums", minimums)
    result = await ask(question)
    assert result["answer"].startswith("Ambito: tutti i materiali dello stabilimento."), result["answer"]
    assert expected in result["answer"].lower()


@pytest.mark.asyncio
@pytest.mark.parametrize(("question", "unsupported", "notice"), [
    ("规格1.5-2.5kg的产品产量", "filter", "筛选条件"),
    ("目前周转天数", "metric", "指标或统计口径"),
    ("本月采购入库了多少次", "metric", "指标或统计口径"),
])
async def test_unavailable_requested_scope_does_not_return_factory_totals(monkeypatch, harness,
                                                                           question, unsupported, notice):
    from common import llm_router

    normal_provider = llm_router.call_chain

    async def provider(slot, payload, **kwargs):
        body = json.loads(payload["messages"][1]["content"])
        if isinstance(body, list) or body["question"] == "产品产量":
            return await normal_provider(slot, payload, **kwargs)
        assert body["question"] == question
        content = json.dumps({"selected_ids": [], "unsupported": unsupported})
        validation_error = kwargs["content_validator"](content)
        if validation_error:
            raise ValueError(validation_error)
        return {"choices": [{"message": {"content": content}}]}

    monkeypatch.setattr(llm_router, "call_chain", provider)
    result = await ask(question)

    assert result["status"] == "unavailable"
    assert notice in result["answer"]
    assert result["plannerMode"]["unsupported"] == unsupported
    assert result["facts"] == result["selectedIds"] == result["recommendations"] == []

    control = await ask("产品产量")
    assert control["status"] == "answered"
    assert control["facts"] and control["selectedIds"]


@pytest.mark.asyncio
async def test_last_week_counts_only_rows_inside_the_shanghai_week(harness):
    data = await ask("上周各产品产量多少")
    assert data["status"] == "answered", data
    assert data["answer"].startswith("统计期间：2026-11-16 至 2026-11-22")
    assert "60袋" in data["answer"], data["answer"]
    assert "1,160" not in data["answer"] and "1160" not in data["answer"]
    assert data["period"]["startDate"] == "2026-11-16" and data["period"]["endDate"] == "2026-11-22"
    print(f"bounded last week: {data['period']}")
    assert data["period"]["periodType"] != "all"
    assert harness["model_calls"] >= 1
    # Undated / snapshot datasets are excluded and said so, never mixed into the period.
    # Excluded datasets do not touch a production question, so no notice and no internal code.
    assert "未计入" not in data["answer"] and "wip-flow" not in data["answer"] and "inventory" not in data["answer"]
    assert "777" not in data["answer"] and "9,000" not in data["answer"]


@pytest.mark.asyncio
async def test_empty_window_says_no_records_and_never_widens_to_history(harness):
    harness["rows"] = [("2026-10-18", 880), ("2026-10-10", 534)]
    data = await ask("上周各产品产量多少")
    assert data["status"] == "unavailable"
    assert "2026-11-16 至 2026-11-22" in data["answer"] and "该期间没有记录" in data["answer"]
    assert "1,413" not in data["answer"] and "880" not in data["answer"] and "袋" not in data["answer"]
    assert data["recommendations"] == []
    # windowRecords counts dated rows only: the undated 777/555 rows and the inventory snapshot cannot hide emptiness.
    assert "未计入" not in data["answer"]


@pytest.mark.asyncio
async def test_question_without_time_word_keeps_all_history(harness):
    data = await ask("各产品产量多少")
    assert data["status"] == "answered", data
    assert "统计期间" not in data["answer"] and "未计入" not in data["answer"]
    assert "1,160袋" in data["answer"], data["answer"]
    assert "startDate" not in data["period"]


@pytest.mark.asyncio
@pytest.mark.parametrize(("question", "expected_total", "window"), [
    ("本周产量多少", "1,000袋", "2026-11-23 至 2026-11-23"),
    ("昨天产量多少", "30袋", "2026-11-22 至 2026-11-22"),
    ("近7天产量多少", "1,050袋", "2026-11-17 至 2026-11-23"),
])
async def test_other_relative_words_use_their_own_window(harness, question, expected_total, window):
    data = await ask(question)
    assert data["status"] == "answered", data
    assert data["answer"].startswith(f"统计期间：{window}"), data["answer"]
    assert expected_total in data["answer"], data["answer"]
    assert data["period"]["periodType"] != "all"


@pytest.mark.asyncio
async def test_last_and_this_month_use_the_calendar_month(harness):
    harness["rows"] = [("2026-10-31", 4), ("2026-11-01", 6), ("2026-11-23", 10), ("2026-12-01", 98)]
    this_month = await ask("本月产量多少")
    assert this_month["answer"].startswith("统计期间：2026-11-01 至 2026-11-23")
    assert "16袋" in this_month["answer"], this_month["answer"]
    last_month = await ask("上个月产量多少")
    assert last_month["answer"].startswith("统计期间：2026-10-01 至 2026-10-31")
    assert "4袋" in last_month["answer"], last_month["answer"]
    assert last_month["period"]["periodType"] == "month_range"


@pytest.mark.asyncio
@pytest.mark.parametrize("failed", [False, True], ids=["source-zero", "source-read-failed"])
async def test_weimei_month_empty_identifies_the_production_read(harness, monkeypatch, failed):
    from unittest.mock import AsyncMock

    production = Dataset(pd.DataFrame(), "production · 已完成生产批次")
    error = {"source": "production", "message": "来源读取失败"}
    other = Dataset(pd.DataFrame([{"日期": "2026-11-22", "产量": 79865, "单位": "袋"}]),
                    "wip-flow · 其他来源哨兵")
    dataset = ([other], [error], []) if failed else ([production], [], [])
    loader = AsyncMock(return_value=dataset)
    monkeypatch.setattr(sources, "load", loader)
    async with AsyncClient(transport=ASGITransport(app=app_for(factory="FOOD_0000_001", role="department_admin")),
                           base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": "Produzione mese corrente"},
                                     headers={"Accept-Language": "it-IT"})
    assert response.status_code == 200, response.text
    data = response.json()["data"]
    print(f"production failed={failed}: {data.get('sourceReads')}, {data['answer']}")
    assert data["status"] == "unavailable" and data["facts"] == [] and "79865" not in data["answer"]
    assert loader.await_args.args[0] == "FOOD_0000_001"
    [read] = data["sourceReads"]
    assert (read["source"], read["startDate"], read["endDate"]) == ("production", "2026-11-01", "2026-11-23")
    if failed:
        assert read["status"] == "error" and "rowCount" not in read
        assert error in data["sourceErrors"] and "Nessuna registrazione" not in data["answer"]
    else:
        assert read["status"] == "read" and read["rowCount"] == 0
        assert data["sourceErrors"] == [] and "Nessuna registrazione" in data["answer"]


@pytest.mark.asyncio
async def test_two_periods_do_not_share_cache_keys_and_same_period_does(harness):
    await ask("上周各产品产量多少")
    await ask("本周各产品产量多少")
    await ask("上周各产品产量多少")
    rank, plan = harness["rank_versions"], harness["plan_versions"]
    # Every window gets its own fingerprint; the repeated window reproduces its key.
    assert len({fingerprint(v) for v in rank if v.get("start_date")}) == 2
    last_week_keys = {fingerprint(v) for v in plan if v["scope"].get("dayWindow") == ["2026-11-16", "2026-11-22"]}
    this_week_keys = {fingerprint(v) for v in plan if v["scope"].get("dayWindow") == ["2026-11-23", "2026-11-23"]}
    assert len(last_week_keys) == 1 and len(this_week_keys) == 1 and last_week_keys.isdisjoint(this_week_keys)


@pytest.mark.asyncio
async def test_follow_up_keeps_window_and_new_year_word_replaces_it(harness):
    first = await ask("上周各产品产量多少")
    follow = await ask("再看一次", contextId=first["contextId"])
    assert follow["answer"].startswith("统计期间：2026-11-16 至 2026-11-22")
    widened = await ask("看今年产量", contextId=first["contextId"])
    assert "统计期间" not in widened["answer"], widened["answer"]


@pytest.mark.asyncio
async def test_two_relative_words_fail_closed(harness):
    data = await ask("上周和本周产量对比")
    assert data["status"] == "clarification"
    assert "多个不明确期间" in data["answer"]


def test_week_boundaries_are_monday_to_sunday():
    scope, error = native_period.resolve("上周", {"year": 2026, "period_type": "all", "start_month": 1, "end_month": 12},
                                         today=date(2026, 11, 29))  # Sunday
    assert error is None and scope["dayWindow"] == ["2026-11-16", "2026-11-22"]
    scope, _ = native_period.resolve("上周", {"year": 2026}, today=date(2026, 1, 1))  # crosses the year
    assert scope["dayWindow"] == ["2025-12-22", "2025-12-28"]


@pytest.mark.asyncio
async def test_window_with_rows_but_too_few_for_a_chart_is_not_reported_as_empty(harness, monkeypatch):
    harness["rows"] = [("2026-11-18", 20)]
    async def one_row(_factory, request, _can_price, auth_request=None):
        frame = pd.DataFrame([{"日期": "2026-11-18", "来源主键": "b1", "批次": "B1", "产品ID": "A",
                               "产品": "演示产品A", "单位": "袋", "产量": 20}])
        return [Dataset(frame, "production · 已完成生产批次")], [], []
    monkeypatch.setattr(sources, "load", one_row)
    data = await ask("上周产量多少")
    assert "该期间没有记录" not in data["answer"], data["answer"]


NO_WINDOW_CACHE_KEY = {  # what main computed for model_dump(exclude={"factory_id", "detail_candidate_ids"}) before this PR
    "source": "business", "upload_id": None, "inspection_upload_id": None, "cost_upload_id": None,
    "year": 2026, "period_type": "all", "start_month": 1, "end_month": 12,
    "include_optional": True, "use_ai": False, "guided": True, "analysis_subject": None,
}


@pytest.mark.asyncio
async def test_snapshot_dated_today_is_not_a_record_for_a_window_containing_today(harness):
    harness["rows"] = [("2026-10-18", 880), ("2026-10-10", 534)]
    data = await ask("今天产量多少")  # inventory snapshot rows carry today's date but are not daily records
    assert data["status"] == "unavailable" and "该期间没有记录" in data["answer"], data
    # A snapshot's query date never makes it a daily fact. Today-stock can
    # still answer independently even when today's daily record count is zero.
    stock = await ask("今天库存多少")
    assert stock["status"] == "answered", stock
    assert "123袋" in stock["answer"] and "99,888" not in stock["answer"]
    assert "统计期间" not in stock["answer"] and "该期间没有记录" not in stock["answer"]


@pytest.mark.parametrize("question", ["库存多少", "现在库存多少", "目前库存多少", "当前库存多少", "今天还有多少在库"])
async def test_today_and_current_stock_have_identical_balances(monkeypatch, question):
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    today = await ask("今天库存多少")
    current = await ask(question)
    assert today["answer"].startswith("当前库存（读取于 2026-11-23 17:06，上海时间）")
    assert today["facts"] == current["facts"]
    assert {(fact["label"], fact["value"], fact["unit"]) for fact in today["facts"]} == {
        ("物料库存", "17,000", "kg"), ("成品库存", "123", "袋"), ("成品库存", "456", "盒"),
        ("半成品库存", "52", "kg"),
    }
    assert "1,000" not in today["answer"] and "99,888" not in today["answer"]


@pytest.mark.parametrize(("locale", "question", "with_balance", "empty", "unavailable", "wip"), [
    ("zh-CN", "今天库存多少", "物料库存: 17,000kg", "截至读取时间，物料库存、成品库存没有在库数量记录。",
     "当前库存数量暂不可用。", "半成品库存"),
    ("en-US", "How much stock is available today?", "material stock: 17,000 kg",
     "As of the read time, there are no on-hand quantity records for material stock, finished goods stock.",
     "Current stock quantities are unavailable.", "work-in-progress stock"),
    ("it-IT", "Quante giacenze ci sono oggi?", "giacenza materiali: 17.000 kg",
     "Al momento della lettura non risultano quantità in giacenza per giacenza materiali, giacenza prodotti finiti.",
     "Le quantità attuali di magazzino non sono disponibili.", "giacenza semilavorati"),
])
@pytest.mark.parametrize("read", ["empty", "balance", "partial_failure", "wip_failure", "all_failed"])
async def test_stock_snapshot_source_outcomes(locale, question, with_balance, empty, unavailable, wip, read, monkeypatch):
    original_load = sources.load
    stock_sources = ("inventory", "finished-goods-inventory", "wip-inventory")

    async def load(*args, **kwargs):
        datasets, _, _ = await original_load(*args, **kwargs)
        by_source = {dataset.source.split(" · ", 1)[0]: dataset for dataset in datasets}
        failed = {"partial_failure": stock_sources[1:2], "wip_failure": stock_sources[2:],
                  "all_failed": stock_sources}.get(read, ())
        stock = [Dataset(by_source[source].frame.iloc[:0], by_source[source].source)
                 for source in stock_sources[:2] if source not in failed]
        if read == "balance":
            stock = [by_source[source] for source in stock_sources[:2]]
        return [by_source["production"], *stock], [{"source": source, "message": "fixture read failure"} for source in failed], []

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    result = await ask(question, locale=locale)
    assert "2026-11-23 17:06" in result["answer"]
    assert wip in " ".join(result["limitations"])
    assert (empty in result["answer"]) is (read == "empty")
    assert (unavailable in result["answer"]) is read.endswith(("failure", "failed"))
    assert (with_balance in result["answer"]) is (read == "balance")
    assert result["status"] == ("answered" if read in {"empty", "balance"} else "unavailable")
    assert bool(result["facts"]) is (read == "balance")
    assert all(fact["source"] in {native_period.stock_label(source, locale) for source in stock_sources}
               for fact in result["facts"])
    assert not result["cacheHit"]


@pytest.mark.parametrize("question", [
    "Quanto è il magazzino di oggi?", "Quanto c'è in magazzino?", "Cosa abbiamo in magazzino oggi?",
])
async def test_magazzino_balance_uses_current_stock(question, monkeypatch):
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    result = await ask(question, locale="it-IT")
    assert result["answer"].startswith("Giacenza attuale (rilevata alle 2026-11-23 17:06, ora di Shanghai)")
    assert {fact["source"] for fact in result["facts"]} == {
        "giacenza materiali", "giacenza prodotti finiti", "giacenza semilavorati",
    }


@pytest.mark.parametrize(("locale", "question", "opening", "balances"), [
    ("zh-CN", "今天库存多少", "当前库存（读取于 2026-11-23 17:06，上海时间）",
     ["物料库存: 17,000kg", "成品库存: 456盒", "成品库存: 123袋", "半成品库存: 52kg"]),
    ("en-US", "How much stock is available today?", "Current stock (read at 2026-11-23 17:06, Shanghai time)",
     ["material stock: 17,000 kg", "finished goods stock: 456 boxes", "finished goods stock: 123 bags",
      "work-in-progress stock: 52 kg"]),
])
async def test_supported_chinese_and_english_stock_wording_is_unchanged(locale, question, opening, balances, monkeypatch):
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    result = await ask(question, locale=locale)
    assert result["answer"].splitlines() == [opening, *balances]


@pytest.mark.parametrize(("question", "prompt"), [
    ("今天搬运了多少库存", "现在库存多少"),
    ("How much stock is available to palletize today?", "How much stock is available now?"),
    ("Cosa possiamo preparare a magazzino?", "Quanto c'è in magazzino?"),
])
async def test_unrecognized_stock_asks_for_rephrasing_after_unrelated_selection(question, prompt, harness):
    first = await ask("今天各产品产量", locale="en-US")
    assert first["recommendations"] and harness["plan_versions"]
    planned = len(harness["plan_versions"])
    for extra in ({}, {"contextId": first["contextId"]}):
        result = await ask(question, locale="en-US", **extra)
        planned += 1
        assert len(harness["plan_versions"]) == planned
        assert result["status"] == "clarification"
        assert result["followUpQuestions"] == [prompt] and prompt in result["answer"]
        assert not result["recommendations"] and not result["facts"]
    assert len(harness["plan_versions"]) == planned


async def test_planner_failure_on_stock_question_is_not_blamed_on_wording(monkeypatch, harness):
    async def broken(*args, **kwargs):
        return [], {"mode": "unavailable", "reason": "规划服务暂不可用"}

    monkeypatch.setattr(conversation, "plan", broken)
    result = await ask("请看当前物料库存分布")
    assert result["status"] == "unavailable"
    assert "请换一种说法" not in result["answer"]


@pytest.mark.parametrize("source", ["commerce-joint · 订单-发货-当前库存", "wip-ledger · 半成品库存流水"])
def test_joint_and_wip_ledger_charts_count_as_stock_evidence(source):
    assert native_period.has_stock_evidence([{"source": source}], [])
    assert not native_period.has_stock_evidence([{"source": "production · 已完成生产批次"}], [])


MATERIAL_STOCK_ANSWER_ZH = (
    "可用库存数量合计", "17,000kg", "最高为猪肉 9,000kg", "最低为糖 8,000kg",
    "建议：核对批次余额、到期日并安排库存处理",
)


@pytest.mark.parametrize(("locale", "question", "source", "status", "answer"), [
    ("zh-CN", "库存最多的原料是哪个", "inventory", "answered",
     MATERIAL_STOCK_ANSWER_ZH),
    ("zh-CN", "各物料库存排行", "inventory", "answered",
     MATERIAL_STOCK_ANSWER_ZH),
    ("zh-CN", "哪些物料库存不足", "inventory", "answered",
     MATERIAL_STOCK_ANSWER_ZH),
    ("zh-CN", "成品库存按产品蓝莓果酱分布", None, "clarification",
     "问题中的产品不在当前工厂授权数据目录中。请明确一个当前工厂产品，或明确取消。"),
    ("zh-CN", "猪肉还有多少库存", "inventory", "answered",
     MATERIAL_STOCK_ANSWER_ZH),
    ("en-US", "Which materials have the most stock?", "inventory", "answered",
     ("Available inventory quantity", "total: 17,000 kg.")),
    ("zh-CN", "成品库存按产品分布", "finished-goods-inventory", "answered", ("246袋",)),
    ("en-US", "Show inventory by product", "finished-goods-inventory", "answered",
     ("Finished goods inventory quantity", "total: 246 bags.", "See the charts for the limitations of the available data.")),
    ("it-IT", "Quali materiali hanno più giacenza?", "inventory", "answered",
     ("Quantità disponibile a magazzino", "totale: 17.000 kg.")),
    ("it-IT", "Entrate in magazzino oggi", "purchase", "answered",
     "1.000 kg"),
    ("it-IT", "Uscite dal magazzino oggi", "finished-goods-shipment", "answered",
     "2.000 sacchetti"),
    ("it-IT", "Come è organizzato il magazzino?", None, "unavailable",
     "Nessun grafico per la sede del magazzino。"),
])
async def test_stock_chart_selection_preserves_main(locale, question, source, status, answer, monkeypatch):
    original_load = sources.load

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        for dataset in datasets:
            if dataset.source.startswith("inventory ·"):
                dataset.frame.loc[dataset.frame["原料"].eq("盐"), "原料"] = "猪肉"
            if dataset.source.startswith("finished-goods-inventory ·"):
                other = dataset.frame.assign(成品批次ID=lambda frame: frame["成品批次ID"] + "-B",
                                            产品ID="B", 产品="演示产品B")
                other["产品（单位）"] = other["数量单位"].map(lambda unit: f"演示产品B（{unit}）")
                dataset.frame = pd.concat([dataset.frame, other], ignore_index=True)
        datasets.append(Dataset(pd.DataFrame([
            {"日期": day, "原料": "猪肉", "入库数量": quantity, "单位": "kg"} for day, quantity in ROWS
        ]), "purchase · 已确认原料入库"))
        shipments = pd.DataFrame([
            {"日期": day, "发货行ID": f"item-{i}", "发货单ID": f"order-{i}", "成品批次ID": f"batch-{i}",
             "产品ID": product, "发货数量": quantity, "发货单位": "袋", "发货状态": "SHIPPED",
             "批次工厂ID": "F006", "批次产品ID": product, "批次单位": "袋", "数量": quantity, "数量单位": "袋",
             "产品（单位）": f"演示产品{product}（袋）", "关系来源": "DIRECT", "事实限定": "已发货"}
            for i, (day, quantity) in enumerate(ROWS) for product in "AB"
        ])
        datasets.append(Dataset(shipments, "finished-goods-shipment · 已记录成品发货"))
        return datasets, errors, gaps

    calls = []

    async def choose(_question, catalog, *_args, **_kwargs):
        calls.append(_question)
        if source is None:
            return [], {"mode": "unavailable", "reason": "Nessun grafico per la sede del magazzino"}
        candidate = next(item for item in catalog if item["sourceKey"] == source)
        return [candidate["id"]], {"mode": "rule"}

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr(conversation, "plan", choose)
    result = await ask(question, locale=locale)
    inbound_today = question == "Entrate in magazzino oggi"
    assert calls == ([] if status == "clarification" or inbound_today else [question])
    assert result["status"] == status
    chosen = [item["source"].split(" · ", 1)[0] for item in result["recommendations"]]
    if inbound_today:
        assert chosen == []
        chosen = [fact["source"].split(" · ", 1)[0] for fact in result["facts"]]
    assert chosen == ([source] if source else [])
    if question in {"Entrate in magazzino oggi", "Uscite dal magazzino oggi"}:
        assert result["period"]["periodType"] == "month_range"
        assert result["period"]["startDate"] == result["period"]["endDate"] == TODAY.isoformat()
        assert answer in result["answer"]
        assert "1.160" not in result["answer"] and "2.320" not in result["answer"]
    else:
        assert result["period"]["periodType"] == "all"
        if native_period.stock_listing_mode(question) or question == "猪肉还有多少库存":
            lead = result["answer"].splitlines()[0]
            assert [(fact["value"], fact["unit"]) for fact in result["facts"]] == [("17,000", "kg")]
            assert all(line.count("需关注：") <= 1 for line in result["answer"].splitlines())
            assert "成本" not in result["answer"] and "发货" not in result["answer"]
            if native_period.stock_listing_mode(question) == "low":
                assert "没有设置最低库存，无法判断不足" in lead
            elif native_period.stock_listing_mode(question):
                assert "猪肉" in lead and conversation.render_quantity("9,000", "kg", locale) in lead
            else:
                assert "17,000kg" in lead
        elif isinstance(answer, tuple):
            assert all(fragment in result["answer"] for fragment in answer)
            assert "Selected chart" not in result["answer"] and "Grafico selezionato" not in result["answer"]
            if locale == "zh-CN" and source == "inventory":
                lead = result["answer"].splitlines()[0]
                assert "可用库存数量合计" in lead and "17,000kg" in lead
        else:
            assert result["answer"] == answer


@pytest.mark.parametrize("question", ["今天库存", "今天成品库存"])
async def test_unavailable_stock_is_not_cached_and_next_read_recovers(question, harness, monkeypatch, analysis_cache):
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "admin"))
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    original_load = sources.load
    available = False

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        if not available:
            hidden = native_period.stock_sources(question)
            datasets = [dataset for dataset in datasets if dataset.source.split(" · ", 1)[0] not in hidden]
        return datasets, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    failed = await ask(question)
    available = True
    recovered = await ask(question)
    repeated_success = await ask(question)
    available = False
    failed_again = await ask(question)
    assert failed["status"] == failed_again["status"] == "unavailable"
    assert not failed["cacheHit"] and not failed_again["cacheHit"]
    assert recovered["status"] == "answered" and "123袋" in recovered["answer"]
    assert not recovered["cacheHit"] and repeated_success["cacheHit"]
    assert harness["loads"] == 4


@pytest.mark.parametrize("question", [
    "昨天库存多少", "上周库存多少", "本月库存多少", "近7天库存多少", "近1天库存多少",
    "本周库存多少", "今天历史库存多少", "历史库存多少", "去年库存多少",
])
async def test_other_windows_and_historical_stock_explain_the_daily_limit(question):
    data = await ask(question)
    assert data["status"] == "unavailable"
    assert data["facts"] == [] and data["recommendations"] == []
    assert data["followUpQuestions"] == ["现在库存多少"]
    assert "系统没有保存按日库存，只能看当前库存" in data["answer"]
    assert "该期间没有记录" not in data["answer"] and "99,888" not in data["answer"]


@pytest.mark.parametrize(("locale", "question", "past", "heading", "production", "unit", "history_text"), [
    ("zh-CN", "今天产量和库存", "昨天库存多少", "当前库存", "产量: 1,000袋", "456盒", "没有保存按日库存"),
    ("en-US", "Today's production and stock", "Stock in the past 7 days", "Current stock", "Production quantity: 1,000 bags",
     "456 boxes", "does not save daily stock balances"),
    ("it-IT", "Produzione e giacenze di oggi", "Giacenze di ieri", "Giacenza attuale", "Quantità prodotta: 1.000 sacchetti",
     "456 scatole", "non salva le giacenze giornaliere"),
])
async def test_mixed_stock_and_daily_production_are_reported_separately(locale, question, past, heading, production, unit, history_text):
    result = await ask(question, locale=locale, role="viewer")
    answer = result["answer"]
    assert result["status"] == "answered" and answer.startswith(heading)
    if locale == "en-US":
        assert "(read at " in answer.splitlines()[0] and ", Shanghai time)" in answer.splitlines()[0]
    assert unit in answer and production in answer and answer.index(unit) < answer.index("2026-11-23", answer.index(unit))
    assert not any(wrong in answer for wrong in ("inventory", "99,888", "1,160", "1,123", "CNY", "元"))
    assert result["period"]["startDate"] == result["period"]["endDate"] == "2026-11-23"
    assert len(result["facts"]) == 5
    assert result["followUpQuestions"] == []
    old = await ask(past, locale=locale, role="viewer")
    assert old["status"] == "unavailable" and history_text in old["answer"]
    recovered = await ask("现在库存多少", contextId=old["contextId"], role="viewer", periodType="all")
    assert recovered["status"] == "answered" and "123袋" in recovered["answer"]


async def test_recommendation_route_keeps_stock_out_of_window_record_counts(monkeypatch):
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    original_register = detail_store.register_shared
    periods = {}

    async def register(items, datasets, request, owner, can_price):
        for item, snapshot in detail_store._prepared(items, datasets, request, owner):
            if snapshot:
                periods[item["id"]] = snapshot["period"]
        return await original_register(items, datasets, request, owner, can_price)

    monkeypatch.setattr(detail_store, "register_shared", register)
    payload = {"source": "business", "year": 2026, "period_type": "month_range", "start_month": 11, "end_month": 11,
               "start_date": "2026-11-23", "end_date": "2026-11-23", "use_ai": False}
    async with AsyncClient(transport=ASGITransport(app=app_for(role="viewer")), base_url="http://test") as client:
        window = (await client.post("/factory-recommendations", json=payload)).json()["data"]
        mixed_response = await client.post("/factory-recommendations", json={**payload, "include_current_stock": True})
        assert mixed_response.status_code == 200, mixed_response.text
        mixed = mixed_response.json()["data"]
        historical = await client.post("/factory-recommendations", json={**payload, "include_current_stock": True,
                                                                         "start_date": "2026-11-22"})
        finished_chart = next(item for item in mixed["recommendations"]
                              if item["id"].startswith("finished-goods-inventory.") and item["unit"] == "袋")
        details_response = await client.post("/factory-details", json={"context_id": finished_chart["detailContext"]["id"]})
        assert details_response.status_code == 200, details_response.text
        assert details_response.json()["data"]["period"] == "当前库存快照"
        plain = await client.post("/factory-analysis", json={"question": "现在库存多少"})
        plain_card = next(item for item in plain.json()["data"]["recommendations"] if item["id"] == finished_chart["id"])
        plain_detail = await client.post("/factory-details", json={"context_id": plain_card["detailContext"]["id"]})
        assert plain_detail.status_code == 200
        assert plain_detail.json()["data"]["period"] == "当前库存快照"
    assert historical.status_code == 422
    assert window["windowRecords"] == mixed["windowRecords"] == 2
    assert "currentStock" not in window
    assert mixed["currentStock"]["readAt"] == "2026-11-23 17:06"
    assert mixed["currentStock"]["production"] == [{"value": "1,000", "unit": "袋"}]
    assert {row["unit"] for row in mixed["currentStock"]["balances"]} == {"kg", "袋", "盒"}
    assert {chart["unit"] for chart in mixed["recommendations"]
            if chart["id"].startswith("finished-goods-inventory.")} == {"盒", "袋"}
    assert periods[finished_chart["id"]] == "当前库存快照"
    assert any(period == "2026-11-23 至 2026-11-23" for candidate, period in periods.items()
               if candidate.startswith("production."))
    assert all(chart["unit"] != "元" for chart in mixed["recommendations"])


async def test_current_stock_discloses_sources_that_failed_or_could_not_be_verified(monkeypatch):
    underlying_load = sources.load

    async def load(*args, **kwargs):
        data, errors, gaps = await underlying_load(*args, **kwargs)
        for dataset in data:
            if dataset.source.startswith("wip-inventory ·"):
                dataset.frame.loc[dataset.frame["状态"].eq("AVAILABLE"), "可用量"] = None
        return ([dataset for dataset in data if not dataset.source.startswith("inventory ·")],
                [*errors, {"source": "inventory", "message": "fixture failure"}], gaps)

    monkeypatch.setattr(sources, "load", load)
    result = await ask("今天库存多少")
    assert result["status"] == "answered" and "123袋" in result["answer"]
    assert result["limitations"] == ["部分库存数量暂不可用或无法核验：物料库存、半成品库存。"]
    assert result["limitations"][0] in result["answer"]
    assert {fact["label"] for fact in result["facts"]} == {"成品库存"}


async def test_failed_source_read_does_not_turn_today_stock_into_a_historical_question(monkeypatch):
    async def unavailable(*args, **kwargs):
        return [], [{"source": "inventory", "message": "fixture failure"}], []

    monkeypatch.setattr(sources, "load", unavailable)
    result = await ask("今天库存多少")
    assert result["status"] == "unavailable"
    assert result["answer"] == "当前库存暂不可用，来源读取失败，请稍后重试。"
    assert result["sourceErrors"] and not result["facts"]


async def test_recommendation_route_loads_only_current_stock_without_date_sql_arguments(monkeypatch):
    queries = {}
    statements = {sources.INVENTORY_SQL, operational_sources.WIP_INVENTORY_SQL,
                  trusted_business_sources.FINISHED_GOODS_INVENTORY_SQL}

    class Connection:
        @asynccontextmanager
        async def transaction(self):
            self.factory = None
            yield

        async def execute(self, sql, factory):
            assert "set_config" in sql
            self.factory = factory

        async def fetch(self, sql, *params):
            assert params[0] == self.factory == "OTHER"
            queries[sql] = params
            return []

    class Pool:
        @asynccontextmanager
        async def acquire(self):
            yield Connection()

    async def pool():
        return Pool()

    async def empty_external(*args, **kwargs):
        return None, None

    async def empty_settled(*args, **kwargs):
        return [], [], []

    from smartbi.services.factory_charts import blacklake_production, settled_sources

    monkeypatch.setattr(blacklake_production, "load", empty_external)
    monkeypatch.setattr(settled_sources, "load", empty_settled)
    monkeypatch.setattr(config, "get_pg_pool", pool)
    monkeypatch.setattr(config, "get_cretas_pool", pool)
    for module, load in STOCK_LOADERS.items():
        monkeypatch.setattr(module, "load", load)
    payload = {"source": "business", "year": 2026, "period_type": "month_range", "start_month": 11, "end_month": 11,
               "start_date": "2026-11-23", "end_date": "2026-11-23", "use_ai": False}
    async with AsyncClient(transport=ASGITransport(app=app_for(factory="OTHER", role="viewer")), base_url="http://test") as client:
        for include_stock in (False, True):
            queries.clear()
            response = await client.post("/factory-recommendations", json={**payload, "include_current_stock": include_stock})
            assert response.status_code == 200 and response.json()["data"]["sourceErrors"] == []
            assert queries[sources.PRODUCTION_ID_SQL] == ("OTHER", date(2026, 11, 1), date(2026, 11, 30))
            assert statements.intersection(queries) == (statements if include_stock else set())
            if include_stock:
                assert all(queries[sql] == ("OTHER",) for sql in statements)


async def test_cached_legacy_window_plan_is_replaced(harness, monkeypatch, analysis_cache):
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "admin"))
    current_plan = conversation.plan

    async def legacy_plan(*args, data_version, **kwargs):
        data_version = {key: value for key, value in data_version.items() if key != "nativeWindowVersion"}
        return await current_plan(*args, data_version=data_version, **kwargs)

    monkeypatch.setattr(conversation, "plan", legacy_plan)
    legacy = await ask("上周各产品产量多少")
    assert legacy["status"] == "answered" and not legacy["cacheHit"]
    monkeypatch.setattr(conversation, "plan", current_plan)
    fresh = await ask("上周各产品产量多少")
    repeated = await ask("上周各产品产量多少")
    assert fresh["answer"] == repeated["answer"] == legacy["answer"]
    assert not fresh["cacheHit"] and repeated["cacheHit"]
    assert harness["model_calls"] == 2


@pytest.mark.parametrize(("endpoint", "question"), [
    ("factory-analysis", "How much stock is available now?"),
    ("factory-analysis", "How much stock is available today?"),
    ("factory-recommendations", None),
])
async def test_current_stock_cache_uses_stable_content_and_read_minute(endpoint, question, harness, monkeypatch, analysis_cache):
    instant = datetime(2026, 11, 23, 15, 57, tzinfo=timezone.utc)

    class Clock(datetime):
        @classmethod
        def now(cls, tz=None):
            return instant.astimezone(tz)

    monkeypatch.setattr(native_period, "datetime", Clock)
    monkeypatch.setattr(snapshots, "business_today", lambda: instant.astimezone(timezone(timedelta(hours=8))).date())
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "viewer", "en-US"))
    payload = ({"question": question} if question
               else {"source": "business", "include_current_stock": True, "use_ai": True})
    async with AsyncClient(transport=ASGITransport(app=app_for(role="viewer")), base_url="http://test") as client:
        for request_number, minute, quantity, hit, provider_calls, read_at in [
            (1, 57, 52, False, 1, "2026-11-23 23:57"),
            (2, 57, 52, True, 1, "2026-11-23 23:57"),
            (3, 57, 53, False, 2, "2026-11-23 23:57"),
            (4, 59, 53, False, 3, "2026-11-23 23:59"),
            (5, 61, 53, False, 4, "2026-11-24 00:01"),
        ]:
            instant = datetime(2026, 11, 23, 15 + minute // 60, minute % 60, tzinfo=timezone.utc)
            harness["wip_quantity"] = quantity
            harness["reverse_stock"] = request_number == 2
            response = await client.post(f"/{endpoint}", json=payload, headers={"Accept-Language": "en-US"})
            assert response.status_code == 200, response.text
            data = response.json()["data"]
            assert data["cacheHit"] is hit and harness["model_calls"] == provider_calls
            assert harness["loads"] == request_number
            if endpoint == "factory-analysis":
                assert f"read at {read_at}, Shanghai time)" in data["answer"]
                assert f"{quantity} kg" in data["answer"]
            else:
                assert data["currentStock"]["readAt"] == read_at
                assert any(row["value"] == str(quantity) for row in data["currentStock"]["balances"])


async def test_current_stock_cache_isolates_factory_actor_role_and_language(harness, analysis_cache, monkeypatch):
    monkeypatch.setattr(native_period, "read_at", lambda: "2026-11-23 17:06")
    async def recommend(factory="F006", actor=1309, role="viewer", locale="zh-CN"):
        app = app_for(factory=factory, user=actor, role=role)

        @app.middleware("http")
        async def verified_identity(request, call_next):
            request.state.auth_method = "jwt"
            return await call_next(request)

        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            response = await client.post("/factory-recommendations", json={"source": "business", "include_current_stock": True},
                                         headers={"Accept-Language": locale})
        assert response.status_code == 200, response.text
        return response.json()["data"]["cacheHit"]

    assert not await recommend()
    assert await recommend()
    assert not await recommend(factory="OTHER")
    assert not await recommend(actor=1310)
    assert not await recommend(role="factory_super_admin")
    assert not await recommend(locale="it-IT")
    assert harness["model_calls"] == 5


async def test_current_stock_subject_does_not_widen_or_reload(harness):
    stock = await ask("今天演示产品A库存多少")
    assert stock["analysisSubject"] and "17,000kg" not in stock["answer"]
    assert harness["loads"] == 1


async def test_current_stock_followup_after_history_reads_once(harness):
    previous = await ask("昨天库存多少")
    before = harness["loads"]
    follow = await ask("现在库存多少", contextId=previous["contextId"], periodType="all")
    assert follow["status"] == "answered" and "123袋" in follow["answer"]
    assert harness["loads"] == before + 1 and harness["model_calls"] == 1


@pytest.mark.parametrize(("topic", "label"), [("物料", "物料库存"), ("成品", "成品库存"), ("半成品", "半成品库存")])
async def test_current_stock_subtype_routes_to_only_that_balance(topic, label):
    stock = await ask(f"今天{topic}库存多少")
    assert {fact["label"] for fact in stock["facts"]} == {label}
    assert stock["facts"] == (await ask(f"现在{topic}库存多少"))["facts"]
    if topic == "半成品":
        assert all(not fact["candidateId"] for fact in stock["facts"])


async def test_finished_current_stock_word_order_preserves_source_and_context():
    result = await ask("成品当前库存", role="viewer")
    assert result["question"] == "成品当前库存"
    assert {(f["label"], f["value"], f["unit"]) for f in result["facts"]} == {
        ("成品库存", "123", "袋"), ("成品库存", "456", "盒")}
    assert all(f["candidateId"] for f in result["facts"])
    follow = await ask("半成品当前库存？", role="viewer", contextId=result["contextId"])
    assert [(f["label"], f["value"]) for f in follow["facts"]] == [("半成品库存", "52")]
    history = await ask("上周成品当前库存")
    assert not history["facts"]
    change = await ask("成品当前库存变化")
    assert not change["facts"] and "系统没有保存按日库存" in change["answer"]


async def test_current_material_balances_keep_negative_and_zero_units(monkeypatch):
    original = sources.load

    async def load(*args, **kwargs):
        data, errors, gaps = await original(*args, **kwargs)
        for dataset in data:
            if dataset.source.startswith("inventory ·"):
                dataset.frame["单位"] = ["kg", "袋"]
                dataset.frame["库存数量"] = [-4, 0]
        return data, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    today = await ask("今天物料库存多少")
    current = await ask("现在物料库存多少")
    assert today["facts"] == current["facts"]
    assert {(item["value"], item["unit"]) for item in today["facts"]} == {("-4", "kg"), ("0", "袋")}


async def test_current_finished_goods_reports_signed_balances_and_missing_quantities(monkeypatch):
    from .test_trusted_business_sources import FakePool

    rows = []
    for unit, shipped, available in [("袋", 14, -4), ("盒", 10, 0), ("kg", None, None), ("箱", 0, 10)]:
        rows.append({"日期": TODAY, "成品批次ID": f"QA-{unit}", "产品ID": "A", "工厂ID": "F006",
                     "产品": "演示产品A", "单位": unit, "状态": "AVAILABLE", "已生产数量": 10,
                     "已发货数量": shipped, "已预留数量": 0, "抽样消耗数量": 0, "可用数量": available})
    rows[1].update(已生产数量=Decimal("0.3"), 已发货数量=Decimal("0.2"), 抽样消耗数量=Decimal("0.1"))
    rows[3].update(产品ID="B", 产品="演示产品B")
    rows.append({**rows[0], "成品批次ID": "QA-small", "单位": "g", "已发货数量": Decimal("10.0001"),
                 "可用数量": Decimal("-0.0001")})
    for product, balance in [("C", "-0.1"), ("D", "-0.2"), ("E", "0.3")]:
        amount = Decimal(balance)
        rows.append({**rows[1], "成品批次ID": f"QA-{product}", "产品ID": product, "产品": f"演示产品{product}",
                     "已生产数量": Decimal("1"), "抽样消耗数量": 0,
                     "已发货数量": Decimal("1") - amount, "可用数量": amount})

    async def get_pool():
        return FakePool({"sales": [], "purchase": [], "shipment": [], "inventory": rows}, [])

    async def stock_only(*args, **kwargs):
        datasets, errors, gaps = await STOCK_LOADERS[trusted_business_sources](*args, **kwargs)
        return [dataset for dataset in datasets if dataset.source.startswith("finished-goods-inventory")], errors, gaps

    async def no_other_sources(*args, **kwargs):
        return [], [], []

    monkeypatch.setattr(config, "get_cretas_pool", get_pool)
    monkeypatch.setattr(trusted_business_sources, "load", stock_only)
    monkeypatch.setattr(sources, "load", no_other_sources)

    result = await ask("现在成品库存多少")
    facts = {(fact["unit"], fact["value"]): fact for fact in result["facts"]}
    assert set(facts) == {("袋", "-4"), ("盒", "0"), ("箱", "10"), ("g", "-0.0001")}
    assert all(fact["candidateId"] for fact in facts.values())
    charts = {chart["id"]: chart for chart in result["recommendations"]}
    assert charts[facts[("g", "-0.0001")]["candidateId"]]["kpis"][0]["value"] == "-0.0001"
    assert charts[facts[("盒", "0")]["candidateId"]]["kpis"][0]["value"] == "0"
    assert "-4袋" in result["answer"] and "0盒" in result["answer"]
    assert "4 个成品批次可用量为负" in result["answer"]
    assert "1 个成品批次数量缺失" in result["answer"]
    assert "合计仅含可核验批次" in result["answer"]
    subject_a = next(item["id"] for item in result["subjects"] if item["label"].startswith("演示产品A"))
    subject_b = next(item["id"] for item in result["subjects"] if item["label"].startswith("演示产品B"))
    scoped_a = await ask("现在成品库存多少", analysisSubject=subject_a)
    assert scoped_a["analysisSubject"] and "1 个成品批次数量缺失" in scoped_a["answer"]
    assert {fact["unit"] for fact in scoped_a["facts"]} == {"袋", "盒", "g"}
    scoped_b = await ask("现在成品库存多少", analysisSubject=subject_b)
    assert scoped_b["analysisSubject"] and scoped_b["limitations"] == []
    assert {fact["unit"] for fact in scoped_b["facts"]} == {"箱"}

    rows[:] = [rows[2]]
    missing = await ask("成品当前库存")
    assert "1 个成品批次数量缺失" in missing["answer"]
    assert missing["status"] == "unavailable" and not missing["facts"]


async def test_wip_followup_drills_from_balance_to_available_batches(monkeypatch):
    from .test_operational_sources import FakePool

    async def get_pool():
        return FakePool({
            "sales_order_items i": [], "smart_bi_department_data": [],
            "production_reports pr": [], "semi_finished_inventory_transactions tx": [],
            "semi_finished_inventory sfi": [
                {"工序批次号": "WIP-A", "可用量": 17, "单位": "kg", "状态": "AVAILABLE"},
                {"工序批次号": "WIP-B", "可用量": 35, "单位": "kg", "状态": "AVAILABLE"},
                {"工序批次号": "WIP-C", "可用量": 0, "单位": "kg", "状态": "AVAILABLE"},
                {"工序批次号": "WIP-D", "可用量": 321, "单位": "kg", "状态": "RETURNED"},
            ],
        }, [])

    original_load = sources.load

    async def without_placeholder_wip(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        return [ds for ds in datasets if not ds.source.startswith("wip-inventory ·")], errors, gaps

    monkeypatch.setattr(sources, "load", without_placeholder_wip)
    monkeypatch.setattr(operational_sources.config, "get_cretas_pool", get_pool)
    monkeypatch.setattr(operational_sources, "load", STOCK_LOADERS[operational_sources])
    first = await ask("成品当前库存", role="viewer")
    assert {fact["label"] for fact in first["facts"]} == {"成品库存"}
    follow = await ask("半成品当前库存？", role="viewer", contextId=first["contextId"])
    fact, = follow["facts"]
    assert (fact["label"], fact["value"], fact["unit"]) == ("半成品库存", "52", "kg")
    assert fact["candidateId"]
    charts = {chart["id"]: chart for chart in follow["recommendations"]}
    chart = charts[fact["candidateId"]]
    assert chart["id"].startswith(native_period.QUANTITY_CHART_PREFIXES["wip-inventory"])
    assert chart["unit"] == fact["unit"]
    assert chart["detailContext"]["drilldown"] is True
    async with AsyncClient(transport=ASGITransport(app=app_for(role="viewer")), base_url="http://test") as client:
        detail = await client.post("/factory-details", json={"context_id": chart["detailContext"]["id"]})
    assert detail.status_code == 200, detail.text
    rows = detail.json()["data"]["rows"]
    assert sorted((row["工序批次号"], row["可用量"], row["单位"], row["状态"]) for row in rows) == [
        ("WIP-A", 17, "kg", "AVAILABLE"),
        ("WIP-B", 35, "kg", "AVAILABLE"),
        ("WIP-C", 0, "kg", "AVAILABLE"),
    ]
    assert sum(row["可用量"] for row in rows) == int(fact["value"])


async def test_mixed_stock_facts_link_only_to_same_unit_details():
    async with AsyncClient(transport=ASGITransport(app=app_for(role="viewer")), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": "今天产量和库存"})
        assert response.status_code == 200
        data = response.json()["data"]
        charts = {chart["id"]: chart for chart in data["recommendations"]}
        finished = [fact for fact in data["facts"] if fact["label"] == "成品库存"]
        assert {fact["unit"] for fact in finished} == {"袋", "盒"}
        for fact in finished:
            chart = charts[fact["candidateId"]]
            assert chart["unit"] == fact["unit"]
            detail = await client.post("/factory-details", json={"context_id": chart["detailContext"]["id"]})
            assert detail.status_code == 200, detail.text
            rows = detail.json()["data"]["rows"]
            assert {row["单位"] for row in rows} == {fact["unit"]}
            assert sum(float(row["可用数量"]) for row in rows) == float(fact["value"])


@pytest.mark.parametrize(("locale", "question"), [
    ("zh-CN", "今天入库多少库存"), ("zh-CN", "今天出库库存"), ("zh-CN", "今天库存盘点"),
    ("en-US", "Today's inbound stock receipts"), ("it-IT", "Uscite di giacenze di oggi"),
    ("en-US", "How much inventory was received today?"),
    ("en-US", "How much stock was dispatched today?"),
    ("it-IT", "Quante giacenze sono state spedite oggi?"),
    ("it-IT", "Quanto inventario è stato scaricato oggi?"),
])
async def test_stock_flow_questions_keep_the_daily_path(locale, question):
    data = await ask(question, locale=locale)
    assert data["period"]["startDate"] == "2026-11-23"
    assert "123袋" not in data["answer"] and "456盒" not in data["answer"]
    assert all(item["sourceKey"] not in native_period.CURRENT_STOCK_SOURCES for item in data["catalog"])


@pytest.mark.parametrize(("locale", "question", "history"), [
    ("zh-CN", "今天库存变化", "系统没有保存按日库存"),
    ("zh-CN", "今天成品库存比昨天", "系统没有保存按日库存"),
    ("en-US", "Compare today's stock vs yesterday", "does not save daily stock balances"),
    ("it-IT", "Giacenze di oggi rispetto a ieri", "non salva le giacenze giornaliere"),
    ("en-US", "Stock balance today against yesterday", "does not save daily stock balances"),
    ("it-IT", "Differenza tra giacenze di oggi e ieri", "non salva le giacenze giornaliere"),
    ("it-IT", "Variazione del magazzino rispetto a ieri", "non salva le giacenze giornaliere"),
])
async def test_stock_change_questions_return_history_guidance(locale, question, history):
    data = await ask(question, locale=locale)
    assert data["status"] == "unavailable" and history in data["answer"]
    assert data["followUpQuestions"] and not data["facts"] and not data["recommendations"]
    assert "请明确年份或月份区间" not in data["answer"]


@pytest.mark.parametrize(("locale", "today", "now", "notice"), [
    ("zh-CN", "今天在途库存多少", "现在在途库存多少", "当前没有可用的在途库存数据来源"),
    ("en-US", "Today's in-transit stock", "Current in-transit stock", "No source is available"),
    ("it-IT", "Giacenze in transito di oggi", "Giacenze attuali in transito", "Non è disponibile una fonte"),
    ("en-US", "How much stock is on the way today?", "How much stock is on the way now?", "No source is available"),
    ("it-IT", "Quante giacenze sono in viaggio oggi?", "Quante giacenze sono in viaggio ora?", "Non è disponibile una fonte"),
    ("it-IT", "Magazzino in transito oggi", "Magazzino in transito adesso", "Non è disponibile una fonte"),
])
async def test_in_transit_requests_never_substitute_other_stock(locale, today, now, notice):
    today_result = await ask(today, locale=locale)
    current_result = await ask(now, locale=locale)
    assert today_result["status"] == current_result["status"] == "unavailable"
    assert today_result["answer"] == current_result["answer"] and notice in today_result["answer"]
    assert not today_result["facts"] and not current_result["facts"]


@pytest.mark.parametrize(("locale", "balance", "followup"), [
    ("en-US", "How much inventory is available today?", "What were today's outbound stock shipments?"),
    ("it-IT", "Quante giacenze ci sono oggi?", "Uscite di giacenze di oggi"),
    ("en-US", "How much inventory is available today?", "Stock balance today against yesterday"),
    ("it-IT", "Quante giacenze ci sono oggi?", "Quante giacenze sono in viaggio oggi?"),
])
async def test_stock_followup_clears_inherited_snapshot_before_loading(locale, balance, followup, monkeypatch):
    load = sources.load
    flags = []

    async def read(factory, request, can_price, **kwargs):
        flags.append(request.include_current_stock)
        return await load(factory, request, can_price, **kwargs)

    monkeypatch.setattr(sources, "load", read)
    first = await ask(balance, locale=locale)
    assert first["status"] == "answered" and flags == [True]
    second = await ask(followup, locale=locale, contextId=first["contextId"], periodType="all")
    assert flags == [True, False]
    assert "请明确年份或月份区间" not in second["answer"]


@pytest.mark.parametrize(("locale", "question"), [
    ("en-US", "How much stock is available to palletize today?"),
    ("it-IT", "Quante giacenze disponibili da pallettizzare oggi?"),
    ("zh-CN", "今天搬运了多少库存"),
])
async def test_unlisted_verbs_cannot_turn_a_balance_phrase_into_a_snapshot(locale, question, harness):
    harness["rows"] = [("2026-11-22", 30)]
    result = await ask(question, locale=locale)
    notice, prompt = native_period.history_notice(locale)
    assert result["status"] == "unavailable" and result["answer"] == notice
    assert result["followUpQuestions"] == [prompt]
    assert result["period"]["startDate"] == "2026-11-23" and not result["facts"]


@pytest.mark.parametrize("endpoint", ["factory-recommendations", "factory-analysis"])
async def test_current_stock_updates_read_time_across_utc_day_rollover(endpoint, harness, monkeypatch, analysis_cache):
    instant = datetime(2026, 11, 23, 23, 59, tzinfo=timezone.utc)

    class Clock(datetime):
        @classmethod
        def now(cls, tz=None):
            return instant.astimezone(tz)

    monkeypatch.setattr(native_period, "datetime", Clock)
    monkeypatch.setattr(snapshots, "business_today", lambda: Clock.now(snapshots._CHINA_TZ).date())
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "viewer", "en-US"))
    original_load = sources.load
    observed = []

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        row = next(dataset for dataset in datasets if dataset.source.startswith("inventory ·")).frame
        offset = int(instant.hour == 0)
        row["日期"] = instant.date()
        row["库龄天数"] = [8 + offset, 12 + offset]
        row["距到期天数"] = [20 - offset, 30 - offset]
        row["库存金额"] = 739101 + offset
        observed.append(tuple(row.iloc[0][["日期", "库龄天数", "距到期天数", "库存金额"]]))
        return datasets, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    payload = ({"question": "How much inventory is available today?"} if endpoint == "factory-analysis"
               else {"source": "business", "include_current_stock": True})
    async with AsyncClient(transport=ASGITransport(app=app_for(role="viewer")), base_url="http://test") as client:
        async def query():
            response = await client.post(f"/{endpoint}", json=payload, headers={"Accept-Language": "en-US"})
            assert response.status_code == 200, response.text
            return response.json()["data"]

        first = await query()
        instant = datetime(2026, 11, 24, 0, 1, tzinfo=timezone.utc)
        second = await query()
    assert observed == [(date(2026, 11, 23), 8, 20, 739101), (date(2026, 11, 24), 9, 19, 739102)]
    assert not first["cacheHit"] and not second["cacheHit"] and harness["model_calls"] == 2
    if endpoint == "factory-analysis":
        assert first["facts"] == second["facts"]
        assert "read at 2026-11-24 08:01, Shanghai time)" in second["answer"]
    else:
        assert first["currentStock"]["balances"] == second["currentStock"]["balances"]
        assert second["currentStock"]["readAt"] == "2026-11-24 08:01"


def test_stock_fingerprint_keeps_balance_identity_dimensions():
    source = "inventory · 物料批次"
    row = {"原料": "盐", "单位": "kg", "库存数量": 3, "仓库": "A", "批次": "B", "状态": "AVAILABLE"}
    baseline = native_period.stock_fingerprint([Dataset(pd.DataFrame([row]), source)])
    for column, value in {"原料": "糖", "单位": "袋", "库存数量": 4,
                          "仓库": "C", "批次": "D", "状态": "DEPLETED"}.items():
        changed = native_period.stock_fingerprint([Dataset(pd.DataFrame([{**row, column: value}]), source)])
        assert changed != baseline, column
    assert native_period.stock_fingerprint([Dataset(pd.DataFrame([row]), "wip-inventory · 半成品")]) != baseline


async def test_daily_planner_cannot_select_current_stock_for_another_topic(monkeypatch):
    calls = []
    original_plan = conversation.plan

    async def plan(question, catalog, *args, **kwargs):
        calls.extend(item["sourceKey"] for item in catalog)
        return await original_plan(question, catalog, *args, **kwargs)

    monkeypatch.setattr(conversation, "plan", plan)
    data = await ask("今天产量、质量和库存")
    assert data["status"] == "answered" and calls
    assert not {"inventory", "finished-goods-inventory", "wip-inventory"}.intersection(calls)
    assert "123袋" not in data["answer"] and "456盒" not in data["answer"]


@pytest.mark.asyncio
async def test_exclusion_notice_appears_for_stock_questions_in_business_language(harness):
    data = await ask("上周半成品库存和产量情况")
    assert data["status"] == "answered", data
    assert "未计入" in data["answer"]
    assert "系统没有保存按日库存，只能看当前库存" in data["answer"] and "在制品流转" in data["answer"]
    assert data["followUpQuestions"] == ["现在库存多少"]
    for code in ("inventory", "wip-flow", "finished-goods"):
        assert code not in data["answer"], data["answer"]
    assert "777" not in data["answer"] and "9,000" not in data["answer"]


@pytest.mark.asyncio
async def test_exclusion_notice_uses_the_callers_language(harness):
    async with AsyncClient(transport=ASGITransport(app=app_for()), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": "上周半成品库存和产量情况"},
                                     headers={"Accept-Language": "en-US"})
    answer = response.json()["data"]["answer"]
    assert "does not save daily stock balances" in answer and "work-in-progress flow" in answer, answer
    assert "物料库存" not in answer and "inventory ·" not in answer


@pytest.mark.asyncio
async def test_no_time_word_request_has_no_window_in_planner_scope_or_period(harness):
    await ask("各产品产量多少")
    for version in harness["plan_versions"]:
        assert "dayWindow" not in version["scope"], version
        assert not {"startDate", "endDate"} & set(version["period"]), version


def _two_products(monkeypatch, tengjiao_days, other_days):
    """藤椒 rows on ``tengjiao_days``; 香辣鸡丁 rows on ``other_days`` (two rows a day, 50 each)."""
    async def load(_factory, request, _can_price, auth_request=None):
        rows = [{"日期": day, "来源主键": f"{name}-{day}-{n}", "批次": f"B-{name}-{day}-{n}", "产品ID": pid,
                 "产品": name, "单位": "袋", "产量": 50}
                for name, pid, days in (("演示·藤椒掌中宝200g", "tj", tengjiao_days), ("演示·香辣鸡丁300g", "xl", other_days))
                for day in days for n in (1, 2)]
        return [Dataset(pd.DataFrame(rows), "production · 已完成生产批次")], [], []
    monkeypatch.setattr(sources, "load", load)


@pytest.mark.asyncio
async def test_product_with_records_only_outside_the_window_gets_no_records_not_unknown_product(harness, monkeypatch):
    _two_products(monkeypatch, ["2026-11-03", "2026-11-05"], [])
    data = await ask("上周演示·藤椒掌中宝200g产量")
    assert data["status"] == "unavailable", data
    assert "2026-11-16 至 2026-11-22" in data["answer"] and "该期间没有记录" in data["answer"], data["answer"]
    for wrong in ("不在当前", "不存在", "请指定", "香辣鸡丁", "袋"):
        assert wrong not in data["answer"], data["answer"]
    assert data["subjects"] == [] or all("香辣" not in str(s) for s in data["subjects"])


@pytest.mark.asyncio
async def test_other_products_records_in_the_window_are_not_credited_to_the_asked_product(harness, monkeypatch):
    _two_products(monkeypatch, ["2026-11-05"], ["2026-11-17", "2026-11-18"])
    data = await ask("上周演示·藤椒掌中宝200g产量")
    assert "2026-11-16 至 2026-11-22" in data["answer"], data
    assert "该期间没有记录" in data["answer"], data["answer"]
    for wrong in ("不在当前", "不存在", "请指定", "香辣鸡丁", "200袋", "100袋"):
        assert wrong not in data["answer"], data["answer"]


@pytest.mark.asyncio
async def test_asked_product_with_records_in_the_window_is_still_answered(harness, monkeypatch):
    _two_products(monkeypatch, ["2026-11-05", "2026-11-17", "2026-11-18"], ["2026-11-17"])
    data = await ask("上周演示·藤椒掌中宝200g产量")
    assert data["status"] == "answered", data
    assert data["answer"].startswith("统计期间：2026-11-16 至 2026-11-22") and "200袋" in data["answer"], data["answer"]
    assert "香辣鸡丁" not in data["answer"]


@pytest.mark.asyncio
async def test_relative_window_does_not_refetch_the_catalogue(harness, monkeypatch):
    calls = []
    real = api.factory_recommendations

    async def counting(req, http_request):
        calls.append(req)
        return await real(req, http_request)

    monkeypatch.setattr(api, "factory_recommendations", counting)
    await ask("各产品产量多少")
    plain = len(calls)
    calls.clear()
    await ask("上周各产品产量多少")
    assert len(calls) == plain, [(c.start_date, c.end_date) for c in calls]
    assert all((c.start_date, c.end_date) == (date(2026, 11, 16), date(2026, 11, 22)) for c in calls)


@pytest.mark.asyncio
async def test_question_without_time_word_keeps_the_pre_change_cache_key(harness):
    await ask("各产品产量多少")
    keys = harness["rank_versions"]
    assert keys and all("start_date" not in v and "end_date" not in v for v in keys), keys
    assert all(fingerprint(v) == fingerprint(NO_WINDOW_CACHE_KEY) for v in keys), keys[0]


@pytest.mark.asyncio
@pytest.mark.parametrize("question", ["上上周产量多少", "上上个月产量多少", "上周一产量多少", "上周五产量多少",
                                       "下周产量多少", "本周日产量", "周五产量多少"])
async def test_misleading_or_unsupported_phrases_ask_for_another_wording(harness, question):
    data = await ask(question)
    assert data["status"] == "clarification", data
    assert "暂不支持" in data["answer"] and "统计期间" not in data["answer"]
    assert "袋" not in data["answer"]


@pytest.mark.asyncio
@pytest.mark.parametrize(("question", "window"), [
    ("今天产量多少", "2026-11-23 至 2026-11-23"),
    ("前天产量多少", "2026-11-21 至 2026-11-21"),
    ("最近一周产量多少", "2026-11-17 至 2026-11-23"),
    ("近两周产量多少", "2026-11-10 至 2026-11-23"),
])
async def test_today_and_recent_weeks_are_windows_not_all_history(harness, question, window):
    harness["rows"] = [*ROWS, ("2026-11-21", 40), ("2026-10-01", 600)]
    data = await ask(question)
    assert data["status"] == "answered", data
    assert data["answer"].startswith(f"统计期间：{window}"), data["answer"]
    assert "1,800" not in data["answer"]  # whole history would be 1,800


@pytest.mark.asyncio
async def test_recent_months_stay_on_the_month_resolver_not_all_history(harness):
    # ASK-PY-INTEG-1300-FIX-1201: the harness pins today (2026-11-23) for the month resolver as well; before,
    # this asked date.today() and broke when the run date moved into December.
    data = await ask("近三个月产量多少")
    assert data["period"]["periodType"] == "month_range"
    assert data["period"]["year"] == 2026
    assert (data["period"]["startMonth"], data["period"]["endMonth"]) == (9, 11)
    assert "统计期间" not in data["answer"]


@pytest.mark.asyncio
async def test_recent_months_crossing_the_year_fail_closed_instead_of_a_wrong_period(harness, monkeypatch):
    # Today 2027-01-15: 近三个月 is 2026-11 .. 2027-01. The period payload is one year plus startMonth/endMonth,
    # which cannot hold a range across a year, so the resolver asks for an explicit period instead of
    # answering 2027-01 alone or months 11..1 of one year. Pinned so a future change is a visible decision.
    pin_today(monkeypatch, date(2027, 1, 15))
    harness["rows"] = [("2026-11-10", 7), ("2026-12-10", 11), ("2027-01-05", 13)]
    data = await ask("近三个月产量多少")
    assert data["status"] == "clarification", data
    assert "跨年度" in data["answer"], data["answer"]
    assert data["period"]["periodType"] != "month_range"
    for amount in ("31", "24", "13袋", "11袋"):
        assert amount not in data["answer"], data["answer"]
    # The same question one month earlier stays inside 2026 and resolves to 10..12.
    pin_today(monkeypatch, date(2026, 12, 15))
    december = await ask("近三个月产量多少")
    assert december["period"]["periodType"] == "month_range"
    assert (december["period"]["year"], december["period"]["startMonth"], december["period"]["endMonth"]) == (2026, 10, 12)


@pytest.mark.asyncio
async def test_uploaded_report_never_claims_a_day_window(harness, monkeypatch):
    async def load(*_a, **_k):
        return pd.DataFrame([{"日期": "2026-11-18", "产品": "甲", "产量": 20, "单位": "袋"},
                             {"日期": "2026-11-19", "产品": "乙", "产量": 30, "单位": "袋"}])
    monkeypatch.setattr(api, "_load_data", load)
    data = await ask("上周产量多少", source="upload", uploadId=1)
    assert data["status"] == "clarification", data
    assert "上传报表" in data["answer"] and "统计期间" not in data["answer"]
    async with AsyncClient(transport=ASGITransport(app=app_for()), base_url="http://test") as client:
        direct = await client.post("/factory-recommendations", json={
            "source": "upload", "upload_id": 1, "start_date": "2026-11-16", "end_date": "2026-11-22"})
    assert direct.status_code == 422


def test_native_week_uses_the_shared_week_boundary_function(monkeypatch):
    from smartbi.services.factory_charts import configured_blacklake_ask, relative_period
    assert configured_blacklake_ask._LAST_WEEK is relative_period.LAST_WEEK
    assert relative_period.week_bounds("上周", TODAY) == (date(2026, 11, 16), date(2026, 11, 22))
    assert relative_period.week_bounds("本周", TODAY) == (date(2026, 11, 23), date(2026, 11, 23))
    monkeypatch.setattr(native_period, "week_bounds", lambda token, today: (date(2000, 1, 3), date(2000, 1, 9)))
    scope, _ = native_period.resolve("上周", {}, today=TODAY)
    assert scope["dayWindow"] == ["2000-01-03", "2000-01-09"]
