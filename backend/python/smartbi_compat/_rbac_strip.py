"""Strip money fields and KPI values unless Java confirms the general amount grant.

Idempotent
----------
Re-applying the strip on an already-stripped payload is a no-op (everything
sensitive is already ``None``).

Phase 2A Rule 4 invariant
-------------------------
Sensitive fields become ``None`` (JSON ``null``), never ``0`` or ``""`` — that
preserves the "missing vs. zero" distinction the frontend relies on and stays
out of ``_decimal_to_number``'s territory (see Rule 4 in
``.claude/rules/python-java-port.md``).
"""
from __future__ import annotations

import re
from typing import Any

# 与 Java procurement:purchase_price:view 默认一致；工厂放宽或按人授权暂不同步（只会更严，不会泄露）。
PURCHASE_PRICE_ROLES = frozenset({"procurement_manager", "factory_super_admin", "platform_admin"})


# ──────────────────────────────────────────────────────────────────────────
# Money detection patterns
#
# Two distinct uses:
#   1. As a key-name predicate — match the *key* itself to decide whether
#      the leaf value at that key is monetary (e.g. "totalAmount", "unitPrice").
#   2. As a KPI-card identity predicate — match a card's
#      ``key``/``title``/``label``/``unit`` to decide whether to null the
#      generic ``value`` / ``rawValue`` carriers inside that card.
#
# Conservative pattern: multi-character tokens only.  Single Chinese
# characters like 额 are too ambiguous (账单数 / 客单价 / 总额 all contain
# 额-shaped chars but only some are monetary). Stick to compound tokens.
# ──────────────────────────────────────────────────────────────────────────
_MONEY_PATTERN = re.compile(
    # English (case-insensitive)
    r"price|amount|revenue|profit|sales|income|expense|spending|payment"
    r"|receivable|payable|budget|payroll|salary|wage|cost|gmv|turnover"
    # Chinese — only compounds that unambiguously denote currency / amounts.
    # NOTE: bare 额/价/元 omitted on purpose (too generic — 客单价 / 门店数
    # carry "数/家" units and we don't want to strip them here).
    r"|金额|单价|总价|总额|销售额|采购额|营业额|应收账|应付账|应收|应付"
    r"|收入|支出|成本|利润|营收|预算|毛利|净利|薪资|工资|流水|总营收",
    re.IGNORECASE,
)

# Subkeys we null inside a money KPI card. Conservative: only carriers of
# absolute monetary quantities. ``changeRate`` / ``completionRate`` are
# percentages and stay visible (they convey trend direction without leaking
# the underlying amount).
_KPI_VALUE_SUBKEYS: tuple[str, ...] = (
    "value",
    "rawValue",
    "change",
    "targetValue",
)

# Identity keys we consult to decide whether a dict is a "money KPI card".
_KPI_IDENTITY_KEYS: tuple[str, ...] = (
    "key",
    "title",
    "label",
    "name",
    "metric",
    "metricCode",
    "metricName",
)

# Unit strings that signal a money KPI card regardless of the title — once we
# see ``unit: "元"`` we treat ``value`` / ``rawValue`` as monetary.
_MONEY_UNIT_TOKENS: tuple[str, ...] = ("元", "￥", "¥", "RMB", "万元", "千元")


def _is_money_key(key: Any) -> bool:
    """True when ``key`` is a string that looks like a money-named field."""
    return isinstance(key, str) and bool(_MONEY_PATTERN.search(key))


def _is_money_kpi_card(node: Any) -> bool:
    """Detect a money KPI card.

    A node qualifies when:
      * it is a ``dict`` with **at least one** of the carrier subkeys
        (``value`` / ``rawValue`` / ``change`` / ``targetValue``), **and**
      * either its ``unit`` field contains a money token (元 / ¥ / RMB / …)
        **or** any of the identity keys (``key`` / ``title`` / ``label`` / …)
        contains a money-suggesting substring.
    """
    if not isinstance(node, dict):
        return False
    if not any(k in node for k in _KPI_VALUE_SUBKEYS):
        return False

    unit = node.get("unit")
    if isinstance(unit, str) and any(tok in unit for tok in _MONEY_UNIT_TOKENS):
        return True

    return any(_is_money_key(node.get(k)) for k in _KPI_IDENTITY_KEYS)


def _walk(node: Any) -> None:
    """Depth-first in-place strip.

    Order of operations matters:
      1. If the current dict *is* a money KPI card, null its value carriers
         first — this catches the common ``[{"key":"total_revenue",
         "value":..., "rawValue":...}, ...]`` shape.
      2. Then iterate items. For money-named keys with primitive values, set
         them to ``None`` directly. For money-named keys with container
         values, recurse (nested KPI cards inside, e.g. ``budgetMetrics``).
      3. Non-money keys: recurse into their values regardless.
    """
    if isinstance(node, dict):
        if _is_money_kpi_card(node):
            for sk in _KPI_VALUE_SUBKEYS:
                if sk in node:
                    node[sk] = None

        for k, v in list(node.items()):
            if _is_money_key(k):
                if isinstance(v, (dict, list)):
                    _walk(v)
                else:
                    node[k] = None
            else:
                _walk(v)
        return

    if isinstance(node, list):
        for item in node:
            _walk(item)
        return

    # Leaf (str / int / float / Decimal / None / bool) — nothing to do
    # at this level; the parent dict/list visit nulls money-keyed leaves.


def strip_prices(body: Any) -> Any:
    """Mask the response data in place, before wrapping the response envelope."""
    _walk(body)
    return body


async def strip_for_actor(body: Any, auth) -> Any:
    """Alias routes use verify_jwt_and_factory rather than middleware state."""
    from smartbi.services.insight_price_visibility import actor_price_grant
    if auth.verified_platform_actor:
        return body
    if await actor_price_grant(auth.factory_id, auth.user_id, auth.role, "PRICE") is True:
        return body
    return strip_prices(body)
