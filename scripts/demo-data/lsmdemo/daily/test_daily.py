import copy
import json
import plistlib
import socket
import subprocess
import sys
import tempfile
import unittest
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path
from unittest.mock import Mock, patch
from urllib.request import Request

import alerts
import model
import reads
import relay
import run
import schedule
from chain import DailyChain, DailyTransport, EXPAND, TENANT
from plan import InvalidPlan, unique_json, validate


HERE = Path(__file__).resolve().parent
FRIDAY = date(2026, 11, 27)
CATALOG = {"skus": ["礼盒"], "suppliers": ["供应商甲"], "customers": ["客户甲"], "packaging": "盒",
           "demand_kg": {"原料": 25, "盐": 0.25}, "event_targets": {"equipment": ["机台甲"], "attendance": ["员工甲"]}}


def valid_plan(day=FRIDAY, count=3):
    item = {"sku": "礼盒", "supplier": "供应商甲", "customer": "客户甲", "planned_boxes": 94,
            "yield_pct": 94, "sales_boxes": 94, "quality": {"finished_result": "PASS", "rejected_boxes": 2},
            "purchases": [{"material": "原料", "quantity": 26.25}, {"material": "盐", "quantity": 0.263},
                          {"material": "盒", "quantity": 99}]}
    return {"date": day.isoformat(), "batches": [copy.deepcopy(item) for _ in range(count)]}


class PlanTest(unittest.TestCase):
    def test_positive_weekday_weekend_and_selected_event(self):
        payload = valid_plan()
        payload["events"] = {"equipment": "机台甲"}
        self.assertEqual(validate(payload, FRIDAY, CATALOG), payload)
        saturday = date(2026, 11, 28)
        self.assertTrue(validate(valid_plan(saturday, 1), saturday, CATALOG))
        with self.assertRaisesRegex(InvalidPlan, "calendar bounds"):
            validate(valid_plan(saturday, 4), saturday, CATALOG)

    def test_malformed_output_and_duplicate_keys(self):
        with self.assertRaises(json.JSONDecodeError):
            unique_json("```json {} ```")
        with self.assertRaisesRegex(InvalidPlan, "duplicate JSON key"):
            unique_json('{"date":1,"date":2}')
        with self.assertRaisesRegex(InvalidPlan, "non-finite"):
            unique_json('{"date": NaN}')
        with self.assertRaisesRegex(InvalidPlan, "JSON Schema"):
            validate({"date": FRIDAY.isoformat(), "batches": []}, FRIDAY, CATALOG)

    def test_name_must_be_from_active_catalog(self):
        payload = valid_plan()
        payload["batches"][0]["customer"] = "未知客户"
        with self.assertRaisesRegex(InvalidPlan, "ineligible customer"):
            validate(payload, FRIDAY, CATALOG)
        payload = valid_plan()
        payload["events"] = {"attendance": "未知员工"}
        with self.assertRaisesRegex(InvalidPlan, "event target"):
            validate(payload, FRIDAY, CATALOG)

    def test_out_of_range_and_inconsistent_yields(self):
        for value, reason in ((97, "JSON Schema"), (95, "yield differs")):
            with self.subTest(value=value):
                payload = valid_plan()
                payload["batches"][0]["yield_pct"] = value
                with self.assertRaisesRegex(InvalidPlan, reason):
                    validate(payload, FRIDAY, CATALOG)

    def test_purchase_undercoverage_and_duplicate_material_are_rejected(self):
        payload = valid_plan()
        payload["batches"][0]["purchases"][0]["quantity"] = 26.249
        with self.assertRaisesRegex(InvalidPlan, "coverage"):
            validate(payload, FRIDAY, CATALOG)
        payload["batches"][0]["purchases"].append(payload["batches"][0]["purchases"][0])
        with self.assertRaisesRegex(InvalidPlan, "materials differ"):
            validate(payload, FRIDAY, CATALOG)

    def test_model_retries_twice_and_fails_closed(self):
        inference = Mock(return_value="not JSON")
        audit = []
        with self.assertRaisesRegex(model.ModelUnavailable, "three local attempts"):
            model.generate(FRIDAY, CATALOG, [], audit, list_tags=lambda: set(model.MODELS), infer=inference)
        self.assertEqual(inference.call_count, 3)
        self.assertEqual([item["outcome"] for item in audit], ["malformed JSON"] * 3)
        self.assertIn("malformed JSON", inference.call_args.args[1])

    def test_local_27b_failure_uses_14b_and_records_source(self):
        inference = Mock(side_effect=[model.ModelUnavailable("busy"), json.dumps(valid_plan())])
        audit = []
        result = model.generate(FRIDAY, CATALOG, [], audit, list_tags=lambda: set(model.MODELS), infer=inference)
        self.assertEqual(result, valid_plan())
        self.assertEqual([mark["tag"] for mark in audit], list(model.MODELS))
        self.assertEqual(audit[-1]["source"], "Aurora loopback Ollama")
        self.assertEqual(audit[-1]["outcome"], "validated")
        self.assertGreaterEqual(audit[-1]["elapsed_seconds"], 0)

    def test_qwen38_is_never_selected(self):
        inference = Mock()
        with self.assertRaisesRegex(model.ModelUnavailable, "no approved local model"):
            model.generate(FRIDAY, CATALOG, [], [],
                           list_tags=lambda: {"pomelox-eval-qwen38-gsq-iq3s:20260910"}, infer=inference)
        inference.assert_not_called()


