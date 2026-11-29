"""Back up and apply exact R2 display-name changes inside one tenant transaction."""

import argparse
import json
from collections import Counter
from datetime import datetime, timedelta, timezone
from pathlib import Path

from backup import ssh
from readback import PILOT, open_actor, require
from r2_names import JSON_FIELDS, JSON_NAME_KEYS, TARGETS, candidates, marked_leaves, names, owner_filter
from scan import DATABASES, FACTORY, MARKER, ScopedDatabase, catalog, ident, literal

TASK = "LSMDEMO-DATA-1128-P2R8-R2"
ZONE = timezone(timedelta(hours=8))


def write_window(*, runway_minutes=0):
    now = datetime.now(ZONE)
    minute = now.hour * 60 + now.minute
    require(not (23 * 60 - runway_minutes <= minute < 23 * 60 + 20),
            "The LSMDEMO 23:00–23:20 write window or its launch cutoff is closed")


def sql_write_window(runway_minutes=0):
    cutoff = (datetime(2000, 1, 1, 23) - timedelta(minutes=runway_minutes)).strftime("%H:%M")
    return ("NOT ((clock_timestamp() AT TIME ZONE 'Asia/Singapore')::time >= " + literal(cutoff)
            + " AND (clock_timestamp() AT TIME ZONE 'Asia/Singapore')::time < '23:20')")


def save(path, data):
    with path.open("x", encoding="utf-8") as file:
        json.dump(data, file, indent=2, ensure_ascii=False)


def plan(schema, rows, mapping):
    changes, pending = {}, Counter()
    for row in rows:
        table = row["table"]
        if schema[table]["update_triggers"]:
            pending[table, "update trigger changes a protected field"] += 1
            continue
        updates = {}
        for col, value in row["values"].items():
            if not value or MARKER not in value:
                continue
            if col not in JSON_FIELDS:
                if value in mapping:
                    updates[col] = mapping[value]
                else:
                    pending[table, "no exact full-field name mapping"] += 1
                continue
            paths = []
            for path, old in marked_leaves(json.loads(value)):
                if path and path[-1] in JSON_NAME_KEYS and old in mapping:
                    paths.append({"path": path, "old": old, "new": mapping[old]})
                else:
                    pending[table, "no exact name at the reviewed JSON path"] += 1
            if paths:
                require(schema[table]["columns"][col] == "jsonb", f"Unverified JSON type for {table}.{col}")
                updates[col] = paths
        if updates:
            changes.setdefault(table, []).append({"id": row["id"], "digest": row["digest"], "patch": updates})
    return changes, [{"table": table, "reason": reason, "count": n} for (table, reason), n in sorted(pending.items())]


def packet(rows):
    return f"jsonb_to_recordset({literal(json.dumps(rows, ensure_ascii=False))}::jsonb) AS p(id text, digest text, patch jsonb)"


def row_digest():
    return "encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex')"


def target(schema, table, *, only=False):
    relation = ("ONLY " if only else "") + f"public.{ident(table)}"
    return (f"{relation} t JOIN {{source}} ON t.id::text = p.id AND {row_digest()} = p.digest "
            f"WHERE {owner_filter(schema, table)}")


VERIFY_CSV = """
import csv
import hashlib
import json
import sys
from pathlib import Path

csv.field_size_limit(64 * 1024 * 1024)
expected = json.load(sys.stdin)
root = Path(sys.argv[1])
assert {p.stem for p in root.glob('*.csv')} == set(expected)
for path in sorted(root.glob('*.csv')):
    key = expected[path.stem]
    with path.open(encoding='utf-8', newline='') as source:
        rows = csv.DictReader(source, strict=True)
        ids = []
        for row in rows:
            assert row.get('factory_id', 'LSMDEMO') == 'LSMDEMO' and None not in row
            ids.append(row[key] if isinstance(key, str) else [row[part] or None for part in key])
    assert all(ids) and len(ids) == len({json.dumps(item) for item in ids})
    print(json.dumps(dict(table=path.stem, ids=ids, sha256=hashlib.sha256(path.read_bytes()).hexdigest())))
"""


