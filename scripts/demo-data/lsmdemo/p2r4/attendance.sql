\set ON_ERROR_STOP on
BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

SELECT current_database() = 'cretas_prod_db' AND EXISTS (
    SELECT 1 FROM public.users
    WHERE factory_id = 'LSMDEMO' AND id = :'actor'::bigint
      AND is_active AND deleted_at IS NULL AND role_code = 'factory_super_admin'
) AS tenant_ok \gset
\if :tenant_ok
\else
    SELECT 1 / 0;
\endif

CREATE TEMP TABLE p2r4_attendance ON COMMIT DROP AS
WITH roster AS (
    SELECT u.id AS user_id, d.day::date AS work_date, a.id AS assignment_id,
           coalesce(s.start_time, day_shift.start_time) AS scheduled_in,
           coalesce(s.end_time, day_shift.end_time) AS scheduled_out,
           coalesce(s.is_overnight, day_shift.is_overnight) AS overnight
    FROM public.users u
    CROSS JOIN generate_series(DATE '2026-10-01', DATE '2026-11-27', INTERVAL '1 day') AS d(day)
    JOIN public.attendance_shifts day_shift ON day_shift.factory_id = u.factory_id
        AND day_shift.shift_code = 'LSM-DAY' AND day_shift.is_active AND day_shift.deleted_at IS NULL
    LEFT JOIN public.employee_shift_assignments a ON a.factory_id = u.factory_id
        AND a.user_id = u.id AND a.work_date = d.day::date AND a.deleted_at IS NULL
    LEFT JOIN public.attendance_shifts s ON s.factory_id = u.factory_id
        AND s.id = a.shift_id AND s.deleted_at IS NULL
    WHERE u.factory_id = 'LSMDEMO' AND u.is_active AND u.deleted_at IS NULL
      AND extract(isodow FROM d.day) BETWEEN 1 AND 5
      AND (a.id IS NULL OR s.id IS NOT NULL)
), ranked AS (
    SELECT *, row_number() OVER (PARTITION BY extract(month FROM work_date)
            ORDER BY md5(user_id::text || work_date::text || 'P2R4'), user_id, work_date) AS rank,
           (('x' || substr(md5(user_id::text || work_date::text || 'in'), 1, 4))::bit(16)::int % 8) AS in_jitter,
           (('x' || substr(md5(user_id::text || work_date::text || 'out'), 1, 4))::bit(16)::int % 8) AS out_jitter
    FROM roster r
    WHERE NOT EXISTS (SELECT 1 FROM public.time_clock_records t
        WHERE t.factory_id = 'LSMDEMO' AND t.user_id = r.user_id AND t.clock_date = r.work_date
          AND (t.remarks IS DISTINCT FROM 'LSMDEMO-P2R4' OR t.deleted_at IS NOT NULL))
      AND NOT EXISTS (SELECT 1 FROM public.attendance_exceptions e
        WHERE e.factory_id = 'LSMDEMO' AND e.user_id = r.user_id AND e.work_date = r.work_date
          AND (e.notes IS NULL OR e.notes NOT LIKE 'LSMDEMO-P2R4%'))
), schedule AS (
    SELECT *,
           CASE WHEN rank <= 18 THEN (ARRAY['LATE','EARLY_LEAVE','OTHER'])[(rank % 3 + 1)::int] END AS exception_type
    FROM ranked
)
SELECT user_id, work_date, assignment_id, exception_type,
       work_date + scheduled_in + make_interval(mins => CASE WHEN exception_type = 'LATE' THEN 8 + in_jitter ELSE -in_jitter END) AS clock_in,
       CASE WHEN exception_type IS DISTINCT FROM 'OTHER' THEN
           work_date + scheduled_out + CASE WHEN overnight THEN INTERVAL '1 day' ELSE INTERVAL '0 day' END
              + make_interval(mins => CASE WHEN exception_type = 'EARLY_LEAVE' THEN -8 - out_jitter ELSE out_jitter END)
       END AS clock_out,
       CASE exception_type WHEN 'LATE' THEN 8 + in_jitter WHEN 'EARLY_LEAVE' THEN 8 + out_jitter END AS delta_minutes,
       CASE WHEN rank % 3 = 0 OR rank % 4 = 0 THEN 'PENDING' ELSE 'APPROVED' END AS exception_status
FROM schedule;

SELECT count(*) > 36 AND count(*) FILTER (WHERE exception_type IS NOT NULL) = 36
   AND count(*) = count(DISTINCT (user_id, work_date))
   AND bool_and(clock_out IS NULL OR clock_out > clock_in) AS valid_plan
