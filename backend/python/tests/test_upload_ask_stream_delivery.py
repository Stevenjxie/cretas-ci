"""Use the real POST and timestamp events at the ASGI send boundary."""
import asyncio
import json
from pathlib import Path
from time import perf_counter

import pytest

from tests.analysis_cache_fixtures import MemoryCache
from tests.test_general_analysis_answer_grounding import fields
from tests.test_upload_daily_ask import assert_complete, post as post_f006, source_rows  # noqa: F401
from tests.test_weimei_retest_r4 import _clean_agg_cache, ask  # noqa: F401


ROWS = [
    {"日期": "2026-08-08", "产品ID": "A01", "产量kg": 120.0},
    {"日期": "2026-08-08", "产品ID": "C01", "产量kg": 164.16},
]


async def post(monkeypatch, question, answer, locale, **kwargs):
    async def no_matches(*args, **kwargs):
        return []

    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", no_matches)
    cache = MemoryCache()
    monkeypatch.setattr("common.smartbi_analysis_cache.get_cache", lambda: cache)
    return await ask(monkeypatch, question, {71: (ROWS, fields(ROWS))}, sheet_id="71", post=True,
                     answer=answer, locale=locale, **kwargs)


@pytest.mark.parametrize("locale,parts", [
    ("zh-CN", ("2026-08-08 有生产记录。", "产品产量可以在源表核对。", "记录可用于后续复核。")),
    ("en-US", ("The table contains production records for 2026-08-08.",
               "The quantities are listed in the records.", "The source is available for review.")),
    ("it-IT", ("La tabella contiene dati di produzione del 2026-08-08.",
               "Le quantità sono riportate nella tabella.", "I dati sono disponibili per il controllo.")),
])
async def test_verified_sentences_reach_asgi_before_model_finishes(monkeypatch, locale, parts):
    sends, model = [], {}

    async def tokens():
        model["start"] = perf_counter()
        for index, sentence in enumerate(parts):
            await asyncio.sleep(0.06)
            # Split a sentence mid-token and require lookahead past punctuation.
            if index == 0:
                yield sentence[:-3]
                await asyncio.sleep(0.06)
                yield sentence[-3:]
            else:
                yield " " + sentence
        await asyncio.sleep(0.40)
        model["finished"] = perf_counter()

    _, done, prompts, _ = await post(monkeypatch, "请概述源表记录。", tokens(), locale,
                                    observe_event=lambda event: sends.append((perf_counter(), *event)))
    chunks = [(at, text) for at, kind, text in sends if kind == "chunk"]
    assert len(prompts) == 1 and done["success"] and not done.get("incomplete")
    assert len(chunks) >= 2
    assert chunks[0][1] == parts[0]
    assert chunks[0][0] - model["start"] < 0.60 * (model["finished"] - model["start"])
    assert chunks[1][0] < model["finished"] and chunks[1][0] - chunks[0][0] >= 0.035
    prefix = ""
    for _, text in chunks:
        prefix += text
        assert done["answer"].startswith(prefix)
    assert prefix == done["answer"] == " ".join(parts)
    print(locale, {"model_ms": round((model["finished"] - model["start"]) * 1000),
                   "asgi_chunk_ms": [round((at - model["start"]) * 1000) for at, _ in chunks]})


@pytest.mark.parametrize("locale,question,expected", [
    ("zh-CN", "「产量kg」合计多少？", "284.16 kg"),
    ("en-US", "What is the total for «产量kg»?", "284.16 kg"),
    ("it-IT", "Qual è il totale di «产量kg»?", "284,16 kg"),
])
async def test_direct_answer_sends_before_charts_without_calling_model(monkeypatch, locale, question, expected):
    from smartbi.services import upload_daily_ask

    computed, sends = [], []
    aggregate = upload_daily_ask.answer_upload_aggregate

    def observe_computation(*args, **kwargs):
        answer = aggregate(*args, **kwargs)
        computed.append(perf_counter())
        return answer

    monkeypatch.setattr(upload_daily_ask, "answer_upload_aggregate", observe_computation)
    _, done, prompts, plans = await post(monkeypatch, question, "", locale,
                                        observe_event=lambda event: sends.append((perf_counter(), *event)))
    first, _, text = next(item for item in sends if item[1] == "chunk")
    assert done["source"] == "upload_daily_rollup" and not prompts and not plans
    assert expected in text and done["answer"].startswith(text)
    assert 0 <= first - computed[0] < 0.1
    assert first <= next(at for at, event, _ in sends if event == "charts")


