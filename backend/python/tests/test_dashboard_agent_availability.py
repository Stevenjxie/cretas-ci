"""Exercise the production ASGI routes without calling Gold or an LLM."""

from unittest.mock import AsyncMock

import pytest
from httpx import ASGITransport, AsyncClient

import main
from smartbi.agent import api


@pytest.mark.asyncio
@pytest.mark.parametrize("suffix", ["", "/stream"])
async def test_dashboard_custom_agent_switch(monkeypatch, suffix):
    monkeypatch.setenv("INTERNAL_API_SECRET", "qa-insights-test-secret")
    pool = AsyncMock(side_effect=AssertionError("request must stop before accessing Gold"))
    monkeypatch.setattr(api, "get_pg_pool", pool)
    headers = {"X-Internal-Secret": "qa-insights-test-secret", "X-Factory-Id": "F006"}
    path = "/api/smartbi/insights/custom" + suffix
    dates = {"start_date": "2026-11-03", "end_date": "2026-11-01"}
    async with AsyncClient(transport=ASGITransport(app=main.app), base_url="http://test") as client:
        valid_dates = {**dates, "end_date": "2026-11-03"}
        monkeypatch.delenv("SMARTBI_AGENT_LAYER_ENABLED", raising=False)
        for disabled_flag in (None, "false", "yes", "1", " true "):
            if disabled_flag is not None:
                monkeypatch.setenv("SMARTBI_AGENT_LAYER_ENABLED", disabled_flag)
            disabled = await client.get(path, params=valid_dates, headers=headers)
            assert disabled.status_code == 503, disabled_flag
            assert disabled.json()["message"] == "Dashboard insights are disabled"

        monkeypatch.setenv("SMARTBI_AGENT_LAYER_ENABLED", "TRUE")
        enabled = await client.get(path, params=dates, headers=headers)
        assert enabled.status_code == 400
        assert enabled.json()["message"] == "start_date > end_date"
    pool.assert_not_awaited()
