"""Opt in with SMARTBI_RLS_PG_TEST=1 on a disposable local PG16/17 cluster."""
import json
import os
import uuid
from contextlib import closing
from pathlib import Path

import pytest


@pytest.mark.integration
def test_rollback_snapshot(tmp_path):
    if os.getenv("SMARTBI_RLS_PG_TEST") != "1":
        pytest.skip("requires a local SmartBI test cluster")
    import psycopg2
    from psycopg2 import sql
    from tests.test_smartbi_sqlalchemy_tenant_guc import LEGACY_DDL, MIGRATIONS, AFFECTED_TABLES

    host, db = os.environ["POSTGRES_HOST"], os.environ["POSTGRES_DB"]
    if host not in ("127.0.0.1", "::1") or not db.endswith(("_test", "_verify")):
        pytest.fail("requires a loopback address and a _test or _verify database")
    settings = dict(host=host, port=int(os.environ["POSTGRES_PORT"]),
                    user=os.environ["POSTGRES_ADMIN_USER"],
                    password=os.getenv("POSTGRES_ADMIN_PASSWORD", ""))
    name = "b655_" + uuid.uuid4().hex
    with closing(psycopg2.connect(dbname=db, **settings)) as cluster:
        cluster.autocommit = True
        with cluster.cursor() as bootstrap:
            bootstrap.execute(sql.SQL("CREATE DATABASE {}").format(sql.Identifier(name)))
            try:
                with closing(psycopg2.connect(dbname=name, **settings)) as conn:
                    conn.autocommit = True
                    with conn.cursor() as cur:
                        cur.execute("CREATE EXTENSION vector; CREATE EXTENSION pg_trgm; CREATE EXTENSION pgcrypto")
                        target, = MIGRATIONS.glob("V20261213_03__*.sql")
                        chain = sorted(p for p in MIGRATIONS.glob("V*.sql") if p < target)
                        assert chain[-1].name.startswith("V20261213_02__")
                        for path in (*LEGACY_DDL, *chain):
                            cur.execute(path.read_text(encoding="utf-8"))
                            cur.execute("DISCARD ALL")
                        print(conn.server_version, len(chain), chain[-1].name)
                        snapshot = MIGRATIONS.parent / "rollback/V20261213_03_snapshot.sql"
                        migration = target.read_text(encoding="utf-8")
                        _round_trip(cur, tmp_path, snapshot, migration, AFFECTED_TABLES)
                        # Exercise the opposite public policy case and multiple roles.
                        cur.execute('DROP POLICY IF EXISTS external_benchmark_public_read ON external_benchmark_observation')
                        cur.execute('CREATE POLICY external_benchmark_public_read ON external_benchmark_observation '
                                    'AS RESTRICTIVE FOR SELECT TO pg_read_all_data, CURRENT_USER USING (false)')
                        cur.execute("DROP POLICY IF EXISTS allow_prune_expired ON gold_read_cache")
                        _round_trip(cur, tmp_path / "variant", snapshot, migration, AFFECTED_TABLES)
            finally:
                bootstrap.execute(sql.SQL("DROP DATABASE {}").format(sql.Identifier(name)))


def _round_trip(cur, directory: Path, snapshot, migration, tables):
    directory.mkdir(exist_ok=True)

    def policies(label):
        cur.execute("SELECT schemaname, tablename, policyname, permissive, roles::text, cmd, qual, with_check "
                    "FROM pg_policies ORDER BY 1, 2, 3")
        rows = cur.fetchall()
        (directory / label).write_text("".join(json.dumps(row) + "\n" for row in rows), encoding="utf-8")
        print(label, len(rows))
        return rows

    before = policies("A")
    cur.execute(snapshot.read_text(encoding="utf-8"))
    output = directory / "rollback-V20261213_03-local.sql"
    output.write_text(cur.fetchone()[0], encoding="utf-8")
    cur.execute(migration)
    changed = policies("after03")
    assert {row[1] for row in set(before) ^ set(changed)} == set(tables)
    for label in ("B", "repeat"):
        cur.execute(output.read_text(encoding="utf-8"))
        assert cur.statusmessage == "COMMIT"
        assert policies(label) == before
