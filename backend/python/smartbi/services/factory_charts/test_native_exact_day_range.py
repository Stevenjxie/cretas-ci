"""PERIOD-RANGE-1211: a written day range (YYYY年M月D日至M月D日) must resolve on the native factory path.

Goes through the real /factory-analysis route (the path SmartBI chat calls); only the data rows and the
LLM chain are replaced by the shared harness.
"""
import pytest

from .test_native_relative_period import ask, clean_details, harness  # noqa: F401

RANGES = [
    "2026年10月1日至10月31日销售概况",
    "2026年10月1日到10月31日销售概况",
    "2026年10月1日-10月31日销售概况",
    "2026年10月1日至2026年10月31日销售概况",
    "10月1日至10月31日销售概况",
]


@pytest.mark.parametrize("question", RANGES)
async def test_year_inheriting_day_range_is_fully_consumed(harness, question):
    result = await ask(question)
    assert "换一种说法" not in result["answer"], result["answer"]
    assert result["period"]["startDate"] == "2026-10-01" and result["period"]["endDate"] == "2026-10-31", result["period"]


@pytest.mark.parametrize("question", ["2026年10月1日至10月32日销售概况", "2026年10月1日至销售概况", "销售概况1日"])
async def test_invalid_or_partial_day_phrase_is_still_refused(harness, question):
    result = await ask(question)
    assert result["status"] in {"clarification", "unavailable"}, result
    assert result["selectedIds"] == [] and result["facts"] == []
    assert result["period"].get("startDate") != "2026-10-01" or "32" not in question
