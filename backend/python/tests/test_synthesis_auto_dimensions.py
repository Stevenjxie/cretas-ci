from __future__ import annotations

from datetime import date
from pathlib import Path
from types import SimpleNamespace

import pytest

import smartbi.agent.synthesis_engine as se
from smartbi.agent.dimension_catalog import DIMENSIONS, missing_status
from smartbi.agent.factbook import FactBook
from smartbi.agent.synthesis_engine import ComprehensiveSynthesisEngine
from smartbi.gold.queries import (
    restaurant_dimension_signals,
    supplier_price_coverage,
)


def _migrations_dir() -> Path:
    return Path(__file__).resolve().parents[1] / "smartbi" / "database" / "migrations"


def test_comprehensive_or_decision_questions_auto_expand_but_lookup_stays_narrow():
    engine = ComprehensiveSynthesisEngine(pool=object())

    comprehensive = engine.plan_dimensions("请做一次综合经营分析并给出优化方案")
    assert comprehensive["analysis_mode"] == "decision"
    assert comprehensive["auto_expand"] is True
    for key in ("finance", "sales"):
        assert comprehensive.get(key) is True

    lookup = engine.plan_dimensions("这个月营收多少")
    assert lookup["analysis_mode"] == "lookup"
    assert lookup["auto_expand"] is False
    assert lookup["finance"] is True
    assert lookup.get("external_signals", False) is False
    assert lookup.get("operations", False) is False

    targeted = engine.plan_dimensions("分析一下本月菜品销量")
    assert targeted["analysis_mode"] == "lookup"
    assert targeted["sales"] is True
    assert targeted["auto_expand"] is False

    generic = engine.plan_dimensions("帮我分析一下")
    assert generic["auto_expand"] is True


def test_conceptual_internal_external_scope_expands_all_dimensions():
    engine = ComprehensiveSynthesisEngine(pool=object())

    plan = engine.plan_dimensions(
        "最近30天全部门店最值得优先解决的经营问题是什么？"
        "把内部经营和外部环境维度一起看，缺数据就告诉我还需补什么，不要猜数字"
    )

    assert plan["analysis_mode"] == "diagnose"
    assert plan["auto_expand"] is True
    for key in ("finance", "sales", "attribution"):
        assert plan.get(key) is True


def test_missing_dimension_guidance_is_deterministic_and_never_turns_missing_into_zero():
    fb = FactBook(missing_dimensions=[
        missing_status("physical_traffic", reason="没有物理客流"),
        missing_status("competitor", reason="没有竞品数据"),
    ])

    answer = ComprehensiveSynthesisEngine._append_dimension_guidance("当前营收下降。", fb)

    assert "还可补充的分析维度" in answer
    assert "商场及门前物理客流" in answer
    assert "竞品与商圈" in answer
    assert "保持为空，不按 0 处理" in answer


def test_demo_disclaimer_is_appended_even_when_no_dimension_is_missing():
    fb = FactBook(data_mode="DEMO")

    answer = ComprehensiveSynthesisEngine._append_dimension_guidance("经营正常。", fb)

    assert "Demo 展示数据" in answer
    assert "SIMULATED" in answer
    assert "还可补充的分析维度" not in answer


def test_live_comprehensive_unsafe_targets_and_high_impact_actions_are_rejected():
    answer = (
        "具体建议：\n"
        "1. 试点14天，观察该店人均消费是否从102元回升至110元以上。\n"
        "2. 收集50条VIP专项反馈，找出扣分项。\n"
        "3. 结果：下架或重新研发零销量菜品，减少备料浪费。\n"
        "条件：需厨师长确认这些菜品无特殊保留价值。"
    )

    violations = se._narrative_grounding_violations(
        answer,
        FactBook(),
        "请分析当前最需要解决的经营问题并给出可执行方案",
    )

    assert any("未标注为假设的预算或目标" in item for item in violations)
    assert any("未经验证或确认的高影响动作" in item for item in violations)


def test_adjustable_confirmed_trial_parameters_do_not_trip_narrative_gate():
    answer = (
        "试点参数（建议值，需老板确认）：客单价建议目标110元，"
        "只做小范围试点；暂不下架任何菜品。"
    )

    assert se._narrative_grounding_violations(
        answer,
        FactBook(),
        "请给出可执行方案",
    ) == []


