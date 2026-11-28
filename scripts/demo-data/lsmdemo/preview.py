"""Render proposed LSMDEMO requests and date adjustments without a transport."""

import argparse
import json
import re
from datetime import date, datetime, timedelta
from pathlib import Path

FACTORY = "LSMDEMO"
START = date(2026, 6, 1)
END = date(2026, 11, 27)
BASE = f"/api/mobile/{FACTORY}"
DATE_COLUMNS = {
    "purchase_orders": ("order_date", "expected_delivery_date", "approved_at", "finance_reviewed_at"),
    "purchase_receive_records": ("receive_date",),
    "material_batches": ("purchase_date", "inbound_date", "production_date", "expire_date"),
    "production_plans": ("planned_date", "batch_date", "start_time", "end_time", "approved_at"),
    "production_batches": ("start_time", "end_time"),
    "work_process_tasks": ("actual_start_at", "actual_end_at", "completed_at"),
    "production_reports": ("report_date", "production_start_time", "production_end_time", "approved_at", "settled_at"),
    "production_settlements": ("settled_at", "warehouse_received_at"),
    "finished_goods_batches": ("production_date", "expire_date"),
    "quality_inspections": ("inspection_date",),
    "sales_orders": ("order_date", "required_delivery_date", "confirmed_at", "finance_reviewed_at"),
    "sales_delivery_records": ("delivery_date", "signed_at"),
    "shipment_records": ("shipment_date",),
    "ar_ap_transactions": ("transaction_date", "due_date", "approved_at"),
    "labels": ("production_date", "expiry_date", "last_printed_at", "applied_at"),
    "time_clock_records": ("clock_date", "clock_in_time", "clock_out_time"),
    "attendance_exceptions": ("work_date", "processed_at"),
    "recall_events": ("trigger_time", "completed_at"),
    "cold_chain_temp_readings": ("recorded_at",),
    "cold_chain_alerts": ("alert_time", "acknowledged_at", "resolved_at"),
    "equipment_alerts": ("triggered_at", "acknowledged_at", "resolved_at"),
}


def daily_lots(day):
    seasonal_boost = {6: 0, 7: 1, 8: 0, 9: 1, 10: 2, 11: 1}
    return (6 if day.weekday() < 5 else 3) + seasonal_boost[day.month]


def emit(kind, **fields):
    print(json.dumps({"kind": kind, **fields}, ensure_ascii=False))


