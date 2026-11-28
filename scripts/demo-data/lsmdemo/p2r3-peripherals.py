"""Populate LSMDEMO peripheral modules after the reconciled core run."""

import argparse
import json
import runpy
from datetime import date, timedelta
from pathlib import Path


HERE = Path(__file__).resolve().parent
EXPAND = runpy.run_path(str(HERE / "p2r3-expand.py"))
PILOT = EXPAND["PILOT"]
Pilot = PILOT["Pilot"]
save = PILOT["atomically_write"]
require = PILOT["require"]
sql_rows = PILOT["sql_rows"]


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def verified_batches(root):
    summaries = [read_json(root / f"p2r3-month-2026-{month:02d}.json") for month in range(6, 12)]
    require(all(item["etl"]["status"] == "confirmed" for item in summaries), "Month ETL was not confirmed")
    cohorts = []
    for day, ordinal in EXPAND["lots"](EXPAND["FIRST_DAY"], EXPAND["LAST_DAY"]):
        key = f"LSM-{day:%Y%m%d}-{ordinal:02d}"
        if key == "LSM-20260602-01":
            EXPAND["expansion_gate"](root)
            directory = root
        else:
            directory = root / "p2r3-chains" / key
            result = read_json(directory / "reconciled.json")
            require(result["other_factory_modules"] == 31, f"Unconfirmed core batch {key}")
        manifest = read_json(directory / "p2-created-ids.json")
        require(manifest["factory_id"] == "LSMDEMO", "Batch ID ledger crosses tenant")
        batch = manifest["chains"][key]["batch"]["result"]
        finished, = [row for row in read_json(directory / "p2r2-chain-posted.json") if row["kind"] == "finished"]
        require(finished["production_date"] == day.isoformat() and finished["batch_number"] == batch["batchNumber"]
                and finished["expire_date"] and date.fromisoformat(finished["expire_date"]) > day,
                f"Finished stock dates or batch number are missing for {key}")
        cohorts.append((key, day, batch, date.fromisoformat(finished["expire_date"])))
    require(len(cohorts) == sum(item["chains"] for item in summaries), "Peripheral cohort is missing core batches")
    return cohorts


