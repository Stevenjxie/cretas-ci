import time
from types import SimpleNamespace
from unittest.mock import AsyncMock

import jwt
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import chart_insight
from smartbi.services.insights import chart_insight_service
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401


_SECRET = "local-chart-insight-regression-key"
_PATH = "/api/smartbi/chart-insight"


def _headers(factory="LIUSHANMEN", role="factory_super_admin"):
    token = jwt.encode(
        {"factoryId": factory, "userId": 1, "role": role, "exp": int(time.time()) + 60},
        _SECRET,
        algorithm="HS256",
    )
    return {"Authorization": f"Bearer {token}"}


def _request(chart_type, x_dim, metric, values, labels, pattern):
    return {
        "factory_id": "LIUSHANMEN",
        "dataset_id": (100 if metric == "cost" else 200) + (1 if x_dim == "time" else 0),
        "chart_type": chart_type,
        "x_dim": x_dim,
        "y_metric": metric,
        "domain": "factory",
        "aggregation": "sum",
        "data_pattern": pattern,
        "series_values": values,
        "series_labels": labels,
    }


# Replay the four chart shapes from supplement 3. Costs and labels are synthetic.
# The production screenshot shows two dates and one product; the cost screenshot
# shows 23 eligible dates (after exclusions) and a scrollable 9+ product ranking.
_COST_DAYS = [
    f"2026-{month_day}" for month_day in (
        "10-24", "10-25", "10-26", "10-27", "10-28", "10-30",
        "11-01", "11-02", "11-03", "11-05", "11-06", "11-07",
        "11-08", "11-09", "11-10", "11-11", "11-13", "11-14",
        "11-15", "11-16", "11-17", "11-18", "11-19",
    )
]
_COST_TREND = _request(
    "LINE", "time", "cost", [100, 20, 10] + [100] * 11 + [300] + [100] * 7 + [160],
    _COST_DAYS, "trend:mixed:high",
)
_COST_RANK = _request(
    "BAR", "product", "cost", list(range(100, 0, -10)),
    [f"样品{i} · BCP202610{i:04d}" for i in range(1, 11)], "ranking:top-share:0-50:n9+",
)
_PRODUCTION_TREND = _request(
    "LINE", "time", "quantity", [6300.0, 3087.0],
    ["2026-11-16", "2026-11-17"], "trend:falling:high",
)
_PRODUCTION_RANK = _request(
    "BAR", "product", "quantity", [9400.0], ["样品 BCP2026100003"], "ranking:top-share:80+:n2-3",
)


@pytest.fixture
def entry(monkeypatch, analysis_cache):
    monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)

    async def configured_prices(request):
        return request.state.factory_id == "LIUSHANMEN" and request.state.role == "factory_super_admin"

    monkeypatch.setattr(chart_insight, "can_view_insight_prices", configured_prices)
    from smartbi.services.insights.chart_source import ChartMeasure
    async def registered(upload, *_):
        cost = upload in {100, 101}
        return ChartMeasure("cost" if cost else "quantity", "", "monetary" if cost else "operating",
                            "sum", upload in {101, 201})
    monkeypatch.setattr(chart_insight, "resolve_upload_chart", registered)
    budget = SimpleNamespace(
        check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)),
        consume=AsyncMock(),
    )
    service = chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget)
    model = AsyncMock()
    persist = AsyncMock()
    monkeypatch.setattr(service, "_call_llm", model)
    monkeypatch.setattr(chart_insight_service, "persist_distillation_sample", persist)
    monkeypatch.setattr(chart_insight, "_get_service", AsyncMock(return_value=service))
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=_SECRET)
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    return TestClient(app), budget, model, persist


@pytest.mark.parametrize(
    ("payload", "rejected_finding", "expected_parts"),
    [
        (_COST_TREND, "2026-11-19最高。", ("2026-11-10最高，为 300.00", "首期2026-10-24到末期2026-11-19，上升 60.0%")),
        (_COST_RANK, "样品1 · BCP2026100001成本最高。", ("样品1 · BCP2026100001最高，为 100.00", "占图内合计的 18.2%")),
        (_PRODUCTION_TREND, "11日良品下降。", ("2026-11-16最高，为 6,300.00", "2026-11-17较图中上一期2026-11-16，下降 51.0%")),
    ],
    ids=["cost-daily-23", "cost-products-9plus", "production-daily-2"],
)
def test_rejected_model_output_uses_chart_numbers(entry, payload, rejected_finding, expected_parts):
    client, budget, model, persist = entry
    model.return_value = {"selections": [{"id": "F1", "connector": rejected_finding}]}
    response = client.post(_PATH, json=payload, headers=_headers())

    assert response.status_code == 200
    result = response.json()["data"]
    assert result is None and response.json()["code"] == "RESULT_UNAVAILABLE"
    assert rejected_finding not in response.text
    assert all(part not in response.text for part in expected_parts)
    assert model.await_args.args[0].permission_tier == "finance_visible"
    budget.consume.assert_awaited_once_with("LIUSHANMEN", 800)
    persist.assert_not_awaited()


