"""B064: income year-on-year through the real factory-analysis route.

Before 2026-12-11 the native catalogue had no income metric (the sales chart's planner
metric was only its id) and no path could compute year-on-year, so 「营业收入同比」 was
answered with whatever trend charts the keyword fallback picked.  Now the native sales
chart carries a fixed server-owned income description, the planner envelope may say
``"comparison": "year_over_year"`` (the model decides; no sentence rule), and the route
re-reads the same span one year earlier for the caller's own factory and computes it.

Real route + real recommendation/engine/planner validation; only ``sources.load`` rows
and the LLM chain are replaced (harness from ``test_native_relative_period``).
"""
import json

import pandas as pd
import pytest
from httpx import ASGITransport, AsyncClient

from smartbi.services.factory_charts import conversation, native_period, sources
from smartbi.services.factory_charts.engine import Dataset
from .test_detail_api import app_for, clean_details  # noqa: F401  (autouse deterministic detail store)
from .test_native_relative_period import harness  # noqa: F401  (autouse: native factory, pinned 2026-11-23)

QUESTION = "本月营业收入同比怎么样"
# This month so far is 2026-11-01..2026-11-23; same span last year 2025-11-01..2025-11-23.
SALES = {
    "F006": [("2026-11-05", 1000), ("2026-11-20", 500), ("2025-11-03", 800), ("2025-11-10", 400),
             ("2025-11-28", 9999)],  # after the 23rd: outside the comparable span
    "F007": [("2026-11-06", 7311), ("2026-11-21", 7322), ("2025-11-04", 6311), ("2025-11-11", 6322)],
}


@pytest.fixture
def world(monkeypatch):
    state = {"loads": [], "catalogs": [], "comparison": "year_over_year"}

    async def load(factory, request, _can_price, auth_request=None):
        state["loads"].append((factory, request.start_date, request.end_date))
        sales = pd.DataFrame([{"日期": d, "客户ID": "C1", "客户": "客户甲", "销售金额": amount}
                              for d, amount in SALES.get(factory, [])])
        production = pd.DataFrame([{"日期": "2026-11-05", "来源主键": "p1", "批次": "B1", "产品ID": "A",
                                    "产品": "演示产品A", "单位": "袋", "产量": 10},
                                   {"日期": "2026-11-06", "来源主键": "p2", "批次": "B2", "产品ID": "A",
                                    "产品": "演示产品A", "单位": "袋", "产量": 12}])
        # Amounts are returned regardless of permission on purpose: the engine's own
        # price gate (no '元' chart without permission) is what the no-price test checks.
        return [Dataset(production, "production · 已完成生产批次"),
                Dataset(sales, "sales · 订单已保存总额", currency="CNY")], [], []

    async def provider(_slot, payload, **kwargs):
        body = json.loads(payload["messages"][1]["content"])
        if isinstance(body, list):  # ranking call
            content = json.dumps({"rankings": [{"id": item["id"], "reason_code": item["allowed_reason_codes"][0]}
                                              for item in body]})
            return {"choices": [{"message": {"content": content}}]}
        state["catalogs"].append(body["catalog"])
        # Stub decision model: picks the catalogue entry whose metric names 营业收入.
        income = [item for item in body["catalog"] if "营业收入" in item["metric"]]
        if not income:
            content = {"selected_ids": [], "unsupported": "metric"}
        else:
            content = {"selected_ids": [income[0]["id"]]}
            if state["comparison"]:
                content["comparison"] = state["comparison"]
        return {"choices": [{"message": {"content": json.dumps(content)}}]}

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr("common.llm_router.call_chain", provider)
    return state


async def ask(question, *, factory="F006", role="factory_super_admin", locale="zh-CN"):
    app = app_for(factory=factory, role=role)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post("/factory-analysis", json={"question": question},
                                     headers={"Accept-Language": locale})
    assert response.status_code == 200, response.text
    return response.json()["data"], response.text


