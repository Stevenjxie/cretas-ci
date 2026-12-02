-- B291: register a platform read intent for period inbound-flow totals. Existing intent rows retain their values.
INSERT INTO ai_intent_configs (
    id, intent_code, intent_name, intent_category, tool_name, description,
    sensitivity_level, priority, is_active, business_type, created_at, updated_at
)
VALUES (
    gen_random_uuid(), 'INVENTORY_INBOUND_PERIOD_SUMMARY', '期间入库流水汇总', 'QUERY',
    'inventory_inbound_summary',
    '按入库时间汇总一段期间的入库流水：原料入库（按入库日期）与成品生产入库分开，各自按单位分别合计数量并给出入库批次数，如本月入库重量、本月原料或成品入库多少公斤、今天入库了多少批。不需要批次号；不是当前库存余量或库存金额，也不列逐批明细。',
    'LOW', 95, true, 'FACTORY', NOW(), NOW()
)
ON CONFLICT (intent_code) DO NOTHING;
