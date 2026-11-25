-- B413: register a platform read intent. Existing factory intent rows retain their values.
INSERT INTO ai_intent_configs (
    id, intent_code, intent_name, intent_category, tool_name, description,
    sensitivity_level, priority, is_active, business_type, created_at, updated_at
)
VALUES (
    gen_random_uuid(), 'PURCHASE_ORDER_PERIOD_SUMMARY', '采购订单期间金额汇总', 'PROCUREMENT',
    'purchase_order_period_summary',
    '按下单日期 orderDate（含首尾日）统计本厂向供应商下的采购订单总数和未税下单金额。适用于查询期间采购订单金额。收货、应付、付款使用对应的业务能力；列表和仅查单数由采购订单查询处理。',
    'LOW', 95, true, 'FACTORY', NOW(), NOW()
)
ON CONFLICT (intent_code) DO NOTHING;
