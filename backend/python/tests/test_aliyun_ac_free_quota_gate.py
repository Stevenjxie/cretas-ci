"""阿里云只发送到免费额度白名单内的账号和型号。

两层都要查:
  1. 源码 (AST): 禁用型号与 B 账号只出现于对应的登记或守卫。
  2. 运行期: 每个槽真正展开的链、VL 缺省链、环境变量覆盖、直接点名均受同一份名单约束。

  3. 写死的型号名(不止停用的那几个)必须在允许清单; 直连 /chat/completions 的地方必须登记并先过判定。

每一层都有阳性对照: 故意造一个会红的输入, 证明仪器照得出。
"""
import ast
import functools
import importlib
import re
from pathlib import Path

import pytest

from common import llm_router

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline", "egress_as_factory_request")

PY_ROOT = Path(__file__).resolve().parents[1]
REPO_SCRIPTS = PY_ROOT.parents[1] / "scripts"
BANNED_MODELS = ("qwen3.8-flash", "qwen3.7-flash")
B_NAMES = {"aliyun_b", "aliyun_b_vl", "LLM_ALIYUN_B_API_KEY", "LLM_ALIYUN_B_BASE_URL"}

#: 允许出现的地方, 逐条写明赋值的名字 —— 只放「禁用名单」「停用说明」「认账」, 不放整个文件。
ALLOWED = {
    ("smartbi/scripts/minimal_safe_set_liveness.py", "POSITIVE_CONTROL"),  # pinned below; no extra requests
    ("common/llm_router.py", "_PAID_MODEL_DENYLIST"),
    ("common/llm_router.py", "_PAID_MODEL_PREFIX_DENYLIST"),
    ("common/llm_metrics.py", "_guess_provider"),
    # 2026-11-30 (AI-DECISION-HOTFIX-1130) Steve: B 恢复, 但只许出现在决策槽白名单及其登记处(计费表 / 最小集 / 能力登记 /
    # 决策顺序 / 工作空间决策对 / 账号映射)。别处再写 B 仍然红。
    ("common/llm_router.py", "_LOGPROB_VERIFIED"),
    ("common/llm_router.py", "DECISION_ALIYUN_ALLOWLIST"),
    ("common/llm_router.py", "_DECISION_ALIYUN_ORDER"),
    ("common/llm_router.py", "_provider_config"),
    ("common/llm_router.py", "ALIYUN_B_DECISION_PAIR"),
    ("common/llm_router.py", "_REGISTRY_AUDIT_PROBE"),
    ("common/llm_router.py", "_B_ACCOUNT_NAMES"),  # 计费闸据此把 B 限在白名单
    ("common/llm_router.py", "_Q1_B_FALLBACK_ORDER"),  # 12-01 Q1: 4 槽备用, 放不放行仍只看白名单
    # 2026-12-02 (AI-REPORT-MODEL-UNAVAIL-1202): 阿里云参数表(关思考、去 json_object、kimi 温度)要登记 B,
    # 否则 B 的请求从不下发 enable_thinking=false。型号仍只能来自 DECISION_ALIYUN_ALLOWLIST。
    ("common/llm_router.py", "_ALIYUN_ACCOUNTS"),
    # 2026-12-11 (VL-FREE-1211): 识图能力登记表要写下 B qwen4-35b-a3b 的带图探针证据(与 _LOGPROB_VERIFIED 同类: 只是
    # 能力登记)。登记不等于放行: 能不能发仍只看 `_refuse_reason`, 且 LLM_VL_CHAIN 点不进它(见 test_q1_b_fallback_slots)。
    ("common/llm_router.py", "_VISION_VERIFIED"),
    ("llm/kb_answer/service.py", "cloud_chat"),  # KB uses the existing CHAT free-quota pool
}


def _is_banned(value: str) -> bool:
    for part in value.split(","):
        part = part.strip()
        if part in B_NAMES or part.split("/", 1)[0] in {"aliyun_b", "aliyun_b_vl"}:
            return True
        if part.rsplit("/", 1)[-1].lower().startswith(BANNED_MODELS):
            return True
    return False


def _literal_string(node):
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
        left, right = _literal_string(node.left), _literal_string(node.right)
        if left is not None and right is not None:
            return left + right
    return None