@pytest.mark.parametrize("body,keep", [
    ("产品 A01 的数据可按源表复核。\n\n- - **实施期限**：需在 2026-08-08 前完成数据校验。", "完成数据校验"),
    ("2026-08-08 是源表中的生产日期。", "2026-08-08"),
])
async def test_observation_date_is_not_a_verification_deadline(monkeypatch, body, keep):
    events, done, prompts, _ = await post(monkeypatch, "请说明源表记录并给出建议。", body, "zh-CN")
    assert len(prompts) == 1 and keep in done["answer"]
    assert ("2026-08-08" in done["answer"]) == (keep == "2026-08-08")
    assert "".join(text for event, text in events if event == "chunk") == done["answer"]


@pytest.mark.parametrize("locale,observation,advice", [
    ("zh-CN", "2026-08-08 是源表中的生产日期。", "建议核对产品编码。"),
    ("en-US", "The table has production records for 2026-08-08.", "We recommend checking the product codes."),
    ("it-IT", "La tabella riporta le date di produzione del 2026-08-08.", "Si raccomanda di controllare i codici."),
])
async def test_dated_advice_line_waits_for_line_end(monkeypatch, locale, observation, advice):
    events = []
    first_line = f"{observation} {advice}"

    async def tokens():
        yield observation
        yield " " + advice
        assert not [text for kind, text in events if kind == "chunk"]
        yield "\n"
        assert "".join(text for kind, text in events if kind == "chunk") == first_line

    _, done, prompts, _ = await post(monkeypatch, "请概述源表记录。", tokens(), locale, observe_event=events.append)
    assert len(prompts) == 1
    assert done["success"] and not done.get("incomplete")
    assert [kind for kind, _ in events].count("done") == 1 and not any(kind == "error" for kind, _ in events)
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]
    assert done["answer"].strip() == first_line


async def test_late_advice_keeps_the_observation_already_sent(monkeypatch):
    observation = "The table has production records for 2026-08-08."
    context = "Product codes are available in the source."
    advice = "We recommend checking those codes by 2026-08-08."
    sends = []

    async def tokens():
        yield observation
        yield " " + context
        assert [text for kind, text in sends if kind == "chunk"] == [observation]
        yield " " + advice
        assert [text for kind, text in sends if kind == "chunk"] == [observation]

    _, done, prompts, _ = await post(monkeypatch, "Describe the source records.", tokens(), "en-US", observe_event=sends.append)
    assert len(prompts) == 1 and done["success"] and not done.get("incomplete")
    assert "".join(text for kind, text in sends if kind == "chunk") == done["answer"]
    assert done["answer"] == f"{observation} {context} We recommend checking those codes as scheduled by the factory."


@pytest.mark.parametrize("complete", [False, True], ids=["provider-truncated", "wrong-language-tail"])
async def test_unverified_tail_cannot_replace_verified_prefix(monkeypatch, complete):
    prefix = "The production records are available in the table."
    tail = " 这段混入另一种语言并且伪造数值999999。" if complete else " The product reached an unverified 999999 kg"
    sends = []

    async def tokens():
        yield prefix
        yield tail
        assert [text for kind, text in sends if kind == "chunk"] == [prefix]

    events, done, prompts, _ = await post(monkeypatch, "请概述源表记录。", tokens(), "en-US", complete=complete,
                                         observe_event=sends.append)
    assert len(prompts) == 1 and done["success"] and done["incomplete"]
    assert done["answer"].startswith(prefix) and "999999" not in done["answer"]
    assert "The complete answer could not be verified" in done["answer"]
    assert "".join(text for event, text in events if event == "chunk") == done["answer"]
    assert not any(event == "error" for event, _ in events)


Q1_RECORDINGS = json.loads((Path(__file__).parent / "fixtures" / "upload_ask_2101_q1.json").read_text(encoding="utf-8"))


@pytest.mark.parametrize("case", Q1_RECORDINGS, ids=lambda case: f"{case['locale']}-Q1-run{case['run']}")
async def test_f006_q1_recorded_regressions(monkeypatch, source_rows, case):
    events, done, prompts, plans = await post_f006(
        monkeypatch, case["question"], source_rows, locale=case["locale"], answer=case["body"],
        complete=case["complete"],
    )
    answer = done["answer"]
    if case["locale"] == "en-US" and case["run"] == 1:
        assert not done.get("incomplete") and "35,640.00 kg" in answer
    elif case["locale"] == "en-US":
        assert "164.16" not in answer and "A01" not in answer
    else:
        assert "实施期限" not in answer and "完成数据校验" not in answer
    assert_complete(events, done)
    assert not prompts and not plans and done["source"] == "upload_daily_rollup"
    assert "35,640.00 kg" in answer and "2026-08-08" in answer  # source range remains visible
