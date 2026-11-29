# -*- coding: utf-8 -*-
"""READ matcher catalog and the OPERATE tab's compatibility filter."""
from __future__ import annotations

import pytest
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from ai import api
from ai.db import IntentSnapshot, _is_write_row, filter_operate_candidates
from ai.dto import IntentMatchResultDto


def _row(code, sensitivity="LOW", perm=None):
    return {
        "intent_code": code,
        "sensitivity_level": sensitivity,
        "required_permission": perm,
    }


ROWS = [
    _row("SALES_QUERY"),                                        # 读
    _row("REPORT_ANALYZE", sensitivity="MEDIUM"),               # 读 (业务分析)
    _row("BATCH_DELETE", sensitivity="HIGH"),                   # 写 (sensitivity)
    _row("STOCK_IN", perm="inventory:write"),                   # 写 (权限码)
    _row("FIN_APPROVE", sensitivity="CRITICAL", perm="finance:read_write"),  # 写 (双标)
    _row("PRICE_VIEW", perm="finance:read"),                    # 读 (read 码不算写)
]


class TestIsWriteRow:
    def test_sensitivity_high_critical_are_write(self):
        assert _is_write_row(_row("x", sensitivity="HIGH"))
        assert _is_write_row(_row("x", sensitivity="CRITICAL"))
        assert not _is_write_row(_row("x", sensitivity="LOW"))
        assert not _is_write_row(_row("x", sensitivity="MEDIUM"))

    def test_permission_action_segment(self):
        assert _is_write_row(_row("x", perm="inventory:write"))
        assert _is_write_row(_row("x", perm="restaurant:read_write"))
        assert not _is_write_row(_row("x", perm="finance:read"))
        assert not _is_write_row(_row("x", perm=None))
        assert not _is_write_row(_row("x", perm="malformed_no_colon"))


class TestFilterByMode:
    def test_operate_mode_without_permissions_no_filter(self):
        # userPermissions=None → Java 未传权限集, 不过滤 (执行期兜底)
        assert filter_operate_candidates(ROWS, None) is ROWS

    def test_operate_mode_filters_unpermitted_write_intents(self):
        out = filter_operate_candidates(ROWS, ["inventory:write"])
        codes = [r["intent_code"] for r in out]
        # STOCK_IN 保留 (有权限); FIN_APPROVE 剔除 (finance:read_write 不在集);
        # BATCH_DELETE 保留 — 写意图但无 required_permission 码 (兼容期未回填),
        # 不能凭空拒 (执行期 Java WriteGuard/RBAC 兜底)。
        assert codes == ["SALES_QUERY", "REPORT_ANALYZE", "BATCH_DELETE",
                         "STOCK_IN", "PRICE_VIEW"]

    def test_operate_mode_empty_permission_set_drops_coded_writes(self):
        out = filter_operate_candidates(ROWS, [])
        codes = [r["intent_code"] for r in out]
        assert "STOCK_IN" not in codes
        assert "FIN_APPROVE" not in codes
        assert "BATCH_DELETE" in codes  # 无码写意图保留

    def test_fail_open_on_garbage_rows(self):
        garbage = [None, 42, {"intent_code": "ok"}]
        out = filter_operate_candidates(garbage, [])  # type: ignore[arg-type]
        assert out == garbage  # 异常 → fail-open 原样返回


class TestCommaAnyOfSemantics:
    """P1-M: required_permission 逗号分隔 = any-of (与 Java 门对齐)。"""

    def test_comma_list_any_segment_write_marks_write(self):
        assert _is_write_row(_row("x", perm="sales:read_write, finance:read_write"))
        assert not _is_write_row(_row("x", perm="sales:read, finance:read"))

    def test_operate_any_of_match_keeps_row(self):
        rows = [_row("CUST_DEL", sensitivity="HIGH",
                     perm="sales:read_write, finance:read_write")]
        out = filter_operate_candidates(rows, ["finance:read_write"])
        assert [r["intent_code"] for r in out] == ["CUST_DEL"]

    def test_operate_no_match_drops_row(self):
        rows = [_row("CUST_DEL", sensitivity="HIGH",
                     perm="sales:read_write, finance:read_write")]
        out = filter_operate_candidates(rows, ["inventory:write"])
        assert out == []