def _strings(source, matches):
    """[(行号, 字符串, 所在赋值或函数)]，跳过单独成句的说明。"""
    tree = ast.parse(source)
    found = []

    def walk(node, owners):
        if isinstance(node, ast.Expr) and _literal_string(node.value) is not None:
            return
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef, ast.ClassDef)):
            owners = owners + [node.name]
        elif isinstance(node, ast.Assign):
            owners = owners + [t.id for t in node.targets if isinstance(t, ast.Name)]
        elif isinstance(node, ast.AnnAssign) and isinstance(node.target, ast.Name):
            owners = owners + [node.target.id]
        value = _literal_string(node)
        if value is not None and matches(value):
            found.append((node.lineno, value, owners))
            return
        for child in ast.iter_child_nodes(node):
            walk(child, owners)

    walk(tree, [])
    return found


def _hits(source: str):
    return _strings(source, _is_banned)


def _action_pair_exemptions(source):
    """Only the exact B qwen4 tuple in the scoped grant registration or action order is exempt."""
    tree = ast.parse(source)
    allowed = set()
    for node in ast.walk(tree):
        if not isinstance(node, (ast.Assign, ast.AnnAssign)):
            continue
        targets = node.targets if isinstance(node, ast.Assign) else [node.target]
        names = {t.id for t in targets if isinstance(t, ast.Name)}
        if not names & {"_LOGPROB_ORDER", "_QWEN4_35B_PAIRS"}:
            continue
        for pair in ast.walk(node.value):
            if isinstance(pair, ast.Tuple) and len(pair.elts) == 2:
                if tuple(_literal_string(x) for x in pair.elts) == ("aliyun_b_vl", "qwen4-35b-a3b"):
                    allowed.add(pair.elts[0].lineno)
    return allowed


def _action_b_violations(source):
    tree = ast.parse(source)
    bad = []
    for node in ast.walk(tree):
        if not isinstance(node, (ast.Assign, ast.AnnAssign)):
            continue
        targets = node.targets if isinstance(node, ast.Assign) else [node.target]
        names = {t.id for t in targets if isinstance(t, ast.Name)}
        if names & {"_LOGPROB_ORDER", "_QWEN4_35B_PAIRS"}:
            valid_nodes = {id(pair.elts[0]) for pair in ast.walk(node.value)
                           if isinstance(pair, ast.Tuple) and len(pair.elts) == 2
                           and tuple(_literal_string(x) for x in pair.elts)
                           == ("aliyun_b_vl", "qwen4-35b-a3b")}
            bad.extend(n.lineno for n in ast.walk(node.value)
                       if _literal_string(n) in {"aliyun_b_vl", "aliyun_b"} and id(n) not in valid_nodes)
        if "DECISION_ALIYUN_ALLOWLIST" in names and isinstance(node.value, ast.Dict):
            for key, value in zip(node.value.keys, node.value.values):
                if _literal_string(key) in {"aliyun_b_vl", "aliyun_b"} and isinstance(value, ast.Dict):
                    bad.extend(k.lineno for k in value.keys if _literal_string(k) == "qwen4-35b-a3b")
    return bad


def test_scanner_rejects_exact_action_pair_under_another_name():
    source = '_SLOT_POOLS = [("aliyun_b_vl", "qwen4-35b-a3b")]'
    bad, _ = _scan_banned_source(PY_ROOT, 'common/llm_router.py', source)
    assert len(bad) == 1 and 'aliyun_b_vl' in bad[0]


def test_action_b_pair_scanner_negative_controls():
    for src in [
        '_LOGPROB_ORDER = [("aliyun_b_vl", "deepseek-v4.1-flash")]',
        'DECISION_ALIYUN_ALLOWLIST = {"aliyun_b_vl": {"qwen4-35b-a3b": 1}}',
        '_LOGPROB_ORDER = [("aliyun_b_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "bad")]',
    ]:
        assert _action_b_violations(src)
    assert not _action_b_violations('_LOGPROB_ORDER = [("aliyun_b_vl", "qwen4-35b-a3b")]')


