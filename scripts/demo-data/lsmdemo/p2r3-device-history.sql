\set ON_ERROR_STOP on
\if :{?commit_history}
\else
    \set commit_history false
\endif

BEGIN ISOLATION LEVEL SERIALIZABLE;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '25s';

SELECT current_database() = 'cretas_prod_db'
   AND (SELECT count(*) = 3 FROM public.cold_chain_equipment WHERE factory_id = 'LSMDEMO'
        AND active AND deleted_at IS NULL AND (id, equipment_code) IN ((2,'CC-LSM-01'),(3,'CC-LSM-02'),(4,'CC-LSM-03')))
   AND (SELECT count(*) = 4 FROM public.factory_equipment WHERE factory_id = 'LSMDEMO'
        AND status = 'active' AND deleted_at IS NULL AND id IN (922,923,924,925))
   AND EXISTS (SELECT 1 FROM public.users WHERE factory_id = 'LSMDEMO' AND id = 1765 AND deleted_at IS NULL)
   AS inspected_tenant_sources \gset
\if :inspected_tenant_sources
\else
    SELECT 1 / 0;
\endif

CREATE TEMP TABLE lsmdemo_history_counts ON COMMIT DROP AS
SELECT (SELECT count(*) FROM public.cold_chain_temp_readings WHERE factory_id = 'LSMDEMO') AS readings,
       (SELECT count(*) FROM public.cold_chain_alerts WHERE factory_id = 'LSMDEMO') AS cold_alerts,
       (SELECT count(*) FROM public.equipment_alerts WHERE factory_id = 'LSMDEMO') AS equipment_alerts;

CREATE TEMP TABLE lsmdemo_sample_grid ON COMMIT DROP AS
SELECT e.id AS equipment_id, (DATE '2026-06-01' + d + TIME '00:05') + CASE
            WHEN x IS NOT NULL AND s = 6 THEN INTERVAL '450 minutes' + (e.tolerance_minutes + 12) * INTERVAL '1 minute'
            ELSE s * INTERVAL '90 minutes' END AS recorded_at,
       CASE WHEN x IS NOT NULL AND s IN (5,6) THEN e.target_temp_max + 2.1 + (x % 4) * 0.3 + (s - 5) * 0.5
            ELSE e.target_temp_min + (e.target_temp_max - e.target_temp_min) * (0.35 + ((d * 11 + s * 7 + e.id) % 32) * 0.01)
       END::numeric(5,2) AS temperature,
       x IS NOT NULL AND s IN (5,6) AS deviation, x IS NOT NULL AND s = 6 AS alert_slot, e.tolerance_minutes
FROM public.cold_chain_equipment e
CROSS JOIN generate_series(0,179) d
CROSS JOIN generate_series(0,7) s
LEFT JOIN generate_series(0,19) x ON d = 3 + x * 8 AND e.id = 2 + x % 3
WHERE e.factory_id = 'LSMDEMO' AND e.id IN (2,3,4) AND e.active AND e.deleted_at IS NULL;

CREATE TEMP TABLE lsmdemo_equipment_events ON COMMIT DROP AS
SELECT (922 + n % 4)::bigint AS equipment_id, DATE '2026-06-03' + 7 * n + TIME '09:35' AS event_at,
       'LSMDEMO-DATA-1127 设备巡检 ' || n AS marker, CASE WHEN n % 4 = 0 THEN 'WARNING' ELSE 'INFO' END AS level
FROM generate_series(0,23) n;

SELECT count(*) = 4320 AND count(*) FILTER (WHERE deviation) = 40 AND count(*) FILTER (WHERE alert_slot) = 20
    AND bool_and(recorded_at < (current_timestamp AT TIME ZONE 'Asia/Shanghai') -
        (tolerance_minutes + 5) * INTERVAL '1 minute') AS history_ok
FROM lsmdemo_sample_grid \gset
\if :history_ok
\else
    SELECT 1 / 0;
\endif

