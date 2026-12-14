"""mini 上的本地模型代理: 27B 只有一个物理槽, 排队要带截止时间 (FABLE-AI-RECURRING-1214 第 1 项)。

CHAT-BUSY-1213 实测: 47 这边 15s 超时走了, mini 上那次生成照样排队跑完 (40–56s), 后面的请求排在没人读的
工作后面一起超时。这里起真的代理 (docs/ops/local-llm-canada-mini/proxy.py 的 H) 和一个会拖时间的假 Ollama,
走真 socket; 只有模型是假的。
"""
import http.client
import importlib.util
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

import pytest

M27 = "qwen3.8:27b-cretas16k"
M8 = "qwen3:8b"


class FakeOllama:
    """记下每次生成的开始/结束/是否被对方断开; 同一时刻在跑几个。"""

    def __init__(self):
        self.lock = threading.Lock()
        self.started, self.finished, self.aborted = [], [], []
        self.running = self.peak = 0
        fake = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                tag, seconds = body["messages"][0]["content"].split(":")
                with fake.lock:
                    fake.started.append(tag)
                    fake.running += 1
                    fake.peak = max(fake.peak, fake.running)
                try:
                    end = time.monotonic() + float(seconds)
                    self.connection.settimeout(0.02)
                    while time.monotonic() < end:
                        try:
                            if self.connection.recv(1) == b"":      # 对方关了连接 = Ollama 的取消信号
                                with fake.lock:
                                    fake.aborted.append(tag)
                                return
                        except OSError:
                            pass
                    data = json.dumps({"tag": tag}).encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(data)))
                    self.end_headers()
                    self.wfile.write(data)
                    with fake.lock:
                        fake.finished.append(tag)
                finally:
                    with fake.lock:
                        fake.running -= 1

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        threading.Thread(target=self.server.serve_forever, daemon=True).start()


@pytest.fixture
def rig(monkeypatch):
    def build(gate="1"):
        monkeypatch.setenv("CRETAS_LLM_EXTRA_MODELS", M27)
        monkeypatch.setenv("CRETAS_LLM_SLOT_GATE", gate)
        path = Path(__file__).resolve().parents[3] / "docs/ops/local-llm-canada-mini/proxy.py"
        spec = importlib.util.spec_from_file_location("local_proxy_slot_gate", path)
        mod = importlib.util.module_from_spec(spec)
        with mock.patch("builtins.open", mock.mock_open(read_data="test-token")):
            spec.loader.exec_module(mod)
        fake = FakeOllama()
        servers.append(fake.server)
        mod.OLLAMA = fake.server.server_address
        monkeypatch.setattr(mod, "_resident_models", lambda: {M8, M27})
        proxy = ThreadingHTTPServer(("127.0.0.1", 0), mod.H)
        proxy.daemon_threads = True
        servers.append(proxy)
        threading.Thread(target=proxy.serve_forever, daemon=True).start()

        def call(tag, seconds, *, deadline_ms=None, model=M27, results=None):
            conn = http.client.HTTPConnection(*proxy.server_address, timeout=15)
            headers = {"Authorization": "Bearer test-token", "Content-Type": "application/json"}
            if deadline_ms is not None:
                headers[mod.DEADLINE_HEADER] = str(deadline_ms)
            began = time.monotonic()
            conn.request("POST", "/v1/chat/completions", json.dumps(
                {"model": model, "messages": [{"role": "user", "content": f"{tag}:{seconds}"}]}), headers)
            response = conn.getresponse()
            out = (response.status, json.loads(response.read()), time.monotonic() - began)
            conn.close()
            if results is not None:
                results[tag] = out
            return out

        return mod, fake, call

    servers = []
    yield build
    for server in servers:
        server.shutdown()
        server.server_close()


def together(call, *jobs):
    """jobs: (tag, seconds, deadline_ms); 依次间隔 0.1s 发出, 保证到达顺序。"""
    results, threads = {}, []
    for tag, seconds, deadline in jobs:
        thread = threading.Thread(target=call, args=(tag, seconds), kwargs={"deadline_ms": deadline, "results": results})
        thread.start()
        threads.append(thread)
        time.sleep(0.1)
    for thread in threads:
        thread.join(20)
    return results


