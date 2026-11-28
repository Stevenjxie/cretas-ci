"""Run the first LSMDEMO historical chain through the production business APIs."""

import argparse
import hashlib
import json
import os
import re
import runpy
import shlex
import subprocess
from datetime import date, datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path
from urllib.error import HTTPError
from urllib.parse import urlsplit, urlunsplit
from urllib.request import Request, build_opener

from preview import read_master
from p2r2_dates import build_changes, render_transaction, verify_balances, verify_issued_lots


HERE = Path(__file__).resolve().parent
PREFLIGHT = runpy.run_path(str(HERE / "p2-preflight.py"))
FACTORY, USER, ORIGIN, TENANT = (PREFLIGHT[name] for name in ("FACTORY", "USER", "ORIGIN", "TENANT"))
PILOT_DAY = date(2026, 6, 2)
ID = re.compile(r"[\w-]+", re.ASCII)
DB_HOST = "root@47.100.235.168"
MASTER_VARS = {
    "supplier": "supplierId", "customer": "customerId", "product": "productId", "raw": "materialId",
    "packaging": "packagingId", "warehouse": "rawWarehouseId", "workflow": "workflowRevisionId",
}
GATEWAY_CHECK = r'''
import json, re, subprocess
from pathlib import Path

upstream = Path("/www/server/panel/vhost/nginx/_upstream_cretas.conf").read_text()
ports = re.findall(r"^\s*server 127\.0\.0\.1:(10010|10020);", upstream, re.M)
if len(ports) != 1:
    raise SystemExit("Expected one application upstream")
unit = {"10010": "cretas-backend", "10020": "cretas-backend-green"}[ports[0]]
pid = subprocess.check_output(["systemctl", "show", "-p", "MainPID", "--value", unit]).decode("ascii").strip()
process = Path(f"/proc/{pid}")
env = dict(item.split(b"=", 1) for item in (process / "environ").read_bytes().split(b"\0") if b"=" in item)
cmdline = (process / "cmdline").read_bytes()
override = b"notification.gateway" in cmdline or any(
    b"notification.gateway" in env.get(key, b"") or b"NOTIFICATION_GATEWAY" in env.get(key, b"")
    for key in (b"SPRING_APPLICATION_JSON", b"JAVA_TOOL_OPTIONS", b"JDK_JAVA_OPTIONS"))
print(json.dumps({"pid": int(pid), "unit": unit, "gateway_logging":
    env.get(b"NOTIFICATION_GATEWAY", b"logging") == b"logging" and not override}))
'''


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def atomically_write(path, data):
    pending = path.with_suffix(path.suffix + ".tmp")
    with pending.open("w", encoding="utf-8") as handle:
        json.dump(data, handle, indent=2, ensure_ascii=False)
        handle.write("\n")
        handle.flush()
        os.fsync(handle.fileno())
    pending.replace(path)


def sql_rows(sql, variables=None):
    remote = ["sudo", "-u", "postgres", "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1",
              "-d", "cretas_prod_db", "-f", "-"]
    for key, value in (variables or {}).items():
        require(ID.fullmatch(key) and ID.fullmatch(str(value)), "Unsafe SQL variable")
        remote.extend(("-v", f"{key}={value}"))
    options = ["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", DB_HOST, shlex.join(remote)]
    result = subprocess.run(options, input=sql.encode("utf-8"), capture_output=True, timeout=35)
    require(result.returncode == 0, result.stderr.decode("utf-8", errors="replace"))
    return [json.loads(line, parse_float=Decimal) for line in result.stdout.decode("utf-8").splitlines() if line]


def gateway_check():
    result = subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", DB_HOST, "python3 -"],
                            input=GATEWAY_CHECK.encode("utf-8"), capture_output=True, timeout=20)
    require(result.returncode == 0, "Cannot establish live notification gateway: "
            + result.stderr.decode("utf-8", errors="replace").strip())
    evidence = json.loads(result.stdout)
    require(evidence.get("gateway_logging") is True, "External SMS gateway may be enabled")
    return evidence


def sanity_check_tenant(data):
    if isinstance(data, list):
        for member in data:
            sanity_check_tenant(member)
    elif isinstance(data, dict):
        require(all(data.get(field) in (None, FACTORY) for field in ("factoryId", "factory_id")),
                "Cross-factory response or request")
        for member in data.values():
            sanity_check_tenant(member)


def demo_receipt_pdf(key, business_date, purchase_number, receipt_number):
    lines = ["LSMDEMO - SIMULATED MATERIAL RECEIPT", "Demonstration document only",
             f"Batch reference: {key}", f"Business date: {business_date}",
             f"Purchase order: {purchase_number}", f"Warehouse receipt: {receipt_number}"]
    stream = "BT /F1 14 Tf 60 740 Td 26 TL " + " T* ".join(f"({line}) Tj" for line in lines) + " ET"
    objects = ["<< /Type /Catalog /Pages 2 0 R >>",
               "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
               "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
               "/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
               "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
               f"<< /Length {len(stream)} >>\nstream\n{stream}\nendstream"]
    pdf = b"%PDF-1.4\n"
    offsets = []
    for number, object_text in enumerate(objects, 1):
        offsets.append(len(pdf))
        pdf += f"{number} 0 obj\n{object_text}\nendobj\n".encode("ascii")
    location = len(pdf)
    pdf += f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode("ascii")
    pdf += b"".join(f"{offset:010d} 00000 n \n".encode("ascii") for offset in offsets)
    return pdf + f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R >>\nstartxref\n{location}\n%%EOF\n".encode("ascii")


