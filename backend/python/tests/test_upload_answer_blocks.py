"""The production POST/SSE contract for deterministic upload answer blocks."""

from datetime import date, timedelta
import json
import os
from pathlib import Path
import re

import pytest

from smartbi.services import answer_blocks
from tests.analysis_cache_fixtures import MemoryCache
from tests.test_upload_daily_ask import FIXTURE, assert_complete, number, post, source_rows  # noqa: F401


@pytest.mark.parametrize("case", [case for case in FIXTURE["questions"] if case["id"] != "Q4"],
                         ids=lambda case: f"{case['locale']}-{case['id']}")
async def test_blocks_for_fixture_answers(monkeypatch, source_rows, case):
    locale, qid = case["locale"], case["id"]
    missing = {"zh-CN": "蒸汽压力", "en-US": "steam pressure", "it-IT": "pressione del vapore"}[locale]
    events, done, prompts, plans = await post(
        monkeypatch, case["question"], source_rows, locale=locale, answer=case["recordedBody"],
        plans=[{"intent": "no_metric", "missing": missing}] if qid == "Q5" else None,
    )
    assert_complete(events, done)
    assert all("blocks" not in data for kind, data in events if kind != "done" and isinstance(data, dict))
    wire = done["blocks"]
    assert wire["schema"] == 1
    assert set(wire) == {"schema", "conclusion", "items"}
    for emphasized in wire["conclusion"]["emphasis"]:
        assert emphasized in wire["conclusion"]["text"] and emphasized in done["answer"]
    first, *rest = wire["items"]
    if qid == "Q5":
        assert plans and not rest and first["kind"] == "fields"
        # The refusal text is rendered by the server (not the recorded model prose); it names
        # the missing field, substitutes no other field's number, and draws no chart.
        assert not prompts and not done["charts"] and missing in done["answer"]
        assert missing in wire["conclusion"]["text"]
        assert first["fields"] == list(source_rows[0])
        assert len(first["followUps"]) == 2
        assert all("产量" in item["question"] for item in first["followUps"])
    else:
        assert not plans and not prompts
        assert rest[-1]["kind"] == "calculation"
        assert "产量" in rest[-1]["fields"]
        assert rest[-1]["dateRange"] == ["2026-08-08", "2026-11-05"]
        if qid == "Q1":
            assert first["type"] == "metrics"
            assert [item["display"] for item in first["items"]] == [f"{number('35640', locale)} kg"]
        elif qid == "Q2":
            assert first["type"] == "table" and first["initialView"] == "table"
            assert first["rowCount"] == 3
            assert first["columns"][1]["unit"] == "kg"
            assert first["rows"] == [
                [code, {"value": float(amount), "display": number(amount, locale)}]
                for code, amount in sorted(FIXTURE["byCode"].items(), key=lambda entry: float(entry[1]), reverse=True)
            ]
            assert all(f"{key}: {cell['display']} kg" in done["answer"] for key, cell in first["rows"])
        elif qid == "Q3":
            assert first["type"] == "metrics"
            assert [item["display"] for item in first["items"]] == [
                f"{number(value, locale)} kg" for value in ("416.10", "376.32")
            ]
            dates = rest[0]
            assert dates["kind"] == "dates" and len(dates["items"]) == 2
            for metric, group, target in zip(first["items"], dates["items"], ("416.10", "376.32")):
                expected = [day for day, amount in FIXTURE["byDay"].items() if float(amount) == float(target)]
                assert group["values"] == expected
                assert len(re.findall(r"\d{4}-\d{2}-\d{2}", metric["context"])) == 3
                assert all(day in done["answer"] for day in expected)
    if locale != "zh-CN":
        # Original uploaded column names are provided as-is.
        ui_labels = [wire["conclusion"]["text"], *(part.get("title", "") for part in wire["items"])]
        assert not re.search(r"[\u3400-\u9fff]", " ".join(ui_labels))


