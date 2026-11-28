\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'return', 'id', r.id, 'status', r.status, 'amount', r.total_amount,
    'tax', r.tax_amount, 'approved_by', r.approved_by, 'finance_approved_by', r.finance_approved_by,
    'return_date', r.return_date, 'balance', c.current_balance, 'customer', c.id)
FROM public.return_orders r JOIN public.customers c ON c.factory_id = r.factory_id AND c.id = r.counterparty_id
WHERE r.factory_id = 'LSMDEMO' AND r.id = :'return_id' AND r.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'ar_adjustment', 'id', id, 'amount', amount, 'status', approval_status,
    'balance', balance_after, 'operator', operated_by, 'approver', approved_by, 'date', transaction_date)
FROM public.ar_ap_transactions WHERE factory_id = 'LSMDEMO' AND source_type = 'RETURN_ORDER'
  AND source_id = :'return_id' AND transaction_type = 'AR_ADJUSTMENT' AND deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'returned_stock', 'id', f.id, 'produced', f.produced_quantity,
    'shipped', f.shipped_quantity, 'reserved', f.reserved_quantity, 'status', f.status, 'unit_cost', f.unit_cost,
    'unit', f.unit, 'ownership', f.ownership, 'original_stock', i.source_finished_goods_batch_id,
    'line_quantity', i.quantity, 'scrapped', (SELECT coalesce(-sum(l.adjustment_quantity), 0)
        FROM public.finished_goods_adjustment_log l
        WHERE l.factory_id = 'LSMDEMO' AND l.batch_id = f.id AND l.reference_type = 'SCRAP'))
FROM public.finished_goods_batches f
JOIN public.return_order_items i ON i.id = f.return_order_item_id
JOIN public.return_orders r ON r.id = i.return_order_id AND r.factory_id = f.factory_id
WHERE f.factory_id = 'LSMDEMO' AND f.deleted_at IS NULL AND r.id = :'return_id' AND r.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'voucher', 'id', id, 'status', status, 'debit', total_debit,
                          'credit', total_credit, 'source', source_business_type, 'date', voucher_date)
FROM public.vouchers WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL
  AND ((source_business_type = 'RETURN_ORDER' AND source_business_id = :'return_id')
       OR (source_business_type = 'DISPOSAL_RECORD' AND source_business_id = :'disposal_id'))
ORDER BY id;
ROLLBACK;
