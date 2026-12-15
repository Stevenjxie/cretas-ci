"""B310 final review regressions at the factory-analysis HTTP entry."""
from dataclasses import replace
from contextlib import asynccontextmanager
from decimal import Decimal
import os
from urllib.parse import urlsplit

import asyncpg
import pandas as pd
import pytest

from ._test_postgres import workflow_dsn
from . import sources
from .test_ask_quality_ruling import row
from .test_exit_guard import choose  # noqa: F401
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401


@pytest.mark.parametrize(("question", "source"), [
    ("当前月饼库存多少", "inventory"),
    ("目前月饼产量", "production"),
    ("当前月饼库存最多的是哪个", "inventory"),
    ("目前年货产量", "production"),
    ("当前年糕库存", "inventory"),
    ("当前年夜饭产量", "production"),
    ("当前月子餐产量", "production"),
])
async def test_calendar_alias_preserves_item_names(choose, question, source):
    choose["source"] = source
    answer = await ask(question)
    assert answer["period"]["periodType"] == "all"
    assert "startDate" not in answer["period"]
    if "月饼" in question and "库存" in question:
        assert "系统没有保存按日库存" not in answer["answer"]


@pytest.mark.parametrize("question", ["当前月均产量", "年均产量"])
async def test_average_period_asks_for_clarification(choose, question):
    answer = await ask(question)
    assert answer["status"] == "clarification" and not answer["facts"]


@pytest.mark.parametrize("question", ["最低库存是多少", "各物料的最低库存设置", "安全库存是多少"])
async def test_threshold_noun_keeps_existing_chart_path(choose, question):
    choose["source"] = "inventory"
    answer = await ask(question)
    assert answer["status"] == "answered"
    assert "17,000kg" in answer["answer"].splitlines()[0]


@pytest.mark.parametrize(("question", "locale"), [
    ("Abbiamo almeno del materiale in giacenza?", "it-IT"),
    ("Show the most recent stock", "en-US"),
    ("Do we have at least 10 units in stock?", "en-US"),
    ("Do we have at most 10 units in stock?", "en-US"),
])
async def test_foreign_quantifiers_do_not_rank_inventory(choose, question, locale):
    choose["source"] = "inventory"
    answer = await ask(question, locale=locale)
    assert "17" in answer["answer"].splitlines()[0]
    assert "盐" not in answer["answer"].splitlines()[0] and "糖" not in answer["answer"].splitlines()[0]


@pytest.mark.parametrize(("question", "locale", "amount"), [
    ("库存最低的原料", "zh-CN", "糖 8,000kg"),
    ("哪种库存最少", "zh-CN", "糖 8,000kg"),
    ("Quale materiale ha meno giacenza?", "it-IT", "糖 8.000 kg"),
    ("Which material has the least stock?", "en-US", "糖 8,000 kg"),
])
async def test_actual_least_quantity_remains_ranked(choose, question, locale, amount):
    choose["source"] = "inventory"
    answer = await ask(question, locale=locale)
    assert amount in answer["answer"].splitlines()[0]


@pytest.mark.parametrize("question", [
    "我们厂库存最多的原料",
    "仓库里库存最多的原料",
    "现在原料库存最多的是什么",
    "什么原料库存最多",
    "当前可用库存排行",
    "总库存排行",
    "工厂库存最多的物料",
    "有哪些物料库存不足",
    "哪几种原料库存不足",
    "原辅料库存排行",
    "给我库存排行",
    "请列出各物料库存排行",
    "所有原料的库存排行",
])
async def test_unscoped_material_preserves_factory_listing(choose, question):
    choose["source"] = "inventory"
    result = await ask(question)
    assert all(subject["label"] != "牛肉" for subject in result["subjects"])
    assert result["status"] == "answered"
    line = result["answer"].splitlines()[0]
    assert line.startswith("范围：全厂物料。")
    assert ("没有设置最低库存" if "不足" in question else "盐 9,000kg") in line


