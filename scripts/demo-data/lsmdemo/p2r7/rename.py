"""Rename the reviewed LSMDEMO work processes with a scoped legacy fallback."""

import argparse
import json
import re
import runpy
import subprocess
import sys
import unicodedata
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from types import MethodType
from urllib.error import HTTPError
from urllib.request import Request

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
sys.path.insert(0, str(BASE / "p2r6"))
import inspect_live as live
import display
from execute import api_path, marker_fields
from repair import APPLICATION, ORIGIN
from run import env_values, read

PILOT, require, save = live.PILOT, live.require, live.save_evidence
TASK = "LSMDEMO-DATA-1128-P2R7-R2"
PROCESSES = APPLICATION + "/work-processes"
MARKER = live.MARKER
PROCESS_ID = re.compile(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
F006_STATE = """
import json
from http.client import HTTPConnection
from pathlib import Path

root = Path("/var/lib/cretas/f006-demo-sandbox/runtime")
config = json.loads((root / "runtime.private.json").read_text())
if (config.get("allowed_actor_id"), config.get("factory_id", "F006"),
        config.get("listen_host", "127.0.0.1"), config.get("listen_port", 10041)) != (1309, "F006", "127.0.0.1", 10041):
    raise SystemExit(2)
conn = HTTPConnection("127.0.0.1", 10041, timeout=8)
try:
    conn.request("GET", "/actors/1309/session", headers={
        "X-Sandbox-Control-Key": config["control_key"], "X-Sandbox-Actor-Id": "1309"})
    response = conn.getresponse()
    reply = json.load(response)
    if response.status != 200 or reply.get("success") is not True or "data" not in reply:
        raise SystemExit(3)
    print(json.dumps({"source": "loopback sandbox manager", "http_status": response.status,
                      "active_session": None if reply["data"] is None else "present"}))
finally:
    conn.close()
"""


def request(actor, method, path, body=None, token=None):
    headers = {"Accept": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    if body is not None:
        headers["Content-Type"] = "application/json"
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    try:
        with actor.session.open(Request(ORIGIN + path, data=data, method=method, headers=headers),
                                timeout=30) as response:
            result = json.load(response)
            status = response.status
    except HTTPError as error:
        with error:
            status = error.code
        raise RuntimeError(f"{method} {path}: HTTP {status}") from None
    code = result.get("code") if isinstance(result, dict) else None
    require(status == 200 and isinstance(result, dict) and result.get("success") is True,
            f"{method} {path}: unsuccessful application response ({code if type(code) is int else status})")
    return result


def session_state(actor, factory, token):
    path = f"/api/mobile/{factory}/demo-sandbox"
    capability = request(actor, "GET", path + "/capability", token=token)["data"]
    active = request(actor, "GET", path + "/active-session", token=token).get("data")
    require(isinstance(capability, dict) and capability.get("canRecover") is True
            and isinstance(capability.get("hasActiveSession"), bool), f"{factory} session status unavailable")
    return {"capability": capability, "active_session": None if active is None else "present"}


def authenticate(actor, password):
    factory, username, user_id = "LSMDEMO", "lsmdemo_admin", 1765
    result = request(actor, "POST", "/api/mobile/auth/unified-login",
                     {"username": username, "password": password})["data"]
    require((result["factoryId"], result["username"], result["userId"]) == (factory, username, user_id)
            and result.get("actorType") in (None, "FACTORY_USER"), f"{factory} login tenant mismatch")
    token = result["accessToken"]
    user = request(actor, "GET", "/api/mobile/auth/me", token=token)["data"]
    require((user["factoryId"], user["username"], user["id"], user["roleCode"])
            == (factory, username, user_id, "factory_super_admin"), f"{factory} account identity mismatch")
    return token, user


def read_sessions(actor, work, name):
    states = {"LSMDEMO": session_state(actor, "LSMDEMO", actor.bearer)}
    result = subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8",
                             PILOT["DB_HOST"], "python3 -"], input=F006_STATE, text=True,
                            capture_output=True, timeout=20)
    require(result.returncode == 0, f"F006 manager status probe failed with exit code {result.returncode}")
    states["F006"] = json.loads(result.stdout)
    save(work, name, states)
    capability = states["LSMDEMO"]["capability"]
    require(all(state["active_session"] is None for state in states.values())
            and capability.get("canStart") is True and capability["hasActiveSession"] is False,
            "Both slots must be idle and LSMDEMO must be available")


def snapshot(db):
    rows, = db.rows((HERE / "work-processes.sql").read_text(encoding="utf-8"))
    require(rows["outside"] and rows["local"], "Missing work-process tenant controls")
    return rows


def counts(rows):
    return {"total": len(rows), "live": sum(row["live"] for row in rows),
            "active": sum(row["active"] is True and row["live"] for row in rows),
            "active_including_deleted": sum(row["active"] is True for row in rows),
            "prefix_hits": sum(row["name"].startswith(MARKER) for row in rows)}


