"""Bounded Luna Responses calls for the offline student corpus."""

import json
import os
import time
from pathlib import Path
from threading import Lock

import httpx

LUNA = "gpt-6-luna"
HARD_USD = 15
STOP_USD = 12
# Above Standard short-context rates, including cache writes and any regional premium.
INPUT_USD_PER_MILLION = 0.30
OUTPUT_USD_PER_MILLION = 1.00
MAX_OUTPUT = 4096


def upper_cost(input_tokens, output_tokens):
    return (input_tokens * INPUT_USD_PER_MILLION + output_tokens * OUTPUT_USD_PER_MILLION) / 1_000_000


class LunaStop(RuntimeError):
    pass


class Luna:
    provenance = {LUNA: {"endpoint": "openai/responses", "service_tier": "default"}}

    def __init__(self, ledger: Path):
        self.ledger = ledger
        self.key = os.environ.get("LLM_OPENAI_API_KEY")
        if not self.key:
            raise LunaStop("LLM_OPENAI_API_KEY is unavailable in the process environment")
        self.costs = {}
        self.lock = Lock()
        if ledger.is_file():
            with ledger.open(encoding="utf-8") as handle:
                for line in handle:
                    entry = json.loads(line)
                    self.costs[entry["call"]] = entry["cost_upper_usd"]

    def log(self, call, stage, cost, **metadata):
        entry = {"call": call, "model": LUNA, "stage": stage, "cost_upper_usd": cost, **metadata}
        with self.ledger.open("a", encoding="utf-8") as handle:
            handle.write(json.dumps(entry) + "\n")
            handle.flush()
            os.fsync(handle.fileno())
        self.costs[call] = cost

    def batch(self, stage, prompt, rows):
        content = "JSON input:\n" + json.dumps(rows, ensure_ascii=False, separators=(",", ":"))
        # UTF-8 bytes bound text tokens. Leave room for request framing, then cap context.
        input_bound = len((prompt + content).encode("utf-8")) + 1024
        if input_bound > 65536:
            raise LunaStop("Luna request exceeds the short-context budget bound")
        reserved = upper_cost(input_bound, MAX_OUTPUT)
        with self.lock:
            if sum(self.costs.values()) + reserved >= min(STOP_USD, HARD_USD):
                raise LunaStop("Luna spending reached the US$12 stop threshold")
            call = max(self.costs, default=0) + 1
            self.log(call, stage, reserved, state="pending")
        payload = {
            "model": LUNA, "store": False, "service_tier": "default",
            "reasoning": {"effort": "none" if stage == "write" else "low"},
            "instructions": prompt, "input": content, "max_output_tokens": MAX_OUTPUT,
            "text": {"format": {"type": "json_object"}},
        }
        started = time.monotonic()
        try:
            with httpx.Client(timeout=75, trust_env=False, follow_redirects=False) as client:
                response = client.post("https://api.openai.com/v1/responses", json=payload,
                                       headers={"Authorization": f"Bearer {self.key}"})
            body = response.json()
        except (httpx.HTTPError, ValueError) as exc:
            raise LunaStop(f"Luna request unresolved ({type(exc).__name__}); budget reserved") from None
        usage = body.get("usage") or {}
        input_tokens = usage.get("input_tokens")
        output_tokens = usage.get("output_tokens")
        metered = all(type(n) is int and n >= 0 for n in (input_tokens, output_tokens))
        cost = upper_cost(input_tokens, output_tokens) if metered else reserved
        with self.lock:
            self.log(call, stage, cost, state="settled" if metered else "unknown_usage",
                     input_tokens=input_tokens, output_tokens=output_tokens, http=response.status_code,
                     request_id=response.headers.get("x-request-id"), wall_seconds=round(time.monotonic() - started, 3))
        if response.status_code != 200 or body.get("model") != LUNA or not metered:
            raise LunaStop(f"Luna response verification failed (HTTP {response.status_code})")
        if body.get("status") != "completed":
            return {}
        try:
            items = json.loads("".join(
                part["text"] for item in body["output"] for part in item.get("content", [])
                if part["type"] == "output_text"
            ))["items"]
            indexed = {item["id"]: item for item in items}
            if len(indexed) == len(items) and not set(indexed) - {row["id"] for row in rows}:
                return indexed
        except (TypeError, KeyError, ValueError):
            pass
        return {}
