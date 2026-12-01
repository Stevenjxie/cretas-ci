-- V20261202_52: 抽样冲销流水加「退样记回隔离」标记 (QC-B290-N3-R2-1201 审查返修 B-1)
--
-- 样品退回时, 已用完的原料 / 在制批次若因召回或本计划质检不合格被记回不良品隔离 (DEFECTIVE), 就在那一笔冲销流水上
-- 记 return_quarantined = true。判定点只有一个 (QcSampleStock.giveBack), 之后批次状态怎么变都不改这笔流水。
-- 报损审批只认带标记的那一笔: 退回量全部报损后才转终态并放行下游; 别的原因 (AI 放行工具判拒收、仓库改状态等,
-- 不留质检放行记录) 变成的不良品没有这个标记, 报损后仍是不良品, 下游照旧拦。
--
-- 只加一列, 可空; 存量流水为 NULL = 没有标记 (按原行为)。不回补历史。可重放。

ALTER TABLE qc_sample_stock_movements
    ADD COLUMN IF NOT EXISTS return_quarantined BOOLEAN;

COMMENT ON COLUMN qc_sample_stock_movements.return_quarantined IS
    '仅冲销: 这次退样把已用完的批次记回了不良品隔离 (召回 / 本计划质检不合格) 时为 true; 其余为 NULL';
