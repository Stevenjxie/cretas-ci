"""Export and verify complete LSMDEMO source rows before a repair is authorized to run."""

import argparse
import json
import shlex
import subprocess
from datetime import datetime, timedelta, timezone
from pathlib import Path

from readback import PILOT, open_actor, require
from scan import DATABASES, FACTORY, MARKER, TARGET_COLUMNS, ident, literal

PARENT_JOINS = {
    "process_sheet_rows": "JOIN public.production_plans p ON p.id = t.plan_id AND p.factory_id = 'LSMDEMO'",
    "product_process_workflow_revisions": """JOIN public.product_process_workflows p ON p.id = t.workflow_id
                                            AND p.factory_id = 'LSMDEMO' AND p.product_type_id = t.product_type_id""",
}


def ssh(program, data=None, timeout=60):
    call = subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", PILOT["DB_HOST"],
                           shlex.join(program)], input=data, encoding="utf-8", capture_output=True, timeout=timeout)
    require(call.returncode == 0, f"Backup operation {program[0]} exited with {call.returncode}")
    return call.stdout


def export_rows(path):
    statements = ["BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;", "SET LOCAL statement_timeout = '20s';"]
    for table, column in TARGET_COLUMNS.items():
        source = (f"FROM public.{ident(table)} t {PARENT_JOINS.get(table, '')} "
                  f"WHERE t.factory_id = 'LSMDEMO' AND t.{ident(column)}::text LIKE {literal('%' + MARKER + '%')}")
        statements.append(f"COPY (SELECT t.* {source} ORDER BY t.id) TO {literal(path + '/' + table + '.csv')} "
                          "WITH (FORMAT CSV, HEADER true, ENCODING 'UTF8');")
        statements.append(f"SELECT jsonb_build_object('table', {literal(table)}, 'rows', count(*)) {source};")
    statements.append("ROLLBACK;")
    output = ssh(["sudo", "-n", "-u", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-d", DATABASES[0],
                  "-f", "-"], "\n".join(statements))
    return {row["table"]: row["rows"] for row in map(json.loads, output.splitlines())}


VERIFY_CSV = """
import csv
import hashlib
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])
csv.field_size_limit(64 * 1024 * 1024)
for path in sorted(root.glob('*.csv')):
    digest = hashlib.sha256()
    with path.open('rb') as file:
        for chunk in iter(lambda: file.read(1024 * 1024), b''):
            digest.update(chunk)
    with path.open(encoding='utf-8', newline='') as file:
        rows = csv.DictReader(file, strict=True)
        if not {'id', 'factory_id'}.issubset(rows.fieldnames or []):
            raise SystemExit('Scope columns missing from backup')
        ids = set()
        for row in rows:
            if row['factory_id'] != 'LSMDEMO' or not row['id'] or row['id'] in ids or None in row:
                raise SystemExit('Invalid full-row CSV scope')
            ids.add(row['id'])
    print(json.dumps(dict(table=path.stem, rows=len(ids), sha256=digest.hexdigest())))
"""


def backups(env, baseline):
    actor, tenant = open_actor(env)
    actor.session.close()
    require(tenant["factoryId"] == FACTORY, "Live backup tenant did not match")
    main, = [report for report in baseline if report["database"] == DATABASES[0]]
    expected = {row["table"]: row["hits"][TARGET_COLUMNS[row["table"]]]
                for row in main["rows"] if row["factory_id"] == FACTORY and row["table"] in TARGET_COLUMNS
                and TARGET_COLUMNS[row["table"]] in row["hits"]}
    require(expected.keys() == TARGET_COLUMNS.keys(), "Backup requires positive baseline counts on all target columns")
    stamp = datetime.now(timezone(timedelta(hours=8))).strftime("%Y%m%d-%H%M%S")
    path = f"/var/backups/lsmdemo-p2r8-{stamp}"
    ssh(["mkdir", "-p", "-m", "0755", "--", "/var/backups"])
    ssh(["mkdir", "-m", "0700", "--", path])
    ssh(["chown", "postgres:postgres", "--", path])
    print(json.dumps({"backup_path": path}), flush=True)
    actual = export_rows(path)
    verified = [json.loads(row) for row in ssh(["python3", "-", path], VERIFY_CSV).splitlines()]
    require(actual == expected == {row["table"]: row["rows"] for row in verified},
            "CSV count, attributed tenant row count or before-scan count differs")
    return {"tenant": tenant, "directory": path,
            "files": [{**row, "path": f"{path}/{row['table']}.csv"} for row in verified]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--baseline", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    require(not args.output.exists(), "Use a fresh backup manifest path")
    evidence = backups(args.env, json.loads(args.baseline.read_text(encoding="utf-8")))
    with args.output.open("x", encoding="utf-8") as file:
        json.dump(evidence, file, indent=2)
    print(json.dumps(evidence))


if __name__ == "__main__":
    main()
