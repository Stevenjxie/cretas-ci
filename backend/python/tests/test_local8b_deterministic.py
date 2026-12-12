"""Offline response contracts for the chart and field-mapping slots."""
import json
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import llm_router
from smartbi.services.chart_recommender import ChartRecommender, DataSummary
from smartbi.services.field_detector_llm import LLMFieldDetector


def reply(content):
    return {"choices": [{"message": {"content": content}}]}


def recommend(summary, kind, **fields):
    text = json.dumps({"recommendations": [{"chart_type": kind, **fields}]})
    return ChartRecommender()._parse_llm_response(text, summary)[0]


@pytest.mark.parametrize("time", [True, False])
@pytest.mark.parametrize("count", [1, 2, 8, 9, 10, 11, 30, 31])
@pytest.mark.parametrize("additive", [True, False])
@pytest.mark.parametrize("minimum", [-1, 0, 1])
def test_allowed_and_rejected(time, count, additive, minimum, caplog):
    summary = DataSummary.from_feature_results([
        {"columnName": "x", "dataType": "DATE" if time else "CATEGORICAL", "uniqueCount": count},
        {"columnName": "y", "dataType": "NUMERIC", "additive": additive, "min": minimum, "max": 10},
    ], row_count=100)
    if count == 1 or (not time and count > 30):
        assert not summary.choices()
        for kind in ("table", "bar"):
            assert ChartRecommender()._parse_llm_response(
                json.dumps({"recommendations": [{"chart_type": kind}]}), summary
            ) == []
        assert "default=none" in caplog.text
        return
    elif time:
        default, valid, invalid = "line", "bar", "pie"
    elif count > 10:
        default, valid, invalid = "bar_horizontal", "bar_horizontal", "bar"
    elif count <= 8 and additive and minimum >= 0:
        default, valid, invalid = "bar", "pie", "line"
    else:
        default, valid, invalid = "bar", "bar_horizontal", "pie"
    accepted = recommend(summary, valid)
    assert (accepted.chart_type, accepted.source) == (valid, "llm")
    rejected = recommend(summary, invalid, title="bad", reason="bad")
    assert (rejected.chart_type, rejected.source) == (default, "fallback")
    assert "bad" not in (rejected.title, rejected.reason)
    assert "default=" + default in caplog.text


def test_invalid_response_and_dashboard():
    service = ChartRecommender()
    summary = DataSummary(columns=[], time_columns=["date"], measures=["value"])
    for text in ("invalid", '{"recommendations":[{}]}', '{"recommendations":[{"chart_type":[]}]}'):
        result = service._parse_dashboard_response(text, summary, "2x2")
        assert result["method"] == "fallback"
        assert result["recommendations"][0]["chart_type"] == "line"
    empty = service._parse_dashboard_response("invalid", DataSummary(columns=[]), "2x2")
    assert not empty["recommendations"] and "表格" in empty["message"]


def test_mixed_measure_sign_and_unknown_sign():
    summary = DataSummary(
        columns=[{"columnName": "units", "min": 1, "max": 2},
                 {"columnName": "weight", "min": -1, "max": 2}],
        category_columns=["group"], cardinality={"group": 2}, measures=["units", "weight"],
    )
    assert recommend(summary, "pie", y_axis="units").source == "llm"
    assert recommend(summary, "pie", y_axis="weight").source == "fallback"
    summary.columns[0].pop("min")
    assert "pie" not in summary.choices()


def test_api_full_column_sign_and_cache(monkeypatch):
    from services import chart_recommender
    from smartbi.api.chart import router

    service = chart_recommender.ChartRecommender()
    service.settings = SimpleNamespace(llm_api_key=True)
    monkeypatch.setattr(chart_recommender, "_recommender_instance", service)
    transport = AsyncMock(return_value=reply('{"recommendations":[{"chart_type":"pie"}]}'))
    monkeypatch.setattr(llm_router, "call_chain", transport)
    app = FastAPI()
    app.include_router(router)
    rows = [{"group": "AB"[i % 2], "units": 1} for i in range(60)]
    with TestClient(app) as client:
        for last, kind, source in [(1, "pie", "llm"), (1, "pie", "llm"), (-1, "bar", "fallback")]:
            rows[-1]["units"] = last
            response = client.post("/smart-recommend", json={"data": rows})
            assert response.status_code == 200
            body = response.json()
            assert body["success"], body
            data = body["data"]
            rec = data["recommendations"][0]
            assert (rec["chartType"], rec["source"], data["method"]) == (kind, source, source)
            assert (rec["xField"], rec["yFields"]) == ("group", ["units"])
    assert transport.await_count == 2
    assert all(call.args[0] == llm_router.SLOT.CHART for call in transport.await_args_list)


FIELD = dict(field_name="销售额", semantic_type="amount", chart_role="measure",
             confidence=0.9, description="销售金额")


def mapping(**updates):
    return json.dumps({"fields": [{**FIELD, **updates}]})


