ALTER TABLE production_batches
    ADD COLUMN settlement_reversal_log_id BIGINT,
    ADD COLUMN replacement_batch_id BIGINT,
    ADD COLUMN replacement_settlement_number INTEGER;

CREATE UNIQUE INDEX uq_production_batch_awaiting_resettlement
    ON production_batches (factory_id, production_plan_id)
    WHERE deleted_at IS NOT NULL AND settlement_reversal_log_id IS NOT NULL
        AND replacement_settlement_number IS NULL;
