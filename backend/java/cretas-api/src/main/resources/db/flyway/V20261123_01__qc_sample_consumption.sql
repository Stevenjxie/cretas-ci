-- V20261123_01__qc_sample_consumption.sql
--
-- 消耗性抽样扣库存 (Steve 2026-11-23): 按工厂 + 检验类型配置, 默认不扣。
--   1. finished_goods_batches.sample_consumed_quantity   成品抽样消耗净额, 存量全部 0 = 可用量与以前一样;
--      不改 produced_quantity, 也不算发货。
--   2. qc_sample_consumptions      抽样登记 (登记时的配置快照、来源批次、实取数量)。
--   3. qc_sample_stock_movements   抽样库存流水, 只增不改; 一条登记最多一条扣减 + 一条冲销。
-- 配置存 factory_settings.production_settings 的 JSON, 不需要 DDL。历史检验记录不回补。
-- 全部 IF NOT EXISTS: 可重放。

ALTER TABLE finished_goods_batches
    ADD COLUMN IF NOT EXISTS sample_consumed_quantity NUMERIC(15,4) NOT NULL DEFAULT 0;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_fgb_sample_consumed_nonnegative'
                   AND conrelid = 'finished_goods_batches'::regclass) THEN
        ALTER TABLE finished_goods_batches
            ADD CONSTRAINT ck_fgb_sample_consumed_nonnegative CHECK (sample_consumed_quantity >= 0);
    END IF;
END $$;

COMMENT ON COLUMN finished_goods_batches.sample_consumed_quantity IS
    '抽样消耗净额 (批次单位): 实物余量 = produced - shipped - 本列; 可用量再减 reserved';

-- 只读角色若按列授权 (没有表级 SELECT), 新列要补同样的授权, 否则读可用量的查询会被拒。
DO $$
DECLARE
    grantee_name TEXT;
BEGIN
    FOR grantee_name IN
        SELECT DISTINCT r.rolname
        FROM pg_attribute a
        CROSS JOIN LATERAL aclexplode(a.attacl) acl
        JOIN pg_roles r ON r.oid = acl.grantee
        WHERE a.attrelid = 'finished_goods_batches'::regclass
          AND a.attname = 'reserved_quantity' AND acl.privilege_type = 'SELECT'
    LOOP
        EXECUTE format('GRANT SELECT (sample_consumed_quantity) ON finished_goods_batches TO %I', grantee_name);
    END LOOP;
END $$;

CREATE TABLE IF NOT EXISTS qc_sample_consumptions (
    id                   BIGSERIAL PRIMARY KEY,
    version              BIGINT         NOT NULL DEFAULT 0,
    factory_id           VARCHAR(64)    NOT NULL,
    request_id           VARCHAR(64)    NOT NULL,
    sample_type          VARCHAR(32)    NOT NULL
        CHECK (sample_type IN ('INSPECTION', 'QUALITY_CHECK', 'METAL_DETECTION', 'WEIGHT_CHECK',
                               'QUALITY_INSPECTION', 'FIRST_ARTICLE', 'FOOD_SAMPLE')),
    source_record_id     VARCHAR(191)   NOT NULL,
    production_batch_id  BIGINT,
    production_plan_id   VARCHAR(191),
    product_type_id      VARCHAR(191),
    stock_type           VARCHAR(32)    NOT NULL
        CHECK (stock_type IN ('MATERIAL_BATCH', 'SEMI_FINISHED', 'FINISHED_GOODS')),
    stock_id             VARCHAR(191)   NOT NULL,
    stock_batch_number   VARCHAR(100)   NOT NULL,
    item_name            VARCHAR(200),
    stock_portion        VARCHAR(32)
        CHECK (stock_portion IN ('RELEASED', 'PENDING_LOT', 'PENDING_UNLOTTED')),
    hold_lot_id          BIGINT,
    quantity             NUMERIC(18,6)  NOT NULL CHECK (quantity > 0),
    unit                 VARCHAR(20)    NOT NULL,
    stock_quantity       NUMERIC(18,6)  NOT NULL CHECK (stock_quantity > 0),
    stock_unit           VARCHAR(20)    NOT NULL,
    consumes_stock       BOOLEAN        NOT NULL,
    status               VARCHAR(16)    NOT NULL
        CHECK (status IN ('REGISTERED', 'DEDUCTED', 'REVERSED', 'CANCELLED')),
    disposition          VARCHAR(32)
        CHECK (disposition IN ('DESTROYED', 'RETAINED_OUT', 'SENT_OUT')),
    registered_by        BIGINT         NOT NULL,
    registered_at        TIMESTAMP      NOT NULL,
    confirmed_by         BIGINT,
    confirmed_at         TIMESTAMP,
    closed_by            BIGINT,
    closed_at            TIMESTAMP,
    close_reason         VARCHAR(500),
    created_at           TIMESTAMP      NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMP      NOT NULL DEFAULT NOW(),
    deleted_at           TIMESTAMP,
    CONSTRAINT ck_qc_sample_portion CHECK ((stock_type = 'SEMI_FINISHED') = (stock_portion IS NOT NULL)),
    CONSTRAINT ck_qc_sample_lot CHECK (COALESCE(stock_portion = 'PENDING_LOT', FALSE) = (hold_lot_id IS NOT NULL)),
    CONSTRAINT ck_qc_sample_deducted CHECK (status NOT IN ('DEDUCTED', 'REVERSED') OR disposition IS NOT NULL)
);

