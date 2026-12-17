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

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")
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
    """意图由 B 工作空间给出; 动作由动作池链头给出，不问工作空间。"""
    inner = prod_1357(FakeInner(up={("aliyun_b_vl", "workspace"), ("aliyun_b_vl", "qwen4-max"), ("aliyun_a_vl", "qwen4-35b-a3b")}))
    before = _hop("combo", "EXECUTE")
    res = _run()
    assert res.bestMatch is not None and res.bestMatch.intentCode == "INVENTORY_QUERY"
    assert res.requiresConfirmation is False
    assert _hop("combo", "EXECUTE") == before + 1
    sends = _workspace_sends(inner)
    assert ("aliyun_b_vl", B_URL, "intent") in sends
    assert not [n for _a, _u, n in sends if n == "act"], "动作题不得再发到工作空间 (HOTFIX2)"
    # C key 永不打到 B 工作区; 落点是 ① (B 成功后不再问 ②)
    assert all(not (a == "aliyun_c_vl" and u == B_URL) for a, u, _n in sends)
    assert not [s for s in sends if s[1] == C_URL]
    _assert_redacted(inner)


def test_b_workspace_down_falls_to_c_workspace(prod_1357):
    """B 工作空间 403 后意图走 C，动作由动作池链头给出。"""
    inner = prod_1357(FakeInner(up={("aliyun_c_vl", "workspace"), ("aliyun_b_vl", "qwen4-max"), ("aliyun_a_vl", "qwen4-35b-a3b")}))
    before = _hop("combo", "EXECUTE")
    res = _run()
    assert res.bestMatch is not None and res.bestMatch.intentCode == "INVENTORY_QUERY"
    assert _hop("combo", "EXECUTE") == before + 1
    sends = _workspace_sends(inner)
    order = [u for _a, u, n in sends if n == "intent"]
    assert order[:2] == [B_URL, C_URL], order
    assert not [n for _a, _u, n in sends if n == "act"]
    _assert_redacted(inner)


def test_both_workspaces_down_use_action_pool_and_clarify(prod_1357):
    """两个工作空间不可用时动作走已验证池，已退役的 B 型号不被调用。"""
    inner = prod_1357(FakeInner(up={("aliyun_a_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-max")}))
    before = _hop("buttons", "CLARIFY")
    res = _run()
    assert _hop("buttons", "CLARIFY") == before + 1
    assert res.bestMatch is None
    logprob_sends = [(a, m) for a, m, _u, body in inner.sent if m != "workspace" and body.get("logprobs")]
    assert logprob_sends and logprob_sends[0] == llm_router._LOGPROB_ORDER[0]
    assert set(logprob_sends) <= set(llm_router._LOGPROB_ORDER)
    assert not set(logprob_sends) & {("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017")}
    assert all("kimi" not in m and m != "qwen3.8-max-0902" for _a, m in logprob_sends)
    _assert_redacted(inner)


@pytest.mark.parametrize('account', ['aliyun_a_vl', 'aliyun_b_vl'])
@pytest.mark.parametrize('switch', ['0', '1'])
@pytest.mark.parametrize('slot,reason', [
    # 无 chat 核实闸的槽: 只有计费闸能拦, 拦的理由必须是 not_allowlisted (原 H1 场景)。
    ('REASONING', 'not_allowlisted'),
    ('SIMPLE_TEXT', 'not_allowlisted'),
])
def test_configured_action_pair_refused_outside_action(prod_1357, monkeypatch, account, switch, slot, reason):
    from common import ai_level_context
    pair = (account, 'qwen4-35b-a3b')
    monkeypatch.setenv('LLM_ACTION_POOL_B_QWEN4', switch)
    monkeypatch.setattr(ai_level_context, 'configured_chain', lambda _: [pair])
    inner = prod_1357(FakeInner(up={pair}))
    with pytest.raises(llm_router.LLMChainExhausted, match=reason):
        asyncio.run(llm_router.call_chain(getattr(llm_router.SLOT, slot), {'messages': [{'role': 'user', 'content': 'test'}]}))
    assert inner.sent == []
    # 缺少明确槽位时，直接判定仍拒绝该组合。
    assert llm_router._refuse_reason(*pair) == 'not_allowlisted'


@pytest.mark.parametrize('account', ['aliyun_c_vl', 'aliyun_b_vl'])
@pytest.mark.parametrize('slot', [llm_router.SLOT.CHAT, llm_router.SLOT.EXTRACTION])
def test_configured_qwen4_text_fallback_is_allowed_with_b_action_switch_off(prod_1357, monkeypatch, account, slot):
    from common import ai_level_context
    pair = (account, 'qwen4-35b-a3b')
    monkeypatch.setenv('LLM_ACTION_POOL_B_QWEN4', '0')
    monkeypatch.setattr(ai_level_context, 'configured_chain', lambda _: [pair])
    inner = prod_1357(FakeInner(up={pair}))
    asyncio.run(llm_router.call_chain(slot, {'messages': [{'role': 'user', 'content': 'test'}]}))
    assert [(a, m) for a, m, _, _ in inner.sent] == [pair]
    assert llm_router._refuse_reason(*pair) == 'not_allowlisted'


