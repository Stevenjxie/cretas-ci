"""Factory-scoped source data and reconciliation queries."""

from collections import Counter, defaultdict
from decimal import Decimal
from pathlib import Path


HERE = Path(__file__).resolve().parent
TABLES = (
    "purchase_orders", "purchase_receive_records", "material_batches", "factory_material_requisitions",
    "production_plans", "production_batches", "production_reports", "process_sheet_rows",
    "finished_goods_batches", "quality_inspections", "sales_orders", "sales_delivery_records",
    "ar_ap_transactions", "vouchers", "equipment_alerts", "cold_chain_temp_readings", "cold_chain_alerts",
    "attendance_exceptions",
)
OUTSIDE = ("F006", "LIUSHANMEN", "FOOD_0000_001")
COUNT_SQL = "SELECT to_jsonb(c) FROM (" + " UNION ALL ".join(
    f"SELECT '{table}' AS name, factory_id, count(*) AS n FROM public.{table} "
    "WHERE factory_id IN ('LSMDEMO','F006','LIUSHANMEN','FOOD_0000_001') GROUP BY factory_id"
    for table in TABLES
) + ") c;"
PACKAGING_LOTS_SQL = """
    SELECT jsonb_build_object('id', id, 'unit', quantity_unit, 'received', receipt_quantity,
        'used', used_quantity, 'reserved', reserved_quantity, 'inbound', inbound_date)
    FROM public.material_batches WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
      AND material_type_id = :'material' AND warehouse_id = :'warehouse'
      AND (id = :'new_lot' OR CASE WHEN :'ids' = 'before' THEN
        status = 'AVAILABLE' AND receipt_quantity > used_quantity + reserved_quantity
        AND (expire_date IS NULL OR expire_date >= current_date)
        AND source_doc_type IS DISTINCT FROM 'PRODUCTION_BATCH'
        AND (ownership IS NULL OR ownership = 'COMPANY_OWNED')
      ELSE id = ANY(string_to_array(:'ids', '_')) END)
    ORDER BY id;
"""
PACKAGING_CONSUMPTION_SQL = """
    SELECT jsonb_build_object('id', id, 'lot', batch_id, 'quantity', quantity,
        'settled', interim_settled_at IS NOT NULL)
    FROM public.material_consumptions WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
      AND production_plan_id = :'plan' AND production_batch_id = :'batch'::bigint
      AND source_type = 'PACKAGING' ORDER BY id;
"""


class EmptySample(RuntimeError):
    pass


class EmptyFacts(EmptySample):
    pass


def read_statement(sql):
    return ("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
            "SET LOCAL TIME ZONE 'Asia/Shanghai';\n" + sql + "\nROLLBACK;")


def read(db, sql, params=None, *, database="cretas_prod_db"):
    return db.rows(read_statement(sql), params, database=database)


def counts(db):
    factories = ("LSMDEMO", *OUTSIDE)
    rows = read(db, COUNT_SQL)
    result = {value: dict.fromkeys(TABLES, 0) for value in factories}
    for row in rows:
        result[row["factory_id"]][row["name"]] = row["n"]
    return result


def key_owners(db, prefix):
    return read(db, """
        SELECT jsonb_build_object('entity', 'sale', 'id', id, 'key', remark)
          FROM public.sales_orders WHERE factory_id = 'LSMDEMO' AND starts_with(remark, :'prefix')
        UNION ALL
        SELECT jsonb_build_object('entity', 'purchase', 'id', id, 'key', remark)
          FROM public.purchase_orders WHERE factory_id = 'LSMDEMO' AND starts_with(remark, :'prefix');
    """, {"prefix": prefix})


def equipment_alerts_are_local(db):
    row, = read(db, """
        SELECT jsonb_build_object('enabled', count(*)) FROM public.device_registrations
        WHERE factory_id = 'LSMDEMO' AND is_enabled AND deleted_at IS NULL;
    """)
    return row["enabled"] == 0


def workshop_packaging(db, material):
    row, = read(db, """
        WITH workshop AS (
            SELECT coalesce((SELECT w.id FROM public.factory_warehouse_default d
                JOIN public.factory_warehouses w ON w.id = d.warehouse_id AND w.factory_id = d.factory_id AND w.deleted_at IS NULL
                WHERE d.factory_id = 'LSMDEMO' AND d.purpose = 'WORKSHOP_DEFAULT' AND d.deleted_at IS NULL),
                (SELECT id FROM public.factory_warehouses WHERE factory_id = 'LSMDEMO' AND code = 'WH-WKS'
                  AND deleted_at IS NULL)) AS id
        )
        SELECT jsonb_build_object('warehouse_id', (SELECT id FROM workshop), 'competing_lots', count(*),
          'available_quantity', coalesce(sum(receipt_quantity - used_quantity - reserved_quantity), 0))
        FROM public.material_batches WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND status = 'AVAILABLE'
          AND material_type_id = :'material' AND warehouse_id = (SELECT id FROM workshop)
          AND receipt_quantity > used_quantity + reserved_quantity
          AND (expire_date IS NULL OR expire_date >= current_date)
          AND source_doc_type IS DISTINCT FROM 'PRODUCTION_BATCH' AND (ownership IS NULL OR ownership = 'COMPANY_OWNED');
    """, {"material": material})
    return {**row, "available_quantity": str(row["available_quantity"])}


