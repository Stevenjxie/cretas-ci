\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif
SELECT jsonb_build_object(
    'notification_rows', (SELECT count(*) FROM public.notify_logs
        WHERE factory_id = 'LSMDEMO' AND sent_at >= to_timestamp(:'started'::bigint)),
    'new_audit_rows', count(*) FILTER (WHERE factory_id = 'LSMDEMO'),
    'task_actor_cross_tenant_audit_rows', count(*) FILTER (WHERE factory_id IS DISTINCT FROM 'LSMDEMO'))
FROM public.operation_logs
WHERE created_at >= to_timestamp(:'started'::bigint)
  AND user_id IN (:'admin'::bigint, :'finance'::bigint);
ROLLBACK;
