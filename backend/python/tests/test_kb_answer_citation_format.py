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
    assert result.answer.startswith("负责人是小林[1]。")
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


def test_citations_are_numbered_in_first_appearance_order_and_show_articles():
    async def retrieve(_):
        return [KbDoc(42106, "食品安全法", "召回制度。"),
                KbDoc(42108, "召回办法", "第九条 召回分三级。")]

    async def chat(*_):
        return LlmReply("召回分三级[42108][42106]，见[42108]。", "mac-mini", "test")

    result = asyncio.run(answer_question("q", retrieve, chat))
    assert result.answer == "召回分三级[1][2]，见[1]。\n依据：[1]《召回办法》第九条；[2]《食品安全法》"
    assert [(c["id"], c["n"], c["articles"]) for c in result.citations] == [
        (42108, 1, ["第九条"]), (42106, 2, [])]
    assert result.cited_articles == ["第九条"]


def test_unknown_marker_is_removed_before_number_validation():
    async def retrieve(_):
        return [KbDoc(42108, "召回办法", "召回分三级。")]

    async def chat(*_):
        return LlmReply("召回分三级[42108][900000001]", "mac-mini", "test")

    result = asyncio.run(answer_question("q", retrieve, chat))
    assert result.answer == "召回分三级[1]\n依据：[1]《召回办法》"


def test_unknown_marker_does_not_hide_unsupported_quantity():
    async def retrieve(_):
        return [KbDoc(42108, "召回办法", "召回分三级。")]

    async def chat(*_):
        return LlmReply("召回分三级，36小时内启动[42108][900000001]", "mac-mini", "test")

    assert asyncio.run(answer_question("q", retrieve, chat)).reason == "numbers_not_in_sources"


def test_multiple_articles_are_not_all_claimed_as_support():
    async def retrieve(_):
        return [KbDoc(3, "法规", "第九条 召回分三级。第十条 应当记录。")]

    async def chat(*_):
        return LlmReply("召回分三级[3]。", "mac-mini", "test")

    result = asyncio.run(answer_question("q", retrieve, chat))
    assert result.answer == "召回分三级[1]。\n依据：[1]《法规》"
    assert result.citations[0]["articles"] == []
    assert result.cited_articles == ["第九条", "第十条"]
