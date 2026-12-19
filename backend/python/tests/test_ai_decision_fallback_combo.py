"""Luna 之后的组合退路 (INTENT-DISTILL 批次 2) 的契约闸: 每一跳的切换、写意图不因退路直接执行、计数。

链: Luna → combo (阿里云意图 ‖ qwen 动作/先问) → qwen_only → intent_ask (保守先问) → buttons。
走真实 Orchestrator + 真实 DecisionMatcher 的 choose_luna / 真实 fallback_combo.run_fallback / 真实 qwen_act 提示词;
只替换最外层的网络: Luna 的 call_decision_choice、阿里云的 call_aliyun_decision_choice、qwen 的 ``_call``。

⛔ OpenAI 一次都不调: autouse 夹具清掉出口与 key, 并在每条用例结束时断言假 Luna 之外没有任何 Decisions 请求。
"""
import asyncio
import datetime
import math
from itertools import islice, permutations

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")
from prometheus_client import REGISTRY

from ai import legacy_exit_metrics as em
from ai import registry
from ai.config import AIConfig
from ai.dto import CandidateIntentDto, MatchMethod
from ai.matcher import fallback_combo as fc
from ai.matcher.decision import CLARIFY_KEY, LETTERS, NONE_KEY, DecisionMatcher, RequestPurpose
from ai.orchestrator import CANCEL_REPLY, Orchestrator
from common import llm_router

ROWS = [
    {"id": "1", "intent_code": "ORDER_LIST", "intent_name": "订单列表", "description": "查订单", "keywords": None,
     "intent_category": "SALES", "is_active": True, "sensitivity_level": "LOW"},
    {"id": "2", "intent_code": "ORDER_STATUS", "intent_name": "订单状态", "description": "查订单状态", "keywords": None,
     "intent_category": "SALES", "is_active": True, "sensitivity_level": "LOW"},
    {"id": "3", "intent_code": "RETURN_ORDER_CREATE", "intent_name": "创建退货单", "description": "客户退货",
     "keywords": None, "intent_category": "SALES", "is_active": True, "sensitivity_level": "HIGH"},
]
CODES = [r["intent_code"] for r in ROWS]
FACTORY = "F_FB_COMBO"
CFG = AIConfig(decision_business_types="FACTORY", decision_special_options=True, decision_fallback="combo")

ACT_PROMPT_MARK = "这句话在对话中是什么动作"


def _v(name, **labels):
    return REGISTRY.get_sample_value(name, labels) or 0.0


def _act_body(dist):
    tokens = [(L, dist[a]) for L, a in zip(LETTERS, fc.ACTS) if dist.get(a, 0) > 0]
    return {"choices": [{"logprobs": {"content": [{"token": tokens[0][0], "top_logprobs": [
        {"token": t, "logprob": math.log(p)} for t, p in tokens]}]}}]}


def _boom(reason):
    return llm_router.LLMChainExhausted("x", [f"acct/model: {reason}"])


class ScriptedMatcher(DecisionMatcher):
    """真实 DecisionMatcher; 只替换候选粗选 / 交际目的 (不在本闸范围) 与最外层 qwen 调用。"""

    def __init__(self, act=None, qwen_intent=None):
        super().__init__()
        self.act, self.qwen_intent = act, qwen_intent
        self.calls = {"act": 0, "qwen_intent": 0}

    async def shortlist(self, query, role, visible, history=None):
        return list(CODES)

    async def request_purpose(self, query, role, history=None):
        return RequestPurpose.CURRENT

    async def _call(self, payload, body_validator=None, content_validator=None, *, free_logprobs_only=False):
        user = payload["messages"][1]["content"]
        if ACT_PROMPT_MARK in user:
            assert free_logprobs_only
            self.calls["act"] += 1
            if isinstance(self.act, BaseException):
                raise self.act
            return _act_body(self.act)
        raise AssertionError("unexpected _call: " + user[:80])

    async def choose_qwen(self, query, role, options, history=None, special_options=False, *,
                          free_logprobs_only=False):
        self.calls["qwen_intent"] += 1
        if isinstance(self.qwen_intent, BaseException):
            raise self.qwen_intent
        return dict(self.qwen_intent)


class FakeSemantic:
    async def match(self, query, factoryId=None, businessType=None, top_k=None):
        return []


class LegacyMustNotRun:
    async def match(self, *a, **k):
        raise AssertionError("退路必须自己给出结论, ⛔ 不回落旧四级")


@pytest.fixture(autouse=True)
def _isolate(monkeypatch, egress_as_factory_request):
    registry.set_registry(registry.RegistrySnapshot())
    monkeypatch.setattr(fc, "_unavailable_action_threshold_invalid", False)
    monkeypatch.delenv("AI_DECISION_UNAVAILABLE_ACTION_READ_THRESHOLD", raising=False)
    for k in ("LLM_EGRESS_PROXY", "LLM_OPENAI_API_KEY", "LLM_ANTHROPIC_API_KEY", "LLM_PAID_GENERATIVE",
              "AI_DECISION_FALLBACK_CLARIFY_THRESHOLD", "AI_DECISION_FALLBACK_READ_THRESHOLD",
              "AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES"):
        monkeypatch.delenv(k, raising=False)
    assert llm_router.decision_choice_enabled() is False  # 默认环境下 Luna 本就不会发请求
    state = {"luna_calls": 0, "aliyun_calls": 0}

    async def luna_never(*a, **k):
        state["luna_calls"] += 1
        raise AssertionError("这条用例没打开 Luna, 却发了 Decisions 请求")
    monkeypatch.setattr(llm_router, "call_decision_choice", luna_never)
    em.FALLBACK_ALARM._reset(0.0)
    yield state
    registry.set_registry(registry.RegistrySnapshot())


def _luna(monkeypatch, *, raises=None, dist=None):
    monkeypatch.setattr(llm_router, "decision_choice_enabled", lambda: True)

    async def native(messages, choices, *, name="intent", timeout=6.0):
        if raises is not None:
            raise raises
        # Luna 的选项值是字母, 说明以「意图码：」开头
        return {v: dist.get(d.split("：", 1)[0], 0.0) for v, d in choices}
    monkeypatch.setattr(llm_router, "call_decision_choice", native)


def _aliyun(monkeypatch, state, *, raises=None, dist=None, enabled=True):
    monkeypatch.setattr(llm_router, "aliyun_decision_enabled", lambda: enabled)

    async def call(st, choices, *, name="intent", timeout=2.0):
        if name != "intent":
            # AI-DECISION-HOTFIX-1130: 动作 / 目的也先问工作空间决策模型; 这些旧用例只脚本化「选意图」那一半,
            # 其余按工作空间不可用处理, 照旧落到脚本化的 qwen 动作。新链见 test_ai_decision_workspace_hotfix.py。
            raise llm_router.LLMChainExhausted("aliyun_decision", ["aliyun_b_vl/decision-model: not_configured"])
        state["aliyun_calls"] += 1
        state["aliyun_state"] = st
        if raises is not None:
            raise raises
        llm_router._note_served(*llm_router.ALIYUN_B_DECISION_PAIR)
        return {v: dist.get(v, 0.0) for v, _d in choices}
    monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", call)


@pytest.mark.asyncio
async def test_aliyun_prompt_uses_the_same_shuffled_order_as_option_dictionary(monkeypatch):
    async def inspect_prompt(state, choices, **kwargs):
        listed = [line.split("：", 1)[0] for line in state.split("可能相关的功能：\n")[1].splitlines()]
        keys = [key for key, _ in choices]
        assert listed == keys[:-2]
        assert keys[-2:] == [NONE_KEY, CLARIFY_KEY]
        return dict.fromkeys(listed, 1 / len(listed))

    monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", inspect_prompt)
    matcher = DecisionMatcher()
    upload = {"intent_code": "UPLOAD_ANALYSIS", "intent_name": "分析已选的表"}
    for options in ([upload, *ROWS], ROWS):
        original = [row["intent_code"] for row in options]
        # Choose an utterance that moves the first candidate so an unshuffled prompt cannot pass.
        query = next(
            f"查工厂记录 {i}" for i in range(20)
            if matcher._choice_setup(f"查工厂记录 {i}", options, True)[0][0]["intent_code"] != original[0]
        )
        first = await fc.aliyun_intent(matcher, query, "operator", options, [])
        second = await fc.aliyun_intent(matcher, query, "operator", options, [])
        assert list(first) == list(second)
        assert set(first) == set(original)
        assert list(first)[0] != original[0]
        assert [row["intent_code"] for row in options] == original


def _run(matcher, query="已完成的订单", cfg=CFG, rows=ROWS, hints=None, **kwargs):
    orch = Orchestrator(semantic_matcher=FakeSemantic(), classifier_matcher=FakeSemantic(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=matcher,
                        candidate_retriever=FakeSemantic(), config=cfg)
    return asyncio.run(orch.match(query=query, factoryId=FACTORY, businessType="FACTORY", userId="u", role="operator",
                                  visible_intents=rows, history=[], min_confidence=0.7, enable_llm=True,
                                  phrase_candidate_codes=hints, **kwargs))


def test_abstention_keeps_ranked_candidates_for_explicit_choice(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: 0.4, "ORDER_STATUS": 0.3,
                                         "ORDER_LIST": 0.2, "RETURN_ORDER_CREATE": 0.1})
    matcher = ScriptedMatcher(act={"NEW_TASK": 0.99}, qwen_intent={})
    result = _run(matcher)
    assert result.bestMatch is None
    assert result.requiresConfirmation
    assert [c.intentCode for c in result.topCandidates] == ["ORDER_STATUS", "ORDER_LIST", "RETURN_ORDER_CREATE"]
    assert result.timingMs["purposeConfirmationOnly"] == 1


