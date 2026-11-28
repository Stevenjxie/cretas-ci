"""Collect P2 evidence from the running Java artifact or tenant-scoped GETs."""

import argparse
import base64
import json
import os
import re
import shlex
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, Request, build_opener


FACTORY = "LSMDEMO"
USER = "lsmdemo_admin"
ORIGIN = "https://admin.cretaceousfuture.com"
TENANT = f"/api/mobile/{FACTORY}"
RANGE = "startDate=2026-06-01&endDate=2026-11-27"
CLASSES = {
    "ArApServiceImpl": "service/finance/impl/ArApServiceImpl",
    "SalesServiceImpl": "service/inventory/impl/SalesServiceImpl",
    "PurchaseServiceImpl": "service/inventory/impl/PurchaseServiceImpl",
    "SalesReceiptVoucherGenerator": "service/voucher/impl/SalesReceiptVoucherGenerator",
    "PurchasePaymentVoucherGenerator": "service/voucher/impl/PurchasePaymentVoucherGenerator",
}

REMOTE_ARTIFACT_READER = """
import base64, hashlib, json, os, re, subprocess, sys, zipfile
from pathlib import Path
upstream = Path('/www/server/panel/vhost/nginx/_upstream_cretas.conf')
config = upstream.read_text()
ports = re.findall(r'^\\s*server 127\\.0\\.0\\.1:(10010|10020);', config, re.M)
if len(ports) != 1:
    raise SystemExit('Expected exactly one Java upstream')
port = ports[0]
unit = {'10010': 'cretas-backend', '10020': 'cretas-backend-green'}[port]
def get_pid():
    return subprocess.check_output(['systemctl', 'show', '-p', 'MainPID', '--value', unit]).decode('ascii').strip()
pid = get_pid()
for fd in Path(f'/proc/{pid}/fd').iterdir():
    try:
        target = os.readlink(fd)
    except FileNotFoundError:
        continue
    if re.search(r'/aims-0\\.0\\.1-SNAPSHOT\\.jar(?: \\(deleted\\))?$', target):
        with fd.open('rb') as artifact:
            digest = hashlib.sha256()
            for chunk in iter(lambda: artifact.read(1024 * 1024), b''):
                digest.update(chunk)
            with zipfile.ZipFile(artifact) as archive:
                classes = {name: base64.b64encode(archive.read('BOOT-INF/classes/com/cretas/aims/' + path + '.class')).decode('ascii')
                           for name, path in json.load(sys.stdin).items()}
        if upstream.read_text() != config or get_pid() != pid:
            raise SystemExit('Upstream or Java process changed during inspection')
        print(json.dumps({'port': int(port), 'unit': unit, 'pid': int(pid), 'jar_sha256': digest.hexdigest(), 'classes': classes}))
        break
else:
    raise SystemExit('Running Java process did not expose the application JAR')
"""


def emit(kind, **fields):
    print(json.dumps({"kind": kind, **fields}, ensure_ascii=True), flush=True)


def java_methods(disassembly):
    return re.findall(r"^  (?:public|private|protected) [^\n]*\([^\n]*\);\n.*?(?=^  \S|\Z)",
                      disassembly, re.MULTILINE | re.DOTALL)


def record_methods(disassembly, name, calls, *, signature_contains):
    matches = [method for method in java_methods(disassembly)
               if signature_contains in method.splitlines()[0] and all(call in method for call in calls)]
    if not matches:
        raise RuntimeError(f"Live bytecode does not establish {name}")
    emit("bytecode", check=name, methods=[{
        "signature": method.splitlines()[0].strip(),
        "instructions": [line.strip() for line in method.splitlines()[1:]
                         if any(call in line for call in calls)],
    } for method in matches])


def read_live_bytecode(classes, *, verbose=False):
    remote = "python3 -c " + shlex.quote(REMOTE_ARTIFACT_READER)
    result = subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8",
                             "root@47.100.235.168", remote], input=json.dumps(classes).encode("ascii"),
                            capture_output=True, timeout=40)
    if result.returncode:
        raise RuntimeError(f"Live JAR read failed: {result.stderr.decode('utf-8', errors='replace').strip()}")
    artifact = json.loads(result.stdout)
    encoded_classes = artifact.pop("classes")
    emit("running_artifact", **artifact)
    with tempfile.TemporaryDirectory(prefix="lsmdemo-p2-") as directory:
        disassembly = {}
        for name, encoded_class in encoded_classes.items():
            path = Path(directory) / f"{name}.class"
            path.write_bytes(base64.b64decode(encoded_class, validate=True))
            flags = ["-p", "-c", "-v"] if verbose else ["-p", "-c"]
            disassembly[name] = subprocess.check_output(["javap", *flags, str(path)],
                                                         text=True, encoding="utf-8", errors="replace")
    return disassembly


