"""PURPOSE-CHOICE-1214: 「用户这句话的目的」这道题, Luna 能用时先问 Luna。

47 生产 12-14 18:50:48–18:51:39 (重开 Luna 之后): 选意图和判先问都是 "decision OK via openai/gpt-6-luna",
但 `purpose=UNAVAILABLE purpose_parse=fail`, 原因是 "All providers exhausted for decision: aliyun_b_vl/qwen4-max
quota_skip; deepseek-v4.1-flash quota_skip; ..."。目的这一步在 Luna 能用时跳过选择题, 只走生成链;
生成链上的免费模型额度用完, Luna 自己从没被问过目的。Java 随后约 1 秒回「系统暂时无法确认您的请求」。

这里跑真的 DecisionMatcher.request_purpose 和它的选择题分支; 只把 llm_router 的三个出口 (Luna 选择题、
工作空间选择题、生成链) 换成记录调用顺序的替身。⛔ 不发网络请求。
没有覆盖的: Orchestrator 入口到 request_purpose 的接线 (已有 test_ai_decision_workspace_hotfix 覆盖 Luna 关的情况),
以及 Luna 对目的题答得对不对 (要上线后跑探针看)。
"""
import asyncio
from types import SimpleNamespace

import pytest

from ai.matcher import decision as d
from ai.matcher.decision import DecisionMatcher, RequestPurpose, WriteRequest
from common import llm_router

QUOTA = ("[llm_router] All providers exhausted for decision: aliyun_b_vl/qwen4-max: quota_skip; "
         "aliyun_b_vl/deepseek-v4.1-flash: quota_skip; aliyun_c_vl/qwen3.8-max-0902: expired")
WRITES = {"WECHAT_GROUP_CREATE": "新建企业微信群", "ORDER_CREATE": "新建销售订单"}


class World:
    """三个出口各自怎么答; calls 按发生顺序记 (出口, 题名)。"""

    def __init__(self, monkeypatch, *, luna_on=True, workspace_on=True, cloud_on=True,
                 luna=None, workspace=None, generative=None):
        self.calls = []
        self.now, self.cost, self.timeouts, self.generative_budget = 100.0, {}, [], None
        monkeypatch.setattr(d, "time", SimpleNamespace(monotonic=lambda: self.now))
        self.luna, self.workspace, self.generative = luna or {}, workspace or {}, generative
        monkeypatch.setattr(llm_router, "decision_cloud_enabled", lambda: cloud_on)
        monkeypatch.setattr(llm_router, "decision_choice_available", lambda: luna_on)
        monkeypatch.setattr(llm_router, "aliyun_decision_enabled", lambda: workspace_on)
        monkeypatch.setattr(llm_router, "call_decision_choice", self._luna)
        monkeypatch.setattr(llm_router, "call_aliyun_decision_choice", self._workspace)
        monkeypatch.setattr(DecisionMatcher, "_call", self._generative)

    @staticmethod
    def _dist(choices, winner):
        values = [v for v, _ in choices]
        assert winner in values, (winner, values)
        rest = 0.1 / max(1, len(values) - 1)
        return {v: (0.9 if v == winner else rest) for v in values}

    def _answer(self, table, choices, name):
        answer = table.get(name)
        if answer is None:
            raise llm_router.LLMChainExhausted(f"{name}: unavailable")
        if answer == "garbage":
            return {"X": 1.0}
        return self._dist(choices, answer)

    def _spend(self, who, timeout):
        """这次调用花掉多少假时钟 (默认 0); 花的比给的超时多 = 超时。"""
        self.timeouts.append((who, round(timeout, 2)))
        cost = self.cost.get(who, 0.0)
        self.now += min(cost, timeout)
        if cost > timeout:
            raise llm_router.LLMChainExhausted(f"{who}: timeout")

    async def _luna(self, messages, choices, *, name="intent", timeout=6.0, pair=None):
        self.calls.append(("luna", name))
        self._spend("luna", timeout)
        assert messages and messages[0]["role"] == "user" and "查库存" in messages[0]["content"]
        return self._answer(self.luna, choices, name)

    async def _workspace(self, state, choices, *, name="intent", timeout=6.0, **_):
        self.calls.append(("workspace", name))
        self._spend("workspace", timeout)
        return self._answer(self.workspace, choices, name)

    async def _generative(self, payload, **_):
        self.calls.append(("generative", "purpose"))
        self.generative_budget = d.CALL_BUDGET.get()
        if self.generative is None:
            raise llm_router.LLMChainExhausted(QUOTA)
        return {"choices": [{"message": {"content": self.generative}}]}


