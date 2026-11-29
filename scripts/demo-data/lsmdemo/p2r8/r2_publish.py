"""Publish the three reviewed LSMDEMO template successors through the product editor."""

import argparse
import json
from pathlib import Path

from r2_apply import TASK, backup_sources, save, write_window
from r2_names import marked_leaves
from r2_readback import PLAN_ID, get
from readback import PILOT, ROOT, open_actor, request, require
from scan import FACTORY, HISTORICAL_WORKFLOWS, MARKER, ScopedDatabase, literal

WORKFLOWS = "/product-process-workflows"
GRAPH_FIELDS = ("schemaVersion", "nodes", "edges", "viewport")
NAME_FIELDS = {"name", "processName", "materialName", "productName", "label", "slotName", "displayName"}
RECIPE = "/bom/recipes"


def patched(value, path=()):
    if isinstance(value, dict):
        require(all(MARKER not in key for key in value), "Marker appears in a workflow object key")
        return {key: patched(child, (*path, key)) for key, child in value.items()}
    if isinstance(value, list):
        return [patched(child, (*path, str(index))) for index, child in enumerate(value)]
    if isinstance(value, str) and MARKER in value:
        require(path and path[-1] in NAME_FIELDS and value.startswith(MARKER) and value.count(MARKER) == 1,
                f"Unreviewed marker in workflow field {'.'.join(path)}")
        return value.removeprefix(MARKER)
    return value


def templates(db):
    i = HISTORICAL_WORKFLOWS
    return db.rows(f"""BEGIN READ ONLY;
SELECT jsonb_build_object('id', w.id, 'product', w.product_type_id, 'version', w.definition_version,
    'revision', w.current_revision_id, 'active_bom', (
        SELECT jsonb_agg(r.id ORDER BY r.id) FROM public.bom_recipes r
        WHERE r.factory_id = '{FACTORY}' AND r.workflow_id = w.id AND r.status = 'ACTIVE' AND r.is_current))
FROM public.product_process_workflows w
JOIN public.product_process_workflow_activations a ON a.active_workflow_id = w.id
  AND a.factory_id = '{FACTORY}' AND a.product_type_id = w.product_type_id AND a.enabled
WHERE w.factory_id = '{FACTORY}' AND w.id IN {i} AND w.status = 'PUBLISHED' AND w.deleted_at IS NULL
ORDER BY w.id;
ROLLBACK;""")


def source_rows(targets):
    products = "(" + ",".join(literal(record["product"]) for record in targets) + ")"
    terminal_products = "(" + ",".join(map(literal, sorted({sku for r in targets for sku in r["terminal_products"]}))) + ")"
    local = f"t.factory_id = '{FACTORY}'"
    lineage = f"SELECT w.id FROM public.product_process_workflows w WHERE w.factory_id = '{FACTORY}' AND w.product_type_id IN {products}"
    plans = f"SELECT p.id FROM public.production_plans p WHERE p.factory_id = '{FACTORY}' AND p.selected_workflow_id IN ({lineage})"
    recipe_base = f"r.factory_id = '{FACTORY}' AND (r.workflow_id IN ({lineage}) OR r.product_type_id IN {terminal_products})"
    families = f"SELECT r.bom_family_id FROM public.bom_recipes r WHERE {recipe_base}"
    recipes = (f"SELECT r.id FROM public.bom_recipes r WHERE ({recipe_base}) OR "
               f"(r.factory_id = '{FACTORY}' AND r.bom_family_id IN ({families}))")
    return {
        "product_process_workflows": ("id", f"FROM public.product_process_workflows t WHERE {local} AND t.id IN ({lineage})"),
        "product_process_workflow_revisions": ("id", f"FROM public.product_process_workflow_revisions t WHERE {local} AND t.workflow_id IN ({lineage})"),
        "product_process_workflow_activations": ("id", f"FROM public.product_process_workflow_activations t WHERE {local} AND t.product_type_id IN {products}"),
        "production_plans": ("id", f"FROM public.production_plans t WHERE {local} AND t.id IN ({plans})"),
        "production_batches": ("id", f"FROM public.production_batches t WHERE {local} AND t.production_plan_id IN ({plans})"),
        "bom_recipes": ("id", f"FROM public.bom_recipes t WHERE {local} AND t.id IN ({recipes})"),
        **{table: ("id", f"FROM public.{table} t WHERE {local} AND t.recipe_id IN ({recipes})")
           for table in ("bom_recipe_items", "bom_seasoning_items", "bom_item_substitutes",
                         "bom_process_injection_configs")},
    }


