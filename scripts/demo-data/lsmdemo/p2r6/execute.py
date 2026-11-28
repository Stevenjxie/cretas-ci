"""Run the backed-up P2R6 production display repair and its acceptance gate."""

import argparse
import hashlib
import json
import runpy
from collections import Counter
from datetime import date, datetime, timezone
from pathlib import Path
from types import MethodType
from urllib.parse import quote, urlencode

import inspect_live as live
import display
from inspect_live import DATABASES, MARKER, PILOT, ScopedDatabase, require, save_evidence

# inspect_live imports the P2R5 repair helpers from their original module.
from repair import APPLICATION, count_snapshot, get
from run import env_values, login, read


BASE = Path(__file__).resolve().parents[1]
TASK = "LSMDEMO-DATA-1128-P2R6"


def open_actor(work, env, apply):
    save_evidence(work, "master-sample", read(work.parent / "master-sample.json"))
    if not (work / "p2-created-ids.json").exists():
        save_evidence(work, "p2-created-ids", {"factory_id": "LSMDEMO", "ids": [], "chains": {}})
    actor = PILOT["Pilot"](work, date(2026, 11, 28), 96, apply)
    user = login(actor, env_values(env), "factory_super_admin", "lsmdemo_admin", "TEST_F006_ADMIN_PASS")
    proof = {"factoryId": user["factoryId"], "role": user["roleCode"], "id": user["id"]}
    require(proof == read(work / "tenant.json"), "Actor differs from the initial scanned tenant")
    return actor, user


def provenance(db):
    sales = db.rows("""BEGIN READ ONLY;
SELECT jsonb_build_object('upload_id', upload_id, 'rows', count(*),
       'same_id_and_name', count(*) FILTER (WHERE product_id = product_name),
       'distinct_product_ids', count(DISTINCT product_id))
FROM public.smart_bi_sales_data WHERE factory_id = 'LSMDEMO' AND product_name LIKE '%演示·%'
GROUP BY upload_id ORDER BY upload_id;
ROLLBACK;""")
    uploaded = db.rows("""BEGIN READ ONLY;
SELECT jsonb_build_object('upload_id', d.upload_id, 'rows', count(*),
       'category_in_raw_data', count(*) FILTER (WHERE EXISTS (SELECT FROM jsonb_each_text(d.row_data) f
                                                               WHERE f.value = d.category)))
FROM public.smart_bi_dynamic_data d WHERE d.factory_id = 'LSMDEMO' AND d.category LIKE '%演示·%'
GROUP BY d.upload_id ORDER BY d.upload_id;
ROLLBACK;""", database=DATABASES[1])
    workflow = db.rows("""BEGIN READ ONLY;
SELECT jsonb_build_object('id', id, 'name', process_name, 'active', is_active)
FROM public.work_processes WHERE factory_id = 'LSMDEMO' AND process_name LIKE '%演示·%' ORDER BY id;
ROLLBACK;""")
    return {"sales": sales, "uploaded": uploaded, "workflow": workflow}


def cohort(db):
    # Prefer rows whose product_name or linked shipment actually had the marker.
    return db.rows("""BEGIN READ ONLY;
SELECT jsonb_build_object('id', b.id, 'number', b.batch_number, 'shipment_hit',
          EXISTS (SELECT FROM public.shipment_records s WHERE s.factory_id = 'LSMDEMO'
                  AND s.batch_number = b.batch_number AND s.product_name LIKE '%演示·%'),
          'batch_hit', b.product_name LIKE '%演示·%')
FROM public.production_batches b WHERE b.factory_id = 'LSMDEMO' AND b.deleted_at IS NULL
 AND (b.product_name LIKE '%演示·%' OR EXISTS (SELECT FROM public.shipment_records s
      WHERE s.factory_id = 'LSMDEMO' AND s.batch_number = b.batch_number AND s.product_name LIKE '%演示·%'))
ORDER BY b.id;
ROLLBACK;""")


def marker_hits(value):
    return sum(marker_fields(value).values())


