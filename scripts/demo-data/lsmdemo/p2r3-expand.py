"""Build and reconcile the approved LSMDEMO production chains by business month."""

import argparse
import hashlib
import json
import runpy
import time
from calendar import monthrange
from datetime import date, datetime, timedelta
from decimal import Decimal, ROUND_CEILING
from http.client import HTTPException
from pathlib import Path
from urllib.request import Request

from p2r2_dates import (UPDATE_TIMESTAMP_TABLES, build_changes, render_transaction, verify_balances,
                        verify_issued_lots)
from p2r3_db import ScopedDatabase
from p2r3_http import ScopedHttp


HERE = Path(__file__).resolve().parent
PILOT = runpy.run_path(str(HERE / "p2r2-pilot.py"))
Pilot = PILOT["Pilot"]
require = PILOT["require"]
save = PILOT["atomically_write"]
get_sql = PILOT["sql_rows"]
FIRST_DAY = date(2026, 6, 1)
LAST_DAY = date(2026, 11, 27)
PILOT_DAY = PILOT["PILOT_DAY"]


def request_fingerprint(path, body):
    return hashlib.sha256(json.dumps(["POST", path, body], sort_keys=True).encode("utf-8")).hexdigest()


def lots(start, end):
    day = start
    while day <= end:
        count = (4 + int(day.month in {7, 10})) if day.weekday() < 5 else 2
        for ordinal in range(1, count + 1):
            yield day, ordinal
        day += timedelta(days=1)


def expansion_gate(directory):
    evidence = json.loads((directory / "p2r3-pilot-acceptance.json").read_text(encoding="utf-8"))
    require(evidence.get("status") == "passed" and evidence.get("other_factories_modules") == 31
            and evidence["llm_usage"]["count"] == 0 and not evidence["side_effects"]["notifications_by_channel"],
            "Pilot acceptance did not release expansion")


def outside_counts(query=get_sql):
    return {row["module"]: (row["non_target_rows_by_factory"], row["unowned_rows"])
            for row in query((HERE / "p2-preflight.sql").read_text(encoding="utf-8")) if row["kind"] == "module"}


def verify_outside_counts(before, query=get_sql):
    after = outside_counts(query)
    require(len(before) == len(after) == 31 and before == after, "Other-tenant row count changed in execution window")
    return len(after)


