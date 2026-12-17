"""Stage-only decision quota. SQLite serializes reservations across workers."""
import datetime
import math
import os
import sqlite3
from contextlib import closing

LIMIT = 60


def timeout_s() -> float:
    """Per GLM call, independent of the production matcher and fallback deadlines."""
    try:
        seconds = float(os.environ.get("STAGE_DECISION_TIMEOUT_S", "15"))
    except ValueError:
        return 15.0
    return min(seconds, 30.0) if math.isfinite(seconds) and seconds > 0 else 15.0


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
        with closing(sqlite3.connect(os.environ["STAGE_DECISION_COUNTER"], timeout=5)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            db.execute("CREATE TABLE IF NOT EXISTS calls (day TEXT PRIMARY KEY, count INTEGER NOT NULL)")
            row = db.execute("SELECT count FROM calls WHERE day = ?", (day,)).fetchone()
            count = row[0] if row else 0
            if not isinstance(count, int) or count < 0 or count > LIMIT:
                raise ValueError("invalid counter")
            if count >= LIMIT:
                raise RuntimeError("decision_cap_hit")
            db.execute("INSERT OR REPLACE INTO calls VALUES (?, ?)", (day, count + 1))
    except RuntimeError:
        raise
    except Exception as exc:
        raise RuntimeError("stage_decision_counter_unavailable") from exc
