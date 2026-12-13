"""Test fixture for unconfigured Java general amount permissions."""
import pytest


@pytest.fixture
def default_price_grants(monkeypatch):
    from smartbi.services import insight_price_visibility as prices
    original = prices.actor_price_grant

    async def check(factory, user_id, role, spec):
        if spec == "PRICE":
            return bool(factory and user_id and (role or "").lower() in PRICE_VIEW_ROLES)
        return await original(factory, user_id, role, spec)

    monkeypatch.setattr(prices, "actor_price_grant", check)


PRICE_VIEW_ROLES: frozenset[str] = frozenset({
    "factory_super_admin",
    "platform_admin",
    "procurement_manager",
    "finance_manager",
    "sales_manager",
    "dispatcher",
    "production_manager",
    # Backward-compatibility aliases (Java line 246-247 / 276-277)
    "permission_admin",
    "department_admin",
})