@pytest.mark.parametrize("locale,daily,grouped", [
    ("zh-CN", "日均产量是多少？", "每个月的日均产量"),
    ("en-US", "What is the daily average production?", "What is the average daily production by month?"),
    ("it-IT", "Qual è la produzione media giornaliera?", "Qual è la produzione media giornaliera per mese?"),
])
async def test_average_blocks_use_recorded_days(monkeypatch, source_rows, locale, daily, grouped):
    events, done, prompts, plans = await post(monkeypatch, daily, source_rows, locale=locale)
    assert_complete(events, done)
    [metric] = done["blocks"]["items"][0]["items"]
    assert metric["display"] == f"{number('396', locale)} kg" and metric["display"] in done["answer"]
    assert not prompts and not plans
    events, done, prompts, plans = await post(monkeypatch, grouped, source_rows, locale=locale)
    assert_complete(events, done)
    assert not prompts and not plans
    table, warning, note, calculation = done["blocks"]["items"]
    assert [item["type"] for item in (table, warning, note, calculation)] == ["table", "note", "note", "details"]
    assert table["initialView"] == "chart" and not table["tableCollapsed"]
    assert [row[2]["value"] for row in table["rows"]] == [24, 30, 31, 5]
    assert [row[1]["display"] for row in table["rows"]] == [
        number(value, locale) for value in ("394.77", "396.98", "395.20", "400.94")
    ]
    assert [row[1]["value"] for row in table["rows"]] == done["charts"][0]["option"]["series"][0]["data"]
    assert all(f"{row[0]}: {row[1]['display']} kg" in done["answer"] for row in table["rows"])


async def test_time_series_browser_fixture(monkeypatch, source_rows):
    """Keep browser fixtures tied to the actual upload POST/SSE response."""
    fixture = Path(__file__).resolve().parents[3] / "web-admin/tests/ask-format/fixtures/upload-time-series.json"
    questions = {
        "zh-CN": ("每个月的日均产量", "按日期汇总「产量」", "按「批号」汇总「产量」"),
        "en-US": ("What is the average daily production by month?", "Sum «产量» by date.", "Sum «产量» by «批号»."),
        "it-IT": ("Qual è la produzione media giornaliera per mese?", "Somma «产量» per ogni giorno.",
                  "Somma «产量» per «批号»."),
    }
    batch_rows = [{"批号": f"2026-01-{i:02d}", "日期": f"2026-08-{i:02d}", "产量": i, "单位": "kg"}
                  for i in range(1, 14)]
    payloads = {}
    for locale, (monthly, daily, batch) in questions.items():
        product = next(case["question"] for case in FIXTURE["questions"]
                       if case["locale"] == locale and case["id"] == "Q2")
        payloads[locale] = {}
        for label, question, rows, count, chart_type, temporal in (
            ("monthly", monthly, source_rows, 4, "bar", True),
            ("daily", daily, source_rows, 90, "line", True),
            ("product", product, source_rows, 3, "bar", False),
            ("batch", batch, batch_rows, 13, "bar", False),
        ):
            events, done, prompts, plans = await post(monkeypatch, question, rows, locale=locale)
            assert_complete(events, done)
            assert not prompts and not plans
            table = done["blocks"]["items"][0]
            assert table["type"] == "table" and table["rowCount"] == count
            assert table["columns"][0]["kind"] == "text"
            assert (table.get("timeSeries") is True if temporal else "timeSeries" not in table), (locale, label)
            assert done["charts"][0]["type"] == chart_type
            payloads[locale][label] = {key: done[key] for key in ("success", "answer", "blocks", "charts")}
    if os.environ.get("UPDATE_UPLOAD_TIME_SERIES_FIXTURE") == "1":
        fixture.parent.mkdir(parents=True, exist_ok=True)
        with fixture.open("w", encoding="utf-8", newline="\n") as output:
            json.dump(payloads, output, ensure_ascii=False, indent=2)
            output.write("\n")
    assert json.loads(fixture.read_text(encoding="utf-8")) == payloads


