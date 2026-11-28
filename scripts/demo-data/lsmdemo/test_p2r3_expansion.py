import hashlib
import json
import runpy
import unittest
from collections import Counter
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest.mock import Mock
from urllib.request import Request

from p2r3_db import ScopedDatabase
from p2r3_http import ScopedHttp


EXPANSION = runpy.run_path(str(Path(__file__).with_name("p2r3-expand.py")))


class ExpansionScheduleTest(unittest.TestCase):
    def test_closed_window_has_665_unique_chains(self):
        jobs = list(EXPANSION["lots"](EXPANSION["FIRST_DAY"], EXPANSION["LAST_DAY"]))
        self.assertEqual(665, len(jobs))
        self.assertEqual(len(jobs), len(set(jobs)))
        self.assertEqual({6: 104, 7: 131, 8: 104, 9: 104, 10: 128, 11: 94},
                         Counter(day.month for day, _ in jobs))
        self.assertEqual(1, jobs.count((EXPANSION["PILOT_DAY"], 1)))

    def test_persistent_transport_rejects_unknown_database_before_sending(self):
        transport = ScopedDatabase.__new__(ScopedDatabase)
        with self.assertRaisesRegex(ValueError, "Unsafe scoped psql arguments"):
            transport.rows("SELECT 1", database="another_db")

    def test_persistent_transport_rejects_unapproved_variable_shape(self):
        transport = ScopedDatabase.__new__(ScopedDatabase)
        with self.assertRaisesRegex(ValueError, "Unsafe scoped psql arguments"):
            transport.rows("SELECT 1", {"lot": "identifier' OR TRUE"})

    def test_delivery_collision_replay_refuses_existing_delivery(self):
        for existing in (0, 1):
            with self.subTest(existing=existing), TemporaryDirectory(prefix="lsmdemo-") as directory:
                actor = EXPANSION["Expansion"].__new__(EXPANSION["Expansion"])
                actor.directory = Path(directory)
                entry = {"status": "pending", "fingerprint": "f1"}
                actor.chain = {"delivery": entry}
                actor.state = {"chain": actor.chain}
                actor.manifest = actor.directory / "manifest.json"
                actor.log = lambda *args, **kwargs: None
                actor.query = lambda *args, **kwargs: [{"count": existing}]
                route = "/sales/deliveries"
                tenant = EXPANSION["PILOT"]["TENANT"]
                events = [
                    {"kind": "mutation_intent", "step": "delivery", "fingerprint": "f1"},
                    {"kind": "http_rejected", "status": 409, "method": "POST", "path": tenant + route,
                     "message": "数据已存在，请勿重复提交", "at": "2026-11-27T04:00:00Z"},
                    {"kind": "preflight"},
                ]
                (actor.directory / "p2r2-execution.jsonl").write_text(
                    "\n".join(json.dumps(row) for row in events), encoding="utf-8")
                payload = {"salesOrderId": "approved-sale", "idempotencyKey": "recorded-key"}
                if existing:
                    with self.assertRaisesRegex(RuntimeError, "A delivery exists"):
                        actor.reconcile_delivery_collision(entry, route, payload)
                    self.assertIn("delivery", actor.chain)
                else:
                    actor.reconcile_delivery_collision(entry, route, payload)
                    self.assertNotIn("delivery", actor.chain)
                    self.assertEqual(409, actor.state["resolved_rejections"][0]["http_status"])

    def test_reused_https_never_replays_an_interrupted_write(self):
        gateway = ScopedHttp("https://example.test", None)
        gateway.send = Mock(side_effect=OSError("interrupted"))
        with self.assertRaisesRegex(OSError, "interrupted"):
            gateway.open(Request("https://example.test/write", data=b"{}", method="POST"), timeout=2)
        self.assertEqual(1, gateway.send.call_count)

    def test_reused_https_can_refresh_a_read_only_connection(self):
        gateway = ScopedHttp("https://example.test", None)
        response = SimpleNamespace(status=200)
        gateway.send = Mock(side_effect=[OSError("interrupted"), response])
        self.assertIs(response, gateway.open(Request("https://example.test/read"), timeout=2))
        self.assertEqual(2, gateway.send.call_count)

    def test_only_the_exact_settlement_post_gets_extra_time(self):
        gateway = ScopedHttp("https://example.test", None)
        gateway.send = Mock(return_value=SimpleNamespace(status=200))
        plan = "78a367d5-2cd8-4626-b171-131c0a45bc39"
        endpoint = f"https://example.test/api/mobile/LSMDEMO/production-plans/{plan}/settle"
        for method, url, expected in (("POST", endpoint, 180), ("GET", endpoint, 30),
                                      ("POST", endpoint.replace("LSMDEMO", "F006"), 30)):
            with self.subTest(method=method, url=url):
                gateway.open(Request(url, method=method), timeout=30)
                self.assertEqual(expected, gateway.connection.timeout)

    def test_pending_settlement_recovers_only_committed_exact_input(self):
        cases = [[], [{"quantity": 89}], [{"quantity": 90}]]
        for matches in cases:
            with self.subTest(matches=matches), TemporaryDirectory(prefix="lsmdemo-") as directory:
                actor = EXPANSION["Expansion"].__new__(EXPANSION["Expansion"])
                actor.started = 1795750838
                actor.manifest = Path(directory) / "manifest.json"
                actor.log = Mock()
                actor.request = Mock()
                route = "/production-plans/test-plan/settle"
                input_data = {"idempotencyKey": "test-settle", "actualFinishedQuantity": 90,
                              "quantityUnit": "盒", "defectCountOutcome": "COUNTED", "defectQuantity": 5}
                digest = hashlib.sha256(json.dumps(["POST", route, input_data], sort_keys=True).encode()).hexdigest()
                entry = {"status": "pending", "fingerprint": digest}
                actor.chain = {"plan": {"returned_id": "test-plan"}, "settlement": entry}
                actor.state = {"chains": actor.chain}
                database_state = {"id": "test-settlement", "unit": "盒", "defect_outcome": "COUNTED",
                                  "defect_quantity": 5, "plan_status": "COMPLETED", "settlement_status": "COMPLETED",
                                  "posting_status": "PENDING_WAREHOUSE_RECEIPT"}
                actor.query = Mock(return_value=[{**database_state, **match} for match in matches])
                live = {"settled": True, "settlementId": database_state["id"], "productionPlanId": "test-plan",
                        "postingStatus": database_state["posting_status"], "actualFinishedQuantity": 90}
                actor.get = Mock(return_value=live)
                if matches == [{"quantity": 90}]:
                    self.assertEqual(live, actor.mutation("settlement", route, input_data))
                    self.assertEqual("confirmed", entry["status"])
                else:
                    with self.assertRaisesRegex(RuntimeError, "Pending settlement|Committed settlement"):
                        actor.mutation("settlement", route, input_data)
                    self.assertEqual("pending", entry["status"])
                    actor.get.assert_not_called()
                actor.request.assert_not_called()

    def test_settlement_timeout_reads_back_without_resending_the_write(self):
        with TemporaryDirectory(prefix="lsmdemo-") as directory:
            actor = EXPANSION["Expansion"].__new__(EXPANSION["Expansion"])
            actor.execute = True
            actor.bearer = "test-bearer"
            actor.key = "test-key"
            actor.chain = {}
            actor.state = {"chains": actor.chain}
            actor.manifest = Path(directory) / "manifest.json"
            actor.log = Mock()
            actor.request = Mock(side_effect=TimeoutError)
            actor.recover_committed_settlement = Mock(return_value={"settled": True})
            path = "/production-plans/test-plan/settle"
            body = {"idempotencyKey": "test-settle"}
            self.assertEqual({"settled": True}, actor.mutation("settlement", path, body))
            actor.request.assert_called_once_with("POST", EXPANSION["PILOT"]["TENANT"] + path, body)
            actor.recover_committed_settlement.assert_called_once_with(actor.chain["settlement"], path, body)

    def test_wip_uses_a_unique_batch_number_and_keeps_old_checkpoints_readable(self):
        with TemporaryDirectory(prefix="lsmdemo-") as directory:
            actor = EXPANSION["Expansion"].__new__(EXPANSION["Expansion"])
            actor.execute = True
            actor.bearer = "test-bearer"
            actor.key = "LSM-20260909-04"
            actor.chain = {}
            actor.state = {"chains": actor.chain}
            actor.manifest = Path(directory) / "manifest.json"
            actor.log = Mock()
            path = "/production-plans/test-plan/process-sheet/row/submit"
            original = {"clientRowId": actor.process_row_id(3), "finished": False}
            old_batch = {"batchNumber": "CLK-OLD"}
            actor.chain["process-3"] = {"status": "confirmed", "result": old_batch,
                                        "fingerprint": EXPANSION["request_fingerprint"](path, original)}
            actor.request = Mock()
            self.assertEqual(old_batch, actor.mutation("process-3", path, original))
            actor.request.assert_not_called()
            actor.state["process_row_id_substitutions"] = {original["clientRowId"]: original["clientRowId"] + "-R1"}
            del actor.chain["process-3"]
            amended = {**original, "clientRowId": actor.process_row_id(3)}
            expected = {"batchNumber": f"LSMDEMO-WIP-{amended['clientRowId']}"}
            actor.request.return_value = expected
            self.assertEqual(expected, actor.mutation("process-3", path, amended))
            actor.request.assert_called_once_with("POST", EXPANSION["PILOT"]["TENANT"] + path, {**amended, **expected})
            self.assertEqual(expected, actor.mutation("process-3", path, amended))
            self.assertEqual(1, actor.request.call_count)
