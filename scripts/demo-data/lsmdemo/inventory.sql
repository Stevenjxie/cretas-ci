\set ON_ERROR_STOP on
BEGIN READ ONLY;
SET LOCAL statement_timeout = '90s';
SET LOCAL lock_timeout = '2s';
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL timezone = 'Asia/Shanghai';
\pset footer off
\pset format csv

-- Only aggregate table data. In particular, never print names or notes as evidence.
WITH preferences(table_name, date_column) AS (VALUES
    ('production_batches', 'start_time'), ('production_plans', 'planned_date'),
    ('production_reports', 'report_date'), ('production_settlements', 'settled_at'),
    ('work_process_tasks', 'actual_start_at'), ('material_batches', 'inbound_date'),
    ('finished_goods_batches', 'production_date'), ('purchase_orders', 'order_date'),
    ('purchase_receive_records', 'receive_date'), ('quality_inspections', 'inspection_date'),
    ('sales_orders', 'order_date'), ('sales_delivery_records', 'delivery_date'),
    ('shipment_records', 'shipment_date'), ('vouchers', 'voucher_date'),
    ('ar_ap_transactions', 'transaction_date'), ('recall_events', 'trigger_time'),
    ('time_clock_records', 'clock_date'), ('attendance_exceptions', 'work_date'),
    ('cold_chain_temp_readings', 'recorded_at'), ('cold_chain_alerts', 'alert_time'),
    ('equipment_alerts', 'triggered_at'), ('labels', 'last_printed_at'),
    ('fact_production_batch', 'stat_date'), ('fact_production_report', 'report_date'),
    ('agg_factory_batch_daily', 'stat_date')
), scope AS (
    SELECT m.source_table, m.ownership_rule, m.rows,
           coalesce(explicit_date.attname, fallback_date.attname) AS date_column,
           CASE WHEN del.attname IS NULL THEN '0::bigint' ELSE
             'count(*) FILTER (WHERE deleted_at IS NOT NULL)' END AS deleted,
           CASE WHEN del.attname IS NULL THEN 'true' ELSE 'deleted_at IS NULL' END AS live,
           coalesce(names.predicate, 'false') AS naming
    FROM lsmdemo_rebuild_20261127._snapshot_manifest m
    JOIN pg_class c ON c.relname = m.source_table
                   AND c.relnamespace = 'lsmdemo_rebuild_20261127'::regnamespace
    LEFT JOIN preferences p ON p.table_name = m.source_table
    LEFT JOIN pg_attribute explicit_date ON explicit_date.attrelid = c.oid
         AND explicit_date.attname = p.date_column AND NOT explicit_date.attisdropped
    LEFT JOIN LATERAL (
        SELECT a.attname
        FROM pg_attribute a JOIN pg_type typ ON typ.oid = a.atttypid
        WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
          AND typ.typname IN ('date', 'timestamp', 'timestamptz')
        ORDER BY CASE a.attname WHEN 'created_at' THEN 0 WHEN 'updated_at' THEN 2 ELSE 1 END, a.attnum
        LIMIT 1
    ) fallback_date ON true
    LEFT JOIN pg_attribute del ON del.attrelid = c.oid AND del.attname = 'deleted_at' AND NOT del.attisdropped
    LEFT JOIN LATERAL (
        SELECT string_agg(format('coalesce(%I::text, '''') ~* %L', a.attname,
                          '测试|演示|(^|[^a-z])(qa|test|demo|e2e|uat)([^a-z]|$)'),
                          ' OR ' ORDER BY a.attnum) AS predicate
        FROM pg_attribute a
        WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
          AND a.attname ~ '(^|_)(name|title|number|code)$'
          AND a.atttypid IN ('text'::regtype, 'varchar'::regtype, 'bpchar'::regtype)
          AND a.attname NOT IN ('username', 'factory_name', 'factory_code', 'factory_id')
          AND c.relname <> 'factories'
    ) names ON true
)
SELECT string_agg(format(
    'SELECT %L AS source_table, %L AS ownership_rule, count(*) AS rows, %s AS soft_deleted,
            %L AS date_column, %s AS first_date, %s AS last_date,
            count(*) FILTER (WHERE %s) AS test_named,
            %s AS first_live_date, %s AS last_live_date,
            count(*) FILTER (WHERE (%s) AND %s) AS live_test_named
     FROM lsmdemo_rebuild_20261127.%I',
    source_table, ownership_rule, deleted, date_column,
    CASE WHEN date_column IS NULL THEN 'NULL::text' ELSE format('min(%I)::text', date_column) END,
    CASE WHEN date_column IS NULL THEN 'NULL::text' ELSE format('max(%I)::text', date_column) END,
    naming,
    CASE WHEN date_column IS NULL THEN 'NULL::text' ELSE format('(min(%I) FILTER (WHERE %s))::text', date_column, live) END,
    CASE WHEN date_column IS NULL THEN 'NULL::text' ELSE format('(max(%I) FILTER (WHERE %s))::text', date_column, live) END,
    naming, live, source_table), ' UNION ALL ' ORDER BY source_table)
    || ' ORDER BY source_table'
FROM scope
\gexec
ROLLBACK;
