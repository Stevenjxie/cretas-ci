"""Regression coverage at the analysis boundaries, including local 27B excerpts."""
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from common import llm_router
from smartbi.services import cross_sheet_aggregator as sheets
from smartbi.services.insights import llm_client
from smartbi.services.insights.plain_analysis import commentary

COST = """批次 - 产品

成本: ¥11157.68
原料 96.13% | 人工 2.66% | 设备 0.90%

其他费用: ¥35.00
产量: 688.00kg | """
FACTS = """产品表：销售收入 939.00，毛利率 36.2%。
产品毛利率：五香豆干 44.9%，黄油鸡 28.0%。"""


def reply(text):
    return AsyncMock(return_value={"choices": [{"message": {"content": text}}]})


@pytest.mark.asyncio
async def test_question_cannot_supply_batch(monkeypatch):
    monkeypatch.setattr(llm_client, "call_chain", reply("请确认来源。"))
    assert await llm_client.generate_text_analysis(COST) == "请确认来源。"


@pytest.mark.asyncio
async def test_cost_details_and_explanation(monkeypatch):
    raw = ("本批次成本结构高度依赖原料，原料占比高达96.00%，是成本控制的核心。"
           "依据数据显示，原料成本占据绝对主导地位，而人工与设备成本占比极低，分别为3.00%和1.00%。"
           "这意味着该产品的成本波动主要受原料价格及用量影响，而非生产效率或折旧。"
           "建议核对BOM（物料清单）中的标准用量。"
           "原料占比为96.13%，建议核查投料量。人工占比为96.13%，错误归因。")
    monkeypatch.setattr(llm_client, "call_chain", reply(raw))
    text = await llm_client.generate_text_analysis(COST, batch_cost=True)
    assert text.startswith("本批次总成本为 11,157.68 元")
    assert "其他费用 35.00 元" in text and "原料占 96.13%" in text
    assert "成本波动" in text and "核查投料量" in text
    assert "核对物料清单中的标准用量" in text
    assert "错误归因" not in text and "96.00%" not in text


@pytest.mark.asyncio
async def test_imprecise_share(monkeypatch):
    monkeypatch.setattr(llm_client, "call_chain", reply(""))
    text = await llm_client.generate_text_analysis(COST.replace("96.13", "96.00"), batch_cost=True)
    assert "约 96.00%" in text


@pytest.mark.parametrize("subject", ["五香豆干毛利率为44.9%", "黄油鸡（28.0%）", "产品表毛利率36.2%"])
def test_quoted_explanation(subject):
    text = subject + "，建议复核定价。"
    assert commentary(text, FACTS) == text


@pytest.mark.parametrize("bad", [
    "黄油鸡毛利率为44.9%", "五香豆干（28.0%）", "黄油鸡毛利率28.1%",
    "黄油鸡毛利率为三成", "黄油鸡毛利率居首", "黄油鸡毛利率最高", "五香豆干毛利率最低", "黄油鸡高于五香豆干",
    "黄油鸡毛利率为28.0%，排名第一", "两表合计收入939.00", "月表毛利率36.2%",
    "黄油鸡销售收入28.0%", "黄油鸡和五香豆干毛利率44.9%", "其他黄油鸡毛利率28.0%",
])
def test_unverified_claims(bad):
    assert commentary(bad + "。建议复核定价。", FACTS) == "建议复核定价。"


@pytest.mark.asyncio
async def test_combined_explanation_and_chart_values(monkeypatch):
    raw = ("期间费用高达427.00万元，接近毛利的一半，是主要利润扣减项。"
           "产品层面，整体毛利率36.2%，略高于月度综合毛利率，表明产品本身盈利结构尚可。"
           "建议优先核查期间费用明细，识别可压缩项；"
           "黄油鸡毛利率28.0%，建议核实原料成本。")
    monkeypatch.setattr(llm_router, "call_chain", reply(raw))
    agg = sheets.CrossSheetAggregator()
    agg.settings = SimpleNamespace(llm_api_key="offline")
    agg._fetch_sheet_data = AsyncMock(side_effect=[
        [{"cost": 1573.8, "revenue": 2391.8, "gross_profit": 818}],
        [{"cost": 72, "revenue": 100, "gross_profit": 28, "product": "黄油鸡"}],
    ])
    result = await agg.aggregate([1, 2], ["月表", "产品表"], can_view_prices=True)
    text = result["aiSummary"]
    assert "核查期间费用" in text and "核实原料成本" in text and "427.00" not in text
    charts = {c["chartType"]: c["config"] for c in result["charts"]}
    kpis = [row["kpis"] for row in result["kpiComparison"]]
    bars = charts["bar"]["series"]
    assert len(bars) == 3
    for series in bars:
        assert series["data"] == [k[series["name"]] for k in kpis]
    radar = charts["radar"]
    keys = [i["name"] for i in radar["radar"]["indicator"]]
    assert keys == [s["name"] for s in bars]
    assert [row["value"] for row in radar["series"][0]["data"]] == [[k[key] for key in keys] for k in kpis]


@pytest.mark.asyncio
async def test_general_analysis_separates_identical_paste_and_batch(monkeypatch):
    from smartbi.api import chat
    from services.insights import llm_client as route_client

    web = SimpleNamespace(headers={}, state=SimpleNamespace(factory_id="TEST", user_id=42, role="factory_super_admin"))
    monkeypatch.setattr(route_client, "call_chain", reply("建议复核原料消耗。"))
    keys = []
    monkeypatch.setattr(chat, "_chat_cache_get", lambda key: keys.append(key))
    for marker in (False, True):
        request = chat.GeneralAnalysisRequest(query=COST, batch_cost=marker, allow_tenant_data_fallback=False)
        result = await chat._general_analysis(request, web, "zh-CN", "TEST", None, {}, source=(None, None))
        assert "建议复核原料消耗" in result.answer
        assert result.answer.startswith("本批次总成本") == bool(marker)
    assert len(set(keys)) == 2
