\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL statement_timeout = '30s';
SET LOCAL search_path = lsmdemo_rebuild_20261127, pg_catalog;
\pset format csv
\pset footer off

SELECT status, count(*) AS batches, min(yield_rate) AS minimum_yield, max(yield_rate) AS maximum_yield,
       count(*) FILTER (WHERE yield_rate IN (80, 100, 0.8, 1)) AS exact_80_or_100,
       count(*) FILTER (WHERE yield_rate NOT BETWEEN 88 AND 96) AS outside_target_yield,
       count(*) FILTER (WHERE start_time > end_time) AS inverted_time,
       count(*) FILTER (WHERE good_quantity < 0 OR actual_quantity < 0) AS negative_quantity
FROM production_batches WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
GROUP BY status ORDER BY status;

SELECT transaction_type, count(*) AS rows, sum(amount) AS face_amount,
       sum(outstanding_amount) AS outstanding
FROM ar_ap_transactions WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
GROUP BY transaction_type ORDER BY transaction_type;

WITH lines AS (
    SELECT e.voucher_id, sum(e.debit) AS debits, sum(e.credit) AS credits
    FROM voucher_entries e JOIN vouchers v ON v.id = e.voucher_id AND v.factory_id = 'LSMDEMO'
    WHERE e.deleted_at IS NULL GROUP BY e.voucher_id
)
SELECT v.status, count(*) AS vouchers,
       count(*) FILTER (WHERE v.total_debit IS DISTINCT FROM v.total_credit) AS header_unbalanced,
       count(*) FILTER (WHERE l.debits IS DISTINCT FROM v.total_debit
                          OR l.credits IS DISTINCT FROM v.total_credit) AS entry_mismatches
FROM vouchers v LEFT JOIN lines l ON l.voucher_id = v.id
WHERE v.factory_id = 'LSMDEMO' AND v.deleted_at IS NULL
GROUP BY v.status ORDER BY v.status;

SELECT year, month, status FROM accounting_periods
WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND year = 2026
ORDER BY year, month;

-- Includes undeclared references from the historical clone and common
-- workflow/settlement links. Match referenced rows including soft deletions.
SELECT string_agg(format(
    'SELECT %L AS outgoing_link, count(*) FILTER (WHERE c.deleted_at IS NULL) AS live_unresolved,
            count(*) FILTER (WHERE c.deleted_at IS NOT NULL) AS deleted_unresolved
     FROM %I c WHERE c.factory_id = ''LSMDEMO'' AND c.%I IS NOT NULL
       AND NOT EXISTS (SELECT 1 FROM %I p WHERE p.id::text = c.%I::text AND p.factory_id = ''LSMDEMO'')',
    child || '.' || child_key || ' -> ' || parent, child, child_key, parent, child_key
), ' UNION ALL ' ORDER BY child, child_key)
FROM (VALUES
    ('production_batches', 'production_plan_id', 'production_plans'),
    ('production_batches', 'selected_workflow_revision_id', 'product_process_workflow_revisions'),
    ('production_reports', 'batch_id', 'production_batches'),
    ('production_reports', 'work_process_task_id', 'work_process_tasks'),
    ('production_reports', 'reversal_of_id', 'production_reports'),
    ('production_settlements', 'finished_goods_batch_id', 'finished_goods_batches'),
    ('work_process_tasks', 'production_batch_id', 'production_batches'),
    ('quality_inspections', 'production_batch_id', 'production_batches'),
    ('quality_inspections', 'material_batch_id', 'material_batches'),
    ('sales_delivery_records', 'parent_delivery_id', 'sales_delivery_records'),
    ('ar_ap_transactions', 'sales_order_id', 'sales_orders'),
    ('ar_ap_transactions', 'purchase_order_id', 'purchase_orders'),
    ('labels', 'production_batch_id', 'production_batches')
) AS links(child, child_key, parent)
\gexec
ROLLBACK;
