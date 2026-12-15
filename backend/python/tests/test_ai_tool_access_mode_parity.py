"""B786: Python 识别层的读写判定跟 Java 工具自己声明的 getAccessMode() 是同一份真相。

Java 执行期按工具声明判写 (WriteGuardService.isWriteTool)。Python 运行时读不到 Java 源码, 读的是生成副本
ai/data/tool-access-modes.json。这里钉两件事, 任何一个工具的声明翻了都红:
1. 副本就是此刻 Java 源码扫出来的结果 (改了工具声明没重新生成 ⇒ 红)。
2. 目录里每一个挂了工具的意图, Python 的判定与工具声明一致 (不只是带写后缀的那些)。
"""
import json
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "scripts" / "finetune"))

import tool_access_modes  # noqa: E402

from ai.db import _TOOL_ACCESS_MODES, _is_write_row  # noqa: E402
from tests.test_ai_decision_fix4_write_parity import CATALOG, migrated_permissions  # noqa: E402

EXPORT = ROOT / "backend/python/ai/data/tool-access-modes.json"


def test_shipped_tool_access_table_is_what_the_java_sources_declare_right_now():
    table = tool_access_modes.scan()
    assert len(table) >= 400  # 阳性对照: 真的扫到了工具树
    assert table["approval_action_execute"]["mode"] == "WRITE" and table["approval_pending_query"]["mode"] == "READ"
    shipped = EXPORT.read_text(encoding="utf-8").replace("\r\n", "\n")
    assert shipped == tool_access_modes.export_text(table), (
        "tool-access-modes.json 过期: 运行 python scripts/finetune/tool_access_modes.py --write")
    assert _TOOL_ACCESS_MODES == {name: row["mode"] for name, row in table.items()}  # 运行时读到的就是这份


def test_every_catalog_intent_with_a_tool_is_judged_like_its_tool_declares():
    catalog = json.loads(CATALOG.read_text(encoding="utf-8"))["canonical_intents"]
    perms = migrated_permissions()
    with_tool = [r for r in catalog if r.get("tool_name")]
    assert len(with_tool) >= 250
    unknown, tool_write_python_read, tool_read_python_write = [], [], []
    for row in with_tool:
        code, mode = row["intent_code"], _TOOL_ACCESS_MODES.get(row["tool_name"])
        # 目录快照不含敏感级别列; 按 LOW 比, 差异只可能来自工具声明 / 权限码
        python_write = _is_write_row(dict(row, sensitivity_level="LOW", required_permission=perms.get(code)))
        if mode is None:
            unknown.append((code, row["tool_name"]))
        elif mode != "READ" and not python_write:
            tool_write_python_read.append(code)
        elif mode == "READ" and python_write:
            tool_read_python_write.append(code)
    writes = sum(1 for r in with_tool if _TOOL_ACCESS_MODES.get(r["tool_name"]) == "WRITE")
    print("[tool-access-parity] intents_with_tool=%d tool_write=%d unknown=%d" % (len(with_tool), writes, len(unknown)))
    assert writes >= 90  # 阳性对照: 写的那一半真的在比
    assert unknown == []
    assert tool_write_python_read == []
    assert tool_read_python_write == []
