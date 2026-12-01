-- AI-LLM-TOOLS-P01-1130 L2 (4): AI 审计日志补 模型 / token / 调用的工具 / 各段耗时。
--
-- 全部可空: 空 = 本轮不知道 (没调模型、缓存命中、供应商没回 usage), 不写 0。总耗时沿用 response_time_ms。
-- tool_calls:    JSON 数组 [{"tool":..,"ms":..,"status":..}], 没调工具为空。
-- stage_timings: JSON 对象 段名 -> 毫秒 (aiServiceMs / pythonMs / llmMs / toolsMs), 值为 null = 该段没量到。
--
-- 回滚: 列留着无害 (实体不读也不影响旧代码); 必要时 ALTER TABLE ai_audit_logs DROP COLUMN ...。
ALTER TABLE IF EXISTS ai_audit_logs
    ADD COLUMN IF NOT EXISTS model_provider VARCHAR(100),
    ADD COLUMN IF NOT EXISTS model_name VARCHAR(200),
    ADD COLUMN IF NOT EXISTS input_tokens INTEGER,
    ADD COLUMN IF NOT EXISTS output_tokens INTEGER,
    ADD COLUMN IF NOT EXISTS tool_calls TEXT,
    ADD COLUMN IF NOT EXISTS stage_timings TEXT;
