"""Stage-only decision quota. SQLite serializes reservations across workers."""
import datetime
import math
import os
import sqlite3
from contextlib import closing, contextmanager
from contextvars import ContextVar
from time import monotonic

LIMIT = 60
_deadline = ContextVar("stage_decision_deadline", default=None)


def _seconds(name, default, cap):
    try:
        seconds = float(os.environ.get(name, default))
    except ValueError:
        return default
    return min(seconds, cap) if math.isfinite(seconds) and seconds > 0 else default


def timeout_s() -> float:
    return _seconds("STAGE_DECISION_TIMEOUT_S", 15.0, 20.0)


@contextmanager
def decision_turn():
    """Set once before match tasks fan out. Child tasks inherit the same deadline."""
    if not requested():
        yield
        return
    budget = _seconds("STAGE_DECISION_TURN_BUDGET_S", 45.0, 60.0)
    token = _deadline.set(monotonic() + budget)
    try:
        yield
    finally:
        _deadline.reset(token)


def remaining_s(limit):
    deadline = _deadline.get()
    if deadline is None:
        return limit
    left = deadline - monotonic()
    if left <= 0:
        raise RuntimeError("stage_decision_turn_exhausted")
    return min(limit, left)


def requested():
    from common.llm_router import STAGE_DECISION_PAIR
    return os.environ.get("STAGE_DECISION_PROVIDER") == "/".join(STAGE_DECISION_PAIR)


def enabled():
    return (requested() and os.environ.get("STAGE_DECISION_CAP") == "60"
            and bool(os.environ.get("STAGE_DECISION_COUNTER"))
            and os.environ.get("AI_DECISION_GLM_ENABLED") == "1")


def reserve():
    """Reserve before a send; database errors and corrupt state fail closed."""
    if not enabled():
        raise RuntimeError("stage_decision_not_configured")
    day = (datetime.datetime.now(datetime.timezone.utc) + datetime.timedelta(hours=8)).date().isoformat()
    try:
        with closing(sqlite3.connect(os.environ["STAGE_DECISION_COUNTER"], timeout=remaining_s(5))) as db, db:
            db.execute("BEGIN IMMEDIATE")
            db.execute("CREATE TABLE IF NOT EXISTS calls (day TEXT PRIMARY KEY, count INTEGER NOT NULL)")
            row = db.execute("SELECT count FROM calls WHERE day = ?", (day,)).fetchone()
            count = row[0] if row else 0
            if not isinstance(count, int) or count < 0 or count > LIMIT:
                raise ValueError("invalid counter")
            if count >= LIMIT:
                raise RuntimeError("decision_cap_hit")
            remaining_s(5)  # Lock contention may have consumed the remaining turn.
            db.execute("INSERT OR REPLACE INTO calls VALUES (?, ?)", (day, count + 1))
    except RuntimeError:
        raise
    except Exception as exc:
        raise RuntimeError("stage_decision_counter_unavailable") from exc
