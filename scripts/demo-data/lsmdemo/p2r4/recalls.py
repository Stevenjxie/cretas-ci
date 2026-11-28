"""Close two P2R3 recalls with exact readback of the original and returned stock."""

from decimal import Decimal
from urllib.parse import quote


def one(rows, kind):
    matched = [row for row in rows if row["kind"] == kind]
    if len(matched) != 1:
        raise RuntimeError(f"Expected one scoped {kind}, found {len(matched)}")
    return matched[0]


def sources(root, work, actor, db, require, read, evidence):
    selected = {}
    for key in ("LSM-20261015-01", "LSM-20261110-01"):
        directory = root / "p2r3-chains" / key
        cohort = read(directory / "p2-created-ids.json")
        require(cohort["factory_id"] == "LSMDEMO" and key in cohort["chains"], "Recall outside the exact P2R3 cohort")
        batch = cohort["chains"][key]["batch"]["result"]["id"]
        shipped_records = read(directory / "p2r2-chain-posted.json")
        shipped_ids = {row["id"] for row in shipped_records if row["kind"] == "delivery"}
        scope = actor.get(f"/quality-recalls/preview?batchId={batch}")
        require(len(scope["shipments"]) == len(scope["scopedBatches"]) == 1 and not scope.get("operationBlockedReason"),
                "Recall scope has unresolved operational targets")
        shipment, = scope["shipments"]
        stock, = scope["scopedBatches"]
        require(shipment["shipmentId"] in shipped_ids, "Recall shipment is outside the authorized cohort")
        exact, triggers = db.rows((work / "recall_source.sql").read_text(encoding="utf-8"), {
            "batch": batch, "shipment": shipment["shipmentId"], "stock": stock["id"],
        })
        evidence(f"{key}-recall-source", {"exact": exact, "triggers": triggers})
        require(exact["shipped"] == exact["produced"] == exact["allocation"] == Decimal(str(shipment["quantity"]))
                and exact["reserved"] == 0 and exact["shipment_status"] == "SHIPPED" and exact["signed_at"]
                and exact["shipment_date"] == f"{key[4:8]}-{key[8:10]}-{key[10:12]}"
                and exact["ownership"] == "COMPANY_OWNED" and exact["unit_cost"] > 0,
                "Source stock, signed date or disposal cost is not scoped and reconcilable")
        rec, = exact["receivables"]
        require(rec["amount"] == exact["shipment_amount"] and rec["date"] == exact["shipment_date"]
                and triggers["active"] == 0, "Source receivable or return side-effect preflight failed")
        selected[key] = {"exact": exact, "scope": scope, "triggers": triggers}
    evidence("recall-source-proof", selected)
    return selected


def scope_note(scope):
    return ("演示闭环。按实际签收子发运、成品出库分配及应收逐单核对。"
            + ("系统提示有可能关联的调拨，已按试验授权只纳入本轮实际发货批次，未确认调拨留待核对。"
               if scope["scopeIncomplete"] else ""))


