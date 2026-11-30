"""AI-DECISION-HOTFIX-1130: Luna 不可用时决策调用回落 ① B 工作空间决策模型 → ② C 工作空间 → ③ B qwen4-max → ...

真实入口: Orchestrator.match (orchestrator / /execute 用的同一条 Python 决策入口) + 真实 DecisionMatcher +
真实 fallback_combo + 真实 llm_router + 真实脱敏客户端 (_RedactingLLMClient)。只替换最内层 httpx 客户端,
响应形状照搬 2026-11-30 13:57 生产: Luna not_configured, 现有阿里云 chat 条目全部 403。

⛔ 不发真实网络请求、不调 OpenAI: 出口与 OpenAI key 清空, 内层客户端只认下面登记的地址。
"""
import asyncio
import math
from types import SimpleNamespace

import httpx
import pytest
from prometheus_client import REGISTRY

from ai import legacy_exit_metrics as em
from ai import registry
from ai.config import AIConfig
from ai.matcher import fallback_combo as fc
from ai.matcher.decision import LETTERS, DecisionMatcher
from ai.orchestrator import Orchestrator
from common import llm_client, llm_router
from common.llm_metrics import _llm_factory

ROWS = [
    {"id": "1", "intent_code": "INVENTORY_QUERY", "intent_name": "查询库存", "description": "查看原料或成品库存",
     "keywords": None, "intent_category": "WAREHOUSE", "is_active": True, "sensitivity_level": "LOW"},
    {"id": "2", "intent_code": "ORDER_LIST", "intent_name": "订单列表", "description": "查订单", "keywords": None,
     "intent_category": "SALES", "is_active": True, "sensitivity_level": "LOW"},
]
CODES = [r["intent_code"] for r in ROWS]
CFG = AIConfig(decision_business_types="FACTORY", decision_special_options=True, decision_fallback="combo")
B_URL = "https://ws-b-hotfix.test/compatible-mode/v1/systemone"
C_URL = "https://ws-c-hotfix.test/compatible-mode/v1/systemone"
KEYS = {"aliyun_a_vl": "fake-a-key", "aliyun_b_vl": "fake-b-key", "aliyun_c_vl": "fake-c-key"}
PHONE = "13800138000"
#: 阿里云真实 403 的两种形状: 工作区不认这个 key / 免费额度用完
ACCESS_DENIED = {"error": {"message": "Access denied.", "type": "access_denied", "code": "access_denied"},
                 "request_id": "fake-req"}
FREE_TIER_EXHAUSTED = {"error": {"message": "The free tier of the model has been exhausted. If you wish to continue "
                                            "access the model on a paid basis, please disable the \"use free tier only\" "
                                            "mode in the management console.",
                                 "type": "AllocationQuota.FreeTierOnly", "code": "AllocationQuota.FreeTierOnly"}}
WINNER = {"intent": "INVENTORY_QUERY", "act": "NEW_TASK", "purpose": "CURRENT"}


def _resp(status, body, url):
    return httpx.Response(status, json=body, request=httpx.Request("POST", url))


def _owner(headers):
    auth = (headers or {}).get("Authorization", "")
    return next((a for a, k in KEYS.items() if auth == f"Bearer {k}"), None)


class FakeInner:
    """最内层 httpx 客户端。``up`` = 哪些 (账号, 型号或工作区) 今天能答; 其余一律 403。"""

    def __init__(self, up):
        self.up, self.sent = set(up), []

    async def post(self, url, *, json=None, headers=None, timeout=None, **_kw):
        url = str(url)
        acct = _owner(headers)
        if url in (B_URL, C_URL):
            ws_owner = "aliyun_b_vl" if url == B_URL else "aliyun_c_vl"
            self.sent.append((acct, "workspace", url, json))
            if acct != ws_owner or (acct, "workspace") not in self.up:
                return _resp(403, ACCESS_DENIED, url)
            (name, q), = json["questions"].items()
            values = list(q["criteria"])
            win = WINNER[name] if WINNER.get(name) in values else values[0]
            probs = {v: (0.9 if v == win else 0.1 / (len(values) - 1)) for v in values}
            return _resp(200, {"answers": {name: {"choice": win, "probabilities": probs}},
                                             "usage": {"input_tokens": 10, "output_tokens": 1}, "latency_ms": 68}, url)
        if url.endswith("/chat/completions"):
            self.sent.append((acct, json["model"], url, json))
            if (acct, json["model"]) not in self.up:
                return _resp(403, FREE_TIER_EXHAUSTED, url)
            if not json.get("logprobs"):  # 生成短 JSON (粗选 / 目的): 一个合法答复, 两种调用各认各的字段
                content = ('{"purpose": "CURRENT"}' if "交际目的" in json["messages"][0]["content"]
                           else '{"candidates": ["INVENTORY_QUERY"]}')
                return _resp(200, {"choices": [{"message": {"content": content}}],
                                   "usage": {"prompt_tokens": 10, "completion_tokens": 5}}, url)
            return _resp(200, {"choices": [{"message": {"content": "A"}, "logprobs": {"content": [
                {"token": "A", "top_logprobs": [{"token": "A", "logprob": math.log(0.9)},
                                                {"token": "B", "logprob": math.log(0.1)}]}]}}],
                "usage": {"prompt_tokens": 10, "completion_tokens": 1}}, url)
        raise AssertionError("unexpected egress: " + url)

    async def aclose(self):
        return None


class FakeRetriever:
    async def match(self, query, factoryId=None, businessType=None, top_k=None):
        return [SimpleNamespace(intentCode=c) for c in CODES]


class LegacyMustNotRun:
    async def match(self, *a, **k):
        raise AssertionError("退路必须自己给出结论")


