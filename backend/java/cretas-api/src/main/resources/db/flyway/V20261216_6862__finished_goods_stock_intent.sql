-- Module read includes read_write (PermissionServiceImpl.checkAction).
-- Keep the platform row independent of factory-specific configurations.
INSERT INTO ai_intent_configs (
    id, factory_id, intent_code, intent_name, intent_category, sensitivity_level,
    quota_cost, keywords, required_roles, required_permission, required_entities,
    priority, description, tool_name, semantic_domain, semantic_action,
    semantic_object, business_type, is_active, created_at, updated_at
)
SELECT gen_random_uuid()::text, NULL, 'REPORT_FINISHED_GOODS_STOCK', '成品库存', 'REPORT', 'LOW',
       1, '[]'::jsonb, NULL, 'sales:read,inventory:read,quality:read', '[]',
       90, '查询当前成品库存的批次、货权、可用数量与待检或冻结数量。', 'report_finished_goods_stock',
       'WAREHOUSE', 'QUERY', 'FINISHED_GOODS', 'FACTORY', TRUE, NOW(), NOW()
WHERE NOT EXISTS (
    SELECT 1 FROM ai_intent_configs
    WHERE intent_code = 'REPORT_FINISHED_GOODS_STOCK' AND factory_id IS NULL
)
ON CONFLICT DO NOTHING;