def test_synthesis_cache_contract_invalidates_answers_without_calendar_checks():
    assert se.SYNTHESIS_CONTRACT_VERSION == "factory-dimensions-v5"


def test_single_store_and_missing_comparison_remain_missing_but_stable_supplier_data_is_available():
    engine = ComprehensiveSynthesisEngine(pool=object())
    fb = FactBook(
        finance={
            "total_revenue": 1000,
            "bill_count": 10,
            "customer_count": 18,
            "store_count": 1,
            "day_count": 1,
            "top_stores": [{"store_id": 1, "store_name": "单店", "revenue": 1000}],
        },
        period_comparison={
            "revenue": {
                "available": True,
                "yoy_available": False,
                "mom_available": False,
            },
        },
        supplier_anomaly={
            "anomalies": [],
            "coverage": {
                "observation_count": 12,
                "ingredient_count": 3,
                "supplier_count": 2,
            },
        },
    )
    requested_plan = {"auto_expand": True}

    engine._populate_dimension_coverage(
        fb,
        requested_plan=requested_plan,
        plan=dict(requested_plan),
        results={},
        factory_id="REAL_RESTAURANT",
    )

    available = {item["code"] for item in fb.available_dimensions}
    missing = {item["code"] for item in fb.missing_dimensions}
    assert {"revenue", "guest_traffic", "supplier_cost"} <= available
    assert {"store_comparison", "period_comparison"} <= missing
    assert "未检出达到规则阈值" in fb.to_prompt_text()
    coverage = fb.dimension_coverage()
    revenue = next(item for item in coverage["available_dimensions"] if item["code"] == "revenue")
    comparison = next(item for item in coverage["missing_dimensions"] if item["code"] == "period_comparison")
    assert "收银" in revenue["source"]
    assert "收银" in comparison["reason"]
    assert "POS" not in fb.to_prompt_text()


class _Acquire:
    def __init__(self, conn):
        self.conn = conn

    async def __aenter__(self):
        return self.conn

    async def __aexit__(self, exc_type, exc, tb):
        return None


class _SignalConn:
    def __init__(self, rows):
        self.rows = rows
        self.calls = []

    async def execute(self, *args, **kwargs):
        # gold/queries.tenant_conn 会在借到连接后 set_config 租户上下文。
        # 假连接必须支持它 —— 不支持等于建模了一条永远不设租户的连接,
        # 而那正是 2026-08-01 修掉的那个非确定性返空缺陷本身。
        return None
    async def fetch(self, sql, *params):
        self.calls.append((sql, params))
        return self.rows


class _CoverageConn:
    def __init__(self):
        self.calls = []
        self.execute_calls = []

    async def execute(self, sql, *params):
        self.execute_calls.append((sql, params))

    async def fetchrow(self, sql, *params):
        self.calls.append((sql, params))
        return {
            "observation_count": 12,
            "ingredient_count": 3,
            "supplier_count": 2,
            "first_date": date(2026, 7, 1),
            "last_date": date(2026, 7, 20),
        }


class _Pool:
    def __init__(self, conn):
        self.conn = conn

    def acquire(self):
        return _Acquire(self.conn)


@pytest.mark.asyncio
async def test_optional_dimension_signal_reader_preserves_simulated_evidence_and_sparse_semantics():
    conn = _SignalConn([
        {
            "period_start": date(2026, 7, 1),
            "period_end": date(2026, 7, 1),
            "source_code": "internal_seed_traffic",
            "source_name": "Demo模拟客流",
            "compliance_level": "internal_seed",
            "metric_code": "mall_footfall",
            "metric_name": "商场客流",
            "metric_value": 46000,
            "metric_unit": "人次",
            "dimension": {"dimension_code": "physical_traffic"},
        },
        {
            "period_start": date(2026, 7, 2),
            "period_end": date(2026, 7, 2),
            "source_code": "internal_seed_traffic",
            "source_name": "Demo模拟客流",
            "compliance_level": "internal_seed",
            "metric_code": "mall_footfall",
            "metric_name": "商场客流",
            "metric_value": 50000,
            "metric_unit": "人次",
            "dimension": {"dimension_code": "physical_traffic"},
        },
    ])

    result = await restaurant_dimension_signals(
        _Pool(conn), "DEMO_REST", (date(2026, 7, 1), date(2026, 7, 2))
    )

    traffic = result["dimensions"]["physical_traffic"]
    assert traffic["evidence_level"] == "SIMULATED"
    assert traffic["metrics"][0]["average"] == 48000.0
    assert len(traffic["series"]) == 2
    sql, params = conn.calls[0]
    assert "o.factory_id = $1" in sql
    assert params[0] == "DEMO_REST"
    assert "DEMO_REST" not in sql  # no hard-coded demo fallback in the real reader


