-- Synthetic prerequisites for the checked-in F006 test-data fixture.
DO $$
BEGIN
    IF current_database() <> 'cretas_stage_db' THEN
        RAISE EXCEPTION 'F006 stage seed requires cretas_stage_db';
    END IF;
END $$;

INSERT INTO factories (id, name, is_active, manually_verified, ai_weekly_quota, created_at, updated_at)
VALUES ('F006', 'F006 Local Stage', true, true, 1000, now(), now())
ON CONFLICT (id) DO NOTHING;

INSERT INTO users (username, password_hash, factory_id, full_name, department, position, role_code,
                   is_active, level, platform_type, created_at, updated_at)
VALUES ('f006_admin', 'DISABLED', 'F006', 'Stage Admin', 'general', 'factory_super_admin',
        'factory_super_admin', true, 0, 'web,mobile', now(), now())
ON CONFLICT (username) DO NOTHING;

INSERT INTO customers (id, code, customer_code, name, factory_id, created_by, is_active, created_at, updated_at)
SELECT 'CUS-F006-STAGE', 'STAGE-01', 'STAGE-01', 'Stage customer', 'F006', id, true, now(), now()
FROM users WHERE factory_id = 'F006' AND username = 'f006_admin'
ON CONFLICT (id) DO NOTHING;

INSERT INTO raw_material_types (id, code, name, unit, main_category, storage_type, factory_id,
                                created_by, is_active, created_at, updated_at)
SELECT 'RMT-F006-001', 'STAGE-RM', 'Stage raw material', 'kg', '原料', 'FROZEN', 'F006', id, true, now(), now()
FROM users WHERE factory_id = 'F006' AND username = 'f006_admin'
ON CONFLICT (id) DO NOTHING;

INSERT INTO factory_warehouses (id, factory_id, code, name, type)
VALUES ('3523a235-f063-473c-ad1d-9725ace63752', 'F006', 'WH-LOG', 'Stage raw warehouse', 'LOGISTICS'),
       ('d5914dcb-c797-42dd-964c-da639e1375aa', 'F006', 'WH-WKS', 'Stage workshop warehouse', 'WORKSHOP'),
       ('WH-F006-STAGE-FG', 'F006', 'WH-FG', 'Stage finished warehouse', 'FINISHED')
ON CONFLICT DO NOTHING;
