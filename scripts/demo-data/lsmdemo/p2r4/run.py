"""P2R4 production demo data runner. Default mode only reconciles live state."""

import argparse
import json
import runpy
import sys
from datetime import date, datetime, timezone
from pathlib import Path
from types import MethodType

HERE = Path(__file__).resolve().parent
BASE = HERE.parent
sys.path.insert(0, str(BASE))
PILOT = runpy.run_path(str(BASE / "p2r2-pilot.py"))
from p2r3_db import ScopedDatabase
import recalls

FACTORY = PILOT["FACTORY"]
require = PILOT["require"]
save = PILOT["atomically_write"]


def env_values(path):
    require(path.name == ".env.test", "Credentials must come from the local .env.test")
    values = {}
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        key, sep, value = line.partition("=")
        if sep and key.strip() and not key.lstrip().startswith("#"):
            value = value.strip()
            if len(value) > 1 and value[0] == value[-1] and value[0] in ("'", '"'):
                value = value[1:-1]
            values[key.strip()] = value
    return values


def login(actor, env, role, username, password_key):
    password = env[password_key]
    require(bool(password), "Missing local credential")
    # The shared pilot logs rejected response details. Auth responses must never enter evidence.
    result = auto_login(actor, username, password)
    require(result["roleCode"] == role, "Unexpected role for authenticated factory account")
    actor.log("authenticated_factory_user", factory_id=FACTORY, user_id=result["id"], role=role)
    return result


def auto_login(actor, username, password):
    actor.bearer = None
    previous_log = actor.log
    actor.log = lambda kind, **values: None
    try:
        result = actor.request("POST", "/api/mobile/auth/unified-login",
                               {"username": username, "password": password})
        require(result["username"] == username and result["factoryId"] == FACTORY
                and result.get("actorType") in (None, "FACTORY_USER"), "Login is outside LSMDEMO")
        actor.bearer = result["accessToken"]
        user = actor.request("GET", "/api/mobile/auth/me")
        require(user["factoryId"] == FACTORY and user["username"] == username
                and user["id"] == result["userId"] and user["roleCode"] == result["role"],
                "Authenticated account does not match the scoped session")
        return user
    finally:
        actor.log = previous_log


def save_evidence(work, name, payload):
    save(work / f"{name}.json", json.loads(json.dumps(payload, default=str)))


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def counts(db):
    return {row["table"]: row["rows"] for row in db.rows((HERE / "counts.sql").read_text(encoding="utf-8"))}


def cost(work, actor, db, user, apply):
    snapshot = (HERE / "cost_scope.sql").read_text(encoding="utf-8")
    before = db.rows(snapshot)
    plans = [row for row in before if row["kind"] == "process"]
    sku_ids = sorted({row["sku"] for row in plans})
    require(len(plans) == 18 and len(sku_ids) == 3 and all(
        len([row for row in plans if row["sku"] == sku]) == 6 for sku in sku_ids
    ), "Expected all six physical steps on each of the three demo SKU configurations")
    overhead_sql = (HERE / "cost.sql").read_text(encoding="utf-8")
    params = {"actor": user["id"], "apply": "false"}
    overview = "/production/cost-summary?startDate=2026-10-01&endDate=2026-11-27"
    cost_rows = actor.get(overview)
    require(cost_rows, "Cost analysis page API offered no comparison data")
    for row in plans:
        # Baselines are labor minutes per batch, excluding passive cooling/hold time.
        typical = (22, 16, 38, 12, 24, 10)[(row["sequence"] - 1) % 6]
        row["desired_minutes"] = row["configured_minutes"] or (typical + 2 * sku_ids.index(row["sku"]))
    save_evidence(work, "cost-preview", {"sku_minutes": plans, "overhead": db.rows(overhead_sql, params),
                                         "cost_summary_rows": len(cost_rows)})
    if not apply:
        return
    for sku in sku_ids:
        route = f"/product-work-processes?productTypeId={sku}"
        live = {row["id"]: row for row in actor.get(route)}
        for row in [entry for entry in plans if entry["sku"] == sku]:
            item = live[row["link_id"]]
            require(item["productTypeId"] == sku and item["workProcessId"] == row["process"]
                    and item["estimatedMinutesOverride"] == row["configured_minutes"], "SKU process scope changed")
            if item["estimatedMinutesOverride"] != row["desired_minutes"]:
                actor.mutation(f"labor-minutes-{item['id']}", f"/product-work-processes/{item['id']}", {
                    "productTypeId": sku, "workProcessId": item["workProcessId"],
                    "estimatedMinutesOverride": row["desired_minutes"],
                }, method="PUT")
        after = {item["id"]: item["estimatedMinutesOverride"] for item in actor.get(route)}
        require(all(after[row["link_id"]] == row["desired_minutes"] for row in plans if row["sku"] == sku),
                "New SKU labor minutes did not read back via the configuration API")
    overhead = db.rows(overhead_sql, {**params, "apply": "true"})
    require(overhead[-1]["count"] == overhead[0]["count"] + len(overhead[1]["ids"]), "Overhead count mismatch")
    actual = db.rows(snapshot)
    require(actual[-1] == before[-1] and actor.get(overview) == cost_rows,
            "Posted vouchers or historical production cost changed during configuration")
    save_evidence(work, "cost-readback", {"sku_minutes": actual[:-1], "overhead": overhead,
                                          "historical_finance_and_cost_unchanged": True,
                                          "cost_summary_rows": len(cost_rows), "cost_summary_exposes_overhead_config": False})


