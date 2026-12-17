"""
_SAFE_MODELS 注册表自身的闸。

与 test_llm_router_chains.py 的分工: 这里只管「注册表这张表对不对」,
链怎么拼、顺序对不对在 chains 那边。
"""
import asyncio
import datetime
import importlib.util
import json
import sys
from unittest import mock

import pytest

# 2026-10-29: 没有工厂上下文的外发会被拒绝; 本文件测路由 / 出口行为, 按本厂请求跑 (见 conftest)
pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", "egress_as_factory_request")

from common import llm_router


def _liveness_module():
    path = __import__("pathlib").Path(__file__).resolve().parents[1] / "smartbi" / "scripts" / "minimal_safe_set_liveness.py"
    spec = importlib.util.spec_from_file_location("minimal_safe_set_liveness_test", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _run_liveness(monkeypatch, tmp_path, pairs, behavior, skip_reason=lambda pair: None):
    module = _liveness_module()
    monkeypatch.setattr(module, "skip_reason", skip_reason)
    slots = [module.R.SLOT.REVIEW, module.R.SLOT.CHART, module.R.SLOT.REASONING]
    monkeypatch.setattr(module.R, "SLOT_MODELS", {slot: list(pairs) for slot in slots})
    monkeypatch.setattr(module.R, "_MINIMAL_SAFE_SET", frozenset(pairs))
    monkeypatch.setattr(module.R, "_SAFE_MODELS", frozenset(pairs))
    calls = []

    async def fake_call_chain(slot, payload, chain=None, timeout=None):
        account = chain[0]
        pair = (account, next(model for model in pairs if model[0] == account)[1])
        assert module.R.SLOT_MODELS[slot] == [pair]
        calls.append((pair, slot, payload))
        return behavior(pair, slot, payload)

    monkeypatch.setattr(module.R, "call_chain", fake_call_chain)
    out = tmp_path / "liveness.json"
    monkeypatch.setenv("PROBE_OUT", str(out))
    monkeypatch.setattr(sys, "argv", ["minimal_safe_set_liveness", "--scope", "minimal"])
    rc = asyncio.run(module.main())
    return rc, out, calls


def test_liveness_probe_executes_exact_pair_and_all_three_profiles_offline(monkeypatch, tmp_path):
    pair = ("aliyun_b_vl", "qwen4-max")

    def good(_pair, _slot, payload):
        content = "{}" if "Return one JSON object" in payload["messages"][1]["content"] else "factory ok"
        return {"choices": [{"message": {"content": content}}]}

    rc, out, calls = _run_liveness(monkeypatch, tmp_path, [pair], good)
    assert rc == 0
    assert len(calls) == 6  # 2 queries × 3 profile representatives
    assert all(call[0] == pair for call in calls)
    assert out.read_text(encoding="utf-8")


def test_liveness_probe_distinguishes_partial_and_instrument_failure(monkeypatch, tmp_path):
    pair = ("aliyun_b_vl", "qwen4-max")
    partial = ("factory_partial", "factory-model")

    def one_failed(target, _slot, payload):
        if target == partial and payload["messages"][1]["content"].startswith("请给出"):
            raise RuntimeError("mock timeout")
        return {"choices": [{"message": {"content": "{}" if "Return one JSON object" in payload["messages"][1]["content"] else "ok"}}]}

    rc, out, _ = _run_liveness(monkeypatch, tmp_path, [pair, partial], one_failed)
    assert rc == 1
    assert '"partial": 1' in out.read_text(encoding="utf-8")

    def dead(_pair, _slot, _payload):
        raise RuntimeError("mock unavailable")

    rc, _, _ = _run_liveness(monkeypatch, tmp_path, [pair], dead)
    assert rc == 2


def test_liveness_probe_skips_expired_and_keyless_entries_and_all_skipped_is_not_measured(monkeypatch, tmp_path):
    """2026-11-25 Steve 定 (B467): 到期当天、没配 key、不允许的型号都不发请求; 全跳过 = rc 2。"""
    real = _liveness_module().skip_reason
    pair = ("aliyun_b_vl", "qwen4-max")
    expiry = llm_router._SAFE_MODELS[pair]
    monkeypatch.setattr(llm_router, "_registry_stale", lambda *a, **k: False)
    monkeypatch.setattr(llm_router, "_provider_config", lambda a: ("https://llm.test/v1", "k"))

    def good(_pair, _slot, payload):
        return {"choices": [{"message": {"content": "{}"}}]}

    def run(today, key="k", pairs=(pair,)):
        # _run_liveness 把 _SAFE_MODELS 换成集合, 判定先按真注册表算好
        with monkeypatch.context() as m:
            m.setattr(llm_router, "_today", lambda: today)
            m.setattr(llm_router, "_provider_config", lambda a: ("https://llm.test/v1", key))
            verdict = {p: real(p) for p in pairs}
            return verdict, *_run_liveness(m, tmp_path, list(pairs), good, skip_reason=verdict.get)

    verdict, rc, out, calls = run(expiry)
    assert verdict == {pair: "expired"} and calls == [] and rc == 2
    assert json.loads(out.read_text(encoding="utf-8"))["skipped"] == {"aliyun_b_vl/qwen4-max": "expired"}
    verdict, rc, out, calls = run(expiry - datetime.timedelta(days=1), key="")
    assert verdict == {pair: "empty_key"} and calls == [] and rc == 2
    # 对照: 前一天、有 key 照常探; 同场另一条不允许的只记跳过, 不算 dead
    refused = ("aliyun_b_vl", "qwen-plus")
    verdict, rc, out, calls = run(expiry - datetime.timedelta(days=1), pairs=(pair, refused))
    assert rc == 0 and calls and {c[0] for c in calls} == {pair}
    body = json.loads(out.read_text(encoding="utf-8"))
    assert body["dead"] == 0 and list(body["skipped"]) == ["aliyun_b_vl/qwen-plus"]


def test_liveness_probe_rejects_orphan_malformed_json_and_output_failure(monkeypatch, tmp_path):
    pair = ("aliyun_b_vl", "qwen4-max")
    orphan = ("orphan", "not-on-chain")
    malformed = ("malformed", "malformed-model")

    def mixed(target, _slot, payload):
        if target == malformed and "Return one JSON object" in payload["messages"][1]["content"]:
            return {"choices": [{"message": {"content": "not-json"}}]}
        return {"choices": [{"message": {"content": "{}" if "Return one JSON object" in payload["messages"][1]["content"] else "ok"}}]}

    # The orphan is in the allowlist but absent from every slot chain.
    module = _liveness_module()
    monkeypatch.setattr(module, "skip_reason", lambda pair: None)
    monkeypatch.setattr(module.R, "SLOT_MODELS", {slot: [pair] for slot, _ in module.PROFILE_REPS})
    monkeypatch.setattr(module.R, "_MINIMAL_SAFE_SET", frozenset([pair, orphan]))
    monkeypatch.setattr(module.R, "_SAFE_MODELS", frozenset([pair, orphan]))
    monkeypatch.setattr(module.R, "call_chain", lambda *args, **kwargs: None)
    monkeypatch.setenv("PROBE_OUT", str(tmp_path / "orphan.json"))
    monkeypatch.setattr(sys, "argv", ["minimal_safe_set_liveness", "--scope", "minimal"])
    assert asyncio.run(module.main()) == 2

    rc, _, _ = _run_liveness(monkeypatch, tmp_path, [pair, malformed], mixed)
    assert rc == 1

    def cannot_write(*_args, **_kwargs):
        raise OSError("mock disk full")

    monkeypatch.setattr(module, "open", cannot_write, raising=False)
    # Restore a valid pair-only registry for the output-I/O case.
    monkeypatch.setattr(module.R, "SLOT_MODELS", {slot: [pair] for slot, _ in module.PROFILE_REPS})
    monkeypatch.setattr(module.R, "_MINIMAL_SAFE_SET", frozenset([pair]))
    monkeypatch.setattr(module.R, "_SAFE_MODELS", frozenset([pair]))
    monkeypatch.setattr(module.R, "call_chain", lambda *args, **kwargs: {"choices": [{"message": {"content": "ok"}}]})
    monkeypatch.setattr(sys, "argv", ["minimal_safe_set_liveness", "--scope", "minimal"])
    assert asyncio.run(module.main()) == 2


def test_minimal_safe_set_is_subset_of_safe_models():
    """stale fail-safe 只能退守到真实存在于白名单里的条目。

    _refuse_reason 的顺序是: registry_stale 时只放行 _MINIMAL_SAFE_SET
    → 紧接着查 (account, model) in _SAFE_MODELS。所以最小集里任何不在
    _SAFE_MODELS 的条目在 stale 分支下会被判 not_allowlisted ——
    fail-safe 会 fail 成「没有地板」, 恰恰是它想防的那件事。
    """
    orphans = sorted(p for p in llm_router._MINIMAL_SAFE_SET
                     if p not in llm_router._SAFE_MODELS)
    assert orphans == [], (
        f"_MINIMAL_SAFE_SET 有 {len(orphans)} 个条目不在 _SAFE_MODELS 里, "
        f"stale 时会被 _refuse_reason 判 not_allowlisted: {orphans}"
    )


# 2026-08-09 三账号控制台截图 ∩ 生产探针(经 _apply_slot_params, 判据为非空 content)
# 的交集。单边证据不收: 控制台有余量但探针 403 的不收(aliyun_c/deepseek-v4-flash-0731);
# 探针 200 但控制台未列的更不收 —— 那说明「用完即停」没覆盖它, 可能真在计费(glm-5.2)。
#
# 2026-08-10: 生产探针首次对本注册表整体实跑, 发现 3 条 08-09 当天还 OK 的条目
# 24 小时内变成 403 quota, 已按「移除只需探针证据」剔除 —— 见 llm_router.py
# `_SAFE_MODELS` 后面的 "2026-08-10 探针复审剔除" 段落:
#   aliyun_c/qwen3-max-2025-09-23, aliyun_c/qwen3-vl-32b-instruct,
#   aliyun_c/qwen3.7-max (与 qwen3.7-max-2026-05-17/-preview/-2026-05-20 不同模型)。
#: 人审冻结表。⛔ 改注册表必须同步改这张表, 而改这张表要求有当天的证据。
#:
#: 🔴 2026-08-15 owner 裁定收敛到 aistore / deepseek / zhipu 三家
#:    (原话:「暂时限制用 ai store 和 deepseek 还有 zhipu, 后面我有要求的时候
#:    我们再说」)。旧的 aliyun / tencent / ark 冻结表**直接替换, ⛔ 不留注释**:
#:    这张表不是历史记录, 是**对当前状态的断言**; 把旧值留在里面(哪怕注释掉)
#:    它就同时是「记录」又是「断言」—— 同一个东西有两份, 它一定会漂。
#:    留痕已有两份且都是权威位置: git 历史(完整旧表 + 那个 commit)、
#:    以及 llm_router.py 里 08-09 / 08-13 两轮人审结论的审计注释。
#:
#: 🔴 2026-10-07 Steve 复审裁定「清掉死通道, 大模型后备只留我们自己的阿里云账号」:
#:    aistore ×3(401, 09-13 已过期)/ deepseek ×2(401)/ zhipu ×1(429)整体删除,
#:    同样**直接替换, ⛔ 不留注释**(理由同上)。读数见 llm_router 的 `_REGISTRY_AUDIT_PROBE`。
#: 🔴 2026-11-12 (LLM-PROVIDER-SWITCH): 新增 6 条付费条目(当天评测密钥探针, 读数见 `_REGISTRY_AUDIT_PROBE`)。
#:    它们**默认不进任何链**(Steve 同日定: 长期是阿里云 + 本地; 付费两家只在配了出口时可选启用),
#:    在册是为了启用那天计费护栏已经认得它们。
_FROZEN_REGISTRY = {
    ("anthropic", "claude-haiku-5-5"): None,
    ("anthropic", "claude-sonnet-5-5"): None,
    ("openai", "gpt-5.4-nano"): None,
    ("openai", "gpt-5.4-mini"): None,
    ("openai", "gpt-4.1-mini"): None,
    ("openai", "gpt-6-luna"): None,
    # 12-17 独立冻结，避免生产额度表变化时测试期望随之变化。
    ("aliyun_c_vl", "glm-5.4"): datetime.date(2027, 1, 13),
    ("aliyun_b_vl", "glm-5.4"): datetime.date(2027, 1, 13),
    ("aliyun_b_vl", "qwen4-max"): datetime.date(2027, 2, 14),
    ("aliyun_b_vl", "kimi-k3.1-pro"): datetime.date(2027, 2, 2),
    ("aliyun_b_vl", "deepseek-v4.1-flash-1017"): datetime.date(2027, 1, 17),
    ("aliyun_b_vl", "deepseek-v4.1-flash"): datetime.date(2026, 12, 13),
    # 2026-11-03 Steve 裁定「换模型 用aurora或者加拿大macmini的模型」→ 加拿大 Mac mini 上的
    # ollama qwen3:8b 作文本槽最后一跳兜底(自有机器, 无计费面)。
    ("local_canada", "qwen3:8b"): None,
}


def test_registry_matches_frozen_probe_result():
    """人审冻结表 vs 代码里的注册表。两边来源不同, 不是恒真式。"""
    assert llm_router._SAFE_MODELS == _FROZEN_REGISTRY


def test_exhausted_glm_refused_even_when_choice_enabled(monkeypatch):
    monkeypatch.setenv("AI_DECISION_GLM_ENABLED", "1")
    pair = ("aliyun_a_vl", "glm-5.4")
    assert pair not in llm_router._ALIYUN_FREE_QUOTA
    token = llm_router._CHOICE_PAIR.set(pair)
    try:
        assert llm_router._slot_refuse_reason(llm_router.SLOT.DECISION, *pair) == "not_allowlisted"
    finally:
        llm_router._CHOICE_PAIR.reset(token)


def test_minimal_safe_set_is_a_subset_of_the_registry():
    """⚠️ 两张表**当前内容相同是偶然, 不是设计**:
    一张是计费白名单, 一张是 registry 超龄后的最小可信集, 语义不同。

    ⇒ 这里只断言**子集**关系(那才是真不变式), ⛔ 不断言相等 —— 否则下一个人
      看到「两张表一样」会以为其中一张多余, 把它删掉。
    """
    assert llm_router._MINIMAL_SAFE_SET <= set(llm_router._SAFE_MODELS)
    assert llm_router._MINIMAL_SAFE_SET, "最小集空了 —— 超龄之后就没有任何可用候选"


def test_every_text_chain_ends_on_the_text_tail():
    """每个文本槽的链非空, 且链尾是 `_TEXT_TAIL` 的成员。

    🔴 2026-10-07 改写。原版 `test_fast_non_dashscope_floor_precedes_the_slow_one`
       断言「zhipu 必须是**链的最后一位**」—— 那条判据的主语(zhipu/glm-4.5-air)
       随 Steve 的复审裁定出局了(429 配额尽), 断言守的是**已经不想要的旧行为**
       (形态 C‴), 红得理直气壮但不该修回去。
       它背后的两件事仍然成立, 拆成两条:
         ① 文本槽有地板且地板在链尾(本条, 断言 SLOT_MODELS —— call_chain 真正遍历的那个);
         ② 「必须排最后」由 `_ABSOLUTE_LAST` 结构键保证(下一条, 用合成成员钉机制)。
    """
    # VL / WAREHOUSE_VL / DECISION 不追加文本地板(见 _NO_TEXT_TAIL_SLOTS 的理由)。
    assert llm_router.SLOT.VL in llm_router._NO_TEXT_TAIL_SLOTS
    tail = set(llm_router._TEXT_TAIL)
    assert tail, "文本地板空了 —— 每个文本槽都会是空链"
    checked = 0
    for slot, chain in llm_router.SLOT_MODELS.items():
        if slot in llm_router._NO_TEXT_TAIL_SLOTS:
            continue
        assert chain, f"{slot.value} 是空链"
        # 2026-11-25: 地板只剩本地; 本地优先的槽它在链头, 其余在链尾。
        where = 0 if slot in llm_router._LOCAL_FIRST_SLOTS else -1
        assert chain[where] in tail, f"{slot.value}: 位置 {where} 的 {chain[where]} 不是文本地板成员"
        checked += 1
    assert checked >= 7, f"只扫到 {checked} 个文本槽 —— 闸空转了一部分"


def test_absolute_last_mechanism_still_sinks_its_members(monkeypatch):
    """`_ABSOLUTE_LAST` 今天是**空集**(唯一成员 zhipu 已出局), 机制必须仍然有效。

    ⛔ 空集合上的「成员都在最后」恒真 —— 所以这里**造一个合成成员**:
    把 CHAT 链的**链头**塞进 `_ABSOLUTE_LAST`, 重建链, 它必须落到最后一位。
    阴性对照: 不塞时它确实是链头(否则「落到最后」可能只是它本来就在最后)。

    ⚠️ 必须把 `_today` 钉在能力表测量日: 能力表超龄时 `_build_chain` 退回纯到期日
       排序, 根本不看 `_ABSOLUTE_LAST`(2026-10-07 prod 上就是这个状态 —— 能力表
       08-13 测, 早已超龄)。不钉日期, 这条测的就是另一条分支。
    """
    from unittest import mock

    # 2026-11-12: CHAT 现在本地优先(链头由 `_LOCAL_FIRST_SLOTS` 后处理挪过), 用阿里云优先的 INSIGHTS
    #    才测得到排序键本身。
    slot = llm_router.SLOT.INSIGHTS
    monkeypatch.setattr(llm_router, "_FREE_QUOTA_ACCOUNTS", frozenset())  # 2026-11-25: 免费额度条目按书写顺序固定, 这里放开才测得到排序
    # 地板只剩本地一条, 这里临时放三条进地板才比得出「谁在最后」。
    monkeypatch.setitem(llm_router._SLOT_POOLS, slot, [])
    monkeypatch.setattr(llm_router, "_TEXT_TAIL", [
        ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "kimi-k3.1-pro"), ("local_canada", "qwen3:8b")])
    assert slot not in llm_router._LOCAL_FIRST_SLOTS
    with mock.patch.object(llm_router, "_today",
                           lambda: llm_router._CAPABILITY_MEASURED_AT):
        assert llm_router._capability_stale() is False
        base = llm_router._build_chain(slot)
        assert len(base) >= 2, f"CHAT 链不足两条, 无法构造本用例: {base}"
        victim = base[0]
        monkeypatch.setattr(llm_router, "_ABSOLUTE_LAST", frozenset({victim}))
        sunk = llm_router._build_chain(slot)
    assert sunk[-1] == victim, f"_ABSOLUTE_LAST 成员 {victim} 没有被沉底: {sunk}"
    assert sorted(sunk) == sorted(base), "沉底不许增删条目"


