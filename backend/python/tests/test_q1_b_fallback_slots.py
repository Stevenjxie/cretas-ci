"""Q1 (2026-12-01): AI 抽取 / simple_text / 图表 / mapper 四个槽的备用 = 有序降级链。

  ① B 账号白名单里的全部免费型号(`_Q1_B_FALLBACK_ORDER`), 任一个 403 额度用完 / 熔断 / 空输出就跳下一个
  ② 本地四档 27B → 14B → 8B → 4B(`_Q1_LOCAL_LADDER`): 两台 Mac mini 上的 ollama, 不是 GPU。
     27B / 4B 路由器没有 provider ⇒ 配置里标跳过并写原因, 不进链; 14B(Aurora 网关)与 8B(Canada 隧道)在链上,
     推理服务不可用(没配置 / 被 F006 占着 / 429 忙 / 连不上)就跳下一档
  ③ qwen3.8-flash 与 A 账号 qwen-max 系列照旧被 `_refuse_reason` / `is_paid_denied` 拦下, 一个请求也不发

全部走真实入口 `call_chain`, 假 HTTP 客户端不联网。
"""
import asyncio
import time
from unittest import mock

import httpx
import pytest

from common import llm_router
from common.llm_router import SLOT

pytestmark = pytest.mark.usefixtures("egress_as_factory_request")

Q1_SLOTS = [SLOT.EXTRACTION, SLOT.SIMPLE_TEXT, SLOT.CHART, SLOT.MAPPER]
B = "aliyun_b_vl"
B_ORDER = [(B, "qwen4-max"), (B, "deepseek-v4.1-flash-1017"), (B, "kimi-k3.1-pro"), (B, "deepseek-v4.1-flash")]
AURORA14 = ("aurora_chart", "qwen3:14b")
LOCAL8 = ("local_canada", "qwen3:8b")
GOOD = '{"result": "ok ok ok ok ok"}'


class _Resp:
    def __init__(self, status=200, content=GOOD, text=None):
        self.status_code = status
        self.text = text if text is not None else "{}"
        self._body = {"choices": [{"message": {"content": content}, "finish_reason": "stop"}]}

    def json(self):
        return self._body


@pytest.fixture
def wire(monkeypatch):
    """假 HTTP 客户端: mode[pair] ∈ ok / quota403 / empty / unreachable / busy429; 记录发出的 pair 与闸的每个结论。"""
    state = {"sent": [], "gate": [], "mode": {}, "default": "empty"}

    async def fake_post(url, headers=None, json=None, timeout=None):
        account = url.split("//", 1)[1].split("/", 1)[0]
        pair = (account, json["model"])
        state["sent"].append(pair)
        mode = state["mode"].get(pair, state["default"])
        if mode == "ok":
            return _Resp()
        if mode == "quota403":
            return _Resp(403, "", '{"error":{"code":"AllocationQuota.FreeTierOnly","message":"free tier only"}}')
        if mode == "busy429":
            return _Resp(429, "", "busy")
        if mode == "unreachable":
            raise httpx.ConnectError("down")
        return _Resp(200, "")  # empty: 200 但正文为空 = 无效输出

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
    monkeypatch.setattr(llm_router, "_f006_lease_is_idle", lambda: True)
    monkeypatch.setattr(llm_router, "_today", lambda: llm_router._REGISTRY_AUDIT_DATE)
    for table in (llm_router._CB_FAILURES, llm_router._CB_LAST_FAIL, llm_router._QUOTA_EXHAUSTED_UNTIL):
        table.clear()
    return state


def _call(slot, **kw):
    return asyncio.run(llm_router.call_chain(slot, {"messages": [{"role": "user", "content": "hi"}]}, **kw))


def _chain(slot):
    return list(llm_router.SLOT_MODELS[slot])


# ── 链的形状 ─────────────────────────────────────────────────────────────────