def inspect_live_jar():
    disassembly = read_live_bytecode(CLASSES)
    record_methods(disassembly["ArApServiceImpl"], "posting_writes_server_date",
                   ["java/time/LocalDate.now:", "ArApTransaction.setTransactionDate:"],
                   signature_contains=" buildTransaction(")
    for method in ("persistReceivable", "persistPayable"):
        record_methods(disassembly["ArApServiceImpl"], method + "_uses_shared_builder",
                       ["Method buildTransaction:", "ArApTransactionRepository.save:"],
                       signature_contains=f" {method}(")
    record_methods(disassembly["SalesServiceImpl"], "shipment_calls_ar_without_business_date",
                   ["java/time/LocalDate.now:", "ArApService.recordReceivableIfAbsent:"],
                   signature_contains="lambda$shipDelivery$")
    record_methods(disassembly["PurchaseServiceImpl"], "receipt_calls_ap_without_business_date",
                   ["java/time/LocalDate.now:", "ArApService.recordPayableIfAbsent:"],
                   signature_contains=" confirmReceive(")
    for name, source in (("SalesReceiptVoucherGenerator", "SalesOrder"),
                         ("PurchasePaymentVoucherGenerator", "PurchaseOrder")):
        record_methods(disassembly[name], name + "_uses_order_date", [source + ".getOrderDate:"],
                       signature_contains=" extractVoucherDate(")


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request_json(path, *, bearer=None, login_body=None):
    headers = {"Accept": "application/json"}
    if bearer:
        headers["Authorization"] = f"Bearer {bearer}"
    body = None
    if login_body is not None:
        if path != "/api/mobile/auth/unified-login" or bearer:
            raise ValueError("Only the unified login request may carry a body")
        headers["Content-Type"] = "application/json"
        body = json.dumps(login_body).encode("utf-8")
    try:
        with build_opener(NoRedirects()).open(Request(ORIGIN + path, data=body, headers=headers), timeout=12) as response:
            try:
                return response.status, json.load(response)
            except (UnicodeError, ValueError):
                return response.status, None
    except HTTPError as error:
        return error.code, None
    except URLError:
        return None, None


def payload(body):
    return body.get("data", body) if isinstance(body, dict) else body


def observe_get(probe, bearer):
    name, path, fields = probe
    status, body = request_json(path, bearer=bearer)
    data = payload(body)
    if isinstance(body, dict) and body.get("success") is False:
        result, rows = "api_failure", None
    elif status != 200 or not isinstance(data, (dict, list)):
        result, rows = "unavailable", None
    else:
        if isinstance(data, dict) and any(data.get(key, FACTORY) != FACTORY for key in ("factory_id", "factoryId")):
            raise RuntimeError(f"Unexpected tenant in {name}")
        records = data if isinstance(data, list) else next(
            (data[field] for field in fields if isinstance(data.get(field), list)), None)
        if records is not None and any(isinstance(row, dict) and any(
                row.get(key, FACTORY) != FACTORY for key in ("factory_id", "factoryId")) for row in records):
            raise RuntimeError(f"Unexpected row tenant in {name}")
        rows = len(records) if records is not None else None
        result = "nonempty" if rows else ("empty" if rows == 0 else "object_returned")
    emit("get", name=name, path=path, http_status=status, result=result, returned_rows=rows)
    return data if status == 200 and result != "api_failure" else None


