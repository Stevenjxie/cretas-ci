-- @write-intent-required-permission replace-standard-finance-payment
-- Limit AI payment confirmation to finance. Preserve custom gates and deleted configurations.
-- Rollback only the saved IDs still carrying this migration's value after checking later edits.
CREATE TABLE IF NOT EXISTS ai_payment_permission_bak_20261215 AS
SELECT id, required_permission AS old_required_permission
FROM ai_intent_configs
WHERE intent_code = 'FINANCE_PAYMENT_RECORD' AND tool_name = 'finance_payment_record'
  AND deleted_at IS NULL
  AND COALESCE(btrim(required_permission), '') IN ('', 'finance:read_write,sales:read_write');

UPDATE ai_intent_configs c
SET required_permission = p.new_required_permission, updated_at = NOW()
FROM ai_payment_permission_bak_20261215 b
CROSS JOIN (VALUES ('FINANCE_PAYMENT_RECORD', 'finance:read_write'))
    AS p(intent_code, new_required_permission)
WHERE c.id = b.id
  AND c.intent_code = p.intent_code
  AND c.tool_name = 'finance_payment_record'
  AND c.deleted_at IS NULL
  AND c.required_permission IS NOT DISTINCT FROM b.old_required_permission
  AND COALESCE(btrim(c.required_permission), '') IN ('', 'finance:read_write,sales:read_write');