#: 人写的「我们自己的阿里云逻辑账号」名单 —— 与 llm_router 的 `_ALIYUN_ACCOUNTS`
#: **来源不同**(那张表还含 aliyun_a/b/c 等早已退役的名字), 不是恒真式。
_OUR_ALIYUN_ACCOUNTS = frozenset({"aliyun_a_vl", "aliyun_b_vl", "aliyun_c_vl"})  # 2026-11-30 B 恢复


#: 2026-11-03 Steve 追加裁定: 自有机器上的本地模型(加拿大 Mac mini)也算「我们自己的」。
#: ⛔ 这不是把死通道请回来 —— 它没有计费面, 数据不出我们自己的机器。
_OUR_MACHINE_ACCOUNTS = frozenset({"local_canada", "aurora_chart"})
_OUR_ACCOUNTS = _OUR_ALIYUN_ACCOUNTS | _OUR_MACHINE_ACCOUNTS


def _non_aliyun(pairs):
    """名字沿用旧的, 语义 = 「既不是我们的阿里云账号、也不是我们自己机器上的本地账号」。"""
    return sorted({p for p in pairs if p[0] not in _OUR_ACCOUNTS})


def test_only_our_aliyun_accounts_remain_after_the_2026_10_07_ruling():
    """Steve 2026-10-07:「大模型后备只留我们自己的阿里云账号」。

    四个地方都要查, 缺一个就有一条后门: 计费白名单 / 超龄最小集 / 实际链 /
    DEFAULT_CHAIN(本文件声明的「账号清单唯一来源」)。
    """
    # 阴性对照: 判定函数必须**判得出**一个非阿里云条目, 否则下面全绿没有意义。
    assert _non_aliyun([("zhipu", "glm-4.5-air"), ("aliyun_a_vl", "x")]) == [
        ("zhipu", "glm-4.5-air")]
    # 2026-11-12: 付费两家可以**在册**(计费护栏认得它们), 但默认**不在任何链上** —— 链上仍然只有我们的。
    paid = llm_router._PAID_ACCOUNTS
    assert _non_aliyun(p for p in llm_router._SAFE_MODELS if p[0] not in paid) == []
    assert _non_aliyun(p for p in llm_router._MINIMAL_SAFE_SET if p[0] not in paid) == []
    for slot, chain in llm_router.SLOT_MODELS.items():
        assert _non_aliyun(chain) == [], f"{slot.value} 链上有非阿里云条目"
    assert set(llm_router.DEFAULT_CHAIN) <= _OUR_ACCOUNTS | paid
    # 2026-11-03: 本地兜底进了册; 2026-11-12 起本地优先的槽它在链头, 其余文本槽它在链尾。
    local = ("local_canada", "qwen3:8b")
    assert local in llm_router._SAFE_MODELS
    for slot, chain in llm_router.SLOT_MODELS.items():
        if slot in llm_router._NO_TEXT_TAIL_SLOTS:
            continue
        where = 0 if slot in llm_router._LOCAL_FIRST_SLOTS else -1
        assert chain[where] == local, f"{slot.value}: 本地不在应在的位置({where}): {chain}"
    assert llm_router._SAFE_MODELS, "注册表空了 —— 上面几条恒真"