def final_readback(work, actor, db, user, trigger):
    require((work / "counts-before.json").exists(), "Missing the original tenant count baseline")
    if trigger:
        expansion = runpy.run_path(str(BASE / "p2r3-expand.py"))["Expansion"]
        actor.smartbi = MethodType(expansion.smartbi, actor)
        etl = expansion.refresh_etl(actor, "p2r4-final-etl")
        save_evidence(work, "etl", etl)
    started = read(work / "window.json")["started_unix"]
    finance = read(work / "finance-tenant.json")
    require(finance["factoryId"] == FACTORY and finance["role"] == "finance_manager", "Missing same-tenant finance proof")
    effects, = db.rows((HERE / "audit.sql").read_text(encoding="utf-8"),
                       {"started": started, "admin": user["id"], "finance": finance["id"]})
    llm, = db.rows((BASE / "p2r2-side-effects.sql").read_text(encoding="utf-8"),
                   {"started": started}, database="smartbi_prod_db")
    facts = db.rows((BASE / "p2-preflight.sql").read_text(encoding="utf-8"), database="smartbi_prod_db")
    facts = [row for row in facts if row["kind"] == "smartbi_baseline"]
    require(len(facts) == 3 and all(row["rows"] > 0 and row["first_date"] <= "2026-06-02"
                                   and row["last_date"] >= "2026-11-27" for row in facts),
            "Rebuilt SmartBI facts did not cover the demo period")
    save_evidence(work, "smartbi-facts", facts)
    effects["llm_calls"] = llm["count"]
    before, after = read(work / "counts-before.json"), counts(db)
    require(before.keys() == after.keys(), "Audit table scope changed")
    outside = {}
    for table in before:
        before_other = {tenant: value for tenant, value in before[table].items() if tenant != FACTORY}
        after_other = {tenant: value for tenant, value in after[table].items() if tenant != FACTORY}
        if before_other != after_other:
            outside[table] = {"before": before_other, "after": after_other}
    save_evidence(work, "final-readback", {"effects": effects, "other_tenant_differences": outside,
        "modules": len(before), "scoped_counts": {
            table: {"before": before[table].get(FACTORY, 0), "after": after[table].get(FACTORY, 0)}
            for table in before
        }})
    save_evidence(work, "counts-after", after)
    require(effects["new_audit_rows"] > 0 and effects["notification_rows"] == 0
            and effects["task_actor_cross_tenant_audit_rows"] == 0 and llm["count"] == 0,
            "Notification, cross-tenant, LLM, or positive operation audit control failed")
    require(not outside, "Other tenants changed concurrently. Attribute differences before claiming isolation.")


