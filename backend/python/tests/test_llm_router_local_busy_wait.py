import asyncio
import logging
import re
import time

import httpx
import pytest

from common import llm_router as r

pytestmark = pytest.mark.usefixtures("egress_as_factory_request")
PAIRS = [("local_canada", "qwen3:8b"), ("local_canada", "test-27b")]
PAYLOAD = {"messages": [{"role": "user", "content": "hello"}]}


@pytest.fixture(autouse=True)
def setup(monkeypatch):
    monkeypatch.setenv("LLM_LOCAL_CANADA_API_KEY", "test")
    monkeypatch.setenv("LLM_LOCAL_BUSY_WAIT_S", "0.8")
    monkeypatch.setattr(r, "_local_inflight", {})
    monkeypatch.setitem(r.SLOT_MODELS, r.SLOT.CHAT, PAIRS)
    monkeypatch.setattr(r, "_refuse_reason", lambda *a: None)
    monkeypatch.setattr(r, "_cb_should_skip", lambda *a: False)
    monkeypatch.setattr(r, "_quota_should_skip", lambda *a: False)
    monkeypatch.setattr(r, "_log_cache_and_record_budget", lambda *a: None)
    class Client:
        async def post(self, url, **kwargs):
            return httpx.Response(200, json={"choices": [{"message": {"content": "working response"}}]}, request=httpx.Request("POST", url))
    monkeypatch.setattr(r, "_client_for", lambda account: Client())


def occupy():
    for pair in PAIRS:
        assert r._local_try_acquire(pair)


def test_released_candidates_are_retried(monkeypatch, caplog):
    async def run():
        occupy()
        async def release():
            await asyncio.sleep(0.5)
            for pair in PAIRS:
                r._local_release(pair)
        task = asyncio.create_task(release())
        try:
            return await r.call_chain(r.SLOT.CHAT, PAYLOAD)
        finally:
            await task
    with caplog.at_level(logging.INFO):
        assert asyncio.run(run())["choices"]
    assert any(int(x) > 0 for x in re.findall(r"waited_ms=(\d+)", caplog.text))


@pytest.mark.parametrize("budget,deadline,lower,upper", [(0.6, None, 0.5, 1.2), (0, None, 0, 0.2), (2, 0.25, 0.2, 0.7)])
def test_busy_budget_and_deadline(monkeypatch, budget, deadline, lower, upper):
    monkeypatch.setenv("LLM_LOCAL_BUSY_WAIT_S", str(budget))
    occupy()
    start = time.monotonic()
    with pytest.raises(r.LLMChainExhausted, match="local_busy"):
        asyncio.run(r.call_chain(r.SLOT.CHAT, PAYLOAD, total_timeout=deadline))
    assert lower <= time.monotonic() - start < upper


def test_nonlocal_failure_does_not_wait(monkeypatch):
    cloud = ("aliyun_a", "test-cloud")
    other = ("aliyun_c", "test-error")
    monkeypatch.setitem(r.SLOT_MODELS, r.SLOT.CHAT, [cloud, other, PAIRS[0]])
    monkeypatch.setattr(r, "_quota_should_skip", lambda key: key.startswith("aliyun_a"))
    monkeypatch.setattr(r, "_provider_config", lambda account: ("http://example.test", "key"))
    class FailedClient:
        async def post(self, *args, **kwargs):
            raise httpx.ConnectError("failure")
    monkeypatch.setattr(r, "_client_for", lambda account: FailedClient())
    occupy()
    start = time.monotonic()
    with pytest.raises(r.LLMChainExhausted, match="quota_skip") as exc:
        asyncio.run(r.call_chain(r.SLOT.CHAT, PAYLOAD))
    assert "ConnectError" in str(exc.value)
    assert time.monotonic() - start < 0.3
