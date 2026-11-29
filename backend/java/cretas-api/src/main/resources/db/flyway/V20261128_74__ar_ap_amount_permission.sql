INSERT INTO factory_thresholds
  (factory_id, threshold_key, category, value_type, threshold_value, default_value, description)
VALUES
  ('*', 'finance.permission.ar_ap_amount_view', 'FINANCE', 'STRING',
   'sales_manager,procurement_manager', 'sales_manager,procurement_manager',
   '往来金额查看补充权限：填写逗号分隔的英文岗位码。原有财务金额权限继续生效')
ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL DO NOTHING;
