"""READ keeps write actions out of execution candidates while conveying the model's decision."""
import asyncio
import json
from types import SimpleNamespace

import pytest

from ai import api, registry
from ai.config import AIConfig
from ai.dto import IntentMatchRequest
from ai.matcher.decision import DecisionMatcher
from ai.orchestrator import Orchestrator


class EmptyRetriever:
    async def match(self, *args, **kwargs):
        return []


READ_CODE = "MATERIAL_BATCH_QUERY"
WRITE_CODES = ("WORK_PROCESS_TASK_COMPLETE", "MATERIAL_BATCH_CREATE", "PROCUREMENT_ORDER_CREATE")
ROWS = [
    {"id": str(index), "intent_code": code, "intent_name": code, "business_type": "FACTORY",
     "required_permission": "inventory:read_write" if code in WRITE_CODES else "inventory:read"}
    for index, code in enumerate((READ_CODE, *WRITE_CODES), start=1)
]


@pytest.mark.parametrize("merged", [False, True])
@pytest.mark.parametrize("question,purpose,model_code,expected", [
    ("给今天的生产批次报工", "WRITE_REQUEST", WRITE_CODES[0], WRITE_CODES[0]),
    ("把这批牛肉入库", "WRITE_REQUEST", WRITE_CODES[1], WRITE_CODES[1]),
    ("牛肉售价改成 100 元", "WRITE_REQUEST", "UNLISTED_PRICE_CHANGE", None),
    ("新建一张采购订单", "WRITE_REQUEST", WRITE_CODES[2], WRITE_CODES[2]),
    ("把刚才那条改一下", "WRITE_REQUEST", None, None),
    ("查询牛肉原料批次", "CURRENT", None, READ_CODE),
])
def test_read_mode_match_wire(monkeypatch, merged, question, purpose, model_code, expected):
    matcher = DecisionMatcher()
    model_calls = []

    async def model_fixture(payload, content_validator=None):
        system = payload["messages"][0]["content"]
        assert question in payload["messages"][-1]["content"]
        model_calls.append(system)
        if "write_intent_code" in system:
            assert all(code in system for code in WRITE_CODES)
            result = {"purpose": purpose}
            if purpose == "WRITE_REQUEST":
                result["write_intent_code"] = model_code
            if merged:
                result.update(dialogue_act="NEW_TASK", candidates=[READ_CODE], target=READ_CODE,
                              confidence=0.95, clarify_probability=0.1)
        else:
            # The ordinary shortlist must only see the read catalog.
            assert READ_CODE in system
            assert all(code not in system for code in WRITE_CODES)
            result = {"candidates": [READ_CODE]}
        content = json.dumps(result)
        assert content_validator(content) is None
        return {"choices": [{"message": {"content": content}}]}

    async def choose(query, role, options, history, **kwargs):
        assert [row["intent_code"] for row in options] == [READ_CODE]
        return {READ_CODE: 0.96}

    monkeypatch.setattr(matcher, "_call", model_fixture)
    monkeypatch.setattr(matcher, "choose", choose)
    monkeypatch.setattr(api, "get_current_snapshot", lambda: SimpleNamespace(rows=ROWS))
    monkeypatch.setattr(registry, "get_registry", lambda: registry.RegistrySnapshot(available=False))
    config = AIConfig(decision_business_types="FACTORY", decision_merged=merged,
                      decision_special_options=True, decision_fallback="legacy", domain_scope_enabled=False)
    empty = EmptyRetriever()
    orchestrator = Orchestrator(empty, empty, empty, decision_matcher=matcher, config=config)
    monkeypatch.setattr(api, "_get_orchestrator", lambda request: orchestrator)
    request = SimpleNamespace(state=SimpleNamespace(auth_method="internal", factory_id="F006"))
    body = IntentMatchRequest(query=question, factoryId="F006", businessType="FACTORY",
                              userId="1707", role="factory_super_admin", mode="READ")

    response = asyncio.run(api.match_intent(request, body))
    assert response["success"]
    data = response["data"]
    assert len(model_calls) == (1 if merged else 2)
    if purpose == "WRITE_REQUEST":
        assert data["readOnlyWriteRequest"] == {"intentCode": expected}
        assert data["bestMatch"] is None
        assert data["topCandidates"] == []
    else:
        assert data.get("readOnlyWriteRequest") is None
        assert data["bestMatch"]["intentCode"] == READ_CODE


