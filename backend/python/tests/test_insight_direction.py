"""B760: F006 whole-sheet regression, including the live mixed sentence."""
import json
from types import SimpleNamespace

import pandas as pd
import pytest

from common.llm_router import _finish_reason_observer
from smartbi.services.insights import generator as gen
from smartbi.services.insights.direction import CheckedStream, Directions


def sheet():
    return [{"期间费用(万元)": 40+i, "time_period": f"2025-{i+1:02}",
             "revenue": 200+10*i, "cost": 120+6*i, "gross_profit": 80+4*i,
             "gross_margin_rate": 0.4, "net_profit": 40+3*i, "output_quantity": 40+2*i}
            for i in range(12)]


@pytest.mark.asyncio
@pytest.mark.parametrize("stream", [True, False])
async def test_direction_before_delivery(monkeypatch, stream):
    prompts = []
    sample = "2025年营收增55%但费用增27.5%，净利率从20%降至23.5%，规模效应显著。"
    response = json.dumps({
        "executive_summary": sample,
        "risk_alerts": [{"description": "毛利率下降。未知指标下降。"}],
        "insights": [{"text": "净利率上升。营收增 55%。净利率下降", "type": "trend"}],
    }, ensure_ascii=False)

    async def fake(prompt, *args, **kwargs):
        prompts.append(prompt)
        _finish_reason_observer.get()("stop")
        return response

    async def chunks(prompt, *args, completion, **kwargs):
        prompts.append(prompt)
        for char in response:
            yield char
        completion.completed = True

    async def empty(*args, **kwargs):
        return ""

    monkeypatch.setattr(gen.llm, "call_llm", fake)
    monkeypatch.setattr(gen.llm, "call_llm_stream", chunks)
    monkeypatch.setattr(gen.sc, "get_food_kb_context_with_timeout", empty)
    service = gen.InsightGenerator()
    service.settings = SimpleNamespace(llm_api_key="offline", llm_insight_model="offline")
    if stream:
        events = [e async for e in service.generate_insights_stream(sheet())]
        assert events[-1]["event"] == "done"
        result = json.loads(events[-1]["data"])
        pieces = [e["data"] for e in events if e["event"] == "chunk"]
        assert len(pieces) > 1
        raw = json.loads("".join(pieces))
        assert "降至" not in raw["executive_summary"]
        assert "营收增55%" in raw["executive_summary"]
        assert "下降" not in raw["insights"][0]["text"]
        assert raw["risk_alerts"][0]["description"] == "未知指标下降。"
    else:
        result = await service.generate_insights(sheet())
    assert result["method"] == "llm"
    meta, item = result["insights"]
    assert "降至" not in str(meta)
    assert "营收增55%" in meta["text"]
    assert meta["risk_alerts"][0]["description"] == "未知指标下降。"
    assert item["text"] == "净利率上升。营收增 55%。"
    assert "净利率：首尾上升" in prompts[0]
    assert "毛利率：首尾持平，环比持平" in prompts[0]


@pytest.mark.parametrize("word", [
    "上升", "增长", "增加", "提高", "改善", "升至", "走高", "攀升", "反弹", "回升", "上行", "翻倍", "扩大",
])
def test_up(word):
    directions = Directions(pd.DataFrame({"产量": [2, 1], "客流": [1, 2]}))
    assert directions.clean(f"产量{word}。客流{word}。") == f"客流{word}。"


@pytest.mark.parametrize("word", [
    "下降", "减少", "降低", "下滑", "恶化", "降至", "走低", "下行", "缩水", "萎缩", "腰斩", "收窄",
])
def test_down(word):
    directions = Directions(pd.DataFrame({"产量": [2, 1], "客流": [1, 2]}))
    assert directions.clean(f"产量{word}。客流{word}。") == f"产量{word}。"


@pytest.mark.parametrize("good,bad", [("改善", "恶化"), ("走强", "走弱")])
@pytest.mark.parametrize("metric", ["成本", "费用", "亏损", "期间费用(万元)"])
def test_lower_is_better(metric, good, bad):
    facts = Directions(pd.DataFrame({metric: [120, 100]}))
    text = f"{metric}{good}。{metric}下降。"
    assert facts.clean(text + f"{metric}{bad}。{metric}上升。") == text


