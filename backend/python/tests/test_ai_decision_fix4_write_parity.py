"""AI-DECISION-FIX4-1130: 组合退路上「查库存」被当写转按钮、「我要报工」写目标一律转按钮。

A. ``_is_write_row``: required_permission 是「任一即可」的接受列表, 只要有一个读级替代码就不是写。
   Python 与 Java ``WriteGuardService.isWriteIntent`` 口径不同 (Java 看意图码写后缀), 在同一批意图行上逐行比对,
   差异必须正好等于 PARITY_EXCEPTIONS (逐条写理由), 新增 / 消失的差异都红。
B. ``_result_from_fallback``: 退路 EXECUTE 的写目标只交一个选中意图给 Java (Java 执行期先过权限闸, 再出写确认卡),
   不再转三选一按钮; act 判要先问 (clarify_signal) 的写请求仍出按钮, 不因「是写意图」被放行。

走真实 ``ai.api._do_match`` (Java 两个入口 /execute 与 SSE 都调同一个 Python /api/ai/intent/match) +
真实 Orchestrator + 真实 run_fallback / decide_v3; 只替换最外层模型调用 (沿用 test_ai_decision_fallback_combo 的桩)。
"""
import asyncio
import json
import pathlib
import re
from types import SimpleNamespace

import pytest

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")

from ai import api as ai_api
from ai.db import _is_write_row, filter_rows_by_rw_mode
from ai.dto import IntentMatchRequest
from ai.matcher.decision import CLARIFY_KEY, NONE_KEY
from ai.orchestrator import Orchestrator

from tests.test_ai_decision_fallback_combo import (  # noqa: F401  (_isolate 是 autouse 夹具, 导入即生效)
    CFG, FakeSemantic, LegacyMustNotRun, ScriptedMatcher, _aliyun, _boom, _isolate, _luna,
)

ROOT = pathlib.Path(__file__).resolve().parents[3]
WRITE_GUARD_JAVA = ROOT / "backend/java/cretas-api/src/main/java/com/cretas/aims/ai/tool/WriteGuardService.java"
CATALOG = ROOT / "backend/python/ai/data/factory-intent-catalog.json"
FLYWAY = ROOT / "backend/java/cretas-api/src/main/resources/db/flyway"
PERMISSION_MARKER = "-- @write-intent-required-permission"

# 生产 ai_intent_configs 里这两行的实际取值 (任务说明里的只读重放)
REPORT_INVENTORY = {"id": "1", "business_type": "FACTORY", "factory_id": None, "intent_code": "REPORT_INVENTORY", "intent_name": "库存报表", "intent_category": "REPORT",
                    "description": "查看全厂库存汇总", "sensitivity_level": "LOW", "is_active": True,
                    "required_permission": "finance:read,finance:read_write,procurement:price:view"}
WORK_COMPLETE = {"id": "2", "business_type": "FACTORY", "factory_id": None, "intent_code": "WORK_PROCESS_TASK_COMPLETE", "intent_name": "报工", "intent_category": "PRODUCTION",
                 "description": "工序报工", "sensitivity_level": "MEDIUM", "is_active": True,
                 "required_permission": "production:read_write"}
MATERIAL_QUERY = {"id": "3", "business_type": "FACTORY", "factory_id": None, "intent_code": "MATERIAL_BATCH_QUERY", "intent_name": "原料批次", "intent_category": "WAREHOUSE",
                  "description": "查原料批次余量", "sensitivity_level": "LOW", "is_active": True,
                  "required_permission": None}
WORK_DELETE = {"id": "4", "business_type": "FACTORY", "factory_id": None, "intent_code": "PRODUCTION_BATCH_DELETE", "intent_name": "删除生产批次", "intent_category": "PRODUCTION",
               "description": "删除生产批次", "sensitivity_level": "HIGH", "is_active": True,
               "required_permission": "production:read_write"}
WORK_UPDATE = {"id": "5", "business_type": "FACTORY", "factory_id": None, "intent_code": "PRODUCTION_BATCH_UPDATE", "intent_name": "修改生产批次", "intent_category": "PRODUCTION",
               "description": "修改生产批次", "sensitivity_level": "MEDIUM", "is_active": True,
               "required_permission": "production:read_write"}


