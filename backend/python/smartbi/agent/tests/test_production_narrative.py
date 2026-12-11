from datetime import date, datetime, timezone
from decimal import Decimal

import pytest

from smartbi.agent import synthesis_production
from smartbi.agent.synthesis_engine import ComprehensiveSynthesisEngine
from smartbi.agent.synthesis_production import (
    NATIVE_SOURCE,
    ProductionRow,
    ProductionSnapshot,
    grounded_quantities,
    production_answer,
)


@pytest.mark.parametrize(("locale", "remaining", "scope", "translated_unit"), [
    ("zh-CN", "另有 1 种计量单位", "本次仅汇总生产记录", "吨"),
    ("en-US", "other units of measure: 1", "covers production records only", "metric tonnes"),
    ("it-IT", "altre unità di misura: 1", "solo le registrazioni di produzione", "tonnellate"),
])
async def test_production_headline_reports_units_left_for_details(monkeypatch, locale, remaining, scope, translated_unit):
    day = date(2026, 11, 18)
    rows = tuple(
        ProductionRow(day, str(i), str(i), "Product", unit, Decimal(10), Decimal(9), Decimal(1))
        for i, unit in enumerate(("kg", "kg/箱", "吨"), 1)
    )
    now = datetime(2026, 11, 19, tzinfo=timezone.utc)
    snapshot = ProductionSnapshot(NATIVE_SOURCE, rows)

    async def read_production(factory, window, source):
        assert (factory, window, source) == ("TEST", (day, day), NATIVE_SOURCE)
        return snapshot

    monkeypatch.setattr(synthesis_production, "read_production", read_production)
    engine = ComprehensiveSynthesisEngine(pool=object(), locale=locale)
    result = await engine.synthesize("TEST", "综合分析", (day, day), factory_production=NATIVE_SOURCE)
    assert result.fact_check["violations"] == []
    assert remaining in result.answer.splitlines()[0]
    assert scope in result.answer and translated_unit in result.answer

    narrative = production_answer(snapshot, (day, day), locale, now)

    assert remaining in narrative.answer.splitlines()[0]
    assert scope in narrative.answer and translated_unit in narrative.answer
    assert grounded_quantities(narrative.prose, narrative.expected, locale)

    two_units = production_answer(ProductionSnapshot(NATIVE_SOURCE, rows[:2]), (day, day), locale, now)
    assert remaining not in two_units.answer


def test_narrative_length_limit_keeps_complete_unit_sections():
    day = date(2026, 11, 18)
    rows = tuple(
        ProductionRow(day, str(i), str(i), "Product", f"unit-{i:02}", Decimal(10), Decimal(9), Decimal(1))
        for i in range(20)
    )
    narrative = production_answer(
        ProductionSnapshot(NATIVE_SOURCE, rows), (day, day), "zh-CN", datetime(2026, 11, 19, tzinfo=timezone.utc),
    )
    count = narrative.answer.count("计量单位 unit-")

    assert 0 < count < len(rows)
    assert f"正文未列出另外 {len(rows) - count} 种单位的明细。" in narrative.answer
    assert narrative.answer.count("批次出成率") == count
    assert narrative.answer.count("最高日") == count
    assert len(narrative.answer) <= 1500
    assert grounded_quantities(narrative.prose, narrative.expected, "zh-CN")


@pytest.mark.parametrize(("good", "warn"), [(Decimal("10"), False), (Decimal("15"), True)])
def test_yield_warns_when_reported_good_output_exceeds_actual(good, warn):
    day = date(2026, 11, 18)
    rows = (ProductionRow(day, "batch", "item", "Product", "kg", Decimal(10), good, Decimal(0)),)
    narrative = production_answer(
        ProductionSnapshot(NATIVE_SOURCE, rows), (day, day), "zh-CN", datetime(2026, 11, 19, tzinfo=timezone.utc),
    )

    assert ("良品量超过实际产量" in narrative.answer) is warn
    assert ("150.0%" in narrative.answer) is warn
    assert grounded_quantities(narrative.prose, narrative.expected, "zh-CN")
