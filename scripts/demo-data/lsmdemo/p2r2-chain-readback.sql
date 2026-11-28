\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;

SELECT current_database() = 'cretas_prod_db' AS correct_database \gset
\if :correct_database
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'ar_ap', 'id', id, 'transaction_type', transaction_type,
    'sales_order_id', sales_order_id, 'purchase_order_id', purchase_order_id, 'amount', amount,
    'transaction_date', transaction_date, 'due_date', due_date, 'approved_at', approved_at,
    'source_type', source_type, 'source_id', source_id, 'created_at', created_at, 'updated_at', updated_at)
FROM ar_ap_transactions WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
  AND (purchase_order_id = :'purchase' OR sales_order_id = :'sale');

SELECT jsonb_build_object('kind', 'voucher', 'id', v.id, 'date', v.voucher_date, 'status', v.status,
    'source_type', v.source_business_type, 'source_id', v.source_business_id, 'created_at', v.created_at,
    'updated_at', v.updated_at, 'debit', sum(e.debit), 'credit', sum(e.credit), 'entries', count(e.id))
FROM vouchers v LEFT JOIN voucher_entries e ON e.voucher_id = v.id AND e.deleted_at IS NULL
WHERE v.factory_id = 'LSMDEMO' AND v.deleted_at IS NULL
  AND v.source_business_id IN (:'purchase', :'sale', :'receipt', :'child', :'settlement')
GROUP BY v.id ORDER BY v.source_business_id, v.id;

SELECT jsonb_build_object('kind', 'delivery', 'id', id, 'date', delivery_date,
    'amount', total_amount, 'status', status, 'signed_at', signed_at, 'created_at', created_at, 'updated_at', updated_at)
FROM sales_delivery_records WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
  AND id IN (:'parent', :'child') AND sales_order_id = :'sale';

SELECT jsonb_build_object('kind', 'legacy_shipment', 'id', sr.id, 'shipment_date', sr.shipment_date,
    'total_amount', sr.total_amount, 'created_at', sr.created_at, 'updated_at', sr.updated_at)
FROM shipment_records sr JOIN sales_orders so ON so.order_number = sr.order_number AND so.factory_id = sr.factory_id
WHERE sr.factory_id = 'LSMDEMO' AND so.id = :'sale' AND sr.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'purchase', 'id', id, 'amount', total_amount,
    'order_date', order_date, 'expected_delivery_date', expected_delivery_date, 'approved_at', approved_at,
    'finance_reviewed_at', finance_reviewed_at, 'created_at', created_at, 'updated_at', updated_at)
FROM purchase_orders WHERE factory_id = 'LSMDEMO' AND id = :'purchase' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'receipt', 'id', id, 'amount', total_amount, 'date', receive_date,
    'status', status, 'created_at', created_at, 'updated_at', updated_at)
FROM purchase_receive_records WHERE factory_id = 'LSMDEMO' AND id = :'receipt'
  AND purchase_order_id = :'purchase' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'sale', 'id', id, 'order_date', order_date,
    'required_delivery_date', required_delivery_date, 'confirmed_at', confirmed_at,
    'finance_reviewed_at', finance_reviewed_at, 'created_at', created_at, 'updated_at', updated_at)
FROM sales_orders WHERE factory_id = 'LSMDEMO' AND id = :'sale' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'plan', 'id', id, 'date', planned_date, 'batch_date', batch_date,
    'start_time', start_time, 'end_time', end_time, 'approved_at', approved_at,
    'created_at', created_at, 'updated_at', updated_at)
FROM production_plans WHERE factory_id = 'LSMDEMO' AND id = :'plan' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'batch', 'id', id, 'batch_number', batch_number,
    'start_time', start_time, 'end_time', end_time, 'yield_rate', yield_rate,
    'created_at', created_at, 'updated_at', updated_at)
FROM production_batches WHERE factory_id = 'LSMDEMO' AND production_plan_id = :'plan' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'report', 'id', r.id, 'batch_id', r.batch_id,
    'report_date', r.report_date, 'production_start_time', r.production_start_time,
    'production_end_time', r.production_end_time, 'approved_at', r.approved_at, 'settled_at', r.settled_at,
    'created_at', r.created_at, 'updated_at', r.updated_at)
FROM production_reports r JOIN production_batches b ON b.id = r.batch_id AND b.factory_id = r.factory_id
WHERE r.factory_id = 'LSMDEMO' AND b.production_plan_id = :'plan'
  AND r.deleted_at IS NULL AND b.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'settlement', 'id', id, 'qty', actual_finished_quantity,
    'received_qty', warehouse_received_quantity, 'unit', quantity_unit, 'settled_at', settled_at,
    'warehouse_received_at', warehouse_received_at, 'created_at', created_at, 'updated_at', updated_at)
