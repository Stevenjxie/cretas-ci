"""Q1 (2026-12-01): AI 抽取 / simple_text / 图表 / mapper 四个槽的备用 = 有序降级链。

  ① B 账号白名单里的全部免费型号(`_Q1_B_FALLBACK_ORDER`), 任一个 403 额度用完 / 熔断 / 空输出就跳下一个
  ② 本地四档 27B → 14B → 8B → 4B(`_Q1_LOCAL_LADDER`): 两台 Mac mini 上的 ollama, 不是 GPU。
     默认未设 27B 环境变量，4B 未部署，14B 因 Aurora 隔离 ⇒ 配置里标跳过并写原因,
     不进链; 链上只有 8B(Canada 隧道)
  ③ qwen3.8-flash 与 A 账号 qwen-max 系列照旧被 `_refuse_reason` / `is_paid_denied` 拦下, 一个请求也不发

全部走真实入口 `call_chain`, 假 HTTP 客户端不联网。
"""
import asyncio
import datetime
import time
from unittest import mock

import httpx
import pytest

from common import llm_router
from common.llm_router import SLOT

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", "egress_as_factory_request")

Q1_SLOTS = [SLOT.EXTRACTION, SLOT.SIMPLE_TEXT, SLOT.CHART, SLOT.MAPPER]
# 12-11 PHASE 1b: 这四个槽可用 C、B 的 qwen4-35b-a3b; CHART-SLOT-FREE-1211 再加严格 JSON 两槽(CHART / MAPPER,
# 8B 仍在链头)。SIMPLE_TEXT / 决策 / 识图不行。
QWEN4_TEXT_SLOTS = (SLOT.CHAT, SLOT.EXTRACTION, SLOT.INSIGHTS, SLOT.REVIEW, SLOT.CHART, SLOT.MAPPER)
STRICT_JSON_SLOTS = (SLOT.CHART, SLOT.MAPPER)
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
    state = {"sent": [], "bodies": [], "gate": [], "mode": {}, "default": "empty"}

    async def fake_post(url, headers=None, json=None, timeout=None):
        account = url.split("//", 1)[1].split("/", 1)[0]
        pair = (account, json["model"])
        state["sent"].append(pair)
        state["bodies"].append(json)
        mode = state["mode"].get(pair, state["default"])
        if mode == "ok":
            return _Resp()
        if mode == "quota403":
            return _Resp(403, "", '{"error":{"code":"AllocationQuota.FreeTierOnly","message":"free tier only"}}')
        if mode == "busy429":
            return _Resp(429, "", "busy")
        if mode == "unreachable":
            raise httpx.ConnectError("down")
        if mode == "timeout":
            raise httpx.ReadTimeout("slow")
        if mode == "bad_json":
            return _Resp(200, "好的，我选第一个图")  # 200 但不是 JSON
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


def _call(slot, payload=None, **kw):
    payload = payload or {"messages": [{"role": "user", "content": "hi"}]}
    return asyncio.run(llm_router.call_chain(slot, payload, **kw))


def _chain(slot):
    return list(llm_router.SLOT_MODELS[slot])


# ── 链的形状 ─────────────────────────────────────────────────────────────────

