\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

CREATE TEMP TABLE p2r4_recall_date ON COMMIT DROP AS
SELECT e.id AS event_id, e.trigger_time, e.completed_at, e.created_at AS event_created,
       a.id AS action_id, a.executed_at, a.created_at AS action_created, d.signed_at AS source_time
FROM public.recall_events e
JOIN public.recall_actions a ON a.recall_event_id = e.id AND a.action_type = 'FREEZE_INVENTORY'
    AND a.target_entity_id::text = :'batch' AND a.deleted_at IS NULL
JOIN public.sales_delivery_records d ON d.factory_id = e.factory_id AND d.id = :'shipment'
    AND d.record_role = 'SHIPMENT' AND d.deleted_at IS NULL AND d.signed_at IS NOT NULL
JOIN public.return_orders r ON r.factory_id = e.factory_id AND r.id = :'return_id'
    AND r.source_order_id = d.sales_order_id AND r.status = 'COMPLETED'
    AND r.remark LIKE '%RECALL_EVENT_ID=' || e.id || ';SHIPMENT_ID=' || d.id || ';%'
WHERE e.factory_id = 'LSMDEMO' AND e.id = :'event'::bigint AND e.status = 'COMPLETED'
  AND e.triggered_by_user_id = :'actor'::bigint AND e.trigger_reason LIKE :'key' || ' %'
  AND e.deleted_at IS NULL AND e.created_at >= to_timestamp(:'started'::bigint)::timestamp
  AND e.completed_at > d.signed_at AND d.delivery_date = d.signed_at::date;

SELECT count(*) = 1 AND bool_and(
    (trigger_time = source_time AND executed_at = source_time)
    OR (trigger_time::date = event_created::date AND executed_at::date = action_created::date)
) AS scoped FROM p2r4_recall_date \gset
\if :scoped
\else
    SELECT 1 / 0;
\endif
SELECT jsonb_build_object('kind', 'before', 'values', to_jsonb(p)) FROM p2r4_recall_date p;

\if :apply
    UPDATE public.recall_events e SET trigger_time = p.source_time
    FROM p2r4_recall_date p WHERE e.factory_id = 'LSMDEMO' AND e.id = p.event_id
      AND e.trigger_time = p.trigger_time AND e.trigger_time <> p.source_time;
    UPDATE public.recall_actions a SET executed_at = p.source_time FROM p2r4_recall_date p
    JOIN public.recall_events e ON e.id = p.event_id AND e.factory_id = 'LSMDEMO'
    WHERE a.recall_event_id = e.id AND a.id = p.action_id
      AND a.executed_at = p.executed_at AND a.executed_at <> p.source_time;

    SELECT count(*) = 1 AND bool_and(e.trigger_time = p.source_time AND a.executed_at = p.source_time
           AND e.created_at = p.event_created AND a.created_at = p.action_created AND e.completed_at = p.completed_at)
        AS landed FROM p2r4_recall_date p JOIN public.recall_events e ON e.id = p.event_id
        AND e.factory_id = 'LSMDEMO' JOIN public.recall_actions a ON a.recall_event_id = e.id AND a.id = p.action_id \gset
    \if :landed
        SELECT jsonb_build_object('kind', 'after', 'event', e.id, 'event_date', e.trigger_time, 'closed', e.completed_at,
            'action', a.id, 'action_date', a.executed_at, 'created_unchanged', true)
        FROM p2r4_recall_date p JOIN public.recall_events e ON e.id = p.event_id AND e.factory_id = 'LSMDEMO'
        JOIN public.recall_actions a ON a.recall_event_id = e.id AND a.id = p.action_id;
        COMMIT;
    \else
        SELECT 1 / 0;
    \endif
\else
    ROLLBACK;
\endif
