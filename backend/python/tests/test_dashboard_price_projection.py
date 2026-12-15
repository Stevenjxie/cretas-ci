"""Dashboard price projection through signed JWT routes; only the Java permission answer and the data source are stubbed."""
import copy
import json
from contextlib import asynccontextmanager, contextmanager
from datetime import date
from decimal import Decimal
from pathlib import Path
from time import time
from types import SimpleNamespace

import httpx
import jwt
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient
from sqlalchemy import create_engine, event
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.ext.compiler import compiles
from sqlalchemy.orm import sessionmaker

from auth_middleware import JWTAuthMiddleware
from tests._price_assert import assert_amount_absent
from common.smartbi_analysis_cache import AnalysisScope
from smartbi.api import analysis_cache, factory_overview, financial_ratios, gold_reads, rfm, sales_preset
from smartbi.database.models import Base, SmartBiPgAnalysisResult, SmartBiPgExcelUpload, SmartBiPgFieldDefinition
from smartbi.services import dashboard_price_projection as projection
from smartbi.services import insight_price_visibility
from smartbi_compat.api import (
    analysis, analysis_department, analysis_drilldown, analysis_finance, analysis_inventory, analysis_procurement,
    analysis_production, analysis_quality, analysis_region, analysis_sales, dashboard_composite, incentive_plan,
)
from smartbi_compat._rbac_strip import PRICE_VIEW_ROLES
from smartbi_compat.auth import PRIVILEGED_ROLES
from tests.test_chart_insight_answer_cache import FACTORY, SECRET, headers

# Every amount-bearing token in the fixture; none may appear anywhere in a restricted body.
AMOUNTS = ("7833.47", "174.08", "2727.45", "2612.15", "1627.53", "6205.94", "98765", "55555", "43210", "66.6")
# In the static role list, so the older role strip lets everything through: only the live check can hide it.
ROLE = "production_manager"
DATES = {"startDate": "2026-11-01", "endDate": "2026-11-05"}
BASE = f"/api/mobile/{FACTORY}/smart-bi"
INTERNAL = "synthetic-dashboard-price-key"
PLATFORM_NAMESPACE = "PLATFORM"
PLATFORM_ROLE, = PRICE_VIEW_ROLES & PRIVILEGED_ROLES


@compiles(JSONB, "sqlite")
def _jsonb_as_json(_type, _compiler, **_kw):
    return "JSON"


def facts():
    return {
        "factoryId": FACTORY, "startDate": "2026-11-01", "orderCount": 45, "grandTotal": 98765, "discount": 66.6,
        "kpiCards": [
            {"key": "total_revenue", "title": "总营收", "value": "7833.47", "rawValue": 7833.47, "unit": "元",
             "change": 55555, "targetValue": 43210},
            {"key": "bill_count", "title": "账单数", "value": "45", "rawValue": 45, "unit": "单",
             "compareText": "较上期营收 98765 元"},
            {"key": "avg_bill_value", "title": "客单价", "value": "174.08", "rawValue": 174.08, "unit": "元"},
            {"key": "mystery", "title": "指标1", "value": "98765", "rawValue": 98765, "unit": ""},
        ],
        "metrics": [{"metricCode": "X", "metricName": "合计", "value": 98765, "formattedValue": "98,765", "unit": ""}],
        "rankings": {"region": [{"rank": 1, "name": "华北", "value": 2727.45, "target": 43210}]},
        "regionRanking": [{"rank": 1, "name": "华北", "value": 2727.45}],
        "top_stores": [{"store_name": "DEMO工厂华南", "revenue": 2612.15, "bill_count": 9}],
        "rows": [{"rank": 1, "name": "华北", "value": 2727.45}],
        "charts": {
            "sales_trend": {"chartType": "LINE", "title": "销售趋势", "xaxisField": "date", "yaxisField": "amount",
                            "data": [{"date": "2026-11-01", "amount": 1627.53}]},
            "dept": {"chartType": "LINE", "title": "走势", "xaxisField": "period", "yaxisField": "value",
                     "data": [{"period": "2026-W45", "华北部": 6205.94}]},
            "mixed": {"chartType": "LINE", "title": "订单", "xaxisField": "date", "yaxisField": "orderCount",
                      "data": [{"date": "2026-11-01", "orderCount": 5, "extra": 1627.53}]},
            "orders": {"chartType": "LINE", "title": "订单走势", "xaxisField": "date", "yaxisField": "orderCount",
                       "data": [{"date": "2026-11-01", "orderCount": 5}]},
        },
        "points": [{"date": "2026-11-01", "revenue": 1627.53, "value": 1627.53, "bill_count": 7}],
        "series": [1627.53, 6205.94],
        "alerts": [{"title": "利润告急", "message": "利润告急", "value": 98765, "metric": "利润"},
                   {"title": "合格率偏低", "message": "合格率低于目标", "value": 91, "metric": "合格率"}],
        "aiInsights": [{"message": "本期营收九万八千元"}],
        "suggestions": ["把客单价提到 98765 元"],
        "note": "98765",
    }


class _Pool:
    @asynccontextmanager
    async def acquire(self):
        yield SimpleNamespace()