class PeripheralRun(Pilot):
    def __init__(self, root):
        self.root = root
        directory = root / "p2r3-peripherals"
        directory.mkdir(exist_ok=True)
        save(directory / "master-sample.json", read_json(root / "master-sample.json"))
        if not (directory / "p2-created-ids.json").exists():
            save(directory / "p2-created-ids.json", {"task": "LSMDEMO-DATA-1127-P2R3", "factory_id": "LSMDEMO",
                                                     "ids": [], "chains": {}})
        super().__init__(directory, EXPAND["LAST_DAY"], 99, True)

    def departments(self):
        active = self.get("/departments/active")
        by_code = {row["code"]: row for row in active}
        names = ["生产部", "仓储物流部", "品控部", "采购部", "销售部", "综合管理部"]
        for position, name in enumerate(names, 1):
            code = f"LSM-DEPT-{position:02d}"
            row = by_code.get(code)
            if row is None:
                row = self.mutation(f"department-{code}", "/departments", {
                    "name": name, "code": code, "description": "六膳门演示工厂部门",
                    "isActive": True, "displayOrder": position,
                }, entity="department", readback="/departments/{id}")
            require(row["name"] == name and row["code"] == code, "Department readback mismatch")
        rows = [row for row in self.get("/departments/active") if row["code"] in {f"LSM-DEPT-{i:02d}" for i in range(1, 7)}]
        require(len(rows) == 6, "Six distinct departments were not read back")
        return [{"id": row["id"], "name": row["name"], "code": row["code"]} for row in rows]

    def labels(self, cohorts):
        body = []
        for key, day, batch, expires in cohorts:
            require(batch["productTypeId"] == self.master["productId"] and isinstance(batch["id"], int),
                    "An unregistered product or batch entered the label request")
            code = "LSMDEMO-LABEL-" + key
            body.append({"labelCode": code, "labelType": "QR_CODE", "batchType": "PRODUCTION",
                         "batchId": str(batch["id"]), "productionBatchId": batch["id"],
                         "traceCode": batch["batchNumber"], "qrContent": batch["batchNumber"],
                         "productName": batch["productName"], "specification": "250 g／盒",
                         "productionDate": day.isoformat() + "T10:04:00",
                         "expiryDate": expires.isoformat() + "T10:04:00",
                         "shelfLifeDays": (expires - day).days, "status": "ACTIVE"})
        ids = []
        for start in range(0, len(body), 20):
            portion = body[start:start + 20]
            rows = self.mutation(f"labels-{start // 20:02d}", "/labels/batch", portion)
            require(isinstance(rows, list) and len(rows) == len(portion), "Label batch response size mismatch")
            self.record_ids("label", [row["id"] for row in rows])
            codes = "_".join(row["labelCode"] for row in portion)
            actual = sql_rows("""BEGIN READ ONLY;
                SELECT jsonb_build_object('id', id, 'code', label_code, 'batch', production_batch_id,
                    'trace', trace_code, 'print_count', print_count, 'printed_at', last_printed_at, 'status', status,
                    'produced', production_date::date, 'expires', expiry_date::date)
                FROM public.labels WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
                    AND label_code = ANY(string_to_array(:'codes', '_')) ORDER BY label_code;
                ROLLBACK;""", {"codes": codes})
            require({row["id"] for row in actual} == {row["id"] for row in rows}
                    and [(row["code"], row["batch"], row["trace"], row["produced"], row["expires"])
                         for row in actual] ==
                    [(item["labelCode"], item["productionBatchId"], item["traceCode"],
                      item["productionDate"][:10], item["expiryDate"][:10]) for item in portion]
                    and all(row["status"] == "ACTIVE" and row["print_count"] == 0 and row["printed_at"] is None for row in actual),
                    "Label scope, batch linkage or printing check failed")
            ids.extend(row["id"] for row in actual)
        return ids

    def maintenance(self):
        monitored = {str(i) for i in (922, 923, 924, 925)}
        known = sql_rows("""BEGIN READ ONLY;
            SELECT jsonb_build_object('id', id, 'last', last_maintenance_date) FROM public.factory_equipment
            WHERE factory_id = 'LSMDEMO' AND id IN (922,923,924,925) AND status = 'active' AND deleted_at IS NULL;
            ROLLBACK;""")
        require({str(row["id"]) for row in known} == monitored, "Maintenance device scope changed")
        results = []
        for n in range(18):
            equip = str(922 + n % 4)
            day = date(2026, 7, 10) + timedelta(days=n * 8)
            marker = f"LSMDEMO-DATA-1127-保养-{n + 1:02d}"
            route = f"/equipment/{equip}/maintenance"
            path = self.chain.get(f"maintenance-{n + 1:02d}")
            active = self.get(f"/equipment/{equip}")
            require(str(active["id"]) == equip, "Equipment changed before maintenance")
            if not path:
                last = active.get("lastMaintenanceDate")
                require(last is None or date.fromisoformat(last[:10]) <= day, "Synthetic maintenance would regress last maintenance date")
            self.mutation(f"maintenance-{n + 1:02d}", route, {
                "maintenanceDate": day.isoformat(), "cost": 180 + (n % 6) * 25,
                "description": f"{marker} 清洁、校准及密封巡检",
            })
            result = self.get(route + "-history")
            rows = [row for row in result if str(row.get("description", "")).startswith(marker)]
            require(len(rows) == 1 and rows[0]["maintenanceDate"][:10] == day.isoformat(), "Maintenance write lacks exact readback")
            self.record_ids("equipment_maintenance", [rows[0]["id"]])
            results.append(rows[0]["id"])
        return results

    def cost(self):
        route = "/config/cost-settings"
        before = self.get(route)
        if not before.get("laborHourlyRate"):
            self.mutation("default-labor-rate", route, {"laborHourlyRate": 26}, method="PUT")
        result = self.get(route)
        require(result["laborHourlyRate"] > 0, "Configured labor rate unavailable")
        return {"before": before, "after": result}

    def query_templates(self):
        route = "/smart-bi/query-templates"
        existing = {row["name"]: row for row in self.get(route)}
        definitions = (
            ("月度成品实收与良品率", "生产分析", "列出2026年6月至11月每月各产品的仓库实收量和良品率。"),
            ("发运与应收月度对账", "财务分析", "比较2026年6月至11月每月发运金额和对应的应收挂账金额。"),
            ("每月熟食发运趋势", "销售分析", "列出2026年6月至11月每月熟食发运的数量和金额。"),
        )
        ids = []
        for i, (name, category, query) in enumerate(definitions):
            row = existing.get(name)
            if row is None:
                row = self.mutation(f"query-template-{i}", route, {"name": name, "category": category,
                                    "queryTemplate": query, "description": name, "parameters": "[]"},
                                    entity="smartbi_query_template")
            require(row["name"] == name and row["queryTemplate"] == query, "Template readback changed")
            ids.append(row["id"])
        require(set(ids) <= {row["id"] for row in self.get(route)}, "Query template list lacks recorded IDs")
        return ids

    def sql_history(self, name, filename, commit_flag, expected_counts, extract_ids, extract_added):
        statement = (HERE / filename).read_text(encoding="utf-8")
        step = f"history-{name}"
        baseline_path = self.directory / f"{name}-before.json"
        result_path = self.directory / f"{name}-dml.json"
        current = sql_rows(statement, {commit_flag: "false"})
        require(current[-1]["kind"].endswith("rolled_back"), "History plan did not return rollback proof")
        if not self.chain.get(step):
            save(baseline_path, current)
            self.chain[step] = {"status": "pending", "baseline": baseline_path.name}
            save(self.manifest, self.state)
        baseline = extract_ids(read_json(baseline_path))
        current_ids = extract_ids(current)
        if all(len(current_ids[key]) == count for key, count in expected_counts.items()):
            after = current_ids
        else:
            require(current_ids == baseline, "History readback found a partial outcome")
            applied = sql_rows(statement, {commit_flag: "true"})
            save(result_path, applied)
            after = extract_ids(sql_rows(statement, {commit_flag: "false"}))
        require(all(len(after[key]) == count and baseline[key] <= after[key] for key, count in expected_counts.items()),
                "History ID/readback count differs from the plan")
        new = {key: sorted(after[key] - baseline[key]) for key in after}
        if result_path.exists():
            require({key: set(ids) for key, ids in new.items()} == extract_added(read_json(result_path)),
                    "Recovered ID set differs from the mutation acknowledgement")
        for key, ids in new.items():
            self.record_ids(key, ids)
        self.chain[step]["status"] = "confirmed"
        save(self.manifest, self.state)
        return {"before": {key: len(ids) for key, ids in baseline.items()},
                "after": {key: len(ids) for key, ids in after.items()}, "new_ids": new}

    def device_history(self):
        return self.sql_history("device-history", "p2r3-device-history.sql", "commit_history", {
            "cold_chain_temp_readings": 4320, "cold_chain_alerts": 20, "equipment_alerts": 24,
        }, lambda rows: {row["table"]: set(row["ids"]) for row in rows if row["kind"] == "device_history_full_ids"},
           lambda rows: {row["table"]: set(row["ids"]) for row in rows if row["kind"] == "device_history_rows"})

    def shifts(self):
        result = self.sql_history("shifts", "p2r3-shifts.sql", "commit_shifts", {"attendance_shift": 3},
                                  lambda rows: {"attendance_shift": set(next(row["ids"] for row in rows
                                                                            if row["kind"] == "shift_existing_ids"))},
                                  lambda rows: {"attendance_shift": set(next(row["ids"] for row in rows
                                                                             if row["kind"] == "shift_added"))})
        live = self.get("/hr/attendance-shifts")
        require(set(result["new_ids"]["attendance_shift"]) <= {row["id"] for row in live}, "Shift API readback lacks new IDs")
        return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--module", choices=["labels", "departments", "maintenance", "cost", "device-history", "shifts",
                                             "query_templates"], required=True)
    parser.add_argument("--execute", choices=["LSMDEMO-P2R3"])
    args = parser.parse_args()
    cohorts = verified_batches(args.directory)
    if not args.execute:
        print(json.dumps({"module": args.module, "verified_batch_cohort": len(cohorts)}))
        return
    runner = PeripheralRun(args.directory)
    runner.login()
    runner.log("notification_gateway", **PILOT["gateway_check"]())
    checkpoint = runner.directory / f"{args.module}-audit-window.json"
    if checkpoint.exists():
        audit_window = read_json(checkpoint)
        require(not audit_window.get("prohibited_side_effect"), "A prior attempt recorded a prohibited side effect")
    else:
        started, = sql_rows("SELECT to_jsonb(floor(extract(epoch FROM statement_timestamp()))::bigint);")
        audit_window = {"started": started, "outside": EXPAND["outside_counts"]()}
        save(checkpoint, audit_window)
    started = audit_window["started"]
    before = {key: tuple(value) for key, value in audit_window["outside"].items()}
    operation = getattr(runner, args.module.replace("-", "_"))
    result = operation(cohorts) if args.module == "labels" else operation()
    notification, = sql_rows("""BEGIN READ ONLY;
        SELECT to_jsonb(count(*)) FROM public.notify_logs WHERE factory_id = 'LSMDEMO'
            AND sent_at >= to_timestamp(:'started'::bigint);
        ROLLBACK;""", {"started": started})
    with EXPAND["ScopedDatabase"](PILOT["DB_HOST"]) as db:
        llm, = db.rows((HERE / "p2r2-side-effects.sql").read_text(encoding="utf-8"),
                      {"started": started}, database="smartbi_prod_db")
    if notification != 0 or llm["kind"] != "llm_usage" or llm["count"] != 0:
        audit_window["prohibited_side_effect"] = {"notifications": notification, "llm": llm}
        save(checkpoint, audit_window)
        raise RuntimeError("Peripheral module produced a prohibited side effect")
    save(runner.directory / f"{args.module}-result.json", {"result": result,
         "other_factory_modules": EXPAND["verify_outside_counts"](before), "notifications": notification, "llm": llm})


if __name__ == "__main__":
    main()
