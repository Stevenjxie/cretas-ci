"""Q1 (2026-12-01): AI 抽取 / simple_text / 图表 / mapper 四个槽的备用 = 阿里云 B 免费白名单里的
deepseek-v4.1-flash-1017 与 kimi-k3.1-pro。

守两件事, 都走真实入口 `call_chain`:
  1. 主模型失败(200 但正文为空 = 无效输出)时, 请求真的落到 B 的备用上, 且这一跳先过 `_refuse_reason`。
  2. 备用清单不是第二份白名单: 把禁用型号 / 白名单外型号塞进槽位, 闸拒绝, 一个请求也发不出去;
     把 B 的型号从 `DECISION_ALIYUN_ALLOWLIST` 里拿掉, 它在链里就被拒。
"""
import asyncio
from unittest import mock

import pytest

from common import llm_router
from common.llm_router import SLOT

pytestmark = pytest.mark.usefixtures("egress_as_factory_request")

Q1_SLOTS = [SLOT.EXTRACTION, SLOT.SIMPLE_TEXT, SLOT.CHART, SLOT.MAPPER]
B = "aliyun_b_vl"
DEEPSEEK = (B, "deepseek-v4.1-flash-1017")
KIMI = (B, "kimi-k3.1-pro")
GOOD = '{"result": "ok ok ok ok ok"}'


class _Resp:
    def __init__(self, content):
        self.status_code = 200
        self.text = "{}"
        self._body = {"choices": [{"message": {"content": content}, "finish_reason": "stop"}]}

    def json(self):
        return self._body


@pytest.fixture
def wire(monkeypatch):
    """假 HTTP 客户端 + 记录每个发出的 (账号, 型号) + 记录闸被问到的每一跳及结论。"""
    state = {"sent": [], "gate": [], "serve": set()}

    async def fake_post(url, headers=None, json=None, timeout=None):
        account = url.split("//", 1)[1].split("/", 1)[0]
        pair = (account, json["model"])
        state["sent"].append(pair)
        return _Resp(GOOD if pair in state["serve"] else "")  # 其余一律「200 但正文为空」= 无效输出, 换下一跳

    client = mock.Mock()
    client.post = fake_post
    real_gate = llm_router._refuse_reason

    def spy_gate(account, model, *a, **k):
        reason = real_gate(account, model, *a, **k)
        state["gate"].append(((account, model), reason))
        return reason

    monkeypatch.setattr(llm_router, "_client_for", lambda account: client)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: (f"http://{account}", "k"))
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *a, **k: None)
    monkeypatch.setattr(llm_router, "_refuse_reason", spy_gate)
    # 冻结在复审日: C qwen3.8-max-0902 12-01 到期, 真实今天可能已过; 注册表也不会超龄
    monkeypatch.setattr(llm_router, "_today", lambda: llm_router._REGISTRY_AUDIT_DATE)
    for table in (llm_router._CB_FAILURES, llm_router._QUOTA_EXHAUSTED_UNTIL):
        table.clear()
    return state


def _call(slot, **kw):
    return asyncio.run(llm_router.call_chain(slot, {"messages": [{"role": "user", "content": "hi"}]}, **kw))


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_chain_carries_both_b_fallbacks_behind_the_existing_head(slot):
    chain = llm_router.SLOT_MODELS[slot]
    assert DEEPSEEK in chain and KIMI in chain, chain
    assert chain.index(DEEPSEEK) < chain.index(KIMI)
    # 地板(本地)仍在: 本地优先的槽在链头, 其余在链尾 —— Q1 没有挤掉它
    assert llm_router._LOCAL_PAIR in chain


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_primary_failure_lands_on_b_deepseek_through_the_gate(wire, slot):
    wire["serve"] = {DEEPSEEK}
    _call(slot)
    assert wire["sent"][-1] == DEEPSEEK, wire["sent"]
    assert len(wire["sent"]) >= 2, f"主模型根本没被试过, 不是「失败后落到备用」: {wire['sent']}"
    assert wire["sent"][0] != DEEPSEEK
    # 这一跳在发出前被闸问过, 结论是放行
    assert (DEEPSEEK, None) in wire["gate"], wire["gate"]
    assert all(r is None for pair, r in wire["gate"] if pair in wire["sent"]), wire["gate"]


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_deepseek_failure_then_lands_on_b_kimi(wire, slot):
    wire["serve"] = {KIMI}
    _call(slot)
    assert wire["sent"][-2:] == [DEEPSEEK, KIMI], wire["sent"]
    assert (KIMI, None) in wire["gate"], wire["gate"]


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_removing_a_model_from_the_single_allowlist_drops_it_from_the_live_chain(wire, monkeypatch, slot):
    """备用清单不是第二份白名单: 放不放行只看 DECISION_ALIYUN_ALLOWLIST。"""
    trimmed = {a: dict(m) for a, m in llm_router.DECISION_ALIYUN_ALLOWLIST.items()}
    del trimmed[B][DEEPSEEK[1]]
    monkeypatch.setattr(llm_router, "DECISION_ALIYUN_ALLOWLIST", trimmed)
    wire["serve"] = {KIMI}
    _call(slot)
    assert DEEPSEEK not in wire["sent"], wire["sent"]
    assert (DEEPSEEK, "not_allowlisted") in wire["gate"], wire["gate"]
    assert wire["sent"][-1] == KIMI


@pytest.mark.parametrize("pair,reason", [
    (("aliyun_b_vl", "qwen3.8-flash"), "paid_denylist"),
    (("aliyun_a_vl", "qwen3.8-flash"), "paid_denylist"),
    (("aliyun_a_vl", "qwen-max"), "paid_denylist"),
    (("aliyun_b_vl", "qwen3-max-2026-01-23"), "paid_denylist"),
    (("aliyun_b_vl", "qwen-plus"), "paid_denylist"),
    (("aliyun_b_vl", "some-unlisted-model"), "not_allowlisted"),
])
@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_banned_or_unlisted_fallback_is_refused_by_the_gate_and_nothing_is_sent(wire, monkeypatch, slot, pair, reason):
    monkeypatch.setitem(llm_router.SLOT_MODELS, slot, [pair])
    wire["serve"] = {pair}  # 就算它会答, 也不该被问
    with pytest.raises(llm_router.LLMChainExhausted) as exc:
        _call(slot)
    assert wire["sent"] == [], wire["sent"]
    assert (pair, reason) in wire["gate"], wire["gate"]
    assert f"{pair[0]}/{pair[1]}: {reason}" in exc.value.errors


@pytest.mark.parametrize("pair", [("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max")])
@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_putting_a_banned_model_into_the_slot_pool_fails_the_chain_build(monkeypatch, slot, pair):
    """启动期那一层: 备用列表里混进禁用型号, 建链当场抛错, 不等到调用。"""
    monkeypatch.setitem(llm_router._SLOT_POOLS, slot, list(llm_router._SLOT_POOLS[slot]) + [pair])
    with pytest.raises(ValueError, match="outside the free-quota allowlist"):
        llm_router._build_chain(slot)