@pytest.fixture
async def entry(monkeypatch):
    policy = SimpleNamespace(allowed=False, purchase_allowed=False, purchase_ack=True, available=True, calls=0, ledger_calls=0, ledger_ack=True,
                             identity={"factoryId": FACTORY, "userId": "42", "role": ROLE})
    monkeypatch.setenv("JAVA_API_BASE_URL", "http://127.0.0.1:10010")
    monkeypatch.setenv("INTERNAL_API_SECRET", INTERNAL)
    monkeypatch.setenv("JWT_SECRET", SECRET)

    def check(request):
        assert request.url.path == "/api/internal/permissions/insight-price-view"
        params = dict(request.url.params)
        spec = params.pop("spec", "SALES_OR_FINANCE")
        assert params == policy.identity  # the signed identity
        if spec == "AR_AP":
            policy.ledger_calls += 1
            return httpx.Response(200 if policy.available else 503,
                                  headers={"X-Insight-Price-Spec": spec} if policy.ledger_ack else {},
                                  json={"success": True, "data": {"allowed": policy.allowed,
                                        "arLedger": getattr(policy, "ar_ledger", None)}})
        policy.calls += 1
        return httpx.Response(200 if policy.available else 503,
                              headers={"X-Insight-Price-Spec": spec} if spec in {"PURCHASE", "UPLOAD"} and policy.purchase_ack else {},
                              json={"success": True, "data": {"allowed": {
                                  "PURCHASE": policy.purchase_allowed,
                                  "UPLOAD": getattr(policy, "upload_allowed", policy.allowed),
                              }.get(spec, policy.allowed)}})

    policy.generic_price = True
    policy.generic_calls = 0

    def permissions(request):
        if request.url.path != "/api/internal/permissions/user-check":
            return check(request)
        policy.generic_calls += 1
        assert dict(request.url.params) == {"factoryId": FACTORY, "userId": "42", "code": "sales_amount:view"}
        assert request.headers["X-Internal-Key"] == INTERNAL
        return httpx.Response(503 if policy.generic_price is None else 200,
                              json={"success": True, "data": {"allowed": policy.generic_price}})

    transport = httpx.MockTransport(permissions)
    monkeypatch.setattr(insight_price_visibility.httpx, "AsyncClient",
                        lambda **kwargs: AsyncClient(transport=transport, **kwargs))

    async def data(*_a, **_k):
        return facts()

    def rows(*_a, **_k):
        return facts()["alerts"] + [{"title": "提升", "description": "可增加 98765 元", "impact": "98765"}]

    async def pool():
        return _Pool()

    async def tenant(*_a):
        return SimpleNamespace(value="FACTORY", is_restaurant_tenant=False)

    from smartbi import config

    monkeypatch.setattr(config, "get_cretas_pool", pool)
    for module, names in {
        dashboard_composite: ("_build_executive_dashboard", "_build_unified_dashboard"),
        analysis_sales: ("_get_comprehensive_sales_analysis",),
        analysis_finance: ("_get_comprehensive_finance_analysis", "_get_budget_achievement_chart",
                           "_get_yoy_mom_chart", "_get_category_comparison_chart"),
        analysis_department: ("_get_department_analysis",), analysis_region: ("_get_region_analysis",),
        analysis_inventory: ("_get_turnover_mode", "_get_expiry_mode", "_get_aging_mode", "_get_default_mode"),
        analysis_procurement: ("_get_procurement_analysis",), analysis_drilldown: ("_process_drilldown_tx",),
        analysis_production: ("_factory_production_dispatch",), analysis_quality: ("_factory_quality_dispatch",),
        incentive_plan: ("_generate_salesperson_plan",),
        gold_reads: ("finance_summary", "daily_trend", "kpi_summary"),
    }.items():
        for name in names:
            monkeypatch.setattr(module, name, data)
    for module in (analysis_sales, analysis_finance, analysis_production, analysis_quality):
        monkeypatch.setattr(module, "get_tenant_type", tenant)
    monkeypatch.setattr(analysis, "_generate_all_alerts", rows)
    monkeypatch.setattr(analysis, "_generate_recommendations", rows)

    class NoCache:
        async def get(self, *_a):
            return None

        async def put(self, *_a):
            return None

    monkeypatch.setattr(gold_reads, "get_pg_pool", pool)
    monkeypatch.setattr(gold_reads, "_get_cache", lambda _pool: NoCache())

    class Orders(_Pool):
        @asynccontextmanager
        async def acquire(self):
            async def fetch(sql, *_a):
                if "GROUP BY so.status" in sql:
                    return [{"status": "CONFIRMED", "orders": 4, "amount": 98765, "amount_rows": 4,
                             "first_date": None, "last_date": None}]
                name = "customer_name" if "customers" in sql else "product_name"
                return [{name: "DEMO工厂", "orders": 4, "amount": 98765, "unit": "件", "quantity": 8}]
            yield SimpleNamespace(fetch=fetch)

    async def orders():
        return Orders()

    monkeypatch.setattr(factory_overview.smartbi_config, "get_cretas_pool", orders, raising=False)
    policy.orders = orders
    policy.pool = pool

    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    for module in (dashboard_composite, analysis, analysis_sales, analysis_finance, analysis_department,
                   analysis_region, analysis_inventory, analysis_procurement, analysis_drilldown,
                   analysis_production, analysis_quality, incentive_plan):
        app.include_router(module.router)
    app.include_router(gold_reads.router, prefix="/api/smartbi")
    app.include_router(factory_overview.router, prefix="/api/smartbi/factory-overview")
    app.include_router(analysis_cache.router, prefix="/api/smartbi")
    app.include_router(sales_preset.router)
    for module in (rfm, financial_ratios):
        app.include_router(module.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, policy, monkeypatch


DASHBOARD_ROUTES = [
    ("GET", f"{BASE}/dashboard/executive", {"period": "month"}), ("GET", f"{BASE}/dashboard/executive/custom", DATES),
    ("GET", f"{BASE}/dashboard", {"period": "month"}), ("GET", f"{BASE}/analysis/sales", DATES),
    ("GET", f"{BASE}/analysis/finance", DATES),
    ("GET", f"{BASE}/analysis/finance/budget-achievement", {"year": "2026"}),
    ("GET", f"{BASE}/analysis/finance/yoy-mom", {"periodType": "MONTH", "startPeriod": "2026-11"}),
    ("GET", f"{BASE}/analysis/finance/category-comparison", {"year": "2026", "compareYear": "2025"}),
    ("GET", f"{BASE}/analysis/department", DATES), ("GET", f"{BASE}/analysis/region", DATES),
    ("GET", f"{BASE}/analysis/inventory", DATES),
    ("GET", f"{BASE}/analysis/inventory", {**DATES, "analysisType": "turnover"}),
    ("GET", f"{BASE}/analysis/inventory", {**DATES, "analysisType": "expiry"}),
    ("GET", f"{BASE}/analysis/inventory", {**DATES, "analysisType": "aging"}),
    ("GET", f"{BASE}/analysis/procurement", DATES), ("POST", f"{BASE}/drill-down", {"dimension": "region"}),
    ("GET", f"{BASE}/incentive-plan/salesperson/1", {}),
]
GOLD_ROUTES = [("GET", f"/api/smartbi/gold/{name}", {"start_date": "2026-11-01", "end_date": "2026-11-05"})
               for name in ("finance-summary", "daily-trend", "kpi-summary")]


def platform_headers(*, factory=PLATFORM_NAMESPACE, actor_type="PLATFORM_ADMIN", secret=SECRET):
    bearer = jwt.encode({"factoryId": factory, "role": PLATFORM_ROLE, "userId": 42,
                         "actorType": actor_type, "exp": int(time()) + 120}, secret, algorithm="HS256")
    return {"Authorization": f"Bearer {bearer}"}


@pytest.mark.parametrize(("claim", "replacement", "expected_status"), [
    ("exp", None, 200),
    ("exp", 1, 401),
    ("userId", "42", 200),
    ("userId", True, 200),
])
async def test_platform_price_bypass_requires_expiry_and_an_integer_actor(entry, claim, replacement, expected_status):
    client, _, _ = entry
    _, path, dates = GOLD_ROUTES[0]
    claims = jwt.decode(platform_headers()["Authorization"].split()[1], SECRET, algorithms=["HS256"])
    if replacement is None:
        del claims[claim]
    else:
        claims[claim] = replacement
    bearer = jwt.encode(claims, SECRET, algorithm="HS256")

    response = await client.get(path, headers={"Authorization": f"Bearer {bearer}"}, params=dates)
    assert response.status_code == expected_status
    assert_amount_absent(response, 7833.47)
    if expected_status == 200:
        assert response.json()["amountsHidden"] is True


@pytest.mark.parametrize("route", DASHBOARD_ROUTES + GOLD_ROUTES, ids=lambda r: r[1].rsplit("smart-bi/", 1)[-1])
async def test_verified_platform_preserves_amounts_only_on_a_route_it_could_already_read(entry, route):
    client, policy, _ = entry
    method, path, args = route
    kwargs = {"json": args} if method == "POST" else {"params": args}
    platform_path = path.replace(f"/api/mobile/{FACTORY}/", f"/api/mobile/{PLATFORM_NAMESPACE}/")
    response = await client.request(method, platform_path, headers=platform_headers(), **kwargs)
    assert response.status_code == 200, response.text
    assert "7833.47" in response.text and "amountsHidden" not in response.text
    assert policy.calls == 0

    # Existing tenant validation still runs; an explicit platform JWT cannot pick a customer using an input value.
    if path != platform_path:
        denied = await client.request(method, path, headers=platform_headers(), **kwargs)
    else:
        denied = await client.get(path, headers=platform_headers(), params={**args, "factory_id": FACTORY})
    assert denied.status_code == 403, denied.text


async def test_factory_price_denial_cannot_be_bypassed_by_platform_headers_parameters_or_token_shape(entry):
    client, policy, _ = entry
    _, path, dates = GOLD_ROUTES[0]
    claimed = {"X-User-Role": PLATFORM_ROLE, "X-Actor-Type": "PLATFORM_ADMIN",
               "X-Verified-Platform-Actor": "true", "X-Factory-Id": PLATFORM_NAMESPACE}
    params = {**dates, "role": PLATFORM_ROLE, "actorType": "PLATFORM_ADMIN", "verified_platform_actor": "true"}
    response = await client.get(path, headers={**headers(role=ROLE), **claimed}, params=params)
    assert response.status_code == 200 and response.json()["amountsHidden"] is True
    assert_clean(response.text)

    # Even a signed platform-shaped claim has no platform authority in a factory token namespace.
    policy.identity = {**policy.identity, "role": PLATFORM_ROLE}
    response = await client.get(path, headers=platform_headers(factory=FACTORY), params=params)
    assert response.status_code == 200 and response.json()["amountsHidden"] is True
    assert_clean(response.text)
    assert policy.calls == 2

    response = await client.get(path, headers=platform_headers(secret="synthetic-untrusted-signing-key-32"), params=params)
    assert response.status_code == 401
    assert policy.calls == 2


@pytest.mark.parametrize("platform_first", [True, False])
async def test_platform_and_factory_gold_cache_stays_separate_in_both_orders(entry, platform_first):
    client, policy, monkeypatch = entry
    _, path, args = GOLD_ROUTES[0]
    rows, hits = {}, []

    class Cache:
        async def get(self, factory, key):
            value = rows.get((factory, key))
            if value is not None:
                hits.append((factory, key))
            return copy.deepcopy(value)

        async def put(self, factory, key, value):
            rows[(factory, key)] = copy.deepcopy(value)

    monkeypatch.setattr(gold_reads, "_get_cache", lambda _pool: Cache())
    # Hold tenant, role and numeric ID constant to prove the platform identity itself partitions the cache.
    policy.identity = {"factoryId": PLATFORM_NAMESPACE, "role": PLATFORM_ROLE, "userId": "42"}
    for is_platform in (platform_first, not platform_first, platform_first, not platform_first):
        auth = platform_headers() if is_platform else headers(factory=PLATFORM_NAMESPACE, role=PLATFORM_ROLE)
        response = await client.get(path, headers=auth, params=args)
        assert response.status_code == 200, response.text
        if is_platform:
            assert response.json()["grandTotal"] == 98765 and "amountsHidden" not in response.text
        else:
            assert response.json()["amountsHidden"] is True
            assert_clean(response.text)
    assert policy.calls == 2 and len(rows) == 2 and len(set(hits)) == 2
    policy.allowed = True
    priced = await client.get(path, headers=headers(factory=PLATFORM_NAMESPACE, role=PLATFORM_ROLE), params=args)
    assert priced.json()["grandTotal"] == 98765 and "amountsHidden" not in priced.text


async def test_platform_dashboard_can_still_get_customer_gold_facts_over_the_existing_service_read(entry):
    client, policy, _ = entry
    _, path, args = GOLD_ROUTES[0]
    response = await client.get(path, params={**args, "factory_id": FACTORY}, headers={
        "X-Internal-Secret": INTERNAL, "X-Factory-Id": FACTORY, "X-User-Role": PLATFORM_ROLE,
    })
    assert response.status_code == 200 and response.json()["grandTotal"] == 98765
    assert "amountsHidden" not in response.text and policy.calls == 0


async def test_platform_customer_dashboard_gold_amounts_are_scoped_and_cache_separated(entry):
    client, policy, monkeypatch = entry
    rows = {}

    class Cache:
        async def get(self, factory, key):
            return copy.deepcopy(rows.get((factory, key)))

        async def put(self, factory, key, value):
            rows[(factory, key)] = copy.deepcopy(value)

    async def finance_summary(*_args, **_kwargs):
        return {"total_revenue": 7833.47, "avg_bill_value": 9.67, "bill_count": 810, "store_count": 3,
                "top_stores": [{"store_name": "Fixture store", "revenue": 2612.15}]}

    async def daily_trend(*_args, **_kwargs):
        return {"points": [{"date": "2026-11-01", "revenue": 16.25}, {"date": "2026-11-02", "revenue": 27.50}]}

    async def top_products(*_args, **_kwargs):
        return {"top_products": [{"product_name": "Fixture A", "revenue": 12.75},
                                 {"product_name": "Fixture B", "revenue": 9.50}]}

    monkeypatch.setattr(gold_reads, "_get_cache", lambda _pool: Cache())
    monkeypatch.setattr(gold_reads, "finance_summary", finance_summary)
    monkeypatch.setattr(gold_reads, "daily_trend", daily_trend)
    monkeypatch.setattr(gold_reads, "top_products", top_products)
    _, path, dates = GOLD_ROUTES[0]
    ordinary = {**SERVICE, "X-User-Role": "super_admin"}
    dashboard = {**ordinary, "X-SmartBI-Platform-Dashboard": "true"}
    for auth, visible in ((ordinary, False), (dashboard, True), (ordinary, False), (dashboard, True)):
        response = await client.get(path, params=dates, headers=auth)
        assert response.status_code == 200, response.text
        data = response.json()
        assert data["bill_count"] == 810 and data["store_count"] == 3
        assert data["total_revenue"] == (7833.47 if visible else None)
        assert data["avg_bill_value"] == (9.67 if visible else None)
        assert data["top_stores"][0]["revenue"] == (2612.15 if visible else None)
    assert len(rows) == 2

    for endpoint, key, expected in (
        ("daily-trend", "points", [16.25, 27.50]),
        ("top-products", "top_products", [12.75, 9.50]),
    ):
        chart = f"/api/smartbi/gold/{endpoint}"
        for auth, revenues in ((dashboard, expected), (ordinary, [None, None]), (dashboard, expected)):
            response = await client.get(chart, params=dates, headers=auth)
            assert response.status_code == 200, response.text
            assert [row["revenue"] for row in response.json()[key]] == revenues

        marker = {"X-SmartBI-Platform-Dashboard": "true"}
        for forged in (marker, {**marker, "X-Internal-Secret": "invalid"}):
            response = await client.get(chart, params=dates, headers=forged)
            assert response.status_code == 401, response.text
            response = await client.get(chart, params=dates, headers={**headers(role=ROLE), **forged})
            assert response.status_code == 200, response.text
            data = response.json()
            assert data["amountsHidden"] is True
            assert all(row.get("revenue") is None for row in data.get(key, []))
            assert all(str(amount) not in json.dumps(data.get(key)) for amount in expected)

    response = await client.get(path, params=dates, headers={
        **headers(role=ROLE), "X-SmartBI-Platform-Dashboard": "true",
    })
    assert response.status_code == 200 and response.json()["amountsHidden"] is True
    response = await client.get(path, params=dates, headers={**dashboard, "X-User-Id": "42", "X-User-Role": ROLE})
    assert response.status_code == 200 and response.json()["amountsHidden"] is True
    response = await client.get("/api/smartbi/gold/kpi-summary", params=dates, headers=dashboard)
    assert response.status_code == 200 and response.json()["amountsHidden"] is True


async def call(client, route, **extra):
    method, path, args = route
    kwargs = {"json": args} if method == "POST" else {"params": args}
    auth = {**headers(role=ROLE), "X-User-Role": "factory_super_admin", "X-User-Id": "1",
            "X-SmartBI-Price-View": "true", **extra}
    response = await client.request(method, path, headers=auth, **kwargs)
    assert response.status_code == 200, response.text
    return response


def assert_clean(text):
    assert_amount_absent(text, *AMOUNTS)
    decoded = json.dumps(json.loads(text), ensure_ascii=False)
    found = [label for label in ("九万八千", "华北", "DEMO工厂", "利润告急") if label in decoded]
    assert not found, (found, text)


@pytest.mark.parametrize("route", DASHBOARD_ROUTES + GOLD_ROUTES, ids=lambda r: r[1].rsplit("smart-bi/", 1)[-1])
async def test_grant_revoke_and_outage_decide_every_dashboard_read(entry, route):
    client, policy, _ = entry
    hidden = await call(client, route)
    assert_clean(hidden.text)
    body = hidden.json()
    data = body["data"] if "success" in body else body
    assert data["amountsHidden"] is True
    assert data["orderCount"] == 45 and data["discount"] is None and data["factoryId"] == FACTORY
    assert [card["key"] for card in data["kpiCards"]] == ["bill_count"]
    assert data["kpiCards"][0]["rawValue"] == 45 and "compareText" not in data["kpiCards"][0]
    assert data["rankings"] == {} and data["regionRanking"] == [] and data["rows"] == [] and data["top_stores"] == []
    assert {k: v for k, v in data["charts"].items() if v} == {"orders": facts()["charts"]["orders"]}
    assert data["points"] == [{"date": "2026-11-01", "revenue": None, "value": None, "bill_count": 7}]
    assert data["series"] == [] and [a["title"] for a in data["alerts"]] == ["合格率偏低"]

    policy.allowed = True
    priced = await call(client, route)
    body = priced.json()
    if route[1].endswith("/analysis/procurement"):
        # B624 (Steve 12-08): purchase prices follow the purchase-price default list (procurement_manager /
        # factory_super_admin / platform_admin), not the generic price grant. production_manager holds the
        # generic grant but still gets the fully projected procurement analysis. The purchase-price-role
        # positive side is covered by tests/test_analysis_procurement_pilot.py.
        assert_clean(priced.text)
    else:
        # Exactly the object the route built before this projection existed (this role passes the older role strip).
        assert (body["data"] if "success" in body else body) == json.loads(json.dumps(facts()))
        assert "amountsHidden" not in priced.text

    policy.allowed = False
    assert_clean((await call(client, route)).text)
    policy.allowed, policy.available = True, False
    assert_clean((await call(client, route)).text)
    assert policy.calls == 4
    assert policy.ledger_calls == (4 if route[1] in {f"{BASE}/dashboard", f"{BASE}/analysis/finance"} else 0)


@pytest.mark.parametrize("role,sales,purchase,available", [
    ("procurement_manager", False, True, True),
    ("cashier", False, False, True),
    ("factory_super_admin", True, True, True),
    ("procurement_manager", True, True, False),
    ("finance_manager", True, False, True),
    ("cashier", False, True, True),
])
async def test_unified_purchase_and_sales_policies(entry, role, sales, purchase, available):
    client, policy, monkeypatch = entry
    policy.allowed, policy.purchase_allowed, policy.available = sales, purchase, available
    policy.identity["role"] = role

    async def composite(*_args, **_kwargs):
        purchase_data = facts()
        purchase_data["kpiCards"] = [{"key": "PROCUREMENT_AMOUNT", "title": "采购总额", "rawValue": Decimal("363724.98"), "value": "363724.98", "unit": "元"}]
        return {"sales": facts(), "procurement": purchase_data}

    monkeypatch.setattr(dashboard_composite, "_build_unified_dashboard", composite)
    response = await client.get(f"{BASE}/dashboard", headers=headers(role=role))
    assert response.status_code == 200
    data = response.json()["data"]
    # Old role strip remains in force on sales, while purchase follows Java alone.
    if sales and available:
        assert data["sales"]["grandTotal"] == 98765
        assert data["sales"]["kpiCards"][0]["rawValue"] == 7833.47
    else:
        assert_clean(json.dumps(data["sales"]))
        assert all(c["key"] != "total_revenue" for c in data["sales"]["kpiCards"])
    if purchase and available:
        assert data["procurement"]["grandTotal"] == 98765
        assert data["procurement"]["kpiCards"][0]["rawValue"] == 363724.98
    else:
        assert_clean(json.dumps(data["procurement"]))
        assert data["procurement"]["orderCount"] == 45
        assert "363724.98" not in json.dumps(data["procurement"])
    assert data.get("amountsHidden", False) == (not sales or not purchase or not available)


async def test_platform_reader_sees_purchase_amounts_without_java_purchase_check(entry):
    client, policy, monkeypatch = entry
    policy.identity = {"factoryId": PLATFORM_NAMESPACE, "role": PLATFORM_ROLE, "userId": "42"}
    async def composite(*_args, **_kwargs):
        return {"sales": facts(), "procurement": facts()}
    monkeypatch.setattr(dashboard_composite, "_build_unified_dashboard", composite)
    data = (await client.get(f"/api/mobile/{PLATFORM_NAMESPACE}/smart-bi/dashboard", headers=platform_headers())).json()["data"]
    assert policy.calls == 0
    assert data["sales"]["grandTotal"] == 98765
    assert data["procurement"]["grandTotal"] == 98765
    assert "amountsHidden" not in data


async def test_factory_token_with_platform_shape_still_needs_java_purchase_decision(entry):
    client, policy, monkeypatch = entry
    policy.identity = {**policy.identity, "role": PLATFORM_ROLE}
    async def composite(*_args, **_kwargs):
        return {"sales": facts(), "procurement": facts()}
    monkeypatch.setattr(dashboard_composite, "_build_unified_dashboard", composite)
    data = (await client.get(f"{BASE}/dashboard", headers=platform_headers(factory=FACTORY))).json()["data"]
    assert policy.calls == 2
    assert_clean(json.dumps(data["sales"]))
    assert_clean(json.dumps(data["procurement"]))
    assert data["amountsHidden"] is True


async def test_dashboard_requires_acknowledged_ledger_grant_and_rechecks_every_read(entry):
    client, policy, monkeypatch = entry
    seen = []

    async def composite(*_args, show_ledger, **_kwargs):
        seen.append(show_ledger)
        return {"finance": {"balance": 83112 if show_ledger else None}}

    monkeypatch.setattr(dashboard_composite, "_build_unified_dashboard", composite)
    for policy.allowed, policy.ledger_ack in [(True, False), (True, True), (False, True)]:
        result = await call(client, ("GET", f"{BASE}/dashboard", {}))
        if policy.allowed and policy.ledger_ack:
            assert result.json()["data"]["finance"]["balance"] == 83112
        else:
            assert_amount_absent(result, 83112)
    assert seen == [False, True, False]
    assert policy.ledger_calls == 3


async def test_purchase_denied_when_old_java_does_not_acknowledge_spec(entry):
    client, policy, monkeypatch = entry
    policy.allowed = policy.purchase_allowed = True
    policy.purchase_ack = False
    policy.identity["role"] = "finance_manager"
    async def composite(*_args, **_kwargs):
        return {"sales": facts(), "procurement": facts()}
    monkeypatch.setattr(dashboard_composite, "_build_unified_dashboard", composite)
    data = (await client.get(f"{BASE}/dashboard", headers=headers(role="finance_manager"))).json()["data"]
    assert data["sales"]["grandTotal"] == 98765
    assert_clean(json.dumps(data["procurement"]))
    assert data["amountsHidden"] is True


@pytest.mark.parametrize("name", ["alerts", "recommendations"])
async def test_money_notes_are_dropped_whole(entry, name):
    client, policy, _ = entry
    route = ("GET", f"{BASE}/{name}", {})
    hidden = await call(client, route)
    assert_clean(hidden.text)
    assert [note["title"] for note in hidden.json()["data"]] == ["合格率偏低"]
    policy.allowed = True
    assert len((await call(client, route)).json()["data"]) == 3


@pytest.mark.parametrize("name", ["production", "quality"])
async def test_operations_boards_keep_output_and_lose_amounts(entry, name):
    client, policy, monkeypatch = entry
    board = {
        "kpiCards": [{"key": "OEE", "title": "OEE", "value": "81.2", "rawValue": 81.2, "unit": "%"},
                     {"key": "REWORK_COST", "title": "返工成本", "value": "98765", "rawValue": 98765, "unit": "元"}],
        "rankings": {"production_line": [{"rank": 1, "name": "一线", "value": 88.5}]},
        "charts": {"oee_trend": {"chartType": "LINE", "title": "OEE", "yaxisField": "oee", "data": [{"date": "2026-11-01", "oee": 81}]},
                   "cost": {"chartType": "LINE", "title": "返工成本", "yaxisField": "cost", "data": [{"cost": 98765}]}},
        "reworkCost": 98765, "costRows": [{"x": 98765}], "note": "返工成本 98765 元",
    }

    async def data(*_a, **_k):
        return copy.deepcopy(board)

    monkeypatch.setattr(analysis_production, "_factory_production_dispatch", data)
    monkeypatch.setattr(analysis_quality, "_factory_quality_dispatch", data)
    route = ("GET", f"{BASE}/analysis/{name}", DATES)
    hidden = await call(client, route)
    assert_clean(hidden.text)
    view = hidden.json()["data"]
    assert [card["key"] for card in view["kpiCards"]] == ["OEE"]
    assert view["rankings"] == board["rankings"] and view["charts"]["oee_trend"] == board["charts"]["oee_trend"]
    policy.allowed = True
    assert (await call(client, route)).json()["data"] == board


async def test_factory_overview_keeps_counts_only(entry):
    client, policy, monkeypatch = entry
    monkeypatch.setattr(factory_overview.smartbi_config, "get_cretas_pool", policy.orders)
    route = ("GET", "/api/smartbi/factory-overview/sales", {})
    policy.generic_price = False
    hidden = await call(client, route)
    assert_clean(hidden.text)
    view = hidden.json()["data"]
    assert view["effectiveOrderCount"] == 4 and view["inFlightCount"] == 4 and view["orderAmount"] is None
    assert view["topCustomers"] == [] and view["amountsHidden"] is True
    policy.generic_price = True  # no general dashboard grant
    priced = (await call(client, route)).json()["data"]
    assert priced["orderAmount"] == 98765 and "amountsHidden" not in priced


@pytest.mark.parametrize("role", ["viewer", ROLE])
async def test_factory_overview_rechecks_configured_price_even_with_sales_read(entry, role):
    client, policy, monkeypatch = entry
    monkeypatch.setattr(factory_overview.smartbi_config, "get_cretas_pool", policy.orders)
    policy.allowed = True
    policy.identity["role"] = role
    route = ("GET", "/api/smartbi/factory-overview/sales", {})
    for grant in (False, True, False, None, "false"):
        policy.generic_price = grant
        response = await call(client, route, **headers(role=role))
        view = response.json()["data"]
        assert view["effectiveOrderCount"] == view["inFlightCount"] == 4
        if grant is True:
            assert view["orderAmount"] == 98765 and "amountsHidden" not in view
            assert view["topCustomers"][0]["amount"] == view["topProducts"][0]["amount"] == 98765
        else:
            assert view["orderAmount"] is None and view["amountsHidden"] is True
            assert view["topCustomers"] == view["topProducts"] == []
            assert_clean(response.text)
    assert policy.generic_calls == 5


@pytest.mark.parametrize("name", ["rfm-analysis", "financial-ratios"])
async def test_reads_shared_with_the_mobile_app(entry, name):
    client, policy, monkeypatch = entry
    for module in (rfm, financial_ratios):
        monkeypatch.setattr(module, "_get_db_connection", lambda: object())
    monkeypatch.setattr(rfm, "_compute_rfm_from_db", lambda *_a: {"success": True, "data": facts()})
    monkeypatch.setattr(financial_ratios, "_compute_ratios_from_db", lambda *_a: facts())
    route = ("GET", f"/api/smartbi/{name}", {})
    hidden = await call(client, route)
    assert_clean(hidden.text)
    assert hidden.json()["data"]["orderCount"] == 45
    policy.allowed = True
    assert (await call(client, route)).json()["data"] == json.loads(json.dumps(facts()))


@pytest.fixture
def presets(monkeypatch):
    class Conn:
        async def execute(self, *_a):
            return None

        async def fetch(self, sql, *_a):
            if "product_type_id" in sql:
                return [{"product_type_id": "p1", "product_name": "海盐 500g", "total_qty": 8,
                         "unit": "袋", "order_count": 4, "total_amount": 98765, "tax_amount": 123}]
            return [{"sp_key": "1", "salesperson_id": 1, "salesperson_name": "李明", "order_count": 4,
                     "customer_count": 2, "total_amount": 98765, "tax_amount": 0, "paid": 55555,
                     "order_date": date(2026, 11, 2), "customer_id": "c1", "address": "上海市浦东新区"}]

        async def fetchrow(self, *_a):
            return {"order_count": 4, "total_amount": 98765, "tax_amount": 0, "paid": 55555, "unpaid": 43210}

    class Reports:
        @asynccontextmanager
        async def acquire(self):
            yield Conn()

    async def reports():
        return Reports()

    monkeypatch.setattr(sales_preset, "_get_pool", reports)


@pytest.mark.parametrize("role,grant", [
    ("finance_manager", True), ("viewer", False), ("viewer", None), ("viewer", "false"),
    ("viewer", True),
])
async def test_product_rank_checks_configured_price(entry, presets, role, grant):
    client, policy, _ = entry
    policy.identity["role"] = role
    policy.allowed = grant is not True  # opposite dashboard grant must not decide sales prices
    policy.generic_price = grant
    route = ("GET", f"/api/smartbi/{FACTORY}/sales-preset/product-rank", {"limit": 20})
    data = (await call(client, route, **headers(role=role))).json()["data"]
    expected = {"revenue": 98765, "taxableAmount": 98765, "taxAmount": 123, "totalAmountWithTax": 98888}
    assert data["rank"] == [{"rank": 1, "productTypeId": "p1", "productName": "海盐 500g",
                             "totalQty": 8, "unit": "袋", "orderCount": 4,
                             **(expected if grant is True else dict.fromkeys(expected))}]
    assert data.get("amountsHidden", False) is (grant is not True)
    assert policy.generic_calls == 1
    assert policy.calls == 0  # no second SALES_OR_FINANCE check


async def test_sales_report_keeps_order_count_only(entry, presets):
    client, policy, _ = entry
    policy.generic_price = False
    policy.allowed = True
    route = ("GET", f"/api/smartbi/{FACTORY}/sales-preset/daily-report", {"date": "2026-11-05"})
    hidden = await call(client, route)
    assert_clean(hidden.text)
    assert hidden.json()["data"]["orderCount"] == 4 and hidden.json()["data"]["date"] == "2026-11-05"
    policy.allowed = False
    policy.generic_price = True
    assert (await call(client, route)).json()["data"]["paid"] == 55555
    assert policy.generic_calls == 2 and policy.calls == 0


SERVICE = {"X-Internal-Secret": INTERNAL, "X-Factory-Id": FACTORY, "X-User-Role": ROLE}


async def test_java_dashboard_sources_are_whole_for_its_service_call_only(entry):
    client, policy, monkeypatch = entry

    async def data(*_a, **_k):
        return facts()

    monkeypatch.setattr(gold_reads, "top_products", data)
    dates = {"start_date": "2026-11-01", "end_date": "2026-11-05"}
    for name in ("finance-summary", "daily-trend", "top-products"):
        response = await client.get(f"/api/smartbi/gold/{name}", params=dates, headers=SERVICE)
        assert response.status_code == 200 and response.json() == json.loads(json.dumps(facts())), name
        person = await client.get(f"/api/smartbi/gold/{name}", params=dates, headers={**SERVICE, "X-User-Id": "42"})
        assert person.json()["amountsHidden"] is True, name
    assert policy.calls == 3
    # No Java reader cuts this one per viewer, so a service call gets the restricted view of it.
    response = await client.get("/api/smartbi/gold/kpi-summary", params=DATES, headers=SERVICE)
    assert response.json()["amountsHidden"] is True
    assert_clean(response.text)


@pytest.mark.parametrize("name", ["salesperson-performance", "regional-comparison"])
async def test_operating_report_source_is_complete_for_the_scheduler_and_cut_for_people(entry, presets, name):
    """The report build reads with the internal key and no user; Java cuts the saved report per reader."""
    client, policy, monkeypatch = entry
    policy.generic_price = False
    policy.allowed = True

    async def read(headers_):
        return await client.get(f"/api/smartbi/{FACTORY}/sales-preset/{name}", params=DATES, headers=headers_)

    full = await read(SERVICE)
    assert full.status_code == 200, full.text
    assert full.json()["data"]["summary"]["totalAmountWithTax"] == 98765 and "amountsHidden" not in full.text
    assert policy.calls == 0
    assert policy.generic_calls == 0

    person = headers(role=ROLE)
    for attempt in (
        person,
        {**person, "X-Internal-Secret": "guess", "X-Factory-Id": FACTORY},
        {**person, "X-Internal-Secret": "", "X-User-Role": "factory_super_admin"},
        # A verified service call made for a person is judged as that person, however the identity arrives.
        {**SERVICE, "X-User-Id": "42"},
        {**SERVICE, "X-User-Id": "not a valid id"},
        {**SERVICE, "X-User-Id": ""},
        {**SERVICE, "Authorization": person["Authorization"]},
    ):
        hidden = await read(attempt)
        assert hidden.status_code == 200 and hidden.json()["data"]["amountsHidden"] is True, attempt
        if name == "salesperson-performance":
            row = hidden.json()["data"]["rank"][0]
            assert row["salespersonName"] == "李明" and row["rank"] == 1 and row["share"] is None
        assert_clean(hidden.text)
    for attempt in ({}, {"X-Internal-Secret": "guess", "X-Factory-Id": FACTORY}, {"X-Internal-Secret": "", "X-User-Id": "42"},
                    {"X-Factory-Id": FACTORY, "X-User-Role": "finance_manager"}):
        assert (await read(attempt)).status_code == 401, attempt

    policy.allowed = False
    policy.generic_price = True
    for attempt in (person, {**SERVICE, "X-User-Id": "42"}):
        priced = await read(attempt)
        assert priced.json()["data"]["summary"]["totalAmountWithTax"] == 98765
        assert "amountsHidden" not in priced.text

    monkeypatch.delenv("INTERNAL_API_SECRET")
    assert (await read(SERVICE)).status_code == 401, "no configured key: nothing is a service call"


@pytest.mark.parametrize("method", [None, "jwt", "INTERNAL", "public"])
def test_only_a_verified_internal_call_is_a_service_principal(method):
    request = SimpleNamespace(state=SimpleNamespace(auth_method=method, user_id=None), headers={})
    assert not projection.service_principal(request)
    assert projection.service_principal(SimpleNamespace(state=SimpleNamespace(auth_method="internal", user_id=None), headers={}))


async def test_preset_without_a_per_reader_projection_stays_restricted_for_a_service_call(entry, presets):
    client, _policy, _ = entry
    response = await client.get(f"/api/smartbi/{FACTORY}/sales-preset/daily-report", params={"date": "2026-11-05"},
                                headers=SERVICE)
    assert response.json()["data"]["amountsHidden"] is True
    assert_clean(response.text)


async def test_check_raising_unexpectedly_is_restricted(entry):
    client, policy, monkeypatch = entry
    policy.allowed = True

    async def broken(_request):
        raise RuntimeError("unexpected")

    monkeypatch.setattr(insight_price_visibility, "can_view_insight_prices", broken)
    assert_clean((await call(client, DASHBOARD_ROUTES[0])).text)


# ------------------------------------------------------------------ analysis-cache/{id}

def document():
    return {
        "charts": [
            {"chartType": "bar", "title": "营业额", "config": {"yAxis": {"name": "营业额"}, "series": [{"name": "营业额", "data": [98765]}]}},
            {"chartType": "bar", "title": "走势", "config": {"series": [{"data": [98765]}]}},
            {"chartType": "bar", "title": "订单数", "config": {"yAxis": {"name": "订单数"}, "series": [{"name": "订单数", "data": [45]}]}},
        ],
        "chartConfig": {"series": [{"name": "营业额", "data": [98765]}]},
        "kpiSummary": {"rowCount": 9, "columnCount": 3, "columns": [
            {"name": "营业额", "sum": 98765, "mean": 43210}, {"name": "指标1", "sum": 55555},
            {"name": "订单数", "sum": 45}, {"name": "门店", "uniqueCount": 2}]},
        "financialMetrics": {"grossProfit": 98765},
    }


@pytest.fixture
def stored(monkeypatch):
    engine = create_engine("sqlite://")
    Base.metadata.create_all(engine, tables=[SmartBiPgExcelUpload.__table__, SmartBiPgAnalysisResult.__table__,
                                             SmartBiPgFieldDefinition.__table__])
    Session = sessionmaker(bind=engine)

    @event.listens_for(Session, "before_flush")
    def _ids(session, *_a):  # the PostgreSQL sequence, which SQLite does not have for BIGINT
        for row in session.new:
            row.id = row.id or 12

    with Session() as s:
        s.add(SmartBiPgExcelUpload(id=11, factory_id=FACTORY, file_name="a.xlsx"))
        s.add(SmartBiPgAnalysisResult(id=11, upload_id=11, factory_id=FACTORY, analysis_type="enrichment_cache",
                                      analysis_result=document()))
        s.commit()

    @contextmanager
    def ctx():
        s = Session()
        try:
            yield s
            s.commit()
        finally:
            s.close()

    monkeypatch.setattr(analysis_cache, "get_db_context", ctx)
    monkeypatch.setattr(analysis_cache, "is_postgres_enabled", lambda: True)

    def read():
        with Session() as s:
            return s.query(SmartBiPgAnalysisResult).one().analysis_result
    return read


async def test_platform_cache_read_preserves_the_existing_upload_scope_and_factory_ai_boundary(entry, stored):
    client, policy, _ = entry
    path = "/api/smartbi/analysis-cache/11"
    assert (await client.get(path, headers=platform_headers())).status_code == 404

    # Same synthetic scope and role, with distinct authenticated actor types.
    factory_scope = AnalysisScope(PLATFORM_NAMESPACE, PLATFORM_ROLE).prefix
    with analysis_cache.get_db_context() as db:
        db.query(SmartBiPgExcelUpload).one().factory_id = PLATFORM_NAMESPACE
        row = db.query(SmartBiPgAnalysisResult).one()
        row.factory_id = PLATFORM_NAMESPACE
        row.analysis_result = {**document(), "aiByScope": {factory_scope: {"aiAnalysis": "营收达到 98765 元"}}}
    platform = (await client.get(path, headers=platform_headers())).json()
    # B150 选 A / Steve 12-09: uploaded-table analysis is not the dashboard, so a platform account is masked.
    assert_clean(json.dumps(platform, ensure_ascii=False))
    assert platform["financialMetrics"] is None and platform["amountsHidden"] is True
    assert platform["aiAnalysis"] is None and policy.calls == 0
    assert [c["name"] for c in platform["kpiSummary"]["columns"] if not c.get("masked")] == ["订单数", "门店"]

    policy.allowed = True
    policy.identity = {"factoryId": PLATFORM_NAMESPACE, "role": PLATFORM_ROLE, "userId": "42"}
    factory = (await client.get(path, headers=headers(factory=PLATFORM_NAMESPACE, role=PLATFORM_ROLE))).json()
    assert factory["aiAnalysis"] == "营收达到 98765 元" and policy.calls == 1


@pytest.mark.parametrize("legacy", [True, False])
async def test_upload_module_read_alone_cannot_expose_cached_amounts(entry, stored, legacy):
    client, policy, _ = entry
    route = ("GET", "/api/smartbi/analysis-cache/11", {})
    policy.allowed = True
    policy.upload_allowed = False
    policy.identity["role"] = "viewer"
    columns = [{"name": "销售数量", "sum": 810}, {"name": "销售金额", "sum": 141002.46},
               {"name": "总成本", "sum": 625000}, {"name": "数量", "unit": "元", "sum": 1250}]
    if not legacy:
        columns[1]["semanticType"] = "currency"
    with analysis_cache.get_db_context() as db:
        row = db.query(SmartBiPgAnalysisResult).one()
        if not legacy:
            db.add(SmartBiPgFieldDefinition(id=17, upload_id=11, original_name="数量", standard_name="cost"))
            columns[-1].pop("unit")
        aliased_chart = {"title": "数量", "config": {"series": [{"name": "数量", "data": [1250]}]}}
        assert projection.operating_chart(aliased_chart)
        row.analysis_result = {**document(), "charts": [*document()["charts"], aliased_chart],
                               "kpiSummary": {"columns": columns},
                               "aiByScope": {AnalysisScope(FACTORY, "viewer").prefix: {"aiAnalysis": "销售金额141002.46元"}}}
    original = stored()
    for allowed, ack in [(False, True), (True, False), (True, True), (False, True)]:
        policy.upload_allowed, policy.purchase_ack = allowed, ack
        view = (await call(client, route, **headers(role="viewer"))).json()
        if allowed and ack:
            assert view["kpiSummary"]["columns"] == columns
            assert view["aiAnalysis"] == "销售金额141002.46元"
        else:
            assert view.get("amountsHidden") is True, view["kpiSummary"]
            assert [c["sum"] for c in view["kpiSummary"]["columns"]] == [810, None, None, None]
            assert view["aiAnalysis"] is None and view["financialMetrics"] is None
            assert [c["title"] for c in view["charts"]] == ["订单数"]
        assert stored() == original


async def test_saved_workbook_analysis_is_projected_on_read_and_never_overwritten_by_a_restricted_caller(entry, stored):
    client, policy, _ = entry
    route = ("GET", "/api/smartbi/analysis-cache/11", {})

    async def save(text):
        await call(client, ("POST", "/api/smartbi/analysis-cache/11", {
            "charts": [{"title": "projected"}], "kpiSummary": {"rowCount": 1}, "aiAnalysis": text}))

    hidden = await call(client, route)
    assert_clean(hidden.text)
    view = hidden.json()
    assert [chart["title"] for chart in view["charts"]] == ["订单数"] and view["amountsHidden"] is True
    assert view["chartConfig"] == document()["charts"][2]["config"] and view["financialMetrics"] is None
    # Review F6: the cache hit keeps the masked cards the live quick-summary had, stats null, values gone.
    assert [c["name"] for c in view["kpiSummary"]["columns"]] == ["营业额", "指标1", "订单数", "门店"]
    assert view["kpiSummary"]["maskedColumns"] == ["营业额", "指标1"]
    for column in view["kpiSummary"]["columns"][:2]:
        assert column["masked"] is True and column["sum"] is None and column["mean"] is None
    assert view["kpiSummary"]["rowCount"] == 9

    await save("订单 45，客户 12，走势平稳。")
    assert {k: stored()[k] for k in document()} == document()
    again = (await call(client, route)).json()
    assert again["aiAnalysis"] == "订单 45，客户 12，走势平稳。" and not again["_partial"], "its own text is reused"

    policy.allowed = True
    priced = (await call(client, route)).json()
    assert {k: priced[k] for k in document()} == document() and "amountsHidden" not in priced
    assert priced["aiAnalysis"] is None and priced["_partial"], "text written without price access is not reused"
    await call(client, ("POST", "/api/smartbi/analysis-cache/11",
                        {**{k: v for k, v in document().items() if k != "chartConfig"}, "aiAnalysis": "营收达到 98765 元"}))
    assert (await call(client, route)).json()["aiAnalysis"] == "营收达到 98765 元"

    policy.allowed = False
    revoked = await call(client, route)
    assert_clean(revoked.text)
    assert revoked.json()["aiAnalysis"] == "订单 45，客户 12，走势平稳。"
    policy.allowed, policy.available = True, False
    assert_clean((await call(client, route)).text)

    # A save made while the caller counted as restricted leaves the same role's priced text alone.
    await save("订单 46，其中大单 98765 元")
    masked = (await call(client, route)).json()["aiAnalysis"]
    assert "98765" not in masked and masked.startswith("订单 46")
    policy.available = True
    priced = (await call(client, route)).json()
    assert priced["aiAnalysis"] == "营收达到 98765 元" and not priced["_partial"]
    assert {k: priced[k] for k in ("charts", "kpiSummary", "financialMetrics")} == {
        k: document()[k] for k in ("charts", "kpiSummary", "financialMetrics")}


async def test_shared_text_with_amounts_leaves_a_restricted_caller_unfinished(entry, stored):
    client, policy, _ = entry
    route = ("GET", "/api/smartbi/analysis-cache/11", {})
    policy.allowed = True
    await call(client, ("POST", "/api/smartbi/analysis-cache/11", {"charts": document()["charts"], "aiAnalysis": "营收 98765 元"}))
    policy.allowed = False
    view = (await call(client, route)).json()
    assert view["aiAnalysis"] is None and view["_partial"] is True


async def _precompute(monkeypatch):
    """The row Java's upload hook writes: figures only, charts and text still to come."""
    from smartbi import config
    from smartbi.api import insight
    with analysis_cache.get_db_context() as db:
        db.query(SmartBiPgAnalysisResult).delete()

    async def rows(upload_id, *, factory_id):
        assert (upload_id, factory_id) == (11, FACTORY)
        return [{"订单数": 45, "营业额": 98765}, {"订单数": 46, "营业额": 43210}]

    async def strategies(upload_id, *, factory_id):
        assert (upload_id, factory_id) == (11, FACTORY)
        return {}

    async def no_pool():
        return None

    monkeypatch.setattr(insight, "_load_upload_data", rows)
    monkeypatch.setattr(insight, "_load_agg_strategy_map", strategies)
    monkeypatch.setattr(config, "get_pg_pool", no_pool)
    assert (await analysis_cache.precompute_enrichment_cache_for_upload(11, FACTORY))["partial"] is True


async def test_visible_charts_preserve_precomputed_kpi(entry, stored, monkeypatch):
    client, policy, _ = entry
    await _precompute(monkeypatch)
    before = stored()
    assert before["_partial"] and before["kpiSummary"]["rowCount"] == 2
    policy.allowed = True
    charts = document()["charts"]
    await call(client, ("POST", "/api/smartbi/analysis-cache/11", {"charts": charts}))
    after = stored()
    assert after["kpiSummary"] == before["kpiSummary"]
    assert after["_source"] == "precompute"
    assert after["charts"] == charts and after["chartConfig"] == charts[0]["config"]
    assert not after.get("_partial")


@pytest.mark.parametrize("kpi,charts", [
    pytest.param(None, document()["charts"], id="null-kpi"),
    pytest.param({}, document()["charts"], id="empty-kpi"),
    pytest.param({"rowCount": 42}, [], id="empty-charts"),
])
async def test_frontend_save_preserves_empty_fields(entry, stored, monkeypatch, kpi, charts):
    client, policy, _ = entry
    policy.allowed = True
    if charts:
        await _precompute(monkeypatch)
    before = stored()
    body = {
        "factory_id": FACTORY, "charts": charts, "kpiSummary": kpi,
        "aiAnalysis": None, "aiCacheToken": None, "structuredAI": None,
        "financialMetrics": None,
    }
    assert (await call(client, ("POST", "/api/smartbi/analysis-cache/11", body))).json()["success"]
    after = stored()
    if charts:
        assert after["kpiSummary"] == before["kpiSummary"]
        assert after == {"kpiSummary": before["kpiSummary"], "_source": "precompute",
                         "charts": charts, "chartConfig": charts[0]["config"]}
    else:
        assert after == {**before, "kpiSummary": kpi}


async def test_visible_kpi_replaces_only_supplied_fields(entry, stored):
    client, policy, _ = entry
    policy.allowed = True
    path = "/api/smartbi/analysis-cache/11"
    new = {"rowCount": 42}
    await call(client, ("POST", path, {"kpiSummary": new}))
    assert stored() == {**document(), "kpiSummary": new}
    await call(client, ("POST", path, {"financialMetrics": None, "kpiSummary": {}}))
    assert stored() == {**document(), "kpiSummary": new}


@pytest.mark.parametrize("action", ["delete", "charts", "kpi"])
async def test_shared_update_or_delete_invalidates_restricted_fallback(entry, stored, action):
    client, policy, _ = entry
    path = "/api/smartbi/analysis-cache/11"
    with analysis_cache.get_db_context() as db:
        db.query(SmartBiPgAnalysisResult).one().analysis_result = {"_partial": True, "extra": 7}
    orders = [document()["charts"][2]]
    await call(client, ("POST", path, {"charts": orders}))
    await call(client, ("POST", path, {"kpiSummary": {"rowCount": 1}}))
    view = {"charts": orders, "kpiSummary": {"rowCount": 1}}
    assert stored() == {"_partial": True, "extra": 7, "restrictedView": {AnalysisScope(FACTORY, ROLE).prefix: view}}
    assert (await call(client, ("GET", path, {}))).json()["charts"] == orders
    policy.allowed = True
    before = stored()
    await call(client, ("POST", path, {"charts": [], "kpiSummary": {}, "financialMetrics": {}}))
    assert stored() == before
    if action == "delete":
        assert (await call(client, ("DELETE", path, {}))).json() == {"success": True, "deleted": 1}
        with analysis_cache.get_db_context() as db:
            assert db.query(SmartBiPgAnalysisResult).count() == 0
        policy.allowed = False
        assert (await call(client, ("GET", path, {}))).json() == {"success": False, "cached": False}
        return
    if action == "kpi":
        await call(client, ("POST", path, {"kpiSummary": {"rowCount": 42}}))
        assert stored() == {"_partial": True, "extra": 7, "kpiSummary": {"rowCount": 42}}
        policy.allowed = False
        assert not (await call(client, ("GET", path, {}))).json()["charts"]
        return
    charts = [document()["charts"][0]]
    await call(client, ("POST", path, {"charts": charts}))
    assert stored() == {"_partial": True, "extra": 7, "charts": charts,
                        "chartConfig": charts[0]["config"]}
    policy.allowed = False
    hidden = (await call(client, ("GET", path, {}))).json()
    assert hidden["amountsHidden"] and not hidden["charts"] and not hidden["kpiSummary"]


async def test_cache_merge_keeps_both_ai_tiers_and_rollback_flag(entry, stored):
    client, policy, _ = entry
    path = "/api/smartbi/analysis-cache/11"
    prefix = AnalysisScope(FACTORY, ROLE).prefix
    await call(client, ("POST", path, {"aiAnalysis": "orders", "charts": [], "kpiSummary": {"rowCount": 1}}))
    hidden = {prefix + ":price-hidden": {"aiAnalysis": "orders"}}
    assert stored() == {**document(), "aiByScope": hidden, "_partial": True}
    policy.allowed = True
    await call(client, ("POST", path, {"aiAnalysis": "sales"}))
    await call(client, ("POST", path, {"kpiSummary": {"rowCount": 42}}))
    assert stored() == {**document(), "kpiSummary": {"rowCount": 42}, "_partial": True,
                        "aiByScope": {**hidden, prefix: {"aiAnalysis": "sales"}}}


async def test_precomputed_row_is_partial_for_everyone_and_survives_a_restricted_save(entry, stored, monkeypatch):
    client, policy, _ = entry
    await _precompute(monkeypatch)
    route = ("GET", "/api/smartbi/analysis-cache/11", {})
    hidden = await call(client, route)
    assert_clean(hidden.text)
    assert hidden.json()["_partial"] is True and hidden.json()["charts"] is None
    policy.allowed = True
    assert (await call(client, route)).json()["_partial"] is True

    policy.allowed = False
    orders = document()["charts"][2]
    shared = stored()
    await call(client, ("POST", "/api/smartbi/analysis-cache/11", {
        "charts": [orders, document()["charts"][0]], "kpiSummary": {"rowCount": 1}, "financialMetrics": {"grossProfit": 98765}}))
    assert {k: v for k, v in stored().items() if k != "restrictedView"} == shared
    for allowed in (False, True):
        policy.allowed = allowed
        assert (await call(client, route)).json()["_partial"] is True, "charts alone are not a finished analysis"

    policy.allowed = False
    await call(client, ("POST", "/api/smartbi/analysis-cache/11", {"charts": [orders], "aiAnalysis": "订单 45，平稳。"}))
    own = await call(client, route)
    assert_clean(own.text)
    assert own.json()["charts"] == [orders] and own.json()["aiAnalysis"] == "订单 45，平稳。" and not own.json()["_partial"]

    policy.allowed = True
    priced = (await call(client, route)).json()
    assert priced["_partial"] is True and priced["charts"] is None and priced["aiAnalysis"] is None
    assert [c["name"] for c in priced["kpiSummary"]["columns"]] == ["订单数", "营业额"], "the precomputed figures are intact"


async def test_first_save_by_a_restricted_caller_is_not_the_shared_document(entry, stored):
    client, policy, _ = entry
    route = ("GET", "/api/smartbi/analysis-cache/11", {})
    with analysis_cache.get_db_context() as db:
        db.query(SmartBiPgAnalysisResult).delete()
    await call(client, ("POST", "/api/smartbi/analysis-cache/11", {"charts": [document()["charts"][2]], "kpiSummary": {"rowCount": 1}}))
    policy.allowed = True
    priced = (await call(client, route)).json()
    assert priced["charts"] is None and priced["kpiSummary"] is None and priced["_partial"] is True
    policy.allowed = False
    assert (await call(client, route)).json()["charts"] == [document()["charts"][2]]
    policy.identity["role"] = "viewer"
    peer = (await call(client, route, **headers(role="viewer"))).json()
    assert peer["charts"] is None and peer["kpiSummary"] is None and peer["amountsHidden"]


async def test_customer_value_segments_keep_their_names_counts_and_shares(entry):
    client, policy, monkeypatch = entry
    segments = [{"name": d["name"], "count": 4, "percentage": 40.0, "avgRecency": 12, "avgMonetary": 98765, "color": d["color"]}
                for d in rfm.SEGMENT_DEFINITIONS]
    monkeypatch.setattr(rfm, "_get_db_connection", lambda: object())
    monkeypatch.setattr(rfm, "_compute_rfm_from_db", lambda *_a: {"success": True, "data": {"segments": segments, "totalCustomers": 10}})
    hidden = await call(client, ("GET", "/api/smartbi/rfm-analysis", {}))
    assert_clean(hidden.text)
    data = hidden.json()["data"]
    assert data["totalCustomers"] == 10 and data["segments"] == [{**s, "avgMonetary": None} for s in segments]


# ------------------------------------------------------------------ one set of samples for Java and Python

CASES = json.loads((Path(__file__).parents[2] / "java/cretas-api/src/test/resources/dashboard-price-cases.json")
                   .read_text(encoding="utf-8"))


def test_names_agree_with_java():
    for name in CASES["operating"]:
        assert projection.names_operating(name) and not projection.names_money(name), name
    for name in CASES["money"]:
        assert projection.names_money(name) and not projection.names_operating(name), name
    for name in CASES["neither"]:
        assert not projection.names_money(name) and not projection.names_operating(name), name


@pytest.mark.parametrize("case", CASES["labels"], ids=lambda c: c["text"])
def test_labels_agree_with_java(case):
    assert projection.label_text(case["text"], case["key"]) is case["shown"]


@pytest.mark.parametrize("case", CASES["trees"], ids=lambda c: c["name"])
def test_trees_agree_with_java(case):
    original = copy.deepcopy(case["input"])
    view = projection.restrict(case["input"])
    assert view.pop("amountsHidden") is True
    assert view == case["expected"] and case["input"] == original


@pytest.mark.parametrize("name", ["discount", "bank_account", "订单金额", "客单价", "数量金额", "单均金额", "毛利率", "合计",
                                  "inventory_value", "TOTAL_SALES", "salesAmount", "fatturato", "指标1", "环比增长"])
def test_names_that_only_look_like_counts_stay_hidden(name):
    assert not projection.names_operating(name)


@pytest.mark.parametrize("name", ["bill_count", "ORDER_COUNT", "orderCount", "sales_quantity", "订单数", "销售数量（kg）", "产量", "合格率"])
def test_operating_names_survive(name):
    assert projection.names_operating(name)


async def test_receivable_uses_same_acknowledged_grant_without_replaying_amount(entry):
    client, policy, monkeypatch = entry
    # A substring check would mistake these microseconds for the uploaded amount.
    monkeypatch.setattr("smartbi_compat.schema_compat._now_iso", lambda: "2026-12-14T20:12:17.999897")
    reads = []

    async def upload(factory, kind, start, end):
        reads.append((factory, kind))
        return [{"receivable_amount": 999, "record_date": end, "aging_days": 12, "upload_id": 3}]

    monkeypatch.setattr(analysis_finance, "_query_finance_data", upload)
    route = ("GET", f"{BASE}/analysis/finance", {**DATES, "analysisType": "receivable"})
    policy.allowed = True
    policy.ar_ledger = {"status": "OK", "amount": -123.45, "asOf": "2026-12-14T01:00:00Z"}
    first = await call(client, route)
    metric = first.json()["data"]["metrics"][0]
    assert metric["value"] == -123.45
    assert metric["arSource"]["source"] == "LEDGER"
    assert reads == [(FACTORY, "AR"), (FACTORY, "AR")]
    reads.clear()
    for policy.allowed, policy.ledger_ack, policy.available in [
        (True, False, True), (False, True, True), (True, True, False),
    ]:
        response = await call(client, route)
        assert ".999897" in response.text
        assert "arSource" not in response.text
        assert_amount_absent(response, 999, -123.45)
        data = response.json()["data"]
        assert data["metrics"] is None
        assert data["amountsHidden"] is True
        assert reads == []