def marker_fields(value):
    hits = Counter()

    def visit(item, path):
        if isinstance(item, str) and MARKER in item:
            hits[path] += item.count(MARKER)
        elif isinstance(item, list):
            for entry in item:
                visit(entry, path + "[]")
        elif isinstance(item, dict):
            for key, entry in item.items():
                visit(entry, f"{path}.{key}")

    visit(value, "$")
    return hits


def api_path(route, **params):
    return APPLICATION + route + ("?" + urlencode(params) if params else "")


def api_readback(actor, specimens):
    summary = {}
    for name, route, identifier in (("production", "/processing/batches-with-clerk-wip", "id"),
                                    ("trace_list", "/traceability", "batchNumber")):
        identifiers = set()
        pages = []
        fields = Counter()
        next_page = 1
        while True:
            path = api_path(route, page=next_page, size=200)
            status, body = get(actor, path)
            require(status["success"] and isinstance(body, dict) and isinstance(body.get("content"), list),
                    f"{name} page {next_page} failed")
            rows = body["content"]
            total, total_pages = body["totalElements"], body["totalPages"]
            require(0 < next_page <= total_pages <= 100 and rows, f"Empty or unexpected page in {name}")
            if pages:
                require((total, total_pages) == (pages[0]["total"], pages[0]["total_pages"]),
                        f"Pagination snapshot changed in {name}")
            keys = [row.get(identifier) for row in rows]
            require(all(keys) and len(set(keys)) == len(keys) and identifiers.isdisjoint(keys),
                    f"Incomplete or duplicate IDs in {name} page {next_page}")
            identifiers.update(keys)
            page_fields = marker_fields(rows)
            fields.update(page_fields)
            pages.append({"path": path, "status": status["status"], "rows": len(rows), "total": total,
                          "total_pages": total_pages, "hits": sum(page_fields.values())})
            if next_page == total_pages:
                break
            next_page += 1
        require(len(identifiers) == total, f"Pagination did not cover {name} rows")
        summary[name] = {"rows": total, "hits": sum(fields.values()), "fields": fields, "pages": pages}

    traces = [trace for specimen in specimens for trace in trace_readback(actor, specimen)]
    return {**summary, "traces": traces}


def trace_readback(actor, specimen):
    full = api_path("/traceability/full/" + quote(specimen["number"], safe=""))
    impact = api_path(f"/traceability/impact/PRODUCTION_BATCH/{int(specimen['id'])}")
    traces = []
    for direction, path in (("backward", full), ("forward", impact)):
        status, body = get(actor, path)
        linked = False
        if status["success"] and isinstance(body, dict):
            keys = ("production", "lineage") if direction == "backward" else (
                "productionBatches", "finishedBatches", "shipments", "lineage")
            linked = any(body.get(key) for key in keys)
        traces.append({"direction": direction, "path": path, "status": status["status"], "linked": linked,
                       "hits": marker_hits(body) if linked else None,
                       "list_counts": {key: len(value) for key, value in (body or {}).items()
                                       if isinstance(value, list)} if isinstance(body, dict) else {}})
    return traces


def probe(work, actor):
    candidates = read(work / "trace-candidates.json")
    require(len(candidates) >= 6, "Expected an affected trace cohort")
    specimens = candidates[:3] + candidates[-3:]
    results = api_readback(actor, specimens)
    save_evidence(work, "api-before", results)
    accepted = []
    for index, specimen in enumerate(specimens):
        readbacks = results["traces"][2 * index: 2 * index + 2]
        if all(row["linked"] for row in readbacks):
            accepted.append(specimen)
    require(accepted, "No affected specimen has nonempty traces in both directions")
    save_evidence(work, "trace-specimens", accepted)


