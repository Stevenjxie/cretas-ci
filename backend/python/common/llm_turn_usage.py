"""Per-request collector of model calls, handed back to Java for the AI audit row.

AI-LLM-TOOLS-P01-1130 L2 (4). ``common.llm_metrics`` already sees every chat/completions
response (provider, model, usage) for its own ledger; while a turn is open it also appends
one entry here. The endpoint opens the turn, runs, and returns ``summary()`` as ``llmMeta``.

Unknown stays unknown: a call whose response carried no usage contributes ``None`` and makes
the turn total ``None`` (a partial sum would under-report). No call at all -> ``summary()`` is
``None`` (cache hit / template answer), never zeros.
"""
from __future__ import annotations

import contextvars
from typing import Any, Dict, List, Optional

_turn: contextvars.ContextVar[Optional[List[Dict[str, Any]]]] = contextvars.ContextVar(
    "llm_turn_usage", default=None)


def begin_turn() -> contextvars.Token:
    return _turn.set([])


def end_turn(token: contextvars.Token) -> None:
    _turn.reset(token)


def active() -> bool:
    return _turn.get() is not None


def record(provider: Optional[str], model: Optional[str], input_tokens: Optional[int],
           output_tokens: Optional[int], latency_ms: Optional[int] = None) -> None:
    calls = _turn.get()
    if calls is None:
        return
    calls.append({
        "provider": provider or None,
        "model": model if isinstance(model, str) and model and model != "unknown" else None,
        "inputTokens": None if input_tokens is None else int(input_tokens),
        "outputTokens": None if output_tokens is None else int(output_tokens),
        "latencyMs": None if latency_ms is None else int(latency_ms),
    })


def _sum_or_none(calls: List[Dict[str, Any]], key: str) -> Optional[int]:
    values = [c[key] for c in calls]
    if any(v is None for v in values):
        return None
    return sum(values)


def _distinct(calls: List[Dict[str, Any]], key: str) -> Optional[str]:
    seen: List[str] = []
    for c in calls:
        v = c[key]
        if v and v not in seen:
            seen.append(v)
    return ",".join(seen) if seen else None


def summary() -> Optional[Dict[str, Any]]:
    calls = _turn.get()
    if not calls:
        return None
    return {
        "provider": _distinct(calls, "provider"),
        "model": _distinct(calls, "model"),
        "inputTokens": _sum_or_none(calls, "inputTokens"),
        "outputTokens": _sum_or_none(calls, "outputTokens"),
        "latencyMs": _sum_or_none(calls, "latencyMs"),
        "calls": len(calls),
    }
