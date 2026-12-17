-- Historical rows and non-turn audits have unknown reply metadata.
ALTER TABLE ai_audit_logs
    ADD COLUMN IF NOT EXISTS corr_id varchar(100),
    ADD COLUMN IF NOT EXISTS reply_type varchar(16),
    ADD COLUMN IF NOT EXISTS reply_length integer,
    ADD COLUMN IF NOT EXISTS degraded_reason varchar(32);