class SafetyTest(unittest.TestCase):
    def test_tail_lot_allows_readonly_preflight(self):
        db = Mock()
        db.gateway.return_value = {"app_business_date": FRIDAY.isoformat()}
        control = Mock()
        control.actor = 1765
        control.supplier_inputs.return_value = (1, [{"materialTypeId": "pack", "quantity": 94}])
        counters = {factory: {} for factory in ("LSMDEMO", *reads.OUTSIDE)}
        evidence = {}
        catalog = {key: [] for key in ("skus", "customers", "suppliers", "materials", "production_lines", "employees")}
        with (tempfile.TemporaryDirectory() as directory,
              patch.object(run, "DailyChain", return_value=control) as factory,
              patch.dict(run.PILOT, {"read_master": Mock(return_value={"packagingId": "pack"})}),
              patch.object(reads, "counts", return_value=counters),
              patch.object(reads, "key_owners", return_value=[]),
              patch.object(reads, "load_catalog", return_value=({"day": FRIDAY.isoformat()}, catalog, {}, {}, [])),
              patch.object(reads, "workshop_packaging",
                           return_value={"warehouse_id": "workshop", "competing_lots": 1,
                                         "available_quantity": "0.814000"}),
              patch.object(model, "generate") as generate):
            control.smartbi.return_value = {"lastStatus": "success"}
            run.business_run(db, Path(directory), FRIDAY, evidence, execute=False)
        self.assertEqual(evidence["stage"], "preflight_complete")
        self.assertEqual(evidence["workshop_packaging_baseline"]["available_quantity"], "0.814000")
        factory.assert_called_once()
        generate.assert_not_called()
        control.mutation.assert_not_called()

    def test_pending_checkpoint_does_not_bypass_key_and_warehouse_checks_after_model(self):
        db = Mock()
        db.gateway.return_value = {"app_business_date": FRIDAY.isoformat()}
        control = Mock()
        control.actor = 1765
        control.supplier_inputs.return_value = (1, [{"materialTypeId": "pack", "quantity": 94}])
        counters = {factory: {} for factory in ("LSMDEMO", *reads.OUTSIDE)}
        clean = {"warehouse_id": "workshop", "competing_lots": 0, "available_quantity": "0"}
        missing = {**clean, "warehouse_id": None}
        evidence = {"model": []}
        with (tempfile.TemporaryDirectory() as directory,
              patch.object(run, "DailyChain", return_value=control) as factory,
              patch.dict(run.PILOT, {"read_master": Mock(return_value={"packagingId": "pack"})}),
              patch.object(run, "known_documents", return_value=(set(), {("LSM-20261127-01", "purchase")})),
              patch.object(reads, "counts", return_value=counters),
              patch.object(reads, "key_owners", return_value=[]) as keys,
              patch.object(reads, "load_catalog",
                           return_value=({"day": FRIDAY.isoformat(), "started": 1}, {}, {}, {}, [])),
              patch.object(reads, "workshop_packaging", side_effect=[clean, missing]) as stock,
              patch.object(model, "generate", return_value=valid_plan()) as generate):
            (Path(directory) / FRIDAY.isoformat()).mkdir()
            with self.assertRaisesRegex(run.StockConflict, "No scoped workshop warehouse"):
                run.business_run(db, Path(directory), FRIDAY, evidence, execute=True)
        self.assertEqual(evidence["stage"], "pre_write_stock_check")
        self.assertEqual(evidence["workshop_packaging_baseline"], missing)
        factory.assert_called_once()
        generate.assert_called_once()
        self.assertEqual(stock.call_count, 2)
        self.assertEqual(keys.call_count, 2)
        control.mutation.assert_not_called()

    def test_fefo_old_lot_is_used_first_and_exact_sources_conserve(self):
        with tempfile.TemporaryDirectory() as directory:
            owner = DailyChain.__new__(DailyChain)
            owner.directory = Path(directory)
            owner.db = Mock()
            owner.master = {"packagingId": "pack"}
            owner.business_date = "2026-11-28"
            owner.chain = {"process-6": {"result": {"batchId": 21}}}
            stock = {"unit": "个", "reserved": "0", "inbound": "2026-11-27"}
            old = {**stock, "id": "old", "received": "1", "used": "0.186"}
            fresh = {**stock, "id": "new", "received": "94", "used": "0", "inbound": owner.business_date}
            before = {"warehouse": "workshop", "new_lot": "new", "unit": "个", "lots": {"old": old, "new": fresh}}
            after = {"old": {**old, "used": "1"}, "new": {**fresh, "used": "93.186"}}
            (owner.directory / "packaging-before.json").write_text(json.dumps(before), encoding="utf-8")
            used = {"old": Decimal("0.814"), "new": Decimal("93.186")}
            rows = [{"lot": key, "quantity": str(value), "settled": True} for key, value in used.items()]
            report = {"batchId": 21, "inputAllocations": [
                {"materialBatchId": key, "quantity": str(value), "sourceType": "PACKAGING", "materialTypeId": "pack"}
                for key, value in used.items()]}
            issued = {"pack": {"id": "new", "unit": "个", "qty": 94}}
            with (patch.object(reads, "packaging_consumption", return_value=rows) as consumption,
                  patch.object(reads, "packaging_lots", return_value=after) as lots):
                owner.verify_report_allocations(report, {"id": "plan"}, issued, 6, True)
                evidence = {row["id"]: row for row in owner.verify_packaging_stock("plan", Decimal(94), used)}
                self.assertEqual(evidence["old"], {"id": "old", "newly_issued": False, "consumed": "0.814",
                                                    "available": "0", "unit": "个"})
                self.assertEqual(evidence["new"]["available"], "0.814")
                lots.assert_called_once_with(owner.db, "pack", "workshop", "new", "new_old")
                consumption.assert_called_with(owner.db, "plan", 21)
                rows[0]["quantity"] = "0.810"
                with self.assertRaisesRegex(RuntimeError, "does not conserve"):
                    owner.verify_report_allocations(report, {"id": "plan"}, issued, 6, True)
                rows[0]["quantity"] = "0.814"
                after["old"]["used"] = "0.996"
                with self.assertRaisesRegex(RuntimeError, "does not conserve"):
                    owner.verify_packaging_stock("plan", Decimal(94), used)

    def test_bad_session_factory_clears_bearer(self):
        chain = DailyChain.__new__(DailyChain)
        chain.request = Mock(return_value={"username": "lsmdemo_admin", "factoryId": "F006", "role": "factory_super_admin"})
        with self.assertRaises(run.LoginUnavailable):
            chain.login()
        self.assertIsNone(chain.bearer)

    def test_api_gateway_rejects_ai_foreign_factory_and_no_id_before_send(self):
        chain = DailyChain.__new__(DailyChain)
        chain.bearer = "unit-test-token"
        chain.assert_write_day = Mock()
        chain.session = Mock()
        for path, body in ((TENANT + "/ai-intents/execute", {}), ("/api/mobile/F006/sales/orders", {}),
                           (TENANT + "/sales/orders", {"marker": {"factoryId": "F006"}})):
            with self.subTest(path=path), self.assertRaises(RuntimeError):
                chain.request("POST", path, body)
        chain.session.open.assert_not_called()

    def test_foreign_tenant_delta_fails_closed(self):
        before = {factory: {"sales_orders": 12} for factory in reads.OUTSIDE}
        after = copy.deepcopy(before)
        after["F006"]["sales_orders"] += 1
        status = {}
        with self.assertRaises(run.ScopeChanged):
            run.check_scope(before, after, status)
        self.assertEqual(status["outside_changes"], {"F006": {"sales_orders": 1}})

    def test_application_business_date_must_agree_with_database(self):
        db = Mock()
        db.gateway.return_value = {"app_business_date": "2026-11-27"}
        with self.assertRaisesRegex(RuntimeError, "business dates differ"):
            run.check_app_clock(db, {"day": "2026-11-28"}, {})

    def test_unknown_key_is_never_replayed(self):
        with tempfile.TemporaryDirectory() as temp:
            directory = Path(temp)
            db = Mock()
            db.rows.return_value = [{"entity": "purchase", "id": "foreign-id", "key": "LSM-20261127-01"}]
            with self.assertRaisesRegex(run.NoSample, "historical mainline"):
                run.check_keys(db, directory, FRIDAY)
            (directory / "plan.json").touch()
            with self.assertRaisesRegex(RuntimeError, "durable checkpoint"):
                run.check_keys(db, directory, FRIDAY)

    def test_exact_pending_order_recovers_without_replay(self):
        owner = DailyChain.__new__(DailyChain)
        owner.key = "LSM-20261127-01"
        owner.actor = 42
        owner.business_date = FRIDAY.isoformat()
        owner.started = 1
        owner.db = Mock()
        owner.record_ids = Mock()
        owner.log = Mock()
        body = {"customerId": "C01", "requiredDeliveryDate": owner.business_date, "processingMode": "STANDARD_SALE",
                "materialSupplyMode": "FACTORY_SUPPLIED", "items": [{"productTypeId": "P01", "quantity": 90,
                    "sourceWarehouseCode": "WH-FG", "unit": "盒", "unitPrice": 30, "taxRate": 0}]}
        live = {**copy.deepcopy(body), "id": "SO01", "factoryId": "LSMDEMO", "createdBy": 42, "remark": owner.key,
                "orderDate": owner.business_date, "createdAt": "2026-11-27T23:00:00+08:00"}
        route = "/sales/orders"
        options = {"entity": "sales_order", "readback": route + "/{id}"}
        entry = {"fingerprint": EXPAND["request_fingerprint"](route, body), "status": "pending"}
        owner.chain = {"sales-order": entry}
        owner.get = Mock(return_value=live)
        owner.request = Mock()
        rows = [{"entity": "sale", "id": "SO01", "key": owner.key}]
        with patch("chain.key_owners", return_value=rows):
            live["items"][0]["quantity"] = 91
            with self.assertRaisesRegex(RuntimeError, "lines differ"):
                owner.mutation("sales-order", route, body, **options)
            live["items"][0]["quantity"] = 90
            self.assertEqual(owner.mutation("sales-order", route, body, **options), live)
        self.assertEqual(entry["status"], "confirmed")
        owner.request.assert_not_called()

    def test_closed_day_blocks_future_run_after_partial_commit(self):
        with tempfile.TemporaryDirectory() as temp:
            state = Path(temp)
            previous = state / "2026-11-26"
            chain = previous / "LSM-20261126-01"
            chain.mkdir(parents=True)
            (chain / "p2-created-ids.json").touch()
            with self.assertRaisesRegex(run.IncompleteDay, "2026-11-26"):
                run.check_prior_days(state, FRIDAY)
            (previous / "complete.json").touch()
            run.check_prior_days(state, FRIDAY)

    def test_voucher_commit_followed_by_transport_loss_recovers_without_repost(self):
        with tempfile.TemporaryDirectory() as temp:
            chain = DailyChain.__new__(DailyChain)
            chain.key = "LSM-20261127-01"
            chain.bearer = "unit-test-token"
            chain.execute = True
            chain.business_date = FRIDAY.isoformat()
            chain.chain = {}
            chain.state = {"chains": {chain.key: chain.chain}}
            chain.manifest = Path(temp) / "manifest.json"
            chain.log = Mock()
            route = "/finance/vouchers/V01/post"
            voucher = {"id": "V01", "status": "DRAFT", "voucherDate": FRIDAY.isoformat()}

            def commit_then_disconnect(*_):
                voucher["status"] = "POSTED"
                raise TimeoutError("response lost after simulated commit")

            chain.get = Mock(return_value=voucher)
            chain.request = Mock(side_effect=commit_then_disconnect)
            with self.assertRaises(TimeoutError):
                chain.mutation("post-SALE", route, {})
            self.assertEqual(json.loads(chain.manifest.read_text())["chains"][chain.key]["post-SALE"]["status"], "pending")
            self.assertEqual(chain.mutation("post-SALE", route, {}), voucher)
            chain.request.assert_called_once()
            chain.get.assert_called_once_with("/finance/vouchers/V01")

    def test_rollover_reads_implicit_open_period(self):
        chain = DailyChain.__new__(DailyChain)
        chain.day = date(2027, 1, 1)
        chain.get = Mock(return_value={"factoryId": "LSMDEMO", "status": "OPEN", "year": 2027, "month": 1, "period": None})
        chain.period_open()
        chain.get.assert_called_once_with("/finance/accounting-periods/status?year=2027&month=1")

    def test_signed_put_checks_write_window_before_transport(self):
        owner = Mock(spec=DailyChain)
        owner.assert_write_day.side_effect = RuntimeError("window closed")
        transport = DailyTransport(owner)
        with self.assertRaisesRegex(RuntimeError, "window closed"):
            transport.open(Request("https://example.invalid/object", method="PUT"), timeout=1)

    def test_alert_pull_requires_matching_ledger_status(self):
        row = dict.fromkeys(alerts.LEDGER_FIELDS)
        row.update(run_id="a" * 32, exit_code=2, mode="probe")
        snapshot = {"ledger": [row], "status": {**row, "factory_id": "LSMDEMO"}}
        self.assertEqual(alerts.verify(snapshot), 2)
        snapshot["status"]["run_id"] = "b" * 32
        with self.assertRaisesRegex(ValueError, "does not match"):
            alerts.verify(snapshot)

    def test_alert_pull_keeps_daily_failure_visible_after_preflight(self):
        row = dict.fromkeys(alerts.LEDGER_FIELDS)
        now = datetime(2026, 11, 28, 3, tzinfo=timezone.utc)
        daily = {**row, "run_id": "a" * 32, "exit_code": 2, "mode": "execute", "business_date": "2026-11-27"}
        probe = {**row, "run_id": "b" * 32, "exit_code": 0, "mode": "preflight", "business_date": "2026-11-28"}
        snapshot = {"ledger": [daily, probe], "status": {**probe, "factory_id": "LSMDEMO"},
                    "daily_evidence": {**daily, "factory_id": "LSMDEMO"}}
        self.assertEqual(alerts.verify(snapshot, now=now), 2)
        self.assertEqual(snapshot["daily_status"], daily)
        self.assertFalse(snapshot["daily_sample_missing"])
        daily.update(exit_code=0, business_date="2026-11-26")
        self.assertEqual(alerts.verify(snapshot, now=now), 2)
        self.assertTrue(snapshot["daily_sample_missing"])
        daily.update(business_date="2026-11-27")
        snapshot["daily_evidence"].update(daily, chains=[{"batch": 42}], facts={"count": 1, "ids": ["42"]},
                                          outside_counts_unchanged=True, cretas_llm_count=0)
        daily["chain_count"] = snapshot["daily_evidence"]["chain_count"] = 1
        self.assertEqual(alerts.verify(snapshot, now=now), 0)
        snapshot["daily_evidence"]["facts"]["ids"] = ["43"]
        with self.assertRaisesRegex(ValueError, "matching fact IDs"):
            alerts.verify(snapshot, now=now)

    def test_windows_rejects_unlisted_sql_and_write_sql_before_47(self):
        pg = Mock()
        approved = relay.queries()
        db = "cretas_prod_db"
        self.assertEqual(approved[reads.read_statement(reads.COUNT_SQL)], db)
        for sql in ("SELECT 1", (HERE / "events.sql").read_text(encoding="utf-8"), "UPDATE material_batches SET used_quantity = 0"):
            with self.assertRaisesRegex(ValueError, "read-only allowlist"):
                relay.respond({"sql": sql, "database": db, "variables": {}}, approved, pg, "ssh")
        with self.assertRaisesRegex(ValueError, "read-only allowlist"):
            relay.respond({"sql": reads.read_statement(reads.COUNT_SQL), "database": db,
                           "variables": {"ON_ERROR_STOP": "off"}}, approved, pg, "ssh")
        pg.stdin.write.assert_not_called()

    def test_failed_status_pull_reports_rc2_without_retaining_success(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "status.json"
            output.write_text('{"exit_code":0}', encoding="utf-8")
            result = subprocess.run([sys.executable, str(HERE / "alerts.py"), "--output", str(output),
                                     "--ssh", str(Path(directory) / "missing-ssh")], capture_output=True, timeout=15)
            self.assertEqual(result.returncode, 2)
            self.assertEqual(json.loads(output.read_text(encoding="utf-8")),
                             {"exit_code": 2, "factory_id": "LSMDEMO", "reason": "Aurora status or ledger unavailable"})

    def test_zero_or_wrong_fact_ids_are_rejected(self):
        db = Mock()
        db.rows.return_value = [{"count": 0, "ids": []}]
        with self.assertRaises(reads.EmptyFacts):
            reads.facts(db, FRIDAY, [42])
        db.rows.return_value = [{"count": 1, "ids": ["999"]}]
        with self.assertRaisesRegex(RuntimeError, "exact LSMDEMO batch ID"):
            reads.facts(db, FRIDAY, [42])
        response = {"count": 1, "ids": ["42"]}
        db.rows.return_value = [response]
        self.assertEqual(reads.facts(db, FRIDAY, [42]), response)

    def test_real_cli_model_listener_failure_appends_one_line_per_try(self):
        with tempfile.TemporaryDirectory() as temp, socket.socket() as reserved:
            reserved.bind(("127.0.0.1", 0))  # No listener accepts the connection.
            port = str(reserved.getsockname()[1])
            for _ in range(2):
                result = subprocess.run([sys.executable, str(HERE / "run.py"), "probe", "--state", temp,
                                         "--probe-model-port", port], capture_output=True, check=False, timeout=15)
                self.assertEqual(result.returncode, 2, result.stderr.decode(errors="replace"))
            records = [json.loads(line) for line in (Path(temp) / "ledger.jsonl").read_text().splitlines()]
            self.assertEqual(len(records), 2)
            self.assertEqual(len({record["run_id"] for record in records}), 2)
            for record in records:
                self.assertEqual((record["exit_code"], record["chain_count"]), (2, 0))
                status = json.loads((Path(temp) / f"status-{record['run_id']}.json").read_text())
                self.assertEqual(status["reason"], "local model inventory unavailable")

    def test_plist_targets_shanghai_23_in_both_aurora_seasons(self):
        state = HERE / "state"
        job = plistlib.loads(plistlib.dumps(schedule.plist(sys.executable, HERE / "run.py", state)))
        self.assertEqual(job["ProgramArguments"][-1], "scheduled")
        self.assertEqual(job["StartCalendarInterval"], [{"Hour": 7, "Minute": 0}, {"Hour": 8, "Minute": 0}])
        nov27 = datetime(2026, 11, 27, 13, tzinfo=timezone.utc)
        self.assertEqual(schedule.next_trigger(nov27).isoformat(), "2026-11-28T23:00:00+08:00")
        for month, local_hour in ((1, 7), (7, 8)):
            event = schedule.next_trigger(datetime(2027, month, 5, 14, 59, tzinfo=timezone.utc))
            self.assertEqual(event.hour, 23)
            self.assertEqual(event.astimezone(schedule.AURORA).hour, local_hour)
            self.assertEqual(schedule.next_trigger(event), event.replace(day=6))


if __name__ == "__main__":
    unittest.main()
