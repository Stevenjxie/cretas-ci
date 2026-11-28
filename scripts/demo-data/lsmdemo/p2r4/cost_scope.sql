\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'process', 'sku', p.id, 'sku_name', p.name,
    'link_id', x.id, 'process', w.id, 'process_name', w.process_name, 'sequence', x.process_order,
    'configured_minutes', x.estimated_minutes_override, 'default_minutes', w.estimated_minutes)
FROM public.product_types p
JOIN public.product_work_processes x ON x.factory_id = p.factory_id AND x.product_type_id = p.id AND x.is_active
JOIN public.work_processes w ON w.factory_id = x.factory_id AND w.id = x.work_process_id AND w.deleted_at IS NULL
WHERE p.factory_id = 'LSMDEMO' AND p.deleted_at IS NULL AND p.is_active
  AND p.code IN ('DEMO-20261105-SKU0', 'DEMO-20261105-SKU1', 'DEMO-20261105-SKU2')
ORDER BY p.id, x.process_order, x.id;

SELECT jsonb_build_object('kind', 'historical_finance_and_cost',
    'posted_vouchers', (SELECT md5(string_agg(to_jsonb(v)::text, E'\n' ORDER BY v.id))
        FROM public.vouchers v WHERE factory_id = 'LSMDEMO' AND status = 'POSTED' AND deleted_at IS NULL),
    'batch_costs', (SELECT md5(string_agg(concat_ws('|', b.id, b.material_cost, b.labor_cost,
                          b.equipment_cost, b.other_cost, b.total_cost), E'\n' ORDER BY b.id))
        FROM public.production_batches b WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL));
ROLLBACK;
