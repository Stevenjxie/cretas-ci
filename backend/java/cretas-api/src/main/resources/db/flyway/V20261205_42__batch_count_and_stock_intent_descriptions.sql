-- Platform intent descriptions only; tenant overrides and permissions are unchanged.
UPDATE ai_intent_configs
SET description = CASE intent_code
    WHEN 'REPORT_PRODUCTION' THEN '查询生产报表，汇总指定时期的产出数量或重量，不统计生产批次数。'
    WHEN 'PRODUCTION_BATCH_COUNT_QUERY' THEN '按批次创建时间统计指定时期的生产批次数量，不是产出数量或重量。'
    WHEN 'REPORT_INVENTORY' THEN '查询当前总体库存水平和库存汇总，包括各物料或产品的库存数量。'
    WHEN 'MATERIAL_BATCH_QUERY' THEN '查询原料批次明细列表及各批次状态、数量，可按原料或批次筛选。'
END, updated_at = NOW()
WHERE factory_id IS NULL AND deleted_at IS NULL
  AND intent_code IN ('REPORT_PRODUCTION', 'PRODUCTION_BATCH_COUNT_QUERY', 'REPORT_INVENTORY', 'MATERIAL_BATCH_QUERY');

-- Examples are embedded by the Python NULL-vector backfill after startup.
INSERT INTO ai_intent_examples (intent_code, example_text, source) VALUES
 ('PRODUCTION_BATCH_COUNT_QUERY', '今天生产了几批', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '本月生产了多少批', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '本期一共建了几个生产批次', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '这个月生产批次有多少个', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '昨天做了多少批产品', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '这周开了几批生产', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '上个月生产批次数是多少', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '统计一下今天的生产批次数', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '这段时间总共安排了多少生产批次', 'MIGRATION_1205'),
 ('PRODUCTION_BATCH_COUNT_QUERY', '本年度创建了多少生产批次', 'MIGRATION_1205'),
 ('REPORT_INVENTORY', '现在库存还有多少', 'MIGRATION_1205'),
 ('REPORT_INVENTORY', '看看目前整体库存情况', 'MIGRATION_1205'),
 ('REPORT_INVENTORY', '现在各类货物库存总量是多少', 'MIGRATION_1205')
ON CONFLICT (intent_code, example_text) DO NOTHING;