@pytest.fixture
def prod_1357(monkeypatch, egress_as_factory_request):
    """13:57 生产形态: 没有 Luna 出口 / key; A/B/C key 与两个工作区地址都配着。"""
    registry.set_registry(registry.RegistrySnapshot())
    for k in ("LLM_EGRESS_PROXY", "LLM_OPENAI_API_KEY", "LLM_ANTHROPIC_API_KEY", "LLM_PAID_GENERATIVE"):
        monkeypatch.delenv(k, raising=False)
    for acct, env in (("aliyun_a_vl", "A"), ("aliyun_b_vl", "B"), ("aliyun_c_vl", "C")):
        monkeypatch.setenv(f"LLM_ALIYUN_{env}_API_KEY", KEYS[acct])
    monkeypatch.setenv("LLM_ALIYUN_DECISION_URL", B_URL)
    monkeypatch.setenv("LLM_ALIYUN_C_DECISION_URL", C_URL)

    async def _on(_factory):
        return True
    monkeypatch.setattr(llm_client, "_egress_redaction_on", _on)
    monkeypatch.setattr(llm_client, "_process_secret_clause_needed", _on)
    import datetime
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 11, 30))
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
    assert llm_router.decision_choice_enabled() is False  # Luna not_configured

    def use(inner):
        client = llm_client._RedactingLLMClient(inner)
        monkeypatch.setattr(llm_router, "_client_for", lambda account: client)
        return inner
    token = _llm_factory.set("F006")
    yield use
    _llm_factory.reset(token)
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
    registry.set_registry(registry.RegistrySnapshot())


def _run(query=f"查库存 {PHONE}"):
    orch = Orchestrator(semantic_matcher=FakeRetriever(), classifier_matcher=FakeRetriever(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=DecisionMatcher(),
                        candidate_retriever=FakeRetriever(), config=CFG)
    return asyncio.run(orch.match(query=query, factoryId="F006", businessType="FACTORY", userId="u", role="operator",
                                  visible_intents=ROWS, history=[], min_confidence=0.7, enable_llm=True))


def _hop(hop, outcome):
    return REGISTRY.get_sample_value("intent_decision_fallback_total", {"hop": hop, "outcome": outcome}) or 0.0


def _workspace_sends(inner):
    return [(a, url, next(iter(body["questions"]))) for a, kind, url, body in inner.sent if kind == "workspace"]


def _assert_redacted(inner):
    """新加的每一跳都经同一个脱敏出口: 号码不出网 (utterance_egress 只抹号码)。"""
    assert inner.sent
    for _a, _k, _u, body in inner.sent:
        assert PHONE not in str(body), "号码原样出网 —— 这一跳没走脱敏出口"


def test_1357_luna_off_and_every_existing_aliyun_entry_403_lands_on_b_workspace(prod_1357):
    """① 能答: 意图 + 动作都由 B 工作空间决策模型给出, 不再掉进澄清。旧链下这条是红的(动作那一半全 403)。"""
    inner = prod_1357(FakeInner(up={("aliyun_b_vl", "workspace")}))
    before = _hop("combo", "EXECUTE")
    res = _run()
    assert res.bestMatch is not None and res.bestMatch.intentCode == "INVENTORY_QUERY"
    assert res.requiresConfirmation is False
    assert _hop("combo", "EXECUTE") == before + 1
    sends = _workspace_sends(inner)
    assert ("aliyun_b_vl", B_URL, "intent") in sends and ("aliyun_b_vl", B_URL, "act") in sends
    # C key 永不打到 B 工作区; 落点是 ① (B 成功后不再问 ②)
    assert all(not (a == "aliyun_c_vl" and u == B_URL) for a, u, _n in sends)
    assert not [s for s in sends if s[1] == C_URL]
    _assert_redacted(inner)


def test_b_workspace_down_falls_to_c_workspace(prod_1357):
    """① 403 → ②: 同一句话, 意图 + 动作都由 C 工作空间给出; 顺序先 B 后 C。"""
    inner = prod_1357(FakeInner(up={("aliyun_c_vl", "workspace")}))
    before = _hop("combo", "EXECUTE")
    res = _run()
    assert res.bestMatch is not None and res.bestMatch.intentCode == "INVENTORY_QUERY"
    assert _hop("combo", "EXECUTE") == before + 1
    sends = _workspace_sends(inner)
    for name in ("intent", "act"):
        order = [u for _a, u, n in sends if n == name]
        assert order[:2] == [B_URL, C_URL], (name, order)
    _assert_redacted(inner)


def test_both_workspaces_down_fall_in_order_to_b_qwen4_max(prod_1357):
    """①② 都 403 → ③ B qwen4-max 读 logprobs (动作与选意图都由它给出); A/C 旧条目一条都不再发。"""
    inner = prod_1357(FakeInner(up={("aliyun_b_vl", "qwen4-max")}))
    before = _hop("qwen_only", "EXECUTE") + _hop("qwen_only", "CLARIFY")
    res = _run()
    assert _hop("qwen_only", "EXECUTE") + _hop("qwen_only", "CLARIFY") == before + 1
    assert res.bestMatch is not None and res.bestMatch.intentCode in CODES
    logprob_sends = [(a, m) for a, m, _u, body in inner.sent if m != "workspace" and body.get("logprobs")]
    assert logprob_sends and logprob_sends[0] == ("aliyun_b_vl", "qwen4-max")
    assert set(logprob_sends) <= {("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017")}
    # 读 logprobs 的调用不会落到 A/C 旧条目, 也不会落到没有读概率实测的 kimi / qwen3.8-max-0902
    assert not [a for a, m, _u, _b in inner.sent if m != "workspace" and a in ("aliyun_a_vl",) and m != "kimi-k3.1-pro"]
    _assert_redacted(inner)
