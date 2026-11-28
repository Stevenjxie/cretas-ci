\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

SELECT format(
   'SELECT jsonb_build_object(''table'', %L, ''rows'', coalesce(jsonb_object_agg(tenant, amount), ''{}'')) '
   'FROM (SELECT coalesce(factory_id, ''<unowned>'') AS tenant, count(*) AS amount '
   'FROM public.%I GROUP BY 1) AS by_tenant', name, name)
FROM unnest(ARRAY[
    'users','time_clock_records','attendance_exceptions','attendance_shifts','employee_shift_assignments',
    'bom_labor_cost_configs','bom_overhead_cost_configs','recall_events','return_orders','disposal_records',
    'sales_orders','sales_delivery_records','ar_ap_transactions','vouchers','finished_goods_batches',
    'production_batches','production_plans','product_types','material_batches','purchase_orders','purchase_receive_records'
]) AS name
WHERE to_regclass('public.' || name) IS NOT NULL
\gexec

SELECT jsonb_build_object('table', 'recall_actions', 'rows', coalesce(jsonb_object_agg(tenant, amount), '{}'))
FROM (SELECT coalesce(e.factory_id, '<unowned>') AS tenant, count(*) AS amount
      FROM public.recall_actions a LEFT JOIN public.recall_events e ON e.id = a.recall_event_id GROUP BY 1) sub;
ROLLBACK;