def batch_readback(actor):
    ids, pages, fields = set(), [], Counter()
    for page in range(1, 101):
        path = api_path("/processing/batches-with-clerk-wip", page=page, size=200)
        response = request(actor, "GET", path, token=actor.bearer)
        PILOT["sanity_check_tenant"](response)
        data = response["data"]
        keys = [row["id"] for row in data["content"]]
        total, total_pages = data["totalElements"], data["totalPages"]
        require(keys and all(keys) and len(keys) == len(set(keys)) and ids.isdisjoint(keys)
                and 1 <= page <= total_pages <= 100, "Invalid production batch pagination")
        require(not pages or (total, total_pages) == (pages[0]["total"], pages[0]["total_pages"]),
                "Production batch pagination changed during readback")
        ids.update(keys)
        hits = marker_fields(response)
        fields.update(hits)
        pages.append({"page": page, "rows": len(keys), "total": total, "total_pages": total_pages,
                      "hits": sum(hits.values())})
        if page == total_pages:
            require(len(ids) == total, "Production batch readback did not cover all rows")
            return {"rows": total, "hits": sum(fields.values()), "fields": dict(fields), "pages": pages}
    raise RuntimeError("Production batch pagination did not terminate")


def plan(rows, reviewed):
    cohort = {row["id"]: row["name"] for row in rows if row["name"].startswith(MARKER)}
    require(len(cohort) == 18 and cohort == {row["id"]: row["before"] for row in reviewed},
            "Live marker cohort differs from the 18 reviewed records")
    reserved = {row["name"] for row in rows}
    categories = {row["category"] for row in rows if row["live"] and row["category"]}
    changes = {}
    for row in rows:
        if row["id"] not in cohort:
            continue
        require(PROCESS_ID.fullmatch(row["id"]) and row["live"] and row["active"] is True and row["category"],
                "Target process is not a live, active, categorized LSMDEMO record")
        category_key = normalize_category(row["category"])
        require([category for category in categories if normalize_category(category) == category_key]
                == [row["category"]], "Existing category has ambiguous aliases")
        base = row["name"].removeprefix(MARKER)
        candidate = base
        suffix = 2
        while candidate in reserved:
            candidate = f"{base}（{suffix}）"
            suffix += 1
        require(candidate and len(candidate) <= 100 and MARKER not in candidate, "Invalid replacement name")
        reserved.add(candidate)
        changes[row["id"]] = {"processName": candidate, "processCategory": row["category"]}
    return changes


def normalize_category(value):
    return " ".join(unicodedata.normalize("NFKC", value).split()).lower()


def check_scan(scan):
    for database, report in scan.items():
        unexpected = {field: count for field, count in report["hits"].items()
                      if field not in display.EXEMPTIONS[database] or field == "work_processes.process_name"}
        require(not unexpected, f"Full scan found non-exempt fields in {database}: {unexpected}")


def check_current(actor, row):
    process_id = row["id"]
    path = PROCESSES + "/" + process_id
    current = request(actor, "GET", path, token=actor.bearer)["data"]
    PILOT["sanity_check_tenant"](current)
    require(current["id"] == process_id and current["processName"] == row["name"]
            and current["processCategory"] == row["category"] and current["lockVersion"] == row["version"],
            f"API process changed before write: {process_id}")
    return path


def sql_rename(db, legacy, commit):
    require(len(legacy) == 11 and all(PROCESS_ID.fullmatch(row["id"]) for row in legacy),
            "Legacy fallback does not match the reviewed 11-row scope")
    payload = display.literal(json.dumps(legacy, ensure_ascii=False))
    sql = (HERE / "rename-legacy.sql").read_text(encoding="utf-8")
    sql = sql.replace("__FINISH__", "COMMIT" if commit else "ROLLBACK").replace("__PLAN__", payload)
    changed, = db.rows(sql)
    expected = [{"id": row["id"], "name": row["new_name"], "version": row["version"] + 1,
                 "protected": row["protected"]} for row in legacy]
    require(changed == expected, "Legacy SQL readback differs from the reviewed names")
    return changed


