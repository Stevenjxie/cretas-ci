-- @write-intent-required-permission restore-standard-finance-payment
-- Rollback after checking the backup and confirming exactly one matching default:
-- UPDATE ai_intent_configs c SET required_permission = b.old_required_permission, updated_at = NOW()
-- FROM ai_payment_permission_bak_20261216 b
-- WHERE c.id = b.id AND b.old_required_permission = 'finance:read_write'
--   AND c.intent_code = 'FINANCE_PAYMENT_RECORD' AND c.tool_name = 'finance_payment_record'
--   AND c.factory_id IS NULL AND c.deleted_at IS NULL
--   AND c.required_permission = 'finance:read_write,sales:read_write';
-- Restore only the global default changed by 6784. Keep tenant overrides and custom gates.
CREATE TABLE IF NOT EXISTS ai_payment_permission_bak_20261216 AS
SELECT c.id, c.required_permission AS old_required_permission
FROM ai_intent_configs c
JOIN ai_payment_permission_bak_20261215 previous ON previous.id = c.id
WHERE c.intent_code = 'FINANCE_PAYMENT_RECORD' AND c.tool_name = 'finance_payment_record'
  AND c.factory_id IS NULL AND c.deleted_at IS NULL
  AND c.required_permission = 'finance:read_write';

UPDATE ai_intent_configs c
SET required_permission = p.new_required_permission, updated_at = NOW()
FROM ai_payment_permission_bak_20261216 b
CROSS JOIN (VALUES ('FINANCE_PAYMENT_RECORD', 'finance:read_write,sales:read_write'))
    AS p(intent_code, new_required_permission)
WHERE c.id = b.id
  AND c.intent_code = p.intent_code
  AND c.tool_name = 'finance_payment_record'
  AND c.factory_id IS NULL AND c.deleted_at IS NULL
  AND c.required_permission = b.old_required_permission
  AND c.required_permission = 'finance:read_write';
