#!/usr/bin/env python
"""Probe individual extraction providers using synthetic questions. Never prints credentials."""
import argparse
import asyncio
from collections import Counter
import json
import re
from pathlib import Path
import statistics
import time

import httpx
from common import llm_router as r
from scripts.probe_llm_registry import skip_reason

CUSTOMER_DESC = "按关键词搜索客户。支持按客户名称模糊匹配，返回匹配的客户列表。适用场景：查找特定客户、按名称检索客户、模糊查询客户。"
MATERIAL_DESC = "查询原料批次列表。支持按批次号、原料类型ID、状态进行筛选，支持分页。适用场景：查看库存批次、查找特定批次、查询某类原料的所有批次。"
PROMPT = """你是一个参数提取助手。你的任务是从用户的自然语言输入中提取操作所需的参数。

当前操作: {name}
操作描述: {description}

请仔细分析用户输入，提取其中包含的参数值。
- 如果用户明确提供了某个参数的值，请提取它
- 如果用户没有提供某个参数，不要猜测或编造，直接忽略该参数（不要填 0 或默认值）
- 参数值应该是用户原文中的信息，不要修改或翻译
- 同一个数字只填给一个参数；备注、原因、说明这类文字参数只照抄用户原话，
  用户没说就不填，不要写你自己的分析或提示

请使用 extract_parameters 工具返回提取的参数。
"""
CUSTOMER = {"type": "object", "x-llm-extract-optional": True, "required": [], "properties": {
    "keyword": {"type": "string", "description": "搜索关键词，用于匹配客户名称"},
    "listAll": {"type": "boolean", "description": "用户要列出全部客户、句子里没有任何客户名时为 true"},
    "limit": {"type": "integer", "description": "返回结果数量限制", "default": 20, "minimum": 1, "maximum": 100}}}
WORDS = {"IN_STOCK": [], "AVAILABLE": ["可用"], "FRESH": ["鲜品"], "FROZEN": ["冻品"],
         "DEPLETED": ["已耗尽", "耗尽"], "USED_UP": ["已用完", "用完", "用光"],
         "EXPIRED": ["已过期", "过期"], "INSPECTING": ["质检中", "检验中", "待检验", "待质检", "待检"],
         "SCRAPPED": ["已报废", "报废"], "RESERVED": ["已预留", "预留"],
         "PRODUCING_RESERVED": ["生产预留"], "DEFECTIVE": ["不良品"]}
MATERIAL = {"type": "object", "x-llm-extract-optional": True, "required": [], "properties": {
    "queryScope": {"type": "string", "enum": ["ALL", "FILTERED"], "description": "ALL only when the user explicitly asks for all or gives no condition; otherwise FILTERED"},
    "batchNumber": {"type": "string", "description": "仅填写用户指定的实际批次号，支持模糊查询；原料名称即使包含编码也应填写 materialName，不要填在这里"},
    "materialTypeId": {"type": "string", "description": "原料类型ID，精确匹配"},
    "materialName": {"type": "string", "description": "原料名称（包括含编码或连字符的完整原料名；用户说了哪种原料就填它，不要当作批次号；按本厂原料主数据解析后筛选）"},
    "status": {"type": "string", "description": "批次状态筛选：只有用户明确提出状态时才填写；未提及状态必须省略，不得默认或推测状态", "enum": list(WORDS), "x-status-words": WORDS, "x-status-ask-instead": ["即将过期", "快过期", "快要过期", "临期", "快到期", "将要过期", "未过期", "没过期", "不可用", "未用完", "没用完"], "x-status-neutral": ["过期时间", "过期日期", "过期日"]},
    "page": {"type": "integer", "description": "页码，从1开始", "default": 1, "minimum": 1},
    "size": {"type": "integer", "description": "每页记录数", "default": 10, "minimum": 1, "maximum": 100},
    "startDate": {"type": "string", "format": "date", "description": "入库日期开始（含），格式：YYYY-MM-DD"},
    "endDate": {"type": "string", "format": "date", "description": "入库日期结束（含），格式：YYYY-MM-DD"}}}

# Each customer question also has an explicitly synthetic redacted counterpart.
CUSTOMER_CASES = [
    ("查找星岚客户", "查找[客户A]客户", "name"), ("搜索云汀公司", "搜索[单位A]", "name"),
    ("查一下青屿商行", "查一下[单位A]", "name"), ("那个鹭禾的客户", "那个[客户A]的客户", "name"),
    ("找找暮舟客户", "找找[客户A]客户", "name"), ("客户里有霁原吗", "客户里有[客户A]吗", "name"),
    ("列出所有客户", "列出所有客户", "all"), ("客户都有哪些", "客户都有哪些", "all"),
    ("查月沄客户，顺便看看库存", "查[客户A]客户，顺便看看库存", "name"),
    ("今天天气不错，找一下栖谷客户", "今天天气不错，找一下[客户A]客户", "name")]
