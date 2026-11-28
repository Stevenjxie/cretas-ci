\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

SELECT set_config('demo_repair.plan', :'plan', true) AS plan_setting,
       set_config('demo_repair.batch', :'batch', true) AS batch_setting,
       set_config('demo_repair.row_key', :'row_key', true) AS row_key_setting,
       set_config('demo_repair.old_lot', :'old_lot', true) AS old_setting,
       set_config('demo_repair.new_lot', :'new_lot', true) AS new_setting,
       set_config('demo_repair.started', :'started', true) AS started_setting,
       set_config('demo_repair.consumption', :'consumption', true) AS consumption_setting \gset

DO $repair$
DECLARE
    tenant constant text := 'LSMDEMO';
    plan_key constant text := current_setting('demo_repair.plan');
    batch_key constant bigint := current_setting('demo_repair.batch')::bigint;
    row_key constant text := current_setting('demo_repair.row_key');
    previous_id constant text := current_setting('demo_repair.old_lot');
    replacement_id constant text := current_setting('demo_repair.new_lot');
    start_at constant timestamp := to_timestamp(current_setting('demo_repair.started')::bigint)::timestamp;
    old_use public.material_consumptions%ROWTYPE;
    new_use public.material_consumptions%ROWTYPE;
    old_lot public.material_batches%ROWTYPE;
    new_lot public.material_batches%ROWTYPE;
    sheet record;
    old_alloc record;
    new_alloc record;
    amount numeric;
    affected integer;