def packaging_lots(db, material, warehouse, new_lot, ids="before"):
    return {row["id"]: row for row in read(db, PACKAGING_LOTS_SQL,
            {"material": material, "warehouse": warehouse, "new_lot": new_lot, "ids": ids})}


def packaging_consumption(db, plan, batch):
    return read(db, PACKAGING_CONSUMPTION_SQL, {"plan": plan, "batch": batch})


def active_workflow(db, product, revision):
    return read(db, """
        SELECT jsonb_build_object('id', r.id, 'workflow_id', r.workflow_id, 'version', r.definition_version,
          'status', r.status, 'complete', r.structurally_complete, 'process_count', r.process_count)
        FROM public.product_process_workflow_activations a
        JOIN public.product_process_workflow_revisions r
          ON r.factory_id = a.factory_id AND r.product_type_id = a.product_type_id
          AND r.workflow_id = a.active_workflow_id AND r.definition_version = a.active_definition_version
        WHERE a.factory_id = 'LSMDEMO' AND a.product_type_id = :'product'
          AND a.enabled AND a.deleted_at IS NULL AND r.deleted_at IS NULL AND r.id = :'revision'::bigint;
    """, {"product": product, "revision": revision})


def load_catalog(db, master, material_rows, demands, supplier_ids):
    rows = db.rows((HERE / "catalog.sql").read_text(encoding="utf-8"))
    if not rows:
        raise EmptySample("LSMDEMO catalog query returned zero rows")
    groups = defaultdict(list)
    for row in rows:
        if row.get("name"):
            groups[row["kind"]].append((row["name"], row["id"]))

    def eligible(kind, ids=None):
        candidates = [(name, ident) for name, ident in groups[kind] if ids is None or ident in ids]
        counts = Counter(name for name, _ in candidates)
        labels = {}
        for name, ident in candidates:
            if counts[name] > 1:
                suffix = f" ({ident})"
                name = name[:120 - len(suffix)] + suffix
            if name in labels:
                raise RuntimeError(f"Required LSMDEMO {kind} catalog labels collide")
            labels[name] = ident
        return labels

    skus = eligible("sku", {master["productId"]})
    suppliers = eligible("supplier", supplier_ids)
    materials = eligible("material", material_rows.keys())
    customers = eligible("customer", {master["customerId"]})
    lines = eligible("line")
    employees = eligible("attendance")
    if not all((skus, suppliers, customers, lines, employees)) or set(materials.values()) != demands.keys():
        raise RuntimeError("required active LSMDEMO master IDs or operational catalog entries are missing")
    packaging, = [name for name, ident in materials.items() if ident == master["packagingId"]]
    mapping = {"sku": skus, "supplier": suppliers, "customer": customers, "material": materials}
    events = {"equipment": eligible("equipment"), "cold_chain": {}, "attendance": {}}
    if not equipment_alerts_are_local(db):
        events["equipment"] = {}
    catalog = {
        "skus": list(skus), "customers": list(customers), "suppliers": list(suppliers),
        "materials": list(materials), "production_lines": list(lines), "employees": list(employees),
        "packaging": packaging, "demand_kg": {name: float(demands[ident]) for name, ident in materials.items()
                                              if name != packaging},
        "event_targets": {key: list(targets) for key, targets in events.items()},
    }
    clock, = [row for row in rows if row["kind"] == "clock"]
    history = [{key: float(value) if isinstance(value, Decimal) else value for key, value in row.items() if key != "kind"}
               for row in rows if row["kind"] == "prior"]
    if not history:
        raise EmptySample("Daily history returned zero date buckets")
    if len(history) != 7:
        raise RuntimeError("daily history did not yield seven date buckets")
    return clock, catalog, mapping, events, history


def facts(db, day, ids):
    rows = read(db, """
        SELECT jsonb_build_object('count', count(*), 'ids', coalesce(jsonb_agg(DISTINCT f.source_pk), '[]'::jsonb))
        FROM public.fact_production_batch f WHERE f.factory_id = 'LSMDEMO' AND f.stat_date = :'day'::date
          AND f.source_pk = ANY(string_to_array(:'ids', '_'));
    """, {"day": day.isoformat(), "ids": "_".join(map(str, ids))}, database="smartbi_prod_db")
    if not rows:
        raise EmptyFacts("SmartBI fact query returned zero rows")
    row, = rows
    if not ids or row["count"] == 0:
        raise EmptyFacts("SmartBI returned no same-day facts for the run")
    if row["count"] != len(ids) or set(row["ids"]) != set(map(str, ids)):
        raise RuntimeError("SmartBI did not read back every exact LSMDEMO batch ID for this date")
    return row
