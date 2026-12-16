-- Existing verification receipts carried the payment number in the remark.
-- Link these before filling gaps, without guessing from amount alone.
CREATE UNIQUE INDEX IF NOT EXISTS uq_ar_payment_record_live
    ON ar_ap_transactions (factory_id, source_id)
    WHERE transaction_type = 'AR_PAYMENT' AND source_type = 'PAYMENT_RECORD' AND deleted_at IS NULL;

UPDATE ar_ap_transactions t
SET source_type = 'PAYMENT_RECORD', source_id = p.id
FROM payment_records p
JOIN sales_orders s ON s.factory_id = p.factory_id AND s.id = p.sales_order_id AND s.deleted_at IS NULL
WHERE p.status = 'VERIFIED' AND p.deleted_at IS NULL
  AND t.factory_id = p.factory_id AND t.sales_order_id = p.sales_order_id
  AND t.transaction_type = 'AR_PAYMENT' AND t.deleted_at IS NULL
  AND t.source_type IS NULL AND t.source_id IS NULL
  AND t.remark = '收款确认: ' || p.payment_number AND abs(t.amount) = p.amount
  AND NOT EXISTS (SELECT 1 FROM ar_ap_transactions a WHERE a.factory_id = p.factory_id
      AND a.transaction_type = 'AR_PAYMENT' AND a.source_type = 'PAYMENT_RECORD'
      AND a.source_id = p.id AND a.deleted_at IS NULL);

-- Historical postings are evidence only. Do not debit the customer balance again.
INSERT INTO ar_ap_transactions
    (id, factory_id, transaction_number, transaction_type, counterparty_type, counterparty_id,
     sales_order_id, amount, balance_after, transaction_date, source_type, source_id, remark,
     approval_status, self_approved, version, created_at, updated_at)
SELECT gen_random_uuid()::text, s.factory_id, 'B795-P-' || md5(p.id), 'AR_PAYMENT', 'CUSTOMER', s.customer_id,
       s.id, -p.amount, coalesce(c.current_balance, 0), coalesce(p.verified_at::date, p.payment_date, current_date),
       'PAYMENT_RECORD', p.id, '收款确认: ' || p.payment_number, 'APPROVED', false, 0, now(), now()
FROM payment_records p
JOIN sales_orders s ON s.factory_id = p.factory_id AND s.id = p.sales_order_id AND s.deleted_at IS NULL
LEFT JOIN customers c ON c.factory_id = s.factory_id AND c.id = s.customer_id
WHERE p.status = 'VERIFIED' AND p.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM ar_ap_transactions a WHERE a.factory_id = p.factory_id
      AND a.transaction_type = 'AR_PAYMENT' AND a.source_type = 'PAYMENT_RECORD'
      AND a.source_id = p.id AND a.deleted_at IS NULL);

WITH received AS (
    SELECT factory_id, sales_order_id, sum(abs(amount)) AS total
    FROM ar_ap_transactions WHERE transaction_type = 'AR_PAYMENT' AND deleted_at IS NULL
    GROUP BY factory_id, sales_order_id
)
INSERT INTO ar_ap_transactions
    (id, factory_id, transaction_number, transaction_type, counterparty_type, counterparty_id,
     sales_order_id, amount, balance_after, transaction_date, source_type, source_id, remark,
     approval_status, self_approved, version, created_at, updated_at)
SELECT gen_random_uuid()::text, s.factory_id, 'B795-S-' || md5(s.id), 'AR_PAYMENT', 'CUSTOMER', s.customer_id,
       s.id, coalesce(r.total, 0) - s.paid_amount, coalesce(c.current_balance, 0), current_date,
       NULL, NULL, 'B795_HISTORICAL_BACKFILL', 'APPROVED', false, 0, now(), now()
FROM sales_orders s
LEFT JOIN received r ON r.factory_id = s.factory_id AND r.sales_order_id = s.id
LEFT JOIN customers c ON c.factory_id = s.factory_id AND c.id = s.customer_id
WHERE s.deleted_at IS NULL AND s.paid_amount > coalesce(r.total, 0)
  AND NOT EXISTS (SELECT 1 FROM ar_ap_transactions a WHERE a.factory_id = s.factory_id
      AND a.sales_order_id = s.id AND a.transaction_type = 'AR_PAYMENT' AND a.remark = 'B795_HISTORICAL_BACKFILL');

WITH received AS (
    SELECT factory_id, sales_order_id, sum(abs(amount)) AS total
    FROM ar_ap_transactions WHERE transaction_type = 'AR_PAYMENT' AND deleted_at IS NULL
    GROUP BY factory_id, sales_order_id
)
UPDATE sales_orders s
SET paid_amount = r.total,
    settlement_flag = s.total_amount IS NOT NULL AND r.total >=
        s.total_amount - coalesce(s.discount_amount, 0) + coalesce(s.tax_amount, 0)
FROM received r
WHERE s.factory_id = r.factory_id AND s.id = r.sales_order_id AND s.deleted_at IS NULL
  AND s.paid_amount IS DISTINCT FROM r.total;