@pytest.mark.parametrize("days", [2, 3, 20, 21, 31, 32])
async def test_time_series_table_limits(monkeypatch, days):
    rows = [{"日期": (date(2026, 8, 1) + timedelta(days=day)).isoformat(), "产量kg": day + 1}
            for day in range(days)]
    events, done, prompts, plans = await post(monkeypatch, "按日期汇总「产量kg」", rows[::-1])
    assert_complete(events, done)
    assert not prompts and not plans
    table = done["blocks"]["items"][0]
    assert table["rowCount"] == len(table["rows"]) == days
    assert table["previewRows"] == (10 if days > 20 else days)
    assert table["tableCollapsed"] is (days > 31)
    assert table["initialView"] == ("chart" if days >= 3 else "table")
    assert len(done["charts"][0]["option"]["series"][0]["data"]) == days
    assert [row[0] for row in table["rows"]] == [row["日期"] for row in rows]
    assert [row[1]["value"] for row in table["rows"]] == list(range(1, days + 1))
    assert f"{number(str(days), 'zh-CN')} kg" in done["answer"]


@pytest.mark.parametrize("count", [21, 500, 501])
async def test_export_rows_are_capped_without_changing_the_answer(monkeypatch, count):
    rows = [{"产品ID": f"P{i:04}", "产量kg": i + 1} for i in range(count)]
    events, done, _, _ = await post(monkeypatch, "按「产品ID」汇总「产量kg」，并给出占比", rows)
    assert_complete(events, done)
    table = done["blocks"]["items"][0]
    assert table["rowCount"] == count and table["previewRows"] == 10
    assert len(table["rows"]) == min(count, 500)
    assert table.get("truncated", False) is (count > 500)
    assert table["rows"][0][0] == f"P{count - 1:04}"
    assert table["rows"][-1][0] == f"P{count - min(count, 500):04}"
    assert table["chartRowIndices"] == list(range(count - 1, count - min(count, 500) - 1, -1))
    assert table["rows"][10][2]["value"] == pytest.approx((count - 10) * 100 / sum(range(1, count + 1)))
    assert f"P{count - 1:04}: {count}.00 kg" in done["answer"]


async def test_group_preview_ranks_a_late_larger_value_without_reordering_answer(monkeypatch):
    amounts = [1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 19000, *range(11, 21)]
    rows = [{"产品ID": f"P{i:02}", "产量kg": value} for i, value in enumerate(amounts, 1)]
    events, done, _, _ = await post(monkeypatch, "按「产品ID」汇总「产量kg」", rows)
    assert_complete(events, done)
    table = done["blocks"]["items"][0]
    assert table["previewRows"] == 10 and table["rows"][0] == ["P11", {"value": 19000, "display": "19,000.00"}]
    assert [row[1]["value"] for row in table["rows"][:10]] == [19000, *range(20, 11, -1)]
    assert done["answer"].index("P03: 3.00 kg") < done["answer"].index("P11: 19,000.00 kg")
    assert table["chartRowIndices"][0] == 10


async def test_group_chart_positions_distinguish_normalized_labels(monkeypatch):
    rows = [{"产品ID": key, "产量kg": value} for key, value in [("A\nB", 3), ("A B", 8)]]
    events, done, _, _ = await post(monkeypatch, "按「产品ID」汇总「产量kg」", rows)
    assert_complete(events, done)
    table = done["blocks"]["items"][0]
    assert [row[0] for row in table["rows"]] == ["A B", "A B"]
    assert table["chartRowIndices"] == [1, 0]
    data = done["charts"][0]["option"]["series"][0]["data"]
    assert [data[index] for index in table["chartRowIndices"]] == [8, 3]