_REMOVED_CHANNELS = [
    # (逻辑账号, key 环境变量, base_url 环境变量)
    ("aistore", "LLM_AISTORE_API_KEY", "LLM_AISTORE_BASE_URL"),
    ("deepseek", "LLM_DEEPSEEK_API_KEY", "LLM_DEEPSEEK_BASE_URL"),
    ("zhipu", "LLM_ZHIPU_API_KEY", "LLM_ZHIPU_BASE_URL"),
]


@pytest.mark.parametrize("account,key_env,url_env", _REMOVED_CHANNELS)
def test_removed_channel_cannot_be_revived_by_env_alone(monkeypatch, account, key_env, url_env):
    """prod 的 .env.prod 里这三家的 key 仍在(2026-10-07 实读: 非空)。删了映射之后,
    环境变量**不许**再把通道接回来 —— 否则「清掉死通道」只是清掉了一张表。

    主读数: `_provider_config` 返回空; `call_chain(chain=[account])` 明确抛
    no_candidates, 且 HTTP 客户端**一次都没被调用**。
    必然读数(硬约束 9): 同一个测试里, 对一个在册账号同样的调用**真的发出了请求**
    —— 否则「没发请求」可能只是桩根本没装上。
    """
    monkeypatch.setenv(key_env, "sk-" + "x" * 32)
    monkeypatch.setenv(url_env, "https://example.invalid/v1")
    assert llm_router._provider_config(account) == ("", ""), (
        f"{account} 的映射还在 —— 环境变量能把它接回来")

    calls = []

    class _Client:
        async def post(self, url, headers=None, json=None, timeout=None):  # noqa: A002
            calls.append((url, (json or {}).get("model")))
            resp = mock.MagicMock()
            resp.status_code = 200
            resp.text = "{}"
            resp.json = mock.MagicMock(return_value={
                "choices": [{"message": {"content": "在册账号正常返回"}}]})
            return resp

    monkeypatch.setattr(llm_router, "get_llm_http_client", lambda: _Client())
    payload = {"messages": [{"role": "user", "content": "hi"}]}
    with pytest.raises(llm_router.LLMChainExhausted) as ei:
        asyncio.run(llm_router.call_chain(llm_router.SLOT.CHAT, payload, chain=[account]))
    assert "no_candidates" in str(ei.value), str(ei.value)
    assert calls == [], f"已删通道居然发出了请求: {calls}"

    # 必然读数: 在册账号走同一条路必须真的发请求并拿到答案。
    monkeypatch.setenv("LLM_ALIYUN_B_API_KEY", "key_b_fake")
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
    got = asyncio.run(llm_router.call_chain(llm_router.SLOT.CHAT, payload, chain=["aliyun_b_vl"]))
    assert calls and calls[0][1] == "qwen4-max", f"阳性对照没发出请求: {calls}"
    assert got["choices"][0]["message"]["content"] == "在册账号正常返回"


