"""Build a reversible, exact-old-value plan for the approved display columns."""

import json
from collections import Counter
from dataclasses import dataclass

from inspect_live import DATABASES, MARKER
from names import literal, outside_counts, stable, values


@dataclass(frozen=True)
class Target:
    columns: tuple[str, ...]
    key: str = "id"
    timestamp_trigger: str = ""

    # The full scan includes retired rows. Keep their deleted_at and other fields.
    parent: tuple = ()


TARGETS = {
    DATABASES[0]: {
        "ar_ap_transactions": Target(("counterparty_name",)),
        "bom_price_adjustment_proposals": Target(("material_name", "product_name")),
        "bom_recipe_items": Target(("material_name",)),
        "bom_recipes": Target(("product_name",)),
        "bom_yield_suggestions": Target(("product_name",)),
        "cost_deviation_case_details": Target(("product_name", "summary"), "case_id"),
        "factory_material_requisitions": Target(("product_name",)),
        "factory_warehouses": Target(("name",)),
        "finished_goods_batches": Target(("product_name",)),
        "invoice_records": Target(("customer_name",)),
        "payment_records": Target(("customer_name",)),
        "plan_standard_cost_lines": Target(("material_name",)),
        "production_batches": Target(("product_name",), timestamp_trigger="production_batches_update_timestamp"),
        "production_plans": Target(("process_name", "source_customer_name"),
                                   timestamp_trigger="production_plans_update_timestamp"),
        "production_settlement_labor": Target(("work_type",)),
        "sales_delivery_records": Target(("delivery_address",)),
        "sales_orders": Target(("delivery_address",)),
        "shipment_records": Target(("product_name",), timestamp_trigger="shipment_records_update_timestamp"),
        "shortage_case_events": Target(("detail",)),
        "smart_bi_sales_data": Target(("product_name",), timestamp_trigger="smart_bi_sales_data_update_timestamp"),
    },
    DATABASES[1]: {"smart_bi_dynamic_data": Target(("category",))},
}

EXEMPTIONS = {
    "cretas_prod_db": {
        "ai_analysis_results.analysis_text": "Historical AI result text.",
        "ai_intent_flywheel_turns.user_input": "Historical original AI input.",
        "ai_intent_flywheel_turns.user_input_export": "Historical exported AI input.",
        "operation_logs.error_message": "Operation audit error evidence.",
        "smart_bi_sales_data.product_id": "Product identifier used by COUNT(DISTINCT product_id) and Java KPI grouping.",
        "work_processes.process_name": "Sandbox baseline names and exact-name lookup used by process entry and setup.",
    },
    "smartbi_prod_db": {},
}


def unexpected_hits(inventory):
    return {database: {field: count for field, count in report["hits"].items()
                       if field not in EXEMPTIONS[database]} for database, report in inventory.items()}


def lookup(db, database):
    statements = ["BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;"]
    for table, target in TARGETS[database].items():
        match = " OR ".join(f"t.{column} LIKE {literal('%' + MARKER + '%')}" for column in target.columns)
        statements.append(f"""
SELECT jsonb_build_object('table', '{table}', 'id', t.{target.key}::text,
    'before', {values(target)}, 'stable', {stable(target)}, 'updated', to_jsonb(t)->>'updated_at',
    'retired', to_jsonb(t)->>'deleted_at' IS NOT NULL)
FROM public.{table} t WHERE t.factory_id = 'LSMDEMO' AND ({match}) ORDER BY t.{target.key};""")
    return db.rows("\n".join([*statements, "ROLLBACK;"]), database=database)


def plan(rows):
    result = []
    for row in rows:
        # Keep the surrounding historic text, including spacing and business identifiers.
        after = {key: value.replace(MARKER, "") if value is not None else None
                 for key, value in row["before"].items()}
        if after == row["before"] or any(not value.strip() for key, value in after.items()
                                        if value != row["before"][key]):
            raise ValueError(f"Unresolved display value in {row['table']}")
        result.append({**row, "after": after})
    return result


def column_counts(rows):
    return dict(sorted(Counter(f"{row['table']}.{column}" for row in rows
                               for column, old in row["before"].items()
                               if old != row["after"][column]).items()))