def _production_files():
    for root in (PY_ROOT, REPO_SCRIPTS):
        for path in sorted(root.rglob("*.py")):
            rel = path.relative_to(root)
            if any(part in {"tests", "venv", ".venv", "venv-current", "node_modules"} for part in rel.parts):
                continue
            if path.name.startswith("test_"):
                continue
            yield root, path, rel.as_posix()


def _scan_banned_source(root, rel, source):
    bad, allowed_seen = [], set()
    exemptions = _action_pair_exemptions(source) if rel == 'common/llm_router.py' else set()
    if rel == 'common/llm_router.py':
        bad.extend(f'{rel}:{line} forbidden B action pair' for line in _action_b_violations(source))
    for line, value, owners in _hits(source):
        if line in exemptions and value == 'aliyun_b_vl':
            continue
        key = next(((rel, o) for o in owners if root == PY_ROOT and (rel, o) in ALLOWED), None)
        if key:
            allowed_seen.add(key)
        else:
            bad.append(f'{rel}:{line} {value!r} (在 {owners})')
    return bad, allowed_seen


def test_no_production_constant_names_a_banned_model_or_the_b_account():
    scanned, allowed_seen, bad = 0, set(), []
    for root, path, rel in _production_files():
        try:
            source = path.read_text(encoding="utf-8-sig")
            source_bad, source_allowed = _scan_banned_source(root, rel, source)
        except SyntaxError as e:  # 读不懂就算没量到, 不能当没有
            bad.append(f"{rel}: 解析失败 {e}")
            continue
        scanned += 1
        bad.extend(source_bad)
        allowed_seen.update(source_allowed)
    assert scanned > 300, f"只扫到 {scanned} 个文件 —— 闸空转"
    assert not bad, "还有地方会用到停用型号或 B 账号:\n" + "\n".join(bad)
    # 阳性对照: 禁用名单本身就含这些字, 扫不到说明扫描器瞎了; 白名单里没人用的也要删。
    assert allowed_seen == ALLOWED, f"白名单与实际不一致: {sorted(ALLOWED ^ allowed_seen)}"


@pytest.mark.parametrize("src", [
    'MODEL = "qwen3.8-flash"',
    'call(model="qwen3.8-flash-2026-10-01")',
    'x = os.getenv("M", "qwen3.7-flash")',
    'CHAIN = "aliyun_a_vl/qwen4-max,aliyun_c_vl/qwen3.8-flash"',
    'PAIR = ("aliyun_b_vl", "decision-model")',
    'key = os.environ["LLM_ALIYUN_B_API_KEY"]',
    'def f():\n    chain: list = ["aliyun_b"]',
    'MODEL = "qwen" + "3.8" + "-flash"',
])
def test_scanner_sees_the_shapes_it_must_see(src):
    assert _hits(src), src


@pytest.mark.parametrize("src", [
    '"""以前用 qwen3.8-flash"""\nx = 1',
    '# qwen3.8-flash\nx = 1',
    'MODEL = "qwen3.8:27b"',
    'MODEL = "deepseek-v4.1-flash-1017"',
    'account = "aliyun_c_vl"',
])
def test_scanner_leaves_prose_and_other_models_alone(src):
    assert not _hits(src), src


def _all_runtime_pairs(module):
    pairs = {p for s in module.SLOT for p in module._build_chain(s)}
    pairs |= {p for chain in module.SLOT_MODELS.values() for p in chain}
    pairs |= set(module._VL_CHAIN) | set(module._parse_pairs(module._VL_DEFAULT_CHAIN))
    pairs |= set(module._SAFE_MODELS) | set(module._MINIMAL_SAFE_SET)
    return pairs


def _offenders(pairs):
    return sorted(p for p in pairs if (p[0].startswith("aliyun") and p not in llm_router._ALIYUN_FREE_QUOTA
                          and p not in llm_router._QWEN4_35B_PAIRS)
                  or p[1].lower().startswith(BANNED_MODELS))