def ask(write_options=None):
    async def run():
        d.PURPOSE_PARSE.set("unset")
        d.PURPOSE_SOURCE.set("unset")
        got = await DecisionMatcher().request_purpose("查库存", "operator", [], write_options)
        return got, d.PURPOSE_PARSE.get(), d.PURPOSE_SOURCE.get()
    return asyncio.run(run())


def test_luna_answers_the_purpose_when_the_generative_chain_is_out_of_quota(monkeypatch):
    """生产 18:50 的形状: Luna 开着, 生成链全部 quota_skip。目的来自 Luna, 生成链和工作空间都没被问。"""
    world = World(monkeypatch, luna={"purpose": "CURRENT"})
    assert ask() == (RequestPurpose.CURRENT, "strict", "decision_choice")
    assert world.calls == [("luna", "purpose")]


@pytest.mark.parametrize("luna_answer", [None, "garbage"], ids=["luna_raises", "luna_bad_distribution"])
def test_luna_failing_falls_to_the_workspace_model(monkeypatch, luna_answer):
    world = World(monkeypatch, luna={"purpose": luna_answer}, workspace={"purpose": "CONSULTATION"})
    assert ask() == (RequestPurpose.CONSULTATION, "strict", "workspace")
    assert world.calls == [("luna", "purpose"), ("workspace", "purpose")]


def test_luna_and_workspace_both_failing_falls_to_the_generative_chain(monkeypatch):
    world = World(monkeypatch, generative='{"purpose": "SOCIAL"}')
    assert ask() == (RequestPurpose.SOCIAL, "strict", "generative")
    assert world.calls == [("luna", "purpose"), ("workspace", "purpose"), ("generative", "purpose")]


def test_everything_failing_reports_no_purpose_instead_of_inventing_one(monkeypatch):
    world = World(monkeypatch)
    assert ask() == (None, "fail", "none")
    assert world.calls == [("luna", "purpose"), ("workspace", "purpose"), ("generative", "purpose")]


@pytest.mark.parametrize("luna,outcome", [({"purpose": "CURRENT"}, "ok"), ({"purpose": "garbage"}, "no_probs"),
                                          ({"purpose": None}, None)], ids=["ok", "bad_distribution", "raises"])
def test_each_luna_purpose_call_logs_one_duration_line_without_the_sentence(monkeypatch, caplog, luna, outcome):
    """12-15: 每次 Luna 调用一行耗时 (调用名 / 毫秒 / 结果码), 用来量三次串行调用与总时限的关系; 不带原话。"""
    World(monkeypatch, luna=luna, workspace={"purpose": "CONSULTATION"})
    with caplog.at_level("INFO", logger=d.__name__):
        ask()
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("luna_call ")]
    assert len(lines) == 1 and lines[0].startswith("luna_call name=purpose ms=")
    assert "查库存" not in lines[0]
    got = lines[0].rsplit("outcome=", 1)[1]
    assert got == outcome if outcome else got not in ("ok", "no_probs", "")


def test_luna_only_no_workspace_still_gets_asked(monkeypatch):
    """工作空间关着 (或没配) 时, 以前这一步整个跳过; 现在 Luna 能用就问。Luna 也失败 ⇒ 不去碰关着的工作空间。"""
    world = World(monkeypatch, workspace_on=False, luna={"purpose": "INFORMATION_ONLY"})
    assert ask() == (RequestPurpose.INFORMATION_ONLY, "strict", "decision_choice")
    world = World(monkeypatch, workspace_on=False)
    assert ask() == (None, "fail", "none")
    assert world.calls == [("luna", "purpose"), ("generative", "purpose")]


def test_cloud_decisions_off_asks_no_choice_model(monkeypatch):
    """全本地模式不变: 选择题不问, 直接走生成链 (那条链在本地模式下落本地模型)。"""
    world = World(monkeypatch, cloud_on=False, luna={"purpose": "CURRENT"}, generative='{"purpose": "CURRENT"}')
    assert ask()[0] == RequestPurpose.CURRENT
    assert world.calls == [("generative", "purpose")]