# B786: 打卡在库里没有写级权限码 (目录原样: 无权限码、敏感级别不高), 旧口径判读。改成跟工具声明走 (clock_in 声明 WRITE) 以后,
# 咨询 tab 里它不再是可执行候选 —— 必须同时进「这要去操作 tab 办」的清单, 否则「帮我打卡」会落到最近的读 (查考勤) 上执行。
CLOCK_ROWS = [
    {"id": "1", "intent_code": "ATTENDANCE_TODAY", "intent_name": "今日考勤", "business_type": "FACTORY",
     "intent_category": "HR", "sensitivity_level": "LOW", "tool_name": "attendance_today", "required_permission": None},
    {"id": "2", "intent_code": "CLOCK_IN", "intent_name": "上班打卡", "business_type": "FACTORY",
     "intent_category": "HR", "sensitivity_level": "LOW", "tool_name": "clock_in", "required_permission": None},
]


@pytest.mark.parametrize("question,purpose,expected_write,expected_read", [
    ("帮我打卡", "WRITE_REQUEST", "CLOCK_IN", None),
    ("今天谁没打卡", "CURRENT", None, "ATTENDANCE_TODAY"),   # 阴性对照: 查考勤照旧执行
])
def test_read_mode_sends_a_tool_declared_write_to_the_work_tab(monkeypatch, question, purpose, expected_write,
                                                               expected_read):
    matcher = DecisionMatcher()
    seen = {"write_catalog": 0, "read_catalog": 0}

    async def model_fixture(payload, content_validator=None):
        system = payload["messages"][0]["content"]
        if "write_intent_code" in system:
            assert "CLOCK_IN" in system          # 打卡在「要去操作 tab」的清单里
            seen["write_catalog"] += 1
            result = {"purpose": purpose}
            if purpose == "WRITE_REQUEST":
                result["write_intent_code"] = "CLOCK_IN"
        else:
            assert "ATTENDANCE_TODAY" in system and "CLOCK_IN" not in system   # 可执行候选里只有读
            seen["read_catalog"] += 1
            result = {"candidates": ["ATTENDANCE_TODAY"]}
        content = json.dumps(result)
        assert content_validator(content) is None
        return {"choices": [{"message": {"content": content}}]}

    async def choose(query, role, options, history, **kwargs):
        assert [row["intent_code"] for row in options] == ["ATTENDANCE_TODAY"]
        return {"ATTENDANCE_TODAY": 0.96}

    monkeypatch.setattr(matcher, "_call", model_fixture)
    monkeypatch.setattr(matcher, "choose", choose)
    monkeypatch.setattr(api, "get_current_snapshot", lambda: SimpleNamespace(rows=CLOCK_ROWS))
    monkeypatch.setattr(registry, "get_registry", lambda: registry.RegistrySnapshot(available=False))
    config = AIConfig(decision_business_types="FACTORY", decision_merged=False,
                      decision_special_options=True, decision_fallback="legacy", domain_scope_enabled=False)
    empty = EmptyRetriever()
    orchestrator = Orchestrator(empty, empty, empty, decision_matcher=matcher, config=config)
    monkeypatch.setattr(api, "_get_orchestrator", lambda request: orchestrator)
    request = SimpleNamespace(state=SimpleNamespace(auth_method="internal", factory_id="F006"))
    body = IntentMatchRequest(query=question, factoryId="F006", businessType="FACTORY",
                              userId="1707", role="operator", mode="READ")

    data = asyncio.run(api.match_intent(request, body))["data"]
    assert seen["write_catalog"] == 1
    if expected_write:
        assert data["readOnlyWriteRequest"] == {"intentCode": expected_write}
        assert data["bestMatch"] is None and data["topCandidates"] == []   # 没有去跑查考勤
    else:
        assert data.get("readOnlyWriteRequest") is None
        assert data["bestMatch"]["intentCode"] == expected_read
