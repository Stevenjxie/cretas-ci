CREATE TABLE pending_semi_cost_entries (
    id varchar(64) PRIMARY KEY,
    factory_id varchar(191) NOT NULL,
    stock_id bigint NOT NULL,
    plan_id varchar(191) NOT NULL,
    anchor varchar(64) NOT NULL,
    unit varchar(16) NOT NULL,
    quantity numeric NOT NULL,
    old_unit_cost numeric(14,4),
    unit_cost numeric(14,4) NOT NULL CHECK (unit_cost > 0),
    document_ref varchar(200) NOT NULL CHECK (btrim(document_ref) <> ''),
    attachment_ref varchar(500),
    effective_version bigint NOT NULL,
    idempotency_key varchar(100) NOT NULL,
    entered_by bigint NOT NULL,
    entered_at timestamptz NOT NULL DEFAULT now(),
    workflow_id varchar(191),
    UNIQUE (factory_id,stock_id,idempotency_key),
    UNIQUE (factory_id,stock_id,effective_version)
);

CREATE TABLE pending_semi_cost_effects (
    entry_id varchar(64) NOT NULL REFERENCES pending_semi_cost_entries(id),
    kind varchar(20) NOT NULL,
    target_id varchar(191) NOT NULL,
    old_price numeric,
    new_price numeric,
    PRIMARY KEY(entry_id,kind,target_id)
);

-- Only an actual stock posting makes a price effective. An approval decision
-- alone never posts the price, even after the accounting period is reopened.
CREATE VIEW effective_semi_costs AS
SELECT a.*, i.unit AS valuation_unit
FROM pending_semi_cost_entries a
JOIN semi_finished_inventory i ON i.factory_id=a.factory_id AND i.id=a.stock_id
    AND i.intermediate_batch_no=a.anchor AND i.deleted_at IS NULL
    AND i.version>=a.effective_version AND i.unit_cost=a.unit_cost
WHERE a.workflow_id IS NULL;

CREATE VIEW pending_semi_feeds AS
SELECT DISTINCT ps.factory_id, src.value ->> 'sourceBatchNumber' AS anchor,
       f.id AS batch_id, f.product_type_id, f.production_plan_id, s.posted_at, f.produced_quantity,
       src.value#>>'{semiFeedDeduction,unit}' AS snapshot_unit,
       (src.value#>>'{semiFeedDeduction,unitCost}') IS NULL AS needs_price
FROM process_sheet_rows ps
JOIN production_interim_settlement s ON s.factory_id=ps.factory_id AND s.production_plan_id=ps.plan_id
    AND s.posted_at=ps.interim_settled_at AND s.deleted_at IS NULL
JOIN finished_goods_batches f ON f.factory_id=ps.factory_id AND f.production_plan_id=ps.plan_id
    AND f.product_type_id=ps.row_payload->>'productTypeId' AND f.deleted_at IS NULL
    AND jsonb_exists(s.summary->'finishedGoodsBatchNumbers', f.batch_number)
CROSS JOIN LATERAL jsonb_array_elements(CASE WHEN jsonb_typeof(ps.row_payload->'upstreamSources')='array'
    THEN ps.row_payload->'upstreamSources' ELSE '[]'::jsonb END) src(value)
WHERE ps.deleted_at IS NULL AND ps.row_payload->>'finished'='true' AND src.value->>'semiFinished'='true'
    AND CASE WHEN jsonb_typeof(ps.row_payload->'outputQuantity')='number'
        AND COALESCE(jsonb_typeof(ps.row_payload->'sampleRetainQuantity'),'null') IN ('number','null')
        THEN (ps.row_payload->>'outputQuantity')::numeric > COALESCE((ps.row_payload->>'sampleRetainQuantity')::numeric,0)
        ELSE FALSE END;

CREATE VIEW pending_semi_outputs AS
SELECT DISTINCT factory_id, anchor, batch_id, product_type_id, production_plan_id, posted_at, produced_quantity
FROM pending_semi_feeds;

CREATE VIEW semi_cost_shipments AS
SELECT r.factory_id, i.id AS line_id, f.id AS batch_id, e.quantity_used, f.unit_cost, i.delivered_quantity,
       r.delivery_date, e.event_time, so.order_date, item.id AS item_id, item.unit AS order_unit, i.unit
FROM sales_delivery_records r
JOIN sales_delivery_items i ON i.delivery_record_id=r.id AND i.deleted_at IS NULL
JOIN batch_lineage_edges e ON e.factory_id=r.factory_id AND e.target_id=r.id AND e.deleted_at IS NULL
    AND e.source_type='FINISHED_BATCH' AND e.target_type='SHIPMENT_RECORD' AND e.edge_type='FINISHED_TO_SHIPMENT'
    AND e.meta->>'shipmentCarrier'='SALES_DELIVERY_RECORD' AND e.meta->>'origin'='SALES_DELIVERY_SHIPMENT'
    AND e.meta->>'deliveryItemId'=CAST(i.id AS text)
JOIN finished_goods_batches f ON f.factory_id=r.factory_id AND f.id=e.source_id
    AND f.deleted_at IS NULL AND f.product_type_id=i.product_type_id
LEFT JOIN sales_orders so ON so.factory_id=r.factory_id AND so.id=r.sales_order_id AND so.deleted_at IS NULL
LEFT JOIN sales_order_items item ON item.sales_order_id=so.id AND item.deleted_at IS NULL
    AND item.product_type_id=i.product_type_id AND (item.id=i.sales_order_item_id OR
        (i.sales_order_item_id IS NULL AND NOT EXISTS (SELECT 1 FROM sales_order_items sibling
            WHERE sibling.sales_order_id=so.id AND sibling.product_type_id=i.product_type_id
              AND sibling.deleted_at IS NULL AND sibling.id<>item.id)))
WHERE r.deleted_at IS NULL AND COALESCE(r.record_role,'LEGACY')<>'MASTER'
    AND r.status IN ('SHIPPED','DELIVERED') AND i.delivered_quantity>0;
