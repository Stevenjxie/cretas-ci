\set ON_ERROR_STOP on
\if :{?commit_snapshot}
\else
\set commit_snapshot false
\endif
BEGIN ISOLATION LEVEL REPEATABLE READ;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '90s';
SET LOCAL idle_in_transaction_session_timeout = '30s';
SET LOCAL search_path = pg_catalog, pg_temp;

DO $capture$
BEGIN
    IF current_database() NOT IN ('cretas_prod_db', 'smartbi_prod_db') THEN
        RAISE EXCEPTION 'Unexpected database %', current_database();
    END IF;
    IF current_user <> 'postgres' OR inet_server_addr() IS NOT NULL
       OR EXISTS (SELECT 1 FROM pg_event_trigger WHERE evtenabled <> 'D')
       OR EXISTS (SELECT 1 FROM pg_default_acl
                  WHERE defaclrole = 'postgres'::regrole AND defaclnamespace = 0
                    AND defaclobjtype IN ('n', 'r')) THEN
        RAISE EXCEPTION 'Unexpected database role, connection, event trigger or backup ACL';
    END IF;
END
$capture$;

CREATE SCHEMA lsmdemo_rebuild_20261127;
REVOKE ALL ON SCHEMA lsmdemo_rebuild_20261127 FROM PUBLIC;

-- Explicit owning relations, in parent-first order. Other FK columns can
-- reference LSMDEMO without making the entire row belong to LSMDEMO.
CREATE TEMP TABLE ownership (
    ordinal integer GENERATED ALWAYS AS IDENTITY,
    child name PRIMARY KEY,
    parent name NOT NULL,
    child_key name NOT NULL
);
INSERT INTO ownership (child, parent, child_key) VALUES
    ('autonomous_tool_grant_runs', 'autonomous_tool_grants', 'grant_id'),
    ('batch_equipment_usage', 'production_batches', 'batch_id'),
    ('batch_work_sessions', 'production_batches', 'batch_id'),
    ('equipment_maintenance', 'factory_equipment', 'equipment_id'),
    ('factory_material_requisition_items', 'factory_material_requisitions', 'requisition_id'),
    ('factory_stocktake_items', 'factory_stocktakes', 'stocktake_id'),
    ('inquiry_quote_supplier_prices', 'inquiry_quotes', 'inquiry_quote_id'),
    ('line_schedules', 'scheduling_plans', 'plan_id'),
    ('worker_assignments', 'line_schedules', 'schedule_id'),
    ('material_batch_adjustments', 'material_batches', 'material_batch_id'),
    ('price_list_items', 'price_lists', 'price_list_id'),
    ('process_material_recipe_items', 'process_material_recipes', 'recipe_id'),
    ('product_work_process_assignees', 'product_work_processes', 'product_work_process_id'),
    ('production_plan_batch_usages', 'production_plans', 'production_plan_id'),
    ('purchase_order_items', 'purchase_orders', 'purchase_order_id'),
    ('purchase_receive_items', 'purchase_receive_records', 'receive_record_id'),
    ('recall_actions', 'recall_events', 'recall_event_id'),
    ('return_order_items', 'return_orders', 'return_order_id'),
    ('sales_delivery_items', 'sales_delivery_records', 'delivery_record_id'),
    ('sales_order_items', 'sales_orders', 'sales_order_id'),
    ('semi_finished_stocktake_items', 'semi_finished_stocktakes', 'stocktake_id'),
    ('smart_bi_field_definition', 'smart_bi_datasource', 'datasource_id'),
    ('voucher_entries', 'vouchers', 'voucher_id'),
    ('smart_bi_pg_field_definitions', 'smart_bi_pg_excel_uploads', 'upload_id');

CREATE TABLE lsmdemo_rebuild_20261127._snapshot_manifest (
    source_table name PRIMARY KEY,
    ownership_rule text NOT NULL,
    rows bigint NOT NULL
);

DO $capture$
DECLARE
    t record;
    copied bigint;
    crosses boolean;
    backup_schema constant name := 'lsmdemo_rebuild_20261127';
    tenant constant text := 'LSMDEMO';