def proposed_lot(day, index, master):
    business_date = day.isoformat()
    key = f"LSM-{day:%Y%m%d}-{index:02d}"
    target_yield = 88 + (day.toordinal() * 7 + index * 5) % 9
    raw_kg = 25 * (1 + (day.toordinal() + index) % 2)
    # Each percentage point of a 25 kg lot is exactly one 250 g pack.
    packs = raw_kg * target_yield * 4 // 100
    working_kg = packs / 4
    plan = "{plan.id}"
    receipt = "{receipt.id}"
    delivery = "{delivery.id}"
    sales = "{sales.id}"
    batch = "{batch.id}"
    shipment = "{shipment.id}"
    requisition = "{requisition.id}"

    def step(method, path, payload=None, requires=None):
        emit("request_preview", key=key, method=method, path=BASE + "/" + path,
             body=payload, requires=requires)

    emit("lot", key=key, factoryId=FACTORY, businessDate=business_date,
         workflowRevisionId=master["workflowRevisionId"], rawKg=raw_kg, outputKg=working_kg, packs=packs,
         yieldPercent=round(working_kg * 100 / raw_kg, 2))
    step("POST", "sales/orders", {
        "customerId": master["customerId"], "orderDate": business_date,
        "requiredDeliveryDate": business_date, "remark": key,
        "processingMode": "STANDARD_SALE", "materialSupplyMode": "FACTORY_SUPPLIED",
        "items": [{"productTypeId": master["productId"], "quantity": packs, "unit": "盒", "unitPrice": 29.8}],
    })
    step("POST", "purchase/orders", {
        "supplierId": master["supplierId"], "orderDate": business_date, "purchaseType": "DIRECT",
        "remark": key, "salesOrderId": sales,
        "items": [
            {"materialTypeId": master["materialId"], "quantity": raw_kg, "unit": "kg", "priceUnit": "kg", "unitPrice": 46},
            {"materialTypeId": master["packagingId"], "quantity": packs, "unit": "个", "priceUnit": "个", "unitPrice": 0.65},
        ],
    })
    step("POST", "purchase/orders/{purchase.id}/submit", {})
    emit("approval_checkpoint", key=key, document="PURCHASE_ORDER",
         requires="按实际审批链由有权角色完成，回读 APPROVED/FINANCE_APPROVED")
    step("POST", "warehouse/receiving/receipts", {
        "purchaseOrderId": "{purchase.id}", "supplierId": master["supplierId"],
        "warehouseId": master["rawWarehouseId"], "receiveDate": business_date, "remark": key,
        "items": "{purchase.items mapped to receipt items with purchaseOrderItemId}",
    })
    step("POST", f"warehouse/receiving/receipts/{receipt}/confirm", {})
    step("POST", f"sales/orders/{sales}/confirm", {})
    step("POST", f"sales/orders/{sales}/submit-for-review", {})
    step("POST", f"sales/orders/{sales}/finance-approve", {}, "按当前权限和审批人分工")
    step("POST", "production-plans/batch-from-so", {
        "sourceOrderId": sales, "itemIds": ["{sales.items[0].id}"],
        "plannedDate": business_date, "batchDate": business_date,
        "notes": key, "confirmPotentialDuplicate": False,
    })
    step("POST", f"production-plans/{plan}/create-batch", {})
    step("POST", "material-requisitions/generate", {"productionPlanId": plan, "plannedRawInputKg": raw_kg})
    step("PUT", f"material-requisitions/{requisition}/start-picking", {})
    step("PUT", f"material-requisitions/{requisition}/confirm-picking", {
        "items": "{requisition.items bound to receipt items and material batches by materialTypeId}",
    })
    step("PUT", f"material-requisitions/{requisition}/transfer", {})
    step("PUT", f"material-requisitions/{requisition}/receive", {})
    for order in range(1, 7):
        port = f"{{workflow.process[{order}]"
        step("POST", f"production-plans/{plan}/process-sheet/row/submit", {
            "clientRowId": f"{key}-P{order}", "idempotencyKey": f"{key}-P{order}",
            "processCode": port + ".code}", "processName": port + ".name}",
            "processOrder": order, "processDate": business_date, "finished": order == 6,
            "inputQuantity": raw_kg if order == 1 else port + ".inputQuantity}",
            "outputQuantity": packs if order == 6 else port + ".outputQuantity}",
            "inputUnit": port + ".input.unit}", "outputUnit": port + ".output.unit}",
            "unit": port + ".output.unit}", "productTypeId": port + ".output.skuId}",
            "materialNodeId": port + ".output.materialNodeId}", "workflowPortId": port + ".output.id}",
            "laborSegments": [{"startTime": f"09:{(order - 1) * 8:02d}",
                               "endTime": f"09:{(order - 1) * 8 + 7:02d}", "workerCount": 3}],
            ("rawMaterialInputs" if order == 1 else "upstreamSources"): port + ".scopedSources}",
            **({"productWeight": working_kg} if order == 6 else {}),
        }, "使用发布工艺快照、引用上工序实际批号、读回 SUBMITTED")
    step("GET", f"production-plans/{plan}/settlement-prefill")
    step("POST", f"production-plans/{plan}/settle", {
        "idempotencyKey": f"{key}-SETTLE", "confirm": True, "actualFinishedQuantity": packs,
        "quantityUnit": "盒", "defectCountOutcome": "NONE_CONFIRMED",
    }, "结单预检清洁")
    step("POST", f"production-plans/{plan}/warehouse-receipt", {
        "idempotencyKey": f"{key}-RECEIVE", "outputLines": [{
            "productTypeId": master["productId"], "batchNumber": "{report6.batchNumber}",
            "receivedQuantity": packs, "quantityUnit": "盒",
        }],
    }, "只在待入库时执行，随后读取实际已入库成品批 ID")
    step("GET", f"processing/batches/{batch}/quality-form")
    step("POST", f"processing/batches/{batch}/quality-inspections",
         "{dynamicQualityChecks from quality form, signed by QC actor}", "质检合格后才可发货")
    step("POST", "sales/deliveries", {
        "salesOrderId": sales, "customerId": master["customerId"], "deliveryDate": business_date,
        "remark": key, "idempotencyKey": f"{key}-DELIVERY",
        "items": [{"salesOrderItemId": "{sales.items[0].id}", "productTypeId": master["productId"],
                   "deliveredQuantity": packs, "unit": "盒", "unitPrice": 29.8}],
    })
    step("POST", f"sales/deliveries/{delivery}/shipments", {
        "idempotencyKey": f"{key}-SHIP", "plannedShipmentDate": business_date,
        "deliveryMethod": "LOGISTICS", "deliveryMode": "FULL",
        "items": [{"parentDeliveryItemId": "{delivery.items[0].id}", "quantity": packs}],
    })
    step("POST", "sales-deliveries/items/{shipment.items[0].id}/batch-allocations", {
        "allocations": [{"finishedGoodsBatchId": "{warehouseReceipt.finishedGoodsBatchId}", "allocatedQty": packs}],
    })
    step("POST", f"warehouse/deliveries/{shipment}/confirm", {
        "actualQuantities": {"{shipment.items[0].id}": packs},
    })
    step("GET", f"sales/orders/{sales}/document-trace", requires="核实子发运、实发数和追溯边")
    step("POST", "finance/vouchers/generate",
         {"businessType": "{verified non-duplicated shipment or receipt source type}",
          "businessId": "{resolved source ID}"}, "先核对自动应收和自动凭证，已有则复用")
    step("POST", "finance/vouchers/{voucher.id}/post", {},
         "法定业务日期和对应期间按凭证服务校验，核对分录后由财务角色过账")
    step("POST", "labels", "{label request for admitted finished lot}")
    step("POST", "labels/{label.id}/print", {}, "只记录打印，避免向真实打印设备投递任务")


