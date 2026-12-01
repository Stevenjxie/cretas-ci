-- V20261202_31: CCP 偏离「分不出工序」时扣到哪儿, 改为工厂开关 (QC-HOLD-SCOPE-CONFIG-1201,
-- Steve 2026-12-01: 扣整个计划 / 只扣出事那批 两种都做成可配置, 由建厂 AI 问了再定)
--
-- 配置放进现有的 factory_thresholds (工厂行 > 全局 '*' 行 > 代码兜底), ⛔ 不新建注册表、不加列; 只插全局默认行。
-- 读取处唯一: FactoryDisciplinePolicy.ccpDeviationHoldScope; 用到它的唯一判据: CcpDeviationScope。
--
--   quality.ccp_deviation.hold_scope   WHOLE_PLAN
--     WHOLE_PLAN           扣整个生产计划的产出 (默认, = 原行为)
--     AFFECTED_BATCH_ONLY  只扣出事这一批及其血缘下游; 同计划能证明来自别的批次的产出不扣, 来历不明的照扣
--   认不出的值按 WHOLE_PLAN。
--
-- 只在「计划没有工艺单行」或「偏离记录没写第几道」时起作用; 有工艺单行且知道第几道时照旧按
-- 出事这一批 + 工艺图下游 (Steve 2026-11-03), 与本开关无关。
-- 默认 = 原行为 ⇒ 存量工厂 (含六膳门) 不配置时行为不变。

INSERT INTO factory_thresholds
  (factory_id, threshold_key, category, value_type, threshold_value, default_value,
   description, unit, min_value, max_value)
VALUES
  ('*', 'quality.ccp_deviation.hold_scope', 'QUALITY', 'STRING', 'WHOLE_PLAN', 'WHOLE_PLAN',
   'CCP 偏离分不出是哪一道工序时扣到哪儿: WHOLE_PLAN = 扣整个生产计划的产出; AFFECTED_BATCH_ONLY = 只扣出事这一批及其血缘下游, 同计划能证明来自别的批次的产出不扣、来历不明的照扣。只在计划没有工艺单行或偏离没写第几道时起作用。',
   NULL, NULL, NULL)
ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL DO NOTHING;