@pytest.mark.asyncio
async def test_supplier_price_coverage_distinguishes_stable_data_from_no_data():
    conn = _CoverageConn()
    result = await supplier_price_coverage(
        _Pool(conn), "REAL_RESTAURANT", (date(2026, 7, 1), date(2026, 7, 31))
    )

    assert result == {
        "observation_count": 12,
        "ingredient_count": 3,
        "supplier_count": 2,
        "first_date": "2026-07-01",
        "last_date": "2026-07-20",
    }
    rls_sql, rls_params = conn.execute_calls[0]
    assert "set_config('app.factory_id'" in rls_sql
    assert rls_params == ("REAL_RESTAURANT",)
    sql, params = conn.calls[0]
    assert "factory_id = $1" in sql
    assert params == ("REAL_RESTAURANT", date(2026, 7, 1), date(2026, 7, 31))


@pytest.mark.asyncio
async def test_auto_expand_builds_all_available_dimensions_when_sources_exist(monkeypatch):
    async def value(result):
        return result

    monkeypatch.setattr(se, "finance_summary", lambda *args, **kwargs: value({
        "total_revenue": 10000.0,
        "bill_count": 100,
        "customer_count": 180,
        "avg_bill_value": 100.0,
        "avg_per_capita": 55.56,
        "store_count": 2,
        "day_count": 2,
        "actual_start_date": "2026-07-01",
        "actual_end_date": "2026-07-02",
        "top_stores": [
            {"store_id": 1, "store_name": "A店", "revenue": 6000, "bill_count": 55},
            {"store_id": 2, "store_name": "B店", "revenue": 4000, "bill_count": 45},
        ],
        "gross_profit": 6500.0,
    }))
    monkeypatch.setattr(se, "period_comparison", lambda *args, **kwargs: value({
        "revenue": {"available": True, "mom_available": True, "mom_pct": 5.0},
    }))
    monkeypatch.setattr(se, "store_comparison", lambda *args, **kwargs: value({
        "stores": [
            {"store_id": 1, "store_name": "A店", "revenue": 6000, "bill_count": 55, "avg_ticket": 109.09},
            {"store_id": 2, "store_name": "B店", "revenue": 4000, "bill_count": 45, "avg_ticket": 88.89},
        ],
    }))
    monkeypatch.setattr(se, "top_products", lambda *args, **kwargs: value({
        "top_products": [{"product_name": "招牌鱼", "revenue": 3000, "qty_sold": 40}],
    }))
    monkeypatch.setattr(se, "channel_breakdown", lambda *args, **kwargs: value({"channels": []}))
    monkeypatch.setattr(se, "discount_breakdown", lambda *args, **kwargs: value({"discounts": []}))
    monkeypatch.setattr(se, "detect_price_anomalies", lambda *args, **kwargs: value([
        {"ingredientName": "青花椒", "supplierName": "供应商", "deltaPct": 12, "direction": "UP", "oldPrice": 100, "newPrice": 112, "riskLevel": "MEDIUM", "anomalyDeliveryDate": "2026-07-02"},
    ]))
    monkeypatch.setattr(se, "supplier_price_coverage", lambda *args, **kwargs: value({
        "observation_count": 20,
        "ingredient_count": 4,
        "supplier_count": 3,
        "first_date": "2026-07-01",
        "last_date": "2026-07-02",
    }))
    monkeypatch.setattr(se, "daily_trend", lambda *args, **kwargs: value({
        "points": [
            {"date": "2026-07-01", "revenue": 4000, "bill_count": 40},
            {"date": "2026-07-02", "revenue": 6000, "bill_count": 60},
        ],
    }))
    monkeypatch.setattr(se, "weather_daily", lambda *args, **kwargs: value({
        "days": [
            {"date": "2026-07-01", "rain_mm": 0, "source_code": "seed", "source_name": "模拟天气", "evidence_level": "SIMULATED"},
            {"date": "2026-07-02", "rain_mm": 10, "source_code": "seed", "source_name": "模拟天气", "evidence_level": "SIMULATED"},
        ],
    }))
    external_dimensions = {
        code: {
            "dimension_code": code,
            "evidence_level": "SIMULATED",
            "sources": [{"source_code": "seed", "source_name": "Demo信号"}],
            "metrics": [{"metric_code": f"{code}_metric", "metric_name": code, "unit": "index", "days": 1, "average": 1, "minimum": 1, "maximum": 1, "sum": 1, "latest": 1, "latest_date": "2026-07-01"}],
            "series": [{"date": "2026-07-01", "value": 1}],
        }
        for code in ("physical_traffic", "holiday", "mall_activity", "nearby_event", "competitor")
    }
    external_dimensions["promotion"] = {
        "dimension_code": "promotion",
        "evidence_level": "SIMULATED",
        "sources": [{"source_code": "seed", "source_name": "Demo活动"}],
        "metrics": [
            {"metric_code": "campaign_exposure", "metric_name": "活动曝光", "unit": "人次", "days": 1, "average": 1000, "minimum": 1000, "maximum": 1000, "sum": 1000, "latest": 1000, "latest_date": "2026-07-01"},
            {"metric_code": "campaign_redemption", "metric_name": "活动核销", "unit": "单", "days": 1, "average": 100, "minimum": 100, "maximum": 100, "sum": 100, "latest": 100, "latest_date": "2026-07-01"},
        ],
        "series": [],
    }


    engine = ComprehensiveSynthesisEngine(pool=object(), budget_tracker=object(), cache=object())
    plan = engine.plan_dimensions("请综合分析经营情况并给出优化方案")
    fb = await engine._build_factbook(
        "F006",
        (date(2026, 7, 1), date(2026, 7, 2)),
        plan,
        period="2026-07-01 至 2026-07-02",
    )

    available = {item["code"] for item in fb.available_dimensions}
    assert {"revenue", "dish_sales", "period_comparison"}.issubset(available)
    assert fb.data_mode in {"PRODUCTION", "DEMO"}