def read_master(path):
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if not isinstance(data, dict) or data.get("factoryId") != FACTORY:
        raise ValueError("Only a verified LSMDEMO master-data manifest is accepted")
    for key in ("supplierId", "customerId", "rawWarehouseId", "productId", "materialId", "packagingId"):
        value = data.get(key)
        if not isinstance(value, str) or not re.fullmatch(r"[a-zA-Z0-9_-]+", value):
            raise ValueError(f"Missing or invalid {key}")
    revision = data.get("workflowRevisionId")
    if type(revision) is not int or revision < 1:
        raise ValueError("Missing or invalid workflowRevisionId")
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dry-run", action="store_true", required=True)
    parser.add_argument("--day", type=lambda value: datetime.strptime(value, "%Y-%m-%d").date(), required=True)
    parser.add_argument("--master", type=Path, required=True)
    args = parser.parse_args()
    if not START <= args.day <= END:
        parser.error(f"day must be in {START} through {END}")
    master = read_master(args.master)
    schedule = {}
    for offset in range((END - START).days + 1):
        day = START + timedelta(days=offset)
        month = day.strftime("%Y-%m")
        schedule[month] = schedule.get(month, 0) + daily_lots(day)
    emit("calendar", factoryId=FACTORY, perMonth=schedule, lots=sum(schedule.values()))
    for lot in range(1, daily_lots(args.day) + 1):
        proposed_lot(args.day, lot, master)
    for table, columns in DATE_COLUMNS.items():
        assignments = ", ".join(f"{column} = :{column}" for column in columns)
        emit("sql_preview", table=table, syntax=(
            f"UPDATE public.{table} SET {assignments} "
            "WHERE factory_id = 'LSMDEMO' AND id = ANY(:new_ids) "
            "RETURNING id, factory_id"
        ), requires="manifest IDs + expected before-values + row-count assertions; open transaction for the whole chain")
    emit("etl_preview", method="POST", path="/api/smartbi/factory/etl/trigger",
         body={"factoryId": FACTORY}, requires="全批业务读回通过后才刷新和轮询状态")
    emit("dry_run_complete", factoryId=FACTORY, date=args.day.isoformat(),
         plannedLots=daily_lots(args.day), networkRequestsSent=0, sqlStatementsExecuted=0)


if __name__ == "__main__":
    main()
