-- B291: finished-goods inbound ledger + platform read intent for period inbound-flow totals.

-- 1) One row per finished-goods inbound: a new finished-goods batch, or an extra receipt added to an existing
--    batch. Written in the same transaction as the quantity change (FinishedGoodsInboundLedgerService, MANDATORY).
--    No backfill: periods before the first row are answered as "not available", never reconstructed.
CREATE TABLE IF NOT EXISTS finished_goods_inbound_ledger (
    id                      BIGSERIAL PRIMARY KEY,
    factory_id              VARCHAR(191)   NOT NULL,
    finished_goods_batch_id VARCHAR(191)   NOT NULL,
    batch_number            VARCHAR(64),
    product_type_id         VARCHAR(191),
    quantity                NUMERIC(15, 4) NOT NULL,
    unit                    VARCHAR(20)    NOT NULL,
    source_type             VARCHAR(40)    NOT NULL,
    source_ref_type         VARCHAR(50),
    source_ref_id           VARCHAR(191),
    occurred_at             TIMESTAMP      NOT NULL,
    created_by              BIGINT,
    created_at              TIMESTAMP      NOT NULL DEFAULT NOW(),
    deleted_at              TIMESTAMP      NULL,
    CONSTRAINT ck_fgil_quantity_nonzero CHECK (quantity <> 0),
    CONSTRAINT ck_fgil_source_type CHECK (source_type IN (
        'PRODUCTION_RECEIPT', 'PRODUCTION_RECEIPT_APPEND', 'OUTSOURCE_RECEIPT', 'SALES_RETURN_IN',
        'TRANSFER_IN', 'QUARANTINE_IN', 'OPENING', 'MANUAL_CREATE'))
);

CREATE INDEX IF NOT EXISTS idx_fgil_factory_occurred
    ON finished_goods_inbound_ledger (factory_id, occurred_at);
CREATE INDEX IF NOT EXISTS idx_fgil_factory_batch
    ON finished_goods_inbound_ledger (factory_id, finished_goods_batch_id);

-- 2) Register the platform read intent. Existing intent rows retain their values.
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
