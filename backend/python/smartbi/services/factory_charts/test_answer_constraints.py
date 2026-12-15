"""Business Q&A via HTTP with real chart construction and stubbed model envelopes."""
import json

import pandas as pd
import pytest

from common import llm_router
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

from smartbi.api import financial_dashboard as api
from . import conversation, sources
from .engine import Dataset
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401
from .test_stock_count_details import _dataset


@pytest.mark.parametrize("question,decision,expected", [
    ("规格1.5-2.5kg的产品产量", "timeout", "筛选"),
    ("规格1.5-2.5kg的产品产量", "specification", "筛选"),
    ("目前周转天数", "turnover_days", "周转天数"),
    ("目前周转天数", "bare_age", "指标"),
    ("目前周转天数", "age_substitute", "周转天数"),
    ("规格1.5-2.5kg的产品产量", "chart_filter", "1.5-2.5kg"),
    ("本月生产效率", "unknown", "无法提供"),
    ("按库龄统计批次数", "age_batches", None),
    ("本月发货量", "purchase_order", "发货"),
    ("本月发货量", "wrong_source", "发货"),
    ("本月发货量", "shipment_quantity", None),
    ("本月产品产量", "exact", None),
    ("本月产品产量", "empty_filter", None),
    ("本月产品产量", "invented_filter", "筛选"),
])
async def test_business_constraints(monkeypatch, harness, question, decision, expected):
    async def scope(*args, **kwargs):
        return dict(mode="ai", periodKind="inherit", periods=[], periodText="", subjectKind="none",
                    subjectText="", requiredFilter="1.5-2.5kg" if decision == "specification" else "",
                    metrics=[dict(text=question, unit="", familyId={
                        "unknown": None, "turnover_days": None, "age_batches": "inventory.stock.age",
                    }.get(decision, "production.products"))])

    monkeypatch.setattr(conversation, "business_scope", scope)
    original = llm_router.call_chain
    original_load = sources.load

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original_load(*args, **kwargs)
        if decision == "shipment_quantity":
            shipments = pd.DataFrame([
                {"日期": "2026-11-18", "发货行ID": product, "发货单ID": "order", "成品批次ID": product,
                 "产品ID": product, "发货数量": 17, "发货单位": "袋", "发货状态": "SHIPPED",
                 "批次工厂ID": "F006", "批次产品ID": product, "批次单位": "袋", "数量": 17, "数量单位": "袋",
                 "产品（单位）": f"演示产品{product}（袋）", "关系来源": "DIRECT", "事实限定": "已发货"}
                for product in "AB"
            ])
            datasets.append(Dataset(shipments, "finished-goods-shipment · fixture"))
        return [*datasets, _dataset()], errors, gaps

    monkeypatch.setattr(sources, "load", load)

    async def provider(slot, payload, **kwargs):
        body = json.loads(payload["messages"][1]["content"])
        if isinstance(body, list):
            return await original(slot, payload, **kwargs)
        if decision == "timeout":
            raise TimeoutError()
        if decision == "purchase_order":
            result = {"unsupported": "purchase_order", "selected_ids": []}
        else:
            if decision == "shipment_quantity":
                candidate = next(item for item in body["catalog"] if item["sourceKey"] == "finished-goods-shipment")
            else:
                age = decision in ("age_substitute", "age_batches", "bare_age")
                family = "stock.age" if age else "production.products"
                candidate = next(item for item in body["catalog"] if item["familyId"].endswith(family))
            result = {"selected_ids": [candidate["id"]]}
            if decision == "age_batches":
                result["requestedMetric"] = "age_batches"
            if decision == "age_substitute":
                result["requestedMetric"] = "turnover_days"
            if decision == "chart_filter":
                result["requiredFilter"] = "1.5-2.5kg"
            if decision in ("empty_filter", "invented_filter"):
                result["requiredFilter"] = "" if decision == "empty_filter" else "虚构规格"
            if decision in ("wrong_source", "shipment_quantity"):
                result["requestedMetric"] = "shipment_quantity"
        return {"choices": [{"message": {"content": json.dumps(result)}}]}

    monkeypatch.setattr(llm_router, "call_chain", provider)
    data = await ask(question)
    if expected is not None:
        assert data["status"] == "unavailable", data["answer"]
    if decision in ("unknown", "turnover_days"):
        assert data["plannerMode"]["metrics"][0]["status"] == "unsupported"
    if decision == "timeout":
        assert data["plannerMode"]["fallback"] == "refusal"
    if decision == "invented_filter":
        assert data["plannerMode"]["unsupported"] == "filter"
        assert "unsupportedFilter" not in data["plannerMode"] and "虚构规格" not in data["answer"]
    if decision == "purchase_order":
        assert not data["followUpQuestions"] and "例如" not in data["answer"]
    if expected is None:
        assert data["status"] == "answered" and data["facts"]
        assert data["plannerMode"]["mode"] == "ai"
        if decision == "shipment_quantity":
            assert data["recommendations"][0]["source"] == "finished-goods-shipment · fixture"
            assert "34" in data["answer"]
    else:
        assert expected in data["answer"] and "采购" not in data["answer"]
        assert not data["selectedIds"] and not data["facts"] and not data["recommendations"]


