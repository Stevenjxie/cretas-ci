\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
    SELECT jsonb_build_object('kind', 'update_trigger', 'table', c.relname, 'trigger', t.tgname,
        'definition', pg_get_triggerdef(t.oid), 'function', pg_get_functiondef(t.tgfoid))
    FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace
    WHERE NOT t.tgisinternal AND t.tgenabled IN ('O','A') AND n.nspname = 'public'
      AND c.relname IN ('production_plans','production_batches','quality_inspections',
        'material_consumptions','material_batches','ar_ap_transactions','sales_delivery_records',
        'purchase_orders','sales_orders','production_settlements','finished_goods_batches')
      AND (t.tgtype & 16) > 0 ORDER BY c.relname, t.tgname;
\else
    SELECT current_database() = 'smartbi_prod_db' AS smartbi_db \gset
    \if :smartbi_db
        SELECT jsonb_build_object('kind','llm_usage','count',count(*),
            'first',min(ts),'last',max(ts), 'callers',array_agg(DISTINCT caller))
        FROM smart_bi_llm_usage WHERE factory_id = 'LSMDEMO' AND ts >= to_timestamp(:'started'::bigint);
    \else
        SELECT 1 / 0;
    \endif
\endif
ROLLBACK;