# ── A. _is_write_row 口径 ─────────────────────────────────────────────────────────────────────────────
@pytest.mark.parametrize("row,expected", [
    (REPORT_INVENTORY, False),
    (WORK_COMPLETE, True),
    ({"intent_code": "X_HIGH", "sensitivity_level": "HIGH", "required_permission": "finance:read"}, True),
    ({"intent_code": "X_CRIT", "sensitivity_level": "critical", "required_permission": None}, True),
    ({"intent_code": "X_ALLW", "sensitivity_level": "LOW",
      "required_permission": "warehouse:read_write,inventory:write"}, True),
    ({"intent_code": "X_MIX", "sensitivity_level": "LOW", "required_permission": "sales:read_write,sales:read"}, False),
    ({"intent_code": "X_NONE", "sensitivity_level": "LOW", "required_permission": None}, False),
    ({"intent_code": "X_ROLE", "sensitivity_level": "LOW", "required_permission": "factory_super_admin"}, False),
], ids=["report_inventory_read", "work_complete_write", "high_write", "critical_write", "all_write_codes",
        "one_read_alternative", "no_permission", "no_action_segment"])
def test_is_write_row_any_read_alternative_makes_it_read(row, expected):
    assert _is_write_row(row) is expected


def test_rw_mode_filter_follows_the_new_write_judgement():
    rows = [REPORT_INVENTORY, WORK_COMPLETE, MATERIAL_QUERY]
    codes = lambda rs: [r["intent_code"] for r in rs]  # noqa: E731
    # 咨询 tab: 剔除写; 查库存现在留下 (旧口径会被剔掉, 咨询区就问不到库存报表)
    assert codes(filter_rows_by_rw_mode(rows, "READ", None)) == ["REPORT_INVENTORY", "MATERIAL_BATCH_QUERY"]
    # 操作 tab: 只剔「写且用户一个码都没有」; 读意图不在此过滤 (权限仍由 Java 意图权限闸判)
    assert codes(filter_rows_by_rw_mode(rows, "OPERATE", ["production:read"])) == [
        "REPORT_INVENTORY", "MATERIAL_BATCH_QUERY"]
    assert codes(filter_rows_by_rw_mode(rows, "OPERATE", ["production:read_write"])) == codes(rows)
    assert filter_rows_by_rw_mode(rows, None, None) == rows


# ── A. 同一批意图行过 Java 与 Python 两边的写判定 ─────────────────────────────────────────────────────
def _java_string_set(source, name):
    m = re.search(name + r"\s*=\s*Set\.of\((.*?)\);", source, re.S)
    assert m, "WriteGuardService.java 里找不到 " + name + " (仪器坏了)"
    return set(re.findall(r'"([^"]+)"', re.sub(r"//[^\n]*", "", m.group(1))))


def java_is_write_intent(code, sensitivity, suffixes, exceptions):
    """逐行照 WriteGuardService.isWriteIntent / hasWriteSuffix (后缀表与例外表从 Java 源码现读, 不抄副本)。"""
    if sensitivity in ("HIGH", "CRITICAL"):
        return True
    upper = code.upper()
    if upper in exceptions:
        return False
    if "CLOCK_IN" in upper or "CLOCK_OUT" in upper:
        return True
    return any(s in upper for s in suffixes)


def _version_key(path):
    m = re.match(r"^V(\d+)_(\d+)__", path.name)
    return (int(m.group(1)), int(m.group(2))) if m else (10 ** 13, 0)


_TUPLE = re.compile(r"\(\s*'([A-Z0-9_]+)'\s*,\s*'([^']*)'\s*\)")
_SET_PERM = re.compile(r"required_permission\s*=\s*(?:COALESCE\(\s*required_permission\s*,\s*)?'([^']*)'", re.I)
_WHERE_CODE = re.compile(r"intent_code\s*=\s*'([A-Z0-9_]+)'")