def test_unselected_none_winner_offers_grounded_kb_before_alternatives(monkeypatch, _isolate):
    """B643: 线上「GB 99999-2030 …限量」是 NONE 0.46 居首、无选中 (ACC-R2-1211 corr 294d4e68),
    旧代码只给候选不让知识库先答。判据是模型分布里 NONE 唯一居首, 不看句子。"""
    act = {"NEW_TASK": 0.99}
    # 与线上同形: NONE 未过半但唯一居首, 业务候选都排在它后面
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: 0.46, "ORDER_STATUS": 0.30,
                                         "ORDER_LIST": 0.08, "RETURN_ORDER_CREATE": 0.02})
    none_first = _run(ScriptedMatcher(act=act, qwen_intent={}))
    assert none_first.bestMatch is None and none_first.requiresConfirmation
    assert none_first.timingMs["purposeConfirmationOnly"] == 1
    assert none_first.timingMs["kbClarificationNoneWinner"] == 1
    assert [c.intentCode for c in none_first.topCandidates][:1] == ["ORDER_STATUS"]

    # 阴性对照 1: 业务候选并列居首 (没人被选中, 也走同一个澄清出口), NONE 不是居首 ⇒ 不标
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: 0.2, "ORDER_STATUS": 0.4, "ORDER_LIST": 0.4})
    business_tie = _run(ScriptedMatcher(act=act, qwen_intent={}))
    assert business_tie.bestMatch is None and business_tie.requiresConfirmation
    assert business_tie.timingMs["purposeConfirmationOnly"] == 1
    assert "kbClarificationNoneWinner" not in business_tie.timingMs

    # 阴性对照 2: NONE 与业务候选并列 ⇒ 不是唯一居首 ⇒ 不标
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: 0.4, "ORDER_STATUS": 0.4, "ORDER_LIST": 0.2})
    none_tie = _run(ScriptedMatcher(act=act, qwen_intent={}))
    assert none_tie.bestMatch is None
    assert "kbClarificationNoneWinner" not in (none_tie.timingMs or {})


def test_decision_log_once_contains_distribution_without_sentence(monkeypatch, _isolate, caplog):
    import logging
    from types import SimpleNamespace
    from ai import api
    from ai.dto import IntentMatchRequest

    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: .4, CLARIFY_KEY: .1,
                                         "ORDER_STATUS": .3, "ORDER_LIST": .2})
    matcher = ScriptedMatcher(act={"NEW_TASK": .99, "NEED_CLARIFY": .01}, qwen_intent={})
    orch = Orchestrator(semantic_matcher=FakeSemantic(), classifier_matcher=FakeSemantic(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=matcher,
                        candidate_retriever=FakeSemantic(), config=CFG)
    async def do_match(_request, body):
        return await orch.match(query=body.query, factoryId=FACTORY, businessType="FACTORY", userId="u",
                                role="operator", visible_intents=ROWS, history=[], min_confidence=.7)
    monkeypatch.setattr(api, '_do_match', do_match)
    request = SimpleNamespace(state=SimpleNamespace(auth_method='internal', factory_id=FACTORY),
                              headers={'X-Correlation-ID': 'corr-123'})
    body = IntentMatchRequest(query='SENTINEL_PRIVATE_SENTENCE', factoryId=FACTORY, userId='u',
                              role='operator', businessType='FACTORY')
    with caplog.at_level(logging.INFO, logger='ai.api'):
        response = asyncio.run(api.match_intent(request, body))
    assert response['success']
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith('intent_decision_result ')]
    assert len(lines) == 1
    for field in ('corr=corr-123', 'factory=F_FB_COMBO', 'purpose=CURRENT', 'cands=3',
                  'ORDER_STATUS:0.3000', 'none=0.4000', 'clarify_b=0.1000', 'clarify_a=0.0100',
                  'fallback=EXECUTE/ORDER_STATUS', 'gate=fail:', 'final=CLARIFY_CANDIDATES',
                  'returned_cands=[ORDER_STATUS,ORDER_LIST]', 'history_turns=0', 'query_len=25', 'task_state_fp=-',
                  'main_top=[] main_none=- main_clarify=- main_ask=-'):  # B 答的这一轮, 主路字段留空, 不重复记
        assert field in lines[0]
    assert 'SENTINEL_PRIVATE_SENTENCE' not in lines[0]


def test_task_state_fingerprint_uses_codes_and_field_names_only(monkeypatch, _isolate, caplog):
    import logging
    from types import SimpleNamespace
    from ai import api
    from ai.dto import IntentMatchRequest
    async def do_match(_request, body):
        from ai.dto import IntentMatchResultDto
        return IntentMatchResultDto.empty(userInput=body.query)
    monkeypatch.setattr(api, '_do_match', do_match)
    request = SimpleNamespace(state=SimpleNamespace(auth_method='internal', factory_id=FACTORY), headers={})
    def run(value, key='customer'):
        body = IntentMatchRequest(query='短句', factoryId=FACTORY, userId='u', role='operator',
                                  businessType='FACTORY', taskState={'tasks': [{'level': 0, 'intentCode': 'ORDER_CREATE', 'params': {key: value}}]})
        with caplog.at_level(logging.INFO, logger='ai.api'):
            asyncio.run(api.match_intent(request, body))
        return caplog.records[-1].getMessage().split('task_state_fp=')[1].split()[0]
    first = run('private_name')
    assert len(first) == 16 and first == run('other_name') and first != run('other_name', 'amount')
    assert 'private_name' not in caplog.text and 'other_name' not in caplog.text


@pytest.mark.parametrize('case', ['positive', 'conservative', 'none', 'lead', 'write',
                                 'unresolved', 'unavailable', 'a_clarify', 'different', 'disabled',
                                 'configured_lead', 'configured_clarify'])
def test_f2p_real_entry_and_decision_log(monkeypatch, _isolate, caplog, case):
    import logging
    from types import SimpleNamespace
    from ai import api, orchestrator
    from ai.dto import IntentMatchRequest, QuestionType

    target, second, third = 'QUALITY_DEFECT_QUERY', 'REPORT_QUALITY', 'REPORT_ANOMALY'
    dist = {target: .31, second: .02, third: .01, NONE_KEY: .29, CLARIFY_KEY: .36}
    if case == 'none':
        dist.update({NONE_KEY: .37, CLARIFY_KEY: .28})
    if case == 'lead':
        dist[second] = .07
    rows = [dict(ROWS[0], id=code, intent_code=code, intent_name=code,
                 sensitivity_level='HIGH' if case == 'write' and code == target else 'LOW')
            for code in (target, second, third)]
    matcher = ScriptedMatcher()
    async def shortlist(*args):
        return [target, second, third]
    async def purpose(*args):
        return {'unresolved': RequestPurpose.UNRESOLVED, 'unavailable': None}.get(case, RequestPurpose.CURRENT)
    async def fallback(*args, **kwargs):
        return fc.FallbackDecision(hop='combo', outcome='EXECUTE', intent=second if case == 'different' else target,
                                   top=[target, second, third], intent_probs=dist, choice_probs=dist,
                                   clarify_a=.25 if case == 'a_clarify' else .01, intent_source='aliyun')
    matcher.shortlist = shortlist
    matcher.request_purpose = purpose
    monkeypatch.setattr(orchestrator, 'run_fallback', fallback)
    monkeypatch.setenv('AI_DECISION_F2P_ENABLED', 'false' if case == 'disabled' else 'true')
    monkeypatch.setenv('AI_DECISION_F2P_MIN_LEAD', '.30' if case == 'configured_lead' else '.25')
    if case == 'configured_clarify':
        monkeypatch.setenv('AI_DECISION_FALLBACK_CLARIFY_THRESHOLD', '.005')
    orch = Orchestrator(FakeSemantic(), FakeSemantic(), LegacyMustNotRun(), decision_matcher=matcher,
                        candidate_retriever=FakeSemantic(), config=CFG)
    async def do_match(_request, body):
        return await orch.match(query=body.query, factoryId=FACTORY, businessType='FACTORY', userId='u',
                                role='operator', visible_intents=rows, history=[], min_confidence=.7,
                                ask_policy='CONSERVATIVE' if case == 'conservative' else 'AGGRESSIVE')
    monkeypatch.setattr(api, '_do_match', do_match)
    request = SimpleNamespace(state=SimpleNamespace(auth_method='internal', factory_id=FACTORY), headers={})
    body = IntentMatchRequest(query='test', factoryId=FACTORY, userId='u', role='operator', businessType='FACTORY')
    with caplog.at_level(logging.INFO, logger='ai.api'):
        response = asyncio.run(api.match_intent(request, body))
    assert response['success']
    result = response['data']
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith('intent_decision_result ')]
    assert len(lines) == 1
    if case == 'positive':
        assert result['bestMatch']['intentCode'] == target and not result['requiresConfirmation']
        assert result['questionType'] == QuestionType.OPERATIONAL_COMMAND
        assert result['timingMs']['decisionF2pExecute'] == 1 and result['timingMs']['purposeReadOnly'] == 1
        assert 'f2_prime=1' in lines[0] and 'final=EXECUTE' in lines[0]
    else:
        assert result['bestMatch'] is None or result['requiresConfirmation']
        assert 'decisionF2pExecute' not in result['timingMs']
        assert 'f2_prime=0' in lines[0]


