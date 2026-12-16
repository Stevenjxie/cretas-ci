CREATE TABLE IF NOT EXISTS cost_period_policy (
    factory_id varchar(191) PRIMARY KEY,
    mode char(1) NOT NULL CHECK (mode IN ('A','B','C')),
    freeze_pending boolean NOT NULL DEFAULT false,
    updated_by bigint NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS cost_period_policy_history (
    id bigserial PRIMARY KEY,
    factory_id varchar(191) NOT NULL,
    changed_by bigint NOT NULL,
    changed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    old_mode char(1) NOT NULL, new_mode char(1) NOT NULL,
    old_freeze_pending boolean NOT NULL, new_freeze_pending boolean NOT NULL
);

CREATE TABLE IF NOT EXISTS cost_period_adjustments (
    factory_id varchar(191) NOT NULL,
    entry_id varchar(64) NOT NULL,
    original_month date NOT NULL,
    posting_date date NOT NULL,
    voucher_id varchar(191),
    amount numeric(18,2) NOT NULL CHECK ((amount > 0 AND voucher_id IS NOT NULL) OR (amount = 0 AND voucher_id IS NULL)),
    PRIMARY KEY(factory_id,entry_id,original_month)
);

CREATE OR REPLACE VIEW cost_hard_locked_months AS
SELECT p.factory_id,make_date(p.year,p.month,1) month_start
FROM accounting_periods p WHERE p.deleted_at IS NULL AND p.status='CLOSED'
UNION
SELECT factory_id,date_trunc('month',voucher_date)::date FROM vouchers
WHERE deleted_at IS NULL AND status='POSTED' AND original_voucher_id IS NULL
  AND voucher_type='COST_CARRYOVER' AND source_business_type IS DISTINCT FROM 'VOUCHER_REVERSAL'
  AND source_business_type IS DISTINCT FROM 'COST_ADJUSTMENT'
UNION
SELECT x.factory_id,d::date FROM voucher_export_records x
CROSS JOIN LATERAL generate_series(date_trunc('month',x.period_start),date_trunc('month',x.period_end),interval '1 month') d
WHERE x.deleted_at IS NULL AND x.export_type IN ('INCOME_STATEMENT','SEQUENTIAL_LEDGER',
    'CHRONOLOGICAL_LEDGER','GENERAL_LEDGER','SUBSIDIARY_LEDGER','KINGDEE_IMPORT_TEMPLATE','VOUCHER','VOUCHERS');

CREATE OR REPLACE VIEW cost_locked_months AS
SELECT * FROM cost_hard_locked_months
UNION
SELECT p.factory_id,make_date(p.year,p.month,1)
FROM accounting_periods p JOIN cost_period_policy c ON c.factory_id=p.factory_id
WHERE p.deleted_at IS NULL AND p.status='PENDING_CLOSE' AND c.freeze_pending;

-- Keep the workflow link for audit, including after the approved price becomes effective.
CREATE OR REPLACE VIEW effective_semi_costs AS
SELECT a.*, i.unit AS valuation_unit
FROM pending_semi_cost_entries a
JOIN semi_finished_inventory i ON i.factory_id=a.factory_id AND i.id=a.stock_id
    AND i.intermediate_batch_no=a.anchor AND i.deleted_at IS NULL
    AND i.version>=a.effective_version AND i.unit_cost=a.unit_cost
WHERE a.workflow_id IS NULL OR EXISTS (
    SELECT 1 FROM approval_workflow_instances w WHERE w.factory_id=a.factory_id AND w.id=a.workflow_id
    AND w.business_entity_id=a.id AND w.status='APPROVED'
);
