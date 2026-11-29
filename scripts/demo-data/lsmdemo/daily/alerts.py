"""Pull the LSMDEMO job ledger and matching status over Aurora's existing SSH route."""

import argparse
import json
import re
import shlex
import subprocess
import sys
from datetime import date, datetime, time, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo


LEDGER_FIELDS = ("run_id", "business_date", "batch_count", "chain_count", "elapsed_seconds",
                 "exit_code", "stage", "mode")
EVIDENCE_FIELDS = ("factory_id", "reason", "server_business_date", "app_clock", "factory_user_id", "smartbi_status",
                   "catalog_counts", "workflow", "before_counts", "after_counts", "outside_counts_unchanged", "outside_changes",
                   "after_counts_unavailable", "write_requests", "unavailable_event_apis", "workshop_packaging_baseline",
                   "chains", "event_ids", "etl", "facts", "cretas_llm_count", "model")


REMOTE = """
import json, re
from pathlib import Path

state = Path.home() / ".local/share/cretas-lsmdemo-daily"
ledger = [json.loads(line) for line in (state / "ledger.jsonl").read_text(encoding="utf-8").splitlines()]

def read_status(row):
    run_id = row["run_id"]
    if not re.fullmatch(r"[0-9a-f]{32}", run_id):
        raise ValueError("invalid run ID")
    status = json.loads((state / f"status-{run_id}.json").read_text(encoding="utf-8"))
    return {key: status[key] for key in (*row, *EVIDENCE_FIELDS) if key in status}

daily = next((row for row in reversed(ledger) if row["mode"] == "execute"), None)
print(json.dumps({"ledger": ledger, "status": read_status(ledger[-1]),
                  "daily_evidence": read_status(daily) if daily else None}))
"""
REMOTE = f"EVIDENCE_FIELDS = {EVIDENCE_FIELDS!r}\n" + REMOTE


def verify(snapshot, *, now=None):
    ledger, status = snapshot["ledger"], snapshot["status"]
    run_ids = set()
    for row in ledger:
        if (set(row) - {"reason"} != set(LEDGER_FIELDS) or type(row["exit_code"]) is not int
                or ("reason" in row and (not isinstance(row["reason"], str) or not row["reason"]))
                or row["exit_code"] not in (0, 1, 2) or not re.fullmatch(r"[0-9a-f]{32}", row["run_id"])
                or row["run_id"] in run_ids):
            raise ValueError("invalid Aurora ledger row")
        run_ids.add(row["run_id"])
    if (not ledger or status["factory_id"] != "LSMDEMO"
            or any(status.get(key) != value for key, value in ledger[-1].items())):
        raise ValueError("Aurora status does not match the latest LSMDEMO ledger row")
    shanghai = ZoneInfo("Asia/Shanghai")
    local = (now or datetime.now(shanghai)).astimezone(shanghai)
    today = local.date()
    expected = today if local.time() >= time(23, 56) else today - timedelta(days=1)
    daily = next((row for row in reversed(ledger) if row["mode"] == "execute"), None)
    snapshot["daily_status"] = daily
    snapshot["expected_business_date"] = expected.isoformat()
    snapshot["daily_sample_missing"] = daily is None or not expected <= date.fromisoformat(daily["business_date"]) <= today
    if snapshot["daily_sample_missing"]:
        return 2
    evidence = snapshot["daily_evidence"]
    if (evidence["factory_id"] != "LSMDEMO" or any(evidence.get(key) != value for key, value in daily.items())):
        raise ValueError("Daily evidence does not match the LSMDEMO ledger row")
    if daily["exit_code"] == 0:
        ids = {str(chain["batch"]) for chain in evidence["chains"]}
        facts = evidence["facts"]
        if "reason" in daily:
            requests = evidence.get("write_requests")
            isolated = isinstance(requests, list) and all(
                isinstance(request, dict) and request.get("target") == "LSMDEMO" for request in requests)
        else:
            isolated = evidence.get("outside_counts_unchanged") is True
        if (not ids or len(ids) != daily["chain_count"] or facts["count"] != len(ids) or set(facts["ids"]) != ids
                or not isolated or evidence["cretas_llm_count"] != 0):
            raise ValueError("Daily success lacks matching fact IDs or isolation evidence")
    return daily["exit_code"]


def save_snapshot(path, snapshot):
    path.parent.mkdir(parents=True, exist_ok=True)
    pending = path.with_suffix(".tmp")
    pending.write_text(json.dumps(snapshot, ensure_ascii=True) + "\n", encoding="utf-8")
    pending.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--ssh", default="ssh")
    args = parser.parse_args()
    try:
        call = subprocess.run([args.ssh, "-o", "BatchMode=yes", "-o", "ConnectTimeout=8",
                               "-o", "StrictHostKeyChecking=yes", "aurora-mini-pomelox",
                               shlex.join(("/opt/homebrew/bin/python3", "-c", REMOTE))],
                              capture_output=True, check=True, timeout=25,
                              creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        snapshot = json.loads(call.stdout)
        rc = verify(snapshot)
        snapshot["exit_code"] = rc
        save_snapshot(args.output, snapshot)
        return rc
    except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError):
        try:
            save_snapshot(args.output, {"exit_code": 2, "factory_id": "LSMDEMO",
                                       "reason": "Aurora status or ledger unavailable"})
        except OSError:
            pass
        if sys.stderr is not None:
            print("Aurora LSMDEMO alert pull failed", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