def test_abstention_explains_available_data_without_inventing_amount(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: 0.4, "ORDER_STATUS": 0.3,
                                         "ORDER_LIST": 0.2, "RETURN_ORDER_CREATE": 0.1})
    rows = [dict(row) for row in ROWS]
    rows[1].update(intent_name="生产耗料查询", description="查询生产消耗的原料")
    result = _run(ScriptedMatcher(act={"NEW_TASK": 0.99}, qwen_intent={}),
                  query="贵厂本月直接材料是多少", rows=rows)
    assert result.bestMatch is None
    assert "生产耗料查询" in result.clarificationQuestion
    assert "查询" in result.clarificationQuestion and "数值" in result.clarificationQuestion
    assert not any(ch.isdigit() for ch in result.clarificationQuestion)


def test_fallback_prompt_uses_current_candidate_description(monkeypatch, _isolate):
    class OneCandidate(ScriptedMatcher):
        async def shortlist(self, query, role, visible, history=None):
            return ["MATERIAL_BATCH_QUERY"]

    rows = [{**ROWS[0], "intent_code": "MATERIAL_BATCH_QUERY", "intent_name": "原料批次查询",
             "description": "查询原料批次明细列表和状态"}]
    _aliyun(monkeypatch, _isolate, dist={"MATERIAL_BATCH_QUERY": 0.9, NONE_KEY: 0.1})
    _run(OneCandidate(act={"NEW_TASK": 0.99}, qwen_intent={}), rows=rows)
    assert "查询原料批次明细列表和状态" in _isolate["aliyun_state"]
    assert "查原料或批次还剩多少" in _isolate["aliyun_state"]


NEW = {"NEW_TASK": 0.9, "NEED_CLARIFY": 0.05, "CHANGE_PARAM": 0.05}
ALI_READ = {"ORDER_LIST": 0.7, "ORDER_STATUS": 0.2, NONE_KEY: 0.05, CLARIFY_KEY: 0.05}
QWEN_READ = {"ORDER_STATUS": 0.6, "ORDER_LIST": 0.3, NONE_KEY: 0.05, CLARIFY_KEY: 0.05}


def test_unavailable_action_confident_read_runs_through_orchestrator(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.9, "ORDER_STATUS": 0.05, NONE_KEY: 0.05})
    before = _v('intent_decision_fallback_total', hop='unavailable_action_read', outcome='EXECUTE')
    original = _v('intent_decision_fallback_total', hop='intent_ask', outcome='CLARIFY')
    result = _run(ScriptedMatcher(act=_boom('quota_skip')))
    assert _v('intent_decision_fallback_total', hop='unavailable_action_read', outcome='EXECUTE') == before + 1
    assert _v('intent_decision_fallback_total', hop='intent_ask', outcome='CLARIFY') == original + 1
    assert result.timingMs['fallbackUnavailableActionRead'] == 1
    assert result.bestMatch is not None and result.bestMatch.intentCode == 'ORDER_LIST'
    assert not result.requiresConfirmation
    assert result.timingMs['purposeReadOnly'] == 1


def test_unavailable_action_low_read_still_asks(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.4, "ORDER_STATUS": 0.3, NONE_KEY: 0.2})
    result = _run(ScriptedMatcher(act=_boom('quota_skip')))
    assert result.requiresConfirmation


@pytest.mark.parametrize("value", ["0", "-1", "abc", "NaN"])
def test_invalid_threshold_disables_promotion_and_warns_once(monkeypatch, _isolate, caplog, value):
    monkeypatch.setenv("AI_DECISION_UNAVAILABLE_ACTION_READ_THRESHOLD", value)
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.9, NONE_KEY: 0.1})
    before = _v("intent_decision_fallback_total", hop="unavailable_action_read", outcome="EXECUTE")
    result = _run(ScriptedMatcher(act=_boom('quota_skip')))
    assert result.requiresConfirmation
    assert "fallbackUnavailableActionRead" not in result.timingMs
    assert _v("intent_decision_fallback_total", hop="unavailable_action_read", outcome="EXECUTE") == before
    assert sum("Invalid unavailable-action READ threshold" in r.message for r in caplog.records) == 1
    monkeypatch.setenv("AI_DECISION_UNAVAILABLE_ACTION_READ_THRESHOLD", "0.7")
    assert _run(ScriptedMatcher(act=_boom('quota_skip'))).requiresConfirmation


def test_valid_threshold_promotes(monkeypatch, _isolate):
    monkeypatch.setenv("AI_DECISION_UNAVAILABLE_ACTION_READ_THRESHOLD", "0.7")
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.9, NONE_KEY: 0.1})
    assert _run(ScriptedMatcher(act=_boom('quota_skip'))).bestMatch.intentCode == "ORDER_LIST"


def test_unavailable_action_qwen_source_never_promotes(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, enabled=False)
    result = _run(ScriptedMatcher(act=_boom('quota_skip'), qwen_intent={"ORDER_LIST": 0.9, NONE_KEY: 0.1}))
    assert result.requiresConfirmation
    assert "fallbackUnavailableActionRead" not in result.timingMs


def test_unavailable_action_none_winner_never_promotes(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: 0.8, "ORDER_LIST": 0.2})
    result = _run(ScriptedMatcher(act=_boom('quota_skip')))
    assert result.bestMatch is None or result.requiresConfirmation
    assert "fallbackUnavailableActionRead" not in result.timingMs


def test_unavailable_action_tied_read_still_asks(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.5, "ORDER_STATUS": 0.5})
    result = _run(ScriptedMatcher(act=_boom('quota_skip')))
    assert result.requiresConfirmation


def test_unavailable_action_write_never_executes(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={"RETURN_ORDER_CREATE": 0.9, "ORDER_LIST": 0.05, NONE_KEY: 0.05})
    result = _run(ScriptedMatcher(act=_boom('quota_skip')))
    assert result.requiresConfirmation


def test_available_action_still_clarifies(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.9, "ORDER_STATUS": 0.05, NONE_KEY: 0.05})
    result = _run(ScriptedMatcher(act={"NEED_CLARIFY": 0.9, "NEW_TASK": 0.1}))
    assert result.requiresConfirmation


@pytest.mark.parametrize('purpose', [RequestPurpose.CONSULTATION, RequestPurpose.SOCIAL, None])
def test_unavailable_action_noncurrent_purpose_does_not_execute(monkeypatch, _isolate, purpose):
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.9, "ORDER_STATUS": 0.05, NONE_KEY: 0.05})
    matcher = ScriptedMatcher(act=_boom('quota_skip'))
    async def classified(*args, **kwargs):
        return purpose
    matcher.request_purpose = classified
    result = _run(matcher)
    assert result.bestMatch is None or result.requiresConfirmation


@pytest.mark.parametrize('enabled', [False, True])
def test_act_prompt_candidate_switch(monkeypatch, _isolate, enabled):
    if enabled:
        monkeypatch.setenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', '1')
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    matcher = ScriptedMatcher(act=NEW)
    prompts = []
    original = matcher._call

    async def capture(payload, **kwargs):
        prompts.append(payload['messages'][1]['content'])
        return await original(payload, **kwargs)
    monkeypatch.setattr(matcher, '_call', capture)
    _run(matcher)
    assert len(prompts) == 1
    prompt = prompts[0]
    if enabled:
        assert 'ORDER_LIST：订单列表；查订单；概率=0.700' in prompt
        assert 'ORDER_STATUS：订单状态；查订单状态；概率=0.200' in prompt
        assert '概率仅表示功能匹配，不表示信息已足够' in prompt
        assert '确认操作不替代澄清' in prompt
    else:
        opts = '\n'.join(f'{L}. {a}：{fc.ACT_TEXT[a]}' for L, a in zip(LETTERS, fc.ACTS))
        expected = (f"{fc.role_line('operator')}\n{fc.history_block([])}用户说：已完成的订单\n\n"
                    f"问题：这句话在对话中是什么动作？{fc.CLARIFY_RULES}\n选项：\n{opts}\n\n只输出一个选项字母。")
        assert prompt == expected


def _hop(hop, outcome):
    return _v("intent_decision_fallback_total", hop=hop, outcome=outcome)


# ── 跳 0: Luna 能答就只用 Luna ──────────────────────────────────────────────────────────────────────────
def test_luna_answers_and_no_fallback_side_is_called(monkeypatch, _isolate):
    _luna(monkeypatch, dist={"ORDER_LIST": 0.95})
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    m = ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ)
    res = _run(m)
    assert res.bestMatch.intentCode == "ORDER_LIST" and res.requiresConfirmation is False
    assert "fallbackHop" not in res.timingMs
    assert _isolate["aliyun_calls"] == 0 and m.calls == {"act": 0, "qwen_intent": 0}


