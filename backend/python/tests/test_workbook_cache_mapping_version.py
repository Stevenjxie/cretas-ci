"""B018: a cached workbook analysis must stop matching when the header-mapping rules change."""
from __future__ import annotations

import pytest
from starlette.requests import Request

from smartbi.api import excel
from tests.analysis_cache_fixtures import analysis_cache as shared_cache  # noqa: F401


def _request() -> Request:
    scope = {"type": "http", "method": "POST", "path": "/api/excel/analyze-workbook", "headers": [],
             "state": {"factory_id": "F-B018", "auth_method": "jwt", "role": "factory_super_admin"}}
    return Request(scope)


class _Upload:
    filename = "月报.xlsx"

    async def read(self):
        return b"same-workbook-bytes"


async def _call(monkeypatch, calls):
    async def fake(content, filename, factory_id, *options):
        calls.append(1)
        result = excel.MultiSheetAnalysisResponse(success=True, successCount=1, failedCount=0)
        result._complete_structure = True
        return result

    monkeypatch.setattr(excel, "_analyze_workbook", fake)
    return await excel.analyze_workbook(_request(), file=_Upload(), factory_id=None, skip_empty=True,
                                        skip_index_sheets=True, extract_index_metadata=True,
                                        max_rows_per_sheet=10000, generate_charts=True, generate_insights=True)


@pytest.mark.asyncio
async def test_workbook_cache_reused_when_mapping_rules_unchanged(shared_cache, monkeypatch):
    calls: list[int] = []
    first = await _call(monkeypatch, calls)
    second = await _call(monkeypatch, calls)
    assert first["cacheHit"] is False and second["cacheHit"] is True
    assert len(calls) == 1


@pytest.mark.asyncio
async def test_workbook_cache_misses_after_mapping_rules_change(shared_cache, monkeypatch):
    calls: list[int] = []
    await _call(monkeypatch, calls)
    # The route imports the module as ``services.field_mapping``; patch the class it really uses.
    dictionary = type(excel.field_mapping_service.dictionary)
    revenue = dictionary.FIELD_DEFINITIONS["revenue"]
    changed = {**dictionary.FIELD_DEFINITIONS,
               "revenue": {**revenue, "synonyms": [*revenue["synonyms"], "新增同义词"]}}
    monkeypatch.setattr(dictionary, "FIELD_DEFINITIONS", changed)
    again = await _call(monkeypatch, calls)
    assert again["cacheHit"] is False
    assert len(calls) == 2


def test_config_version_tracks_threshold(monkeypatch):
    service = excel.field_mapping_service
    before = service.config_version()
    monkeypatch.setattr(type(service), "CONFIDENCE_THRESHOLD", 55.0)
    assert service.config_version() != before
