ALTER TABLE material_settlement_reversals
    ADD COLUMN IF NOT EXISTS production_plan_id VARCHAR(191),
    ADD COLUMN IF NOT EXISTS settlement_id VARCHAR(191),
    ADD COLUMN IF NOT EXISTS detail_id BIGINT,
    ADD COLUMN IF NOT EXISTS net_posted_qty NUMERIC(18,6),
    ADD COLUMN IF NOT EXISTS unstamped_report_qty NUMERIC(18,6),
    ADD COLUMN IF NOT EXISTS interim BOOLEAN;

CREATE UNIQUE INDEX IF NOT EXISTS uq_settlement_reversal_detail
    ON material_settlement_reversals (factory_id, detail_id);

-- The process sheet used to infer a report's plan may itself be removed by reversal.
CREATE TABLE IF NOT EXISTS settlement_reversal_report_coverage (
    reversal_id VARCHAR(36) NOT NULL REFERENCES material_settlement_reversals(id),
    consumption_id INTEGER NOT NULL,
    covered_qty NUMERIC(18,6) NOT NULL,
    PRIMARY KEY (reversal_id, consumption_id)
);

CREATE INDEX IF NOT EXISTS idx_process_sheet_rows_factory_batch
    ON process_sheet_rows (factory_id, batch_id);
