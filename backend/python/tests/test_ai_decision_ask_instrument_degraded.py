"""判先问的读数与门槛必须出自同一个仪器 (FABLE-AI-RECURRING-1214 第 2 项)。

线上 12-12 08:03 起 A/C/B 的 qwen4-35b-a3b 免费额度全部用完 (quota_skip), 判先问退到 B decision model 的
判动作; 它的 NEED_CLARIFY 被套进给 35B 校的 0.2 门槛, 追问率从 24% 升到 71%, ai_live_probe 常驻 6 FAIL
(查库存 / 报工产量统计 / 本周生产报表 两个入口各一条)。下面的分布是 12-14 12:25 线上日志里的原值。

入口是 run_fallback 本身 (线上 /api/ai/intent/match 的退路链), 只把三次模型调用换成假传输。
"""
import asyncio
from unittest.mock import AsyncMock

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")

from ai.matcher import fallback_combo as fc
from common import llm_router


class QuotaSkip(RuntimeError):
    pass


PROD_1214 = {
    # 话术: (B 选意图分布, 期望结论, 期望意图)
    '查库存': ({'REPORT_INVENTORY': .49, 'MATERIAL_BATCH_QUERY': .03, fc.NONE_KEY: .39, fc.CLARIFY_KEY: .08},
            'EXECUTE', 'REPORT_INVENTORY'),
    '报工产量统计': ({'REPORT_PRODUCTION': .85, 'WORK_PROCESS_TASK_COMPLETE': .03, 'PRODUCTION_LINE_OUTPUT_RANK': .01,
                fc.NONE_KEY: .07, fc.CLARIFY_KEY: .04}, 'EXECUTE', 'REPORT_PRODUCTION'),
    '本周生产报表': ({'REPORT_PRODUCTION': .85, fc.NONE_KEY: .09, fc.CLARIFY_KEY: .06}, 'EXECUTE', 'REPORT_PRODUCTION'),
    # 阴性对照 (probe clarify_then_pick_1): 模型自己说要先问 (0.24) ⇒ 仍然追问
    '这个客户的量给我弄一下': ({'CUSTOMER_PURCHASE_HISTORY': .23, 'SALES_NEED_CREATE': .06, 'ORDER_LIST': .06,
                     'CUSTOMER_LIST': .04, fc.NONE_KEY: .35, fc.CLARIFY_KEY: .24}, 'CLARIFY',
                    'CUSTOMER_PURCHASE_HISTORY'),
}
MODES = {'REPORT_INVENTORY': 'READ', 'MATERIAL_BATCH_QUERY': 'READ', 'REPORT_PRODUCTION': 'READ',
         'WORK_PROCESS_TASK_COMPLETE': 'WRITE', 'PRODUCTION_LINE_OUTPUT_RANK': 'READ',
         'CUSTOMER_PURCHASE_HISTORY': 'READ', 'SALES_NEED_CREATE': 'WRITE', 'ORDER_LIST': 'READ',
         'CUSTOMER_LIST': 'READ'}
# B 判动作偏澄清 (12-05 实测 28/40): 这里给一个过 0.2、但不是最大项的值, 与线上「几乎句句 ≥0.2」同形
B_ACT = {'NEW_TASK': .55, 'NEED_CLARIFY': .45}


def _run(monkeypatch, dist, *, qwen_act, b_act=None, with_candidates=True, thresholds=None):
    monkeypatch.setattr(llm_router, 'aliyun_decision_enabled', lambda: True)
    monkeypatch.delenv('AI_DECISION_ACTION_PRIMARY', raising=False)
    if with_candidates:  # 线上 47 的 Python 进程环境里是 true
        monkeypatch.setenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', 'true')
    else:
        monkeypatch.delenv('AI_DECISION_FALLBACK_ACT_WITH_CANDIDATES', raising=False)
    intent = AsyncMock(return_value=llm_router.DecisionChoiceDistribution(dict(dist), 'b'))
    b = AsyncMock(return_value=dict(b_act or B_ACT))
    monkeypatch.setattr(fc, 'aliyun_intent', intent)
    monkeypatch.setattr(fc, 'aliyun_act', b)
    monkeypatch.setattr(fc, 'qwen_act', qwen_act)
    matcher = type('Matcher', (), {})()
    matcher.choose_qwen = AsyncMock(side_effect=AssertionError('B 选意图成功时不该再调 qwen 选意图'))
    options = [{'intent_code': c} for c in dist if c not in (fc.NONE_KEY, fc.CLARIFY_KEY)]
    result = asyncio.run(fc.run_fallback(matcher, 'input', 'viewer', options, [], MODES,
                                         thresholds or fc.FallbackThresholds()))
    return result, b