def apply(work, actor, db, reviewed, user):
    require(not (work / "write-intent.json").exists(), "Prior write intent requires exact reconciliation")
    gateway = PILOT["gateway_check"]()
    before = snapshot(db)
    changes = plan(before["local"], reviewed)
    legacy = [{"id": row["id"], "old_name": row["name"], "new_name": changes[row["id"]]["processName"],
               "version": row["version"], "protected": row["protected"]}
              for row in before["local"] if row["id"] in changes and row["api_blocked"]]
    save(work, "backup", {**before, "counts": counts(before["local"]), "changes": changes,
                          "legacy_ids": [row["id"] for row in legacy]})
    scan = live.scan(db)
    save(work, "scan-before", scan)
    require(scan[live.DATABASES[0]]["hits"].get("work_processes.process_name") == len(changes),
            "Full scan does not match work-process count")
    batches = batch_readback(actor)
    save(work, "batches-before", batches)
    require(batches["hits"] > 0, "Production batch marker positive control did not fire")
    sql = (BASE / "p2-preflight.sql").read_text(encoding="utf-8")
    save(work, "facts-before", db.rows(sql, database=live.DATABASES[1]))
    read_sessions(actor, work, "sessions-before")
    for row in before["local"]:
        if row["id"] in changes:
            check_current(actor, row)
    rolled_back = sql_rename(db, legacy, commit=False)
    require(snapshot(db) == before, "Work-process records changed after backup")
    save(work, "legacy-dry-run", {"rolled_back": True, "rows": rolled_back})
    intent = {"started": int(datetime.now(timezone.utc).timestamp()), "gateway": gateway,
              "actor": user["id"], "api_acknowledged_ids": []}
    save(work, "write-intent", intent)
    for row in before["local"]:
        process_id = row["id"]
        if process_id not in changes or row["api_blocked"]:
            continue
        path = check_current(actor, row)
        result = request(actor, "PUT", path, changes[process_id], token=actor.bearer)["data"]
        PILOT["sanity_check_tenant"](result)
        require(result["id"] == process_id and result["processName"] == changes[process_id]["processName"],
                f"Work-process update acknowledgement mismatch: {process_id}")
        intent["api_acknowledged_ids"].append(process_id)
        save(work, "write-intent", intent)
    require(len(intent["api_acknowledged_ids"]) == 7, "The work-process API did not confirm all seven eligible rows")
    save(work, "legacy-commit", sql_rename(db, legacy, commit=True))
    after = snapshot(db)
    save(work, "after", {**after, "counts": counts(after["local"])})
    observed = {row["id"]: row for row in after["local"]}
    require(len(observed) == len(before["local"]) and after["outside"] == before["outside"],
            "Work-process count or other-tenant fingerprint changed")
    for row in before["local"]:
        process_id = row["id"]
        expected = row.copy()
        if process_id in changes:
            expected.update(name=changes[process_id]["processName"], version=row["version"] + 1)
        require(observed.get(process_id) == expected, f"Work-process database readback differs: {process_id}")
    require(counts(after["local"])["prefix_hits"] == 0, "Work-process prefixes remain")
    batches_after = batch_readback(actor)
    save(work, "batches-after", batches_after)
    scan_before_etl = live.scan(db)
    save(work, "scan-before-etl", scan_before_etl)
    check_scan(scan_before_etl)
    require(batches_after["hits"] == 0, "Production batch readback still has marker hits")

    expansion = runpy.run_path(str(BASE / "p2r3-expand.py"))["Expansion"]
    actor.smartbi = MethodType(expansion.smartbi, actor)
    save(work, "etl", expansion.refresh_etl(actor, "p2r7-r2-final-etl"))
    facts = db.rows(sql, database=live.DATABASES[1])
    save(work, "facts-after", facts)
    scan_after = live.scan(db)
    save(work, "scan-after", scan_after)
    variables = {"started": intent["started"], "admin": user["id"], "finance": user["id"]}
    operations, = db.rows((BASE / "p2r4/audit.sql").read_text(encoding="utf-8"), variables)
    llm, = db.rows((BASE / "p2r2-side-effects.sql").read_text(encoding="utf-8"), variables,
                   database=live.DATABASES[1])
    save(work, "side-effects", {"operations": operations, "llm": llm})
    check_scan(scan_after)
    fact_rows = [row for row in facts if row["kind"] == "smartbi_baseline"]
    require(len(fact_rows) == 3 and all(row["rows"] > 0 for row in fact_rows), "Missing SmartBI fact readback")
    require(operations["notification_rows"] == operations["task_actor_cross_tenant_audit_rows"] == llm["count"] == 0,
            "Production side-effect audit detected a breach")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--confirm", choices=(TASK,))
    args = parser.parse_args()
    root = args.work
    work = root / "p2r7-r2"
    work.mkdir(exist_ok=True)
    save(work, "master-sample", read(root / "master-sample.json"))
    if not (work / "p2-created-ids.json").exists():
        save(work, "p2-created-ids", {"factory_id": "LSMDEMO", "ids": [], "chains": {}})
    env = env_values(args.env)
    actor = PILOT["Pilot"](work, datetime.now(timezone.utc).date(), 97, bool(args.confirm))
    actor.bearer, user = authenticate(actor, env["TEST_F006_ADMIN_PASS"])
    save(work, "tenant", {key: user[key] for key in ("factoryId", "id", "roleCode")})
    try:
        if args.confirm:
            reviewed = read(root / "RECEIPT-P2.json")["p2r7"]["rename"]["proposed_only"]
            with live.ScopedDatabase(PILOT["DB_HOST"]) as db:
                apply(work, actor, db, reviewed, user)
        else:
            read_sessions(actor, work, "sessions-check")
            with live.ScopedDatabase(PILOT["DB_HOST"]) as db:
                before = snapshot(db)
                reviewed = read(root / "RECEIPT-P2.json")["p2r7"]["rename"]["proposed_only"]
                changes = plan(before["local"], reviewed)
                check_current(actor, next(row for row in before["local"] if row["id"] in changes))
                print(json.dumps(counts(before["local"])))
    finally:
        if args.confirm:
            read_sessions(actor, work, "sessions-final")


if __name__ == "__main__":
    main()
