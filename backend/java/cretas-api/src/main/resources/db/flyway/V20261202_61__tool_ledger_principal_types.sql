-- B397 (SEC-TOOL-PRINCIPAL-B397-1202): typed gateway principals.
--
-- Platform accounts (platform_admins) and factory users (users) are numbered independently, so the
-- gateway ledger now records who acted as principal_type + principal_id with an explicit type:
-- FACTORY_USER, PLATFORM_USER, SYSTEM_RUN_AS (plus the existing SERVICE / SYSTEM).
--
-- Both tables already carry principal_type VARCHAR(16) NOT NULL, and the replay locator
-- uk_tei_replay_locator already includes it, so the unique key is type-qualified as is:
--   (tenant_id, principal_type, principal_id, tool_name, descriptor_version, idempotency_key_hash)
--
-- Steve 12-01 ruling 2: every row written before B397 with the untyped value USER belongs to a
-- factory user. Rewriting them keeps replay compatible: the same factory user re-sending the same
-- idempotency key looks up FACTORY_USER and finds its original record, so nothing runs twice.
-- No FACTORY_USER row can exist before this migration, so the rewrite cannot collide with the key.
-- Rows a not-yet-upgraded slot writes as USER afterwards are matched by the application's legacy
-- lookup (ToolExecutionLedgerService.findLegacyUntyped), only for FACTORY_USER requests.

UPDATE tool_execution_audit_events
   SET principal_type = 'FACTORY_USER'
 WHERE principal_type = 'USER';

UPDATE tool_execution_idempotency
   SET principal_type = 'FACTORY_USER'
 WHERE principal_type = 'USER';

COMMENT ON COLUMN tool_execution_audit_events.principal_type IS
    'B397 principal namespace: FACTORY_USER | PLATFORM_USER | SYSTEM_RUN_AS | SERVICE | SYSTEM (legacy USER = FACTORY_USER)';
COMMENT ON COLUMN tool_execution_idempotency.principal_type IS
    'B397 principal namespace, part of uk_tei_replay_locator: FACTORY_USER | PLATFORM_USER | SYSTEM_RUN_AS | SERVICE | SYSTEM (legacy USER = FACTORY_USER)';