@pytest.mark.parametrize("quote", ["ottobre", "invented", ""])
async def test_inherit_quote(harness, monkeypatch, quote):
    async def scope(question, *args, **kwargs):
        return dict(mode="ai", periodKind="inherit", periods=[], periodText=quote if question != "产量" else "",
                    subjectKind="none", subjectText="", requiredFilter="",
                    metrics=[dict(text=question, unit="", familyId="production.products")])

    monkeypatch.setattr(conversation, "business_scope", scope)
    first = await ask("产量")
    assert first["facts"]
    result = await ask("e a ottobre?" if quote else "继续看产量", contextId=first["contextId"])
    if quote:
        assert result["status"] == "clarification" and not result["facts"] and not result["selectedIds"]
    else:
        assert result["status"] == "answered" and result["facts"]


@pytest.mark.parametrize("mode", ["blacklake", "upload", "planned_scope"])
async def test_first_group(harness, monkeypatch, mode):
    original = api.factory_recommendations

    async def configured(request, http, factory, scope, source):
        if mode == "planned_scope":
            http.state.configured_blacklake_planned_scope = scope
        return None

    async def catalogue(request, http):
        # Supply the same authorized product series across the three adapters.
        result = api._recommendation_body(await original(
            request.model_copy(update={"source": "business", "upload_id": None}), http))
        if mode == "blacklake":
            result["data"]["blacklakeReport"] = {}
        return result

    monkeypatch.setattr(api.configured_blacklake_ask, "answer", configured)
    monkeypatch.setattr(api, "factory_recommendations", catalogue)
    params = dict(source="upload", uploadId=12) if mode == "upload" else {}
    result = await ask("各产品本月产量", **params)
    assert result["status"] == "answered", result["answer"]
    assert result["facts"] and result["analysisSubject"] is None
    assert any("production.products" in cid for cid in result["selectedIds"])
    bad = await ask("产品火星果本月产量", **params)
    assert bad["status"] == "clarification" and not bad["facts"]


async def test_italian_stock_preserves_material_names(harness, monkeypatch):
    # Historical Weimei labels, synthetic quantities from the offline stock fixture.
    original = sources.load
    names = ["FAR01 饺子粉（Farina per ravioli）", "FAR02 面粉"]

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        for dataset in datasets:
            if dataset.source.startswith("inventory ·"):
                dataset.frame["原料"] = names
        return datasets, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    result = await ask("Classifica delle giacenze", locale="it-IT")
    assert result["status"] == "answered" and result["facts"]
    assert result["answer"].startswith("Ambito:")
    assert all(name in result["answer"] for name in names)
    assert "9.000 kg" in result["answer"] and "8.000 kg" in result["answer"]
