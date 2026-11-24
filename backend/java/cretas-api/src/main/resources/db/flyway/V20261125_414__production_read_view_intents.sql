-- B414: register read views while preserving any existing intent configuration.
INSERT INTO ai_intent_configs (
    id, intent_code, intent_name, intent_category, tool_name, sensitivity_level,
    keywords, description, priority, is_active, business_type, created_at, updated_at
)
VALUES
    (gen_random_uuid(), 'PRODUCTION_BATCH_COUNT_QUERY', '生产批次数', 'QUERY', 'production_batch_count', 'LOW',
     '[]'::jsonb, '按创建日期统计批次数，不含已取消、内部在制和软删；批次页全部列表包含已取消和内部在制。', 90, TRUE, 'FACTORY', NOW(), NOW()),
    (gen_random_uuid(), 'PRODUCTION_LINE_OUTPUT_RANK', '实际产线产出排行', 'QUERY', 'production_line_output_rank', 'LOW',
     '[]'::jsonb, '按实际开工排程所属产线排行，统计指定完工日期内的合格产出，同单位内比较。', 90, TRUE, 'FACTORY', NOW(), NOW()),
    (gen_random_uuid(), 'PRODUCTION_PLAN_OPEN_LIST', '未完成生产计划', 'QUERY', 'production_plan_open_list', 'LOW',
     '[]'::jsonb, '查询当前可见未完成生产计划，含已计划、待处理、进行中、暂停；不含草稿、已完成、取消和已完工待撤回审批。', 90, TRUE, 'FACTORY', NOW(), NOW())
ON CONFLICT (intent_code) DO NOTHING;
