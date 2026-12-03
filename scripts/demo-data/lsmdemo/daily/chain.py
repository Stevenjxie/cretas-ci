"""Adapt the verified P2R3 business APIs to same-day synthetic plans."""

import json
import re
import runpy
import shlex
import subprocess
import sys
from collections import defaultdict
from datetime import datetime, time
from decimal import Decimal
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import Request, build_opener, ProxyHandler
from zoneinfo import ZoneInfo

from plan import demand_for
import reads
from reads import key_owners
from schedule import FIRST_BUSINESS_DAY


PARENT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(PARENT))
EXPAND = runpy.run_path(str(PARENT / "p2r3-expand.py"))
PILOT = EXPAND["PILOT"]
AUTH = "/api/mobile/auth"
FACTORY, TENANT, ORIGIN = (PILOT[key] for key in ("FACTORY", "TENANT", "ORIGIN"))
save = PILOT["atomically_write"]
verify_balances = EXPAND["verify_balances"]
verify_issued_lots = EXPAND["verify_issued_lots"]
SAFE_REJECTIONS = {"数据已存在，请勿重复提交", "确认收货前必须上传供应商供货单或收货凭证"}
ID_PART = r"[A-Za-z0-9_-]+"
STORAGE_HOSTS = {"cretas-media-a.oss-cn-shanghai.aliyuncs.com", "cretas-media.oss-cn-shanghai.aliyuncs.com"}
ETL_TRIGGER = "/api/smartbi/factory/etl/trigger"
WRITES = {
    "POST": re.compile("|".join((
        r"/sales/orders", rf"/sales/orders/{ID_PART}/confirm", r"/purchase/orders",
        rf"/purchase/orders/{ID_PART}/submit", r"/warehouse/receiving/receipts",
        rf"/warehouse/receiving/receipts/{ID_PART}/confirm", r"/attachments(?:/upload-url)?",
        r"/production-plans/batch-from-so", rf"/production-plans/{ID_PART}/(?:create-batch|settle|warehouse-receipt)",
        rf"/production-plans/{ID_PART}/cancel\?reason=LSMDEMO-(?:pilot|history)-duplicate",
        rf"/production-plans/{ID_PART}/process-sheet/row/submit", r"/material-requisitions/generate",
        rf"/processing/batches/{ID_PART}/quality-inspections", r"/sales/deliveries",
        rf"/sales/deliveries/{ID_PART}/(?:shipments|signature)", rf"/sales-deliveries/items/{ID_PART}/batch-allocations",
        rf"/warehouse/deliveries/{ID_PART}/confirm", rf"/finance/vouchers/{ID_PART}/post", r"/equipment-alerts",
    ))),
    "PUT": re.compile(rf"/material-requisitions/{ID_PART}/(?:start-picking|confirm-picking|transfer|receive)"),
}


class LoginUnavailable(RuntimeError):
    pass


class DataProblem(RuntimeError):
    pass


class ScopeChanged(DataProblem):
    pass


def require(condition, reason):
    if not condition:
        raise DataProblem(reason)


def check_request_scope(requests):
    if any(row["target"] != FACTORY for row in requests):
        raise ScopeChanged("Business write request targeted a route outside LSMDEMO")