def migrated_permissions():
    """迁移跑完后平台意图的 required_permission: 带标记迁移的 ('码','权限') 元组 (与 Java
    WriteIntentPermissionSources 同一来源) + 其它迁移里单意图 UPDATE ... SET required_permission = '...'。按版本叠加。"""
    out = {}
    for path in sorted(FLYWAY.glob("V*.sql"), key=_version_key):
        text = path.read_text(encoding="utf-8")
        if PERMISSION_MARKER in text:
            for m in _TUPLE.finditer(text):
                out[m.group(1)] = m.group(2)
            continue
        if "ai_intent_configs" not in text or "required_permission" not in text:
            continue
        for stmt in text.split(";"):
            perm, codes = _SET_PERM.search(stmt), set(_WHERE_CODE.findall(stmt))
            if perm and len(codes) == 1 and re.search(r"UPDATE\s+ai_intent_configs", stmt, re.I):
                out[codes.pop()] = perm.group(1)
    return out


# 两边判定不同的意图 (只登记差异, 不是放宽): 码 -> (Java 判写?, 理由)。新增 / 消失都红。
_NO_PERM = "迁移里没登记权限码 (Java WriteIntentRequiredPermissionContractTest.EXEMPT 同名), Python 无码判读; " \
           "识别层按读阈值交 Java, Java 执行期按意图码后缀仍判写出确认卡"
_PERM_ONLY = "权限码全写级但码名无 Java 写后缀; Python 判写 (更严: 用写阈值), Java 执行期另按工具声明 " \
             "(isWriteIntentDeclarationAware / isWriteTool) 判写"
PARITY_EXCEPTIONS = {
    "APPROVAL_ACTION_EXECUTE": (True, _NO_PERM),
    "BATCH_CONSUMPTION_ADJUST": (True, _NO_PERM),
    "CLOCK_IN": (True, _NO_PERM + "; 一线打卡默认开放"),
    "CLOCK_OUT": (True, _NO_PERM + "; 一线打卡默认开放"),
    "FINANCIAL_CHART_GENERATE": (True, _NO_PERM + "; 只调 Python 生成, 无业务写"),
    "MATERIAL_MARK_ABACA": (True, _NO_PERM),
    "PRINT_TEMPLATE_CREATE_FROM_AI": (True, _NO_PERM),
    "PURCHASE_FINANCE_APPROVE": (True, _NO_PERM + "; 工具恒 410"),
    "PURCHASE_ORDER_APPROVE": (True, _NO_PERM + "; 审批走 OA"),
    "ABACA_WEIGHT_LOG": (False, _PERM_ONLY),
    "CAMERA_SUBSCRIBE": (False, _PERM_ONLY),
    "CAMERA_UNSUBSCRIBE": (False, _PERM_ONLY),
    "FACTORY_NOTIFICATION_CONFIG": (False, _PERM_ONLY),
    "FINANCE_PAYMENT_RECORD": (False, _PERM_ONLY),
    "FREE_GIFT_INBOUND": (False, _PERM_ONLY),
    "INVENTORY_GAIN_INBOUND": (False, _PERM_ONLY),
    "MATERIAL_BATCH_USE": (False, _PERM_ONLY),
    "QUALITY_DEFECT_RECORD": (False, _PERM_ONLY),
    "RECEIVE_WITH_LIMIT": (False, _PERM_ONLY),
    "RELEASE_DECISION": (False, _PERM_ONLY),
    "REUSABLE_CONTAINER_LOSS": (False, _PERM_ONLY),
    "REUSABLE_CONTAINER_RETURN_IN": (False, _PERM_ONLY),
    "REUSABLE_CONTAINER_SHIP_OUT": (False, _PERM_ONLY),
    "RULE_CONFIG": (False, _PERM_ONLY),
    "SALES_NEED_CONVERT": (False, _PERM_ONLY),
    "SCHEDULING_SET_AUTO": (False, _PERM_ONLY),
    "SCHEDULING_SET_MANUAL": (False, _PERM_ONLY),
    "SUPPLIER_EVALUATE": (False, _PERM_ONLY),
    "WORK_PROCESS_TASK_SPAWN": (False, _PERM_ONLY),
    "HR_LEAVE_SUBMIT": (True, "一线本人请假按工具声明只要 hr:read (读级码, 非写级), Python 判读 (与旧口径相同, 本次未变); "
                              "Java 按 _SUBMIT 后缀判写出确认卡"),
}


