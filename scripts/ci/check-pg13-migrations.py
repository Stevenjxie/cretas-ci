#!/usr/bin/env python3
"""Check migration changes in an isolated PostgreSQL 13 service container (or job-local server)."""

import argparse
import os
from pathlib import Path
import re
import subprocess
import sys
from uuid import uuid4


JAVA_FLYWAY = "backend/java/cretas-api/src/main/resources/db/flyway"
JAVA_LEGACY = "backend/java/cretas-api/src/main/resources/db/migration"
SMARTBI = "backend/python/smartbi/database/migrations"
JAVA_BASELINE = "ops/db-baseline/prod-schema-baseline.sql"
MIGRATION_DIRS = (JAVA_FLYWAY, JAVA_LEGACY, SMARTBI)
FLYWAY_VERSION = re.compile(r"V([0-9]+(?:[._][0-9]+)*)__.*\.sql")

# Raw parsing cannot validate view options, type names or function availability.
# https://www.postgresql.org/docs/release/14.0/
# https://www.postgresql.org/docs/release/15.0/
# https://www.postgresql.org/docs/release/16.0/
# https://www.postgresql.org/docs/release/17.0/
# https://www.postgresql.org/docs/release/18.0/
FEATURES = {
    14: r"\b(?:date_bin|range_agg|range_intersect_agg|unistr)\"?\s*\("
        r"|\b(?:int4|int8|num|ts|tstz|date)multirange\b"
        r"|\banycompatible(?:array|nonarray|range|multirange)?\b",
    15: r"\b(?:with|set|reset)\s*\([^();]*?(?P<option>\bsecurity_invoker\b)(?=\"?\s*[=,)])"
        r"|\b(?:regexp_count|regexp_instr|regexp_like|regexp_substr)\"?\s*\(",
    16: r"\b(?:pg_input_is_valid|pg_input_error_info|date_add|date_subtract"
        r"|json_array|json_arrayagg|json_objectagg|array_sample|array_shuffle|any_value|random_normal)\"?\s*\(",
    17: r"\b(?:json_table|json_exists|json_query|json_value|json_scalar|json_serialize"
        r"|merge_action)\"?\s*\(",
    18: r"\b(?:uuidv4|uuidv7|uuid_extract_timestamp|uuid_extract_version|casefold"
        r"|crc32|crc32c)\"?\s*\(",
}
# Preserve offsets for diagnostics. Quoted identifiers stay visible for view options.
SQL_TOKEN = re.compile(
    r"/\*|--[^\n]*|(?<![\w$])[eE]'(?:''|\\[\s\S]|[^'\\])*'"
    r"|'(?:''|[^'])*'|\"(?:\"\"|[^\"])*\"|(?<![\w$])\$(?:[^\W\d]\w*)?\$"
)
COMMENT_BOUNDARY = re.compile(r"/\*|\*/")


def mask_literals_and_comments(sql):
    """Remove SQL comments and literals from the feature scan, with nesting support."""
    parts = []
    offset = 0
    while match := SQL_TOKEN.search(sql, offset):
        parts.append(sql[offset:match.start()])
        token = match.group()
        end = match.end()
        if token == "/*":
            depth = 1
            for boundary in COMMENT_BOUNDARY.finditer(sql, end):
                depth += 1 if boundary.group() == "/*" else -1
                if not depth:
                    end = boundary.end()
                    break
            else:
                end = len(sql)
        elif token.startswith("$"):
            closing = sql.find(token, end)
            end = len(sql) if closing == -1 else closing + len(token)
        masked = sql[match.start():end]
        parts.append(masked if token.startswith('"') else re.sub(r"[^\n]", " ", masked))
        offset = end
    parts.append(sql[offset:])
    return "".join(parts)


LOCAL_PREFIX = "local:"


def psql(container, sql, *, db="postgres", transaction=False):
    # "local:<port>": a throwaway PostgreSQL 13 server started by the job itself on a
    # self-hosted macOS runner (CI_RUNNER_ALL_MINI), where service containers are unsupported.
    # PG13_PSQL names its psql binary; the server version check in main() still applies.
    if container.startswith(LOCAL_PREFIX):
        port = container[len(LOCAL_PREFIX):]
        if not port.isdigit():
            raise RuntimeError(f"invalid local PostgreSQL target: {container!r}")
        target = [os.environ.get("PG13_PSQL", "psql"), "-h", "127.0.0.1", "-p", port]
    else:
        target = ["docker", "exec", "-i", container, "psql"]
    command = [*target, "-X", "-qAt", "-U", "postgres",
               "-d", db, "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=terse"]
    if transaction:
        command.append("--single-transaction")
    return subprocess.run(
        [*command, "-f", "-"], input=sql.encode("utf-8"), capture_output=True, timeout=60
    )


def require_success(result, task):
    if result.returncode:
        detail = result.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"{task}: psql exit {result.returncode}\n{detail}")


