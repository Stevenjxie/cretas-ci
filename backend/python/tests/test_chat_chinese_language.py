"""Chinese prose validation and delivery at the normal Ask SSE entry point."""

import asyncio
from time import perf_counter

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_upload_ask_stream_delivery import _clean_agg_cache, post  # noqa: F401
from tests.test_weimei_retest_r4 import ask


async def prose_ask(monkeypatch, answer):
    """Model prose is only shown on the non-upload Ask path (uploads are answered by the server
    from a bound plan, so a prose reply never reaches the user there). The language gate on that
    prose is what these tests guard, so they run on the path that still delivers it."""
    return await ask(
        monkeypatch, "请概述源表记录。", {}, answer=answer, post=True,
        request_options={"allow_tenant_data_fallback": False, "data": [{"产品": "Classic Beef", "库存": 20}]},
    )


@pytest.fixture(autouse=True)
def _isolate_analysis_results(monkeypatch):
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)


@pytest.mark.parametrize("answer", [
    "The production records are in the table.",
    "On the table, the product is Classic Beef.",
    "源表记录可供核对。 The production records are in the table.",
])
async def test_chinese_ask_does_not_display_foreign_model_prose(monkeypatch, answer):
    events, done, prompts, _ = await prose_ask(monkeypatch, answer)
    assert len(prompts) == 1
    assert done["incomplete"] and done["incompleteReason"] == "language_mismatch"
    assert done["charts"] == []
    assert "暂时无法提供可核实的中文答复" in done["answer"]
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]
    assert "the table" not in done["answer"]


@pytest.mark.parametrize("answer", [
    "源表记录可供核对。",
    "Classic Beef 是源表登记的产品名称。",
    "可使用产品编码 A01 核对原始记录。",
    "源表记录包含 kg 单位。",
    "SKU 用于区分产品记录。",
    "源表中保留了 ABC-XL 作为产品编码。",
    "源表中的 OEM 列可用于核对。",
    "记录支持 QA 人员复核。",
    "请以原始 Excel 数据为准。",
    "编号 C01 可用来核对源表的记录。",
])
async def test_chinese_ask_keeps_normal_prose_with_business_terms(monkeypatch, answer):
    _, done, prompts, _ = await prose_ask(monkeypatch, answer)
    assert len(prompts) == 1
    assert done["success"] and not done.get("incomplete") and done["answer"] == answer


@pytest.mark.parametrize("answer", [
    "最畅销：\nPizza con Salame\nFish and Chips",
    "销量前三：\nCheese of the Day：12",
    "Pizza Margherita al Pomodoro\n占比 32%",
    "前三名如下：\n1. Lasagna al Forno\n2. Fish and Chips\n3. Pasta con Pollo",
    "销量排名：\n- **Risotto ai Funghi**\n- **Soup of the Day**",
    "销量如下：\n**Cheese of the Day**：12\n**Pizza con Salame**：8",
    "畅销产品：\n| 产品 | 排位 |\n| --- | --- |\n| Fish and Chips | 第一 |\n| Pasta con Pollo | 第二 |",
    "销量较高的品项是披萨（Pizza Margherita al Pomodoro）和炸鱼（Fish and Chips）。",
    "按名称列出结果：\n> Spaghetti con Aglio e Olio\n> Pie of the Day",
    "销量较高：\n`Fish and Chips`（新菜单原文）",
    "前两名如下：\n- Pizza con Salame (Family Size)\n- Fish and Chips (Large)",
    "**最畅销**\nPizza con Salame：12.5 kg\nFish and Chips：8.2 kg",
    "销量如下：\nThe World Famous Atlantic Cod Fish and Chips：12 kg.",
])
async def test_chinese_ask_keeps_menu_labels(monkeypatch, answer):
    events, done, prompts, _ = await prose_ask(monkeypatch, answer)
    assert len(prompts) == 1
    assert done["success"] and not done.get("incompleteReason")
    assert "".join(value for kind, value in events if kind == "chunk") == done["answer"] == answer


