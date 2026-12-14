"""LUNA-TIMEOUT-ENV-1214 (第 7 项): Luna 单次上限可用环境变量 AI_DECISION_LUNA_TIMEOUT_S 调, 不配就是原来的 3 秒。

47 生产 12-14: Luna 本身变慢 (22 点 ok 18 / 超时 15), 直连 15 秒预算的三次是 2183 / 444 / 878 ms, 是抖动不是断线。
原来的上限写死 min(3.0, timeout_s/2), 要试别的值只能改代码。

三层: ① 取值规则 (含坏值); ② 两个真实调用点 (选意图 _choose_native、判先问 ask_probability) 传出去的超时;
③ 真路由那条在 test_ai_decision_luna_resilience.py (test_a_larger_luna_cap_lets_a_slow_luna_answer), 用那里的装置。
⛔ 不发外网请求。
"""
import asyncio

import pytest

from ai.matcher import decision as d
from ai.matcher.decision import DecisionMatcher
from common import llm_router

ENV = "AI_DECISION_LUNA_TIMEOUT_S"


@pytest.mark.parametrize("timeout_s, raw, expected", [
    (6.0, None, 3.0),            # 不配: 原样
    (6.0, "", 3.0),
    (6.0, "   ", 3.0),
    (4.0, None, 2.0),            # 不配时仍受 timeout_s/2 约束 (原行为)
    (12.0, None, 3.0),           # 总预算再大, 不配也还是 3 秒 (默认值本身不许悄悄变)
    (12.0, "abc", 3.0),
    (6.0, "5", 5.0),             # 配了就用配的值, 不再被 timeout_s/2 压回 3
    (6.0, " 4.5 ", 4.5),
    (6.0, "1.5", 1.5),           # 也可以调小
    (4.0, "5", 5.0),
    (6.0, "50", 10.0),           # 封顶 LUNA_TIMEOUT_MAX_S
    (6.0, "abc", 3.0),           # 坏值一律回默认
    (6.0, "0", 3.0),
    (6.0, "-2", 3.0),
    (6.0, "nan", 3.0),
    (6.0, "inf", 3.0),
    (6.0, "5s", 3.0),
    (4.0, "abc", 2.0),
])
def test_luna_timeout_value(monkeypatch, timeout_s, raw, expected):
    if raw is None:
        monkeypatch.delenv(ENV, raising=False)
    else:
        monkeypatch.setenv(ENV, raw)
    assert DecisionMatcher(timeout_s=timeout_s).luna_timeout_s() == pytest.approx(expected)


@pytest.mark.parametrize("raw, expected", [(None, 3.0), ("5", 5.0), ("abc", 3.0)])
def test_both_luna_call_sites_use_it(monkeypatch, raw, expected):
    """选意图和判先问是同一轮一起发的, 两处都要用同一个上限 (只改一处的话另一处照旧 3 秒超时)。"""
    monkeypatch.delenv(ENV, raising=False) if raw is None else monkeypatch.setenv(ENV, raw)
    seen = {}

    async def choice(messages, choices, *, name="intent", timeout=6.0, pair=None):
        seen["choice"] = timeout
        return {value: 1.0 / len(choices) for value, _ in choices}

    async def predicate(instructions, text, *, name="needs_clarification", timeout=6.0, pair=None):
        seen["predicate"] = timeout
        return 0.1
    monkeypatch.setattr(llm_router, "decision_choice_enabled", lambda: True)
    monkeypatch.setattr(llm_router, "call_decision_choice", choice)
    monkeypatch.setattr(llm_router, "call_decision_predicate", predicate)
    matcher = DecisionMatcher(timeout_s=6.0)
    rows = [{"intent_code": "ORDER_LIST", "intent_name": "订单列表", "description": "查订单"},
            {"intent_code": "ORDER_STATUS", "intent_name": "订单状态", "description": "查订单状态"}]

    async def run():
        assert await matcher._choose_native([{"role": "user", "content": "查订单"}], d.LETTERS[:2], rows) is not None
        assert await matcher.ask_probability("查订单", "operator", []) == pytest.approx(0.1)
    asyncio.run(run())
    assert seen == {"choice": pytest.approx(expected), "predicate": pytest.approx(expected)}
