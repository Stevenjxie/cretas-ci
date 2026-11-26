ALTER TABLE quality_inspections
    ALTER COLUMN production_batch_id DROP NOT NULL,
    ADD COLUMN inspection_stage VARCHAR(20),
    ADD COLUMN inspection_object_type VARCHAR(24),
    ADD COLUMN inspection_object_id VARCHAR(191),
    ADD COLUMN inspection_object_number VARCHAR(191),
    ADD COLUMN standard_snapshot JSONB,
    ADD CONSTRAINT ck_quality_inspection_stage_object CHECK (
        inspection_stage IS NULL OR (
            inspection_object_type IS NOT NULL
            AND inspection_object_id IS NOT NULL
            AND inspection_object_number IS NOT NULL
            AND CASE inspection_stage
                WHEN 'IN_PROCESS' THEN inspection_object_type = 'PRODUCTION_BATCH'
                    AND production_batch_id IS NOT NULL
                    AND inspection_object_id = CAST(production_batch_id AS VARCHAR)
                WHEN 'INCOMING' THEN inspection_object_type = 'MATERIAL_BATCH' AND production_batch_id IS NULL
                WHEN 'WAREHOUSE_IN' THEN inspection_object_type = 'FINISHED_GOODS_BATCH' AND production_batch_id IS NULL
                WHEN 'OUTBOUND' THEN inspection_object_type = 'SALES_DELIVERY' AND production_batch_id IS NULL
                WHEN 'OTHER' THEN inspection_object_type IN (
                    'MATERIAL_BATCH', 'FINISHED_GOODS_BATCH', 'SALES_DELIVERY'
                ) AND production_batch_id IS NULL
                ELSE FALSE
            END
        )
    );

CREATE INDEX idx_quality_inspection_factory_stage_date
    ON quality_inspections (factory_id, inspection_stage, inspection_date DESC, id DESC)
    WHERE deleted_at IS NULL;