class Expansion(Pilot):
    def __init__(self, root, day, ordinal, db=None):
        self.root = root
        key = f"LSM-{day:%Y%m%d}-{ordinal:02d}"
        directory = root / "p2r3-chains" / key
        directory.mkdir(parents=True, exist_ok=True)
        for name, source in (("master-sample.json", "master-sample.json"),
                             ("p2r2-pilot-before.json", "p2r3-main-before.jsonl")):
            target = directory / name
            if not target.exists():
                contents = (root / source).read_text(encoding="utf-8-sig")
                save(target, [json.loads(line) for line in contents.splitlines()] if source.endswith(".jsonl")
                     else json.loads(contents))
        if not (directory / "p2-created-ids.json").exists():
            save(directory / "p2-created-ids.json", {"task": "LSMDEMO-DATA-1127-P2R3", "factory_id": "LSMDEMO",
                                                     "ids": [], "chains": {}})
        super().__init__(directory, day, ordinal, True)
        self.session = ScopedHttp(PILOT["ORIGIN"], self.session)
        self.db = db
        if db is not None:
            self.query = db.rows
        self.day = day
        self.ordinal = ordinal
        self.started = int(datetime.fromisoformat(json.loads(
            (directory / "p2r2-pilot-before.json").read_text(encoding="utf-8"))[0]["captured_at"]).timestamp())

    def period_open(self):
        month = self.day.month
        root = "/finance/accounting-periods"
        periods = self.get(root)
        matched = [period for period in periods if period["year"] == 2026 and period["month"] == month]
        require(len(matched) <= 1, "Ambiguous accounting period")
        current = matched[0] if matched else None
        if current is None:
            self.mutation("open-period", root + "/open", {"year": 2026, "month": month})
        elif current["status"] == "CLOSED":
            updated = self.mutation("reopen-period", root + "/reopen", {"year": 2026, "month": month,
                                    "reason": "LSMDEMO-DATA-1127-P2R3 历史演示数据"})
            require(updated["id"] == current["id"], "Reopened a different period")
        elif current["status"] == "PENDING_CLOSE":
            require(month in {9, 10} and current.get("approvalWorkflowInstanceId") is None,
                    "Pending close has an approval instance or is outside the approved dates")
            self.open_pending_period(current["id"], month)
        after = self.get(f"{root}/2026/{month}")
        require(after["status"] == "OPEN", "No open accounting period")
        pending = self.chain.get("open-pending-period")
        if pending and pending["status"] == "pending":
            require(after["id"] == pending["id"], "Pending period transition has a different period ID")
            baseline = json.loads((self.directory / "p2r3-pending-period-before.json").read_text(encoding="utf-8"))[0]["changes"][0]
            actual, = self.query("""BEGIN READ ONLY;
                SELECT to_jsonb(p) FROM public.accounting_periods p WHERE p.factory_id = 'LSMDEMO'
                  AND p.id = :'id' AND p.year = 2026 AND p.month = :'month'::int AND p.deleted_at IS NULL;
                ROLLBACK;""", {"id": pending["id"], "month": month})
            actual = json.loads(json.dumps(actual, default=str))
            require(actual["updated_at"] >= baseline["before"]["updated_at"]
                    and {key: value for key, value in actual.items() if key != "updated_at"}
                    == {key: value for key, value in baseline["after"].items() if key != "updated_at"},
                    "Accounting-period readback differs from the approved transition")
            save(self.directory / "p2r3-pending-period-after.json", actual)
            pending["status"] = "confirmed"
            save(self.manifest, self.state)
        self.log("accounting_period", month=month, before=current, after=after)

    def open_pending_period(self, period_id, month):
        statement = (HERE / "p2r3-period-open.sql").read_text(encoding="utf-8")
        params = {"period": period_id, "month": month}
        preflight = self.query(statement, {**params, "apply": "false", "expected": "none"})
        require(len(preflight) == 1 and len(preflight[0]["changes"]) == 1, "Pending-period dry run did not match one row")
        before_file = self.directory / "p2r3-pending-period-before.json"
        ledger = self.chain.get("open-pending-period")
        if ledger:
            original = json.loads(before_file.read_text(encoding="utf-8"))[0]["changes"][0]
            require(ledger["status"] == "pending" and ledger["id"] == period_id
                    and original["source_hash"] == preflight[0]["changes"][0]["source_hash"],
                    "Pending-period transaction no longer has its original before-state")
        else:
            save(before_file, json.loads(json.dumps(preflight, default=str)))
            self.chain["open-pending-period"] = {"status": "pending", "id": period_id}
            save(self.manifest, self.state)
        readback = self.query(statement, {**params, "apply": "true", "expected": preflight[0]["changes"][0]["source_hash"]})
        require(len(readback) == 1 and readback[0]["changes"][0]["before"] == preflight[0]["changes"][0]["before"],
                "Accounting period's guarded before-state changed")

    def close_period(self):
        route = "/finance/accounting-periods"
        year, month = self.day.year, self.day.month
        before = self.get(f"{route}/{year}/{month}")
        if month < 11 and before["status"] != "CLOSED":
            self.mutation("confirm-month-close", route + "/confirm-close", {"year": year, "month": month})
        after = self.get(f"{route}/{year}/{month}")
        require(after["id"] == before["id"] and after["status"] == ("OPEN" if month == 11 else "CLOSED"),
                "Accounting-period state did not match the approved calendar")
        return before, after

    def smartbi(self, trigger=False):
        suffix = "/trigger" if trigger else "/status?factoryId=LSMDEMO"
        path = "/api/smartbi/factory/etl" + suffix
        require(self.bearer, "ETL call requires live LSMDEMO identity")
        headers = {"Accept": "application/json", "Authorization": "Bearer " + self.bearer}
        body = None
        if trigger:
            headers["Content-Type"] = "application/json"
            body = b'{"factoryId":"LSMDEMO"}'
        request = Request(PILOT["ORIGIN"] + path, method="POST" if trigger else "GET", headers=headers, data=body)
        with self.session.open(request, timeout=30) as response:
            result = json.load(response)
        require(result.get("factoryId") == "LSMDEMO", "Cross-tenant ETL acknowledgement")
        return result

    def refresh_etl(self, step):
        checkpoint = self.chain.get(step)
        if checkpoint and checkpoint["status"] == "confirmed":
            return checkpoint
        if not checkpoint:
            before = self.smartbi()
            require(before["lastStatus"] not in {"queued", "running"}, "A same-tenant ETL is already active")
            checkpoint = self.chain[step] = {"status": "pending", "previous_success": before["lastSuccessRun"]}
            save(self.manifest, self.state)
            result = self.smartbi(trigger=True)
            require(result.get("jobId") and result["status"] in {"queued", "running"}, "Unknown ETL submission outcome")
            checkpoint["job_id"] = result["jobId"]
            save(self.manifest, self.state)
        require(checkpoint.get("job_id"), "Unknown ETL submission needs readback")
        deadline = time.monotonic() + 180
        while time.monotonic() < deadline:
            after = self.smartbi()
            if (after["lastStatus"] == "success" and after["lastSuccessRun"] and
                    after["lastSuccessRun"] != checkpoint["previous_success"]):
                require(all(value > 0 for value in after["rowCounts"].values()), "ETL reported empty derived data")
                checkpoint.update(status="confirmed", readback=after)
                save(self.manifest, self.state)
                return checkpoint
            require(after["lastStatus"] != "error", "Scoped ETL reported a known failure")
            time.sleep(3)
        raise RuntimeError("ETL completion is not confirmed")

    def inputs(self):
        _, _, purchases = self.make_input()
        packs = 88 + (self.day.toordinal() * 7 + self.ordinal * 11) % 9
        price = 28.9 + (self.day.month - 6) * 0.2
        issue = {line["materialTypeId"]: line["quantity"] for line in purchases}
        issue[self.master["packagingId"]] = packs
        for line in purchases:
            demand = Decimal(str(issue[line["materialTypeId"]])) * Decimal("1.05")
            precision = Decimal(1) if line["materialTypeId"] == self.master["packagingId"] else Decimal("0.001")
            line["quantity"] = float(demand.quantize(precision, rounding=ROUND_CEILING))
        return packs, round(price, 2), purchases, issue

    def reconcile_plan_before_creation(self, sale, related, packs):
        if not related:
            return
        require(len(related) == 1, "New sales order has more than one live automatic plan")
        plan_id = related[0]["id"]
        path = f"/production-plans/{plan_id}"
        plan = self.get(path)
        require(plan["id"] == plan_id and plan["sourceOrderId"] == sale["id"] and plan["status"] == "PENDING"
                and plan["planNumber"].startswith("PP-AUTO-") and plan["productTypeId"] == self.master["productId"]
                and plan["plannedQuantity"] == packs and datetime.fromisoformat(plan["createdAt"]).timestamp() >= self.started,
                "Automatic plan is not the new, unopened duplicate for this exact order")
        proof = self.query("""BEGIN READ ONLY;
            SELECT jsonb_build_object('has_batch', EXISTS (SELECT 1 FROM public.production_batches
                WHERE factory_id = 'LSMDEMO' AND production_plan_id = :'plan' AND deleted_at IS NULL),
                'has_requisition', EXISTS (SELECT 1 FROM public.factory_material_requisitions
                WHERE factory_id = 'LSMDEMO' AND production_plan_id = :'plan' AND deleted_at IS NULL));
            ROLLBACK;""", {"plan": plan_id})
        require(proof == [{"has_batch": False, "has_requisition": False}], "Automatic plan has a live stock link")
        self.record_ids("automatic_production_plan", [plan_id])
        self.mutation(f"cancel-auto-before-{plan_id}", f"{path}/cancel?reason=LSMDEMO-history-duplicate", {})
        cancelled = self.get(path)
        require(cancelled["id"] == plan_id and cancelled["status"] == "CANCELLED", "Automatic plan cancellation not confirmed")
        self.log("automatic_plan_cancelled_before_creation", id=plan_id, sale_id=sale["id"], status="CANCELLED")

    def confirm_batch_picks(self, requisition_id, plan_id, picks):
        initial = self.chain.get("requisition-confirm-picking")
        route = f"/material-requisitions/{requisition_id}"
        fingerprint = PILOT["hashlib"].sha256(json.dumps(["PUT", route + "/confirm-picking", {"items": picks}],
                                                       sort_keys=True).encode("utf-8")).hexdigest()
        if not initial or initial["fingerprint"] == fingerprint:
            return super().confirm_batch_picks(requisition_id, plan_id, picks)
        require(self.key == "LSM-20260605-04" and initial["status"] == "confirmed",
                "Unexpected pre-existing batch-number picking checkpoint")
        transfer = self.chain.get("requisition-transfer")
        events = [json.loads(line) for line in (self.directory / "p2r2-execution.jsonl").read_text(encoding="utf-8").splitlines()]
        if transfer and transfer["status"] == "pending":
            require(any(event.get("kind") == "http_rejected" and event.get("path") == PILOT["TENANT"] + route + "/transfer"
                        and event.get("status") == 500 and "30795070" in str(event.get("message")) for event in events),
                    "Transfer attempt lacks the reconciled duplicate-number failure")
            live = self.get(route)
            require(live["id"] == requisition_id and live["productionPlanId"] == plan_id and live["status"] == "PICKING"
                    and all(not live.get(field) for field in ("outboundTransferId", "transferredAt", "receivedAt")),
                    "Readback cannot prove the failed transfer left the requisition untouched")
            ids = {row["batchNumbers"][0]["batchId"] for row in picks}
            known = {row["id"] for row in self.state["ids"] if row["key"] == self.key and row["type"] == "material_batch_receipt"}
            require(ids <= known, "Re-pick targets must come from this receipt's ID ledger")
            stock = self.query("""BEGIN READ ONLY;
                SELECT jsonb_build_object('id', b.id, 'stock_clear', b.used_quantity = 0 AND b.reserved_quantity = 0,
                    'number_matches', (SELECT count(*) FROM public.material_batches b2 WHERE b2.factory_id = 'LSMDEMO'
                    AND b2.batch_number = b.batch_number AND b2.deleted_at IS NULL),
                    'movements', (SELECT count(*) FROM public.warehouse_transfer_movements w WHERE w.factory_id = 'LSMDEMO'
                    AND w.source_batch_id = b.id AND w.deleted_at IS NULL))
                FROM public.material_batches b WHERE b.factory_id = 'LSMDEMO' AND b.deleted_at IS NULL
                  AND b.id = ANY(string_to_array(:'ids', '_'));
                ROLLBACK;""", {"ids": "_".join(sorted(ids))})
            require({row["id"] for row in stock} == ids and all(row["stock_clear"] and not row["movements"] for row in stock)
                    and any(row["number_matches"] > 1 for row in stock), "Duplicate-number failure lacks unchanged stock evidence")
            self.state.setdefault("resolved_rejections", []).append({**transfer, "evidence": stock, "trace": "30795070"})
            self.chain.pop("requisition-transfer")
            save(self.manifest, self.state)
            self.log("transfer_failure_reconciled", requisition=requisition_id, stock=stock, trace="30795070")
        else:
            require(any(row.get("trace") == "30795070" for row in self.state.get("resolved_rejections", [])),
                    "No checkpoint for the exact batch re-pick")
        result = self.mutation("requisition-confirm-exact-picking", route + "/confirm-picking", {"items": picks}, method="PUT")
        require(result["id"] == requisition_id and result["status"] == "PICKING", "Exact-ID re-pick failed readback")

    def create_primary_delivery(self, path, payload):
        return self.retry_number_collision("delivery", path, payload, super().create_primary_delivery,
                                           self.reconcile_delivery_collision)

    def create_purchase_receipt(self, path, payload):
        return self.retry_number_collision("receipt", path, payload, super().create_purchase_receipt,
                                           self.reconcile_receipt_collision)

    def retry_number_collision(self, step, path, payload, create, reconcile):
        for attempt in range(4):
            entry = self.chain.get(step)
            if entry and entry["status"] == "pending":
                reconcile(entry, path, payload)
            try:
                return create(path, payload)
            except RuntimeError:
                if attempt == 3 or self.chain.get(step, {}).get("status") != "pending":
                    raise

    def reconcile_delivery_collision(self, entry, path, payload):
        self.reconcile_document_collision("delivery", entry, path, """BEGIN READ ONLY;
            SELECT jsonb_build_object('count', count(*)) FROM public.sales_delivery_records
            WHERE factory_id = 'LSMDEMO' AND (sales_order_id = :'sale' OR idempotency_key = :'dedup');
            ROLLBACK;""", {"sale": payload["salesOrderId"], "dedup": payload["idempotencyKey"]},
            "A delivery exists for the sales order or idempotency key")

    def reconcile_receipt_collision(self, entry, path, payload):
        self.reconcile_document_collision("receipt", entry, path, """BEGIN READ ONLY;
            SELECT jsonb_build_object('count', count(*)) FROM public.purchase_receive_records
            WHERE factory_id = 'LSMDEMO' AND (purchase_order_id = :'purchase' OR remark = :'key');
            ROLLBACK;""", {"purchase": payload["purchaseOrderId"], "key": payload["remark"]},
            "A receipt exists for the purchase order or business key")

    def reconcile_document_collision(self, step, entry, path, statement, params, conflict):
        events = [json.loads(line) for line in (self.directory / "p2r2-execution.jsonl").read_text(encoding="utf-8").splitlines()]
        attempts = [i for i, event in enumerate(events) if event.get("kind") == "mutation_intent"
                    and event.get("step") == step and event.get("fingerprint") == entry["fingerprint"]]
        require(attempts and attempts[-1] + 1 < len(events), "No readback checkpoint for the document attempt")
        rejection = events[attempts[-1] + 1]
        require(not entry.get("returned_id") and rejection.get("kind") == "http_rejected"
                and rejection.get("status") == 409 and rejection.get("method") == "POST"
                and rejection.get("path") == PILOT["TENANT"] + path
                and rejection.get("message") == "数据已存在，请勿重复提交", "Document outcome requires exact reconciliation")
        result = self.query(statement, params)
        require(result == [{"count": 0}], conflict)
        self.state.setdefault("resolved_rejections", []).append({**entry, "readback": result[0], "http_status": 409,
                                                                    "rejected_at": rejection["at"]})
        self.chain.pop(step)
        save(self.manifest, self.state)
        self.log(f"{step}_collision_reconciled", identity=params, rows=0)

    def adjust_lots(self, kind, owner, ids):
        step = f"historical-{kind}-lots"
        require(ids and len(ids) == len(set(ids)) and all(PILOT["ID"].fullmatch(ident) for ident in ids),
                "Non-unique lot identifiers")
        entity = "material_batch_receipt" if kind == "receipt" else "material_batch_workshop"
        registered = {entry["id"] for entry in self.state["ids"] if entry["key"] == self.key and entry["type"] == entity}
        require(set(ids) == registered, "Stock date targets differ from new-ID checkpoint")
        entry = self.chain.get(step)
        if entry and entry["status"] == "confirmed":
            return
        params = {"owner_kind": kind, "owner_id": owner, "business_day": self.business_date,
                  "owned_ids": "_".join(sorted(ids)), "started": self.started}
        statement = (HERE / "p2r3-receipt-lots.sql").read_text(encoding="utf-8")
        readback = self.query(statement, {**params, "commit_lots": "false", "expected_versions": "none"})
        require(len(readback) == 1 and set(readback[0]["ids"]) == set(ids), "Incomplete lot date checkpoint")
        if not entry:
            entry = self.chain[step] = {"status": "pending", "ids": ids}
        else:
            require(set(entry["ids"]) == set(ids), "Pending date checkpoint has a different target")
        if readback[0]["changes"]:
            filename = f"p2r3-{kind}-lot-date-before.json"
            save(self.directory / filename, json.loads(json.dumps(readback, default=str)))
            entry["before_file"] = filename
            save(self.manifest, self.state)
            expected = "_".join(f"{lot['id']}--{lot['before']['version']}" for lot in readback[0]["changes"])
            written = self.query(statement, {**params, "commit_lots": "true", "expected_versions": expected})
            require([(row["id"], row["before"]) for row in written[0]["changes"]]
                    == [(row["id"], row["before"]) for row in readback[0]["changes"]], "Lot date write set changed")
            after = self.query(statement, {**params, "commit_lots": "false", "expected_versions": "none"})
            require(not after[0]["changes"], "Lot dates failed readback")
        entry["status"] = "confirmed"
        save(self.manifest, self.state)
        self.log("historical_lot_dates", source=kind, ids=ids, changed=len(readback[0]["changes"]))

    def observe_packaging_candidate(self, workshop):
        packaging = workshop[self.master["packagingId"]]
        lot = self.get(f"/material-batches/{packaging['id']}")
        rows = self.query("""BEGIN READ ONLY;
            SELECT jsonb_build_object('id', id, 'available', receipt_quantity - used_quantity - reserved_quantity)
            FROM public.material_batches WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
              AND material_type_id = :'material' AND warehouse_id = :'warehouse' AND status = 'AVAILABLE'
              AND receipt_quantity > used_quantity + reserved_quantity
              AND (expire_date IS NULL OR expire_date >= (now() AT TIME ZONE 'Asia/Shanghai')::date)
              AND source_doc_type IS DISTINCT FROM 'PRODUCTION_BATCH'
              AND (ownership IS NULL OR ownership = 'COMPANY_OWNED')
            ORDER BY expire_date NULLS LAST, created_at, id LIMIT 1;
            ROLLBACK;""", {"material": self.master["packagingId"], "warehouse": lot["warehouseId"]})
        require(len(rows) == 1, "No packaging candidate for issued workshop stock")
        self.log("fefo_candidate", issued_lot=lot["id"], quantity=packaging["qty"], first_candidate=rows[0])

    def lot_balance(self, lot_id):
        rows = self.query("""BEGIN READ ONLY;
            SELECT jsonb_build_object('id', id, 'status', status, 'used', used_quantity, 'received', receipt_quantity,
                    'reserved', reserved_quantity, 'created_at', created_at, 'version', version)
            FROM public.material_batches WHERE factory_id = 'LSMDEMO' AND id = :'lot' AND deleted_at IS NULL;
            ROLLBACK;""", {"lot": lot_id})
        require(len(rows) == 1, "Missing exact lot balance")
        return json.loads(json.dumps(rows[0], default=str))

    def reconcile_report_sources(self, report, plan, workshop):
        packaging = workshop[self.master["packagingId"]]
        lot = packaging["id"]
        allocations = report.get("inputAllocations") or []
        unexpected = [row for row in allocations if row["materialBatchId"] not in {line["id"] for line in workshop.values()}]
        if not unexpected:
            return report
        require(len(unexpected) == 1 and len(allocations) == 2 and all(row["sourceType"] == "PACKAGING"
                and row["materialTypeId"] == self.master["packagingId"] for row in allocations),
                "Unexpected split requires inspection of the known report state")
        old = unexpected[0]["materialBatchId"]
        params = {"plan": plan["id"], "batch": report["batchId"], "row_key": report["clientRowId"],
                  "old_lot": old, "new_lot": lot, "started": self.started}
        query = """BEGIN READ ONLY;
            SELECT jsonb_build_object('id', id, 'lot', batch_id, 'quantity', quantity, 'created_at', created_at,
                     'settled_at', interim_settled_at, 'price', unit_price, 'cost', total_cost, 'updated_at', updated_at)
              FROM public.material_consumptions WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
               AND production_plan_id = :'plan' AND production_batch_id = :'batch'::bigint
               AND source_type = 'PACKAGING' AND created_at >= to_timestamp(:'started'::bigint)::timestamp ORDER BY id;
            ROLLBACK;"""
        keys = {name: params[name] for name in ("plan", "batch", "started")}
        before = self.query(query, keys)
        require(len(before) == 2 and sum(row["quantity"] for row in before) == packaging["qty"],
                "Reported packaging does not balance with issued stock")
        self.record_ids("consumption", [row["id"] for row in before])
        step = "packaging-source-correction"
        if any(row["lot"] == old for row in before):
            prior = [row for row in before if row["lot"] == old]
            require(len(prior) == 1 and all(row["settled_at"] is None for row in before),
                    "Source cannot be repaired ahead of deduction")
            params["consumption"] = prior[0]["id"]
            script = (HERE / "p2r3-pending-packaging.sql").read_text(encoding="utf-8")
            checked = self.query(script, {**params, "commit_repair": "false"})
            require(len(checked) == 1 and checked[0]["consumption"] == params["consumption"], "Pending repair dry-run mismatch")
            updated = self.chain[step] = {"status": "pending", "before": json.loads(json.dumps(before, default=str)),
                                          "old_lot_balance": self.lot_balance(old)}
            save(self.manifest, self.state)
            require(self.query(script, {**params, "commit_repair": "true"}) == checked, "Pending repair write set mismatch")
        else:
            updated = self.chain.get(step)
            require(updated and all(row["lot"] == lot for row in before), "Unregistered packaging correction")
        after = self.query(query, keys)
        require(len(after) == 2 and all(row["lot"] == lot for row in after)
                and sum(row["quantity"] for row in after) == packaging["qty"], "Packaging correction readback failed")
        before_by_id = {row["id"]: row for row in updated["before"]}
        require(set(before_by_id) == {row["id"] for row in after}
                and all(str(row[field]) == str(before_by_id[row["id"]][field]) for row in after
                        for field in ("quantity", "created_at", "price", "cost")), "Packaging cost or audit timestamp changed")
        updated.update(status="confirmed", trigger_updates=sum(row["updated_at"] != before_by_id[row["id"]]["updated_at"]
                                                                 for row in after))
        save(self.manifest, self.state)
        self.log("packaging_source_corrected", source=old, replacement=lot, consumptions=[row["id"] for row in after])
        return {**report, "inputAllocations": [{**row, "materialBatchId": lot, "batchNumber": packaging["batch_number"]}
                                               for row in allocations]}

    def verify_trace_and_llm(self, lot):
        batch_number = self.chain["batch"]["result"]["batchNumber"]
        trace = self.get(f"/traceability/full/{batch_number}")
        content = json.dumps(trace, ensure_ascii=False)
        require(lot["id"] in content or lot["batch_number"] in content, "Issued lot missing from production traceability")
        ids = self.chain_ids()
        number = self.chain["shipment"]["result"]["deliveryNumber"]
        sales_trace = self.get(f"/sales/orders/{ids['sale']}/document-trace")
        require(any(item["documentId"] == ids["child"] and item["documentNumber"] == number for item in sales_trace["documents"])
                and any(shipment["shipmentNumber"] == number for shipment in trace["shipments"]),
                "Batch trace does not lead to the exact child shipment")
        current = self.lot_balance(lot["id"])
        require(Decimal(current["used"]) == Decimal(current["received"]) == Decimal(lot["qty"])
                and Decimal(current["reserved"]) == 0, "New packaging inventory does not conserve after settlement")
        correction = self.chain.get("packaging-source-correction")
        if correction:
            old = next(row["lot"] for row in correction["before"] if row["lot"] != lot["id"])
            require(old not in content and self.lot_balance(old) == correction["old_lot_balance"],
                    "Historical lot remains on the trace or had its balance modified")
        reading, = self.db.rows((HERE / "p2r2-side-effects.sql").read_text(encoding="utf-8"),
                                {"started": self.started}, database="smartbi_prod_db")
        require(reading["kind"] == "llm_usage" and reading["count"] == 0, "LLM usage is nonzero")
        self.log("production_trace_and_llm", lot=lot["id"], batch_number=batch_number, shipment_id=ids["child"], llm_calls=0)

    def verify_yield(self, batch_id, packs, defects):
        rows = self.query("""BEGIN READ ONLY;
            SELECT jsonb_build_object('quantity', actual_quantity, 'good', good_quantity, 'defects', defect_quantity,
                    'yield', yield_rate, 'status', status)
            FROM public.production_batches WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
              AND id = :'batch'::bigint AND production_plan_id = :'plan';
            ROLLBACK;""", {"batch": batch_id, "plan": self.chain["plan"]["returned_id"]})
        require(len(rows) == 1 and rows[0]["status"] == "COMPLETED" and rows[0]["good"] == packs
                and rows[0]["defects"] == defects and rows[0]["quantity"] == packs + defects,
                "Product good-quantity or defect-count readback did not reconcile")
        return str(Decimal(packs) * 100 / Decimal(packs + defects))

    def process_row_id(self, order):
        baseline = super().process_row_id(order)
        replacement = self.state.get("process_row_id_substitutions", {}).get(baseline)
        if replacement:
            require(order < 6 and replacement == baseline + "-R1", "Invalid replacement process row key")
        return replacement or baseline

    def mutation(self, step, path, body, **options):
        if step.startswith("process-") and path.endswith("/process-sheet/row/submit") and not body["finished"]:
            entry = self.chain.get(step)
            if not entry or entry["fingerprint"] != request_fingerprint(path, body):
                body = {**body, "batchNumber": f"LSMDEMO-WIP-{body['clientRowId']}"}
                result = super().mutation(step, path, body, **options)
                require(result["batchNumber"] == body["batchNumber"], "WIP batch number differs from the unique row key")
                return result
        if step != "settlement":
            return super().mutation(step, path, body, **options)
        entry = self.chain.get(step)
        if entry and entry["status"] == "pending":
            return self.recover_committed_settlement(entry, path, body)
        try:
            return super().mutation(step, path, body, **options)
        except (TimeoutError, ConnectionError, HTTPException) as error:
            self.log("settlement_transport_interrupted", error=type(error).__name__)
        except RuntimeError as error:
            if not any(str(error).startswith(f"POST {PILOT['TENANT'] + path} returned {status} / ")
                       for status in (502, 503, 504)):
                raise
            self.log("settlement_transport_interrupted", error=str(error))
        return self.recover_committed_settlement(self.chain[step], path, body)

    def recover_committed_settlement(self, entry, path, body):
        plan = self.chain["plan"]["returned_id"]
        require(path == f"/production-plans/{plan}/settle", "Pending settlement route differs from registered plan")
        fingerprint = request_fingerprint(path, body)
        require(entry["fingerprint"] == fingerprint, "Pending settlement input changed")
        rows = self.query("""BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
            SELECT jsonb_build_object('id', s.id, 'quantity', s.actual_finished_quantity, 'unit', s.quantity_unit,
                       'defect_quantity', s.defect_quantity, 'defect_outcome', s.defect_count_outcome,
                       'plan_status', p.status, 'settlement_status', s.plan_status_after,
                       'posting_status', s.posting_status)
            FROM public.production_settlements s
            JOIN public.production_plans p ON p.id = s.production_plan_id AND p.factory_id = s.factory_id
                AND p.deleted_at IS NULL
            WHERE s.factory_id = 'LSMDEMO' AND s.production_plan_id = :'plan'
              AND s.idempotency_key = :'step_key' AND s.settled_by = 1765 AND s.deleted_at IS NULL
              AND s.created_at >= to_timestamp(:'started'::bigint)::timestamp;
            ROLLBACK;""", {"plan": plan, "step_key": body["idempotencyKey"], "started": self.started})
        require(len(rows) == 1, "Pending settlement has no unique committed result. Do not replay.")
        stored = rows[0]
        require(stored["quantity"] == body["actualFinishedQuantity"] and stored["unit"] == body["quantityUnit"]
                and (stored["defect_quantity"] or 0) == body.get("defectQuantity", 0)
                and stored["defect_outcome"] == body["defectCountOutcome"]
                and stored["plan_status"] == stored["settlement_status"] == "COMPLETED"
                and stored["posting_status"] == "PENDING_WAREHOUSE_RECEIPT",
                "Committed settlement differs from the authorized input or state")
        live = self.get(f"/production-plans/{plan}/settlement")
        require(live["settled"] is True and live["settlementId"] == stored["id"] and live["productionPlanId"] == plan
                and live["postingStatus"] == stored["posting_status"]
                and live["actualFinishedQuantity"] == body["actualFinishedQuantity"],
                "Pending settlement database and product readbacks differ")
        entry.update(status="confirmed", result=live)
        save(self.manifest, self.state)
        self.log("settlement_readback_recovered", id=stored["id"], plan=plan)
        return live

    def finance(self, packs):
        chain = self.read_chain("before-dates")
        ids = self.chain_ids()
        vouchers, _, _ = verify_balances(chain, ids, self.business_date, Decimal(packs),
                                          self.master["materialId"], self.master["packagingId"])
        verify_issued_lots(chain)
        in_scope = {str(entry["id"]) for entry in self.state["ids"] if entry["key"] == self.key}
        for row in chain:
            if row["kind"] in {"ar_ap", "voucher", "report", "consumption", "process_sheet_row", "voucher_entry"}:
                require(PILOT["datetime"].fromisoformat(row["created_at"]).timestamp() >= self.started,
                        "Pre-existing linked row cannot be registered")
                self.record_ids(row["kind"], [row["id"]])
                in_scope.add(str(row["id"]))
        owned = {kind: {str(row["id"]) for row in chain if row["kind"] == kind and str(row.get("id")) in in_scope}
                 for kind in {row["kind"] for row in chain}}
        step = "historical-dates"
        entry = self.chain.get(step)
        changes = build_changes(chain, self.business_date, owned)
        plan_file = self.directory / "p2r3-date-plan.json"
        if entry:
            before = json.loads(plan_file.read_text(encoding="utf-8"))
            if changes:
                require(entry["status"] == "pending" and changes == before, "Partial historical-date transaction")
        else:
            before = changes
            save(plan_file, before)
            entry = self.chain[step] = {"status": "pending", "plan": plan_file.name}
            save(self.manifest, self.state)
        if changes:
            dry = self.query(render_transaction(changes, self.business_date, False, allow_trigger_times=True))
            require(len(dry) == len(changes), "Date transaction rollback did not cover all rows")
            require(self.query(render_transaction(changes, self.business_date, True, allow_trigger_times=True)) == dry,
                    "Date write set differs from checked transaction")
        adjusted = self.read_chain("after-dates")
        index = {(row["kind"], str(row.get("id"))): row for row in adjusted}
        touched = []
        for change in before:
            row = index[(change["kind"], str(change["id"]))]
            require(all(row[field] == value for field, value in change["after"].items())
                    and row["created_at"] == change["created_at"], "Historical date readback failed")
            if row["updated_at"] != change["updated_at"]:
                require(change["table"] in UPDATE_TIMESTAMP_TABLES and row["updated_at"] > change["updated_at"],
                        "Unexpected update to an audit timestamp")
                touched.append({"table": change["table"], "id": row["id"]})
        entry.update(status="confirmed", trigger_updates=touched)
        save(self.manifest, self.state)
        for voucher in vouchers:
            route = f"/finance/vouchers/{voucher['id']}"
            self.mutation(f"post-{voucher['source_type']}", route + "/post", {})
            live = self.get(route)
            require((live["id"], live["status"], live["voucherDate"]) == (voucher["id"], "POSTED", self.business_date),
                    "Posted voucher status or date failed readback")
        posted = self.read_chain("posted")
        vouchers, issued, transactions = verify_balances(posted, ids, self.business_date, Decimal(packs),
                                                         self.master["materialId"], self.master["packagingId"])
        verify_issued_lots(posted, self.business_date)
        require(all(row["status"] == "POSTED" for row in vouchers)
                and all(row["transaction_date"] == self.business_date for row in transactions.values()),
                "New AR/AP and posted vouchers do not reconcile with their own sources")
        effects = next(row for row in posted if row["kind"] == "side_effects")
        require(effects["business_audit_rows"] > 0 and not effects["notifications_by_channel"],
                "Notification negative or business audit positive control failed")
        return json.loads(json.dumps({"key": self.key, "day": self.business_date, "packs": packs, "issued": issued,
                                      "raw_to_net_yield": packs / 100, "source_ids": ids,
                                      "ar": transactions["AR_INVOICE"]["amount"],
                                      "ap": transactions["AP_INVOICE"]["amount"], "vouchers": vouchers}, default=str))

    def run(self):
        complete = self.directory / "reconciled.json"
        if complete.exists():
            return json.loads(complete.read_text(encoding="utf-8"))
        self.login()
        self.preflight()
        self.period_open()
        packs, price, purchases, issue = self.inputs()
        self.purchase_contract(purchases)
        sale, _, receipt = self.sales_and_purchase(packs, price, purchases)
        receipt_lots = [row["materialBatchId"] for row in receipt["items"]]
        self.record_ids("purchase_receipt_item", [row["id"] for row in receipt["items"]])
        self.record_ids("material_batch_receipt", receipt_lots)
        self.adjust_lots("receipt", receipt["id"], receipt_lots)
        plan, _, config = self.plan_and_batch(sale, packs)
        requisition, workshop = self.get_requisition(plan, receipt, purchases, issue)
        self.adjust_lots("workshop", requisition["id"], [row["id"] for row in workshop.values()])
        if "process-6" not in self.chain:
            self.observe_packaging_candidate(workshop)
        finished = self.report_processes(plan, config, workshop, packs)
        defects = min(100 - packs, 2 + (self.day.toordinal() + self.ordinal) % 8)
        received, quality = self.finish_production(plan, finished, packs, defects)
        product_yield = self.verify_yield(finished["batchId"], packs, defects)
        self.inspect_quality(quality)
        self.ship_goods(sale, received, packs, price)
        self.reconcile_automatic_plan()
        result = self.finance(packs)
        self.verify_trace_and_llm(workshop[self.master["packagingId"]])
        result.update(defect_quantity=defects, product_yield_percentage=product_yield)
        save(complete, result)
        return result