def test_b_order_table_equals_the_single_allowlist():
    """备用清单不是第二份白名单: 它必须恰好等于 DECISION_ALIYUN_ALLOWLIST 里 B 的 compatible 型号(workspace 型号
    走原生通道, 进不了 chat 链)。两份漂开就红。"""
    allow = {(B, m) for m, (cat, _) in llm_router.DECISION_ALIYUN_ALLOWLIST[B].items() if cat == "compatible"}
    assert allow, "白名单里 B 一个 compatible 型号都没有 —— 上面的集合比较是空转"
    assert set(llm_router._Q1_B_FALLBACK_ORDER) == allow
    assert llm_router._Q1_B_FALLBACK_ORDER == B_ORDER


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_chain_is_b_whitelist_in_order_then_local_ladder(slot):
    chain = _chain(slot)
    positions = [chain.index(p) for p in B_ORDER]
    assert positions == sorted(positions) and positions[-1] - positions[0] == len(B_ORDER) - 1, chain
    # 四个槽统一: 14B 在全部 B 之后, 8B 在 14B 之后(8B 垫底); simple_text/chart/mapper 已移出本地优先
    assert chain.index(AURORA14) > positions[-1], chain
    assert chain.index(LOCAL8) > chain.index(AURORA14), chain
    assert chain[-1] == LOCAL8, chain
    assert slot not in llm_router._LOCAL_FIRST_SLOTS
    assert chain.count(LOCAL8) == 1 and chain.count(AURORA14) == 1


def test_undeployed_tiers_are_skipped_with_a_reason_and_never_enter_a_chain():
    status = {row["tier"]: row for row in llm_router.local_tier_status()}
    assert list(status) == ["27b", "14b", "8b", "4b"]
    for tier in ("27b", "4b"):
        assert status[tier]["pair"] is None and status[tier]["state"] == "not_deployed"
        assert status[tier]["where"], "跳过必须写原因"
    assert status["14b"]["pair"] == AURORA14 and status["8b"]["pair"] == LOCAL8
    for slot in Q1_SLOTS:
        assert not [p for p in _chain(slot) if "27b" in p[1] or p[1].endswith(":4b")]


# ── 每一档失败都真回落到下一档 ───────────────────────────────────────────────

def _fallback_cases():
    for slot in Q1_SLOTS:
        chain = llm_router.SLOT_MODELS[slot]
        for idx in range(1, len(chain)):
            yield slot, idx


@pytest.mark.parametrize("mode", ["quota403", "empty", "unreachable"])
@pytest.mark.parametrize("slot,idx", list(_fallback_cases()), ids=lambda v: v.value if hasattr(v, "value") else str(v))
def test_every_tier_failure_falls_to_the_next_tier(wire, slot, idx, mode):
    chain = _chain(slot)
    target = chain[idx]
    for pair in chain[:idx]:
        wire["mode"][pair] = mode
    wire["mode"][target] = "ok"
    result = _call(slot)
    assert result, "回落成功必须返回真实内容"
    assert wire["sent"] == chain[:idx + 1], f"没按顺序逐档回落: {wire['sent']}"
    assert all(r is None for pair, r in wire["gate"] if pair in wire["sent"]), wire["gate"]


@pytest.mark.parametrize("slot,idx", list(_fallback_cases()), ids=lambda v: v.value if hasattr(v, "value") else str(v))
def test_circuit_open_tier_is_skipped_without_a_request(wire, slot, idx):
    chain = _chain(slot)
    target = chain[idx]
    for pair in chain[:idx]:
        llm_router._CB_FAILURES[f"{pair[0]}/{pair[1]}"] = llm_router.CB_THRESHOLD
        llm_router._CB_LAST_FAIL[f"{pair[0]}/{pair[1]}"] = time.time()
    wire["mode"][target] = "ok"
    assert _call(slot)
    assert wire["sent"] == [target], f"熔断档不该发请求: {wire['sent']}"


