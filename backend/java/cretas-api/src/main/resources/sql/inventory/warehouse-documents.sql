WITH documents(document_id, document_number, document_type, direction, warehouse_id,
               status, document_date, quantity, unit, amount, batch_hold) AS (
    SELECT r.id, r.receive_number, 'PURCHASE_RECEIPT', 'IN', r.warehouse_id, r.status,
           r.receive_date, SUM(i.received_quantity), i.unit,
           CASE WHEN COUNT(*) OVER (PARTITION BY r.id) = 1 AND :purchasePrice THEN r.total_amount END, NULL
    FROM purchase_receive_records r
    LEFT JOIN purchase_receive_items i ON i.receive_record_id = r.id AND i.deleted_at IS NULL
    WHERE r.factory_id = :factoryId AND r.deleted_at IS NULL
    GROUP BY r.id, r.receive_number, r.warehouse_id, r.status, r.receive_date, i.unit, r.total_amount

    UNION ALL
    SELECT t.id, t.transfer_number, 'TRANSFER', side.direction, side.warehouse_id, t.status,
           CAST(side.occurred_at AS date), SUM(side.quantity), i.unit,
           CASE WHEN COUNT(*) OVER (PARTITION BY t.id, side.direction) = 1
                     AND :inventoryPrice AND side.direction = 'OUT' THEN t.total_amount END, NULL
    FROM internal_transfers t
    LEFT JOIN internal_transfer_items i ON i.transfer_id = t.id AND i.deleted_at IS NULL
    CROSS JOIN LATERAL (VALUES
        (t.source_factory_id, t.source_warehouse_id, t.shipped_at, i.quantity, 'OUT'),
        (t.target_factory_id, t.target_warehouse_id, t.received_at, i.received_quantity, 'IN')
    ) AS side(factory_id, warehouse_id, occurred_at, quantity, direction)
    WHERE side.factory_id = :factoryId AND t.deleted_at IS NULL AND side.occurred_at IS NOT NULL
        AND (side.direction = 'OUT' OR NOT EXISTS (
            SELECT 1 FROM warehouse_transfer_movements m
            WHERE m.factory_id = :factoryId AND m.transfer_id = t.id AND m.kind = 'RECEIPT'
                AND m.deleted_at IS NULL
        ))
    GROUP BY t.id, t.transfer_number, side.direction, side.warehouse_id, t.status,
             CAST(side.occurred_at AS date), i.unit, t.total_amount

    UNION ALL
    SELECT t.id, t.transfer_number, 'TRANSFER', 'IN', t.target_warehouse_id, t.status,
           CAST(m.created_at AS date), SUM(m.quantity), m.unit, NULL, NULL
    FROM warehouse_transfer_movements m
    JOIN internal_transfers t ON t.id = m.transfer_id AND t.target_factory_id = m.factory_id
        AND t.deleted_at IS NULL
    WHERE m.factory_id = :factoryId AND m.kind = 'RECEIPT' AND m.deleted_at IS NULL
    GROUP BY t.id, t.transfer_number, t.target_warehouse_id, t.status, CAST(m.created_at AS date), m.unit

    UNION ALL
    SELECT s.id, s.stocktake_no, 'STOCKTAKE', CASE
               WHEN i.difference_qty > 0 THEN 'IN' WHEN i.difference_qty < 0 THEN 'OUT' ELSE 'NONE' END,
           s.warehouse_id, s.status, CAST(COALESCE(s.applied_at, s.initiated_at) AS date),
           SUM(ABS(i.difference_qty)), i.quantity_unit, NULL, NULL
    FROM factory_stocktakes s
    LEFT JOIN factory_stocktake_items i ON i.stocktake_id = s.id AND i.deleted_at IS NULL
    WHERE s.factory_id = :factoryId AND s.deleted_at IS NULL
    GROUP BY s.id, s.stocktake_no, s.warehouse_id, s.status, CAST(COALESCE(s.applied_at, s.initiated_at) AS date),
             CASE WHEN i.difference_qty > 0 THEN 'IN' WHEN i.difference_qty < 0 THEN 'OUT' ELSE 'NONE' END,
             i.quantity_unit

    UNION ALL
    SELECT s.id, s.stocktake_no, 'STOCKTAKE', CASE
               WHEN i.difference_qty > 0 THEN 'IN' WHEN i.difference_qty < 0 THEN 'OUT' ELSE 'NONE' END,
           NULL, s.status, CAST(COALESCE(s.applied_at, s.initiated_at) AS date),
           SUM(ABS(i.difference_qty)), i.unit, NULL, NULL
    FROM semi_finished_stocktakes s
    LEFT JOIN semi_finished_stocktake_items i ON i.stocktake_id = s.id AND i.deleted_at IS NULL
    WHERE s.factory_id = :factoryId AND s.deleted_at IS NULL
    GROUP BY s.id, s.stocktake_no, s.status, CAST(COALESCE(s.applied_at, s.initiated_at) AS date),
             CASE WHEN i.difference_qty > 0 THEN 'IN' WHEN i.difference_qty < 0 THEN 'OUT' ELSE 'NONE' END, i.unit

    UNION ALL
    SELECT CAST(d.id AS text), CAST(d.id AS text), 'DISPOSAL', 'OUT',
           COALESCE(f.warehouse_id, m.warehouse_id), d.approval_status, CAST(d.disposal_date AS date),
           d.disposal_quantity, COALESCE(f.unit, m.quantity_unit), NULL, NULL
    FROM disposal_records d
    LEFT JOIN finished_goods_batches f ON f.id = d.finished_goods_batch_id AND f.factory_id = d.factory_id
    LEFT JOIN material_batches m ON m.id = d.material_batch_id AND m.factory_id = d.factory_id
    WHERE d.factory_id = :factoryId AND d.deleted_at IS NULL

    UNION ALL
    SELECT CAST(l.id AS text), COALESCE(p.plan_number, NULLIF(l.source_ref_id, ''), l.batch_number),
           'PRODUCTION_RECEIPT', 'IN', f.warehouse_id, 'RECEIVED', CAST(l.occurred_at AS date),
           l.quantity, l.unit, NULL,
           CASE WHEN f.deleted_at IS NULL AND f.status IN ('PENDING_INSPECTION','DEFECTIVE','FROZEN') THEN f.status END
    FROM finished_goods_inbound_ledger l
    LEFT JOIN finished_goods_batches f ON f.id = l.finished_goods_batch_id AND f.factory_id = l.factory_id
    LEFT JOIN production_plans p ON p.id = l.source_ref_id AND p.factory_id = l.factory_id
    WHERE l.factory_id = :factoryId AND l.deleted_at IS NULL
        AND l.source_type IN ('PRODUCTION_RECEIPT', 'PRODUCTION_RECEIPT_APPEND')

    UNION ALL
    SELECT s.id, s.plan_number, 'PRODUCTION_RECEIPT', 'IN', f.warehouse_id,
           'RECEIVED', CAST(s.warehouse_received_at AS date), s.warehouse_received_quantity, f.unit, NULL,
           CASE WHEN f.deleted_at IS NULL AND f.status IN ('PENDING_INSPECTION','DEFECTIVE','FROZEN') THEN f.status END
    FROM production_settlements s
    JOIN finished_goods_batches f ON f.id = s.finished_goods_batch_id AND f.factory_id = s.factory_id
    WHERE s.factory_id = :factoryId AND s.deleted_at IS NULL AND f.deleted_at IS NULL
        AND s.warehouse_received_at IS NOT NULL AND s.warehouse_received_quantity > 0
        AND NOT EXISTS (
            SELECT 1 FROM finished_goods_inbound_ledger l
            WHERE l.factory_id = s.factory_id AND l.finished_goods_batch_id = s.finished_goods_batch_id
                AND l.source_type = 'PRODUCTION_RECEIPT' AND l.deleted_at IS NULL
        )

    UNION ALL
    SELECT r.id, r.delivery_number, 'SALES_SHIPMENT', 'OUT',
           CASE WHEN allocation.present THEN allocation.warehouse_id ELSE COALESCE(f.warehouse_id, selected.id) END,
           r.status, r.delivery_date, SUM(CASE WHEN allocation.present THEN allocation.quantity ELSE i.delivered_quantity END),
           CASE WHEN allocation.present THEN allocation.unit ELSE i.unit END,
           CASE WHEN COUNT(*) OVER (PARTITION BY r.id) = 1 AND :inventoryPrice THEN r.total_amount END
           , NULL
    FROM sales_delivery_records r
    LEFT JOIN sales_delivery_items i ON i.delivery_record_id = r.id AND i.deleted_at IS NULL
    LEFT JOIN LATERAL (
        SELECT true AS present, batch.warehouse_id, a.allocated_qty AS quantity, a.unit
        FROM sales_delivery_item_batch_allocations a
        LEFT JOIN finished_goods_batches batch ON batch.id = a.finished_goods_batch_id
            AND batch.factory_id = a.factory_id
        WHERE a.factory_id = r.factory_id AND a.delivery_item_id = CAST(i.id AS text)
            AND a.deleted_at IS NULL
    ) allocation ON true
    LEFT JOIN finished_goods_batches f ON f.id = i.finished_goods_batch_id AND f.factory_id = r.factory_id
    LEFT JOIN factory_warehouses selected ON selected.code = i.source_warehouse_code
        AND selected.factory_id = r.factory_id AND selected.deleted_at IS NULL AND f.warehouse_id IS NULL
    WHERE r.factory_id = :factoryId AND r.deleted_at IS NULL AND r.record_role IN ('LEGACY', 'SHIPMENT')
    GROUP BY r.id, r.delivery_number,
             CASE WHEN allocation.present THEN allocation.warehouse_id ELSE COALESCE(f.warehouse_id, selected.id) END,
             r.status, r.delivery_date, CASE WHEN allocation.present THEN allocation.unit ELSE i.unit END, r.total_amount
)
SELECT d.*, w.name AS warehouse_name, holds.quality_statuses
FROM documents d
LEFT JOIN (
    SELECT document_number, string_agg(DISTINCT batch_hold, ',' ORDER BY batch_hold) AS quality_statuses
    FROM documents WHERE document_type = 'PRODUCTION_RECEIPT' AND batch_hold IS NOT NULL
    GROUP BY document_number
) holds ON d.document_type = 'PRODUCTION_RECEIPT' AND holds.document_number = d.document_number
LEFT JOIN factory_warehouses w ON w.id = d.warehouse_id AND w.factory_id = :factoryId
WHERE (CAST(:warehouseId AS text) IS NULL OR d.warehouse_id = :warehouseId)
  AND (CAST(:fromDate AS date) IS NULL OR d.document_date >= :fromDate)
  AND (CAST(:toDate AS date) IS NULL OR d.document_date <= :toDate)
ORDER BY d.document_date DESC NULLS LAST, d.document_type, d.document_id,
         d.direction, d.warehouse_id NULLS LAST, d.unit NULLS LAST
LIMIT :limit OFFSET :offset