def test_b_order_table_equals_the_single_allowlist():
    """备用清单不是第二份白名单: 它必须恰好等于 DECISION_ALIYUN_ALLOWLIST 里 B 的 compatible 型号(workspace 型号
    走原生通道, 进不了 chat 链)。两份漂开就红。"""
    allow = {(B, m) for m, (cat, _) in llm_router.DECISION_ALIYUN_ALLOWLIST[B].items() if cat == "compatible"}
    assert allow, "白名单里 B 一个 compatible 型号都没有 —— 上面的集合比较是空转"
    assert set(llm_router._Q1_B_FALLBACK_ORDER) | {(B, "glm-5.4")} == allow
    assert (B, "glm-5.4") not in llm_router._Q1_B_FALLBACK_ORDER
    assert llm_router._Q1_B_FALLBACK_ORDER == B_ORDER


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_chain_is_b_whitelist_in_order_then_local_ladder(slot):
    chain = _chain(slot)
    positions = [chain.index(p) for p in B_ORDER]
    assert positions == sorted(positions) and positions[-1] - positions[0] == len(B_ORDER) - 1, chain
    # 14B(Aurora)不在链上; 8B 只出现一次
    assert chain.count(LOCAL8) == 1
    if slot is SLOT.EXTRACTION:
        # extraction 不是本地优先: C 打头, B 全在 8B 之前, 8B 垫底
        assert chain[0] == ("aliyun_c_vl", "qwen3.8-max-0902"), chain
        assert chain.index(LOCAL8) > positions[-1] and chain[-1] == LOCAL8, chain
        assert slot not in llm_router._LOCAL_FIRST_SLOTS
    else:
        # simple_text / chart / mapper: Steve 12-01 定保持本地优先 ⇒ 8B 打头, 第二位起是 B 白名单字面顺序
        assert slot in llm_router._LOCAL_FIRST_SLOTS
        assert chain[0] == ("local_canada", "qwen3:8b"), chain
        assert chain[1:1 + len(B_ORDER)] == [
            ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
            ("aliyun_b_vl", "kimi-k3.1-pro"), ("aliyun_b_vl", "deepseek-v4.1-flash")], chain


@pytest.mark.parametrize("slot", Q1_SLOTS, ids=lambda s: s.value)
def test_no_aurora_account_in_any_q1_chain(slot):
    """阴性对照: Aurora 隔离 —— 四个槽的链里不含任何 aurora_* 账号。"""
    assert not [p for p in _chain(slot) if p[0].startswith("aurora")], _chain(slot)


def test_undeployed_tiers_are_skipped_with_a_reason_and_never_enter_a_chain():
    status = {row["tier"]: row for row in llm_router.local_tier_status()}
    assert list(status) == ["27b", "14b", "8b", "4b"]
    for tier in ("27b", "14b", "4b"):
        assert status[tier]["pair"] is None and status[tier]["state"] == "not_deployed"
        assert status[tier]["where"], "跳过必须写原因"
    assert "Aurora 隔离" in status["14b"]["where"]
    assert status["8b"]["pair"] == LOCAL8
    for slot in Q1_SLOTS:
        assert not [p for p in _chain(slot) if "27b" in p[1] or p[1].endswith(":4b")]


# ── 每一档失败都真回落到下一档 ───────────────────────────────────────────────

def _fallback_cases():
    # Parametrization happens before the offline fixture is installed.
    with pytest.MonkeyPatch.context() as env:
        env.setenv("LLM_ALIYUN_ENABLED", "1")
        for slot in Q1_SLOTS:
            chain = llm_router.SLOT_MODELS[slot]
            assert len(chain) > 1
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


@pytest.mark.parametrize(
    "slot,older_free,day",
    [
        (SLOT.CHAT, [("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro")], datetime.date(2026, 12, 11)),
        (SLOT.EXTRACTION, [], datetime.date(2026, 12, 11)),
        (SLOT.CHAT, [("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro")], datetime.date(2026, 12, 17)),
        (SLOT.EXTRACTION, [], datetime.date(2026, 12, 17)),
    ],
)
def test_cached_quota_exhaustion_prefers_qwen4_35b_before_local(wire, slot, older_free, day, monkeypatch, tmp_path):
    monkeypatch.setattr(llm_router, "_today", lambda: day)
    monkeypatch.setattr(llm_router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    exhausted = older_free + B_ORDER
    for pair in exhausted:
        llm_router._quota_record_exhausted("/".join(pair))
    for team in ("a", "c", "b"):
        wire["mode"][(f"aliyun_{team}_vl", "qwen4-35b-a3b")] = "ok"
    wire["mode"][LOCAL8] = "ok"

    assert _call(slot)["choices"][0]["message"]["content"] == GOOD
    assert wire["sent"] == [("aliyun_c_vl", "qwen4-35b-a3b")]


@pytest.mark.parametrize("slot", [SLOT.CHAT, SLOT.EXTRACTION], ids=lambda s: s.value)
def test_qwen4_35b_grant_expiry_goes_to_local(wire, slot, monkeypatch):
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2027, 3, 5))
    for team in ("a", "c", "b"):
        wire["mode"][(f"aliyun_{team}_vl", "qwen4-35b-a3b")] = "ok"
    wire["mode"][LOCAL8] = "ok"
    assert _call(slot)
    assert wire["sent"] == [LOCAL8]


