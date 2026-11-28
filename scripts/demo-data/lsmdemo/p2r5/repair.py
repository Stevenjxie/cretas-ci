"""Inspect and reconcile the scoped P2R5 production data repair."""

import argparse
import hashlib
import json
import runpy
import subprocess
import sys
from datetime import date, datetime, timezone
from pathlib import Path
from types import MethodType
from urllib.error import HTTPError
from urllib.request import Request

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
sys.path[:0] = [str(BASE), str(BASE / "p2r4")]
from run import PILOT, env_values, login, require, save_evidence
from p2r3_db import ScopedDatabase
import names

ORIGIN = PILOT["ORIGIN"]
FACTORY = "LSMDEMO"
APPLICATION = "/api/mobile/" + FACTORY
SMARTBI = "/smartbi-api/api/smartbi"
ATTENDANCE = "startDate=2026-10-29&endDate=2026-11-28"
DATE_RANGE = "startDate=2026-06-01&endDate=2026-11-27"
PAGE_RANGE = "page=1&size=50"
DISPLAY_FIELDS = {
    "productName", "productTypeName", "materialName", "materialTypeName", "counterpartyName",
    "supplierName", "customerName", "skuName", "name", "remarks", "remark", "reopenReason",
    "processName", "cancelReason", "reason", "description", "notes", "summary", "resolutionNote",
}


def sql(name):
    return (HERE / (name + ".sql")).read_text(encoding="utf-8")


def open_actor(root, env_path, apply=False):
    work = root / "p2r5"
    work.mkdir(exist_ok=True)
    save_evidence(work, "master-sample", json.loads((root / "master-sample.json").read_text(encoding="utf-8-sig")))
    manifest = work / "p2-created-ids.json"
    if not manifest.exists():
        save_evidence(work, "p2-created-ids", {"factory_id": FACTORY, "ids": [], "chains": {}})
    actor = PILOT["Pilot"](work, date(2026, 11, 27), 95, apply)
    user = login(actor, env_values(env_path), "factory_super_admin", "lsmdemo_admin", "TEST_F006_ADMIN_PASS")
    save_evidence(work, "tenant", {"factoryId": user["factoryId"], "id": user["id"], "role": user["roleCode"]})
    return work, actor, user


def get(actor, path):
    require(path.startswith((APPLICATION + "/", SMARTBI + "/")), "GET outside the P2R5 API scope")
    request = Request(ORIGIN + path, headers={"Accept": "application/json", "Authorization": "Bearer " + actor.bearer})
    try:
        with actor.session.open(request, timeout=20) as response:
            status = response.status
            body = json.load(response)
    except HTTPError as error:
        status = error.code
        try:
            body = json.load(error)
        except (UnicodeError, ValueError):
            body = {}
    if isinstance(body, dict) and "success" in body:
        if not body["success"]:
            return {"status": status, "code": body.get("code"), "success": False}, None
        body = body.get("data")
    if status != 200:
        detail = body.get("detail") if isinstance(body, dict) else None
        safe_detail = detail if status == 503 and isinstance(detail, str) and detail.startswith(
            ("Capability layer not enabled for factory=LSMDEMO", "Database pool not initialized")) else None
        return {"status": status, "detail": safe_detail, "success": False}, None
    PILOT["sanity_check_tenant"](body)
    return {"status": status, "success": True}, body


def recall_summary(row):
    trace = row.get("trace") or {}
    return {
        "id": row.get("id"), "eventCode": row.get("eventCode"), "batchId": row.get("batchId"),
        "status": row.get("status"), "trace_status": trace.get("status"), "trace_reason": trace.get("reason"),
        "trace_finished_ids": [entry.get("id") for entry in trace.get("finishedBatches") or []],
        "scope_ids": [entry.get("id") for entry in row.get("scopedBatches") or []],
        "shipment_ids": [entry.get("shipmentId") for entry in row.get("shipments") or []],
        "scope_incomplete": row.get("scopeIncomplete"), "transfer": trace.get("transfer"),
    }


