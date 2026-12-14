from unittest.mock import AsyncMock

import pytest

from smartbi.api import analysis_cache, chart_insight
from tests.test_smartbi_analysis_cache_auth import (
    FEEDBACK,
    OWN_UPLOAD,
    PROJECTION,
    db,  # noqa: F401 - pytest fixture dependency
    projection_auth,
    projection_client,  # noqa: F401 - pytest fixture
)


@pytest.mark.parametrize("first_visible", [True, False], ids=["priced-first", "price-hidden-first"])
async def test_feedback_revokes_each_price_tier_in_the_persisted_projection(
    projection_client, monkeypatch, first_visible,
):
    price_access = AsyncMock()

    async def grant(request, spec):
        if spec == "SALES_OR_FINANCE":
            return True
        assert spec == "UPLOAD"
        return await price_access(request)

    monkeypatch.setattr("smartbi.services.insight_price_visibility.can_view_insight_prices_for_spec", grant)
    # Model a Redis cache miss. A successful feedback response and revoked read
    # must then come from the durable upload projection.
    monkeypatch.setattr(chart_insight, "invalidate", AsyncMock(return_value=False))
    monkeypatch.setattr(analysis_cache, "is_revoked", AsyncMock(return_value=False))

    auth = projection_auth()
    entries = {
        True: (f"{'a' * 64}.{'1' * 32}", "营业额 12 元"),
        False: (f"{'b' * 64}.{'2' * 32}", "订单 7 笔"),
    }

    async def read(visible):
        price_access.return_value = visible
        response = await projection_client.get(PROJECTION, headers=auth)
        assert response.status_code == 200
        result = response.json()
        assert result["cached"] is True
        assert result.get("amountsHidden", False) is (not visible)
        return result

    for visible, (token, text) in entries.items():
        price_access.return_value = visible
        response = await projection_client.post(PROJECTION, headers=auth, json={
            "aiAnalysis": text, "aiCacheToken": token, "structuredAI": {"summary": text},
        })
        assert response.status_code == 200 and response.json()["success"]

    for visible, (token, text) in entries.items():
        result = await read(visible)
        assert (result["aiCacheToken"], result["aiAnalysis"], result["_partial"]) == (token, text, False)

    for visible in (first_visible, not first_visible):
        token, _ = entries[visible]
        price_access.return_value = visible
        response = await projection_client.post(FEEDBACK, headers=auth, json={
            "cache_token": token, "upload_id": OWN_UPLOAD,
        })
        assert response.status_code == 200, response.text
        result = await read(visible)
        assert result["aiCacheToken"] is None and result["aiAnalysis"] is None
        assert result["structuredAI"] is None and result["_partial"] is True

        if visible == first_visible:
            other_token, other_text = entries[not visible]
            other = await read(not visible)
            assert (other["aiCacheToken"], other["aiAnalysis"], other["_partial"]) == (other_token, other_text, False)

    for visible in entries:
        assert (await read(visible))["aiCacheToken"] is None