def test_liveness_probe_positive_control_is_still_on_a_chain():
    """`smartbi/scripts/minimal_safe_set_liveness.py` 的阳性对照必须**在链上**。

    那个脚本只量链上的条目; 对照不在链上 ⇒ 永远「没量到」⇒ 每轮 rc=2 作废。
    2026-10-07 之前它是 aistore/DeepSeek-V4-Flash-A —— aistore 一出局, 这台仪器就停了。
    """
    import ast
    from pathlib import Path

    src = (Path(__file__).resolve().parents[1] / "smartbi" / "scripts"
           / "minimal_safe_set_liveness.py").read_text(encoding="utf-8")
    consts = [n for n in ast.walk(ast.parse(src))
              if isinstance(n, ast.Assign)
              and any(getattr(t, "id", None) == "POSITIVE_CONTROL" for t in n.targets)]
    assert len(consts) == 1, "找不到唯一的 POSITIVE_CONTROL 赋值 —— 先查闸本身"
    pc = tuple(ast.literal_eval(consts[0].value))
    on_chain = {p for chain in llm_router.SLOT_MODELS.values() for p in chain}
    assert pc in on_chain, f"阳性对照 {pc} 不在任何链上 —— 存活探针会每轮 rc=2"
    assert pc in llm_router._MINIMAL_SAFE_SET, f"阳性对照 {pc} 不在默认 scope(最小集)里"


