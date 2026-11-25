"""Round 9: overview column classes, one overview for JSON and SSE, restricted projection."""
import json
import re
from unittest.mock import AsyncMock

import pandas as pd
import pytest

from smartbi.services.upload_overview import overview_upload_text
from tests import test_weimei_retest_r4 as wire

BATCH = [
    {"日期": f"2026-10-0{i}", "批次编号": 20261000 + i, "工号": 1000 + i, "年份": 2026, "温度": 80.5 + i,
     "合格率": 0.9 + i / 100, "单价": 3.2, "期末库存": 40 + i, "产量kg": 5 + i}
    for i in (1, 2, 3)
]


def _fields(rows, meta=None):
    meta = meta or {}
    return [(n, *meta.get(n, (isinstance(rows[0][n], (int, float)), False, n == "日期"))) for n in rows[0]]


def _line(text, label):
    return next((line for line in text.splitlines() if line.startswith(f"- {label}")), None)


def test_overview_lists_sums_only_for_additive_quantities():
    text = overview_upload_text(pd.DataFrame(BATCH), None, "zh-CN")
    assert "产量kg：合计 21" in text
    for name in ("批次编号", "工号", "年份"):
        assert _line(text, name) is None, name
    for name in ("温度", "合格率", "单价", "期末库存"):
        line = _line(text, name)
        assert line is not None and "合计" not in line and "最小" in line and "最大" in line, name
    assert "日期范围（日期）：2026-10-01 至 2026-10-03" in text
    # Business quantity first: the five slots are not used up by the ranges.
    assert text.index("产量kg") < text.index("温度")


def test_overview_leaves_total_rows_out_and_says_so():
    rows = [{"产品": "甲", "产量kg": 5}, {"产品": "乙", "产量kg": 7}, {"产品": "合计", "产量kg": 12}]
    text = overview_upload_text(pd.DataFrame(rows), None, "zh-CN")
    assert "产量kg：合计 12 kg" in text and "合计 24" not in text and "1 行是合计/小计行" in text
    assert "数据表共 3 行" in text


@pytest.mark.parametrize("locale", ["en-US", "it-IT"])
def test_overview_class_rules_hold_in_every_language(locale):
    text = overview_upload_text(pd.DataFrame(BATCH), None, locale)
    assert _line(text, "批次编号") is None and _line(text, "工号") is None
    assert "total" not in _line(text, "温度") and "totale" not in _line(text, "温度")


async def _route(monkeypatch, question, rows, plan, *, granted, stream, meta=None, upload=71):
    from fastapi import FastAPI
    from httpx import ASGITransport, AsyncClient

    from auth_middleware import JWTAuthMiddleware
    from tests.analysis_cache_fixtures import MemoryCache, text_with_stop
    from tests.test_chart_insight_answer_cache import SECRET, headers

    cm = wire.chat_mod
    seen = []
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)

    async def grant(_):
        return granted

    async def pool():
        return wire._Pool(wire.FakeConn({upload: (rows, _fields(rows, meta))}, wire.WEIMEI))

    async def call(self, prompt, system="", **kwargs):
        seen.append(prompt)
        return json.dumps(plan, ensure_ascii=False)

    monkeypatch.setattr(cm, "can_view_insight_prices", grant)
    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr(cm.InsightGenerator, "_call_llm", call)
    monkeypatch.setattr(cm, "text_with_finish_reason", text_with_stop)
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    monkeypatch.setattr("tests.test_weimei_retest_r4.FACTORY", "F006")
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(cm.router, prefix="/api/chat")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        path = "/api/chat/general-analysis" + ("-stream" if stream else "")
        response = await client.post(path, json={"query": question, "sheet_id": str(upload)},
                                     headers=headers("F006", stream=stream))
    if stream:
        done = dict(wire._parse_sse(response.text))["done"]
        return done["answer"], seen, response.text
    return response.json()["answer"], seen, response.text


async def test_json_and_sse_overview_are_the_same_text_with_registered_dimensions(monkeypatch):
    dims = {"批次编号": (False, True, False), "工号": (False, True, False), "年份": (False, True, False)}
    answers = []
    for stream in (False, True):
        answer, _, _ = await _route(monkeypatch, "介绍一下这张表", BATCH, {"intent": "overview"},
                                    granted=True, stream=stream, meta=dims)
        answers.append(answer)
    assert answers[0] == answers[1]
    assert "产量kg：合计 21" in answers[0] and _line(answers[0], "批次编号") is None
    assert _line(answers[0], "工号") is None


# ---- restricted caller (no price access): the projection keeps the readable business data ----
RESTRICTED = [
    {"日期": f"2026-10-0{i}", "产品": product, "产量": qty, "金额": 99000 + i, "单价": 77, "备注": "单价88元"}
    for i, (product, qty) in enumerate([("B01", 10), ("500g", "1,200"), ("鸡胸10元装", 30), ("A02", "40")], 1)
]
LEAK = ("99001", "99002", "99003", "99004", "99,00", "单价", "金额", "88元", "77")


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
async def test_restricted_overview_keeps_rows_and_readable_numbers_and_says_what_was_left_out(monkeypatch, stream):
    answer, seen, raw = await _route(monkeypatch, "介绍一下这张表", RESTRICTED, {"intent": "overview"},
                                     granted=False, stream=stream)
    assert "数据表共 4 行" in answer
    # "1,200" and "40" are readable numbers: the total covers all four cells.
    assert "产量：合计 1,280" in answer and "日期范围（日期）：2026-10-01 至 2026-10-04" in answer
    # The product cell carrying "10元" was removed for permission; the text says so and does not
    # report it as a missing value.
    assert "1 格因权限未计入（产品）" in answer and "各列均无缺失值" in answer
    for leak in LEAK:
        assert leak not in answer, leak
        assert all(leak not in prompt for prompt in seen), leak
    assert not re.search(r"99\d{3}", raw)


async def test_restricted_total_counts_every_readable_cell(monkeypatch):
    """No amount-bearing cell: the total of the restricted caller equals the full-table total."""
    rows = [{"产品": "B01", "产量": 10, "金额": 5}, {"产品": "A02", "产量": "1,200", "金额": 6},
            {"产品": "C03", "产量": "40", "金额": 7}, {"产品": "D04", "产量": None, "金额": 8}]
    answer, _, _ = await _route(monkeypatch, "介绍一下这张表", rows, {"intent": "overview"}, granted=False,
                                stream=False)
    assert "数据表共 4 行" in answer
    assert "产量：合计 1,250" in answer
    assert "缺失行数：产量 1" in answer
    assert "金额" not in answer


@pytest.mark.parametrize("cell", ["单价88元", "88元", "金额 99001"], ids=["price-label", "currency", "labelled-amount"])
async def test_restricted_projection_never_passes_an_amount_cell(monkeypatch, cell):
    from smartbi.api.chat import _restricted_upload_frame

    frame = pd.DataFrame([{"产品": cell, "产量": 10, "备注": "金额 99001", "金额": 99001},
                          {"产品": "B01", "产量": cell, "备注": "x", "金额": 5}])
    projected = _restricted_upload_frame(frame)
    assert list(projected.columns) == ["产品", "产量"] and len(projected) == 2
    assert projected.loc[0, "产品"] != cell and pd.isna(projected.loc[0, "产品"])
    assert pd.isna(projected.loc[1, "产量"])
    assert projected.attrs["restricted_cells"] == {"产品": 1, "产量": 1}
    assert "99001" not in projected.to_json(force_ascii=False)
    # Readable business data stays.
    assert projected.loc[1, "产品"] == "B01" and projected.loc[0, "产量"] == 10
