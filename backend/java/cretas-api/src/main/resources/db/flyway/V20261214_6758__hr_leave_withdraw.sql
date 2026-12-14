-- Same self-service permissions and factory opt-out as HR_LEAVE_SUBMIT.
-- @write-intent-required-permission
WITH permissions(intent_code, required_permission) AS (
    VALUES ('HR_LEAVE_WITHDRAW', 'hr:read,hr:leave_submit_self,hr:read_write')
)
INSERT INTO ai_intent_configs (
    id, intent_code, intent_name, intent_category, business_type, tool_name, sensitivity_level,
    keywords, description, priority, is_active, required_permission, created_at, updated_at
)
VALUES (
    gen_random_uuid(), 'HR_LEAVE_WITHDRAW', '撤回本人请假', 'DATA_OPERATION', 'COMMON',
    'hr_leave_withdraw', 'HIGH', '[]'::jsonb,
    '撤回本人尚未开始的请假申请，包括已批准的假期。须提供请假单号，预览后确认。不能替同事撤回。', 90, true,
    (SELECT required_permission FROM permissions WHERE intent_code = 'HR_LEAVE_WITHDRAW'), NOW(), NOW()
) ON CONFLICT DO NOTHING;

-- Keep the original debit and record its reversal under the same leave id.
ALTER TABLE comp_time_ledger_entries DROP CONSTRAINT IF EXISTS ck_comptime_ledger_source_type;
ALTER TABLE comp_time_ledger_entries ADD CONSTRAINT ck_comptime_ledger_source_type
    CHECK (source_type IN ('OT_APPROVED', 'LEAVE_APPROVED', 'MANUAL_ADJUST', 'LEAVE_CANCELLED'));
