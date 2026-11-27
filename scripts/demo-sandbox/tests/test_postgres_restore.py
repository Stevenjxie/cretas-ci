"""Run with a disposable PostgreSQL cluster, for example via pg_virtualenv."""
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest

sys.path.insert(0, str(Path(__file__).parents[1]))
from orchestrator import SandboxOrchestrator
from slot_identity import SlotIdentity


FIXTURE_DB = 'cretas_demo_reset_fixture'
SCHEMA = """
CREATE TABLE public.factories (id text PRIMARY KEY);
CREATE TABLE public.materials (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    factory_id text NOT NULL REFERENCES public.factories(id),
    name text NOT NULL
);
"""


@unittest.skipUnless(
    os.environ.get('CRETAS_DEMO_SANDBOX_PG_TEST') == FIXTURE_DB,
    'requires an explicitly provisioned disposable PostgreSQL fixture',
)
class PostgresRestoreTest(unittest.TestCase):
    def psql(self, sql):
        return subprocess.run(
            ['psql', '-X', '-qAt', '-v', 'ON_ERROR_STOP=1', '-d', FIXTURE_DB],
            input=sql, text=True, encoding='utf-8', capture_output=True, timeout=30,
        )

    def execute(self, sql):
        result = self.psql(sql)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout.strip()

    def test_bootstrap_and_reset_commit_only_the_baseline(self):
        slot = object.__new__(SandboxOrchestrator)
        slot.identity = SlotIdentity('LSMDEMO', 1765, 'lsmdemo_admin', 'lsmdemo')
        meta = {'counts': {'factories': 1, 'materials': 1}}
        rows = {
            'factories': [{'id': 'LSMDEMO'}],
            'materials': [{'id': 42, 'factory_id': 'LSMDEMO', 'name': "演示 O'Brien"}],
        }
        catalog = {
            'tables': {
                'factories': [{'column_name': 'id'}],
                'materials': [
                    {'column_name': 'id', 'is_identity': 'YES'},
                    {'column_name': 'factory_id'},
                    {'column_name': 'name'},
                ],
            },
            'foreign': [{
                'child': 'materials', 'parent': 'factories',
                'child_cols': ['factory_id'], 'parent_cols': ['id'],
            }],
        }
        tables = ['factories', 'materials']
        readback = 'SELECT json_agg(m ORDER BY m.id) FROM public.materials m;'

        self.execute(SCHEMA)
        self.execute("INSERT INTO public.factories VALUES ('LSMDEMO');")
        self.execute("INSERT INTO public.materials (factory_id, name) VALUES ('LSMDEMO', 'old round');")
        self.execute(slot._restore_sql(meta, rows, catalog, SCHEMA, tables))
        self.assertEqual(json.loads(self.execute(readback)), rows['materials'])
        self.assertEqual(self.execute("""
            INSERT INTO public.materials (factory_id, name)
            VALUES ('LSMDEMO', 'dirty') RETURNING id;
        """), '43')
        self.execute("INSERT INTO public.factories VALUES ('F006');")

        leaked = {**rows, 'factories': [{'id': 'F006'}], 'materials': []}
        leak_counts = {'counts': {'factories': 1, 'materials': 0}}
        rejected = self.psql(slot._restore_sql(leak_counts, leaked, catalog, SCHEMA, tables))
        self.assertNotEqual(rejected.returncode, 0)
        self.assertIn('sandbox factory leak', rejected.stderr)
        self.assertEqual(len(json.loads(self.execute(readback))), 2)
        self.assertEqual(self.execute('SELECT id FROM public.factories ORDER BY id;'), 'F006\nLSMDEMO')

        self.execute(slot._restore_sql(meta, rows, catalog, SCHEMA, tables))
        self.assertEqual(json.loads(self.execute(readback)), rows['materials'])
        self.assertEqual(self.execute('SELECT id FROM public.factories;'), 'LSMDEMO')
        self.assertEqual(self.execute("SELECT nextval(pg_get_serial_sequence('public.materials','id'));"), '43')

        self.execute(slot._restore_sql(meta, rows, catalog, SCHEMA))
        self.assertEqual(json.loads(self.execute(readback)), rows['materials'])
