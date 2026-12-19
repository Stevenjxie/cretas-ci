"""Factory analysis HTTP regressions using authorized, synthetic source rows."""
import json
import os
from pathlib import Path

import pandas as pd
import pytest

from common.smartbi_analysis_cache import AnalysisScope
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

from . import conversation, native_period, sources, trusted_business_sources
from .engine import Dataset
from .test_exit_guard import choose  # noqa: F401
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401


async def test_inventory_selection_drops_other_sources(choose, monkeypatch):
    async def plan(_question, catalog, *_args, **_kwargs):
        order = ("finished-goods-shipment", "inventory", "purchase")
        ids = [next(item["id"] for item in catalog if item["sourceKey"] == source) for source in order]
        ids.append(next(item["id"] for item in catalog if item["familyId"] == "production.cost.unit"))
        return ids, {"mode": "rule"}

    monkeypatch.setattr(conversation, "plan", plan)
    result = await ask("各物料库存排行")
    assert result["status"] == "answered"
    assert len(result["recommendations"]) == 1
    assert all(fact["source"].startswith("inventory ·") for fact in result["facts"])
    assert "发货" not in result["answer"] and "allocation" not in result["answer"]
    assert "成本" not in result["answer"] and "元" not in result["answer"]


async def test_mixed_stock_plan_eviction_preserves_normal_cache(harness, monkeypatch, analysis_cache):
    monkeypatch.setattr("common.smartbi_analysis_cache.request_scope", lambda _: AnalysisScope("F006", "admin"))
    original = conversation._plan_once
    question = "各物料库存排行"
    normal = "Show total production"

    async def plan_once(text, catalog, *args):
        if text != question:
            return await original(text, catalog, *args)
        return [next(item["id"] for item in catalog if item["sourceKey"] == source)
                for source in ("inventory", "production")], {"mode": "ai"}

    monkeypatch.setattr(conversation, "_plan_once", plan_once)
    with monkeypatch.context() as legacy:
        legacy.setattr(native_period, "focused_stock_ids", lambda _question, ids: ids)
        mixed = await ask(question)
        assert len(mixed["selectedIds"]) == 2 and mixed["cacheToken"]
        assert (await ask(question))["cacheHit"]
        first = await ask(normal, locale="en-US")
        assert first["cacheToken"] and not first["cacheHit"]

    fixed = await ask(question)
    assert len(fixed["selectedIds"]) == 1 and not fixed["cacheHit"]
    assert (await ask(normal, locale="en-US"))["cacheHit"]


async def test_current_stock_omits_exact_zero_but_keeps_the_fact(monkeypatch):
    original = sources.load

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        frame = next(d.frame for d in datasets if d.source.startswith("inventory ·"))
        zero = {"日期": "2026-11-23", "原料": "没有余额", "库存数量": 0, "单位": "g"}
        frame.loc[len(frame)] = zero
        return datasets, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    result = await ask("今天库存")
    assert result["status"] == "answered" and "17,000kg" in result["answer"]
    assert any(fact["unit"] == "g" and fact["value"] == "0" for fact in result["facts"])
    assert "0g" not in result["answer"]


@pytest.mark.parametrize(("product", "batch", "expected"), [
    ("手工腌制黑胡椒牛排家庭装冷冻成品规格300g", "FG-001", "手工腌制黑胡椒牛排家庭装冷冻成品规格300g"),
    (None, "FG-001", "FG-001"),
    (None, None, None),
])
async def test_shipment_answer_uses_business_labels(choose, monkeypatch, product, batch, expected):
    original = sources.load
    opaque_id = "bd1431cb-717c-40c8-8067-5b2492855b2b"

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        rows, rejected = trusted_business_sources.qualify_finished_goods_shipments([{
            "日期": "2026-11-23", "发货行ID": "line-1", "发货单ID": "order-1",
            "成品批次ID": "batch-1", "产品ID": opaque_id, "发货数量": 12, "发货单位": "kg",
            "发货状态": "SHIPPED", "批次工厂ID": "F006", "批次产品ID": opaque_id, "批次单位": "kg",
            "发货关系ID": "line-1", "关系来源": "DELIVERY_ITEM_FK", "产品": product, "批次": batch,
        }], "F006")
        assert len(rows) == 1 and not rejected
        return ([d for d in datasets if not d.source.startswith("finished-goods-shipment ·")]
                + [Dataset(pd.DataFrame(rows), "finished-goods-shipment · fixture")], errors, gaps)

    monkeypatch.setattr(sources, "load", load)
    choose["source"] = "finished-goods-shipment"
    result = await ask("出库多少")
    assert result["status"] == "answered"
    assert "12kg" in result["answer"] and opaque_id not in result["answer"]
    if expected:
        assert expected in result["answer"]
    else:
        assert "最高" not in result["answer"] and "优先回查" not in result["answer"]
        assert result["recommendations"][0]["tableData"] == [{"label": "合计", "value": 12}]


