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


@dataclass(frozen=True)
class _Admission:
    egress: str
    slot: str
    circuit: _Circuit
    generation: int


class DecisionsGuard:
    """State transitions run without an await on the worker's event loop."""

    def __init__(self) -> None:
        self._inflight: dict[str, Counter[str]] = {}
        self._total_inflight = 0
        self._circuits: dict[tuple[str, str], _Circuit] = {}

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
        return _Admission(egress, slot, circuit, circuit.generation), ""

    def finish(self, admission: _Admission, *, healthy: Optional[bool]) -> None:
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
            return
        circuit.failures += 1
        if was_probe or circuit.failures >= DECISIONS_FAILURE_THRESHOLD:
            circuit.retry_at = time.monotonic() + DECISIONS_COOLDOWN_SECONDS
            circuit.generation += 1
