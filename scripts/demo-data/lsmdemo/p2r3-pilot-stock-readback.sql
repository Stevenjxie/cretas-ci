\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;

SELECT jsonb_build_object('kind', 'database', 'name', current_database(),
    'read_only', current_setting('transaction_read_only'), 'as_of', statement_timestamp());

SELECT jsonb_build_object('kind', 'lot', 'id', b.id, 'material', b.material_type_id,
    'batch_number', b.batch_number, 'warehouse', b.warehouse_id, 'ownership', b.ownership,
    'status', b.status, 'price', b.unit_price, 'unit', b.quantity_unit, 'received', b.receipt_quantity,
    'used', b.used_quantity, 'reserved', b.reserved_quantity, 'purchase', b.purchase_date,
    'production', b.production_date, 'inbound', b.inbound_date, 'expiry', b.expire_date,
    'last_used_at', b.last_used_at, 'version', b.version, 'created_at', b.created_at, 'updated_at', b.updated_at)
FROM public.material_batches b WHERE b.factory_id = 'LSMDEMO' AND b.deleted_at IS NULL
  AND b.id IN (:'old_lot', :'new_lot') ORDER BY b.id;

SELECT jsonb_build_object('kind', 'consumption', 'id', c.id, 'lot', c.batch_id,
    'material', c.material_type_id, 'plan', c.production_plan_id, 'batch', c.production_batch_id,
    'source', c.source_type, 'quantity', c.quantity, 'price', c.unit_price, 'cost', c.total_cost,
    'deducted_at', c.interim_settled_at, 'consumed_at', c.consumed_at, 'consumption_time', c.consumption_time,
    'created_at', c.created_at, 'updated_at', c.updated_at)
FROM public.material_consumptions c WHERE c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL
  AND c.batch_id IN (:'old_lot', :'new_lot') ORDER BY c.batch_id, c.id;

SELECT jsonb_build_object('kind', 'edges', 'rows', coalesce(jsonb_agg(to_jsonb(e) ORDER BY e.id), '[]'))
FROM public.batch_lineage_edges e WHERE e.factory_id = 'LSMDEMO' AND e.deleted_at IS NULL
  AND (e.source_id IN (:'old_lot', :'new_lot') OR e.target_id IN (:'old_lot', :'new_lot'));

SELECT jsonb_build_object('kind', 'outbox', 'rows', coalesce(jsonb_agg(to_jsonb(e) ORDER BY e.id), '[]'))
FROM public.lineage_edge_outbox e WHERE e.factory_id = 'LSMDEMO'
  AND (e.source_id IN (:'old_lot', :'new_lot') OR e.target_id IN (:'old_lot', :'new_lot'));

SELECT jsonb_build_object('kind', 'closure', 'rows', coalesce(jsonb_agg(to_jsonb(c) ORDER BY c.id), '[]'))
FROM public.batch_lineage_closure c WHERE c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL
  AND (c.ancestor_id IN (:'old_lot', :'new_lot') OR c.descendant_id IN (:'old_lot', :'new_lot'));

SELECT jsonb_build_object('kind', 'warehouse_movements', 'rows', coalesce(jsonb_agg(to_jsonb(w) ORDER BY w.id), '[]'))
FROM public.warehouse_transfer_movements w WHERE w.factory_id = 'LSMDEMO' AND w.deleted_at IS NULL
  AND (w.source_batch_id IN (:'old_lot', :'new_lot') OR w.target_batch_id IN (:'old_lot', :'new_lot'));

SELECT jsonb_build_object('kind', 'qc_movements', 'rows', coalesce(jsonb_agg(to_jsonb(w) ORDER BY w.id), '[]'))
FROM public.qc_sample_stock_movements w WHERE w.factory_id = 'LSMDEMO' AND w.deleted_at IS NULL
  AND (w.consumption_id = 5337 OR w.stock_id IN (:'old_lot', :'new_lot'));

SELECT jsonb_build_object('kind', 'input_allocations', 'rows', coalesce(jsonb_agg(to_jsonb(a) ORDER BY a.id), '[]'))
FROM public.production_input_allocations a WHERE a.factory_id = 'LSMDEMO'
  AND a.material_batch_id IN (:'old_lot', :'new_lot');

SELECT jsonb_build_object('kind', 'process_row', 'id', r.id, 'plan', r.plan_id,
    'batch', r.batch_id, 'row_key', r.client_row_id, 'created_at', r.created_at, 'updated_at', r.updated_at,
    'uses_old_id', position(:'old_lot' in r.row_payload::text) > 0,
    'uses_new_id', position(:'new_lot' in r.row_payload::text) > 0,
    'raw_inputs', r.row_payload->'rawMaterialInputs', 'input_allocations', r.row_payload->'inputAllocations')
FROM public.process_sheet_rows r WHERE r.factory_id = 'LSMDEMO' AND r.id = 2095 AND r.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'requisitions', 'rows', coalesce(jsonb_agg(jsonb_build_object(
    'id', i.id, 'requisition', h.id, 'plan', h.production_plan_id, 'issued', i.issued_qty,
    'consumed', i.consumed_qty, 'returned', i.returned_qty, 'batches', i.batch_numbers) ORDER BY i.id), '[]'))
FROM public.factory_material_requisition_items i
JOIN public.factory_material_requisitions h ON h.id = i.requisition_id AND h.factory_id = 'LSMDEMO'
WHERE h.deleted_at IS NULL AND i.deleted_at IS NULL AND EXISTS (
    SELECT 1 FROM jsonb_array_elements(i.batch_numbers) a
    WHERE a->>'workshopBatchId' IN (:'old_lot', :'new_lot') OR a->>'batchId' IN (:'old_lot', :'new_lot'));

ROLLBACK;