class DailyTransport(EXPAND["ScopedHttp"]):
    def __init__(self, owner):
        super().__init__(ORIGIN, build_opener(ProxyHandler({}), PILOT["PREFLIGHT"]["NoRedirects"]()))
        self.owner = owner

    def open(self, request, timeout):
        method = request.get_method()
        url = urlsplit(request.full_url)
        if method not in {"GET", "HEAD", "OPTIONS"}:
            if url.netloc != self.origin:
                self.owner.assert_write_day()
            if not (method == "POST" and url.scheme == "https" and url.netloc == self.origin
                    and url.path == AUTH + "/unified-login" and not url.query):
                event = {"method": method, "target": self.write_target(method, url, request.data)}
                self.owner.write_requests.append(event)
                check_request_scope((event,))
        return super().open(request, timeout)

    def write_target(self, method, url, data):
        # Capture destination only. Auth headers, signed URLs and payloads never go in the request log.
        if url.scheme != "https" or url.fragment or any(part in url.path for part in ("..", "\\", "%")):
            return "unknown"
        if url.netloc == self.origin:
            mobile = re.fullmatch(rf"/api/mobile/({ID_PART})/.+", url.path)
            if mobile:
                return mobile[1]
            if method == "POST" and url.path == ETL_TRIGGER and not url.query:
                try:
                    target = json.loads(data).get("factoryId")
                except (ValueError, TypeError, AttributeError):
                    return "unknown"
                if isinstance(target, str) and re.fullmatch(ID_PART, target):
                    return target
        if method == "PUT" and url.netloc in STORAGE_HOSTS:
            # Product-signed receipt keys can place date folders and a generated prefix before the file name.
            storage = re.fullmatch(rf"/({ID_PART})/attachments/record/PURCHASE_RECEIPT/[0-9a-f]{{64}}/"
                                   r"(?:[0-9]{4}/[0-9]{2}/[0-9]{2}/[0-9a-f]{16}_)?[^/]+", url.path)
            if storage:
                return storage[1]
        return "unknown"