def test_java_and_python_write_judgement_agree_on_the_same_catalog_rows_except_registered():
    java = WRITE_GUARD_JAVA.read_text(encoding="utf-8")
    suffixes = _java_string_set(java, "WRITE_SUFFIXES")
    exceptions = _java_string_set(java, "NON_DESTRUCTIVE_SUFFIX_EXCEPTIONS")
    catalog = json.loads(CATALOG.read_text(encoding="utf-8"))["canonical_intents"]
    perms = migrated_permissions()
    # 阳性对照: 仪器读到了东西
    assert len(suffixes) >= 50 and "_COMPLETE" in suffixes and "MONTHLY_FINANCIAL_CLOSE" in exceptions
    assert len(catalog) >= 250 and len(perms) >= 70
    assert perms["REPORT_INVENTORY"] == REPORT_INVENTORY["required_permission"]
    assert perms["WORK_PROCESS_TASK_COMPLETE"] == "production:read_write"

    # 敏感级别条两边逐字相同 (HIGH/CRITICAL ⇒ 写), 目录快照不含该列, 差异只可能来自第二条; 这里两边都按 LOW 比
    diff = {}
    for row in catalog:
        code = row["intent_code"]
        j = java_is_write_intent(code, "LOW", suffixes, exceptions)
        p = _is_write_row(dict(row, sensitivity_level="LOW", required_permission=perms.get(code)))
        if j != p:
            diff[code] = j
        if code in ("REPORT_INVENTORY", "WORK_PROCESS_TASK_COMPLETE"):
            assert j == p, code
    print("[fix4-parity] rows=%d perms=%d diff=%d" % (len(catalog), len(perms), len(diff)))
    assert diff == {code: j for code, (j, _why) in PARITY_EXCEPTIONS.items()}
    assert all(why for _j, why in PARITY_EXCEPTIONS.values())


# ── B. 真实 /api/ai/intent/match 入口 → Orchestrator → 退路 ──────────────────────────────────────────
def _do_match(matcher, query, rows, *, role="operator", mode=None, perms=None):
    orch = Orchestrator(semantic_matcher=FakeSemantic(), classifier_matcher=FakeSemantic(),
                        llm_matcher=LegacyMustNotRun(), decision_matcher=matcher,
                        candidate_retriever=FakeSemantic(), config=CFG)
    request = SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(ai_orchestrator=orch)))
    body = IntentMatchRequest(query=query, factoryId="F006", userId="7", role=role, businessType="FACTORY",
                              mode=mode, userPermissions=perms)
    return asyncio.run(ai_api._do_match(request, body))


@pytest.fixture
def snapshot(monkeypatch):
    def install(rows):
        monkeypatch.setattr(ai_api, "get_current_snapshot", lambda: SimpleNamespace(rows=list(rows)))
        monkeypatch.setattr(ai_api, "filter_intents_for_request", lambda r, **k: list(r))
    return install


class CodesMatcher(ScriptedMatcher):
    def __init__(self, codes, **kw):
        super().__init__(**kw)
        self._codes = list(codes)

    async def shortlist(self, query, role, visible, history=None):
        return [c for c in self._codes if any(r["intent_code"] == c for r in visible)]


# 两个 Java 入口发来的 mode: /execute 老客户端不带 (None), 操作 tab 带 OPERATE + 用户权限码
ENTRY = [(None, None), ("OPERATE", ["production:read", "warehouse:read"])]
ENTRY_IDS = ["no_mode", "operate_tab"]


