-- V20261202_70: 扣着的成品能不能挪进本厂隔离仓, 改为工厂开关 (QC-F4-QUARANTINE-WH-1202,
-- Steve 2026-12-01「F4 几种做法都要支持, 在建厂 AI 里可以配置」; 2026-12-02 定乙方案)
--
-- 隔离仓不加仓库类型、不改仓库表约束: 用现有「仓库默认用途」factory_warehouse_default 的新用途 QUARANTINE_DEFAULT
-- 由各厂自己指定 (purpose 列 VARCHAR(32) 无 CHECK, 每厂每用途一行由部分唯一索引保证) ⇒ 那张表不需要 DDL。
--
-- 开关放进现有的 factory_thresholds (工厂行 > 全局 '*' 行 > 代码兜底), ⛔ 不新建注册表、不加列; 只插全局默认行。
-- 读取处唯一: FactoryDisciplinePolicy.quarantineMoveMode。
--
--   quality.hold.quarantine_move_mode   BLOCK
--     BLOCK               扣着的成品一律不能移库 (默认, = 原行为)
--     INHERIT_AND_ALLOW   整批调进隔离仓, 新批继承计划与血缘, 读回仍是扣着的
--     QUARANTINE_CHANNEL  只能走「移入隔离仓」专门通道, 目标批写成不合格 (DEFECTIVE)
--   认不出的值按 BLOCK。三种档位下挪进非隔离仓一律 409; 没指定隔离仓 = 不移库, 只按状态挡。
-- 默认 = 原行为 ⇒ 存量工厂 (含六膳门) 不配置时行为不变。

INSERT INTO factory_thresholds
  (factory_id, threshold_key, category, value_type, threshold_value, default_value,
   description, unit, min_value, max_value)
VALUES
  ('*', 'quality.hold.quarantine_move_mode', 'QUALITY', 'STRING', 'BLOCK', 'BLOCK',
   '扣着的成品能不能挪进本厂隔离仓: BLOCK = 一律不能移库; INHERIT_AND_ALLOW = 整批调进隔离仓, 新批继承计划与血缘、仍是扣着的; QUARANTINE_CHANNEL = 只能走移入隔离仓专门通道, 目标批写成不合格。隔离仓由各厂在仓库默认用途里指定, 没指定时不移库。',
   NULL, NULL, NULL)
ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL DO NOTHING;
