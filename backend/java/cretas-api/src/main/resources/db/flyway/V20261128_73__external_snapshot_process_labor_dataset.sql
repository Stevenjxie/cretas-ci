-- LSM-PROC-COST-1128: 黑湖工单按工序人工 (project_cost_detail 的人工行) 作为第 4 个快照数据集。
ALTER TABLE external_source_snapshots
    DROP CONSTRAINT ck_ess_dataset,
    ADD CONSTRAINT ck_ess_dataset CHECK (dataset IN ('report_output', 'project_cost', 'production_issue', 'project_cost_process'));
