\set ON_ERROR_STOP on
\if :{?commit_repair}
\else
    \set commit_repair false
\endif

BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

DO $repair$
<<exact_repair>>
DECLARE
    tenant constant text := 'LSMDEMO';
    previous_id constant text := 'cf07fb47-8c16-4265-97e5-cea61454ca68';
    replacement_id constant text := 'ec105932-d9d7-4387-a1e3-e9f1bc6ccf47';
    material_id constant text := '2d51fe0e-8daf-40e2-a7e2-3fc6041908b5';
    plan_id constant text := '3e67110d-58d2-4802-a546-5fc9ba65aee6';
    finished_id constant text := '58e57a01-f989-42eb-8568-89c1dc4d9a0c';
    shipment_id constant text := 'f80938ea-5561-4931-ada8-c4c6681f1c41';
    amount constant numeric := 0.814;
    before_old public.material_batches%ROWTYPE;
    before_new public.material_batches%ROWTYPE;
    after_old public.material_batches%ROWTYPE;
    after_new public.material_batches%ROWTYPE;
    before_use public.material_consumptions%ROWTYPE;
    after_use public.material_consumptions%ROWTYPE;
    baseline record;
    affected integer;
BEGIN
    IF current_database() <> 'cretas_prod_db' THEN
        RAISE EXCEPTION 'Unexpected database';
    END IF;

    SELECT * INTO STRICT baseline FROM lsmdemo_rebuild_20261127.material_batches
    WHERE factory_id = tenant AND id = previous_id AND deleted_at IS NULL;
    SELECT * INTO STRICT before_old FROM public.material_batches
    WHERE factory_id = tenant AND id = previous_id AND material_type_id = material_id AND deleted_at IS NULL FOR UPDATE;
    SELECT * INTO STRICT before_new FROM public.material_batches
    WHERE factory_id = tenant AND id = replacement_id AND material_type_id = material_id AND deleted_at IS NULL FOR UPDATE;
    SELECT * INTO STRICT before_use FROM public.material_consumptions
    WHERE factory_id = tenant AND id = 5337 AND deleted_at IS NULL FOR UPDATE;

    IF (baseline.receipt_quantity, baseline.used_quantity, baseline.reserved_quantity, baseline.status::text)
            IS DISTINCT FROM (1.000::numeric, 0.186::numeric, 0.000::numeric, 'AVAILABLE'::text)
        OR (before_old.receipt_quantity, before_old.used_quantity, before_old.reserved_quantity, before_old.status::text,
            before_old.inbound_date, before_old.version) IS DISTINCT FROM
            (1.000::numeric, 1.000::numeric, 0.000::numeric, 'USED_UP'::text, DATE '2026-11-05', 2::bigint)
        OR (before_new.receipt_quantity, before_new.used_quantity, before_new.reserved_quantity, before_new.status::text,
            before_new.inbound_date, before_new.version) IS DISTINCT FROM
            (93.000::numeric, 92.186::numeric, 0.000::numeric, 'AVAILABLE'::text, DATE '2026-06-02', 1::bigint)
        OR before_old.warehouse_id IS DISTINCT FROM before_new.warehouse_id
        OR before_old.ownership IS DISTINCT FROM before_new.ownership
        OR before_old.quantity_unit IS DISTINCT FROM before_new.quantity_unit
        OR before_old.unit_price IS DISTINCT FROM before_new.unit_price
        OR (before_use.batch_id, before_use.production_plan_id, before_use.production_batch_id,
            before_use.material_type_id, before_use.source_type, before_use.quantity, before_use.unit_price,
            before_use.consumed_at, before_use.consumption_time) IS DISTINCT FROM
            (previous_id, plan_id, 11998::bigint, material_id, 'PACKAGING'::text, amount, before_old.unit_price,
             TIMESTAMP '2026-06-02 09:43', TIMESTAMP '2026-06-02 09:43')
        OR before_use.interim_settled_at IS NULL THEN
        RAISE EXCEPTION 'Authorized before-state mismatch';
    END IF;

    IF EXISTS (SELECT 1 FROM public.material_consumptions WHERE factory_id IS DISTINCT FROM tenant
               AND batch_id IN (previous_id, replacement_id))
        OR EXISTS (SELECT 1 FROM public.batch_lineage_edges WHERE factory_id IS DISTINCT FROM tenant
                   AND (source_id IN (previous_id, replacement_id) OR target_id IN (previous_id, replacement_id)))
        OR EXISTS (SELECT 1 FROM public.batch_lineage_closure WHERE factory_id IS DISTINCT FROM tenant
                   AND (ancestor_id IN (previous_id, replacement_id) OR descendant_id IN (previous_id, replacement_id)))
        OR EXISTS (SELECT 1 FROM public.lineage_edge_outbox WHERE factory_id IS DISTINCT FROM tenant
                   AND (source_id IN (previous_id, replacement_id) OR target_id IN (previous_id, replacement_id)))
        OR EXISTS (SELECT 1 FROM public.production_input_allocations WHERE factory_id IS DISTINCT FROM tenant
                   AND (process_sheet_row_id = 2095 OR material_batch_id IN (previous_id, replacement_id)))
        OR EXISTS (SELECT 1 FROM public.qc_sample_stock_movements WHERE deleted_at IS NULL
                   AND (consumption_id = 5337 OR stock_id IN (previous_id, replacement_id)))
        OR EXISTS (SELECT 1 FROM public.warehouse_transfer_movements WHERE deleted_at IS NULL
                   AND (source_batch_id IN (previous_id, replacement_id) OR target_batch_id IN (previous_id, replacement_id))) THEN
        RAISE EXCEPTION 'Unexpected related movement or tenant reference';
    END IF;

    IF NOT EXISTS (SELECT 1 FROM public.production_batches WHERE factory_id = tenant
                   AND id = 11998 AND production_plan_id = plan_id AND deleted_at IS NULL)
        OR NOT EXISTS (SELECT 1 FROM public.finished_goods_batches WHERE factory_id = tenant
                       AND id = finished_id AND production_plan_id = plan_id AND deleted_at IS NULL)
        OR NOT EXISTS (SELECT 1 FROM public.sales_delivery_records WHERE factory_id = tenant
                       AND id = shipment_id AND deleted_at IS NULL)
        OR NOT EXISTS (SELECT 1 FROM public.factory_material_requisitions h
                       JOIN public.factory_material_requisition_items i ON i.requisition_id = h.id
                       WHERE h.factory_id = tenant AND h.production_plan_id = plan_id AND h.deleted_at IS NULL
                         AND i.id = '524ffbef-3275-4f0c-bad2-2f35b7198bf2' AND i.deleted_at IS NULL
                         AND i.material_type_id = material_id AND i.issued_qty = 93
                         AND i.batch_numbers @> jsonb_build_array(jsonb_build_object('workshopBatchId', replacement_id)))
        OR (SELECT count(*) FROM public.material_consumptions WHERE factory_id = tenant AND deleted_at IS NULL
            AND batch_id IN (previous_id, replacement_id)) <> 2
        OR NOT EXISTS (SELECT 1 FROM public.material_consumptions WHERE factory_id = tenant AND id = 5338
                       AND batch_id = replacement_id AND production_plan_id = plan_id AND quantity = 92.186
                       AND interim_settled_at IS NOT NULL AND deleted_at IS NULL) THEN
        RAISE EXCEPTION 'Consumption and issued stock do not match inspected source documents';
    END IF;

    UPDATE public.material_consumptions SET batch_id = replacement_id
    WHERE factory_id = tenant AND id = 5337 AND batch_id = previous_id AND quantity = amount
      AND created_at = before_use.created_at AND updated_at = before_use.updated_at AND deleted_at IS NULL
    RETURNING * INTO STRICT after_use;

    UPDATE public.material_batches SET used_quantity = baseline.used_quantity, status = baseline.status,
        last_used_at = baseline.last_used_at, version = version + 1
    WHERE factory_id = tenant AND id = previous_id AND version = before_old.version
    RETURNING * INTO STRICT after_old;

    UPDATE public.material_batches SET used_quantity = used_quantity + amount, status = 'USED_UP', version = version + 1
    WHERE factory_id = tenant AND id = replacement_id AND version = before_new.version
    RETURNING * INTO STRICT after_new;

    UPDATE public.process_sheet_rows SET row_payload = jsonb_set(row_payload, '{rawMaterialInputs}',
        jsonb_build_array((row_payload->'rawMaterialInputs'->1) || jsonb_build_object('quantity', 93)), false)
    WHERE factory_id = tenant AND id = 2095 AND process_sheet_rows.plan_id = exact_repair.plan_id AND batch_id = 11998
      AND client_row_id = 'LSM-20260602-01-P6' AND deleted_at IS NULL
      AND jsonb_array_length(row_payload->'rawMaterialInputs') = 2
      AND row_payload->'rawMaterialInputs'->0 @> jsonb_build_object(
        'materialBatchId', previous_id, 'skuId', material_id, 'sourceType', 'PACKAGING', 'quantity', amount)
      AND row_payload->'rawMaterialInputs'->1 @> jsonb_build_object(
        'materialBatchId', replacement_id, 'skuId', material_id, 'sourceType', 'PACKAGING', 'quantity', 92.186);
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected the exact process sheet payload'; END IF;

    -- One active allocation is permitted per (process sheet row, material batch).
    -- Keep the superseded half of the split for audit, and merge its quantity into the live allocation.
    UPDATE public.production_input_allocations SET deleted_at = CURRENT_TIMESTAMP, version = version + 1
    WHERE factory_id = tenant AND id = 1296 AND process_sheet_row_id = 2095 AND production_plan_id = plan_id
      AND material_batch_id = previous_id AND material_type_id = material_id AND warehouse_id = before_old.warehouse_id
      AND quantity = amount AND unit = before_old.quantity_unit AND status = 'ALLOCATED'
      AND allocation_order = 10000 AND version = 0 AND deleted_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected the exact obsolete allocation'; END IF;

    UPDATE public.production_input_allocations SET quantity = quantity + amount, allocation_order = 10000,
        version = version + 1
    WHERE factory_id = tenant AND id = 1297 AND process_sheet_row_id = 2095 AND production_plan_id = plan_id
      AND material_batch_id = replacement_id AND material_type_id = material_id AND warehouse_id = before_new.warehouse_id
      AND quantity = 92.186 AND unit = before_new.quantity_unit AND status = 'ALLOCATED'
      AND allocation_order = 10001 AND version = 0 AND deleted_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected the exact replacement allocation'; END IF;

    UPDATE public.batch_lineage_edges SET source_id = replacement_id
    WHERE factory_id = tenant AND id = '9406fb84-85d6-40eb-9bc6-c82ab163d31f'
      AND source_type = 'MATERIAL_BATCH' AND source_id = previous_id AND edge_type = 'RAW_TO_PRODUCTION'
      AND target_type = 'PRODUCTION_BATCH' AND target_id = '11998' AND quantity_used = amount
      AND meta->>'refKey' = 'consumption:5337' AND deleted_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected the exact lineage edge'; END IF;

    UPDATE public.lineage_edge_outbox SET source_id = replacement_id
    WHERE factory_id = tenant AND id = 'd2c1dede-f8d3-4532-9dfe-b441bd120b43'
      AND source_type = 'MATERIAL_BATCH' AND source_id = previous_id AND edge_type = 'RAW_TO_PRODUCTION'
      AND target_type = 'PRODUCTION_BATCH' AND target_id = '11998' AND quantity_used = amount
      AND ref_key = 'consumption:5337' AND meta->>'refKey' = ref_key AND status = 'DONE';
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 1 THEN RAISE EXCEPTION 'Expected the exact completed lineage outbox row'; END IF;

    -- The closure is derived from the edges and is read without a soft-delete filter.
    -- The replacement paths already exist due to consumption 5338.
    IF (SELECT count(*) FROM public.batch_lineage_closure WHERE factory_id = tenant
        AND ancestor_type = 'MATERIAL_BATCH' AND ancestor_id = replacement_id AND deleted_at IS NULL
        AND ((descendant_type = 'PRODUCTION_BATCH' AND descendant_id = '11998' AND depth = 1)
          OR (descendant_type = 'FINISHED_BATCH' AND descendant_id = finished_id AND depth = 2)
          OR (descendant_type = 'SHIPMENT_RECORD' AND descendant_id = shipment_id AND depth = 3))) <> 3
        OR EXISTS (SELECT 1 FROM public.batch_lineage_edges e
                   LEFT JOIN public.batch_lineage_closure c ON c.factory_id = tenant
                     AND c.ancestor_type = e.target_type AND c.ancestor_id = e.target_id
                   WHERE e.factory_id = tenant AND e.source_type = 'MATERIAL_BATCH' AND e.source_id = previous_id
                     AND (e.target_id IN ('11998', finished_id, shipment_id)
                       OR c.descendant_id IN ('11998', finished_id, shipment_id))) THEN
        RAISE EXCEPTION 'Replacement closure or exclusive obsolete paths not proven';
    END IF;
    DELETE FROM public.batch_lineage_closure
    WHERE factory_id = tenant AND ancestor_type = 'MATERIAL_BATCH' AND ancestor_id = previous_id AND deleted_at IS NULL
      AND ((id = 'aa1d1a1c-e217-4a2a-80f1-3fb66602c968' AND descendant_type = 'PRODUCTION_BATCH'
            AND descendant_id = '11998' AND depth = 1)
        OR (id = 'b759c02d-efde-44f7-9078-3a2e8764e545' AND descendant_type = 'FINISHED_BATCH'
            AND descendant_id = finished_id AND depth = 2)
        OR (id = '8f9f8a81-b31f-4b0a-acba-d1bbd377f9d7' AND descendant_type = 'SHIPMENT_RECORD'
            AND descendant_id = shipment_id AND depth = 3));
    GET DIAGNOSTICS affected = ROW_COUNT;
    IF affected <> 3 OR EXISTS (SELECT 1 FROM public.batch_lineage_closure WHERE factory_id = tenant
                              AND ancestor_type = 'MATERIAL_BATCH' AND ancestor_id = previous_id
                              AND descendant_id IN ('11998', finished_id, shipment_id)) THEN
        RAISE EXCEPTION 'Expected exactly three obsolete derived closure rows';
    END IF;

    IF after_old.created_at IS DISTINCT FROM before_old.created_at
        OR after_new.created_at IS DISTINCT FROM before_new.created_at
        OR after_use.created_at IS DISTINCT FROM before_use.created_at
        OR after_old.receipt_quantity - after_old.used_quantity - after_old.reserved_quantity <> amount
        OR after_new.receipt_quantity - after_new.used_quantity - after_new.reserved_quantity <> 0
        OR after_old.used_quantity IS DISTINCT FROM baseline.used_quantity
        OR after_old.last_used_at IS DISTINCT FROM baseline.last_used_at
        OR after_use.batch_id IS DISTINCT FROM replacement_id
        OR (SELECT sum(quantity) FROM public.production_input_allocations WHERE factory_id = tenant
            AND process_sheet_row_id = 2095 AND material_batch_id = replacement_id
            AND deleted_at IS NULL) IS DISTINCT FROM after_new.used_quantity
        OR EXISTS (SELECT 1 FROM public.production_input_allocations WHERE factory_id = tenant
                   AND process_sheet_row_id = 2095 AND material_batch_id = previous_id AND deleted_at IS NULL)
        OR EXISTS (SELECT 1 FROM public.process_sheet_rows r WHERE r.factory_id = tenant AND r.id = 2095
                   AND position(previous_id in r.row_payload::text) > 0)
        OR (SELECT sum(quantity) FROM public.material_consumptions
            WHERE factory_id = tenant AND batch_id = replacement_id AND production_plan_id = plan_id
              AND interim_settled_at IS NOT NULL AND deleted_at IS NULL) IS DISTINCT FROM after_new.used_quantity
        OR (SELECT sum(quantity_used) FROM public.batch_lineage_edges
            WHERE factory_id = tenant AND source_id = replacement_id AND target_id = '11998'
              AND edge_type = 'RAW_TO_PRODUCTION' AND deleted_at IS NULL) IS DISTINCT FROM after_new.used_quantity THEN
        RAISE EXCEPTION 'Corrected stock, consumption or lineage did not reconcile';
    END IF;
END;
$repair$;

SELECT jsonb_build_object('kind', 'pilot_repair_checked', 'lot_updates', 2, 'consumption_updates', 1,
    'process_sheet_updates', 1, 'allocation_updates', 2, 'edge_updates', 1, 'outbox_updates', 1,
    'obsolete_closure_rows', 3);

\if :commit_repair
    COMMIT;
    SELECT jsonb_build_object('kind', 'pilot_repair_committed');
\else
    ROLLBACK;
    SELECT jsonb_build_object('kind', 'pilot_repair_rolled_back');
\endif