def test_registry_audit_has_a_probe_reading_for_every_entry():
    """复审 = 逐条探针读数, ⛔ 不是推日期。

    ① 审计日期与读数表的日期必须一致 —— **只推 `_REGISTRY_AUDIT_DATE`** ⇒ 红;
    ② 读数表的键 == 注册表的键 —— 新增 / 保留一条却没有当天读数 ⇒ 红;
    ③ 每条读数非空 —— 登记表要的是读数, 不是打钩。
    """
    assert llm_router._REGISTRY_AUDIT_PROBE_DATE == llm_router._REGISTRY_AUDIT_DATE, (
        "审计日期推了, 逐条探针读数没换 —— 这正是「只推日期过闸」")
    probe = llm_router._REGISTRY_AUDIT_PROBE
    registered = set(llm_router._SAFE_MODELS) | set(llm_router._QWEN4_35B_PAIRS)
    missing = sorted(registered - set(probe))
    stale = sorted(set(probe) - registered)
    assert not missing, f"注册表里这些条目没有本轮探针读数: {missing}"
    assert not stale, f"读数表里有已不在注册表的条目(删了没同步): {stale}"
    assert all(v.strip() for v in probe.values()), "有空读数"


def test_registry_audit_date_is_not_stale():
    """审计日期过期(>21d) → router 收缩到 _MINIMAL_SAFE_SET。

    ⏰ 这是一道**故意的定时闸, 不是缺陷**。它会在 _REGISTRY_AUDIT_DATE + 21 天
    那一刻变红, 与任何人改了什么代码无关 —— 这正是它存在的意义。

    红了怎么办: 去三个控制台核对余量 + 跑 scripts/probe_llm_registry, 按判据
    (控制台有余量 ∩ 探针非空内容)更新 _SAFE_MODELS 与本文件的冻结表, 然后把
    _REGISTRY_AUDIT_DATE 推到复审当天。⛔ 不许只推日期不复审 —— 那等于把这道
    闸拆了。

    为什么必须是红灯而不是告警: 2026-08-09 之所以出事, 恰恰是因为没人盯这个
    日期(现值 07-26, 距 staleness 只剩 7 天), 而 prod 里同时有 23 个模型在
    额度退避、约 1800 万 token 可用额度 router 够不着 —— 告警在那 6 天里
    每天都发, 没人处理。红灯拦得住, 告警拦不住。
    """
    assert not llm_router._registry_stale(llm_router._today())