def test_runtime_chains_only_use_compatible_free_quota_models():
    pairs = _all_runtime_pairs(llm_router)
    assert _offenders(pairs) == []
    aliyun = {p for p in pairs if p[0].startswith("aliyun")}
    assert {a for a, _m in aliyun} == {"aliyun_b_vl", "aliyun_c_vl"}
    assert llm_router._FREE_QUOTA_ACCOUNTS == set(llm_router.DECISION_ALIYUN_ALLOWLIST) == {
        "aliyun_a_vl", "aliyun_b_vl", "aliyun_c_vl",
    }
    assert aliyun == set(llm_router._ALIYUN_FREE_QUOTA) | {
        ("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b"),
    }
    # 2026-12-02 (AI-REPORT-MODEL-UNAVAIL-1202): 识图槽不用 B; 聊天槽(经营报告)有 B 白名单兜底 ——
    # A/C 其余型号 403 时不再整链用光。(到期型号由到期闸建链时剔掉, 见 test_ai_report_model_unavail_1202)
    for slot, chain in llm_router.SLOT_MODELS.items():
        b_pairs = [p for p in chain if p[0] == "aliyun_b_vl"]
        assert all(llm_router._in_decision_allowlist(p)
                   or (slot in (llm_router.SLOT.CHAT, llm_router.SLOT.EXTRACTION, llm_router.SLOT.INSIGHTS, llm_router.SLOT.REVIEW,
                         llm_router.SLOT.VL, llm_router.SLOT.CHART, llm_router.SLOT.MAPPER,
                         llm_router.SLOT.DECISION)
                       and p == ("aliyun_b_vl", "qwen4-35b-a3b"))
                   for p in b_pairs), (slot, b_pairs)
        if slot is llm_router.SLOT.VL:
            assert b_pairs == [("aliyun_b_vl", "qwen4-35b-a3b")], slot
        if slot is llm_router.SLOT.WAREHOUSE_VL:
            assert b_pairs == [], slot
        if slot in (llm_router.SLOT.CHART, llm_router.SLOT.MAPPER):
            # 12-11 (CHART-SLOT-FREE-1211): 严格 JSON 两槽 = 8B → B 白名单 → C 35B → B 35B; A 的 35B 不进
            assert chain[0] == ("local_canada", "qwen3:8b"), (slot, chain)
            assert chain[-2:] == [("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b")], (slot, chain)
            assert ("aliyun_a_vl", "qwen4-35b-a3b") not in chain, (slot, chain)
        if slot is llm_router.SLOT.SIMPLE_TEXT:
            assert not [p for p in chain if p[1] == "qwen4-35b-a3b"], (slot, chain)
    assert [p for p in llm_router.SLOT_MODELS[llm_router.SLOT.CHAT] if p[0] == "aliyun_b_vl"]
    assert not [a for a in llm_router.DEFAULT_CHAIN if a.startswith("aliyun_b")]
    # 阳性对照
    assert _offenders([("aliyun_a_vl", "qwen3.8-flash"), ("aliyun_b_vl", "x"), ("aliyun_a_vl", "qwen4-max")]) == [
        ("aliyun_a_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen4-max"), ("aliyun_b_vl", "x")]


@pytest.mark.parametrize("pair", [
    ("aliyun_a_vl", "qwen3.8-flash"),
    ("aliyun_c_vl", "qwen3.8-flash-2026-10-01"),
    ("aliyun_a_vl", "qwen3.7-flash"),
    ("aliyun_b_vl", "qwen-plus"),
    ("aliyun_b_vl", "decision-model"),
    ("aliyun_b_vl", "qwen4-35b-a3b"),
    ("aliyun_c_vl", "qwen4-max"),
    ("aliyun_a_vl", "qwen3.8-max-0902"),
])
def test_vl_env_override_cannot_bring_them_back(monkeypatch, pair):
    """An off-list startup candidate is rejected even if its vision capability is registered."""
    good = ("aliyun_c_vl", "kimi-k3.1-pro")
    assert good not in llm_router._ALIYUN_FREE_QUOTA
    monkeypatch.setitem(llm_router._ALIYUN_FREE_QUOTA, good, llm_router._FAR_FUTURE)
    monkeypatch.setitem(llm_router._VISION_VERIFIED, pair, "假装登记过")
    monkeypatch.setattr(llm_router, "_VL_CHAIN", llm_router._parse_pairs("%s/%s,%s/%s" % (pair + good)))
    with pytest.raises(ValueError, match="LLM_VL_CHAIN.*outside the free-quota allowlist"):
        llm_router._vl_pool()
    monkeypatch.setattr(llm_router, "_VL_CHAIN", [good])
    assert llm_router._vl_pool() == [good]


