"""Read back the corrected LSMDEMO pilot without rewriting earlier evidence."""

import argparse
import json
import runpy
import subprocess
from decimal import Decimal
from pathlib import Path

from p2r2_dates import verify_balances, verify_issued_lots


HERE = Path(__file__).resolve().parent
PILOT = runpy.run_path(str(HERE / "p2r2-pilot.py"))
OLD_LOT = "cf07fb47-8c16-4265-97e5-cea61454ca68"
NEW_LOT = "ec105932-d9d7-4387-a1e3-e9f1bc6ccf47"
STOCK_VARS = {"old_lot": OLD_LOT, "new_lot": NEW_LOT}
require = PILOT["require"]


class EvidencePilot(PILOT["Pilot"]):
    def log(self, kind, **values):
        print(json.dumps({"kind": kind, **values}, ensure_ascii=True, default=str), flush=True)


def save(path, data):
    PILOT["atomically_write"](path, json.loads(json.dumps(data, default=str)))


def read_rows(file):
    return [json.loads(line, parse_float=Decimal) for line in file.read_text(encoding="utf-8-sig").splitlines()]


def get_sql(name, variables=None):
    return PILOT["sql_rows"]((HERE / name).read_text(encoding="utf-8"), variables)


def verify_stock(before, after, ids):
    old, new = ({row["id"]: row for row in rows if row["kind"] == "lot"} for rows in (before, after))
    for lot_id, used, available, status in ((OLD_LOT, "0.186", "0.814", "AVAILABLE"),
                                           (NEW_LOT, "93", "0", "USED_UP")):
        b, a = old[lot_id], new[lot_id]
        require(a["created_at"] == b["created_at"] and a["version"] == b["version"] + 1
                and a["used"] == Decimal(used) and a["status"] == status
                and a["received"] - a["used"] - a["reserved"] == Decimal(available),
                f"Lot balance or audit check failed for {lot_id}")
    uses = {row["id"]: row for row in after if row["kind"] == "consumption"}
    use_before = next(row for row in before if row["kind"] == "consumption" and row["id"] == 5337)
    require(set(uses) == {5337, 5338} and uses[5337]["lot"] == uses[5338]["lot"] == NEW_LOT
            and uses[5337]["quantity"] + uses[5338]["quantity"] == 93
            and all(uses[5337][field] == use_before[field] for field in
                    ("created_at", "price", "cost", "consumed_at", "consumption_time", "deducted_at")),
            "Exact consumption movement or audit verification failed")
    grouped = {row["kind"]: row["rows"] for row in after if "rows" in row}
    allocations = [a for a in grouped["input_allocations"] if a["process_sheet_row_id"] == 2095
                   and a["deleted_at"] is None]
    require(len(allocations) == 1 and allocations[0]["id"] == 1297
            and allocations[0]["material_batch_id"] == NEW_LOT and allocations[0]["quantity"] == 93,
            "Active process allocation does not match corrected source")
    row = next(row for row in after if row["kind"] == "process_row")
    require(not row["uses_old_id"] and row["uses_new_id"] and len(row["raw_inputs"]) == 1
            and row["raw_inputs"][0]["quantity"] == 93, "Process sheet still shows the old source")
    for key in ("edges", "outbox"):
        moved = [row for row in grouped[key] if row.get("meta", {}).get("refKey") == "consumption:5337"]
        require(len(moved) == 1 and moved[0]["source_id"] == NEW_LOT and moved[0]["quantity_used"] == Decimal("0.814"),
                f"Incorrect source in {key}")
    pilot_targets = {(1, "11998"), (2, ids["finished"]), (3, ids["child"])}
    for lot_id in (OLD_LOT, NEW_LOT):
        targets = {(row["depth"], row["descendant_id"]) for row in grouped["closure"] if row["ancestor_id"] == lot_id}
        require((targets & pilot_targets) == (pilot_targets if lot_id == NEW_LOT else set()),
                f"Incorrect pilot closure for {lot_id}")
    before_groups = {row["kind"]: row["rows"] for row in before if "rows" in row}
    require([row for row in before_groups["closure"] if (row["depth"], row["descendant_id"]) not in pilot_targets]
            == [row for row in grouped["closure"] if (row["depth"], row["descendant_id"]) not in pilot_targets],
            "An unrelated historical closure changed")
    require(all(before_groups[key] == grouped[key] for key in ("warehouse_movements", "qc_movements", "requisitions")),
            "A separate stock movement or issued document changed")
    return sum(old[lot_id]["updated_at"] != new[lot_id]["updated_at"] for lot_id in (OLD_LOT, NEW_LOT)) + (
        use_before["updated_at"] != uses[5337]["updated_at"])


