"""2026-11-29: the router records which account/model actually answered.

Through the real call_chain / call_chain_stream with the provider HTTP faked (same harness
as test_llm_router_openai_anthropic), so the note is proven on the accepted attempt, not on
a helper call.
"""
import asyncio

import pytest

from common import llm_router
from common.llm_router import SLOT
from smartbi.services.teacher_provenance import ANTHROPIC, OTHER, teacher_provenance
from tests.test_llm_router_openai_anthropic import _Inner, _clean, _install, _only  # noqa: F401

pytestmark = pytest.mark.usefixtures("egress_as_factory_request", "aliyun_enabled_offline")

_ANTHROPIC_ANSWER = {
    "id": "m", "model": "claude-haiku-5-5", "stop_reason": "end_turn",
    "content": [{"type": "text", "text": "冷库是 5 度"}],
    "usage": {"input_tokens": 3, "output_tokens": 2},
}
_OPENAI_ANSWER = {
    "id": "c", "model": "gpt-5.4-nano",
    "choices": [{"index": 0, "finish_reason": "stop", "message": {"role": "assistant", "content": "冷库是 5 度"}}],
    "usage": {"prompt_tokens": 3, "completion_tokens": 2, "total_tokens": 5},
}


def _ask(holder_first=True):
    async def run():
        holder = llm_router.begin_served_capture() if holder_first else None
        await llm_router.call_chain(SLOT.CHAT, {"messages": [{"role": "user", "content": "冷库几度"}],
                                                "max_tokens": 20})
        return holder
    return asyncio.run(run())


def test_call_chain_notes_anthropic(monkeypatch):
    _install(monkeypatch, _Inner(answer=_ANTHROPIC_ANSWER))
    _only(monkeypatch, SLOT.CHAT, ("anthropic", "claude-haiku-5-5"))
    holder = _ask()
    assert holder == {"served_by": "anthropic/claude-haiku-5-5"}
    assert teacher_provenance({"teacher_model": holder["served_by"]}) == ANTHROPIC


def test_call_chain_notes_openai_as_other(monkeypatch):
    _install(monkeypatch, _Inner(answer=_OPENAI_ANSWER))
    _only(monkeypatch, SLOT.CHAT, ("openai", "gpt-5.4-nano"))
    holder = _ask()
    assert holder == {"served_by": "openai/gpt-5.4-nano"}
    assert teacher_provenance({"teacher_model": holder["served_by"]}) == OTHER


def test_without_a_holder_nothing_breaks(monkeypatch):
    _install(monkeypatch, _Inner(answer=_ANTHROPIC_ANSWER))
    _only(monkeypatch, SLOT.CHAT, ("anthropic", "claude-haiku-5-5"))
    assert _ask(holder_first=False) is None


def test_stream_notes_the_provider_that_streamed(monkeypatch):
    lines = [
        'data: {"type":"message_start","message":{"usage":{"input_tokens":3}}}',
        'data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"冷库是 5 度"}}',
        'data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2}}',
        'data: {"type":"message_stop"}',
    ]
    _install(monkeypatch, _Inner(lines=lines))
    _only(monkeypatch, SLOT.CHAT, ("anthropic", "claude-haiku-5-5"))

    async def run():
        holder = llm_router.begin_served_capture()
        events = [ev async for ev in llm_router.call_chain_stream(
            SLOT.CHAT, {"messages": [{"role": "user", "content": "冷库几度"}]})]
        return holder, events

    holder, events = asyncio.run(run())
    assert any(e["type"] == "delta" for e in events)   # the stream really ran
    assert holder == {"served_by": "anthropic/claude-haiku-5-5"}
