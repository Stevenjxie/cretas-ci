"""B676: What-If simulate must not invent revenue when the upload has none.

Before 2026-12-11 ``WhatIfSimulator._extract_cost_structure`` fell back to a synthetic
revenue of 1,000,000 with a 65% cost rate whenever no revenue column was found, and
the route answered success with those made-up figures. Now the route says the revenue
column is missing and returns no figures. Exercised through the real route
(``POST /api/smartbi/whatif/simulate`` behind the JWT middleware) with ``rawData``.
"""
from __future__ import annotations

import time

import jwt
import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import whatif
from smartbi.services.whatif_simulator import MissingRevenueError, WhatIfSimulator, ScenarioInput

PATH = "/api/smartbi/whatif/simulate"
SECRET = "local-whatif-missing-revenue-signing-secret"
FACTORY = "WHATIF-B676"


def _headers(role="finance_manager"):
    claims = {"role": role, "userId": 7, "factoryId": FACTORY, "exp": int(time.time()) + 120}
    return {"Authorization": f"Bearer {jwt.encode(claims, SECRET, algorithm='HS256')}"}


@pytest.fixture
async def client(monkeypatch):
    async def prices(request):
        return request.state.role == "finance_manager"

    monkeypatch.setattr(whatif, "can_view_insight_prices", prices, raising=False)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(whatif.router, prefix="/api/smartbi/whatif")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as c:
        yield c


def _body(rows):
    return {"rawData": rows, "scenarios": [{"name": "s1", "priceChangePct": 10}]}


NO_REVENUE_ROWS = [{"产品": "甲", "产量": 120, "工时": 8}, {"产品": "乙", "产量": 80, "工时": 6}]


def _assert_no_made_up_figures(response):
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is False
    assert body["costStructure"] is None and body["scenarios"] is None
    assert body["sensitivityMatrix"] is None and body["comparisonChart"] is None
    for fake in ("1000000", "1000000.0", "650000", "350000"):
        assert fake not in response.text, fake
    return body


async def test_missing_revenue_column_is_a_clear_error_not_one_million(client):
    response = await client.post(PATH, json=_body(NO_REVENUE_ROWS), headers=_headers())
    body = _assert_no_made_up_figures(response)
    assert "未找到收入列" in body["error"]


async def test_missing_revenue_column_same_answer_without_price_permission(client):
    response = await client.post(PATH, json=_body(NO_REVENUE_ROWS), headers=_headers("warehouse_worker"))
    body = _assert_no_made_up_figures(response)
    assert "未找到收入列" in body["error"]


async def test_revenue_column_summing_to_zero_is_an_error(client):
    rows = [{"产品": "甲", "销售额": 0, "成本": 0}]
    response = await client.post(PATH, json=_body(rows), headers=_headers())
    body = _assert_no_made_up_figures(response)
    assert "收入列「销售额」合计不大于 0" in body["error"]


async def test_positive_control_real_revenue_still_simulates(client):
    rows = [{"产品": "甲", "销售额": 4321.5, "成本": 1200.25}]
    response = await client.post(PATH, json=_body(rows), headers=_headers())
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is True and body["amountsHidden"] is False
    assert body["costStructure"]["totalRevenue"] == 4321.5
    assert body["scenarios"][0]["currentRevenue"] == 4321.5


def test_simulator_raises_instead_of_synthesizing():
    import pandas as pd

    with pytest.raises(MissingRevenueError):
        WhatIfSimulator().simulate(pd.DataFrame(NO_REVENUE_ROWS), [ScenarioInput()])


# ---------------------------------------------------------------------------
# B676-R2 (review P1-b / P2-c): cost and revenue come only from named columns.
# ---------------------------------------------------------------------------

async def test_no_cost_column_is_a_clear_error_not_default_ratios(client):
    """Before R2: revenue 5000 with no cost column gave cost 3750 (0.35+0.25+0.10+0.05)."""
    response = await client.post(PATH, json=_body([{"产品": "甲", "销售额": 5000}]), headers=_headers())
    assert response.status_code == 200, response.text
    body = response.json()
    assert body["success"] is False and body["costStructure"] is None and body["scenarios"] is None
    assert "未找到成本列" in body["error"]
    for fake in ("3750", "0.35", "0.25", "0.75"):
        assert fake not in response.text, fake


async def test_component_columns_give_only_their_own_ratios(client):
    rows = [{"产品": "甲", "销售额": 1000, "原料成本": 300, "人工成本": 200}]
    response = await client.post(PATH, json=_body(rows), headers=_headers())
    body = response.json()
    assert body["success"] is True, body
    structure = body["costStructure"]
    assert structure["totalCost"] == 500 and structure["grossMargin"] == 0.5
    assert structure["ingredientRatio"] == 0.3 and structure["laborRatio"] == 0.2
    assert structure["rentRatio"] is None and "otherRatio" not in structure  # no default 0.10 / 0.05
    assert structure["revenueColumn"] == "销售额" and structure["costColumns"] == ["原料成本", "人工成本"]


