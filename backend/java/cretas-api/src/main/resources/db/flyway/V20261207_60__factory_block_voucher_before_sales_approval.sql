-- V20261207_60__factory_block_voucher_before_sales_approval.sql
--
-- VOUCHER-OA-GATE-1207: 销售单 OA 审批通过前不能生成/过账销售凭证 — 工厂级开关 (默认 ON)。
--
-- 背景: 线上验收 (ACC-S3-04-1207 §B010 第三次) 发现销售单确认后进入统一 OA 待审批,
--   财务仍可经 POST finance/vouchers/generate 手工生成凭证并过账 (QA-S3-B010 两单 → V-2026-0150/0151)。
--   Steve 2026-12-07 裁定: 拦住, 审批通过后才能生成凭证; 不写死, 做成可配置开关。
--
-- 行为:
--   • TRUE (默认, 所有工厂) → 销售单有统一 OA 审批实例且最近一次实例不是「已通过」时,
--     所有生成入口 (手工生成 / 批量补单 / AI 工具 / 审批通过自动生成) 与该凭证过账一律 409 拒绝。
--   • FALSE → 与本迁移前完全一致, 不校验审批。
--   • 没走 OA 的销售单 (工厂没配审批流 / 免审直接通过, 没有审批实例) 不受影响。
--   • 已存在的凭证不回溯处理 (本迁移不改 vouchers 任何行)。
--
-- 多租户安全: 只加列, 不 seed 任何工厂数据; DEFAULT TRUE 对现有与未来工厂一致生效 (Steve 定默认为「拦」)。
-- 幂等: ADD COLUMN IF NOT EXISTS。

ALTER TABLE factory_settings
    ADD COLUMN IF NOT EXISTS block_voucher_before_sales_approval BOOLEAN NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN factory_settings.block_voucher_before_sales_approval IS
    '工厂级"销售单审批通过前不能生成/过账凭证"开关 (默认 true = 拦). true = 销售单最近一次统一 OA 审批实例未通过时拒绝生成和过账销售凭证; false = 不校验审批 (旧行为). 没有审批实例的销售单不受影响.';
