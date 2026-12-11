CREATE TABLE IF NOT EXISTS material_settlement_reversals (
    id VARCHAR(36) PRIMARY KEY,
    factory_id VARCHAR(64) NOT NULL,
    material_type_id VARCHAR(191) NOT NULL,
    batch_id VARCHAR(191) NOT NULL,
    posted_at TIMESTAMP NOT NULL,
    reversed_at TIMESTAMP NOT NULL,
    posted_qty NUMERIC(18,6) NOT NULL,
    restored_qty NUMERIC(18,6) NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_material_settlement_reversal_scope
    ON material_settlement_reversals (factory_id, material_type_id);
