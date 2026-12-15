SET LOCAL lock_timeout='3s';
CREATE INDEX IF NOT EXISTS idx_iti_target_batch ON internal_transfer_items (target_batch_id);