def attendance(work, actor, db, user, apply):
    sql = (HERE / "attendance.sql").read_text(encoding="utf-8")
    args = {"actor": user["id"], "apply": "false"}
    preview, = db.rows(sql, args)
    save_evidence(work, "attendance-preview", preview)
    if not apply:
        return
    result = db.rows(sql, {**args, "apply": "true"})
    before, clock, exceptions, after = result
    require(before == preview and after["clock"] == before["clock"] + len(clock["ids"])
            and after["exception"] == before["exception"] + len(exceptions["ids"]),
            "Attendance insert counts do not reconcile")
    save_evidence(work, "attendance-insert", result)
    routes = [
        "/timeclock/admin/history?startDate=2026-10-01&endDate=2026-10-31&page=1&size=3",
        "/timeclock/admin/history?startDate=2026-11-01&endDate=2026-11-27&page=1&size=3",
        "/hr/attendance-exceptions?startDate=2026-10-01&endDate=2026-11-27&page=0&size=36",
    ]
    api = []
    for route in routes:
        page = actor.get(route)
        content = page["content"]
        require(page["totalElements"] and content, f"No attendance page data at {route}")
        api.append({"path": route, "total": page["totalElements"], "sample_ids": [row["id"] for row in content]})
    require(set(exceptions["ids"]) <= set(api[-1]["sample_ids"]), "Attendance exception IDs missing from page")
    save_evidence(work, "attendance-readback", api)


def recall_candidates(root, work, actor):
    result = {}
    for month in (10, 11):
        for day in (15, 10, 20, 12, 6, 17, 22):
            for slot in (1, 2, 3, 4):
                key = f"LSM-2026{month:02}{day:02}-{slot:02}"
                directory = root / "p2r3-chains" / key
                if not (directory / "reconciled.json").exists():
                    continue
                manifest = read(directory / "p2-created-ids.json")
                require(manifest["factory_id"] == FACTORY and key in manifest["chains"], "Unexpected recall cohort")
                batch = manifest["chains"][key]["batch"]["result"]["id"]
                rows = read(directory / "p2r2-chain-posted.json")
                allowed = {row["id"] for row in rows if row["kind"] == "delivery"}
                preview = actor.get(f"/quality-recalls/preview?batchId={batch}")
                shipments = preview["shipments"]
                if len(shipments) == 1 and shipments[0]["shipmentId"] in allowed and not preview.get("operationBlockedReason"):
                    result.setdefault(str(month), []).append({
                        "key": key, "batch": batch, "scope_incomplete": preview["scopeIncomplete"],
                        "stock_ids": [item["id"] for item in preview["scopedBatches"]],
                        "shipment_id": shipments[0]["shipmentId"], "return_shipment_id": shipments[0]["returnShipmentId"],
                        "quantity": shipments[0]["quantity"], "remaining_return": shipments[0]["remainingReturnQuantity"],
                    })
                    if not preview["scopeIncomplete"] and shipments[0]["returnShipmentId"] and len(preview["scopedBatches"]) == 1:
                        break
            if result.get(str(month)) and not result[str(month)][-1]["scope_incomplete"]:
                break
    save_evidence(work, "recall-candidates", result)


