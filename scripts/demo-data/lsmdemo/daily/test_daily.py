import copy
import io
import json
import os
import plistlib
import socket
import subprocess
import sys
import tempfile
import unittest
from contextlib import ExitStack, nullcontext, redirect_stdout
from datetime import date, datetime, timezone
from decimal import Decimal
from pathlib import Path
from unittest.mock import Mock, patch
from urllib.request import Request

from jsonschema import Draft202012Validator

import alerts
import model
import reads
import relay
import run
import schedule
from chain import DailyChain, DailyTransport, DataProblem, EXPAND, PILOT, TENANT
from plan import InvalidPlan, SCHEMA, unique_json, validate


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
        with self.assertRaisesRegex(InvalidPlan, "three local attempts"):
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

    def test_local_inference_schema_uses_only_live_event_choices(self):
        no_targets = dict.fromkeys(SCHEMA["properties"]["events"]["properties"], [])
        for names in ([], ["已改名机台 (25)"]):
            with self.subTest(equipment=names):
                targets = {**no_targets, "equipment": names}
                catalog = {**CATALOG, "event_targets": targets}
                payload = valid_plan()
                if names:
                    payload["events"] = {"equipment": names[0]}

                def infer(_tag, message, schema=SCHEMA):
                    validator = Draft202012Validator(schema)
                    self.assertTrue(validator.is_valid(payload))
                    self.assertTrue(validator.is_valid(valid_plan()))
                    for bad_event in ({"attendance": "员工甲"}, {"cold_chain": "冷库"},
                                      {"equipment": "演示·机台甲"}):
                        bad = {**payload, "events": bad_event}
                        self.assertFalse(validator.is_valid(bad))
                        with self.assertRaisesRegex(InvalidPlan, "event target"):
                            validate(bad, FRIDAY, catalog)
                    if not names:
                        self.assertNotIn("events", schema["properties"])
                    self.assertEqual(json.loads(message)["catalog"]["event_targets"],
                                     {"equipment": names} if names else {})
                    return json.dumps(payload)

                self.assertEqual(model.generate(FRIDAY, catalog, [], [],
                                               list_tags=lambda: {model.MODELS[-1]}, infer=infer), payload)