def probes(actor, trace_batch_number):
    recalls_path = APPLICATION + "/quality-recalls"
    recalls_status, recall_rows = get(actor, recalls_path)
    require(recalls_status["success"] and isinstance(recall_rows, list), "Scoped recall list unavailable")
    result = {"recalls": {"path": recalls_path, **recalls_status,
                          "readback": [recall_summary(row) for row in recall_rows],
                          "display_hits": display_hits(recall_rows)}}
    routes = {
        "label_counts": (APPLICATION + "/label-qc/tasks/status-counts", lambda row: row),
        "label_pending": (APPLICATION + "/label-qc/tasks?statuses=NEEDS_REVIEW,ANALYSIS_FAILED&page=1&size=20", page),
        "label_screening": (APPLICATION + "/label-qc/tasks?statuses=QUEUED,ANALYZING&page=1&size=20", page),
        "label_completed": (APPLICATION + "/label-qc/tasks?statuses=AUTO_PASSED,REVIEWED&page=1&size=20", page),
        "attendance": (APPLICATION + "/timeclock/admin/statistics?" + ATTENDANCE, lambda row: row),
        "attendance_list": (APPLICATION + "/timeclock/admin/history?" + ATTENDANCE + "&page=1&size=20", page),
        "smartbi_capability": (SMARTBI + "/capability/" + FACTORY, lambda row: {"fields": row.get("available_fields")}),
        "smartbi_sales": (SMARTBI + "/factory-overview/sales", lambda row: {
            "keys": sorted(row), "customers": len(row.get("topCustomers") or []),
            "products": len(row.get("topProducts") or []),
        }),
        "dashboard": (APPLICATION + "/smart-bi/dashboard/executive/custom?" + DATE_RANGE,
                      lambda row: {"kpis": len(row.get("kpiCards") or []), "charts": sorted(row.get("charts") or {}),
                                   "rankings": sorted(row.get("rankings") or {})}),
    }
    for row in recall_rows:
        recall_id, batch_id = row.get("id"), row.get("batchId")
        if row["status"] != "COMPLETED":
            continue
        require(isinstance(recall_id, int) and isinstance(batch_id, int), "Invalid completed recall identifiers")
        base = APPLICATION + "/quality-recalls"
        routes[f"recall_{recall_id}"] = (f"{base}/{recall_id}", recall_summary)
        routes[f"recall_preview_{batch_id}"] = (f"{base}/preview?batchId={batch_id}", recall_summary)
        routes[f"recall_followup_{recall_id}"] = (f"{base}/{recall_id}/follow-up",
                                                  lambda row: {"completed": row.get("completed")})
    business_routes = {
        "purchase_orders": "/purchase/orders?" + PAGE_RANGE,
        "sales_orders": "/sales/orders?" + PAGE_RANGE,
        "production_batches": "/processing/batches-with-clerk-wip?" + PAGE_RANGE,
        "finished_goods": "/sales/finished-goods?" + PAGE_RANGE,
        "accounting_periods": "/finance/accounting-periods",
        "receivables": "/finance/receivable-items?" + PAGE_RANGE,
        "vouchers": "/finance/vouchers?" + PAGE_RANGE,
        "inventory_ledger": "/inventory/ledger?" + DATE_RANGE,
        "material_batches": "/material-batches?" + PAGE_RANGE,
        "stock_summary": "/material-batches/stock-summary",
        "cost_anomalies": "/cost-deviation-cases?openOnly=false",
        "price_trend_materials": "/raw-material-types/active",
        "indicators": "/indicators",
        "quality": "/processing/quality/inspections?" + PAGE_RANGE,
        "trace_full": "/traceability/full/" + trace_batch_number,
        "production_cost": "/production/cost-summary?" + DATE_RANGE,
        "smartbi_query_templates": "/smart-bi/query-templates",
    }
    routes.update({key: (APPLICATION + path, brief) for key, path in business_routes.items()})
    routes["smartbi_cost_structure"] = (SMARTBI + "/factory/cost-structure?" + DATE_RANGE, brief)
    for name, (path, summarize) in routes.items():
        status, body = get(actor, path)
        result[name] = {"path": path, **status}
        if body is not None:
            result[name]["readback"] = summarize(body)
            result[name]["display_hits"] = display_hits(body)
    return result