@pytest.mark.parametrize("path", ["luna", "combo", "intent_ask"])
def test_clarification_order_is_stable_for_five_permutations(monkeypatch, _isolate, path):
    dist = {"ORDER_LIST": 0.10, "ORDER_STATUS": 0.20, "RETURN_ORDER_CREATE": 0.20, CLARIFY_KEY: 0.50}
    if path == "luna":
        _luna(monkeypatch, dist=dist)
    else:
        _luna(monkeypatch, raises=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, dist=dist)
    act = _boom("timeout") if path == "intent_ask" else {"NEED_CLARIFY": 1.0}
    matcher = ScriptedMatcher(act=act)
    expected_hop = {"luna": None, "combo": 1, "intent_ask": 3}[path]
    seen_orders = []

    async def shortlist(query, role, visible, history=None):
        seen_orders.append(order)
        return list(order)

    monkeypatch.setattr(matcher, "shortlist", shortlist)
    for order in islice(permutations(CODES), 5):
        result = _run(matcher, query="这个客户的量给我弄一下")
        assert result.requiresConfirmation is True
        assert result.timingMs.get("fallbackHop") == expected_hop
        assert [candidate.intentCode for candidate in result.topCandidates] == [
            "ORDER_STATUS", "RETURN_ORDER_CREATE", "ORDER_LIST",
        ]
    assert len(set(seen_orders)) == 5


# ── 跳 1: Luna 失败 → 组合 ─────────────────────────────────────────────────────────────────────────────
def test_luna_failure_goes_to_combo_aliyun_intent_plus_qwen_act(monkeypatch, _isolate):
    _luna(monkeypatch, raises=_boom("http 503"))
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    m = ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ)
    combo_before = _hop("combo", "EXECUTE")
    luna_before = _v("intent_decision_luna_fallback_total", reason="http_503", qwen_outcome="fallback_combo")
    res = _run(m)
    # 意图来自阿里云 (ORDER_LIST), 不是 qwen 意图 (ORDER_STATUS); qwen 意图根本没被调用
    assert res.bestMatch.intentCode == "ORDER_LIST" and res.requiresConfirmation is False
    assert res.timingMs["fallbackHop"] == 1 and m.calls == {"act": 1, "qwen_intent": 0}
    assert _hop("combo", "EXECUTE") == combo_before + 1
    assert _v("intent_decision_luna_fallback_total", reason="http_503", qwen_outcome="fallback_combo") == luna_before + 1
    # 阿里云看到的正文与离线重放同形: 用户原话 + 候选清单
    assert "用户说：已完成的订单" in _isolate["aliyun_state"] and "ORDER_LIST：" in _isolate["aliyun_state"]


def test_luna_not_enabled_goes_straight_to_combo_without_counting_a_luna_failure(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    req_before = _v("intent_decision_luna_requests_total")
    res = _run(ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ))
    assert res.timingMs["fallbackHop"] == 1 and res.bestMatch.intentCode == "ORDER_LIST"
    assert _v("intent_decision_luna_requests_total") == req_before
    assert _isolate["luna_calls"] == 0


def test_clarify_threshold_comes_from_the_fallback_config_not_luna(monkeypatch, _isolate):
    """qwen P(NEED_CLARIFY)=0.35: 缺省门槛 0.3 ⇒ 先问; 门槛调到 0.5 ⇒ 按默认值直接办。阴阳两侧同一输入。"""
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    act = {"NEW_TASK": 0.6, "NEED_CLARIFY": 0.35, "CHANGE_PARAM": 0.05}
    asked = _run(ScriptedMatcher(act=act, qwen_intent=QWEN_READ))
    assert asked.requiresConfirmation is True and asked.timingMs["fallbackClarifyP"] == 350
    monkeypatch.setenv("AI_DECISION_FALLBACK_CLARIFY_THRESHOLD", "0.5")
    done = _run(ScriptedMatcher(act=act, qwen_intent=QWEN_READ))
    assert done.requiresConfirmation is False and done.bestMatch.intentCode == "ORDER_LIST"


def test_cancel_act_is_not_executed_and_not_asked(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    res = _run(ScriptedMatcher(act={"CANCEL": 0.8, "NEW_TASK": 0.2}, qwen_intent=QWEN_READ), query="算了不查了")
    assert res.bestMatch is None and res.conversationMessage == CANCEL_REPLY
    assert res.timingMs["decisionNone"] == 1


def test_request_purpose_cannot_replace_fallback_read(monkeypatch, _isolate):
    """退路模型明确选择的查询不受独立目的分类覆盖。"""
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)

    class InfoOnly(ScriptedMatcher):
        async def request_purpose(self, query, role, history=None):
            return RequestPurpose.INFORMATION_ONLY
    res = _run(InfoOnly(act=NEW, qwen_intent=QWEN_READ), query="看看现有订单列表")
    assert res.bestMatch.intentCode == "ORDER_LIST" and res.requiresConfirmation is False
    assert res.timingMs["fallbackHop"] == 1
    assert not res.timingMs.get("requestPurposeInformation")


# ── 跳 2: 阿里云挂了 → 整轮 qwen ───────────────────────────────────────────────────────────────────────
def test_aliyun_failure_falls_to_qwen_only_and_counts_the_reason(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, raises=_boom("rate_limited"))
    m = ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ)
    side_before = _v("intent_decision_fallback_side_failure_total", side="aliyun_intent", reason="rate_limited")
    res = _run(m)
    assert res.bestMatch.intentCode == "ORDER_STATUS"  # qwen 的意图
    assert res.timingMs["fallbackHop"] == 2 and res.timingMs["fallbackFail_aliyun_intent"] == 1
    assert m.calls == {"act": 1, "qwen_intent": 1}
    assert _v("intent_decision_fallback_side_failure_total", side="aliyun_intent", reason="rate_limited") == side_before + 1
    assert em.FALLBACK_ALARM._hits == 1  # 真故障进告警分子


def test_aliyun_not_configured_is_qwen_only_but_not_an_alarm_hit(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist=ALI_READ, enabled=False)
    res = _run(ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ))
    assert res.timingMs["fallbackHop"] == 2 and _isolate["aliyun_calls"] == 0
    assert em.FALLBACK_ALARM._requests == 1 and em.FALLBACK_ALARM._hits == 0


# ── 跳 3: qwen 动作挂了 → 阿里云意图 + 保守先问 ─────────────────────────────────────────────────────────
def test_qwen_act_timeout_uses_confident_aliyun_read(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": 0.97, "ORDER_STATUS": 0.01, NONE_KEY: 0.01, CLARIFY_KEY: 0.01})
    m = ScriptedMatcher(act=_boom("timeout"), qwen_intent=QWEN_READ)
    res = _run(m)
    assert res.requiresConfirmation is False and res.bestMatch.intentCode == "ORDER_LIST"
    assert res.timingMs["fallbackHop"] == 3 and res.timingMs["fallbackFail_qwen_act"] == 1
    assert m.calls["qwen_intent"] == 0


# ── 跳 4: 都拿不到 → 候选做按钮 ───────────────────────────────────────────────────────────────────────
@pytest.mark.parametrize("purpose", [RequestPurpose.CURRENT, None])
def test_all_models_unavailable_do_not_promote_the_first_coarse_write(monkeypatch, _isolate, purpose):
    class NoDecision(ScriptedMatcher):
        async def request_purpose(self, *args):
            return purpose

        async def shortlist(self, *args):
            return ["RETURN_ORDER_CREATE", "ORDER_LIST", "ORDER_STATUS"]

    _luna(monkeypatch, raises=asyncio.TimeoutError())
    _aliyun(monkeypatch, _isolate, raises=_boom("http 500"))
    res = _run(NoDecision(act=_boom("quota 403"), qwen_intent=_boom("quota 403")))
    assert res.requiresConfirmation is True
    assert res.bestMatch is None and not res.topCandidates
    assert res.clarificationQuestion
    assert res.timingMs["fallbackHop"] == 4 and res.timingMs["fallbackNoSignal"] == 1
    assert "decisionModelAbstained" not in res.timingMs
    assert "decisionFallback" not in res.timingMs  # 没有回落旧四级 (LegacyMustNotRun 也会炸)


def test_fallback_none_trace_keeps_the_original_decision(monkeypatch, _isolate):
    supplied = {NONE_KEY: .90, CLARIFY_KEY: .03, "ORDER_LIST": .04,
                "ORDER_STATUS": .02, "RETURN_ORDER_CREATE": .01}
    _aliyun(monkeypatch, _isolate, dist=supplied)
    trace = em.start_decision_trace()
    try:
        result = _run(ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ), query="No action on the order.")
        assert result.bestMatch is None and result.timingMs["decisionNone"] == 1
        assert result.timingMs["decisionModelAbstained"] == 1
        assert trace["fallback"]["outcome"] == "NONE"
        attempt, = trace["decisionAttempts"]
        assert attempt["choice"] == NONE_KEY and attempt["selectedIntent"] is None
        assert attempt["probabilities"] == supplied
    finally:
        em._decision_trace.set(None)


