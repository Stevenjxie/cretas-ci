-- Default roles are the intersection of the legacy price list and the finance read roles.
-- Factory overrides are configured through the existing thresholds page.
INSERT INTO factory_thresholds
  (factory_id, threshold_key, category, value_type, threshold_value, default_value, description)
VALUES
  ('*', 'finance.permission.statement_amount_view', 'FINANCE', 'STRING',
   'finance_manager,dispatcher,department_admin', 'finance_manager,dispatcher,department_admin',
   '三表金额查看（利润表、资产负债表、现金流量表）：填写逗号分隔的英文岗位码；厂长及有本厂访问权的平台账号恒有权限')
ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL DO NOTHING;
