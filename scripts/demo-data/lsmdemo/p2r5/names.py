"""Plan and apply the display-text repair with exact-row and protected-field checks."""

import json
import re
from collections import Counter
from dataclasses import dataclass


MARKER = r"演示[·・]|(?<![A-Za-z0-9])(qa|test|pilot|e2e)(?![A-Za-z0-9])|测试"
MATCH = re.compile(MARKER, re.IGNORECASE | re.ASCII)
SQL_MARKER = r"演示[·・]|(^|[^a-zA-Z0-9])(qa|test|pilot|e2e)([^a-zA-Z0-9]|$)|测试"


@dataclass(frozen=True)
class Target:
    columns: tuple
    key: str = "id"
    parent: tuple = ()
    timestamp_trigger: str = ""

    def scope(self, alias="t", lock_parent=False):
        tenant = f"{alias}.factory_id = 'LSMDEMO'"
        if self.parent:
            table, foreign_key = self.parent
            lock = " FOR SHARE OF parent" if lock_parent else ""
            tenant = (f"EXISTS (SELECT 1 FROM public.{table} parent WHERE parent.id = {alias}.{foreign_key}"
                      f" AND parent.factory_id = 'LSMDEMO' AND parent.deleted_at IS NULL{lock})")
        return f"{tenant} AND {alias}.deleted_at IS NULL"


# Natural keys, trace codes, linked JSON envelopes and retired rows stay out of the plan.
TARGETS = {
    "accounting_periods": Target(("reopen_reason",)),
    "ar_ap_transactions": Target(("counterparty_name", "remark")),
    "cost_deviation_case_details": Target(("product_name", "summary", "resolution_note"), "case_id"),
    "customers": Target(("name",), timestamp_trigger="customers_update_timestamp"),
    "finished_goods_batches": Target(("product_name", "remark")),
    "inventory_ledger_snapshots": Target(("material_name",), timestamp_trigger="trg_ils_updated_at"),
    "labels": Target(("product_name",), timestamp_trigger="labels_update_timestamp"),
    "production_alerts": Target(("product_name",)),
    "production_batches": Target(("product_name", "notes"), timestamp_trigger="production_batches_update_timestamp"),
    "production_plans": Target(("source_customer_name", "process_name", "notes", "cancel_reason"),
                               timestamp_trigger="production_plans_update_timestamp"),
    "production_reports": Target(("product_name",)),
    "purchase_order_items": Target(("material_name", "remark"), parent=("purchase_orders", "purchase_order_id")),
    "purchase_receive_items": Target(("material_name", "remark"), parent=("purchase_receive_records", "receive_record_id")),
    "raw_material_types": Target(("name",), timestamp_trigger="raw_material_types_update_timestamp"),
    "recall_events": Target(("affected_product_category",)),
    "sales_order_items": Target(("product_name", "remark"), parent=("sales_orders", "sales_order_id")),
    "suppliers": Target(("name",), timestamp_trigger="suppliers_update_timestamp"),
    "vouchers": Target(("description",)),
    "work_types": Target(("description",), timestamp_trigger="work_types_update_timestamp"),
}
MASTER_TABLES = {"customers", "raw_material_types", "suppliers"}
PRODUCT_LINK = {
    "finished_goods_batches": "t.product_type_id",
    "production_batches": "t.product_type_id",
    "production_reports": "t.product_type_id",
    "sales_order_items": "t.product_type_id",
    "labels": "(SELECT b.product_type_id FROM public.production_batches b "
              "WHERE b.factory_id = 'LSMDEMO' AND b.id = t.production_batch_id)",
    "production_alerts": "(SELECT b.product_type_id FROM public.production_batches b "
                         "WHERE b.factory_id = 'LSMDEMO' AND b.id = t.batch_id)",
    "cost_deviation_case_details": "(SELECT p.product_type_id FROM public.production_plans p "
                                   "WHERE p.factory_id = 'LSMDEMO' AND p.id = t.plan_id)",
}
MATERIAL_LINK = {"inventory_ledger_snapshots", "purchase_order_items", "purchase_receive_items"}
FIXED_TEXT = {
    "QA AUDIT R23 cleanup": "内部审计 R23 整理",
    "LSMDEMO-pilot-duplicate": "系统重复生成，已取消重复计划",
    "E2E 测试 - 张权业务": "张权班组作业",
}
MARKER_TEXT = {
    "演示·": "",
    "演示・": "",
    "qa": "业务复核",
    "test": "核验",
    "e2e": "业务联查",
    "pilot": "试行",
    "测试": "核验",
}