def test_aliyun_b_is_restored_with_the_shared_allowlist(monkeypatch):
    """B 恢复，账号映射和链均受白名单约束。点名 C 时检查到期与缺 key 跳过。

    2026-12-17: 聊天槽从 B 白名单开始，识图槽仅使用独立授权的 35B。
    阴性: 有人把 B 的 qwen3.8-flash / qwen-max 塞进聊天链, 计费闸在发请求前拒, 一次都不发。
    """
    def _b(pairs):
        return [p for p in pairs if str(p[0]).startswith("aliyun_b")]

    assert _b(llm_router._SAFE_MODELS) and all(llm_router._in_decision_allowlist(p) for p in _b(llm_router._SAFE_MODELS))
    assert set(_b(llm_router._MINIMAL_SAFE_SET)) == set(_b(llm_router._SAFE_MODELS))
    assert {"aliyun_a_vl", "aliyun_c_vl"} <= set(llm_router.DEFAULT_CHAIN)
    for slot, chain in llm_router.SLOT_MODELS.items():
        assert all(
            p in llm_router._ALIYUN_FREE_QUOTA
            or (slot in (llm_router.SLOT.CHAT, llm_router.SLOT.EXTRACTION, llm_router.SLOT.INSIGHTS, llm_router.SLOT.REVIEW,
                         llm_router.SLOT.VL, llm_router.SLOT.CHART, llm_router.SLOT.MAPPER,
                         llm_router.SLOT.DECISION)
                and p == ("aliyun_b_vl", "qwen4-35b-a3b"))
            for p in _b(chain)
        ), slot
        # 12-11 (CHART-SLOT-FREE-1211): chart / mapper 在 8B 之后接 C、B 35B ⇒ 也有 C
        expects_c = slot.value in {"chat", "extraction", "decision", "insights", "vl", "review",
                                   "chart", "mapper"}
        assert any(a == "aliyun_c_vl" for a, _m in chain) is expects_c, slot
        if slot is llm_router.SLOT.VL:
            # 12-11 (VL-FREE-1211): A、C kimi 额度用完后识图只剩带图实测过的 35B; B 只有这一个型号
            assert _b(chain) == [("aliyun_b_vl", "qwen4-35b-a3b")], slot
        if slot is llm_router.SLOT.WAREHOUSE_VL:
            assert _b(chain) == [], slot
    assert _b(llm_router.SLOT_MODELS[llm_router.SLOT.CHAT]), "聊天槽没有 B —— A/C 额度用完时报告会整链 403"
    for name in ("LLM_ALIYUN_B_API_KEY", "LLM_ALIYUN_A_API_KEY", "LLM_ALIYUN_C_API_KEY"):
        monkeypatch.setenv(name, "key_fake_" + name)
    assert llm_router._provider_config("aliyun_b_vl")[1] == "key_fake_LLM_ALIYUN_B_API_KEY"
    sent = []

    class _Client:
        async def post(self, url, headers=None, json=None, timeout=None):
            sent.append(((headers or {}).get("Authorization"), json["model"]))
            resp = mock.MagicMock(status_code=200, text="{}")
            resp.json = mock.MagicMock(return_value={"choices": [{"message": {"content": "好"}}]})
            return resp

    monkeypatch.setattr(llm_router, "get_llm_http_client", lambda: _Client())
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 11, 25))
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()
    payload = {"messages": [{"role": "user", "content": "hi"}]}
    asyncio.run(llm_router.call_chain(llm_router.SLOT.DECISION, payload, chain=["aliyun_b_vl"]))
    assert sent == [("Bearer key_fake_LLM_ALIYUN_B_API_KEY", "qwen4-max")]
    sent.clear()
    # 阴性: B 的停用 / 付费型号塞进聊天链, 发请求前就拒
    with monkeypatch.context() as m:
        m.setitem(llm_router.SLOT_MODELS, llm_router.SLOT.CHAT,
                  [("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_b_vl", "qwen-max")])
        with pytest.raises(llm_router.LLMChainExhausted):
            asyncio.run(llm_router.call_chain(llm_router.SLOT.CHAT, payload, chain=["aliyun_b_vl"]))
    assert sent == [], sent
    assert llm_router._refuse_reason("aliyun_b_vl", "qwen3.8-flash") is not None
    assert llm_router._refuse_reason("aliyun_b_vl", "qwen-max") is not None
    # 阳性: 聊天槽点名 B, 发白名单里的第一个 B 型号
    asyncio.run(llm_router.call_chain(llm_router.SLOT.CHAT, payload, chain=["aliyun_b_vl"]))
    assert sent == [("Bearer key_fake_LLM_ALIYUN_B_API_KEY", llm_router._Q1_B_FALLBACK_ORDER[0][1])]
    sent.clear()
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 1))
    asyncio.run(llm_router.call_chain(llm_router.SLOT.CHAT, payload, chain=["aliyun_c_vl"]))
    assert sent == [("Bearer key_fake_LLM_ALIYUN_C_API_KEY", "qwen4-35b-a3b")]
    # 点名 C 而未配 key 时，明确报错。
    monkeypatch.delenv("LLM_ALIYUN_C_API_KEY")
    with pytest.raises(llm_router.LLMChainExhausted) as ei:
        asyncio.run(llm_router.call_chain(llm_router.SLOT.CHAT, payload, chain=["aliyun_c_vl"]))
    assert "empty_api_key" in str(ei.value) and len(sent) == 1