def snapshots(db, targets):
    workflow_ids = tuple(row["id"] for row in targets)
    recipe_ids = ", ".join(literal(recipe) for row in targets for recipe in row["active_bom"])
    return db.rows(f"""BEGIN READ ONLY;
SELECT jsonb_build_object('table', 'product_process_workflows', 'id', id,
    'digest', md5(nodes_json::text), 'hash', current_revision_hash)
FROM public.product_process_workflows WHERE factory_id = '{FACTORY}' AND id IN {workflow_ids}
ORDER BY id;
SELECT jsonb_build_object('table', 'product_process_workflow_revisions', 'id', id,
    'digest', md5(nodes_json::text), 'hash', revision_hash)
FROM public.product_process_workflow_revisions WHERE factory_id = '{FACTORY}' AND workflow_id IN {workflow_ids}
ORDER BY id;
SELECT jsonb_build_object('table', 'bom_recipes', 'id', id,
    'digest', md5(workflow_nodes_snapshot_json::text), 'hash', workflow_revision_hash)
FROM public.bom_recipes WHERE factory_id = '{FACTORY}' AND id IN ({recipe_ids})
ORDER BY id;
ROLLBACK;""")


def plan_binding(actor):
    plan = get(actor, f"/production-plans/{PLAN_ID}")
    require(plan["id"] == PLAN_ID and plan["selectedWorkflowId"] in HISTORICAL_WORKFLOWS
            and plan["selectedWorkflowVersion"] and plan["selectedWorkflowRevisionId"], "Existing plan pin is missing")
    pinned = get(actor, f"{WORKFLOWS}/pinned/{plan['selectedWorkflowId']}?version={plan['selectedWorkflowVersion']}")
    require(pinned["workflowId"] == plan["selectedWorkflowId"], "Existing plan pin does not resolve")
    return {key: plan[key] for key in ("id", "status", "selectedWorkflowId", "selectedWorkflowVersion",
            "selectedWorkflowRevisionId", "selectedWorkflowRevisionHash", "selectedBomRecipeIdsByProduct")}


def prepare(actor, db):
    targets = templates(db)
    require([row["id"] for row in targets] == list(HISTORICAL_WORKFLOWS)
            and all(row["active_bom"] for row in targets), "Expected exact three active template and BOM pins")
    plan = plan_binding(actor)
    drafts = []
    for row in targets:
        path = f"{WORKFLOWS}/{row['product']}"
        origin = get(actor, path)
        require(origin["factoryId"] == FACTORY and origin["productTypeId"] == row["product"]
                and origin["id"] == row["id"] and origin["version"] == row["version"]
                and origin["revisionId"] == row["revision"] and origin["status"] == "PUBLISHED",
                f"Editor is not on exact published source {row['id']}")
        bom = get(actor, f"{RECIPE}/by-product/{row['product']}/current")
        require(bom["id"] in row["active_bom"] and bom["workflowRevisionId"] == row["revision"],
                f"Current BOM does not match published graph {row['id']}")
        require(not any(node["data"].get(key) for node in origin["nodes"] for key in ("ccpPoints", "processParams")),
                "Unreviewed publish materialization side effects")
        row["terminal_products"] = [node["data"]["skuId"] for node in origin["nodes"] if node["kind"] == "FINISHED_GOOD"]
        require(row["terminal_products"] == [row["product"]], f"Unreviewed terminal BOM product for {row['id']}")
        row["plan_controls"] = check_plan_footprint(actor, db, row["product"])
        nodes = patched(origin["nodes"])
        require(nodes != origin["nodes"] and not list(marked_leaves(nodes)), "Draft graph still contains a marker")
        draft = {key: origin[key] for key in (*GRAPH_FIELDS, "id", "factoryId", "productTypeId", "version",
                                              "lockVersion", "revisionId", "revisionHash")}
        drafts.append((row, path, {**draft, "nodes": nodes}))
    return targets, plan, drafts


def check_plan_footprint(actor, db, product):
    versions = get(actor, f"{WORKFLOWS}/{product}/versions")
    require(all(isinstance(version.get("productionPlans"), list) for version in versions),
            "The product API did not expose workflow plan bindings")
    started = {binding["planId"] for version in versions for binding in version["productionPlans"]
               if binding["productionStarted"] is True}
    owners = db.rows(f"""BEGIN READ ONLY;
SELECT jsonb_build_object('id', p.id, 'has_runtime', EXISTS (
    SELECT FROM public.production_batches b JOIN public.production_workflow_instances i
        ON i.production_batch_id = b.id AND i.factory_id = '{FACTORY}' AND i.deleted_at IS NULL
    WHERE b.factory_id = '{FACTORY}' AND b.production_plan_id = p.id AND b.deleted_at IS NULL))
FROM public.production_plans p JOIN public.product_process_workflows w ON w.id = p.selected_workflow_id
    AND w.factory_id = '{FACTORY}' AND w.product_type_id = {literal(product)}
WHERE p.factory_id = '{FACTORY}' AND p.deleted_at IS NULL AND p.status <> 'CANCELLED'
ORDER BY p.id;
ROLLBACK;""")
    unstarted = [row["id"] for row in owners if row["id"] not in started]
    require(not any(row["has_runtime"] for row in owners if row["id"] not in started),
            "Publish could replace an exempt C-class runtime instance")
    return {"versions": len(versions), "unstarted_plan_ids": unstarted, "unstarted_runtime_count": 0}