def literal(value):
    return "'" + value.replace("'", "''") + "'"


def clean(value):
    for old, new in FIXED_TEXT.items():
        value = value.replace(old, new)
    return MATCH.sub(lambda match: MARKER_TEXT[match[0].lower()], value).strip()


def source_for(table, column):
    if column == "product_name" and table in PRODUCT_LINK:
        return "product_types", PRODUCT_LINK[table]
    if column == "material_name" and table in MATERIAL_LINK:
        return "raw_material_types", "t.material_type_id"
    if column == "source_customer_name":
        return "customers", "t.customer_id"
    return None


def stable(target, alias="t"):
    exclusions = list(target.columns)
    if target.timestamp_trigger:
        exclusions.append("updated_at")
    return f"md5((to_jsonb({alias}) - ARRAY[{', '.join(map(literal, exclusions))}])::text)"


def values(target, alias="t"):
    return "jsonb_build_object(" + ", ".join(
        f"{literal(column)}, {alias}.{column}" for column in target.columns) + ")"


def selections():
    for table, target in TARGETS.items():
        source_fields = []
        for column in target.columns:
            source = source_for(table, column)
            if source:
                master, link = source
                source_fields.extend((literal(column), f"(SELECT m.name FROM public.{master} m "
                                      f"WHERE m.factory_id = 'LSMDEMO' AND m.deleted_at IS NULL AND m.id = {link})"))
        if table == "ar_ap_transactions":
            source_fields.extend(("'counterparty_name'", """
                CASE t.counterparty_type
                  WHEN 'CUSTOMER' THEN (SELECT c.name FROM public.customers c WHERE c.factory_id = 'LSMDEMO'
                    AND c.deleted_at IS NULL AND c.id = t.counterparty_id)
                  WHEN 'SUPPLIER' THEN (SELECT s.name FROM public.suppliers s WHERE s.factory_id = 'LSMDEMO'
                    AND s.deleted_at IS NULL AND s.id = t.counterparty_id)
                END"""))
        matches = " OR ".join(f"t.{column} ~* {literal(SQL_MARKER)}" for column in target.columns)
        yield f"""
SELECT jsonb_build_object('table', '{table}', 'id', t.{target.key}::text, 'before', {values(target)},
    'stable', {stable(target)}, 'updated', to_jsonb(t)->>'updated_at',
    'sources', jsonb_build_object({', '.join(source_fields)}))
FROM public.{table} t WHERE {target.scope()} AND ({matches})
ORDER BY t.{target.key};
"""


def lookup(db):
    return db.rows("\\set ON_ERROR_STOP on\nBEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
                   + "\n".join(selections()) + "\nROLLBACK;")


def plan(rows, masters):
    existing = {(row["table"], row["name"].casefold()) for row in masters}
    result = []
    for row in rows:
        table = row["table"]
        target = TARGETS[table]
        after = dict(row["before"])
        for column, before in row["before"].items():
            if not before or not MATCH.search(before):
                continue
            canonical = row["sources"].get(column)
            # Preserve the report's display granularity when it describes a product family.
            if table == "production_reports" and canonical and clean(before) in clean(canonical):
                canonical = None
            replacement = clean(canonical or before)
            if not replacement or MATCH.search(replacement):
                raise ValueError(f"Unresolved display value in {table}.{column}")
            if table in MASTER_TABLES:
                if not before.startswith(("演示·", "演示・")) or (table, replacement.casefold()) in existing:
                    raise ValueError(f"Master name needs an explicit resolution in {table}")
                existing.add((table, replacement.casefold()))
            after[column] = replacement
        if set(after) != set(target.columns) or after == row["before"]:
            raise ValueError("Preview did not resolve the selected markers")
        result.append({**row, "after": after})
    return result