def execute_month(args, schedule, db):
    expansion_gate(args.directory)
    require(args.start.month == args.end.month, "Run and reconcile one business month per invocation")
    if args.finalize_month:
        require(args.limit is None and args.start.day == 1
                and args.end.day == min(monthrange(args.end.year, args.end.month)[1],
                                        LAST_DAY.day if args.end.month == LAST_DAY.month else 31),
                "Month finalization requires the complete calendar")
    execution = [item for item in schedule if item != (PILOT_DAY, 1)]
    results = []
    for day, ordinal in execution[:args.limit]:
        runner = Expansion(args.directory, day, ordinal, db)
        outside_file = runner.directory / "p2r3-other-factories-before.json"
        if not outside_file.exists():
            require(not runner.chain, "No outside-tenant baseline exists for a chain with writes")
            save(outside_file, outside_counts(db.rows))
        try:
            result = runner.run()
        finally:
            runner.session.close()
        if "other_factory_modules" not in result:
            outside = {key: tuple(value) for key, value in json.loads(outside_file.read_text(encoding="utf-8")).items()}
            result["other_factory_modules"] = verify_outside_counts(outside, db.rows)
            save(runner.directory / "reconciled.json", result)
        require(result.get("other_factory_modules") == 31, "Expansion readback lacks other-tenant coverage")
        print(json.dumps({"kind": "expansion_chain_reconciled", **result}, ensure_ascii=True), flush=True)
        results.append(result)
        if (args.directory / "p2r3-pause-after-chain").exists():
            print(json.dumps({"kind": "paused_after_reconciled_chain", "key": result["key"]}), flush=True)
            raise SystemExit(75)
    if args.finalize_month:
        if args.start.month == PILOT_DAY.month:
            pilot = json.loads((args.directory / "p2r3-pilot-acceptance.json").read_text(encoding="utf-8"))
            results.append({"key": "LSM-20260602-01", "packs": 93, "raw_to_net_yield": 0.93,
                            "ar": pilot["transactions"]["AR_INVOICE"]["amount"],
                            "ap": pilot["transactions"]["AP_INVOICE"]["amount"], "vouchers": pilot["vouchers"]})
        require(len(results) == len(schedule) and all(len(row["vouchers"]) == 2 for row in results),
                "The full month's chains must reconcile before closing")
        try:
            runner.login()
            before, after = runner.close_period()
            result = {"month": args.start.strftime("%Y-%m"), "chains": len(results), "period_before": before,
                      "period_after": after, "packs": sum(row["packs"] for row in results),
                      "ar": str(sum(Decimal(row["ar"]) for row in results)),
                      "ap": str(sum(Decimal(row["ap"]) for row in results)),
                      "posted_vouchers": sum(len(row["vouchers"]) for row in results), "etl": runner.refresh_etl("month-etl")}
        finally:
            runner.session.close()
        facts = runpy.run_path(str(HERE / "p2r3-month-facts.py"))["read_month"](args.directory, args.start.month, db)
        result["facts"] = facts
        result["facts_complete"] = all(row["expected"] == row["matched"] and not row["missing"] for row in facts[:2]) and (
            facts[2]["days"] == facts[2]["expected"])
        save(args.directory / f"p2r3-month-{args.start:%Y-%m}.json", result)
        print(json.dumps({"kind": "month_reconciled", **result}, ensure_ascii=True), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--start", type=date.fromisoformat, default=FIRST_DAY)
    parser.add_argument("--end", type=date.fromisoformat, default=LAST_DAY)
    parser.add_argument("--execute", choices=["LSMDEMO-P2R3"])
    parser.add_argument("--limit", type=int)
    parser.add_argument("--finalize-month", action="store_true")
    args = parser.parse_args()
    require(FIRST_DAY <= args.start <= args.end <= LAST_DAY, "Date outside approved production window")
    schedule = list(lots(args.start, args.end))
    if not args.execute:
        print(json.dumps({"first_day": args.start.isoformat(), "last_day": args.end.isoformat(),
                          "scheduled_chains": len(schedule)}))
        return
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        execute_month(args, schedule, db)


if __name__ == "__main__":
    main()
