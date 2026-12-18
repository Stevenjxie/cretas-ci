-- SYS1218-14: 抽样量可按数量、重量等单位记录；历史记录保持 NULL。
ALTER TABLE quality_inspections
    ADD COLUMN IF NOT EXISTS sample_unit VARCHAR(32);