def prepare(work, db, user):
    require(not (work / "display-backup.json").exists(), "Preserve the original plan and dry run")
    initial = read(work / "scan-before.json")
    require(initial[DATABASES[0]]["hits"] == read(work / "organizer-rescan.json"),
            "The catalog scan and organizer's scan disagree")
    require(live.scan(db) == initial, "Scan counts changed since inspection")
    source = provenance(db)
    save_evidence(work, "provenance", source)
    save_evidence(work, "trace-candidates", cohort(db))
    affected = {database: display.plan(display.lookup(db, database)) for database in DATABASES}
    require({database: display.column_counts(rows) for database, rows in affected.items()}
            == display.unexpected_hits(initial), "Full scan has unexpected hits or backup is incomplete")
    save_evidence(work, "display-backup", affected)
    save_evidence(work, "scope-before", scope(db))
    PILOT["gateway_check"]()
    for database, rows in affected.items():
        result = db.rows(display.transaction(database, rows, False), database=database)
        check_transaction(result, rows)
        save_evidence(work, f"dry-run-{database}", result)
    require(live.scan(db) == initial, "Dry run changed the live scan")
    save_evidence(work, "dry-run-verified", {"factory": user["factoryId"], "rolled_back": True})


def check_transaction(result, rows):
    require(result and result[-1] == {"outside_unchanged": True}
            and sum(row.get("rows", 0) for row in result) == len(rows)
            and all(row["protected_fields_unchanged"] for row in result[:-1]),
            "Transaction result did not prove backed-up rows and protected fields")


def scope(db):
    main = count_snapshot(db)
    return {"main": {key: {"other": row["other"], "unowned": row["unowned"]} for key, row in main.items()},
            **{database: sorted(display.outside(db, database), key=lambda row: (row["table"], row["tenant"]))
               for database in DATABASES}}


def apply(work, db, actor, user):
    require(read(work / "dry-run-verified.json")["rolled_back"], "Missing verified rollback dry run")
    require(read(work / "trace-specimens.json"), "Missing live positive trace control")
    require(not (work / "write-intent.json").exists(), "A prior production intent needs exact readback before replay")
    initial = read(work / "scan-before.json")
    require(live.scan(db) == initial and live.catalog(db, initial) == read(work / "catalog.json"),
            "Database counts or key/trigger catalog changed since inspection")
    backup = work / "display-backup.json"
    affected = read(backup)
    require(all(display.plan(display.lookup(db, database)) == affected[database] for database in DATABASES),
            "Live rows no longer match the backup")
    require(scope(db) == read(work / "scope-before.json"), "Other tenant counts changed before the write")
    source = read(work / "provenance.json")
    baseline = read(work / "sandbox-baseline-verified.json")
    active_names = {(row["id"], row["name"]) for row in source["workflow"] if row["active"]}
    require(baseline["tenant"] == "LSMDEMO" and len(baseline["processes"]) == 6
            and all((row["id"], row["name"]) in active_names for row in baseline["processes"]),
            "Sandbox process-name evidence did not match the live cohort")
    require(all(row["upload_id"] for row in source["sales"] + source["uploaded"]),
            "SmartBI hits include unclassified non-upload records")
    save_evidence(work, "smartbi-facts-before", db.rows((BASE / "p2-preflight.sql").read_text(encoding="utf-8"),
                                                       database=DATABASES[1]))
    gateway = PILOT["gateway_check"]()
    save_evidence(work, "write-intent", {"actor": user["id"], "started_unix": int(datetime.now(timezone.utc).timestamp()),
                                         "gateway": gateway, "backup_sha256": hashlib.sha256(backup.read_bytes()).hexdigest()})
    for database, rows in affected.items():
        result = db.rows(display.transaction(database, rows, True), database=database)
        check_transaction(result, rows)
        save_evidence(work, f"commit-{database}", result)
    before_etl = live.scan(db)
    save_evidence(work, "scan-before-etl", before_etl)
    require_clean(work, before_etl)
    require(scope(db) == read(work / "scope-before.json"), "Other tenant counts changed across the write")
    expansion = runpy.run_path(str(BASE / "p2r3-expand.py"))["Expansion"]
    actor.smartbi = MethodType(expansion.smartbi, actor)
    save_evidence(work, "etl", expansion.refresh_etl(actor, "p2r6-final-etl"))