MATERIAL_CASES = [("冻鸡腿还有多少", "name"), ("白砂糖还剩多少批", "name"), ("查小麦粉批次", "name"),
                  ("查询葵花籽油库存", "name"), ("看看干香菇批次", "name"), ("查冷冻鸭胸", "name"),
                  ("查询批次 MB-ABC-123", "MB-ABC-123"), ("批次 LOT-XYZ-456 还在吗", "LOT-XYZ-456"),
                  ("列出所有物料批次", "all"), ("全部原料批次有哪些", "all")]
CASES = ([{"kind": "customer", "text": text, "expected": expected, "form": form}
          for plain, redacted, expected in CUSTOMER_CASES for text, form in [(plain, "plain"), (redacted, "redacted")]]
         + [{"kind": "material", "text": text, "expected": expected, "form": "plain"} for text, expected in MATERIAL_CASES])
PAIRS = [("aliyun_b_vl", "deepseek-v4.1-flash"), ("aliyun_a_vl", "kimi-k3.1-pro"),
         ("aliyun_c_vl", "kimi-k3.1-pro"), ("local_canada", "qwen3:8b")]
CHECKS = [("aliyun_b_vl", m) for m in ("qwen4-max", "deepseek-v4.1-flash-1017", "kimi-k3.1-pro")]


def strict_score(case, message):
    calls = message.get("tool_calls") or []
    try:
        fn = calls[0]["function"]
        args = json.loads(fn["arguments"])
        if fn["name"] != "extract_parameters" or not isinstance(args, dict):
            raise ValueError()
    except (IndexError, KeyError, TypeError, ValueError):
        return False, None, False
    text, expected = case["text"], case["expected"]
    if case["kind"] == "customer":
        keyword = args.get("keyword")
        correct = args.get("listAll") is True if expected == "all" else isinstance(keyword, str) and bool(keyword.strip()) and keyword in text
        if case["form"] == "redacted" and expected != "all":
            correct = correct and keyword in ("[客户A]", "[单位A]")
    else:
        scope = args.get("queryScope")
        correct = scope in ("ALL", "FILTERED")
        if expected == "all":
            correct = correct and scope == "ALL"
        elif expected == "name":
            name = args.get("materialName")
            correct = correct and isinstance(name, str) and bool(name.strip()) and name in text
        else:
            correct = correct and args.get("batchNumber") == expected
    return True, args, bool(correct)


TOKEN = re.compile(r'[\[【［]\s*(客户|供应商|单位|人员|名称|保密产品)\s*([A-Z]+)\s*[\]】］]|(客户|供应商|单位|人员|名称|保密产品)([A-Z]+)(?![A-Za-z0-9类级班组区栋座型款档线号层楼室段队])')
EMPTY_RESOLUTION = "empty_relies_on_tool_name_resolution"


def java_score(case, args):
    """Score this synthetic corpus after Java's restoration and grounding.

    Factory catalog resolution cannot be determined offline, hence the separate outcome.
    """
    text, expected = case["text"], case["expected"]
    if case["kind"] == "customer":
        keyword, list_all = args.get("keyword"), args.get("listAll") is True
        if list_all and TOKEN.search(text):
            return False
        if isinstance(keyword, str) and keyword.strip():
            if case["form"] == "redacted":
                keyword = TOKEN.sub(lambda m: '[' + (m.group(1) or m.group(3)) + (m.group(2) or m.group(4)) + ']', keyword)
            return expected != "all" and keyword.replace(" ", "") in text.replace(" ", "")
        return list_all and expected == "all"

    scope = args.get("queryScope")
    if scope is not None and scope not in ("ALL", "FILTERED"):
        return False
    name, batch, material_id = (args.get(k) for k in ("materialName", "batchNumber", "materialTypeId"))
    # A status only survives when its wording is present; dates must be in the input.
    status = any(word in text for words in WORDS.values() for word in words)
    dates = any(isinstance(args.get(k), str) and args[k] in text for k in ("startDate", "endDate"))
    conditions = any((name, batch, material_id, status, dates))
    if not conditions and scope != "ALL":
        return False if scope == "FILTERED" else None
    if expected == "all":
        return not conditions and scope != "FILTERED"
    if expected == "name":
        return isinstance(name, str) and bool(name) and name in text
    return batch == expected or name == expected


def score(case, message, strict=False):
    valid, args, correct = strict_score(case, message)
    if valid and not strict:
        correct = java_score(case, args)
    return valid, args, correct