SELECT NOT EXISTS (
    SELECT 1 FROM lsmdemo_sample_grid g
    JOIN public.cold_chain_temp_readings r ON r.factory_id = 'LSMDEMO' AND r.equipment_id = g.equipment_id
      AND r.recorded_at = g.recorded_at
    WHERE (r.temperature, r.is_deviation, r.alert_sent, r.deleted_at) IS DISTINCT FROM
          (g.temperature, g.deviation, g.deviation, NULL::timestamp)
) AND NOT EXISTS (
    SELECT 1 FROM lsmdemo_sample_grid g JOIN public.cold_chain_alerts a ON a.factory_id = 'LSMDEMO'
      AND a.equipment_id = g.equipment_id AND a.alert_time = g.recorded_at
    WHERE g.alert_slot AND (a.ack_remark IS DISTINCT FROM 'LSMDEMO 合成演示超温巡检' OR a.status <> 'RESOLVED'
                            OR a.deleted_at IS NOT NULL)
) AS baseline_compatible \gset
\if :baseline_compatible
\else
    SELECT 1 / 0;
\endif

SELECT jsonb_build_object('kind', 'device_history_plan', 'factory', 'LSMDEMO', 'before', to_jsonb(b),
    'reading_slots', 4320, 'cold_alerts', 20, 'equipment_alerts', 24) FROM lsmdemo_history_counts b;

\if :commit_history
    WITH added AS (
        INSERT INTO public.cold_chain_temp_readings (factory_id, equipment_id, recorded_at, temperature, is_deviation, alert_sent)
        SELECT 'LSMDEMO', g.equipment_id, g.recorded_at, g.temperature, g.deviation, g.deviation
        FROM lsmdemo_sample_grid g JOIN public.cold_chain_equipment e ON e.id = g.equipment_id
        WHERE e.factory_id = 'LSMDEMO' AND e.active AND e.deleted_at IS NULL
          AND NOT EXISTS (SELECT 1 FROM public.cold_chain_temp_readings r WHERE r.factory_id = 'LSMDEMO'
                          AND r.equipment_id = g.equipment_id AND r.recorded_at = g.recorded_at)
        RETURNING id, factory_id
    ) SELECT jsonb_build_object('kind', 'device_history_rows', 'table', 'cold_chain_temp_readings',
                 'count', count(*), 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]')) FROM added WHERE factory_id = 'LSMDEMO';

    WITH added AS (
        INSERT INTO public.cold_chain_alerts (factory_id, equipment_id, alert_time, severity, min_temp, max_temp,
            duration_minutes, status, acknowledged_at, acknowledged_by_user_id, ack_reason, ack_remark,
            resolved_at, resolved_by_user_id)
        SELECT 'LSMDEMO', g.equipment_id, g.recorded_at,
               CASE WHEN g.tolerance_minutes + 12 >= 30 THEN 'CRITICAL' ELSE 'WARNING' END, g.temperature - 0.5, g.temperature,
               g.tolerance_minutes + 12, 'RESOLVED', g.recorded_at + INTERVAL '4 minutes', 1765,
               'TEMPORARY_DOOR_OPEN', 'LSMDEMO 合成演示超温巡检', g.recorded_at::date + TIME '10:40', 1765
        FROM lsmdemo_sample_grid g JOIN public.cold_chain_equipment e ON e.id = g.equipment_id
        WHERE g.alert_slot AND e.factory_id = 'LSMDEMO' AND e.active AND e.deleted_at IS NULL
          AND NOT EXISTS (SELECT 1 FROM public.cold_chain_alerts c WHERE c.factory_id = 'LSMDEMO'
                          AND c.equipment_id = g.equipment_id AND c.alert_time = g.recorded_at)
        RETURNING id, factory_id
    ) SELECT jsonb_build_object('kind', 'device_history_rows', 'table', 'cold_chain_alerts',
                 'count', count(*), 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]')) FROM added WHERE factory_id = 'LSMDEMO';

    WITH added AS (
        INSERT INTO public.equipment_alerts (factory_id, equipment_id, alert_type, level, status, message, details,
            triggered_at, acknowledged_at, acknowledged_by, resolved_at, resolved_by, resolution_notes, created_at, updated_at)
        SELECT 'LSMDEMO', e.id, 'MAINTENANCE_REMINDER', planned.level,
            'RESOLVED', '设备保养周期提醒', planned.marker,
            planned.event_at, planned.event_at + INTERVAL '5 minutes', 1765, planned.event_at + INTERVAL '45 minutes', 1765,
            '已巡检并完成保养记录', current_timestamp, current_timestamp
        FROM lsmdemo_equipment_events planned JOIN public.factory_equipment e ON e.id = planned.equipment_id
        WHERE e.factory_id = 'LSMDEMO' AND e.status = 'active' AND e.deleted_at IS NULL
          AND NOT EXISTS (SELECT 1 FROM public.equipment_alerts a WHERE a.factory_id = 'LSMDEMO'
                          AND a.equipment_id = e.id AND a.triggered_at = planned.event_at AND a.details = planned.marker)
        RETURNING id, factory_id
    ) SELECT jsonb_build_object('kind', 'device_history_rows', 'table', 'equipment_alerts',
                 'count', count(*), 'ids', coalesce(jsonb_agg(id ORDER BY id), '[]')) FROM added WHERE factory_id = 'LSMDEMO';

    SELECT (SELECT count(*) FROM lsmdemo_sample_grid g JOIN public.cold_chain_temp_readings r ON r.factory_id = 'LSMDEMO'
              AND r.equipment_id = g.equipment_id AND r.recorded_at = g.recorded_at AND r.temperature = g.temperature
              AND r.is_deviation = g.deviation AND r.alert_sent = g.deviation AND r.deleted_at IS NULL) = 4320
        AND (SELECT count(*) FROM lsmdemo_sample_grid g JOIN public.cold_chain_alerts a ON a.factory_id = 'LSMDEMO'
              AND a.equipment_id = g.equipment_id AND a.alert_time = g.recorded_at WHERE g.alert_slot
              AND a.status = 'RESOLVED' AND a.acknowledged_at < a.resolved_at AND a.deleted_at IS NULL) = 20
        AND (SELECT count(*) FROM public.equipment_alerts WHERE factory_id = 'LSMDEMO' AND equipment_id IN (922,923,924,925)
             AND details LIKE 'LSMDEMO-DATA-1127 设备巡检 %' AND status = 'RESOLVED' AND deleted_at IS NULL) = 24
        AS history_complete \gset
    \if :history_complete
    \else
        SELECT 1 / 0;
    \endif