def test_none_winner_with_clarification_preserves_both_signals(monkeypatch, _isolate):
    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: .77, CLARIFY_KEY: .15,
                                          "ORDER_LIST": .04, "ORDER_STATUS": .04})
    asking = {"NEW_TASK": .59, "NEED_CLARIFY": .41}
    result = _run(ScriptedMatcher(act=asking, qwen_intent=QWEN_READ),
                  query="一级召回多久内启动、多久完成")
    assert result.requiresConfirmation and result.bestMatch is None
    assert result.timingMs["kbClarificationNoneWinner"] == 1

    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": .77, NONE_KEY: .08,
                                          "ORDER_STATUS": .1, CLARIFY_KEY: .05})
    business = _run(ScriptedMatcher(act=asking, qwen_intent=QWEN_READ), query="查询订单状态")
    assert "kbClarificationNoneWinner" not in business.timingMs

    _aliyun(monkeypatch, _isolate, dist={NONE_KEY: .77, CLARIFY_KEY: .15,
                                          "ORDER_LIST": .04, "ORDER_STATUS": .04})
    class Restricted(ScriptedMatcher):
        async def request_purpose(self, *args):
            return RequestPurpose.UNRESOLVED

    restricted = _run(Restricted(act=asking, qwen_intent=QWEN_READ))
    assert "kbClarificationNoneWinner" not in restricted.timingMs


def test_abstention_marker_excludes_cancel_and_purpose_restriction(monkeypatch, _isolate):
    supplied = {NONE_KEY: .9, "ORDER_LIST": .1}
    _aliyun(monkeypatch, _isolate, dist=supplied)
    cancel = _run(ScriptedMatcher(act={"CANCEL": 1.0}, qwen_intent=QWEN_READ))
    assert cancel.conversationMessage == CANCEL_REPLY
    assert "decisionModelAbstained" not in cancel.timingMs

    class Restricted(ScriptedMatcher):
        async def request_purpose(self, *args):
            return RequestPurpose.INFORMATION_ONLY

    restricted = _run(Restricted(act=NEW, qwen_intent=QWEN_READ))
    assert "decisionModelAbstained" not in restricted.timingMs


def test_direct_none_marker_and_clarification(monkeypatch, _isolate):
    class Direct(ScriptedMatcher):
        async def choose_luna(self, *args, **kwargs):
            return self.distribution

    matcher = Direct(act=NEW, qwen_intent=QWEN_READ)
    matcher.distribution = {NONE_KEY: .8, "ORDER_LIST": .2}
    result = _run(matcher)
    assert result.timingMs["decisionModelAbstained"] == 1
    matcher.distribution = {CLARIFY_KEY: .8, "ORDER_LIST": .2}
    result = _run(matcher)
    assert result.requiresConfirmation
    assert "decisionModelAbstained" not in result.timingMs


@pytest.mark.parametrize("which,hint,wanted,confirmation", [
    ("read", "ORDER_STATUS", "ORDER_LIST", False),
    ("write", "ORDER_LIST", "RETURN_ORDER_CREATE", False),
    ("none", "ORDER_LIST", None, False),
    ("unavailable", "ORDER_LIST", None, True),
])
def test_phrase_hints_do_not_skip_model_fallback_or_grant_a_write(
        monkeypatch, _isolate, which, hint, wanted, confirmation):
    dist = {
        "read": ALI_READ,
        "write": {"RETURN_ORDER_CREATE": .9, "ORDER_LIST": .04, NONE_KEY: .03, CLARIFY_KEY: .03},
        "none": {"ORDER_LIST": .06, NONE_KEY: .9, CLARIFY_KEY: .04},
    }
    _luna(monkeypatch, raises=asyncio.TimeoutError())
    measure = ScriptedMatcher(act=NEW, qwen_intent=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, dist=dist.get(which), raises=_boom("timeout") if which == "unavailable" else None)
    result = _run(measure, hints=[hint])
    assert _isolate["aliyun_calls"] == 1
    assert (result.bestMatch.intentCode if result.bestMatch else None) == wanted
    assert result.requiresConfirmation is confirmation
    if which == "write":
        # AI-DECISION-FIX4-1130: 写目标只交一个选中意图给 Java (权限闸 + 写确认在 Java), 不带短语提示的读候选
        assert [c.intentCode for c in result.topCandidates] == ["RETURN_ORDER_CREATE"]
        assert result.timingMs["fallbackWriteToJava"] == 1
    elif which == "none":
        assert not result.topCandidates and result.timingMs["decisionNone"] == 1
    elif which == "unavailable":
        assert [c.intentCode for c in result.topCandidates] == [hint]
        assert result.timingMs["purposeConfirmationOnly"] == 1


@pytest.mark.parametrize("purpose,clarify,second,show_buttons", [
    (RequestPurpose.UNRESOLVED, .961, .07, True),
    (RequestPurpose.CURRENT, .961, .07, True),
    (RequestPurpose.INFORMATION_ONLY, .961, .07, False),
    (RequestPurpose.SOCIAL, .961, .07, False),
    (RequestPurpose.CONSULTATION, .961, .07, False),
    (None, .961, .07, False),
    (RequestPurpose.UNRESOLVED, .199, .07, False),
    (RequestPurpose.UNRESOLVED, .961, 0.0, False),
])
def test_refusal_fallback_explicit_clarification_ranks_real_buttons(
        monkeypatch, _isolate, purpose, clarify, second, show_buttons):
    # B428 production STREAM trace, 2026-11-25 09:01:14 SGT.
    supplied = {
        "CUSTOMER_STATS": .01, "SMART_INDICATOR_QUERY": .01, "CUSTOMER_LIST": .03,
        "CUSTOMER_ACTIVE": .01, "ORDER_LIST": .12, "CUSTOMER_BY_TYPE": 0.0,
        "SHIPMENT_STATS": .01, "CUSTOMER_PRIORITY_QUERY": .01,
        "CUSTOMER_PURCHASE_HISTORY": second, "SALES_FORECAST_7DAY": 0.0,
        NONE_KEY: .46, CLARIFY_KEY: .28,
    }
    if not second:
        supplied = {code: p if code in (NONE_KEY, CLARIFY_KEY, "ORDER_LIST") else 0.0
                    for code, p in supplied.items()}
    rows = [dict(ROWS[0], id=str(i), intent_code=code, intent_name=code)
            for i, code in enumerate(supplied) if code not in (NONE_KEY, CLARIFY_KEY)]

    class CapturedMatcher(ScriptedMatcher):
        async def shortlist(self, *args):
            return [row["intent_code"] for row in rows]

        async def request_purpose(self, *args):
            return purpose

    _luna(monkeypatch, raises=_boom("model_refusal"))
    _aliyun(monkeypatch, _isolate, dist=supplied)
    monkeypatch.setenv("AI_DECISION_FALLBACK_READ_THRESHOLD", "0.5")
    trace = em.start_decision_trace()
    try:
        result = _run(CapturedMatcher(act={"NEED_CLARIFY": clarify, "NEW_TASK": 1 - clarify}),
                      query="这个客户的量给我弄一下", rows=rows)
        assert result.bestMatch is None
        assert trace["fallback"]["outcome"] == "CLARIFY"
        attempt, = trace["decisionAttempts"]
        assert attempt["choice"] == NONE_KEY
        assert attempt["selectedIntent"] is None
        assert attempt["probabilities"] == supplied
        if show_buttons:
            assert result.requiresConfirmation is True
            assert result.timingMs["purposeConfirmationOnly"] == 1
            assert result.timingMs["decisionMultiChoiceOnly"] == 1
            assert [candidate.intentCode for candidate in result.topCandidates[:3]] == [
                "ORDER_LIST", "CUSTOMER_PURCHASE_HISTORY", "CUSTOMER_LIST",
            ]
        else:
            assert not result.topCandidates
            assert not result.timingMs.get("purposeConfirmationOnly")
    finally:
        em._decision_trace.set(None)


# ── 写意图: 退路只把一个选中的写意图交给 Java (权限闸 + 写确认卡在 Java); act 要先问的仍出按钮 ─────────────
@pytest.mark.parametrize("aliyun_ok", [True, False], ids=["combo", "qwen_only"])
@pytest.mark.parametrize("clarify_p", [0.05, 0.5], ids=["act_new", "act_clarify"])
def test_write_intent_goes_to_java_unless_act_asks(monkeypatch, _isolate, aliyun_ok, clarify_p):
    write = {"RETURN_ORDER_CREATE": 0.8, "ORDER_LIST": 0.1, NONE_KEY: 0.05, CLARIFY_KEY: 0.05}
    if aliyun_ok:
        _aliyun(monkeypatch, _isolate, dist=write)
    else:
        _aliyun(monkeypatch, _isolate, raises=_boom("timeout"))
    act = {"NEW_TASK": 1 - clarify_p, "NEED_CLARIFY": clarify_p}
    res = _run(ScriptedMatcher(act=act, qwen_intent=write), query="把这单给客户退了")
    assert res.timingMs["fallbackHop"] == (1 if aliyun_ok else 2)
    assert "fallbackWriteHeld" not in res.timingMs
    if clarify_p < 0.2:
        assert res.bestMatch.intentCode == "RETURN_ORDER_CREATE" and res.requiresConfirmation is False
        assert [c.intentCode for c in res.topCandidates] == ["RETURN_ORDER_CREATE"]
        assert res.timingMs["fallbackWriteToJava"] == 1
    else:
        assert res.requiresConfirmation is True and "fallbackWriteToJava" not in res.timingMs


