"""Regression tests for the three blockers found on PR #2155."""
from decimal import Decimal

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_upload_daily_ask import FIXTURE, assert_complete, number, post
from tests.upload_plan_fixtures import sum_by, total_of
from tests.test_upload_rollups_r11 import table_of
from tests.test_weimei_retest_r4 import _clean_agg_cache  # noqa: F401


@pytest.mark.parametrize("locale,metric,question,notice", [
    ("zh-CN", "单价", "按产品ID汇总单价，并给出占比。", "不能直接相加"),
    ("zh-CN", "均价", "按产品ID汇总均价。", "不能直接相加"),
    ("en-US", "Unit Cost", "Sum «Unit Cost» by SKU and report the share.", "cannot be added directly"),
    ("en-US", "Yield Rate", "Show the share of «Yield Rate» by SKU.", "cannot be added directly"),
    ("it-IT", "Costo unitario", "Somma «Costo unitario» per codice prodotto.", "non si possono sommare"),
    ("it-IT", "Prezzo medio", "Mostra la quota di «Prezzo medio» per codice prodotto.", "non si possono sommare"),
], ids=["unit-price", "average-price", "unit-cost-en", "rate", "unit-cost-it", "average-price-it"])
async def test_non_additive_metric_refuses_sum_and_share(monkeypatch, locale, metric, question, notice):
    rows = [{"产品ID": code, metric: value} for code, value in zip(("A01", "A01", "B01"), (5, 8, 7))]
    events, done, prose, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert done.get("source") == "upload_daily_rollup" and not prose and not planner
    assert notice in done["answer"] and "13" not in done["answer"] and "65%" not in done["answer"]
    assert not done["charts"] and not done.get("blocks")


@pytest.mark.parametrize("units,ok", [
    (("箱", "kg", "kg"), False), (("箱", "箱", "箱"), False),
    (("kg", "千克", "ＫＧ"), True), ((None, "", "公斤"), True), ((None, "", None), True),
], ids=["mixed", "all-conflict", "kg-aliases", "some-blank", "all-blank"])
async def test_declared_unit_checks_available_row_units(monkeypatch, units, ok):
    rows = [{"产品ID": code, "产量(kg)": amount, "单位": unit}
            for code, amount, unit in zip(("A01", "A01", "B01"), (10, 2, 8), units)]
    events, done, prose, planner = await post(monkeypatch, "用饼图显示各产品「产量(kg)」占比。", rows)
    assert_complete(events, done)
    assert done.get("source") == "upload_daily_rollup" and not prose and not planner
    if ok:
        cells = table_of(done)["rows"]
        assert {row[0]: (row[1]["value"], row[2]["value"]) for row in cells} == {"A01": (12, 60), "B01": (8, 40)}
        assert done["charts"][0]["type"] == "pie"
    else:
        assert not done["charts"] and not done.get("blocks")
        assert "单位不一致" in done["answer"] and "12.00" not in done["answer"]


@pytest.fixture
def reordered_production():
    remaining = {code: Decimal(value) for code, value in FIXTURE["byCode"].items()}
    rows = []
    for day, total in FIXTURE["byDay"].items():
        left = Decimal(total)
        for code in ("C01", "B01", "A01"):
            quantity = min(remaining[code], left)
            remaining[code] -= quantity
            left -= quantity
            rows.append({"日期": day, "产品ID": code, "产量": float(quantity), "单位": "千克"})
        assert left == 0
    assert len(rows) == 270 and not any(remaining.values())
    full_max = max(row["产量"] for row in rows)
    rows.sort(key=lambda row: row["产量"] == full_max)
    assert full_max == 416.10 and max(row["产量"] for row in rows[:50]) == 407.10
    return rows


async def post_planned(monkeypatch, question, rows, plan, **options):
    """Planner stubbed to `plan`; the prose model must not be asked for visible text."""
    plan = {**plan, "publish": "exact"} if plan.get("intent") == "compute" else plan
    events, done, prompts, _ = await post(monkeypatch, question, rows, plans=[plan], answer="MODEL-PROSE", **options)
    assert not prompts and "MODEL-PROSE" not in done["answer"]
    return events, done


