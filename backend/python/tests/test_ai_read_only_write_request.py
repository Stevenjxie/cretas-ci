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
    modes = {f"{row['id']}::{row['intent_code']}:":
             "READ" if row["intent_code"] == READ_CODE else "WRITE" for row in ROWS}
    body = IntentMatchRequest(query=question, factoryId="F006", businessType="FACTORY",
                              userId="1707", role="factory_super_admin", mode="READ",
                              readCandidateModes=modes)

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