def brief(body):
    if isinstance(body, list):
        return {"rows": len(body)}
    if isinstance(body, dict):
        if isinstance(body.get("content"), list):
            return {"rows": len(body["content"]), "total": body.get("totalElements")}
        return {"keys": sorted(body), "list_sizes": {key: len(value) for key, value in body.items()
                                                     if isinstance(value, list)}}
    return {"present": bool(body)}


def display_hits(body):
    if isinstance(body, list):
        return sum(display_hits(item) for item in body)
    if isinstance(body, dict):
        return sum(
            int(bool(names.MATCH.search(value))) if key in DISPLAY_FIELDS and isinstance(value, str)
            else display_hits(value) for key, value in body.items()
        )
    return 0


def page(row):
    return {"total": row.get("totalElements"), "ids": [entry.get("id") for entry in row.get("content") or []]}


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def audit_baseline(work, db, user):
    if (work / "window.json").exists():
        return
    start = int(datetime.now(timezone.utc).timestamp())
    gateway = PILOT["gateway_check"]()
    save_evidence(work, "counts-before", count_snapshot(db))
    save_evidence(work, "smartbi-before", db.rows((BASE / "p2-preflight.sql").read_text(encoding="utf-8"),
                                                 database="smartbi_prod_db"))
    save_evidence(work, "window", {"started_unix": start, "actor": user["id"], "notification_gateway": gateway})


def count_snapshot(db):
    baseline = db.rows((BASE / "p2-preflight.sql").read_text(encoding="utf-8"))
    additional = db.rows((BASE / "p2r4" / "counts.sql").read_text(encoding="utf-8"))
    categories = {row["module"]: {"tenant": row["tenant_rows"], "other": row["non_target_rows_by_factory"],
                                 "unowned": row["unowned_rows"]}
                  for row in baseline if row["kind"] == "module"}
    categories.update({"table:" + row["table"]: {
        "tenant": row["rows"].get(FACTORY, 0),
        "other": {key: value for key, value in row["rows"].items() if key not in (FACTORY, "<unowned>")},
        "unowned": row["rows"].get("<unowned>", 0),
    } for row in additional})
    leaf = db.rows("""BEGIN READ ONLY;
SELECT format('SELECT jsonb_build_object(''table'', %L, ''factory'', factory_id, ''rows'', count(*))
    FROM public.%I GROUP BY factory_id', name, name)
FROM unnest(ARRAY['label_qc_tasks','label_qc_photos','label_qc_annotations','attachments']) name
WHERE to_regclass('public.' || name) IS NOT NULL
\\gexec
ROLLBACK;""")
    for row in leaf:
        entry = categories.setdefault("table:" + row["table"], {"tenant": 0, "other": {}, "unowned": 0})
        if row["factory"] == FACTORY:
            entry["tenant"] = row["rows"]
        elif row["factory"] is None:
            entry["unowned"] = row["rows"]
        else:
            entry["other"][row["factory"]] = row["rows"]
    for table in ("label_qc_tasks", "label_qc_photos", "label_qc_annotations", "attachments"):
        categories.setdefault("table:" + table, {"tenant": 0, "other": {}, "unowned": 0})
    return categories


