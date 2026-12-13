-- Fixed defaults need no tenant-level grant rows. A factory's future opt-out is a live
-- enabled=false override, with the same tenant/role/intent key and audit fields as grants.
ALTER TABLE ai_frontline_intent_grants
    ADD COLUMN IF NOT EXISTS enabled BOOLEAN NOT NULL DEFAULT TRUE;

-- Change only standard leave-submit configurations. Preserve distinct custom permissions.
-- The new value ADDS hr:leave_submit_self and keeps hr:read, so roles with HR read-only that could
-- already file their own leave through AI (dispatcher, workshop supervisor, factory-configured) still can.
-- Re-runnable: the backup table is kept from the first run and the UPDATE only touches rows that still
-- carry the saved old value.
-- @write-intent-required-permission replace-standard-hr-leave
-- Rollback: restore the saved permission where the row still carries this migration's value.
-- Dropping enabled also discards post-release opt-outs. Before dropping it, archive the
-- false rows and delete them so a legacy binary cannot read an opt-out as an explicit grant.
CREATE TABLE IF NOT EXISTS ai_leave_submit_permission_bak_20261211 AS
SELECT id, required_permission AS old_required_permission
FROM ai_intent_configs
WHERE intent_code = 'HR_LEAVE_SUBMIT' AND tool_name = 'hr_leave_submit'
  AND deleted_at IS NULL
  AND COALESCE(btrim(required_permission), '') IN ('', 'hr:read,hr:read_write');

UPDATE ai_intent_configs c
SET required_permission = p.new_required_permission, updated_at = NOW()
FROM ai_leave_submit_permission_bak_20261211 b
CROSS JOIN (VALUES ('HR_LEAVE_SUBMIT', 'hr:read,hr:leave_submit_self,hr:read_write'))
    AS p(intent_code, new_required_permission)
WHERE c.id = b.id
  AND c.intent_code = p.intent_code
  AND c.tool_name = 'hr_leave_submit'
  AND c.deleted_at IS NULL
  AND c.required_permission IS NOT DISTINCT FROM b.old_required_permission
  AND COALESCE(btrim(c.required_permission), '') IN ('', 'hr:read,hr:read_write');
