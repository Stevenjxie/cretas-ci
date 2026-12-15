-- sales_amount:view is a snapshot, not a live alias of procurement:price:view.
-- Seven non-admin role codes need 113 characters. Keep all other keys' API limits.
ALTER TABLE factory_thresholds
    ALTER COLUMN threshold_value TYPE varchar(512),
    ALTER COLUMN default_value TYPE varchar(512);

-- Preserve explicit empty overrides. Never copy individual grants or revive deleted rows.
WITH defaults(roles) AS (
    VALUES ('procurement_manager,finance_manager,sales_manager,dispatcher,production_manager,permission_admin,department_admin')
), source AS (
    SELECT factory_id, threshold_value AS roles
    FROM factory_thresholds
    WHERE threshold_key = 'procurement.permission.price_view' AND enabled AND deleted_at IS NULL
), grants AS (
    SELECT factory_id, roles FROM source
    UNION ALL
    SELECT '*', roles FROM defaults WHERE NOT EXISTS (SELECT 1 FROM source WHERE factory_id = '*')
)
INSERT INTO factory_thresholds
    (factory_id, threshold_key, category, value_type, threshold_value, default_value, description)
SELECT factory_id, 'sales.permission.amount_view', 'SALES', 'STRING', roles, roles,
       '销售金额可见岗位，英文岗位码用逗号分隔。留空仅超管可见。独立于销售页面访问和采购价格。'
FROM grants
ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL DO NOTHING;