def snapshots(work, db, apply):
    backup = work / "display-backup.json"
    if not apply:
        masters = [row for row in db.rows(sql("sources")) if row["kind"] == "master"]
        rows = names.plan(names.lookup(db), masters)
        require(rows, "No display hits were found")
        require(not (work / "display-commit.json").exists(), "P2R5 display repair already recorded a commit")
        save_evidence(work, "display-backup", rows)
        save_evidence(work, "display-before-counts", names.column_counts(rows))
        print(json.dumps({"rows": len(rows), "field_counts": names.column_counts(rows)}, ensure_ascii=True))
        return
    rows = read(backup)
    if (work / "display-commit.json").exists():
        require(not names.lookup(db), "Display markers returned after the recorded commit")
        return
    # Check the backup matches a fresh live snapshot before issuing DML. The transaction
    # repeats this check on the locked updates and fails on any changed candidate.
    masters = [row for row in db.rows(sql("sources")) if row["kind"] == "master"]
    live_plan = names.plan(names.lookup(db), masters)
    require(live_plan == rows, "The scoped data changed after backup. Reconcile before applying.")
    save_evidence(work, "display-intent", {"rows": len(rows), "before_counts": names.column_counts(rows),
                                           "backup_sha256": hashlib.sha256(backup.read_bytes()).hexdigest(),
                                           "transaction": "repeatable read"})
    result = db.rows(names.transaction(rows, True))
    require(sum(row.get("rows", 0) for row in result) == len(rows)
            and result[-1].get("outside_affected_tables_unchanged"), "Unexpected display transaction result")
    save_evidence(work, "display-commit", result)
    after = names.lookup(db)
    save_evidence(work, "display-after-counts", {
        field: sum(row["table"] == field.split(".")[0] and
                   names.MATCH.search(row["before"].get(field.split(".")[1]) or "") is not None for row in after)
        for field in names.column_counts(rows)
    })
    require(not after, "Scoped display markers remain after the repair")


def final(work, actor, db, user, trigger):
    if trigger:
        require((work / "display-commit.json").exists(), "Display transaction has not been reconciled")
        require((work / "label-readback.json").exists() and len(read(work / "label-readback.json")) == 4,
                "Label writes have not been reconciled")
        expansion = runpy.run_path(str(BASE / "p2r3-expand.py"))["Expansion"]
        actor.smartbi = MethodType(expansion.smartbi, actor)
        checkpoint = expansion.refresh_etl(actor, "p2r5-final-etl")
        save_evidence(work, "etl", checkpoint)
    trace_batch_number = db.rows(sql("label_candidates"))[0]["batch_number"]
    require(PILOT["ID"].fullmatch(trace_batch_number), "Unsafe trace batch path")
    results = probes(actor, trace_batch_number)
    save_evidence(work, "api-after", results)
    save_evidence(work, "survey-after", db.rows(sql("survey")))
    facts = db.rows((BASE / "p2-preflight.sql").read_text(encoding="utf-8"), database="smartbi_prod_db")
    save_evidence(work, "smartbi-after", facts)
    cohort = [row for row in facts if row["kind"] == "smartbi_baseline"]
    require(len(cohort) == 3 and all(row["rows"] > 0 and row["first_date"] == "2026-06-01"
                                 and row["last_date"] >= "2026-11-27" for row in cohort),
            "The post-ETL facts lack the requested date range")
    save_evidence(work, "counts-after", count_snapshot(db))
    window = read(work / "window.json")
    require(window["actor"] == user["id"], "Final audit actor changed")
    audit, = db.rows((BASE / "p2r4" / "audit.sql").read_text(encoding="utf-8"),
                     {"started": window["started_unix"], "admin": user["id"], "finance": user["id"]})
    llm, = db.rows((BASE / "p2r2-side-effects.sql").read_text(encoding="utf-8"),
                   {"started": window["started_unix"]}, database="smartbi_prod_db")
    before, after = read(work / "counts-before.json"), read(work / "counts-after.json")
    require(before.keys() == after.keys(), "Main count audit changed its table scope")
    outside = {key: {"before": before[key]["other"], "after": after[key]["other"],
                     "unowned_before": before[key]["unowned"], "unowned_after": after[key]["unowned"]}
               for key in before if (before[key]["other"], before[key]["unowned"]) !=
               (after[key]["other"], after[key]["unowned"])}
    tenant = {key: {"before": before[key]["tenant"], "after": after[key]["tenant"]} for key in before}
    save_evidence(work, "audit", {"counts": tenant, "all_other_counts_unchanged": not outside,
                                "outside_differences": outside, "operation_and_notify": audit, "llm": llm})
    require(audit["new_audit_rows"] > 0 and audit["notification_rows"] == 0
            and audit["task_actor_cross_tenant_audit_rows"] == 0
            and llm["count"] == 0, "P2 stop condition: notification, cross-tenant operation or LLM activity")
    print(json.dumps({"api_status": {key: value["status"] for key, value in results.items()},
                      "outside_count_differences": sorted(outside), "llm_calls": llm["count"],
                      "notifications": audit["notification_rows"]}, ensure_ascii=True))


