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
# 2025-10 rows sit before the prior span: they show data was already kept (B064-R2 P2-e).
HISTORY = [("2025-10-10", 300), ("2025-10-20", 300)]
SALES = {
    "F006": [("2026-11-05", 1000), ("2026-11-20", 500), ("2025-11-03", 800), ("2025-11-10", 400),
             ("2025-11-28", 9999), *HISTORY],  # 11-28: after the 23rd, outside the comparable span
    "F007": [("2026-11-06", 7311), ("2026-11-21", 7322), ("2025-11-04", 6311), ("2025-11-11", 6322), *HISTORY],
}
PRODUCTION = [("2026-11-05", 10), ("2026-11-06", 12), ("2025-11-02", 8), ("2025-11-09", 8),
              ("2025-10-02", 5), ("2025-10-09", 5)]


@pytest.fixture
def world(monkeypatch):
    state = {"loads": [], "catalogs": [], "comparison": "year_over_year", "history": True,
             "planner_fails": False, "extra_sales": [], "part": None}

    async def load(factory, request, _can_price, auth_request=None):
        state["loads"].append((factory, request.start_date, request.end_date))
        keep = (lambda d: True) if state["history"] else (lambda d: not d.startswith("2025-10"))
        sales = pd.DataFrame([{"日期": d, "客户ID": "C1", "客户": "客户甲", "销售金额": amount}
                              for d, amount in [*filter(lambda row: keep(row[0]), SALES.get(factory, [])),
                                                 *state["extra_sales"]]])
        production = pd.DataFrame([{"日期": d, "来源主键": f"p{i}", "批次": f"B{i}", "产品ID": "A",
                                    "产品": "演示产品A", "单位": "袋", "产量": q}
                                   for i, (d, q) in enumerate(PRODUCTION) if keep(d)])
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
        if state["planner_fails"]:
            raise RuntimeError("chart slot exhausted")  # shape of the 12-11 local_busy failure
        # Stub decision model: only a chart whose metric is the one asked, never a
        # neighbour (B064-R3, review P2-g); otherwise unsupported metric.
        question = body["question"]
        if "营业收入" in question:
            income = [item for item in body["catalog"] if "营业收入" in item["metric"]]
        elif "产量" in question:
            income = [item for item in body["catalog"] if item["familyId"] == "production.output"]
        elif "客户" in question:
            income = [item for item in body["catalog"] if item["familyId"] == "sales.customer"]
        else:
            income = []
        if not income:
            content = {"selected_ids": [], "unsupported": "metric"}
        else:
            content = {"selected_ids": [income[0]["id"]]}
            if state["comparison"]:
                content["comparison"] = state["comparison"]
            if state["part"]:
                content.update(state["part"])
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


async def test_without_price_permission_quantity_year_over_year_runs_without_amounts(world):
    data, text = await ask("本月产量同比怎么样", role="viewer")
    # The year-on-year branch really ran for this caller, on the quantity that was asked ...
    assert data["status"] == "answered", data
    assert data["plannerMode"]["comparison"] == "year_over_year"
    assert "产量" in data["answer"] and "同比 +37.50%" in data["answer"]  # 22 vs 16 袋
    # ... and no amount reached the model or the response.
    for amount in ("1,500", "1500.0", "1,200", "1200.0", "销售金额", " 元"):
        assert amount not in text, amount
    assert world["catalogs"] and not any("营业收入" in item["metric"] or item["unit"] == "元"
                                         for item in world["catalogs"][0])


async def test_without_price_permission_income_year_over_year_is_unsupported(world):
    data, text = await ask(QUESTION, role="viewer")
    assert data["status"] == "unavailable", data
    assert data["plannerMode"].get("unsupported") == "metric" and data["facts"] == []
    for amount in ("1,500", "1,200", " 元", "同比 +"):
        assert amount not in text, amount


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
    data, _ = await ask("客户销售金额同比怎么样")
    assert data["plannerMode"]["comparison"] == "year_over_year"  # the branch was reached
    assert data["status"] == "unavailable", data
    assert "同比需要指定一个工厂业务数据期间" in data["answer"]
    assert data["facts"] == [] and "同比 +" not in data["answer"]


async def test_month_range_not_over_is_cut_at_today_on_both_sides(world):
    data, _ = await ask("2026年11月营业收入同比")
    assert data["status"] == "answered", data
    assert "2026-11-01 至 2026-11-23" in data["answer"] and "2025-11-01 至 2025-11-23" in data["answer"]
    assert "同比 +25.00%" in data["answer"] and "9,999" not in data["answer"]


async def test_prior_year_before_the_factorys_first_records_gives_no_rate(world):
    world["history"] = False  # nothing recorded before 2025-11-03
    data, _ = await ask(QUESTION)
    assert data["status"] == "answered", data
    assert "去年同期数据不完整" in data["answer"] and "2025-11-03" in data["answer"]
    assert "同比 +" not in data["answer"] and not any(f["id"].startswith("yoy-change") for f in data["facts"])
    assert "1,500" in data["answer"] and "1,200" in data["answer"]  # both readings still shown
    # Y must happen: the year before the prior span was really read.
    assert any(start == native_period.date(2025, 8, 3) for _, start, _ in world["loads"])


def _daily(start, days, amount=1):
    first = native_period.date.fromisoformat(start)
    return [((first + native_period.timedelta(days=i)).isoformat(), amount) for i in range(days)]