def test_rules_only_uses_chart_numbers_without_model(entry):
    client, budget, model, _ = entry
    model.return_value = None
    response = client.post(_PATH, json={**_PRODUCTION_TREND, "rules_only": True}, headers=_headers())
    assert response.status_code == 200
    assert response.json()["data"]["source"] == "rules"
    assert "下降 51.0%" in response.json()["data"]["finding"]
    budget.consume.assert_not_awaited()
    model.assert_not_awaited()


def test_same_name_products_keep_codes_in_both_sides_of_the_comparison(entry):
    client, _, model, _ = entry
    model.return_value = {"selections": [{"id": "F1"}, {"id": "F2"}]}
    payload = _request(
        "BAR", "product", "cost", [100, 20, 30],
        ["样品 · C P2026100001", "样品 · BCP2026100002", "套装 · PLUS"], "ranking:top-share:50-80:n2-3",
    )
    response = client.post(_PATH, json=payload, headers=_headers())

    assert response.status_code == 200
    result = response.json()["data"]
    assert "样品 · C P2026100001最高" in result["finding"]
    assert "样品 · C P2026100001是样品 · BCP2026100002的 5.0 倍" in result["finding"]


def test_zero_cost_baseline_has_no_ratio(entry):
    client, _, model, _ = entry
    model.return_value = None
    payload = {**_COST_TREND, "rules_only": True, "series_values": [0, 30], "series_labels": ["2026-10-24", "2026-10-27"]}
    response = client.post(_PATH, json=payload, headers=_headers())

    assert response.status_code == 200
    result = response.json()["data"]
    assert "%" not in result["finding"]
    assert "2026-10-27较图中上一期2026-10-24，上升 30.00" in result["finding"]
    assert "倍" not in result["finding"] and result["suggestion"] is None


@pytest.mark.parametrize(("high", "low", "ratio"), [(200, 10, "20.0"), (104, 100, "1.0"), (201, 10, "20.1"), (201, 0, None)])
def test_product_cost_binds_ratio_to_the_named_baseline(entry, high, low, ratio):
    client, _, model, _ = entry
    model.return_value = {"selections": [{"id": "F1"}, {"id": "F2"}]}
    labels = ["套装 · PLUS", "进口原切牛腩块500g · C P2026100020"]
    payload = _request("BAR", "product", "cost", [high, low], labels, "ranking:top-share:80+:n2-3")
    response = client.post(_PATH, json=payload, headers=_headers())
    assert response.status_code == 200
    result = response.json()["data"]
    assert result["source"] == "llm" and f"{labels[0]}最高" in result["finding"]
    if ratio is None:
        assert "倍" not in result["finding"]
    else:
        assert f"{labels[0]}是{labels[1]}的 {ratio} 倍" in result["finding"]


def test_single_product_has_clear_reason_and_never_calls_model(entry):
    client, budget, model, _ = entry
    model.return_value = {"finding": None, "claims": []}
    response = client.post(_PATH, json=_PRODUCTION_RANK, headers=_headers())
    assert response.status_code == 200
    assert response.json()["data"] is None
    assert response.json().get("code") == "INSUFFICIENT_DATA"
    budget.check_budget.assert_not_awaited()
    model.assert_not_awaited()


def test_budget_block_has_clear_reason_and_never_calls_model(entry):
    client, budget, model, _ = entry
    budget.check_budget.return_value = SimpleNamespace(blocked=True)
    response = client.post(_PATH, json=_COST_TREND, headers=_headers())
    assert response.status_code == 200
    assert response.json()["data"] is None
    assert response.json().get("code") == "BUDGET_EXHAUSTED"
    budget.check_budget.assert_awaited_once_with("LIUSHANMEN")
    model.assert_not_awaited()


def test_lower_role_cannot_select_finance_rules_in_body(entry):
    client, _, model, _ = entry
    model.return_value = None
    response = client.post(
        _PATH, json={**_COST_RANK, "permission_tier": "finance_visible"},
        headers=_headers(role="warehouse_worker"),
    )
    assert response.status_code == 200
    assert response.json()["data"] is None
    model.assert_not_awaited()
    assert response.json().get("code") == "PERMISSION_DENIED"


def test_other_factory_cannot_reach_lsm_budget_cache_or_model(entry):
    client, budget, model, persist = entry
    model.return_value = {"selections": [{"id": "F1"}]}
    same_factory = client.post(_PATH, json=_COST_TREND, headers=_headers())
    assert same_factory.status_code == 200
    assert same_factory.json()["data"]["source"] == "llm"

    cross_factory = client.post(_PATH, json=_COST_TREND, headers=_headers(factory="F006"))
    assert cross_factory.status_code == 403
    assert cross_factory.json()["code"] == "FACTORY_MISMATCH"
    assert "data" not in cross_factory.json()
    chart_insight._get_service.assert_awaited_once()
    budget.check_budget.assert_awaited_once_with("LIUSHANMEN")
    model.assert_awaited_once()
    persist.assert_not_awaited()
