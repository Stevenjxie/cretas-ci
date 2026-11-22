-- Personal preferences are unset for existing accounts and inherit the factory default.
ALTER TABLE users ADD COLUMN preferred_language VARCHAR(10)
    CHECK (preferred_language IN ('zh-CN', 'en-US', 'it-IT'));

-- Seed the Weimei factory only. Preserve all other settings fields.
INSERT INTO factory_settings (
    factory_id, working_hours, language, created_at, updated_at, version,
    allow_self_approval, price_decrease_approval_pct, price_increase_approval_pct,
    material_balance_warn_pct, material_balance_red_pct
)
SELECT id, 8, 'it-IT', NOW(), NOW(), 0, FALSE, 10, 20, 5, 15
FROM factories
WHERE id = 'FOOD_0000_001' AND deleted_at IS NULL
ON CONFLICT (factory_id) DO UPDATE
    SET language = EXCLUDED.language,
        updated_at = EXCLUDED.updated_at,
        last_modified_at = EXCLUDED.updated_at,
        version = factory_settings.version + 1
    WHERE factory_settings.deleted_at IS NULL
      AND factory_settings.language IS DISTINCT FROM EXCLUDED.language;