class DailyChain(EXPAND["Expansion"]):
    def __init__(self, directory, day, ordinal, db, clock, master, *, execute=True, write_requests=None):
        self.directory = directory
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        self.master = master
        self.business_date = day.isoformat()
        self.day = day
        self.ordinal = ordinal
        self.key = f"LSM-{day:%Y%m%d}-{ordinal:02d}"
        self.execute = execute
        self.db = db
        self.query = db.rows
        self.started = int(clock["started"])
        self.write_requests = write_requests if write_requests is not None else []
        self.session = DailyTransport(self)
        self.bearer = None
        self.manifest = directory / "p2-created-ids.json"
        state = {"factory_id": FACTORY, "key": self.key, "started": self.started, "ids": [], "chains": {}}
        self.state = json.loads(self.manifest.read_text(encoding="utf-8")) if self.manifest.exists() else state
        require(self.state["factory_id"] == FACTORY and self.state["key"] == self.key, "Daily checkpoint scope mismatch")
        self.started = self.state["started"]
        self.chain = self.state["chains"].setdefault(self.key, {})

    def log(self, kind, **values):
        # Keep the fields consumed by the P2R3 collision recovery. The daily
        # ledger separately records counts, source IDs and reconciliation.
        fields = ("step", "method", "path", "fingerprint", "status", "message", "factory_id", "user_id", "role")
        if kind == "authenticated_factory_user":
            self.actor = int(values["user_id"])
        super().log(kind, **{key: values[key] for key in fields if key in values})

    def request(self, method, path, body=None):
        login = method == "POST" and path == AUTH + "/unified-login"
        me = method == "GET" and path == AUTH + "/me"
        business = path.startswith(TENANT + "/")
        require(login or self.bearer and (me or business), "Request lacks LSMDEMO scope or a login")
        require(".." not in path and "\\" not in path and "%" not in path, "Unsafe API path")
        headers = {"Accept": "application/json"}
        if self.bearer and not login:
            headers["Authorization"] = "Bearer " + self.bearer
        if method != "GET" and business:
            self.assert_write_day()
            require(method in WRITES and WRITES[method].fullmatch(path[len(TENANT):]), "Mutation outside the daily API allowlist")
        if body is not None:
            PILOT["sanity_check_tenant"](body)
            headers["Content-Type"] = "application/json"
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        req = Request(ORIGIN + path, method=method, headers=headers, data=payload)
        try:
            with self.session.open(req, timeout=30) as response:
                status, result = response.status, json.load(response)
        except HTTPError as error:
            with error:
                status = error.code
                try:
                    result = json.load(error)
                except (ValueError, OSError):
                    result = {}
        require(isinstance(result, dict), "API did not return its expected envelope")
        if status != 200 or result.get("success") is not True:
            message = result.get("message")
            self.log("http_rejected", method=method, path=path, status=status,
                     message=message if isinstance(message, str) and message in SAFE_REJECTIONS else None)
            raise RuntimeError(f"{method} {path} returned {status} / API_ERROR")
        return result.get("data")

    def login(self, username=PILOT["USER"], role="factory_super_admin", password_var="LSMDEMO_PREFLIGHT_PASSWORD"):
        try:
            super().login(username, role, password_var)
        except Exception:
            self.bearer = None
            raise LoginUnavailable("live login or LSMDEMO factory-user proof failed") from None

    def assert_write_day(self):
        now = datetime.now(ZoneInfo("Asia/Shanghai"))
        require(self.execute and FIRST_BUSINESS_DAY <= self.day == now.date() and now.time() < time(23, 56),
                "Same-day mutation window expired")

    def smartbi(self, trigger=False):
        if trigger:
            self.assert_write_day()
        return super().smartbi(trigger)

    def preflight(self):
        keys = PILOT["MASTER_VARS"]
        rows = self.query((PARENT / "p2r2-pilot-preflight.sql").read_text(encoding="utf-8"),
                          {key: self.master[value] for key, value in keys.items()})
        if not rows:
            raise reads.EmptySample("Pinned-master preflight returned zero rows")
        observed = {row["type"]: row["id"] for row in rows if row["kind"] == "master"}
        expected = {key: self.master[value] for key, value in keys.items() if key not in {"workflow", "supplier"}}
        require(all(observed.get(key) == ident for key, ident in expected.items()),
                "Pinned master ID no longer belongs to the active LSMDEMO tenant")
        boms = [row for row in rows if row["kind"] == "bom"]
        require(len(boms) == 1, "Expected one current BOM for the LSMDEMO SKU")
        self.bom = boms[0]
        recipe = self.bom["recipe"]
        require((recipe["status"], recipe["unit"], recipe["net_content"], recipe["net_unit"])
                == ("ACTIVE", "盒", 250, "g") and recipe["workflow_revision_id"],
                "BOM no longer matches the verified profile")
        revisions = reads.active_workflow(self.db, self.master["productId"], recipe["workflow_revision_id"])
        require(len(revisions) == 1 and revisions[0]["id"] == recipe["workflow_revision_id"]
                and revisions[0]["status"] == "PUBLISHED" and revisions[0]["complete"]
                and revisions[0]["process_count"] == 6,
                "Published six-step workflow unavailable for the current BOM")
        self.workflow = revisions[0]
        self.materials = {row["id"]: row for row in rows if row["kind"] == "material"}
        relations = defaultdict(set)
        for row in rows:
            if row["kind"] == "supplier_relation" and row["active"]:
                relations[row["supplier_id"]].add(row["material_id"])
        self.supplier_ids = {ident for ident, materials in relations.items() if materials >= self.materials.keys()}
        require(self.supplier_ids, "No active LSMDEMO supplier covers the verified BOM")
        preferred = self.master["supplierId"]
        if self.ordinal:
            require(preferred in self.supplier_ids, "Selected LSMDEMO supplier no longer covers the verified BOM")
        self.supplier = preferred if preferred in self.supplier_ids else min(self.supplier_ids)
        self.workflows = [row["workflow"] for row in rows if row["kind"] == "approval"
                          and row["workflow"]["enabled"] and row["workflow"]["publish_status"] == "published"]
        require(not any(row["kind"] == "trigger_chain" and row["chain"]["enabled"] for row in rows), "An enabled trigger chain is in scope")
        require(not any(w["decision_type"] in {"PURCHASE_ORDER", "PURCHASE_ORDER_APPROVAL"} for w in self.workflows),
                "Purchase approval route changed")
        self.warehouse, = [row for row in rows if row["kind"] == "warehouse" and row["code"] == "WH-FG"]

    def period_open(self):
        period = self.get(f"/finance/accounting-periods/status?year={self.day.year}&month={self.day.month}")
        require((period["status"], period["factoryId"], period["year"], period["month"])
                == ("OPEN", FACTORY, self.day.year, self.day.month), "The current accounting period must already be open")

    def supplier_inputs(self):
        _, price, purchases = self.make_input()
        return price, purchases

    def plan_and_batch(self, sale, packs):
        plan, batch, config = super().plan_and_batch(sale, packs)
        require((plan.get("selectedWorkflowId"), plan.get("selectedWorkflowVersion"))
                == (self.workflow["workflow_id"], self.workflow["version"]),
                "Plan did not pin the verified workflow")
        processes = config.get("processes", [])
        require(config.get("productTypeId") == self.master["productId"]
                and sorted(row["processOrder"] for row in processes) == list(range(1, 7)),
                "Batch workflow does not match the six-step LSMDEMO SKU")
        require(all(row.get("processName") and "演示·" not in row["processName"] for row in processes),
                "Batch workflow contains a missing or stale process name")
        return plan, batch, config

    def mutation(self, step, path, body, **options):
        entry = self.chain.get(step)
        if step == "process-6" and not entry:
            self.snapshot_packaging(self.workshop)
        if entry and entry["status"] == "pending":
            if step in {"sales-order", "purchase-order"}:
                return self.recover_order(step, path, body, entry, options)
            if step.startswith("post-") and re.fullmatch(rf"/finance/vouchers/{ID_PART}/post", path):
                return self.recover_posted_voucher(path, body, entry)
        return super().mutation(step, path, body, **options)

    def recover_posted_voucher(self, path, body, entry):
        require(body == {} and entry["fingerprint"] == EXPAND["request_fingerprint"](path, body),
                "Pending voucher payload changed")
        live = self.get(path.removesuffix("/post"))
        require(live["id"] == path.split("/")[-2] and live["status"] == "POSTED" and live["voucherDate"] == self.business_date,
                "Pending voucher is not the exact posted daily voucher. Do not replay.")
        entry.update(status="confirmed", result=live)
        save(self.manifest, self.state)
        self.log("pending_voucher_recovered", path=path, status="confirmed")
        return live

    def recover_order(self, step, path, body, entry, options):
        require(entry["fingerprint"] == EXPAND["request_fingerprint"](path, body), "Pending order payload changed")
        kind = "sale" if step == "sales-order" else "purchase"
        candidates = [row["id"] for row in key_owners(self.db, self.key)
                      if row["entity"] == kind and row["key"] == self.key]
        require(len(candidates) == 1 and entry.get("returned_id", candidates[0]) == candidates[0],
                "Pending order has no unique matching server ID. Do not replay.")
        ident = candidates[0]
        live = self.get(options["readback"].format(id=ident))
        header = ("customerId", "requiredDeliveryDate", "processingMode", "materialSupplyMode") if kind == "sale" else (
            "supplierId", "expectedDeliveryDate", "purchaseType", "salesOrderId")
        require(live["id"] == ident and live["factoryId"] == FACTORY and live["createdBy"] == self.actor
                and live["remark"] == self.key and live["orderDate"] == self.business_date
                and datetime.fromisoformat(live["createdAt"]).timestamp() >= self.started
                and all(live[field] == body[field] for field in header), "Pending order header differs from the exact request")
        fields = (("productTypeId", "sourceWarehouseCode") if kind == "sale" else
                  ("materialTypeId", "supplierMaterialId", "purchasePackagingSpecId")) + ("unit",)

        def lines(document):
            return sorted((tuple(str(row.get(field) or "") for field in fields),
                           tuple(Decimal(str(row[field])) for field in ("quantity", "unitPrice", "taxRate")))
                          for row in document["items"])

        require(lines(live) == lines(body), "Pending order lines differ from the exact request")
        entry.update(status="confirmed", returned_id=ident, result=live)
        self.record_ids(options["entity"], [ident])
        self.log("pending_order_recovered", step=step, path=path, status="confirmed")
        return live

    def reconcile_report_sources(self, report, plan, workshop):
        return report

    def snapshot_packaging(self, workshop):
        packaging = workshop[self.master["packagingId"]]
        lot = self.get(f"/material-batches/{packaging['id']}")
        require(lot["id"] == packaging["id"] and lot["factoryId"] == FACTORY
                and lot["materialTypeId"] == self.master["packagingId"], "Wrong packaging lot readback")
        lots = reads.packaging_lots(self.db, self.master["packagingId"], lot["warehouseId"], packaging["id"])
        require(packaging["id"] in lots and lots[packaging["id"]]["unit"] == packaging["unit"],
                "Missing issued packaging source snapshot")
        save(self.directory / "packaging-before.json",
             json.loads(json.dumps({"warehouse": lot["warehouseId"], "new_lot": packaging["id"],
                                    "unit": packaging["unit"], "lots": lots}, default=str)))

    def verify_report_allocations(self, report, plan, workshop, order, finished):
        if not finished:
            return super().verify_report_allocations(report, plan, workshop, order, finished)
        snapshot = json.loads((self.directory / "packaging-before.json").read_text(encoding="utf-8"))
        packaging = workshop[self.master["packagingId"]]
        allocated = defaultdict(Decimal)
        for row in report.get("inputAllocations") or []:
            lot = snapshot["lots"].get(row["materialBatchId"])
            qty = Decimal(str(row["quantity"]))
            require(lot and row["sourceType"] == "PACKAGING" and row["materialTypeId"] == self.master["packagingId"]
                    and lot["unit"] == packaging["unit"] and lot["inbound"] <= self.business_date and qty > 0,
                    "Unexpected packaging allocation or source lot")
            allocated[lot["id"]] += qty
        actual = packaging_totals(reads.packaging_consumption(self.db, plan["id"], report["batchId"]))
        require(actual == allocated and sum(allocated.values()) == Decimal(str(packaging["qty"])),
                "Packaging allocation readback does not conserve the planned requirement")

    def verify_packaging_stock(self, plan_id, demand, consumed, prior=None):
        snapshot = json.loads((self.directory / "packaging-before.json").read_text(encoding="utf-8"))
        batch = self.chain["process-6"]["result"]["batchId"]
        actual = packaging_totals(reads.packaging_consumption(self.db, plan_id, batch), settled=True)
        require(actual == consumed and sum(actual.values()) == demand,
                "Settled packaging allocation differs from the daily demand or chain consumption")
        ids = set(actual) | {snapshot["new_lot"]}
        require(ids <= snapshot["lots"].keys(), "Settled packaging source lacks a baseline")
        live = reads.packaging_lots(self.db, self.master["packagingId"], snapshot["warehouse"], snapshot["new_lot"],
                                    "_".join(sorted(ids)))
        return reconcile_packaging_stock(snapshot, live, actual, ids, prior=prior)

    def chain_ids(self):
        steps = {"sale": "sales-order", "purchase": "purchase-order", "receipt": "receipt",
                 "parent": "delivery", "child": "shipment", "plan": "plan"}
        params = {key: self.chain[step]["returned_id"] for key, step in steps.items()}
        finished = self.chain["warehouse-in"]["result"]
        return dict(params, settlement=finished["settlementId"], finished=finished["finishedGoodsBatchId"],
                    quality=self.chain["quality-inspection"]["result"]["inspection"]["id"], started=self.started)

    def verify_chain(self, packs, issue, purchased, *, posted, prior=None):
        rows = self.read_chain("posted" if posted else "before-post")
        ids = self.chain_ids()
        vouchers, issued, balances = verify_balances(rows, ids, self.business_date, Decimal(packs),
                                                     self.master["materialId"], self.master["packagingId"])
        packaging_id = self.master["packagingId"]
        verify_issued_lots([row for row in rows if row.get("material_id") != packaging_id], self.business_date)
        by_kind = {kind: [row for row in rows if row["kind"] == kind] for kind in {row["kind"] for row in rows}}
        dates = {"plan": "batch_date", "receipt": "date", "sale": "order_date", "quality": "inspection_date",
                 "process_sheet_row": "business_date", "finished": "production_date", "report": "report_date",
                 "ar_ap": "transaction_date", "raw_lot": "inbound_date", "workshop_lot": "inbound_date"}
        require(all(by_kind.get(kind) and all(row[field] == self.business_date for row in by_kind[kind])
                    for kind, field in dates.items()), "Source business date differs from the daily plan")
        require(len(by_kind["process_sheet_row"]) == len(by_kind["report"]) == 6, "Missing the six production reports")
        require(by_kind["quality"][0]["result"] == "PASS", "Finished quality lot did not pass")
        require(all(datetime.fromisoformat(row["start_time"]).date() == self.day for row in by_kind["batch"]),
                "Production batch timestamp falls outside the daily plan")
        require(issued.keys() <= issue.keys() and all(quantity == issue[ident] for ident, quantity in issued.items()),
                "Workshop material quantity differs from plan")
        raw_lots = {row["material_id"]: row for row in by_kind["raw_lot"]}
        require(len(raw_lots) == len(by_kind["raw_lot"]) and raw_lots.keys() == purchased.keys(), "Wrong receipt lot set")
        require(all(row["received"] == purchased[ident] and row["used"] == issued.get(ident, 0) and row["reserved"] == 0
                    for ident, row in raw_lots.items()), "New receipt stock does not conserve")
        require(all(row["reserved"] == 0 for row in by_kind["workshop_lot"]), "Workshop issuance left reserved inventory")
        packaging = defaultdict(Decimal)
        for row in by_kind["consumption"]:
            if row["material_id"] == packaging_id:
                packaging[row["batch_id"]] += Decimal(row["quantity"])
        source_lots = self.verify_packaging_stock(ids["plan"], issue[packaging_id], packaging, prior)
        require(not by_kind["side_effects"][0]["notifications_by_channel"], "Unexpected Cretas notification")
        if posted:
            require(all(row["status"] == "POSTED" for row in vouchers), "Finance vouchers were not posted")
        batch = self.chain["batch"]["returned_id"]
        return {"key": self.key, "batch": batch, "packs": packs, "ar": str(balances["AR_INVOICE"]["amount"]),
                "ap": str(balances["AP_INVOICE"]["amount"]), "ids": ids,
                "counts": {kind: len(items) for kind, items in by_kind.items()}, "vouchers": vouchers,
                "packaging_sources": source_lots}

    def execute_plan(self, plan, catalog, mapping):
        self.preflight()
        # Validate both actors before the first business mutation.
        self.login("lsmdemo_quality_insp", "quality_inspector", "LSMDEMO_QUALITY_PASSWORD")
        self.login()
        self.period_open()
        packs = plan["planned_boxes"]
        price, purchases = self.supplier_inputs()
        require(price * packs < 5000, "Sales approval threshold would be exceeded")
        material_ids = mapping["material"]
        issue = {material_ids[name]: qty for name, qty in demand_for(packs, catalog).items()}
        ordered = {material_ids[item["material"]]: Decimal(str(item["quantity"])) for item in plan["purchases"]}
        for item in purchases:
            item["quantity"] = float(ordered[item["materialTypeId"]])
        defects = plan["quality"]["rejected_boxes"]
        complete = self.directory / "reconciled.json"
        if complete.exists():
            checkpoint = json.loads(complete.read_text(encoding="utf-8"))
            require(checkpoint["key"] == self.key and checkpoint["packs"] == packs
                    and checkpoint["batch"] == self.chain["batch"]["returned_id"]
                    and checkpoint["ids"] == self.chain_ids(), "Reconciled chain checkpoint identity changed")
            result = self.verify_chain(packs, issue, ordered, posted=True, prior=checkpoint["packaging_sources"])
        else:
            self.purchase_contract(purchases)
            sale, _, receipt = self.sales_and_purchase(packs, price, purchases)
            production, _, workflow = self.plan_and_batch(sale, packs)
            _, workshop = self.get_requisition(production, receipt, purchases, {key: float(value) for key, value in issue.items()})
            self.workshop = workshop
            output = self.report_processes(production, workflow, workshop, packs)
            received, form = self.finish_production(production, output, packs, defects)
            self.inspect_quality(form)
            self.ship_goods(sale, received, packs, price)
            self.reconcile_automatic_plan()
            for voucher in self.verify_chain(packs, issue, ordered, posted=False)["vouchers"]:
                path = f"/finance/vouchers/{voucher['id']}"
                self.mutation(f"post-{voucher['source_type']}", path + "/post", {})
            result = self.verify_chain(packs, issue, ordered, posted=True)
        raw_to_net = Decimal(packs) * 25 / issue[self.master["materialId"]]
        require(raw_to_net == plan["yield_pct"], "Read-back raw-to-net yield differs from the validated plan")
        output_id = self.chain["process-6"]["result"]["batchId"]
        result.update(raw_to_net_yield_pct=str(raw_to_net), rejected_boxes=defects,
                      good_box_yield_pct=self.verify_yield(output_id, packs, defects))
        result = json.loads(json.dumps(result, default=str))
        if not complete.exists():
            save(complete, result)
        return result


