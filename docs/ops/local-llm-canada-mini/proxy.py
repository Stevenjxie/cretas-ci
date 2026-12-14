#!/usr/bin/env python3
"""Cretas local-LLM auth proxy (canada-mini). Loopback only, bearer-token.

  client (47, through the reverse tunnel) -> 127.0.0.1:11500 -> ollama 127.0.0.1:11434

Only POST /v1/chat/completions and GET /v1/models are forwarded. Optional comma-separated
CRETAS_LLM_EXTRA_MODELS enables extra models; CRETAS_LLM_EXTRA_KEEP_ALIVE defaults to 30m.
Rollback: unset both environment variables and restart the launchd service; optionally run
`ollama rm qwen3.8:27b-cretas16k` to remove the extra model.
Every chat request gets reasoning_effort=none (qwen3 otherwise spends the budget on hidden
thinking and returns empty content) and has cloud-only fields dropped. A background thread
keeps 8B and the configured Canada 27B resident (keep_alive=-1). A cold 27B returns
503 immediately so the router can fall back to 8B while the background thread warms it.
Token: ~/cretas-llm/token (0600). Nothing here ever prints the token.

Physical slot gate (2026-12-14). Ollama serves the 27B with NUM_PARALLEL=1 and queues up to 512
requests behind it; the callers on 47 give up after their own timeout, but the queued work still
ran to completion and the next request waited behind work nobody was reading. Now every request
for the 8B or the 27B takes that model's one slot here, in arrival order, before it is sent to Ollama
(since 12-14 the decision layer runs on the 8B, one call ~2s, so it queues too):
  * `X-Cretas-Deadline-Ms: N` = the caller stops waiting N ms from now. No slot while there is
    still enough time left to be useful (27B: CRETAS_LLM_MIN_USEFUL_MS, default 1500; 8B:
    CRETAS_LLM_MIN_USEFUL_MS_MAIN, default 2500; never more than half of N) -> 503 `local_busy` with `X-Cretas-Slot: busy`, nothing is sent to Ollama. A slot that
    arrives with less than that left would only produce a 504 the router counts as a failure. Non-streaming: no answer by then -> the upstream
    connection is closed (Ollama stops generating) and the caller gets 504 `deadline_exceeded`.
  * No header (streams): waits for the slot as it used to wait inside Ollama, up to 300s.
A 503 `local_busy` means "never reached the model": the router does not count it as a failure.
Other extra models are not gated. Rollback: CRETAS_LLM_SLOT_GATE=0 and restart the launchd service.
"""
import hmac
import http.client
import json
import os
import socket
import threading
import time
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

LISTEN = ("127.0.0.1", 11500)
OLLAMA = ("127.0.0.1", 11434)
MODEL = os.environ.get("CRETAS_LLM_MODEL", "qwen3:8b")
EXTRA_MODELS = tuple(dict.fromkeys(m.strip() for m in os.environ.get("CRETAS_LLM_EXTRA_MODELS", "").split(",") if m.strip() and m.strip() != MODEL))
EXTRA_KEEP_ALIVE = os.environ.get("CRETAS_LLM_EXTRA_KEEP_ALIVE", "30m")
WARM_EXTRA_MODEL = "qwen3.8:27b-cretas16k"
TOKEN = open(os.path.expanduser("~/cretas-llm/token"), encoding="utf-8").read().strip()
MAX_BODY = 512 * 1024
DEADLINE_HEADER = "X-Cretas-Deadline-Ms"
BUSY_HEADER = "X-Cretas-Slot"
UPSTREAM_TIMEOUT_S = 300.0


def _ms_env(key, default):
    try:
        return max(0.0, int(os.environ.get(key, str(default))) / 1000.0)
    except ValueError:
        return default / 1000.0


