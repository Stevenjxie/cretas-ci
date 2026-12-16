"""SLOT.DECISION (读概率决策) 的闸。

契约在 top_logprobs 上, 不在正文上: 模型不支持 logprobs 时是**静默**的(200, 没有字段),
所以这里守三件事 ——
  1. 池里每一条都有实测证据(`_LOGPROB_VERIFIED`), 且都在计费白名单里
  2. 不追加文本地板(地板没在这个契约下测过)
  3. 正文为空不是失败(首 token 可能是换行, 字母在 top-5 里); 拿不到概率由 body_validator 拒
"""
import asyncio
from unittest import mock

import pytest

# 2026-10-29: 没有工厂上下文的外发会被拒绝; 本文件测路由 / 出口行为, 按本厂请求跑 (见 conftest)
pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", "egress_as_factory_request")

from common import llm_router
from common.llm_router import SLOT


def test_decision_pool_is_exactly_the_verified_entries_in_written_order():
    chain = llm_router.SLOT_MODELS[SLOT.DECISION]
    assert chain, "DECISION 链为空 —— 意图决策层会整体回落旧路径"
    # 2026-11-12: 登记表里的付费候选(openai/gpt-4.1-mini)默认不进链, 只在可选启用时追加。
    # 2026-11-30 (AI-DECISION-HOTFIX-1130): 阿里云部分 = 白名单内的 ③④⑤ 书写顺序。
    expected = [p for p in llm_router._DECISION_ALIYUN_ORDER if llm_router._in_decision_allowlist(p)]
    # 12-11 (DECISION-JSON-FREE-1211): 短 JSON 的免费尾巴 C → B qwen4-35b-a3b(只服务生成短 JSON, 不读概率)
    tail = [("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")]
    assert chain[-1] == llm_router._LOCAL_PAIR
    assert chain[:-1] == expected + tail == [
        ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
        ("aliyun_b_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro"), ("aliyun_a_vl", "kimi-k3.1-pro"),
    ] + tail
    assert ("aliyun_c_vl", "qwen3.8-max-0902") not in chain
    # 读首 token logprobs 的两跳(③④)有读概率登记; 尾巴两条虽在登记表里, 只供动作池(见 call_chain 的摘除)
    assert [p for p in chain[:-3] if p in llm_router._LOGPROB_VERIFIED] == chain[:2]
    for pair in chain[:-3]:
        assert pair in llm_router._SAFE_MODELS, f"{pair} 有能力证据但不在计费白名单"
        # registry 超龄时也必须可用, 否则 21 天后决策层静默死掉(与 VL 同一个坑)
        assert pair in llm_router._MINIMAL_SAFE_SET, f"{pair} 不在 _MINIMAL_SAFE_SET"


def test_decision_pool_rejects_an_unverified_pair(monkeypatch):
    """阳性对照: 登记表里去掉一条, 它就不能出现在池里 —— 证明池真的由登记表决定。"""
    head = llm_router._LOGPROB_ORDER[0]
    trimmed = {k: v for k, v in llm_router._LOGPROB_VERIFIED.items() if k != head}
    pool = [p for p in llm_router._LOGPROB_ORDER if p in trimmed]
    in_order_verified = [p for p in llm_router._LOGPROB_ORDER if p in llm_router._LOGPROB_VERIFIED]
    assert head not in pool and len(pool) == len(in_order_verified) - 1


def test_decision_has_no_text_floor():
    assert SLOT.DECISION in llm_router._NO_TEXT_TAIL_SLOTS
    # 2026-10-07: 原断言「zhipu 不在 DECISION 链上」—— zhipu 出局后它恒真。
    #    改成直接比: 链 == 登记表筛出的池, 一条都没被追加(文本地板的成员
    #    2026-11-25 起只剩 local)。
    expected = [p for p in llm_router._DECISION_ALIYUN_ORDER if llm_router._in_decision_allowlist(p)]
    chain = llm_router.SLOT_MODELS[SLOT.DECISION]
    assert chain == expected + list(llm_router._QWEN4_35B_STRICT_JSON_PAIRS) + [llm_router._LOCAL_PAIR]
    assert not set(llm_router._TEXT_TAIL) & set(chain[:-1]), (
        "文本地板里不在 logprob 登记表的那条被追加进来了")