# ── CHART-SLOT-FREE-1211: 严格 JSON 两槽(CHART / MAPPER) 8B 之后接 C、B 35B ─────────────────────

STRICT_C35, STRICT_B35, STRICT_A35 = (
    ("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b"), ("aliyun_a_vl", "qwen4-35b-a3b"))
# 形状同真实调用方: 工厂图表规划器传 temperature 0 / max_tokens 900, mapper 传 0.3 / 2000; 提示词里有 JSON。
JSON_PAYLOAD = {"messages": [
    {"role": "system", "content": "你是图表规划器。只返回JSON对象：{\"selected_ids\":[\"目录中的id\"]}"},
    {"role": "user", "content": "{\"question\": \"看良品率趋势\", \"catalog\": []}"},
], "temperature": 0.3, "max_tokens": 900, "enable_thinking": False}


def _exhaust_b_whitelist(monkeypatch, tmp_path):
    """12-11 47 现场: B 四个型号都在额度缓存里(请求不发)。"""
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 11))
    monkeypatch.setattr(llm_router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    for pair in B_ORDER:
        llm_router._quota_record_exhausted("/".join(pair))


def _assert_strict_json_body(body):
    """发给 35B 的就是 CHART / MAPPER 的严格 JSON 档(探针用的同一套参数)。"""
    assert body["model"] == "qwen4-35b-a3b"
    assert body["response_format"] == {"type": "json_object"}
    assert body["temperature"] == 0 and body["seed"] == 1234
    assert body["enable_thinking"] is False and body["enable_search"] is False
    assert "max_tokens" not in body and "max_completion_tokens" not in body


@pytest.mark.parametrize("slot", STRICT_JSON_SLOTS, ids=lambda s: s.value)
def test_strict_json_chain_is_local8_then_b_whitelist_then_c_b_35b(slot):
    assert _chain(slot) == [LOCAL8, *B_ORDER, STRICT_C35, STRICT_B35]
    assert STRICT_A35 not in _chain(slot)
    assert llm_router._SLOT_PARAMS[slot] == {
        "enable_thinking": False, "json": True, "temperature": 0, "seed": 1234}


@pytest.mark.parametrize("slot", STRICT_JSON_SLOTS, ids=lambda s: s.value)
@pytest.mark.parametrize("local_state,expected", [
    ("busy", [STRICT_C35]),                  # 12-11 14:16 现场: 8B local_busy
    ("timeout", [LOCAL8, STRICT_C35]),       # 今天 8B 超时 3 次
    ("bad_json", [LOCAL8, STRICT_C35]),      # 8B 答了但不是 JSON
])
def test_strict_json_local8_busy_or_failed_falls_to_c_35b_with_strict_json_params(
        wire, slot, local_state, expected, monkeypatch, tmp_path):
    _exhaust_b_whitelist(monkeypatch, tmp_path)
    wire["mode"].update({STRICT_A35: "ok", STRICT_C35: "ok", STRICT_B35: "ok"})
    if local_state == "busy":
        monkeypatch.setitem(llm_router._local_inflight, LOCAL8, llm_router._LOCAL_MAX_INFLIGHT)
    else:
        wire["mode"][LOCAL8] = local_state

    started = time.monotonic()
    assert _call(slot, JSON_PAYLOAD)["choices"][0]["message"]["content"] == GOOD
    assert wire["sent"] == expected
    _assert_strict_json_body(wire["bodies"][-1])
    if local_state == "busy":
        # 后面有能调的云端候选: 不先等 8B 6 秒(忙等只在整轮没有本地被调用、且云端都失败时才发生)
        assert time.monotonic() - started < 2.0


@pytest.mark.parametrize("slot", STRICT_JSON_SLOTS, ids=lambda s: s.value)
def test_strict_json_c_35b_quota_goes_to_b_35b_then_busy_wait_for_8b_is_unchanged(wire, slot, monkeypatch, tmp_path):
    _exhaust_b_whitelist(monkeypatch, tmp_path)
    monkeypatch.setenv("LLM_LOCAL_BUSY_WAIT_S", "0.4")
    wire["mode"].update({STRICT_A35: "ok", STRICT_C35: "quota403", STRICT_B35: "ok"})
    monkeypatch.setitem(llm_router._local_inflight, LOCAL8, llm_router._LOCAL_MAX_INFLIGHT)
    assert _call(slot, JSON_PAYLOAD)
    assert wire["sent"] == [STRICT_C35, STRICT_B35]
    _assert_strict_json_body(wire["bodies"][-1])

    # 两个 35B 也都失败: 回到原来的忙等语义 —— 等 8B, 一直忙就以 local_busy 失败, 不再多发请求
    wire["sent"].clear()
    llm_router._CB_FAILURES.clear()
    wire["mode"][STRICT_B35] = "quota403"
    with pytest.raises(llm_router.LLMChainExhausted) as exc:
        _call(slot, JSON_PAYLOAD)
    assert STRICT_A35 not in wire["sent"] and LOCAL8 not in wire["sent"]
    assert any(e.endswith("local_busy") for e in exc.value.errors), exc.value.errors


@pytest.mark.parametrize("local_state,expected", [
    ("ok", [LOCAL8]),
    ("busy", [STRICT_C35]),
    ("timeout", [LOCAL8, STRICT_C35]),
])
def test_factory_foreground_plan_falls_from_rex_to_c_35b_only(wire, local_state, expected, monkeypatch, tmp_path):
    """工厂问数前台规划(chart_background=False): Rex 8B 在链头, 之后只接实测过的 C、B 35B;
    共享 CHART 链里的 B 白名单 / A 的 35B 一次不发。"""
    _exhaust_b_whitelist(monkeypatch, tmp_path)
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()  # 就算 B 四个型号没在额度缓存里, 前台规划也不该问它们
    wire["default"] = "ok"
    if local_state == "busy":
        monkeypatch.setitem(llm_router._local_inflight, LOCAL8, llm_router._LOCAL_MAX_INFLIGHT)
    elif local_state == "timeout":
        wire["mode"][LOCAL8] = "timeout"
    assert _call(SLOT.CHART, JSON_PAYLOAD, chart_background=False)
    assert wire["sent"] == expected
    if expected[-1] == STRICT_C35:
        _assert_strict_json_body(wire["bodies"][-1])


@pytest.mark.parametrize("slot", [SLOT.INSIGHTS, SLOT.REVIEW], ids=lambda s: s.value)
@pytest.mark.parametrize("c_35b,b_35b,expected_tail", [
    ("ok", "ok", [("aliyun_c_vl", "qwen4-35b-a3b")]),
    ("quota403", "ok", [("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")]),
    ("quota403", "quota403", [("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b"), LOCAL8]),
])
def test_insights_review_quota_exhaustion_goes_c_then_b_35b_before_local8(
        wire, slot, c_35b, b_35b, expected_tail, monkeypatch, tmp_path):
    """PHASE 1b (12-11 14:25 现场): B 四个型号与 A/C kimi 全部额度用完 ⇒ 先 C 再 B 的 35B, 最后才是 8B; A 的 35B 一次不发。"""
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 11))
    monkeypatch.setattr(llm_router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    for pair in B_ORDER + [("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro")]:
        llm_router._quota_record_exhausted("/".join(pair))
    wire["mode"][("aliyun_a_vl", "qwen4-35b-a3b")] = "ok"
    wire["mode"][("aliyun_c_vl", "qwen4-35b-a3b")] = c_35b
    wire["mode"][("aliyun_b_vl", "qwen4-35b-a3b")] = b_35b
    wire["mode"][LOCAL8] = "ok"

    assert _call(slot)["choices"][0]["message"]["content"] == GOOD
    assert wire["sent"] == expected_tail


IMAGE_PAYLOAD = {"messages": [{"role": "user", "content": [
    {"type": "image_url", "image_url": {"url": "data:image/png;base64,AA=="}},
    {"type": "text", "text": "read the delivery note"},
]}]}
KIMI_A, KIMI_C = ("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro")
C35, B35 = ("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")


def _call_vl(slot=SLOT.VL):
    return asyncio.run(llm_router.call_chain(slot, IMAGE_PAYLOAD))


@pytest.mark.parametrize("kimi,c_35b,expected", [
    ("cached", "ok", [C35]),                       # 12-11 14:05 现场: 两个 kimi 都在额度缓存里
    ("quota403", "ok", [KIMI_A, KIMI_C, C35]),     # 缓存过期后重探仍 403
    ("cached", "quota403", [C35, B35]),            # C 的 35B 也用完 → B
])
def test_vl_goes_to_c_then_b_qwen4_35b_when_kimi_quota_is_exhausted(wire, kimi, c_35b, expected, monkeypatch, tmp_path):
    """VL-FREE-1211: 识图槽 A、C kimi 额度用完后不再整链失败; A 的 35B 与任何未带图实测的型号一次不发。"""
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 11))
    monkeypatch.setattr(llm_router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    monkeypatch.setattr(llm_router, "_egress_factory", lambda: "F_TEST")
    assert _chain(SLOT.VL) == [KIMI_A, KIMI_C, C35, B35]
    for pair in (KIMI_A, KIMI_C):
        if kimi == "cached":
            llm_router._quota_record_exhausted("/".join(pair))
        else:
            wire["mode"][pair] = "quota403"
    wire["mode"][("aliyun_a_vl", "qwen4-35b-a3b")] = "ok"
    wire["mode"][C35] = c_35b
    wire["mode"][B35] = "ok"

    assert _call_vl()["choices"][0]["message"]["content"] == GOOD
    assert wire["sent"] == expected


def test_warehouse_vl_does_not_get_the_35b_and_fails_loudly(wire, monkeypatch, tmp_path):
    """35B 只验过读字: 仓库识图槽不接, kimi 用完时明确失败; 有人把它注入该槽也被计费闸拒, 一次不发。"""
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 11))
    monkeypatch.setattr(llm_router, "_QUOTA_STATE_PATH", str(tmp_path / "quota.json"))
    monkeypatch.setattr(llm_router, "_egress_factory", lambda: "F_TEST")
    assert _chain(SLOT.WAREHOUSE_VL) == [KIMI_A, KIMI_C]
    monkeypatch.setitem(llm_router.SLOT_MODELS, SLOT.WAREHOUSE_VL, [KIMI_A, KIMI_C, C35, B35])
    for pair in (KIMI_A, KIMI_C):
        llm_router._quota_record_exhausted("/".join(pair))
    wire["default"] = "ok"
    with pytest.raises(llm_router.LLMChainExhausted, match="not_allowlisted"):
        _call_vl(SLOT.WAREHOUSE_VL)
    assert wire["sent"] == []


