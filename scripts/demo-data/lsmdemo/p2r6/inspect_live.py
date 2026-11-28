"""Read-only evidence for the P2R6 tenant, marker inventory and key constraints."""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path


HERE = Path(__file__).resolve().parent
sys.path[:0] = [str(HERE.parent / "p2r5")]
from repair import PILOT, ScopedDatabase, open_actor, require, save_evidence

DATABASES = ("cretas_prod_db", "smartbi_prod_db")
MARKER = "演示·"
IDENTIFIER = re.compile(r"[a-z][a-z0-9_]*")
ORIGINAL_SCAN_SHA256 = "d734d2dc0a947f52bbabb7a65467817e1ce1c44747e28ead8583b164b4e8e249"


def scan(db):
    result = {}
    sql = (HERE / "fullscan.sql").read_text(encoding="utf-8")
    for database in DATABASES:
        tables = db.rows(sql, database=database)
        require(tables and len({row["table"] for row in tables}) == len(tables)
                and all(row["scanned_columns"] > 0 for row in tables)
                and any(row["rows"] > 0 for row in tables), f"Empty scan coverage in {database}")
        result[database] = {
            "tables": sum(row["table_type"] == "BASE TABLE" for row in tables),
            "views": sum(row["table_type"] == "VIEW" for row in tables),
            "columns": sum(row["scanned_columns"] for row in tables),
            "hits": {f"{row['table']}.{column}": count for row in tables
                     for column, count in row["hits"].items()},
        }
    return result


def catalog(db, inventory):
    result = {}
    for database, report in inventory.items():
        names = sorted({field.split(".")[0] for field in report["hits"]})
        if not names:
            result[database] = []
            continue
        require(all(IDENTIFIER.fullmatch(name) for name in names), "Unexpected table identifier")
        table_array = ",".join(f"'{name}'" for name in names)
        result[database] = db.rows(f"""BEGIN READ ONLY;
SELECT jsonb_build_object('table', c.relname,
    'columns', (SELECT jsonb_object_agg(a.attname, format_type(a.atttypid, a.atttypmod))
                FROM pg_attribute a WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped),
    'constraints', (SELECT COALESCE(jsonb_agg(pg_get_constraintdef(k.oid) ORDER BY k.conname), '[]')
                    FROM pg_constraint k WHERE k.conrelid = c.oid OR k.confrelid = c.oid),
    'unique_indexes', (SELECT COALESCE(jsonb_agg(pg_get_indexdef(i.indexrelid) ORDER BY i.indexrelid), '[]')
                       FROM pg_index i WHERE i.indrelid = c.oid AND i.indisunique),
    'triggers', (SELECT COALESCE(jsonb_agg(jsonb_build_object('name', tr.tgname, 'enabled', tr.tgenabled,
                   'function', p.proname, 'type', tr.tgtype, 'definition', pg_get_triggerdef(tr.oid))), '[]')
                 FROM pg_trigger tr JOIN pg_proc p ON p.oid = tr.tgfoid
                 WHERE tr.tgrelid = c.oid AND NOT tr.tgisinternal))
FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE n.nspname = 'public' AND c.relname IN ({table_array}) ORDER BY c.relname;
ROLLBACK;""", database=database)
    return result


def original_scan(db, evidence):
    original = (evidence / "p2r6-fullscan.sql").read_text(encoding="utf-8-sig").rstrip().removesuffix(";")
    require(hashlib.sha256(original.encode("utf-8")).hexdigest() == ORIGINAL_SCAN_SHA256,
            "Original organizer scan does not match the reviewed SQL")
    rows = db.rows("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
                   f"SELECT to_jsonb(hit) FROM ({original}) hit;\nROLLBACK;")
    return {row["k"]: row["n"] for row in rows}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--env", required=True, type=Path)
    args = parser.parse_args()
    work = args.work / "p2r6"
    work.mkdir(exist_ok=True)
    require(not (work / "scan-before.json").exists(), "Preserve the first scan evidence")
    _, _, user = open_actor(args.work, args.env)
    save_evidence(work, "tenant", {"factoryId": user["factoryId"], "role": user["roleCode"], "id": user["id"]})
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        inventory = scan(db)
        save_evidence(work, "scan-before", inventory)
        save_evidence(work, "catalog", catalog(db, inventory))
        save_evidence(work, "organizer-rescan", original_scan(db, args.work))
    print(json.dumps(inventory, ensure_ascii=True))


if __name__ == "__main__":
    main()