@pytest.mark.parametrize("answer", [
    "The leading item appears in the sales records.\nIt sold more than the other items.",
    "Check the source report before drawing a conclusion",
    "Il prodotto più venduto compare nei dati.\nIl rapporto contiene anche le quantità.",
    "Le vendite di settembre sono riportate nella tabella",
])
async def test_chinese_ask_rejects_whole_foreign_paragraph(monkeypatch, answer):
    events, done, prompts, _ = await prose_ask(monkeypatch, answer)
    assert len(prompts) == 1
    assert done["incomplete"] and done["incompleteReason"] == "language_mismatch"
    assert "".join(value for kind, value in events if kind == "chunk") == done["answer"]
    assert answer.splitlines()[0] not in done["answer"]


@pytest.mark.parametrize("inline_data", [False, True], ids=["direct-text", "inline-data"])
@pytest.mark.parametrize("foreign_tail", [False, True], ids=["normal", "language-mismatch"])
@pytest.mark.parametrize("boundary", ["。", "\n"], ids=["sentence", "line"])
async def test_streams_closed_chinese_sentence_while_model_is_running(monkeypatch, inline_data, foreign_tail, boundary):
    first_chunk_sent = asyncio.Event()
    observed = []
    provider = {}
    prefix = "源表记录已核对" + boundary
    foreign = "The production records are in the table."
    tail = foreign if foreign_tail else "欢迎继续核对。"

    async def tokens():
        yield "源表记录已"
        assert not first_chunk_sent.is_set()
        provider["sentence_ready"] = perf_counter()
        yield "核对" + boundary
        try:
            await asyncio.wait_for(first_chunk_sent.wait(), 0.6)
        except asyncio.TimeoutError:
            pass
        provider["next_chunk"] = perf_counter()
        yield tail
        provider["finished"] = perf_counter()

    def observe(event):
        kind, value = event
        if kind == "chunk":
            observed.append((perf_counter(), value))
            first_chunk_sent.set()

    options = {"allow_tenant_data_fallback": False}
    if inline_data:
        options["data"] = [{"产品": "Classic Beef", "库存": 20}]
    _, done, prompts, _ = await ask(
        monkeypatch, "请概述源表记录。", {}, answer=tokens(), request_options=options,
        observe_event=observe, post=True,
    )
    assert len(prompts) == 1
    sent_at, first = observed[0]
    assert provider["sentence_ready"] <= sent_at < provider["next_chunk"]
    assert first == prefix
    assert "".join(value for _, value in observed) == done["answer"]
    if foreign_tail:
        assert done["incompleteReason"] == "language_mismatch" and done["incomplete"]
        assert foreign not in done["answer"] and "finished" not in provider
    else:
        assert done["success"] and done["answer"] == prefix + tail
        assert sent_at < provider["finished"]


@pytest.mark.parametrize("inline_data", [False, True], ids=["direct-text", "inline-data"])
async def test_exact_business_name_is_allowed_even_with_sentence_punctuation(monkeypatch, inline_data):
    name = "This Is the Pizza That Made Us Famous!"
    options = {"allow_tenant_data_fallback": False}
    if inline_data:
        options["data"] = [{"产品": name, "库存": 20}]
    else:
        # No rows available. The request still provides source field labels.
        options["fields"] = [{"original": name, "standard": "product"}]
    answer = f"最畅销的品项如下：\n{name}\n请到源表核对。"
    events, done, prompts, _ = await ask(
        monkeypatch, "请概述源表记录。", {}, answer=answer, request_options=options, post=True,
    )
    assert len(prompts) == 1
    assert not done.get("incompleteReason")
    assert "".join(value for kind, value in events if kind == "chunk") == done["answer"] == answer


@pytest.mark.parametrize("inline_data", [False, True], ids=["direct-text", "inline-data"])
async def test_stream_keeps_sent_prefix_on_provider_timeout(monkeypatch, inline_data):
    prefix = "已经核对清单。"

    async def tokens():
        yield prefix
        yield "尚未核"
        raise TimeoutError

    options = {"allow_tenant_data_fallback": False}
    if inline_data:
        options["data"] = [{"产品": "Classic Beef", "库存": 20}]
    events, done, prompts, _ = await ask(
        monkeypatch, "请概述源表记录。", {}, answer=tokens(), request_options=options, post=True,
    )
    assert len(prompts) == 1 and done["incompleteReason"] == "provider_incomplete"
    assert done["answer"].startswith(prefix) and "尚未核" not in done["answer"]
    assert "".join(value for kind, value in events if kind == "chunk") == done["answer"]
