#!/usr/bin/env python3
"""Exercise the migration check through real Git diffs and PostgreSQL 13."""

from pathlib import Path
import subprocess
import sys
import tempfile


GATE = Path(__file__).resolve().parents[1] / "ci" / "check-pg13-migrations.py"
SMARTBI = Path("backend/python/smartbi/database/migrations/V20990101_01__compat.sql")
JAVA = Path("backend/java/cretas-api/src/main/resources/db/migration/V20990101_02__compat.sql")
FLYWAY = JAVA.parent.parent / "flyway" / "V20990101_2__compat.sql"
FLYWAY_NEXT = FLYWAY.with_name("V20990101_10__compat.sql")
BASELINE = Path("ops/db-baseline/prod-schema-baseline.sql")


def verify(container, control):
    with tempfile.TemporaryDirectory(prefix="pg13-migration-test-") as directory:
        repo = Path(directory)

        def git(*args):
            return subprocess.check_output(["git", *args], cwd=repo)

        def fixture(path, sql):
            destination = repo / path
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_text(sql, encoding="utf-8")

        def commit():
            git("add", "--all")
            git("-c", "user.name=PG13 Control", "-c", "user.email=pg13@example.invalid",
                "-c", "commit.gpgsign=false", "-c", "core.hooksPath=" + str(repo / "no-hooks"),
                "commit", "--quiet", "-m", "migration control")

        git("init", "--quiet")
        fixture(SMARTBI, "SELECT 1;")
        fixture(BASELINE, "-- flyway_schema_history baseline version: 20261101.37\n"
                          "CREATE SCHEMA public;\nCREATE TABLE existing_table(id integer);")
        fixture(Path("unrelated.sql"), "SELECT 1;")
        commit()
        base = git("rev-parse", "HEAD").decode().strip()

        if control == "positive":
            # PG13's grammar accepts the option name, so the static rule must catch it.
            fixture(SMARTBI, 'CREATE VIEW example WITH (security_barrier = true,\n'
                             '/* comment */ "security_invoker" = true) AS SELECT 1;')
            # The second statement proves the parser scans the entire file.
            fixture(JAVA, "SELECT 1;\nMERGE INTO target USING source ON true "
                          "WHEN MATCHED THEN DO NOTHING;")
            fixture(FLYWAY, "CREATE UNIQUE INDEX example ON target (id) NULLS NOT DISTINCT;")
        else:
            fixture(SMARTBI, "/* MERGE INTO /* nested */ NULLS NOT DISTINCT */\n"
                             "CREATE VIEW example AS SELECT 1 AS id, "
                             "'WITH (security_invoker = true)' AS sample;")
            # Parse a valid migration that depends on an existing deployment schema.
            fixture(JAVA, "ALTER TABLE deployed_table ADD COLUMN note text;")
            fixture(FLYWAY, "ALTER TABLE existing_table ADD COLUMN note text;")
            fixture(FLYWAY_NEXT, "INSERT INTO existing_table (id, note) VALUES (1, 'ordered');")
        fixture(Path("unrelated.sql"), "INVALID OUTSIDE MIGRATION DIRECTORIES")
        result_path = "[PG13 static] " + SMARTBI.as_posix()
        commit()
        result = subprocess.run(
            [sys.executable, str(GATE), "--container", container, "--base", base],
            cwd=repo, capture_output=True, encoding="utf-8",
        )
        output = result.stdout + result.stderr
        print(output, end="")
        expected_exit = 1 if control == "positive" else 0
        expected_count = 3 if control == "positive" else 4
        expected = [result_path, "[PG13 static] " + JAVA.as_posix(),
                    f"Changed SQL migrations: {expected_count}", "PostgreSQL server version: 13."]
        if control == "positive":
            expected += [SMARTBI.as_posix() + ":2: PostgreSQL 15+ feature: security_invoker",
                         JAVA.as_posix() + ": PostgreSQL 13 parser rejected SQL",
                         FLYWAY.as_posix() + ": PostgreSQL 13 parser rejected SQL",
                         '"MERGE"', '"NULLS"']
        else:
            expected += ["[PG13 replay] " + FLYWAY.as_posix(),
                         "[PG13 replay] " + FLYWAY_NEXT.as_posix(),
                         "Java: applied 2 migrations above baseline 20261101.37"]
        if result.returncode != expected_exit or any(item not in output for item in expected):
            raise SystemExit(f"{control} control failed: expected exit {expected_exit}, got {result.returncode}")
        print(f"{control} control: gate exit={result.returncode} (as expected)")
        return result.returncode


if __name__ == "__main__":
    if len(sys.argv) == 2:
        for case in ("positive", "negative"):
            verify(sys.argv[1], case)
    elif len(sys.argv) == 3 and sys.argv[2] in ("positive", "negative"):
        sys.exit(verify(sys.argv[1], sys.argv[2]))
    else:
        raise SystemExit(f"usage: {sys.argv[0]} CONTAINER [positive|negative]")
