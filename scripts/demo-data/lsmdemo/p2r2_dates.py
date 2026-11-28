"""Prepare exact-ID historical date updates for the LSMDEMO pilot chain."""

from datetime import date, datetime
from decimal import Decimal


DATE_FIELDS = {
    "ar_ap": ("ar_ap_transactions", {"transaction_date": None, "due_date": None, "approved_at": "10:25"}),
    "purchase": ("purchase_orders", {"approved_at": "07:20", "finance_reviewed_at": "07:25"}),
    "sale": ("sales_orders", {"confirmed_at": "08:05", "finance_reviewed_at": "08:10"}),
    "plan": ("production_plans", {"start_time": "08:45", "end_time": "10:00", "approved_at": "08:15"}),
    "batch": ("production_batches", {"start_time": "08:45", "end_time": "10:04"}),
    "report": ("production_reports", {"report_date": None, "production_start_time": "09:00",
                                        "production_end_time": "09:47", "approved_at": "09:50", "settled_at": "10:00"}),
    "settlement": ("production_settlements", {"settled_at": "10:00", "warehouse_received_at": "10:04"}),
    "finished": ("finished_goods_batches", {"production_date": None, "expire_date": None}),
    "quality": ("quality_inspections", {"inspection_date": None}),
    "delivery": ("sales_delivery_records", {"signed_at": "10:20"}),
    "workshop_lot": ("material_batches", {"inbound_date": None}),
    "consumption": ("material_consumptions", {"consumption_time": "09:43", "consumed_at": "09:43"}),
}
UPDATE_TIMESTAMP_TABLES = {"production_plans", "production_batches", "quality_inspections",
                           "material_consumptions", "material_batches"}


def verify_balances(rows, ids, date_text, packs, raw_id, packaging_id):
    """Fail before adjusting dates if the completed chain does not reconcile."""
    transaction_rows = [row for row in rows if row["kind"] == "ar_ap"]
    ar_ap = {row["transaction_type"]: row for row in transaction_rows}
    receipts = [row for row in rows if row["kind"] == "receipt"]
    children = [row for row in rows if row["kind"] == "delivery" and row["id"] == ids["child"]]
    if len(receipts) != 1 or len(children) != 1 or len(transaction_rows) != 2 or set(ar_ap) != {"AR_INVOICE", "AP_INVOICE"}:
        raise ValueError("No unique receipt, shipped child delivery and matching AR/AP")
    for flow, source_type, source in (("AP_INVOICE", "PURCHASE_RECEIVE", receipts[0]),
                                      ("AR_INVOICE", "SALES_DELIVERY", children[0])):
        entry = ar_ap[flow]
        if (entry["source_type"], entry["source_id"], Decimal(entry["amount"])) != (
                source_type, source["id"], Decimal(source["amount"])) or source["date"] != date_text:
            raise ValueError(f"{flow} does not balance with its own historical source")
    vouchers = [row for row in rows if row["kind"] == "voucher"]
    if len(vouchers) != 2 or {row["source_id"] for row in vouchers} != {ids["sale"], ids["purchase"]}:
        raise ValueError("Missing or duplicate source voucher")
    for row in vouchers:
        expected = ar_ap["AR_INVOICE"] if row["source_id"] == ids["sale"] else ar_ap["AP_INVOICE"]
        if row["entries"] < 2 or row["date"] != date_text or not (
            Decimal(row["debit"]) == Decimal(row["credit"]) == Decimal(expected["amount"])
        ):
            raise ValueError("Voucher date or entries differ from the source business facts")
    target_lots = [row for row in rows if row["kind"] == "finished" and row["id"] == ids["finished"]]
    if len(target_lots) != 1:
        raise ValueError("Expected one exact finished lot")
    fg = target_lots[0]
    if fg["unit"] != "盒" or not (Decimal(fg["produced"]) == Decimal(fg["shipped"]) == packs) or (
            Decimal(fg["reserved"]) != 0 or Decimal(fg["sample_consumed"]) != 0):
        raise ValueError("Finished lot stock does not balance")
    issued = {row["material_id"]: Decimal(row["received"]) for row in rows if row["kind"] == "workshop_lot"}
    consumed = {
        key: sum(Decimal(row["quantity"]) for row in rows if row["kind"] == "consumption" and row["material_id"] == key)
        for key in issued
    }
    if not issued.keys() >= {raw_id, packaging_id} or issued != consumed:
        raise ValueError("Issued materials do not balance with production consumption")
    return vouchers, issued, ar_ap


