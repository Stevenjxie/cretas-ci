import re
import tempfile
import unittest
from pathlib import Path

from catalog import (HERE, READBACK, ROW_KEY_QUERIES, SOURCES, CatalogError,
                     check_cluster, compare_catalog, migration_sources)


class ClusterIdentityTest(unittest.TestCase):
    def test_rejects_unrelated_cluster(self):
        for local in (False, True):
            with self.subTest(local=local), self.assertRaises(CatalogError):
                check_cluster(HERE / "unrelated", local)

    def test_default_still_requires_original_directory(self):
        check_cluster("C:/Users/Steve/cretas-stage-control/pgdata", False)
        with self.assertRaises(CatalogError):
            check_cluster(HERE.parents[1] / "tmp/stage/control/pgdata", False)


class CatalogComparisonTest(unittest.TestCase):
    def setUp(self):
        self.data = {"intents": [
            {"intent_code": "EXISTING", "embedding": [0]},
            {"intent_code": "LEGACY", "embedding": None},
        ]}
        self.stage = {"EXISTING": True, "LEGACY": True, "ADDED": True}
        self.canonical = set(self.stage)
        self.source = {"version": "20261127.91", "file": "V20261127_91__catalog.sql"}
        self.sources = {
            ("ADDED", "intent"): self.source,
            ("ADDED", "vector"): self.source,
            ("LEGACY", "vector"): self.source,
        }
        self.summary = {
            "production": {"active": 2, "descriptionVectors": 1, "exampleVectors": 3},
            "stage": {"active": 3, "descriptionVectors": 3, "exampleVectors": 3},
        }

    def use_rows(self):
        """Snapshot has 1 example/1 phrase/1 lexicon row; stage holds exactly those in scope."""
        self.data.update(
            examples=[dict(intent_code="EXISTING", example_text="old one")],
            phrases=[dict(factory_id="", business_type="FOOD", normalized_text="p")],
            lexicon=[dict(factory_id="", entity_type="unit", alias="kg")],
        )
        self.stage_keys = {
            "examples": [("EXISTING", "old one")],
            "phrases": [("", "FOOD", "p")],
            "lexicon": [("", "unit", "kg")],
        }
        self.summary["production"].update(examples=1, approvedPhrases=1, lexicon=1)
        self.summary["stage"].update(examples=1, approvedPhrases=1, lexicon=1)

    def compare(self):
        return compare_catalog(self.data, self.summary, self.stage, self.canonical, self.sources,
                               getattr(self, "stage_keys", None))

    def test_accepts_newer_migration_additions(self):
        self.assertTrue(self.compare())
        self.assertEqual(self.summary["additionsFromMigrations"], {"ADDED": self.source})

    def test_rejects_addition_without_migration_proof(self):
        del self.sources["ADDED", "intent"]
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["unprovenStageOnlyIntents"], ["ADDED"])

    def test_rejects_unexpected_repository_code(self):
        self.canonical.remove("ADDED")
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["unexpectedRepositoryIntents"], ["ADDED"])

    def test_rejects_lost_snapshot_code_and_vector(self):
        del self.stage["EXISTING"]
        self.canonical.remove("EXISTING")
        self.summary["stage"].update(active=2, descriptionVectors=2)
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["productionOnlyIntents"], ["EXISTING"])
        self.assertEqual(self.summary["lostProductionDescriptionVectors"], ["EXISTING"])

    def test_rejects_other_count_drift(self):
        self.summary["stage"]["exampleVectors"] += 1
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["countMismatches"], ["exampleVectors"])

    def test_out_of_scope_migration_examples_are_not_drift(self):
        # Stage's scoped query/READBACK never returns source MIGRATION_1204 rows, so stage equals the snapshot.
        self.use_rows()
        self.assertTrue(self.compare())
        self.assertEqual(self.summary["missingSnapshotExamplesCount"], 0)
        self.assertEqual(self.summary["unexpectedStageOnlyExamplesCount"], 0)

    def test_rejects_in_scope_snapshot_row_missing(self):
        self.use_rows()
        self.stage_keys["examples"] = []
        self.summary["stage"]["examples"] = 0
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["missingSnapshotExamples"], [["EXISTING", "old one"]])

    def test_rejects_swapped_row_with_equal_counts(self):
        self.use_rows()
        self.stage_keys["lexicon"] = [("", "unit", "pcs")]
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["countMismatches"], [])
        self.assertEqual(self.summary["missingSnapshotLexicon"], [["", "unit", "kg"]])
        self.assertEqual(self.summary["unexpectedStageOnlyLexicon"], [["", "unit", "pcs"]])

    def test_rejects_in_scope_extra_phrase(self):
        self.use_rows()
        self.stage_keys["phrases"].append(("", "FOOD", "stray"))
        self.summary["stage"]["approvedPhrases"] += 1
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["unexpectedStageOnlyPhrases"], [["", "FOOD", "stray"]])

    def test_capture_and_readback_use_the_same_example_sources(self):
        export = (HERE / "catalog-export.sql").read_text(encoding="utf-8")
        captured = set(re.search(r"e\.source IN \(([^)]*)\)", export)[1].replace("'", "").replace(" ", "").split(","))
        self.assertEqual(captured, SOURCES)
        for sql in (READBACK, ROW_KEY_QUERIES["examples"]):
            self.assertEqual(set(re.search(r"source IN \(([^)]*)\)", sql)[1].replace("'", "").replace(" ", "").split(",")),
                             captured)
        self.assertEqual(READBACK.count("source IN"), 2)

    def test_only_newer_versioned_files_in_checkout_qualify(self):
        rows = [
            dict(version="20261127.91", script=self.source["file"]),
            dict(version="20261127.81", script="V20261127_81__old.sql"),
            dict(version="20261128.1", script="V20261128_01__missing.sql"),
        ]
        changes = [dict(intent_code=code, kind="intent", statement=f"INSERT INTO catalog VALUES ('{code}')")
                   for code in ("NEW", "OLD", "MISSING", "UNTRACKED")]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / self.source["file"]).write_text(changes[0]["statement"] + ";\n", encoding="utf-8")
            (path / rows[1]["script"]).write_text(changes[1]["statement"] + ";\n", encoding="utf-8")
            self.assertEqual(migration_sources(changes, rows, "20261127.81", path), {("NEW", "intent"): self.source})


if __name__ == "__main__":
    unittest.main()
