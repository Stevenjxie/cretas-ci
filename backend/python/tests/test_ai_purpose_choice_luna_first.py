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

    async def _luna(self, messages, choices, *, name="intent", timeout=6.0, pair=None):
        self.calls.append(("luna", name))
        assert messages and messages[0]["role"] == "user" and "查库存" in messages[0]["content"]
        return self._answer(self.luna, choices, name)

    async def _workspace(self, state, choices, *, name="intent", timeout=6.0, **_):
        self.calls.append(("workspace", name))
        return self._answer(self.workspace, choices, name)

    async def _generative(self, payload, **_):
        self.calls.append(("generative", "purpose"))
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
