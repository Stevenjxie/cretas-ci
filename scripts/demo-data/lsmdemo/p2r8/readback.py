"""Read the production detail and both trace directions as the LSMDEMO admin."""

import argparse
import json
import re
import sys
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import quote
from urllib.request import build_opener

from scan import FACTORY, MARKER

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "p2r7"))
from rename import PILOT, authenticate, env_values, request, require

ROOT = f"/api/mobile/{FACTORY}"
BATCH_ID = 15996
TRACE_NUMBER = "PB-PLAN-1795780065556-B391DE85-65652"


def open_actor(env):
    actor = SimpleNamespace(session=build_opener(PILOT["PREFLIGHT"]["NoRedirects"]()))
    actor.bearer, user = authenticate(actor, env_values(env)["TEST_F006_ADMIN_PASS"])
    return actor, {key: user[key] for key in ("factoryId", "id", "roleCode")}


def readback(actor):
    evidence = {}

    def get(key, suffix):
        path = ROOT + suffix
        response = request(actor, "GET", path, token=actor.bearer)
        PILOT["sanity_check_tenant"](response)
        data = response["data"]
        require(isinstance(data, dict) and data, f"Missing positive readback payload for {key}")
        evidence[key] = {
            "path": path, "http_status": 200,
            "marker_occurrences": json.dumps(response, ensure_ascii=False).count(MARKER),
            "list_counts": {name: len(entries) for name, entries in data.items() if isinstance(entries, list)},
        }
        return data

    batch = get("batch_detail", f"/processing/batches/{BATCH_ID}")
    require(batch["id"] == BATCH_ID, "Wrong batch in production detail")
    plan_id = batch["productionPlanId"]
    require(re.fullmatch(r"[0-9a-f-]{36}", plan_id), "Unexpected plan ID shape")
    plan = get("plan", "/production-plans/" + plan_id)
    require(plan["id"] == plan_id, "Production plan response does not match the batch")
    order_id = plan["sourceOrderId"]
    require(re.fullmatch(r"[A-Za-z0-9_-]+", str(order_id)), "Missing/unsafe linked sales order ID")
    batch_yield = get("batch_yield", f"/production/batches/{BATCH_ID}/yield")
    require(batch_yield.get("steps"), "Batch yield has no process steps")
    order_yield = get("order_yield", f"/production/orders/{order_id}/yield-summary")
    matching_yield = [row for row in order_yield["batches"] if row.get("batchNumber") == TRACE_NUMBER]
    require(order_yield["orderId"] == order_id and len(matching_yield) == 1 and matching_yield[0].get("steps"),
            "Order yield does not include process steps for the linked production batch")
    evidence["order_yield"]["process_steps"] = len(matching_yield[0]["steps"])
    trace = get("trace_backward", f"/traceability/full/{quote(TRACE_NUMBER, safe='')}")
    production = trace.get("production")
    require(isinstance(production, dict) and production.get("batchNumber") == TRACE_NUMBER,
            "Trace did not resolve the requested production batch")
    require(trace.get("processingStages") and trace.get("materials") and trace.get("shipments"),
            "Trace is missing process stages or upstream/downstream controls")
    trace_id = production.get("id", production.get("batchId"))
    require(str(trace_id).isdigit() and str(matching_yield[0]["batchId"]) == str(trace_id),
            "Order yield and trace returned different production batch IDs")
    impact = get("trace_forward", f"/traceability/impact/PRODUCTION_BATCH/{trace_id}")
    require(impact["rootType"] == "PRODUCTION_BATCH" and str(impact["rootId"]) == str(trace_id)
            and impact["finishedBatches"] and impact["shipments"], "Forward trace controls are missing")
    lineage = trace.get("lineage")
    evidence["trace_backward"]["lineage"] = ({key: len(value) for key, value in lineage.items()
                                              if isinstance(value, list)} if isinstance(lineage, dict) else None)
    return evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--gate", action="store_true")
    args = parser.parse_args()
    actor, tenant = open_actor(args.env)
    try:
        evidence = readback(actor)
    finally:
        actor.session.close()
    with args.output.open("x", encoding="utf-8") as file:
        json.dump({"tenant": tenant, "endpoints": evidence}, file, indent=2)
    print(json.dumps(evidence))
    if args.gate and any(item["marker_occurrences"] for item in evidence.values()):
        raise SystemExit(1)


if __name__ == "__main__":
    main()
