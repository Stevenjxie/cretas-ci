\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL REPEATABLE READ;
SET LOCAL lock_timeout = '3s';
SELECT current_database() = 'cretas_prod_db' AS app_db \gset
\if :app_db
\else
    SELECT 1 / 0;
\endif

WITH entity AS (
    SELECT t.id, t.status, t.version
    FROM public.label_qc_tasks t
    JOIN public.label_qc_photos p ON p.factory_id = 'LSMDEMO' AND p.task_id = t.id AND p.id = :'photo'
        AND p.status = 'UPLOADED' AND p.deleted_at IS NULL AND p.attachment_id = :'attachment'
    JOIN public.attachments a ON a.factory_id = 'LSMDEMO' AND a.id = p.attachment_id
        AND a.entity_type = 'QUALITY_CHECK' AND a.entity_id = t.id AND a.deleted_at IS NULL
    WHERE t.factory_id = 'LSMDEMO' AND t.id = :'task' AND t.created_by = :'actor'::bigint
        AND t.idempotency_key = :'key' AND t.deleted_at IS NULL AND t.archived = false
        AND t.photo_count = 1 AND t.ai_candidate_count = 0 AND t.reviewed_at IS NULL
        AND t.status = 'UPLOADING'
    FOR UPDATE OF t
), changed AS (
    UPDATE public.label_qc_tasks t SET status = 'NEEDS_REVIEW', version = t.version + 1,
        updated_at = transaction_timestamp()
    FROM entity e WHERE t.factory_id = 'LSMDEMO' AND t.id = e.id AND t.version = e.version
    RETURNING t.id, t.status, t.version, e.status AS before
)
SELECT count(*) = 1 AS exact,
    coalesce(jsonb_agg(jsonb_build_object('id',id,'before',before,'after',status,'version',version)), '[]') AS change
FROM changed \gset
\if :exact
    SELECT :'change'::jsonb;
\else
    SELECT 1 / 0;
\endif
COMMIT;