def backup_sources(sources, label, database=DATABASES[0], *, campaign="p2r8-r2", runway_minutes=0):
    write_window(runway_minutes=runway_minutes)
    path = f"/var/backups/lsmdemo-{campaign}-{label}-{datetime.now(ZONE):%Y%m%d-%H%M%S}"
    ssh(["mkdir", "-m", "0700", "--", path])
    write_window(runway_minutes=runway_minutes)
    ssh(["chown", "postgres:postgres", "--", path])
    print(json.dumps({"backup_path": path}), flush=True)
    sql = ["BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;", "SET LOCAL statement_timeout = '15s';"]
    for table, (key, source) in sources.items():
        cols = [key] if isinstance(key, str) else key
        order = ", ".join(f"t.{ident(col)}" for col in cols)
        key_sql = f"{order}::text" if isinstance(key, str) else (
            "jsonb_build_array(" + ", ".join(f"NULLIF(t.{ident(col)}::text, '')" for col in cols) + ")")
        sql.append(checked(sql_write_window(runway_minutes)))
        sql.append(f"COPY (SELECT t.* {source} ORDER BY {order}) TO {literal(path + '/' + table + '.csv')} WITH (FORMAT CSV, HEADER true, ENCODING 'UTF8');")
        sql.append(f"SELECT jsonb_build_object('table', {literal(table)}, 'ids', "
                   f"COALESCE(jsonb_agg({key_sql} ORDER BY {order}), '[]'::jsonb)) {source};")
    write_window(runway_minutes=runway_minutes)
    copied = ssh(["sudo", "-n", "-u", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                  "-d", database, "-f", "-"], "\n".join([*sql, "ROLLBACK;"]))
    verified = ssh(["python3", "-c", VERIFY_CSV, path], json.dumps({t: k for t, (k, _) in sources.items()}))
    expected = {row["table"]: row["ids"] for row in map(json.loads, copied.splitlines())}
    files = list(map(json.loads, verified.splitlines()))
    require({row["table"]: row["ids"] for row in files} == expected, "Full-row CSV IDs differ from backup source")
    return {"directory": path, "files": files}


def updated_json(col):
    patch = f"p.patch->{literal(col)}"
    path = "ARRAY(SELECT jsonb_array_elements_text(changes->position->'path'))"
    return f"""CASE WHEN {patch} IS NULL THEN t.{ident(col)} ELSE (
        WITH RECURSIVE edit(position, value, changes) AS (
            SELECT 0, t.{ident(col)}, {patch}
            UNION ALL
            SELECT position + 1,
                CASE WHEN value #> {path} = changes->position->'old'
                     THEN jsonb_set(value, {path}, changes->position->'new', false) END, changes
            FROM edit WHERE position < jsonb_array_length(changes)
        ) SELECT value FROM edit ORDER BY position DESC LIMIT 1) END"""


def checked(condition):
    return f"""SELECT ({condition}) AS r2_pass \\gset
\\if :r2_pass
\\else
SELECT 1 / 0;
\\endif"""


