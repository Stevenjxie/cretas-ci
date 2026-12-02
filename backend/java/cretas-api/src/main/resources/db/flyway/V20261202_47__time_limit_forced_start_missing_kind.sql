-- V20261202_47: 工序时限处置记录新增一类 FORCED_START_MISSING (B323, Steve 2026-12-01「全按推荐」)
--
-- 拦截档工厂 (production.time_limit.block_on_exceed = 1) 里, 算不出起算时间 (START_MISSING) 的料原来没有出口。
-- 现在照 S4-08 缺料强制开工的做法: 有生产编辑权限的人填原因强制放行, 留痕写进本表一行:
--   record_kind = FORCED_START_MISSING, status = RELEASED, conclusion = 原因,
--   blocked_by / decided_by = 操作人, decided_at = 放行时刻, start_at = deadline_at = covered_until = 放行时刻。
-- 这类行不参与超时豁免 (服务层过滤), 也不是判废 (status 不是 REJECTED), 不进待处置唯一索引 (status 不是 OPEN)。
--
-- 只放宽 ck_ptle_record_kind 的取值, 不改表结构、不动存量行。

ALTER TABLE process_time_limit_events DROP CONSTRAINT IF EXISTS ck_ptle_record_kind;

ALTER TABLE process_time_limit_events
    ADD CONSTRAINT ck_ptle_record_kind
    CHECK (record_kind IN ('BLOCKED', 'WARN_EXCEEDED', 'WARN_START_MISSING', 'FORCED_START_MISSING'));

COMMENT ON COLUMN process_time_limit_events.record_kind IS
  'BLOCKED = 超时被拦 (判不合格自动转出); WARN_EXCEEDED / WARN_START_MISSING = 只警告档的复盘记录 (判不合格只记结论, 报损走报损流程); FORCED_START_MISSING = 拦截档算不出起算时间时填原因强制放行 (B323)';
