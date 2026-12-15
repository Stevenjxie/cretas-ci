CREATE UNIQUE INDEX uk_plcc_line_product_effective_active
    ON production_line_capacity_configs (factory_id, production_line_id, COALESCE(product_type_id, ''), effective_from)
    WHERE deleted_at IS NULL;

DROP INDEX uk_plcc_line_product_active;
