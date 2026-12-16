"""Real factory-analysis responses for inventory ranking and minimum stock."""
from contextlib import asynccontextmanager
from decimal import Decimal
import os
from urllib.parse import urlsplit

import asyncpg
import pytest

from ._test_postgres import workflow_dsn
from . import conversation, sources
from .test_exit_guard import choose  # noqa: F401
from .test_native_relative_period import ask, clean_details, harness  # noqa: F401

_LOAD_MINIMUMS = sources.load_stock_minimums


@pytest.mark.parametrize(("question", "locale", "lead"), [
    ("库存最多的原料是哪个", "zh-CN", "盐 9,000kg"),
    ("各物料库存排行", "zh-CN", "盐 9,000kg"),
    ("哪种原料库存最少", "zh-CN", "糖 8,000kg"),
    ("Which materials have the most stock?", "en-US", "盐 9,000 kg"),
    ("Quali materiali hanno più giacenza?", "it-IT", "盐 9.000 kg"),
])
async def test_rank_leads_with_name_quantity_unit(choose, question, locale, lead):
    choose["source"] = "inventory"
    result = await ask(question, locale=locale)
    assert result["status"] == "answered" and lead in result["answer"].splitlines()[0]
    assert result["facts"][0]["value"] == "17,000"
    assert all(item["source"].split(" · ")[0] == "inventory" for item in result["recommendations"])


@pytest.fixture
def minimums(choose, monkeypatch):
    choose["source"] = "inventory"
    config = []

    async def load(factory):
        assert factory == "F006"
        return config

    monkeypatch.setattr(sources, "load_stock_minimums", load, raising=False)
    return config


def row(name, balance, minimum, unit="kg", stock_unit="kg", batch_count=1):
    return {"material_id": name, "material_name": name, "available": Decimal(balance),
            "minimum": Decimal(minimum) if minimum is not None else None,
            "minimum_unit": unit, "stock_unit": stock_unit, "batch_count": batch_count}


async def test_unlinked_batches_appear_once_in_minimum_answer(minimums):
    minimums.extend([row("酱料", "2", "5"), row(None, "11.5", None, batch_count=2)])
    result = await ask("哪些物料库存不足")
    note, = [item for item in result["limitations"] if "2 批" in item]
    assert "11.5kg" in note and result["answer"].count(note) == 1
    assert "酱料 2kg" in result["answer"]


async def test_shortage_uses_actual_limits_and_only_matching_units(minimums):
    minimums.extend([row("酱料", "2", "5"), row("面粉", "20", "10"),
                     row("包装", "2", "5", "个", "卷"), row("纸盒", "1", None),
                     row("未入库原料", "0", "3", "kg", None, 0)])
    result = await ask("哪些物料库存不足")
    lead = result["answer"].splitlines()[0]
    assert result["status"] == "answered" and "未入库原料 0kg" in lead
    assert "酱料 2kg" in result["answer"]
    assert "面粉" not in result["answer"]
    assert "包装" not in lead and "包装" in result["limitations"][0]
    assert "单位不一致" in result["limitations"][0]
    assert "纸盒" in result["limitations"][-1] or any("纸盒" in item for item in result["limitations"])


@pytest.mark.parametrize(("question", "locale", "message"), [
    ("哪些物料库存不足", "zh-CN", "没有设置最低库存，无法判断不足"),
    ("Which materials are low on stock?", "en-US", "No minimum stock levels are configured"),
    ("Quali materiali hanno scorte insufficienti?", "it-IT", "Non sono impostate soglie minime"),
])
async def test_shortage_reports_unconfigured_without_guessing(minimums, question, locale, message):
    minimums.append(row("糖", "8", None))
    result = await ask(question, locale=locale)
    assert message in result["answer"].splitlines()[0]
    assert "糖" in result["answer"]


async def test_all_zero_balance_uses_empty_wording(monkeypatch):
    original = sources.load

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        for dataset in datasets:
            if dataset.source.startswith("inventory ·"):
                dataset.frame["库存数量"] = 0
        return datasets, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    result = await ask("今天物料库存")
    assert result["status"] == "answered" and result["facts"][0]["value"] == "0"
    assert "没有在库数量" in result["answer"] and "0kg" not in result["answer"]