@pytest.mark.parametrize("pair,reason", [
    (("aliyun_a_vl", "qwen3.8-flash"), "paid_denylist"),
    (("aliyun_c_vl", "qwen3.8-flash-latest"), "paid_denylist"),
    (("aliyun_a_vl", "qwen3.7-flash"), "paid_denylist"),
    (("aliyun_fake_disabled", "qwen4-max"), "provider_disabled"),
    (("aliyun_b", "qwen4-max"), "not_allowlisted"),
    (("aliyun_b_vl", "qwen-plus"), "paid_denylist"),
    (("aliyun_b_vl", "qwen3.8-max-0902"), "not_allowlisted"),
    (("aliyun_c_vl", "qwen4-max"), "not_allowlisted"),
    (("aliyun_a_vl", "qwen3.8-max-0902"), "not_allowlisted"),
])
def test_the_gate_refuses_them_even_if_someone_registers_them(monkeypatch, pair, reason):
    monkeypatch.setattr(llm_router, "_DISABLED_ACCOUNTS", frozenset({"aliyun_fake_disabled"}))
    monkeypatch.setitem(llm_router._SAFE_MODELS, pair, None)
    monkeypatch.setattr(llm_router, "_registry_stale", lambda *a, **k: False)
    assert llm_router._refuse_reason(*pair) == reason
    good = ("aliyun_b_vl", "kimi-k3.1-pro")
    assert llm_router._refuse_reason(*good, today=llm_router._REGISTRY_AUDIT_DATE) is None


def test_steve_1130_ruling_b_allowed_only_on_allowlist_and_qwen38_flash_banned_everywhere():
    """Steve 2026-11-30 14:0x: 阿里云 B 可用, 但只许免费额度白名单型号; qwen3.8-flash 任何账号都禁。
    不打桩 `_DISABLED_ACCOUNTS` / `_PAID_MODEL_DENYLIST`: 用真实配置判, 「B 一律停用」或「放行 qwen3.8-flash」都会红。"""
    audit = llm_router._REGISTRY_AUDIT_DATE
    b_allowed = sorted(p for p in llm_router._ALIYUN_FREE_QUOTA if p[0] == "aliyun_b_vl")
    assert b_allowed, "白名单里没有 B 的型号 —— 与 11-30 裁定不符"
    for pair in b_allowed:
        expected = {"glm-5.4": "choice_only", "deepseek-v4.1-flash": "expired"}.get(pair[1])
        assert llm_router._refuse_reason(*pair, today=audit) == expected, pair
    # 阴性对照: B + 白名单外型号
    for model in ("qwen3.8-max-0902", "qwen-plus", "qwen3.5-flash", "some-unlisted-model"):
        assert llm_router._refuse_reason("aliyun_b_vl", model, today=audit) is not None, model
    # 阴性对照: 任意阿里云账号 + qwen3.8-flash(含带日期后缀)
    for account in ("aliyun_a_vl", "aliyun_b_vl", "aliyun_c_vl", "aliyun_b"):
        for model in ("qwen3.8-flash", "qwen3.8-flash-2026-10-01"):
            assert llm_router._refuse_reason(account, model, today=audit) == "paid_denylist", (account, model)
    assert llm_router.is_paid_denied("qwen3.8-flash")
    assert _offenders([("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_b_vl", "some-unlisted-model")] + b_allowed) == [
        ("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_b_vl", "some-unlisted-model")]


def test_startup_builder_rejects_a_retired_cloud_model(monkeypatch):
    monkeypatch.setitem(llm_router._SLOT_POOLS, llm_router.SLOT.CHAT, [("aliyun_a_vl", "qwen4-max")])
    with pytest.raises(ValueError, match="chat.*outside the free-quota allowlist"):
        llm_router._build_chain(llm_router.SLOT.CHAT)


def test_liveness_positive_control_is_not_a_banned_model():
    module = importlib.import_module("smartbi.scripts.minimal_safe_set_liveness")
    assert module.POSITIVE_CONTROL == ("aliyun_b_vl", "qwen4-max")
    assert module.POSITIVE_CONTROL in llm_router.SLOT_MODELS[llm_router.SLOT.DECISION]
    assert _offenders([module.POSITIVE_CONTROL]) == []