@pytest.mark.parametrize('slot', [llm_router.SLOT.CHAT, llm_router.SLOT.EXTRACTION])
def test_a_qwen4_cannot_be_reintroduced_by_a_configured_text_chain(prod_1357, monkeypatch, slot):
    from common import ai_level_context
    pair = ('aliyun_a_vl', 'qwen4-35b-a3b')
    monkeypatch.setattr(ai_level_context, 'configured_chain', lambda _: [pair])
    inner = prod_1357(FakeInner(up={pair}))
    assert llm_router._slot_refuse_reason(slot, *pair) == 'not_allowlisted'
    with pytest.raises(llm_router.LLMChainExhausted, match=f'{slot.value}_unverified'):
        asyncio.run(llm_router.call_chain(slot, {'messages': [{'role': 'user', 'content': 'test'}]}))
    assert not inner.sent
    assert pair in llm_router._action_logprob_chain()


def test_action_gate_switch_off_and_general_sets(monkeypatch):
    import datetime
    monkeypatch.setenv('LLM_ACTION_POOL_B_QWEN4', '0')
    token = llm_router._ACTION_LOGPROB_CONTEXT.set(True)
    try:
        for pair in llm_router._QWEN4_35B_PAIRS:
            assert pair not in llm_router._ALIYUN_FREE_QUOTA
            assert pair not in llm_router._MINIMAL_SAFE_SET
            expected = 'not_allowlisted' if pair[0] == 'aliyun_b_vl' else None
            assert llm_router._refuse_reason(*pair, today=datetime.date(2026, 11, 30)) == expected
            with pytest.raises(ValueError):
                llm_router._validate_free_quota_chain('test', [pair])
    finally:
        llm_router._ACTION_LOGPROB_CONTEXT.reset(token)


@pytest.mark.parametrize('configured', [False, True])
def test_action_pool_obeys_factory_route(prod_1357, monkeypatch, configured):
    from common import ai_level_context
    monkeypatch.setenv('LLM_ACTION_POOL_B_QWEN4', '1')
    monkeypatch.setattr(ai_level_context, 'configured_chain', lambda _: [('aliyun_c_vl', 'kimi-k3.1-pro')] if configured else None)
    inner = prod_1357(FakeInner(up=set()))
    token = llm_router._ACTION_LOGPROB_CONTEXT.set(True)
    try:
        with pytest.raises(llm_router.LLMChainExhausted):
            asyncio.run(llm_router.call_chain(llm_router.SLOT.DECISION, {'messages': [{'role': 'user', 'content': 'test'}], 'logprobs': True}, free_decision_logprobs_only=True))
    finally:
        llm_router._ACTION_LOGPROB_CONTEXT.reset(token)
    assert [(a, m) for a, m, _, _ in inner.sent] == ([] if configured else llm_router._action_logprob_chain())


@pytest.mark.parametrize("missing", [False, True])
def test_action_pool_usage_logged_from_real_entry(prod_1357, monkeypatch, caplog, missing):
    import logging
    pair = ("aliyun_a_vl", "qwen4-35b-a3b")
    class UsageInner(FakeInner):
        async def post(self, *args, **kwargs):
            response = await super().post(*args, **kwargs)
            if missing and response.status_code == 200:
                body = response.json()
                body.pop("usage", None)
                return _resp(200, body, str(response.request.url))
            return response
    prod_1357(UsageInner(up={pair}))
    monkeypatch.setattr(llm_router, "_action_logprob_chain", lambda: [pair])
    caplog.set_level(logging.INFO, logger=llm_router.__name__)
    token = llm_router._ACTION_LOGPROB_CONTEXT.set(True)
    try:
        asyncio.run(llm_router.call_chain(llm_router.SLOT.DECISION, {"messages": [{"role": "user", "content": "test"}], "logprobs": True}, free_decision_logprobs_only=True))
    finally:
        llm_router._ACTION_LOGPROB_CONTEXT.reset(token)
    lines = [r.message for r in caplog.records if "ACTION_POOL_USAGE" in r.message]
    expected = "usage=missing" if missing else "prompt_tokens=10 completion_tokens=1"
    assert len(lines) == 1 and expected in lines[0] and "account=aliyun_a_vl model=qwen4-35b-a3b" in lines[0]


# ======================================================================
# AI-DECISION-HOTFIX2-1130: 动作题不再问工作空间, 只走 DECISION logprobs 链
# ======================================================================
from ai import api  # noqa: E402
from ai.dto import IntentMatchRequest  # noqa: E402

#: 2026-11-30 organizer 在 47 上只读实测 (合成问句): 工作空间 decision-model 对动作题的 P(NEED_CLARIFY)。
#: 两条阴性句 47 上没量工作空间读数, 这里取 0.95 (同样偏「先问」), 不影响判据: 阴性两条看 logprobs 链。
WS_ACT_CLARIFY = {"查库存": 0.87, "今天的生产统计": 0.91, "看看工序列表": 0.90,
                  "帮我把那个改一下": 0.95, "把它删了": 0.95}
#: 同一提示走 DECISION logprobs 链 (B qwen4-max) 的实测读数
LOGPROB_ACT = {"查库存": {"NEW_TASK": 0.947, "NEED_CLARIFY": 0.053},
               "今天的生产统计": {"NEW_TASK": 0.988, "NEED_CLARIFY": 0.009},
               "看看工序列表": {"NEW_TASK": 0.98, "NEED_CLARIFY": 0.014},
               "帮我把那个改一下": {"NEED_CLARIFY": 0.997, "NEW_TASK": 0.003},
               "把它删了": {"NEED_CLARIFY": 0.976, "NEW_TASK": 0.024}}