-- 幂等键。都不带 deleted_at 条件: 登记不删除, 万一被软删也不放出扣减键。
CREATE UNIQUE INDEX IF NOT EXISTS ux_qc_sample_request
    ON qc_sample_consumptions (factory_id, request_id);
-- 同一检验记录 + 同一库存批次同时只有一条有效登记 (冲销 / 取消之后才能重新登记)。
CREATE UNIQUE INDEX IF NOT EXISTS ux_qc_sample_active
    ON qc_sample_consumptions (factory_id, sample_type, source_record_id, stock_type, stock_id)
    WHERE status IN ('REGISTERED', 'DEDUCTED');
CREATE INDEX IF NOT EXISTS idx_qc_sample_factory_stock
    ON qc_sample_consumptions (factory_id, stock_type, stock_id);
CREATE INDEX IF NOT EXISTS idx_qc_sample_factory_batch
    ON qc_sample_consumptions (factory_id, production_batch_id);
CREATE INDEX IF NOT EXISTS idx_qc_sample_factory_time
    ON qc_sample_consumptions (factory_id, registered_at);

CREATE TABLE IF NOT EXISTS qc_sample_stock_movements (
    id                   BIGSERIAL PRIMARY KEY,
    factory_id           VARCHAR(64)    NOT NULL,
    consumption_id       BIGINT         NOT NULL REFERENCES qc_sample_consumptions (id),
    movement_type        VARCHAR(40)    NOT NULL
        CHECK (movement_type IN ('QC_SAMPLE_CONSUMPTION', 'QC_SAMPLE_CONSUMPTION_REVERSAL')),
    stock_type           VARCHAR(32)    NOT NULL
        CHECK (stock_type IN ('MATERIAL_BATCH', 'SEMI_FINISHED', 'FINISHED_GOODS')),
    stock_id             VARCHAR(191)   NOT NULL,
    material_type_id     VARCHAR(191),
    production_batch_id  BIGINT,
    quantity             NUMERIC(18,6)  NOT NULL,
    unit                 VARCHAR(20)    NOT NULL,
    balance_before       NUMERIC(18,6)  NOT NULL,
    balance_after        NUMERIC(18,6)  NOT NULL CHECK (balance_after >= 0),
    reversal_of_id       BIGINT REFERENCES qc_sample_stock_movements (id),
    operator_id          BIGINT         NOT NULL,
    occurred_at          TIMESTAMP      NOT NULL,
    created_at           TIMESTAMP      NOT NULL DEFAULT NOW(),
    updated_at           TIMESTAMP      NOT NULL DEFAULT NOW(),
    deleted_at           TIMESTAMP,
    CONSTRAINT ck_qc_sample_move_sign CHECK (
        (movement_type = 'QC_SAMPLE_CONSUMPTION' AND quantity < 0 AND reversal_of_id IS NULL)
        OR (movement_type = 'QC_SAMPLE_CONSUMPTION_REVERSAL' AND quantity > 0 AND reversal_of_id IS NOT NULL)),
    CONSTRAINT ck_qc_sample_move_balance CHECK (balance_after = balance_before + quantity)
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_qc_sample_movement
    ON qc_sample_stock_movements (consumption_id, movement_type);
CREATE UNIQUE INDEX IF NOT EXISTS ux_qc_sample_reversal
    ON qc_sample_stock_movements (reversal_of_id);
CREATE INDEX IF NOT EXISTS idx_qc_sample_move_stock
    ON qc_sample_stock_movements (factory_id, stock_type, stock_id);
CREATE INDEX IF NOT EXISTS idx_qc_sample_move_time
    ON qc_sample_stock_movements (factory_id, occurred_at);

COMMENT ON TABLE qc_sample_consumptions IS '消耗性抽样登记 (按工厂 + 检验类型配置, 默认不扣库存)';
COMMENT ON TABLE qc_sample_stock_movements IS '抽样消耗库存流水: 扣减为负, 冲销为正并指向原流水; 只增不改, 不生成财务凭证';