async def test_total_cost_column_wins_over_a_component(client):
    rows = [{"产品": "甲", "销售额": 1000, "原料成本": 300, "总成本": 700}]
    body = (await client.post(PATH, json=_body(rows), headers=_headers())).json()
    assert body["costStructure"]["totalCost"] == 700 and body["costStructure"]["costColumns"] == ["总成本"]


@pytest.mark.parametrize("header", ["采购金额", "成本合计", "费用金额"])
async def test_cost_like_amount_column_is_never_revenue(client, header):
    rows = [{"产品": "甲", header: 800, "成本": 100}]
    body = (await client.post(PATH, json=_body(rows), headers=_headers())).json()
    assert body["success"] is False and "未找到收入列" in body["error"]


async def test_generic_amount_column_is_used_and_named(client):
    rows = [{"产品": "甲", "金额": 900, "成本": 300}]
    body = (await client.post(PATH, json=_body(rows), headers=_headers())).json()
    assert body["success"] is True
    assert body["costStructure"]["revenueColumn"] == "金额" and body["costStructure"]["totalRevenue"] == 900


def test_short_header_is_not_matched_backwards():
    """Before R2 a header "a" matched keyword "sales" ("a" in "sales")."""
    import pandas as pd

    with pytest.raises(MissingRevenueError):
        WhatIfSimulator().simulate(pd.DataFrame([{"a": 500, "成本": 100}]), [ScenarioInput()])


async def test_column_names_are_masked_without_price_permission(client):
    rows = [{"产品": "甲", "销售额": 1000, "原料成本": 300}]
    response = await client.post(PATH, json=_body(rows), headers=_headers("warehouse_worker"))
    body = response.json()
    assert body["amountsHidden"] is True and all(v is None for v in body["costStructure"].values())
    assert "1000" not in response.text and "300" not in response.text


# ---------------------------------------------------------------------------
# B676-R3 (review P2-f / P2-h)
# ---------------------------------------------------------------------------

ROWS = [{"产品": "甲", "销售额": 1000, "成本": 400}]


async def test_default_elasticity_is_returned_as_an_assumption(client):
    body = (await client.post(PATH, json=_body(ROWS), headers=_headers())).json()
    assert body["success"] is True
    assumption, = body["assumptions"]
    assert assumption["field"] == "elasticity" and assumption["value"] == -1.2
    assert assumption["assumed"] is True and assumption["source"] == "default"
    assert "系统默认假设" in assumption["text"] and "不是从上传数据算出的" in assumption["text"]


async def test_requested_elasticity_is_labelled_as_from_the_request(client):
    body = (await client.post(PATH, json={**_body(ROWS), "elasticity": -0.8}, headers=_headers())).json()
    assumption, = body["assumptions"]
    assert assumption["value"] == -0.8 and assumption["source"] == "request" and assumption["assumed"] is True


async def test_assumption_is_shown_without_price_permission_and_carries_no_amount(client):
    response = await client.post(PATH, json=_body(ROWS), headers=_headers("warehouse_worker"))
    body = response.json()
    assert body["amountsHidden"] is True and body["assumptions"][0]["source"] == "default"
    assert "1000" not in response.text and "400" not in response.text


async def test_english_words_match_whole_words_only(client):
    """'rent' must not hit 'Current' / 'parent'; 'Current Sales' is revenue, not excluded."""
    rows = [{"Current Sales": 1000, "Total Cost": 400, "current_flag": 7, "parent_id": 3}]
    body = (await client.post(PATH, json=_body(rows), headers=_headers())).json()
    assert body["success"] is True, body
    structure = body["costStructure"]
    assert structure["revenueColumn"] == "Current Sales" and structure["totalRevenue"] == 1000
    assert structure["costColumns"] == ["Total Cost"] and structure["rentRatio"] is None


async def test_english_rent_column_still_counts(client):
    rows = [{"Revenue": 1000, "Rent": 100, "Labor Cost": 200}]
    body = (await client.post(PATH, json=_body(rows), headers=_headers())).json()
    structure = body["costStructure"]
    assert structure["rentRatio"] == 0.1 and structure["laborRatio"] == 0.2 and structure["totalCost"] == 300


def test_camel_case_header_is_split():
    import pandas as pd

    result = WhatIfSimulator().simulate(pd.DataFrame([{"currentSales": 500, "totalCost": 100}]), [ScenarioInput()])
    assert result["costStructure"]["revenueColumn"] == "currentSales"