async def test_stock_ranking_keeps_full_names_and_one_line_per_unit(choose, monkeypatch):
    choose["source"] = "inventory"
    original = sources.load
    full_name = "山地番茄与芹菜复合调味料家庭装原料规格1000g"

    async def load(*args, **kwargs):
        datasets, errors, gaps = await original(*args, **kwargs)
        for dataset in datasets:
            if dataset.source.startswith("inventory ·"):
                dataset.frame.loc[len(dataset.frame)] = {
                    "日期": "2026-11-23", "原料": full_name, "库存数量": 12, "单位": "袋",
                }
        return datasets, errors, gaps

    monkeypatch.setattr(sources, "load", load)
    result = await ask("今天各物料库存排行")
    lines = result["answer"].splitlines()
    assert result["status"] == "answered"
    assert "盐 9,000kg" in lines[0] and f"{full_name} 12袋" in lines[1]
    assert result["period"]["startDate"] == result["period"]["endDate"] == "2026-11-23"


async def test_stock_minimum_sql_filters_other_factories_and_material_ids(monkeypatch):
    dsn = workflow_dsn()
    if dsn is None:
        dsn = os.getenv("CBI_PG_TEST_DSN")
        if not dsn:
            pytest.skip("requires task-owned PostgreSQL")
        assert urlsplit(dsn).hostname == "127.0.0.1" and urlsplit(dsn).port == 55439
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
                receipt_quantity numeric, used_quantity numeric, reserved_quantity numeric,
                status text DEFAULT 'AVAILABLE', deleted_at timestamp
            );
            INSERT INTO raw_material_types (id, factory_id, name, unit, min_stock) VALUES
               ('same', 'F006', '本厂原料', 'kg', 5),
               ('other', 'F006', '本厂同名', 'kg', 20),
               ('same', 'OTHER', '外厂原料', 'kg', 50);
            INSERT INTO material_batches (id, factory_id, material_type_id, quantity_unit,
                receipt_quantity, used_quantity, reserved_quantity) VALUES
               ('a', 'F006', 'same', 'kg', 8, 4, 2),
               ('b', 'OTHER', 'same', 'kg', 100, 0, 0),
               ('c', 'F006', 'other', 'kg', 17, 0, 0);
        """)
        records = await _LOAD_MINIMUMS("F006")
        assert {item["material_name"]: item["available"] for item in records} == {
            "本厂原料": Decimal(2), "本厂同名": Decimal(17),
        }
        await conn.execute("""
            INSERT INTO raw_material_types (id, factory_id, name, min_stock, is_active, deleted_at) VALUES
                ('off', 'F006', 'Inactive', 100, false, NULL),
                ('gone', 'F006', 'Deleted', 100, true, now()),
                ('foreign', 'OTHER', 'Foreign', 100, true, NULL);
            INSERT INTO material_batches VALUES
                ('d', 'F006', 'off', 'kg', 10, 2, 1, 'AVAILABLE', NULL),
                ('e', 'F006', NULL, 'kg', 4.5, NULL, NULL, 'AVAILABLE', NULL),
                ('f', 'F006', 'gone', 'L', 3, NULL, NULL, 'AVAILABLE', NULL),
                ('g', 'F006', 'foreign', 'L', 2, NULL, NULL, 'AVAILABLE', NULL),
                ('h', 'OTHER', NULL, 'kg', 80, NULL, NULL, 'AVAILABLE', NULL),
                ('i', 'F006', NULL, 'kg', 90, NULL, NULL, 'USED', NULL),
                ('j', 'F006', NULL, 'kg', 99, NULL, NULL, 'AVAILABLE', now());
        """)
        rows = await _LOAD_MINIMUMS("F006")
        gaps = [r for r in rows if r["material_id"] is None]
        assert len(gaps) == 2
        assert {r["stock_unit"]: (r["batch_count"], r["available"]) for r in gaps} == {
            "L": (2, 5), "kg": (2, Decimal("11.5")),
        }
        assert all(r["minimum"] is None for r in gaps)
        assert len(await _LOAD_MINIMUMS("F006", "same")) == 1
        for locale, phrase, qty in [
            ("zh-CN", "4 批", "11.5kg"), ("en-US", "4 batches", "11.5 kg"), ("it-IT", "4 lotti", "11,5 kg"),
        ]:
            baseline, _ = conversation.render_stock_minimums(records, locale)
            answer, notes = conversation.render_stock_minimums(rows, locale)
            assert len(notes) == 1 and phrase in notes[0] and qty in notes[0] and "5L" in notes[0].replace(" ", "")
            assert answer == baseline
            assert conversation.render_stock_minimums(gaps, locale)[1] == notes
    finally:
        await conn.close()
