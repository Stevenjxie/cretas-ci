"""Replay the local 17-turn SSE recording. The recording is supplied outside Git."""
from __future__ import annotations

import json
import os
import re
from difflib import unified_diff
from pathlib import Path

import pytest

from tests.test_general_analysis_answer_grounding import fields
from tests.test_weimei_retest_r3b import FILM_FIELDS, FILM_PLAN, film_rows
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401


IDS = ("Q01", "Q02", "Q03", "Q04", "Q05", "Q06", "Q07", "Q08", "Q09", "Q10",
       "R04", "Q11", "R05", "C04", "C05A", "C05B", "R05N")
RULE_TURNS = {"Q07", "Q10", "R04", "Q11", "R05", "C04", "R05N"}
CHANGES = {
    "Q01": [("下季度内", "按实际安排")],
    "Q02": [("14 天内完成", "按实际安排完成"), ("下季度内优化", "按实际安排优化")],
    "Q03": [("，实施时长为 **14 天试点**", ""), ("，实施时长为 **下季度**", "")],
    "Q04": [("，实施时长：**14 天试点**", ""), ("，实施时长：**本月内**", "")],
    "Q05": [("，温湿度均在正常范围内，无异常", ""),
            ("，未超出合理范围", ""), ("，未见明显异常波动", ""),
            ("，实施时长 **14 天试点**", ""), ("，实施时长 **下季度**", "")],
    "Q06": [("，实施时长：**本月内**", ""), ("，实施时长：**下季度**", "")],
    "Q08": [("，**实施时长：14 天试点**", ""), ("，**实施时长：本月内**", "")],
    "Q09": [("实施 **14 天试点**", "试点由工厂按实际安排"), ("**本月内** 完成", "按实际安排 完成")],
    "C05A": [("在 **14 天内**", "按实际安排"), ("在 **本月内**", "按实际安排")],
    "C05B": [("客流量", "作业人数"), ("，**实施时长：14天试点**", ""), ("，**实施时长：本月内**", "")],
}


@pytest.fixture(scope="module")
def recording():
    path = os.environ.get("SMARTBI_ASK_REPLAY_JSONL")
    if not path:
        pytest.skip("local SSE recording is supplied by SMARTBI_ASK_REPLAY_JSONL")
    with Path(path).open(encoding="utf-8") as handle:
        events = [json.loads(line) for line in handle if line.strip()]
    questions = {r["id"]: r for r in events if r["kind"] == "question"}
    sources = {}
    for r in events:
        if r["kind"] == "source-page":
            headers, rows = r["data"]["headers"], r["data"]["data"]
            sources.setdefault(r["uploadId"], []).extend({name: row.get(name) for name in headers} for row in rows)
    assert set(questions) == set(IDS)
    assert {key: len(rows) for key, rows in sources.items()} == {5319: 27, 5334: 27, 5335: 5, 5337: 110}
    return questions, sources


def _fixture_source(turn, source, recorded_answer):
    upload = turn["uploadId"]
    if upload in source:
        rows = source[upload]
        schema = [(name, any(isinstance(row[name], (int, float)) for row in rows),
                   name in {"周", "日期", "产品编码", "结论", "当日说明"}, name in {"周", "日期"}) for name in rows[0]]
        if turn["id"] == "R05N":
            return rows, schema, [{"intent": "no_metric", "missing": "蓝莓喷雾备注"}]
        return rows, schema, None
    if upload == 5321:
        return film_rows(), FILM_FIELDS, [FILM_PLAN]
    if upload == 5320:
        rows = [{"日期": "2026-10-01", "机台": machine, "停机原因": reason,
                 "停机分钟": stop, "实际开机分钟": run}
                for machine, reason, stop, run in [("甲机", "传送带故障", 300, 720),
                                                    ("甲机", "伺服报警", 243, 670),
                                                    ("甲机", "其他", 441, 600), ("乙机", "换线", 37, 570)]]
    elif upload == 5336:
        rows = [{"日期": "2026-10-01", "醒发分钟": 567, "温度℃": 31, "湿度%": 13.8},
                {"日期": "2026-10-02", "醒发分钟": 53.35, "温度℃": 43.2, "湿度%": 99}]
    elif upload == 5338:
        detail = re.findall(r"\*\*(\d{4}-\d{2}-\d{2})\*\* 的 \*\*(.+?)\*\* 有 \*\*(\d+) 趟\*\*", recorded_answer)
        assert len(detail) == 2
        rows = [{"日期": date, "产品": product, "平均肉温": temp, "肉温超出3到5度趟次": int(count)}
                for (date, product, count), temp in zip(detail, (6.2, 8.3))]
    elif upload == 5339:
        group = re.search(r"在 \*\*(.+?) 车间\*\*", recorded_answer)
        assert group is not None
        rows = [{"车间": group[1], "面粉未写批号趟次": 55, "面粉kg": 7000},
                {"车间": "合成乙组", "面粉未写批号趟次": 35, "面粉kg": 6000},
                {"车间": "合成丙组", "面粉未写批号趟次": 30, "面粉kg": 5000}]
        return rows, fields(rows), [{"intent": "compute", "metrics": [
            {"name": "缺失趟次", "func": "sum", "col": "面粉未写批号趟次"}]}]
    else:
        pytest.fail(f"Missing source fixture: {upload}")
    return rows, fields(rows), None


@pytest.mark.parametrize("qid", IDS)
async def test_review_recorded_turn(monkeypatch, recording, qid):
    async def no_vectors(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_vectors)
    turns, sources = recording
    turn = turns[qid]
    previous = next(event["data"] for event in turn["events"] if event["event"] == "done")
    rows, metadata, plans = _fixture_source(turn, sources, previous["answer"])
    chunks = "".join(event["data"] for event in turn["events"] if event["event"] == "chunk")
    upload = turn["uploadId"]
    events, done, prompts, _ = await ask(monkeypatch, turn["query"], {upload: (rows, metadata)},
                                         sheet_id=str(upload), answer=chunks, plans=plans)
    assert done["success"] and not any(kind == "error" for kind, _ in events)
    expected = previous["answer"]
    for old, new in CHANGES.get(qid, ()):
        assert expected.count(old) == 1, (qid, old)
        expected = expected.replace(old, new, 1)
    if qid == "Q05":
        expected += "\n\n源表没有该指标的阈值，无法确认相关判定。"
    if qid == "Q09":
        # 已知限制：缺少原始分组源行，回放不能核实录文的 553 趟和 46.1%。
        assert upload not in sources
        assert "共有 **120 趟**" in done["answer"]
        assert "**553 趟**" in done["answer"] and "**46.1%**" in done["answer"], "缺原始源表，保留未核实录文"
    assert done["answer"] == expected, "".join(unified_diff(expected.splitlines(keepends=True),
                                                            done["answer"].splitlines(keepends=True)))
    if qid in RULE_TURNS:
        assert not prompts and done["source"] == previous["source"]
        if previous.get("charts"):
            assert done["charts"] == previous["charts"]
    else:
        assert len(prompts) == 1 and done["answer_corrected"]
    if qid == "Q02":
        axes = done["charts"][-1]["option"]["yAxis"]
        assert axes[0]["axisLabel"]["formatter"] == "{value}万kg" and axes[1]["name"] == "%"
    if qid == "Q04":
        assert {series["name"] for chart in done["charts"] for series in chart["option"]["series"]} == {"停机分钟"}