def execute(key, candidate, actor, finance, db, sql_dir, evidence, require):
    before, preview = candidate["exact"], candidate["scope"]
    require(before["return_count"] == 0 or f"{key}-return" in actor.chain, "Source sale has an existing return")
    source_path = "/quality-recalls"
    quantity = before["shipped"]
    shipment = preview["shipments"][0]
    require(finance.actor_id != actor.actor_id, "Four-eyes approval must use an independent user")
    stored = actor.get(f"{source_path}?batchId={before['batch_id']}")
    require(not stored or f"{key}-open" in actor.chain, "Source batch already has a recall")
    event = actor.mutation(f"{key}-open", source_path, {
        "batchId": before["batch_id"], "reason": f"{key} 演示品控复核，已发货成品退回处置",
    }, entity="recall", readback="/quality-recalls/{id}")
    path = f"{source_path}/{event['id']}"
    require(event["batchId"] == before["batch_id"] and len(event["shipments"]) == 1
            and event["shipments"][0]["shipmentId"] == before["shipment_id"],
            "Recall creation readback changed shipment scope")
    ack = actor.mutation(f"{key}-ack", f"{path}/customer-ack", {
        "shipmentId": shipment["shipmentId"], "note": "演示客户回复登记，已核对模拟签收及退回数量，无对外发送",
    })
    require(ack["shipments"][0]["acknowledged"] is True, "Customer acknowledgment did not read back")
    order = actor.mutation(f"{key}-return", f"{path}/returns", {
        "shipmentId": shipment["returnShipmentId"] or shipment["shipmentId"],
        "quantity": float(quantity), "reason": "演示召回按签收数量全数退回隔离",
    }, entity="return_order", readback="/return-orders/{id}")
    require(order["sourceOrderId"] == before["sale_id"] and order["counterpartyId"] == before["customer_id"],
            "Return order source or customer changed")
    return_path = f"/return-orders/{order['id']}"
    for action, executor in (("submit", actor), ("approve", actor), ("finance-approve", finance), ("complete", actor)):
        executor.mutation(f"{key}-{action}", f"{return_path}/{action}", {})
    sql = (sql_dir / "recall_followup.sql").read_text(encoding="utf-8")
    params = {"return_id": order["id"], "disposal_id": "none"}
    opened = db.rows(sql, params)
    returned = one(opened, "returned_stock")
    pending = one(opened, "ar_adjustment")
    order_state = one(opened, "return")
    require(returned["original_stock"] == before["finished_id"] and returned["line_quantity"] == quantity
            and returned["unit"] == before["unit"] and returned["status"] == "DEFECTIVE"
            and returned["produced"] == quantity and returned["shipped"] == returned["reserved"] == 0
            and returned["unit_cost"] == before["unit_cost"] and returned["ownership"] == "COMPANY_OWNED",
            "Return receipt stock does not reconcile with the signed quantity and source cost")
    require(order_state["status"] == "COMPLETED" and order_state["finance_approved_by"] == finance.actor_id
            and pending["amount"] == -before["shipment_amount"] and pending["operator"] == actor.actor_id
            and pending["status"] in {"PENDING", "APPROVED"}, "Return approval and AR proposal do not reconcile")
    evidence(f"{key}-recall-before-settlement", opened)
    adjustment = finance.mutation(f"{key}-ar", f"/finance/adjustment/{pending['id']}/approve", {})
    require(adjustment["id"] == pending["id"] and adjustment["approvalStatus"] == "APPROVED",
            "Finance approval did not close the exact AR adjustment")
    disposal = actor.mutation(f"{key}-dispose", "/disposal-records", {
        "finishedGoodsBatchId": returned["id"], "disposalQuantity": float(quantity),
        "disposalType": "SCRAP", "disposalReason": f"{key} 退回隔离成品集中报废",
        "disposalMethod": "封存后报废", "notes": "六膳门演示数据",
    }, entity="disposal", readback="/disposal-records/{id}")
    approved = finance.mutation(f"{key}-disposal-approval", f"/disposal-records/{disposal['id']}/approve",
                                {"remark": "已核对退货入库和处置数量"}, method="PUT")
    require(approved["id"] == disposal["id"], "Disposal approval returned a different record")
    live = actor.get(path)
    require(live["canClose"] and not live["blockers"], "Product recall reports unresolved close blockers")
    closed = actor.mutation(f"{key}-close", f"{path}/close", {"note": scope_note(live)})
    follow = actor.get(f"{path}/follow-up")
    trace = actor.get("/traceability/full/" + quote(before["batch_number"], safe=""))
    closure = db.rows(sql, {**params, "disposal_id": disposal["id"]})
    after_ar, after_stock = one(closure, "ar_adjustment"), one(closure, "returned_stock")
    original, _ = db.rows((sql_dir / "recall_source.sql").read_text(encoding="utf-8"), {
        "batch": before["batch_id"], "shipment": before["shipment_id"], "stock": before["finished_id"],
    })
    require(closed["status"] == "COMPLETED" and follow["completed"] and trace
            and closed["shipments"][0]["returnedQuantity"] == float(quantity), "Recall or trace is incomplete")
    require(after_ar["amount"] == -before["shipment_amount"] and after_ar["status"] == "APPROVED"
            and after_ar["approver"] == finance.actor_id
            and after_ar["balance"] == original["customer_balance"] == pending["balance"] + pending["amount"],
            "AR adjustment did not conserve the customer balance")
    require(after_stock["produced"] == after_stock["shipped"] == after_stock["reserved"] == 0
            and after_stock["scrapped"] == quantity and original["shipped"] == before["shipped"]
            and original["produced"] == before["produced"] and original["receivables"] == before["receivables"],
            "Original and returned stocks do not conserve quantity")
    require(all(row["debit"] == row["credit"] for row in closure if row["kind"] == "voucher"),
            "A recall voucher is unbalanced")
    evidence(f"{key}-recall-complete", {"event": closed, "follow_up": follow, "trace_present": True,
                                      "original": original, "readback": closure, "disposal_id": disposal["id"]})


def account_for_completed(key, item, actor, finance, db, sql_dir, started, evidence, require, apply):
    event = item["event"]
    original = item["original"]
    order = one(item["readback"], "return")
    old_adjustment = one(item["readback"], "ar_adjustment")
    params = {"return_id": order["id"], "disposal_id": item["disposal_id"]}
    live = actor.get(f"/quality-recalls/{event['id']}/follow-up")
    require(live["completed"] and live["recallId"] == event["id"], "Recall completion did not persist")
    statement = (sql_dir / "recall_followup.sql").read_text(encoding="utf-8")
    rows = db.rows(statement, params)
    sale_returns = [row for row in rows if row.get("source") == "RETURN_ORDER"]
    require(len(sale_returns) == 1, "Return voucher is missing or ambiguous")
    voucher, = sale_returns
    disposal_voucher, = [row for row in rows if row.get("source") == "DISPOSAL_RECORD"]
    require(order["status"] == "COMPLETED" and old_adjustment["status"] == "APPROVED"
            and old_adjustment["approver"] == finance.actor_id and voucher["debit"] == voucher["credit"]
            == -Decimal(str(old_adjustment["amount"])) and disposal_voucher["status"] == "POSTED"
            and voucher["status"] in {"POSTED", "DRAFT"}, "Return voucher lacks scoped financial proof")
    args = {"event": event["id"], "batch": original["batch_id"], "shipment": original["shipment_id"],
            "actor": actor.actor_id, "return_id": order["id"], "key": key, "started": started, "apply": "false"}
    date_sql = (sql_dir / "recall_dates.sql").read_text(encoding="utf-8")
    preview = db.rows(date_sql, args)
    evidence(f"{key}-date-preview", preview)
    if not apply:
        return
    if voucher["status"] == "DRAFT":
        finance.mutation(f"{key}-return-voucher", f"/finance/vouchers/{voucher['id']}/post", {})
    final = db.rows(statement, params)
    require(sum(row.get("status") == "POSTED" for row in final if row["kind"] == "voucher") == 2,
            "Return and disposal vouchers must both be posted")
    evidence(f"{key}-posted", final)
    dates = db.rows(date_sql, {**args, "apply": "true"})
    require(dates[0] == preview[0] and dates[1]["event"] == event["id"], "Recall date write scope changed")
    require(actor.get(f"/quality-recalls/{event['id']}")["status"] == "COMPLETED", "Dated recall no longer closed")
    evidence(f"{key}-dates", dates)