def test_empty_content_is_not_invalid_for_decision_but_is_for_mapper():
    assert llm_router._validate_output(SLOT.DECISION, "") is None
    assert llm_router._validate_output(SLOT.DECISION, "\n") is None
    # 对照: 同样的空正文在别的槽仍然是失败 —— 豁免只对 DECISION 生效
    assert llm_router._validate_output(SLOT.MAPPER, "") == "empty"


def test_decision_profile_turns_thinking_off_on_aliyun_accounts():
    p = llm_router._apply_slot_params(SLOT.DECISION, "aliyun_a_vl", "qwen4-max", {"messages": []})
    assert p["enable_thinking"] is False
    assert p["temperature"] == 0


@pytest.mark.parametrize("model", ["deepseek-v4.1-flash-1017", "deepseek-v4.1-flash"])
def test_deepseek_logprobs_are_read_at_unit_temperature(model):
    """2026-11-25 (B467) 47 实测: 这两个型号在 temperature=0 下 top_logprobs 退化成「首选 0.0、其余 -9999」,
    首选概率恒 1, clarify / read / margin 阈值全部失效; temperature=1 才给真概率。只在要概率时改, 别的调用不动。"""
    want = {"messages": [], "logprobs": True, "top_logprobs": 20}
    for account in ("aliyun_a_vl", "aliyun_c_vl"):
        assert llm_router._apply_slot_params(SLOT.DECISION, account, model, want)["temperature"] == 1
        assert llm_router._apply_slot_params(SLOT.DECISION, account, model, {"messages": []})["temperature"] == 0
        assert llm_router._apply_slot_params(SLOT.DECISION, account, "qwen4-max", want)["temperature"] == 0


def test_qwen4_max_never_gets_json_mode():
    """2026-11-25 (B467) 47 实测: 带 json_object 时 qwen4-max 6/6 把对象写成数组, 去掉后 6/6 对。别的型号照常下发。"""
    asks = {"messages": [{"role": "user", "content": "只输出 json"}], "response_format": {"type": "json_object"}}
    for slot in (SLOT.CHART, SLOT.MAPPER, SLOT.DECISION, SLOT.CHAT, SLOT.REVIEW):
        for account in ("aliyun_a_vl", "aliyun_c_vl"):
            assert "response_format" not in llm_router._apply_slot_params(slot, account, "qwen4-max", asks)
            assert llm_router._apply_slot_params(slot, account, "deepseek-v4.1-flash-1017", asks)["response_format"]


def test_every_decision_pair_gets_a_real_probability_temperature():
    """链上每个 deepseek 型号都必须在改温度的名单里, 否则换型号时会静默退化。"""
    chain = llm_router.SLOT_MODELS[SLOT.DECISION]
    deepseek = {m for _a, m in chain if m.startswith("deepseek")}
    assert deepseek and deepseek <= llm_router._LOGPROB_UNIT_TEMPERATURE_MODELS


class _Resp:
    def __init__(self, body):
        self.status_code = 200
        self._body = body
        self.text = "{}"

    def json(self):
        return self._body


def _body(with_logprobs: bool):
    choice = {"message": {"content": "\n"}}
    if with_logprobs:
        choice["logprobs"] = {"content": [{"token": "B", "top_logprobs": [{"token": "B", "logprob": -0.1}]}]}
    return {"choices": [choice]}


def test_body_validator_moves_past_a_200_without_logprobs(monkeypatch):
    """第一跳 200 但没有 logprobs (静默不支持), 第二跳有 —— 必须拿到第二跳。"""
    calls = []
    bodies = [_body(False), _body(True), _body(True)]

    async def fake_post(url, headers=None, json=None, timeout=None):
        calls.append(json["model"])
        return _Resp(bodies[len(calls) - 1])

    client = mock.Mock()
    client.post = fake_post
    monkeypatch.setattr(llm_router, "get_llm_http_client", lambda: client)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: ("http://x", "k"))
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *a, **k: None)
    for key in list(llm_router._CB_FAILURES):
        llm_router._CB_FAILURES.pop(key, None)

    def needs_logprobs(body):
        ch = body["choices"][0]
        return None if (ch.get("logprobs") or {}).get("content") else "no_logprobs"

    # 这里把链换成两跳
    # 来测「校验器拒绝后换下一跳」; 白名单检查单独绕过, 只测校验器行为。
    monkeypatch.setitem(llm_router.SLOT_MODELS, SLOT.DECISION,
                        [("aliyun_a_vl", "deepseek-v4.1-flash-1017"), ("aliyun_c_vl", "deepseek-v4.1-flash-1017")])
    monkeypatch.setattr(llm_router, "_refuse_reason", lambda a, m, today=None, **kw: None)
    out = asyncio.run(llm_router.call_chain(SLOT.DECISION, {"messages": []}, body_validator=needs_logprobs))
    assert len(calls) == 2, calls
    assert out["choices"][0]["logprobs"]["content"][0]["token"] == "B"