ACT_QUESTION = "这句话在对话中是什么动作"
#: HOTFIX3: 47 实测 B 工作空间对目的题 (bc85 那套提示) 的分布
WS_PURPOSE = {"查库存": {"CURRENT": 0.88, "UNRESOLVED": 0.08, "CONSULTATION": 0.03, "INFORMATION_ONLY": 0.01},
              "今天的生产统计": {"CURRENT": 0.78, "UNRESOLVED": 0.11, "CONSULTATION": 0.08, "INFORMATION_ONLY": 0.02},
              "看看工序列表": {"CURRENT": 0.72, "UNRESOLVED": 0.18, "CONSULTATION": 0.07, "INFORMATION_ONLY": 0.02},
              "帮我把那个改一下": {"CURRENT": 0.54, "UNRESOLVED": 0.28, "CONSULTATION": 0.15},
              "把它删了": {"CURRENT": 0.47, "UNRESOLVED": 0.34, "CONSULTATION": 0.15}}
#: HOTFIX3: 47 16:07 同时实测, qwen4-max 对目的题的 content 被截断 ⇒ parse_request_purpose 返回 None
TRUNCATED_PURPOSE = ('{"purpose', '{"purpose": "')


def _which(text):
    hits = [q for q in LOGPROB_ACT if f"用户说：{q}" in text]
    assert len(hits) == 1, hits
    return hits[0]


class Measured47(FakeInner):
    """B 工作空间、A action pool 和 B qwen4-max 可答; 动作分布使用 47 实测夹具。意图仍由工作空间选 INVENTORY_QUERY。

    HOTFIX3: 照 47 16:07 日志, DECISION 链对目的题生成的 JSON 一律非法 (bad_request_purpose_json);
    ``purpose_ws_up=False`` 时工作空间对目的题也 403。
    """

    def __init__(self, purpose_ws_up=True):
        super().__init__(up={("aliyun_b_vl", "workspace"), ("aliyun_b_vl", "qwen4-max"),
                             ("aliyun_a_vl", "qwen4-35b-a3b")})
        self.purpose_ws_up, self.truncated = purpose_ws_up, 0

    async def post(self, url, *, json=None, headers=None, timeout=None, **kw):
        url = str(url)
        if url in (B_URL, C_URL) and "purpose" in (json or {}).get("questions", {}):
            acct = _owner(headers)
            self.sent.append((acct, "workspace", url, json))
            if not self.purpose_ws_up or url != B_URL or acct != "aliyun_b_vl":
                return _resp(403, ACCESS_DENIED, url)
            dist = WS_PURPOSE[_which(str(json))]
            probs = {v: dist.get(v, 0.0) for v in json["questions"]["purpose"]["criteria"]}
            return _resp(200, {"answers": {"purpose": {"choice": max(probs, key=probs.get), "probabilities": probs}},
                               "usage": {"input_tokens": 10, "output_tokens": 1}, "latency_ms": 70}, url)
        if (url.endswith("/chat/completions") and not json.get("logprobs")
                and "交际目的" in json["messages"][0]["content"]):
            acct = _owner(headers)
            self.sent.append((acct, json["model"], url, json))
            if (acct, json["model"]) not in self.up:
                return _resp(403, FREE_TIER_EXHAUSTED, url)
            self.truncated += 1  # 47 实测形状: qwen4-max 的目的 JSON 被截断
            content = TRUNCATED_PURPOSE[self.truncated % len(TRUNCATED_PURPOSE)]
            return _resp(200, {"choices": [{"message": {"content": content}}],
                               "usage": {"prompt_tokens": 10, "completion_tokens": 32}}, url)
        if url == B_URL and _owner(headers) == "aliyun_b_vl" and "act" in (json or {}).get("questions", {}):
            self.sent.append(("aliyun_b_vl", "workspace", url, json))
            q = _which(str(json))
            values = list(json["questions"]["act"]["criteria"])
            rest = (1 - WS_ACT_CLARIFY[q]) / (len(values) - 1)
            probs = {v: (WS_ACT_CLARIFY[q] if v == "NEED_CLARIFY" else rest) for v in values}
            return _resp(200, {"answers": {"act": {"choice": "NEED_CLARIFY", "probabilities": probs}},
                               "usage": {"input_tokens": 10, "output_tokens": 1}, "latency_ms": 68}, url)
        if url.endswith("/chat/completions") and json.get("logprobs") and ACT_QUESTION in str(json["messages"]):
            acct = _owner(headers)
            self.sent.append((acct, json["model"], url, json))
            if (acct, json["model"]) not in self.up:
                return _resp(403, FREE_TIER_EXHAUSTED, url)
            dist = LOGPROB_ACT[_which(json["messages"][1]["content"])]
            top = [{"token": LETTERS[fc.ACTS.index(a)], "logprob": math.log(p)} for a, p in dist.items()]
            return _resp(200, {"choices": [{"message": {"content": top[0]["token"]},
                                            "logprobs": {"content": [{"token": top[0]["token"], "top_logprobs": top}]}}],
                               "usage": {"prompt_tokens": 10, "completion_tokens": 1}}, url)
        return await super().post(url, json=json, headers=headers, timeout=timeout, **kw)


QT = {}  # 入口 → 最近一次结果的 questionType (目的 CURRENT ⇒ OPERATIONAL_COMMAND, orchestrator._resolve_decision)


def _via_orchestrator(query, _monkeypatch):
    res = _run(query)
    QT["last"] = None if res.questionType is None else getattr(res.questionType, "value", res.questionType)
    return None if res.bestMatch is None else res.bestMatch.intentCode