BEGIN
    IF current_database() <> 'cretas_prod_db' OR previous_id = replacement_id
        OR row_key !~ '^LSM-2026[0-9]{4}-[0-9]{2}-P6$' THEN
        RAISE EXCEPTION 'Out-of-scope report';
    END IF;

    -- Take the same admission and plan locks as product settlement before locking stock rows.
    PERFORM pg_advisory_xact_lock_shared(hashtextextended('fg-reservation:group', 0));
    PERFORM pg_advisory_xact_lock(hashtextextended('fg-reservation:factory:' || tenant, 0));
    PERFORM 1 FROM public.production_plans WHERE factory_id = tenant AND id = plan_key
        AND deleted_at IS NULL AND created_at >= start_at FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'Expected the new scoped production plan'; END IF;

    SELECT * INTO STRICT old_lot FROM public.material_batches WHERE factory_id = tenant AND id = previous_id
      AND deleted_at IS NULL FOR UPDATE;
    SELECT * INTO STRICT new_lot FROM public.material_batches WHERE factory_id = tenant AND id = replacement_id
      AND deleted_at IS NULL AND created_at >= start_at FOR UPDATE;
    SELECT * INTO STRICT sheet FROM public.process_sheet_rows WHERE factory_id = tenant AND plan_id = plan_key
      AND batch_id = batch_key AND client_row_id = row_key AND deleted_at IS NULL AND created_at >= start_at FOR UPDATE;
    SELECT * INTO STRICT old_use FROM public.material_consumptions WHERE factory_id = tenant AND batch_id = previous_id
      AND id = current_setting('demo_repair.consumption')::integer AND production_batch_id = batch_key
      AND production_plan_id = plan_key AND source_type = 'PACKAGING' AND created_at >= start_at
      AND interim_settled_at IS NULL AND deleted_at IS NULL FOR UPDATE;
    SELECT * INTO STRICT new_use FROM public.material_consumptions WHERE factory_id = tenant AND batch_id = replacement_id
      AND production_batch_id = batch_key AND production_plan_id = plan_key AND source_type = 'PACKAGING'
      AND created_at >= start_at AND interim_settled_at IS NULL AND deleted_at IS NULL FOR UPDATE;
    SELECT * INTO STRICT old_alloc FROM public.production_input_allocations WHERE factory_id = tenant
      AND process_sheet_row_id = sheet.id AND production_plan_id = plan_key AND material_batch_id = previous_id
      AND created_at >= start_at AND status = 'ALLOCATED' AND deleted_at IS NULL FOR UPDATE;
    SELECT * INTO STRICT new_alloc FROM public.production_input_allocations WHERE factory_id = tenant
      AND process_sheet_row_id = sheet.id AND production_plan_id = plan_key AND material_batch_id = replacement_id
      AND created_at >= start_at AND status = 'ALLOCATED' AND deleted_at IS NULL FOR UPDATE;

    amount := old_use.quantity + new_use.quantity;
    IF (old_lot.material_type_id, old_lot.quantity_unit, old_lot.unit_price, old_lot.warehouse_id, old_lot.ownership)
        IS DISTINCT FROM (new_lot.material_type_id, new_lot.quantity_unit, new_lot.unit_price, new_lot.warehouse_id, new_lot.ownership)
        OR old_use.material_type_id IS DISTINCT FROM new_lot.material_type_id
        OR new_use.material_type_id IS DISTINCT FROM new_lot.material_type_id
        OR old_use.unit_price IS DISTINCT FROM new_use.unit_price
        OR old_use.quantity IS DISTINCT FROM old_alloc.quantity
        OR new_use.quantity IS DISTINCT FROM new_alloc.quantity
        OR new_lot.receipt_quantity - new_lot.used_quantity - new_lot.reserved_quantity <> amount
        OR jsonb_array_length(sheet.row_payload->'rawMaterialInputs') <> 2
        OR NOT (sheet.row_payload->'rawMaterialInputs' @> jsonb_build_array(
           jsonb_build_object('materialBatchId', previous_id, 'sourceType', 'PACKAGING', 'quantity', old_use.quantity),
           jsonb_build_object('materialBatchId', replacement_id, 'sourceType', 'PACKAGING', 'quantity', new_use.quantity)))
        OR NOT EXISTS (SELECT 1 FROM public.factory_material_requisitions r
              JOIN public.factory_material_requisition_items i ON i.requisition_id = r.id AND i.deleted_at IS NULL
              WHERE r.factory_id = tenant AND r.production_plan_id = plan_key AND r.status = 'ISSUED'
                AND r.deleted_at IS NULL AND i.material_type_id = new_lot.material_type_id AND i.issued_qty = amount
                AND i.batch_numbers @> jsonb_build_array(jsonb_build_object('workshopBatchId', replacement_id)))
        OR EXISTS (SELECT 1 FROM public.production_settlements WHERE factory_id = tenant
                   AND production_plan_id = plan_key AND deleted_at IS NULL)
        OR EXISTS (SELECT 1 FROM public.production_input_allocations WHERE factory_id IS DISTINCT FROM tenant
                   AND process_sheet_row_id = sheet.id)
        OR EXISTS (SELECT 1 FROM public.material_consumptions WHERE factory_id IS DISTINCT FROM tenant
                   AND production_batch_id = batch_key)
        OR EXISTS (SELECT 1 FROM public.qc_sample_stock_movements WHERE consumption_id = old_use.id
                   AND deleted_at IS NULL) THEN
        RAISE EXCEPTION 'Report costs, pending quantities or ownership do not match';
    END IF;

    UPDATE public.material_consumptions SET batch_id = replacement_id WHERE factory_id = tenant
      AND id = old_use.id AND batch_id = previous_id AND interim_settled_at IS NULL AND created_at = old_use.created_at;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one pending consumption'; END IF;

    UPDATE public.production_input_allocations SET deleted_at = CURRENT_TIMESTAMP, version = version + 1
    WHERE factory_id = tenant AND id = old_alloc.id AND material_batch_id = previous_id
      AND version = old_alloc.version AND deleted_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one obsolete allocation'; END IF;

    UPDATE public.production_input_allocations SET quantity = amount, version = version + 1,
        allocation_order = least(new_alloc.allocation_order, old_alloc.allocation_order)
    WHERE factory_id = tenant AND id = new_alloc.id AND version = new_alloc.version AND deleted_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one replacement allocation'; END IF;

    UPDATE public.process_sheet_rows SET row_payload = jsonb_set(row_payload, '{rawMaterialInputs}',
        (SELECT jsonb_build_array(input || jsonb_build_object('quantity', amount))
           FROM jsonb_array_elements(sheet.row_payload->'rawMaterialInputs') input
          WHERE input->>'materialBatchId' = replacement_id), false)
    WHERE factory_id = tenant AND id = sheet.id AND row_payload IS NOT DISTINCT FROM sheet.row_payload;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one matching report payload'; END IF;

    UPDATE public.batch_lineage_edges SET source_id = replacement_id WHERE factory_id = tenant
      AND source_id = previous_id AND source_type = 'MATERIAL_BATCH'
      AND target_id = batch_key::text AND target_type = 'PRODUCTION_BATCH' AND edge_type = 'RAW_TO_PRODUCTION'
      AND meta->>'refKey' = 'consumption:' || old_use.id AND quantity_used = old_use.quantity
      AND created_at >= start_at AND deleted_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one matching direct lineage edge'; END IF;

    UPDATE public.lineage_edge_outbox SET source_id = replacement_id WHERE factory_id = tenant
      AND source_id = previous_id AND source_type = 'MATERIAL_BATCH'
      AND target_id = batch_key::text AND target_type = 'PRODUCTION_BATCH' AND edge_type = 'RAW_TO_PRODUCTION'
      AND ref_key = 'consumption:' || old_use.id AND quantity_used = old_use.quantity
      AND created_at >= start_at AND status = 'DONE';
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one matching completed outbox event'; END IF;

    IF NOT EXISTS (SELECT 1 FROM public.batch_lineage_closure WHERE factory_id = tenant
                   AND ancestor_id = replacement_id AND ancestor_type = 'MATERIAL_BATCH'
                   AND descendant_id = batch_key::text AND descendant_type = 'PRODUCTION_BATCH' AND depth = 1)
        OR EXISTS (SELECT 1 FROM public.batch_lineage_closure WHERE factory_id = tenant
                   AND ancestor_id = batch_key::text AND ancestor_type = 'PRODUCTION_BATCH' AND depth > 0)
        OR EXISTS (SELECT 1 FROM public.batch_lineage_edges e
                   LEFT JOIN public.batch_lineage_closure c ON c.factory_id = tenant
                     AND c.ancestor_type = e.target_type AND c.ancestor_id = e.target_id
                   WHERE e.factory_id = tenant AND e.source_type = 'MATERIAL_BATCH' AND e.source_id = previous_id
                     AND (e.target_id = batch_key::text OR c.descendant_id = batch_key::text)) THEN
        RAISE EXCEPTION 'No proof of an exclusive obsolete path for pending consumption';
    END IF;
    DELETE FROM public.batch_lineage_closure WHERE factory_id = tenant AND ancestor_id = previous_id
      AND ancestor_type = 'MATERIAL_BATCH' AND descendant_id = batch_key::text
      AND descendant_type = 'PRODUCTION_BATCH' AND depth = 1 AND created_at >= start_at;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected one obsolete direct closure'; END IF;

    IF (SELECT sum(quantity) FROM public.material_consumptions WHERE factory_id = tenant AND batch_id = replacement_id
        AND production_batch_id = batch_key AND source_type = 'PACKAGING' AND interim_settled_at IS NULL
        AND deleted_at IS NULL) IS DISTINCT FROM amount
        OR EXISTS (SELECT 1 FROM public.material_consumptions WHERE factory_id = tenant AND id = old_use.id
                   AND (created_at, unit_price, total_cost) IS DISTINCT FROM (old_use.created_at, old_use.unit_price, old_use.total_cost))
        OR EXISTS (SELECT 1 FROM public.process_sheet_rows WHERE factory_id = tenant AND id = sheet.id
                   AND (created_at IS DISTINCT FROM sheet.created_at OR position(previous_id in row_payload::text) > 0)) THEN
        RAISE EXCEPTION 'Adjusted pending consumption or report did not reconcile';
    END IF;
END;
$repair$;

SELECT jsonb_build_object('kind', 'pending_packaging_repair', 'consumption', :'consumption'::int,
                         'batch', :'batch'::bigint, 'old_lot', :'old_lot', 'new_lot', :'new_lot');
\if :commit_repair
    COMMIT;
\else
    ROLLBACK;
\endif
