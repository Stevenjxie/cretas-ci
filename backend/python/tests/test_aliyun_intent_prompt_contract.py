import pytest

from ai.matcher.decision import CLARIFY_KEY, NONE_KEY, SPECIAL_OPTIONS, DecisionMatcher
from ai.matcher.fallback_combo import aliyun_intent, build_aliyun_intent_prompt
from common import llm_router


@pytest.mark.asyncio
async def test_replay_builds_the_same_prompt_sent_to_workspace(monkeypatch):
    query = "查本月生产批次"
    candidates = [
        {"intent_code": "PRODUCTION_QUERY", "intent_name": "生产查询", "description": "查询生产批次"}
    ]
    matcher = DecisionMatcher()
    state, choices = build_aliyun_intent_prompt(matcher, query, None, candidates, None)
    assert state.endswith("可能相关的功能：\nPRODUCTION_QUERY：生产查询：查询生产批次")
    assert dict(choices)[NONE_KEY] == (
        f"{SPECIAL_OPTIONS[0]['intent_name']}：{SPECIAL_OPTIONS[0]['description']}"
    )
    assert dict(choices)[CLARIFY_KEY] == (
        f"{SPECIAL_OPTIONS[1]['intent_name']}：{SPECIAL_OPTIONS[1]['description']}"
    )

    async def capture(actual_state, actual_choices, *, name, timeout):
        assert (actual_state, actual_choices) == (state, choices)
        assert name == "intent"
        return {"PRODUCTION_QUERY": 1.0}

    monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", capture)
    assert await aliyun_intent(matcher, query, None, candidates, None) == {"PRODUCTION_QUERY": 1.0}
