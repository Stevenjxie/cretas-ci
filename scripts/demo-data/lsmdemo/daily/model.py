"""Call only the Aurora loopback Ollama daemon, yielding resources to F006."""

import json
import runpy
import socket
import threading
import time
from http.client import HTTPConnection, HTTPException
from pathlib import Path

from plan import InvalidPlan, SCHEMA, prompt, unique_json, validate


MODELS = ("qwen3.5:27b", "qwen3:14b")
PORT = 11434
GUARD_FILE = Path(__file__).resolve().parents[4] / "scripts/ops/aurora_chart_gateway.py"


# Another Aurora workload held Ollama from about 21:00 to 00:41 Shanghai on 2026-12-01/02, so a
# single admission check failed every scheduled attempt. Wait a bounded time for the daemon to
# become idle instead, and keep the guard's reason in the audit.
ADMISSION_WAIT_SECONDS = 30 * 60
ADMISSION_POLL_SECONDS = 30


class ModelUnavailable(RuntimeError):
    pass


def admit(guard, *, wait_seconds=ADMISSION_WAIT_SECONDS, poll_seconds=ADMISSION_POLL_SECONDS,
          sleep=time.sleep, clock=time.monotonic):
    """Return the idle F006 gateway revision once Ollama may be used; never preempt F006."""
    deadline = clock() + wait_seconds
    waited = 0
    while True:
        try:
            revision = guard["idle_gateway_revision"]()
            guard["require_memory"](65)
            guard["require_empty_ollama"]()
            if guard["idle_gateway_revision"]() != revision:
                raise guard["Busy"]("f006_gateway_changed")
            return revision
        except guard["Busy"] as busy:
            reason = str(busy) or "busy"
        except Exception as exc:
            reason = f"admission check failed ({type(exc).__name__})"
        if clock() >= deadline:
            raise ModelUnavailable(f"local model busy after {waited} s wait: {reason}") from None
        sleep(poll_seconds)
        waited += poll_seconds


def tags(port=PORT):
    conn = HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        conn.request("GET", "/api/tags")
        with conn.getresponse() as response:
            if response.status != 200:
                raise ModelUnavailable("local model inventory rejected the request")
            data = json.loads(response.read(256 * 1024))
        return {item["name"] for item in data["models"]
                if item.get("digest") and not item.get("remote_host") and not item.get("remote_model")}
    except (OSError, HTTPException, ValueError, KeyError, TypeError):
        raise ModelUnavailable("local model inventory unavailable") from None
    finally:
        conn.close()


def query(tag, message, schema):
    guard = runpy.run_path(str(GUARD_FILE))
    deadline = time.monotonic() + 240
    done = threading.Event()
    interrupted = threading.Event()
    conn = HTTPConnection("127.0.0.1", PORT, timeout=240)
    watcher = None
    try:
        revision = admit(guard)
        deadline = time.monotonic() + 240
        conn.connect()
        upstream = conn.sock

        def monitor():
            while not done.wait(0.25):
                try:
                    guard["require_idle_f006_socket"]()
                    guard["require_memory"](15)
                    if time.monotonic() >= deadline or guard["idle_gateway_revision"]() != revision:
                        raise ModelUnavailable("F006 admission changed or inference deadline expired")
                except Exception:
                    interrupted.set()
                    try:
                        upstream.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    return

        watcher = threading.Thread(target=monitor)
        watcher.start()
        body = {"model": tag, "messages": [{"role": "user", "content": message}], "format": schema,
                "stream": True, "think": False, "keep_alive": 0,
                "options": {"num_ctx": 4608, "num_batch": 32, "num_predict": 2400, "temperature": 0.3}}
        conn.request("POST", "/api/chat", json.dumps(body).encode(), {"Content-Type": "application/json"})
        pieces = []
        total = 0
        with conn.getresponse() as response:
            if response.status != 200:
                raise ModelUnavailable("local model rejected inference")
            while line := response.readline(64 * 1024):
                total += len(line)
                if total > 3 * 1024 * 1024:
                    raise InvalidPlan("model response exceeded the output limit")
                chunk = json.loads(line)
                if chunk.get("model") != tag or chunk.get("error") or interrupted.is_set():
                    raise ModelUnavailable("model identity or runtime guard failed")
                pieces.append(chunk.get("message", {}).get("content", ""))
                if chunk.get("done"):
                    if chunk.get("done_reason") != "stop":
                        raise InvalidPlan("model output did not complete")
                    return "".join(pieces)
        raise ModelUnavailable("local model stream ended without completion")
    except (InvalidPlan, ModelUnavailable):
        raise
    except Exception as exc:
        reason = "preempted by F006" if interrupted.is_set() else type(exc).__name__
        raise ModelUnavailable(f"local inference unavailable or preempted ({reason})") from None
    finally:
        done.set()
        conn.close()
        if watcher:
            watcher.join()


def generate(day, catalog, history, audit, *, list_tags=tags, infer=query):
    installed = list_tags()
    candidates = [tag for tag in MODELS if tag in installed]
    if not candidates:
        raise ModelUnavailable("no approved local model installed")
    properties = SCHEMA["properties"]
    events = properties["events"]
    targets = {kind: catalog["event_targets"][kind] for kind in events["properties"]
               if catalog["event_targets"].get(kind)}
    # Constrain Ollama's output to the same event choices offered in the prompt.
    # The execution validator still checks the original plan against the full live catalog.
    model_properties = {key: value for key, value in properties.items() if key != "events"}
    if targets:
        model_properties["events"] = {**events, "properties": {kind: {"enum": names} for kind, names in targets.items()}}
    schema = {**SCHEMA, "properties": model_properties}
    model_catalog = {**catalog, "event_targets": targets}
    error = None
    invalid_output = False
    for attempt in range(1, 4):
        if attempt > 1:
            # Ollama can still be unloading the previous keep_alive=0 request.
            time.sleep(2)
        tag = candidates[0]
        record = {"source": "Aurora loopback Ollama", "tag": tag, "attempt": attempt}
        audit.append(record)
        started = time.monotonic()
        try:
            content = infer(tag, prompt(day, model_catalog, history, error), schema)
            plan = validate(unique_json(content), day, catalog)
        except ModelUnavailable as unavailable:
            error = "local inference unavailable"
            record["reason"] = str(unavailable)
            if len(candidates) > 1:
                candidates.pop(0)
        except (TypeError, ValueError, ArithmeticError) as exc:
            invalid_output = True
            error = str(exc) if isinstance(exc, InvalidPlan) else "malformed JSON"
        else:
            record["outcome"] = "validated"
            return plan
        finally:
            record["elapsed_seconds"] = round(time.monotonic() - started, 3)
        record["outcome"] = error
    if invalid_output:
        failures = ", ".join(f"attempt {record['attempt']}: {record['outcome']}" for record in audit[-3:])
        raise InvalidPlan(f"no valid business plan after three local attempts ({failures})")
    reasons = "; ".join(f"attempt {record['attempt']}: {record.get('reason', record['outcome'])}" for record in audit[-3:])
    raise ModelUnavailable(f"no usable local inference after three local attempts ({reasons})")
