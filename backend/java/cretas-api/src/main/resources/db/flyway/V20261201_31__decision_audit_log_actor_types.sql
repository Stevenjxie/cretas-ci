-- SEC-APPROVAL-NODE-1201 R6: decision_audit_logs.executor_id / approver_id hold a bare number, but platform
-- admins and factory users live in different tables and may share an id (see AuthenticatedActorType and
-- FactoryActivationExecution.*_actor_type). Every match by id ("my requests", self-approval, name lookup)
-- must also match the actor type. Rows written before this migration were all factory users.
-- Constant defaults are metadata-only in PG 11+, so this does not rewrite the table.
SET LOCAL lock_timeout = '5s';

ALTER TABLE decision_audit_logs
    ADD COLUMN IF NOT EXISTS executor_actor_type VARCHAR(32) NOT NULL DEFAULT 'FACTORY_USER',
    ADD COLUMN IF NOT EXISTS approver_actor_type VARCHAR(32) NOT NULL DEFAULT 'FACTORY_USER';