BEGIN
    -- public is the application schema in both databases. Prior backup schemas
    -- and their snapshots are deliberately outside this source set.
    FOR t IN
        SELECT c.relname AS table_name, CASE
            WHEN exists (SELECT 1 FROM pg_attribute a WHERE a.attrelid = c.oid
                         AND a.attname = 'factory_id' AND NOT a.attisdropped) THEN 'factory_id'
            WHEN c.relname = 'factories' AND current_database() = 'cretas_prod_db' THEN 'id'
            WHEN c.relname IN ('intent_preview_tokens', 'tool_execution_audit_events',
                               'tool_execution_idempotency') THEN 'tenant_id'
        END AS scope_column
        FROM pg_class c
        WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p')
          AND NOT c.relispartition
        ORDER BY c.relname
    LOOP
        CONTINUE WHEN t.scope_column IS NULL;
        EXECUTE format('CREATE TABLE %I.%I AS SELECT s.* FROM public.%I s WHERE s.%I = %L',
                       backup_schema, t.table_name, t.table_name, t.scope_column, tenant);
        GET DIAGNOSTICS copied = ROW_COUNT;
        INSERT INTO lsmdemo_rebuild_20261127._snapshot_manifest
        VALUES (t.table_name, t.scope_column || '=' || tenant, copied);
    END LOOP;

    IF current_database() = 'cretas_prod_db' THEN
        IF EXISTS (SELECT 1 FROM public.internal_transfers
                   WHERE (source_factory_id = tenant OR target_factory_id = tenant)
                     AND (source_factory_id IS DISTINCT FROM tenant OR target_factory_id IS DISTINCT FROM tenant)) THEN
            RAISE EXCEPTION 'Cross-tenant internal transfer references LSMDEMO';
        END IF;
        CREATE TABLE lsmdemo_rebuild_20261127.internal_transfers AS
            SELECT * FROM public.internal_transfers
            WHERE source_factory_id = 'LSMDEMO' AND target_factory_id = 'LSMDEMO';
        GET DIAGNOSTICS copied = ROW_COUNT;
        INSERT INTO lsmdemo_rebuild_20261127._snapshot_manifest
        VALUES ('internal_transfers', 'both transfer endpoints=LSMDEMO', copied);
        INSERT INTO ownership (child, parent, child_key)
        VALUES ('internal_transfer_items', 'internal_transfers', 'transfer_id');
    END IF;

    FOR t IN SELECT * FROM ownership ORDER BY ordinal LOOP
        CONTINUE WHEN to_regclass(format('public.%I', t.child)) IS NULL;
        CONTINUE WHEN EXISTS (SELECT 1 FROM lsmdemo_rebuild_20261127._snapshot_manifest WHERE source_table = t.child);
        IF NOT EXISTS (SELECT 1 FROM lsmdemo_rebuild_20261127._snapshot_manifest WHERE source_table = t.parent) THEN
            RAISE EXCEPTION 'Missing owning snapshot for %', t.child;
        END IF;
        EXECUTE format(
            'CREATE TABLE %I.%I AS SELECT s.* FROM public.%I s WHERE EXISTS
             (SELECT 1 FROM %I.%I p WHERE p.id = s.%I)',
            backup_schema, t.child, t.child, backup_schema, t.parent, t.child_key);
        GET DIAGNOSTICS copied = ROW_COUNT;
        INSERT INTO lsmdemo_rebuild_20261127._snapshot_manifest
        VALUES (t.child, 'parent=' || t.parent || ':' || t.child_key, copied);
    END LOOP;

    -- Only probe references originating in captured tenant rows. Foreign
    -- contents are never copied. Shared NULL-scoped reference rows are exempt.
    FOR t IN
        SELECT ch.relname AS child, p.relname AS parent, fk.conname,
               CASE WHEN p.relname = 'factories' THEN 'id'
                    WHEN p.relname IN ('intent_preview_tokens', 'tool_execution_audit_events',
                                       'tool_execution_idempotency') THEN 'tenant_id'
                    ELSE 'factory_id' END AS scope_column,
               (
                   SELECT string_agg(format('p.%I = s.%I', pa.attname, ca.attname), ' AND ' ORDER BY k.i)
                   FROM unnest(fk.conkey, fk.confkey) WITH ORDINALITY k(ck, pk, i)
                   JOIN pg_attribute ca ON ca.attrelid = fk.conrelid AND ca.attnum = k.ck
                   JOIN pg_attribute pa ON pa.attrelid = fk.confrelid AND pa.attnum = k.pk
               ) AS predicate
        FROM pg_constraint fk
        JOIN pg_class ch ON ch.oid = fk.conrelid
        JOIN pg_class p ON p.oid = fk.confrelid
        JOIN lsmdemo_rebuild_20261127._snapshot_manifest m ON m.source_table = ch.relname AND m.rows > 0
        WHERE fk.contype = 'f' AND ch.relnamespace = 'public'::regnamespace
          AND p.relnamespace = 'public'::regnamespace
          AND (p.relname IN ('factories', 'intent_preview_tokens', 'tool_execution_audit_events',
                             'tool_execution_idempotency') OR EXISTS (
               SELECT 1 FROM pg_attribute a WHERE a.attrelid = p.oid
                 AND a.attname = 'factory_id' AND NOT a.attisdropped
          ))
        ORDER BY ch.relname, fk.conname
    LOOP
        EXECUTE format(
            'SELECT EXISTS (SELECT 1 FROM %I.%I s JOIN public.%I p ON %s WHERE p.%I <> %L)',
            backup_schema, t.child, t.parent, t.predicate, t.scope_column, tenant
        ) INTO crosses;
        IF crosses THEN
            RAISE EXCEPTION 'Cross-tenant reference: %.% -> %', t.child, t.conname, t.parent;
        END IF;
    END LOOP;

    FOR t IN
        SELECT ch.relname AS child, p.relname AS parent, fk.conname,
               (
                   SELECT string_agg(format('p.%I = s.%I', pa.attname, ca.attname), ' AND ' ORDER BY k.i)
                   FROM unnest(fk.conkey, fk.confkey) WITH ORDINALITY k(ck, pk, i)
                   JOIN pg_attribute ca ON ca.attrelid = fk.conrelid AND ca.attnum = k.ck
                   JOIN pg_attribute pa ON pa.attrelid = fk.confrelid AND pa.attnum = k.pk
               ) AS predicate
        FROM pg_constraint fk
        JOIN pg_class ch ON ch.oid = fk.conrelid
        JOIN pg_class p ON p.oid = fk.confrelid
        JOIN lsmdemo_rebuild_20261127._snapshot_manifest m ON m.source_table = p.relname AND m.rows > 0
        WHERE fk.contype = 'f' AND ch.relnamespace = 'public'::regnamespace
          AND p.relnamespace = 'public'::regnamespace
          AND EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = ch.oid
                      AND a.attname = 'factory_id' AND NOT a.attisdropped)
          -- Without a leading FK index, a reverse probe can scan an entire
          -- unrelated production table. Cover those edges in offline recovery.
          AND EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = ch.oid AND i.indisvalid
                      AND i.indpred IS NULL AND i.indkey[0] = fk.conkey[1])
        ORDER BY ch.relname, fk.conname
    LOOP
        EXECUTE format(
            'SELECT EXISTS (SELECT 1 FROM %I.%I p JOIN public.%I s ON %s WHERE s.factory_id <> %L)',
            backup_schema, t.parent, t.child, t.predicate, tenant
        ) INTO crosses;
        IF crosses THEN
            RAISE EXCEPTION 'Inbound cross-tenant reference: %.% -> %', t.child, t.conname, t.parent;
        END IF;
    END LOOP;

    -- Operational links without a SQL FK. Declared shared references with no
    -- factory_id are outside this check, as are actor IDs of unknown type.
    FOR t IN SELECT * FROM (VALUES
        ('production_batches', 'production_plan_id', 'production_plans'),
        ('production_batches', 'selected_workflow_revision_id', 'product_process_workflow_revisions'),
        ('production_reports', 'batch_id', 'production_batches'),
        ('production_reports', 'work_process_task_id', 'work_process_tasks'),
        ('production_reports', 'reversal_of_id', 'production_reports'),
        ('production_settlements', 'finished_goods_batch_id', 'finished_goods_batches'),
        ('work_process_tasks', 'production_batch_id', 'production_batches'),
        ('quality_inspections', 'production_batch_id', 'production_batches'),
        ('quality_inspections', 'material_batch_id', 'material_batches'),
        ('sales_delivery_records', 'parent_delivery_id', 'sales_delivery_records'),
        ('ar_ap_transactions', 'sales_order_id', 'sales_orders'),
        ('ar_ap_transactions', 'purchase_order_id', 'purchase_orders'),
        ('labels', 'production_batch_id', 'production_batches')
    ) AS links(child, child_key, parent)
    WHERE current_database() = 'cretas_prod_db'
    LOOP
        EXECUTE format(
            'SELECT EXISTS (SELECT 1 FROM %I.%I s JOIN public.%I p
                            ON p.id::text = s.%I::text WHERE p.factory_id <> %L)',
            backup_schema, t.child, t.parent, t.child_key, tenant
        ) INTO crosses;
        IF crosses THEN
            RAISE EXCEPTION 'Cross-tenant logical reference: %.% -> %', t.child, t.child_key, t.parent;
        END IF;
    END LOOP;

    IF NOT EXISTS (SELECT 1 FROM lsmdemo_rebuild_20261127._snapshot_manifest WHERE rows > 0)
        OR (current_database() = 'cretas_prod_db' AND NOT EXISTS (
            SELECT 1 FROM lsmdemo_rebuild_20261127._snapshot_manifest
            WHERE source_table = 'factories' AND rows = 1
        )) THEN
        RAISE EXCEPTION 'Missing LSMDEMO positive control';
    END IF;
END
$capture$;

COPY (SELECT * FROM lsmdemo_rebuild_20261127._snapshot_manifest ORDER BY source_table)
    TO STDOUT WITH (FORMAT CSV, HEADER);
\if :commit_snapshot
COMMIT;
\else
ROLLBACK;
\endif
