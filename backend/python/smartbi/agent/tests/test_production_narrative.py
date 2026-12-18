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


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
def test_multi_unit_summary_keeps_full_product_names_in_rankings_only(locale):
    day = date(2026, 11, 18)
    product = "Ravioli con verza 300x18（菜肉饺子 300g×18）"
    rows = tuple(
        ProductionRow(day, str(i), sku, name, unit, Decimal(qty), Decimal(qty), Decimal(0))
        for i, (sku, name, unit, qty) in enumerate([
            ("A", product, "kg", 120), ("A", product, "箱", 12),
            ("B", "Gnocchi", "kg", 45), ("B", "Gnocchi", "箱", 9),
        ])
    )
    result = production_answer(
        ProductionSnapshot(NATIVE_SOURCE, rows), (day, day), locale, datetime(2026, 11, 19, tzinfo=timezone.utc),
    )
    headline = result.answer.splitlines()[0]
    cases = {"zh-CN": "箱", "en-US": "cases", "it-IT": "cartoni"}[locale]
    assert f"165 kg / 21 {cases}" in headline
    assert "Ravioli" not in headline and "120 " not in headline
    assert result.answer.count(product) == 2 and "…" not in result.answer
    assert f"{product} · 120 kg" in result.answer
    assert f"{product} · 12 {cases}" in result.answer
    assert grounded_quantities(result.prose, result.expected, locale)


def test_single_unit_ranking_preserves_long_name_and_bounds_extreme_input():
    day = date(2026, 11, 18)
    name = "Ravioli con verza 300x18（菜肉饺子 300g×18）"
    for product in (name, "X" * 1600):
        row = ProductionRow(day, "1", "A", product, "kg", Decimal(12), Decimal(12), Decimal(0))
        result = production_answer(
            ProductionSnapshot(NATIVE_SOURCE, (row,)), (day, day), "zh-CN", datetime(2026, 11, 19, tzinfo=timezone.utc),
        )
        assert len(result.answer) <= 1500 and "…" not in result.answer
        assert "12 kg" in result.answer.splitlines()[0]
        if product == name:
            assert f"{name} · 12 kg" in result.answer
        else:
            assert "正文未列出另外 1 种单位的明细" in result.answer
        assert grounded_quantities(result.prose, result.expected, "zh-CN")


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