def test_write_round_with_luna_asks_both_questions_on_luna(monkeypatch):
    """带写操作目录的轮次 (write_wechat_create 那条): Luna 先答目的=WRITE_REQUEST, 再答是哪个写操作。"""
    world = World(monkeypatch, luna={"purpose": "WRITE_REQUEST", "purpose_write_intent": "WECHAT_GROUP_CREATE"})
    assert ask(WRITES) == (WriteRequest("WECHAT_GROUP_CREATE"), "strict", "decision_choice")
    assert world.calls == [("luna", "purpose"), ("luna", "purpose_write_intent")]


def test_write_round_second_question_falls_to_workspace_when_luna_drops_out(monkeypatch):
    world = World(monkeypatch, luna={"purpose": "WRITE_REQUEST"},
                  workspace={"purpose_write_intent": "ORDER_CREATE"})
    assert ask(WRITES) == (WriteRequest("ORDER_CREATE"), "strict", "workspace")
    assert world.calls == [("luna", "purpose"), ("luna", "purpose_write_intent"),
                           ("workspace", "purpose_write_intent")]


def test_write_round_unanswered_second_question_is_reported_and_not_asked_twice(monkeypatch):
    """目的=写, 但哪个写操作谁都答不上, 生成链也没额度: 如实 None + write_choice_fail, 选择题不重复问一遍。"""
    world = World(monkeypatch, luna={"purpose": "WRITE_REQUEST"})
    assert ask(WRITES) == (None, "write_choice_fail", "none")
    assert world.calls == [("luna", "purpose"), ("luna", "purpose_write_intent"),
                           ("workspace", "purpose_write_intent"), ("generative", "purpose")]


def test_write_round_without_luna_keeps_the_old_order(monkeypatch):
    """Luna 不能用时带写操作目录的轮次顺序不变: 先生成链, 失败后才是工作空间两道选择题。"""
    world = World(monkeypatch, luna_on=False,
                  workspace={"purpose": "WRITE_REQUEST", "purpose_write_intent": "ORDER_CREATE"})
    assert ask(WRITES) == (WriteRequest("ORDER_CREATE"), "workspace_fallback", "workspace_decision_fallback")
    assert world.calls == [("generative", "purpose"), ("workspace", "purpose"),
                           ("workspace", "purpose_write_intent")]
    world = World(monkeypatch, luna_on=False, generative='{"purpose": "CURRENT"}')
    assert ask(WRITES)[0] == RequestPurpose.CURRENT
    assert world.calls == [("generative", "purpose")]


# ---- LUNA-TIMEOUTS-1214 (第 6 项): 整步一个截止时间; Luna 已经答不上就不再等它第二次 ----

def test_the_generative_chain_only_gets_what_the_choice_questions_left(monkeypatch):
    """r378 复审 P1: 以前最坏 Luna 2s + 工作空间 2s + 生成链 6s = 10s。整步预算就是一次决策调用的 6s:
    两道选择题各超时 2s 之后, 生成链只拿剩下的 2s。"""
    world = World(monkeypatch, generative='{"purpose": "CURRENT"}')
    world.cost = {"luna": 9.0, "workspace": 9.0}
    assert ask()[0] == RequestPurpose.CURRENT
    assert world.timeouts == [("luna", 2.0), ("workspace", 2.0)]
    assert world.generative_budget == pytest.approx(2.0)
    assert world.now == pytest.approx(104.0)


def test_choice_first_with_nothing_slow_gives_the_generative_chain_the_whole_budget(monkeypatch):
    world = World(monkeypatch, generative='{"purpose": "CURRENT"}')
    assert ask()[0] == RequestPurpose.CURRENT
    assert world.generative_budget == pytest.approx(6.0)
    assert d.CALL_BUDGET.get() is None              # 用完复位, 不漏到后面的决策调用