MIN_USEFUL_S = _ms_env("CRETAS_LLM_MIN_USEFUL_MS", 1500)
# The 8B answers a decision call in about 2 s; handing it a slot with 1.5 s left only produces a 504,
# which the router counts toward its breaker. So the main model gets its own, larger floor.
MIN_USEFUL_MAIN_S = _ms_env("CRETAS_LLM_MIN_USEFUL_MS_MAIN", 2500)
SLOT_GATE = os.environ.get("CRETAS_LLM_SLOT_GATE", "1").strip() != "0"
DROP = {"enable_thinking", "thinking_budget", "logprobs", "top_logprobs", "response_format_ext"}


def _resident_models():
    conn = http.client.HTTPConnection(*OLLAMA, timeout=0.5)
    try:
        conn.request("GET", "/api/ps")
        response = conn.getresponse()
        if response.status != 200:
            raise OSError(f"ollama /api/ps returned {response.status}")
        return {model["name"] for model in json.loads(response.read())["models"]}
    finally:
        conn.close()


def _warm_model(model):
    conn = http.client.HTTPConnection(*OLLAMA, timeout=180)
    try:
        body = json.dumps({"model": model, "prompt": "", "keep_alive": -1})
        conn.request("POST", "/api/generate", body, {"Content-Type": "application/json"})
        response = conn.getresponse()
        response.read()
        if response.status != 200:
            raise OSError(f"ollama warmup returned {response.status} for {model}")
    finally:
        conn.close()


def _warm():
    # Re-assert keep_alive each cycle. An empty generate is a no-op once resident.
    while True:
        try:
            if WARM_EXTRA_MODEL not in EXTRA_MODELS:
                _warm_model(MODEL)
            else:
                resident = _resident_models()
                if resident <= {MODEL, WARM_EXTRA_MODEL}:
                    _warm_model(MODEL)
                    _warm_model(WARM_EXTRA_MODEL)
                else:
                    # Refresh resident models without loading a third runner.
                    for model in (MODEL, WARM_EXTRA_MODEL):
                        if model in resident:
                            _warm_model(model)
        except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError) as exc:
            print(f"ollama warmup: {type(exc).__name__}", flush=True)
        time.sleep(60)


class Slot:
    """One physical runner slot, handed out in arrival order. A waiter that runs out of time leaves the line."""

    def __init__(self):
        self._cond = threading.Condition()
        self._line = deque()
        self._held = False

    def acquire(self, timeout):
        ticket = object()
        end = time.monotonic() + timeout
        with self._cond:
            self._line.append(ticket)
            try:
                while self._held or self._line[0] is not ticket:
                    left = end - time.monotonic()
                    if left <= 0:
                        return False
                    self._cond.wait(left)
                self._held = True
                return True
            finally:
                self._line.remove(ticket)
                self._cond.notify_all()

    def release(self):
        with self._cond:
            self._held = False
            self._cond.notify_all()

    def waiting(self):
        with self._cond:
            return len(self._line)


SLOTS = {MODEL: Slot(), WARM_EXTRA_MODEL: Slot()}  # one runner slot per model