FROM production_settlements WHERE factory_id = 'LSMDEMO' AND id = :'settlement'
  AND production_plan_id = :'plan' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'finished', 'id', id, 'batch_number', batch_number,
    'production_date', production_date, 'expire_date', expire_date, 'produced', produced_quantity,
    'shipped', shipped_quantity, 'reserved', reserved_quantity, 'sample_consumed', sample_consumed_quantity,
    'unit', unit, 'created_at', created_at, 'updated_at', updated_at)
FROM finished_goods_batches WHERE factory_id = 'LSMDEMO' AND id = :'finished'
  AND production_plan_id = :'plan' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'quality', 'id', id, 'inspection_date', inspection_date,
    'result', result, 'created_at', created_at, 'updated_at', updated_at)
FROM quality_inspections WHERE factory_id = 'LSMDEMO' AND id = :'quality' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'consumption', 'id', c.id, 'batch_id', c.batch_id,
    'material_id', b.material_type_id, 'quantity', c.quantity, 'unit', b.quantity_unit,
    'source_batch_number', b.batch_number, 'source_inbound_date', b.inbound_date,
    'source_created_at', b.created_at,
    'consumption_time', c.consumption_time, 'consumed_at', c.consumed_at,
    'created_at', c.created_at, 'updated_at', c.updated_at,
    'current_batch_balance', b.receipt_quantity - b.used_quantity)
FROM material_consumptions c JOIN material_batches b ON b.id = c.batch_id AND b.factory_id = c.factory_id
WHERE c.factory_id = 'LSMDEMO' AND c.deleted_at IS NULL
  AND (c.production_plan_id = :'plan' OR EXISTS (
      SELECT 1 FROM production_batches p WHERE p.factory_id = 'LSMDEMO'
        AND p.production_plan_id = :'plan' AND p.id = c.production_batch_id AND p.deleted_at IS NULL));

SELECT jsonb_build_object('kind', 'workshop_lot', 'id', m.id, 'material_id', m.material_type_id,
    'batch_number', m.batch_number, 'inbound_date', m.inbound_date, 'received', m.receipt_quantity,
    'used', m.used_quantity, 'reserved', m.reserved_quantity, 'unit', m.quantity_unit,
    'created_at', m.created_at, 'updated_at', m.updated_at)
FROM factory_material_requisitions h
JOIN factory_material_requisition_items i ON i.requisition_id = h.id AND i.deleted_at IS NULL
CROSS JOIN LATERAL jsonb_array_elements(i.batch_numbers) a
JOIN material_batches m ON m.id = a->>'workshopBatchId' AND m.factory_id = h.factory_id
WHERE h.factory_id = 'LSMDEMO' AND h.production_plan_id = :'plan'
  AND h.deleted_at IS NULL AND m.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'process_sheet_row', 'id', r.id, 'client_row_id', r.client_row_id,
    'batch_id', r.batch_id, 'business_date', r.row_payload->>'processDate', 'created_at', r.created_at)
FROM process_sheet_rows r WHERE r.factory_id = 'LSMDEMO' AND r.plan_id = :'plan' AND r.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'voucher_entry', 'id', e.id, 'voucher_id', v.id,
    'debit', e.debit, 'credit', e.credit, 'created_at', e.created_at)
FROM vouchers v JOIN voucher_entries e ON e.voucher_id = v.id AND e.deleted_at IS NULL
WHERE v.factory_id = 'LSMDEMO' AND v.deleted_at IS NULL
  AND v.source_business_id IN (:'purchase', :'sale', :'receipt', :'child', :'settlement');

SELECT jsonb_build_object('kind', 'raw_lot', 'id', m.id, 'material_id', m.material_type_id,
    'purchase_date', m.purchase_date, 'production_date', m.production_date,
    'inbound_date', m.inbound_date, 'expire_date', m.expire_date, 'warehouse_id', m.warehouse_id,
    'received', m.receipt_quantity, 'used', m.used_quantity, 'reserved', m.reserved_quantity,
    'unit', m.quantity_unit, 'created_at', m.created_at, 'updated_at', m.updated_at)
FROM material_batches m JOIN purchase_receive_items i ON i.material_batch_id = m.id
JOIN purchase_receive_records r ON r.id = i.receive_record_id AND r.factory_id = m.factory_id
WHERE m.factory_id = 'LSMDEMO' AND r.id = :'receipt' AND m.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'side_effects',
    'business_audit_rows', (SELECT count(*) FROM operation_logs WHERE factory_id = 'LSMDEMO'
      AND created_at >= to_timestamp(:'started'::bigint)),
    'notifications_by_channel', COALESCE((SELECT jsonb_object_agg(channel, count)
      FROM (SELECT channel, count(*) FROM notify_logs WHERE factory_id = 'LSMDEMO'
        AND sent_at >= to_timestamp(:'started'::bigint) GROUP BY channel) channels), '{}'));

ROLLBACK;