class MasterDataTest(unittest.TestCase):
    master = {"productId": "sku", "customerId": "customer", "supplierId": "supplier", "rawWarehouseId": "raw-wh",
              "materialId": "raw", "packagingId": "pack", "workflowRevisionId": 850}

    def preflight(self, revision, supplier_name, *, complete=True, supplier_id="supplier"):
        profile = {"kind": "workflow_revision", "id": revision, "status": "PUBLISHED",
                   "workflow_id": 708, "version": 2, "process_count": 6, "complete": complete}
        rows = [{"kind": "master", "type": key, "id": self.master[value]}
                for key, value in PILOT["MASTER_VARS"].items() if key != "workflow"]
        rows += [
            {"kind": "workflow_revision", "id": 850, "status": "PUBLISHED", "process_count": 6, "complete": True},
            {"kind": "bom", "recipe": {"id": "active-bom", "workflow_revision_id": revision, "status": "ACTIVE",
                                      "unit": "盒", "net_content": 250, "net_unit": "g"}},
            {"kind": "warehouse", "code": "WH-FG"},
        ]
        for ident in ("raw", "pack"):
            rows.extend(({"kind": "material", "id": ident},
                         {"kind": "supplier_relation", "supplier_id": supplier_id, "supplier_name": supplier_name,
                          "active": True, "material_id": ident}))
        with tempfile.TemporaryDirectory() as directory:
            db = Mock()
            db.rows.side_effect = [rows, [profile]]
            chain = DailyChain(Path(directory), FRIDAY, 0, db, {"started": 1}, self.master)
            try:
                chain.preflight()
            finally:
                chain.session.close()
        return chain

    def test_republished_workflow_matches_active_bom_instead_of_old_manifest_revision(self):
        chain = self.preflight(929, "演示·供应商")
        self.assertEqual(chain.workflow["id"], 929)
        self.assertEqual(chain.workflow["version"], 2)

    def test_active_supplier_keeps_its_id_after_display_name_changes(self):
        chain = self.preflight(850, "供应商")
        self.assertEqual(chain.supplier_ids, {"supplier"})

    def test_active_supplier_with_full_bom_coverage_can_replace_stale_pin(self):
        chain = self.preflight(929, "覆盖全部物料的供应商", supplier_id="complete-supplier")
        self.assertEqual(chain.supplier, "complete-supplier")
        self.assertEqual(chain.supplier_ids, {"complete-supplier"})

    def test_incomplete_active_workflow_fails_closed(self):
        with self.assertRaisesRegex(DataProblem, "Published six-step workflow unavailable"):
            self.preflight(929, "供应商", complete=False)

    def test_batch_uses_renamed_processes_from_the_verified_workflow(self):
        config = {"productTypeId": "sku", "processes": [
            {"processOrder": order, "processName": name}
            for order, name in enumerate(("修油", "滚揉", "腌制", "熟制", "分切", "包装"), 1)
        ]}
        plan = {"selectedWorkflowId": 708, "selectedWorkflowVersion": 2}
        # Exercise the real override on a lightweight chain with a verified preflight.
        with tempfile.TemporaryDirectory() as directory:
            real_chain = DailyChain(Path(directory), FRIDAY, 0, Mock(), {"started": 1}, self.master)
            real_chain.workflow = {"workflow_id": 708, "version": 2}
            self.addCleanup(real_chain.session.close)
        with patch.object(EXPAND["Expansion"], "plan_and_batch", return_value=(plan, {}, config)):
            self.assertEqual(real_chain.plan_and_batch({}, 94)[2], config)
            with patch.dict(plan, {"selectedWorkflowVersion": 1}):
                with self.assertRaisesRegex(DataProblem, "Plan did not pin the verified workflow"):
                    real_chain.plan_and_batch({}, 94)
            with patch.dict(config["processes"][0], {"processName": "演示·修油"}):
                with self.assertRaisesRegex(DataProblem, "stale process name"):
                    real_chain.plan_and_batch({}, 94)

    def test_duplicate_display_names_do_not_hide_pinned_ids_or_required_materials(self):
        rows = [{"kind": "clock", "day": FRIDAY.isoformat(), "started": 1}]
        rows.extend({"kind": "prior", "day": n} for n in range(7))
        rows.extend({"kind": kind, "id": ident, "name": name} for kind, ident, name in (
            ("sku", "sku", "礼盒"), ("sku", "other-sku", "礼盒"),
            ("customer", "customer", "餐饮"), ("customer", "other-customer", "餐饮"),
            ("customer", "other-prefixed", "演示·其他"),
            ("supplier", "supplier", "供应商"), ("supplier", "other-supplier", "供应商"),
            ("material", "raw", "耗材"), ("material", "pack", "耗材"),
            ("line", "line", "产线"), ("attendance", "worker", "员工"),
        ))
        _, catalog, mapping, _, _ = reads.load_catalog(
            Mock(rows=Mock(side_effect=[rows, [{"enabled": 0}]])),
            self.master, {"raw": {}, "pack": {}}, {"raw": 25, "pack": 94}, {"supplier"})
        self.assertEqual(mapping["sku"], {"礼盒": "sku"})
        self.assertEqual(mapping["customer"], {"餐饮": "customer"})
        self.assertEqual(mapping["supplier"], {"供应商": "supplier"})
        self.assertEqual(set(mapping["material"].values()), {"raw", "pack"})
        self.assertEqual(mapping["material"][catalog["packaging"]], "pack")
        self.assertEqual(list(catalog["demand_kg"].values()), [25])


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
        self.assertEqual(set(evidence.get("unavailable_event_apis", {})), {"cold_chain", "attendance"})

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

    def test_fresh_chain_logs_in_before_scoped_accounting_period_read(self):
        day = date(2026, 11, 29)
        with tempfile.TemporaryDirectory() as directory:
            chain = DailyChain(Path(directory), day, 1, Mock(), {"started": 1}, {})
            session = chain.session
            actors = []

            def login(username=PILOT["USER"], role="factory_super_admin", _password_var=None):
                actors.append(role)
                chain.bearer = role

            def open_period(request, *, timeout):
                self.assertEqual(actors, ["quality_inspector", "factory_super_admin"])
                self.assertEqual(request.get_header("Authorization"), "Bearer factory_super_admin")
                self.assertEqual(request.get_method(), "GET")
                self.assertTrue(request.full_url.endswith(TENANT + "/finance/accounting-periods/status?year=2026&month=11"))
                period = {"status": "OPEN", "factoryId": "LSMDEMO", "year": 2026, "month": 11}
                response = io.BytesIO(json.dumps({"success": True, "data": period}).encode())
                response.status = 200
                return response

            with (patch.object(chain, "preflight"), patch.object(chain, "login", side_effect=login),
                  patch.object(session, "open", side_effect=open_period) as transport,
                  patch.object(chain, "supplier_inputs", side_effect=RuntimeError("input sentinel"))):
                with self.assertRaisesRegex(RuntimeError, "input sentinel"):
                    chain.execute_plan(valid_plan(day, 1)["batches"][0], CATALOG, {})
            transport.assert_called_once()
            self.assertEqual(chain.write_requests, [])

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

    def test_foreign_tenant_count_drift_and_script_write_have_different_exit_codes(self):
        before = {factory: {"sales_orders": 12} for factory in reads.OUTSIDE}
        after = copy.deepcopy(before)
        after["LIUSHANMEN"]["sales_orders"] += 1

        for requests, expected in (([], 0), ([{"method": "POST", "target": "LIUSHANMEN"}], 1)):
            with self.subTest(expected=expected):
                def measure(_db, _state, _day, evidence, **_kwargs):
                    evidence["write_requests"] = requests
                    run.check_scope(before, after if expected == 0 else before, evidence)

                status = RunExitTest().measure(measure, expected)
                if expected == 0:
                    self.assertEqual(status["outside_changes"], {"LIUSHANMEN": {"sales_orders": 1}})
                else:
                    self.assertEqual(status["write_requests"], requests)

    def test_transport_rejects_and_logs_foreign_write_before_send(self):
        owner = Mock()
        owner.write_requests = []
        with patch.object(DailyTransport.__bases__[0], "open") as send:
            transport = DailyTransport(owner)
            try:
                request = Request(run.PILOT["ORIGIN"] + "/api/mobile/LIUSHANMEN/sales/orders", method="POST")
                with self.assertRaisesRegex(RuntimeError, "outside LSMDEMO"):
                    transport.open(request, timeout=1)
                self.assertEqual(owner.write_requests, [{"method": "POST", "target": "LIUSHANMEN"}])
                send.assert_not_called()
            finally:
                transport.close()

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

    def test_dated_receipt_object_put_preserves_tenant_scope_before_send(self):
        owner = Mock(spec=DailyChain)
        owner.write_requests = []
        transport = DailyTransport(owner)
        origin = "https://cretas-media-a.oss-cn-shanghai.aliyuncs.com"
        receipt = "/attachments/record/PURCHASE_RECEIPT/" + "a" * 64
        suffix = "/2026/11/29/0123456789abcdef_LSM-20261129-01-simulated-receipt.pdf"
        with patch.object(DailyTransport.__bases__[0], "open") as send:
            try:
                allowed = Request(origin + "/LSMDEMO" + receipt + suffix + "?signature=fixture", method="PUT")
                transport.open(allowed, timeout=1)
                for path in ("/F006" + receipt + suffix, "/LSMDEMO" + receipt + "/extra" + suffix,
                             "/LSMDEMO" + receipt + suffix.replace("/11/", "/../"),
                             "/LSMDEMO" + receipt + suffix.replace("29/", "29%2F")):
                    with self.subTest(path=path), self.assertRaisesRegex(RuntimeError, "outside LSMDEMO"):
                        transport.open(Request(origin + path, method="PUT"), timeout=1)
                send.assert_called_once_with(allowed, 1)
                self.assertEqual([record["target"] for record in owner.write_requests],
                                 ["LSMDEMO", "F006", "unknown", "unknown", "unknown"])
            finally:
                transport.close()

    def test_optional_equipment_alert_opens_a_fresh_connection_after_chains(self):
        control = Mock(day=date(2026, 11, 29))

        def send_alert(*_args, **_kwargs):
            control.session.close.assert_called_once_with()
            return {"equipmentId": 25, "id": 9}

        control.mutation.side_effect = send_alert
        with patch.object(reads, "equipment_alerts_are_local", return_value=True):
            result = run.peripherals(control, {"events": {"equipment": "设备"}}, {"equipment": {"设备": "25"}})
        self.assertEqual(result, {"equipment_alert": 9})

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
        now = datetime(2026, 11, 27, 19, tzinfo=timezone.utc)  # 03:00 Shanghai, before the 02:00 run is due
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

    def test_alert_pull_uses_request_audit_for_new_success_rows(self):
        row = dict.fromkeys(alerts.LEDGER_FIELDS)
        row.update(run_id="c" * 32, exit_code=0, mode="execute", business_date="2026-11-27",
                   chain_count=1, reason="completed")
        status = {**row, "factory_id": "LSMDEMO", "chains": [{"batch": 42}], "facts": {"count": 1, "ids": ["42"]},
                  "cretas_llm_count": 0, "outside_changes": {"LIUSHANMEN": {"sales_orders": 1}},
                  "write_requests": [{"method": "POST", "target": "LSMDEMO"}]}
        snapshot = {"ledger": [row], "status": status, "daily_evidence": status}
        now = datetime(2026, 11, 27, 19, tzinfo=timezone.utc)  # 03:00 Shanghai, before the 02:00 run is due
        self.assertEqual(alerts.verify(snapshot, now=now), 0)
        status["write_requests"][0]["target"] = "LIUSHANMEN"
        with self.assertRaisesRegex(ValueError, "isolation evidence"):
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
            saved = json.loads(output.read_text(encoding="utf-8"))
            self.assertEqual({key: saved[key] for key in ("exit_code", "factory_id", "reason")},
                             {"exit_code": 2, "factory_id": "LSMDEMO", "reason": "Aurora status or ledger unavailable"})

    def test_zero_or_wrong_fact_ids_are_rejected(self):
        db = Mock()
        for response in ([], [{"count": 0, "ids": []}]):
            db.rows.return_value = response
            with self.subTest(response=response), self.assertRaises(reads.EmptyFacts):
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
                self.assertEqual(status["reason"], "ModelUnavailable: local model inventory unavailable")

    def test_plist_targets_shanghai_02_outside_the_ollama_busy_evening(self):
        # Ollama on Aurora is held by another workload ~21:00-00:41 Shanghai (12-01/12-02), and
        # writes must finish the same Shanghai day, so the daily slot is 02:00 Shanghai.
        state = HERE / "state"
        job = plistlib.loads(plistlib.dumps(schedule.plist(sys.executable, HERE / "run.py", state)))
        self.assertEqual(job["ProgramArguments"][-1], "scheduled")
        self.assertEqual(job["StartCalendarInterval"], [{"Hour": 10, "Minute": 0}, {"Hour": 11, "Minute": 0}])
        dec3 = datetime(2026, 12, 3, 1, tzinfo=timezone.utc)
        self.assertEqual(schedule.next_trigger(dec3).isoformat(), "2026-12-04T02:00:00+08:00")
        for month, local_hour in ((1, 10), (7, 11)):
            event = schedule.next_trigger(datetime(2027, month, 5, 14, 59, tzinfo=timezone.utc))
            self.assertEqual(event.hour, 2)
            self.assertEqual(event.astimezone(schedule.AURORA).hour, local_hour)
            self.assertEqual(schedule.next_trigger(event), event.replace(day=7))

    def test_relay_retries_the_slow_aurora_route_until_the_listener_is_ready(self):
        launches = []

        class Remote:
            def __init__(self, argv, **_):
                launches.append(argv)
                aurora = "aurora-mini-pomelox" in argv
                # 12-03: two-hop SSH needed 3-107 s; the first try often closes before READY.
                ready = aurora and sum("aurora-mini-pomelox" in item for item in launches) >= 3
                self.stdout = io.BytesIO(b"READY\n" if ready else b"")
                self.stdin = io.BytesIO()
                self.returncode = None if ready or not aurora else 255

            def poll(self):
                return self.returncode

            def wait(self, timeout=None):
                self.returncode = 0 if self.returncode is None else self.returncode
                return self.returncode

            def terminate(self):
                self.returncode = -15

            kill = terminate

            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

        with tempfile.TemporaryDirectory() as temp, patch.object(relay.subprocess, "Popen", Remote), \
                patch.object(relay.time, "sleep"):
            log = Path(temp) / "relay.log"
            args = Mock(source="/src", python="/py", ssh="ssh", seconds=60, log=str(log))
            self.assertEqual(relay.serve(args), 0)
            aurora = [argv for argv in launches if "aurora-mini-pomelox" in argv]
            self.assertEqual(len(aurora), 3)
            self.assertIn("ConnectTimeout=150", aurora[0])
            events = [json.loads(line)["event"] for line in log.read_text(encoding="utf-8").splitlines()]
            self.assertEqual(events.count("aurora_connect_failed"), 2)
            self.assertIn("aurora_ready", events)

    def test_busy_ollama_is_waited_for_and_the_guard_reason_is_kept(self):
        class Busy(Exception):
            pass

        states = iter(["ollama_busy_or_unknown", "ollama_busy_or_unknown", None])

        def require_empty_ollama():
            state = next(states)
            if state:
                raise Busy(state)

        guard = {"Busy": Busy, "idle_gateway_revision": lambda: "r1", "require_memory": lambda _: None,
                 "require_empty_ollama": require_empty_ollama}
        sleeps = []
        self.assertEqual(model.admit(guard, wait_seconds=600, poll_seconds=30, sleep=sleeps.append), "r1")
        self.assertEqual(sleeps, [30, 30])
        always = dict(guard, require_empty_ollama=Mock(side_effect=Busy("ollama_busy_or_unknown")))
        ticks = iter(range(0, 10_000, 30))
        with self.assertRaisesRegex(model.ModelUnavailable, "busy after .*ollama_busy_or_unknown"):
            model.admit(always, wait_seconds=90, poll_seconds=30, sleep=lambda _: None, clock=lambda: next(ticks))
        audit = []
        inference = Mock(side_effect=model.ModelUnavailable("local model busy after 1800 s wait: ollama_busy_or_unknown"))
        with patch.object(model.time, "sleep"), self.assertRaisesRegex(model.ModelUnavailable, "ollama_busy_or_unknown"):
            model.generate(FRIDAY, CATALOG, [], audit, list_tags=lambda: set(model.MODELS), infer=inference)
        self.assertTrue(all("ollama_busy_or_unknown" in item["reason"] for item in audit))

    def test_rc2_reaches_the_notice_file_once_and_pull_blips_need_three_in_a_row(self):
        now = datetime(2026, 12, 4, 5, tzinfo=run.SHANGHAI)
        with tempfile.TemporaryDirectory() as temp:
            notices, state = Path(temp) / "NOTICES.md", Path(temp) / "status-delivery.json"
            notices.write_text("# notices\n", encoding="utf-8")
            toast = Mock(return_value="shown")
            missing = {"exit_code": 2, "expected_business_date": "2026-12-04", "daily_sample_missing": True,
                       "daily_status": {"run_id": "a" * 32, "stage": "read_only_preflight",
                                        "reason": "ReadbackUnavailable: Windows readback relay interrupted"},
                       "status": {"run_id": "b" * 32, "mode": "preflight", "exit_code": 2,
                                  "reason": "ReadbackUnavailable: Windows readback relay unavailable"}}
            delivery = alerts.deliver(dict(missing), state, notices, toast=toast, now=now)
            self.assertIn("rc=2", delivery["line"])
            self.assertIn("relay unavailable", delivery["line"])
            self.assertEqual(delivery["toast"], "shown")
            self.assertEqual(alerts.deliver(dict(missing), state, notices, toast=toast, now=now), {
                "key": delivery["key"], "already_sent": True})
            self.assertEqual(notices.read_text(encoding="utf-8").count("LSMDEMO 日跑告警"), 1)
            self.assertIsNone(alerts.deliver({"exit_code": 0}, state, notices, now=now))
            blip = {"exit_code": 2, "pull_failed": True, "reason": "Aurora status or ledger unavailable"}
            self.assertIsNone(alerts.deliver(dict(blip), state, notices, now=now))
            self.assertIsNone(alerts.deliver(dict(blip), state, notices, now=now))
            self.assertIn("ledger unavailable", alerts.deliver(dict(blip), state, notices, now=now)["line"])
            self.assertEqual(notices.read_text(encoding="utf-8").count("LSMDEMO 日跑告警"), 2)
            toast.assert_called_once()

    def test_notice_key_survives_a_kill_during_the_toast(self):
        # 2026-12-03 08:56: the line reached NOTICES.md, the task was then terminated and the key was lost.
        now = datetime(2026, 12, 4, 5, tzinfo=run.SHANGHAI)
        with tempfile.TemporaryDirectory() as temp:
            notices, state = Path(temp) / "NOTICES.md", Path(temp) / "status-delivery.json"
            missing = {"exit_code": 2, "expected_business_date": "2026-12-04", "daily_sample_missing": True,
                       "daily_status": {"run_id": "a" * 32, "stage": "model_plan", "reason": "ModelUnavailable: x"}}
            with self.assertRaises(KeyboardInterrupt):
                alerts.deliver(dict(missing), state, notices, toast=Mock(side_effect=KeyboardInterrupt), now=now)
            self.assertTrue(alerts.deliver(dict(missing), state, notices, now=now)["already_sent"])
            self.assertEqual(notices.read_text(encoding="utf-8").count("LSMDEMO 日跑告警"), 1)

    def test_gateway_check_rides_the_open_47_session_without_a_new_login(self):
        # 2026-12-03 09:00, 09:30 and 10:03 executes failed at the gateway step before any write: each opened a
        # fresh SSH login to 47, whose AuthorizedKeysCommand stalled 1-4 minutes after the signed publickey.
        stub = "print('{\"gateway_logging\": true}'); print('{\"app_business_date\": \"2026-12-03\"}')"
        session = subprocess.run([sys.executable, "-c", relay.remote_script(stub)], input=b'{"gateway": true}\n',
                                 capture_output=True, timeout=60)
        reply = session.stdout.splitlines()
        self.assertEqual(len(reply), 1)
        self.assertEqual(json.loads(reply[0])["exit_code"], 0)
        pg = Mock(stdin=io.BytesIO(), stdout=io.BytesIO(reply[0] + b"\n"))
        no_login = Mock(side_effect=AssertionError("fresh SSH login to 47"))
        with patch("chain.subprocess.run", no_login), patch("relay.subprocess.run", no_login), \
                patch("relay.subprocess.Popen", no_login):
            result = relay.respond({"gateway": True}, {}, pg, "ssh")
        self.assertEqual(json.loads(result["output"]), {"app_business_date": "2026-12-03"})
        self.assertEqual(pg.stdin.getvalue(), b'{"gateway": true}\n')
        unsafe = relay.remote_script("print('{\"gateway_logging\": false}'); print('{}')")
        refused = subprocess.run([sys.executable, "-c", unsafe], input=b'{"gateway": true}\n', capture_output=True,
                                 timeout=60).stdout.splitlines()[0]
        with self.assertRaises(DataProblem):
            relay.respond({"gateway": True}, {}, Mock(stdin=io.BytesIO(), stdout=io.BytesIO(refused + b"\n")), "ssh")