def test_a_spent_budget_does_not_start_the_generative_chain(monkeypatch):
    """写轮次四道选择题都拖到超时 (2+2+... 封顶在 6s 内): 预算用完, 生成链不再开, 如实 None。"""
    world = World(monkeypatch, luna={"purpose": "WRITE_REQUEST"})
    world.cost = {"luna": 1.9, "workspace": 9.0}

    async def slow_matcher():
        d.PURPOSE_PARSE.set("unset")
        return await DecisionMatcher(timeout_s=4.0).request_purpose("查库存", "operator", [], WRITES)
    # 预算 4s: 目的题 Luna 花 1.9s 答上; 写操作题 Luna 花 1.9s 答不上; 工作空间只拿到剩下的 0.2s 也超时
    assert asyncio.run(slow_matcher()) is None
    assert ("generative", "purpose") not in world.calls
    assert world.timeouts == [("luna", 2.0), ("luna", 2.0), ("workspace", 0.2)]   # 每次给出去的超时


def test_old_order_write_round_keeps_its_own_budgets(monkeypatch):
    """Luna 不能用的写轮次顺序和预算都不动: 生成链拿整份, 之后的工作空间选择题仍是各 2s。"""
    world = World(monkeypatch, luna_on=False,
                  workspace={"purpose": "WRITE_REQUEST", "purpose_write_intent": "ORDER_CREATE"})
    assert ask(WRITES)[0] == WriteRequest("ORDER_CREATE")
    assert world.generative_budget is None
    assert world.timeouts == [("workspace", 2.0), ("workspace", 2.0)]


def test_luna_that_failed_the_purpose_is_not_asked_the_write_question(monkeypatch):
    """r378 复审 P1 后半: 目的题上 Luna 已经失败, 写操作题直接问工作空间, 不再等 Luna 一次。"""
    world = World(monkeypatch, workspace={"purpose": "WRITE_REQUEST", "purpose_write_intent": "ORDER_CREATE"})
    assert ask(WRITES) == (WriteRequest("ORDER_CREATE"), "strict", "workspace")
    assert world.calls == [("luna", "purpose"), ("workspace", "purpose"), ("workspace", "purpose_write_intent")]


def test_source_label_names_who_answered_the_last_question(monkeypatch):
    """r378 复审 P2 (标记): Luna 答目的、工作空间答写操作 ⇒ source 记 workspace。这是记法, 不是缺陷。"""
    world = World(monkeypatch, luna={"purpose": "WRITE_REQUEST"}, workspace={"purpose_write_intent": "ORDER_CREATE"})
    assert ask(WRITES)[2] == "workspace"


def test_unanswered_write_question_then_generative_current_is_todays_behaviour(monkeypatch):
    """r378 复审 P2 (缺测试): 目的=写、但哪个写操作谁都答不上之后, 生成链仍会被问; 它回 CURRENT 时
    write_choice_fail 这个限制就没有了 (返回 CURRENT)。与 Luna 开着时的旧行为一致, 这里钉住现状,
    改它要另开卡: 不在本卡里悄悄变严或变松。"""
    world = World(monkeypatch, luna={"purpose": "WRITE_REQUEST"}, generative='{"purpose": "CURRENT"}')
    got, parse, source = ask(WRITES)
    assert got == RequestPurpose.CURRENT and source == "generative" and parse != "write_choice_fail"
    assert world.calls[-1] == ("generative", "purpose")


def test_the_real_generative_call_hands_the_remaining_budget_to_the_chain(monkeypatch):
    """接线: 真的 DecisionMatcher._call 把剩下的预算交给 call_chain (timeout 和 total_timeout 都是它); 没设就是整份。"""
    seen = []

    async def chain(slot, payload, *, timeout, total_timeout, **_):
        seen.append((timeout, total_timeout))
        return {"choices": [{"message": {"content": "{}"}}]}
    monkeypatch.setattr(llm_router, "call_chain", chain)

    async def run():
        matcher = DecisionMatcher(timeout_s=6.0)
        await matcher._call({"messages": []})
        token = d.CALL_BUDGET.set(1.5)
        try:
            await matcher._call({"messages": []})
        finally:
            d.CALL_BUDGET.reset(token)
        d.CALL_BUDGET.set(60.0)
        await matcher._call({"messages": []})
    asyncio.run(run())
    assert seen == [(6.0, 6.0), (1.5, 1.5), (6.0, 6.0)]