def test_vl_35b_entries_are_backed_by_vision_evidence_and_env_cannot_add_them(monkeypatch):
    for pair in (C35, B35):
        assert "2026-12-11" in llm_router._VISION_VERIFIED[pair] and "HTTP 200" in llm_router._VISION_VERIFIED[pair]
    assert ("aliyun_a_vl", "qwen4-35b-a3b") not in llm_router._VISION_VERIFIED
    # 没有带图实测登记 ⇒ 不进识图回落(登记表是唯一来源)
    monkeypatch.delitem(llm_router._VISION_VERIFIED, B35)
    monkeypatch.setattr(llm_router, "_QWEN4_35B_VISION_PAIRS",
                        [p for p in llm_router._QWEN4_35B_TEXT_PAIRS if p in llm_router._VISION_VERIFIED])
    assert llm_router._slot_refuse_reason(SLOT.VL, *B35) == "not_allowlisted"
    assert llm_router._slot_refuse_reason(SLOT.VL, *C35) is None
    monkeypatch.setattr(llm_router, "_VL_CHAIN", [KIMI_A, C35])
    with pytest.raises(ValueError, match="LLM_VL_CHAIN.*outside the free-quota allowlist"):
        llm_router._vl_pool()


# 12-11 (DECISION-JSON-FREE-1211): DECISION 已加入文本回落(短 JSON 免费尾巴), 不再属于「别的槽」。
@pytest.mark.parametrize("slot", [SLOT.SIMPLE_TEXT, SLOT.REASONING],
                         ids=lambda s: s.value)
