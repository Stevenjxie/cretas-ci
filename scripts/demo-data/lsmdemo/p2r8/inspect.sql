BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '10s';

SELECT jsonb_build_object('kind', 'template', 'id', w.id, 'product_type_id', w.product_type_id,
    'status', w.status, 'definition_version', w.definition_version, 'lock_version', w.lock_version,
    'node_count', jsonb_array_length(w.nodes_json), 'deleted', w.deleted_at IS NOT NULL,
    'revision_ids', (SELECT jsonb_agg(r.id ORDER BY r.id) FROM public.product_process_workflow_revisions r
                     WHERE r.factory_id = 'LSMDEMO' AND r.workflow_id = w.id),
    'activated', EXISTS (SELECT FROM public.product_process_workflow_activations a
                         WHERE a.factory_id = 'LSMDEMO' AND a.active_workflow_id = w.id),
    'pinned_instances', (SELECT count(*) FROM public.production_workflow_instances i
                         WHERE i.factory_id = 'LSMDEMO' AND i.workflow_id = w.id))
FROM public.product_process_workflows w
WHERE w.factory_id = 'LSMDEMO' AND w.nodes_json::text LIKE '%演示·%' ORDER BY w.id;

SELECT jsonb_build_object('kind', 'revision', 'id', r.id, 'workflow_id', r.workflow_id,
    'status', r.status, 'node_count', jsonb_array_length(r.nodes_json), 'deleted', r.deleted_at IS NOT NULL,
    'bom_pins', (SELECT count(*) FROM public.bom_recipes b WHERE b.factory_id = 'LSMDEMO'
                 AND b.workflow_revision_id = r.id),
    'owner_matches', w.factory_id = 'LSMDEMO' AND w.product_type_id = r.product_type_id)
FROM public.product_process_workflow_revisions r
LEFT JOIN public.product_process_workflows w ON w.id = r.workflow_id
WHERE r.factory_id = 'LSMDEMO' AND r.nodes_json::text LIKE '%演示·%' ORDER BY r.id;

SELECT jsonb_build_object('kind', 'runtime_fields', 'path', j.key, 'node_kind', n.node->>'kind',
    'matches', count(*), 'distinct_values', count(DISTINCT j.value), 'rows', count(DISTINCT t.id),
    'same_tenant_batch', count(DISTINCT t.id) FILTER (WHERE b.factory_id = 'LSMDEMO'))
FROM public.production_workflow_instances t
LEFT JOIN public.production_batches b ON b.id = t.production_batch_id AND b.factory_id = 'LSMDEMO'
CROSS JOIN LATERAL jsonb_array_elements(t.nodes_json) n(node)
CROSS JOIN LATERAL jsonb_each(n.node->'data') j(key, value)
WHERE t.factory_id = 'LSMDEMO' AND t.nodes_json::text LIKE '%演示·%' AND j.value::text LIKE '%演示·%'
GROUP BY j.key, n.node->>'kind' ORDER BY j.key, n.node->>'kind';

SELECT jsonb_build_object('kind', 'bom_pin', 'id', t.id, 'revision_id', t.workflow_revision_id,
    'matches_revision_nodes', t.workflow_nodes_snapshot_json = r.nodes_json)
FROM public.bom_recipes t
LEFT JOIN public.product_process_workflow_revisions r
    ON r.id = t.workflow_revision_id AND r.factory_id = 'LSMDEMO'
WHERE t.factory_id = 'LSMDEMO' AND t.workflow_nodes_snapshot_json::text LIKE '%演示·%'
ORDER BY t.id;

SELECT jsonb_build_object('kind', 'report_fields', 'path', j.key, 'rows', count(*))
FROM public.production_reports t CROSS JOIN LATERAL jsonb_each(t.custom_fields) j(key, value)
WHERE t.factory_id = 'LSMDEMO' AND t.custom_fields::text LIKE '%演示·%' AND j.value::text LIKE '%演示·%'
GROUP BY j.key ORDER BY j.key;

SELECT jsonb_build_object('kind', 'report_yield_identity', 'rows', count(*),
    'fallback_process_name_as_identity', count(*) FILTER (WHERE wp.id IS NULL))
FROM public.production_reports t
LEFT JOIN public.work_process_tasks task ON task.id = t.work_process_task_id
    AND task.factory_id = 'LSMDEMO' AND task.deleted_at IS NULL
LEFT JOIN public.work_processes wp ON wp.id = task.work_process_id
    AND wp.factory_id = 'LSMDEMO' AND wp.deleted_at IS NULL
WHERE t.factory_id = 'LSMDEMO' AND t.report_type = 'YIELD' AND t.deleted_at IS NULL
    AND t.custom_fields->>'processEntryProcessName' LIKE '%演示·%';

SELECT jsonb_build_object('kind', 'row_fields', 'path', j.key, 'rows', count(*),
    'same_tenant_plan', count(*) FILTER (WHERE p.factory_id = 'LSMDEMO'))
FROM public.process_sheet_rows t CROSS JOIN LATERAL jsonb_each(t.row_payload) j(key, value)
LEFT JOIN public.production_plans p ON p.id = t.plan_id AND p.factory_id = 'LSMDEMO'
WHERE t.factory_id = 'LSMDEMO' AND t.row_payload::text LIKE '%演示·%' AND j.value::text LIKE '%演示·%'
GROUP BY j.key ORDER BY j.key;
ROLLBACK;