FROM p2r4_attendance \gset
\if :valid_plan
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'before',
    'clock', (SELECT count(*) FROM public.time_clock_records
              WHERE factory_id = 'LSMDEMO' AND clock_date BETWEEN '2026-10-01' AND '2026-11-27' AND deleted_at IS NULL),
    'exception', (SELECT count(*) FROM public.attendance_exceptions
              WHERE factory_id = 'LSMDEMO' AND work_date BETWEEN '2026-10-01' AND '2026-11-27' AND deleted_at IS NULL),
    'employees', count(DISTINCT user_id), 'work_days', count(DISTINCT work_date),
    'clock_plan', count(*), 'exception_plan', count(exception_type),
    'missing_clock_out', count(*) FILTER (WHERE clock_out IS NULL),
    'assigned_days', count(assignment_id))
FROM p2r4_attendance;

\if :apply
    WITH added AS (
        INSERT INTO public.time_clock_records
            (factory_id, user_id, clock_date, clock_in_time, clock_out_time, status, attendance_status,
             work_duration, break_duration, location, device, remarks, created_at, updated_at)
        SELECT 'LSMDEMO', p.user_id, p.work_date, p.clock_in, p.clock_out,
               CASE WHEN p.clock_out IS NULL THEN 'WORKING' ELSE 'completed' END,
               CASE WHEN p.exception_type IN ('LATE', 'EARLY_LEAVE') THEN p.exception_type ELSE 'NORMAL' END,
               (extract(epoch FROM (p.clock_out - p.clock_in)) / 60)::integer, 0,
               '六膳门厂区', '演示考勤终端', 'LSMDEMO-P2R4', localtimestamp, localtimestamp
        FROM p2r4_attendance p JOIN public.users u ON u.id = p.user_id AND u.factory_id = 'LSMDEMO'
        WHERE NOT EXISTS (SELECT 1 FROM public.time_clock_records t
            WHERE t.factory_id = 'LSMDEMO' AND t.user_id = p.user_id AND t.clock_date = p.work_date)
        RETURNING id, factory_id
    )
    SELECT jsonb_build_object('kind', 'added_clock_ids', 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]'))
    FROM added WHERE factory_id = 'LSMDEMO';

    WITH added AS (
        INSERT INTO public.attendance_exceptions
            (factory_id, user_id, work_date, shift_assignment_id, exception_type, status,
             description, delta_minutes, notes, processed_by, processed_at)
        SELECT 'LSMDEMO', p.user_id, p.work_date, p.assignment_id, p.exception_type, p.exception_status,
               CASE p.exception_type WHEN 'LATE' THEN '到岗迟到'
                   WHEN 'EARLY_LEAVE' THEN '提前下班' ELSE '缺少下班打卡' END,
               p.delta_minutes,
               CASE WHEN p.exception_status = 'PENDING' THEN 'LSMDEMO-P2R4'
                   ELSE 'LSMDEMO-P2R4 已核对班组记录' END,
               CASE WHEN p.exception_status = 'APPROVED' THEN :'actor'::bigint END,
               CASE WHEN p.exception_status = 'APPROVED'
                    THEN coalesce(p.clock_out, p.clock_in + INTERVAL '8 hours') + INTERVAL '45 minutes' END
        FROM p2r4_attendance p JOIN public.users u ON u.id = p.user_id AND u.factory_id = 'LSMDEMO'
        WHERE p.exception_type IS NOT NULL
        ON CONFLICT (factory_id, user_id, work_date, exception_type) DO NOTHING
        RETURNING id, factory_id
    )
    SELECT jsonb_build_object('kind', 'added_exception_ids', 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]'))
    FROM added WHERE factory_id = 'LSMDEMO';

    SELECT count(*) = (SELECT count(*) FROM p2r4_attendance)
       AND bool_and((t.clock_in_time, t.clock_out_time, t.work_duration) IS NOT DISTINCT FROM
                    (p.clock_in, p.clock_out, (extract(epoch FROM (p.clock_out - p.clock_in)) / 60)::integer))
       AND (SELECT count(*) FROM public.attendance_exceptions
           WHERE factory_id = 'LSMDEMO' AND notes LIKE 'LSMDEMO-P2R4%' AND deleted_at IS NULL) = 36 AS landed
    FROM p2r4_attendance p JOIN public.time_clock_records t ON t.factory_id = 'LSMDEMO'
         AND t.user_id = p.user_id AND t.clock_date = p.work_date AND t.remarks = 'LSMDEMO-P2R4' AND t.deleted_at IS NULL \gset
    \if :landed
        SELECT jsonb_build_object('kind','after',
            'clock', (SELECT count(*) FROM public.time_clock_records
                      WHERE factory_id = 'LSMDEMO' AND clock_date BETWEEN '2026-10-01' AND '2026-11-27' AND deleted_at IS NULL),
            'exception', count(*), 'processed', count(*) FILTER (WHERE status = 'APPROVED'))
        FROM public.attendance_exceptions
        WHERE factory_id = 'LSMDEMO' AND work_date BETWEEN '2026-10-01' AND '2026-11-27' AND deleted_at IS NULL;
        COMMIT;
    \else
        SELECT 1 / 0;
    \endif
\else
    ROLLBACK;
\endif