def test_qwen4_35b_text_fallback_is_refused_in_another_slot(wire, slot, monkeypatch):
    pair = ("aliyun_c_vl", "qwen4-35b-a3b")
    monkeypatch.setitem(llm_router.SLOT_MODELS, slot, [pair])
    wire["mode"][pair] = "ok"
    with pytest.raises(llm_router.LLMChainExhausted, match="not_allowlisted"):
        _call(slot)
    assert wire["sent"] == []


def test_14b_is_skipped_for_aurora_isolation_and_no_request_is_sent(wire):
    """14B 跳过(Aurora 隔离): B 全败后直接落 8B, aurora 一个请求也不发, 连 Aurora 网关配置/空闲都不影响。"""
    for slot in Q1_SLOTS:
        wire["sent"].clear()
        llm_router._CB_FAILURES.clear()
        llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
        for pair in B_ORDER:
            wire["mode"][pair] = "quota403"
        wire["mode"][AURORA14] = "ok"  # 就算它会答, 也不该被问
        wire["mode"][LOCAL8] = "ok"
        assert _call(slot)
        assert AURORA14 not in wire["sent"] and not [p for p in wire["sent"] if p[0].startswith("aurora")]
        assert wire["sent"][-1] == LOCAL8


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


# ── 所有槽位链: 不含 A 收费模型 / qwen3.8-flash ─────────────────────────────────

