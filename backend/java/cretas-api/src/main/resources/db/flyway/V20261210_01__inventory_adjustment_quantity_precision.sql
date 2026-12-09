-- Match the six-decimal raw-material stock quantities without recalculating history.
-- Historical gifts remain NULL: their original quantity cannot be inferred safely.
ALTER TABLE IF EXISTS material_batches
    ADD COLUMN IF NOT EXISTS original_receipt_quantity numeric(18,6);

ALTER TABLE IF EXISTS material_batch_adjustments
    ALTER COLUMN adjustment_quantity TYPE numeric(18,6),
    ALTER COLUMN quantity_before TYPE numeric(18,6),
    ALTER COLUMN quantity_after TYPE numeric(18,6);

ALTER TABLE IF EXISTS factory_stocktake_items
    ALTER COLUMN system_qty TYPE numeric(18,6),
    ALTER COLUMN actual_qty TYPE numeric(18,6),
    ALTER COLUMN difference_qty TYPE numeric(18,6);

ALTER TABLE IF EXISTS wastage_reports
    ALTER COLUMN wastage_qty TYPE numeric(18,6);

ALTER TABLE IF EXISTS disposal_records
    ALTER COLUMN disposal_quantity TYPE numeric(18,6);