async def probe(client, account, model, case, attempt, strict=False):
    result = {"account": account, "model": model, "case": case, "attempt": attempt,
              "status": None, "tool_call": False, "arguments": None, "correct": False}
    reason = skip_reason(account, model)
    if reason:
        return dict(result, error="skipped:" + reason, elapsed_ms=None)
    base, key = r._provider_config(account)
    name, desc, schema = ("customer_search", CUSTOMER_DESC, CUSTOMER) if case["kind"] == "customer" else ("material_batch_query", MATERIAL_DESC, MATERIAL)
    payload = {"model": model, "messages": [{"role": "system", "content": PROMPT.format(name=name, description=desc)}, {"role": "user", "content": case["text"]}],
               "tools": [{"type": "function", "function": {"name": "extract_parameters", "description": "从用户输入中提取 " + name + " 操作所需的参数", "parameters": schema}}],
               "tool_choice": {"type": "function", "function": {"name": "extract_parameters"}}}
    payload = r._apply_slot_params(r.SLOT.EXTRACTION, account, model, r._normalize_payload_for_provider(payload, account))
    started = time.monotonic()
    try:
        response = await client.post(base.rstrip("/") + "/chat/completions", json=payload, headers=r._auth_headers(account, key), timeout=90.0)
        result["status"] = response.status_code
        if not response.is_success:
            result["error"] = "quota_403" if response.status_code == 403 and r._is_quota_exhausted(403, response.text) else f"http_{response.status_code}"
        else:
            try:
                message = response.json()["choices"][0]["message"]
                result["tool_call"], result["arguments"], result["correct"] = score(case, message, strict)
                if result["correct"]:
                    result["error"] = None
                elif result["correct"] is None:
                    result["error"] = EMPTY_RESOLUTION
                elif result["tool_call"]:
                    result["error"] = "incorrect"
                elif message.get("tool_calls"):
                    result["error"] = "invalid_tool_call"
                elif message.get("content"):
                    result["error"] = "no_tool_call"
                else:
                    result["error"] = "empty_output"
            except (ValueError, KeyError, IndexError, TypeError):
                result["error"] = "empty_output"
    except httpx.TimeoutException:
        result["error"] = "timeout"
    except httpx.RequestError as exc:
        result["error"] = type(exc).__name__
    result["elapsed_ms"] = round((time.monotonic() - started) * 1000, 1)
    return result


def exit_code(results):
    measured = [x for x in results if x["status"] is not None]
    if not measured:
        return 2
    return 1 if any(x["error"] and x["error"] != EMPTY_RESOLUTION and not x["error"].startswith("skipped:") for x in results) else 0


def summarize(results):
    lines = ["| 账号/模型 | 题数 | 合法工具调用率 | 正确数 | 单列认名 | 错误分类 | p50/p95 ms |", "|---|---:|---:|---:|---:|---|---:|"]
    for account, model in PAIRS + CHECKS:
        rows = [x for x in results if (x["account"], x["model"]) == (account, model)]
        times = sorted(x["elapsed_ms"] for x in rows if x["elapsed_ms"] is not None)
        n = len(rows)
        latency = f"{statistics.median(times):.0f}/{times[max(0, (95 * len(times) + 99) // 100 - 1)]:.0f}" if times else "—"
        errors = Counter(x["error"] for x in rows if x["error"] and x["error"] != EMPTY_RESOLUTION)
        lines.append(f"| {account}/{model} | {n} | {sum(bool(x['tool_call']) for x in rows) / n:.1%} | {sum(x['correct'] is True for x in rows)} | {sum(x['error'] == EMPTY_RESOLUTION for x in rows)} | {dict(errors)} | {latency} |" if n else f"| {account}/{model} | 0 | — | 0 | 0 | {{}} | — |")
    return "\n".join(lines) + "\n"


async def run(strict=False):
    async with httpx.AsyncClient() as client:
        sem = asyncio.Semaphore(6)
        async def one(account, model, case, attempt):
            async with sem:
                return await probe(client, account, model, case, attempt, strict)
        jobs = [one(a, m, c, i) for a, m in PAIRS for c in CASES for i in (1, 2)]
        jobs += [one(a, m, CASES[0], 1) for a, m in CHECKS]
        return await asyncio.gather(*jobs)


def rescore(results, strict=False):
    rescored = []
    for row in results:
        row = row.copy()
        if row.get("status") == 200 and row.get("tool_call") and isinstance(row.get("arguments"), dict):
            message = {"tool_calls": [{"function": {"name": "extract_parameters", "arguments": json.dumps(row["arguments"])}}]}
            _, _, row["correct"] = score(row["case"], message, strict)
            row["error"] = None if row["correct"] is True else EMPTY_RESOLUTION if row["correct"] is None else "incorrect"
        rescored.append(row)
    return rescored


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--out")
    parser.add_argument("--strict", action="store_true")
    parser.add_argument("--rescore", type=Path)
    args = parser.parse_args()
    if not args.rescore and not args.out:
        parser.error("--out is required for a probe")
    results = rescore(json.loads(args.rescore.read_text(encoding="utf-8"))["results"], args.strict) if args.rescore else asyncio.run(run(args.strict))
    summary = summarize(results)
    if args.out:
        out = Path(args.out)
        out.write_text(json.dumps({"results": results, "exit_code": exit_code(results)}, ensure_ascii=False, indent=2), encoding="utf-8")
        out.with_suffix(".md").write_text(summary, encoding="utf-8")
    print(summary)
    return exit_code(results)


if __name__ == "__main__":
    raise SystemExit(main())
