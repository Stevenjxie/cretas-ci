\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT format(
    'SELECT jsonb_build_object(''kind'', ''master'', ''table'', %L, ''id'', id, '
    '''name'', %I, ''code'', %s, ''active'', %s) FROM public.%I '
    'WHERE factory_id = ''LSMDEMO'' AND deleted_at IS NULL ORDER BY %I, id',
    table_name, name_column, code_sql, active_sql, table_name, name_column)
FROM (VALUES
    ('product_types','name','code','is_active'), ('raw_material_types','name','code','is_active'),
    ('work_processes','process_name','NULL','is_active'), ('customers','name','customer_code','is_active'),
    ('suppliers','name','NULL','is_active'), ('quality_check_items','item_name','NULL','NULL')
) AS m(table_name, name_column, code_sql, active_sql)
\gexec

SELECT format(
    'SELECT jsonb_build_object(''kind'', ''child_hits'', ''table'', %L, ''column'', %L, '
    '''rows'', count(*), ''distinct'', count(DISTINCT t.%I), '
    '''examples'', (array_agg(DISTINCT left(t.%I, 150)))[1:12]) '
    'FROM public.%I t JOIN public.%I p ON p.id = t.%I '
    'WHERE p.factory_id = ''LSMDEMO'' AND p.deleted_at IS NULL AND t.deleted_at IS NULL '
    'AND t.%I ~* %L HAVING count(*) > 0',
    child, col, col, col, child, parent, parent_key, col,
    '(演示[·・]|(^|[^a-zA-Z0-9])(qa|test|pilot|e2e)([^a-zA-Z0-9]|$)|测试)')
FROM (VALUES
    ('purchase_order_items', 'purchase_orders', 'purchase_order_id', 'material_name'),
    ('purchase_order_items', 'purchase_orders', 'purchase_order_id', 'remark'),
    ('purchase_receive_items', 'purchase_receive_records', 'receive_record_id', 'material_name'),
    ('purchase_receive_items', 'purchase_receive_records', 'receive_record_id', 'remark'),
    ('sales_order_items', 'sales_orders', 'sales_order_id', 'product_name'),
    ('sales_order_items', 'sales_orders', 'sales_order_id', 'remark'),
    ('recall_actions', 'recall_events', 'recall_event_id', 'execution_notes')
) AS m(child, parent, parent_key, col)
\gexec

SELECT jsonb_build_object('kind', 'trigger', 'table', c.relname, 'name', t.tgname,
    'definition', pg_get_triggerdef(t.oid))
FROM pg_trigger t
JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace
WHERE NOT t.tgisinternal AND t.tgenabled IN ('O','A') AND n.nspname = 'public'
  AND (t.tgtype & 16) > 0 AND c.relname ~ '^(accounting_|ar_ap_|cost_|customer|finished_goods_|inventory_|labels$|production_|purchase_|quality_|raw_material_|recall_|sales_|suppliers$|vouchers$|work_)'
ORDER BY c.relname, t.tgname;

SELECT format(
    'SELECT jsonb_build_object(''kind'', ''live_examples'', ''table'', %L, ''column'', %L, '
    '''value'', left(%I, 250), ''rows'', count(*)) FROM public.%I '
    'WHERE factory_id = ''LSMDEMO'' AND deleted_at IS NULL AND %I ~* %L '
    'GROUP BY %I ORDER BY count(*) DESC, left(%I, 250) LIMIT 25',
    tbl, col, col, tbl, col, '(演示[·・]|(^|[^a-zA-Z0-9])(qa|test|pilot|e2e)([^a-zA-Z0-9]|$)|测试)', col, col)
FROM (VALUES ('production_batches','product_name'), ('production_plans','notes'),
    ('production_plans','cancel_reason'), ('production_plans','source_customer_name'),
    ('ar_ap_transactions','counterparty_name'), ('inventory_ledger_snapshots','material_name'),
    ('cost_deviation_case_details','resolution_note'), ('cost_deviation_case_details','product_name'),
    ('recall_events','affected_product_category'), ('accounting_periods','reopen_reason'),
    ('quality_check_items','item_name')
) AS v(tbl, col)
\gexec
ROLLBACK;
