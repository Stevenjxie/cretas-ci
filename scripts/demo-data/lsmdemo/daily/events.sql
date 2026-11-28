-- The separate cold-chain and employee exception paths have no scoped API
-- for recording a synthetic reading or an individual manual exception.
BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL TIME ZONE 'Asia/Shanghai';
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '20s';

SELECT current_database() = 'cretas_prod_db' AND current_date = :'day'::date
   AND EXISTS (SELECT 1 FROM public.users WHERE factory_id = 'LSMDEMO' AND id = :'actor'::bigint
      AND role_code = 'factory_super_admin' AND is_active AND deleted_at IS NULL)
   AND (:'cold' = 'none' OR EXISTS (SELECT 1 FROM public.cold_chain_equipment
      WHERE factory_id = 'LSMDEMO' AND id::text = :'cold' AND active AND deleted_at IS NULL AND target_temp_max IS NOT NULL))
   AND (:'employee' = 'none' OR EXISTS (SELECT 1 FROM public.users
      WHERE factory_id = 'LSMDEMO' AND id::text = :'employee' AND is_active AND deleted_at IS NULL))
   AS approved \gset
\if :approved
\else
    SELECT 1 / 0;
\endif
SELECT pg_advisory_xact_lock(hashtextextended('LSMDEMO-daily-events-' || :'day', 0)) AS locked \gset

SELECT 'LSM-' || to_char(:'day'::date, 'YYYYMMDD') || '-EVENT' AS marker,
       (:'day'::date + time '00:00')::text AS reading_time \gset

SELECT (:'cold' = 'none' OR (:'reading_time'::timestamp + interval '10 minutes' < localtimestamp AND
    (EXISTS (SELECT 1 FROM public.cold_chain_temp_readings WHERE factory_id = 'LSMDEMO'
        AND equipment_id::text = :'cold' AND recorded_at = :'reading_time'::timestamp)
     = EXISTS (SELECT 1 FROM public.cold_chain_alerts WHERE factory_id = 'LSMDEMO'
        AND equipment_id::text = :'cold' AND alert_time = :'reading_time'::timestamp AND ack_remark = :'marker'))))
    AS reading_slot_allowed \gset
\if :reading_slot_allowed
\else
    SELECT 1 / 0;
\endif

INSERT INTO public.cold_chain_temp_readings (factory_id, equipment_id, recorded_at, temperature, is_deviation, alert_sent)
SELECT 'LSMDEMO', e.id, :'reading_time'::timestamp, e.target_temp_max + 2, true, false
FROM public.cold_chain_equipment e WHERE e.factory_id = 'LSMDEMO' AND e.id::text = :'cold'
  AND e.active AND e.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM public.cold_chain_temp_readings r WHERE r.factory_id = 'LSMDEMO'
      AND r.equipment_id = e.id AND r.recorded_at = :'reading_time'::timestamp);

INSERT INTO public.cold_chain_alerts (factory_id, equipment_id, alert_time, severity, min_temp, max_temp,
    duration_minutes, status, acknowledged_at, acknowledged_by_user_id, ack_reason, ack_remark,
    resolved_at, resolved_by_user_id)
SELECT 'LSMDEMO', e.id, :'reading_time'::timestamp, 'WARNING', e.target_temp_max + 1, e.target_temp_max + 2,
    10, 'RESOLVED', :'reading_time'::timestamp + interval '4 minutes', :'actor'::bigint,
    'TEMPORARY_DOOR_OPEN', :'marker', :'reading_time'::timestamp + interval '10 minutes', :'actor'::bigint
FROM public.cold_chain_equipment e WHERE e.factory_id = 'LSMDEMO' AND e.id::text = :'cold'
  AND e.active AND e.deleted_at IS NULL
  AND NOT EXISTS (SELECT 1 FROM public.cold_chain_alerts a WHERE a.factory_id = 'LSMDEMO'
      AND a.equipment_id = e.id AND a.alert_time = :'reading_time'::timestamp);

INSERT INTO public.attendance_exceptions
    (factory_id, user_id, work_date, exception_type, status, description, delta_minutes, notes)
SELECT 'LSMDEMO', u.id, :'day'::date, 'LATE', 'PENDING', 'LSMDEMO 合成演示迟到', 10, :'marker'
FROM public.users u WHERE u.factory_id = 'LSMDEMO' AND u.id::text = :'employee'
  AND u.is_active AND u.deleted_at IS NULL
ON CONFLICT (factory_id, user_id, work_date, exception_type) DO NOTHING;

SELECT (:'cold' = 'none' OR (
    SELECT count(*) = 1 FROM public.cold_chain_temp_readings r
    JOIN public.cold_chain_alerts a ON a.factory_id = r.factory_id AND a.equipment_id = r.equipment_id
       AND a.alert_time = r.recorded_at AND a.deleted_at IS NULL AND a.ack_remark = :'marker' AND a.max_temp = r.temperature
    WHERE r.factory_id = 'LSMDEMO' AND r.equipment_id::text = :'cold'
      AND r.recorded_at = :'reading_time'::timestamp AND r.is_deviation AND r.deleted_at IS NULL))
    AND (:'employee' = 'none' OR (SELECT count(*) = 1 FROM public.attendance_exceptions
       WHERE factory_id = 'LSMDEMO' AND user_id::text = :'employee' AND work_date = :'day'::date
         AND exception_type = 'LATE' AND notes = :'marker' AND deleted_at IS NULL)) AS matched \gset
\if :matched
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('cold_chain_alert', (SELECT id FROM public.cold_chain_alerts WHERE factory_id = 'LSMDEMO'
    AND equipment_id::text = :'cold' AND alert_time = :'reading_time'::timestamp AND ack_remark = :'marker' AND deleted_at IS NULL),
    'attendance_exception', (SELECT id FROM public.attendance_exceptions WHERE factory_id = 'LSMDEMO'
    AND user_id::text = :'employee' AND work_date = :'day'::date AND exception_type = 'LATE'
    AND notes = :'marker' AND deleted_at IS NULL));
COMMIT;