\endif

SELECT jsonb_build_object('kind', 'device_history_full_ids', 'table', 'cold_chain_temp_readings',
           'ids', coalesce(jsonb_agg(r.id ORDER BY r.id), '[]')) FROM lsmdemo_sample_grid g
JOIN public.cold_chain_temp_readings r ON r.factory_id = 'LSMDEMO' AND r.equipment_id = g.equipment_id
  AND r.recorded_at = g.recorded_at AND r.deleted_at IS NULL;
SELECT jsonb_build_object('kind', 'device_history_full_ids', 'table', 'cold_chain_alerts',
           'ids', coalesce(jsonb_agg(a.id ORDER BY a.id), '[]')) FROM lsmdemo_sample_grid g
JOIN public.cold_chain_alerts a ON a.factory_id = 'LSMDEMO' AND a.equipment_id = g.equipment_id
  AND a.alert_time = g.recorded_at AND a.deleted_at IS NULL WHERE g.alert_slot;
SELECT jsonb_build_object('kind', 'device_history_full_ids', 'table', 'equipment_alerts',
           'ids', coalesce(jsonb_agg(a.id ORDER BY a.id), '[]')) FROM lsmdemo_equipment_events p
JOIN public.equipment_alerts a ON a.factory_id = 'LSMDEMO' AND a.equipment_id = p.equipment_id
  AND a.triggered_at = p.event_at AND a.details = p.marker AND a.deleted_at IS NULL;

\if :commit_history
    COMMIT;
    SELECT jsonb_build_object('kind', 'device_history_committed', 'readings', 4320, 'cold_alerts', 20, 'equipment_alerts', 24);
\else
    ROLLBACK;
    SELECT jsonb_build_object('kind', 'device_history_plan_rolled_back');
\endif
