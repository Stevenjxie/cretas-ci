\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;

SELECT current_database() = 'cretas_prod_db' AS production_main \gset
\if :production_main
\else
    SELECT 1 / 0;
\endif

WITH historical_shipments AS (
    SELECT s.sales_order_id, min(s.delivery_date) AS shipment_date,
           sum(s.total_amount) AS amount, count(*) AS shipments
    FROM lsmdemo_rebuild_20261127.sales_delivery_records s
    WHERE s.factory_id = 'LSMDEMO' AND s.parent_delivery_id IS NOT NULL AND s.deleted_at IS NULL
      AND s.delivery_date BETWEEN DATE '2026-09-01' AND DATE '2026-10-31'
    GROUP BY s.sales_order_id
)
SELECT jsonb_build_object('kind', 'preserved_old_receivable', 'id', saved.id, 'amount', saved.amount,
    'shipment_date', s.shipment_date, 'shipment_amount', s.amount, 'ar_date', saved.transaction_date,
    'current_row_matches_snapshot', to_jsonb(saved) = to_jsonb(live))
FROM lsmdemo_rebuild_20261127.ar_ap_transactions saved
JOIN historical_shipments s ON s.sales_order_id = saved.sales_order_id
LEFT JOIN public.ar_ap_transactions live ON live.id = saved.id AND live.factory_id = 'LSMDEMO'
WHERE saved.factory_id = 'LSMDEMO' AND saved.transaction_type = 'AR_INVOICE' AND saved.deleted_at IS NULL
  AND saved.transaction_date BETWEEN DATE '2026-11-01' AND DATE '2026-11-30'
ORDER BY saved.id;

SELECT jsonb_build_object('kind', 'pre_existing_posted_voucher', 'id', saved.id, 'date', live.voucher_date,
    'status', live.status, 'debit', e.debit, 'credit', e.credit, 'entry_count', e.entry_count)
FROM lsmdemo_rebuild_20261127.vouchers saved
LEFT JOIN public.vouchers live ON live.id = saved.id AND live.factory_id = 'LSMDEMO'
LEFT JOIN LATERAL (SELECT sum(debit) AS debit, sum(credit) AS credit, count(*) AS entry_count
                   FROM public.voucher_entries WHERE voucher_id = live.id AND deleted_at IS NULL) e ON true
WHERE saved.factory_id = 'LSMDEMO' AND saved.status = 'POSTED' AND saved.deleted_at IS NULL
ORDER BY saved.id;

ROLLBACK;
