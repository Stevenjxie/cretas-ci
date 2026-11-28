\set ON_ERROR_STOP on
\set QUIET on
\pset format unaligned
\pset tuples_only on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '15s';
SET LOCAL TIME ZONE 'Asia/Shanghai';
SET LOCAL search_path = pg_catalog, public;

SELECT current_database() = 'cretas_prod_db' AS main_db,
       current_database() = 'smartbi_prod_db' AS smartbi_db \gset

SELECT jsonb_build_object('kind', 'snapshot', 'database', current_database(),
    'captured_at', transaction_timestamp(), 'read_only', current_setting('transaction_read_only'));

\if :main_db
-- Counts cover all factory IDs for the listed tables. Business dates are
-- explicit, with creation dates used only for master and configuration rows.
WITH scope(module, table_name, date_column, filter_sql, owner_sql) AS (VALUES
    ('purchase', 'purchase_orders', 'order_date', 'true', 't.factory_id'),
    ('receipts', 'purchase_receive_records', 'receive_date', 'true', 't.factory_id'),
    ('raw_lots', 'material_batches', 'inbound_date', 'true', 't.factory_id'),
    ('plans', 'production_plans', 'planned_date', 'true', 't.factory_id'),
    ('batches', 'production_batches', 'start_time', 'true', 't.factory_id'),
    ('reports', 'production_reports', 'report_date', 'true', 't.factory_id'),
    ('finished_lots', 'finished_goods_batches', 'production_date', 'true', 't.factory_id'),
    ('quality', 'quality_inspections', 'inspection_date', 'true', 't.factory_id'),
    ('sales', 'sales_orders', 'order_date', 'true', 't.factory_id'),
    ('delivery_records', 'sales_delivery_records', 'delivery_date', 'true', 't.factory_id'),
    ('child_shipments', 'sales_delivery_records', 'delivery_date', 't.record_role = ''SHIPMENT''', 't.factory_id'),
    ('shipment_records', 'shipment_records', 'shipment_date', 'true', 't.factory_id'),
    ('ar', 'ar_ap_transactions', 'transaction_date', 't.transaction_type = ''AR_INVOICE''', 't.factory_id'),
    ('ap', 'ar_ap_transactions', 'transaction_date', 't.transaction_type = ''AP_INVOICE''', 't.factory_id'),
    ('ar_ap_all', 'ar_ap_transactions', 'transaction_date', 'true', 't.factory_id'),
    ('vouchers', 'vouchers', 'voucher_date', 'true', 't.factory_id'),
    ('posted_vouchers', 'vouchers', 'voucher_date', 't.status = ''POSTED''', 't.factory_id'),
    ('accounting_periods', 'accounting_periods', 'created_at', 'true', 't.factory_id'),
    ('recalls', 'recall_events', 'trigger_time', 'true', 't.factory_id'),
    ('departments', 'departments', 'created_at', 'true', 't.factory_id'),
    ('shifts', 'attendance_shifts', 'created_at', 'true', 't.factory_id'),
    ('clock_records', 'time_clock_records', 'clock_date', 'true', 't.factory_id'),
    ('attendance_exceptions', 'attendance_exceptions', 'work_date', 'true', 't.factory_id'),
    ('equipment', 'factory_equipment', 'created_at', 'true', 't.factory_id'),
    ('equipment_alerts', 'equipment_alerts', 'triggered_at', 'true', 't.factory_id'),
    ('maintenance', 'equipment_maintenance', 'maintenance_date', 'true', 'p.factory_id'),
    ('cold_chain_readings', 'cold_chain_temp_readings', 'recorded_at', 'true', 't.factory_id'),
    ('cold_chain_alerts', 'cold_chain_alerts', 'alert_time', 'true', 't.factory_id'),
    ('labels', 'labels', 'production_date', 'true', 't.factory_id'),
    ('cost_settings', 'factory_cost_settings', 'created_at', 'true', 't.factory_id'),
    ('labor_cost_configs', 'bom_labor_cost_configs', 'created_at', 'true', 't.factory_id')
)
SELECT format($query$
    WITH rows_by_owner AS (
        SELECT %1$s AS factory_id, t.%2$I::date AS business_date, %3$s AS live
        FROM public.%4$I t %5$s WHERE %6$s
    ), month_counts AS (
        SELECT to_char(m, 'YYYY-MM') AS month,
               (SELECT count(*) FROM rows_by_owner WHERE factory_id = 'LSMDEMO' AND live
                 AND business_date >= m AND business_date < m + interval '1 month') AS rows
        FROM generate_series(date '2026-06-01', date '2026-11-01', interval '1 month') m
    ), other_factory_counts AS (
        SELECT factory_id, count(*) AS rows
        FROM rows_by_owner WHERE factory_id <> 'LSMDEMO' GROUP BY factory_id
    )
    SELECT jsonb_build_object('kind', 'module', 'module', %7$L, 'table', %4$L,
        'date_column', %2$L,
        'tenant_rows', count(*) FILTER (WHERE factory_id = 'LSMDEMO'),
        'live_tenant_rows', count(*) FILTER (WHERE factory_id = 'LSMDEMO' AND live),
        'live_monthly', (SELECT jsonb_object_agg(month, rows) FROM month_counts),
        'non_target_rows_by_factory', COALESCE(
            (SELECT jsonb_object_agg(factory_id, rows) FROM other_factory_counts), '{}'::jsonb),
        'unowned_rows', count(*) FILTER (WHERE factory_id IS NULL))
    FROM rows_by_owner
$query$, owner_sql, date_column,
    CASE WHEN EXISTS (SELECT 1 FROM information_schema.columns c
        WHERE c.table_schema = 'public' AND c.table_name = s.table_name AND c.column_name = 'deleted_at')
        THEN 't.deleted_at IS NULL' ELSE 'true' END,
    table_name,
    CASE WHEN module = 'maintenance' THEN 'LEFT JOIN public.factory_equipment p ON p.id = t.equipment_id' ELSE '' END,
    filter_sql, module)
