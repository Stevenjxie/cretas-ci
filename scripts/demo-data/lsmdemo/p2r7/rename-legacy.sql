\set ON_ERROR_STOP on
BEGIN;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '15s';
SET LOCAL standard_conforming_strings = on;

SELECT current_database() = 'cretas_prod_db'
   AND NOT EXISTS (
       SELECT FROM pg_trigger
       WHERE tgrelid = 'public.work_processes'::regclass AND NOT tgisinternal
         AND tgenabled <> 'D' AND (tgtype & 16) <> 0
   ) AND NOT EXISTS (
       SELECT FROM pg_rewrite
       WHERE ev_class = 'public.work_processes'::regclass AND ev_enabled <> 'D'
   ) AND NOT EXISTS (
       SELECT FROM pg_constraint f JOIN pg_attribute a
         ON a.attrelid = f.confrelid AND a.attnum = ANY(f.confkey)
       WHERE f.contype = 'f' AND f.confrelid = 'public.work_processes'::regclass
         AND a.attname IN ('process_name', 'lock_version')
   ) AS safe_target \gset
\if :safe_target
\else
    SELECT 1 / 0;
\endif

WITH plan AS MATERIALIZED (
    SELECT * FROM jsonb_to_recordset(__PLAN__::jsonb)
        AS r(id text, old_name text, new_name text, version bigint, protected text)
),
updated AS (
    UPDATE public.work_processes w
    SET process_name = p.new_name, lock_version = w.lock_version + 1
    FROM plan p
    WHERE w.factory_id = 'LSMDEMO' AND w.id = p.id AND w.deleted_at IS NULL AND w.is_active
      AND w.process_name = p.old_name AND w.lock_version = p.version
      AND w.standard_yield_min = w.standard_yield_max
      AND left(p.old_name, 3) = '演示·' AND strpos(p.new_name, '演示·') = 0
      AND md5((to_jsonb(w) - ARRAY['process_name', 'updated_at', 'lock_version'])::text) = p.protected
      AND NOT EXISTS (
          SELECT FROM public.work_processes n
          WHERE n.factory_id = 'LSMDEMO' AND n.id <> w.id AND n.process_name = p.new_name
      )
    RETURNING w.id, w.process_name AS name, w.lock_version AS version,
        md5((to_jsonb(w) - ARRAY['process_name', 'updated_at', 'lock_version'])::text) AS protected
)
SELECT count(*) = 11
       AND (SELECT count(*) = 11 AND count(DISTINCT id) = 11 AND count(DISTINCT new_name) = 11 FROM plan)
       AND bool_and(u.name = p.new_name AND u.version = p.version + 1 AND u.protected = p.protected) AS exact,
       jsonb_agg(to_jsonb(u) ORDER BY u.id)::text AS changed
FROM updated u JOIN plan p USING (id)
\gset
\if :exact
    \echo :changed
    __FINISH__;
\else
    SELECT 1 / 0;
\endif
