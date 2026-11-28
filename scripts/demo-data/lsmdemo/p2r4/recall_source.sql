\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object(
    'batch_id', p.id, 'batch_number', p.batch_number, 'finished_id', f.id, 'unit', f.unit,
    'unit_cost', f.unit_cost, 'ownership', f.ownership, 'produced', f.produced_quantity,
    'shipped', f.shipped_quantity, 'reserved', f.reserved_quantity,
    'shipment_id', d.id, 'shipment_status', d.status, 'shipment_date', d.delivery_date,
    'signed_at', d.signed_at, 'sale_id', s.id, 'shipment_amount', d.total_amount,
    'allocation', (SELECT sum(a.allocated_qty) FROM public.sales_delivery_item_batch_allocations a
                    JOIN public.sales_delivery_items i ON i.id::text = a.delivery_item_id
                    WHERE a.factory_id = 'LSMDEMO' AND i.delivery_record_id = d.id
                      AND a.finished_goods_batch_id = f.id AND a.batch_number = f.batch_number),
    'customer_id', c.id, 'customer_balance', c.current_balance,
    'receivables', (SELECT jsonb_agg(jsonb_build_object('id', a.id, 'amount', a.amount, 'date', a.transaction_date))
                    FROM public.ar_ap_transactions a WHERE a.factory_id = 'LSMDEMO'
                      AND a.source_type = 'SALES_DELIVERY' AND a.source_id = d.id
                      AND a.transaction_type = 'AR_INVOICE' AND a.deleted_at IS NULL),
    'return_count', (SELECT count(*) FROM public.return_orders r WHERE r.factory_id = 'LSMDEMO'
                      AND r.source_order_id = s.id AND r.deleted_at IS NULL))
FROM public.production_batches p
JOIN public.finished_goods_batches f ON f.factory_id = p.factory_id AND f.batch_number = p.batch_number
     AND f.product_type_id = p.product_type_id AND f.deleted_at IS NULL
JOIN public.sales_delivery_records d ON d.factory_id = p.factory_id AND d.id = :'shipment'
     AND d.record_role = 'SHIPMENT' AND d.deleted_at IS NULL
JOIN public.sales_orders s ON s.factory_id = p.factory_id AND s.id = d.sales_order_id AND s.deleted_at IS NULL
JOIN public.customers c ON c.factory_id = p.factory_id AND c.id = d.customer_id AND c.deleted_at IS NULL
WHERE p.factory_id = 'LSMDEMO' AND p.id = :'batch'::bigint AND p.deleted_at IS NULL AND f.id = :'stock';

SELECT jsonb_build_object('kind','return_trigger_chains', 'active', count(*))
FROM public.factory_trigger_chains c WHERE c.factory_id = 'LSMDEMO'
    AND c.event_type IN ('ReturnOrderCreatedEvent', 'ReturnOrderCompletedEvent', 'DisposalApprovedEvent')
    AND (coalesce(to_jsonb(c) ->> 'is_enabled', to_jsonb(c) ->> 'enabled', 'true'))::boolean;
ROLLBACK;
