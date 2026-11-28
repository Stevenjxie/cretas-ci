\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'attendance', 'range', v.label, 'attendance_status', t.attendance_status,
    'clock_status', t.status, 'out_present', t.clock_out_time IS NOT NULL, 'rows', count(*))
FROM public.time_clock_records t
JOIN (VALUES ('acceptance-default', date '2026-10-29', date '2026-11-28'),
             ('october-november', date '2026-10-01', date '2026-11-27')) v(label, start_date, end_date)
    ON t.clock_date BETWEEN v.start_date AND v.end_date
WHERE t.factory_id = 'LSMDEMO' AND t.deleted_at IS NULL
GROUP BY v.label, t.attendance_status, t.status, t.clock_out_time IS NOT NULL;

SELECT jsonb_build_object('kind', 'recall', 'id', r.id, 'event_code', r.event_code,
    'status', r.status, 'actions', jsonb_agg(
        jsonb_build_object('type', a.action_type, 'target_type', a.target_entity_type, 'target_id', a.target_entity_id)
        ORDER BY a.id))
FROM public.recall_events r
LEFT JOIN public.recall_actions a ON a.recall_event_id = r.id AND a.deleted_at IS NULL
WHERE r.factory_id = 'LSMDEMO' AND r.deleted_at IS NULL
  AND r.status = 'COMPLETED'
GROUP BY r.id;

SELECT jsonb_build_object('kind', 'recall_stock', 'batch_id', p.id,
    'batch_number', p.batch_number, 'stock', f.id, 'product_id', p.product_type_id,
    'shipment_allocations', (SELECT jsonb_agg(DISTINCT a.delivery_item_id)
      FROM public.sales_delivery_item_batch_allocations a
      WHERE a.factory_id = 'LSMDEMO' AND a.finished_goods_batch_id = f.id))
FROM public.production_batches p
LEFT JOIN public.finished_goods_batches f ON f.factory_id = p.factory_id AND f.batch_number = p.batch_number
     AND f.product_type_id = p.product_type_id AND f.deleted_at IS NULL
WHERE p.factory_id = 'LSMDEMO' AND p.deleted_at IS NULL AND EXISTS (
    SELECT 1 FROM public.recall_actions a
    JOIN public.recall_events r ON r.id = a.recall_event_id AND r.factory_id = 'LSMDEMO'
        AND r.status = 'COMPLETED' AND r.deleted_at IS NULL
    WHERE a.target_entity_type = 'PRODUCTION_BATCH' AND a.target_entity_id = p.id AND a.deleted_at IS NULL
);

SELECT jsonb_build_object('kind', 'column', 'table', table_name, 'name', column_name,
    'nullable', is_nullable, 'type', data_type, 'default', column_default)
FROM information_schema.columns WHERE table_schema = 'public' AND (
    (table_name IN ('label_qc_tasks', 'label_qc_photos'))
    OR (table_name ~ '^(customer|dim_customer|smart_bi_sales|fact_sales)' AND column_name ~ '(region|area|province|city)')
    OR (table_name IN ('batch_lineage_links', 'production_plans', 'production_reports', 'purchase_order_items',
       'sales_order_items', 'purchase_receive_items', 'ar_ap_transactions', 'work_processes',
       'inventory_ledger_snapshots', 'cost_deviation_case_details', 'material_batches', 'production_alerts')
       AND column_name !~ '(amount|price|cost|date|time|quantity|inventory|decimal|phone|email)'))
ORDER BY table_name, ordinal_position;
ROLLBACK;