async def test_income_year_over_year_picks_income_and_computes_against_same_span_last_year(world):
    data, _ = await ask(QUESTION)
    assert data["status"] == "answered", data
    assert data["plannerMode"]["comparison"] == "year_over_year"
    answer = data["answer"]
    assert "营业收入（销售订单口径）" in answer
    assert "2026-11-01 至 2026-11-23" in answer and "2025-11-01 至 2025-11-23" in answer
    assert "1,500 元" in answer and "1,200 元" in answer
    assert "同比 +25.00%" in answer
    assert "9,999" not in answer and "11,199" not in answer  # late-November 2025 row is not in the span
    values = {fact["id"].split("-", 2)[1]: fact["value"] for fact in data["facts"]}
    assert values == {"current": "1,500", "prior": "1,200", "change": "+25.00"}
    # The model was shown an income metric, and only the sales chart carries it.
    income = [item for item in world["catalogs"][0] if "营业收入" in item["metric"]]
    assert income and all(item["metric"].startswith("sales.sales.trend：") for item in income)
    # Y must happen: both spans were really read through the source for this factory.
    spans = {(start, end) for factory, start, end in world["loads"] if factory == "F006" and start}
    assert {(native_period.date(2026, 11, 1), native_period.date(2026, 11, 23)),
            (native_period.date(2025, 11, 1), native_period.date(2025, 11, 23))} <= spans


async def test_without_price_permission_no_income_metric_and_no_amounts(world):
    data, text = await ask(QUESTION, role="viewer")
    assert data["status"] == "unavailable", data
    assert data["facts"] == []
    for amount in ("1,500", "1500", "1,200", "1200", "800", "400"):
        assert amount not in text, amount
    # The no-price catalogue never offered an income (or any 元) metric to the model.
    assert world["catalogs"] and not any("营业收入" in item["metric"] or item["unit"] == "元"
                                         for item in world["catalogs"][0])


async def test_other_factorys_sales_never_reach_the_answer(world):
    data, text = await ask(QUESTION, factory="F007")
    assert data["status"] == "answered", data
    assert "14,633 元" in data["answer"] and "12,633 元" in data["answer"]
    for amount in ("1,500", "1,200", "9,999"):
        assert amount not in text, amount
    assert world["loads"] and {factory for factory, *_ in world["loads"]} == {"F007"}


async def test_without_comparison_the_same_question_is_a_plain_period_answer(world):
    """Positive control for the comparison flag: no flag, no year-on-year figures."""
    world["comparison"] = None
    data, _ = await ask(QUESTION)
    assert data["status"] == "answered", data
    assert "comparison" not in data["plannerMode"]
    assert "同比" not in data["answer"] and "2025-11-01" not in data["answer"]


async def test_planner_comparison_other_than_year_over_year_is_rejected(world):
    world["comparison"] = "month_over_month"
    data, _ = await ask(QUESTION)
    assert data["plannerMode"].get("comparison") is None
    assert "同比 +" not in data["answer"]


async def test_year_over_year_without_a_period_is_not_guessed(world):
    assert native_period.year_over_year_windows({"period_type": "all"}) is None
    data, _ = await ask("营业收入同比怎么样")
    assert data["status"] == "unavailable", data
    assert data["facts"] == [] and "同比 +" not in data["answer"]


def test_missing_prior_year_is_reported_not_zero():
    current = {"x": {"metric": "销售金额", "unit": "元", "kpis": [{"label": "合计", "value": "1,500"}]}}
    windows = native_period.year_over_year_windows({"dayWindow": ["2026-11-01", "2026-11-23"]})
    answer, facts, limits = native_period.year_over_year_answer(["x"], current, {}, *windows, "zh-CN")
    assert facts == [] and "没有可核对的记录" in answer and "不按 0 计算" in answer


def test_leap_day_window_maps_to_28_february():
    _, prior = native_period.year_over_year_windows({"dayWindow": ["2028-02-29", "2028-02-29"]})
    assert prior == (native_period.date(2027, 2, 28), native_period.date(2027, 2, 28))


def test_planner_prompt_version_bumped():
    assert conversation.PLANNER_PROMPT_VERSION == "factory-chart-planner-v8"
