"""LSMDEMO-SALES-TREND-1203: an empty Gold finance-summary must not be cached.

Nothing calls GoldReadCache.invalidate() when Gold is (re)filled, so a cached empty summary kept the
one-year executive-dashboard range empty for up to 6h after LSMDEMO's Gold backfill (read-only prod
reading 2026-12-03: cache row for 2025-12-03..2026-12-03 total_revenue 0, created 14:46, while agg_daily
held 270 rows / 141,002.46 for that range). Java treats an empty summary as "Gold has no data" and drops
the sales trend, KPIs and insights.
"""
from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest

from smartbi.api import gold_reads


class _FakeCache:
    def __init__(self):
        self.puts = []

    async def get(self, fid, key):
        return None

    async def put(self, fid, key, payload):
        self.puts.append((fid, key, payload))


def _run(monkeypatch, summary: dict, role: str = "factory_super_admin"):
    cache = _FakeCache()

    async def _pool():
        return object()

    async def _summary(pool, fid, rng, top_n_stores):
        return dict(summary)

    monkeypatch.setattr(gold_reads, "_resolve_tenant", lambda fid: "LSMDEMO")
    monkeypatch.setattr(gold_reads, "get_pg_pool", _pool)
    monkeypatch.setattr(gold_reads, "_get_cache", lambda pool: cache)
    monkeypatch.setattr(gold_reads, "finance_summary", _summary)
    monkeypatch.setattr(gold_reads, "platform_reader", lambda request: None)
    request = SimpleNamespace(state=SimpleNamespace(role=role))
    out = asyncio.run(gold_reads.get_finance_summary(
        request, start_date="2025-12-03", end_date="2026-12-03", factory_id="LSMDEMO", top_n_stores=100))
    return out, cache


def test_empty_range_is_returned_but_not_cached(monkeypatch):
    out, cache = _run(monkeypatch, {"total_revenue": 0.0, "bill_count": 0, "store_count": 0, "top_stores": []})
    assert out["bill_count"] == 0
    assert cache.puts == [], "an empty Gold summary must not be cached (it would hide a later backfill)"


@pytest.mark.parametrize("role", ["factory_super_admin", "warehouse_manager"])
def test_non_empty_range_is_still_cached(monkeypatch, role):
    # Positive control: the cache still works for real data, also when the RBAC strip nulls the money.
    out, cache = _run(monkeypatch, {"total_revenue": 141002.46, "bill_count": 810, "store_count": 3,
                                    "top_stores": []}, role=role)
    assert out["bill_count"] == 810
    assert len(cache.puts) == 1


def test_payload_without_bill_count_is_not_judged_empty(monkeypatch):
    # Boundary: only a summary that reports bill_count == 0 is "empty". A payload without bill_count (e.g. the
    # price-projection fixtures) keeps the old caching behaviour.
    out, cache = _run(monkeypatch, {"grandTotal": 98765, "orderCount": 45})
    assert out["grandTotal"] == 98765
    assert len(cache.puts) == 1
