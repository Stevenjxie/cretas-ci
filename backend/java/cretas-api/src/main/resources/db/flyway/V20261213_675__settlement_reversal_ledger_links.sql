ALTER TABLE material_settlement_reversals
    ADD COLUMN IF NOT EXISTS production_plan_id VARCHAR(191),
    ADD COLUMN IF NOT EXISTS settlement_id VARCHAR(191),
    ADD COLUMN IF NOT EXISTS detail_id BIGINT,
    ADD COLUMN IF NOT EXISTS net_posted_qty NUMERIC(18,6),
    ADD COLUMN IF NOT EXISTS consumption_id INTEGER,
    ADD COLUMN IF NOT EXISTS covered_qty NUMERIC(18,6),
    ADD COLUMN IF NOT EXISTS interim BOOLEAN;

CREATE UNIQUE INDEX IF NOT EXISTS uq_settlement_reversal_detail
    ON material_settlement_reversals (factory_id, detail_id);

CREATE UNIQUE INDEX IF NOT EXISTS uq_settlement_reversal_report_stamp
    ON material_settlement_reversals (factory_id, consumption_id, posted_at);

CREATE INDEX IF NOT EXISTS idx_process_sheet_rows_factory_batch
    ON process_sheet_rows (factory_id, batch_id);