def transaction(schema, changes, commit=False, *, timestamp_triggers=None, runway_minutes=0, expected_digests=None):
    inside_window = sql_write_window(runway_minutes)
    sql = ["BEGIN ISOLATION LEVEL SERIALIZABLE;", "SET LOCAL lock_timeout = '3s';",
           "SET LOCAL statement_timeout = '15s';", "SET LOCAL standard_conforming_strings = on;"]
    if timestamp_triggers is not None:
        sql.extend(f"LOCK TABLE ONLY public.{ident(table)} IN ROW EXCLUSIVE MODE;" for table in changes)
    sql.append(checked(f"current_database() = 'cretas_prod_db' AND {inside_window}"))
    for table, rows in changes.items():
        columns = TARGETS[table]
        fqn = f"public.{ident(table)}"
        only = timestamp_triggers is not None
        trigger = (timestamp_triggers or {}).get(table)
        if timestamp_triggers is not None:
            relation = literal(fqn) + "::regclass"
            sql.append(checked(f"""{inside_window} AND current_setting('session_replication_role') = 'origin'
                AND
                (SELECT relkind = 'r' FROM pg_class WHERE oid = {relation})
                AND NOT EXISTS (SELECT FROM pg_inherits WHERE inhparent = {relation} OR inhrelid = {relation})
                AND NOT EXISTS (SELECT FROM pg_rewrite WHERE ev_class = {relation} AND ev_type = '2')
                AND {unchanged_foreign_keys(relation, columns)}"""))
        if trigger is None:
            sql.append(checked(f"""NOT EXISTS (SELECT FROM pg_trigger
            WHERE tgrelid = {literal(fqn)}::regclass AND NOT tgisinternal
              AND tgenabled <> 'D' AND tgtype & 16 <> 0)"""))
        else:
            sql.extend([timestamp_only_guard(table, trigger),
                        "SET LOCAL session_replication_role = replica;"])
        projections = []
        for col in columns:
            value = updated_json(col) if col in JSON_FIELDS else f"COALESCE(p.patch->>{literal(col)}, t.{ident(col)})"
            projections.append(f"{value} AS {ident(col)}")
        excluded = ", ".join(map(literal, columns))
        protected = f"to_jsonb(t) - ARRAY[{excluded}]"
        fields = ", ".join(f"{ident(col)} = e.{ident(col)}" for col in columns)
        verify = " AND ".join(f"t.{ident(col)} IS NOT DISTINCT FROM e.{ident(col)}" for col in columns)
        if expected_digests is not None:
            expected = literal(json.dumps(expected_digests[table], ensure_ascii=False))
            verify += f" AND {row_digest()} = ({expected}::jsonb->>t.id::text)"
        not_null = " AND ".join(f"(t.{ident(col)} IS NULL OR e.{ident(col)} IS NOT NULL)" for col in columns)
        source = target(schema, table, only=only).format(source=packet(rows))
        writable = ("ONLY " if only else "") + fqn
        sql.append(f"""
WITH expected AS MATERIALIZED (
    SELECT t.id, {protected} AS protected, {row_digest()} AS digest, {', '.join(projections)}
    FROM {source}
), changed AS (
    UPDATE {writable} t SET {fields}
    FROM expected e WHERE t.id = e.id AND {row_digest()} = e.digest
      AND {owner_filter(schema, table)} AND {not_null}
    RETURNING t.id, ({protected}) = e.protected AND ({verify}) AS verified, {row_digest()} AS digest
)
SELECT count(*) = {len(rows)} AND COALESCE(bool_and(verified), false) AS all_verified,
    COALESCE(jsonb_object_agg(id, digest), '{{}}'::jsonb)::text AS after_digests FROM changed \\gset
\\if :all_verified
SELECT jsonb_build_object('table', {literal(table)}, 'rows', {len(rows)}, 'protected_fields_unchanged', true,
    'digests', :'after_digests'::jsonb);
\\else
SELECT 1 / 0;
\\endif""")
        if trigger is not None:
            sql.append("SET LOCAL session_replication_role = origin;")
    sql.append(checked(inside_window))
    sql.append("COMMIT;" if commit else "ROLLBACK;")
    return "\n".join(sql)


