-- AI-TURN-AUDIT-ROW-1202: AI 问答主路径 (/execute 与 /execute/stream) 每轮落一行 ai_audit_logs,
-- question_type = 'AI_TURN', 意图码记在新列 intent_code (question_type 只有 20 位且另有含义)。
--
-- 可空: 只有 AI_TURN 行填; 旧行与 AI 分析请求行为空; 本轮没识别出意图也为空, 不写占位。
-- 用量统计 (AIAuditLogRepository 的计数/比率/均值/按类型/活跃用户) 排除 question_type = 'AI_TURN', 口径不变。
--
-- 回滚: 列留着无害 (旧代码不读); 必要时 ALTER TABLE ai_audit_logs DROP COLUMN intent_code。
ALTER TABLE IF EXISTS ai_audit_logs
    ADD COLUMN IF NOT EXISTS intent_code VARCHAR(100);