def products(work, actor, db, apply):
    sql = (HERE / "products.sql").read_text(encoding="utf-8")
    current = db.rows(sql)
    before_file = work / "product-baseline.json"
    if not before_file.exists():
        save_evidence(work, "product-baseline", current)
    before = read(before_file)
    prior_receipt = read(work.parent / "RECEIPT-P2.json")
    listed_plans = {
        candidate["id"] for module in prior_receipt["visible_names"]["business"] for candidate in module["candidates"]
        if module["table"] == "production_plans" and candidate["status"] == "CANCELLED"
        and "LSMDEMO-pilot-duplicate" in candidate["display"]
    }
    require(len(listed_plans) == 3 and listed_plans <= {row["id"] for row in before if row["kind"] == "pilot_duplicate"},
            "The three cancelled pilot duplicates from P2R3 did not read back")
    names = {row["name"].strip().casefold() for row in before if row["kind"] == "product"}
    prior_products = {row["id"]: row for row in before if row["kind"] == "product"}
    current_products = {row["id"]: row for row in current if row["kind"] == "product"}
    plan = []
    for row in prior_products.values():
        if not row["name"].startswith("演示·"):
            continue
        name = row["name"].removeprefix("演示·").strip()
        if name.casefold() in names:
            specification = row["spec"] or row["package"] or row["code"]
            name = f"{name}（{specification}）"
            if name.casefold() in names:
                name = f"{name}（{row['code']}）"
        require(name and name.casefold() not in names, "Could not resolve unique SKU name")
        names.add(name.casefold())
        product = current_products[row["id"]]
        require(product["name"] == name or (product["stable_fields"] == row["stable_fields"] and product["name"] == row["name"]),
                "Product definition changed since the baseline")
        plan.append({"id": row["id"], "before": row["name"], "after": name, "unit": row["unit"]})
    save_evidence(work, "product-plan", plan)
    if not apply:
        return
    for row in plan:
        path = f"/product-types/{row['id']}"
        detail = actor.get(path)
        require(detail["id"] == row["id"] and detail["factoryId"] == FACTORY and detail["unit"] == row["unit"],
                "Product API did not confirm the target tenant and unit")
        if detail["name"] != row["after"]:
            require(detail["name"] == row["before"], "Name changed after product preview")
            actor.mutation(f"rename-{row['id']}", path, {"name": row["after"], "unit": row["unit"]}, method="PUT")
        detail = actor.get(path)
        require(detail["name"] == row["after"] and detail["unit"] == row["unit"], "Product exact-ID readback mismatch")
    after = db.rows(sql)
    save_evidence(work, "product-after", after)
    require([row for row in after if row["kind"] != "product"] ==
            [row for row in before if row["kind"] != "product"], "History or cancelled plan readback changed")
    require(not any(row["name"].startswith("演示·") for row in after if row["kind"] == "product"),
            "Live product names still carry the prefix")
    renamed_ids = {row["id"] for row in plan}
    changed_fields, normalized_specs = [], []
    for row in after:
        if row["kind"] != "product":
            continue
        original = prior_products[row["id"]]
        if row["stable_fields"] == original["stable_fields"]:
            continue
        if row["id"] in renamed_ids and original["spec"] is None and row["empty_spec_as_null"] == original["stable_fields"]:
            normalized_specs.append(row["id"])
        else:
            changed_fields.append(row["id"])
    save_evidence(work, "product-audit", {"renamed": len(plan), "unexpected_field_digest_ids": changed_fields,
                                        "api_normalized_empty_semi_specs": normalized_specs,
                                        "historical_snapshots_equal": True, "preserved_plan_ids": sorted(listed_plans)})
    require(not changed_fields, "SKU fields other than name changed")


def init_actor(root, apply):
    work = root / "p2r4"
    work.mkdir(exist_ok=True)
    if not (work / "master-sample.json").exists():
        save(work / "master-sample.json", json.loads((root / "master-sample.json").read_text(encoding="utf-8-sig")))
    if not (work / "p2-created-ids.json").exists():
        save(work / "p2-created-ids.json", {"factory_id": FACTORY, "ids": [], "chains": {}})
    return work, PILOT["Pilot"](work, date(2026, 11, 27), 94, apply)


