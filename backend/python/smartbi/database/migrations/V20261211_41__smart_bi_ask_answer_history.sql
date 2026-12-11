-- B335: SmartBI ask-data answers (text + charts + cache tier + feedback) survive a
-- page refresh for the same authenticated user, factory and chat session.
--
-- Ownership key is (factory_id, user_id, session_id); every read filters all three.
-- price_specs records which price policies the writer held when the answer was
-- stored; the read path re-checks the caller's current price permission and
-- masks amounts when the caller no longer holds every recorded policy.
-- Rows expire after 7 days and are then deleted by the half-hourly pruner
-- (smartbi.services.ask_answer_history.prune_expired, started in main.py).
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
-- Same shape as B655 (V20261211_01) gives smart_bi_chat_session; this table is not in
-- that migration's list, so the policy is complete here and either order works.
-- * Owner branch: a real factory id only. Unset, empty, __internal__, platform and
--   __platform__ match nothing (unset -> NULL -> no row).
-- * Pruner branch: app.factory_id = '__platform__' together with
--   app.smartbi_platform_scope = 'on' can see and delete EXPIRED rows only.
--   WITH CHECK has no pruner branch: that scope can never insert or rewrite a row.
DROP POLICY IF EXISTS tenant_isolation ON smart_bi_ask_answer_history;
CREATE POLICY tenant_isolation ON smart_bi_ask_answer_history FOR ALL
    USING (
        (lower(btrim(current_setting('app.factory_id', true)))
             NOT IN ('', '__internal__', 'platform', '__platform__')
         AND factory_id = current_setting('app.factory_id', true))
        OR (current_setting('app.factory_id', true) = '__platform__'
            AND current_setting('app.smartbi_platform_scope', true) = 'on'
            AND expires_at < now())
    )
    WITH CHECK (
        lower(btrim(current_setting('app.factory_id', true)))
            NOT IN ('', '__internal__', 'platform', '__platform__')
        AND factory_id = current_setting('app.factory_id', true)
    );

GRANT SELECT, INSERT, UPDATE, DELETE ON smart_bi_ask_answer_history TO smartbi_user;