def tenant_counts(rows):
    return {row["module"]: (row["non_target_rows_by_factory"], row["unowned_rows"])
            for row in rows if row["kind"] == "module"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    directory = args.directory
    pilot = EvidencePilot(directory, PILOT["PILOT_DAY"], 1, False)
    pilot.login()
    ids = pilot.chain_ids()
    stock = get_sql("p2r3-pilot-stock-readback.sql", STOCK_VARS)
    chain = get_sql("p2r2-chain-readback.sql", ids)
    main_before = read_rows(directory / "p2r3-main-before.jsonl")
    main_after = get_sql("p2-preflight.sql")
    save(directory / "p2r3-stock-after.json", stock)
    save(directory / "p2r3-pilot-chain-after.json", chain)
    save(directory / "p2r3-main-after.json", main_after)
    trigger_updates = verify_stock(read_rows(directory / "p2r3-stock-before.jsonl"), stock, ids)
    vouchers, issued, transactions = verify_balances(chain, ids, pilot.business_date, Decimal(93),
                                                     pilot.master["materialId"], pilot.master["packagingId"])
    verify_issued_lots(chain, pilot.business_date)
    require(all(row["status"] == "POSTED" for row in vouchers), "Expected two posted vouchers")
    require(all(row["transaction_date"] == pilot.business_date for row in transactions.values()),
            "AR/AP did not use source dates")
    previous = json.loads((directory / "p2r3-pilot-chain-before.json").read_text(encoding="utf-8"))
    financial_kinds = {"ar_ap", "voucher", "voucher_entry", "receipt", "delivery"}
    require(sorted(json.dumps(row, sort_keys=True, default=str) for row in chain if row["kind"] in financial_kinds)
            == sorted(json.dumps(row, sort_keys=True) for row in previous if row["kind"] in financial_kinds),
            "Financial, delivery or receipt rows differ from the previously posted pilot")
    old_counts, new_counts = tenant_counts(main_before), tenant_counts(main_after)
    require(len(old_counts) == 31 and old_counts == new_counts, "Outside-tenant row counts changed")
    side_effects = next(row for row in chain if row["kind"] == "side_effects")
    require(side_effects["business_audit_rows"] > 0 and not side_effects["notifications_by_channel"],
            "Notification negative check or business audit positive check failed")
    llm = subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=8", PILOT["DB_HOST"],
                          f"sudo -u postgres psql -X -qAt -d smartbi_prod_db -v started={ids['started']} -f -"],
                         input=(HERE / "p2r2-side-effects.sql").read_bytes(), capture_output=True, check=True, timeout=35)
    llm_readback = json.loads(llm.stdout)
    require(llm_readback["kind"] == "llm_usage" and llm_readback["count"] == 0, "LLM usage is nonzero")

    batch_number = pilot.chain["batch"]["result"]["batchNumber"]
    routes = {
        "batch": f"/traceability/full/{batch_number}",
        "sales": f"/sales/orders/{ids['sale']}/document-trace",
        "production": f"/production-plans/{ids['plan']}/document-trace",
        "inventory_ledger": "/inventory/ledger?startDate=2026-06-01&endDate=2026-06-30",
        "finished_ledger": "/inventory/ledger/by-kind?startDate=2026-06-01&endDate=2026-06-30&materialKind=FINISHED_GOODS",
    }
    traces = {name: pilot.get(path) for name, path in routes.items()}
    save(directory / "p2r3-pilot-traces.json", traces)
    require(all(traces.values()), "Empty pilot trace or ledger")
    upstream = json.dumps(traces["batch"], ensure_ascii=False)
    old_label = next(row["batch_number"] for row in stock if row.get("id") == OLD_LOT)
    new_label = next(row["batch_number"] for row in stock if row.get("id") == NEW_LOT)
    require((NEW_LOT in upstream or new_label in upstream) and OLD_LOT not in upstream and old_label not in upstream,
            "Traceability API failed the old/new lot control")
    evidence = {"status": "passed", "issued": issued, "transactions": transactions, "vouchers": vouchers,
                "automatic_updated_at_rows": trigger_updates, "other_factories_modules": len(old_counts),
                "llm_usage": llm_readback, "side_effects": side_effects, "trace_routes": list(routes)}
    save(directory / "p2r3-pilot-acceptance.json", evidence)
    print(json.dumps(evidence, ensure_ascii=True, default=str), flush=True)


if __name__ == "__main__":
    main()