class Pilot:
    def __init__(self, directory, pilot_day, lot, execute):
        self.directory = directory
        self.business_date = pilot_day.isoformat()
        self.key = f"LSM-{pilot_day:%Y%m%d}-{lot:02d}"
        self.execute = execute
        self.manifest = directory / "p2-created-ids.json"
        self.state = json.loads(self.manifest.read_text(encoding="utf-8-sig"))
        require(self.state["factory_id"] == FACTORY and isinstance(self.state["ids"], list), "Invalid ID ledger")
        self.chain = self.state.setdefault("chains", {}).setdefault(self.key, {})
        if execute:
            require(not self.state.get("hard_stop"), "The pilot has an unresolved historical inventory stop")
        self.master = read_master(directory / "master-sample.json")
        self.session = build_opener(PREFLIGHT["NoRedirects"]())
        self.bearer = None
        self.query = sql_rows

    def log(self, kind, **values):
        event = {"kind": kind, "key": self.key, "at": datetime.now(timezone.utc).isoformat(), **values}
        with (self.directory / "p2r2-execution.jsonl").open("a", encoding="utf-8") as handle:
            handle.write(json.dumps(event, ensure_ascii=False, default=str) + "\n")
        print(json.dumps(event, ensure_ascii=True, default=str), flush=True)

    def record_ids(self, entity, ids):
        for value in ids:
            require(ID.fullmatch(str(value)), f"Invalid {entity} identifier")
            record = {"key": self.key, "type": entity, "id": value}
            if record not in self.state["ids"]:
                self.state["ids"].append(record)
        atomically_write(self.manifest, self.state)

    def request(self, method, path, body=None):
        require(path.startswith(TENANT + "/") or path in {
            "/api/mobile/auth/unified-login", "/api/mobile/auth/me"}, "Out-of-scope HTTP path")
        require(".." not in path and "\\" not in path, "Unsafe HTTP path")
        headers = {"Accept": "application/json"}
        if self.bearer:
            headers["Authorization"] = "Bearer " + self.bearer
        data = None
        if body is not None:
            sanity_check_tenant(body)
            headers["Content-Type"] = "application/json"
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = Request(ORIGIN + path, data=data, headers=headers, method=method)
        try:
            with self.session.open(req, timeout=30) as response:
                status, result = response.status, json.load(response)
        except HTTPError as error:
            status = error.code
            try:
                result = json.load(error)
            except (UnicodeError, ValueError):
                result = {}
        require(isinstance(result, dict), f"Unexpected response at {path}")
        if status != 200 or not result.get("success"):
            self.log("http_rejected", method=method, path=path, status=status,
                     code=result.get("code"), message=result.get("message"), hint=result.get("hint"))
            raise RuntimeError(f"{method} {path} returned {status} / {result.get('code')}")
        return result.get("data")

    def login(self, username=USER, role="factory_super_admin", password_var="LSMDEMO_PREFLIGHT_PASSWORD"):
        self.bearer = None
        login = self.request("POST", "/api/mobile/auth/unified-login", {
            "username": username, "password": os.environ[password_var],
        })
        require((login["username"], login["factoryId"], login["role"]) ==
                (username, FACTORY, role), "Unexpected login identity")
        require(login.get("actorType") in (None, "FACTORY_USER"), "Unexpected actor type")
        self.bearer = login["accessToken"]
        actor = self.request("GET", "/api/mobile/auth/me")
        require((actor["username"], actor["factoryId"], actor["id"], actor["roleCode"]) ==
                (username, FACTORY, login["userId"], role), "Tenant member check failed")
        self.log("authenticated_factory_user", factory_id=FACTORY, user_id=actor["id"], role=actor["roleCode"])

    def get(self, path):
        result = self.request("GET", TENANT + path)
        sanity_check_tenant(result)
        return result

    def mutation(self, step, path, body, *, method="POST", entity=None, readback=None, singleton=False):
        require(self.execute and self.bearer, "Mutation needs explicit execution and tenant login")
        fingerprint = hashlib.sha256(json.dumps([method, path, body], sort_keys=True).encode("utf-8")).hexdigest()
        if step in self.chain:
            entry = self.chain[step]
            require(entry["fingerprint"] == fingerprint, f"Input changed for {self.key}/{step}")
            require(entry["status"] == "confirmed", f"Pending write {self.key}/{step}. Reconcile with the server first.")
            return entry["result"]
        entry = {"method": method, "path": path, "fingerprint": fingerprint, "status": "pending"}
        self.chain[step] = entry
        atomically_write(self.manifest, self.state)
        self.log("mutation_intent", step=step, method=method, path=path, fingerprint=fingerprint)
        result = self.request(method, TENANT + path, body)
        sanity_check_tenant(result)
        if singleton:
            require(isinstance(result, list) and len(result) == 1, f"Expected one created record for {step}")
            result = result[0]
        if entity:
            require(isinstance(result, dict) and ID.fullmatch(str(result.get("id", ""))), f"No {entity} ID")
            row_id = result["id"]
            self.state["ids"].append({"key": self.key, "type": entity, "id": row_id})
            entry["returned_id"] = row_id
            atomically_write(self.manifest, self.state)
            if readback:
                evidence = self.get(readback.format(id=row_id))
                require(evidence["id"] == row_id, f"Readback ID mismatch for {step}")
                result = evidence
        entry.update(status="confirmed", result=result)
        atomically_write(self.manifest, self.state)
        self.log("mutation_confirmed", step=step, entity=entity, id=entry.get("returned_id"),
                 state=result.get("status") if isinstance(result, dict) else None)
        return result

    def preflight(self):
        rows = self.query((HERE / "p2r2-pilot-preflight.sql").read_text(encoding="utf-8"),
                        {key: self.master[value] for key, value in MASTER_VARS.items()})
        scoped_masters = {row["type"]: row["id"] for row in rows if row["kind"] == "master"}
        require(scoped_masters == {key: self.master[value] for key, value in MASTER_VARS.items()
                                   if key != "workflow"}, "Master data scope changed")
        revisions = [row for row in rows if row["kind"] == "workflow_revision"]
        require(len(revisions) == 1 and revisions[0]["status"] == "PUBLISHED" and revisions[0]["complete"]
                and revisions[0]["process_count"] == 6, "Published six-step workflow unavailable")
        boms = [row for row in rows if row["kind"] == "bom"]
        require(len(boms) == 1 and boms[0]["recipe"]["workflow_revision_id"] == self.master["workflowRevisionId"]
                and boms[0]["recipe"]["status"] == "ACTIVE" and boms[0]["recipe"]["unit"] == "盒"
                and boms[0]["recipe"]["net_unit"] == "g" and boms[0]["recipe"]["net_content"] == 250,
                "The purchase/report quantities require the published 250 g per pack BOM")
        self.materials = {row["id"]: row for row in rows if row["kind"] == "material"}
        self.bom = boms[0]
        self.purchase_count = next(row["count"] for row in rows if row["kind"] == "pilot_purchase_readback")
        suppliers = {row["supplier_id"] for row in rows if row["kind"] == "supplier_relation"
                     and row["supplier_name"].startswith("演示·") and row["active"]
                     and row["material_id"] == self.master["materialId"]}
        require(len(suppliers) == 1, "Expected a unique demo supplier with the active raw material")
        self.supplier = suppliers.pop()
        self.workflows = [row["workflow"] for row in rows if row["kind"] == "approval"
                          and row["workflow"]["enabled"] and row["workflow"]["publish_status"] == "published"]
        require(not any(w["decision_type"] in ("PURCHASE_ORDER", "PURCHASE_ORDER_APPROVAL")
                        for w in self.workflows), "Purchase OA requires a separately verified route")
        self.period = next(row for row in rows if row["kind"] == "period" and row["month"] == PILOT_DAY.month)
        self.warehouse = next(row for row in rows if row["kind"] == "warehouse" and row["code"] == "WH-FG")
        require(not any(row["kind"] == "trigger_chain" and row["chain"]["enabled"] for row in rows),
                "Enabled tenant trigger chains require review before any further business write")
        self.log("notification_gateway", **gateway_check())
        self.log("preflight", factory_id=FACTORY, masters=scoped_masters, bom=self.bom["recipe"],
                 material_count=len(self.materials), period=self.period)

    def make_input(self):
        require(self.materials.keys() >= {self.master["materialId"], self.master["packagingId"]},
                "Raw material or packaging scope missing")
        sales = [w for w in self.workflows if w["decision_type"] == "SALES_ORDER_APPROVAL"]
        require(len(sales) == 1 and any(e.get("condition") == "#amount > 5000"
                                        and e.get("target") == "approval_finance" for e in sales[0]["edges_json"]),
                "Published no-notification sales route changed")
        raw_kg = 25
        packs = 93
        unit_price = 29.80
        require(packs * unit_price < 5000, "Approval amount may enter notification route")
        raw, packaging = self.master["materialId"], self.master["packagingId"]
        quantities = {raw: raw_kg, packaging: packs}
        for node in self.bom["nodes"]:
            for binding in node["data"].get("materialBindings", []):
                material = binding["materialTypeId"]
                require(material in self.materials and material not in quantities and binding["unit"] == "kg",
                        "Unverified seasoning scope")
                quantities[material] = float(Decimal(raw_kg) * Decimal(binding["dosagePerKgG"]) / 1000)
        require(quantities.keys() == self.materials.keys(), "Unexpected input material set")
        purchase_items = []
        for key, quantity in quantities.items():
            material = self.materials[key]
            require(material["price"] > 0, "Purchase input has no positive master price")
            purchase_items.append({"materialTypeId": key, "quantity": quantity, "unit": material["unit"],
                                   "quantityUnit": material["unit"], "priceUnit": material["unit"],
                                   "unitPrice": float(material["price"]), "taxRate": 0})
        self.log("lot_input", date=self.business_date, packs=packs, sale_unit_price=unit_price,
                 fresh_kg=raw_kg, net_kg=packs / 4, purchase_items=purchase_items)
        return packs, unit_price, purchase_items

    def baseline(self):
        path = self.directory / "p2r2-pilot-before.json"
        if path.exists():
            return
        require(not any(item["status"] == "pending" for item in self.chain.values()) and not self.chain,
                "Cannot create a historical baseline after a write")
        query = (HERE / "p2-preflight.sql").read_text(encoding="utf-8")
        result = self.query(query)
        require(any(row.get("kind") == "snapshot" and row.get("read_only") == "on" for row in result),
                "Missing read-only baseline")
        atomically_write(path, json.loads(json.dumps(result, default=str)))

    def purchase_contract(self, purchase_items):
        path = f"/suppliers/{self.supplier}/materials"
        existing = self.get(path)
        by_material = {row["materialTypeId"]: row for row in existing}
        require(len(by_material) == len(existing), "Supplier relation readback is ambiguous")
        for line in purchase_items:
            material_id = line["materialTypeId"]
            relation = by_material.get(material_id)
            if relation is None:
                require(material_id not in (self.master["materialId"], self.master["packagingId"]),
                        "Previously verified supplier relationship disappeared")
                relation = self.mutation(f"supplier-relation-{material_id}", path, {
                    "materialTypeId": material_id, "purchaseUnit": line["unit"],
                    "defaultPurchasePrice": line["unitPrice"], "minOrderQuantity": 0.01,
                    "active": True, "currency": "CNY",
                }, entity="supplier_material")
                matches = [row for row in self.get(path) if row["id"] == relation["id"]]
                require(len(matches) == 1, "Supplier relation write did not read back")
                relation = matches[0]
            require(relation["supplierId"] == self.supplier and relation["materialTypeId"] == material_id
                    and relation["active"], "Supplier relation mismatch or disabled")
            require(relation["purchaseUnit"] == line["unit"], "Supplier relation uses a different purchase unit")
            line["supplierMaterialId"] = relation["id"]
            specs = [spec for spec in self.get(f"{path}/{relation['id']}/purchase-specs") if spec["active"]]
            if specs:
                base_specs = [spec for spec in specs if spec["purchasePackageUnit"] == line["unit"]
                              and spec["inventoryBaseUnit"] == line["unit"] and spec["factor"] == 1]
                require(len(base_specs) == 1, "No unique one-to-one base-unit packaging spec")
                line["purchasePackagingSpecId"] = base_specs[0]["id"]

    def reconcile_rejection(self, step, message, unchanged, evidence):
        entry = self.chain.get(step)
        if not entry or entry["status"] != "pending":
            return
        log_path = self.directory / "p2r2-execution.jsonl"
        events = [json.loads(line) for line in log_path.read_text(encoding="utf-8").splitlines()]
        index = max(i for i, event in enumerate(events) if event.get("fingerprint") == entry["fingerprint"]
                    and event.get("kind") == "mutation_intent")
        rejected = events[index + 1] if index + 1 < len(events) else {}
        require(self.key == "LSM-20260602-01" and unchanged
                and rejected.get("kind") == "http_rejected" and rejected.get("status") == 409
                and rejected.get("path") == TENANT + entry["path"] and rejected.get("message") == message,
                f"Write outcome for {step} needs reconciliation before retry")
        self.chain.pop(step)
        self.state.setdefault("resolved_rejections", []).append({**entry, "readback": evidence, "http_status": 409})
        atomically_write(self.manifest, self.state)
        self.log("mutation_rejected_reconciled", step=step, readback=evidence, status=409)

    def attach_receipt(self, purchase, receipt):
        receipt_id = receipt["id"]
        file_name = f"{self.key}-simulated-receipt.pdf"
        data = demo_receipt_pdf(self.key, self.business_date, purchase["orderNumber"], receipt["receiveNumber"])
        file_hash = hashlib.sha256(data).hexdigest()
        lookup = f"/attachments?entityType=PURCHASE_RECEIPT&entityId={receipt_id}"
        files = self.get(lookup)
        matches = [file for file in files if file.get("fileHash") == file_hash and file["entityId"] == receipt_id]
        if not matches:
            require(not files and "receipt-attachment" not in self.chain and "receipt-object" not in self.chain,
                    "Attachment state needs readback")
            metadata = {"entityType": "PURCHASE_RECEIPT", "entityId": receipt_id, "fileName": file_name,
                        "fileType": "application/pdf", "fileSize": len(data)}
            signed = self.request("POST", TENANT + "/attachments/upload-url", metadata)
            uploaded = urlsplit(signed["uploadUrl"])
            file_url = urlsplit(signed["fileUrl"])
            record_hash = hashlib.sha256(receipt_id.encode("utf-8")).hexdigest()
            prefix = f"/{FACTORY}/attachments/record/PURCHASE_RECEIPT/{record_hash}/"
            self.log("receipt_object_scope", upload_host=uploaded.hostname, file_host=file_url.hostname,
                     upload_scheme=uploaded.scheme, file_scheme=file_url.scheme,
                     matching_path=uploaded.path == file_url.path, exact_prefix=uploaded.path.startswith(prefix),
                     path=uploaded.path, has_upload_signature=bool(uploaded.query))
            require(uploaded.hostname in ("cretas-media-a.oss-cn-shanghai.aliyuncs.com",
                                          "cretas-media.oss-cn-shanghai.aliyuncs.com")
                    and uploaded.netloc == file_url.netloc == uploaded.hostname
                    and uploaded.path == file_url.path and uploaded.path.startswith(prefix)
                    and uploaded.path.endswith(file_name) and uploaded.query and not file_url.query
                    and uploaded.scheme in ("http", "https") and not uploaded.fragment and not file_url.fragment,
                    "Signed object is outside the exact receipt storage scope")
            tls_url = urlunsplit(uploaded._replace(scheme="https"))
            object_entry = {"status": "pending", "fingerprint": file_hash, "object_path": uploaded.path}
            self.chain["receipt-object"] = object_entry
            atomically_write(self.manifest, self.state)
            self.log("receipt_object_intent", object_path=uploaded.path, sha256=file_hash)
            try:
                req = Request(tls_url, data=data, headers=signed["requiredHeaders"], method="PUT")
                with self.session.open(req, timeout=25) as response:
                    require(response.status in (200, 201), "Unexpected object upload status")
                    object_entry.update(status="confirmed", result={"http_status": response.status})
                    atomically_write(self.manifest, self.state)
                    self.log("receipt_object_uploaded", object_path=uploaded.path, status=response.status)
            except OSError:
                raise RuntimeError("Receipt object upload outcome requires reconciliation") from None
            self.mutation("receipt-attachment", "/attachments", {
                **metadata, "fileUrl": signed["fileUrl"], "fileHash": file_hash, "fileCategory": "DOCUMENT",
                "description": "LSMDEMO 合成演示收货凭证", "uploadSource": "WEB",
            }, entity="attachment", readback="/attachments/{id}")
            matches = [file for file in self.get(lookup) if file.get("fileHash") == file_hash
                       and file["entityId"] == receipt_id]
        require(len(matches) == 1, "Missing unique receipt attachment")
        self.log("receipt_attachment_readback", id=matches[0]["id"], receipt_id=receipt_id, sha256=file_hash)

    def sales_and_purchase(self, packs, unit_price, purchase_items):
        sale = self.mutation("sales-order", "/sales/orders", {
            "customerId": self.master["customerId"], "orderDate": self.business_date,
            "requiredDeliveryDate": self.business_date, "remark": self.key,
            "processingMode": "STANDARD_SALE", "materialSupplyMode": "FACTORY_SUPPLIED",
            "items": [{"productTypeId": self.master["productId"], "quantity": packs, "unit": "盒",
                       "unitPrice": unit_price, "taxRate": 0, "sourceWarehouseCode": self.warehouse["code"]}],
        }, entity="sales_order", readback="/sales/orders/{id}")
        require(sale["remark"] == self.key and sale["customerId"] == self.master["customerId"]
                and len(sale["items"]) == 1, "Sales order readback mismatch")
        purchase = self.mutation("purchase-order", "/purchase/orders", {
            "supplierId": self.supplier, "orderDate": self.business_date,
            "expectedDeliveryDate": self.business_date, "purchaseType": "DIRECT", "remark": self.key,
            "salesOrderId": sale["id"], "invoiceReminderDays": 0, "items": purchase_items,
        }, entity="purchase_order", readback="/purchase/orders/{id}")
        require(purchase["remark"] == self.key and purchase["supplierId"] == self.supplier
                and len(purchase["items"]) == len(purchase_items), "Purchase order readback mismatch")
        submitted = self.mutation("submit-purchase", f"/purchase/orders/{purchase['id']}/submit", {})
        require(submitted["id"] == purchase["id"] and submitted["status"] == "FINANCE_APPROVED",
                "Purchase approval did not complete")
        lines = [{"purchaseOrderItemId": item["id"], "materialTypeId": item["materialTypeId"],
                  "receivedQuantity": item["quantity"], "unit": item.get("quantityUnit") or item["unit"],
                  "supplierBatchNumber": f"{self.key}-{index:02d}"}
                 for index, item in enumerate(purchase["items"], 1)]
        receipt = self.create_purchase_receipt("/warehouse/receiving/receipts", {
            "purchaseOrderId": purchase["id"], "supplierId": self.supplier,
            "warehouseId": self.master["rawWarehouseId"], "receiveDate": self.business_date,
            "remark": self.key, "items": lines,
        })
        require(receipt["purchaseOrderId"] == purchase["id"], "Receipt is linked to another purchase order")
        path = f"/warehouse/receiving/receipts/{receipt['id']}"
        if "confirm-receipt" not in self.chain or self.chain["confirm-receipt"]["status"] == "pending":
            live = self.get(path)
            self.reconcile_rejection("confirm-receipt", "确认收货前必须上传供应商供货单或收货凭证",
                                     live["id"] == receipt["id"] and live["status"] == "DRAFT",
                                     {"id": live["id"], "status": live["status"]})
            self.attach_receipt(purchase, receipt)
        confirmed = self.mutation("confirm-receipt", path + "/confirm", {})
        readback = self.get(path)
        require(confirmed["id"] == receipt["id"] and readback["id"] == receipt["id"]
                and readback["status"] == "CONFIRMED", "Receipt confirmation failed readback")
        self.log("receipt_readback", id=receipt["id"], status=readback["status"], business_date=readback["receiveDate"])
        return sale, purchase, readback

    def create_purchase_receipt(self, path, payload):
        return self.mutation("receipt", path, payload, entity="purchase_receipt", readback=path + "/{id}")

    def plan_and_batch(self, sale, packs):
        sales_id = sale["id"]
        sales_root = f"/sales/orders/{sales_id}"
        approval = self.mutation("confirm-sale", sales_root + "/confirm", {})
        require(approval["id"] == sales_id and approval["status"] == "FINANCE_APPROVED",
                "Sales did not complete the verified automatic approval path")
        lines = sale["items"]
        require(len(lines) == 1 and lines[0]["productTypeId"] == self.master["productId"], "Unexpected SO lines")
        time_path = f"/production-plans/by-sales-order/{sales_id}"
        related = [plan for plan in self.get(time_path) if plan["status"] != "CANCELLED"]
        if "plan" not in self.chain:
            self.reconcile_plan_before_creation(sale, related, packs)
        plan = self.mutation("plan", "/production-plans/batch-from-so", {
            "sourceOrderId": sales_id, "itemIds": [str(lines[0]["id"])],
            "clientRequestId": self.key + "-PLAN", "plannedDate": self.business_date,
            "batchDate": self.business_date, "expectedCompletionDate": self.business_date,
            "estimatedWorkers": 3, "skipProcessReporting": False, "notes": self.key,
        }, entity="production_plan", readback="/production-plans/{id}", singleton=True)
        require(plan["sourceOrderId"] == sales_id and plan["productTypeId"] == self.master["productId"]
                and plan["plannedQuantity"] == packs, "Plan product, order or quantity changed")
        root = f"/production-plans/{plan['id']}"
        batch = self.mutation("batch", root + "/create-batch", {}, entity="production_batch",
                              readback="/processing/batches/{id}")
        config = self.get(root + "/process-sheet/workflow-config")
        require(isinstance(config, dict), "The new batch has no published workflow readback")
        atomically_write(self.directory / "p2r2-workflow-config.json", config)
        self.log("batch_workflow_readback", plan_id=plan["id"], batch_id=batch["id"],
                 batch_number=batch["batchNumber"], config_keys=list(config))
        return plan, batch, config

    def reconcile_plan_before_creation(self, sale, related, packs):
        require(not related, "Sales auto-planning already allocated a plan. Reconcile its source and quantities.")

    def get_requisition(self, plan, receipt, purchases, issue_quantities=None):
        receipt_lines = {item["materialTypeId"]: item for item in receipt["items"]}
        quantities = {line["materialTypeId"]: line["quantity"] for line in purchases}
        require(receipt_lines.keys() == quantities.keys(), "Receipt material set changed")
        fresh = {}
        for material, line in receipt_lines.items():
            require(ID.fullmatch(line["materialBatchId"]), "Receipt has no material batch")
            raw_batch = self.get(f"/material-batches/{line['materialBatchId']}")
            require(raw_batch["id"] == line["materialBatchId"] and raw_batch["materialTypeId"] == material
                    and raw_batch["warehouseId"] == self.master["rawWarehouseId"]
                    and line["receivedQuantity"] == quantities[material], "Receipt stock scope or quantity changed")
            fresh[material] = raw_batch
        self.record_ids("purchase_receipt_item", [line["id"] for line in receipt["items"]])
        self.record_ids("material_batch_receipt", [row["id"] for row in fresh.values()])
        issue_quantities = issue_quantities if issue_quantities is not None else quantities
        require(issue_quantities.keys() == quantities.keys()
                and all(0 < value <= quantities[material] for material, value in issue_quantities.items()),
                "Issued quantities exceed the identified receipt")

        root = "/material-requisitions"
        existing = self.get(root + f"/by-plan/{plan['id']}")
        if "requisition" not in self.chain:
            require(not existing, "An existing requisition for the new plan requires readback")
        request = self.mutation("requisition", root + "/generate", {
            "productionPlanId": plan["id"], "plannedRawInputKg": issue_quantities[self.master["materialId"]],
        }, entity="material_requisition")
        require(request["productionPlanId"] == plan["id"] and request["sourceWarehouseId"] == self.master["rawWarehouseId"],
                "Requisition targets an unexpected plan or warehouse")
        required_materials = {line["materialTypeId"] for line in request["items"]}
        require({self.master["materialId"], self.master["packagingId"]} <= required_materials <= quantities.keys()
                and len(request["items"]) == len(required_materials)
                and request.get("seasoningItemsStatus") == "OK", "Unexpected or incomplete requisition")
        if unused := quantities.keys() - required_materials:
            self.log("unissued_material_stock", reason="Not in the live BOM requisition", material_batches=[{
                "id": fresh[material]["id"], "material_id": material, "qty": quantities[material],
            } for material in sorted(unused)])
        self.record_ids("material_requisition_item", [row["id"] for row in request["items"]])
        picks = [{"itemId": line["id"], "pickedQty": issue_quantities[line["materialTypeId"]], "batchNumbers": [{
            "batchId": fresh[line["materialTypeId"]]["id"], "batchNo": fresh[line["materialTypeId"]]["batchNumber"],
            "qty": issue_quantities[line["materialTypeId"]],
        }]} for line in request["items"]]
        path = root + f"/{request['id']}"
        self.mutation("requisition-start-picking", path + "/start-picking", {}, method="PUT")
        self.confirm_batch_picks(request["id"], plan["id"], picks)
        self.mutation("requisition-transfer", path + "/transfer", {}, method="PUT")
        self.mutation("requisition-receive", path + "/receive", {}, method="PUT")
        results = [result for result in self.get(root + f"/by-plan/{plan['id']}") if result["id"] == request["id"]]
        require(len(results) == 1 and results[0]["status"] == "ISSUED", "Requisition did not read back as issued")
        issued = {item["materialTypeId"]: item for item in results[0]["items"]}
        workshop = {}
        for material, item in issued.items():
            require(item["issuedQty"] == issue_quantities[material] and len(item["batchNumbers"]) == 1,
                    "Issued material quantity or batch count changed")
            allocation = item["batchNumbers"][0]
            require(allocation["batchNo"] == fresh[material]["batchNumber"]
                    and ID.fullmatch(allocation["workshopBatchId"]), "Issued lot is not the pilot receipt lot")
            batch = self.get(f"/material-batches/{allocation['workshopBatchId']}")
            require(batch["warehouseId"] == results[0]["targetWarehouseId"] and batch["materialTypeId"] == material,
                    "Workshop material lot changed scope")
            workshop[material] = {"id": batch["id"], "batch_number": batch["batchNumber"], "qty": item["issuedQty"],
                                  "unit": item["unit"]}
        self.record_ids("material_batch_workshop", [row["id"] for row in workshop.values()])
        self.log("requisition_readback", id=request["id"], status="ISSUED", workshop=workshop)
        return request, workshop

    def confirm_batch_picks(self, requisition_id, plan_id, picks):
        self.mutation("requisition-confirm-picking", f"/material-requisitions/{requisition_id}/confirm-picking",
                      {"items": picks}, method="PUT")

    def process_row_id(self, order):
        return f"{self.key}-P{order}"

    def report_processes(self, plan, config, workshop, packs):
        path = f"/production-plans/{plan['id']}/process-sheet"
        processes = sorted(config["processes"], key=lambda process: process["processOrder"])
        require([process["processOrder"] for process in processes] == list(range(1, 7)), "Workflow order changed")
        require(config["productTypeId"] == self.master["productId"], "Workflow product changed")
        raw = workshop[self.master["materialId"]]
        quantities = [raw["qty"], 24.50, 24.50, max(23.75, packs / 4 + 0.25), packs / 4, packs, packs]
        codes = ["xiuyou", "shuzhi", "shuzhi", "shuzhi", "chaoshui", "qidiao"]
        previous = None
        previous_sku = None
        for index, process in enumerate(processes):
            order = index + 1
            inputs, outputs = process["inputs"], process["outputs"]
            require(len(inputs) == len(outputs) == 1, "Pilot expects one explicit input and output port per step")
            in_port, out = inputs[0], outputs[0]
            finished = order == len(processes)
            require(bool(out["finished"]) == finished and in_port["skuResolved"] and out["skuResolved"],
                    "Unexpected or unresolved process port")
            row_id = self.process_row_id(order)
            payload = {"clientRowId": row_id, "idempotencyKey": row_id, "processCode": codes[index],
                       "processOrder": order, "processDate": self.business_date, "processName": process["processName"],
                       "inputQuantity": quantities[index], "outputQuantity": quantities[index + 1],
                       "inputUnit": in_port["unit"], "outputUnit": out["unit"], "unit": out["unit"],
                       "productTypeId": out["skuId"], "finished": finished,
                       "materialNodeId": out["materialNodeId"], "workflowPortId": out["workflowPortId"],
                       "laborSegments": [{"startTime": f"09:{index * 8:02d}",
                                          "endTime": f"09:{index * 8 + 7:02d}", "workerCount": 3}]}
            identity = {name: in_port[name] for name in ("workflowPortId", "materialNodeId", "skuId")}
            if previous is None:
                require(in_port["skuId"] == self.master["materialId"] and in_port["unit"] == raw["unit"],
                        "First report would consume a different material or unit")
                payload["rawMaterialInputs"] = [{**identity, "materialBatchId": raw["id"],
                                                 "quantity": raw["qty"], "unit": raw["unit"]}]
            else:
                require(in_port["skuId"] == previous_sku, "Unexpected upstream SKU")
                payload["upstreamSources"] = [{**identity, "sourceBatchNumber": previous["batchNumber"],
                                               "feedQuantityKg": quantities[index]}]
            if finished:
                payload["productWeight"] = packs / 4
            checks = process["ccpCheckpoints"]
            if checks:
                require(all(check["unit"] == "℃" and check["criticalLimitMin"] <= 82 <= check["criticalLimitMax"]
                            for check in checks), "Unexpected CCP sample requirements")
                payload["ccpReadings"] = [{"checkpointId": check["checkpointId"], "measuredValue": 82,
                                           "notes": "LSMDEMO 合成演示读数"} for check in checks]
            report = self.mutation(f"process-{order}", path + "/row/submit", payload)
            require(report["clientRowId"] == row_id and report["submissionStatus"] == "SUBMITTED"
                    and report["materialized"] and report["batchId"], "Report did not materialize its output")
            rows = self.get(f"{path}/rows?process={codes[index]}&processOrder={order}")
            readback = [row for row in rows if row["clientRowId"] == row_id]
            require(len(readback) == 1 and readback[0]["batchNumber"] == report["batchNumber"]
                    and readback[0]["submissionStatus"] == "SUBMITTED"
                    and readback[0]["payload"]["processDate"] == self.business_date, "Report row readback mismatch")
            self.record_ids("process_output_batch", [report["batchId"]])
            self.log("process_readback", order=order, row_id=row_id, batch_id=report["batchId"],
                     batch_number=report["batchNumber"], output=quantities[index + 1], output_unit=out["unit"],
                     allocations=report.get("inputAllocations"), warnings=report.get("warnings"))
            if finished:
                report = self.reconcile_report_sources(report, plan, workshop)
            self.verify_report_allocations(report, plan, workshop, order, finished)
            if order == 1:
                raw_inputs = readback[0]["payload"]["rawMaterialInputs"]
                require(len(raw_inputs) == 1 and raw_inputs[0]["materialBatchId"] == raw["id"]
                        and raw_inputs[0]["quantity"] == raw["qty"], "First process lacks exact raw lot consumption")
            previous, previous_sku = report, out["skuId"]
        return previous

    def reconcile_report_sources(self, report, plan, workshop):
        return report

    def verify_report_allocations(self, report, plan, workshop, order, finished):
        issued_ids = {row["id"] for row in workshop.values()}
        allocations = report.get("inputAllocations") or []
        require(all(row["materialBatchId"] in issued_ids for row in allocations),
                f"Process {order} allocated a material lot outside the pilot requisition")
        if finished:
            packaging = workshop[self.master["packagingId"]]
            packaging_rows = [row for row in allocations if row["sourceType"] == "PACKAGING"]
            require(packaging_rows and all(row["materialBatchId"] == packaging["id"] for row in packaging_rows)
                    and sum(Decimal(str(row["quantity"])) for row in packaging_rows) == packaging["qty"],
                    "Finished process lacks an exact issued packaging allocation")

    def finish_production(self, plan, last_report, packs, defect_quantity=0):
        root = f"/production-plans/{plan['id']}"
        if "settlement" not in self.chain:
            prefill = self.get(root + "/settlement-prefill")
            atomically_write(self.directory / "p2r2-settlement-prefill.json", prefill)
            self.log("settlement_prefill", keys=list(prefill), plan_id=plan["id"])
        settlement_input = {
            "idempotencyKey": self.key + "-SETTLE", "confirm": True, "actualFinishedQuantity": packs,
            "quantityUnit": "盒", "defectCountOutcome": "COUNTED" if defect_quantity else "NONE_CONFIRMED",
        }
        if defect_quantity:
            settlement_input["defectQuantity"] = defect_quantity
        settlement = self.mutation("settlement", root + "/settle", settlement_input)
        self.log("settlement_response", plan_id=plan["id"], keys=list(settlement))
        received = self.mutation("warehouse-in", root + "/warehouse-receipt", {
            "idempotencyKey": self.key + "-RECEIVE", "outputLines": [{
                "productTypeId": self.master["productId"], "batchNumber": last_report["batchNumber"],
                "receivedQuantity": packs, "quantityUnit": "盒",
            }],
        })
        require(received["productionPlanId"] == plan["id"] and received["varianceQuantity"] == 0
                and received["warehouseReceivedQuantity"] == packs and received["quantityUnit"] == "盒"
                and received["finishedGoodsBatchId"], "Warehouse receipt did not admit the full output")
        self.record_ids("production_settlement", [received["settlementId"]])
        self.record_ids("finished_goods_batch", [received["finishedGoodsBatchId"]])
        self.log("finished_goods_readback", plan_id=plan["id"], id=received["finishedGoodsBatchId"],
                 quantity=received["warehouseReceivedQuantity"], unit=received["quantityUnit"],
                 posting_status=received["postingStatus"], net_kg=packs / 4)
        quality = self.get(f"/processing/batches/{last_report['batchId']}/quality-form")
        require(quality["batchId"] == str(last_report["batchId"]) and quality["items"], "Missing batch quality form")
        atomically_write(self.directory / "p2r2-quality-form.json", quality)
        self.log("quality_form_readback", batch_id=quality["batchId"], items=len(quality["items"]))
        return received, quality

    def inspect_quality(self, form):
        admin_bearer = self.bearer
        self.login("lsmdemo_quality_insp", "quality_inspector", "LSMDEMO_QUALITY_PASSWORD")
        try:
            samples = {"感官检查": True, "净含量": 250, "成品中心温度": 2.4, "菌落总数": 130}
            require({row["label"] for row in form["items"]} == samples.keys(), "Quality standard changed")
            answers = []
            for item in form["items"]:
                value = samples[item["label"]]
                if item["valueType"] in ("NUMERIC", "RANGE"):
                    require(item["effectiveMinValue"] <= value <= item["effectiveMaxValue"], "Synthetic check out of range")
                else:
                    require(item["valueType"] == "BOOLEAN" and str(value).lower() == item["effectiveStandardValue"],
                            "Synthetic check does not match the standard")
                answers.append({"bindingId": item["bindingId"], "itemId": item["itemId"],
                                "itemVersion": item["itemVersion"], "value": value})
            batch_id = form["batchId"]
            result = self.mutation("quality-inspection", f"/processing/batches/{batch_id}/quality-inspections", {
                "standardRevision": form["standardRevision"], "inspectionStage": "IN_PROCESS",
                "inspectionObjectType": "PRODUCTION_BATCH", "inspectionObjectId": batch_id,
                "sampleSize": 1, "answers": answers, "notes": f"{self.key} 合成演示终检",
            })
            record = result["inspection"]
            self.record_ids("quality_inspection", [record["id"]])
            require(str(record["productionBatchId"]) == batch_id and record["result"] == "PASS"
                    and not result.get("dispositionRequired"), "Inspection did not release the production lot")
            result = self.get(f"/processing/quality/inspections/{record['id']}")
            require(result["id"] == record["id"] and result["result"] == "PASS", "Positive inspection did not read back")
            self.log("inspection_readback", id=record["id"], batch_id=batch_id, result=result["result"])
        finally:
            self.bearer = admin_bearer

    def ship_goods(self, sale, received, packs, unit_price):
        fg_id = received["finishedGoodsBatchId"]
        fg = self.get(f"/sales/finished-goods/{fg_id}")
        require(fg["id"] == fg_id and fg["producedQuantity"] == packs and fg["unit"] == "盒"
                and fg["warehouseId"] == self.warehouse["id"], "Finished lot does not match shipment input")
        root = "/sales/deliveries"
        order_item = sale["items"][0]
        delivery = self.create_primary_delivery(root, {
            "salesOrderId": sale["id"], "customerId": self.master["customerId"], "deliveryDate": self.business_date,
            "remark": self.key, "idempotencyKey": self.key + "-DELIVERY", "deliveryAddress": "LSMDEMO 演示自提",
            "items": [{"salesOrderItemId": order_item["id"], "productTypeId": self.master["productId"],
                       "deliveredQuantity": packs, "unit": "盒", "unitPrice": unit_price,
                       "sourceWarehouseCode": self.warehouse["code"]}],
        })
        require(delivery["salesOrderId"] == sale["id"] and len(delivery["items"]) == 1, "Parent delivery linkage changed")
        child = self.mutation("shipment", f"{root}/{delivery['id']}/shipments", {
            "idempotencyKey": self.key + "-SHIP", "plannedShipmentDate": self.business_date,
            "deliveryMethod": "SELF_PICKUP", "deliveryMode": "FULL", "remark": self.key,
            "items": [{"parentDeliveryItemId": delivery["items"][0]["id"], "quantity": packs}],
        }, entity="sales_child_delivery", readback=root + "/{id}")
        require(child["parentDeliveryId"] == delivery["id"] and len(child["items"]) == 1
                and child["deliveryMethod"] == "SELF_PICKUP", "Child delivery linkage or method changed")
        child_id = child["id"]
        line_id = child["items"][0]["id"]
        self.record_ids("sales_delivery_item", [delivery["items"][0]["id"], line_id])
        path = f"/sales-deliveries/items/{line_id}/batch-allocations"
        allocation = self.mutation("allocate-shipment", path, {"allocations": [{
            "finishedGoodsBatchId": fg_id, "allocatedQty": packs,
        }]})
        lines = self.get(path)
        require(allocation["fullyAllocated"] and len(lines) == 1 and lines[0]["finishedGoodsBatchId"] == fg_id
                and lines[0]["allocatedQty"] == packs, "Shipment inventory allocation changed")
        self.record_ids("sales_batch_allocation", [lines[0]["id"]])
        self.mutation("confirm-shipment", f"/warehouse/deliveries/{child_id}/confirm", {
            "actualQuantities": {str(line_id): packs},
        })
        confirmed = self.get(f"{root}/{child_id}")
        require(confirmed["id"] == child_id and confirmed["status"] in ("SHIPPED", "DELIVERED"),
                "Shipment did not leave the warehouse")
        signed = self.mutation("sign-shipment", f"{root}/{child_id}/signature", {
            "signedByName": "LSMDEMO 演示签收", "remark": self.key, "photoUrls": [],
        })
        require(signed["id"] == child_id and signed["signedAt"], "Shipment signing did not read back")
        live_fg = self.get(f"/sales/finished-goods/{fg_id}")
        require(live_fg["shippedQuantity"] == packs and live_fg["availableQuantity"] == 0,
                "Finished quantity does not match shipped quantity")
        self.log("shipment_readback", id=child_id, parent=delivery["id"], finished_batch_id=fg_id, qty=packs,
                 delivery_status=confirmed["status"], amount=confirmed.get("totalAmount"), signed_at=signed["signedAt"])
        return delivery, confirmed

    def create_primary_delivery(self, path, payload):
        return self.mutation("delivery", path, payload, entity="sales_delivery", readback=path + "/{id}")

    def chain_ids(self):
        steps = {"sale": "sales-order", "purchase": "purchase-order", "receipt": "receipt",
                 "parent": "delivery", "child": "shipment", "plan": "plan"}
        params = {key: self.chain[step]["returned_id"] for key, step in steps.items()}
        actual_in = self.chain["warehouse-in"]["result"]
        params.update(settlement=actual_in["settlementId"], finished=actual_in["finishedGoodsBatchId"],
                      quality=self.chain["quality-inspection"]["result"]["inspection"]["id"])
        baseline = json.loads((self.directory / "p2r2-pilot-before.json").read_text(encoding="utf-8"))
        snapshot = next(row for row in baseline if row["kind"] == "snapshot")
        params["started"] = int(datetime.fromisoformat(snapshot["captured_at"]).timestamp())
        return params

    def read_chain(self, name):
        params = self.chain_ids()
        rows = self.query((HERE / "p2r2-chain-readback.sql").read_text(encoding="utf-8"), params)
        atomically_write(self.directory / f"p2r2-chain-{name}.json", json.loads(json.dumps(rows, default=str)))
        self.log("chain_readback", name=name, counts={kind: sum(row["kind"] == kind for row in rows)
                                                    for kind in sorted({row["kind"] for row in rows})})
        return rows

    def traces(self):
        ids = self.chain_ids()
        batch_number = self.chain["batch"]["result"]["batchNumber"]
        queries = {
            "sales": f"/sales/orders/{ids['sale']}/document-trace",
            "production": f"/production-plans/{ids['plan']}/document-trace",
            "batch": f"/traceability/full/{batch_number}",
            "yield": f"/production-plans/{ids['plan']}/process-sheet/inventory/yield-card",
            "inventory_ledger": "/inventory/ledger?startDate=2026-06-01&endDate=2026-06-30",
            "finished_ledger": "/inventory/ledger/by-kind?startDate=2026-06-01&endDate=2026-06-30&materialKind=FINISHED_GOODS",
        }
        results = {name: self.get(path) for name, path in queries.items()}
        require(all(results.values()), "Empty pilot trace or yield readback")
        atomically_write(self.directory / "p2r2-traces.json", results)
        self.log("trace_readback", routes=list(queries), batch_number=batch_number)
        return results

    def reconcile_automatic_plan(self):
        ids = self.chain_ids()
        related = self.get(f"/production-plans/by-sales-order/{ids['sale']}")
        extras = [item for item in related if item["id"] != ids["plan"] and item["status"] != "CANCELLED"]
        if not extras:
            return
        require(len(extras) == 1, "Unexpected extra sales-linked plans")
        auto_id = extras[0]["id"]
        details = self.get(f"/production-plans/{auto_id}")
        created = datetime.fromisoformat(details["createdAt"])
        run_started = datetime.fromtimestamp(ids["started"], timezone(timedelta(hours=8))).replace(tzinfo=None)
        require(details["id"] == auto_id and details["sourceOrderId"] == ids["sale"]
                and details["status"] == "PENDING" and details["planNumber"].startswith("PP-AUTO-")
                and created >= run_started, "Additional plan is not a cancellable pilot-created automatic plan")
        self.record_ids("automatic_production_plan", [auto_id])
        self.mutation("cancel-automatic-duplicate", f"/production-plans/{auto_id}/cancel?reason=LSMDEMO-pilot-duplicate", {})
        cancelled = self.get(f"/production-plans/{auto_id}")
        require(cancelled["id"] == auto_id and cancelled["status"] == "CANCELLED", "Duplicate plan did not cancel")
        self.log("automatic_plan_cancelled", id=auto_id, sale_id=ids["sale"], status=cancelled["status"])

    def post_finance(self, packs):
        before = self.read_chain("before-dates")
        ids = self.chain_ids()
        vouchers, issued, balances = verify_balances(before, ids, self.business_date, packs,
                                                     self.master["materialId"], self.master["packagingId"])
        verify_issued_lots(before)
        run_started = datetime.fromtimestamp(ids["started"], timezone(timedelta(hours=8))).replace(tzinfo=None)
        for row in before:
            if row["kind"] in {"ar_ap", "voucher", "report", "consumption", "process_sheet_row", "voucher_entry"}:
                created = datetime.fromisoformat(row["created_at"])
                require(created >= run_started, "Found a pre-existing linked row")
                self.record_ids(row["kind"], [row["id"]])
        entity_types = {
            "ar_ap": {"ar_ap"}, "purchase": {"purchase_order"}, "sale": {"sales_order"}, "plan": {"production_plan"},
            "batch": {"production_batch", "process_output_batch"}, "report": {"report"},
            "settlement": {"production_settlement"}, "finished": {"finished_goods_batch"}, "quality": {"quality_inspection"},
            "delivery": {"sales_delivery", "sales_child_delivery"}, "workshop_lot": {"material_batch_workshop"},
            "consumption": {"consumption"},
        }
        owned = {kind: {str(record["id"]) for record in self.state["ids"]
                        if record["key"] == self.key and record["type"] in types}
                 for kind, types in entity_types.items()}
        plan_file = self.directory / "p2r2-date-plan.json"
        if self.chain.get("historical-dates", {}).get("status") == "pending":
            self.reconcile_committed_dates(before, plan_file)
        changes = build_changes(before, self.business_date, owned)
        if changes:
            require("historical-dates" not in self.chain, "Historical date transaction outcome must be reconciled")
            atomically_write(plan_file, changes)
            dry = self.query(render_transaction(changes, self.business_date, commit=False))
            require(len(dry) == len(changes), "Historical date transaction dry run did not cover each scoped row")
            self.log("historical_date_dry_run", changed_rows=len(dry), rolled_back=True)
            self.chain["historical-dates"] = {"status": "pending", "plan": plan_file.name}
            atomically_write(self.manifest, self.state)
            applied = self.query(render_transaction(changes, self.business_date, commit=True))
            require(applied == dry, "Historical date transaction differs from dry-run evidence")
            adjusted = self.read_chain("after-dates")
            index = {(row["kind"], str(row.get("id"))): row for row in adjusted}
            for change in changes:
                row = index[(change["kind"], str(change["id"]))]
                require(all(row[field] == value for field, value in change["after"].items())
                        and row["created_at"] == change["created_at"] and row["updated_at"] == change["updated_at"],
                        "Date readback or original audit timestamps mismatch")
            self.chain["historical-dates"]["status"] = "confirmed"
            atomically_write(self.manifest, self.state)
            self.log("historical_dates_readback", changed_rows=len(applied), columns=sorted({
                change["table"] + "." + field for change in changes for field in change["after"]}))
        else:
            require(self.chain.get("historical-dates", {}).get("status") == "confirmed", "Historical date plan is missing")
        for voucher in vouchers:
            path = f"/finance/vouchers/{voucher['id']}"
            posted = self.mutation(f"post-{voucher['source_type']}", path + "/post", {})
            require(posted["id"] == voucher["id"] and posted["status"] == "POSTED", "Voucher did not post")
            readback = self.get(path)
            require(readback["id"] == voucher["id"] and readback["voucherDate"] == self.business_date
                    and readback["status"] == "POSTED", "Voucher posting did not read back")
        after = self.read_chain("posted")
        posted, _, ar_ap = verify_balances(after, ids, self.business_date, packs,
                                          self.master["materialId"], self.master["packagingId"])
        verify_issued_lots(after, self.business_date)
        require(all(row["status"] == "POSTED" for row in posted)
                and all(row["transaction_date"] == self.business_date for row in ar_ap.values()),
                "Monthly financial reconciliation failed")
        self.log("finance_reconciled", issued=issued, ar=balances["AR_INVOICE"]["amount"],
                 ap=balances["AP_INVOICE"]["amount"], posted_vouchers=[row["id"] for row in posted])

    def reconcile_committed_dates(self, readback, plan_file):
        changes = json.loads(plan_file.read_text(encoding="utf-8"))
        index = {(row["kind"], str(row.get("id"))): row for row in readback}
        automatic_updates = []
        supported_trigger_tables = {"production_plans", "production_batches", "quality_inspections",
                                    "material_consumptions", "material_batches"}
        for change in changes:
            actual = index[(change["kind"], str(change["id"]))]
            require(all(actual[field] == value for field, value in change["after"].items())
                    and actual["created_at"] == change["created_at"], "Unresolved historical update outcome")
            if actual["updated_at"] != change["updated_at"]:
                require(change["table"] in supported_trigger_tables
                        and actual["updated_at"] > change["updated_at"], "Unexpected audit timestamp mutation")
                automatic_updates.append({"table": change["table"], "id": change["id"],
                                          "before": change["updated_at"], "after": actual["updated_at"]})
        require(self.key == "LSM-20260602-01" and len(automatic_updates) == 13
                and len({item["after"] for item in automatic_updates}) == 1, "Historical commit outcome is ambiguous")
        self.chain["historical-dates"].update(status="confirmed", trigger_updated_at=automatic_updates)
        atomically_write(self.manifest, self.state)
        self.log("historical_date_commit_reconciled", rows=len(changes), auto_timestamp_rows=len(automatic_updates))

    def open_june(self):
        route = "/finance/accounting-periods"
        status = self.get(f"{route}/status?year=2026&month=6")
        if status == "OPEN" or (isinstance(status, dict) and status.get("status") == "OPEN"):
            require(self.period["status"] == "OPEN", "Period API and DB disagree")
            return
        require(self.period["status"] == "CLOSED", "Unexpected June accounting period status")
        result = self.mutation("reopen-june", route + "/reopen", {
            "year": 2026, "month": 6, "reason": "LSMDEMO 6月2日演示数据试点 LSMDEMO-DATA-1127-P2R2",
        })
        require(result["id"] == self.period["id"] and result["status"] == "OPEN", "Period did not reopen")
        after = self.get(route + "/2026/6")
        require(after["id"] == self.period["id"] and after["status"] == "OPEN", "Period reopen readback failed")
        self.log("period_readback", id=after["id"], before=self.period, after_status=after["status"],
                 reopened_at=after.get("reopenedAt"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Private task directory containing master and ID manifests")
    parser.add_argument("--execute", choices=("LSMDEMO-PILOT-20260602",))
    parser.add_argument("--read-chain", action="store_true")
    args = parser.parse_args()
    pilot = Pilot(args.directory, PILOT_DAY, 1, args.execute is not None)
    pilot.login()
    if args.read_chain:
        pilot.read_chain("inspection")
        pilot.traces()
        return
    pilot.preflight()
    packs, unit_price, purchases = pilot.make_input()
    if not args.execute:
        return
    pilot.baseline()
    pilot.open_june()
    pilot.reconcile_rejection("purchase-order", "该供应商未启用所选物料的供应关系",
                              pilot.purchase_count == 0, {"count": pilot.purchase_count})
    pilot.purchase_contract(purchases)
    sale, _, receipt = pilot.sales_and_purchase(packs, unit_price, purchases)
    plan, _, config = pilot.plan_and_batch(sale, packs)
    _, workshop = pilot.get_requisition(plan, receipt, purchases)
    finished = pilot.report_processes(plan, config, workshop, packs)
    received, quality = pilot.finish_production(plan, finished, packs)
    pilot.inspect_quality(quality)
    pilot.ship_goods(sale, received, packs, unit_price)
    pilot.reconcile_automatic_plan()
    pilot.traces()
    pilot.post_finance(packs)


if __name__ == "__main__":
    main()