def packaging_totals(rows, *, settled=False):
    totals = defaultdict(Decimal)
    for row in rows:
        qty = Decimal(str(row["quantity"]))
        require(qty > 0 and (not settled or row["settled"]), "Packaging allocation was not fully settled")
        totals[row["lot"]] += qty
    return totals


def reconcile_packaging_stock(snapshot, live, actual, ids, *, prior=None):
    require(live.keys() == ids, "Missing exact source lot stock readback")
    established = {row["id"]: row for row in prior} if prior is not None else None
    if established is not None:
        require(established.keys() == ids, "Settled packaging source IDs changed since reconciliation")
    evidence = []
    for ident in sorted(ids):
        before, after = snapshot["lots"][ident], live[ident]
        received, used, reserved = (Decimal(str(after[field])) for field in ("received", "used", "reserved"))
        consumed = actual.get(ident, Decimal(0))
        available = received - used - reserved
        require(before["unit"] == after["unit"] == snapshot["unit"] and available >= 0
                and received == Decimal(str(before["received"])) and reserved == Decimal(str(before["reserved"])),
                "Packaging source lot stock does not conserve")
        source = {"id": ident, "newly_issued": ident == snapshot["new_lot"], "consumed": str(consumed),
                  "available": str(available), "unit": after["unit"]}
        if established is None:
            require(used - Decimal(str(before["used"])) == consumed, "Packaging source lot stock does not conserve")
        else:
            previous = established[ident]
            require(Decimal(previous["consumed"]) == consumed and available <= Decimal(previous["available"]),
                    "Settled packaging source changed or its spent quantity was restored")
            source["available_at_reconciliation"] = previous["available"]
        evidence.append(source)
    return evidence


