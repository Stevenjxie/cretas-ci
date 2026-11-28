"""Render Aurora's per-user launchd configuration and calculate the next business trigger."""

import argparse
import plistlib
import sys
from datetime import date, datetime, time, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo


LABEL = "com.cretas.lsmdemo-daily"
AURORA = ZoneInfo("America/Los_Angeles")
SHANGHAI = ZoneInfo("Asia/Shanghai")
DAILY_TIME = time(23)
FIRST_BUSINESS_DAY = date(2026, 11, 28)


def next_trigger(now):
    day = max(FIRST_BUSINESS_DAY, now.astimezone(SHANGHAI).date())
    target = datetime.combine(day, DAILY_TIME, SHANGHAI)
    return target if target > now else target + timedelta(days=1)


def plist(python, runner, state):
    return {
        "Label": LABEL,
        "ProgramArguments": [str(python), str(runner), "scheduled"],
        "StartCalendarInterval": [{"Hour": hour, "Minute": 0} for hour in (7, 8)],
        "EnvironmentVariables": {"PATH": "/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin"},
        "StandardOutPath": str(state / "launchd.out.log"),
        "StandardErrorPath": str(state / "launchd.err.log"),
        "ProcessType": "Background",
        "Umask": 63,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    target = next_trigger(datetime.now(SHANGHAI))
    if args.output:
        if sys.platform != "darwin" or Path("/etc/localtime").resolve().as_posix().split("zoneinfo/")[-1] != AURORA.key:
            parser.error("the launchd calendar requires Aurora's America/Los_Angeles system time zone")
        state = Path.home() / ".local/share/cretas-lsmdemo-daily"
        runner = Path(__file__).resolve().with_name("run.py")
        with args.output.open("xb") as handle:
            plistlib.dump(plist(sys.executable, runner, state), handle)
    print(target.isoformat(), target.astimezone(AURORA).isoformat())


if __name__ == "__main__":
    main()
