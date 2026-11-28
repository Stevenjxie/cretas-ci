\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

WITH targets(name) AS (VALUES
    ('time_clock_records'), ('attendance_exceptions'), ('attendance_shifts'),
    ('employee_shift_assignment'), ('employee_shift_assignments'), ('users'),
    ('bom_labor_cost_configs'), ('bom_overhead_cost_configs'), ('recall_events'),
    ('recall_actions'), ('return_orders'), ('return_order_items'), ('disposal_records'),
    ('finished_goods_batches'), ('ar_ap_transactions'), ('vouchers'), ('voucher_entries'),
    ('product_types'), ('product_process_workflow_config'), ('sales_delivery_records'),
    ('accounting_periods'), ('production_batches'), ('production_plans'))
SELECT jsonb_build_object('table', c.relname,
    'columns', (SELECT jsonb_object_agg(a.attname, jsonb_build_array(
                    format_type(a.atttypid, a.atttypmod), a.attnotnull,
                    pg_get_expr(d.adbin, d.adrelid), a.attidentity))
                FROM pg_attribute a LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
                WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped),
    'constraints', (SELECT jsonb_object_agg(k.conname, pg_get_constraintdef(k.oid))
                    FROM pg_constraint k WHERE k.conrelid = c.oid),
    'indexes', (SELECT jsonb_agg(pg_get_indexdef(i.indexrelid)) FROM pg_index i WHERE i.indrelid = c.oid),
    'triggers', (SELECT jsonb_object_agg(t.tgname, pg_get_triggerdef(t.oid))
                 FROM pg_trigger t WHERE t.tgrelid = c.oid AND NOT t.tgisinternal))
FROM targets
JOIN pg_class c ON c.relname = targets.name AND c.relnamespace = 'public'::regnamespace
ORDER BY c.relname;
ROLLBACK;