async def test_named_material_outside_catalog_never_lists_the_factory(choose):
    choose["source"] = "inventory"
    result = await ask("牛肉库存不足吗")
    assert all(subject["label"] != "牛肉" for subject in result["subjects"])
    assert result["status"] == "clarification"
    assert not result["facts"] and not result["selectedIds"] and not choose["selections"]
    assert "盐" not in result["answer"] and "9,000" not in result["answer"]


@pytest.mark.parametrize(("question", "locale", "scope", "reading"), [
    ("Inventory ranking", "en-US", "Scope: all factory materials.", "盐 9,000 kg"),
    ("Classifica delle giacenze", "it-IT", "Ambito: tutti i materiali dello stabilimento.", "盐 9.000 kg"),
    ("Which materials are low on stock?", "en-US", "Scope: all factory materials.", "No minimum stock levels"),
    ("Quali materiali hanno scorte insufficienti?", "it-IT", "Ambito: tutti i materiali dello stabilimento.", "Non sono impostate"),
])
async def test_factory_scope_is_localized(choose, question, locale, scope, reading):
    choose["source"] = "inventory"
    result = await ask(question, locale=locale)
    assert result["status"] == "answered"
    line = result["answer"].splitlines()[0]
    assert line.startswith(scope) and reading in line


@pytest.fixture
def material_receipts(choose, monkeypatch):
    choose["source"] = "inventory"
    original = sources.load
    queries = []

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        inventory = pd.DataFrame([
            {"原料": "牛肉", "物料ID": "local-beef", "库存数量": 2, "单位": "kg", "日期": "2026-11-23"},
            {"原料": "鸡胸", "物料ID": "local-chicken", "库存数量": 20, "单位": "kg", "日期": "2026-11-23"},
        ])
        return ([replace(item, frame=inventory) if item.source.startswith("inventory ·") else item
                 for item in datasets], errors, gaps)

    async def minimums(factory, material_id=None):
        queries.append((factory, material_id))
        assert factory == "F006"
        rows = [
            {**row("牛肉", "2", "5"), "material_id": "local-beef"},
            {**row("鸡胸", "20", "40"), "material_id": "local-chicken"},
        ]
        return [item for item in rows if material_id is None or item["material_id"] == material_id]

    monkeypatch.setattr(sources, "load", load)
    monkeypatch.setattr(sources, "load_stock_minimums", minimums)
    return queries


async def test_named_material_limits_and_ranking_are_scoped(material_receipts):
    beef = await ask("牛肉库存不足吗")
    assert "牛肉 2kg" in beef["answer"] and "鸡胸" not in beef["answer"]
    assert material_receipts[-1] == ("F006", "local-beef")
    chicken = await ask("鸡胸库存最低库存够不够")
    assert "鸡胸 20kg" in chicken["answer"] and "牛肉" not in chicken["answer"]
    ranked = await ask("牛肉库存最多的是哪个")
    assert "牛肉 2kg" in ranked["answer"] and "鸡胸" not in ranked["answer"]
    for answer in (beef, chicken, ranked):
        assert "范围：全厂物料。" not in answer["answer"]
    unknown = await ask("未知原料库存不足吗")
    assert unknown["status"] == "clarification" and not unknown["facts"] and not unknown["selectedIds"]
    assert "牛肉" not in unknown["answer"] and "鸡胸" not in unknown["answer"]
    factory = await ask("低于最低库存的物料")
    assert "牛肉 2kg" in factory["answer"] and "鸡胸 20kg" in factory["answer"]
    assert material_receipts[-1] == ("F006", None)


@pytest.mark.parametrize(("question", "expected"), [
    ("鸡胸库存最低的原料是哪个", "鸡胸 20kg"),
    ("鸡胸库存排行", "鸡胸 20kg"),
])
async def test_named_least_and_rank_use_only_subject_rows(material_receipts, question, expected):
    result = await ask(question)
    assert result["answer"].splitlines()[0] == expected
    assert not material_receipts