GATEWAY_CLOCK_CHECK = r"""
import os, time
from datetime import datetime, timedelta

args = b" ".join([cmdline.replace(b"\0", b" "),
                  *(env.get(key, b"") for key in (b"JAVA_TOOL_OPTIONS", b"JDK_JAVA_OPTIONS", b"_JAVA_OPTIONS"))])
overrides = set(re.findall(rb"-Duser\.timezone=([A-Za-z0-9_+/-]+)(?=\s|$)", args))
if len(overrides) > 1 or (b"user.timezone" in args and not overrides):
    raise SystemExit("Unverifiable application time zone")
configured = next(iter(overrides), env.get(b"TZ", b"")).decode("ascii").lstrip(":")
if not configured:
    configured = str(Path("/etc/localtime").resolve()).split("/zoneinfo/")[1]
if not re.fullmatch(r"[A-Za-z0-9_+-]+(?:/[A-Za-z0-9_+-]+)*", configured):
    raise SystemExit("Unrecognized application time zone")
if not (Path("/usr/share/zoneinfo") / configured).is_file():
    raise SystemExit("Unknown application time zone")
os.environ["TZ"] = configured
time.tzset()
local = datetime.now().astimezone()
if local.utcoffset() != timedelta(hours=8):
    raise SystemExit("Application clock differs from Shanghai")
print(json.dumps({"app_business_date": local.date().isoformat(), "app_timezone": configured}))
"""


def gateway_script():
    """The 47-side check: live notification gateway policy plus the application's business date."""
    return PILOT["GATEWAY_CHECK"] + GATEWAY_CLOCK_CHECK


def parse_gateway(returncode, stdout):
    require(returncode == 0, "Cannot establish notification policy or application business date")
    gateway, clock = map(json.loads, stdout.splitlines())
    require(gateway["gateway_logging"] is True,
            "Live notification gateway is unknown or may emit external messages")
    return clock


def verify_gateway(host, *, ssh="ssh"):
    """Stand-alone check over a fresh SSH login. The relay does not use this: see relay.GATEWAY_BRANCH."""
    command = [ssh, "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ConnectTimeout=120",
               host, shlex.join(("python3", "-"))]
    result = subprocess.run(command, input=gateway_script().encode(), capture_output=True, timeout=180,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    return parse_gateway(result.returncode, result.stdout.decode("utf-8"))
