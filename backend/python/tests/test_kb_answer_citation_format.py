import asyncio

import pytest

from llm.kb_answer.service import KbDoc, LlmReply, answer_question


@pytest.mark.parametrize("citation", ["[条目id=3]", "[条目id:3]", "[条目3]", "[id=3]", "【3】"])
def test_citation_variants_are_normalized_before_validation(citation):
    async def retrieve(_):
        return [KbDoc(id=3, title="记录", content="负责人是小林。")]

    async def chat(*_):
        return LlmReply("负责人是小林" + citation + "。", "mac-mini", "qwen3:8b")

    result = asyncio.run(answer_question("负责人是谁？", retrieve, chat))
    assert result.reason == "ok"
    assert result.answer.startswith("负责人是小林[3]。")
    assert [item["id"] for item in result.citations] == [3]


@pytest.mark.parametrize("citation", ["[条目id=99]", "[条目id:99]", "[条目99]", "[id=99]", "【99】"])
def test_unknown_citation_variants_are_rejected(citation):
    async def retrieve(_):
        return [KbDoc(id=3, title="记录", content="负责人是小林。")]

    async def chat(*_):
        return LlmReply("负责人是小林" + citation, "mac-mini", "qwen3:8b")

    assert asyncio.run(answer_question("q", retrieve, chat)).reason == "no_valid_citation"


def test_bracketed_number_followed_by_unit_still_requires_source():
    async def retrieve(_):
        return [KbDoc(id=24, title="记录", content="负责人是小林。")]

    async def chat(*_):
        return LlmReply("期限为[24]个月[24]", "mac-mini", "qwen3:8b")

    assert asyncio.run(answer_question("q", retrieve, chat)).reason == "numbers_not_in_sources"