def _deadline_seconds(raw):
    """Header value in ms -> seconds the caller will still wait; None when absent or not a sane number."""
    try:
        seconds = int(str(raw).strip()) / 1000.0
    except (TypeError, ValueError):
        return None
    return min(seconds, UPSTREAM_TIMEOUT_S) if seconds > 0 else None


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *a):  # one line, no headers, no body
        print("%s %s" % (self.command, self.path), flush=True)

    def _send(self, code, obj, headers=()):
        b = json.dumps(obj).encode()
        self.send_response(code)
        for name, value in headers:
            self.send_header(name, value)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(b)))
        self.end_headers()
        self.wfile.write(b)

    def _authed(self):
        got = self.headers.get("Authorization", "")
        return hmac.compare_digest(got.encode(), ("Bearer " + TOKEN).encode())

    def do_GET(self):
        if not self._authed():
            return self._send(401, {"error": "unauthorized"})
        if self.path == "/v1/models":
            return self._send(200, {"object": "list", "data": [{"id": model, "object": "model"} for model in (MODEL, *EXTRA_MODELS)]})
        if self.path == "/health":
            return self._send(200, {"ok": True, "model": MODEL})
        self._send(404, {"error": "not_found"})

    def do_POST(self):
        if not self._authed():
            return self._send(401, {"error": "unauthorized"})
        if self.path != "/v1/chat/completions":
            return self._send(404, {"error": "not_found"})
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0 or n > MAX_BODY:
            return self._send(413, {"error": "bad_length"})
        try:
            req = json.loads(self.rfile.read(n))
        except Exception:
            return self._send(400, {"error": "bad_json"})
        model = req.get("model")
        if model not in (MODEL, *EXTRA_MODELS):
            return self._send(400, {"error": "model_not_served", "served": MODEL})
        if model == WARM_EXTRA_MODEL:
            try:
                ready = model in _resident_models()
            except (OSError, http.client.HTTPException, ValueError, KeyError, TypeError):
                ready = False
            if not ready:
                return self._send(503, {"error": "model_warming"})
            req["keep_alive"] = -1
        elif model in EXTRA_MODELS:
            req.setdefault("keep_alive", EXTRA_KEEP_ALIVE)
        for k in DROP:
            req.pop(k, None)
        req.setdefault("reasoning_effort", "none")
        req["stream"] = bool(req.get("stream"))
        options = req.pop("stream_options", None)
        if req["stream"] and isinstance(options, dict) and options.get("include_usage") is True:
            req["stream_options"] = {"include_usage": True}
        started = time.monotonic()
        budget = _deadline_seconds(self.headers.get(DEADLINE_HEADER))
        slot = SLOTS.get(model) if SLOT_GATE else None
        # Stop waiting while a useful amount of the caller's time is still left: a slot handed over
        # with less than that only yields a 504, which the router counts toward its breaker.
        useful = MIN_USEFUL_MAIN_S if model == MODEL else MIN_USEFUL_S
        wait = UPSTREAM_TIMEOUT_S if budget is None else budget - min(useful, budget / 2)
        if slot is not None and not slot.acquire(wait):
            print("slot busy model=%s waited_ms=%d waiting=%d" % (model, (time.monotonic() - started) * 1000, slot.waiting()), flush=True)
            return self._send(503, {"error": "local_busy"}, [(BUSY_HEADER, "busy")])
        try:
            self._forward(req, model, budget, started)
        finally:
            if slot is not None:
                slot.release()

    def _forward(self, req, model, budget, started):
        timeout = UPSTREAM_TIMEOUT_S
        if budget is not None and not req["stream"]:
            # What is left of the caller's patience after the wait for the slot. Closing the upstream
            # connection at that point is what makes Ollama stop generating.
            timeout = max(0.05, budget - (time.monotonic() - started))
        up = http.client.HTTPConnection(*OLLAMA, timeout=timeout)
        answering = False
        try:
            up.request("POST", "/v1/chat/completions", json.dumps(req), {"Content-Type": "application/json"})
            r = up.getresponse()
            data = None if req["stream"] else r.read()  # before any header goes out: a timeout here can still answer 504
            answering = True
            self.send_response(r.status)
            self.send_header("Content-Type", r.getheader("Content-Type", "application/json"))
            if req["stream"]:
                self.send_header("Transfer-Encoding", "chunked")
                self.end_headers()
                while True:
                    chunk = r.read1(1024) if model == WARM_EXTRA_MODEL else r.read(1024)
                    if not chunk:
                        break
                    self.wfile.write(b"%x\r\n" % len(chunk) + chunk + b"\r\n")
                    self.wfile.flush()
                self.wfile.write(b"0\r\n\r\n")
            else:
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
        except socket.timeout:
            up.close()
            print("deadline exceeded after_ms=%d" % ((time.monotonic() - started) * 1000), flush=True)
            try:
                if not answering:  # a stream whose body is already open cannot take a second status line
                    self._send(504, {"error": "deadline_exceeded"})
            except Exception:
                pass
        except Exception:
            try:
                if not answering:
                    self._send(502, {"error": "upstream_unavailable"})
            except Exception:
                pass
        finally:
            up.close()


if __name__ == "__main__":
    threading.Thread(target=_warm, daemon=True).start()
    ThreadingHTTPServer(LISTEN, H).serve_forever()
