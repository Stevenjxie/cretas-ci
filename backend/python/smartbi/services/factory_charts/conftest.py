"""Shared test defaults for factory_charts.

B673 R2: every business ask turn checks the purchase-order permission through
Java (``completeness_calculator._java_user_has_any_permission``).  No Java runs
in tests, so the real call always ends in HTTPException(503) -- but only after
connect attempts to 10010 and 10020 (about 2s each on Windows), which pushed
fixture-replay tests past the 60s gate timeout.  The default here fails the same
way immediately ("cannot verify" -> no order lines read).  Tests that need a
permission answer monkeypatch the function themselves, which overrides this.
Product code is unchanged.
"""
import pytest
from fastapi import HTTPException

from client_requirement import completeness_calculator


@pytest.fixture(autouse=True)
def _java_permission_unreachable_by_default(monkeypatch):
    async def unreachable(_factory_id, _user_id, _codes):
        raise HTTPException(status_code=503, detail="权限校验服务暂不可用, 请稍后重试")

    monkeypatch.setattr(completeness_calculator, "_java_user_has_any_permission", unreachable)
