-- ============================================================================
-- inventory_ledger_snapshots: 唯一键只管活行 —— 软删旧快照后可以为同一期间同一物料插入新快照
--
-- 票: LSMDEMO-SNAPREGEN-CODE-1211 (已结账期间的期末快照重算入口
--   POST .../accounting-periods/{periodId}/regenerate-inventory-snapshots)。
--   重算在一个事务里「软删本期活行 → 插入新行」。V20261011_21 建表时写的是
--   UNIQUE (factory_id, accounting_period_id, material_type_id, snapshot_type), 把软删行也算进去,
--   新行会被旧的软删行挡住。
--
-- 做法同 V20261103_173 / V20261101_40 §2: PG 的 UNIQUE CONSTRAINT 不能带 WHERE,
--   只能先摘全量键, 再建部分唯一索引。
--
-- ⚠️ 全量键的名字不固定, 所以按「列集合」找, 不按名字找:
--   · V20261011_21 的 UNIQUE 没起名, PG 自动命名后会按 63 字节截断;
--   · 由 Hibernate ddl-auto 建出来的库, 名字是 uk 加哈希。
--   仓库里的 ops/db-baseline/prod-schema-baseline.sql 记的是
--   inventory_ledger_snapshots_factory_id_accounting_period_id__key (约束形态), 与本机 PG13 上按
--   V20261011_21 建表得到的名字相同; 本迁移没有另外去 prod 读 (任务不接触生产)。
--
-- 全部在 Flyway 的同一个事务里: 自检不过就整体回滚, 原约束原样保留。
-- ============================================================================

-- §1 自检: 活行里已经有重复键就停 (建索引会失败, 先给出看得懂的原因)
DO $$
DECLARE dup_groups bigint;
BEGIN
    SELECT count(*) INTO dup_groups
    FROM (SELECT factory_id, accounting_period_id, material_type_id, snapshot_type
          FROM inventory_ledger_snapshots
          WHERE deleted_at IS NULL
          GROUP BY factory_id, accounting_period_id, material_type_id, snapshot_type
          HAVING count(*) > 1) d;
    IF dup_groups > 0 THEN
        RAISE EXCEPTION 'inventory_ledger_snapshots 活行里有 % 组 (factory_id, accounting_period_id, material_type_id, snapshot_type) 重复, 先人工处理再迁移', dup_groups;
    END IF;
END $$;

-- §2 摘掉把软删行也算进去的全量键 (约束形态和裸索引形态都处理, 只认恰好这四列且不带谓词的)
DO $$
DECLARE
    target_columns text[] := ARRAY['accounting_period_id', 'factory_id', 'material_type_id', 'snapshot_type'];
    r record;
BEGIN
    FOR r IN
        SELECT c.conname
        FROM pg_constraint c
        WHERE c.conrelid = 'inventory_ledger_snapshots'::regclass
          AND c.contype = 'u'
          AND (SELECT array_agg(a.attname::text ORDER BY a.attname::text)
               FROM unnest(c.conkey) AS k(attnum)
               JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum) = target_columns
    LOOP
        EXECUTE format('ALTER TABLE inventory_ledger_snapshots DROP CONSTRAINT %I', r.conname);
    END LOOP;

    FOR r IN
        SELECT ix.indexrelid::regclass AS index_name
        FROM pg_index ix
        WHERE ix.indrelid = 'inventory_ledger_snapshots'::regclass
          AND ix.indisunique
          AND NOT ix.indisprimary
          AND ix.indpred IS NULL
          AND ix.indexprs IS NULL
          AND NOT EXISTS (SELECT 1 FROM pg_constraint c WHERE c.conindid = ix.indexrelid)
          AND (SELECT array_agg(a.attname::text ORDER BY a.attname::text)
               FROM unnest(ix.indkey::smallint[]) AS k(attnum)
               JOIN pg_attribute a ON a.attrelid = ix.indrelid AND a.attnum = k.attnum) = target_columns
    LOOP
        EXECUTE format('DROP INDEX %s', r.index_name);
    END LOOP;
END $$;

-- §3 部分唯一索引: 活行互斥, 软删行不占键
CREATE UNIQUE INDEX IF NOT EXISTS uk_ils_live_factory_period_material_type
    ON inventory_ledger_snapshots (factory_id, accounting_period_id, material_type_id, snapshot_type)
    WHERE deleted_at IS NULL;

-- §4 事后核对: 这四列上不再有全量唯一键, 部分唯一索引在且带 deleted_at 谓词
DO $$
DECLARE
    target_columns text[] := ARRAY['accounting_period_id', 'factory_id', 'material_type_id', 'snapshot_type'];
    full_keys bigint;
    pred text;
BEGIN
    SELECT count(*) INTO full_keys
    FROM pg_index ix
    WHERE ix.indrelid = 'inventory_ledger_snapshots'::regclass
      AND ix.indisunique
      AND NOT ix.indisprimary
      AND ix.indpred IS NULL
      AND ix.indexprs IS NULL
      AND (SELECT array_agg(a.attname::text ORDER BY a.attname::text)
           FROM unnest(ix.indkey::smallint[]) AS k(attnum)
           JOIN pg_attribute a ON a.attrelid = ix.indrelid AND a.attnum = k.attnum) = target_columns;
    IF full_keys > 0 THEN
        RAISE EXCEPTION 'inventory_ledger_snapshots 仍有 % 个把软删行算进去的全量唯一键, 迁移没有生效', full_keys;
    END IF;

    SELECT pg_get_expr(ix.indpred, ix.indrelid) INTO pred
    FROM pg_index ix
    JOIN pg_class i ON i.oid = ix.indexrelid
    WHERE i.relname = 'uk_ils_live_factory_period_material_type'
      AND ix.indrelid = 'inventory_ledger_snapshots'::regclass
      AND ix.indisunique;
    IF pred IS NULL OR pred NOT ILIKE '%deleted_at IS NULL%' THEN
        RAISE EXCEPTION 'uk_ils_live_factory_period_material_type 不是带 deleted_at IS NULL 的部分唯一索引 (谓词=%)', coalesce(pred, '<无>');
    END IF;
END $$;
