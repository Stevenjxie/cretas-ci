\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;

SELECT current_database() = 'cretas_prod_db' AS expected_database \gset
\if :expected_database
\else
    SELECT 1 / 0;
\endif

WITH named AS (
    SELECT 'production_plans' AS source, id::text AS id, status::text AS status,
           concat_ws(' ', plan_number, notes) AS display
    FROM public.production_plans WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
    UNION ALL
    SELECT 'purchase_orders', id::text, status::text, concat_ws(' ', order_number, remark)
    FROM public.purchase_orders WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
    UNION ALL
    SELECT 'purchase_receive_records', id::text, status::text, concat_ws(' ', receive_number, remark)
    FROM public.purchase_receive_records WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
    UNION ALL
    SELECT 'sales_orders', id::text, status::text, concat_ws(' ', order_number, remark)
    FROM public.sales_orders WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
    UNION ALL
    SELECT 'sales_delivery_records', id::text, status::text, concat_ws(' ', delivery_number, remark)
    FROM public.sales_delivery_records WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
    UNION ALL
    SELECT 'vouchers', id::text, status::text, voucher_number
    FROM public.vouchers WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
)
SELECT jsonb_build_object('kind', 'visible_business_candidates', 'table', source,
    'visible_count', count(*), 'hits', count(*) FILTER (WHERE display ~* '(QA|测试|E2E|test)'),
    'candidates', coalesce(jsonb_agg(jsonb_build_object('id', id, 'status', status, 'display', display) ORDER BY id)
        FILTER (WHERE display ~* '(QA|测试|E2E|test)'), '[]'))
FROM named GROUP BY source ORDER BY source;

ROLLBACK;