def test_legacy_mode_keeps_the_old_chain(monkeypatch, _isolate):
    """回滚开关: AI_DECISION_FALLBACK=legacy ⇒ 阿里云与 qwen 动作都不调, 走原来的 qwen 读 logprobs。"""
    from dataclasses import replace
    _aliyun(monkeypatch, _isolate, dist=ALI_READ)
    m = ScriptedMatcher(act=NEW, qwen_intent=QWEN_READ)
    res = _run(m, cfg=replace(CFG, decision_fallback="legacy"))
    assert "fallbackHop" not in res.timingMs and _isolate["aliyun_calls"] == 0 and m.calls["act"] == 0
    assert res.bestMatch.intentCode == "ORDER_STATUS"


# ── 阿里云调用本身 (call_aliyun_decision_choice) ────────────────────────────────────────────────────────
class _Resp:
    def __init__(self, status, body):
        self.status_code, self._body = status, body
        self.text = str(body)

    def json(self):
        return self._body


class _Client:
    def __init__(self, responses, delay=0.0):
        self.responses, self.delay = list(responses), delay
        self.sent, self.inflight, self.max_inflight = [], 0, 0

    async def redact_chat_payload(self, payload):
        return payload, {}

    async def post(self, url, headers=None, json=None, timeout=None):
        self.inflight += 1
        self.max_inflight = max(self.max_inflight, self.inflight)
        try:
            await asyncio.sleep(self.delay)
            self.sent.append((url, headers, json))
            return self.responses.pop(0) if len(self.responses) > 1 else self.responses[0]
        finally:
            self.inflight -= 1


@pytest.mark.parametrize("configured", [False, True], ids=["default-pool", "configured-pool"])
@pytest.mark.parametrize("has_free_quota", [True, False], ids=["A-quota-exhausted-C-answers", "no-free-model"])
def test_combo_logprobs_only_send_to_free_ac_pairs(monkeypatch, _isolate, configured, has_free_quota):
    from common import ai_level_context

    for name in ("OPENAI", "ANTHROPIC", "ALIYUN_A", "ALIYUN_B", "ALIYUN_C"):
        monkeypatch.setenv(f"LLM_{name}_API_KEY", f"fixture-{name}")
    monkeypatch.setenv("LLM_EGRESS_PROXY", "http://127.0.0.1:1")
    monkeypatch.setenv("LLM_PAID_GENERATIVE", "1")
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 11, 28))
    monkeypatch.setattr(llm_router, "_cb_should_skip", lambda _: False)
    _aliyun(monkeypatch, _isolate, dist={}, enabled=False)

    slot = llm_router.SLOT.DECISION
    paid = ("openai", "gpt-4.1-mini")
    anthropic = ("anthropic", "claude-haiku-5-5")
    # 读概率回落使用生产验证顺序的前两对 A/C。
    allowed_a, allowed_c = llm_router._LOGPROB_ORDER[:2]
    assert ("aliyun_b_vl", "qwen4-max") not in llm_router._LOGPROB_ORDER
    assert ("aliyun_b_vl", "deepseek-v4.1-flash-1017") not in llm_router._LOGPROB_ORDER
    unverified = ("aliyun_b_vl", "kimi-k3.1-pro")
    pool = llm_router._build_chain(slot)
    assert {paid, anthropic} <= set(pool)
    assert {allowed_a, allowed_c} <= set(llm_router._action_logprob_chain())
    token = llm_router._ACTION_LOGPROB_CONTEXT.set(True)
    try:
        assert all(llm_router._refuse_reason(*pair) is None for pair in (allowed_a, allowed_c))
    finally:
        llm_router._ACTION_LOGPROB_CONTEXT.reset(token)
    # 12-11 (DECISION-JSON-FREE-1211): C/B 35B 是短 JSON 的免费尾巴, 现在在池里; A 35B(文本 403)不在。
    # 它们不进读概率调用: 见 test_decision_json_free_tail.py(非动作上下文 + logprobs 请求会把它们摘掉)。
    assert allowed_a not in pool and allowed_c in pool
    assert all(llm_router._refuse_reason(*pair) is None for pair in (paid, anthropic, unverified))
    monkeypatch.setitem(llm_router.SLOT_MODELS, slot, pool)
    if configured:
        # DB configuration can even put paid choices first or include A/C models
        # that are not verified for logprobs.
        override = (paid, anthropic, unverified, allowed_a, allowed_c)
        monkeypatch.setattr(ai_level_context, "configured_chain", lambda _: override)

    quota_checks = []

    def quota_skip(key):
        quota_checks.append(key)
        return key.startswith("aliyun_") and key not in (
            "/".join(unverified), "/".join(allowed_c) if has_free_quota else ""
        )

    monkeypatch.setattr(llm_router, "_quota_should_skip", quota_skip)
    sent = []

    class Client:
        def __init__(self, account):
            self.account = account

        async def post(self, url, headers=None, json=None, timeout=None):
            is_act = ACT_PROMPT_MARK in json["messages"][1]["content"]
            sent.append((self.account, json["model"], "act" if is_act else "intent"))
            return _Resp(200, _act_body(NEW if is_act else {fc.ACTS[0]: 1.0}))

    monkeypatch.setattr(llm_router, "_client_for", Client)
    result = asyncio.run(fc.run_fallback(
        DecisionMatcher(), "查询订单", "operator",
        ROWS[:1], [], {CODES[0]: "READ"},
        fc.FallbackThresholds(),
    ))
    assert "/".join(allowed_a) in quota_checks
    excluded = {"/".join(pair) for pair in (paid, anthropic, unverified)}
    assert excluded.isdisjoint(quota_checks)
    if has_free_quota:
        assert sent == [(*allowed_c, "act")]
        assert not any(model == "qwen4-35b-a3b" and kind == "intent" for _, model, kind in sent)
        assert result.intent is None
        assert result.hop == "buttons"
        assert "qwen_intent" in result.failures and "qwen_act" not in result.failures
    else:
        assert sent == []
        assert result.hop == "buttons" and result.reason == "no_model_signal"
        assert {"qwen_act", "qwen_intent"} <= result.failures.keys()

        # Same mixed pool, same payload shape and mocked network. An unrestricted
        # DECISION call can still send to the paid candidate, so zero combo sends
        # cannot be explained by an unconfigured provider or a broken fixture.
        asyncio.run(DecisionMatcher().choose_qwen("查询订单", "operator", ROWS))
        # 缺省池里 B kimi(白名单内、未做读概率实测)排在付费之前 (AI-DECISION-HOTFIX-1130)
        assert sent == [((*paid, "intent") if configured else (*unverified, "intent"))]


URL = "https://ws-test.example/compatible-mode/v1/systemone"
CHOICES = [("ORDER_LIST", "订单列表"), (NONE_KEY, "以上都不是")]


C_URL_ENV = "LLM_ALIYUN_C_DECISION_URL"
C_KEY = "test-c-key-not-real"
B_KEY = "test-b-key-not-real"


@pytest.fixture
def aliyun_env(monkeypatch):
    """Exercise the production route policy with synthetic workspace credentials."""
    monkeypatch.setenv(C_URL_ENV, URL)
    monkeypatch.setenv("LLM_ALIYUN_C_API_KEY", C_KEY)
    monkeypatch.setenv("LLM_ALIYUN_B_API_KEY", B_KEY)
    monkeypatch.delenv("LLM_ALIYUN_DECISION_URL", raising=False)
    monkeypatch.setattr(llm_router, "_quota_should_skip", lambda k: False)
    key = "aliyun_c_vl/decision-model"
    with llm_router._CB_LOCK:
        llm_router._CB_FAILURES.pop(key, None)
    yield
    with llm_router._CB_LOCK:
        llm_router._CB_FAILURES.pop(key, None)


def _use(monkeypatch, client):
    monkeypatch.setattr(llm_router, "_client_for", lambda account: client)


def test_aliyun_call_sends_systemone_shape_and_returns_probabilities(monkeypatch, aliyun_env):
    ok = _Resp(200, {"answers": {"intent": {"choice": "ORDER_LIST", "probabilities": {"ORDER_LIST": 0.8, NONE_KEY: 0.2}}},
                     "usage": {"input_tokens": 100}, "latency_ms": 90})
    client = _Client([ok])
    _use(monkeypatch, client)
    dist = asyncio.run(llm_router.call_aliyun_decision_choice("用户说：查订单", CHOICES))
    assert dist == {"ORDER_LIST": 0.8, NONE_KEY: 0.2}
    url, headers, body = client.sent[0]
    assert url == URL and headers["Authorization"] == f"Bearer {C_KEY}"  # C 账号 key, 不是 B 的
    assert body["model"] == "decision-model" and body["state"] == "用户说：查订单"
    assert body["questions"] == {"intent": {"type": "choice", "criteria": dict(CHOICES)}}