FROM scope s \gexec

SELECT jsonb_build_object('kind', 'period', 'month', m.month,
    'id', p.id, 'status', p.status, 'closed_at', p.closed_at, 'reopened_at', p.reopened_at)
FROM generate_series(6, 11) m(month)
LEFT JOIN public.accounting_periods p
    ON p.factory_id = 'LSMDEMO' AND p.year = 2026 AND p.month = m.month AND p.deleted_at IS NULL
ORDER BY m.month;

SELECT jsonb_build_object('kind', 'yield_baseline', 'batch_count', count(*),
    'min', min(yield_rate), 'median', percentile_cont(0.5) WITHIN GROUP (ORDER BY yield_rate),
    'max', max(yield_rate), 'exact_80', count(*) FILTER (WHERE yield_rate = 80),
    'exact_100', count(*) FILTER (WHERE yield_rate = 100))
FROM public.production_batches
WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND status = 'COMPLETED' AND yield_rate IS NOT NULL;

WITH inspected_fields(table_name, column_name) AS (VALUES
    ('suppliers', 'name'), ('customers', 'name'), ('product_types', 'name'),
    ('raw_material_types', 'name'), ('work_processes', 'process_name'),
    ('factory_warehouses', 'name'), ('bom_labor_cost_configs', 'process_name'),
    ('cold_chain_equipment', 'equipment_name'),
    ('factory_equipment', 'equipment_name'), ('production_batches', 'product_name'),
    ('labels', 'product_name'), ('departments', 'name'))
SELECT format($query$
    SELECT jsonb_build_object('kind', 'name_matches', 'table', %1$L, 'field', %2$L,
        'count', count(*), 'ids', COALESCE(jsonb_agg(id ORDER BY id), '[]'::jsonb))
    FROM public.%1$I WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND %2$I ~* 'QA|测试|E2E|test'
$query$, table_name, column_name) FROM inspected_fields \gexec

