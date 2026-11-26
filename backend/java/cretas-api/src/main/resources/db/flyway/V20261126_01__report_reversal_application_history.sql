ALTER TABLE report_reversal_logs
    ADD COLUMN cancelled_by BIGINT,
    ADD COLUMN cancelled_at TIMESTAMP;

-- The old constraint implies this narrower index can be built before releasing it.
CREATE UNIQUE INDEX uq_reversal_batch_active
    ON report_reversal_logs (batch_id, reversal_scope)
    WHERE deleted_at IS NULL AND status IN ('PENDING', 'APPROVED');

ALTER TABLE report_reversal_logs DROP CONSTRAINT uq_reversal_batch;

COMMENT ON TABLE report_reversal_logs IS
    '整单撤回申请历史，batch_id/reversal_scope 在未结束申请中唯一';