@pytest.mark.parametrize("locale,question,claim", [
    ("zh-CN", "请描述源表中的明细记录。", "前50条记录中，最大产量为407.10 kg。"),
    ("zh-CN", "请描述源表中的明细记录。", "样本显示最高产量为407.10 kg。"),
    ("en-US", "Describe the source records.", "In the first 50 rows, the maximum was 407.10 kg."),
    ("it-IT", "Descrivi i dati della fonte.", "Nelle prime 50 righe il massimo era 407,10 kg."),
], ids=["first-50-zh", "sample-zh", "first-50-en", "first-50-it"])
async def test_unrequested_sample_claim_cold_and_warm(monkeypatch, reordered_production, locale, question, claim):
    # An unrequested "first 50 rows / sample" claim (max 407.10) must never be shown:
    # the overview is computed from all 270 rows, whose maximum is 416.10 (the overview
    # itself is not cached, so the cache read guard is exercised on a planned maximum).
    events, overview = await post_planned(monkeypatch, question, reordered_production, {"intent": "overview"},
                                          locale=locale)
    assert_complete(events, overview)
    assert "270" in overview["answer"] and "416,1" in overview["answer"].replace(".", ",")
    assert "407" not in overview["answer"] and claim not in overview["answer"]
    cache = MemoryCache()
    plan = {"intent": "compute", "metrics": [{"name": "max", "func": "max", "col": "产量"}]}
    events, done = await post_planned(monkeypatch, question, reordered_production, plan, locale=locale, cache=cache)
    assert_complete(events, done)
    assert not done["cacheHit"] and number("416.10", locale) in done["answer"] and "407" not in done["answer"]

    # A payload written under another schema never shares this key (the key carries the
    # result schema, see test_upload_answer_blocks cache_version), so the warm read can
    # only return the server-rendered text recomputed above, never a claim.
    [(_, (_, stored))] = [(k, v) for k, v in cache.values.items() if v[1].get("schema") == "upload-bound-result-v5"]
    assert stored["text"] in done["answer"] and claim not in done["answer"]
    events, warm = await post_planned(monkeypatch, question, reordered_production, plan, locale=locale, cache=cache)
    assert_complete(events, warm)
    assert warm["cacheHit"] and warm["answer"] == done["answer"]

    # Poisoned record: the same key now holds the unrequested sample claim as its text. It must not be served.
    import copy

    poisoned = MemoryCache()
    for key, (revision, value) in cache.values.items():
        value = copy.deepcopy(value)
        if value.get("schema") == "upload-bound-result-v5":
            value["text"] = claim
        poisoned.values[key] = (revision, value)
    events, served = await post_planned(monkeypatch, question, reordered_production, plan, locale=locale,
                                        cache=poisoned)
    assert claim not in served["answer"] and "407" not in served["answer"]
    assert number("416.10", locale) in served["answer"]


@pytest.mark.parametrize("locale,question,plan,expected,absent", [
    ("zh-CN", "请列出前2行生产记录。", {"intent": "compute", "columns": ["产品ID", "产量"], "limit": 2},
     ("A01", "B01", "10"), "C01"),
    ("en-US", "Which are the top 2 products?", sum_by("产品ID", "产量", limit=2),
     ("A01", "B01", "10.00", "8.00"), "C01"),
    ("it-IT", "Mostra le prime 2 righe.", {"intent": "compute", "columns": ["产品ID", "产量"], "limit": 2},
     ("A01", "B01", "10"), "C01"),
])
async def test_requested_row_scope_and_ranking_remain_visible(monkeypatch, locale, question, plan, expected, absent):
    rows = [{"产品ID": code, "产量": value} for code, value in (("A01", 10), ("B01", 8), ("C01", 2))]
    cache = MemoryCache()
    first = None
    for expected_hit in (False, True):
        events, done = await post_planned(monkeypatch, question, rows, plan, locale=locale, cache=cache)
        assert_complete(events, done)
        assert done["cacheHit"] is expected_hit
        assert all(token in done["answer"] for token in expected) and absent not in done["answer"]
        first = first or done["answer"]
        assert done["answer"] == first


