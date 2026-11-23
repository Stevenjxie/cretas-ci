"""Native (non-Blacklake) question path: relative periods use Shanghai calendar windows.

Real FastAPI route + real recommendation/engine/planner-rule code.  Only the
data source (``sources.load`` rows) and the LLM chain are replaced.
"""
import json
from datetime import date

import pandas as pd
import pytest
from httpx import ASGITransport, AsyncClient

from common.smartbi_analysis_cache import fingerprint
from smartbi.api import financial_dashboard as api
from smartbi.services import external_production as snapshots
from smartbi.services.factory_charts import conversation, conversation_store, native_period, ranking, sources
from smartbi.services.factory_charts import finance_sources, operational_sources, captured_sources, trusted_business_sources
from smartbi.services.factory_charts.engine import Dataset
from .test_detail_api import app_for, clean_details  # noqa: F401  (autouse deterministic detail store)

TODAY = date(2026, 11, 23)  # Monday; last week = 2026-11-16 .. 2026-11-22
ROWS = [  # (day, quantity): before / inside last week / this week
    ("2026-11-10", 100), ("2026-11-16", 10), ("2026-11-18", 20), ("2026-11-22", 30), ("2026-11-23", 1000),
]


@pytest.fixture(autouse=True)
def harness(monkeypatch):
    async def native_factory(_factory_id):
        return False

    monkeypatch.setattr("smartbi.services.external_production.has_configured_blacklake", native_factory)
    monkeypatch.setattr(snapshots, "business_today", lambda: TODAY)
    old = conversation_store.set_store_for_tests(conversation_store.MemoryConversationStore())
    state = {"rows": list(ROWS), "plan_versions": [], "rank_versions": [], "model_calls": 0}

    async def load(_factory, request, _can_price, auth_request=None):
        frame = pd.DataFrame([{"日期": d, "来源主键": f"b{i}-{p}", "批次": f"B{i}-{p}", "产品ID": p, "产品": f"演示产品{p}",
                               "单位": "袋", "产量": q // 2} for i, (d, q) in enumerate(state["rows"]) for p in "AB"])
        datasets = [Dataset(frame, "production · 已完成生产批次")]
        # No 日期 column (wip-flow shape) and a current snapshot dated today: neither is a daily record.
        datasets.append(Dataset(pd.DataFrame([{"产品": "演示产品A", "产量": 777, "单位": "袋"},
                                              {"产品": "演示产品B", "产量": 555, "单位": "袋"}]), "wip-flow · 已记录守恒流转"))
        datasets.append(Dataset(pd.DataFrame([{"日期": "2026-11-23", "原料": "盐", "库存": 9000, "单位": "kg"},
                                              {"日期": "2026-11-23", "原料": "糖", "库存": 8000, "单位": "kg"}]),
                                "inventory · 物料批次可用库存快照"))
        return datasets, [], []

    async def empty(*_a, **_k):
        return [], [], []

    async def allowed(*_a):
        return True

    monkeypatch.setattr(sources, "load", load)
    for adapter in (finance_sources, operational_sources, captured_sources, trusted_business_sources):
        monkeypatch.setattr(adapter, "load", empty)
    monkeypatch.setattr("smartbi.services.factory_charts.finance_auth.full_factory_finance_access", allowed)

    async def provider(_slot, payload, **kwargs):
        state["model_calls"] += 1
        body = json.loads(payload["messages"][1]["content"])
        content = json.dumps({"selected_ids": [body["catalog"][0]["id"]]})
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


async def ask(question, **extra):
    async with AsyncClient(transport=ASGITransport(app=app_for()), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": question, **extra})
    assert response.status_code == 200, response.text
    return response.json()["data"]


@pytest.mark.asyncio
async def test_last_week_counts_only_rows_inside_the_shanghai_week(harness):
    data = await ask("上周各产品产量多少")
    assert data["status"] == "answered", data
    assert data["answer"].startswith("统计期间：2026-11-16 至 2026-11-22")
    assert "60袋" in data["answer"], data["answer"]
    assert "1,160" not in data["answer"] and "1160" not in data["answer"]
    assert data["period"]["startDate"] == "2026-11-16" and data["period"]["endDate"] == "2026-11-22"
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


@pytest.mark.asyncio
async def test_last_and_this_month_use_the_calendar_month(harness):
    harness["rows"] = [("2026-10-31", 4), ("2026-11-01", 6), ("2026-11-23", 10), ("2026-12-01", 98)]
    this_month = await ask("本月产量多少")
    assert this_month["answer"].startswith("统计期间：2026-11-01 至 2026-11-23")
    assert "16袋" in this_month["answer"], this_month["answer"]
    last_month = await ask("上个月产量多少")
    assert last_month["answer"].startswith("统计期间：2026-10-01 至 2026-10-31")
    assert "4袋" in last_month["answer"], last_month["answer"]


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
    stock = await ask("今天库存多少")
    assert stock["status"] == "unavailable" and "该期间没有记录" in stock["answer"], stock
    assert "未计入：物料库存" in stock["answer"] and "inventory" not in stock["answer"]


@pytest.mark.asyncio
async def test_exclusion_notice_appears_for_stock_questions_in_business_language(harness):
    data = await ask("上周半成品库存和产量情况")
    assert data["status"] == "answered", data
    assert "未计入" in data["answer"]
    assert "物料库存" in data["answer"] and "在制品流转" in data["answer"]
    for code in ("inventory", "wip-flow", "finished-goods"):
        assert code not in data["answer"], data["answer"]
    assert "777" not in data["answer"] and "9,000" not in data["answer"]


@pytest.mark.asyncio
async def test_exclusion_notice_uses_the_callers_language(harness):
    async with AsyncClient(transport=ASGITransport(app=app_for()), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": "上周半成品库存和产量情况"},
                                     headers={"Accept-Language": "en-US"})
    answer = response.json()["data"]["answer"]
    assert "material stock" in answer and "work-in-progress flow" in answer, answer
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
    data = await ask("近三个月产量多少")
    assert data["period"]["periodType"] == "month_range"
    assert (data["period"]["startMonth"], data["period"]["endMonth"]) == (9, 11)
    assert "统计期间" not in data["answer"]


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
