"""Offline r460 source checks: python -B check_b652.py DIRECTORY

Supply one UTF-8 visible assistant turn per c5b-<case>.answer.txt, using
the original case names below. Never supply whole pages or API envelopes.
Exit 0 = all four texts match, 1 = mismatch, 2 = incomplete evidence.
Filenames identify slots only. No authentication or business acceptance.
"""

import argparse
import json
from datetime import datetime
from pathlib import Path


CASES = {
    "feature-warehouse": "stock",
    "feature-purchaser": "stock",
    "business-purchaser": "dashboard",
    "business-sales": "dashboard",
}
SOURCES = {
    "stock": ("来源：当前可见原料库存与安全库存设置，快照 ", ""),
    "dashboard": ("来源：生产仪表盘，当前快照 ", "（不含销售收入和订单）"),
}


def inspect_answer(kind, answer):
    lines = [line.strip() for line in answer.splitlines() if line.strip()]
    sources = [line for line in lines if line.startswith("来源")]
    body = "\n".join(line for line in lines if not line.startswith("来源"))
    stock = any(label in body for label in ("安全库存", "低库存", "库存低于安全水平", "没有原材料"))
    dashboard = "生产批次" in body and "今日产量" in body
    if not (stock or dashboard):
        return "inconclusive"
    if (stock, dashboard) != (kind == "stock", kind == "dashboard") or len(sources) != 1:
        return "source_mismatch"

    prefix, suffix = SOURCES[kind]
    stamp = sources[0].removeprefix(prefix).removesuffix(suffix)
    try:
        instant = datetime.strptime(stamp, "%Y-%m-%dT%H:%M:%SZ")
    except ValueError:
        return "source_mismatch"
    expected = prefix + instant.isoformat() + "Z" + suffix
    return "match" if sources[0] == expected else "source_mismatch"


def audit(directory):
    results = {}
    for case, kind in CASES.items():
        try:
            answer = (directory / f"c5b-{case}.answer.txt").read_text(encoding="utf-8-sig")
        except (OSError, UnicodeError):
            results[case] = "unavailable"
        else:
            results[case] = inspect_answer(kind, answer)
    if "source_mismatch" in results.values():
        return 1, results
    return (0 if set(results.values()) == {"match"} else 2), results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    code, cases = audit(parser.parse_args().directory)
    print(json.dumps({"scope": "offline_text_only", "cases": cases}, indent=2))
    raise SystemExit(code)