@pytest.mark.parametrize('with_candidates', [True, False])
@pytest.mark.parametrize('phrase', list(PROD_1214))
def test_quota_skipped_ask_model_uses_b_intent_clarify(monkeypatch, phrase, with_candidates):
    dist, outcome, code = PROD_1214[phrase]
    result, b_act = _run(monkeypatch, dist, qwen_act=AsyncMock(side_effect=QuotaSkip('quota_skip')),
                         with_candidates=with_candidates)
    # 必然发生: 35B 失败被记下, 且确实退到了 B 判动作 (否则下面的结论不是在降级路径上量的)
    assert 'qwen_act' in result.failures and b_act.await_count == 1
    assert result.timing['askDegradedToBIntent'] == 1 and result.timing['askThresholdMilli'] == 150
    assert (result.outcome, result.intent) == (outcome, code)
    assert result.clarify_p == dist[fc.CLARIFY_KEY]


def test_healthy_ask_model_keeps_its_own_threshold(monkeypatch):
    """35B 可用时原路不变: 读它的 NEED_CLARIFY, 门槛 0.2, 不调 B 判动作。"""
    dist = PROD_1214['查库存'][0]
    for p, outcome in ((.21, 'CLARIFY'), (.19, 'EXECUTE')):
        result, b_act = _run(monkeypatch, dist, qwen_act=AsyncMock(return_value={'NEW_TASK': .7, 'NEED_CLARIFY': p}))
        assert b_act.await_count == 0 and 'askDegradedToBIntent' not in result.timing
        assert result.outcome == outcome and result.clarify_p == p


def test_degraded_threshold_is_configurable_and_bites(monkeypatch):
    """门槛真的在起作用: 同一条分布 (先问 0.08), 门槛降到 0.05 就该追问。"""
    monkeypatch.setenv('AI_DECISION_DEGRADED_ASK_THRESHOLD', '0.05')
    result, _ = _run(monkeypatch, PROD_1214['查库存'][0], qwen_act=AsyncMock(side_effect=QuotaSkip('quota_skip')),
                     thresholds=fc.FallbackThresholds.from_env())
    assert result.outcome == 'CLARIFY' and result.timing['askThresholdMilli'] == 50


def test_degraded_cancel_act_still_cancels(monkeypatch):
    """降级只换「先问」的读数, B 判出的取消动作照旧生效。"""
    result, _ = _run(monkeypatch, PROD_1214['查库存'][0], qwen_act=AsyncMock(side_effect=QuotaSkip('quota_skip')),
                     b_act={'CANCEL': .9, 'NEW_TASK': .05, 'NEED_CLARIFY': .05})
    assert result.outcome == 'NONE' and result.reason == 'act_cancel'


def test_local_mode_delegation_is_recorded_as_b_act(monkeypatch):
    """决策云关时 qwen_act 内部直接委托 aliyun_act: 来源要记成 aliyun_act, 同样走降级门槛, 不套 0.2。"""
    monkeypatch.setattr(llm_router, 'decision_cloud_enabled', lambda: False)

    async def delegated(*_args, **_kwargs):   # 与线上 qwen_act 在本地模式的行为同形: 返回的是 B 判动作的分布
        return dict(B_ACT)

    result, b_act = _run(monkeypatch, PROD_1214['查库存'][0], qwen_act=delegated)
    assert b_act.await_count == 0 and 'qwen_act' not in result.failures      # 没有失败, 是委托
    assert result.timing['askDegradedToBIntent'] == 1 and result.clarify_a is None
    assert (result.outcome, result.intent) == ('EXECUTE', 'REPORT_INVENTORY')
