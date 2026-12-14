"""Per-worker admission and per-endpoint circuit breaking for Decisions."""
from __future__ import annotations

import time
from collections import Counter
from dataclasses import dataclass
from typing import Optional

from prometheus_client import Counter as PrometheusCounter

# Leave room for both lanes on a new egress during failover, within the
# former shared pool's 20-request limit.
DECISIONS_MAX_INFLIGHT = {"decision_choice": 16, "decision_predicate": 4}
_MAX_WORKER_INFLIGHT = sum(DECISIONS_MAX_INFLIGHT.values())
_MAX_EGRESS_INFLIGHT = _MAX_WORKER_INFLIGHT - len(DECISIONS_MAX_INFLIGHT)
DECISIONS_POOL_WAIT_SECONDS = 0.05
DECISIONS_COOLDOWN_SECONDS = 5.0
DECISIONS_FAILURE_THRESHOLD = 2

_OUTCOMES = PrometheusCounter(
    "llm_decision_requests_total",
    "Decisions outcomes, including calls skipped before network I/O",
    ["slot", "outcome"],
)


def record_decision_outcome(slot: str, outcome: str) -> None:
    # Same labels in every worker and after restart. Without a multiprocess
    # registry, /metrics only exposes the serving worker's view.
    _OUTCOMES.labels(slot=slot, outcome=outcome).inc()


@dataclass
class _Circuit:
    failures: int = 0
    retry_at: Optional[float] = None
    probing: bool = False
    generation: int = 0
    last_failure_seq: Optional[int] = None


@dataclass(frozen=True)
class _Admission:
    egress: str
    slot: str
    circuit: _Circuit
    generation: int
    seq: int = 0


class DecisionsGuard:
    """State transitions run without an await on the worker's event loop."""

    def __init__(self) -> None:
        self._inflight: dict[str, Counter[str]] = {}
        self._total_inflight = 0
        self._circuits: dict[tuple[str, str], _Circuit] = {}
        # Order of admissions and recorded failures. A counter, not a clock: on Windows two events a
        # few milliseconds apart can read the same monotonic time.
        self._seq = 0

    def admit(self, endpoint: tuple[str, str], slot: str) -> tuple[Optional[_Admission], str]:
        circuit = self._circuits.setdefault(endpoint, _Circuit())
        if circuit.retry_at is not None and (circuit.probing or time.monotonic() < circuit.retry_at):
            return None, "cb_open"
        egress = endpoint[1]
        if self._total_inflight >= _MAX_WORKER_INFLIGHT:
            return None, "busy"
        lanes = self._inflight.get(egress)
        if lanes is None:
            lanes = self._inflight[egress] = Counter()
        if lanes[slot] >= DECISIONS_MAX_INFLIGHT[slot] or sum(lanes.values()) >= _MAX_EGRESS_INFLIGHT:
            return None, "busy"
        lanes[slot] += 1
        self._total_inflight += 1
        circuit.probing = circuit.retry_at is not None
        self._seq += 1
        return _Admission(egress, slot, circuit, circuit.generation, self._seq), ""

    def finish(self, admission: _Admission, *, healthy: Optional[bool], timeout: bool = False) -> None:
        lanes = self._inflight[admission.egress]
        lanes[admission.slot] -= 1
        if not any(lanes.values()):
            del self._inflight[admission.egress]
        self._total_inflight -= 1
        circuit = admission.circuit
        # Work admitted before the circuit opened must not extend or close the new circuit.
        if admission.generation != circuit.generation:
            return
        was_probe, circuit.probing = circuit.probing, False
        if healthy is None:
            # Cancellation, pool saturation and local rejection say nothing about the supplier.
            return
        if healthy:
            circuit.failures = 0
            circuit.retry_at = None
            circuit.last_failure_seq = None
            return
        # One slow turn sends its choice and its predicate together; when both time out that is one
        # slow incident, not two. Counted twice it opened the circuit on its own and the next questions
        # skipped Luna (prod 12-14: 3 timeouts -> 8 cb_open in one worker). A timeout only counts when
        # its request was admitted after the previous failure was already known. Hard failures
        # (disconnect, 429, 5xx, bad body) keep counting one each: two of those at once is an outage.
        if (timeout and circuit.last_failure_seq is not None
                and admission.seq < circuit.last_failure_seq):
            return
        self._seq += 1
        circuit.last_failure_seq = self._seq
        circuit.failures += 1
        if was_probe or circuit.failures >= DECISIONS_FAILURE_THRESHOLD:
            circuit.retry_at = time.monotonic() + DECISIONS_COOLDOWN_SECONDS
            circuit.generation += 1