@pytest.mark.parametrize(("locale", "question", "total"), [
    ("zh-CN", "产量多少", "1,160袋"),
    ("en-US", "Show total production", "1,160 bags"),
    ("it-IT", "Mostra la produzione", "1.160 sacchetti"),
])
async def test_multi_chart_production_answer_groups_totals_and_findings(monkeypatch, locale, question, total):
    async def plan(_question, catalog, *_args, **_kwargs):
        return [next(item["id"] for item in catalog
                     if item["sourceKey"] == "production" and item["familyId"] == family)
                for family in ("production.products", "production.output")], {"mode": "rule"}

    monkeypatch.setattr(conversation, "plan", plan)
    result = await ask(question, locale=locale)
    assert len(result["recommendations"]) == 2 and len(result["facts"]) == 2
    assert result["answer"].count(total) == 1
    if locale == "zh-CN":
        assert result["answer"].count("需关注：") == 1


async def test_four_attention_findings_share_one_heading(choose, monkeypatch):
    async def plan(_question, catalog, *_args, **_kwargs):
        return [next(item["id"] for item in catalog
                     if item["sourceKey"] == "production" and item["familyId"] == family)
                for family in ("production.output", "production.quality")], {"mode": "rule"}

    monkeypatch.setattr(conversation, "plan", plan)
    result = await ask("看生产情况")
    assert result["status"] == "answered"
    assert len(result["recommendations"]) == 2
    assert result["answer"].count("需关注") == 1
    answer = result["answer"]
    assert answer.startswith("产量合计为1,220袋；生产良品率（袋口径）（累计口径）为100%。")
    attention = next(line for line in answer.splitlines() if line.startswith("需关注："))
    readings = [value for chart in result["recommendations"] for value in chart["findings"]["attention"][:2]]
    assert len(set(readings)) == 4
    for value in readings:
        assert attention.count(value) == 1
    assert "产量：最高为2026-11-23 1,000袋；最低为2026-11-16 10袋" in attention
    assert "生产良品率（袋口径）：最高为演示产品A 100%；最低为演示产品A 100%" in attention
    assert "建议：" in answer and "限制：没有记录的日期不画，不代表停产" in answer


async def test_unchanged_answers_against_main(choose):
    controls = [
        ("成本多少", "production:cost.unit", "zh-CN"),
        ("产量和库存", "inventory", "zh-CN"),
        ("库存和成本", "inventory", "zh-CN"),
        ("Come è organizzato il magazzino?", "production", "it-IT"),
    ]
    observed = {}
    for question, source, locale in controls:
        choose["source"] = source
        response = await ask(question, locale=locale)
        observed[question] = {key: response[key] for key in ("status", "answer", "selectedIds", "facts")}
    if path := os.getenv("B310_RECORD_MAIN"):
        Path(path).write_text(json.dumps(observed, ensure_ascii=False, indent=2) + "\n",
                              encoding="utf-8", newline="\n")
        return
    baseline = Path(__file__).with_name("fixtures") / "ask_quality_main_controls.json"
    # Preserve the baseline facts and chart selection with the current aggregate labels.
    expected_controls = json.loads(baseline.read_text(encoding="utf-8"))
    # B293 removes only the repeated single-chart heading. Compare the
    # entire response against the recorded main data, including every value.
    for control in expected_controls.values():
        answer = control["answer"]
        if answer.count("需关注：") == 2 and "分析：需关注：" in answer:
            assert answer.count("；需关注：") == 1
            control["answer"] = answer.replace("；需关注：", "；", 1)
    assert observed == expected_controls
