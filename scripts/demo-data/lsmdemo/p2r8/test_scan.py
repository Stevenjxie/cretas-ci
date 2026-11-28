"""Run the scan in a disposable local PostgreSQL cluster over a private Unix socket."""

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

from r2_apply import plan, read_committed, row_digest, transaction
from r3_apply import APPROVAL, RETURNS, TIMESTAMP_TRIGGERS, VOUCHERS
from scan import DATABASES, MARKER, TARGET_COLUMNS, catalog, compare, ident, local_hits, outside_hits, scan, unresolved


class FixtureDatabase:
    def rows(self, sql, database=None):
        run = subprocess.run(["psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-d", DATABASES[0]],
                             input=sql.replace("(clock_timestamp() AT TIME ZONE 'Asia/Singapore')::time", "time '12:00'"),
                             encoding="utf-8", capture_output=True, check=False)
        if run.returncode != 0:
            raise RuntimeError(run.stderr)
        return [json.loads(line) for line in run.stdout.splitlines()]


class ScannerTest(unittest.TestCase):
    def test_smartbi_upload_exemption_only_applies_to_the_original_payload(self):
        row = {"table": "smart_bi_dynamic_data", "factory_id": "LSMDEMO",
               "hits": {"row_data": 78, "label": 1}}
        self.assertEqual({"smart_bi_dynamic_data.label": 1}, local_hits({"database": DATABASES[1], "rows": [row]}))
        self.assertEqual({"smart_bi_dynamic_data.row_data": 78, "smart_bi_dynamic_data.label": 1},
                         local_hits({"database": DATABASES[0], "rows": [row]}))

    def test_json_fk_tenant_attribution_and_gate(self):
        db = FixtureDatabase()
        definitions = [f"CREATE TABLE {ident(table)} (factory_id text NOT NULL, {ident(col)} jsonb);"
                       for table, col in TARGET_COLUMNS.items() if table != "product_process_workflows"]
        db.rows("\n".join(definitions) + f"""
            INSERT INTO production_reports VALUES ('LSMDEMO', '{{"processName":"{MARKER}测试",
                                                               "processEntryStepKey":"1|{MARKER}测试|工序"}}'),
                                                  ('F006', '{{"processName":"{MARKER}对照"}}');
            CREATE TABLE product_process_workflows (id bigint, factory_id text, product_type_id text,
                status text, definition_version integer, deleted_at timestamptz, nodes_json jsonb);
            CREATE TABLE product_process_workflow_activations (factory_id text, product_type_id text,
                active_workflow_id bigint, enabled boolean);
            INSERT INTO product_process_workflows VALUES
                (628, 'LSMDEMO', 'P', 'PUBLISHED', 1, NULL, '{{"name":"{MARKER}旧工艺"}}'),
                (999, 'LSMDEMO', 'P', 'PUBLISHED', 2, NULL, '{{"name":"新工艺"}}');
            INSERT INTO product_process_workflow_activations VALUES ('LSMDEMO', 'P', 628, true);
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
        self.assertEqual({"child.payload": 2, "product_process_workflows.nodes_json": 1}, local_hits(before))
        self.assertEqual({"payload": 2}, outside_hits(before)[("child", "F006")])
        self.assertEqual(3, len(unresolved(before)))
        compare(json.loads(json.dumps(before)), before)
        db.rows("""UPDATE child SET payload = '{}' WHERE id = 1;
                   UPDATE product_process_workflow_activations SET active_workflow_id = 999;
                   UPDATE production_reports SET custom_fields = custom_fields - 'processName'
                   WHERE factory_id = 'LSMDEMO';""")
        after = scan(db, DATABASES[0])
        self.assertEqual({"child.payload": 1}, local_hits(after))
        production = next(row for row in after["rows"] if row["table"] == "production_reports"
                          and row["factory_id"] == "LSMDEMO")
        self.assertEqual({"custom_fields": 1}, production["hits"])
        compare(before, after)
        db.rows("UPDATE production_reports SET custom_fields = '{}' WHERE factory_id = 'F006';")
        with self.assertRaisesRegex(RuntimeError, "Other-tenant marker counts changed"):
            compare(before, scan(db, DATABASES[0]))
        db.rows("ALTER TABLE production_reports RENAME COLUMN custom_fields TO missing;")
        with self.assertRaisesRegex(RuntimeError, "target columns are missing"):
            scan(db, DATABASES[0])

    def test_guarded_display_json_transaction(self):
        db = FixtureDatabase()
        db.rows(f"""
            CREATE TABLE sales_order_shortage_report (id text PRIMARY KEY, factory_id text, available jsonb,
                total_required jsonb, production_suggestions jsonb, status text);
            INSERT INTO sales_order_shortage_report VALUES
                ('L', 'LSMDEMO', '[{{"productTypeName":"{MARKER}品","amount":0.123456789010203040506}}]',
                 '[{{"materialTypeName":"{MARKER}料","required":600}}]', NULL, 'OPEN'),
                ('X', 'F006', '[{{"productTypeName":"{MARKER}品","amount":7}}]', NULL, NULL, 'DRAFT');
            """)
        schema = catalog(db, DATABASES[0])
        raw = db.rows("""SELECT jsonb_build_object('id', t.id, 'table', 'sales_order_shortage_report', 'values',
            jsonb_build_object('available', t.available::text, 'total_required', t.total_required::text),
            'digest', encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex'))
            FROM sales_order_shortage_report t WHERE factory_id = 'LSMDEMO';""")
        changes, pending = plan(schema, raw, {MARKER + "品": "品", MARKER + "料": "料"})
        self.assertFalse(pending)
        self.assertEqual(1, db.rows(transaction(schema, changes))[0]["rows"])
        self.assertIn(MARKER, db.rows("SELECT to_jsonb(available::text) FROM sales_order_shortage_report WHERE id = 'L'")[0])
        db.rows(transaction(schema, changes, commit=True))
        local, outside = db.rows("""SELECT to_jsonb(t) FROM sales_order_shortage_report t ORDER BY id""")
        self.assertEqual({"productTypeName": "品", "amount": 0.123456789010203040506}, local["available"][0])
        exact, = db.rows("""SELECT to_jsonb(available->0->>'amount') FROM sales_order_shortage_report WHERE id = 'L'""")
        self.assertEqual("0.123456789010203040506", exact)
        self.assertEqual([{"materialTypeName": "料", "required": 600}], local["total_required"])
        self.assertEqual("OPEN", local["status"])
        self.assertEqual(MARKER + "品", outside["available"][0]["productTypeName"])
        with self.assertRaisesRegex(RuntimeError, "division by zero"):
            db.rows(transaction(schema, changes, commit=True))

    def test_r3_keeps_timestamps_amounts_subject_and_other_tenant(self):
        db = FixtureDatabase()
        db.rows(f"""
            CREATE TABLE approval_workflow_instances (id text PRIMARY KEY, factory_id text, context_json jsonb,
                updated_at timestamptz, status text);
            CREATE TABLE return_orders (id text PRIMARY KEY, factory_id text);
            CREATE TABLE return_order_items (id int PRIMARY KEY, return_order_id text REFERENCES return_orders,
                item_name text, updated_at timestamptz, quantity numeric, line_amount numeric);
            CREATE TABLE vouchers (id text PRIMARY KEY, factory_id text);
            CREATE TABLE voucher_entries (id text PRIMARY KEY, voucher_id text REFERENCES vouchers,
                description text, subject_code text, debit numeric, credit numeric);
            INSERT INTO approval_workflow_instances VALUES
                ('a', 'LSMDEMO', '{{"customerName":"{MARKER}客户","amount":0.123456789010203040506}}', '2026-01-01', 'DONE'),
                ('x', 'F006', '{{"customerName":"{MARKER}客户","amount":7}}', '2026-01-01', 'DONE');
            INSERT INTO return_orders VALUES ('r', 'LSMDEMO'), ('x', 'F006');
            INSERT INTO return_order_items VALUES (1, 'r', '{MARKER}品', '2026-01-01', 3, 19.97),
                                                  (2, 'x', '{MARKER}品', '2026-01-01', 8, 42);
            INSERT INTO vouchers VALUES ('v', 'LSMDEMO');
            INSERT INTO voucher_entries VALUES ('v1', 'v', '收款-{MARKER}客户', '1002', 19.97, 0);
        """)
        for table, (trigger, function) in TIMESTAMP_TRIGGERS.items():
            db.rows(f"""CREATE FUNCTION {function}() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.updated_at = NOW();
    RETURN NEW;
END;
$$;
CREATE TRIGGER {trigger} BEFORE UPDATE ON public.{table} FOR EACH ROW EXECUTE FUNCTION {function}();""")
        schema = catalog(db, DATABASES[0])
        patches = {
            APPROVAL: ("a", {"context_json": [{"path": ["customerName"], "old": MARKER + "客户", "new": "客户"}]}),
            RETURNS: ("1", {"item_name": "品"}),
            VOUCHERS: ("v1", {"description": "收款-客户"}),
        }
        changes = {}
        for table, (row_id, patch) in patches.items():
            digest, = db.rows(f"SELECT to_jsonb({row_digest()}) FROM {table} t WHERE id::text = '{row_id}'")
            changes[table] = [{"id": row_id, "patch": patch, "digest": digest}]
        probe = db.rows(transaction(schema, changes, timestamp_triggers=TIMESTAMP_TRIGGERS))
        self.assertEqual(MARKER + "品", db.rows("SELECT to_jsonb(item_name) FROM return_order_items WHERE id = 1")[0])
        db.rows("ALTER TABLE return_order_items ENABLE ALWAYS TRIGGER trigger_return_order_items_updated_at;")
        with self.assertRaisesRegex(RuntimeError, "division by zero"):
            db.rows(transaction(schema, changes, commit=True, timestamp_triggers=TIMESTAMP_TRIGGERS))
        self.assertEqual(MARKER + "客户", db.rows("SELECT context_json->'customerName' FROM approval_workflow_instances WHERE id = 'a'")[0])
        db.rows("ALTER TABLE return_order_items ENABLE TRIGGER trigger_return_order_items_updated_at;")
        db.rows("""ALTER TABLE voucher_entries ADD UNIQUE (description);
                    CREATE TABLE voucher_description_ref (description text REFERENCES voucher_entries(description) ON UPDATE CASCADE);""")
        with self.assertRaisesRegex(RuntimeError, "division by zero"):
            db.rows(transaction(schema, changes, commit=True, timestamp_triggers=TIMESTAMP_TRIGGERS))
        db.rows("DROP TABLE voucher_description_ref;")
        expected = {entry["table"]: entry["digests"] for entry in probe}
        wrong = {**expected, VOUCHERS: {"v1": "bad-digest"}}
        with self.assertRaisesRegex(RuntimeError, "division by zero"):
            db.rows(transaction(schema, changes, commit=True, timestamp_triggers=TIMESTAMP_TRIGGERS,
                                expected_digests=wrong))
        committed = db.rows(transaction(schema, changes, commit=True, timestamp_triggers=TIMESTAMP_TRIGGERS,
                                        expected_digests=expected))
        self.assertEqual(probe, committed)
        self.assertEqual(3, len(read_committed(db, schema, committed, only=True)))
        self.assertEqual([True, True, True], db.rows(f"""
            SELECT to_jsonb(context_json->>'customerName' = '客户'
                AND context_json->>'amount' = '0.123456789010203040506'
                AND updated_at = '2026-01-01' AND status = 'DONE') FROM approval_workflow_instances WHERE id = 'a';
            SELECT to_jsonb(item_name = '品' AND updated_at = '2026-01-01' AND quantity = 3 AND line_amount = 19.97
                AND (SELECT item_name FROM return_order_items WHERE id = 2) = '{MARKER}品')
                FROM return_order_items WHERE id = 1;
            SELECT to_jsonb(description = '收款-客户' AND subject_code = '1002' AND debit = 19.97 AND credit = 0)
                FROM voucher_entries WHERE id = 'v1';
        """))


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
            subprocess.run([bin_dir / "createdb", DATABASES[0]], check=True)
            unittest.main()
        finally:
            subprocess.run([bin_dir / "pg_ctl", "-D", data, "-m", "fast", "-w", "stop"],
                           stdout=subprocess.DEVNULL, check=True)