def inspect(root, work, actor, db):
    save_evidence(work, "schema", db.rows((HERE / "preflight.sql").read_text(encoding="utf-8")))
    facts = {}
    routes = [
        ("attendance_oct", "/timeclock/admin/history?startDate=2026-10-01&endDate=2026-10-31&page=1&size=2"),
        ("attendance_nov", "/timeclock/admin/history?startDate=2026-11-01&endDate=2026-11-27&page=1&size=2"),
        ("exceptions", "/hr/attendance-exceptions?startDate=2026-10-01&endDate=2026-11-27&page=0&size=2"),
        ("shifts", "/hr/attendance-shifts"),
        ("products", "/product-types/active"),
        ("recalls", "/quality-recalls"),
        ("labor_review", "/production/cost-labor-review?startDate=2026-10-01&endDate=2026-11-27"),
        ("cost_settings", "/config/cost-settings"),
        ("period_oct", "/finance/accounting-periods/2026/10"),
        ("period_nov", "/finance/accounting-periods/2026/11"),
    ]
    for key, route in routes:
        try:
            result = actor.get(route)
            facts[key] = {"route": route, "data": result}
        except RuntimeError as error:
            facts[key] = {"route": route, "error": str(error)}
    for key, month in (("LSM-20261015-01", "oct"), ("LSM-20261110-01", "nov")):
        directory = root / "p2r3-chains" / key
        chain = json.loads((directory / "p2-created-ids.json").read_text(encoding="utf-8-sig"))
        require(chain["factory_id"] == FACTORY and key in chain["chains"], "Recall must use P2R3 cohort")
        batch = chain["chains"][key]["batch"]["result"]["id"]
        route = f"/quality-recalls/preview?batchId={batch}"
        facts[f"recall_{month}"] = {"route": route, "data": actor.get(route)}
    save_evidence(work, "routes", facts)
    identity_rows = db.rows("""BEGIN READ ONLY;
        SELECT jsonb_build_object('id', id, 'username', username, 'role', role_code,
                                  'active', is_active, 'employee_code', employee_code)
        FROM public.users WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL ORDER BY id;
        ROLLBACK;""")
    save_evidence(work, "staff", identity_rows)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--stage", default="inspect",
                        choices=["inspect", "attendance", "recall-candidates", "recalls", "recall-accounting", "products", "cost", "final"])
    parser.add_argument("--apply", choices=["LSMDEMO-P2R4"])
    args = parser.parse_args()
    work, actor = init_actor(args.work, bool(args.apply))
    env = env_values(args.env)
    user = login(actor, env, "factory_super_admin", "lsmdemo_admin", "TEST_F006_ADMIN_PASS")
    save_evidence(work, "tenant", {"factoryId": user["factoryId"], "id": user["id"], "role": user["roleCode"]})
    if args.stage == "recall-candidates":
        recall_candidates(args.work, work, actor)
        return
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        if args.stage == "attendance":
            if args.apply and not (work / "counts-before.json").exists():
                save_evidence(work, "window", {"started_unix": int(datetime.now(timezone.utc).timestamp()),
                                               "notification_gateway": PILOT["gateway_check"]()})
                save_evidence(work, "counts-before", counts(db))
            attendance(work, actor, db, user, args.apply)
        elif args.stage == "products":
            require(not args.apply or (work / "counts-before.json").exists(), "Capture tenant counts before mutations")
            products(work, actor, db, args.apply)
        elif args.stage == "cost":
            require(not args.apply or (work / "counts-before.json").exists(), "Capture tenant counts before mutations")
            cost(work, actor, db, user, args.apply)
        elif args.stage == "final":
            final_readback(work, actor, db, user, args.apply)
        elif args.stage in {"recalls", "recall-accounting"}:
            _, finance = init_actor(args.work, bool(args.apply))
            finance_user = login(finance, env, "finance_manager", "lsmdemo_finance_mgr", "TEST_F006_FINANCE_MGR_PASS")
            actor.actor_id, finance.actor_id = user["id"], finance_user["id"]
            finance.state, finance.chain = actor.state, actor.chain
            evidence = lambda name, data: save_evidence(work, name, data)
            if args.apply:
                require((work / "counts-before.json").exists() and PILOT["gateway_check"](),
                        "Capture tenant baseline and prove the notification gateway before recall")
            if args.stage == "recalls":
                selected = recalls.sources(args.work, HERE, actor, db, require, read, evidence)
                for key, candidate in selected.items():
                    completed = work / f"{key}-recall-complete.json"
                    if completed.exists():
                        live_id = read(completed)["event"]["id"]
                        require(actor.get(f"/quality-recalls/{live_id}/follow-up")["completed"], "Recall is no longer closed")
                    elif args.apply:
                        recalls.execute(key, candidate, actor, finance, db, HERE, evidence, require)
            else:
                window = read(work / "window.json")["started_unix"]
                for key in ("LSM-20261015-01", "LSM-20261110-01"):
                    item = read(work / f"{key}-recall-complete.json")
                    recalls.account_for_completed(key, item, actor, finance, db, HERE, window, evidence, require, args.apply)
        else:
            inspect(args.work, work, actor, db)
            _, finance = init_actor(args.work, False)
            finance_user = login(finance, env, "finance_manager", "lsmdemo_finance_mgr", "TEST_F006_FINANCE_MGR_PASS")
            save_evidence(work, "finance-tenant", {"factoryId": finance_user["factoryId"],
                          "id": finance_user["id"], "role": finance_user["roleCode"], "username": finance_user["username"]})


if __name__ == "__main__":
    main()
