\set ON_ERROR_STOP on
\if :{?apply}
\else
    \set apply false
\endif

BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';
SELECT current_database() = 'cretas_prod_db' AND :'month'::int IN (9,10) AS verified_target \gset
\if :verified_target
\else
    SELECT 1 / 0;
\endif

SELECT pg_advisory_xact_lock(hashtextextended('production-cost-finance:LSMDEMO', 0)) AS period_lock \gset

WITH before AS (
    SELECT id, to_jsonb(p) AS source FROM public.accounting_periods p WHERE factory_id = 'LSMDEMO'
      AND id = :'period' AND year = 2026 AND month = :'month'::int AND status = 'PENDING_CLOSE'
      AND approval_workflow_instance_id IS NULL AND closing_posted_at IS NULL AND deleted_at IS NULL
      AND (NOT :'apply'::boolean OR md5(to_jsonb(p)::text) = :'expected')
    FOR UPDATE
), changed AS (
    UPDATE public.accounting_periods p SET status = 'OPEN' FROM before b
    WHERE p.factory_id = 'LSMDEMO' AND p.id = b.id AND p.status = 'PENDING_CLOSE'
    RETURNING b.source, to_jsonb(p) AS current
) SELECT count(*) = 1 AND bool_and(source->'created_at' = current->'created_at') AS transitioned,
    coalesce(jsonb_agg(jsonb_build_object('before', source, 'after', current,
        'source_hash', md5(source::text))), '[]')::text AS changes FROM changed \gset
\if :transitioned
    SELECT jsonb_build_object('kind', 'opened_pending_period', 'changes', :'changes'::jsonb);
\else
    SELECT 1 / 0;
\endif

\if :apply
    COMMIT;
\else
    ROLLBACK;
\endif