@pytest.mark.parametrize("position", [11, 500])
async def test_uuid_in_extended_export_rows_omits_blocks(monkeypatch, position):
    uuid = "fedcba98-7654-4321-8000-123456789012"
    keys = [f"A{i:04}" for i in range(position - 1)] + [uuid, "zzzzz"]
    # Keep the UUID after the preview and within the 500 wire rows.
    rows = [{"产品ID": key, "产量kg": len(keys) - i} for i, key in enumerate(keys)]
    events, done, _, _ = await post(monkeypatch, "按「产品ID」汇总「产量kg」", rows)
    assert_complete(events, done)
    assert "blocks" not in done and not done.get("cacheToken")
    assert uuid in done["answer"]


async def test_group_share_and_single_row_presentation(monkeypatch, source_rows):
    events, done, _, _ = await post(monkeypatch, "按「产品ID」汇总产量，并给出占比", source_rows)
    assert_complete(events, done)
    table = done["blocks"]["items"][0]
    assert table["columns"][2]["kind"] == "percent"
    assert sum(row[2]["value"] for row in table["rows"]) == pytest.approx(100)
    assert all(f"({row[2]['display']}%)" in done["answer"] for row in table["rows"])
    events, done, prompts, plans = await post(
        monkeypatch, "按「产品ID」汇总产量", [row for row in source_rows if row["产品ID"] == "A01"],
    )
    assert_complete(events, done)
    assert not prompts and not plans
    table, _, _ = done["blocks"]["items"]
    assert [part["type"] for part in done["blocks"]["items"]] == ["table", "note", "details"]
    assert [col["kind"] for col in table["columns"]] == ["text", "number"]
    assert table["rows"] == [["A01", {"value": 11880.0, "display": "11,880.00"}]]


GROUP_LABELS = [
    ("recipe-it", "Ricetta della nonna"), ("formula-snack", "Formula 1 snack"),
    ("recipe-zh", "配方A"), ("currency-in-product", "5元套餐"),
    ("barcode-17", "12345678901234567"), ("code-11", "13812345678"),
    ("formula-label", "formula di calcolo"), ("email-label", "private@example.test"),
    ("uuid", "fedcba98-7654-4321-8000-123456789012"),
]
TOTAL_FIELDS = [
    # The header declares 万元, so 21 + 32 is 53.00 万元 (main printed the wrong unit "元").
    ("amount-header", "金额（万元）", {}, "金额（万元）合计：53.00 万元"),
    ("amount-unit", "产量", {"单位": "万元"}, "产量合计：53.00 万元"),
    ("multiline-header", "产量\n(kg)", {}, "产量合计：53.00 kg"),
]


async def authorized_group(monkeypatch, label):
    rows = [{"产品ID": key, "产量kg": value} for key, value in [(label, 32), ("PUBLIC", 21)]]
    return await post(monkeypatch, "按「产品ID」汇总「产量kg」", rows, cache=MemoryCache())


async def authorized_total(monkeypatch, field, extras):
    return await post(monkeypatch, f"「{field}」合计", [{field: value, **extras} for value in (21, 32)])


@pytest.mark.parametrize("scenario,label", GROUP_LABELS, ids=[case[0] for case in GROUP_LABELS])
async def test_authorized_group_preserves_main_answer(monkeypatch, scenario, label):
    events, done, prompts, plans = await authorized_group(monkeypatch, label)
    assert_complete(events, done)
    assert not prompts and not plans and done["source"] == "upload_daily_rollup"
    assert done["answer"] == "按产品ID汇总产量：\n" + "\n".join(
        f"{key}: {value}.00 kg" for key, value in sorted([(label, 32), ("PUBLIC", 21)])
    )
    assert done["charts"][0]["option"]["xAxis"]["data"] == sorted([label, "PUBLIC"])
    if scenario == "uuid":
        assert "blocks" not in done and not done.get("cacheToken")
    else:
        table = done["blocks"]["items"][0]
        assert table["rows"] == [[label, {"display": "32.00", "value": 32}],
                                 ["PUBLIC", {"display": "21.00", "value": 21}]]


