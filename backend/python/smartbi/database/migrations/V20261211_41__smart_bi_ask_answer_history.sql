-- B335: SmartBI ask-data answers (text + charts + cache tier + feedback) survive a
-- page refresh for the same authenticated user, factory and chat session.
--
-- Ownership key is (factory_id, user_id, session_id); every read filters all three.
-- price_specs records which price policies the writer held when the answer was
-- stored; the read path re-checks the caller's current price permission and
-- masks amounts when the caller no longer holds every recorded policy.
-- Forward-only and idempotent.
CREATE TABLE IF NOT EXISTS smart_bi_ask_answer_history (
    factory_id   VARCHAR(50)  NOT NULL CHECK (factory_id <> ''),
    user_id      BIGINT       NOT NULL CHECK (user_id > 0),
    session_id   VARCHAR(64)  NOT NULL,
    message_id   VARCHAR(80)  NOT NULL,
    seq          INTEGER      NOT NULL CHECK (seq >= 0),
    payload      JSONB        NOT NULL,
    price_specs  TEXT[]       NOT NULL DEFAULT '{}',
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at   TIMESTAMPTZ  NOT NULL DEFAULT now() + INTERVAL '7 days',
    PRIMARY KEY (factory_id, user_id, session_id, message_id)
);

CREATE INDEX IF NOT EXISTS idx_smart_bi_ask_answer_history_expires
    ON smart_bi_ask_answer_history (expires_at);

ALTER TABLE smart_bi_ask_answer_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE smart_bi_ask_answer_history FORCE ROW LEVEL SECURITY;
-- Strict form: an unset or empty app.factory_id matches nothing (NULLIF -> NULL).
DROP POLICY IF EXISTS tenant_isolation ON smart_bi_ask_answer_history;
CREATE POLICY tenant_isolation ON smart_bi_ask_answer_history FOR ALL
    USING (factory_id = NULLIF(current_setting('app.factory_id', true), ''))
    WITH CHECK (factory_id = NULLIF(current_setting('app.factory_id', true), ''));

GRANT SELECT, INSERT, UPDATE, DELETE ON smart_bi_ask_answer_history TO smartbi_user;