async def detect(monkeypatch, *answers):
    transport = AsyncMock(side_effect=[reply(content) for content in answers])
    monkeypatch.setattr(llm_router, "call_chain", transport)
    service = LLMFieldDetector()
    service._settings = SimpleNamespace(llm_api_key=True)
    fields = await service.detect_fields(["销售额", "日期"], [[3, "2026-01-01"]])
    assert transport.await_count == len(answers)
    assert all(call.args[0] == llm_router.SLOT.MAPPER for call in transport.await_args_list)
    if len(answers) == 2:
        first, second = [call.args[1]["messages"] for call in transport.await_args_list]
        assert second[:-1] == first
        assert "校验失败" in second[-1]["content"]
        assert len(second[-1]["content"].split("：")[-1]) > 3
    return fields


@pytest.mark.asyncio
@pytest.mark.parametrize("bad", [
    "not JSON", "{}", '{"fields":{}}', '{"fields":[{}]}',
    mapping(semantic_type="sales"), mapping(chart_role="axis"), mapping(confidence="1"),
    mapping(confidence=True), mapping(confidence=1.1), mapping(description=42),
    mapping(extra=1), mapping(field_name="unknown"),
])
async def test_mapper_rejects_twice(monkeypatch, bad):
    fields = await detect(monkeypatch, bad, bad)
    assert len(fields) == 2
    assert [(f.semantic_type, f.chart_role, f.source) for f in fields] == [
        ("amount", "measure", "rules"), ("date", "time", "rules")
    ]


@pytest.mark.asyncio
@pytest.mark.parametrize("answers", [(mapping(),), (mapping(chart_role="bad"), mapping())])
async def test_mapper_accepts_and_preserves_unmapped(monkeypatch, answers):
    field, missing = await detect(monkeypatch, *answers)
    assert (field.semantic_type, field.chart_role, field.confidence) == ("amount", "measure", 0.9)
    assert (missing.chart_role, missing.source, missing.description) == ("tooltip", "unmapped", "未识别")


@pytest.mark.asyncio
async def test_unmapped_is_legal(monkeypatch):
    fields = await detect(monkeypatch, '{"fields":[]}')
    assert all(f.source == "unmapped" and f.confidence == 0 for f in fields)


@pytest.mark.parametrize("wrapper", ["```json\n{}\n```", "分析结果如下\n{}", "{}\n完毕"])
def test_tolerant_chart(wrapper):
    service = ChartRecommender()
    summary = DataSummary(columns=[], measures=["y"], time_columns=["x"])
    raw = json.dumps({"recommendations": [{"chart_type": "bar", "reason": "按月对比"}],
                      "dashboard": {"layout": "2x2"}})
    result = service._parse_dashboard_response(wrapper.format(raw), summary, "2x2")
    assert result["method"] == result["recommendations"][0]["source"] == "llm"
    assert result["recommendations"][0]["reason"] == "按月对比"
    assert result["dashboard"]["layout"] == "2x2"


@pytest.mark.asyncio
@pytest.mark.parametrize("wrapper", ["```json\n{}\n```", "分析结果如下\n{}", "{} residue"])
async def test_tolerant_mapper(monkeypatch, wrapper):
    field, _ = await detect(monkeypatch, wrapper.format(mapping()))
    assert field.to_dict()["source"] == "llm" and field.confidence == 0.9


@pytest.mark.asyncio
async def test_type_override(monkeypatch):
    fields = await detect(monkeypatch, json.dumps({"fields": [
        dict(FIELD, chart_role="dimension"),
        dict(FIELD, field_name="日期", semantic_type="category", chart_role="dimension"),
    ]}))
    assert [(f.chart_role, f.source) for f in fields] == [("measure", "llm"), ("time", "llm")]
    dates = await detect(monkeypatch, mapping(semantic_type="date", chart_role="dimension"))
    assert dates[0].chart_role == "time"


@pytest.mark.asyncio
@pytest.mark.parametrize("extra", [FIELD, dict(FIELD, field_name="不存在")])
async def test_drop_only_invalid_name(monkeypatch, extra, caplog):
    fields = await detect(monkeypatch, json.dumps({"fields": [FIELD, extra]}))
    assert [(f.field_name, f.source) for f in fields] == [("销售额", "llm"), ("日期", "unmapped")]
    assert "dropped 1" in caplog.text
    bad = json.dumps({"fields": [FIELD, extra, extra]})
    corrected = await detect(monkeypatch, bad, mapping())
    assert corrected[0].source == "llm"


@pytest.mark.asyncio
@pytest.mark.parametrize("key", [True, False])
async def test_rules_no_key_or_transport_failure(monkeypatch, key):
    transport = AsyncMock(side_effect=TimeoutError)
    monkeypatch.setattr(llm_router, "call_chain", transport)
    service = LLMFieldDetector()
    service._settings = SimpleNamespace(llm_api_key=key)
    fields = await service.detect_fields(["销售额", "日期", "类别", "空列"], [[3, "2026-01-01", "甲", None]])
    assert transport.await_count == (1 if key else 0)
    assert [(f.source, f.chart_role) for f in fields] == [
        ("rules", "measure"), ("rules", "time"), ("rules", "dimension"), ("unmapped", "tooltip")]
    assert fields[-1].description == "未识别"


