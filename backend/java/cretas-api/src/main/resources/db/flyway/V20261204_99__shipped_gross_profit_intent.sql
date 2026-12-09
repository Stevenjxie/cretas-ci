UPDATE ai_intent_configs SET description = '读取已过账会计凭证生成的利润表与净利润。一般毛利和毛利率使用发货毛利工具；明确指定销售订单明细时使用销售额与毛利汇总。'
WHERE intent_code = 'INCOME_STATEMENT_QUERY' AND deleted_at IS NULL;
UPDATE ai_intent_configs SET description = '明确要求销售订单明细时查询销售额、成本和毛利；一般毛利使用发货毛利工具，利润表与净利润使用已过账利润表。'
WHERE intent_code = 'REPORT_SALES_MARGIN_SUMMARY' AND deleted_at IS NULL;
UPDATE ai_intent_configs SET description = '明确查询指定产品、SKU、产品排行或目录价理论毛利；一般发货毛利与毛利率使用发货毛利工具。'
WHERE intent_code = 'SKU_GROSS_MARGIN' AND deleted_at IS NULL;
