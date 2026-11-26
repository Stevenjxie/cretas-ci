CREATE TABLE quality_defect_items (
    id UUID PRIMARY KEY,
    factory_id VARCHAR(50) NOT NULL REFERENCES factories(id),
    code VARCHAR(30) NOT NULL,
    name VARCHAR(80) NOT NULL,
    category VARCHAR(60),
    work_process_ids JSONB NOT NULL DEFAULT '[]',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    status_reason VARCHAR(40),
    status_note VARCHAR(500),
    status_changed_by BIGINT NOT NULL,
    status_changed_at TIMESTAMP NOT NULL,
    CONSTRAINT uq_quality_defect_item_factory_code UNIQUE (factory_id, code),
    CONSTRAINT uq_quality_defect_item_factory_id UNIQUE (factory_id, id),
    CONSTRAINT ck_quality_defect_item_processes CHECK (jsonb_typeof(work_process_ids) = 'array'),
    CONSTRAINT ck_quality_defect_item_disabled_reason CHECK (enabled OR status_reason IS NOT NULL)
);

CREATE TABLE production_report_defect_items (
    report_id BIGINT NOT NULL REFERENCES production_reports(id) ON DELETE CASCADE,
    defect_item_id UUID NOT NULL,
    factory_id VARCHAR(50) NOT NULL,
    code_snapshot VARCHAR(30) NOT NULL,
    name_snapshot VARCHAR(80) NOT NULL,
    quantity NUMERIC(12,2) NOT NULL CHECK (quantity > 0),
    PRIMARY KEY (report_id, defect_item_id),
    FOREIGN KEY (factory_id, defect_item_id) REFERENCES quality_defect_items(factory_id, id)
);