def publish(actor, db, row, path, payload, output):
    source_id = row["id"]
    write_window()
    save(output / f"{source_id}-draft-intent.json", {"factoryId": FACTORY, "old": source_id, "product": row["product"]})
    draft = request(actor, "PUT", ROOT + path + "/draft", payload, actor.bearer)["data"]
    require(draft["factoryId"] == FACTORY and draft["productTypeId"] == row["product"]
            and draft["status"] == "DRAFT" and draft["id"] != source_id and draft["version"] > row["version"]
            and all(draft[key] == payload[key] for key in GRAPH_FIELDS),
            f"Draft identity or graph failed after saving {source_id}")
    save(output / f"{source_id}-draft.json", {key: draft[key] for key in ("id", "version", "revisionId", "lockVersion")})
    preflight = get(actor, path + "/bom-sync-preflight")
    save(output / f"{source_id}-bom-preflight.json", preflight)
    require(preflight["canCompleteAutomatically"] is True,
            f"BOM/plan binding preflight rejected {source_id}: {preflight['classification']}")
    footprint = check_plan_footprint(actor, db, row["product"])
    require(footprint["unstarted_plan_ids"] == row["plan_controls"]["unstarted_plan_ids"],
            "Unstarted plan cohort changed since backup")
    command = {key: draft[key] for key in ("lockVersion", "revisionId", "revisionHash")}
    command.update(definitionVersion=draft["version"], idempotencyKey=f"lsmdemo-p2r8-r2-{source_id}-{draft['id']}")
    write_window()
    save(output / f"{source_id}-publish-intent.json", command)
    result = request(actor, "POST", ROOT + path + "/publish-and-activate", command, actor.bearer)["data"]
    save(output / f"{source_id}-published.json", result)
    current = get(actor, path + f"/versions/{draft['version']}")
    activation = get(actor, path + "/activation")
    bom = get(actor, f"{RECIPE}/by-product/{row['product']}/current")
    require(current["factoryId"] == FACTORY and current["id"] == draft["id"] and current["status"] == "PUBLISHED"
            and current["revisionId"] == result["workflow"]["revisionId"]
            and all(current[key] == draft[key] for key in GRAPH_FIELDS)
            and activation["enabled"] is True and activation["activeWorkflowId"] == current["id"]
            and bom["id"] not in row["active_bom"] and bom["workflowRevisionId"] == current["revisionId"]
            and bom["workflowRevisionHash"] == current["revisionHash"] and bom["status"] == "ACTIVE",
            f"Published graph, activation or BOM identity could not be read back for {source_id}")
    readback = {"old": source_id, "current": current["id"], "version": current["version"],
                "revision": current["revisionId"], "bom": bom["id"], "node_count": len(current["nodes"]),
                "node_marker_occurrences": 0, "plan_rebind": result["planRebind"]}
    save(output / f"{source_id}-readback.json", readback)
    return readback


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--confirm", choices=[TASK])
    args = parser.parse_args()
    args.output.mkdir()
    actor, tenant = open_actor(args.env)
    try:
        with ScopedDatabase(PILOT["DB_HOST"]) as db:
            targets, pinned, drafts = prepare(actor, db)
            save(args.output / "before.json", {"tenant": tenant, "targets": targets, "plan": pinned})
            if args.confirm:
                old_snapshots = snapshots(db, targets)
                save(args.output / "backup.json", backup_sources(source_rows(targets), "templates"))
                try:
                    results = [publish(actor, db, row, path, draft, args.output) for row, path, draft in drafts]
                finally:
                    observed = {"plan": plan_binding(actor), "snapshots": snapshots(db, targets)}
                    observed["historic_snapshots_unchanged"] = observed["snapshots"] == old_snapshots
                    observed["plan_pin_unchanged"] = observed["plan"] == pinned
                    save(args.output / "after.json", observed)
                    require(observed["historic_snapshots_unchanged"] and observed["plan_pin_unchanged"],
                            "Historical snapshot or in-use plan pin changed")
                print(json.dumps({"published": [
                    {**row, "plan_rebind": {key: row["plan_rebind"][key]
                     for key in ("reboundPlanCount", "preservedStartedPlanCount")}} for row in results]}))
            else:
                print(json.dumps({"preflight_template_ids": [row["id"] for row in targets], "plan_id": pinned["id"]}))
    finally:
        actor.session.close()


if __name__ == "__main__":
    main()
