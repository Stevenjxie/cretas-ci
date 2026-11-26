ALTER TABLE quality_return_orders
    DROP CONSTRAINT IF EXISTS chk_qro_status,
    DROP CONSTRAINT IF EXISTS chk_qro_target_type,
    ADD COLUMN IF NOT EXISTS resolution TEXT,
    ADD COLUMN IF NOT EXISTS resolved_at TIMESTAMP,
    ADD COLUMN IF NOT EXISTS resolved_by BIGINT;

ALTER TABLE quality_return_orders
    ADD CONSTRAINT chk_qro_status CHECK (status IN ('DRAFT', 'CONFIRMED', 'SHIPPED', 'CLOSED', 'VOIDED')),
    ADD CONSTRAINT chk_qro_target_type CHECK (target_type IN ('SUPPLIER', 'SUBCONTRACT', 'WORK_PROCESS'));