def parse_migration(container, name, sql):
    # SPI parses every statement before executing the first one. Stop on the
    # sentinel before the migration body can resolve a relation or run any SQL.
    # https://github.com/postgres/postgres/blob/REL_13_STABLE/src/backend/executor/spi.c
    encoded = sql.encode("utf-8").hex()
    parser_check = f"""
DO $pg13$
BEGIN
    EXECUTE 'SELECT 1 / 0; ' || convert_from(decode('{encoded}', 'hex'), 'UTF8');
    RAISE EXCEPTION 'PG13 parser sentinel did not fire';
EXCEPTION WHEN division_by_zero THEN
    NULL;
END
$pg13$;
"""
    result = psql(container, parser_check)
    if result.returncode == 3:
        detail = result.stderr.decode("utf-8", errors="replace").strip()
        print(f"{name}: PostgreSQL 13 parser rejected SQL: {detail}", file=sys.stderr)
        return False
    require_success(result, name)

    masked = mask_literals_and_comments(sql)
    compatible = True
    for version, pattern in FEATURES.items():
        for match in re.finditer(pattern, masked, re.IGNORECASE):
            group = "option" if match.groupdict().get("option") else 0
            line = masked.count("\n", 0, match.start(group)) + 1
            feature = match.group(group).rstrip('\" (\t\n')
            print(f"{name}:{line}: PostgreSQL {version}+ feature: {feature}", file=sys.stderr)
            compatible = False
    return compatible


def version_key(version):
    return tuple(map(int, re.split(r"[._]", version)))


def versioned_sql(path):
    match = FLYWAY_VERSION.fullmatch(path.name)
    return version_key(match[1]) if match else None


def changed_migrations(base):
    result = subprocess.check_output(
        ["git", "diff", "--name-only", "-z", "--no-renames", "--diff-filter=ACMT",
         base, "HEAD", "--", *MIGRATION_DIRS]
    )
    paths = [Path(name) for name in result.decode("utf-8").split("\0") if name]
    return sorted((path for path in paths if path.suffix.lower() == ".sql"),
                  key=lambda path: (path.parent, versioned_sql(path) or (), path.name))


def replay_java(container, changed):
    active = [path for path in changed if Path(JAVA_FLYWAY) in path.parents
              and versioned_sql(path) is not None]
    if not active:
        return True

    baseline = Path(JAVA_BASELINE).read_text(encoding="utf-8")
    version = re.search(r"^-- flyway_schema_history .*?: ([0-9.]+)$", baseline, re.MULTILINE)
    baseline, removed = re.subn(r"^CREATE SCHEMA public;$", "", baseline, flags=re.MULTILINE)
    if not version or removed != 1:
        raise RuntimeError("Cannot load the Java schema baseline: unexpected dump format")
    floor = version_key(version[1])
    if not any(versioned_sql(path) > floor for path in active):
        print(f"Java: changed Flyway versions are covered by the {version[1]} baseline; static checks only")
        return True

    db = f"pg13_java_{uuid4().hex}"
    require_success(psql(container, f"CREATE DATABASE {db};"), "create isolated Java database")
    try:
        require_success(psql(container, "CREATE EXTENSION vector;", db=db), "install pgvector")
        require_success(psql(container, baseline, db=db), "load Java schema baseline")
        tail = [path for path in Path(JAVA_FLYWAY).rglob("V*.sql")
                if versioned_sql(path) and versioned_sql(path) > floor]
        for path in sorted(tail, key=versioned_sql):
            print(f"[PG13 replay] {path.as_posix()}", flush=True)
            result = psql(container, path.read_text(encoding="utf-8-sig"), db=db, transaction=True)
            if result.returncode == 3:
                print(result.stderr.decode("utf-8", errors="replace").strip(), file=sys.stderr)
                return False
            require_success(result, path)
        print(f"Java: applied {len(tail)} migrations above baseline {version[1]}")
        return True
    finally:
        require_success(psql(container, f"DROP DATABASE {db};"), "drop isolated Java database")


def main():
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--container", required=True, help="ID of the disposable PostgreSQL 13 container, or local:<port> for a job-local server")
    args.add_argument("--base", required=True, help="Base commit of the checked-out PR or merge group")
    options = args.parse_args()
    try:
        version = psql(options.container, "SHOW server_version; SHOW server_version_num;")
        require_success(version, "read PostgreSQL server version")
        name, number = version.stdout.decode().splitlines()
        print(f"PostgreSQL server version: {name}", flush=True)
        if int(number) // 10000 != 13:
            raise RuntimeError(f"Expected PostgreSQL 13, got server_version_num={number}")

        changed = changed_migrations(options.base)
        print(f"Changed SQL migrations: {len(changed)}", flush=True)
        if any(Path(SMARTBI) in path.parents for path in changed):
            print("SmartBI: static checks only; its historical migrations require a pre-existing schema")
        compatible = True
        for path in changed:
            print(f"[PG13 static] {path.as_posix()}", flush=True)
            if path.is_symlink() or not path.is_file():
                raise RuntimeError(f"{path}: expected a regular SQL file")
            if not parse_migration(options.container, path.as_posix(), path.read_text(encoding="utf-8-sig")):
                compatible = False
        return 0 if compatible and replay_java(options.container, changed) else 1
    except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as error:
        print(f"PG13 check could not complete: {error}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
