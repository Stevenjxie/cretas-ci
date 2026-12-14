-- Only replace the platform default shipped in V20261214_6758. Preserve tenant edits.
UPDATE ai_intent_configs
SET description = '撤回本人尚未开始的请假申请，包括已批准的假期。可按请假日期或单号查找，多条时先选择，预览后确认。不能替同事撤回。', updated_at = NOW()
WHERE factory_id IS NULL AND deleted_at IS NULL
  AND intent_code = 'HR_LEAVE_WITHDRAW' AND tool_name = 'hr_leave_withdraw'
  AND description = '撤回本人尚未开始的请假申请，包括已批准的假期。须提供请假单号，预览后确认。不能替同事撤回。';
