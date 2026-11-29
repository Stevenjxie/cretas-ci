BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SET LOCAL statement_timeout = '15s';

SELECT jsonb_build_object('kind', 'constraints', 'table', c.relname,
    'columns', (SELECT jsonb_object_agg(a.attname, a.atttypid::regtype::text) FROM pg_attribute a
                WHERE a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped),
    'constraints', (SELECT jsonb_agg(pg_get_constraintdef(x.oid)) FROM pg_constraint x WHERE x.conrelid = c.oid),
    'indexes', (SELECT jsonb_agg(pg_get_indexdef(x.indexrelid)) FROM pg_index x WHERE x.indrelid = c.oid),
    'triggers', (SELECT jsonb_agg(pg_get_triggerdef(x.oid)) FROM pg_trigger x
                 WHERE x.tgrelid = c.oid AND NOT x.tgisinternal AND x.tgenabled <> 'D'))
FROM pg_class c WHERE c.oid IN (
    'public.production_workflow_instances'::regclass, 'public.production_reports'::regclass,
    'public.process_sheet_rows'::regclass, 'public.process_param_deviation_case_details'::regclass,
    'public.factory_material_requisition_items'::regclass, 'public.sales_delivery_items'::regclass,
    'public.return_order_items'::regclass, 'public.sales_order_shortage_report'::regclass,
    'public.purchase_requisitions'::regclass, 'public.purchase_requisition_approval_records'::regclass,
    'public.approval_workflow_instances'::regclass, 'public.voucher_entries'::regclass
) ORDER BY c.relname;

SELECT jsonb_build_object('kind', 'process_key', 'marked_reports', count(*),
    'key_contains_exact_name', count(*) FILTER (
        WHERE split_part(t.custom_fields->>'processEntryStepKey', '|', 2) = t.custom_fields->>'processEntryProcessName'),
    'with_param_checks', count(*) FILTER (WHERE t.custom_fields ? 'paramChecks'))
FROM public.production_reports t WHERE t.factory_id = 'LSMDEMO'
  AND t.custom_fields->>'processEntryStepKey' LIKE '%演示·%';

SELECT jsonb_build_object('kind', 'deviation_keys', 'marked_step_keys', count(*),
    'stored_hashed_source_keys', count(*) FILTER (
        WHERE d.source_key ~ '^process-sheet:[0-9]+:[0-9a-f]{64}$'))
FROM public.process_param_deviation_case_details d WHERE d.factory_id = 'LSMDEMO'
  AND d.process_entry_step_key LIKE '%演示·%';

SELECT jsonb_build_object('kind', 'sample', 'id', b.id, 'plan_id', b.production_plan_id,
    'workflow_id', i.workflow_id, 'order_id', p.source_order_id)
FROM public.production_batches b
JOIN public.production_workflow_instances i ON i.production_batch_id = b.id AND i.factory_id = 'LSMDEMO'
JOIN public.production_plans p ON p.id = b.production_plan_id AND p.factory_id = 'LSMDEMO'
WHERE b.factory_id = 'LSMDEMO' AND b.deleted_at IS NULL
  AND i.nodes_json::text LIKE '%演示·%' AND EXISTS (
    SELECT FROM public.production_reports r WHERE r.factory_id = 'LSMDEMO' AND r.batch_id = b.id
      AND r.report_type = 'YIELD' AND r.deleted_at IS NULL)
ORDER BY (b.id = 15996) DESC, b.id DESC LIMIT 12;
ROLLBACK;
