import unittest
from copy import deepcopy

from p2r2_dates import build_changes, render_transaction, verify_issued_lots


class HistoricalInventoryGateTest(unittest.TestCase):
    def setUp(self):
        self.rows = [
            {"kind": "workshop_lot", "id": "pilot-material-lot", "received": "93", "used": "93"},
            {"kind": "consumption", "id": 53, "batch_id": "pilot-material-lot", "material_id": "packaging",
             "quantity": "93", "source_inbound_date": "2026-06-02"},
        ]

    def test_verified_lot_balances(self):
        verify_issued_lots(self.rows, "2026-06-02")

    def test_sku_total_does_not_hide_older_lot_substitution(self):
        rows = deepcopy(self.rows)
        rows[0]["used"] = rows[1]["quantity"] = "92.186"
        rows.append({**rows[1], "id": 54, "batch_id": "legacy-material-lot", "quantity": "0.814",
                     "source_inbound_date": "2026-11-05"})
        with self.assertRaisesRegex(ValueError, "uses an unissued material lot"):
            verify_issued_lots(rows, "2026-06-02")

    def test_consumption_cannot_predate_its_own_lot(self):
        self.rows[1]["source_inbound_date"] = "2026-11-27"
        with self.assertRaisesRegex(ValueError, "predates its source"):
            verify_issued_lots(self.rows, "2026-06-02")

    def test_date_plan_cannot_touch_an_unregistered_row(self):
        row = {"kind": "ar_ap", "id": "legacy-ar", "transaction_date": "2026-11-27", "due_date": "2026-12-27",
               "approved_at": None, "created_at": "2026-11-27T11:00:00", "updated_at": "2026-11-27T11:00:00"}
        with self.assertRaisesRegex(ValueError, "Unregistered ar_ap"):
            build_changes([row], "2026-06-02", {"ar_ap": {"new-ar"}})

    def test_date_transaction_guards_audit_values_after_triggers(self):
        row = {"kind": "ar_ap", "id": "new-ar", "transaction_date": "2026-11-27", "due_date": "2026-12-27",
               "approved_at": None, "created_at": "2026-11-27T11:00:00", "updated_at": "2026-11-27T11:00:00"}
        changes = build_changes([row], "2026-06-02", {"ar_ap": {"new-ar"}})
        self.assertEqual("2026-07-02", changes[0]["after"]["due_date"])
        query = render_transaction(changes, "2026-06-02", commit=False)
        self.assertIn("factory_id = 'LSMDEMO' AND id = ANY (ARRAY['new-ar'::varchar])", query)
        self.assertIn("RETURNING id, created_at, updated_at) SELECT count(*) = 1 AND bool_and(", query)
        self.assertTrue(query.endswith("ROLLBACK;\n"))

    def test_p2r3_only_allows_trigger_update_on_known_tables(self):
        stamp = "2026-11-27T11:00:00"
        rows = [
            {"kind": "workshop_lot", "id": "new-lot", "inbound_date": "2026-11-27", "created_at": stamp, "updated_at": stamp},
            {"kind": "delivery", "id": "new-delivery", "signed_at": stamp, "created_at": stamp, "updated_at": stamp},
        ]
        day = "2026-06-02"
        changes = build_changes(rows, day, {"workshop_lot": {"new-lot"}, "delivery": {"new-delivery"}})
        transaction = render_transaction(changes, day, commit=False, allow_trigger_times=True)
        self.assertEqual(1, transaction.count("OR updated_at >= "))
        self.assertNotIn("SET created_at", transaction)
        self.assertNotIn("SET updated_at", transaction)
        self.assertEqual(2, transaction.count("SELECT count(*) = 1 AND bool_and(created_at IS NOT DISTINCT FROM"))
