-- PORT-R5A-TRADE-1204: description text only, for three existing intents. No rows are inserted,
-- activated or restored; tool_name is untouched. The text is the same as factory-intent-catalog.json.
UPDATE ai_intent_configs SET description = '读取已过账会计凭证生成的利润表与净利润。一般毛利、毛利率使用发货毛利工具；明确指定销售订单明细时使用销售额与毛利汇总。'
WHERE intent_code = 'INCOME_STATEMENT_QUERY' AND deleted_at IS NULL;
UPDATE ai_intent_configs SET description = '明确要求业务系统销售订单明细时，查询销售额、成本、毛利、毛利率与成本覆盖率。一般毛利问法使用发货毛利；利润表与净利润使用已过账利润表。指定销售渠道须保留渠道条件。'
WHERE intent_code = 'REPORT_SALES_MARGIN_SUMMARY' AND deleted_at IS NULL;
UPDATE ai_intent_configs SET description = '明确查询指定产品、SKU、产品排行或目录价理论毛利；一般发货毛利与毛利率使用发货毛利工具。'
WHERE intent_code = 'SKU_GROSS_MARGIN' AND deleted_at IS NULL;