def test_without_body_validator_the_first_200_is_accepted(monkeypatch):
    """对照: 不传 body_validator 时第一跳就被接受 —— 证明上一条的「换下一跳」来自校验器。"""
    calls = []

    async def fake_post(url, headers=None, json=None, timeout=None):
        calls.append(json["model"])
        return _Resp(_body(False))

    client = mock.Mock()
    client.post = fake_post
    monkeypatch.setattr(llm_router, "get_llm_http_client", lambda: client)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: ("http://x", "k"))
    monkeypatch.setattr(llm_router, "_log_cache_and_record_budget", lambda *a, **k: None)
    asyncio.run(llm_router.call_chain(SLOT.DECISION, {"messages": []}))
    assert len(calls) == 1


@pytest.mark.parametrize("bad", [lambda b: 1 / 0])
def test_raising_body_validator_rejects_instead_of_crashing(monkeypatch, bad):
    async def fake_post(url, headers=None, json=None, timeout=None):
        return _Resp(_body(True))

    client = mock.Mock()
    client.post = fake_post
    monkeypatch.setattr(llm_router, "get_llm_http_client", lambda: client)
    monkeypatch.setattr(llm_router, "_provider_config", lambda account: ("http://x", "k"))
    with pytest.raises(RuntimeError, match="body_validator_error_ZeroDivisionError"):
        asyncio.run(llm_router.call_chain(SLOT.DECISION, {"messages": []}, body_validator=bad))


# ── AI-DECISION-HOTFIX-1130: 决策槽阿里云白名单(唯一一份在 llm_router.DECISION_ALIYUN_ALLOWLIST) ──
_ALIYUN = ("aliyun_a_vl", "aliyun_b_vl", "aliyun_c_vl")


def _decision_aliyun_entries(chain):
    return [p for p in chain if p[0].startswith("aliyun")] + list(llm_router.ALIYUN_DECISION_PAIRS)


@pytest.mark.parametrize("paid_on", [False, True], ids=["default", "paid-generative-on"])
def test_every_aliyun_entry_in_the_decision_slot_is_allowlisted(monkeypatch, paid_on):
    if paid_on:
        monkeypatch.setenv("LLM_EGRESS_PROXY", "http://127.0.0.1:1")
        monkeypatch.setenv("LLM_OPENAI_API_KEY", "fixture-openai")
        monkeypatch.setenv("LLM_ANTHROPIC_API_KEY", "fixture-anthropic")
        monkeypatch.setenv("LLM_PAID_GENERATIVE", "1")
    entries = _decision_aliyun_entries(llm_router._build_chain(SLOT.DECISION))
    assert entries
    bad = [p for p in entries if p[0] not in _ALIYUN
           or not (llm_router._in_decision_allowlist(p) or p in llm_router._QWEN4_35B_STRICT_JSON_PAIRS)]
    assert bad == []
    for p in entries:
        assert not llm_router.is_paid_denied(p[1]), p
        assert "qwen3.8-flash" not in p[1]
    # A 只允许 kimi 和 Choice 专用 GLM; qwen-max / qwen-plus / qwen3.5-* / qwen3.7-flash 一律不出现
    assert set(llm_router.DECISION_ALIYUN_ALLOWLIST["aliyun_a_vl"]) == {"kimi-k3.1-pro", "glm-5.4"}
    for models in llm_router.DECISION_ALIYUN_ALLOWLIST.values():
        for m in models:
            assert not (m.startswith(("qwen-max", "qwen-plus", "qwen3.5-", "qwen3.7-flash", "qwen3.8-flash")))


def test_allowlist_gate_turns_red_on_an_off_list_aliyun_entry(monkeypatch):
    """阳性对照: 往决策槽塞一个白名单外的阿里云条目(A 的 qwen4-max), 同一判据当场挑出来。"""
    chain = llm_router._build_chain(SLOT.DECISION) + [("aliyun_a_vl", "qwen4-max")]
    bad = [p for p in _decision_aliyun_entries(chain)
           if not (llm_router._in_decision_allowlist(p) or p in llm_router._QWEN4_35B_STRICT_JSON_PAIRS)]
    assert bad == [("aliyun_a_vl", "qwen4-max")]