async def test_long_history_before_the_prior_span_is_history_not_missing(world):
    """B064-R3 (review P1-c): 153 distinct history days.  The R2 probe read 366 days,
    whose day chart (over 100 points) is dropped, so this read as "no history"."""
    world["history"] = False
    world["extra_sales"] = _daily("2025-06-01", 153)  # 2025-06-01 .. 2025-10-31
    data, _ = await ask(QUESTION)
    assert data["status"] == "answered", data
    assert "去年同期数据不完整" not in data["answer"]
    assert "同比 +25.00%" in data["answer"]
    probes = [(start, end) for _, start, end in world["loads"] if start and end and end.month == 10]
    assert probes == [(native_period.date(2025, 8, 3), native_period.date(2025, 10, 31))]  # 90 days


async def test_one_history_record_in_the_probe_counts_as_history(world):
    """A single record draws no trend (needs two points) but its gap proves the data exists."""
    world["history"] = False
    world["extra_sales"] = [("2025-10-20", 300)]
    data, _ = await ask(QUESTION)
    assert "去年同期数据不完整" not in data["answer"] and "同比 +25.00%" in data["answer"]


async def test_span_over_the_chart_limit_says_so_not_no_records(world):
    """今年: 2026 has records 11-05..11-20 only, 2025 has 300 consecutive days, so last
    year's day chart (first..last record) is over 100 points and the engine drops it."""
    world["extra_sales"] = _daily("2025-01-01", 300)
    data, _ = await ask("今年营业收入同比怎么样")
    assert data["status"] == "unavailable", data
    assert "超过 100 个点" in data["answer"] and "这不是没有记录" in data["answer"]
    assert "没有可核对的记录" not in data["answer"]


async def test_keyword_fallback_says_no_comparison_was_computed(world):
    world["planner_fails"] = True
    data, _ = await ask(QUESTION)
    assert data["plannerMode"]["mode"] == "rule", data
    assert "未计算同比、环比等跨期比较" in data["answer"]


def test_missing_prior_year_is_reported_not_zero():
    current = {"x": {"metric": "销售金额", "unit": "元", "kpis": [{"label": "合计", "value": "1,500"}]}}
    windows = native_period.year_over_year_windows({"dayWindow": ["2026-11-01", "2026-11-23"]})
    answer, facts, limits = native_period.year_over_year_answer(["x"], current, {}, *windows, "zh-CN")
    assert facts == [] and "没有可核对的记录" in answer and "不按 0 计算" in answer


def test_leap_day_window_maps_to_28_february():
    _, prior = native_period.year_over_year_windows({"dayWindow": ["2028-02-29", "2028-02-29"]},
                                                    native_period.date(2028, 3, 1))
    assert prior == (native_period.date(2027, 2, 28), native_period.date(2027, 2, 28))


def test_planner_prompt_version_bumped():
    assert conversation.PLANNER_PROMPT_VERSION == "factory-chart-planner-v8"


def test_explicit_range_ending_after_today_is_cut_at_today():
    today = native_period.date(2026, 11, 23)
    current, prior = native_period.year_over_year_windows({"dayWindow": ["2026-11-01", "2026-11-30"]}, today)
    assert current == (native_period.date(2026, 11, 1), today)
    assert prior == (native_period.date(2025, 11, 1), native_period.date(2025, 11, 23))
    assert native_period.year_over_year_windows({"dayWindow": ["2026-12-01", "2026-12-31"]}, today) is None


def _windows():
    return native_period.year_over_year_windows({"dayWindow": ["2026-11-01", "2026-11-23"]},
                                                native_period.date(2026, 11, 23))


def test_ratio_metric_cannot_be_compared():
    ratio = {"x": {"metric": "生产良品率", "unit": "%", "kpis": [{"label": "累计口径", "value": "95"}]}}
    answer, facts, _ = native_period.year_over_year_answer(["x"], ratio, ratio, *_windows(), "zh-CN")
    assert facts == [] and "不是可加总的合计口径" in answer


def test_prior_total_not_above_zero_gives_no_rate():
    now = {"x": {"metric": "产量", "unit": "袋", "kpis": [{"label": "合计", "value": "10"}]}}
    before = {"x": {"metric": "产量", "unit": "袋", "kpis": [{"label": "合计", "value": "0"}]}}
    answer, facts, _ = native_period.year_over_year_answer(["x"], now, before, *_windows(), "zh-CN")
    assert "不给出同比增长率" in answer and not any(f["id"].startswith("yoy-change") for f in facts)


async def test_unsupported_part_is_still_reported_on_a_year_over_year_answer(world):
    """v8 stack (B064 x BI-FA-ASK): the year-on-year route returns early, so the part
    of a mixed question it cannot do must travel with it, not be silently dropped."""
    write_text = "顺便新建一张销售单"
    world["part"] = {"unsupportedPart": "write", "unsupportedPartText": write_text}
    data, _ = await ask(f"{QUESTION}，{write_text}")
    assert data["status"] == "answered", data
    # Y must happen: the year-on-year branch really ran ...
    assert data["plannerMode"]["comparison"] == "year_over_year"
    assert "同比 +25.00%" in data["answer"]
    # ... and the write part is still named, in the answer and in the limitations.
    assert data["plannerMode"]["unsupportedPart"] == "write"
    note = conversation.unsupported_part_note("write", "zh-CN", write_text)
    assert note and note in data["answer"]
    assert note in data["limitations"]
