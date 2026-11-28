\set ON_ERROR_STOP on
\if :{?commit_shifts}
\else
    \set commit_shifts false
\endif
BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

SELECT current_database() = 'cretas_prod_db' AND EXISTS (SELECT 1 FROM public.users
    WHERE factory_id = 'LSMDEMO' AND id = 1765 AND deleted_at IS NULL) AS work_scope \gset
\if :work_scope
\else
    SELECT 1 / 0;
\endif

CREATE TEMP TABLE lsmdemo_shift_plan ON COMMIT DROP AS
SELECT * FROM (VALUES
  ('LSM-DAY', '白班', TIME '07:00', TIME '15:00', false),
  ('LSM-SWING', '中班', TIME '15:00', TIME '23:00', false),
  ('LSM-NIGHT', '夜班', TIME '23:00', TIME '07:00', true)
) AS plan(code, name, starts, ends, overnight);

SELECT NOT EXISTS (SELECT 1 FROM public.attendance_shifts s JOIN lsmdemo_shift_plan p ON p.code = s.shift_code
    WHERE s.factory_id = 'LSMDEMO' AND (s.shift_name, s.start_time, s.end_time, s.is_overnight, s.is_active, s.deleted_at)
    IS DISTINCT FROM (p.name, p.starts, p.ends, p.overnight, true, NULL::timestamp)) AS compatible \gset
\if :compatible
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'shift_plan', 'before', count(*), 'planned', 3)
FROM public.attendance_shifts WHERE factory_id = 'LSMDEMO' AND deleted_at IS NULL;
SELECT jsonb_build_object('kind', 'shift_existing_ids', 'ids', coalesce(jsonb_agg(s.id ORDER BY s.id), '[]'))
FROM public.attendance_shifts s JOIN lsmdemo_shift_plan p ON p.code = s.shift_code
WHERE s.factory_id = 'LSMDEMO' AND s.is_active AND s.deleted_at IS NULL;

\if :commit_shifts
    WITH added AS (
        INSERT INTO public.attendance_shifts (factory_id, shift_code, shift_name, start_time, end_time, is_overnight, is_active, notes)
        SELECT 'LSMDEMO', p.code, p.name, p.starts, p.ends, p.overnight, true, '六膳门演示班次'
        FROM lsmdemo_shift_plan p WHERE NOT EXISTS (SELECT 1 FROM public.attendance_shifts s
            WHERE s.factory_id = 'LSMDEMO' AND s.shift_code = p.code)
        RETURNING id, factory_id
    ) SELECT jsonb_build_object('kind', 'shift_added', 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]'))
    FROM added WHERE factory_id = 'LSMDEMO';
    SELECT count(*) = 3 AS work_count FROM public.attendance_shifts s JOIN lsmdemo_shift_plan p ON p.code = s.shift_code
    WHERE s.factory_id = 'LSMDEMO' AND s.is_active AND s.deleted_at IS NULL \gset
    \if :work_count
        SELECT jsonb_build_object('kind', 'shift_rows', 'rows', jsonb_agg(jsonb_build_object('id', s.id,
            'code', s.shift_code, 'name', s.shift_name) ORDER BY s.shift_code))
        FROM public.attendance_shifts s JOIN lsmdemo_shift_plan p ON p.code = s.shift_code
        WHERE s.factory_id = 'LSMDEMO' AND s.is_active AND s.deleted_at IS NULL;
        COMMIT;
    \else
        SELECT 1 / 0;
    \endif
\else
    ROLLBACK;
    SELECT jsonb_build_object('kind', 'shift_plan_rolled_back');
\endif