# ── 3. 写死的型号与直连 ──────────────────────────────────────────────

#: 云端型号名的写法。带冒号的是本地 ollama 标签(qwen3:8b), 不算; qwen_only / deepseek 这类不带版本的不算。
_MODEL_NAME = re.compile(r"^(?:[\w.-]+/)?(?:(?:qwen|qwq|qvq)[\d.]*-|qwen\d|(?:deepseek|kimi|glm|minimax)-)[\w.\-]*$", re.I)

#: 允许写死清单外型号名的地方: 价目 / 历史标签 / 没人拿去发请求的设置项。逐条写明为什么不会发出去。
_NAME_ONLY = {
    ("smartbi/services/teacher_provenance.py", "_DENIED_MODEL_MARKER"): "离线验签拒绝标记，不发请求",
    ("common/llm_budget.py", "DEEPSEEK_PRICING_USD_PER_MILLION"): "价目表",
    ("efficiency_recognition/services/cost_monitor.py", "MODEL_PRICING"): "价目表(历史记录要能算价)",
    ("efficiency_recognition/api/cost_routes.py", "recommendations"): "价目表的中文说明",
    ("scripts/backfill_teacher_model.py", "run_backfill"): "改历史语料的来源标签, 不发请求",
    ("scripts/backfill_teacher_model.py", "main"): "同上",
    # smartbi 设置: 只用于启动日志、缓存键、版本串和信息参数; 发请求一律经 call_chain, 型号由链注入。
    # 不改值: insight / llm_model 进了缓存键, 改了会让全部分析缓存失效。
    ("smartbi/config.py", "llm_model"): "缓存键 / 信息参数",
    ("smartbi/config.py", "llm_vl_model"): "没有读取方",
    ("smartbi/config.py", "llm_fast_model"): "版本串 / ai_proxy 忽略的参数",
    ("smartbi/config.py", "llm_reasoning_model"): "没有读取方",
    ("smartbi/config.py", "llm_insight_model"): "缓存键",
    ("smartbi/config.py", "llm_chart_model"): "没有读取方",
    ("smartbi/config.py", "llm_mapper_model"): "没有读取方",
    ("smartbi/config.py", "kb_chat_model"): "没有读取方",
}
#: 路由器自己: 它的登记表就是清单, 由 _refuse_reason 与上面第 2 层守。
_REGISTRY_FILE = "common/llm_router.py"
_ALLOWED_ALIYUN = {model for _, model in llm_router._ALIYUN_FREE_QUOTA}

#: 会直连 /chat/completions 的函数 → 发送前必须先调的判定。新增直连必须登记在这里。
_DIRECT_SENDERS = {
    ("common/llm_router.py", "_call_chain_attempts"): "_slot_refuse_reason",
    ("common/llm_router.py", "_call_chain_stream_attempts"): "_slot_refuse_reason",
    ("common/vl_client.py", "analyze"): "require_direct_call_allowed",
    ("common/vl_client.py", "analyze_with_context"): "require_direct_call_allowed",
    ("efficiency_recognition/services/video_analyzer.py", "analyze_frame"): "require_direct_call_allowed",
    ("efficiency_recognition/services/video_analyzer.py", "analyze_ocr"): "require_direct_call_allowed",
    ("efficiency_recognition/services/video_analyzer.py", "analyze_counting"): "require_direct_call_allowed",
    ("scripts/probe_llm_registry.py", "_probe"): "skip_reason",
    ("scripts/generate_synonyms.py", "generate_synonyms"): "require_direct_call_allowed",
}
_SEND_ATTRS = {"post", "stream", "send", "request", "build_request", "urlopen"}


def _stray_models(source):
    """[(行号, 型号, 所在名字)]: 写死的、不在允许清单里的云端型号。"""
    return _strings(source, lambda value: _MODEL_NAME.match(value.strip()) and value.strip() not in _ALLOWED_ALIYUN)


