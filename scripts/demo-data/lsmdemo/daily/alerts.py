"""Pull the LSMDEMO job ledger and matching status over Aurora's existing SSH route."""

import argparse
import json
import os
import re
import shlex
import subprocess
import sys
from datetime import date, datetime, time, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo


# The daily run starts 02:00 Shanghai; local-model admission may wait up to 30 minutes per attempt.
EXPECT_TODAY_AFTER = time(4)
# Same slow vita-prod hop as the relay (3-107 s to open a session on 2026-12-03).
PULL_CONNECT_SECONDS = 150
PULL_FAILURES_BEFORE_NOTICE = 3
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
    expected = today if local.time() >= EXPECT_TODAY_AFTER else today - timedelta(days=1)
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


def notice_text(snapshot, now):
    daily = snapshot.get("daily_status") or {}
    reason = snapshot.get("reason") or daily.get("reason") or (
        "no execute row for the expected business date" if snapshot.get("daily_sample_missing") else "see status")
    latest = snapshot.get("status") or {}
    last = (f"；最新一次 {latest.get('mode')} run {str(latest.get('run_id', '-'))[:8]} rc={latest.get('exit_code')} "
            f"{latest.get('reason', '')}" if latest and latest.get("run_id") != daily.get("run_id") else "")
    return (f"- {now:%Y-%m-%d %H:%M} | LSMDEMO 日跑告警 → Steve / LSMDEMO 演示批次 | rc={snapshot['exit_code']} "
            f"业务日 {snapshot.get('expected_business_date', '?')} 日跑 run {str(daily.get('run_id', '-'))[:8]} "
            f"stage {daily.get('stage', '-')}: {reason}{last}。详情 {snapshot.get('status_path', '')}；"
            "日跑 README 有处理办法。")


def deliver(snapshot, state_path, notices, *, toast=None, now=None):
    """Hand rc=1/2 to a person once per business day and reason; transient pull failures need three in a row."""
    now = (now or datetime.now(ZoneInfo("Asia/Shanghai"))).astimezone(ZoneInfo("Asia/Shanghai"))
    try:
        state = json.loads(state_path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        state = {}
    sent = state.get("sent", [])
    pull_failures = state.get("pull_failures", 0) + 1 if snapshot.get("pull_failed") else 0
    state.update(pull_failures=pull_failures, checked_at=now.isoformat())
    snapshot["delivery"] = None
    rc = snapshot["exit_code"]
    if rc != 0 and (not snapshot.get("pull_failed") or pull_failures >= PULL_FAILURES_BEFORE_NOTICE):
        daily = snapshot.get("daily_status") or {}
        key = "|".join(("pull" if snapshot.get("pull_failed") else str(rc),
                        snapshot.get("expected_business_date") or f"{now:%Y-%m-%d}", daily.get("run_id", "missing"),
                        (snapshot.get("status") or {}).get("run_id", "-")))
        if key not in sent:
            line = notice_text(snapshot, now)
            with notices.open("a", encoding="utf-8") as handle:
                handle.write("\n" + line + "\n")
            sent = (sent + [key])[-200:]
            # Persist the key before the toast: a task-limit kill after the append must not resend the line.
            state["sent"] = sent
            save_snapshot(state_path, state)
            snapshot["delivery"] = {"key": key, "notices": str(notices), "line": line,
                                    "toast": toast(f"LSMDEMO 日跑 rc={rc}", line[2:]) if toast else None}
        else:
            snapshot["delivery"] = {"key": key, "already_sent": True}
    state["sent"] = sent
    save_snapshot(state_path, state)
    return snapshot["delivery"]


def windows_toast(title, body):
    """Best-effort desktop toast for the signed-in Windows user; NOTICES.md is the durable channel."""
    script = (
        "[Windows.UI.Notifications.ToastNotificationManager,Windows.UI.Notifications,ContentType=WindowsRuntime]|Out-Null;"
        "$x=[Windows.UI.Notifications.ToastNotificationManager]::GetTemplateContent("
        "[Windows.UI.Notifications.ToastTemplateType]::ToastText02);"
        "$t=$x.GetElementsByTagName('text');$t.Item(0).InnerText=$env:LSM_TITLE;$t.Item(1).InnerText=$env:LSM_BODY;"
        "$n=[Windows.UI.Notifications.ToastNotification]::new($x);"
        "[Windows.UI.Notifications.ToastNotificationManager]::CreateToastNotifier("
        "'{1AC14E77-02E7-4E5D-B744-2EB1AE5198B7}\\WindowsPowerShell\\v1.0\\powershell.exe').Show($n)")
    try:
        call = subprocess.run(["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", script],
                              env={**os.environ, "LSM_TITLE": title, "LSM_BODY": body[:600]},
                              capture_output=True, timeout=60, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        return "shown" if call.returncode == 0 else f"powershell exit {call.returncode}"
    except (OSError, subprocess.SubprocessError) as exc:
        return f"unavailable ({type(exc).__name__})"


def save_snapshot(path, snapshot):
    path.parent.mkdir(parents=True, exist_ok=True)
    pending = path.with_suffix(".tmp")
    pending.write_text(json.dumps(snapshot, ensure_ascii=True) + "\n", encoding="utf-8")
    pending.replace(path)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--ssh", default="ssh")
    parser.add_argument("--notices", type=Path, help="append-only notice file read by people/organizers")
    parser.add_argument("--toast", action="store_true", help="also show a Windows desktop toast")
    args = parser.parse_args()
    try:
        call = subprocess.run([args.ssh, "-o", "BatchMode=yes", "-o", f"ConnectTimeout={PULL_CONNECT_SECONDS}",
                               "-o", "StrictHostKeyChecking=yes", "aurora-mini-pomelox",
                               shlex.join(("/opt/homebrew/bin/python3", "-c", REMOTE))],
                              capture_output=True, check=True, timeout=PULL_CONNECT_SECONDS + 60,
                              creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        snapshot = json.loads(call.stdout)
    except (OSError, ValueError, subprocess.SubprocessError):
        snapshot = {"exit_code": 2, "factory_id": "LSMDEMO", "pull_failed": True,
                    "reason": "Aurora status or ledger unavailable"}
        if sys.stderr is not None:
            print("Aurora LSMDEMO alert pull failed", file=sys.stderr)
    else:
        try:
            snapshot["exit_code"] = verify(snapshot)
        except (ValueError, KeyError, TypeError) as exc:
            snapshot = {"exit_code": 2, "factory_id": "LSMDEMO",
                        "reason": f"Aurora evidence failed verification: {str(exc)[:200]}"}
    snapshot["status_path"] = str(args.output)
    if args.notices:
        try:
            deliver(snapshot, args.output.with_name(args.output.stem + "-delivery.json"), args.notices,
                    toast=windows_toast if args.toast else None)
        except OSError as exc:
            snapshot["delivery"] = {"error": type(exc).__name__}
    try:
        save_snapshot(args.output, snapshot)
    except OSError:
        pass
    return snapshot["exit_code"]


if __name__ == "__main__":
    raise SystemExit(main())