def column_counts(rows):
    counts = Counter(f"{row['table']}.{name}" for row in rows
                     for name, before in row["before"].items() if row["after"][name] != before)
    return dict(sorted(counts.items()))


def outside_counts(table, target):
    owner = "t.factory_id"
    join = ""
    if target.parent:
        parent, foreign_key = target.parent
        owner = "parent.factory_id"
        join = f" LEFT JOIN public.{parent} parent ON parent.id = t.{foreign_key}"
    return f"""SELECT jsonb_build_object('table', '{table}', 'tenant', COALESCE({owner}, '<unowned>'),
    'rows', count(*)) AS item FROM public.{table} t{join}
WHERE {owner} IS DISTINCT FROM 'LSMDEMO' GROUP BY {owner}"""


def transaction(rows, commit):
    header = r"""\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '18s';
SET LOCAL standard_conforming_strings = on;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif
"""
    statements = [header]
    outside = []
    for table, target in TARGETS.items():
        group = [row for row in rows if row["table"] == table]
        if not group:
            continue
        assigns = ", ".join(f"{field} = p.after->>{literal(field)}" for field in target.columns)
        payload = literal(json.dumps(group, ensure_ascii=False, separators=(",", ":")))
        expected_trigger = literal(target.timestamp_trigger)
        statements.append(f"""
SELECT NOT EXISTS (
    SELECT 1 FROM pg_trigger tr
    WHERE tr.tgrelid = 'public.{table}'::regclass AND NOT tr.tgisinternal
      AND tr.tgenabled <> 'D' AND (tr.tgtype & 16) > 0
      AND (tr.tgattr::text = '' OR EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = tr.tgrelid
            AND a.attnum = ANY(tr.tgattr) AND a.attname IN ({', '.join(map(literal, target.columns))})))
      AND tr.tgname <> {expected_trigger}
) AS allowed_triggers \\gset
\\if :allowed_triggers
\\else
    SELECT 1 / 0;
\\endif
WITH changed AS (
    UPDATE public.{table} t SET {assigns}
    FROM jsonb_to_recordset({payload}::jsonb) AS p(id text, before jsonb, after jsonb, stable text, updated text)
    WHERE {target.scope(lock_parent=True)} AND t.{target.key}::text = p.id AND {values(target)} = p.before
      AND {stable(target)} = p.stable AND to_jsonb(t)->>'updated_at' IS NOT DISTINCT FROM p.updated
    RETURNING {stable(target)} = p.stable AND {values(target)} = p.after AS verified,
              to_jsonb(t)->>'updated_at' IS DISTINCT FROM p.updated AS timestamp_changed
)
SELECT count(*) = {len(group)} AND COALESCE(bool_and(verified), false) AS all_verified,
    count(*) FILTER (WHERE timestamp_changed) AS trigger_timestamps FROM changed \\gset
\\if :all_verified
    SELECT jsonb_build_object('table', '{table}', 'rows', {len(group)},
        'protected_fields_unchanged', true, 'trigger_timestamps', :trigger_timestamps);
\\else
    SELECT 1 / 0;
\\endif
""")
        outside.append(outside_counts(table, target))
    if outside:
        scope = "\nUNION ALL\n".join(outside)
        statements.insert(1, f"CREATE TEMP TABLE p2r5_other_counts ON COMMIT DROP AS {scope};")
        statements.append(f"""
WITH after AS ({scope})
SELECT NOT EXISTS ((SELECT item FROM after EXCEPT SELECT item FROM p2r5_other_counts)
    UNION ALL (SELECT item FROM p2r5_other_counts EXCEPT SELECT item FROM after)) AS other_unchanged \\gset
\\if :other_unchanged
    SELECT jsonb_build_object('outside_affected_tables_unchanged', true, 'tables', {len(outside)});
\\else
    SELECT 1 / 0;
\\endif
""")
    statements.append("COMMIT;" if commit else "ROLLBACK;")
    return "\n".join(statements)