def test_short_deadline_behind_a_long_job_is_refused_and_never_reaches_the_model(rig):
    _, fake, call = rig()
    results = together(call, ("long", 1.0, 5000), ("short", 0.1, 300))
    assert results["long"][0] == 200                              # 必然发生: 长的照常答完
    status, body, took = results["short"]
    assert (status, body) == (503, {"error": "local_busy"}) and 0.25 <= took < 0.9   # 等到自己的截止时间才报忙
    time.sleep(0.3)
    assert fake.started == ["long"] and fake.peak == 1            # 短的没有进模型排队


def test_waiters_with_time_left_are_served_in_arrival_order_one_at_a_time(rig):
    _, fake, call = rig()
    results = together(call, ("a", 0.4, 5000), ("b", 0.2, 5000), ("c", 0.2, 5000))
    assert [results[t][0] for t in "abc"] == [200, 200, 200]
    assert fake.started == ["a", "b", "c"] and fake.finished == ["a", "b", "c"] and fake.peak == 1
    assert results["b"][2] >= 0.45 and results["c"][2] >= 0.55     # 确实排了队


def test_generation_past_the_deadline_is_cancelled_and_frees_the_slot(rig):
    _, fake, call = rig()
    status, body, took = call("slow", 3.0, deadline_ms=300)
    assert (status, body) == (504, {"error": "deadline_exceeded"}) and took < 1.5
    time.sleep(0.2)
    assert fake.aborted == ["slow"] and fake.finished == []       # 上游连接被关, 生成停了
    assert call("next", 0.1, deadline_ms=2000)[0] == 200          # 槽已释放


def test_a_waiter_that_gave_up_does_not_block_the_line(rig):
    _, fake, call = rig()
    results = together(call, ("long", 0.6, 5000), ("quit", 0.1, 200), ("stay", 0.1, 5000))
    assert results["quit"][0] == 503 and results["stay"][0] == 200
    assert fake.started == ["long", "stay"]


def test_no_header_keeps_waiting_like_before_but_still_one_at_a_time(rig):
    _, fake, call = rig()
    results = together(call, ("a", 0.4, None), ("b", 0.1, None))
    assert [results[t][0] for t in "ab"] == [200, 200] and fake.peak == 1 and fake.finished == ["a", "b"]


def test_each_model_has_its_own_slot_and_the_off_switch_removes_the_gate(rig):
    mod, fake, call = rig()
    results = {}
    jobs = [("x", M8), ("y", M8), ("z", M27)]
    threads = [threading.Thread(target=call, args=(t, 0.4), kwargs={"model": m, "results": results}) for t, m in jobs]
    [t.start() for t in threads]; [t.join(10) for t in threads]
    assert [results[t][0] for t in "xyz"] == [200, 200, 200]
    assert fake.peak == 2                                          # 8B 两个串行, 27B 同时在跑
    assert set(mod.SLOTS) == {M8, M27}
    status, body, _ = together(call, ("hold", 0.6, 5000), ("late", 0.1, 200))["late"]   # 27B 在忙
    assert (status, body) == (503, {"error": "local_busy"})
    _, fake_off, call_off = rig(gate="0")
    together(call_off, ("a", 0.4, 5000), ("b", 0.4, 5000))
    assert fake_off.peak == 2


@pytest.mark.parametrize("raw", ["", "abc", "0", "-5", None])
def test_bad_deadline_values_mean_no_deadline(rig, raw):
    mod, _, _ = rig()
    assert mod._deadline_seconds(raw) is None and mod._deadline_seconds("1500") == 1.5
    assert mod._deadline_seconds("999999999") == mod.UPSTREAM_TIMEOUT_S


def test_router_and_proxy_agree_on_the_header_name(rig):
    from common import llm_router
    mod, _, _ = rig()
    assert llm_router._LOCAL_DEADLINE_HEADER == mod.DEADLINE_HEADER
