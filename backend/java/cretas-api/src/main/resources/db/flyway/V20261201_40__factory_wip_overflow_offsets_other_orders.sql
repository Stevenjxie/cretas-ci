-- V20261201_40__factory_wip_overflow_offsets_other_orders.sql
--
-- B285-N1-CONFIG 工厂级开关: 超出来源订单剩余需求的在产, 是否挪去抵其他订单 (opt-in, 默认 OFF)。
--
-- 背景: SEC-SURFACE R4 起在产只抵自己的来源订单 (口径 A)。Steve 2026-11-30 定:
--   先不完全做自动挪用, 但留出能力, 取决于工厂配置; AI 可以问「本次挪不挪」「以后要不要自动开启」。
--
-- 行为:
--   • FALSE (默认, 所有工厂) → 口径 A 不变: 超出来源订单的在产不抵其他订单。
--   • TRUE  (逐工厂在「工厂配置」里打开, 或经 AI 预览 + 确认打开) → 仅全厂数据范围 (ALL) 的查询/起产预览里,
--     超出部分按未归属在产抵其他订单。非 ALL 账号不论开关一律不变, 范围不放宽。
--
-- 多租户安全: DEFAULT FALSE → 现有与未来工厂默认关闭; 本迁移不 seed 任何工厂为 TRUE。
-- 幂等: ADD COLUMN IF NOT EXISTS。

ALTER TABLE factory_settings
    ADD COLUMN IF NOT EXISTS wip_overflow_offsets_other_orders BOOLEAN NOT NULL DEFAULT FALSE;

COMMENT ON COLUMN factory_settings.wip_overflow_offsets_other_orders IS
    '工厂级"超出来源订单的在产抵其他订单"开关 (默认 false = 只抵本单). true = 仅全厂数据范围下, 超出来源订单剩余需求的在产按未归属在产抵其他订单; 非全厂范围账号不受影响.';