def test_local_services_that_are_unavailable_are_skipped_to_the_next_tier(wire, monkeypatch):
    """推理服务不可用: 14B 没配置(empty_api_key) / 被 F006 占着(priority) / 网关 429 忙, 都落到 8B。"""
    slot = SLOT.EXTRACTION
    for pair in B_ORDER:
        wire["mode"][pair] = "quota403"
    wire["mode"][LOCAL8] = "ok"

    # a) Aurora 网关没配置
    real_cfg = llm_router._provider_config
    monkeypatch.setattr(llm_router, "_provider_config",
                        lambda account: ("", "") if account == "aurora_chart" else real_cfg(account))
    assert _call(slot)
    assert AURORA14 not in wire["sent"] and wire["sent"][-1] == LOCAL8
    monkeypatch.setattr(llm_router, "_provider_config", real_cfg)

    # b) Aurora 被 F006 占着(白天老板问题/黑湖复核): 不发请求, 落 8B
    wire["sent"].clear()
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
    monkeypatch.setattr(llm_router, "_f006_lease_is_idle", lambda: False)
    assert _call(slot)
    assert AURORA14 not in wire["sent"] and wire["sent"][-1] == LOCAL8
    monkeypatch.setattr(llm_router, "_f006_lease_is_idle", lambda: True)

    # c) 网关 429 忙: 发了一次, 记 local_busy, 落 8B
    wire["sent"].clear()
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
    wire["mode"][AURORA14] = "busy429"
    assert _call(slot)
    assert wire["sent"][-2:] == [AURORA14, LOCAL8]


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_all_tiers_failing_raises_with_every_attempt_listed_and_returns_no_data(wire, slot):
    wire["default"] = "quota403"
    chain = _chain(slot)
    with pytest.raises(llm_router.LLMChainExhausted) as exc:
        _call(slot)
    assert wire["sent"] == chain
    joined = "\n".join(exc.value.errors)
    for account, model in chain:
        assert account in joined, (account, joined)


# ── 阴性对照: 禁用型号 / 白名单外型号一个请求也发不出去 ───────────────────────

@pytest.mark.parametrize("pair,reason", [
    (("aliyun_b_vl", "qwen3.8-flash"), "paid_denylist"),
    (("aliyun_a_vl", "qwen3.8-flash"), "paid_denylist"),
    (("aliyun_a_vl", "qwen-max"), "paid_denylist"),
    (("aliyun_a_vl", "qwen-max-latest"), "paid_denylist"),
    (("aliyun_b_vl", "qwen3-max-2026-01-23"), "paid_denylist"),
    (("aliyun_b_vl", "qwen-plus"), "paid_denylist"),
    (("aliyun_b_vl", "some-unlisted-model"), "not_allowlisted"),
])
@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_banned_or_unlisted_fallback_is_refused_by_the_gate_and_nothing_is_sent(wire, monkeypatch, slot, pair, reason):
    monkeypatch.setitem(llm_router.SLOT_MODELS, slot, [pair])
    wire["mode"][pair] = "ok"  # 就算它会答, 也不该被问
    with pytest.raises(llm_router.LLMChainExhausted) as exc:
        _call(slot)
    assert wire["sent"] == [], wire["sent"]
    assert (pair, reason) in wire["gate"], wire["gate"]
    assert f"{pair[0]}/{pair[1]}: {reason}" in exc.value.errors


@pytest.mark.parametrize("pair", [("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max")])
@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_putting_a_banned_model_into_the_slot_pool_fails_the_chain_build(monkeypatch, slot, pair):
    monkeypatch.setitem(llm_router._SLOT_POOLS, slot, list(llm_router._SLOT_POOLS[slot]) + [pair])
    with pytest.raises(ValueError, match="outside the free-quota allowlist"):
        llm_router._build_chain(slot)


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_removing_a_model_from_the_single_allowlist_drops_it_from_the_live_chain(wire, monkeypatch, slot):
    trimmed = {a: dict(m) for a, m in llm_router.DECISION_ALIYUN_ALLOWLIST.items()}
    del trimmed[B]["deepseek-v4.1-flash-1017"]
    monkeypatch.setattr(llm_router, "DECISION_ALIYUN_ALLOWLIST", trimmed)
    wire["mode"][(B, "kimi-k3.1-pro")] = "ok"
    wire["mode"][(B, "qwen4-max")] = "empty"
    _call(slot)
    gone = (B, "deepseek-v4.1-flash-1017")
    assert gone not in wire["sent"], wire["sent"]
    assert (gone, "not_allowlisted") in wire["gate"], wire["gate"]
