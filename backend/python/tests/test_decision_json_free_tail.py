"""DECISION-JSON-FREE-1211: 短 JSON 决策调用在前面各对都额度用尽/到期时, 由 C → B qwen4-35b-a3b 接住。

走真实入口 `DecisionMatcher.shortlist` -> `call_chain(SLOT.DECISION, ...)`, 只替换最外层网络(`_client_for`)与额度/断路器读数。
守的行为:
  1. 前面全部 quota_skip / expired 时, shortlist 经 C qwen4-35b-a3b 成功(12-11 线上 28 次 "decision shortlist failed")
  2. 读首 token 概率的调用(choose_qwen, 带 logprobs)不会落到这两对上
  3. 阴性对照: C 也被跳过时落到 B; 全部跳过时明确失败(不返回假候选)
"""
import asyncio
import datetime
import json

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", "egress_as_factory_request")

from ai.matcher.decision import DecisionMatcher
from common import llm_router
from common.llm_router import SLOT

C35 = ("aliyun_c_vl", "qwen4-35b-a3b")
B35 = ("aliyun_b_vl", "qwen4-35b-a3b")
ROWS = [
    {"id": "1", "intent_code": "ORDER_LIST", "intent_name": "订单列表", "description": "查订单", "keywords": None,
     "intent_category": "SALES", "is_active": True, "sensitivity_level": "LOW"},
    {"id": "2", "intent_code": "ORDER_STATUS", "intent_name": "订单状态", "description": "查订单状态", "keywords": None,
     "intent_category": "SALES", "is_active": True, "sensitivity_level": "LOW"},
]


class _Resp:
    def __init__(self, status, body):
        self.status_code, self._body = status, body
        self.text = json.dumps(body, ensure_ascii=False)

    def json(self):
        return self._body


def _ok(content):
    return _Resp(200, {"choices": [{"message": {"content": content}}], "usage": {"prompt_tokens": 1, "completion_tokens": 1}})


@pytest.fixture
def env(monkeypatch):
    for name in ("A", "B", "C"):
        monkeypatch.setenv(f"LLM_ALIYUN_{name}_API_KEY", f"fixture-{name}")
    for k in ("LLM_PAID_GENERATIVE", "LLM_OPENAI_API_KEY", "LLM_ANTHROPIC_API_KEY", "LLM_EGRESS_PROXY"):
        monkeypatch.delenv(k, raising=False)
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 11))
    monkeypatch.setattr(llm_router, "_cb_should_skip", lambda _: False)
    sent = []

    class Client:
        def __init__(self, account):
            self.account = account

        async def redact_chat_payload(self, payload):
            return payload, {}

        async def post(self, url, headers=None, json=None, timeout=None):
            sent.append((self.account, json["model"], bool(json.get("logprobs"))))
            return _ok('{"candidates": ["ORDER_STATUS"]}')

    monkeypatch.setattr(llm_router, "_client_for", Client)
    return sent


def _skip_all_but(monkeypatch, live):
    keys = {"/".join(p) for p in live}
    monkeypatch.setattr(llm_router, "_quota_should_skip",
                        lambda key: key.startswith("aliyun_") and key not in keys)


def test_shortlist_succeeds_via_c_35b_when_every_earlier_pair_is_quota_skipped_or_expired(monkeypatch, env):
    _skip_all_but(monkeypatch, [C35, B35])
    out = asyncio.run(DecisionMatcher().shortlist("查订单状态", "operator", ROWS))
    assert out == ["ORDER_STATUS"]
    assert env == [(*C35, False)], env   # qwen3.8-max-0902 已到期被闸掉, 其余 quota_skip, 只有 C 35B 真发出


def test_negative_control_b_35b_answers_when_c_is_skipped_and_chain_fails_loudly_when_all_skipped(monkeypatch, env):
    _skip_all_but(monkeypatch, [B35])
    assert asyncio.run(DecisionMatcher().shortlist("查订单状态", "operator", ROWS)) == ["ORDER_STATUS"]
    assert env == [(*B35, False)]
    env.clear()
    _skip_all_but(monkeypatch, [])
    assert asyncio.run(DecisionMatcher().shortlist("查订单状态", "operator", ROWS)) is None  # 不编候选
    assert env == []


def test_logprob_read_never_lands_on_the_35b_tail(monkeypatch, env):
    """choose_qwen(带 logprobs, 非动作上下文): 前面都跳过时, 35B 尾巴不得被拿来读概率。"""
    _skip_all_but(monkeypatch, [C35, B35])
    with pytest.raises(Exception):
        asyncio.run(DecisionMatcher().choose_qwen("查订单状态", "operator", ROWS))
    assert env == [], env
    # 阳性对照: 同样条件下不带 logprobs 的短 JSON 调用确实会发到 C 35B(仪器没坏)
    assert asyncio.run(DecisionMatcher().shortlist("查订单状态", "operator", ROWS)) == ["ORDER_STATUS"]
    assert env == [(*C35, False)]


def test_tail_pairs_pass_the_billing_gate_and_a_is_excluded():
    pool = llm_router.SLOT_MODELS[SLOT.DECISION]
    assert pool[-3:] == [C35, B35, llm_router._LOCAL_PAIR] and ("aliyun_a_vl", "qwen4-35b-a3b") not in pool
    for pair in (C35, B35):
        assert llm_router._slot_refuse_reason(SLOT.DECISION, *pair, datetime.date(2026, 12, 11)) is None
        assert llm_router._slot_refuse_reason(SLOT.DECISION, *pair, datetime.date(2027, 3, 5)) == "expired"
    assert llm_router._slot_refuse_reason(SLOT.DECISION, "aliyun_c_vl", "qwen3.8-max-0902",
                                          datetime.date(2026, 12, 11)) == "not_allowlisted"
