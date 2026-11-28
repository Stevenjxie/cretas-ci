\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif
WITH cohort AS (
    SELECT DISTINCT ON (b.id) l.id AS label_id, b.id AS batch_id, b.batch_number,
        f.production_date, f.id AS finished_id, p.id AS sku_id, p.name AS sku_name, p.code AS sku_code
    FROM public.labels l
    JOIN public.production_batches b ON b.id = l.production_batch_id
        AND b.factory_id = 'LSMDEMO' AND b.deleted_at IS NULL
    JOIN public.product_types p ON p.id = b.product_type_id AND p.factory_id = 'LSMDEMO' AND p.deleted_at IS NULL
    JOIN public.finished_goods_batches f ON f.factory_id = 'LSMDEMO' AND f.batch_number = b.batch_number
        AND f.product_type_id = p.id AND f.deleted_at IS NULL AND f.produced_quantity > 0
    WHERE l.factory_id = 'LSMDEMO' AND l.deleted_at IS NULL AND p.product_category = 'FINISHED_PRODUCT' AND p.is_active
      AND l.production_date::date = f.production_date AND f.production_date BETWEEN '2026-06-01' AND '2026-11-27'
    ORDER BY b.id, l.id
)
SELECT to_jsonb(cohort) FROM cohort
ORDER BY production_date DESC, batch_id DESC
LIMIT 4;
ROLLBACK;
