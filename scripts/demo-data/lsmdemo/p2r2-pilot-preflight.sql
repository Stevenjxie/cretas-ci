\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;

SELECT current_database() = 'cretas_prod_db' AS correct_database \gset
\if :correct_database
\else
    \echo 'Expected cretas_prod_db'
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'period', 'id', id, 'year', year,
    'month', month, 'status', status, 'closing_posted_at', closing_posted_at)
FROM accounting_periods WHERE factory_id = 'LSMDEMO' AND year = 2026
    AND month BETWEEN 6 AND 10 AND deleted_at IS NULL ORDER BY month;

SELECT jsonb_build_object('kind', 'master', 'type', source, 'id', id, 'name', name)
FROM (
    SELECT 'supplier' AS source, id, name FROM suppliers WHERE factory_id = 'LSMDEMO'
      AND id = :'supplier' AND is_active AND deleted_at IS NULL
    UNION ALL
    SELECT 'customer', id, name FROM customers WHERE factory_id = 'LSMDEMO'
      AND id = :'customer' AND is_active AND deleted_at IS NULL
    UNION ALL
    SELECT 'product', id, name FROM product_types WHERE factory_id = 'LSMDEMO'
      AND id = :'product' AND is_active AND deleted_at IS NULL
    UNION ALL
    SELECT 'raw', id, name FROM raw_material_types WHERE factory_id = 'LSMDEMO'
      AND id = :'raw' AND is_active AND deleted_at IS NULL
    UNION ALL
    SELECT 'packaging', id, name FROM raw_material_types WHERE factory_id = 'LSMDEMO'
      AND id = :'packaging' AND is_active AND deleted_at IS NULL
    UNION ALL
    SELECT 'warehouse', id, name FROM factory_warehouses WHERE factory_id = 'LSMDEMO'
      AND id = :'warehouse' AND is_active AND deleted_at IS NULL
) masters;

SELECT jsonb_build_object('kind', 'bom', 'recipe', jsonb_build_object(
    'id', id, 'status', status, 'workflow_revision_id', workflow_revision_id,
    'unit', output_unit, 'net_content', net_content_quantity, 'net_unit', net_content_unit),
    'nodes', workflow_nodes_snapshot_json, 'edges', workflow_edges_snapshot_json)
FROM bom_recipes WHERE factory_id = 'LSMDEMO' AND product_type_id = :'product'
    AND deleted_at IS NULL AND is_current;

SELECT jsonb_build_object('kind', 'workflow_revision', 'id', id,
    'status', status, 'process_count', process_count, 'complete', structurally_complete)
FROM product_process_workflow_revisions WHERE factory_id = 'LSMDEMO'
   AND id = :'workflow'::bigint AND product_type_id = :'product' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'material', 'id', m.id, 'name', m.name,
    'unit', m.unit, 'shelf_life_days', m.shelf_life_days, 'price', m.unit_price)
FROM raw_material_types m WHERE m.factory_id = 'LSMDEMO' AND m.is_active
  AND m.deleted_at IS NULL AND (m.id IN (:'raw', :'packaging') OR EXISTS (
    SELECT 1 FROM bom_recipes b
    CROSS JOIN LATERAL jsonb_array_elements(b.workflow_nodes_snapshot_json) n
    CROSS JOIN LATERAL jsonb_array_elements(n->'data'->'materialBindings') binding
    WHERE b.factory_id = 'LSMDEMO' AND b.product_type_id = :'product' AND b.is_current
      AND b.deleted_at IS NULL AND m.id = binding->>'materialTypeId'));

SELECT jsonb_build_object('kind', 'warehouse', 'id', id, 'code', code, 'type', type)
FROM factory_warehouses WHERE factory_id = 'LSMDEMO' AND is_active AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'supplier_relation', 'id', sm.id,
    'supplier_id', sm.supplier_id, 'supplier_name', s.name,
    'material_id', sm.material_type_id, 'active', sm.active, 'unit', sm.purchase_unit,
    'price', sm.default_purchase_price, 'minimum', sm.min_order_quantity)
FROM supplier_materials sm JOIN suppliers s ON s.id = sm.supplier_id AND s.factory_id = sm.factory_id
WHERE sm.factory_id = 'LSMDEMO' AND s.deleted_at IS NULL AND s.is_active
  AND (sm.material_type_id IN (:'raw', :'packaging') OR EXISTS (
    SELECT 1 FROM bom_recipes b
    CROSS JOIN LATERAL jsonb_array_elements(b.workflow_nodes_snapshot_json) n
    CROSS JOIN LATERAL jsonb_array_elements(n->'data'->'materialBindings') binding
    WHERE b.factory_id = 'LSMDEMO' AND b.product_type_id = :'product' AND b.is_current
      AND b.deleted_at IS NULL AND sm.material_type_id = binding->>'materialTypeId'))
ORDER BY s.name, sm.material_type_id;

SELECT jsonb_build_object('kind', 'pilot_purchase_readback', 'count', count(*))
FROM purchase_orders WHERE factory_id = 'LSMDEMO' AND remark = 'LSM-20260602-01';

SELECT jsonb_build_object('kind', 'finished_stock', 'batch_count', count(*),
    'available_qty', coalesce(sum(produced_quantity - shipped_quantity
      - sample_consumed_quantity - reserved_quantity), 0))
FROM finished_goods_batches WHERE factory_id = 'LSMDEMO' AND product_type_id = :'product'
    AND deleted_at IS NULL AND (expire_date IS NULL OR expire_date >= current_date);

SELECT jsonb_build_object('kind', 'trigger_chain', 'chain', to_jsonb(t) - ARRAY[
  'updated_at','created_at','last_error','last_execution_message'])
FROM factory_trigger_chains t WHERE factory_id = 'LSMDEMO' OR factory_id IS NULL;

SELECT jsonb_build_object('kind', 'existing_closing_voucher', 'id', id, 'status', status,
    'source_business_id', source_business_id, 'voucher_date', voucher_date)
FROM vouchers WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
  AND voucher_date >= '2026-06-01' AND voucher_date < '2026-11-01';

SELECT jsonb_build_object('kind', 'prior_process_shape', 'code', row_payload->'processCode',
    'payload', row_payload - ARRAY['workerIds','laborSegments','workers','notes','remark',
        'attachments','operatorName','signature'])
FROM process_sheet_rows r JOIN production_plans p ON p.id = r.plan_id AND p.factory_id = r.factory_id
WHERE r.factory_id = 'LSMDEMO' AND p.product_type_id = :'product'
  AND r.deleted_at IS NULL AND p.deleted_at IS NULL
ORDER BY r.created_at DESC LIMIT 12;

SELECT jsonb_build_object('kind', 'approval', 'workflow', to_jsonb(a) - ARRAY[
    'created_by', 'updated_by', 'created_at', 'updated_at', 'description', 'canvas_graph'])
FROM approval_workflows a WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'audit_table', 'name', table_name,
    'columns', array_agg(column_name ORDER BY ordinal_position))
FROM information_schema.columns WHERE table_schema = 'public'
    AND (table_name LIKE '%llm%log%' OR table_name LIKE '%notification%'
      OR table_name IN ('bom_items', 'product_process_workflow_revisions', 'purchase_orders',
        'ar_ap_transactions', 'factory_material_requisitions', 'factory_material_requisition_items'))
GROUP BY table_name ORDER BY table_name;
ROLLBACK;
