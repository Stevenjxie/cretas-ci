"""Run the scan in a disposable local PostgreSQL cluster over a private Unix socket."""

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from scan import DATABASES, MARKER, TARGET_COLUMNS, compare, ident, local_hits, outside_hits, scan, unresolved


class FixtureDatabase:
    def rows(self, sql, database=None):
        run = subprocess.run(["psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-d", "p2r8_scan_fixture"],
                             input=sql, encoding="utf-8", capture_output=True, check=False)
        if run.returncode != 0:
            raise RuntimeError(run.stderr)
        return [json.loads(line) for line in run.stdout.splitlines()]


class ScannerTest(unittest.TestCase):
    def test_json_fk_tenant_attribution_and_gate(self):
        db = FixtureDatabase()
        definitions = [f"CREATE TABLE {ident(table)} (factory_id text NOT NULL, {ident(col)} jsonb);"
                       for table, col in TARGET_COLUMNS.items()]
        db.rows("\n".join(definitions) + f"""
            INSERT INTO production_reports VALUES ('LSMDEMO', '{{"processName":"{MARKER}测试",
                                                               "processEntryStepKey":"1|{MARKER}测试|工序"}}'),
                                                  ('F006', '{{"processName":"{MARKER}对照"}}');
            CREATE TABLE parent (id integer, discriminator integer, factory_id text NOT NULL,
                                 PRIMARY KEY (id, discriminator));
            CREATE TABLE middle (id integer PRIMARY KEY, parent_id integer, discriminator integer,
                                 FOREIGN KEY (parent_id, discriminator) REFERENCES parent);
            CREATE TABLE child (id integer PRIMARY KEY, middle_id integer REFERENCES middle,
                                second_parent_id integer, discriminator integer,
                                FOREIGN KEY (second_parent_id, discriminator) REFERENCES parent,
                                payload json);
            CREATE TABLE operation_logs (factory_id text, payload jsonb);
            INSERT INTO operation_logs VALUES ('LSMDEMO', '{{"error":"{MARKER}审计"}}');
            INSERT INTO parent VALUES (1, 1, 'LSMDEMO'), (2, 1, 'F006');
            INSERT INTO middle VALUES (1, 1, 1), (2, 2, 1);
            INSERT INTO child VALUES
                (1, 1, 1, 1, '{{"name":"{MARKER}同厂双路径"}}'),
                (2, 1, 2, 1, '{{"name":"{MARKER}归属冲突"}}'),
                (3, null, null, null, '{{"name":"{MARKER}无归属"}}'),
                (4, 2, null, null, '{{"name":"{MARKER}只属F006"}}');
        """)
        before = scan(db, DATABASES[0])
        self.assertEqual({"child.payload": 2, "production_reports.custom_fields": 1}, local_hits(before))
        self.assertEqual({"payload": 2}, outside_hits(before)[("child", "F006")])
        self.assertEqual(3, len(unresolved(before)))
        compare(json.loads(json.dumps(before)), before)
        db.rows("""UPDATE child SET payload = '{}' WHERE id = 1;
                   UPDATE production_reports SET custom_fields = custom_fields - 'processName'
                   WHERE factory_id = 'LSMDEMO';""")
        after = scan(db, DATABASES[0])
        self.assertEqual({"child.payload": 1, "production_reports.custom_fields": 1}, local_hits(after))
        compare(before, after)
        db.rows("UPDATE production_reports SET custom_fields = '{}' WHERE factory_id = 'F006';")
        with self.assertRaisesRegex(RuntimeError, "Other-tenant marker counts changed"):
            compare(before, scan(db, DATABASES[0]))
        db.rows("ALTER TABLE production_reports RENAME COLUMN custom_fields TO missing;")
        with self.assertRaisesRegex(RuntimeError, "target columns are missing"):
            scan(db, DATABASES[0])


if __name__ == "__main__":
    bin_dir = Path(subprocess.check_output(["pg_config", "--bindir"], text=True).strip())
    with tempfile.TemporaryDirectory(prefix="p2r8-pg-") as path:
        root = Path(path)
        data = root / "data"
        os.environ.update(PGHOST=str(root), PGPORT="55438", PGUSER="postgres")
        subprocess.run([bin_dir / "initdb", "-D", data, "-U", "postgres", "-A", "trust", "--no-locale",
                        "-E", "UTF8"], stdout=subprocess.DEVNULL, check=True)
        subprocess.run([bin_dir / "pg_ctl", "-D", data, "-l", root / "server.log", "-o",
                        f"-h '' -k {root} -p 55438", "-w", "start"], stdout=subprocess.DEVNULL, check=True)
        try:
            subprocess.run([bin_dir / "createdb", "p2r8_scan_fixture"], check=True)
            unittest.main()
        finally:
            subprocess.run([bin_dir / "pg_ctl", "-D", data, "-m", "fast", "-w", "stop"],
                           stdout=subprocess.DEVNULL, check=True)
