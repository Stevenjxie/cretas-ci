"""Run one nightly shard's PG classes from the Maven module directory."""
import os
from pathlib import Path
import runpy
import subprocess
import sys


CI = Path(__file__).resolve().parent
# B824: 6 GiB forks ran out of heap after accumulating Spring contexts.
# Bound each JVM's lifetime without evicting contexts during a test or adding jobs.
PG_BATCH_SIZE = 16


def reports():
    return {p: p.stat().st_mtime_ns for p in Path("target/surefire-reports").glob("TEST-*.xml")}


def owners(paths):
    return {p.stem[5:].split("$")[0] for p in paths}


def verify_reports(before, selected):
    after = reports()
    actual = owners(after.keys() - before.keys())
    if actual != selected or not before.items() <= after.items():
        raise ValueError(f"PG report coverage mismatch: {sorted(actual ^ selected)} or earlier XML changed")
    return after


def run(command, selected):
    restore = runpy.run_path(str(CI / "run-factory-restore-cli-tests.py"))
    special = restore["TEST_CLASS"]
    before = reports()
    if owners(before) & selected:
        raise ValueError("PG report already present before PG step")
    regular = sorted(selected - {special})
    previous = before
    for offset in range(0, len(regular), PG_BATCH_SIZE):
        batch = regular[offset:offset + PG_BATCH_SIZE]
        print(f"Nightly PG batch {offset // PG_BATCH_SIZE + 1}: {len(batch)} classes", flush=True)
        subprocess.run(["bash", CI / "run-with-test-postgres.sh", *command,
                        "-Dtest=" + ",".join(batch)], check=True)
        previous = verify_reports(previous, set(batch))
    if special in selected:
        # The CLI methods require a separate SCRAM cluster with an ownership receipt.
        subprocess.run([sys.executable, "-m", "pip", "install", "psycopg2-binary>=2.9,<3"], check=True)
        restore["run"](Path("/usr/lib/postgresql/17/bin"), nightly_command=command)
        verify_reports(previous, {special})
    verify_reports(before, selected)


if __name__ == "__main__":
    run(sys.argv[1:], set(filter(None, os.environ["NIGHTLY_PG_TESTS"].split(","))))
