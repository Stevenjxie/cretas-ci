"""Regression coverage at the analysis boundaries, including local 27B excerpts."""
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from common import llm_router
from smartbi.services import cross_sheet_aggregator as sheets
from smartbi.services.insights import llm_client
from smartbi.services.insights.plain_analysis import batch_conclusion, commentary

COST = """批次 - 产品

成本: ¥11157.68
原料 96.13% | 人工 2.66% | 设备 0.90%

其他费用: ¥35.00
产量: 688.00kg | """
FACTS = """产品表：销售收入 939.00，毛利率 36.2%。
产品毛利率：五香豆干 44.9%，黄油鸡 28.0%。"""


def reply(text):
    return AsyncMock(return_value={"choices": [{"message": {"content": text}}]})


def test_unmarked_cost_block_is_not_a_system_conclusion():
    assert batch_conclusion(COST) == ""


@pytest.mark.parametrize("marker", ["true", "yes", 1])
def test_batch_marker_requires_json_boolean(marker):
    from pydantic import ValidationError
    from smartbi.api.chat import GeneralAnalysisRequest

    with pytest.raises(ValidationError, match="batch_cost"):
        GeneralAnalysisRequest(query=COST, batch_cost=marker, allow_tenant_data_fallback=False)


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
    "预计节省三亿", "损失几万", "多花数千", "成本翻倍", "损耗过半", "节省三w", "少付两k",
    "可节省约两万", "损失三千块", "多花了两千多", "节约两万多", "损失三千余",
    "多花五百", "少付八块", "黄油鸡毛利率28.0%，预计可节省两万",
    "预计出货两万件", "库存三千箱", "新增五百人", "原料切成五块",
    "黄油鸡毛利率为44.9%", "五香豆干（28.0%）", "黄油鸡毛利率28.1%",
    "黄油鸡毛利率为三成", "黄油鸡毛利率居首", "黄油鸡毛利率最高", "五香豆干毛利率最低", "黄油鸡高于五香豆干",
    "黄油鸡毛利率为28.0%，排名第一", "两表合计收入939.00", "月表毛利率36.2%",
    "黄油鸡销售收入28.0%", "黄油鸡和五香豆干毛利率44.9%", "其他黄油鸡毛利率28.0%",
])
def test_unverified_claims(bad):
    assert commentary(bad + "。建议复核定价。", FACTS) == "建议复核定价。"


@pytest.mark.parametrize("claim", ["成本翻倍", "损耗过半"])
def test_relative_claims_rejected_even_when_quoted(claim):
    assert commentary(claim + "，建议复核。", claim + "。") == ""


@pytest.mark.parametrize("amount", [
    "两万", "三千", "五百", "八块", "三千块", "两万元", "20,000.00 元", "三亿", "几 万", "数千", "三 W", "两K",
])
def test_amount_requires_exact_opening_fact(amount):
    fact = f"原料成本为{amount}"
    text = fact + "，建议核对采购单。"
    assert commentary(text, fact + "。") == text
    assert commentary(text.replace("原料", "人工"), fact + "。") == ""
    assert commentary("建议复核，" + fact + "。", fact + "。") == ""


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
    versions = []
    make_key = chat._make_chat_cache_key

    def record_version(*args, **kwargs):
        versions.append(kwargs["text_version"])
        return make_key(*args, **kwargs)

    monkeypatch.setattr(chat, "_make_chat_cache_key", record_version)
    monkeypatch.setattr(chat, "_chat_cache_get", lambda key: keys.append(key))
    for marker in (False, True):
        request = chat.GeneralAnalysisRequest(query=COST, batch_cost=marker, allow_tenant_data_fallback=False)
        result = await chat._general_analysis(request, web, "zh-CN", "TEST", None, {}, source=(None, None))
        assert "建议复核原料消耗" in result.answer
        assert result.answer.startswith("本批次总成本") == bool(marker)
        if marker:
            assert result.answer.startswith(
                "本批次总成本为 11,157.68 元，按产量 688.00 公斤计算，每公斤成本为 16.22 元。"
            )
    assert len(set(keys)) == 2
    assert versions == ["chat-general-text-v4", "chat-general-text-v5"]


