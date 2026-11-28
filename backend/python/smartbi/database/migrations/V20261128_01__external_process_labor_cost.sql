-- LSM-PROC-COST-1128: 黑湖工单人工按工序拆分 (来源 project_cost_detail 的 costType=2 人工行)。
-- 材料行没有工序名, 不按工序拆。labor_amount 已在 ETL 里舍入到分, 舍入差放在最后一道工序,
-- 同一工单各工序之和 = 工单人工。工时缺失或为 0 存 NULL, 不存 0。
CREATE TABLE fact_external_work_order_process_cost (
    factory_id            VARCHAR(50) NOT NULL,
    source_system         VARCHAR(30) NOT NULL,
    work_order_code       TEXT NOT NULL,
    process_name          TEXT NOT NULL,
    process_seq           INTEGER NOT NULL CHECK (process_seq >= 1),
    labor_amount          NUMERIC(18, 2) NOT NULL,
    source_labor_amount   NUMERIC NOT NULL,
    duration_seconds      NUMERIC CHECK (duration_seconds IS NULL OR duration_seconds > 0),
    detail_count          INTEGER NOT NULL CHECK (detail_count >= 1),
    snapshot_id           BIGINT NOT NULL,
    snapshot_collected_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (factory_id, source_system, work_order_code, process_name),
    UNIQUE (factory_id, source_system, work_order_code, process_seq)
);

ALTER TABLE fact_external_work_order_process_cost ENABLE ROW LEVEL SECURITY;
ALTER TABLE fact_external_work_order_process_cost FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation ON fact_external_work_order_process_cost FOR ALL
    USING (factory_id = current_setting('app.factory_id', true))
    WITH CHECK (factory_id = current_setting('app.factory_id', true));

ALTER TABLE external_cost_snapshot_state DROP CONSTRAINT external_cost_snapshot_state_dataset_check;
ALTER TABLE external_cost_snapshot_state ADD CONSTRAINT external_cost_snapshot_state_dataset_check
    CHECK (dataset IN ('project_cost', 'production_issue', 'project_cost_process'));

GRANT SELECT, INSERT, UPDATE, DELETE ON fact_external_work_order_process_cost TO smartbi_user;
