\set ON_ERROR_STOP on
\set QUIET on
\pset format unaligned
\pset tuples_only on

BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL search_path = pg_catalog, public;
SET LOCAL statement_timeout = '15s';
SET LOCAL TIME ZONE 'Asia/Shanghai';

DO $$
BEGIN
    IF current_database() <> 'cretas_prod_db' THEN
        RAISE EXCEPTION 'This check requires cretas_prod_db';
    END IF;
END
$$;

WITH sent AS (
    SELECT id, sales_order_id, delivery_date, total_amount,
           count(*) OVER (PARTITION BY sales_order_id) AS shipments_per_order
    FROM public.sales_delivery_records
    WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND record_role = 'SHIPMENT'
      AND status IN ('SHIPPED', 'DELIVERED', 'SIGNED')
), legacy_ar AS (
    SELECT sales_order_id, transaction_date, amount,
           count(*) OVER (PARTITION BY sales_order_id) AS invoices_per_order
    FROM public.ar_ap_transactions
    WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL AND transaction_type = 'AR_INVOICE'
      AND source_type IS NULL AND source_id IS NULL AND sales_order_id IS NOT NULL
), month_mismatches AS (
    SELECT s.delivery_date, s.total_amount, a.transaction_date, a.amount
    FROM sent s
    JOIN legacy_ar a ON a.sales_order_id = s.sales_order_id
    WHERE s.shipments_per_order = 1 AND a.invoices_per_order = 1
      AND s.delivery_date >= DATE '2026-06-01' AND s.delivery_date < DATE '2026-12-01'
      AND date_trunc('month', a.transaction_date) <> date_trunc('month', s.delivery_date)
)
SELECT jsonb_build_object('kind', 'legacy_ar_month_mismatch',
    'shipment_month', to_char(delivery_date, 'YYYY-MM'),
    'ar_month', to_char(transaction_date, 'YYYY-MM'),
    'matched_orders', count(*), 'shipment_amount', sum(total_amount), 'ar_amount', sum(amount),
    'equal_amount_orders', count(*) FILTER (WHERE total_amount = amount))
FROM month_mismatches
GROUP BY to_char(delivery_date, 'YYYY-MM'), to_char(transaction_date, 'YYYY-MM')
ORDER BY to_char(delivery_date, 'YYYY-MM'), to_char(transaction_date, 'YYYY-MM');

SELECT jsonb_build_object('kind', 'cold_chain_reading_baseline', 'reading_count', count(*),
    'equipment_count', count(DISTINCT r.equipment_id),
    'first_date', min(r.recorded_at)::date, 'last_date', max(r.recorded_at)::date)
FROM public.cold_chain_temp_readings r
JOIN public.cold_chain_equipment e ON e.id = r.equipment_id AND e.factory_id = 'LSMDEMO'
WHERE r.factory_id = 'LSMDEMO' AND r.deleted_at IS NULL AND e.deleted_at IS NULL;

SELECT jsonb_build_object('kind', 'cold_chain_alert_baseline', 'alert_count', count(*),
    'first_date', min(a.alert_time)::date, 'last_date', max(a.alert_time)::date,
    'open', count(*) FILTER (WHERE a.status = 'OPEN'),
    'acknowledged', count(*) FILTER (WHERE a.status = 'ACKNOWLEDGED'),
    'resolved', count(*) FILTER (WHERE a.status = 'RESOLVED'))
FROM public.cold_chain_alerts a
JOIN public.cold_chain_equipment e ON e.id = a.equipment_id AND e.factory_id = 'LSMDEMO'
WHERE a.factory_id = 'LSMDEMO' AND a.deleted_at IS NULL AND e.deleted_at IS NULL;

ROLLBACK;