def test_aliyun_call_unconfigured_sends_nothing(monkeypatch, aliyun_env):
    monkeypatch.delenv(C_URL_ENV)
    client = _Client([_Resp(200, {})])
    _use(monkeypatch, client)
    with pytest.raises(llm_router.LLMChainExhausted) as ei:
        asyncio.run(llm_router.call_aliyun_decision_choice("x", CHOICES))
    assert em.classify_exception(ei.value) == "not_configured" and client.sent == []
    assert llm_router.aliyun_decision_enabled() is False


def test_aliyun_429_is_rate_limited_and_opens_the_breaker(monkeypatch, aliyun_env):
    client = _Client([_Resp(429, {"message": "Allocated quota exceeded, please increase your quota limit."})])
    _use(monkeypatch, client)
    for _ in range(llm_router.CB_THRESHOLD):
        with pytest.raises(llm_router.LLMChainExhausted) as ei:
            asyncio.run(llm_router.call_aliyun_decision_choice("x", CHOICES))
        assert em.classify_exception(ei.value) == "rate_limited"
    with pytest.raises(llm_router.LLMChainExhausted) as ei:  # 熔断开着: 不再发
        asyncio.run(llm_router.call_aliyun_decision_choice("x", CHOICES))
    assert em.classify_exception(ei.value) == "cb_open" and len(client.sent) == llm_router.CB_THRESHOLD


def test_aliyun_option_set_mismatch_is_rejected_not_patched(monkeypatch, aliyun_env):
    bad = _Resp(200, {"answers": {"intent": {"probabilities": {"ORDER_LIST": 1.0}}}})
    _use(monkeypatch, _Client([bad]))
    with pytest.raises(llm_router.LLMChainExhausted) as ei:
        asyncio.run(llm_router.call_aliyun_decision_choice("x", CHOICES))
    assert em.classify_exception(ei.value) == "invalid_choice_distribution"


def test_aliyun_concurrency_is_capped_at_two_per_worker(monkeypatch, aliyun_env):
    ok = _Resp(200, {"answers": {"intent": {"probabilities": {"ORDER_LIST": 0.8, NONE_KEY: 0.2}}}})
    client = _Client([ok], delay=0.05)
    _use(monkeypatch, client)

    async def five():
        return await asyncio.gather(*(llm_router.call_aliyun_decision_choice("x", CHOICES) for _ in range(5)))
    assert len(asyncio.run(five())) == 5
    assert client.max_inflight == 2


def test_aliyun_decision_b_workspace_uses_only_the_b_key(monkeypatch, aliyun_env):
    """AI-DECISION-HOTFIX-1130: LLM_ALIYUN_DECISION_URL 是 B 工作区, 只用 B key 打; C key 永不打到 B 工作区。"""
    b_url = "https://ws-b.example/compatible-mode/v1/systemone"
    monkeypatch.delenv(C_URL_ENV)
    monkeypatch.setenv("LLM_ALIYUN_DECISION_URL", b_url)
    ok = _Resp(200, {"answers": {"intent": {"probabilities": {"ORDER_LIST": 0.9, NONE_KEY: 0.1}}}})
    client = _Client([ok])
    _use(monkeypatch, client)
    assert llm_router.aliyun_decision_enabled() is True
    assert asyncio.run(llm_router.call_aliyun_decision_choice("x", CHOICES)) == {"ORDER_LIST": 0.9, NONE_KEY: 0.1}
    assert [(u, h["Authorization"]) for u, h, _b in client.sent] == [(b_url, f"Bearer {B_KEY}")]


def test_production_workspace_configuration_passes_its_own_allowlist_category(monkeypatch, aliyun_env):
    assert llm_router.ALIYUN_DECISION_PAIR == ("aliyun_c_vl", "decision-model")
    assert llm_router.ALIYUN_DECISION_URL_ENV == C_URL_ENV
    assert llm_router.ALIYUN_DECISION_PAIRS == (("aliyun_b_vl", "decision-model"), llm_router.ALIYUN_DECISION_PAIR)
    for pair in llm_router.ALIYUN_DECISION_PAIRS:
        assert llm_router._refuse_reason(*pair, workspace=True) is None
        assert llm_router._refuse_reason(*pair) == "native_only"
    assert llm_router.aliyun_decision_enabled() is True
    # 单独放行只限这两对, 别的型号 / A 账号的同名型号不被带出来
    assert llm_router._refuse_reason("aliyun_a_vl", "decision-model") == "not_allowlisted"
    assert llm_router._refuse_reason("aliyun_c_vl", "qwen3.8-flash") is not None


def test_aliyun_b_is_back_but_only_for_allowlisted_models_and_qwen38_flash_stays_refused(aliyun_env):
    assert "aliyun_b_vl" not in llm_router._DISABLED_ACCOUNTS
    assert llm_router._refuse_reason("aliyun_b_vl", "qwen-plus") == "paid_denylist"
    assert llm_router._refuse_reason("aliyun_b_vl", "qwen3.8-max-0902") == "not_allowlisted"
    assert llm_router.is_paid_denied("qwen3.8-flash")
    assert llm_router._refuse_reason("aliyun_c_vl", "qwen3.8-flash") is not None
    assert llm_router._refuse_reason("aliyun_b_vl", "qwen3.8-flash") is not None


def test_aliyun_decision_pair_is_on_no_chain():
    assert all(not set(llm_router.ALIYUN_DECISION_PAIRS).intersection(chain)
               for chain in llm_router.SLOT_MODELS.values())


def test_fallback_thresholds_default_to_the_b467_calibration():
    """2026-11-25 (B467) 在 A、C 免费额度模型上重量: clarify 0.3 -> 0.2, 其余三个不动。"""
    t = fc.FallbackThresholds()
    assert (t.clarify, t.read, t.margin, t.write) == (0.2, 0.05, 0.3, 0.4)
    assert fc.FallbackThresholds.from_env() == t


def test_semantic_read_prototype_uses_the_production_rule():
    """形态 D: E 线评测与线上共用一份 decide_v3 / 提示词, 不许各拷一份。"""
    import pathlib
    import sys
    here = pathlib.Path(__file__).resolve().parents[3] / "tests" / "semantic-read"
    sys.path.insert(0, str(here))
    try:
        import nogen_pipeline
    finally:
        sys.path.remove(str(here))
    assert nogen_pipeline.decide_v3 is fc.decide_v3
    assert nogen_pipeline.CLARIFY_RULES is fc.CLARIFY_RULES and nogen_pipeline.ACT_TEXT is fc.ACT_TEXT


def test_luna_success_calls_luna_once_and_never_calls_b(monkeypatch, _isolate):
    """The real orchestrator must never enter the combo after a Luna success."""
    calls = {'luna': 0, 'b': 0}
    monkeypatch.setattr(llm_router, 'decision_choice_enabled', lambda: True)
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)

    async def luna(messages, choices, **kwargs):
        calls['luna'] += 1
        return {v: (0.95 if d.startswith('ORDER_LIST：') else 0.0) for v, d in choices}

    async def b(*args, **kwargs):
        calls['b'] += 1
        raise AssertionError('Luna succeeded, so B must not be called')

    monkeypatch.setattr(llm_router, 'call_decision_choice', luna)
    monkeypatch.setattr(llm_router, '_call_aliyun_decision_pair', b)
    _run(ScriptedMatcher(act=NEW))
    assert calls == {'luna': 1, 'b': 0}


def test_combo_action_logprob_precedes_workspace(monkeypatch, _isolate):
    calls = []
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)
    async def pair(pair, state, choices, *, name, timeout):
        calls.append((name, pair))
        target = 'ORDER_LIST' if name == 'intent' else 'NEW_TASK'
        return {v: (0.9 if v == target else 0.0) for v, _ in choices}
    monkeypatch.setattr(llm_router, '_call_aliyun_decision_pair', pair)
    matcher = ScriptedMatcher(act=NEW)
    _run(matcher)
    assert calls == [('intent', llm_router.ALIYUN_B_DECISION_PAIR)]
    assert matcher.calls['act'] == 1


def test_combo_action_logprob_failure_then_b_then_c(monkeypatch, _isolate):
    calls = []
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)
    async def pair(pair, state, choices, *, name, timeout):
        calls.append((name, pair))
        if name == 'intent' and pair == llm_router.ALIYUN_DECISION_PAIR:
            return {v: (0.9 if v == 'ORDER_LIST' else 0.0) for v, _ in choices}
        raise _boom('http 503')
    monkeypatch.setattr(llm_router, '_call_aliyun_decision_pair', pair)
    matcher = ScriptedMatcher(act=_boom('logprob failed'))
    _run(matcher)
    for name in ('intent', 'act'):
        assert [pair for kind, pair in calls if kind == name] == list(llm_router.ALIYUN_DECISION_PAIRS)
    assert matcher.calls['act'] == 1


@pytest.mark.parametrize('workspace_enabled', [False, True])
def test_action_failure_keeps_logprob_reason(monkeypatch, _isolate, workspace_enabled):
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: workspace_enabled)
    async def fail_workspace(*args, **kwargs):
        raise _boom('http 503')
    monkeypatch.setattr(fc, 'aliyun_act', fail_workspace)
    monkeypatch.setattr(fc, 'aliyun_intent', fail_workspace)
    matcher = ScriptedMatcher(act=_boom('timeout'), qwen_intent=_boom('timeout'))
    result = asyncio.run(fc.run_fallback(matcher, 'test', 'operator', ROWS[:1], [],
                                       {CODES[0]: 'READ'}, fc.FallbackThresholds()))
    assert result.failures['qwen_act'] == fc._reason(_boom('timeout'))


