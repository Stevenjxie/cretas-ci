-- Match material_batches and material_settlement_reversals. Keep historical values
-- as posted. Combine both scale changes in one rewrite and bound the lock wait.
SET LOCAL lock_timeout = '3s';
ALTER TABLE production_settlement_consumptions
    ALTER COLUMN quantity TYPE numeric(18,6),
    ALTER COLUMN available_before TYPE numeric(18,6);