def _senders(source):
    """{函数名: (发送行号, {调用过的函数名: 最早行号})}: 函数里既写了 /chat/completions 又有发送调用。"""
    out = {}

    def own_nodes(fn):
        stack = list(ast.iter_child_nodes(fn))
        while stack:
            node = stack.pop()
            if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
                continue
            yield node
            stack.extend(ast.iter_child_nodes(node))

    def called(node, aliases):
        f = node.func
        if isinstance(f, ast.Attribute):
            return f.attr
        name = getattr(f, "id", "")
        return aliases.get(name, name)

    def imports(nodes):
        return {alias.asname: alias.name for n in nodes if isinstance(n, ast.ImportFrom)
                and n.module in {"httpx", "requests", "urllib.request", "common.llm_router"}
                for alias in n.names if alias.asname}

    def chat_url(node, endpoints):
        value = _literal_string(node)
        if value is not None:
            return value.endswith("/chat/completions")
        if isinstance(node, ast.Name):
            return node.id in endpoints
        if isinstance(node, ast.JoinedStr):
            return bool(node.values) and chat_url(node.values[-1], endpoints)
        if isinstance(node, ast.BinOp) and isinstance(node.op, ast.Add):
            return chat_url(node.right, endpoints)
        if isinstance(node, ast.Call):
            return (called(node, {}) in {"getenv", "get"}
                    and any(chat_url(arg, endpoints) for arg in node.args[1:]))
        return False

    def endpoint_names(nodes, inherited):
        endpoints = inherited.copy()
        for n in sorted(nodes, key=lambda node: getattr(node, "lineno", 0)):
            if isinstance(n, (ast.Assign, ast.AnnAssign)):
                targets = n.targets if isinstance(n, ast.Assign) else [n.target]
                is_endpoint = chat_url(n.value, endpoints)
                for target in targets:
                    if isinstance(target, ast.Name):
                        endpoints.discard(target.id)
                        if is_endpoint:
                            endpoints.add(target.id)
        return endpoints

    tree = ast.parse(source)
    module_nodes = list(own_nodes(tree))
    module_aliases = imports(module_nodes)
    module_endpoints = endpoint_names(module_nodes, set())
    for fn in [n for n in ast.walk(tree) if isinstance(n, (ast.FunctionDef, ast.AsyncFunctionDef))] + [tree]:
        nodes = list(own_nodes(fn))
        calls = [n for n in nodes if isinstance(n, ast.Call)]
        aliases = {**module_aliases, **imports(nodes)}
        endpoints = endpoint_names(nodes, module_endpoints if fn is not tree else set())
        url = any(chat_url(n, endpoints) for n in nodes if not isinstance(n, ast.Name))
        sends = [n.lineno for n in calls if (called(n, aliases) in _SEND_ATTRS or "_post" in called(n, aliases))
                 and (url or any(chat_url(arg, endpoints) for arg in n.args)
                      or any(chat_url(kw.value, endpoints) for kw in n.keywords))]
        # OpenAI SDK: client.chat.completions.create(...)
        sends += [n.lineno for n in calls if called(n, aliases) == "create" and isinstance(n.func, ast.Attribute)
                  and isinstance(n.func.value, ast.Attribute) and n.func.value.attr == "completions"]
        if sends:
            first = {}
            for n in calls:
                name = called(n, aliases)
                first[name] = min(n.lineno, first.get(name, n.lineno))
            out[getattr(fn, "name", "<module>")] = (min(sends), first)
    return out


def _unguarded(rel, source):
    bad = []
    for name, (line, calls) in _senders(source).items():
        guard = _DIRECT_SENDERS.get((rel, name))
        if guard is None:
            bad.append(f"{rel}:{line} {name} 直连 /chat/completions, 没有登记")
        elif calls.get(guard, line + 1) >= line:
            bad.append(f"{rel}:{line} {name} 发送前没有调 {guard}")
    return bad


@functools.lru_cache(maxsize=1)
def _python_root_sources():
    return [(rel, path.read_text(encoding="utf-8-sig")) for root, path, rel in _production_files() if root == PY_ROOT]


def test_hardcoded_cloud_models_are_on_the_allowlist():
    seen, bad, scanned = set(), [], 0
    for rel, source in _python_root_sources():
        if rel == _REGISTRY_FILE:
            continue
        scanned += 1
        for line, value, owners in _stray_models(source):
            key = next(((rel, o) for o in owners if (rel, o) in _NAME_ONLY), None)
            if key:
                seen.add(key)
            else:
                bad.append(f"{rel}:{line} {value!r} (在 {owners})")
    assert scanned > 300
    assert not bad, "写死了清单外的型号:\n" + "\n".join(bad)
    assert seen == set(_NAME_ONLY), f"登记与实际不一致: {sorted(set(_NAME_ONLY) - seen)}"