@pytest.mark.parametrize("metric", ["营收", "利润", "毛利", "净利率", "毛利率"])
def test_higher_is_better(metric):
    facts = Directions(pd.DataFrame({metric: [20, 23.5]}))
    text = f"{metric}改善。{metric}走强。"
    assert facts.clean(text + f"{metric}恶化。{metric}走弱。") == text


def test_unknown_polarity_keeps_sentiment_but_checks_value():
    facts = Directions(pd.DataFrame({"库存": [120, 100]}))
    text = "库存改善。库存恶化。库存走强。库存走弱。"
    assert facts.clean(text + "库存反弹。") == text


@pytest.mark.parametrize("metric", ["利润", "profit", "net_profit", "亏损", "成本"])
def test_magnitude(metric):
    start, end = (120, 100) if metric == "成本" else (-50, -20)
    label = "成本" if metric == "成本" else "亏损"
    facts = Directions(pd.DataFrame({"月份": [1, 2, 3], metric: [start, end, end]}))
    assert facts.clean(f"{label}收窄。{label}扩大。") == f"{label}收窄。"
    assert facts.clean(f"{label}环比收窄。") == ""
    reverse = Directions(pd.DataFrame({metric: [end, start]}))
    assert reverse.clean(f"{label}收窄。{label}扩大。") == f"{label}扩大。"


def test_profit_value_and_loss_magnitude_are_opposite():
    facts = Directions(pd.DataFrame({"利润": [-50, -20]}))
    text = "利润回升。利润改善。亏损收窄。亏损改善。"
    assert facts.clean(text + "利润走低。亏损扩大。亏损恶化。") == text


def test_explicit_loss_overrides_profit_inference():
    facts = Directions(pd.DataFrame({"利润": [-50, -20], "亏损": [10, 30]}))
    assert facts.clean("亏损扩大。亏损收窄。利润回升。") == "亏损扩大。利润回升。"


def test_rate_and_latest_in_time_order():
    facts = Directions(pd.DataFrame({
        "月份": ["2025-03", "2025-01", "2025-02"],
        "合格率": ["90%", "70%", "98%"], "销量": [0, 0, 2],
    }))
    assert "合格率：首尾上升，环比下降" in facts.prompt()
    assert facts.clean("合格率下降。合格率环比上升。合格率持平。") == ""
    text = "合格率上升。合格率环比下降。销量持平。销量较上月减少。"
    assert facts.clean(text) == text
    assert facts.clean("销量上升。销量下降。") == ""


def test_repeated_periods_and_explicit_rates():
    facts = Directions(pd.DataFrame({
        "月份": [1, 1, 2], "毛利率": [0.3, 0.3, 0.4], "营收": [50, 50, 80],
        "毛利": [40, 40, 10], "净利润": [20, 20, 35],
    }))
    assert facts.facts["毛利率"] == ("上升", "上升")
    assert facts.facts["营收"] == ("下降", "下降")
    assert facts.facts["净利率"] == ("上升", "上升")


def test_uncertain_and_escaped_chunks():
    facts = Directions(pd.DataFrame({"营收": [0, 120], "净利润": [1, 2]}))
    text = "净利率下降。营收增长率下降。营收未下降。能耗下滑。营收环比下降。"
    assert facts.clean(text) == text
    stream = CheckedStream(facts)
    payload = json.dumps({"text": '营收下降。营收增长。"测试"'})
    output = "".join(stream.push(c) for c in payload) + stream.flush()
    assert json.loads(output) == {"text": '营收增长。"测试"'}
    assert stream.push("营收下") == ""
    assert stream.push("降。营收上升。") == "营收上升。"


def test_denominator_is_not_the_subject():
    facts = Directions(pd.DataFrame(sheet()))
    good = "费用率（费用/营收）从20%[按营业额]降至16.5%[按营业额]。"
    assert facts.clean(good) == good
    assert facts.clean("毛利率从40%[按营业额]提高到45%。") == ""
    assert facts.clean("净利率从20%至23.5%，呈下降趋势。") == "净利率从20%至23.5%。"
    assert facts.clean("营收上升，能耗下降。") == "营收上升，能耗下降。"
