"""Read exact yield quantities and trace evidence as the live LSMDEMO administrator."""

import argparse
import json
from pathlib import Path

from r2_apply import save
from r2_names import marked_leaves
from readback import BATCH_ID, ROOT, TRACE_NUMBER, open_actor, request, require
from scan import FACTORY, MARKER

ORDER_ID = "2ca530a7-e83e-46b6-8fe4-a328ce025a61"
PLAN_ID = "9cd94226-b7f5-4a6d-b4d6-da53f3221214"
BATCH_KEYS = ("batchId", "batchNumber", "firstStepInput", "lastStepOutput", "firstStepInputUnit",
              "lastStepOutputUnit", "lastStepOutputInFirstUnit", "cumulativeYieldRate", "asOfYieldRate",
              "yieldConversionStatus")
STEP_KEYS = ("processOrder", "processName", "workProcessTaskId", "totalInput", "totalOutput", "inputUnit",
             "outputUnit", "yieldRate", "cumulativeYieldRate", "carryover", "processedQuantity",
             "stageOutputQuantity", "segmentWasteQuantity", "wasteQuantity", "sampleRetainQuantity",
             "semiOutputQuantity", "semiOutputs", "byproducts")
ORDER_KEYS = ("orderId", "batchCount", "totalFirstInput", "totalLastOutput", "convertedLastOutput",
              "overallYieldRate", "firstInputUnit", "lastOutputUnit")


def get(actor, suffix):
    response = request(actor, "GET", ROOT + suffix, token=actor.bearer)
    data = response["data"]
    require(isinstance(data, (list, dict)) and data, f"Missing payload from {suffix}")
    require(not isinstance(data, dict) or data.get("factoryId", FACTORY) == FACTORY, f"Scope mismatch from {suffix}")
    return data


def batch_projection(batch):
    require(batch.get("batchId") and batch.get("steps"), "Yield batch or steps missing")
    steps = batch["steps"]
    require(all({"processOrder", "totalInput", "totalOutput", "yieldRate"} <= step.keys() for step in steps),
            "Yield metrics missing from one or more steps")
    return {**{key: batch.get(key) for key in BATCH_KEYS},
            "step_count": len(steps), "steps": [{key: step.get(key) for key in STEP_KEYS} for step in steps]}


def yields(actor, ids):
    require(len(set(ids)) == len(ids) == 6 and ids[0] == BATCH_ID, "Expected batch 15996 and five distinct samples")
    batches = []
    for batch_id in ids:
        batch = get(actor, f"/production/batches/{batch_id}/yield")
        require(batch["batchId"] == batch_id, "Wrong batch yield response")
        batches.append(batch_projection(batch))
    order = get(actor, f"/production/orders/{ORDER_ID}/yield-summary")
    require(order["orderId"] == ORDER_ID and order["batchCount"] == len(order["batches"])
            and sum(b["batchNumber"] == TRACE_NUMBER for b in order["batches"]) == 1,
            "Order yield does not contain the requested trace batch")
    return {"batches": batches, "order": {**{key: order.get(key) for key in ORDER_KEYS},
            "batches": [batch_projection(b) for b in order["batches"]]}}


def trace(actor):
    path = f"/traceability/full/{TRACE_NUMBER}"
    response = request(actor, "GET", ROOT + path, token=actor.bearer)
    data = response["data"]
    require(data["production"]["batchNumber"] == TRACE_NUMBER and data["processingStages"] and data["materials"],
            "Trace identity or positive evidence missing")
    return {"path": ROOT + path, "status": 200, "batch": TRACE_NUMBER,
            "process_stages": len(data["processingStages"]),
            "marker_occurrences": json.dumps(response, ensure_ascii=False).count(MARKER),
            "marker_paths": [".".join(parts) for parts, _ in marked_leaves(response)]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--inventory", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--require-clean-trace", action="store_true")
    args = parser.parse_args()
    samples = json.loads(args.inventory.read_text(encoding="utf-8"))["dependency"]
    ids = [BATCH_ID, *[r["id"] for r in samples if r["kind"] == "sample" and r["id"] != BATCH_ID][:5]]
    actor, tenant = open_actor(args.env)
    try:
        reading, tracing = yields(actor, ids), trace(actor)
    finally:
        actor.session.close()
    evidence = {"tenant": tenant, "yield": reading, "trace": tracing}
    if args.baseline:
        before = json.loads(args.baseline.read_text(encoding="utf-8"))
        evidence["yield_unchanged"] = reading == before["yield"]
    save(args.output, evidence)
    print(json.dumps({"batch_ids": ids, "order_id": ORDER_ID, "trace": tracing,
                      "yield_unchanged": evidence.get("yield_unchanged")}))
    require(evidence.get("yield_unchanged", True), "A sampled yield value or step changed")
    if args.require_clean_trace and tracing["marker_occurrences"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