def outside(db, database):
    return db.rows("BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n"
                   + " UNION ALL ".join(outside_counts(table, target) for table, target in TARGETS[database].items())
                   + ";\nROLLBACK;", database=database)


def transaction(database, rows, commit):
    subjects = [(table, target, [row for row in rows if row["table"] == table])
                for table, target in TARGETS[database].items()]
    if sum(len(group) for _, _, group in subjects) != len(rows) or not rows:
        raise ValueError("Missing or out-of-scope display rows")
    outside_sql = " UNION ALL ".join(outside_counts(table, target) for table, target, group in subjects if group)
    statements = [rf"""\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '18s';
SET LOCAL standard_conforming_strings = on;
SELECT current_database() = '{database}' AS correct_database \gset
\if :correct_database
\else
    SELECT 1 / 0;
\endif
CREATE TEMP TABLE p2r6_other_counts ON COMMIT DROP AS {outside_sql};"""]
    for table, target, group in subjects:
        if not group:
            continue
        fields = ", ".join(map(literal, target.columns))
        assignments = ", ".join(f"{column} = p.after->>{literal(column)}" for column in target.columns)
        payload = literal(json.dumps(group, ensure_ascii=False, separators=(",", ":")))
        statements.append(rf"""
LOCK TABLE public.{table} IN ROW EXCLUSIVE MODE;
SELECT NOT EXISTS (
    SELECT 1 FROM pg_trigger tr
    WHERE tr.tgrelid = 'public.{table}'::regclass AND NOT tr.tgisinternal
      AND tr.tgenabled <> 'D' AND (tr.tgtype & 16) > 0
      AND (tr.tgattr::text = '' OR EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = tr.tgrelid
            AND a.attnum = ANY(tr.tgattr) AND a.attname IN ({fields})))
      AND tr.tgname <> {literal(target.timestamp_trigger)}
) AND NOT EXISTS (
    SELECT 1 FROM pg_rewrite WHERE ev_class = 'public.{table}'::regclass AND ev_enabled <> 'D'
) AND NOT EXISTS (
    SELECT 1 FROM pg_attribute a
    JOIN pg_constraint k ON (k.conrelid = a.attrelid AND a.attnum = ANY(k.conkey))
                         OR (k.confrelid = a.attrelid AND a.attnum = ANY(k.confkey))
    WHERE a.attrelid = 'public.{table}'::regclass AND a.attname IN ({fields}) AND k.contype IN ('p','u','f','x')
) AS safe_to_update \gset
\if :safe_to_update
\else
    \echo Unexpected rule, key or update trigger on {table}
    SELECT 1 / 0;
\endif

WITH changed AS (
    UPDATE public.{table} t SET {assignments}
    FROM jsonb_to_recordset({payload}::jsonb) AS p(id text, before jsonb, after jsonb, stable text, updated text)
    WHERE t.factory_id = 'LSMDEMO' AND t.{target.key}::text = p.id AND {values(target)} = p.before
      AND {stable(target)} = p.stable AND to_jsonb(t)->>'updated_at' IS NOT DISTINCT FROM p.updated
    RETURNING {stable(target)} = p.stable AND {values(target)} = p.after AS verified,
              to_jsonb(t)->>'updated_at' IS DISTINCT FROM p.updated AS timestamp_changed
)
SELECT count(*) = {len(group)} AND COALESCE(bool_and(verified), false) AS all_verified,
       count(*) FILTER (WHERE timestamp_changed) AS timestamp_changes FROM changed \gset
\if :all_verified
    SELECT jsonb_build_object('table', '{table}', 'rows', {len(group)},
        'protected_fields_unchanged', true, 'timestamp_changes', :timestamp_changes);
\else
    \echo Row count, old values or protected fields changed in {table}
    SELECT 1 / 0;
\endif""")
    statements.append(rf"""
WITH after AS ({outside_sql})
SELECT NOT EXISTS ((SELECT item FROM after EXCEPT SELECT item FROM p2r6_other_counts)
    UNION ALL (SELECT item FROM p2r6_other_counts EXCEPT SELECT item FROM after)) AS outside_unchanged \gset
\if :outside_unchanged
    SELECT jsonb_build_object('outside_unchanged', true);
\else
    SELECT 1 / 0;
\endif""")
    statements.append("COMMIT;" if commit else "ROLLBACK;")
    return "\n".join(statements)