_INVENTORY = "REPORT_INVENTORY"
_RECEIPT = "WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS"
_WRITE = "MATERIAL_BATCH_CREATE"
_INVENTORY_KEY = f"inventory:1:{_INVENTORY}:report_inventory"
_RECEIPT_KEY = f"receipt:1:{_RECEIPT}:finished_goods_receipt_status"
_WRITE_KEY = f"write:1:{_WRITE}:material_batch_create"
_READ_ROWS = [
    dict(_row(_INVENTORY, perm="finance:read_write"), id="inventory", tool_name="report_inventory"),
    dict(_row(_RECEIPT, perm="warehouse:read_write"), id="receipt", tool_name="finished_goods_receipt_status"),
    dict(_row(_WRITE, perm="inventory:write"), id="write", tool_name="material_batch_create"),
    dict(_row("CUSTOM_UNRESOLVED", perm="inventory:read"), id="unknown", tool_name="unregistered_tool"),
]


@pytest.mark.parametrize("mode,modes,allowed_reads,expected_reads,expected_writes", [
    pytest.param("read", {_INVENTORY_KEY: "READ", _RECEIPT_KEY: "READ", _WRITE_KEY: "WRITE"},
                 None, [_INVENTORY, _RECEIPT], [_WRITE], id="first-read-excludes-write-and-unknown"),
    pytest.param("READ", {_INVENTORY_KEY: "READ", _RECEIPT_KEY: "READ", _WRITE_KEY: "WRITE"},
                 [_RECEIPT, _WRITE, "CUSTOM_UNRESOLVED"], [_RECEIPT], None,
                 id="read-retry-intersects-registration-and-authorization"),
    pytest.param("READ", {_RECEIPT_KEY: "READ", _WRITE_KEY: "WRITE"},
                 None, [_RECEIPT], [_WRITE], id="missing-inventory-effect"),
    pytest.param("READ", {f"inventory:0:{_INVENTORY}:report_inventory": "READ",
                          f"receipt:1:{_RECEIPT}:other_tool": "READ"},
                 None, [], [], id="stale-revision-and-binding"),
    pytest.param("READ", None, None, [], [], id="older-java-without-projection"),
    pytest.param(None, None, None, [_INVENTORY, _RECEIPT, _WRITE, "CUSTOM_UNRESOLVED"], None,
                 id="legacy-no-mode"),
])
def test_match_http_catalog(monkeypatch, mode, modes, allowed_reads, expected_reads, expected_writes):
    rows = [dict(row, config_version=1, business_type="FACTORY", is_active=True) for row in _READ_ROWS]
    monkeypatch.setattr(api, "get_current_snapshot", lambda: IntentSnapshot(rows=rows))
    received = []

    class CandidateSink:
        async def match(self, **kwargs):
            received.append(kwargs)
            return IntentMatchResultDto(matchMethod="NONE", confidence=0.0)

    app = FastAPI()
    app.include_router(api.router)
    app.state.ai_orchestrator = CandidateSink()

    @app.middleware("http")
    async def internal_request(request: Request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = "F006"
        return await call_next(request)

    allowed_field = allowed_reads if allowed_reads is not None else ([] if mode else None)
    response = TestClient(app).post("/api/ai/intent/match", json={
        "factoryId": "F006", "businessType": "FACTORY", "userId": "7", "role": "warehouse_manager",
        "mode": mode, "query": "查看库存和成品入库状态", "readCandidateModes": modes,
        "userPermissions": [], "allowedReadIntentCodes": allowed_field,
        **({"requireDecision": True, "uploadSource": {"uploadId": 123}} if allowed_reads is not None else {}),
    })
    assert response.status_code == 200, response.text
    assert len(received) == 1
    assert [r["intent_code"] for r in received[0]["visible_intents"]] == expected_reads
    if allowed_reads is not None:
        assert received[0]["require_decision"] is True
        assert "upload_candidate" not in received[0]
        assert response.json()["data"]["timingMs"]["authorizedReadOptions"] == 1
    if expected_writes is None:
        assert "write_options" not in received[0]
    else:
        assert all(not _is_write_row(row) for row in received[0]["visible_intents"])
        assert list(received[0]["write_options"]) == expected_writes
        assert response.json()["data"]["decisionTrace"]["readEligibility"] == {
            "before": len(rows), "after": len(expected_reads),
        }