def verify_issued_lots(rows, business_date=None):
    """Check the lot that moved to the workshop, including its actual historical availability."""
    issued = {row["id"]: row for row in rows if row["kind"] == "workshop_lot"}
    if not issued:
        raise ValueError("Missing workshop lot readback")
    by_batch = {batch_id: Decimal(0) for batch_id in issued}
    for row in rows:
        if row["kind"] != "consumption" or row["material_id"] is None:
            continue
        batch_id = row["batch_id"]
        if batch_id not in issued:
            raise ValueError(f"Consumption {row['id']} uses an unissued material lot {batch_id}")
        if business_date is not None and row["source_inbound_date"] > business_date:
            raise ValueError(f"Consumption {row['id']} predates its source material lot")
        by_batch[batch_id] += Decimal(row["quantity"])
    for batch_id, row in issued.items():
        if not (by_batch[batch_id] == Decimal(row["received"]) == Decimal(row["used"])):
            raise ValueError(f"Issued material lot {batch_id} does not balance with consumption")


def build_changes(rows, date_text, owned_ids):
    business_date = date.fromisoformat(date_text)
    changes = []
    for row in rows:
        kind = row["kind"]
        if kind not in DATE_FIELDS:
            continue
        table, allowed = DATE_FIELDS[kind]
        if str(row["id"]) not in owned_ids.get(kind, set()):
            raise ValueError(f"Unregistered {kind} date target")
        created_day = datetime.fromisoformat(row["created_at"]).date()
        old, new = {}, {}
        for field, time in allowed.items():
            value = row[field]
            if value is None or value[:10] == date_text:
                continue
            observed_day = date.fromisoformat(value[:10])
            if field in ("due_date", "expire_date"):
                anchor = row["transaction_date"] if field == "due_date" else row["production_date"]
                anchor_day = date.fromisoformat(anchor)
                if anchor_day == business_date:
                    continue
                if anchor_day != created_day or observed_day < anchor_day:
                    raise ValueError(f"Unexpected lifetime or due date for {kind}/{row['id']}")
                replacement = (business_date + (observed_day - anchor_day)).isoformat()
            else:
                if observed_day != created_day:
                    raise ValueError(f"Unexpected non-derived date for {kind}/{row['id']}/{field}")
                replacement = f"{date_text}T{time}:00" if time else date_text
            old[field], new[field] = value, replacement
        if old:
            changes.append({"kind": kind, "table": table, "id": row["id"], "before": old, "after": new,
                            "created_at": row["created_at"], "updated_at": row["updated_at"]})
    return changes


def escape(value):
    if value is None:
        return "NULL"
    return "'" + str(value).replace("'", "''") + "'"


def render_transaction(changes, business_date, commit, allow_trigger_times=False):
    day = date.fromisoformat(business_date)
    sql = [r"\set ON_ERROR_STOP on", "BEGIN ISOLATION LEVEL SERIALIZABLE;", "SET LOCAL lock_timeout = '5s';",
           "SET LOCAL statement_timeout = '20s';", "SET LOCAL standard_conforming_strings = on;",
           "SELECT current_database() = 'cretas_prod_db' AND EXISTS (SELECT 1 FROM accounting_periods "
           f"WHERE factory_id = 'LSMDEMO' AND year = {day.year} AND month = {day.month} "
           "AND status = 'OPEN' AND deleted_at IS NULL) AS verified_period \\gset",
           r"\if :verified_period", r"\else", "SELECT 1 / 0;", r"\endif"]
    for change in changes:
        table, allow = DATE_FIELDS[change["kind"]]
        if table != change["table"] or change["before"].keys() != change["after"].keys() or not allow.keys() >= change["after"].keys():
            raise ValueError("Disallowed date update")
        row_id = escape(change["id"])
        assignments = ", ".join(f"{field} = {escape(value)}" for field, value in change["after"].items())
        guards = " AND ".join(f"{field} IS NOT DISTINCT FROM {escape(value)}"
                              for field, value in {**change["before"], "created_at": change["created_at"],
                                                   "updated_at": change["updated_at"]}.items())
        previous_update = escape(change["updated_at"])
        update_check = f"updated_at IS NOT DISTINCT FROM {previous_update}"
        if allow_trigger_times and table in UPDATE_TIMESTAMP_TABLES:
            update_check = f"({update_check} OR updated_at >= {previous_update})"
        sql.extend([f"WITH changed AS (UPDATE public.{table} SET {assignments} "
                    f"WHERE factory_id = 'LSMDEMO' AND id = ANY (ARRAY[{row_id}::"
                    f"{'bigint' if isinstance(change['id'], int) else 'varchar'}]) AND deleted_at IS NULL AND {guards} "
                    "RETURNING id, created_at, updated_at) SELECT count(*) = 1 AND bool_and("
                    f"created_at IS NOT DISTINCT FROM {escape(change['created_at'])} AND "
                    f"{update_check}) AS changed_one FROM changed \\gset",
                    r"\if :changed_one", r"\else", "SELECT 1 / 0;", r"\endif",
                    f"SELECT jsonb_build_object('kind', 'date_update', 'table', '{table}', 'id', {row_id}, "
                    f"'fields', {len(change['after'])});"])
    sql.append("COMMIT;" if commit else "ROLLBACK;")
    return "\n".join(sql) + "\n"
