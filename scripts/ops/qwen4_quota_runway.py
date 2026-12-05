#!/usr/bin/env python3
"""估算为临时手段：控制台真实余量未接入，读数以控制台为准。

Budget start is an operator assumption; logs must cover that date. No model calls.
Use --budget-for ACCOUNT=N to override the default budget for an account.
"""
import argparse
import ast
import datetime as dt
import glob
import gzip
import os
import re
import sys

STAMP = re.compile(r"^(\d{4}-\d\d-\d\d)[ T](\d\d:\d\d:\d\d)")
USAGE = re.compile(r"ACTION_POOL_USAGE account=(\S+) model=(\S+) prompt_tokens=(\d+) completion_tokens=(\d+)(?:\s|$)")
MARKER = "估算为临时手段：控制台真实余量未接入，读数以控制台为准"


def budget_override(value):
    account, sep, amount = value.partition("=")
    if not sep or not account or not re.fullmatch(r"[^\s=]+", account) or not amount.isdecimal() or int(amount) <= 0:
        raise argparse.ArgumentTypeError("expected ACCOUNT=N with N > 0")
    return account, int(amount)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--log", default="/www/wwwroot/cretas/python-prod.log")
    p.add_argument("--budget-start", required=True, type=dt.date.fromisoformat)
    p.add_argument("--days", type=int, default=3)
    p.add_argument("--budget", type=int, default=int(os.getenv("QWEN4_FREE_BUDGET", "1000000")))
    p.add_argument("--budget-for", action="append", type=budget_override, default=[], metavar="ACCOUNT=N")
    p.add_argument("--alert-dir", default="/www/wwwroot/cretas/logs")
    p.add_argument("--no-alert", action="store_true", help="read-only audit; no alert file writes")
    args = p.parse_args(argv)
    overrides = dict(args.budget_for)
    accounts = set()
    now = dt.datetime.now()
    cutoff = now - dt.timedelta(days=args.days)
    start = dt.datetime.combine(args.budget_start, dt.time.min)
    totals = {}
    recent = {}
    seen = {}
    earliest = None
    pool = 0
    bad = False
    reason = ""
    try:
        if args.days <= 0 or args.budget <= 0 or start >= now:
            raise ValueError("invalid window, budget or start")
        paths = sorted(glob.glob(glob.escape(args.log) + "*"))
        if not paths or not os.path.isfile(args.log):
            raise OSError("log missing")
        for path in paths:
            opener = gzip.open if path.endswith(".gz") else open
            with opener(path, "rt", encoding="utf-8", errors="strict") as f:
                for line in f:
                    match = STAMP.match(line)
                    if not match:
                        continue
                    when = dt.datetime.fromisoformat(" ".join(match.groups()))
                    earliest = min(earliest, when) if earliest else when
                    if when < start or when > now:
                        continue
                    if when >= cutoff and "ACTION_LOGPROB_POOL" in line:
                        pool += 1
                        marker = line.find("ACTION_LOGPROB_POOL pairs=")
                        bracket = line.find("[", marker) if marker >= 0 else -1
                        end = line.rfind("]")
                        if bracket < 0 or end < bracket:
                            raise ValueError("malformed pool line")
                        try:
                            pairs = ast.literal_eval(line[bracket:end + 1])
                        except (SyntaxError, ValueError) as exc:
                            raise ValueError("malformed pool line") from exc
                        if not isinstance(pairs, list) or any(
                            not isinstance(pair, tuple) or len(pair) != 2
                            or any(not isinstance(item, str) or not item for item in pair)
                            for pair in pairs
                        ):
                            raise ValueError("malformed pool line")
                        accounts.update(a for a, model in pairs if model == "qwen4-35b-a3b")
                    if "ACTION_POOL_USAGE" not in line:
                        continue
                    m = USAGE.search(line)
                    if not m or m[2] != "qwen4-35b-a3b":
                        bad = True
                        continue
                    n = int(m[3]) + int(m[4])
                    totals[m[1]] = totals.get(m[1], 0) + n
                    if when >= cutoff:
                        recent[m[1]] = recent.get(m[1], 0) + n
                        seen[m[1]] = seen.get(m[1], 0) + 1
        # Positive control: a known record must be recognized exactly.
        control = USAGE.search("ACTION_POOL_USAGE account=acct_ctl model=qwen4-35b-a3b prompt_tokens=2 completion_tokens=3")
        if not control or int(control[3]) + int(control[4]) != 5:
            raise ValueError("positive control failed")
        if earliest is None or earliest.date() > args.budget_start:
            raise ValueError("log does not cover assumed budget start")
        if bad or not accounts or not any(seen.values()) or set(totals) - accounts:
            raise ValueError(f"usage missing or invalid; pool_lines={pool}")
        if accounts - set(seen):
            raise ValueError("one or more accounts lack recent measurements")
        budgets = {a: overrides.get(a, args.budget) for a in accounts}
        measured_days = min(args.days, (now - start).total_seconds() / 86400)
        rates = {a: recent[a] / measured_days for a in sorted(accounts)}
        remaining = {a: (0.0 if totals[a] >= budgets[a] else (budgets[a] - totals[a]) / rates[a] if rates[a] else float("inf")) for a in sorted(accounts)}
        rc = 1 if any(x <= 5 for x in remaining.values()) else 0
        for a in sorted(accounts):
            print(f"account={a} used={totals[a]} daily={rates[a]:.2f} remaining_days={remaining[a]:.2f} budget_start_assumed={args.budget_start}")
    except (OSError, UnicodeError, ValueError, EOFError) as exc:
        rc = 2
        reason = str(exc)
        for a in sorted(accounts):
            print(f"account={a} not_measured budget_start_assumed={args.budget_start}")
    print(MARKER)
    verdict = f"QWEN4_RUNWAY rc={rc}" + (f" reason={reason}" if reason else "")
    if rc and not args.no_alert:
        try:
            with open(os.path.join(args.alert_dir, "qwen4-quota-alerts.log"), "a", encoding="utf-8") as f:
                f.write(f"{now.isoformat()} {verdict} {MARKER}\n")
        except OSError as exc:
            rc = 2
            verdict = f"QWEN4_RUNWAY rc=2 reason=alert_write_failed:{type(exc).__name__}"
    print(verdict)
    return rc


if __name__ == "__main__":
    sys.exit(main())
