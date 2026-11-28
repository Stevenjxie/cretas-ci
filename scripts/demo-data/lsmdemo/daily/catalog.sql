BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL TIME ZONE 'Asia/Shanghai';
SELECT current_database() = 'cretas_prod_db' AS expected_database \gset
\if :expected_database
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'clock', 'day', current_date, 'started', floor(extract(epoch FROM now())));

WITH catalog(kind, id, name) AS (
    SELECT 'sku', id, name FROM public.product_types WHERE factory_id = 'LSMDEMO' AND is_active AND deleted_at IS NULL
    UNION ALL SELECT 'customer', id, name FROM public.customers WHERE factory_id = 'LSMDEMO' AND is_active AND deleted_at IS NULL
    UNION ALL SELECT 'supplier', id, name FROM public.suppliers WHERE factory_id = 'LSMDEMO' AND is_active AND deleted_at IS NULL
    UNION ALL SELECT 'material', id, name FROM public.raw_material_types WHERE factory_id = 'LSMDEMO' AND is_active AND deleted_at IS NULL
    UNION ALL SELECT 'line', id, name FROM public.production_lines WHERE factory_id = 'LSMDEMO' AND status = 'active' AND deleted_at IS NULL
    UNION ALL SELECT 'attendance', id::text, full_name FROM public.users WHERE factory_id = 'LSMDEMO' AND is_active AND deleted_at IS NULL
    UNION ALL SELECT 'equipment', id::text, equipment_name FROM public.factory_equipment WHERE factory_id = 'LSMDEMO' AND status = 'active' AND deleted_at IS NULL
    UNION ALL SELECT 'cold_chain', id::text, equipment_name FROM public.cold_chain_equipment WHERE factory_id = 'LSMDEMO' AND active AND deleted_at IS NULL
)
SELECT jsonb_build_object('kind', kind, 'id', id, 'name', name) FROM catalog ORDER BY kind, name, id;

WITH prior_days AS (
    SELECT generate_series(current_date - 7, current_date - 1, interval '1 day')::date AS day
)
SELECT jsonb_build_object('kind', 'prior', 'day', day, 'batches', (
    SELECT count(*) FROM public.production_batches b WHERE b.factory_id = 'LSMDEMO' AND b.deleted_at IS NULL
      AND b.status = 'COMPLETED' AND b.start_time::date = day), 'shipped_boxes', (
    SELECT coalesce(sum(delivered_quantity), 0) FROM public.sales_delivery_records d
    JOIN public.sales_delivery_items i ON i.delivery_record_id = d.id AND i.deleted_at IS NULL
    WHERE d.factory_id = 'LSMDEMO' AND d.deleted_at IS NULL AND d.record_role = 'SHIPMENT'
      AND d.status IN ('SHIPPED','DELIVERED','SIGNED') AND d.delivery_date = day), 'mean_yield_pct', (
    SELECT round(avg(b.yield_rate), 2) FROM public.production_batches b WHERE b.factory_id = 'LSMDEMO'
      AND b.deleted_at IS NULL AND b.status = 'COMPLETED' AND b.start_time::date = day)) FROM prior_days;
ROLLBACK;
