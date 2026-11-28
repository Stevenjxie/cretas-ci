"""Scan tenant-owned public relations with the P2R6 marker and JSON support."""

import argparse
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from p2r3_db import ScopedDatabase

FACTORY = "LSMDEMO"
MARKER = "演示·"
TYPES = {"text", "character varying", "character", "json", "jsonb"}
DATABASES = ("cretas_prod_db", "smartbi_prod_db")
EXEMPT_TABLES = {"process_sheet_row_change_log", "operation_logs"}
TARGET_COLUMNS = {"production_workflow_instances": "nodes_json", "product_process_workflows": "nodes_json",
                  "product_process_workflow_revisions": "nodes_json", "bom_recipes": "workflow_nodes_snapshot_json",
                  "production_reports": "custom_fields", "process_sheet_rows": "row_payload"}
CONTROL_TABLES = set(TARGET_COLUMNS) | {"work_processes", "production_plans", "production_settlement_labor"}


def ident(name):
    return '"' + name.replace('"', '""') + '"'


def literal(value):
    return "'" + value.replace("'", "''") + "'"


def catalog(db, database):
    rows = db.rows((HERE / "catalog.sql").read_text(encoding="utf-8"), database=database)
    if not rows:
        raise RuntimeError(f"Empty catalog for {database}")
    return {row["table"]: row for row in rows}


def owner_paths(schema, table, visited=()):
    if table in visited:
        return []
    if "factory_id" in schema[table]["columns"]:
        return [()]
    return [((edge["table"], tuple(map(tuple, edge["pairs"]))), *tail)
            for edge in schema[table]["parents"] if edge["table"] in schema
            for tail in owner_paths(schema, edge["table"], (*visited, table))]


def owner_select(path):
    relations, conditions = [], []
    for index, (table, pairs) in enumerate(path, 1):
        relations.append(f"public.{ident(table)} p{index}")
        child = "t" if index == 1 else f"p{index - 1}"
        conditions.extend(f"{child}.{ident(left)} = p{index}.{ident(right)}" for left, right in pairs)
    return (f"SELECT p{len(path)}.factory_id::text AS factory_id FROM " + ", ".join(relations)
            + " WHERE " + " AND ".join(conditions))


def table_scan(table, cols, paths):
    relation = f"public.{ident(table)} t"
    controls = table in CONTROL_TABLES
    if paths == [()]:
        tenant, ambiguous = "t.factory_id::text", "false"
        predicate = "true" if controls else "t.factory_id = 'LSMDEMO'"
    else:
        owners = " UNION ".join(owner_select(path) for path in sorted(set(paths)))
        relation += (" LEFT JOIN LATERAL (SELECT factory_id, count(*) OVER () AS owner_count FROM ("
                     + owners + ") candidates WHERE factory_id IS NOT NULL) owner ON true")
        tenant, ambiguous = "owner.factory_id", "owner.owner_count > 1"
        predicate = "true"
    clauses = [f"t.{ident(col)}::text LIKE {literal('%' + MARKER + '%')}" for col in cols]
    counts = ", ".join(f"count(*) FILTER (WHERE {clause})" for clause in clauses)
    hits = " OR ".join(clauses)
    names = ", ".join(map(literal, cols))
    return f"""
SELECT jsonb_build_object('table', {literal(table)}, 'factory_id', factory_id,
    'rows', rows, 'matching_rows', matching_rows, 'ambiguous_hits', ambiguous_hits,
    'hits', coalesce((SELECT jsonb_object_agg(col, n)
                       FROM unnest(ARRAY[{names}], counts) hit(col, n) WHERE n > 0), '{{}}'::jsonb))
FROM (
    SELECT {tenant} AS factory_id, count(*) AS rows, count(*) FILTER (WHERE {hits}) AS matching_rows,
           count(*) FILTER (WHERE ({ambiguous}) AND ({hits})) AS ambiguous_hits, ARRAY[{counts}] AS counts
    FROM {relation} WHERE {predicate}
    GROUP BY 1
) scoped WHERE factory_id = 'LSMDEMO' OR matching_rows > 0 OR {str(controls).lower()}
ORDER BY factory_id;"""


def scan(db, database):
    schema = catalog(db, database)
    coverage, statements = {}, ["BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;",
                                "SET LOCAL statement_timeout = '15s';"]
    for table, metadata in schema.items():
        cols = [col for col, kind in sorted(metadata["columns"].items()) if kind in TYPES]
        paths = owner_paths(schema, table)
        if cols and paths:
            coverage[table] = {"kind": metadata["kind"], "columns": cols,
                               "owner_paths": [[{"table": parent, "pairs": [list(pair) for pair in pairs]}
                                                for parent, pairs in path] for path in paths]}
            statements.append(table_scan(table, cols, paths))
    if database == DATABASES[0] and any(col not in coverage.get(table, {}).get("columns", [])
                                        for table, col in TARGET_COLUMNS.items()):
        raise RuntimeError("One or more P2R8 target columns are missing from scan coverage")
    sql = "\n".join([*statements, "ROLLBACK;"])
    try:
        rows = db.rows(sql, database=database)
    except RuntimeError as error:
        match = re.search(r"<stdin>:(\d+):", str(error))
        if not match:
            raise
        only_statements = sql.splitlines()[:int(match[1])]
        table = next(line for line in reversed(only_statements) if line.startswith("SELECT jsonb_build_object"))
        raise RuntimeError(f"Scan failed around {table}: {error}") from None
    if not coverage or not any(row["factory_id"] == FACTORY and row["rows"] > 0 for row in rows):
        raise RuntimeError(f"Missing scan coverage or LSMDEMO positive control: {database}")
    return {"database": database, "coverage": coverage, "rows": rows}


def local_hits(report):
    return {f"{row['table']}.{col}": count
            for row in report["rows"] if row["factory_id"] == FACTORY and row["table"] not in EXEMPT_TABLES
            for col, count in row["hits"].items()}


def outside_hits(report):
    return {(row["table"], row["factory_id"]): row["hits"]
            for row in report["rows"] if row["factory_id"] != FACTORY and row["hits"]}


def unresolved(report):
    return [row for row in report["rows"] if row["table"] not in EXEMPT_TABLES
            and (row["ambiguous_hits"] or (row["factory_id"] is None and row["matching_rows"]))]


def compare(before, after):
    if before["database"] != after["database"] or before["coverage"] != after["coverage"]:
        raise RuntimeError(f"Changed scan coverage in {after['database']}")
    if outside_hits(before) != outside_hits(after):
        raise RuntimeError(f"Other-tenant marker counts changed in {after['database']}")
    def control_count(report):
        return {(row["table"], row["factory_id"]): row["rows"]
                for row in report["rows"] if row["factory_id"] != FACTORY and row["table"] in CONTROL_TABLES}

    if control_count(before) != control_count(after):
        raise RuntimeError(f"Other-tenant target row counts changed in {after['database']}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--gate", action="store_true")
    args = parser.parse_args()
    with ScopedDatabase(args.host) as db:
        reports = [scan(db, database) for database in DATABASES]
    with args.output.open("x", encoding="utf-8") as file:
        json.dump(reports, file, ensure_ascii=False, indent=2)
    if args.baseline:
        before = json.loads(args.baseline.read_text(encoding="utf-8"))
        for previous, current in zip(before, reports, strict=True):
            compare(previous, current)
    for report in reports:
        print(json.dumps({"database": report["database"], "tables_and_views": len(report["coverage"]),
                          "local_hits": local_hits(report), "unresolved": unresolved(report)}, ensure_ascii=True))
    if args.gate and any(local_hits(report) or unresolved(report) for report in reports):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