def test_every_direct_chat_call_is_registered_and_guarded():
    seen, bad = set(), []
    for rel, source in _python_root_sources():
        seen |= {(rel, name) for name in _senders(source)}
        bad += _unguarded(rel, source)
        if rel == _REGISTRY_FILE:
            slot_guard = next(n for n in ast.parse(source).body
                              if isinstance(n, ast.FunctionDef) and n.name == "_slot_refuse_reason")
            returns = [n.value for n in ast.walk(slot_guard) if isinstance(n, ast.Return)]
            assert returns and all(
                isinstance(value, ast.Call) and isinstance(value.func, ast.Name)
                and value.func.id == "_refuse_reason" for value in returns
            )
    assert not bad, "\n".join(bad)
    assert seen == set(_DIRECT_SENDERS), f"登记与实际不一致: {sorted(set(_DIRECT_SENDERS) ^ seen)}"


#: 2026-11-25 修之前的真实写法(B1 看图直连、B2 启动预热), 闸必须照得出。
_OLD_VIDEO = '''
VL_MODEL = os.getenv("LLM_VL_MODEL", "qwen3-vl-plus-2025-12-19")
class V:
    def analyze_ocr(self, image):
        try:
            response = self.client.post(f"{self.base_url}/chat/completions", json={"model": self.model})
        except Exception as e:
            return {"error": str(e)}
'''
_OLD_VL = '''
class Q:
    def analyze(self, image, prompt, model=None):
        use_model = model or "qwen3-vl-plus-2025-12-19"
        if is_paid_denied(use_model):
            raise RuntimeError(use_model)
        return self.client.post(f"{self.base_url}/chat/completions", json={"model": use_model})
'''
_OLD_WARMUP = '''
async def init_llm_client(base_url, api_key):
    if api_key:
        await _client.post(f"{base_url}/chat/completions", json={"model": "qwen3.5-flash"})
'''


@pytest.mark.parametrize("rel,src", [
    ("efficiency_recognition/services/video_analyzer.py", _OLD_VIDEO),
    ("common/vl_client.py", _OLD_VL),
    ("common/llm_client.py", _OLD_WARMUP),
])
def test_the_gate_catches_the_old_direct_calls(rel, src):
    assert _unguarded(rel, src), rel
    assert _stray_models(src), rel


@pytest.mark.parametrize("rel,src", [
    # 判定放在发送之后 / 用 SDK 直连 / 新文件直连 / url 先存变量
    ("common/vl_client.py", "def analyze(s):\n    s.client.post(f'{u}/chat/completions')\n    require_direct_call_allowed(k, m)"),
    ("new_module.py", "def f(c):\n    c.chat.completions.create(model=m)"),
    ("new_module.py", "async def f(c, b):\n    url = b + '/chat/completions'\n    await c.post(url, json={})"),
    ("new_module.py", "requests.post('https://x/v1/chat/completions', json={})"),
    ("new_module.py", "from httpx import post as transmit\ntransmit('https://example.invalid/chat/completions')"),
    ("new_module.py", "def f(c):\n    c.post('/chat/' + 'comple' + 'tions')"),
    ("new_module.py", "import os\nURL = os.getenv('MODEL_URL', 'https://example.invalid/chat/completions')\n"
                      "def f(c):\n    c.post(url=URL)"),
])
def test_the_gate_catches_other_direct_shapes(rel, src):
    assert _unguarded(rel, src)


@pytest.mark.parametrize("src", [
    'MODEL = "kimi-k3.1-pro"', 'MODEL = "qwen3:8b"', 'MODEL = "qwen3.8:27b"', 'x = "qwen_only"', 'x = "deepseek"',
    '"""qwen3.5-flash"""', '# qwen3.5-flash\nx = 1', 'x = "QwenVLClient"',
])
def test_the_model_scan_leaves_allowed_and_local_names_alone(src):
    assert not _stray_models(src), src
