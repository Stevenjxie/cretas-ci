\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

SELECT current_database() = 'cretas_prod_db'
    AND :'owner_kind' IN ('receipt', 'workshop')
    AND :'business_day'::date BETWEEN DATE '2026-06-01' AND current_date
    AND NOT EXISTS (SELECT 1 FROM public.material_batches WHERE factory_id IS DISTINCT FROM 'LSMDEMO'
                    AND id = ANY(string_to_array(:'owned_ids', '_'))) AS in_scope \gset
\if :in_scope
\else
    SELECT 1 / 0;
\endif

WITH owner_links AS (
    SELECT i.material_batch_id AS lot_id
    FROM public.purchase_receive_records r
    JOIN public.purchase_receive_items i ON i.receive_record_id = r.id AND i.deleted_at IS NULL
    WHERE :'owner_kind' = 'receipt' AND r.factory_id = 'LSMDEMO' AND r.id = :'owner_id'
      AND r.receive_date = :'business_day' AND r.status = 'CONFIRMED' AND r.deleted_at IS NULL
    UNION ALL
    SELECT link->>'workshopBatchId' AS lot_id
    FROM public.factory_material_requisitions r
    JOIN public.factory_material_requisition_items i ON i.requisition_id = r.id AND i.deleted_at IS NULL
    CROSS JOIN LATERAL jsonb_array_elements(i.batch_numbers) link
    WHERE :'owner_kind' = 'workshop' AND r.factory_id = 'LSMDEMO' AND r.id = :'owner_id'
      AND r.status = 'ISSUED' AND r.deleted_at IS NULL
), eligible AS (
    SELECT b.id, b.version, b.created_at, to_jsonb(b) AS original
    FROM public.material_batches b JOIN owner_links l ON l.lot_id = b.id
    WHERE b.factory_id = 'LSMDEMO' AND b.id = ANY(string_to_array(:'owned_ids', '_'))
      AND b.created_at >= to_timestamp(:'started'::bigint)::timestamp AND b.deleted_at IS NULL
      AND b.inbound_date IN (:'business_day'::date, b.created_at::date)
      AND (b.purchase_date IS NULL OR b.purchase_date IN (:'business_day'::date, b.created_at::date))
      AND (b.production_date IS NULL OR b.production_date IN (:'business_day'::date, b.created_at::date))
      AND b.used_quantity = 0 AND b.reserved_quantity = 0 AND b.status = 'AVAILABLE'
    FOR UPDATE OF b
), changed AS (
    UPDATE public.material_batches b SET inbound_date = :'business_day', purchase_date = :'business_day',
        production_date = :'business_day', version = b.version + 1
    FROM eligible e WHERE b.factory_id = 'LSMDEMO' AND b.id = e.id AND b.version = e.version
      AND (NOT :'commit_lots'::boolean OR (b.id || '--' || b.version::text)
          = ANY(string_to_array(:'expected_versions', '_')))
      AND (b.inbound_date IS DISTINCT FROM :'business_day'::date
        OR b.purchase_date IS DISTINCT FROM :'business_day'::date
        OR b.production_date IS DISTINCT FROM :'business_day'::date)
    RETURNING b.id, e.original, to_jsonb(b) AS current, b.created_at = e.created_at AS honest_created_at
)
SELECT (SELECT count(*) = count(DISTINCT lot_id) AND count(*) = cardinality(string_to_array(:'owned_ids', '_'))
        FROM owner_links) AND (SELECT count(*) = cardinality(string_to_array(:'owned_ids', '_')) FROM eligible)
        AND (NOT :'commit_lots'::boolean OR count(*) = cardinality(string_to_array(:'expected_versions', '_')))
        AND coalesce(bool_and(honest_created_at), true) AS complete_scope,
    coalesce(jsonb_agg(jsonb_build_object('id', id, 'before', original, 'after', current) ORDER BY id), '[]')::text AS changes
FROM changed \gset
\if :complete_scope
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'new_lots_dates', 'source', :'owner_kind', 'source_id', :'owner_id',
    'business_day', :'business_day', 'ids', string_to_array(:'owned_ids', '_'), 'changes', :'changes'::jsonb);

\if :commit_lots
    COMMIT;
\else
    ROLLBACK;
\endif
