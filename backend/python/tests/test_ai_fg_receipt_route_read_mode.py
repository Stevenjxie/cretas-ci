"""FG-RECEIPT-ROUTE-1203: 咨询 tab (READ) 问「成品入库状态」得 NO_MATCH。

根因: ``_is_write_row`` 按权限码判写, WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS 只登记了
``warehouse:read_write``, 被当成写意图, READ 模式下 ``filter_rows_by_rw_mode`` 在进决策模型前就把它剔掉。
修法: intent_category == QUERY 且非 HIGH/CRITICAL 判读; 其它判定不变; 执行期权限闸 (Java) 不动。

行取值 = 生产 ai_intent_configs 只读读数 (诊断 fg-receipt-route-trace.md 第 3 节, V20261127_91 / V20261119_88)。
SENSITIVE_QUERY_SAMPLE 是构造行 (高敏 QUERY + 写级码), 用来钉住「高敏仍判写」这一条排除。
"""
import asyncio
from types import SimpleNamespace

import pytest

from ai import api as ai_api
from ai.db import _is_write_row, filter_rows_by_rw_mode
from ai.dto import IntentMatchRequest

FG = "WAREHOUSE_FINISHED_GOODS_RECEIPT_STATUS"


def _row(code, name, category, sensitivity, perm, tool):
    return {"id": code, "intent_code": code, "intent_name": name, "intent_category": category,
            "sensitivity_level": sensitivity, "required_permission": perm, "tool_name": tool,
            "business_type": "FACTORY", "factory_id": None, "is_active": True, "deleted_at": None,
            "keywords": [], "priority": 90, "description": name}


FG_ROW = _row(FG, "查询成品入库单状态", "QUERY", "LOW", "warehouse:read_write", "finished_goods_receipt_status")
CATALOG_SEARCH = _row("MATERIAL_CATALOG_SEARCH", "按名称或料号查询物料档案", "QUERY", "LOW", None,
                      "material_catalog_search")
# 真写意图: 权限码与 V20261119_88 登记一致; 敏感级别取 LOW, 让判写只能靠权限码那一条
FREE_GIFT_INBOUND = _row("FREE_GIFT_INBOUND", "赠品入库", "DATA_OPERATION", "LOW", "warehouse:read_write",
                         "free_gift_inbound")
SENSITIVE_QUERY = _row("SENSITIVE_QUERY_SAMPLE", "高敏查询样本", "QUERY", "HIGH", "warehouse:read_write",
                       "sensitive_query_sample")
ROWS = [FG_ROW, CATALOG_SEARCH, FREE_GIFT_INBOUND, SENSITIVE_QUERY]


def codes(rows):
    return [r["intent_code"] for r in rows]


# ── a. 真实过滤入口 filter_rows_by_rw_mode ─────────────────────────────────────────────────────────
def test_read_mode_keeps_read_only_query_with_read_write_permission_code():
    kept = codes(filter_rows_by_rw_mode(ROWS, "READ", None))
    assert kept == [FG, "MATERIAL_CATALOG_SEARCH"]


def test_read_mode_still_drops_high_sensitivity_query():
    # 高敏排除: QUERY 但 HIGH/CRITICAL 仍判写, READ 剔除
    assert "SENSITIVE_QUERY_SAMPLE" not in codes(filter_rows_by_rw_mode(ROWS, "READ", None))
    crit = dict(SENSITIVE_QUERY, intent_code="CRIT_QUERY_SAMPLE", sensitivity_level="critical")
    assert codes(filter_rows_by_rw_mode([crit, CATALOG_SEARCH], "READ", None)) == ["MATERIAL_CATALOG_SEARCH"]


def test_operate_mode_unchanged_for_write_rows():
    # 持码: 全部保留 (与改动前相同)
    assert codes(filter_rows_by_rw_mode(ROWS, "OPERATE", ["warehouse:read_write"])) == codes(ROWS)
    # 不持码: 真写意图与高敏查询照旧剔除 (与改动前相同)。
    # 目标意图现在是读, 识别层不再因缺码剔除, 交 Java 执行期权限闸显式拒绝 (那里仍要 warehouse:read_write)。
    assert codes(filter_rows_by_rw_mode(ROWS, "OPERATE", ["warehouse:read"])) == [FG, "MATERIAL_CATALOG_SEARCH"]
    assert filter_rows_by_rw_mode(ROWS, None, None) == ROWS


# ── b. 阴性对照: 真写意图在 READ 仍被剔除 ──────────────────────────────────────────────────────────
def test_genuine_write_intent_still_filtered_in_read_mode():
    assert _is_write_row(FREE_GIFT_INBOUND) is True
    assert "FREE_GIFT_INBOUND" not in codes(filter_rows_by_rw_mode(ROWS, "READ", None))
    # 同一权限码, 只差 intent_category: 证明放行靠的是 QUERY 类别, 不是权限码被放宽
    assert _is_write_row(dict(FG_ROW, intent_category="DATA_OPERATION")) is True
    assert _is_write_row(FG_ROW) is False


# ── c. 决策模型候选的真实构造者 ai.api._do_match ────────────────────────────────────────────────────
class CapturingOrchestrator:
    """只替换 orchestrator.match: 记下 _do_match 交给决策层的 visible_intents 与 write_options。"""

    def __init__(self):
        self.calls = []

    async def match(self, **kw):
        self.calls.append(kw)
        return SimpleNamespace(timingMs={})


def _run_do_match(monkeypatch, mode, perms):
    monkeypatch.setattr(ai_api, "get_current_snapshot", lambda: SimpleNamespace(rows=[dict(r) for r in ROWS]))
    orch = CapturingOrchestrator()
    request = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(ai_orchestrator=orch)))
    body = IntentMatchRequest(query="成品入库状态", factoryId="F006", userId="1309", role="factory_super_admin",
                              businessType="FACTORY", mode=mode, userPermissions=perms)
    asyncio.run(ai_api._do_match(request, body))
    assert len(orch.calls) == 1
    return orch.calls[0]


def test_do_match_read_mode_passes_target_to_decision_candidates(monkeypatch):
    # 阳性对照: 不带 mode 时, 真实 filter_intents_for_request 之后 4 行都在 (仪器没把行丢在别处)
    baseline = _run_do_match(monkeypatch, None, None)
    assert sorted(codes(baseline["visible_intents"])) == sorted(codes(ROWS))

    call = _run_do_match(monkeypatch, "READ", None)
    visible = codes(call["visible_intents"])
    assert FG in visible
    assert "MATERIAL_CATALOG_SEARCH" in visible
    assert "FREE_GIFT_INBOUND" not in visible and "SENSITIVE_QUERY_SAMPLE" not in visible
    # READ 模式写意图转「去操作 tab」的选项清单: 目标不再出现在里面, 真写意图仍在
    assert FG not in call["write_options"]
    assert "FREE_GIFT_INBOUND" in call["write_options"] and "SENSITIVE_QUERY_SAMPLE" in call["write_options"]
