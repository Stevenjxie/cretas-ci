-- One initial price per batch. Frozen entries are requests, never effective prices.
CREATE TABLE pending_finished_cost_entries (
    id varchar(64) PRIMARY KEY,
    factory_id varchar(191) NOT NULL,
    batch_id varchar(191) NOT NULL,
    unit varchar(20) NOT NULL,
    quantity numeric NOT NULL,
    old_unit_cost numeric(15,4),
    unit_cost numeric(15,4) NOT NULL CHECK (unit_cost > 0),
    document_ref varchar(200) NOT NULL CHECK (btrim(document_ref) <> ''),
    attachment_ref varchar(500),
    effective_version bigint NOT NULL,
    idempotency_key varchar(100) NOT NULL,
    entered_by bigint NOT NULL,
    entered_at timestamptz NOT NULL DEFAULT now(),
    workflow_id varchar(191),
    request_unit varchar(20) NOT NULL,
    rejected_at timestamptz,
    UNIQUE (factory_id,idempotency_key)
);

CREATE TABLE pending_finished_cost_effects (
    entry_id varchar(64) NOT NULL REFERENCES pending_finished_cost_entries(id),
    kind varchar(20) NOT NULL,
    target_id varchar(191) NOT NULL,
    old_price numeric,
    new_price numeric,
    PRIMARY KEY(entry_id,kind,target_id)
);

-- Keep rejected requests for audit and replay, without reserving the batch.
CREATE UNIQUE INDEX pending_finished_cost_active ON pending_finished_cost_entries(factory_id,batch_id)
    WHERE rejected_at IS NULL;

-- A move (including quarantine) or return has a cost owner even if that owner
-- has not yet been priced. Only project the source identifier, never its price.
CREATE VIEW finished_cost_sources AS
SELECT t.target_factory_id factory_id, i.target_batch_id batch_id, i.source_batch_id source_id,
       t.source_factory_id=t.target_factory_id can_inherit
FROM internal_transfer_items i JOIN internal_transfers t ON t.id=i.transfer_id
WHERE i.source_batch_id IS NOT NULL AND i.target_batch_id IS NOT NULL
UNION
SELECT m.factory_id,m.target_batch_id,m.source_batch_id,true FROM warehouse_transfer_movements m
WHERE m.source_batch_id IS NOT NULL AND m.target_batch_id IS NOT NULL
UNION
-- Legacy batch numbers are only safe when the source is unique, even if only one candidate is priced.
SELECT b.factory_id,b.id,coalesce(i.source_finished_goods_batch_id,s.id),
       i.source_finished_goods_batch_id IS NOT NULL OR count(*) OVER (PARTITION BY b.factory_id,b.id)=1
FROM finished_goods_batches b JOIN return_order_items i ON i.id=b.return_order_item_id
JOIN return_orders r ON r.id=i.return_order_id AND r.factory_id=b.factory_id
LEFT JOIN finished_goods_batches s ON i.source_finished_goods_batch_id IS NULL
    AND s.factory_id=b.factory_id AND s.batch_number=i.batch_number
    AND s.product_type_id=b.product_type_id AND s.id<>b.id
WHERE coalesce(i.source_finished_goods_batch_id,s.id) IS NOT NULL;
