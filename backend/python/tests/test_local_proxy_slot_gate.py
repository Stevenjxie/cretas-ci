"""mini 上的本地模型代理: 27B 只有一个物理槽, 排队要带截止时间 (FABLE-AI-RECURRING-1214 第 1 项)。

CHAT-BUSY-1213 实测: 47 这边 15s 超时走了, mini 上那次生成照样排队跑完 (40–56s), 后面的请求排在没人读的
工作后面一起超时。这里起真的代理 (docs/ops/local-llm-canada-mini/proxy.py 的 H) 和一个会拖时间的假 Ollama,
走真 socket; 只有模型是假的。
"""
import http.client
import importlib.util
import json
import socket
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
        self.stream_requests = []
        self.running = self.peak = 0
        fake = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                tag, seconds = body["messages"][0]["content"].split(":")
                if body.get("stream"):          # 流: 发出状态行和第一块, 然后卡住 (stall) 或直接断开 (break)
                    fake.stream_requests.append(body)
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Transfer-Encoding", "chunked")
                    self.end_headers()
                    self.wfile.write(b"5\r\nhello\r\n")
                    if tag in ("usage", "invalid"):
                        self.wfile.write(b"0\r\n\r\n")
                    self.wfile.flush()
                    if tag == "stall":
                        time.sleep(float(seconds))
                    self.close_connection = True
                    return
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
    def build(gate="1", min_useful_ms="0", min_useful_main_ms=None):
        monkeypatch.setenv("CRETAS_LLM_EXTRA_MODELS", M27)
        monkeypatch.setenv("CRETAS_LLM_SLOT_GATE", gate)
        monkeypatch.setenv("CRETAS_LLM_MIN_USEFUL_MS", min_useful_ms)
        monkeypatch.setenv("CRETAS_LLM_MIN_USEFUL_MS_MAIN", min_useful_ms if min_useful_main_ms is None else min_useful_main_ms)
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
            out = (response.status, json.loads(response.read()), time.monotonic() - began,
                   response.getheader(mod.BUSY_HEADER))
            conn.close()
            if results is not None:
                results[tag] = out
            return out

        def raw_stream(tag, seconds, model, **options):
            """发一个流式请求, 把代理写回来的全部字节原样读完 (不经过 http.client 的解析)。"""
            body = json.dumps({**options, "model": model, "stream": True,
                               "messages": [{"role": "user", "content": f"{tag}:{seconds}"}]}).encode()
            sock = socket.create_connection(proxy.server_address, timeout=15)
            sock.sendall(b"POST /v1/chat/completions HTTP/1.0\r\nAuthorization: Bearer test-token\r\n"
                         b"Content-Type: application/json\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            got = b""
            while True:
                part = sock.recv(4096)
                if not part:
                    break
                got += part
            sock.close()
            return got

        call.raw_stream = raw_stream
        return mod, fake, call

    servers = []
    yield build
    for server in servers:
        server.shutdown()
        server.server_close()


@pytest.mark.parametrize("model", [M27, M8])
def test_stream_usage_only(rig, model):
    _, fake, call = rig()
    response = call.raw_stream("usage", 0, model, stream_options={"include_usage": True, "extra": 1})
    assert b"hello" in response
    request, = fake.stream_requests
    assert request.get("stream_options") == {"include_usage": True}

    call.raw_stream("invalid", 0, model, stream_options={"include_usage": "true"})
    assert len(fake.stream_requests) == 2
    assert "stream_options" not in fake.stream_requests[1]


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
    results = together(call, ("long", 3.0, 9000), ("short", 0.1, 600))
    assert results["long"][0] == 200                              # 必然发生: 长的照常答完
    status, body, took, flag = results["short"]
    assert (status, body, flag) == (503, {"error": "local_busy"}, "busy")
    assert 0.5 <= took < 2.5                                      # 等到自己的截止时间才报忙, 而不是等长的跑完
    time.sleep(0.3)
    assert fake.started == ["long"] and fake.peak == 1            # 短的没有进模型排队


def test_waiters_with_time_left_are_served_in_arrival_order_one_at_a_time(rig):
    _, fake, call = rig()
    results = together(call, ("a", 0.8, 9000), ("b", 0.4, 9000), ("c", 0.4, 9000))
    assert [results[t][0] for t in "abc"] == [200, 200, 200]
    assert fake.started == ["a", "b", "c"] and fake.finished == ["a", "b", "c"] and fake.peak == 1
    assert results["b"][2] >= 0.9 and results["c"][2] >= 1.2       # 确实排了队 (只有下限, 机器慢也不误报)


def test_generation_past_the_deadline_is_cancelled_and_frees_the_slot(rig):
    _, fake, call = rig()
    status, body, took, flag = call("slow", 6.0, deadline_ms=400)
    assert (status, body, flag) == (504, {"error": "deadline_exceeded"}, None) and took < 4.0
    time.sleep(0.2)
    assert fake.aborted == ["slow"] and fake.finished == []       # 上游连接被关, 生成停了
    assert call("next", 0.1, deadline_ms=2000)[0] == 200          # 槽已释放


def test_a_waiter_that_gave_up_does_not_block_the_line(rig):
    _, fake, call = rig()
    results = together(call, ("long", 1.5, 9000), ("quit", 0.1, 400), ("stay", 0.1, 9000))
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
    status, body, _, _ = together(call, ("hold", 1.5, 9000), ("late", 0.1, 400))["late"]   # 27B 在忙
    assert (status, body) == (503, {"error": "local_busy"})
    _, fake_off, call_off = rig(gate="0")
    together(call_off, ("a", 0.8, 9000), ("b", 0.8, 9000))
    assert fake_off.peak == 2


def test_a_slot_that_would_arrive_with_too_little_time_left_is_refused_instead_of_started(rig):
    """复审 P1-a: 排在后面的请求拿到槽时只剩一点时间, 发出去只会得到 504, 路由会记熔断 (两次就又全退成点按钮)。
    剩余时间不够「最小可用时间」就不再等, 回 503 local_busy, 请求不进模型。"""
    _, fake, call = rig(min_useful_ms="2000")
    results = together(call, ("long", 2.5, 9000), ("tail", 6.0, 3500))   # tail 等到 2.5s 才能拿到槽, 只剩 1s
    assert results["long"][0] == 200
    status, body, took, flag = results["tail"]
    assert (status, body, flag) == (503, {"error": "local_busy"}, "busy")
    assert took < 2.4                                              # 在 3.5-min(2, 1.75)=1.75s 就放弃, 没等到槽
    time.sleep(0.3)
    assert fake.started == ["long"] and fake.aborted == []        # tail 从没进模型
    assert call("fits", 0.1, deadline_ms=3500)[0] == 200          # 槽空着时同样的截止时间照常服务


def test_min_useful_time_never_exceeds_half_of_a_short_deadline(rig):
    _, fake, call = rig(min_useful_ms="2000")
    assert call("quick", 0.1, deadline_ms=1000)[0] == 200         # 截止时间本身比最小可用时间短, 空槽仍服务
    # 要排一小会儿队时也一样: 截止 1.5s < 最小可用 2s, 仍肯等到 0.75s, 而不是一来就报忙
    results = together(call, ("hold", 0.4, 9000), ("short", 0.1, 1500))
    assert results["short"][0] == 200 and fake.finished == ["quick", "hold", "short"]


@pytest.mark.parametrize("raw", ["", "abc", "0", "-5", None])
def test_bad_deadline_values_mean_no_deadline(rig, raw):
    mod, _, _ = rig()
    assert mod._deadline_seconds(raw) is None and mod._deadline_seconds("1500") == 1.5
    assert mod._deadline_seconds("999999999") == mod.UPSTREAM_TIMEOUT_S


def test_router_and_proxy_agree_on_the_header_name(rig):
    from common import llm_router
    mod, _, _ = rig()
    assert llm_router._LOCAL_DEADLINE_HEADER == mod.DEADLINE_HEADER


def test_the_8b_gets_its_own_larger_floor_than_the_27b(rig):
    """复审 r3 P2①: 8B 一次决策调用约 2 秒, 只剩 1.5 秒时拿到槽只会 504 (路由器记故障)。8B 用自己的下限。
    同一种排队 (前面 0.6 秒的活, 自己 1500ms 截止): 下限 300ms 的 27B 轮得到, 下限 1200ms→封顶一半 750ms 的 8B 轮不到。"""
    mod, fake, call = rig(min_useful_ms="300", min_useful_main_ms="1200")
    assert mod.MIN_USEFUL_S == 0.3 and mod.MIN_USEFUL_MAIN_S == 1.2
    results, threads = {}, []
    for tag, seconds, deadline, model in [("a27", 0.9, None, M27), ("b27", 0.05, 1500, M27),
                                          ("a8", 0.9, None, M8), ("b8", 0.05, 1500, M8)]:
        thread = threading.Thread(target=call, args=(tag, seconds),
                                  kwargs={"deadline_ms": deadline, "model": model, "results": results})
        thread.start()
        threads.append(thread)
        time.sleep(0.05)
    for thread in threads:
        thread.join(20)
    assert results["b27"][0] == 200                       # 27B: 等到 1.2s 才放弃, 0.9s 时轮到
    assert results["b8"][0] == 503 and results["b8"][3] == "busy" and "b8" not in fake.started   # 8B: 0.75s 就放弃
    assert mod._ms_env("CRETAS_LLM_NOT_SET", 2500) == 2.5


@pytest.mark.parametrize("how,model", [("stall", M27), ("break", M8)])
def test_a_stream_that_dies_after_its_first_chunk_gets_no_second_status_line(rig, how, model):
    """复审 P2 / r3 P2③: 流的状态行和第一块已经发出去之后上游卡住 (超时) 或断开, 代理不能再往正文里写一个
    504/502 状态行。调用方只看到一个状态行, 正文在第一块之后结束。"""
    mod, fake, call = rig()
    mod.UPSTREAM_TIMEOUT_S = 0.4
    got = call.raw_stream(how, 1.5, model)
    assert got.count(b"HTTP/1.") == 1 and got.split(b" ", 2)[1] == b"200"
    assert model == M8 or b"hello" in got                # 8B 这条路按 1024 字节攒着转发, 第一块可能还没发出去
    assert b"deadline_exceeded" not in got and b"upstream_unavailable" not in got
    assert call("after", 0.05, deadline_ms=3000, model=model)[0] == 200   # 槽放掉了
