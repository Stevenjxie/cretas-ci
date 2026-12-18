INSERT INTO factory_thresholds
  (factory_id, threshold_key, category, value_type, threshold_value, default_value, description, unit, min_value, max_value)
VALUES
  ('*', 'production.completion.uninspected_mode', 'PRODUCTION', 'STRING', 'REMIND', 'REMIND',
   '产品需检且尚未质检时结单：REMIND = 提醒并允许确认后继续；BLOCK = 必须先质检。', NULL, NULL, NULL)
ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL DO NOTHING;
