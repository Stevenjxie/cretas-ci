-- Unsigned CHAT candidates. No FK or write path to the teacher/cache table.
CREATE TABLE IF NOT EXISTS smart_bi_student_candidates (
    factory_id text NOT NULL CHECK (lower(btrim(factory_id)) NOT IN ('','platform','__internal__','__platform__')),
    sample_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    turn_digest bytea NOT NULL,
    input_digest bytea NOT NULL,
    task_type text NOT NULL DEFAULT 'chat_qa' CHECK (task_type = 'chat_qa'),
    slot text NOT NULL DEFAULT 'insights' CHECK (slot = 'insights'),
    template_version text NOT NULL DEFAULT 'chat-general-text-v2',
    policy_version text NOT NULL DEFAULT 'jwt-sales-or-finance-v1',
    training_rule text NOT NULL,
    input_text text NOT NULL CHECK (length(btrim(input_text)) > 0),
    student_output text NOT NULL CHECK (length(btrim(student_output)) > 0),
    student_served_by text NOT NULL,
    student_provenance text NOT NULL DEFAULT 'local_served' CHECK (student_provenance = 'local_served'),
    teacher_output text CHECK (teacher_output IS NULL),
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL DEFAULT now() + interval '168 hours',
    CHECK (expires_at <= created_at + interval '168 hours'),
    CHECK (octet_length(input_text) + octet_length(student_output) <= 8192),
    UNIQUE (factory_id, turn_digest)
);
CREATE INDEX IF NOT EXISTS student_candidate_expiry ON smart_bi_student_candidates(expires_at);
ALTER TABLE smart_bi_student_candidates ENABLE ROW LEVEL SECURITY;
ALTER TABLE smart_bi_student_candidates FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS student_owner ON smart_bi_student_candidates;
CREATE POLICY student_owner ON smart_bi_student_candidates
    USING (factory_id = current_setting('app.factory_id', true) AND expires_at > now())
    WITH CHECK (factory_id = current_setting('app.factory_id', true) AND expires_at > now());
DROP POLICY IF EXISTS student_expired ON smart_bi_student_candidates;
CREATE POLICY student_expired ON smart_bi_student_candidates
    USING (current_setting('app.factory_id', true) = '__platform__'
           AND current_setting('app.smartbi_platform_scope', true) = 'on' AND expires_at <= now())
    WITH CHECK (false);

-- Only aggregate counts, independent of row expiry and consent withdrawal.
CREATE TABLE IF NOT EXISTS smart_bi_student_daily (
    budget_day date NOT NULL, factory_id text NOT NULL, used integer NOT NULL,
    PRIMARY KEY (budget_day, factory_id), CHECK (used BETWEEN 1 AND 5)
);
ALTER TABLE smart_bi_student_daily ENABLE ROW LEVEL SECURITY;
ALTER TABLE smart_bi_student_daily FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS student_budget_owner ON smart_bi_student_daily;
CREATE POLICY student_budget_owner ON smart_bi_student_daily
    USING (factory_id = current_setting('app.factory_id', true));
CREATE TABLE IF NOT EXISTS smart_bi_student_total (
    budget_day date PRIMARY KEY, used integer NOT NULL CHECK (used BETWEEN 1 AND 25)
);
GRANT SELECT, INSERT, DELETE ON smart_bi_student_candidates TO smartbi_user;
GRANT SELECT, INSERT, UPDATE ON smart_bi_student_daily, smart_bi_student_total TO smartbi_user;

-- Consent administration can run with no request tenant. Scope deletion to OLD only.
CREATE OR REPLACE FUNCTION purge_unsigned_student() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE previous_scope text := current_setting('app.factory_id', true);
BEGIN
    IF TG_OP = 'DELETE' OR NEW.factory_id IS DISTINCT FROM OLD.factory_id
       OR NEW.withdrawn_at IS NOT NULL OR NEW.consent_scope IS DISTINCT FROM 'shared_anon' THEN
        PERFORM set_config('app.factory_id', OLD.factory_id, true);
        DELETE FROM smart_bi_student_candidates WHERE factory_id = OLD.factory_id;
        PERFORM set_config('app.factory_id', coalesce(previous_scope, ''), true);
    END IF;
    RETURN NULL;
END $$;
DROP TRIGGER IF EXISTS student_consent_revoked ON training_consent;
CREATE TRIGGER student_consent_revoked AFTER UPDATE OR DELETE ON training_consent
    FOR EACH ROW EXECUTE FUNCTION purge_unsigned_student();
