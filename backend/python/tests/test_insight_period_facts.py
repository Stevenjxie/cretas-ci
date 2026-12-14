"""洞察提示词里要写明数据盖哪段时间 (FABLE-AI-RECURRING-1214 第 4 项: AI 洞察文字把不同期间混在一起)。

2026-12-13 线上 (INSIGHTS-STREAM-LIVE-1213-r2): 源表 60 行, 2026-10-01 至 2026-11-29, 合计 148,500。页面写
「10月总销售额148,500元」「10月29日达到3,950元」; 10 月实际 54,250, 3,950 在 11-29。数字都对, 期间贴错。
原因: 给模型的事实只列前 20 个日期 (全是 10 月) 加整张表的总计, 没有起止日期, 也没有各月小计。
"""
import json
from types import SimpleNamespace

import pandas as pd
import pytest

from smartbi.services.insights import data_summarizer as ds
from smartbi.services.insights import generator as generator_module


def live_sheet():
    """与线上那张源表同形: 日期是字符串, 每天 +50。"""
    days = pd.date_range("2026-10-01", "2026-11-29", freq="D")
    return [{"日期": d.strftime("%Y-%m-%d"), "销售额": 1000 + 50 * i} for i, d in enumerate(days)]


def test_sheet_matches_the_live_evidence():
    df = pd.DataFrame(live_sheet())
    october = df[df["日期"].str.startswith("2026-10")]["销售额"].sum()
    assert (len(df), df["销售额"].sum(), october, df["销售额"].iloc[-1]) == (60, 148500, 54250, 3950)


@pytest.mark.asyncio
async def test_stream_prompt_states_the_period_and_monthly_totals(monkeypatch):
    """入口: 线上 /api/insight/generate-stream 用的 _generate_insights_stream, 只换掉模型传输。"""
    prompts = []

    async def fake_stream(prompt, system_role, **_kwargs):
        prompts.append(prompt)
        yield json.dumps({"insights": []})

    async def no_kb(*_args, **_kwargs):
        return ""

    monkeypatch.setattr(generator_module.llm, "call_llm_stream", fake_stream)
    monkeypatch.setattr(generator_module.sc, "get_food_kb_context_with_timeout", no_kb)
    gen = generator_module.InsightGenerator()
    gen.settings = SimpleNamespace(llm_api_key="offline")
    events = [e async for e in gen._generate_insights_stream(live_sheet(), None, None, None)]

    assert len(prompts) == 1 and events and events[-1]["event"] == "done"   # 必然发生: 真的调了一次模型
    prompt = prompts[0]
    assert "148,500" in prompt                                   # 全期合计还在
    assert "2026-10-01 至 2026-11-29" in prompt                  # 起止日期
    assert "2026-10=54,250.00(31行)" in prompt and "2026-11=94,250.00(29行)" in prompt   # 各月小计
    assert "最大值 3,950.00 在 2026-11-29" in prompt             # 极值落在哪一天
    assert "共60个, 这里只列前20个" in prompt                    # 列出来的不是全部


def summary(rows):
    return ds.prepare_data_summary(pd.DataFrame(rows))


@pytest.mark.parametrize("fmt", ["%Y-%m-%d", "%Y/%m/%d", "%Y年%m月%d日", "%Y.%m.%d"])
def test_date_spellings(fmt):
    days = pd.date_range("2026-10-30", "2026-11-02", freq="D")
    text = summary([{"日期": d.strftime(fmt), "销量": 10} for d in days])
    assert "2026-10-30 至 2026-11-02" in text and "2026-10=20.00(2行), 2026-11=20.00(2行)" in text


def test_real_datetime_column_and_month_values():
    days = pd.date_range("2026-10-30", "2026-11-02", freq="D")
    assert "2026-10=20.00(2行), 2026-11=20.00(2行)" in ds.prepare_data_summary(
        pd.DataFrame({"单据日期": days, "销量": [10] * 4}))
    months = summary([{"月份": "2026-09", "金额": 5}, {"月份": "2026-10", "金额": 7}, {"月份": "2026-11", "金额": 9}])
    assert "2026-09-01 至 2026-11-01" in months and "2026-09=5.00(1行), 2026-10=7.00(1行), 2026-11=9.00(1行)" in months


def test_single_month_has_range_but_no_monthly_split():
    days = pd.date_range("2026-10-01", "2026-10-07", freq="D")
    text = summary([{"日期": d.strftime("%Y-%m-%d"), "销售额": 100 + i} for i, d in enumerate(days)])
    assert "2026-10-01 至 2026-10-07" in text and "跨 1 个月" in text
    assert "按月合计" not in text and "最大值 106.00 在 2026-10-07" in text


@pytest.mark.parametrize("rows", [
    [{"产品": "鸭脖", "销售额": 10}, {"产品": "鸭翅", "销售额": 20}, {"产品": "鸭锁骨", "销售额": 30}],
    [{"批次": "PB-2026-10-A", "数量": 1}, {"批次": "PB-2026-10-B", "数量": 2}],     # 像日期的编码不是日期
    [{"备注": "2026-10-01 到货", "数量": 1}, {"备注": "客户催单", "数量": 2}, {"备注": "无", "数量": 3}],
])
def test_no_period_claim_without_a_date_column(rows):
    text = summary(rows)
    assert "数据期间" not in text and "按月合计" not in text and "这里只列前20个" not in text


def test_identifier_columns_are_not_summed_by_month():
    days = pd.date_range("2026-10-30", "2026-11-02", freq="D")
    df = pd.DataFrame({"日期": [d.strftime("%Y-%m-%d") for d in days], "产品编码": [22001, 22002, 22003, 22004],
                       "数量": [1, 2, 3, 4]})
    meta = [{"original_name": "产品编码", "chart_role": "dimension"}, {"original_name": "数量", "chart_role": "measure"}]
    text = ds.prepare_data_summary(df, field_meta=meta)
    assert "数量按月合计: 2026-10=3.00(2行), 2026-11=7.00(2行)" in text and "产品编码按月合计" not in text
