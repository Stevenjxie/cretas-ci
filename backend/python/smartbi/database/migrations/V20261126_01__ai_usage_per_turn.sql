SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';

-- Keep scene/level diagnostics available while making the meter one row per turn.
DO $$
BEGIN
    IF to_regclass('smart_bi_ai_level_turn_breakdown') IS NULL THEN
        ALTER VIEW smart_bi_ai_level_turns RENAME TO smart_bi_ai_level_turn_breakdown;
    END IF;
END $$;

CREATE OR REPLACE VIEW smart_bi_ai_level_turns AS
SELECT factory_id, turn_id, min(ts) AS started_at,
       count(*) FILTER (WHERE provider = '__request__') AS request_attempts,
       count(*) FILTER (WHERE provider <> '__request__') AS provider_attempts,
       -- Once upload analysis starts, its result determines the turn outcome.
       COALESCE(
           bool_and(usage_failed) FILTER (WHERE provider = '__request__' AND ai_scene = 'upload'),
           bool_and(usage_failed) FILTER (WHERE provider = '__request__'),
           bool_and(usage_failed)
       ) AS failed,
       bool_or(cache_hit) AS cache_hit
FROM smart_bi_llm_usage
WHERE turn_id IS NOT NULL AND provider <> '__turn__'
GROUP BY factory_id, turn_id;

-- Use the same RLS-bound owner as the scene breakdown on PostgreSQL 13.
ALTER VIEW smart_bi_ai_level_turns OWNER TO smartbi_user;
