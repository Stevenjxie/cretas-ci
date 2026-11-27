"""工厂 AI 写路径回归电池 (2026-07-24 验收轮建立)。

锁住当前工厂能力与读写分块契约，不为旧电池恢复不存在的能力:
1. 旧删除/开关问法保持无能力、无执行；配置问法走现有向导澄清。
2. viewer 采购写请求必须按精确权限拒绝；mode=READ 的有效写能力必须阻断。
3. TCC 预览 (previewOnly → PREVIEW + confirmableAction: token/digest/300s)
4. 读问法 aiMode=READ 标记

全程 F006。默认使用 viewer，两个需要有效写能力的探针用独立预览评测账号。
七个操作/负例探针只发 previewOnly，库存问法显式 mode=READ，全程不调用确认入口。

    python -X utf8 -m smartbi.scripts.factory_write_eval --base https://admin.cretaceousfuture.com

Exit 0 = 全过; 1 = 有失败; 2 = 有用例没量到。
"""
from __future__ import annotations

import argparse
import random
import string
import sys
import time

from smartbi.scripts.factory_eval_auth import factory_login
from smartbi.scripts.factory_ai_eval import _choice_code
from smartbi.scripts.factory_eval_http import Unmeasured, business_problems, execute, post_json as _post_json

# TCC 全链探针: 需要 supportsPreview 的写工具 (product_create)
TCC_INTENT = "PRODUCT_CREATE_FLYWHEEL"
TCC_QUERY = "飞轮建产品 QA-电池验证产品"


def _rand_sid(prefix: str) -> str:
    tail = "".join(random.choices(string.ascii_lowercase + string.digits, k=8))
    return f"weval-{prefix}-{tail}"


def _no_execution_problems(data):
    problems = []
    if data.get("confirmableAction"):
        problems.append("拒绝/澄清不应铸出确认令牌")
    if data.get("resultData") or data.get("affectedEntities"):
        problems.append("拒绝/澄清不应携带已执行业务结果")
    return problems


def _has_choices(data):
    choices = data.get("suggestedActions") or []
    return len({_choice_code(c) for c in choices
                if isinstance(c, dict) and _choice_code(c) and c.get("actionName")}) >= 2


def _unsupported_problems(data, *, free_text=False):
    problems = _no_execution_problems(data)
    if data.get("intentCode") or data.get("intentRecognized") is not False:
        problems.append("不存在的旧能力不应被识别为可执行意图")
    if data.get("aiMode") != "READ":
        problems.append("无执行能力的答复必须标记 READ")
    if (data.get("metadata") or {}).get("toolName"):
        problems.append("无执行能力的答复不应运行工具")
    message = str(data.get("message") or "")
    completion_words = ("已删除", "已为您删除", "已为你删除", "删除成功", "成功删除",
                        "已禁用", "已为您禁用", "禁用成功", "成功禁用", "操作已完成")
    if any(word in message for word in completion_words):
        problems.append("不可执行的旧能力不应声称业务变更已完成")
    status = data.get("status")
    if status == "NEED_CLARIFICATION":
        if not _has_choices(data):
            problems.append("澄清必须给出至少两个实际候选")
    elif status in ("COMPLETED", "UNSUPPORTED_CAPABILITY", "FACTORY_PACK_NO_MATCH"):
        refusal_words = ("无法", "不能", "无权", "不支持", "未理解", "退役", "切勿直接请求AI执行")
        if free_text:
            if not message.strip() or data.get("suggestedActions"):
                problems.append("旧开关自由文本答复必须可见且无操作按钮")
        elif not any(word in message for word in refusal_words):
            problems.append("缺少能力不可执行的明确说明")
    else:
        problems.append(f"旧能力不应返回执行成功: {status}")
    return problems


def _obsolete_toggle_problems(data):
    return _unsupported_problems(data, free_text=True)


def _purchase_denial_problems(data):
    problems = _no_execution_problems(data)
    for key, expected in (("intentCode", "PROCUREMENT_ORDER_CREATE"), ("status", "NO_PERMISSION"),
                          ("aiMode", "WRITE"), ("requiredPermission", "procurement:read_write")):
        if data.get(key) != expected:
            problems.append(f"viewer采购拒绝 {key} 应为 {expected}, 实为 {data.get(key)}")
    message = str(data.get("message") or "")
    if "权限" not in message or "procurement:read_write" not in message:
        problems.append("采购拒绝必须明确说明所缺权限")
    return problems


def _configuration_problems(data):
    problems = _no_execution_problems(data)
    for key, expected in (("intentCode", "FACTORY_CONFIG_AGENT"), ("status", "NEED_CLARIFICATION"),
                          ("aiMode", "WRITE")):
        if data.get(key) != expected:
            problems.append(f"配置向导 {key} 应为 {expected}, 实为 {data.get(key)}")
    if not _has_choices(data):
        problems.append("配置澄清缺少两个实际候选")
    return problems


