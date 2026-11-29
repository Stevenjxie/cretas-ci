"""Run one tenant-scoped SmartBI ETL and link the fact readback to its job ID."""

import argparse
import json
import re
import runpy
import time
from pathlib import Path
from types import MethodType

from backup import ssh
from r2_apply import TASK, backup_sources, save, write_window
from readback import PILOT, open_actor, require
from scan import DATABASES, FACTORY, HERE, ScopedDatabase

JOB_LOG = "/www/wwwroot/cretas/python-prod.log"
FACTS = {
    "fact_production_batch": "id",
    "fact_production_report": "id",
    "agg_factory_batch_daily": ("stat_date", "product_type_id"),
}
STATUS_TABLES = {"factProductionBatch": "fact_production_batch", "aggFactoryBatchDaily": "agg_factory_batch_daily"}
JOB_PROBE = """
import json
import sys
from pathlib import Path

log, job_id = sys.argv[1:]
with Path(log).open('rb') as file:
    file.seek(max(0, file.seek(0, 2) - 8 * 1024 * 1024))
    records = [line for line in file if f'job {job_id} factory=LSMDEMO'.encode() in line]
completed = [line for line in records if b' completed: ' in line]
failed = any(b' failed: ' in line for line in records)
print(json.dumps(dict(completed=len(completed) == 1, failed=failed,
                      errors_empty=len(completed) == 1 and b'errors=[]' in completed[0],
                      external_sync_error_empty=len(completed) == 1 and b'external_sync_error=None' in completed[0])))
"""


def facts():
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        sql = (HERE.parent / "p2-preflight.sql").read_text(encoding="utf-8")
        return db.rows(sql, database=DATABASES[1])


def verify(before, after):
    status, proof = after["status"], after["log"]
    counts = {row["table"]: row["rows"] for row in after["facts"] if row["kind"] == "smartbi_baseline"}
    require(proof["completed"] and not proof["failed"] and proof["errors_empty"]
            and proof["external_sync_error_empty"] and status["lastStatus"] == "success"
            and status["lastSuccessRun"] != before["lastSuccessRun"] and set(counts) == FACTS.keys()
            and all(count > 0 for count in counts.values())
            and status["rowCounts"] == {key: counts[table] for key, table in STATUS_TABLES.items()},
            "Exact ETL job or resulting fact counts failed readback")
    return {"job_id": after["jobId"], "facts": counts, "success": True}


def readback(actor, job_id, output):
    proof = json.loads(ssh(["python3", "-c", JOB_PROBE, JOB_LOG, job_id]))
    after = {"jobId": job_id, "log": proof, "status": actor.smartbi(), "facts": facts()}
    save(output, after)
    return after


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--confirm", choices=[TASK])
    mode.add_argument("--readback-only", action="store_true")
    args = parser.parse_args()
    if args.confirm:
        args.output.mkdir()
    actor, tenant = open_actor(args.env)
    try:
        expansion = runpy.run_path(str(HERE.parent / "p2r3-expand.py"))["Expansion"]
        actor.smartbi = MethodType(expansion.smartbi, actor)
        if args.readback_only:
            before = json.loads((args.output / "before.json").read_text(encoding="utf-8"))["status"]
            original = json.loads((args.output / "submitted.json").read_text(encoding="utf-8"))
            require(original["factoryId"] == FACTORY and re.fullmatch(r"[0-9a-f-]{36}", original["jobId"]),
                    "Saved ETL submission has incorrect identity")
            after = readback(actor, original["jobId"], args.output / "verified-readback.json")
            print(json.dumps(verify(before, after)))
            return
        before = actor.smartbi()
        require(before["lastStatus"] not in {"queued", "running"}, "An LSMDEMO ETL is already running")
        before_facts = facts()
        save(args.output / "before.json", {"tenant": tenant, "status": before, "facts": before_facts})
        sources = {table: (key, f"FROM public.{table} t WHERE t.factory_id = '{FACTORY}'")
                   for table, key in FACTS.items()}
        save(args.output / "backup.json", backup_sources(sources, "etl", database=DATABASES[1]))
        write_window()
        save(args.output / "intent.json", {"factoryId": FACTORY, "task": TASK})
        started = actor.smartbi(trigger=True)
        job_id = started.get("jobId", "")
        require(re.fullmatch(r"[0-9a-f-]{36}", job_id) and started["status"] in {"queued", "running"},
                "ETL submission cannot be attributed")
        save(args.output / "submitted.json", started)
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            proof = json.loads(ssh(["python3", "-c", JOB_PROBE, JOB_LOG, job_id]))
            require(not proof["failed"], "Exact ETL job reported a failure")
            if proof["completed"]:
                break
            time.sleep(3)
        else:
            raise RuntimeError("Exact ETL job completion could not be read back")
        after = readback(actor, job_id, args.output / "after.json")
        print(json.dumps(verify(before, after)))
    finally:
        actor.session.close()


if __name__ == "__main__":
    main()