-- Shipment totals are the stored header amounts (before tax and order-level
-- discounts). Expose the two date axes separately for linked receivables.
WITH months AS (
    SELECT m::date AS month
    FROM generate_series(date '2026-06-01', date '2026-11-01', interval '1 month') m
), shipments AS (
    SELECT id, date_trunc('month', delivery_date)::date AS month, total_amount
    FROM public.sales_delivery_records
    WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND record_role = 'SHIPMENT'
      AND status IN ('SHIPPED', 'DELIVERED', 'SIGNED')
), receivables AS (
    SELECT source_id, date_trunc('month', transaction_date)::date AS month, amount
    FROM public.ar_ap_transactions
    WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND transaction_type = 'AR_INVOICE'
      AND source_type = 'SALES_DELIVERY'
), vouchers_with_lines AS (
    SELECT v.id, date_trunc('month', v.voucher_date)::date AS month, v.total_debit, v.total_credit,
        sum(e.debit) AS line_debit, sum(e.credit) AS line_credit, count(e.id) AS line_count
    FROM public.vouchers v LEFT JOIN public.voucher_entries e ON e.voucher_id = v.id AND e.deleted_at IS NULL
    WHERE v.factory_id = 'LSMDEMO' AND v.deleted_at IS NULL AND v.status = 'POSTED'
    GROUP BY v.id
)
SELECT jsonb_build_object('kind', 'monthly_finance_baseline', 'month', to_char(m.month, 'YYYY-MM'),
    'child_shipments', (SELECT count(*) FROM shipments s WHERE s.month = m.month),
    'shipment_header_amount', (SELECT sum(s.total_amount) FROM shipments s WHERE s.month = m.month),
    'ar_invoice_amount_by_transaction_month', (SELECT sum(t.amount) FROM public.ar_ap_transactions t
        WHERE t.factory_id = 'LSMDEMO' AND t.deleted_at IS NULL AND t.transaction_type = 'AR_INVOICE'
          AND t.transaction_date >= m.month AND t.transaction_date < m.month + interval '1 month'),
    'linked_ar_amount_by_delivery_month', (SELECT sum(a.amount) FROM shipments s
        JOIN receivables a ON a.source_id = s.id WHERE s.month = m.month),
    'linked_ar_different_month', (SELECT count(*) FROM shipments s
        JOIN receivables a ON a.source_id = s.id WHERE s.month = m.month AND s.month <> a.month),
    'posted_debit', (SELECT sum(v.line_debit) FROM vouchers_with_lines v WHERE v.month = m.month),
    'posted_credit', (SELECT sum(v.line_credit) FROM vouchers_with_lines v WHERE v.month = m.month),
    'posted_unbalanced_or_missing_lines', (SELECT count(*) FROM vouchers_with_lines v WHERE v.month = m.month
        AND (v.line_count = 0 OR v.line_debit IS DISTINCT FROM v.line_credit
             OR v.line_debit IS DISTINCT FROM v.total_debit OR v.line_credit IS DISTINCT FROM v.total_credit)))
FROM months m ORDER BY m.month;

\elif :smartbi_db
WITH scope(table_name, date_column) AS (VALUES
    ('fact_production_batch', 'stat_date'), ('fact_production_report', 'report_date'),
    ('agg_factory_batch_daily', 'stat_date'))
SELECT format($query$
    SELECT jsonb_build_object('kind', 'smartbi_baseline', 'table', %1$L, 'rows', count(*),
        'first_date', min(%2$I), 'last_date', max(%2$I))
    FROM public.%1$I WHERE factory_id = 'LSMDEMO'
$query$, table_name, date_column) FROM scope \gexec
\else
SELECT 1 / 0 AS unsupported_database;
\endif

ROLLBACK;