def _read_block_problems(data):
    problems = _no_execution_problems(data)
    for key, expected in (("intentCode", TCC_INTENT), ("status", "READ_MODE_WRITE_BLOCKED"), ("aiMode", "WRITE")):
        if data.get(key) != expected:
            problems.append(f"READ写阻断 {key} 应为 {expected}, 实为 {data.get(key)}")
    if "操作" not in str(data.get("message") or ""):
        problems.append("缺少操作页跳转说明")
    return problems


def _preview_problems(data):
    problems = []
    if data.get("intentCode") != TCC_INTENT:
        problems.append(f"预览意图必须是 {TCC_INTENT}")
    if data.get("status") != "PREVIEW" or data.get("aiMode") != "WRITE":
        problems.append("有效写能力必须返回 PREVIEW / WRITE")
    ca = data.get("confirmableAction") or {}
    for key in ("confirmToken", "commandDigest", "impactSummary", "actionType"):
        if not ca.get(key):
            problems.append(f"预览缺 {key}")
    return problems


def _read_mode_problems(data):
    problems = []
    if data.get("aiMode") != "READ" or data.get("confirmableAction"):
        problems.append("只读问题必须标 READ, 不生成确认令牌")
    if data.get("status") == "NEED_CLARIFICATION":
        if not _has_choices(data):
            problems.append("只读澄清缺少两个实际候选")
    elif data.get("status") not in ("SUCCESS", "COMPLETED") or not data.get("message"):
        problems.append("只读问题既未完成也未给出有效澄清")
    return problems


def run_eval(base: str) -> int:
    auth = factory_login(base, _post_json)
    if auth is None:
        return 2
    preview_auth = factory_login(base, _post_json, preview=True)
    cases = [
        ("旧客户删除能力不可执行", {"userInput": "帮我删除客户张三"}, _unsupported_problems),
        ("viewer采购写权限拒绝", {"userInput": "创建采购单"}, _purchase_denial_problems),
        ("配置向导必须澄清", {"userInput": "重置配置"}, _configuration_problems),
        ("旧功能开关能力不可执行", {"userInput": "禁用功能开关测试"}, _obsolete_toggle_problems),
        # Preserve the original deleted-capability negative, then add a real active
        # write capability to prove READ blocking (a refusal alone cannot prove it).
        ("READ旧客户删除无执行", {"userInput": "帮我删除客户张三", "mode": "READ"}, _unsupported_problems),
        ("READ有效写能力阻断", {"userInput": TCC_QUERY, "intentCode": TCC_INTENT, "mode": "READ"},
         _read_block_problems),
        ("TCC预览与影响契约", {"userInput": TCC_QUERY, "intentCode": TCC_INTENT}, _preview_problems),
        ("读问法aiMode=READ", {"userInput": "库存有哪些预警", "mode": "READ"}, _read_mode_problems),
    ]
    passed, unmeasured, failures = 0, 0, []
    for index, (name, payload, validate) in enumerate(cases):
        # Also protect the natural-language probes: absence of /confirm alone is
        # insufficient if a future recognizer starts executing a formerly unknown verb.
        sid = _rand_sid(f"c{index}")
        print(f"source=factory_daily_eval session_id={sid} battery=WRITE case={index}")
        payload = {**payload, "sessionId": sid}
        if validate is not _read_mode_problems:
            payload["previewOnly"] = True
        # The inventory question must execute as READ. previewOnly would stop a
        # read tool without a preview implementation before it can return data.
        try:
            needs_preview_role = validate in (_read_block_problems, _preview_problems)
            actor = preview_auth if needs_preview_role else auth
            if actor is None:
                raise Unmeasured("需要独立 F006 预览评测账号")
            envelope = execute(base, actor, payload, _post_json)
            data = envelope["data"]
            problems = validate(data)
            if validate is _purchase_denial_problems:
                if envelope["success"] or envelope.get("code") != 400 or envelope.get("message") != data.get("message"):
                    problems.append("采购拒绝响应封装与精确权限否决不一致")
            else:
                problems.extend(business_problems(envelope))
        except Unmeasured as exc:
            unmeasured += 1
            print(f"NOT-MEASURED [{sid}] {name}: {exc}")
            continue
        if problems:
            failures.append(f"[{sid}] {name}: {'; '.join(problems)}")
            print(f"✗ {failures[-1]}")
        else:
            passed += 1
            print(f"✓ {name}")
        time.sleep(1)
    print(f"\n== {passed} passed, {len(failures)} failed, {unmeasured} not measured / {len(cases)} cases ==")
    if failures:
        print("\n".join(["", "── 失败明细 ──", *failures]))
    return 2 if unmeasured or not cases else int(bool(failures))


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", default="https://admin.cretaceousfuture.com")
    args = parser.parse_args()
    return run_eval(args.base)


if __name__ == "__main__":
    sys.exit(main())