def require_clean(work, inventory):
    require(not any(display.unexpected_hits(inventory).values()), "Full-scan gate detected non-exempt hits")
    before = read(work / "scan-before.json")
    require(all({field: report["hits"].get(field, 0) for field in display.EXEMPTIONS[database]}
                == {field: before[database]["hits"].get(field, 0) for field in display.EXEMPTIONS[database]}
                for database, report in inventory.items()), "Exempt evidence or identifiers changed")


def verify(work, db, actor, user):
    inventory = live.scan(db)
    save_evidence(work, "scan-after", inventory)
    original = live.original_scan(db, work.parent)
    save_evidence(work, "organizer-rescan-after", original)
    facts = db.rows((BASE / "p2-preflight.sql").read_text(encoding="utf-8"), database=DATABASES[1])
    save_evidence(work, "smartbi-facts-after", facts)
    specimens = read(work / "trace-specimens.json")
    require(specimens, "No positive traceability cohort selected")
    save_evidence(work, "api-after", api_readback(actor, specimens))
    after_scope = scope(db)
    save_evidence(work, "scope-after", after_scope)
    intent = read(work / "write-intent.json")
    require(intent["actor"] == user["id"], "Audit actor differs")
    variables = {"started": intent["started_unix"], "admin": user["id"], "finance": user["id"]}
    audit, = db.rows((BASE / "p2r4/audit.sql").read_text(encoding="utf-8"), variables)
    llm, = db.rows((BASE / "p2r2-side-effects.sql").read_text(encoding="utf-8"), variables, database=DATABASES[1])
    save_evidence(work, "side-effects", {"operations": audit, "llm": llm})
    require_clean(work, inventory)
    require(original == inventory[DATABASES[0]]["hits"], "The organizer's post-write scan differs")
    require(after_scope == read(work / "scope-before.json"), "Other tenant counts changed across acceptance")
    require(audit["notification_rows"] == audit["task_actor_cross_tenant_audit_rows"] == llm["count"] == 0,
            "The audit shows a P2 side-effect breach")
    api = read(work / "api-after.json")
    trace_passed = api["trace_list"]["hits"] == 0 and all(trace["linked"] and trace["hits"] == 0 for trace in api["traces"])
    production_passed = api["production"]["hits"] == 0
    cohort_facts = [row for row in facts if row["kind"] == "smartbi_baseline"]
    require(len(cohort_facts) == 3 and all(row["rows"] > 0 for row in cohort_facts), "ETL facts are empty")
    require(read(work / "etl.json")["status"] == "confirmed", "Missing confirmed ETL run")
    save_evidence(work, "verification", {"scope_unchanged": True, "full_scan_passed": True,
                                         "trace_api_passed": trace_passed, "production_api_passed": production_passed})
    require(trace_passed and production_passed, "Live APIs contain remaining marker hits or a failed trace")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--stage", choices=("prepare", "probe", "apply", "verify", "gate"), required=True)
    parser.add_argument("--confirm", choices=(TASK,))
    args = parser.parse_args()
    require((args.confirm == TASK) == (args.stage == "apply"), "Only apply requires exact scope confirmation")
    work = args.work / "p2r6"
    actor, user = open_actor(work, args.env, args.stage == "apply")
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        if args.stage == "prepare":
            prepare(work, db, user)
        elif args.stage == "probe":
            probe(work, actor)
        elif args.stage == "apply":
            apply(work, db, actor, user)
        elif args.stage == "verify":
            verify(work, db, actor, user)
        else:
            inventory = live.scan(db)
            print(json.dumps(inventory, ensure_ascii=True))
            require_clean(work, inventory)
            require(live.original_scan(db, work.parent) == inventory[DATABASES[0]]["hits"],
                    "The organizer's scan differs from the catalog gate")
            save_evidence(work, "scan-gate-pass", inventory)
    print(f"P2R6 {args.stage} passed")


if __name__ == "__main__":
    main()
