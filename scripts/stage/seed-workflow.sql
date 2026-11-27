-- The existing mixed-SKU audit requires distinct products with four active steps.
DO $$
BEGIN
    IF current_database() <> 'cretas_stage_db' THEN
        RAISE EXCEPTION 'F006 stage workflow seed requires cretas_stage_db';
    END IF;
END $$;

INSERT INTO work_processes (id, factory_id, process_name, unit, output_unit, sort_order, default_output_material_kind)
VALUES ('WP-F006-STAGE-1', 'F006', '修油', 'kg', 'kg', 1, 'SEMI_FINISHED'),
       ('WP-F006-STAGE-2', 'F006', '焯水', 'kg', 'kg', 2, 'SEMI_FINISHED'),
       ('WP-F006-STAGE-3', 'F006', '熟制', 'kg', 'kg', 3, 'SEMI_FINISHED'),
       ('WP-F006-STAGE-4', 'F006', '气调包装', 'kg', 'kg', 4, 'FINISHED_GOOD')
ON CONFLICT (id) DO NOTHING;

INSERT INTO product_work_processes (factory_id, product_type_id, work_process_id, process_order,
                                    default_cost_category, allow_multiple_upstream_sources)
SELECT 'F006', product.id, process.id, process.sort_order,
       CASE process.sort_order WHEN 3 THEN 'SEASONING' WHEN 4 THEN 'PACKAGING' ELSE NULL END, true
FROM product_types product
CROSS JOIN work_processes process
WHERE product.factory_id = 'F006' AND product.id IN ('PT-F006-TEST-001', 'PT-F006-TEST-002')
  AND process.factory_id = 'F006' AND process.id LIKE 'WP-F006-STAGE-%'
ON CONFLICT DO NOTHING;
