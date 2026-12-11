import tempfile
import unittest
from pathlib import Path

from catalog import compare_catalog, migration_sources, row_sources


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
        """Snapshot has 1 example/1 phrase/1 lexicon row; stage adds one example and one lexicon row via a migration."""
        self.data.update(
            examples=[dict(intent_code="EXISTING", example_text="old one")],
            phrases=[dict(factory_id="", business_type="FOOD", normalized_text="p")],
            lexicon=[dict(factory_id="", entity_type="unit", alias="kg")],
        )
        self.stage_keys = {
            "examples": [("EXISTING", "old one"), ("ADDED", "new one")],
            "phrases": [("", "FOOD", "p")],
            "lexicon": [("", "unit", "kg"), ("", "unit", "box")],
        }
        self.row_changes = {
            ("examples", ("ADDED", "new one")): self.source,
            ("lexicon", ("", "unit", "box")): self.source,
        }
        self.summary["production"].update(examples=1, approvedPhrases=1, lexicon=1)
        self.summary["stage"].update(examples=2, approvedPhrases=1, lexicon=2)

    def compare(self):
        return compare_catalog(self.data, self.summary, self.stage, self.canonical, self.sources,
                               getattr(self, "stage_keys", None), getattr(self, "row_changes", None))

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

    def test_newer_migration_rows_are_not_drift_in_row_tables(self):
        self.use_rows()
        self.assertTrue(self.compare())
        self.assertEqual(self.summary["countMismatches"], [])
        self.assertEqual(self.summary["unprovenStageOnlyExamples"], [])
        self.assertEqual(self.summary["rowAdditionsFromMigrations"]["examples"],
                         {"count": 1, "files": [self.source["file"]]})
        self.assertEqual(self.summary["rowAdditionsFromMigrations"]["lexicon"]["count"], 1)

    def test_rejects_snapshot_row_missing_on_stage(self):
        self.use_rows()
        self.stage_keys["examples"].remove(("EXISTING", "old one"))
        self.summary["stage"]["examples"] -= 1
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["missingSnapshotExamples"], [["EXISTING", "old one"]])

    def test_rejects_missing_snapshot_row_masked_by_extra_row(self):
        # A snapshot row swapped for an unattributed row keeps every count equal; only key sets can see it.
        self.use_rows()
        self.stage_keys["lexicon"] = [("", "unit", "pcs")]
        del self.row_changes["lexicon", ("", "unit", "box")]
        self.summary["stage"]["lexicon"] = 1
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["countMismatches"], [])
        self.assertEqual(self.summary["missingSnapshotLexicon"], [["", "unit", "kg"]])
        self.assertEqual(self.summary["unprovenStageOnlyLexicon"], [["", "unit", "pcs"]])

    def test_rejects_unattributed_extra_row(self):
        self.use_rows()
        del self.row_changes["examples", ("ADDED", "new one")]
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["unprovenStageOnlyExamples"], [["ADDED", "new one"]])
        self.assertEqual(self.summary["countMismatches"], ["examples"])

    def test_rejects_unattributed_phrase_extra(self):
        self.use_rows()
        self.stage_keys["phrases"].append(("", "FOOD", "stray"))
        self.summary["stage"]["approvedPhrases"] += 1
        self.assertFalse(self.compare())
        self.assertEqual(self.summary["unprovenStageOnlyPhrases"], [["", "FOOD", "stray"]])

    def test_row_sources_requires_newer_checked_in_file(self):
        statement = "INSERT INTO ai_intent_examples (intent_code, example_text) VALUES ('A', 'x')"
        applied = [dict(version="20261127.91", script=self.source["file"]),
                   dict(version="20261127.81", script="V20261127_81__old.sql")]
        changes = [dict(kind="examples", key=["A", "x"], statement=statement),
                   dict(kind="examples", key=["B", "y"], statement="INSERT INTO other VALUES (1)")]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / self.source["file"]).write_text(statement + ";\n", encoding="utf-8")
            (path / "V20261127_81__old.sql").write_text("INSERT INTO other VALUES (1);\n", encoding="utf-8")
            self.assertEqual(row_sources(changes, applied, "20261127.81", path),
                             {("examples", ("A", "x")): self.source})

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
