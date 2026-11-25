"""Check the real Ask SSE completion and the session upsert together."""

import asyncio
import json
from contextlib import asynccontextmanager
from time import perf_counter
from uuid import uuid4

import pytest

from smartbi.services.chat_session_service import ChatSessionService
from tests.test_upload_ask_stream_delivery import _clean_agg_cache, post  # noqa: F401
from tests.test_weimei_retest_r4 import _Pool


class TransactionalConnection:
    def __init__(self, outcome):
        self.outcome = outcome
        self.pending = None
        self.committed = []
        self.started = None
        self.rolled_back = False

    async def fetchrow(self, *_args):
        return None

    async def fetchval(self, *_args):
        return None

    @asynccontextmanager
    async def transaction(self):
        try:
            yield
        except BaseException:
            self.rolled_back = True
            raise
        else:
            self.committed.extend(self.pending)
        finally:
            self.pending = None

    async def execute(self, sql, *args):
        if "INSERT INTO smart_bi_chat_session" in sql:
            self.started = perf_counter()
            self.pending = json.loads(args[-1])
            return "INSERT 0 1"
        assert "jsonb_array_length" in sql and self.pending is not None
        if self.outcome == "stall":
            await asyncio.Future()
        if self.outcome == "error":
            raise RuntimeError("simulated failure after insert")
        return "UPDATE 1"


@pytest.mark.parametrize("outcome", ["stall", "normal", "error"])
async def test_database_writeback_does_not_break_done(monkeypatch, caplog, outcome):
    database = TransactionalConnection(outcome)
    init = ChatSessionService.__init__
    monkeypatch.setattr(ChatSessionService, "__init__", lambda self, _: init(self, _Pool(database)))
    turn_id = str(uuid4())
    completions = []

    def observe(event):
        if event[0] == "done":
            completions.append((perf_counter(), list(database.committed), database.pending))

    _, done, prompts, _ = await asyncio.wait_for(post(
        monkeypatch, "请概述源表记录。", "MODEL-PROSE", "zh-CN", observe_event=observe,
        plans=[{"intent": "overview"}], request_options={"session_id": str(uuid4()), "turn_id": turn_id},
    ), timeout=5)
    # the displayed answer is the server-rendered overview; that is what gets written back
    answer = done["answer"]
    assert not prompts and done["success"] and "MODEL-PROSE" not in answer and "数据表共" in answer
    [(finished, committed, pending)] = completions
    assert database.started is not None and pending is None
    if outcome == "normal":
        [(written_id, written_answer)] = [(turn["turn_id"], turn["a_summary"]) for turn in committed]
        assert (written_id, written_answer) == (turn_id, answer)
        assert not database.rolled_back
    else:
        assert not committed and database.rolled_back
        if outcome == "stall":
            assert 2 <= finished - database.started < 4
            assert "displayed turn writeback timed out" in caplog.text
        else:
            assert "simulated failure after insert" in caplog.text