def timestamp_only_guard(table, trigger):
    trigger_name, function_name = trigger
    relation = literal(f"public.{ident(table)}") + "::regclass"
    allowed_definition = literal(f"CREATE TRIGGER {trigger_name} BEFORE UPDATE ON public.{table} "
                                 f"FOR EACH ROW EXECUTE FUNCTION {function_name}()")
    function_body = literal("\nBEGIN\n    NEW.updated_at = NOW();\n    RETURN NEW;\nEND;\n")
    return checked(f"""(SELECT count(*) = 1 AND bool_and(t.tgenabled = 'O'
          AND pg_get_triggerdef(t.oid) = {allowed_definition}
          AND p.pronamespace = 'public'::regnamespace AND p.prosrc = {function_body}
          AND p.prolang = (SELECT oid FROM pg_language WHERE lanname = 'plpgsql'))
        FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
        WHERE t.tgrelid = {relation} AND NOT t.tgisinternal AND t.tgenabled <> 'D' AND t.tgtype & 16 <> 0)""")


def unchanged_foreign_keys(relation, columns):
    patched_columns = ", ".join(map(literal, columns))
    # Permit only FK check triggers whose keys contain none of the edited columns.
    return f"""NOT EXISTS (SELECT FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
        LEFT JOIN pg_constraint c ON c.oid = t.tgconstraint
        WHERE t.tgrelid = {relation} AND t.tgisinternal AND t.tgenabled <> 'D' AND t.tgtype & 16 <> 0
          AND (t.tgenabled <> 'O' OR p.proname <> 'RI_FKey_check_upd' OR c.contype IS DISTINCT FROM 'f'
            OR EXISTS (SELECT FROM pg_attribute a WHERE a.attrelid = t.tgrelid
                       AND a.attnum = ANY(c.conkey) AND a.attname IN ({patched_columns}))))"""


def read_committed(db, schema, changed, *, only=False):
    sql = ["BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;"]
    for item in changed:
        table = item["table"]
        ids = ", ".join(map(literal, item["digests"]))
        relation = ("ONLY " if only else "") + f"public.{ident(table)}"
        sql.append(f"""SELECT jsonb_build_object('table', {literal(table)}, 'rows', count(*),
            'digests', jsonb_object_agg(t.id, {row_digest()}))
            FROM {relation} t WHERE {owner_filter(schema, table)} AND t.id::text IN ({ids});""")
    readback = db.rows("\n".join([*sql, "ROLLBACK;"]))
    require(readback == [{key: item[key] for key in ("table", "rows", "digests")} for item in changed],
            "Committed rows did not match all verified IDs and full-row digests")
    return readback


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--confirm", choices=[TASK])
    args = parser.parse_args()
    args.output.mkdir()
    actor, tenant = open_actor(args.env)
    actor.session.close()
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        schema = catalog(db, DATABASES[0])
        mapping, masters = names(db, args.work)
        changes, pending = plan(schema, candidates(db, schema), mapping)
        require(bool(changes), "A fresh nonempty display plan is required")
        save(args.output / "plan.json", {"tenant": tenant, "masters": masters, "changes": changes, "pending": pending})
        if args.confirm:
            sources = {t: ("id", "FROM " + target(schema, t).format(source=packet(rows))) for t, rows in changes.items()}
            manifest = backup_sources(sources, "display")
            require({f["table"]: set(f["ids"]) for f in manifest["files"]}
                    == {table: {r["id"] for r in rows} for table, rows in changes.items()},
                    "Backup cohort differs from the guarded write plan")
            save(args.output / "backup.json", manifest)
        if args.confirm:
            write_window()
            save(args.output / "rollback-probe.json", db.rows(transaction(schema, changes)))
            write_window()
            save(args.output / "write-intent.json", {"factoryId": FACTORY, "task": TASK})
            committed = db.rows(transaction(schema, changes, commit=True))
            save(args.output / "committed.json", committed)
            save(args.output / "readback.json", read_committed(db, schema, committed))
        print(json.dumps({"written": bool(args.confirm), "rows": {t: len(r) for t, r in changes.items()}, "pending": pending}))


if __name__ == "__main__":
    main()