@pytest.mark.parametrize("scenario,field,extras,expected", TOTAL_FIELDS, ids=[case[0] for case in TOTAL_FIELDS])
async def test_authorized_total_preserves_main_answer(monkeypatch, scenario, field, extras, expected):
    events, done, prompts, plans = await authorized_total(monkeypatch, field, extras)
    assert_complete(events, done)
    assert not prompts and not plans and done["source"] == "upload_daily_rollup"
    assert done["answer"] == expected
    assert done["blocks"]["items"][-1]["fields"] == [" ".join(field.splitlines())]
    assert done["blocks"]["conclusion"]["emphasis"] == [expected.split("：")[1]]


async def test_missing_field_blocks_use_authorized_schema_and_generic_conclusion(monkeypatch):
    rows = [{"日期": "2026-08-08", "产量kg": 12, "保密配方": "hidden", "毛利金额": 96170}]
    events, done, _, _ = await post(
        monkeypatch, "如何计算风速？", rows, plans=[{"intent": "no_metric", "missing": "蒸汽压力"}],
    )
    assert_complete(events, done)
    assert done["blocks"]["conclusion"]["text"] == "当前数据源缺少回答这个问题所需的字段。"
    assert done["blocks"]["items"][0]["fields"] == list(rows[0])
    assert "96170" not in done["answer"]


async def test_blocks_cache_version_and_legacy_text_fallback(monkeypatch, source_rows):
    cache = MemoryCache()
    question = "「产量」合计多少？"
    _, first, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    events, hit, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert_complete(events, hit)
    assert not first["cacheHit"] and hit["cacheHit"]
    assert hit["blocks"] == first["blocks"] and hit["cacheToken"] == first["cacheToken"]

    # Schema 1 originally carried preview rows only. It must have a distinct cache key.
    current_result_key = answer_blocks.result_key
    with monkeypatch.context() as legacy_key:
        def preview_only_key(*args, **kwargs):
            kwargs["prompt_version"] = "blocks-1"
            return current_result_key(*args, **kwargs)

        legacy_key.setattr(answer_blocks, "result_key", preview_only_key)
        _, preview_cache, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert not preview_cache["cacheHit"] and preview_cache["cacheToken"] != hit["cacheToken"]

    with monkeypatch.context() as previous_version:
        def v3_key(*args, **kwargs):
            kwargs["model_version"] = "deterministic-v3"
            return current_result_key(*args, **kwargs)

        previous_version.setattr(answer_blocks, "result_key", v3_key)
        _, v3, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert not v3["cacheHit"] and v3["cacheToken"] != hit["cacheToken"]

    monkeypatch.setattr(answer_blocks, "SCHEMA", 2)
    _, changed, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert changed["blocks"]["schema"] == 2 and not changed["cacheHit"]
    assert changed["cacheToken"] != first["cacheToken"]

    # An overview is rendered from the rows by the server: no model text, no blocks, and a
    # repeated request returns the same text (a prose-era cache entry cannot be read, the
    # key carries the result schema).
    explain = "请概述源表记录。"
    events, plain, prompts, _ = await post(monkeypatch, explain, source_rows, cache=cache,
                                           answer="不会使用这段正文。", plans=[{"intent": "overview"}])
    assert_complete(events, plain)
    assert not prompts and "blocks" not in plain and "不会使用这段正文" not in plain["answer"]
    events, again, prompts, _ = await post(monkeypatch, explain, source_rows, cache=cache,
                                           answer="不会使用这段正文。", plans=[{"intent": "overview"}])
    assert_complete(events, again)
    assert not prompts and again["answer"] == plain["answer"] and "blocks" not in again
    # The repeat is a real cache hit that still says it is an overview (cold and hot responses agree).
    assert not plain["cacheHit"] and again["cacheHit"]
    assert plain["operation"] == again["operation"] == "overview"
    assert again["cacheToken"] == plain["cacheToken"]