def material_cache(work, actor, db, apply):
    path = APPLICATION + "/raw-material-types/active"
    status, raw = get(actor, path)
    require(status["success"] and isinstance(raw, list) and raw, "Active material list unavailable")
    before = display_hits(raw)
    if apply and before:
        require((work / "display-commit.json").exists() and not names.lookup(db),
                "Confirm the scoped database text before evicting its cache")
        # Spring RedisCacheManager stores materialTypes by factoryId. The Lua command
        # verifies an expiring string and unlinks a single literal tenant key.
        lua = (
            'local ttl=redis.call("TTL",KEYS[1]); '
            'if ttl<=0 or redis.call("TYPE",KEYS[1]).ok~="string" then return {ttl,0}; end; '
            'return {ttl,redis.call("UNLINK",KEYS[1])};'
        )
        command = f"redis-cli --raw -h 127.0.0.1 -p 6379 -n 0 EVAL '{lua}' 1 materialTypes::LSMDEMO"
        result = subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", PILOT["DB_HOST"], command],
                                check=True, capture_output=True, text=True, timeout=20)
        ttl, evicted = (int(value) for value in result.stdout.splitlines())
        require(ttl > 0 and evicted == 1, "Expected one exact LSMDEMO cache entry to be evicted")
        status, fresh = get(actor, path)
        require(status["success"] and isinstance(fresh, list) and len(fresh) == len(raw)
                and display_hits(fresh) == 0, "Factory material list still disagrees with PostgreSQL")
        save_evidence(work, "material-cache", {"key": "materialTypes::LSMDEMO", "previous_ttl_seconds": ttl,
            "evicted": evicted, "before": {"rows": len(raw), "display_hits": before},
            "after": {"rows": len(fresh), "display_hits": display_hits(fresh), **status}})
    else:
        print(json.dumps({"material_list_rows": len(raw), "display_hits": before}))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--stage", choices=("inspect", "names", "labels", "final", "material-cache"), default="inspect")
    parser.add_argument("--apply", choices=("LSMDEMO-P2R5",))
    args = parser.parse_args()
    require(not args.apply or args.stage != "inspect", "The inspect stage is read-only")
    work, actor, user = open_actor(args.work, args.env, bool(args.apply))
    require(args.stage != "inspect" or not (work / "display-commit.json").exists(),
            "Keep the original pre-write inspection evidence")
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        if args.stage == "names":
            if args.apply:
                audit_baseline(work, db, user)
            snapshots(work, db, bool(args.apply))
            return
        if args.stage == "labels":
            import labels

            candidates = db.rows(sql("label_candidates"))
            require(len(candidates) == 4 and len({row["batch_id"] for row in candidates}) == 4,
                    "Expected four exact demo label cohorts")
            if args.apply:
                require((work / "display-commit.json").exists(), "Complete display correction before creating label tasks")
                require(read(work / "label-candidates.json") == candidates, "The label candidates changed after preview")
                audit_baseline(work, db, user)
                labels.seed(work, actor, user, db, candidates, sql("label_pending"), APPLICATION, ORIGIN,
                            require, PILOT["atomically_write"], save_evidence)
            else:
                save_evidence(work, "label-candidates", candidates)
            return
        if args.stage == "final":
            final(work, actor, db, user, bool(args.apply))
            return
        if args.stage == "material-cache":
            material_cache(work, actor, db, bool(args.apply))
            return
        save_evidence(work, "survey", db.rows(sql("survey")))
        save_evidence(work, "diagnose", db.rows(sql("diagnose")))
        save_evidence(work, "sources", db.rows(sql("sources")))
        trace_batch_number = db.rows(sql("label_candidates"))[0]["batch_number"]
    require(PILOT["ID"].fullmatch(trace_batch_number), "Unsafe trace batch path")
    save_evidence(work, "api-before", probes(actor, trace_batch_number))


if __name__ == "__main__":
    main()