@pytest.mark.parametrize("mode,perms", ENTRY, ids=ENTRY_IDS)
@pytest.mark.parametrize("clarify_p", [0.068, 0.042], ids=["p068", "p042"])
def test_check_inventory_viewer_executes_the_read_not_buttons(monkeypatch, _isolate, snapshot, mode, perms, clarify_p):
    rows = [REPORT_INVENTORY, MATERIAL_QUERY, WORK_COMPLETE]
    snapshot(rows)
    _luna(monkeypatch, raises=asyncio.TimeoutError())
    _aliyun(monkeypatch, _isolate, dist={"REPORT_INVENTORY": .80, "MATERIAL_BATCH_QUERY": .12, NONE_KEY: .04,
                                         CLARIFY_KEY: .04})
    act = {"NEW_TASK": 1 - clarify_p, "NEED_CLARIFY": clarify_p}
    res = _do_match(CodesMatcher([r["intent_code"] for r in rows], act=act), "查库存", rows,
                    role="viewer", mode=mode, perms=perms)
    assert res.bestMatch is not None and res.bestMatch.intentCode == "REPORT_INVENTORY"
    assert res.requiresConfirmation is False
    assert [c.intentCode for c in res.topCandidates] == ["REPORT_INVENTORY"]
    assert "fallbackWriteHeld" not in res.timingMs and "fallbackWriteToJava" not in res.timingMs


@pytest.mark.parametrize("mode,perms", [(None, None), ("OPERATE", ["production:read_write"])], ids=ENTRY_IDS)
@pytest.mark.parametrize("clarify_p", [0.106, 0.164], ids=["p106", "p164"])
def test_report_work_operator_write_goes_to_java_as_one_selected_intent(
        monkeypatch, _isolate, snapshot, mode, perms, clarify_p):
    rows = [WORK_COMPLETE, MATERIAL_QUERY, REPORT_INVENTORY]
    snapshot(rows)
    _luna(monkeypatch, raises=asyncio.TimeoutError())
    _aliyun(monkeypatch, _isolate, dist={"WORK_PROCESS_TASK_COMPLETE": .985, "MATERIAL_BATCH_QUERY": .005,
                                         NONE_KEY: .005, CLARIFY_KEY: .005})
    act = {"NEW_TASK": 1 - clarify_p, "NEED_CLARIFY": clarify_p}
    res = _do_match(CodesMatcher([r["intent_code"] for r in rows], act=act), "我要报工，产量100", rows,
                    mode=mode, perms=perms)
    # 交给 Java 的是一个选中的写意图: Java 先过权限闸, 再列工序 / 出 WRITE_CONFIRM_REQUIRED, 未确认不写
    assert res.bestMatch is not None and res.bestMatch.intentCode == "WORK_PROCESS_TASK_COMPLETE"
    assert res.requiresConfirmation is False
    assert [c.intentCode for c in res.topCandidates] == ["WORK_PROCESS_TASK_COMPLETE"]
    assert res.timingMs["fallbackWriteToJava"] == 1 and "fallbackWriteHeld" not in res.timingMs
    assert "decisionClarify" not in res.timingMs


@pytest.mark.parametrize("query,dist", [
    ("把它删了", {"PRODUCTION_BATCH_DELETE": .65, "MATERIAL_BATCH_QUERY": .25, NONE_KEY: .06, CLARIFY_KEY: .04}),
    ("帮我把那个改一下", {"PRODUCTION_BATCH_UPDATE": .65, "MATERIAL_BATCH_QUERY": .25, NONE_KEY: .06,
                       CLARIFY_KEY: .04}),
    ("我要报工，产量100", {"WORK_PROCESS_TASK_COMPLETE": .65, "MATERIAL_BATCH_QUERY": .25, NONE_KEY: .06,
                        CLARIFY_KEY: .04}),
], ids=["delete_it", "change_that", "report_work_viewer_clarify"])
@pytest.mark.parametrize("clarify_p", [0.29, 0.40, 0.95], ids=["p29", "p40", "p95"])
def test_write_with_act_clarify_signal_still_asks_even_if_intent_is_unique(
        monkeypatch, _isolate, snapshot, query, dist, clarify_p):
    """阴性: 弱写目标即使是首选，动作判要先问时仍出按钮，不交 Java。"""
    rows = [WORK_COMPLETE, WORK_DELETE, WORK_UPDATE, MATERIAL_QUERY]
    snapshot(rows)
    _luna(monkeypatch, raises=asyncio.TimeoutError())
    _aliyun(monkeypatch, _isolate, dist=dist)
    act = {"NEW_TASK": 1 - clarify_p, "NEED_CLARIFY": clarify_p}
    res = _do_match(CodesMatcher([r["intent_code"] for r in rows], act=act), query, rows, role="viewer")
    assert res.requiresConfirmation is True
    assert res.bestMatch is None or res.timingMs.get("decisionClarify") == 1
    assert "fallbackWriteToJava" not in res.timingMs
    assert res.timingMs["fallbackClarifyP"] == int(round(clarify_p * 1000))