def test_decision_chain_rejects_b_chat_models_and_banned_models():
    assert all(account not in llm_router._B_ACCOUNT_NAMES for account, _ in llm_router.ALIYUN_DECISION_PAIRS[1:])
    assert [p for p in llm_router._action_logprob_chain() if p[0] in llm_router._B_ACCOUNT_NAMES] == []
    assert llm_router._LOGPROB_ORDER[:2] == [('aliyun_a_vl', 'qwen4-35b-a3b'),
                                             ('aliyun_c_vl', 'qwen4-35b-a3b')]
    assert all(pair in llm_router._LOGPROB_VERIFIED for pair in llm_router._LOGPROB_ORDER)
    for chain in llm_router.SLOT_MODELS.values():
        assert all('qwen3.8-flash' not in model.lower() for _, model in chain)
    assert all(not any(x in model.lower() for x in ('glm', 'kimi', 'qwen3.8-flash'))
               for _, model in llm_router._LOGPROB_ORDER)


def test_b_quota_alert_retries_next_call_ignoring_old_state(monkeypatch, aliyun_env, caplog):
    monkeypatch.setattr(llm_router, '_B_DECISION_QUOTA_LAST_ALERT', None)
    clock = [100.0]
    monkeypatch.setattr(llm_router.time, 'monotonic', lambda: clock[0])
    monkeypatch.setenv('LLM_ALIYUN_DECISION_URL', URL)
    monkeypatch.delenv(C_URL_ENV)
    key = '/'.join(llm_router.ALIYUN_B_DECISION_PAIR)
    monkeypatch.setattr(llm_router, '_quota_should_skip', lambda k: True)
    strikes = []
    monkeypatch.setattr(llm_router, '_quota_record_exhausted', strikes.append)
    client = _Client([_Resp(403, {'message': 'quota exceeded'})])
    _use(monkeypatch, client)
    for now in (100.0, 159.0, 160.0):
        clock[0] = now
        with pytest.raises(llm_router.LLMChainExhausted):
            asyncio.run(llm_router.call_aliyun_decision_choice('x', CHOICES))
    assert len(client.sent) == 3
    assert not strikes
    assert sum('B_DECISION_QUOTA_ALERT' in record.message for record in caplog.records) == 2
    assert all(record.levelname == 'ERROR' for record in caplog.records if 'B_DECISION_QUOTA_ALERT' in record.message)


def test_b_busy_falls_through_to_c_without_waiting(monkeypatch, aliyun_env):
    monkeypatch.setenv('LLM_ALIYUN_DECISION_URL', URL)
    ok = _Resp(200, {'answers': {'intent': {'probabilities': {'ORDER_LIST': 0.8, NONE_KEY: 0.2}}}})
    client = _Client([ok])
    _use(monkeypatch, client)
    async def check():
        sem = llm_router._aliyun_decision_semaphore()
        for _ in range(sem._value):
            await sem.acquire()
        try:
            return await asyncio.wait_for(llm_router.call_aliyun_decision_choice('x', CHOICES), .5)
        finally:
            while sem.locked():
                sem.release()
    assert asyncio.run(check())['ORDER_LIST'] == .8
    assert len(client.sent) == 1
    assert client.sent[0][1]['Authorization'] == f'Bearer {C_KEY}'


def test_action_logprob_missing_probabilities_tries_next_pair(monkeypatch, _isolate):
    for name in ('A', 'C'):
        monkeypatch.setenv(f'LLM_ALIYUN_{name}_API_KEY', 'test-key')
    monkeypatch.setattr(llm_router, '_cb_should_skip', lambda _: False)
    monkeypatch.setattr(llm_router, '_quota_should_skip', lambda _: False)
    sent = []
    class Client:
        def __init__(self, account): self.account = account
        async def post(self, url, headers=None, json=None, timeout=None):
            sent.append((self.account, json['model']))
            body = {'choices': [{'message': {'content': 'A'}}]} if self.account == 'aliyun_a_vl' else _act_body(NEW)
            return _Resp(200, body)
    monkeypatch.setattr(llm_router, '_client_for', Client)
    result = asyncio.run(fc.qwen_act(DecisionMatcher(), '查订单', 'operator', []))
    assert sent == [('aliyun_a_vl', 'qwen4-35b-a3b'), ('aliyun_c_vl', 'qwen4-35b-a3b')]
    assert result['NEW_TASK'] == pytest.approx(.9)

@pytest.mark.parametrize("failure,score", [("timeout", .9999), ("cb_open", .995), ("model_refusal", .9998)])
def test_b846_missing_purpose_and_action(monkeypatch, _isolate, failure, score, caplog):
    _luna(monkeypatch, raises=_boom(failure))
    code = "QUALITY_CHECK_QUERY" if score == .995 else "SHIPMENT_QUERY"
    monkeypatch.setitem(ROWS[0], "intent_code", code)
    monkeypatch.setitem(globals(), "CODES", [code, *CODES[1:]])
    _aliyun(monkeypatch, _isolate, dist={code: score, NONE_KEY: 1 - score})
    matcher = ScriptedMatcher(act=_boom("quota_skip"))

    async def unavailable(*args, **kwargs):
        return None

    matcher.request_purpose = unavailable
    with caplog.at_level("INFO", logger="ai.orchestrator"):
        result = _run(matcher)
    assert not result.requiresConfirmation
    assert result.bestMatch.intentCode == code
    assert result.timingMs["purposeReadOnly"] == 1
    assert "decisionClarify" not in result.timingMs
    assert any("fallbackAccepted=true provider=" in r.message and f"score={score}" in r.message
               and f"model={llm_router.ALIYUN_B_DECISION_PAIR[1]}" in r.message
               and result.userInput not in r.message for r in caplog.records)


@pytest.mark.parametrize("score,override,ask", [(.5, None, True), (.9999, .99999, True),
                                                (.9, None, False), (.85, .8, False),
                                                (.69, .01, True), (.7, .01, False)])
def test_b846_threshold(monkeypatch, _isolate, score, override, ask):
    _luna(monkeypatch, raises=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": score, NONE_KEY: (1 - score) / 2,
                                         "ORDER_STATUS": (1 - score) / 2})
    kwargs = {} if override is None else {"fallback_accept_threshold": override}
    result = _run(ScriptedMatcher(act=_boom("quota_skip")), **kwargs)
    assert result.requiresConfirmation is ask
    assert bool(result.timingMs.get("decisionClarify")) is ask


@pytest.mark.parametrize("account,ask", [("b", False), ("local", True), ("glm_a", True)])
def test_b846_decision_slot_source(monkeypatch, _isolate, account, ask):
    _luna(monkeypatch, raises=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": .9999, NONE_KEY: .0001})
    call = llm_router.call_aliyun_decision_choice

    async def served_choice(*args, **kwargs):
        return llm_router.DecisionChoiceDistribution(await call(*args, **kwargs), account)

    monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", served_choice)
    result = _run(ScriptedMatcher(act=_boom("quota_skip")))
    assert result.requiresConfirmation is ask
    assert bool(result.timingMs.get("decisionClarify")) is ask
    assert bool(result.timingMs.get("fallbackUnavailableActionRead")) is not ask


def test_b846_primary_ask(monkeypatch, _isolate):
    _luna(monkeypatch, dist={CLARIFY_KEY: .9999, "ORDER_LIST": .0001})
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": .9999})
    assert _run(ScriptedMatcher()).requiresConfirmation
    assert not _isolate["aliyun_calls"]


def test_b846_explicit_fallback_ask(monkeypatch, _isolate):
    _luna(monkeypatch, raises=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, dist={"ORDER_LIST": .9999, NONE_KEY: .0001})
    result = _run(ScriptedMatcher(act={"NEED_CLARIFY": .99, "NEW_TASK": .01}))
    assert result.requiresConfirmation


def test_b846_write_to_java_confirm(monkeypatch, _isolate):
    _luna(monkeypatch, raises=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, dist={"RETURN_ORDER_CREATE": .9999, NONE_KEY: .0001})
    result = _run(ScriptedMatcher(act=NEW))
    assert result.bestMatch.intentCode == "RETURN_ORDER_CREATE"
    assert result.timingMs["fallbackWriteToJava"] == 1
    assert _run(ScriptedMatcher(act=_boom("quota_skip"))).requiresConfirmation


def test_b846_no_candidate(monkeypatch, _isolate, caplog):
    _luna(monkeypatch, raises=_boom("timeout"))
    _aliyun(monkeypatch, _isolate, raises=_boom("timeout"))
    with caplog.at_level("INFO", logger="ai.orchestrator"):
        result = _run(ScriptedMatcher(act=_boom("quota_skip"), qwen_intent=_boom("quota_skip")))
    assert result.requiresConfirmation
    assert result.bestMatch is None
    assert "fallbackAccepted=false provider=None score=None" in caplog.text