async def test_minimum_scope_rejects_same_name_at_another_factory(monkeypatch):
    dsn = workflow_dsn()
    if dsn is None:
        dsn = os.getenv("CBI_PG_TEST_DSN")
        if not dsn:
            pytest.skip("requires task-owned PostgreSQL")
        assert urlsplit(dsn).hostname == "127.0.0.1" and urlsplit(dsn).port == 55439
    from .test_ask_quality_ruling import _LOAD_MINIMUMS

    conn = await asyncpg.connect(dsn)

    class Pool:
        @asynccontextmanager
        async def acquire(self):
            yield conn

    async def get_pool():
        return Pool()

    monkeypatch.setattr(sources.config, "get_cretas_pool", get_pool)
    try:
        await conn.execute("""
            CREATE TEMP TABLE raw_material_types (
                id text, factory_id text, name text, unit text, min_stock numeric,
                is_active boolean DEFAULT true, deleted_at timestamp
            );
            CREATE TEMP TABLE material_batches (
                id text, factory_id text, material_type_id text, quantity_unit text,
                receipt_quantity numeric, used_quantity numeric DEFAULT 0, reserved_quantity numeric DEFAULT 0,
                status text DEFAULT 'AVAILABLE', deleted_at timestamp
            );
            INSERT INTO raw_material_types (id, factory_id, name, unit, min_stock) VALUES
                ('same', 'F006', '牛肉', 'kg', 5), ('same', 'OTHER', '牛肉', 'kg', 40),
                ('foreign-only', 'OTHER', '牛肉', 'kg', 75), ('same-tenant-other', 'F006', '鸡胸', 'kg', 7);
            INSERT INTO material_batches (id, factory_id, material_type_id, quantity_unit, receipt_quantity) VALUES
                ('1', 'F006', 'same', 'kg', 2), ('2', 'OTHER', 'same', 'kg', 100),
                ('3', 'OTHER', 'foreign-only', 'kg', 200), ('4', 'F006', 'same-tenant-other', 'kg', 27);
        """)
        result = await _LOAD_MINIMUMS("F006", "same")
        assert [(item["material_id"], item["material_name"], item["available"], item["minimum"]) for item in result] == [
            ("same", "牛肉", Decimal("2"), Decimal("5")),
        ]
        assert not await _LOAD_MINIMUMS("F006", "foreign-only")
    finally:
        await conn.close()


@pytest.mark.parametrize(("question", "locale"), [
    ("本月采购入库最多的物料", "zh-CN"),
    ("本月采购入库了多少次", "zh-CN"),
    ("本月平均每次采购入库多少", "zh-CN"),
    ("本月采购入库各物料占比", "zh-CN"),
    ("本月采购入库与其他月份对比", "zh-CN"),
    ("本月哪个供应商送货最多", "zh-CN"),
    ("Which supplier had the most inbound receipts this month?", "en-US"),
    ("Average purchase receipt quantity this month", "en-US"),
    ("Quante volte abbiamo ricevuto acquisti questo mese?", "it-IT"),
    ("Media delle ricezioni da acquisti questo mese", "it-IT"),
])
async def test_inbound_non_total_intents_stay_on_planner(choose, monkeypatch, question, locale):
    from . import native_period

    original = sources.load
    choose["source"] = "purchase"
    reads = []
    original_totals = native_period.inbound_totals

    def totals(*args, **kwargs):
        reads.append(True)
        return original_totals(*args, **kwargs)

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        purchase = pd.DataFrame([
            {"日期": day, "原料": unit, "入库数量": 19, "单位": unit}
            for day in ("2026-11-10", "2026-11-23") for unit in ("kg", "卷")
        ])
        return ([replace(item, frame=purchase) if item.source.startswith("purchase ·") else item
                 for item in datasets], errors, gaps)

    monkeypatch.setattr(native_period, "inbound_totals", totals)
    monkeypatch.setattr(sources, "load", load)
    result = await ask(question, locale=locale)
    assert not reads, result["answer"]
    assert len(result["facts"]) <= 1