@pytest.mark.parametrize("locale,question", [
    ("en-US", "Show the share of production by SKU in a pie chart."),
    ("it-IT", "Mostra la quota della produzione per prodotto in un grafico a torta."),
])
async def test_pallet_unit_uses_localized_output(monkeypatch, locale, question):
    rows = [{"产品ID": code, "产量": value, "单位": "托盘"} for code, value in (("A01", 12), ("B01", 8))]
    events, done, prose, planner = await post(monkeypatch, question, rows, locale=locale)
    assert_complete(events, done)
    assert not prose and not planner and " pallet" in done["answer"] and "托盘" not in done["answer"]
    assert table_of(done)["columns"][1]["unit"] == "pallet"


@pytest.mark.parametrize("metric,question,operation", [
    ("金额(元)", "「金额(元)」合计是多少？", "total"),
    ("金额(元)", "按产品ID汇总「金额(元)」，并给出占比。", "share"),
    ("良品数(件)", "「良品数(件)」合计是多少？", "good-count"),
], ids=["amount-total", "amount-share", "good-count"])
async def test_row_weight_unit_does_not_override_other_metrics(monkeypatch, metric, question, operation):
    from smartbi.services import upload_daily_ask

    versions = []
    original = upload_daily_ask.cached_upload_answer

    async def capture_version(*args, **kwargs):
        versions.append(kwargs.get("version"))
        return await original(*args, **kwargs)

    monkeypatch.setattr(upload_daily_ask, "cached_upload_answer", capture_version)
    rows = [{"产品ID": code, "数量": qty, "单位": "kg", metric: value}
            for code, qty, value in (("A01", 5, 7), ("A01", 2, 2), ("B01", 9, 11))]
    expected = {key: sum(row[metric] for row in rows if row["产品ID"] == key) for key in ("A01", "B01")}
    events, done, prose, planner = await post(monkeypatch, question, rows)
    assert_complete(events, done)
    assert done.get("source") == "upload_daily_rollup" and not prose and not planner
    if operation == "share":
        assert {row[0]: (row[1]["value"], row[2]["value"]) for row in table_of(done)["rows"]} == {
            key: (value, pytest.approx(value * 100 / sum(expected.values()))) for key, value in expected.items()
        }
    else:
        unit = "元" if operation == "total" else "件"
        assert f"{sum(expected.values()):.2f} {unit}" in done["answer"]
        assert versions == [None]


@pytest.mark.parametrize("locale,header,question,generic", [
    ("zh-CN", "抽样数量", "抽样数量合计是多少？请用一句话说明。", "请描述源表记录。"),
    ("en-US", "Sample size", "What does the inspection report for total sample size?", "Describe the source records."),
    ("it-IT", "Numerosità del campione", "Quanto riporta la tabella come totale del campione?",
     "Descrivi i dati della fonte."),
], ids=["zh", "en", "it"])
@pytest.mark.parametrize("scope", ["question-and-header", "header-only", "question-only"])
async def test_quality_sampling_is_a_metric_in_cold_and_warm_answers(
    monkeypatch, reordered_production, locale, header, question, generic, scope,
):
    field = "检查数量" if scope == "question-only" else header
    question = generic if scope == "header-only" else question
    rows = [{"日期": row["日期"], "产品ID": row["产品ID"], field: 2} for row in reordered_production]
    assert sum(row[field] for row in rows) == 540
    cache = MemoryCache()
    for expected_hit in (False, True):
        events, done = await post_planned(monkeypatch, question, rows, total_of(field), locale=locale, cache=cache)
        assert_complete(events, done)
        assert done["cacheHit"] is expected_hit
        # all 270 rows count (540), not a 50-row sample (100)
        assert number("540", locale) in done["answer"] and number("100", locale) not in done["answer"]


async def test_sample_word_alone_does_not_filter_untruncated_answer(monkeypatch):
    rows = [{"检查批": code, "数量": amount} for code, amount in (("A", 2), ("B", 3))]
    events, done = await post_planned(monkeypatch, "请描述源表记录。", rows, {"intent": "overview"})
    assert_complete(events, done)
    assert "合计 5" in done["answer"] and "共 2 行" in done["answer"]