async def test_planned_computed_answer_publishes_the_outcome_blocks(monkeypatch, source_rows):
    # main attaches the outcome's blocks to every computed answer; a planned (non-direct)
    # answer must too, and a refusal must never carry the outcome's blocks.
    from smartbi.services import row_level_qa

    marker = {"schema": 1, "conclusion": {"text": "MARKER", "emphasis": []}, "items": []}
    original = row_level_qa.answer_row_level

    async def with_blocks(*args, **kwargs):
        outcome = await original(*args, **kwargs)
        outcome.blocks = marker
        return outcome

    monkeypatch.setattr(row_level_qa, "answer_row_level", with_blocks)
    question = "产量最高的一条记录是什么？"
    plan = {"intent": "compute", "publish": "exact", "columns": ["日期", "产品ID", "产量"], "sort_by": "产量",
            "descending": True, "limit": 1}
    events, done, prompts, _ = await post(monkeypatch, question, source_rows, plans=[plan], answer="MODEL-PROSE")
    assert_complete(events, done)
    assert not prompts and done["blocks"] == marker and done["source"] == "upload_bound_facts"
    top = max(source_rows, key=lambda row: row["产量"])
    assert f"产量: {top['产量']}" in done["answer"] and top["日期"] in done["answer"]

    events, refused, _, _ = await post(monkeypatch, question, source_rows,
                                       plans=[{"intent": "none"}], answer="MODEL-PROSE")
    assert "blocks" not in refused and marker["conclusion"]["text"] not in json.dumps(refused, ensure_ascii=False)


@pytest.mark.parametrize("old_version", ["deterministic-v5"])
async def test_main_format_deterministic_record_is_never_replayed(monkeypatch, source_rows, old_version):
    """main wrote answers like '53.00 元' (10000x off) under deterministic-v5; they must not hit."""
    cache = MemoryCache()
    question = "「产量」合计多少？"
    current_result_key = answer_blocks.result_key

    def old_key(*args, **kwargs):
        kwargs["model_version"] = old_version
        return current_result_key(*args, **kwargs)

    with monkeypatch.context() as legacy:
        legacy.setattr(answer_blocks, "result_key", old_key)
        _, seeded, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert not seeded["cacheHit"] and cache.values
    for _revision, value in cache.values.values():
        value["outcome"]["text"] = value["outcome"]["answer"] = "STALE 合计：53.00 元"
    events, fresh, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert_complete(events, fresh)
    assert not fresh["cacheHit"] and "STALE" not in fresh["answer"]
    from smartbi.services import upload_daily_ask
    assert answer_blocks.DETERMINISTIC_CACHE_VERSION != old_version
    assert upload_daily_ask._ROLLUP_CACHE_VERSION != "upload-rollup-r11-review-v1"


async def test_old_version_record_is_not_echoed_when_the_selection_times_out(monkeypatch, source_rows):
    """M3: an old-version record seeded under the same question is never shown on a timeout (SSE route)."""
    import asyncio
    from smartbi.api import chat

    cache = MemoryCache()
    question = "「产量」合计多少？"
    current_result_key = answer_blocks.result_key

    def old_key(*args, **kwargs):
        kwargs["model_version"] = "deterministic-v5"
        return current_result_key(*args, **kwargs)

    with monkeypatch.context() as legacy:
        legacy.setattr(answer_blocks, "result_key", old_key)
        await post(monkeypatch, question, source_rows, cache=cache)
    assert cache.values
    for _revision, value in cache.values.values():
        value["outcome"]["text"] = value["outcome"]["answer"] = "STALE 合计：53.00 元"

    async def never_returns(_generator, _prompt, _system):
        await asyncio.sleep(1)
        return ""

    monkeypatch.setattr(chat, "_UPLOAD_LLM_SOFT_TIMEOUT_S", 0.04)
    monkeypatch.setattr(chat, "_select_upload_facts", never_returns)
    events, done, _, _ = await post(monkeypatch, question, source_rows, cache=cache)
    assert "STALE" not in json.dumps(events, ensure_ascii=False, default=str) and "53.00 元" not in done["answer"]
    assert not done["cacheHit"]