# Canada local 27B, 5243+5244 v3 replay. Only the standalone advice survived.
CROSS_RAW = """整体经营盈利状况良好，2025月度净利润为391.00万元，毛利率为34.2%。

依据系统数据，2025月度经营表中销售收入为2,391.80万元，成本为1,573.80万元，毛利为818.00万元，期间费用为427.00万元，产出数量为519.90。

在产品毛利表中，销售收入为939.00万元，成本为131.90万元，毛利为339.50万元，销售量为287,500.00，原料成本为467.60万元，毛利率为36.2%。

产品毛利率表中，酱鸭翅毛利率为39.0%，卤猪蹄毛利率为31.0%，酱牛肉毛利率为36.0%，卤鸭脖毛利率为42.0%，黄油鸡毛利率为28.0%，卤鸡爪毛利率为37.0%，五香豆干毛利率为44.9%，卤鸭掌毛利率为33.0%。

建议核对各表数据口径是否一致，特别是产品毛利表中的原料成本与整体成本之间的对应关系，以及各产品毛利率与整体毛利率的差异原因。"""
CROSS_V4 = """某单品毛利率显著低于整体平均水平，可能源于该品类原料价格波动或配方损耗率偏高。
建议核对低毛利产品的原料采购单价与标准成本差异明细。
建议核查该单品的生产损耗记录及废品处理台账。
期间费用占收入比重较高，可能反映销售推广投入激增或固定分摊基数不足。
建议核对销售费用中推广费与渠道佣金的支付凭证。
建议核查管理费用中折旧摊销与人工成本的归集逻辑。"""
CROSS_FACTS = """2025月度经营：成本 1,573.80，销售收入 2,391.80，净利润 391.00，毛利 818.00，产出数量 519.90，期间费用(万元) 427.00，毛利率 34.2%。
产品毛利：成本 131.90，销售收入 939.00，毛利 339.50，销售量 287,500.00，原料成本(万元) 467.60，毛利率 36.2%。
产品毛利率：酱鸭翅 39.0%，卤猪蹄 31.0%，酱牛肉 36.0%，卤鸭脖 42.0%，黄油鸡 28.0%，卤鸡爪 37.0%，五香豆干 44.9%，卤鸭掌 33.0%。
各表可能覆盖同一笔业务，按表分别列示，收入不相加。
毛利率按同一范围的毛利合计除以收入合计计算。"""


@pytest.mark.asyncio
@pytest.mark.parametrize("raw, expected", [
    (CROSS_RAW, CROSS_RAW.splitlines()[-1]),
    (CROSS_V4, "\n".join(CROSS_V4.splitlines()[1:])),  # first sentence claims a comparison
])
async def test_cross_explanation_contract(monkeypatch, raw, expected):
    call = reply(raw)
    monkeypatch.setattr(llm_router, "call_chain", call)
    monkeypatch.setattr(sheets, "sheet_facts", lambda *args, **kwargs: (CROSS_FACTS, ["黄油鸡", "五香豆干"]))
    key = sheets.result_key
    versions = []

    def record(*args, **kwargs):
        versions.append(kwargs["prompt_version"])
        return key(*args, **kwargs)

    monkeypatch.setattr(sheets, "result_key", record)
    agg = sheets.CrossSheetAggregator()
    agg.settings = SimpleNamespace(llm_api_key="offline")
    agg._fetch_sheet_data = AsyncMock(side_effect=[[{"revenue": 100}], [{"revenue": 200}]])
    result = await agg.aggregate([5243, 5244], ["2025月度经营", "产品毛利"], can_view_prices=True)
    assert result["aiSummary"] == CROSS_FACTS + "\n\n" + expected
    system, user = call.await_args.args[1]["messages"]
    assert "禁止输出数字" in system["content"]
    assert "原因和建议分别成句" in user["content"]
    assert user["content"].endswith(CROSS_FACTS)
    assert versions == ["cross-sheet-summary-v5"]


@pytest.mark.parametrize("bad", [
    "黄油鸡毛利率为44.9%。", "2025月度经营毛利率为36.2%。", "黄油鸡毛利率最高。",
    "两表销售收入合计为3330.80。", "两表收入可以相加。", "产品毛利毛利率为36.2%，黄油鸡为44.9%。",
])
def test_cross_mixed_claims(bad):
    advice = "建议核对各表数据口径是否一致。"
    assert commentary(bad + advice, CROSS_FACTS) == advice
