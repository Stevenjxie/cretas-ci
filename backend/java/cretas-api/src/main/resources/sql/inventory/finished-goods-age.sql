WITH RECURSIVE ancestry(root_id, batch_id, visited, valid) AS (
    SELECT b.id, CAST(b.id AS text), ARRAY[CAST(b.id AS text)], true
    FROM finished_goods_batches b
    WHERE b.factory_id = :factoryId AND b.warehouse_id = :warehouseId AND b.deleted_at IS NULL
    UNION ALL
    SELECT a.root_id, CAST(source.batch_id AS text), a.visited || CAST(source.batch_id AS text),
           t.source_factory_id = :factoryId AND source.batch_id IS NOT NULL
               AND NOT (CAST(source.batch_id AS text) = ANY(a.visited))
    FROM ancestry a
    JOIN internal_transfer_items i ON i.target_batch_id = a.batch_id AND i.deleted_at IS NULL
    JOIN internal_transfers t ON t.id = i.transfer_id AND t.target_factory_id = :factoryId
        AND t.deleted_at IS NULL AND t.received_at IS NOT NULL
    LEFT JOIN LATERAL (
        SELECT DISTINCT m.source_batch_id
        FROM warehouse_transfer_movements m
        WHERE m.factory_id = :factoryId AND m.transfer_id = t.id AND m.transfer_item_id = i.id
            AND m.kind = 'DISPATCH' AND m.deleted_at IS NULL
    ) m ON t.source_factory_id = :factoryId
    CROSS JOIN LATERAL (SELECT COALESCE(m.source_batch_id, i.source_batch_id)) source(batch_id)
    WHERE a.valid
), per_batch AS (
    SELECT DISTINCT a.root_id, a.batch_id, a.valid,
           LEAST(ledger.original_at, receipt.first_at) AS original_at,
           GREATEST(ledger.warehouse_at, receipt.last_at, transfer.received_at) AS warehouse_at,
           transfer.received_at IS NOT NULL AS has_parent,
           transfer.received_at IS NOT NULL OR COALESCE(ledger.transferred, false) AS transferred
    FROM ancestry a
    LEFT JOIN LATERAL (
        SELECT MIN(l.occurred_at) FILTER (WHERE l.source_type IN
                   ('PRODUCTION_RECEIPT', 'OUTSOURCE_RECEIPT', 'OPENING', 'MANUAL_CREATE')) AS original_at,
               MAX(l.occurred_at) FILTER (WHERE l.source_type IN
                   ('PRODUCTION_RECEIPT', 'PRODUCTION_RECEIPT_APPEND', 'TRANSFER_IN')) AS warehouse_at,
               BOOL_OR(l.source_type = 'TRANSFER_IN') AS transferred
        FROM finished_goods_inbound_ledger l
        WHERE a.valid AND l.factory_id = :factoryId AND l.finished_goods_batch_id = a.batch_id
            AND l.deleted_at IS NULL
    ) ledger ON true
    LEFT JOIN LATERAL (
        SELECT MIN(s.warehouse_received_at) AS first_at, MAX(s.warehouse_received_at) AS last_at
        FROM production_settlements s
        WHERE a.valid AND s.factory_id = :factoryId AND s.finished_goods_batch_id = a.batch_id
            AND s.deleted_at IS NULL AND s.warehouse_received_quantity > 0
    ) receipt ON true
    LEFT JOIN LATERAL (
        SELECT MAX(t.received_at) AS received_at
        FROM internal_transfer_items i
        JOIN internal_transfers t ON t.id = i.transfer_id AND t.target_factory_id = :factoryId
            AND t.deleted_at IS NULL
        WHERE a.valid AND i.target_batch_id = a.batch_id AND i.deleted_at IS NULL
    ) transfer ON true
)
SELECT root_id, CAST(MAX(warehouse_at) FILTER (WHERE batch_id = root_id AND valid) AS date) AS warehouse_date,
       CAST(CASE WHEN BOOL_AND(valid AND (CASE WHEN transferred THEN has_parent ELSE original_at IS NOT NULL END))
            THEN MIN(original_at) FILTER (WHERE NOT transferred) END AS date) AS original_date
FROM per_batch
GROUP BY root_id