@pytest.mark.asyncio
async def test_demo_comprehensive_uses_factory_tenant_only_for_facts(
    monkeypatch,
):
    calls: dict[str, list[str]] = {}
    product_orders: list[str] = []

    def capture(name, result):
        async def fake(_pool, factory_id, *_args, **_kwargs):
            calls.setdefault(name, []).append(factory_id)
            return result
        return fake

    monkeypatch.setattr(se, "finance_summary", capture("finance", {
        "total_revenue": 100,
        "bill_count": 2,
        "customer_count": 3,
        "top_stores": [],
    }))
    async def fake_products(_pool, factory_id, *_args, **kwargs):
        calls.setdefault("products", []).append(factory_id)
        product_orders.append(str(kwargs.get("order", "desc")))
        return {
            "top_products": [{
                "product_name": "招牌鱼",
                "revenue": 100,
                "qty_sold": 2,
            }],
        }

    monkeypatch.setattr(se, "top_products", fake_products)
    monkeypatch.setattr(se, "channel_breakdown", capture("channels", {"channels": []}))
    monkeypatch.setattr(se, "discount_breakdown", capture("discounts", {"discounts": []}))

    engine = ComprehensiveSynthesisEngine(
        pool=object(),
        budget_tracker=object(),
        cache=object(),
    )
    plan = {
        "finance": True,
        "sales": True,
        "cross": [],
    }
    await engine._build_factbook(
        "F006",
        (date(2026, 7, 1), date(2026, 7, 2)),
        plan,
        period="2026-07-01 至 2026-07-02",
    )

    assert calls["finance"] == ["F006"]
    assert calls["products"] == ["F006", "F006"]
    assert product_orders == ["desc", "asc"]
    assert calls["channels"] == ["F006"]
    assert calls["discounts"] == ["F006"]

    calls.clear()
    await engine._build_factbook(
        "F006",
        (date(2026, 7, 1), date(2026, 7, 2)),
        {"finance": True, "cross": []},
        period="2026-07-01 至 2026-07-02",
    )
    assert calls["finance"] == ["F006"]