class RunExitTest(unittest.TestCase):
    def assert_record(self, path, execute, expected):
        ledger = path / "ledger.jsonl"
        before = ledger.read_bytes().splitlines() if ledger.exists() else []
        with redirect_stdout(io.StringIO()):
            rc = execute()
        self.assertEqual(rc, expected)
        after = ledger.read_bytes().splitlines() if ledger.exists() else []
        self.assertEqual(len(after) - len(before), 1)
        self.assertEqual(after[:-1], before)
        row = json.loads(after[-1])
        self.assertEqual(row["exit_code"], rc)
        self.assertTrue(row["reason"])
        status = json.loads((path / f"status-{row['run_id']}.json").read_text(encoding="utf-8"))
        self.assertEqual(status["reason"], row["reason"])
        return status

    def measure(self, business, expected):
        with (tempfile.TemporaryDirectory() as directory,
              patch.object(run, "IS_POSIX", True, create=True), patch.object(run.time, "tzset", create=True),
              patch.object(run, "admission", return_value=nullcontext()), patch.object(run, "credentials"),
              patch.object(run, "WindowsReads"), patch.object(run, "business_run", side_effect=business)):
            state = Path(directory)
            if hasattr(os, "getuid"):
                state.chmod(0o700)
            with patch.object(run, "check_state", create=True):
                return self.assert_record(state, lambda: run.run(Mock(date=FRIDAY, mode="preflight", state=state)), expected)

    def test_one_ledger_row_for_business_outcomes(self):
        cases = (
            ("preflight_complete", None, 0),
            ("read_only_preflight", run.StockConflict("stock"), 1),
            ("read_only_preflight", run.IncompleteDay("unfinished"), 1),
            ("model_plan", InvalidPlan("invalid"), 1),
            ("live_identity", run.LoginUnavailable("positive control failed"), 2),
            ("model_plan", model.ModelUnavailable("offline"), 2),
            ("smartbi_etl", reads.EmptyFacts("zero facts"), 2),
            ("smartbi_etl", relay.ReadbackUnavailable("relay"), 2),
            ("run_daily_chains", TimeoutError("transport"), 2),
            ("run_daily_chains", KeyboardInterrupt(), 2),
            ("run_daily_chains", RuntimeError("conservation"), 1),
            ("live_identity", RuntimeError("master input"), 2),
        )
        for stage, error, expected in cases:
            with self.subTest(stage=stage, error=error):
                def business(_db, _state, _day, evidence, **_kwargs):
                    evidence["stage"] = stage
                    if error:
                        raise error
                self.measure(business, expected)

    def test_preflight_data_mismatch_returns_one(self):
        def business(_db, _state, _day, evidence, **_kwargs):
            evidence["stage"] = "read_only_preflight"
            run.check_app_clock(Mock(gateway=lambda: {"app_business_date": "2026-11-28"}),
                                {"day": FRIDAY.isoformat()}, evidence)
        self.measure(business, 1)

    def test_failure_reason_keeps_class_and_message_without_credentials(self):
        def business(_db, _state, _day, evidence, **_kwargs):
            evidence["stage"] = "read_only_preflight"
            raise RuntimeError("BOM assertion failed (test-secret)")

        with patch.dict(os.environ, {"LSMDEMO_PREFLIGHT_PASSWORD": "test-secret"}):
            status = self.measure(business, 1)
        self.assertEqual(status["reason"], "RuntimeError: BOM assertion failed ([redacted])")

    def test_invalid_model_plan_keeps_each_reason_in_status_and_ledger(self):
        invalid_customer = valid_plan()
        invalid_customer["batches"][0]["customer"] = "改名前的客户"
        invalid_event = {**valid_plan(), "events": {"cold_chain": "冷库"}}
        catalog = {**CATALOG, "event_targets": {**CATALOG["event_targets"], "cold_chain": []}}
        infer = Mock(side_effect=["not JSON", json.dumps(invalid_customer), json.dumps(invalid_event)])

        def business(_db, _state, _day, evidence, **_kwargs):
            evidence["stage"] = "model_plan"
            model.generate(FRIDAY, catalog, [], evidence["model"], list_tags=lambda: {model.MODELS[-1]}, infer=infer)

        with patch.object(model.time, "sleep"):
            status = self.measure(business, 1)
        reasons = ["malformed JSON", "unknown or ineligible customer",
                   "optional event target outside the active catalog (events.cold_chain)"]
        self.assertEqual([row["outcome"] for row in status["model"]], reasons)
        for attempt, reason in enumerate(reasons, 1):
            self.assertIn(f"attempt {attempt}: {reason}", status["reason"])
        self.assertNotIn("改名前的客户", status["reason"])

    def test_scheduled_same_day_reuses_durable_plan_and_confirmed_documents(self):
        evidence = self.replay()
        self.assertEqual(evidence["cretas_llm_count"], 0)

    def test_llm_audit_counts_only_generator_windows_not_usage_since_plan(self):
        # 11-29: the plan was persisted at t=1, LSMDEMO's own scheduled llm_api.chat ran at t=5,
        # and the replay came later. That usage is not the generator's; usage during a run still is.
        usage = []

        def llm_rows(sql, variables=None, database=None):
            self.assertEqual(database, "smartbi_prod_db")
            started, ended = int(variables["started"]), int(variables.get("ended", 2**40))
            points = [int(run.time.time()) if ts == "now" else ts for ts in usage]
            return [{"kind": "llm_usage", "count": sum(started <= ts <= ended for ts in points)}]

        usage[:] = [5]
        evidence = self.replay(llm_rows)
        self.assertEqual(evidence["cretas_llm_count"], 0)
        window, = evidence["llm_audit_windows"]
        self.assertLessEqual(window["started"], window["ended"])
        usage[:] = [5, "now"]  # negative control: a call inside the run window still fails
        with self.assertRaisesRegex(RuntimeError, "LLM audit did not read back zero"):
            self.replay(llm_rows)

    def replay(self, llm_rows=None):
        day = date(2026, 11, 29)
        key = "LSM-20261129-01"
        catalog = CATALOG
        mapping = {"sku": {"礼盒": "sku"}, "supplier": {"供应商甲": "supplier"}, "customer": {"客户甲": "customer"},
                   "material": {"原料": "raw", "盐": "salt", "盒": "pack"}}
        targets = {"equipment": {}, "cold_chain": {}, "attendance": {}}
        master = {"productId": "sku", "supplierId": "supplier", "customerId": "customer",
                  "materialId": "raw", "packagingId": "pack"}
        model_audit = [{"tag": "qwen3:14b", "attempt": 1, "outcome": "validated"}]
        purchases = [{"materialTypeId": ident, "quantity": quantity}
                     for ident, quantity in {"raw": 25, "salt": 0.25, "pack": 94}.items()]
        ids = {"sale": "sale", "purchase": "purchase", "receipt": "receipt", "parent": "delivery",
               "child": "shipment", "plan": "plan", "settlement": "settled", "finished": "finished",
               "quality": "inspection", "started": 1}
        result = {"key": key, "batch": 21, "packs": 94, "ar": "10", "ap": "20", "counts": {}, "ids": ids,
                  "vouchers": [], "packaging_sources": []}
        facts = {"count": 1, "ids": ["21"]}
        etl = {"status": "confirmed", "job_id": "etl"}
        counters = {factory: {} for factory in ("LSMDEMO", *reads.OUTSIDE)}

        def preflight(chain):
            chain.workflow = {"id": 929}
            chain.materials = {}
            chain.supplier_ids = {"supplier"}

        with tempfile.TemporaryDirectory() as directory, ExitStack() as stack:
            state = Path(directory)
            daily = state / day.isoformat()
            plan_file = daily / "plan.json"
            chain_file = daily / key / "p2-created-ids.json"
            control_file = daily / "control" / "p2-created-ids.json"
            chain_file.parent.mkdir(parents=True)
            control_file.parent.mkdir()
            run.save(plan_file, {"plan": valid_plan(day, 1), "model": model_audit, "mapping": mapping,
                                 "event_targets": targets, "started": 1})
            steps = {step: {"status": "confirmed", "returned_id": ids[field]} for step, field in (
                ("sales-order", "sale"), ("purchase-order", "purchase"), ("receipt", "receipt"),
                ("delivery", "parent"), ("shipment", "child"), ("plan", "plan"))}
            steps.update({"batch": {"returned_id": 21}, "process-6": {"result": {"batchId": 22}},
                          "warehouse-in": {"result": {"settlementId": "settled", "finishedGoodsBatchId": "finished"}},
                          "quality-inspection": {"result": {"inspection": {"id": "inspection"}}}})
            run.save(chain_file, {"factory_id": "LSMDEMO", "key": key, "started": 1, "chains": {key: steps}})
            control_key = "LSM-20261129-00"
            run.save(control_file, {"factory_id": "LSMDEMO", "key": control_key, "started": 1,
                                   "chains": {control_key: {"daily-etl": etl}}})
            run.save(daily / key / "reconciled.json", result)
            run.save(daily / "complete.json", {"run_id": "manual", "facts": facts})
            files = {file: file.read_bytes() for file in (plan_file, chain_file, control_file)}

            db = Mock()
            db.gateway.return_value = {"app_business_date": day.isoformat()}
            db.rows.return_value = [{"kind": "llm_usage", "count": 0}]
            if llm_rows:
                db.rows.side_effect = llm_rows
            stack.enter_context(patch.dict(run.PILOT, {"read_master": Mock(return_value=master)}))
            for module, name, value in (
                (run, "DEFAULT_STATE", state), (run, "IS_POSIX", True), (run.sys, "platform", "darwin"),
                (run.time, "tzset", Mock()), (run, "admission", Mock(return_value=nullcontext())),
                (run, "credentials", Mock()), (run, "WindowsReads", Mock(return_value=nullcontext(db))),
                (reads, "counts", Mock(return_value=counters)),
                (reads, "key_owners", Mock(return_value=[{"key": key, "entity": item, "id": ids[item]}
                                                        for item in ("sale", "purchase")])),
                (reads, "load_catalog", Mock(return_value=({"day": day.isoformat(), "started": 2},
                                                           catalog, mapping, targets, []))),
                (reads, "workshop_packaging", Mock(return_value={"warehouse_id": "workshop"})),
                (reads, "facts", Mock(return_value=facts)),
                (DailyChain, "login", lambda self, *_: setattr(self, "actor", 1765)),
                (DailyChain, "preflight", preflight),
                (DailyChain, "period_open", Mock()), (DailyChain, "supplier_inputs", Mock(return_value=(1, purchases))),
                (DailyChain, "verify_chain", Mock(return_value=result.copy())),
                (DailyChain, "verify_yield", Mock(return_value="97.91")),
            ):
                stack.enter_context(patch.object(module, name, value, create=True))
            no_writes = stack.enter_context(patch.object(DailyTransport, "open", side_effect=AssertionError("HTTP request")))
            no_model = stack.enter_context(patch.object(model, "generate", side_effect=AssertionError("new model plan")))
            evidence = {"run_id": "scheduled", "mode": "scheduled", "chains": [], "model": []}
            now = datetime(2026, 11, 29, schedule.DAILY_TIME.hour, tzinfo=run.SHANGHAI)
            args = Mock(mode="scheduled", date=None, state=state)
            self.assertEqual(run.measure_job(args, state, day, now, evidence), "completed")
            no_writes.assert_not_called()
            no_model.assert_not_called()
            DailyChain.verify_chain.assert_called_once_with(94, {"raw": 25, "salt": Decimal("0.25"), "pack": 94},
                {"raw": Decimal("26.25"), "salt": Decimal("0.263"), "pack": 99}, posted=True, prior=[])
            self.assertEqual(evidence["stage"], "complete")
            self.assertEqual([chain["batch"] for chain in evidence["chains"]], [21])
            self.assertEqual(evidence["model"], model_audit)
            self.assertEqual(evidence["write_requests"], [])
            self.assertEqual(evidence["etl"], etl)
            self.assertEqual({file: file.read_bytes() for file in files}, files)
            return evidence

    def test_scheduled_skip_and_invalid_arguments_each_append_once(self):
        def cli(*argv):
            with patch.object(sys, "argv", ["run.py", *argv]):
                try:
                    return run.main()
                except SystemExit as error:
                    return error.code

        with (tempfile.TemporaryDirectory() as directory, patch.object(run, "DEFAULT_STATE", Path(directory)),
              patch.object(run.signal, "signal")):
            state = Path(directory)
            with patch.object(run, "datetime", wraps=datetime) as clock:
                clock.now.return_value = datetime(2026, 11, 28, 22, tzinfo=run.SHANGHAI)
                self.assert_record(state, lambda: cli("scheduled"), 0)
            self.assert_record(state, lambda: cli("scheduled", "--date", "2026-11-28"), 2)
            self.assert_record(state, lambda: cli("bogus"), 2)

    def test_pre_measurement_exits_each_append_once(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            probe = Mock(mode="probe", state=state, date=FRIDAY, probe_model_port=1)
            preflight = Mock(mode="preflight", state=state, date=FRIDAY)
            execute = Mock(mode="execute", state=state, date=FRIDAY)
            cases = (
                (probe, ((model, "tags", Mock(return_value=set())),), "unexpectedly answered"),
                (execute, ((run.sys, "platform", "linux"),), "Aurora runtime"),
                (execute, ((run.sys, "platform", "darwin"), (run, "DEFAULT_STATE", state)), "eligible current"),
                (preflight, ((run, "IS_POSIX", False),), "POSIX runtime"),
                (preflight, ((run, "admission", Mock(side_effect=run.NoSample("lock busy"))),), "lock busy"),
                (preflight, ((run, "admission", Mock(return_value=nullcontext())),), "FileNotFoundError"),
            )
            for args, mocks, reason in cases:
                with self.subTest(reason=reason), ExitStack() as stack:
                    stack.enter_context(patch.object(run.time, "tzset", create=True))
                    stack.enter_context(patch.object(run, "IS_POSIX", True, create=True))
                    for obj, name, value in mocks:
                        stack.enter_context(patch.object(obj, name, value, create=True))
                    status = self.assert_record(state, lambda: run.run(args), 2)
                    self.assertIn(reason, status["reason"])

    def test_status_write_failure_still_appends_a_ledger_row(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(run, "save", side_effect=OSError):
            state = Path(directory)
            args = Mock(mode="probe", state=state, date=FRIDAY, probe_model_port=1)
            with patch.object(model, "tags", return_value=set()), redirect_stdout(io.StringIO()):
                self.assertEqual(run.run(args), 2)
            rows = (state / "ledger.jsonl").read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(rows), 1)
            row = json.loads(rows[0])
            self.assertEqual(row["exit_code"], 2)
            self.assertIn("status file unavailable", row["reason"])

    @unittest.skipUnless(hasattr(os, "getuid"), "POSIX ownership checks")
    def test_unsafe_state_and_uncreatable_state_use_failure_ledger(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            unsafe = root / "unsafe"
            unsafe.mkdir(mode=0o755)
            unsafe.chmod(0o755)
            blocked = root / "file"
            blocked.touch()
            failure_state = root / "canonical-failures"
            with patch.object(run, "DEFAULT_STATE", root / "canonical"):
                for state in (unsafe, blocked):
                    with self.subTest(state=state):
                        self.assert_record(failure_state, lambda: run.run(Mock(date=FRIDAY, mode="preflight", state=state)), 2)
                self.assertFalse((unsafe / "ledger.jsonl").exists())


if __name__ == "__main__":
    unittest.main()