def test_variety_and_fit():
    summary = DataSummary(columns=[{"columnName": "销售额", "min": 0, "max": 42}],
                          category_columns=["地区", "产品"], cardinality={"地区": 3, "产品": 9},
                          measures=["价格", "销售额", "数量"], row_count=60)
    service = ChartRecommender()
    assert summary.choices()["pie"] == ["地区"]
    for kind in ("pie", "pareto", "treemap"):
        rec = recommend(summary, kind)
        assert rec.source == "llm" and rec.y_axis == ["销售额"]
    assert recommend(summary, "scatter").y_axis == ["销售额"]
    assert recommend(summary, "scatter", y_axis="价格").source == "fallback"
    assert recommend(summary, "radar").y_axis == summary.measures
    assert recommend(summary, "heatmap").series == "产品"
    prompt = service._build_recommendation_prompt(summary, "general", None, 7)
    assert "1–4" in prompt and "至少包含4" not in prompt
    invalid = json.dumps({"recommendations": [{"chart_type": "line"}] * 4})
    defaults = service._parse_llm_response(invalid, summary)
    assert [r.chart_type for r in defaults] == ["bar", "pie", "scatter", "bar_horizontal"]
    assert defaults == service._remap_cached_recommendations(defaults, summary)
    assert all(r.source == "fallback" for r in defaults)
    summary.cardinality["地区"] = 1
    summary.measures = ["销售额"]
    assert not {"scatter", "radar", "heatmap", "pie"} & summary.choices().keys()
    summary.columns[0]["additive"] = False
    assert "pareto" not in summary.choices()


def test_wide_periods_and_legacy_heatmap_build(monkeypatch):
    from services import chart_recommender
    from smartbi.api.chart import router

    service = chart_recommender.ChartRecommender()
    service.settings = SimpleNamespace(llm_api_key=True)
    monkeypatch.setattr(chart_recommender, "_recommender_instance", service)
    transport = AsyncMock(return_value=reply('{"recommendations":[{"chart_type":"heatmap"}]}'))
    monkeypatch.setattr(llm_router, "call_chain", transport)
    app = FastAPI()
    app.include_router(router)
    with TestClient(app) as client:
        rows = [{"科目": "销售额", **{f"{m}月": m * 10 for m in range(12, 0, -1)}, "合计": 780}]
        recs = client.post("/smart-recommend", json={"data": rows}).json()["data"]["recommendations"]
        assert [r["chartType"] for r in recs] == ["line", "bar"]
        for rec in recs:
            config = client.post("/build", json={**rec, "data": rows}).json()["config"]
            assert config["xAxis"]["data"] == [f"{m}月" for m in range(1, 13)]
            assert config["series"][0]["data"] == list(range(10, 121, 10))
        single = client.post("/smart-recommend", json={"data": [{"1月": 10, "合计": 10}]})
        assert single.json()["data"]["method"] == "no_chart"
        transport.assert_not_awaited()
        rows = [{"地区": "东", "销售额": 10, "产品": "甲"}, {"地区": "西", "销售额": 20, "产品": "乙"}] * 30
        rec = client.post("/smart-recommend", json={"data": rows}).json()["data"]["recommendations"][0]
        assert rec["chartType"] == "heatmap" and rec.pop("seriesField") == "产品"
        config = client.post("/build", json={**rec, "data": rows}).json()["config"]
        assert config["yAxis"]["data"] == ["甲", "乙"]
        assert config["series"][0]["data"] == [[0, 0, 10], [1, 1, 20]] * 30
        transport.assert_awaited_once()


def test_api_no_chart_and_budget_source(monkeypatch):
    from services import chart_recommender
    from smartbi.api.chart import router

    service = chart_recommender.ChartRecommender()
    service.settings = SimpleNamespace(llm_api_key=True)
    monkeypatch.setattr(chart_recommender, "_recommender_instance", service)
    transport = AsyncMock(return_value=reply('{"recommendations":[{"chart_type":"bar"}]}'))
    monkeypatch.setattr(llm_router, "call_chain", transport)
    app = FastAPI()
    app.include_router(router)
    with TestClient(app) as client:
        result = client.post("/smart-recommend", json={"data": [{"部门": "甲"}] * 60}).json()
        assert result["success"] and "表格" in result["message"]
        assert result["data"]["method"] == "no_chart" and result["data"]["recommendations"] == []
        transport.assert_not_awaited()
        rows = [{"部门": "甲乙"[i % 2], "预算": i, "实际": i + 1} for i in range(60)]
        data = client.post("/smart-recommend", json={"data": rows}).json()["data"]
        assert data["method"] == "llm"
        assert [(r["chartType"], r["source"]) for r in data["recommendations"]] == [
            ("bar", "llm"), ("budget_comparison", "rules")]