def test_weak_write_still_asks(monkeypatch, _isolate, snapshot):
    """阴性: 写目标首选 < write 阈值 (0.4) 时 decide_v3 仍 low_choice ⇒ 按钮。"""
    rows = [WORK_COMPLETE, WORK_UPDATE, MATERIAL_QUERY]
    snapshot(rows)
    _luna(monkeypatch, raises=asyncio.TimeoutError())
    _aliyun(monkeypatch, _isolate, dist={"WORK_PROCESS_TASK_COMPLETE": .35, "PRODUCTION_BATCH_UPDATE": .33,
                                         "MATERIAL_BATCH_QUERY": .02, NONE_KEY: .05, CLARIFY_KEY: .25})
    res = _do_match(CodesMatcher([r["intent_code"] for r in rows], act={"NEW_TASK": .95, "NEED_CLARIFY": .05}),
                    "报一下", rows)
    assert res.requiresConfirmation is True and "fallbackWriteToJava" not in res.timingMs


# ── C. CONTINUE-RESUME-1215: 退路选中「继续上一件事」时, 模型排在它后面的几件事也要带给 Java ──────────────
CONTEXT_CONTINUE = {"id": "9", "business_type": "FACTORY", "factory_id": None, "intent_code": "CONTEXT_CONTINUE",
                    "intent_name": "继续上一件事", "intent_category": "SYSTEM", "description": "接着做上一件事",
                    "sensitivity_level": "LOW", "is_active": True, "required_permission": None}


@pytest.mark.parametrize("mode,perms", [(None, None), ("OPERATE", ["production:read_write"])], ids=ENTRY_IDS)
def test_fallback_continue_choice_carries_the_ranked_runner_ups(monkeypatch, _isolate, snapshot, mode, perms):
    """12-15 00:30 线上: Luna 超时, 退路给 [CONTEXT_CONTINUE 0.74, WORK_PROCESS_TASK_COMPLETE 0.26] 并执行, 交给 Java 的
    候选只有 CONTEXT_CONTINUE —— Java 看不到紧跟着的就是被挂起的报工, 回了「上次您查询的是」。"""
    rows = [CONTEXT_CONTINUE, WORK_COMPLETE, MATERIAL_QUERY, REPORT_INVENTORY]
    snapshot(rows)
    _luna(monkeypatch, raises=asyncio.TimeoutError())
    _aliyun(monkeypatch, _isolate, dist={"CONTEXT_CONTINUE": .7389, "WORK_PROCESS_TASK_COMPLETE": .2607,
                                         "MATERIAL_BATCH_QUERY": .0001, "REPORT_INVENTORY": 0.0,
                                         NONE_KEY: 0.0, CLARIFY_KEY: .0002})
    res = _do_match(CodesMatcher([r["intent_code"] for r in rows], act={"NEW_TASK": .95, "NEED_CLARIFY": .05}),
                    "继续报工", rows, mode=mode, perms=perms)
    # 选中的仍是模型选的那个 (改不改去恢复由 Java 按任务状态定), 只是把后面的顺序和分数如实带上; 0 分的不带
    assert res.bestMatch is not None and res.bestMatch.intentCode == "CONTEXT_CONTINUE"
    assert res.requiresConfirmation is False
    assert [(c.intentCode, c.confidence) for c in res.topCandidates] == [
        ("CONTEXT_CONTINUE", 0.7389), ("WORK_PROCESS_TASK_COMPLETE", 0.2607), ("MATERIAL_BATCH_QUERY", 0.0001)]
