BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '15s';

WITH scope AS (
    SELECT * FROM jsonb_to_recordset(convert_from(decode(:'scope', 'hex'), 'UTF8')::jsonb)
    AS t(key text, day date, sale text, purchase text, receipt text, child text, finished text,
         settlement text, ar numeric, ap numeric, packs numeric)
), checked AS (
    SELECT s.key, s.day, a.amount AS ar, p.amount AS ap, v.debit, v.credit, v.vouchers,
        COALESCE(
            d.delivery_date = s.day AND d.signed_at::date = s.day AND d.record_role = 'SHIPMENT'
            AND d.total_amount = s.ar AND a.amount = d.total_amount AND a.matches = 1 AND a.rows = 1
            AND r.receive_date = s.day AND r.status = 'CONFIRMED'
            AND r.total_amount = s.ap AND p.amount = r.total_amount AND p.matches = 1 AND p.rows = 1
            AND v.vouchers = 2 AND v.balanced = 2 AND v.debit = s.ar + s.ap AND v.credit = v.debit
            AND f.production_date = s.day AND f.produced_quantity = s.packs AND f.shipped_quantity = s.packs
            AND f.reserved_quantity = 0
            AND b.settled_at::date = s.day AND b.warehouse_received_at::date = s.day
            AND b.actual_finished_quantity = f.produced_quantity AND b.warehouse_received_quantity = f.produced_quantity,
            false
        ) AS good
    FROM scope s
    LEFT JOIN public.sales_delivery_records d ON d.factory_id = 'LSMDEMO' AND d.id::text = s.child
        AND d.sales_order_id::text = s.sale AND d.deleted_at IS NULL
    LEFT JOIN public.purchase_receive_records r ON r.factory_id = 'LSMDEMO' AND r.id::text = s.receipt
        AND r.purchase_order_id::text = s.purchase AND r.deleted_at IS NULL
    LEFT JOIN public.finished_goods_batches f ON f.factory_id = 'LSMDEMO' AND f.id::text = s.finished
        AND f.deleted_at IS NULL
    LEFT JOIN public.production_settlements b ON b.factory_id = 'LSMDEMO' AND b.id::text = s.settlement
        AND b.production_plan_id = f.production_plan_id AND b.deleted_at IS NULL
    LEFT JOIN LATERAL (
        SELECT sum(at.amount) AS amount, count(*) AS rows, count(*) FILTER (
            WHERE at.transaction_date = s.day AND at.source_type = 'SALES_DELIVERY' AND at.source_id::text = s.child
        ) AS matches
        FROM public.ar_ap_transactions at
        WHERE at.factory_id = 'LSMDEMO' AND at.sales_order_id::text = s.sale
          AND at.transaction_type = 'AR_INVOICE' AND at.deleted_at IS NULL
    ) a ON true
    LEFT JOIN LATERAL (
        SELECT sum(at.amount) AS amount, count(*) AS rows, count(*) FILTER (
            WHERE at.transaction_date = s.day AND at.source_type = 'PURCHASE_RECEIVE' AND at.source_id::text = s.receipt
        ) AS matches
        FROM public.ar_ap_transactions at
        WHERE at.factory_id = 'LSMDEMO' AND at.purchase_order_id::text = s.purchase
          AND at.transaction_type = 'AP_INVOICE' AND at.deleted_at IS NULL
    ) p ON true
    LEFT JOIN LATERAL (
        SELECT count(*) AS vouchers, sum(entries.debit) AS debit, sum(entries.credit) AS credit,
            count(*) FILTER (WHERE entries.debit = entries.credit AND entries.rows >= 2
                AND v.status = 'POSTED' AND v.voucher_date = s.day
                AND (v.source_business_id::text = s.sale AND v.source_business_type = 'SALES_ORDER' AND entries.debit = s.ar
                  OR v.source_business_id::text = s.purchase AND v.source_business_type = 'PURCHASE_ORDER' AND entries.debit = s.ap)
            ) AS balanced
        FROM public.vouchers v
        LEFT JOIN LATERAL (
            SELECT sum(e.debit) AS debit, sum(e.credit) AS credit, count(*) AS rows
            FROM public.voucher_entries e WHERE e.voucher_id = v.id AND e.deleted_at IS NULL
        ) entries ON true
        WHERE v.factory_id = 'LSMDEMO' AND v.deleted_at IS NULL
          AND v.source_business_id::text IN (s.sale, s.purchase, s.child, s.receipt, s.settlement)
    ) v ON true
)
SELECT jsonb_build_object('chains', count(*), 'days', count(DISTINCT day),
    'ar', sum(ar), 'ap', sum(ap), 'debit', sum(debit), 'credit', sum(credit), 'posted_vouchers', sum(vouchers),
    'mismatches', COALESCE(jsonb_agg(key ORDER BY key) FILTER (WHERE NOT good), '[]'::jsonb))
FROM checked;

ROLLBACK;
