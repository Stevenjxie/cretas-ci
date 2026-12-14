"""Exercise the two non-streaming model boundaries with fixed offline replies."""
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from common import llm_router
from smartbi.services import cross_sheet_aggregator as sheets
from smartbi.services.insights import llm_client

pytestmark = pytest.mark.asyncio

BATCH = """- 总成本: ¥0
【批次信息】
测试批 - 成品
【成本汇总】
总成本: ¥11,157.68
• 原料: 96.1% | 人工: 2.7% | 设备: 0.9%
单位成本: ¥16.22/kg
"""
ROWS = [
    [{"product": "甲", "revenue": 100, "gross_profit": 20, "gross_margin_rate": .2},
     {"product": "甲", "revenue": 300, "gross_profit": 120, "gross_margin_rate": .4},
     {"product": "乙", "revenue": 100, "gross_profit": 30, "gross_margin_rate": .3}],
    [{"收入": 500, "毛利": 170, "毛利率": .34}],
]


def stub(monkeypatch, output):
    call = AsyncMock(return_value={"choices": [{"message": {"content": output}}]})
    monkeypatch.setattr(llm_client, "call_chain", call)
    monkeypatch.setattr(llm_router, "call_chain", call)
    return call


async def cross(monkeypatch, output, key="offline"):
    call = stub(monkeypatch, output)
    agg = sheets.CrossSheetAggregator()
    agg.settings = SimpleNamespace(llm_api_key=key)
    agg._fetch_sheet_data = AsyncMock(side_effect=ROWS)
    result = await agg.aggregate([1, 2], ["产品表", "月表"], can_view_prices=True)
    assert result["success"]
    if key:
        call.assert_awaited_once()
        return result, call.await_args.args[1]["messages"][1]["content"]
    call.assert_not_awaited()
    return result, ""


async def test_conclusion(monkeypatch):
    call = stub(monkeypatch, "您好。作为您的资深分析师，我已仔细审阅。\n请核对原料消耗。")
    text = await llm_client.generate_text_analysis(BATCH, batch_cost=True)
    assert text.startswith("本批次总成本") and "11,157.68" in text and "16.22" in text
    assert "您好" not in text and "资深分析师" not in text and "核对原料" in text
    assert "结论" in str(call.await_args)


async def test_unrelated_text_keeps_identifiers(monkeypatch):
    body = "请核对 product-42 的 BOM。"
    stub(monkeypatch, body)
    assert await llm_client.generate_text_analysis("请分析本期报表。") == body


async def test_format(monkeypatch):
    stub(monkeypatch, "### **核对领料记录**\n---\n* *建议查看 `BOM`。")
    text = await llm_client.generate_text_analysis(BATCH, batch_cost=True)
    assert "核对领料记录" in text and "物料清单" in text
    assert not any(c in text for c in ("#", "*", "---", "`"))


async def test_margin(monkeypatch):
    result, prompt = await cross(monkeypatch, "甲毛利率41.0%，排名第一。甲毛利率30.0%，乙排名第一。")
    text = result["aiSummary"]
    assert "41.0%" not in text and "乙排名第一" not in text
    for s in (prompt, text):
        assert "甲" in s and "35.0%" in s and "30.0%" in s and "34.0%" in s
        assert "gross_margin_rate" not in s
    assert "gross_margin_rate" not in result["kpiComparison"][0]["kpis"]


async def test_camel_case_and_overlap(monkeypatch):
    monkeypatch.setitem(globals(), "ROWS", [
        [{"revenue": 2391.8, "grossProfit": 818, "grossMarginRate": 4.1}],
        [{"revenue": 939, "grossProfit": 339.5, "grossMarginRate": 2.91}],
    ])
    result, prompt = await cross(monkeypatch, "高管摘要\n收入占100%。\n修正分析\n毛利率41.0%。")
    assert "高管摘要" not in result["aiSummary"]
    for s in (prompt, result["aiSummary"]):
        assert "34.2%" in s and "36.2%" in s and "41.0%" not in s
    assert "grossMarginRate" not in str(result) and "grossProfit" not in str(result)
    assert all("贡献" not in chart["title"] and "占比" not in chart["title"] for chart in result["charts"])


@pytest.mark.parametrize("key", ["offline", ""])
async def test_separate(monkeypatch, key):
    result, _ = await cross(monkeypatch, "两表合计收入1,000元。", key)
    text = result["aiSummary"]
    assert "不相加" in text and "1,000" not in text
    assert "产品表" in text and "月表" in text


async def test_fields(monkeypatch):
    result, _ = await cross(monkeypatch, "### 为什么？不，让我们重新计算。\n**建议核对`gross_margin_rate`口径。**")
    text = result["aiSummary"]
    assert "建议核对毛利率口径" in text
    assert not any(c in text for c in ("#", "*", "`", "gross_margin_rate", "？", "重新计算"))


async def test_batch_percent(monkeypatch):
    stub(monkeypatch, "人工占比为96.1%。设备占比为８１％。")
    text = await llm_client.generate_text_analysis(BATCH, batch_cost=True)
    assert "人工占比为96.1%" not in text and "８１" not in text
    assert "11,157.68" in text


@pytest.mark.parametrize("quantity, expected", [("688.00", "16.22"), ("0", None)])
async def test_java_basic_batch(monkeypatch, quantity, expected):
    call = stub(monkeypatch, "您好！汇总成本为零。原料占比为99%。")
    text = await llm_client.generate_text_analysis(
        "- 总成本: ¥0\n批次 - 产品\n\n成本: ¥11157.68\n"
        f"原料 96.00% | 人工 3.00% | 设备 1.00%\n\n产量: {quantity}kg | 良品率: 98%", batch_cost=True
    )
    assert text.startswith("本批次总成本为 11,157.68 元")
    assert "96.00%" in text and "99%" not in text and "为零" not in text
    if expected:
        assert expected in text and expected in str(call.await_args)
    else:
        assert "每公斤" not in text
