"""Authorization contracts for the Python admin routes."""
from __future__ import annotations

import re
import sqlite3
import time
from contextlib import asynccontextmanager, closing
from unittest.mock import AsyncMock, Mock

import jwt
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from auth_middleware import JWTAuthMiddleware
from smartbi.api import llm_usage_admin, rfm
from smartbi_compat.api import config_thresholds

SECRET = "test-only-admin-identity-route-signing-key"
THRESHOLDS = "/api/mobile/smartbi-config/thresholds"
USAGE = "/api/smartbi/admin/llm-usage"
OWN, OTHER = "FACTORY_A", "FACTORY_B"
BODY = {"thresholdType": "SALES", "metricCode": "EDITED"}


def bearer(role, factory, **extra):
    claims = {"userId": 7, "role": role, "exp": int(time.time()) + 3600, **extra}
    if factory is not None:
        claims["factoryId"] = factory
    return {"Authorization": "Bearer " + jwt.encode(claims, SECRET, algorithm="HS256")}


@pytest.fixture
def client(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", "test-only-route-service-identity")
    app = FastAPI()
    app.include_router(config_thresholds.router)
    app.include_router(llm_usage_admin.router, prefix=USAGE)
    app.include_router(rfm.router, prefix="/api/smartbi")
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    return TestClient(app)


class ThresholdStore:
    """Run threshold SQL on a local in-memory store with portable casts."""

    def __init__(self, conn):
        self.conn = conn
        conn.row_factory = sqlite3.Row
        conn.create_function("NOW", 0, lambda: "2026-01-01 00:00:00")
        conn.execute(
            """CREATE TABLE smart_bi_alert_thresholds (
                   id TEXT PRIMARY KEY, threshold_type TEXT, metric_code TEXT,
                   warning_value NUMERIC, critical_value NUMERIC, comparison_operator TEXT,
                   unit TEXT, description TEXT, factory_id TEXT, is_active BOOLEAN,
                   created_at TIMESTAMP, updated_at TIMESTAMP, deleted_at TIMESTAMP
               )"""
        )
        conn.executemany(
            "INSERT INTO smart_bi_alert_thresholds (id, threshold_type, factory_id, is_active) "
            "VALUES (?, ?, ?, true)",
            [("own", "SALES", OWN), ("other", "SALES", OTHER), ("system", "FINANCE", None)],
        )

    @asynccontextmanager
    async def acquire(self):
        yield self

    def _query(self, sql, args):
        portable = re.sub(r"(\$\d+)::text", r"CAST(\1 AS TEXT)", sql)
        return self.conn.execute(portable, {str(i): arg for i, arg in enumerate(args, 1)})

    async def fetch(self, sql, *args):
        return self._query(sql, args).fetchall()

    async def fetchrow(self, sql, *args):
        return self._query(sql, args).fetchone()

    def snapshot(self):
        return [tuple(row) for row in self.conn.execute("SELECT * FROM smart_bi_alert_thresholds ORDER BY id")]


@pytest.fixture
def thresholds(monkeypatch):
    with closing(sqlite3.connect(":memory:", check_same_thread=False, detect_types=sqlite3.PARSE_DECLTYPES)) as conn:
        store = ThresholdStore(conn)
        pool = AsyncMock(return_value=store)
        monkeypatch.setattr(config_thresholds, "_get_pool", pool)
        yield store, pool


IDENTITIES = [
    pytest.param(bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN"), "platform", id="web-platform"),
    pytest.param(bearer("platform_admin", "PLATFORM"), "platform", id="legacy-platform"),
    pytest.param(bearer("factory_super_admin", OWN), "own", id="own-admin"),
    pytest.param(bearer("viewer", OWN), "viewer", id="own-viewer"),
    pytest.param(bearer("factory_super_admin", OTHER), "other", id="other-admin"),
    pytest.param(bearer("platform_admin", None), "no-factory", id="no-factory"),
    pytest.param({}, "anonymous", id="anonymous"),
]


@pytest.mark.parametrize("headers, identity", IDENTITIES)
@pytest.mark.parametrize("method, suffix", [
    ("GET", ""), ("POST", ""), ("PUT", "/own"), ("DELETE", "/own"), ("POST", "/reload"),
])
def test_threshold_authorization_matrix(client, thresholds, headers, identity, method, suffix):
    store, pool = thresholds
    before = store.snapshot()
    options = {"json": BODY} if method in ("POST", "PUT") and suffix != "/reload" else {}
    response = client.request(method, THRESHOLDS + suffix, headers=headers, **options)
    if identity in {"no-factory", "anonymous"} or (identity == "viewer" and method != "GET"):
        assert response.status_code == (401 if identity == "anonymous" else 403)
        pool.assert_not_awaited()
    elif identity == "other" and method in {"PUT", "DELETE"}:
        assert response.status_code == 404
    else:
        assert response.status_code == 200, response.text
        data = response.json()["data"]
        if method == "GET":
            ids = {
                "platform": {"own", "other", "system"},
                "own": {"own", "system"},
                "viewer": {"own", "system"},
                "other": {"other", "system"},
            }
            assert {row["id"] for row in data} == ids[identity]
        elif suffix == "/reload":
            assert data["operationType"] == "RELOAD"
        elif method == "DELETE":
            assert data["affectedCount"] == 1
            assert store.snapshot() != before
            return
        else:
            assert data["data"]["factoryId"] == {"platform": None, "own": OWN, "other": OTHER}[identity]
            assert store.snapshot() != before
            return
    assert store.snapshot() == before


@pytest.mark.parametrize("row_id", ["other", "system", "absent"])
@pytest.mark.parametrize("method", ["PUT", "DELETE"])
def test_threshold_edits_require_row_ownership(client, thresholds, row_id, method):
    store, _ = thresholds
    before = store.snapshot()
    options = {"json": BODY} if method == "PUT" else {}
    response = client.request(method, f"{THRESHOLDS}/{row_id}", headers=bearer("permission_admin", OWN), **options)
    assert response.status_code == 404
    assert response.json()["detail"] == "Threshold not found"
    assert store.snapshot() == before


def test_filtered_thresholds_include_only_visible_rows(client, thresholds):
    response = client.get(THRESHOLDS, headers=bearer("viewer", OWN), params={"type": "SALES"})
    assert response.status_code == 200
    assert [row["id"] for row in response.json()["data"]] == ["own"]


@pytest.mark.parametrize("method, suffix", [("POST", ""), ("PUT", "/own")])
def test_threshold_writes_reject_a_mismatched_factory(client, thresholds, method, suffix):
    store, pool = thresholds
    before = store.snapshot()
    response = client.request(
        method, THRESHOLDS + suffix, headers=bearer("permission_admin", OWN), json={**BODY, "factoryId": OTHER},
    )
    assert response.status_code == 403 and OTHER not in response.text
    pool.assert_not_awaited()
    assert store.snapshot() == before


def test_platform_can_manage_system_thresholds(client, thresholds):
    headers = bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN")
    path = f"{THRESHOLDS}/system"
    updated = client.put(path, headers=headers, json=BODY)
    assert updated.status_code == 200 and updated.json()["data"]["data"]["factoryId"] is None
    assert client.delete(path, headers=headers).status_code == 200
    response = client.get(THRESHOLDS, headers=headers)
    assert {row["id"] for row in response.json()["data"]} == {"own", "other"}


@pytest.mark.parametrize("headers, identity", [
    *IDENTITIES,
    pytest.param(bearer("platform_admin", OWN), "own", id="factory-role-alias"),
    pytest.param(bearer("factory_super_admin", "PLATFORM"), "own", id="platform-tenant-without-role"),
    pytest.param(bearer("auditor", "PLATFORM", actorType="PLATFORM_ADMIN"), "own", id="platform-auditor"),
    pytest.param({"X-Internal-Secret": "test-only-route-service-identity"}, "internal", id="service"),
])
@pytest.mark.parametrize("suffix", [
    "/summary", "/by-model", "/by-caller", "/recent", "/hourly",
    "/by-factory", "/by-factory-model", "/by-provider-account",
])
def test_usage_authorization_matrix(client, monkeypatch, headers, identity, suffix):
    fetch = AsyncMock(return_value=[])
    monkeypatch.setattr(llm_usage_admin, "_fetch", fetch)
    response = client.get(USAGE + suffix, headers=headers)
    if identity == "platform":
        assert response.status_code == 200
        assert fetch.await_count == (2 if suffix == "/summary" else 1)
    else:
        assert response.status_code == (401 if identity == "anonymous" else 403)
        fetch.assert_not_awaited()


def test_rfm_keeps_factory_bound_roles_local(client, monkeypatch):
    monkeypatch.setattr(
        "smartbi.services.insight_price_visibility.can_view_insight_prices", AsyncMock(return_value=False),
    )
    monkeypatch.setattr(rfm, "_get_db_connection", object)
    compute = Mock(side_effect=lambda conn, factory: {"factory": factory})
    monkeypatch.setattr(rfm, "_compute_rfm_from_db", compute)
    path = "/api/smartbi/rfm-analysis"

    factory_headers = bearer("platform_admin", OWN)
    own = client.get(path, headers=factory_headers)
    assert own.status_code == 200 and own.json()["factory"] == OWN
    denied = client.get(path, headers=factory_headers, params={"factoryId": OTHER})
    assert denied.status_code == 403 and OTHER not in denied.text
    assert compute.call_count == 1

    platform_headers = bearer("super_admin", "PLATFORM", actorType="PLATFORM_ADMIN")
    result = client.get(path, headers=platform_headers, params={"factoryId": OTHER})
    assert result.status_code == 200 and result.json() == {"factory": OTHER}