def test_free_quota_models_are_hard_refused_from_their_expiry_day():
    """到期那天就拒, 前一天放行 —— 「用完即停」之外的第二道计费护栏。"""
    pairs = {p: d for p, d in llm_router._SAFE_MODELS.items() if p[0] in llm_router._FREE_QUOTA_ACCOUNTS}
    assert pairs and pairs == llm_router._ALIYUN_FREE_QUOTA and all(pairs.values())
    with mock.patch.object(llm_router, "_registry_stale", lambda *a, **k: False):
        for pair, day in pairs.items():
            if pair[1] == "glm-5.4":
                assert day == datetime.date(2027, 1, 13)
                assert llm_router._refuse_reason(*pair, day) == "choice_only"
                with mock.patch.object(llm_router, "glm_choice_enabled", return_value=True):
                    token = llm_router._CHOICE_PAIR.set(pair)
                    try:
                        assert llm_router._slot_refuse_reason(llm_router.SLOT.CHAT, *pair, day) == "choice_only"
                        assert llm_router._slot_refuse_reason(llm_router.SLOT.DECISION, *pair, day - datetime.timedelta(days=1)) is None
                        assert llm_router._slot_refuse_reason(llm_router.SLOT.DECISION, *pair, day) == "expired"
                    finally:
                        llm_router._CHOICE_PAIR.reset(token)
                continue
            assert llm_router._refuse_reason(*pair, day - datetime.timedelta(days=1)) is None, pair
            assert llm_router._refuse_reason(*pair, day) == "expired", pair


# ── 2026-11-12 (LLM-PROVIDER-SWITCH, Steve 同日定稿) ───────────────────────────────────────────
#: 人写的「本地优先」槽 —— 与 llm_router 的 `_LOCAL_FIRST_SLOT_NAMES` 来源不同(这里抄的是当天实测表的结论)。
_MEASURED_LOCAL_COMPETENT = {"simple_text", "chart", "mapper"}


