-- Change the platform seed only when its value is still the old default.
-- Explicit platform customizations and all factory overrides remain untouched.
-- Rollback (only if still equal to this migration's values):
-- UPDATE factory_thresholds SET threshold_value = CASE WHEN threshold_value = 'sales_manager,procurement_manager,cashier' THEN 'sales_manager,procurement_manager' ELSE threshold_value END, default_value = 'sales_manager,procurement_manager' WHERE factory_id = '*' AND threshold_key = 'finance.permission.ar_ap_amount_view' AND deleted_at IS NULL AND default_value = 'sales_manager,procurement_manager,cashier';
UPDATE factory_thresholds
SET threshold_value = CASE WHEN threshold_value = 'sales_manager,procurement_manager'
                           THEN 'sales_manager,procurement_manager,cashier' ELSE threshold_value END,
    default_value = 'sales_manager,procurement_manager,cashier'
WHERE factory_id = '*' AND threshold_key = 'finance.permission.ar_ap_amount_view'
  AND deleted_at IS NULL;
