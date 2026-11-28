\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif
SELECT jsonb_build_object('kind', 'columns', 'table', table_name, 'columns',
    jsonb_agg(column_name ORDER BY ordinal_position))
FROM information_schema.columns
WHERE table_schema = 'public' AND table_name IN (
    'customers', 'label_qc_tasks', 'label_qc_photos', 'labels', 'time_clock_records',
    'recall_events', 'recall_actions', 'finished_goods_batches', 'production_batches',
    'sales_orders', 'purchase_orders', 'product_types', 'raw_material_types', 'vouchers',
    'accounting_periods', 'users', 'batch_lineage', 'quality_inspections'
)
GROUP BY table_name ORDER BY table_name;

SELECT format(
    'SELECT jsonb_build_object(''kind'', ''text_hits'', ''table'', %L, ''column'', %L, '
    '''rows'', count(*), ''live'', count(*) FILTER (WHERE %4$s), ''distinct'', count(DISTINCT %1$I.%2$I), '
    '''examples'', (array_agg(DISTINCT left(%1$I.%2$I, 160)))[1:12]) FROM public.%1$I '
    'WHERE factory_id = ''LSMDEMO'' AND %2$I ~* %3$L HAVING count(*) > 0',
    c.table_name, c.column_name, '(演示[·・]|(^|[^a-zA-Z0-9])(qa|test|pilot|e2e)([^a-zA-Z0-9]|$)|测试)',
    CASE WHEN EXISTS (SELECT 1 FROM information_schema.columns d WHERE d.table_schema = c.table_schema
         AND d.table_name = c.table_name AND d.column_name = 'deleted_at')
         THEN 'deleted_at IS NULL' ELSE 'true' END)
FROM information_schema.columns c
WHERE c.table_schema = 'public'
  AND c.data_type IN ('character varying', 'character', 'text')
  AND c.table_name ~ '^(purchase_|sales_|production_|finished_goods_|raw_material_|material_|accounting_|vouchers$|voucher_|ar_ap_|recall_|inventory_|stock_|quality_|time_clock_|attendance_|label_qc_|labels$|customers$|suppliers$|product_types$|cost_|work_|equipment_|disposal_|return_|delivery_|settlement_|warehouse_)'
  AND c.column_name ~ '(^name$|_name$|^description$|^remarks?$|^notes?$|_remarks?$|_notes?$|^summary$|^reason$|_reason$|^title$|_number$|^comment$|^memo$|^region$|^affected_product_category$)'
  AND c.column_name !~ '(file|user|contact|employee|staff|operator|reviewer|approver|inspector|handler|assigned_to|created_by|updated_by)'
  AND EXISTS (SELECT 1 FROM information_schema.columns f WHERE f.table_schema = c.table_schema
      AND f.table_name = c.table_name AND f.column_name = 'factory_id')
ORDER BY c.table_name, c.ordinal_position
\gexec
ROLLBACK;