def test_no_slot_chain_contains_a_paid_model_or_flash():
    """遍历每个槽(含 DECISION / VL / WAREHOUSE_VL 等派生链)的每个 aliyun 条目, 字面断言。"""
    seen = 0
    for slot in SLOT:
        for account, model in llm_router.SLOT_MODELS[slot]:
            if not account.startswith("aliyun"):
                continue
            seen += 1
            where = f"{slot.value}: {account}/{model}"
            assert not llm_router.is_paid_denied(model), where
            assert "qwen3.8-flash" not in model, where
            if slot in QWEN4_TEXT_SLOTS + (SLOT.VL, SLOT.DECISION) and model == "qwen4-35b-a3b":
                assert account in ("aliyun_c_vl", "aliyun_b_vl"), where
                continue
            if account == "aliyun_a_vl":
                assert model == "kimi-k3.1-pro", where
            assert model in llm_router.DECISION_ALIYUN_ALLOWLIST[account], where
    assert seen >= 10, f"只看到 {seen} 个 aliyun 条目, 遍历是空转"


@pytest.mark.parametrize("slot", [SLOT.INSIGHTS, SLOT.REVIEW], ids=lambda s: s.value)
def test_insights_and_review_chain_is_b_then_a_c_kimi_then_c_b_35b_then_local8(slot):
    assert _chain(slot) == [
        ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
        ("aliyun_b_vl", "kimi-k3.1-pro"), ("aliyun_b_vl", "deepseek-v4.1-flash"),
        ("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro"),
        ("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b"),
        ("local_canada", "qwen3:8b"),
    ]
    assert not [p for p in _chain(slot) if p[0].startswith("aurora")]


def test_every_default_chain_entry_is_allowlisted_aliyun_or_local_canada():
    """正向约束(默认环境, 付费账号都没启用): 每个槽的每一项 = 字面白名单内的 aliyun 条目, 或 local_canada/qwen3:8b。"""
    literal_allowed = {
        ("aliyun_a_vl", "kimi-k3.1-pro"),
        ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
        ("aliyun_b_vl", "kimi-k3.1-pro"), ("aliyun_b_vl", "deepseek-v4.1-flash"),
        ("aliyun_c_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "qwen3.8-max-0902"),
        ("local_canada", "qwen3:8b"),
    }
    qwen4_text_fallback = {(f"aliyun_{team}_vl", "qwen4-35b-a3b") for team in ("c", "b")}
    seen = 0
    for slot in SLOT:
        allowed = literal_allowed | qwen4_text_fallback if slot in QWEN4_TEXT_SLOTS + (SLOT.VL, SLOT.DECISION) else literal_allowed
        for pair in llm_router.SLOT_MODELS[slot]:
            seen += 1
            assert pair in allowed, f"{slot.value}: {pair}"
            if pair[0].startswith("aliyun") and pair not in qwen4_text_fallback:
                assert pair[1] in llm_router.DECISION_ALIYUN_ALLOWLIST[pair[0]], f"{slot.value}: {pair}"
    assert seen >= 40, f"只遍历到 {seen} 项, 空转"
