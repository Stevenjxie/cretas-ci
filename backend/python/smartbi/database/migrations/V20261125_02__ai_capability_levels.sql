-- Platform catalog and per-factory opt-in. Draft seeds have no routing authority.
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '15s';

CREATE TABLE IF NOT EXISTS smart_bi_ai_level_catalog (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    config JSONB NOT NULL CHECK (jsonb_typeof(config -> 'levels') = 'array')
);

INSERT INTO smart_bi_ai_level_catalog (config) VALUES ('{
    "levels": [
        {"id":"basic","order":1,"customer_name":"基础","status":"draft","scenes":{}},
        {"id":"standard","order":2,"customer_name":"标准","status":"draft","scenes":{}},
        {"id":"advanced","order":3,"customer_name":"高级","status":"draft","scenes":{}}
    ]
}'::jsonb)
ON CONFLICT DO NOTHING;

CREATE TABLE IF NOT EXISTS smart_bi_ai_level_factory (
    factory_id VARCHAR(50) PRIMARY KEY CHECK (factory_id ~ '^[A-Za-z0-9][A-Za-z0-9_-]{0,49}$'),
    max_level VARCHAR(32) NOT NULL CHECK (max_level ~ '^[a-z][a-z0-9_-]{0,31}$'),
    default_level VARCHAR(32) NOT NULL CHECK (default_level ~ '^[a-z][a-z0-9_-]{0,31}$')
);

ALTER TABLE smart_bi_ai_level_factory ENABLE ROW LEVEL SECURITY;
ALTER TABLE smart_bi_ai_level_factory FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ai_level_factory_tenant ON smart_bi_ai_level_factory;
CREATE POLICY ai_level_factory_tenant ON smart_bi_ai_level_factory
    USING (factory_id = current_setting('app.factory_id', true))
    WITH CHECK (factory_id = current_setting('app.factory_id', true));

REVOKE ALL ON smart_bi_ai_level_catalog, smart_bi_ai_level_factory FROM PUBLIC;
GRANT SELECT, UPDATE ON smart_bi_ai_level_catalog TO smartbi_user;
GRANT SELECT, INSERT, UPDATE, DELETE ON smart_bi_ai_level_factory TO smartbi_user;

-- The migration runs as postgres. Publish only enrollment IDs to the two
-- workers; catalog and tenant policy reads still use their existing grants/RLS.
CREATE OR REPLACE FUNCTION smartbi_ai_level_enrollments()
RETURNS TABLE (factory_id VARCHAR(50))
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = pg_catalog, pg_temp
AS $$
    SELECT f.factory_id FROM public.smart_bi_ai_level_factory f ORDER BY f.factory_id LIMIT 10001
$$;
REVOKE ALL ON FUNCTION smartbi_ai_level_enrollments() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION smartbi_ai_level_enrollments() TO smartbi_user;

ALTER TABLE smart_bi_llm_usage
    ADD COLUMN IF NOT EXISTS turn_id UUID,
    ADD COLUMN IF NOT EXISTS attempt_id UUID,
    ADD COLUMN IF NOT EXISTS ai_scene VARCHAR(24),
    ADD COLUMN IF NOT EXISTS requested_level VARCHAR(32),
    ADD COLUMN IF NOT EXISTS selected_level VARCHAR(32),
    ADD COLUMN IF NOT EXISTS actual_level VARCHAR(32),
    ADD COLUMN IF NOT EXISTS chain_version VARCHAR(64),
    ADD COLUMN IF NOT EXISTS level_reason VARCHAR(24),
    ADD COLUMN IF NOT EXISTS usage_failed BOOLEAN,
    ADD COLUMN IF NOT EXISTS cache_hit BOOLEAN;

-- Legacy rows leave both UUIDs null; request completions and provider calls
-- each have their own immutable attempt identity.
CREATE UNIQUE INDEX IF NOT EXISTS idx_llm_usage_attempt_id
    ON smart_bi_llm_usage (attempt_id) WHERE attempt_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_llm_usage_turn_id
    ON smart_bi_llm_usage (turn_id) WHERE turn_id IS NOT NULL;
-- Production is PostgreSQL 13 (no security_invoker). A view owned by the
-- unprivileged role is checked against that role's grants and RLS instead.
CREATE OR REPLACE VIEW smart_bi_ai_level_turns AS
SELECT factory_id, ai_scene, turn_id, actual_level, chain_version,
       min(ts) AS started_at,
       count(*) FILTER (WHERE provider = '__request__') AS request_attempts,
       count(*) FILTER (WHERE provider <> '__request__') AS provider_attempts,
       COALESCE(bool_and(usage_failed) FILTER (WHERE provider = '__request__'), bool_and(usage_failed)) AS failed,
       bool_or(cache_hit) AS cache_hit
FROM smart_bi_llm_usage
WHERE turn_id IS NOT NULL AND provider <> '__turn__'
GROUP BY factory_id, ai_scene, turn_id, actual_level, chain_version;
ALTER VIEW smart_bi_ai_level_turns OWNER TO smartbi_user;