def read_api(password, peripherals=False):
    status, body = request_json("/api/mobile/auth/unified-login", login_body={"username": USER, "password": password})
    login = payload(body)
    if status != 200 or not isinstance(body, dict) or body.get("success") is not True or not isinstance(login, dict):
        raise RuntimeError(f"Unified login failed (HTTP {status})")
    nested_factory = (login.get("factoryUser") or {}).get("factoryId")
    bearer = login.get("accessToken")
    if login.get("factoryId") != FACTORY or nested_factory not in (None, FACTORY) or not bearer:
        raise RuntimeError("Unified login did not prove LSMDEMO")
    status, me_body = request_json("/api/mobile/auth/me", bearer=bearer)
    me = payload(me_body)
    if status != 200 or not isinstance(me, dict) or (me.get("factoryId"), me.get("username")) != (FACTORY, USER):
        raise RuntimeError("Current user did not prove LSMDEMO")
    emit("tenant_proof", username=USER, factory_id=FACTORY, factory_user_factory_id=nested_factory,
         role=login.get("role"), me_http_status=status)

    page = ("content", "records", "items", "list")
    probes = [
        ("purchase", TENANT + "/purchase/orders?page=1&size=1", page),
        ("receipts", TENANT + "/purchase/receives?page=1&size=1", page),
        ("plans", TENANT + "/production-plans?page=1&size=1", page),
        ("batches", TENANT + "/processing/batches?page=1&size=1", page),
        ("quality", TENANT + "/processing/quality/inspections?page=1&size=1", page),
        ("sales", TENANT + "/sales/orders?page=1&size=1", page),
        ("deliveries", TENANT + "/sales/deliveries?page=1&size=1", page),
        ("finished_goods", TENANT + "/sales/finished-goods?page=1&size=1", page),
        ("receivables", TENANT + "/finance/receivable-items?page=1&size=1", page),
        ("vouchers", TENANT + "/finance/vouchers?page=1&size=1", page),
        ("accounting_periods", TENANT + "/finance/accounting-periods", page),
        ("smartbi_overview", TENANT + "/reports/production-by-product?" + RANGE, page),
        ("smartbi_production_cost", "/api/smartbi/factory/cost-structure?" + RANGE, ("rows",)),
        ("smartbi_inventory_material", TENANT + "/material-batches?page=1&size=1", page),
        ("smartbi_analysis_hub", "/api/smartbi/factory-overview/sales", ("topCustomers", "top_customers")),
        ("smartbi_query_templates", TENANT + "/smart-bi/query-templates", ()),
        ("smartbi_uploads", f"/api/smartbi/{FACTORY}/uploads/list?days=90&limit=2", ("uploads",)),
    ]
    if peripherals:
        probes.extend([
            ("recalls", TENANT + "/quality-recalls", page),
            ("departments", TENANT + "/departments/active", page),
            ("shifts", TENANT + "/hr/attendance-shifts", page),
            ("attendance", TENANT + "/timeclock/admin/history?page=1&size=1&" + RANGE, page),
            ("attendance_exceptions", TENANT + "/hr/attendance-exceptions?page=0&size=1&" + RANGE, page),
            ("equipment", TENANT + "/equipment?page=1&size=1", page),
            ("equipment_alerts", TENANT + "/equipment-alerts?page=1&size=1&status=RESOLVED", page),
            ("equipment_maintenance", TENANT + "/equipment/922/maintenance-history", page),
            ("cold_equipment", TENANT + "/cold-chain/equipment", page),
            ("cold_alerts", TENANT + "/cold-chain/alerts?days=180", page),
            ("labels", TENANT + "/labels?page=1&size=1", page),
            ("cost_settings", TENANT + "/config/cost-settings", ()),
        ])
    for month in range(6, 12):
        data = observe_get((f"period_{month:02}", TENANT + f"/finance/accounting-periods/status?year=2026&month={month}", ()), bearer)
        emit("period_status", month=month, status=data.get("status") if isinstance(data, dict) else None)
    with ThreadPoolExecutor(max_workers=3) as pool:
        list(pool.map(lambda probe: observe_get(probe, bearer), probes))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("check", choices=["live-jar", "api"])
    parser.add_argument("--peripherals", action="store_true", help="Include the peripheral module GET entry points")
    args = parser.parse_args()
    if args.check == "live-jar":
        inspect_live_jar()
    else:
        password = os.environ.get("LSMDEMO_PREFLIGHT_PASSWORD")
        if not password:
            parser.error("LSMDEMO_PREFLIGHT_PASSWORD is required")
        read_api(password, args.peripherals)


if __name__ == "__main__":
    main()