def _via_http_route(query, monkeypatch):
    """流式入口: Java SseStreamingService → AIIntentServiceImpl.recognizeIntentWithConfidence →
    PythonAiMatcherClient.match → POST /api/ai/intent/match (ai.api.match_intent)。/execute 也走这条路由。"""
    rows = [dict(r, business_type="FACTORY", factory_id="F006") for r in ROWS]
    orch = Orchestrator(semantic_matcher=FakeRetriever(), classifier_matcher=FakeRetriever(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=DecisionMatcher(),
                        candidate_retriever=FakeRetriever(), config=CFG)
    monkeypatch.setattr(api, "get_current_snapshot", lambda: SimpleNamespace(rows=rows))
    monkeypatch.setattr(api, "_get_orchestrator", lambda request: orch)
    request = SimpleNamespace(state=SimpleNamespace(auth_method="internal", factory_id="F006"))
    body = IntentMatchRequest(query=query, factoryId="F006", businessType="FACTORY", userId="u", role="operator")
    response = asyncio.run(api.match_intent(request, body))
    assert response["success"], response
    QT["last"] = response["data"].get("questionType")
    best = response["data"].get("bestMatch")
    return None if best is None else best["intentCode"]


def _post_match(monkeypatch, query):
    from common.middleware.correlation import CorrelationIdMiddleware
    from fastapi import FastAPI
    from fastapi.testclient import TestClient

    rows = [dict(r, business_type="FACTORY", factory_id="F006") for r in ROWS]
    orch = Orchestrator(semantic_matcher=FakeRetriever(), classifier_matcher=FakeRetriever(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=DecisionMatcher(),
                        candidate_retriever=FakeRetriever(), config=CFG)
    monkeypatch.setattr(api, "get_current_snapshot", lambda: SimpleNamespace(rows=rows))
    monkeypatch.setattr(api, "_get_orchestrator", lambda request: orch)
    app = FastAPI()
    app.add_middleware(CorrelationIdMiddleware)
    app.include_router(api.router)

    @app.middleware("http")
    async def identity(request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = "F006"
        return await call_next(request)

    with TestClient(app) as client:
        response = client.post("/api/ai/intent/match", json=dict(
            query=query, factoryId="F006", businessType="FACTORY", userId="u", role="operator"))
    return response


@pytest.mark.parametrize("reason", ["ROUTES_EXHAUSTED", "FALLBACK_TIMEOUT", None])
def test_b879_decision_metadata(prod_1357, monkeypatch, caplog, reason):
    """Real matcher, fallback and router, with only offline providers."""
    private = "B879_PRIVATE_REPLY_CANARY"
    inner = prod_1357(FakeInner([] if reason == "ROUTES_EXHAUSTED" else [
        ("aliyun_b_vl", "workspace"), ("aliyun_b_vl", "qwen4-max"),
        ("aliyun_a_vl", "qwen4-35b-a3b"),
    ]))
    if reason == "FALLBACK_TIMEOUT":
        async def timeout(*args, **kwargs):
            raise asyncio.TimeoutError(private)

        monkeypatch.setattr(fc, "aliyun_intent", timeout)
    with caplog.at_level("INFO"):
        response = _post_match(monkeypatch, "查库存")
    body = response.json()
    assert inner.sent and body["success"]
    if reason:
        assert body.get("degraded") is True
        assert body["degradedReason"] == reason
    else:
        assert "degraded" not in body and "degradedReason" not in body
        assert body["data"]["bestMatch"]["intentCode"] == "INVENTORY_QUERY"
    assert body["corrId"] == response.headers["X-Correlation-ID"]
    assert f'intent_decision_result corr={body["corrId"]} ' in caplog.text
    assert private not in caplog.text and private not in response.text
    assert "_degraded_reason" not in (body["data"].get("decisionTrace") or {})


def test_b879_diagnostic_failure_preserves_fallback(prod_1357, monkeypatch):
    """A broken diagnostic write cannot replace the decision-chain fallback."""
    prod_1357(FakeInner([]))
    baseline = _post_match(monkeypatch, "查库存").json()

    class BrokenDiagnostic(dict):
        def __setitem__(self, key, value):
            if key == "_degraded_reason":
                raise RuntimeError("diagnostic failure")
            return super().__setitem__(key, value)

        def setdefault(self, key, default=None):
            if key == "_degraded_reason":
                raise RuntimeError("diagnostic failure")
            return super().setdefault(key, default)

    def start_broken():
        trace = BrokenDiagnostic()
        em._decision_trace.set(trace)
        return trace

    monkeypatch.setattr(em, "start_decision_trace", start_broken)
    broken = _post_match(monkeypatch, "查库存").json()
    assert baseline["success"] and broken["success"]
    for key in ("bestMatch", "requiresConfirmation", "matchMethod", "topCandidates"):
        assert broken["data"][key] == baseline["data"][key]


def test_b879_concurrent_route_failure_state_is_isolated(monkeypatch):
    from fastapi import FastAPI
    from ai.dto import IntentMatchResultDto

    both_started = None
    count = 0

    async def fake_match(_request, body):
        nonlocal both_started, count
        if both_started is None:
            both_started = asyncio.Event()
        if body.query == "failure":
            em.note_decision_failure(asyncio.TimeoutError())
        count += 1
        if count == 2:
            both_started.set()
        await asyncio.wait_for(both_started.wait(), 5)
        return IntentMatchResultDto()

    monkeypatch.setattr(api, "_do_match", fake_match)
    app = FastAPI()
    app.include_router(api.router)

    @app.middleware("http")
    async def identity(request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = "F006"
        return await call_next(request)

    async def run():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
            async def post(query):
                return await client.post("/api/ai/intent/match", json=dict(
                    query=query, factoryId="F006", businessType="FACTORY", userId="u", role="operator"))
            return await asyncio.gather(post("failure"), post("normal"))

    failed, normal = asyncio.run(run())
    assert failed.status_code == normal.status_code == 200
    assert failed.json()["degradedReason"] == "FALLBACK_TIMEOUT"
    assert "degraded" not in normal.json()


def test_defaults_intent_testclient_keeps_workspace_and_action(prod_1357, monkeypatch):
    for key in ("LLM_ALIYUN_ENABLED", "LLM_ALIYUN_DECISION_ENABLED"):
        monkeypatch.delenv(key, raising=False)
    inner = prod_1357(Measured47())
    response = _post_match(monkeypatch, "查库存")
    assert response.json()["data"]["bestMatch"]["intentCode"] == "INVENTORY_QUERY"
    sends = _workspace_sends(inner)
    assert ("aliyun_b_vl", B_URL, "intent") in sends
    assert ("aliyun_b_vl", B_URL, "purpose") in sends
    assert any(a == "aliyun_a_vl" and m == "qwen4-35b-a3b" and body.get("logprobs")
               for a, m, url, body in inner.sent)
    assert all(a in KEYS and m != "qwen3:8b" for a, m, url, body in inner.sent)


ENTRIES = {"orchestrator_match": _via_orchestrator, "http_route_used_by_stream": _via_http_route}


#: ⚠ ids 一律 ASCII: CI 跑 -k "not e2e", 中文 id 转义后 (帮 = 帮) 含 e2e 会被吞掉
CASES = [("查库存", "EXECUTE"), ("今天的生产统计", "EXECUTE"), ("看看工序列表", "EXECUTE"),
         ("帮我把那个改一下", "CLARIFY"), ("把它删了", "CLARIFY")]
CASE_IDS = ["inventory", "prod_stats", "process_list", "neg_change_that", "neg_delete_it"]
ENTRY_IDS = list(ENTRIES)


@pytest.mark.parametrize("entry", list(ENTRIES), ids=ENTRY_IDS)
@pytest.mark.parametrize("query,expected", CASES, ids=CASE_IDS)
def test_hotfix2_act_reads_logprobs_chain_not_workspace(prod_1357, monkeypatch, entry, query, expected):
    """Luna 没配: 普通读请求必须 EXECUTE (工作空间对动作题一律偏 NEED_CLARIFY 0.87–0.91, 按 logprobs 校准的
    0.2 阈值会全进澄清); 指代不明的两句仍须 CLARIFY。动作题一次都不发到工作空间, 选意图仍由工作空间给。
    HOTFIX3: DECISION 链对目的题一律截断 JSON (47 16:07 实测), 目的由 B 工作空间给出。"""
    inner = prod_1357(Measured47())
    before = {o: _hop("combo", o) for o in ("EXECUTE", "CLARIFY")}
    code = ENTRIES[entry](query, monkeypatch)
    after = {o: _hop("combo", o) for o in ("EXECUTE", "CLARIFY")}
    other = "CLARIFY" if expected == "EXECUTE" else "EXECUTE"
    assert after[expected] == before[expected] + 1, (entry, query, before, after)
    assert after[other] == before[other], (entry, query, before, after)
    if expected == "EXECUTE":
        assert code == "INVENTORY_QUERY"
        # HOTFIX3: 拿到目的 CURRENT ⇒ 结果标成操作指令; 目的为 None (47a2 生产) 时这里是 None
        assert QT["last"] == "OPERATIONAL_COMMAND", (entry, query, QT["last"])
    sends = _workspace_sends(inner)
    assert ("aliyun_b_vl", B_URL, "intent") in sends
    assert not [n for _a, _u, n in sends if n == "act"], "动作题发到了工作空间"
    acts = [(a, m) for a, m, _u, b in inner.sent
            if m != "workspace" and b.get("logprobs") and ACT_QUESTION in str(b["messages"])]
    assert acts and acts[0] == llm_router._LOGPROB_ORDER[0] and acts[0][1] != "workspace" and (acts[0][0] != "aliyun_b_vl" or acts[0][1] == llm_router.ALIYUN_B_DECISION_PAIR[1])
    # HOTFIX3: 目的题问到了 B 工作空间 (它答出了目的, 截断 JSON 的 DECISION 链不再是唯一来源)
    assert ("aliyun_b_vl", B_URL, "purpose") in sends


@pytest.mark.parametrize("switch", ["0", "1"])
@pytest.mark.parametrize("entry", list(ENTRIES), ids=ENTRY_IDS)
@pytest.mark.parametrize("query", [case[0] for case in CASES[:3]], ids=CASE_IDS[:3])
def test_hotfix2_pool_unavailable_workspace_clarifies_ordinary_reads(prod_1357, monkeypatch, entry, query, switch):
    monkeypatch.setenv("LLM_ACTION_POOL_B_QWEN4", switch)
    inner = Measured47()
    inner.up = {(a, m) for a, m in inner.up if m == "workspace"}
    inner = prod_1357(inner)
    before = {o: _hop("combo", o) for o in ("EXECUTE", "CLARIFY")}
    ENTRIES[entry](query, monkeypatch)
    assert _hop("combo", "CLARIFY") == before["CLARIFY"] + 1
    assert _hop("combo", "EXECUTE") == before["EXECUTE"]
    assert ("aliyun_b_vl", B_URL, "act") in _workspace_sends(inner)


def test_hotfix3_purpose_comes_from_workspace_when_decision_chain_json_is_truncated(prod_1357):
    """直接看目的: DECISION 链截断 JSON ⇒ 工作空间 B 给出 CURRENT (47 实测 0.88), 没有发生生成调用以外的造假。"""
    from ai.matcher.decision import RequestPurpose
    prod_1357(Measured47())
    got = asyncio.run(DecisionMatcher().request_purpose("查库存", "operator", []))
    assert got == RequestPurpose.CURRENT


@pytest.mark.parametrize("entry", list(ENTRIES), ids=ENTRY_IDS)
def test_hotfix3_purpose_workspace_and_chain_both_fail_reports_unavailable(prod_1357, monkeypatch, entry):
    """工作空间对目的题 403 (①B ②C 都问过) + DECISION 链截断 JSON: 入口拿到的目的如实为 None (原失败语义:
    request_purpose 返回 None, 由下游按「没有目的信号」处理), 不造一个目的出来。
    注: 工作空间 403 会让该账号熔断, 同一轮的选意图随之改走 logprobs 链 —— llm_router 现有熔断语义, 不在本卡改;
    所以这里断言的是目的信号本身, 不断言最终 outcome (它取决于意图链桩的形状)。"""
    inner = prod_1357(Measured47(purpose_ws_up=False))
    seen = []
    real = DecisionMatcher.request_purpose

    async def spy(self, *a, **k):
        out = await real(self, *a, **k)
        seen.append(out)
        return out
    monkeypatch.setattr(DecisionMatcher, "request_purpose", spy)
    ENTRIES[entry]("查库存", monkeypatch)
    assert seen, "入口没有问目的 —— 这条测试没测到东西"
    assert seen == [None] * len(seen), seen
    assert inner.truncated >= 1  # DECISION 链确实被问到并返回了截断 JSON
    assert [u for _a, u, n in _workspace_sends(inner) if n == "purpose"][:2] == [B_URL, C_URL]


def test_b_free_quota_action_third_hop_and_skip(prod_1357, monkeypatch):
    monkeypatch.setenv("LLM_ACTION_POOL_B_QWEN4", "1")
    pairs = [(f"aliyun_{a}_vl", "qwen4-35b-a3b") for a in ("a", "c", "b")]
    assert llm_router._action_logprob_chain() == pairs
    inner = prod_1357(FakeInner(up={pairs[2], ("aliyun_b_vl", "workspace")}))
    monkeypatch.setattr(llm_router, "_quota_should_skip", lambda key: key in {"/".join(p) for p in pairs[:2]})
    before = _hop("combo", "EXECUTE")
    res = _run()
    assert res.bestMatch is not None and not res.requiresConfirmation
    assert _hop("combo", "EXECUTE") == before + 1
    assert [(a, m) for a, m, _, body in inner.sent if body.get("logprobs")] == [pairs[2]]
    assert not any(name == "act" for _, _, name in _workspace_sends(inner))


def test_b_free_quota_exhausted_records_skip_then_workspace(prod_1357, monkeypatch):
    monkeypatch.setenv("LLM_ACTION_POOL_B_QWEN4", "1")
    pairs = [(f"aliyun_{a}_vl", "qwen4-35b-a3b") for a in ("a", "c", "b")]
    inner = prod_1357(FakeInner(up={("aliyun_b_vl", "workspace")}))
    recorded = []
    monkeypatch.setattr(llm_router, "_quota_should_skip", lambda key: key in {"/".join(p) for p in pairs[:2]})
    monkeypatch.setattr(llm_router, "_quota_record_exhausted", recorded.append)
    _run()
    assert "/".join(pairs[2]) in recorded
    assert any(name == "act" and a == "aliyun_b_vl" for a, _, name in _workspace_sends(inner))


def test_action_pool_switch_default_and_on(monkeypatch, caplog):
    monkeypatch.delenv("LLM_ACTION_POOL_B_QWEN4", raising=False)
    expected = [(f"aliyun_{a}_vl", "qwen4-35b-a3b") for a in ("a", "c", "b")]
    assert llm_router._action_logprob_chain() == expected[:2]
    monkeypatch.setenv("LLM_ACTION_POOL_B_QWEN4", "1")
    with caplog.at_level("INFO", logger="common.llm_router"):
        assert llm_router._action_logprob_chain() == expected
    assert "ACTION_LOGPROB_POOL" in caplog.text
    for slot in llm_router.SLOT:
        if slot not in (llm_router.SLOT.CHAT, llm_router.SLOT.EXTRACTION, llm_router.SLOT.INSIGHTS, llm_router.SLOT.REVIEW,
                         llm_router.SLOT.VL, llm_router.SLOT.CHART, llm_router.SLOT.MAPPER, llm_router.SLOT.DECISION):
            assert not set(expected).intersection(llm_router._build_chain(slot)), slot
        else:
            # 文本回落只用 C、B, 顺序 C → B; A 的 35B(12-11 两次 403)不进任何文本链
            assert [p for p in llm_router._build_chain(slot) if p in expected] == [expected[1], expected[2]], slot


def test_action_only_excluded_from_injected_decision_pool(monkeypatch):
    pairs = list(llm_router._QWEN4_35B_PAIRS)
    monkeypatch.setitem(llm_router._SLOT_POOLS, llm_router.SLOT.DECISION,
                        list(llm_router._SLOT_POOLS[llm_router.SLOT.DECISION]) + pairs)
    chain = llm_router._build_chain(llm_router.SLOT.DECISION)
    # 12-11 (DECISION-JSON-FREE-1211): C、B 现在是短 JSON 的免费尾巴(链末, 且只出现一次); A 的 35B 仍只属动作池, 不进
    assert ("aliyun_a_vl", "qwen4-35b-a3b") not in chain
    assert chain[-2:] == [("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")] or         chain[-3:-1] == [("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")]
    assert chain.count(("aliyun_c_vl", "qwen4-35b-a3b")) == 1 and chain.count(("aliyun_b_vl", "qwen4-35b-a3b")) == 1


@pytest.mark.parametrize('switch', ['0', '1'])
@pytest.mark.parametrize('workspace_up', [False, True])
def test_combo_b_chat_models_never_receive_action_or_intent(prod_1357, monkeypatch, switch, workspace_up):
    monkeypatch.setenv('LLM_ACTION_POOL_B_QWEN4', switch)
    old = {('aliyun_b_vl', 'qwen4-max'), ('aliyun_b_vl', 'deepseek-v4.1-flash-1017')}
    assert old <= set(llm_router._build_chain(llm_router.SLOT.DECISION))
    up = old | ({('aliyun_b_vl', 'workspace'), ('aliyun_c_vl', 'workspace')} if workspace_up else set())
    if switch == '1':
        up.add(('aliyun_b_vl', 'qwen4-35b-a3b'))
    inner = prod_1357(FakeInner(up=up))
    asyncio.run(fc.run_fallback(DecisionMatcher(), '查库存', 'operator', ROWS, [], {}, fc.FallbackThresholds()))
    b_sent = [(a, m, next(iter(body['questions'])) if m == 'workspace' else 'act' if ACT_QUESTION in str(body) else 'intent')
              for a, m, _, body in inner.sent if a == 'aliyun_b_vl']
    assert sorted(b_sent) == sorted([('aliyun_b_vl', 'workspace', 'intent')]
                                    + ([('aliyun_b_vl', 'qwen4-35b-a3b', 'act')] if switch == '1' else
                                       [('aliyun_b_vl', 'workspace', 'act')]))


@pytest.mark.parametrize("key", ["01", "1.0", " 1", "0", "3"])
def test_local_compact_rejects_noncanonical_index(key):
    import json

    _, parse = llm_router._choice_request("test", [("A", "a"), ("B", "b")], "intent", compact=True)
    assert parse('{"probabilities":{"1":1}}') == {"A": 1, "B": 0}
    assert parse(json.dumps({"probabilities": {"1": 1, key: 0}})) is None


@pytest.mark.parametrize("name", ["purpose", "read_set", "purpose_write_intent"])
def test_glm_workspace_off_other_choices_stay_local(monkeypatch, name):
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")
    monkeypatch.setenv("AI_DECISION_GLM_ENABLED", "1")
    monkeypatch.setattr(llm_router, "_glm_accounts", lambda: pytest.fail("unexpected GLM"))

    async def local(state, choices, *, name, timeout):
        return {name: timeout}

    monkeypatch.setattr(llm_router, "local_choice", local)
    assert asyncio.run(llm_router.call_aliyun_decision_choice("s", [("A", "a")], name=name)) == {name: 2}


@pytest.mark.parametrize("budget, local_slow", [(5.0, False), (0.4, True)])
def test_glm_slow_a_reserves_local_and_classifies_timeout(monkeypatch, budget, local_slow):
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")
    monkeypatch.setenv("AI_DECISION_GLM_ENABLED", "1")
    monkeypatch.setattr(llm_router, "_glm_accounts", lambda: ["aliyun_a_vl"])
    calls = []

    async def choice(state, choices, name, timeout, account):
        calls.append((account, timeout))
        if account or local_slow:
            await asyncio.sleep(5)
        return {"A": 1}

    monkeypatch.setattr(llm_router, "_typed_choice", choice)
    request = llm_router.call_aliyun_decision_choice("s", [("A", "a")], timeout=budget)
    if local_slow:
        with pytest.raises(llm_router.LLMChainExhausted) as exc:
            asyncio.run(request)
        assert exc.value.errors == ["aliyun_a_vl: timeout", "local: timeout"]
    else:
        assert asyncio.run(request) == {"A": 1}
    assert [account for account, _ in calls] == ["aliyun_a_vl", None]
    assert 0 < calls[0][1] <= budget / 2
    assert 0 < calls[1][1] <= budget - calls[0][1]
    if not local_slow:
        assert calls[1][1] >= 2


@pytest.mark.parametrize("case", ["off", "valid", "partial", "sum", "malformed", "403", "429", "missing", "404", "primary",
                                  "local_full", "local_wrong", "local_sum"])
def test_glm_choice_route(prod_1357, monkeypatch, caplog, case):
    import json
    from common import llm_egress_audit, llm_metrics

    # 模拟额度尚在时的多账号故障转移，保留 403/429 后换账号的完整断言。
    account, model = "aliyun_a_vl", "glm-5.4"
    policy = llm_router.DECISION_ALIYUN_ALLOWLIST["aliyun_c_vl"][model]
    monkeypatch.setitem(llm_router.DECISION_ALIYUN_ALLOWLIST[account], model, policy)
    monkeypatch.setitem(llm_router._SAFE_MODELS, (account, model), policy[1])

    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "0")
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "1" if case == "404" else "0")
    local_only = case == "off" or case.startswith("local_")
    monkeypatch.setenv("AI_DECISION_GLM_ENABLED", "0" if local_only else "1")
    monkeypatch.setenv("AI_DECISION_ACTION_PRIMARY", "b" if case == "primary" else "qwen")
    caplog.set_level("INFO", logger=fc.logger.name)
    monkeypatch.setenv("LLM_LOCAL_CANADA_API_KEY", "offline")
    monkeypatch.setenv("AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES", "1")
    if case == "missing":
        monkeypatch.setenv("LLM_ALIYUN_A_BASE_URL", "")
        monkeypatch.setenv("LLM_ALIYUN_C_API_KEY", "")
    audit, sent, workspaces = [], [], []
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_enqueue", lambda _: None)
    monkeypatch.setattr(llm_egress_audit, "record_egress", audit.append)
    caplog.set_level("INFO", logger=llm_router.__name__)

    def respond(req):
        body = json.loads(req.content)
        model = body["model"]
        if "questions" in body:
            workspaces.append(str(req.url))
            return httpx.Response(404, json={"error": {"code": "model_not_found"}})
        if model not in ("glm-5.4", "qwen3:8b"):
            return httpx.Response(503)
        text = body["messages"][0]["content"]
        if "questions" not in text:
            return httpx.Response(200, json={"choices": [{"message": {"content": '{"purpose":"CURRENT"}'}}]})
        (name, question), = json.loads(text)["questions"].items()
        account = _owner({"Authorization": req.headers["authorization"]}) if model == "glm-5.4" else "local"
        sent.append((name, account, body))
        if case in ("403", "429") and account == "aliyun_a_vl":
            return httpx.Response(int(case), json=FREE_TIER_EXHAUSTED)
        win = WINNER[name]
        probs = {k: float(k == win) for k in question["criteria"]}
        if account == "local" and name == "intent":
            index, = [k for k, desc in question["criteria"].items() if "查询库存" in desc]
            probs = {index: 1}
            if case == "local_full":
                probs = {k: float(k == index) for k in question["criteria"]}
            elif case == "local_wrong":
                probs["0"] = 0
            elif case == "local_sum":
                probs[index] = .95
        if name == "intent" and account != "local":
            if case == "partial":
                probs = {"ORDER_LIST": 1}
            if case == "sum":
                probs[win] = .4
        content = json.dumps({"probabilities": probs})
        if case == "malformed" and account != "local":
            content = "ORDER_LIST"
        return httpx.Response(200, json={"choices": [{"message": {"content": content}}]})

    inner = httpx.AsyncClient(transport=httpx.MockTransport(respond),
                              event_hooks={"response": [llm_metrics.metrics_response_hook]})
    prod_1357(inner)
    try:
        response = _post_match(monkeypatch, f"查库存 {PHONE}")
    finally:
        asyncio.run(inner.aclose())
    assert response.status_code == 200
    for name, account, body in sent:
        criteria = json.loads(body["messages"][0]["content"])["questions"][name]["criteria"]
        if account == "local" and name == "intent":
            assert list(criteria) == [str(i + 1) for i in range(len(criteria))]
            assert body["max_tokens"] == 8 + 8 * len(criteria)
        elif account == "local":
            assert list(criteria) == list(fc.ACTS)
            assert body["max_tokens"] == 64 + 32 * len(criteria)
        else:
            assert WINNER[name] in criteria and body["max_tokens"] == 1536
    if case in ("local_wrong", "local_sum"):
        assert sent and sent[0][:2] == ("intent", "local")
        assert "invalid (bad_distribution)" in caplog.text
        assert not response.json()["data"].get("bestMatch")
        return
    assert response.json()["data"]["bestMatch"]["intentCode"] == "INVENTORY_QUERY", sent
    a, c, b = "aliyun_a_vl", "aliyun_c_vl", "aliyun_b_vl"
    expected = {"off": ["local"], "missing": [b], "403": [a, c], "429": [a, c],
                "404": [a], "valid": [a], "primary": [a], "local_full": ["local"]}.get(case, [a, c, b, "local"])
    assert [ac for n, ac, _ in sent if n == "intent"] == expected, sent
    if case == "404":
        assert B_URL in workspaces and C_URL in workspaces
    else:
        assert not workspaces
    if case in ("403", "429"):
        assert llm_router._quota_should_skip(a + "/glm-5.4")
        assert not llm_router._quota_should_skip(c + "/glm-5.4")
        assert [ac for n, ac, _ in sent if n == "act"] == [c]
    cloud = [body for _, ac, body in sent if ac != "local"]
    if local_only:
        assert not cloud
        assert [n for n, _, _ in sent] == ["intent", "act"]
        return
    assert cloud and all(PHONE not in str(body) for body in cloud)
    assert all("enable_thinking" not in body and body["temperature"] == 0 and
               body["response_format"]["json_schema"]["strict"] and
               0 < body["max_tokens"] <= 2048 for body in cloud)
    assert any(record.model == "glm-5.4" and record.slot == "decision" for record in audit)
    if case == "valid":
        assert "name=intent source=glm_a" in caplog.text
        assert "name=act source=glm_a" in caplog.text
    if case == "primary":
        assert "askSource=glm_a_intent" in caplog.text