def test_aliyun_and_local_only_by_default_and_local_first_where_measured_competent(monkeypatch):
    """长期格局 = 阿里云 + 本地; 本地够用的槽本地第一、阿里云第二; 付费两家默认不进任何链。

    阴性对照 ①: 只配出口 + key、不开 LLM_PAID_GENERATIVE, 生成链仍然没有付费两家(只有 Luna 细选可用)。
    阴性对照 ②: 再开 LLM_PAID_GENERATIVE=1, 付费两家**会**出现且排在阿里云与本地之后 ——
    证明「默认没有」来自启用条件, 而不是池里本来就没有它们。
    """
    for name in ("LLM_EGRESS_PROXY", "LLM_PAID_GENERATIVE"):
        monkeypatch.delenv(name, raising=False)
    local = ("local_canada", "qwen3:8b")
    assert llm_router.decision_choice_enabled() is False
    for slot in llm_router.SLOT:
        chain = llm_router._build_chain(slot)
        if slot is llm_router.SLOT.WAREHOUSE_VL:
            assert chain == []  # 12-17 两个 Kimi 额度耗尽，不允许静默切付费或文本模型
            continue
        assert chain, f"{slot.value} 是空链"
        assert not [p for p in chain if p[0] in llm_router._PAID_ACCOUNTS], f"{slot.value}: {chain}"
        day = llm_router._REGISTRY_AUDIT_DATE
        for pair in chain:
            expected = "expired" if pair == ("aliyun_b_vl", "deepseek-v4.1-flash") else None
            assert llm_router._slot_refuse_reason(slot, *pair, day) == expected, (slot, pair)
        if slot.value in _MEASURED_LOCAL_COMPETENT:
            # 2026-12-01 Steve 定: 三槽保持本地优先; 8B 打头, B 白名单按配置顺序在其后降级; 14B 因 Aurora 隔离不在链上
            # 字面期望(不引用实现常量, 否则打乱顺序自己跟自己比也不红); 14B 因 Aurora 隔离不进链
            literal_b = [("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
                         ("aliyun_b_vl", "kimi-k3.1-pro"), ("aliyun_b_vl", "deepseek-v4.1-flash")]
            # 12-11 (CHART-SLOT-FREE-1211): 严格 JSON 两槽在 B 白名单之后再接实测过的 C、B 35B; simple_text 不接
            literal_35b = ([("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")]
                           if slot.value in ("chart", "mapper") else [])
            assert chain == [local] + literal_b + literal_35b, f"{slot.value}: {chain}"
        elif slot is llm_router.SLOT.EXTRACTION:
            assert chain[-1] == local and chain[0] == ("aliyun_b_vl", "qwen4-max")
        elif slot is llm_router.SLOT.REASONING:
            assert chain == [local]
        elif slot is llm_router.SLOT.DECISION:
            assert chain[-1] == local and local not in chain[:-1]  # short JSON only
        elif slot not in llm_router._NO_TEXT_TAIL_SLOTS:
            assert chain[0][0].startswith("aliyun") and chain[-1] == local, f"{slot.value}: {chain}"
        else:
            assert local not in chain, f"{slot.value}: 本地不该进识图槽: {chain}"
    # 2026-12-01 Steve 定: 这几个槽保持本地优先, 本地优先集合必须恰好是它们
    assert {s.value for s in llm_router._LOCAL_FIRST_SLOTS} == _MEASURED_LOCAL_COMPETENT

    monkeypatch.setenv("LLM_EGRESS_PROXY", "socks5h://127.0.0.1:11438")
    monkeypatch.setenv("LLM_OPENAI_API_KEY", "k")
    monkeypatch.setenv("LLM_ANTHROPIC_API_KEY", "k")
    assert llm_router.decision_choice_enabled() is True
    assert not [p for s in llm_router.SLOT for p in llm_router._build_chain(s)
                if p[0] in llm_router._PAID_ACCOUNTS], "没开 LLM_PAID_GENERATIVE 就进了生成链"
    monkeypatch.setenv("LLM_PAID_GENERATIVE", "1")
    chat = llm_router._build_chain(llm_router.SLOT.CHAT)
    paid_idx = [i for i, p in enumerate(chat) if p[0] in llm_router._PAID_ACCOUNTS]
    ours_idx = [i for i, p in enumerate(chat) if p[0] not in llm_router._PAID_ACCOUNTS]
    assert paid_idx and min(paid_idx) > max(ours_idx), f"付费两家必须排在阿里云与本地之后: {chat}"


def test_disabled_account_mechanism_still_works(monkeypatch):
    account = "aliyun_fake_disabled"
    pair = (account, "fake-model")
    slot = llm_router.SLOT.CHAT
    monkeypatch.setitem(llm_router._ALIYUN_FREE_QUOTA, pair, None)
    monkeypatch.setitem(llm_router.DECISION_ALIYUN_ALLOWLIST, account, {pair[1]: ("compatible", None)})
    monkeypatch.setitem(llm_router._SAFE_MODELS, pair, None)
    monkeypatch.setitem(llm_router._SLOT_POOLS, slot, [pair])
    day = llm_router._REGISTRY_AUDIT_DATE
    assert pair in llm_router._build_chain(slot)
    assert llm_router._refuse_reason(*pair, day) is None
    monkeypatch.setattr(llm_router, "_DISABLED_ACCOUNTS", frozenset({account}))
    assert pair not in llm_router._build_chain(slot)
    assert llm_router._refuse_reason(*pair, day) == "provider_disabled"


def test_retired_free_pairs_are_refused_even_when_injected():
    for pair in (("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro"),
                 ("aliyun_c_vl", "qwen3.8-max-0902")):
        assert pair not in llm_router._SAFE_MODELS
        assert pair not in llm_router._REGISTRY_AUDIT_PROBE
        assert all(pair not in chain for chain in llm_router.SLOT_MODELS.values())
        assert llm_router._refuse_reason(*pair) == "not_allowlisted"
