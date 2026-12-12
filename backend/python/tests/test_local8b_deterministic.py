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
        default, valid, invalid = "table", "table", "bar"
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
    assert recommend(DataSummary(columns=[]), "line").chart_type == "table"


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
    "not JSON", mapping() + " residue", "{}", '{"fields":{}}', '{"fields":[{}]}',
    mapping(semantic_type="sales"), mapping(chart_role="axis"), mapping(confidence="1"),
    mapping(confidence=True), mapping(confidence=1.1), mapping(description=42),
    mapping(extra=1), mapping(field_name="unknown"), json.dumps({"fields": [FIELD, FIELD]}),
])
async def test_mapper_rejects_twice(monkeypatch, bad):
    fields = await detect(monkeypatch, bad, bad)
    assert len(fields) == 2
    for f in fields:
        assert (f.semantic_type, f.chart_role, f.confidence, f.description) == ("unknown", "unmapped", 0, "未识别")


@pytest.mark.asyncio
@pytest.mark.parametrize("answers", [(mapping(),), (mapping(chart_role="bad"), mapping())])
async def test_mapper_accepts_and_preserves_unmapped(monkeypatch, answers):
    field, missing = await detect(monkeypatch, *answers)
    assert (field.semantic_type, field.chart_role, field.confidence) == ("amount", "measure", 0.9)
    assert missing.chart_role == "unmapped"


@pytest.mark.asyncio
async def test_unmapped_is_legal(monkeypatch):
    fields = await detect(monkeypatch, '{"fields":[]}')
    assert all(f.chart_role == "unmapped" for f in fields)
